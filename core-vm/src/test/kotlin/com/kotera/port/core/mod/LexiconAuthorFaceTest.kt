package com.kotera.port.core.mod

import com.kotera.port.core.rand.Sfmt19937
import com.kotera.port.modapi.LexiconEntryDecl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 词库作者面（FAMILY-READY M3 作者面波）测试。
 *
 * 钉五件事：① 按包作用域隔离（同槽名跨包互不可见）；② 抽取语义透传 core 原语
 * （加权不放回 + 抽尽重置）；③ defineCsv 解析（注释/空行/文本含逗号/坏行 fail-closed
 * 附行号）；④ 同槽重复文本 IAE 透传；⑤ evictPrefix 整包清场。
 */
class LexiconAuthorFaceTest {

    private fun registry(seed: Long = 42L): LexiconRegistry = LexiconRegistry(Sfmt19937(seed))

    @Test
    fun `按包作用域隔离 同槽名互不可见`() {
        val shared = registry()
        val pkgA = LexiconApiAdapter(shared, "pkg.a")
        val pkgB = LexiconApiAdapter(shared, "pkg.b")
        pkgA.define("greet", listOf(LexiconEntryDecl("甲包问候", 1)))
        pkgB.define("greet", listOf(LexiconEntryDecl("乙包问候", 1)))

        assertEquals(listOf("甲包问候"), pkgA.entries("greet"))
        assertEquals(listOf("乙包问候"), pkgB.entries("greet"))
        assertEquals("甲包问候", pkgA.pick("greet"))
        assertEquals("乙包问候", pkgB.pick("greet"))
    }

    @Test
    fun `抽取透传原语 轮内不放回 抽尽重置`() {
        val adapter = LexiconApiAdapter(registry(seed = 7L), "pkg.a")
        adapter.define("slot", (1..3).map { LexiconEntryDecl("条目$it", 1) })

        val firstRound = (1..3).map { adapter.pick("slot")!! }
        assertEquals(3, firstRound.toSet().size, "同轮三条两两不同（防重复抽取）")
        assertTrue(adapter.pick("slot") != null, "抽尽整栈重置：第 4 抽仍有条目（跨轮允许重复）")
    }

    @Test
    fun `defineCsv 解析 注释空行与文本含逗号`() {
        val adapter = LexiconApiAdapter(registry(), "pkg.a")
        adapter.defineCsv(
            "talk",
            """
            # 注释行跳过
            2,你好，世界

            3,第二句,带逗号
            """.trimIndent(),
        )

        assertEquals(listOf("你好，世界", "第二句,带逗号"), adapter.entries("talk"))
    }

    @Test
    fun `defineCsv 坏行 fail-closed 附行号`() {
        val adapter = LexiconApiAdapter(registry(), "pkg.a")
        val noComma = assertFailsWith<IllegalArgumentException> {
            adapter.defineCsv("talk", "1你好好")
        }
        assertTrue(noComma.message!!.contains("1"), "错误要点行号，实为：${noComma.message}")
        val notInt = assertFailsWith<IllegalArgumentException> {
            adapter.defineCsv("talk", "x,文本")
        }
        assertTrue(notInt.message!!.contains("weight"), "错误要点 weight，实为：${notInt.message}")
        assertFailsWith<IllegalArgumentException> { adapter.defineCsv("talk", "1,") } // 空 text = 坏行
    }

    @Test
    fun `同槽重复文本 IAE 透传原语口径`() {
        val adapter = LexiconApiAdapter(registry(), "pkg.a")
        adapter.define("slot", listOf(LexiconEntryDecl("同文", 1)))
        assertFailsWith<IllegalArgumentException> {
            adapter.define("slot", listOf(LexiconEntryDecl("同文", 2)))
        }
    }

    @Test
    fun `evictPrefix 整包清场 别的包不受影响`() {
        val shared = registry()
        val pkgA = LexiconApiAdapter(shared, "pkg.a")
        val pkgB = LexiconApiAdapter(shared, "pkg.b")
        pkgA.define("slot", listOf(LexiconEntryDecl("甲", 1)))
        pkgA.define("slot2", listOf(LexiconEntryDecl("甲二", 1)))
        pkgB.define("slot", listOf(LexiconEntryDecl("乙", 1)))

        assertEquals(2, pkgA.evictPackage())
        assertNull(pkgA.pick("slot"))
        assertEquals(emptyList<String>(), pkgA.entries("slot2"))
        assertEquals(listOf("乙"), pkgB.entries("slot"), "清场按包前缀，不误伤他包")
    }

    @Test
    fun `空白槽名拒绝`() {
        val adapter = LexiconApiAdapter(registry(), "pkg.a")
        assertFailsWith<IllegalArgumentException> { adapter.define("  ", listOf(LexiconEntryDecl("x", 1))) }
    }
}
