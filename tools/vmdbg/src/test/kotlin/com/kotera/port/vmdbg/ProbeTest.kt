package com.kotera.port.vmdbg

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * probe：逐函数隔离批跑（基线与瞬态复位）与高信号分类。
 */
class ProbeTest {

    private lateinit var tmp: Path
    private lateinit var built: MiniCorpus.Built
    private lateinit var work: Path

    @BeforeTest
    fun setUp() {
        tmp = Files.createTempDirectory("vmdbg-probe-test")
        built = MiniCorpus.build(tmp)
        work = tmp.resolve("work")
    }

    @AfterTest
    fun tearDown() {
        tmp.toFile().deleteRecursively()
    }

    private fun run(vararg args: String): Pair<Int, String> {
        val buf = ByteArrayOutputStream()
        val out = PrintStream(buf, true, Charsets.UTF_8)
        val err = ByteArrayOutputStream()
        val code = Cli.run(arrayOf(*args), out, PrintStream(err, true, Charsets.UTF_8))
        return code to buf.toString(Charsets.UTF_8)
    }

    private fun records(jsonl: Path): List<Map<String, String>> =
        Files.readAllLines(jsonl, Charsets.UTF_8)
            .filter { it.isNotBlank() }
            .mapNotNull { Jsonl.parseLine(it) }

    @Test
    fun probeIsolatesStateBetweenFunctions() {
        val outDir = tmp.resolve("probe-out")
        val (code, text) = run(
            *MiniCorpus.args(built, work, "probe", "--out", outDir.toString(),
                "--only", "MINI_(MUTATE|EXPECT_BASE)", "--sets", "GLOBAL_TOTAL=42"),
        )
        assertEquals(0, code, text)
        val recs = records(outDir.resolve("probe.jsonl"))
        assertEquals(setOf("MINI_MUTATE", "MINI_EXPECT_BASE"), recs.map { it["key"] }.toSet(), text)
        // MINI_MUTATE 把 GLOBAL_TOTAL 改成 123；若未隔离，后面的 MINI_EXPECT_BASE 会 CODEEE。
        val base = recs.first { it["key"] == "MINI_EXPECT_BASE" }
        assertEquals("PASS", base["status"], "probe 未在函数间还原基线：$base")
        val summary = Files.readString(outDir.resolve("summary.md"), Charsets.UTF_8)
        assertTrue("宿主能力缺口" in summary, summary)
        assertTrue("probe 完成" in text, text)
    }

    @Test
    fun probeSkipsEventsAndHighSignalClassifiesHostGaps() {
        val outDir = tmp.resolve("probe-out-all")
        val (code, text) = run(
            *MiniCorpus.args(built, work, "probe", "--out", outDir.toString(), "--skip-methods"),
        )
        assertEquals(0, code, text)
        val recs = records(outDir.resolve("probe.jsonl"))
        val keys = recs.map { it["key"] }.toSet()
        assertFalse("EVENTFIRST" in keys, "事件函数应跳过：$keys")
        assertFalse("MINI_METHOD" in keys, "--skip-methods 应跳过方法：$keys")
        assertTrue("MINI_CODEEE" in keys, text)
        assertTrue(ProbeTestAccess.hostCapabilityGap("CALLTRAIN 需要宿主提供训练流程能力（SystemOps）"))
        assertTrue(ProbeTestAccess.hostCapabilityGap("语句 123 尚未实现（NotImplCodeEE）"))
        assertFalse(ProbeTestAccess.hostCapabilityGap("未定义的变量 X"))
    }
}

/** 同包访问 internal 判定函数（保留 internal 边界，测试不复制文案规则）。 */
internal object ProbeTestAccess {
    fun hostCapabilityGap(msg: String): Boolean = CmdProbe.hostCapabilityGap(msg)
}
