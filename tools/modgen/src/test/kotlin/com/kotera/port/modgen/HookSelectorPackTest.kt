package com.kotera.port.modgen

import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.modapi.ComponentDecl
import com.kotera.port.modapi.CsvOp
import com.kotera.port.modapi.CsvValueDecl
import com.kotera.port.modapi.FieldDecl
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookPhase
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 打包期 hook selector 静态体检：pack-dex 拒载 + check-dex 判红 / 告警 / 计数。
 *
 * 五条主线：
 * 1. **selector 放行**：归一后含 `*` / `?` 的声明打包期不算错，check-dex 只出可读告警
 *    （原文、minMatches、allowEmpty、「命中数在装配期展开」）并把条数计进 `wildcardHooks`；
 * 2. **空键判红**：空串与全空白都走 core-vm 的同一句语法判据，拒绝发生在落盘之前；
 * 3. **精确键带非缺省字段判红**：与 L4 装配期同口径提前到打包期，文案点名包 / 键 / 相位 / 字段值；
 * 4. **check-dex 同判据**：手写清单也要红，不只挡 pack-dex 这一条路；
 * 5. **零 selector 零变化**：输出逐字节同旧口径（不追加 `wildcardHooks`），产物清单字节
 *    与 `ManifestBuild.build` 逐字节一致，既有 golden 不重刷。
 */
class HookSelectorPackTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `selector 声明打包通过且 check-dex 报出告警与计数`() {
        val dex = writeDex()
        val declarations = writeDeclarations(
            """
            {"hooks":[
              {"targetKey":"M_KOJO_*","phase":"PREFIX","minMatches":0,"allowEmpty":true},
              {"targetKey":"EVENT?","phase":"POSTFIX","priority":2}
            ]}
            """.trimIndent(),
        )
        val manifest = tmp.resolve("out/sel.manifest")
        val run = runDex(
            dex,
            tmp.resolve("out/sel.mod"),
            "--declarations",
            declarations.toString(),
            "--manifest-out",
            manifest.toString(),
        )
        assertEquals(0, run.exit, run.err)
        val bytes = Files.readAllBytes(manifest)
        assertTrue(String(bytes, Charsets.UTF_8).startsWith("RT2MANIFEST/10"), "非缺省 selector 字段必须升 /10")
        val descriptor = ManifestCodec.decode(bytes)
        assertEquals(2, descriptor.hookDeclarations.size)
        assertEquals(0, descriptor.hookDeclarations[0].minMatches)
        assertTrue(descriptor.hookDeclarations[0].allowEmpty)
        assertEquals(1, descriptor.hookDeclarations[1].minMatches)
        assertFalse(descriptor.hookDeclarations[1].allowEmpty)

        val check = runCheck(manifest.toString())
        assertEquals(0, check.exit, check.err)
        assertTrue(check.out.contains("hooks=2 wildcardHooks=2"), check.out)
        assertTrue(check.out.contains("M_KOJO_*"), check.out)
        assertTrue(check.out.contains("minMatches=0"), check.out)
        assertTrue(check.out.contains("allowEmpty=true"), check.out)
        assertTrue(check.out.contains("装配期按运行时函数键目录展开"), check.out)
        assertTrue(check.out.contains("minMatches 不足会导致启动失败"), check.out)
        assertTrue(check.out.contains("ABI >= 29"), check.out)
        assertTrue(check.out.contains("mod-api v29 起"), check.out)
    }

    @Test
    fun `空键与全空白键在打包期被判红`() {
        listOf("", "   ").forEach { blank ->
            val dex = writeDex()
            val declarations = writeDeclarations(
                "{\"hooks\":[{\"targetKey\":\"" + blank + "\",\"phase\":\"PREFIX\"}]}",
            )
            val output = tmp.resolve("out/blank.mod")
            val run = runDex(dex, output, "--declarations", declarations.toString())
            assertEquals(1, run.exit, run.err)
            assertTrue(run.err.contains("hook 声明非法"), run.err)
            assertTrue(run.err.contains("不能为空"), run.err)
            assertTrue(run.err.contains(TEST_PACKAGE_ID), run.err)
            assertFalse(Files.exists(output), "拒绝时不得留下半成品")
            Files.deleteIfExists(declarations)
        }
    }

    @Test
    fun `精确键带 minMatches=2 在打包期被判红`() {
        val dex = writeDex()
        val declarations = writeDeclarations(
            "{\"hooks\":[{\"targetKey\":\"EVENTFIRST\",\"phase\":\"PREFIX\",\"minMatches\":2}]}",
        )
        val output = tmp.resolve("out/exact-min.mod")
        val run = runDex(dex, output, "--declarations", declarations.toString())
        assertEquals(1, run.exit, run.err)
        assertTrue(run.err.contains("hook 声明非法"), run.err)
        assertTrue(run.err.contains(TEST_PACKAGE_ID), run.err)
        assertTrue(run.err.contains("EVENTFIRST"), run.err)
        assertTrue(run.err.contains("PREFIX"), run.err)
        assertTrue(run.err.contains("minMatches=2"), run.err)
        assertTrue(run.err.contains("精确键"), run.err)
        assertFalse(Files.exists(output), "拒绝时不得留下半成品")
    }

    @Test
    fun `精确键带 allowEmpty 在打包期被判红`() {
        val dex = writeDex()
        val declarations = writeDeclarations(
            "{\"hooks\":[{\"targetKey\":\"EVENTFIRST\",\"phase\":\"PREFIX\",\"allowEmpty\":true}]}",
        )
        val output = tmp.resolve("out/exact-empty.mod")
        val run = runDex(dex, output, "--declarations", declarations.toString())
        assertEquals(1, run.exit, run.err)
        assertTrue(run.err.contains("hook 声明非法"), run.err)
        assertTrue(run.err.contains(TEST_PACKAGE_ID), run.err)
        assertTrue(run.err.contains("EVENTFIRST"), run.err)
        assertTrue(run.err.contains("allowEmpty=true"), run.err)
        assertTrue(run.err.contains("精确键"), run.err)
        assertFalse(Files.exists(output), "拒绝时不得留下半成品")
    }

    @Test
    fun `check-dex 对精确键带非缺省字段判红`() {
        val manifest = tmp.resolve("exact.manifest")
        Files.write(
            manifest,
            ManifestBuild.build(
                ManifestSource(
                    packageId = TEST_PACKAGE_ID,
                    version = "0.1",
                    hooks = listOf(HookDecl("EVENTFIRST", HookPhase.PREFIX, minMatches = 2)),
                ),
            ),
        )
        val run = runCheck(manifest.toString())
        assertEquals(1, run.exit, run.err)
        assertTrue(run.err.contains("hook 声明非法"), run.err)
        assertTrue(run.err.contains(TEST_PACKAGE_ID), run.err)
        assertTrue(run.err.contains("EVENTFIRST"), run.err)
        assertTrue(run.err.contains("minMatches=2"), run.err)
    }

    @Test
    fun `全缺省声明零告警且清单字节与既有快照一致`() {
        val source = ManifestSource(
            packageId = TEST_PACKAGE_ID,
            version = "0.1",
            hooks = listOf(HookDecl("EVENTFIRST", HookPhase.PREFIX, priority = 5)),
        )
        val dex = writeDex()
        val declarations = writeDeclarations(
            "{\"hooks\":[{\"targetKey\":\"EVENTFIRST\",\"phase\":\"PREFIX\",\"priority\":5}]}",
        )
        val manifest = tmp.resolve("out/default.manifest")
        val run = runDex(
            dex,
            tmp.resolve("out/default.mod"),
            "--declarations",
            declarations.toString(),
            "--manifest-out",
            manifest.toString(),
        )
        assertEquals(0, run.exit, run.err)
        assertContentEquals(
            ManifestBuild.build(source),
            Files.readAllBytes(manifest),
            "全缺省声明的清单必须逐字节不变",
        )
        val check = runCheck(manifest.toString())
        assertEquals(0, check.exit, check.err)
        val summary = CHECK_DEX_PREFIX + "通过：packageId=" + TEST_PACKAGE_ID +
            " settings=0 hooks=1" + System.lineSeparator()
        assertEquals(summary, check.out, "零 selector 时输出必须与旧口径逐字节一致")
        assertFalse(check.out.contains("wildcardHooks"), check.out)
        assertFalse(check.out.contains("警告"), check.out)
        assertFalse(check.out.contains("ABI"), check.out)
        val golden = assertNotNull(javaClass.getResourceAsStream("/minimal.manifest")).use { it.readBytes() }
        val minimalSource = ManifestSource(
            packageId = "mod.sample",
            version = "1",
            components = listOf(ComponentDecl("Counter", listOf(FieldDecl("value")))),
            csvValues = listOf(CsvValueDecl("CFLAG", "NO:1", "初期值", CsvOp.REPLACE, "1")),
        )
        assertContentEquals(ManifestBuild.build(minimalSource), golden, "既有 golden 不得被本 lane 重刷")
    }

    /** 一份够用的假 dex：pack-dex 只判非空与体积（与 PackDexTest 同口径）。 */
    private fun writeDex(): Path {
        val dex = tmp.resolve("in/classes.dex")
        Files.createDirectories(dex.parent)
        Files.write(dex, "dex\n035\u0000fake-dex-payload".toByteArray(Charsets.UTF_8))
        return dex
    }

    private fun writeDeclarations(text: String): Path {
        val file = tmp.resolve("in/declarations.json")
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        return file
    }

    private fun runDex(dex: Path, output: Path, vararg extra: String): PackRun {
        val args = mutableListOf(
            "--dex", dex.toString(),
            "--package", TEST_PACKAGE_ID,
            "--version", "0.1",
            "--entrypoint", TEST_ENTRYPOINT,
            "--out", output.toString(),
        )
        args += extra
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = PrintStream(out, true, "UTF-8").use { outStream ->
            PrintStream(err, true, "UTF-8").use { errStream ->
                PackDex.runCli(args.toTypedArray(), outStream, errStream)
            }
        }
        return PackRun(exit, out.toString("UTF-8"), err.toString("UTF-8"))
    }

    private fun runCheck(vararg args: String): PackRun {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = PrintStream(out, true, "UTF-8").use { outStream ->
            PrintStream(err, true, "UTF-8").use { errStream ->
                CheckDexManifest.runCli(arrayOf(*args), outStream, errStream)
            }
        }
        return PackRun(exit, out.toString("UTF-8"), err.toString("UTF-8"))
    }
}
