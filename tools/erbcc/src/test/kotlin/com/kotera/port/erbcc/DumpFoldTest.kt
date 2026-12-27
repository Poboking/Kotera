package com.kotera.port.erbcc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * `dump-fold` 探针表的形状闸。表本身是 Rust 腿的**行为判据**（同输入同结果），
 * 所以这里钉三类东西：覆盖到折叠器的全部分支、结果编码合法、关键用例读数不变。
 */
class DumpFoldTest {

    private fun rows(): List<List<String>> =
        foldProbeTableText().lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }
            .toList()

    private fun result(fn: String, args: String): String {
        val row = rows().firstOrNull { it[0] == fn && it[2] == args }
            ?: error("探针缺失：$fn($args)")
        return row[3]
    }

    @Test
    fun covers_every_foldable_branch() {
        // 期望集合不再写在测试里：从 `specs/foldable-functions.tsv` 的 supported 行读。
        // 这份表同时被 core-vm 的 FoldSpecCoverageTest 与 Rust 的 fold_spec_coverage 消费，
        // 名单漏接/多接在任一侧都会红，不必靠逐语料事故发现。
        var dir: Path = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize()
        while (!Files.isRegularFile(dir.resolve("specs/foldable-functions.tsv"))) {
            dir = dir.parent ?: error("找不到仓库根（specs/foldable-functions.tsv）")
        }
        val expected = Files.readAllLines(dir.resolve("specs/foldable-functions.tsv"))
            .filter { it.isNotBlank() && !it.startsWith('#') }
            .map { it.split('\t') }
            .filter { it[2] == "supported" }
            .map { it[0] }
            .toSet()
        assertEquals(expected, rows().map { it[0] }.toSet(), "权威清单里的 supported 名字必须全覆盖")
        assertEquals(4, rows().first().size, "四列：fn/entry/args/result")
    }

    @Test
    fun result_encoding_is_one_of_three_forms() {
        rows().forEach { r ->
            val v = r[3]
            assertTrue(
                v == "null" || v.startsWith("folded:") || v.startsWith("throw:"),
                "结果编码只允许 null / folded: / throw:，这条是 ${r[0]}(${r[2]}) → $v",
            )
        }
    }

    @Test
    fun key_readings_stay_stable() {
        assertEquals("folded:1024", result("POWER", "2,10"))
        assertEquals("folded:-8", result("POWER", "-2,3"))
        assertEquals("folded:0", result("POWER", "10,-1"), "0.1 向零截断为 0")
        // Color.FromName：命中折 (R<<16)+(G<<8)+B；transparent 抛；未知名 -1
        assertEquals("folded:16711680", result("COLOR_FROMNAME", "\"red\""), "red = 0xFF0000")
        assertEquals("throw:CodeEE", result("COLOR_FROMNAME", "\"transparent\""))
        assertEquals("folded:-1", result("COLOR_FROMNAME", "\"nosuchcolor\""))
        // STRLENSU 是 UTF-16 码元数：代理对算 2
        assertEquals("folded:2", result("STRLENSU", "\"😀\""))
        // 无表 ⇒ 不折叠（不是伪造 0）
        assertEquals("null", result("VARSIZE", "FLAG,0"))
        assertEquals("null", result("GETNUM", "TALENT,\"普通\""))
        // UNICODE 越界抛
        assertEquals("throw:CodeEE", result("UNICODE", "1114112"))
    }
}
