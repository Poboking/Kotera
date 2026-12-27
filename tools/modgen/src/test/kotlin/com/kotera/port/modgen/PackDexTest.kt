package com.kotera.port.modgen

import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `modgen pack-dex` 的收口用例：内层代码包（.mod）能被导入端校验器读回、两次运行字节一致、
 * 坏输入按 1/2 两个出口拒绝且**不落坏包**。
 *
 * 断言基准 = `PackModCode.problemOf`（导入端 ModImportCodeArtifacts 的同一套判据）与
 * `PackModZip` 的确定性成包约定（条目名字典序 + 1980-01-01 时间戳）。用例不重复实现这份判据，
 * 只把产物喂给生产侧校验器——否则校验器改了而测试自洽，等于没测。
 */
class PackDexTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `端到端产出可被导入端校验的 code_mod 且条目序固定`() {
        val dex = writeDex()
        val output = tmp.resolve("out/code.mod")
        val run = runDex(dex, output)
        assertEquals(0, run.exit, "out=${run.out} err=${run.err}")
        assertNull(
            PackModCode.problemOf(output.toFile(), TEST_PACKAGE_ID, TEST_ENTRYPOINT),
            "自证：产物必须过导入端校验器",
        )
        assertEquals(listOf("classes.dex", "manifest.json"), entryNames(output), "条目名单调序固定")
        assertTrue(run.out.contains("pack-dex: packageId=$TEST_PACKAGE_ID"), run.out)
    }

    @Test
    fun `两次打包逐字节一致（固定时间戳与条目序）`() {
        val dex = writeDex()
        val first = tmp.resolve("out/first.mod")
        val second = tmp.resolve("out/second.mod")
        val one = runDex(dex, first)
        val two = runDex(dex, second)
        assertEquals(0, one.exit, one.err)
        assertEquals(0, two.exit, two.err)
        assertEquals(dexSha256(one), dexSha256(two), "同一份 dex 两次打包 sha256 必须相同")
        assertEquals(
            zipContentDigest(Files.readAllBytes(first)),
            zipContentDigest(Files.readAllBytes(second)),
            "条目名与解压内容逐项一致",
        )
    }

    @Test
    fun `compiled-surface 写进内层清单 apiVersion 键`() {
        val dex = writeDex()
        val output = tmp.resolve("out/surface.mod")
        val run = runDex(dex, output, surface = "21")
        assertEquals(0, run.exit, run.err)
        val manifest = String(entryBytes(output, "manifest.json"), Charsets.UTF_8)
        assertTrue(manifest.contains("\"apiVersion\":21"), manifest)
    }

    @Test
    fun `缺失 dex 文件按用法错拒绝（退出码 2）且不落包`() {
        val output = tmp.resolve("out/missing.mod")
        val run = runDex(tmp.resolve("nope/classes.dex"), output)
        assertEquals(2, run.exit, run.err)
        assertTrue(run.err.contains("--dex"), run.err)
        assertFalse(Files.exists(output), "用法错不得产出坏包")
    }

    @Test
    fun `非法 entrypoint 按用法错拒绝（退出码 2）`() {
        val dex = writeDex()
        val output = tmp.resolve("out/bad-entry.mod")
        val run = runDex(dex, output, entrypoint = "no-dot-name")
        assertEquals(2, run.exit, run.err)
        assertTrue(run.err.contains("--entrypoint"), run.err)
        assertFalse(Files.exists(output))
    }

    @Test
    fun `空 dex 按内容拒绝（退出码 1）`() {
        val dex = tmp.resolve("in/empty.dex")
        Files.createDirectories(dex.parent)
        Files.write(dex, ByteArray(0))
        val output = tmp.resolve("out/empty.mod")
        val run = runDex(dex, output)
        assertEquals(1, run.exit, run.err)
        assertTrue(run.err.contains("拒绝打包"), run.err)
        assertTrue(run.err.contains("空文件"), run.err)
        assertFalse(Files.exists(output))
    }

    /** 一份够用的假 dex：本命令只判非空与体积，字节内容由 D8 保证，此处不需要真 dex 结构。 */
    private fun writeDex(): Path {
        val dex = tmp.resolve("in/classes.dex")
        Files.createDirectories(dex.parent)
        Files.write(dex, "dex\n035\u0000fake-dex-payload".toByteArray(Charsets.UTF_8))
        return dex
    }

    private fun runDex(
        dex: Path,
        output: Path,
        surface: String? = null,
        entrypoint: String = TEST_ENTRYPOINT,
    ): PackRun {
        val args = mutableListOf(
            "--dex", dex.toString(),
            "--package", TEST_PACKAGE_ID,
            "--version", "0.1",
            "--entrypoint", entrypoint,
            "--out", output.toString(),
        )
        if (surface != null) args += listOf("--compiled-surface", surface)
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = PrintStream(out, true, "UTF-8").use { outStream ->
            PrintStream(err, true, "UTF-8").use { errStream ->
                PackDex.runCli(args.toTypedArray(), outStream, errStream)
            }
        }
        return PackRun(exit, out.toString("UTF-8"), err.toString("UTF-8"))
    }

    private fun dexSha256(run: PackRun): String {
        val match = Regex("pack-dex: sha256 ([0-9a-f]{64})").find(run.out)
        assertTrue(match != null, "no sha256 line in stdout=${run.out}")
        return match.groupValues[1]
    }
}
