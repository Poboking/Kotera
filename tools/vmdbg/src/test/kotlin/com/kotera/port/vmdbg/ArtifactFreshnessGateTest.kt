package com.kotera.port.vmdbg

import com.kotera.port.erbcc.compile.ErbcCompilerDigest
import com.kotera.port.freshness.patchAssetsDigest
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * 产物新鲜度闸（[ArtifactFreshnessGate]）的定向钉子（CONTRACT-ERBCGATE1 §3 验收面）。
 *
 * 判据单源化后本闸的唯一职责是「算指纹 + 翻译结论」；四件事逐条钉死：
 * 1. 自洽产物静默通过（不产生任何 stderr 留痕）；
 * 2. 指纹不符 → [CliError]，文案点名种类并指路重编命令与豁免开关；
 * 3. 补丁资产判据真的进了闸（摘掉 `corpus-patches-digest` 行即红 —— 防本闸退回
 *    digest-only 的旧形态）；
 * 4. `--no-digest-check` 知情跳过必须在 stderr 留 WARN 痕（**静默判绿是被禁止形态**：
 *    本用例断言「WARN 必在」，谁把 WARN 摘了这条就红）。
 */
class ArtifactFreshnessGateTest {

    /** 直调闸门（绕过 CLI 装配，只测判据面；Args 与生产方式同一解析器）。 */
    private fun gate(erbcDir: Path, vararg extra: String) {
        ArtifactFreshnessGate.check(erbcDir, Args.parse(listOf("--erbc", erbcDir.toString()) + extra))
    }

    /** 捕获 System.err（闸的 WARN 通道）；执行后恢复原流。 */
    private fun captureErr(block: () -> Unit): String {
        val original = System.err
        val buf = ByteArrayOutputStream()
        System.setErr(PrintStream(buf, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setErr(original)
        }
        return buf.toString(Charsets.UTF_8)
    }

    @Test
    fun `自洽产物静默通过且不产生任何 WARN`(@TempDir dir: Path) {
        val built = MiniCorpus.build(dir)
        val err = captureErr { gate(built.erbcDir) }
        assertEquals("", err, "新鲜产物不得产生 WARN/错误留痕")
    }

    @Test
    fun `篡改 compiler-digest 必红且文案指路重编与豁免开关`(@TempDir dir: Path) {
        val built = MiniCorpus.build(dir)
        tamper(built.erbcDir.resolve("manifest.txt"), "compiler-digest", "0".repeat(64))
        val err = captureErr {
            val e = assertFailsWith<CliError> { gate(built.erbcDir) }
            assertTrue("产物由旧编译器产出" in e.message!!, "文案必须点名旧编译器形态：${e.message}")
            assertTrue("./gradlew :tools:erbcc:compileCorpus" in e.message!!, "文案必须带重编命令：${e.message}")
            assertTrue("--no-digest-check" in e.message!!, "文案必须指路豁免开关：${e.message}")
        }
        assertEquals("", err, "拒绝路径走 CliError（err 因果链），闸自身不应再打 WARN")
    }

    @Test
    fun `补丁资产行缺失必红（补丁判据已进闸，非 digest-only）`(@TempDir dir: Path) {
        val built = MiniCorpus.build(dir)
        // 摘掉 MiniCorpus 模拟 doLast 追记的补丁指纹行：与「旧编译器产物」同形。
        val manifest = built.erbcDir.resolve("manifest.txt")
        val kept = Files.readAllLines(manifest, Charsets.UTF_8)
            .filterNot { it.startsWith("corpus-patches-digest ") }
        Files.write(manifest, kept, Charsets.UTF_8)
        val e = assertFailsWith<CliError> { gate(built.erbcDir) }
        assertTrue(
            "没有 corpus-patches-digest 行" in e.message!!,
            "补丁资产判据必须真的在跑（摘行即红）：${e.message}",
        )
    }

    @Test
    fun `no-digest-check 知情跳过必须在 stderr 留 WARN 痕`(@TempDir dir: Path) {
        val built = MiniCorpus.build(dir)
        // 陈旧产物 + 跳过开关：不得抛错，但必须留 WARN 痕（读数可追）。
        tamper(built.erbcDir.resolve("manifest.txt"), "compiler-digest", "0".repeat(64))
        val err = captureErr { gate(built.erbcDir, "--no-digest-check") }
        assertTrue(
            "WARN" in err && "--no-digest-check" in err,
            "知情跳过必须留 WARN 痕（静默判绿是被禁止形态）：err=<$err>",
        )
    }

    @Test
    fun `MiniCorpus 追记的补丁指纹与内核现算一致`(@TempDir dir: Path) {
        // 交叉钉：装置里的 corpus-patches-digest 行不是摆设，与 patchAssetsDigest 现算同源。
        val built = MiniCorpus.build(dir)
        val repo = ErbcCompilerDigest.locateRepoRoot(built.erbcDir)
            ?: error("测试必须在仓库内运行（locateRepoRoot 上溯失败）")
        val expected = patchAssetsDigest(repo.toFile())
            ?: error("仓库必须带 devtools/corpus-patches（本仓恒有 idx+补丁文件）")
        assertTrue(
            "corpus-patches-digest ${expected.first}" in Files.readString(built.erbcDir.resolve("manifest.txt")),
            "追记行必须等于现算值 ${expected.first}",
        )
    }

    /** 改 manifest 的一个 `field <hex>` 行（替换必须生效，否则用例失效）。 */
    private fun tamper(manifest: Path, field: String, value: String) {
        val original = Files.readString(manifest, Charsets.UTF_8)
        val tampered = original.replaceFirst(
            Regex(Regex.escape(field) + " [0-9a-fA-F]+"),
            "$field $value",
        )
        assertTrue(tampered != original, "$field 行必须存在且替换生效")
        Files.writeString(manifest, tampered, Charsets.UTF_8)
    }
}
