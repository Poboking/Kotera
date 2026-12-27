package com.kotera.port.modgen

import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookPhase
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `modgen pack-dex --declarations` 与 `modgen check-dex` 的收口用例。
 *
 * 三条主线：
 * 1. **旧路径不变**：不给新选项时内层 .mod 字节与带 `--declarations` 时逐字节相同
 *    （声明面只加外层 manifest / pack，不得动 code.mod）；
 * 2. **声明全段落地**：声明 JSON 的每一段都能在 `ManifestCodec.decode` 后读回，
 *    外层包条目固定为 `code.mod + <packageId>.manifest` 且两次运行内容一致；
 * 3. **拒绝不落盘**：packageId 不一致 / 未知枚举按内容拒绝（1），--manifest-out 孤立给按用法错（2），
 *    任何失败都不得留下半成品。
 */
class PackDexDeclarationsTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `无声明路径与声明路径的 code_mod 逐字节一致`() {
        val dex = writeDex()
        val legacy = tmp.resolve("out/legacy.mod")
        val declared = tmp.resolve("out/declared.mod")
        val oldRun = runDex(dex, legacy)
        val declarations = writeDeclarations("{\"displayName\":\"demo\"}")
        val newRun = runDex(dex, declared, "--declarations", declarations.toString())
        assertEquals(0, oldRun.exit, oldRun.err)
        assertEquals(0, newRun.exit, newRun.err)
        assertTrue(
            Files.readAllBytes(legacy).contentEquals(Files.readAllBytes(declared)),
            "声明面不得改动内层 .mod 字节",
        )
        assertTrue(newRun.out.contains("declarations 校验通过"), newRun.out)
    }

    @Test
    fun `声明全段写进清单并可回读且外层包确定性`() {
        val dex = writeDex()
        val declarations = writeDeclarations(FULL_DECLARATIONS)
        val manifest = tmp.resolve("out/demo.manifest")
        val packOne = tmp.resolve("out/one.zip")
        val packTwo = tmp.resolve("out/two.zip")
        val modOne = tmp.resolve("out/one.mod")
        val modTwo = tmp.resolve("out/two.mod")
        val first = runDex(
            dex, modOne, "--declarations", declarations.toString(),
            "--manifest-out", manifest.toString(), "--pack-out", packOne.toString(),
        )
        val second = runDex(
            dex, modTwo, "--declarations", declarations.toString(), "--pack-out", packTwo.toString(),
        )
        assertEquals(0, first.exit, first.err)
        assertEquals(0, second.exit, second.err)
        val descriptor = ManifestCodec.decode(Files.readAllBytes(manifest))
        assertEquals("2.0", descriptor.version)
        assertEquals("演示 Mod", descriptor.displayName)
        assertEquals("tester", descriptor.author)
        assertEquals("全段声明", descriptor.description)
        assertEquals(listOf("kotera.base"), descriptor.requires)
        assertEquals(listOf("kotera.util"), descriptor.loadAfter)
        assertEquals(
            listOf("demo.count", "demo.name", "demo.flag", "demo.mode"),
            descriptor.settings.map { it.key },
        )
        assertEquals("EVENTFIRST", descriptor.hookDeclarations.single().targetKey)
        assertEquals("MAIN", descriptor.interactionHookDeclarations.single().phase.name)
        assertEquals("CUSTOM", descriptor.phaseDeclarations.single().name)
        assertEquals("demo.job", descriptor.jobDeclarations.single().jobId)
        assertEquals("DEMO_STATE", descriptor.globalDims.single().name)
        assertTrue(descriptor.globalDims.single().isSavedata, "isSaved=true 必须写进清单")
        assertEquals("CFLAG", descriptor.writeGrants.single().name)
        assertEquals(listOf("code.mod", TEST_PACKAGE_ID + ".manifest"), entryNames(packOne))
        assertTrue(entryBytes(packOne, "code.mod").contentEquals(Files.readAllBytes(modOne)))
        assertEquals(
            zipContentDigest(Files.readAllBytes(packOne)),
            zipContentDigest(Files.readAllBytes(packTwo)),
            "同一声明两次一步出包内容必须一致",
        )
    }

    @Test
    fun `packageId 不一致按内容拒绝且不落任何产物`() {
        val dex = writeDex()
        val output = tmp.resolve("out/mismatch.mod")
        val manifest = tmp.resolve("out/mismatch.manifest")
        val pack = tmp.resolve("out/mismatch.zip")
        val declarations = writeDeclarations("{\"packageId\":\"kotera.other\"}")
        val run = runDex(
            dex, output, "--declarations", declarations.toString(),
            "--manifest-out", manifest.toString(), "--pack-out", pack.toString(),
        )
        assertEquals(1, run.exit, run.err)
        assertTrue(run.err.contains("不一致"), run.err)
        assertFalse(Files.exists(output), "拒绝时不得留下 .mod")
        assertFalse(Files.exists(manifest), "拒绝时不得留下 manifest")
        assertFalse(Files.exists(pack), "拒绝时不得留下外层包")
    }

    @Test
    fun `manifest-out 单独给按用法错拒绝`() {
        val dex = writeDex()
        val output = tmp.resolve("out/orphan.mod")
        val run = runDex(dex, output, "--manifest-out", tmp.resolve("out/orphan.manifest").toString())
        assertEquals(2, run.exit, run.err)
        assertTrue(run.err.contains("必须配合"), run.err)
        assertFalse(Files.exists(output))
    }

    @Test
    fun `未知枚举值 fail-closed`() {
        val dex = writeDex()
        val output = tmp.resolve("out/bad-enum.mod")
        val declarations = writeDeclarations(
            "{\"hooks\":[{\"targetKey\":\"FOO\",\"phase\":\"MIDDLE\"}]}",
        )
        val run = runDex(dex, output, "--declarations", declarations.toString())
        assertEquals(1, run.exit, run.err)
        assertTrue(run.err.contains("MIDDLE"), run.err)
        assertFalse(Files.exists(output), "拒绝时不得产出坏包")
    }

    @Test
    fun `check-dex 接受本工具生成的清单并拒不一致与坏字节`() {
        val dex = writeDex()
        val declarations = writeDeclarations(FULL_DECLARATIONS)
        val manifest = tmp.resolve("out/ok.manifest")
        val built = runDex(
            dex, tmp.resolve("out/ok.mod"), "--declarations", declarations.toString(),
            "--manifest-out", manifest.toString(),
        )
        assertEquals(0, built.exit, built.err)
        val pass = runCheck(manifest.toString(), "--package", TEST_PACKAGE_ID)
        assertEquals(0, pass.exit, pass.err)
        assertTrue(pass.out.contains("通过"), pass.out)
        val mismatch = runCheck(manifest.toString(), "--package", "kotera.other")
        assertEquals(1, mismatch.exit, mismatch.err)
        assertTrue(mismatch.err.contains("packageId"), mismatch.err)
        val corrupt = tmp.resolve("bad.manifest")
        Files.writeString(corrupt, "not-a-manifest")
        val bad = runCheck(corrupt.toString())
        assertEquals(1, bad.exit, bad.err)
        assertTrue(bad.err.contains("无法解析"), bad.err)
    }

    @Test
    fun `check-dex 拒重复 hook 槽位与缺失文件`() {
        val manifest = tmp.resolve("dup.manifest")
        val bytes = ManifestBuild.build(
            ManifestSource(
                packageId = TEST_PACKAGE_ID,
                version = "0.1",
                hooks = listOf(
                    HookDecl("FOO", HookPhase.PREFIX),
                    HookDecl("foo", HookPhase.PREFIX),
                ),
            ),
        )
        Files.write(manifest, bytes)
        val run = runCheck(manifest.toString())
        assertEquals(1, run.exit, run.err)
        assertTrue(run.err.contains("槽位重复"), run.err)
        val missing = runCheck(tmp.resolve("nope.manifest").toString())
        assertEquals(2, missing.exit, missing.err)
        assertTrue(missing.err.contains("check-dex"), missing.err)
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

private val FULL_DECLARATIONS = """
    {
      "packageId": "kotera.mymod",
      "version": "2.0",
      "displayName": "演示 Mod",
      "author": "tester",
      "description": "全段声明",
      "requires": ["kotera.base"],
      "loadAfter": ["kotera.util"],
      "settings": [
        {"key": "demo.count", "type": "INT", "defaultValue": 3, "min": 1, "max": 9, "label": "数量"},
        {"key": "demo.name", "type": "STR", "defaultValue": "hi"},
        {"key": "demo.flag", "type": "BOOL", "defaultValue": true},
        {"key": "demo.mode", "type": "ENUM", "defaultValue": "B", "enumValues": ["A", "B"]}
      ],
      "hooks": [{"targetKey": "EVENTFIRST", "phase": "PREFIX", "priority": 5}],
      "interactionHooks": [{"phase": "MAIN", "priority": 1}],
      "phases": [{"name": "CUSTOM", "priority": 2}],
      "jobs": [{"jobId": "demo.job", "phase": "DAY_END", "firstDay": 1, "everyDays": 7}],
      "globalDims": [{"name": "DEMO_STATE", "type": "INT", "dims": [4], "isSaved": true}],
      "writeGrants": [{"name": "CFLAG", "type": "INT"}]
    }
""".trimIndent()
