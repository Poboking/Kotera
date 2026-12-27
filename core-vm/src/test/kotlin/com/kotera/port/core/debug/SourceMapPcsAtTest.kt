package com.kotera.port.core.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SourceMap.pcsAt]（DEBUG-API v1 第 4 项）：位置 → pc 的反查。
 *
 * 与 `vmdbg` 的 `srcmap` 用例同一张夹具口径（内存构造），只钉三件本条新增的事：
 * ① 归一化（相对路径 + 分隔符 + 大小写）；② 文件隔离（同名行号不串文件）；
 * ③ 未命中 = 空数组而不是抛/猜。
 */
class SourceMapPcsAtTest {

    /** 两个函数两个文件；行号表 0..5 = 10,11,12,20,20,21（0 基）。 */
    private fun map(): SourceMap = SourceMap.build(
        functionNames = listOf("MAIN", "SUB"),
        entryPcs = listOf(0, 3),
        instructionCount = 6,
        positions = listOf("ERB/main.ERB:11", "ERB/sub/sub.ERB:21"),
        lineOf = { pc -> intArrayOf(10, 11, 12, 20, 20, 21)[pc] },
    )

    @Test
    fun `反查同一行的全部 pc`() {
        val map = map()
        assertEquals(listOf(1), map.pcsAt("ERB/main.ERB", 11).toList())
        assertEquals(listOf(3, 4), map.pcsAt("ERB/sub/sub.ERB", 20).toList(), "同一行两条指令都要给")
        // 与 at() 互证：反查回来的 pc 归属必须与原方向一致
        for (pc in map.pcsAt("ERB/main.ERB", 11)) {
            assertEquals("ERB/main.ERB", map.at(pc).file)
            assertEquals(11, map.at(pc).line0)
        }
    }

    @Test
    fun `路径归一化 大小写与分隔符都不敏感`() {
        val map = map()
        assertEquals(listOf(1), map.pcsAt("./erb/MAIN.erb", 11).toList())
        assertEquals(listOf(1), map.pcsAt("erb\\main.ERB", 11).toList())
        assertEquals(listOf(1), map.pcsAt("  ERB/MAIN.ERB  ", 11).toList())
    }

    @Test
    fun `文件隔离 未命中返回空数组`() {
        val map = map()
        assertTrue(map.pcsAt("ERB/main.ERB", 20).isEmpty(), "行号属于别的文件 ⇒ 空")
        assertTrue(map.pcsAt("ERB/none.ERB", 11).isEmpty(), "未知文件 ⇒ 空")
        assertTrue(map.pcsAt("ERB/main.ERB", -1).isEmpty(), "负行号 ⇒ 空，不抛")
        assertTrue(map.pcsAt("ERB/main.ERB", 999).isEmpty())
    }

    @Test
    fun `合成标记与不可拆 position 不进反查表`() {
        val map = SourceMap.build(
            functionNames = listOf("EV", "BAD"),
            entryPcs = listOf(0, 2),
            instructionCount = 4,
            positions = listOf("·event-entry·", "no-colon-here"),
            lineOf = { it },
        )
        assertTrue(map.pcsAt("·event-entry·", 1).isEmpty())
        assertTrue(map.pcsAt("no-colon-here", 2).isEmpty())
        // 但 at() 仍能归属到函数（合成标记不当真实文件，文件列为原文）
        assertEquals(PositionKind.SYNTHETIC, map.at(1).positionKind)
        assertEquals("·event-entry·", map.at(1).file, "合成标记原样作为文件列（宿主自己掩码）")
        assertEquals(1, map.at(1).line0, "行号照旧来自逐 pc 行号表")
    }
}
