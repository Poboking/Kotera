package com.kotera.port.core.code

import com.kotera.port.core.expr.Expr
import com.kotera.port.core.stmt.ArgInterner
import com.kotera.port.core.stmt.Statement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * 组合池（`basePool` 形态）必须把**运行期缓存三件套**递归到 base 段。
 *
 * 现场：补丁/模组装载链把 base 段与补丁段并成一个组合池交给新 `Program`
 * （`ProgramOverlay.compositePool` / `ModuleLinker`），续段全是堆内即时条目、没有惰性池，
 * 真正的缓存（语句条目表 / 节点表 / 规范表）全在 base 段。三条入口（武装 / 堆压回收 / census）
 * 若只问续段：
 * - `GameHost.releaseCodeCachesIfHeapHigh` 恒拿到 NONE —— 512 MiB 挡位下该还的一块都没还，
 *   而宿主照旧拨冷却钟，等于静默失效；
 * - `armRuntimeCodeCacheBudgets` 空转，装载收尾若在 overlay 之后调就再也接不上界；
 * - `LiveSetCensus` 的代码缓存段恒 null，OOM 报告看不见这簇。
 */
class OverlayPoolRuntimeCacheTest {
    @Test
    fun `组合池 武装 回收 读数 三条都必须递归到 base 段`() {
        val stub = StubLazyStatements(total = 8)
        val base = ConstantPool().also { it.attachLazyStatementPool(stub) }
        val cont = ConstantPool(statementBase = 8, basePool = base)

        cont.armRuntimeCodeCacheBudgets(
            stmtEntries = 1 shl 6,
            nodeEntries = 1 shl 6,
            internForms = 1 shl 4,
            internStrings = 1 shl 4,
        )
        assertEquals(1, stub.armCalls, "武装必须穿透组合池落到 base 的惰性池")

        val released = cont.releaseRuntimeCodeCaches()
        assertEquals(2, released.statementBlocks, "语句条目块读数必须来自 base 段")
        assertEquals(3, released.nodeBlocks, "节点块读数必须来自 base 段（语句表 3；本替身没有表达式池）")
        assertEquals(96, released.statementEntries)

        val census = assertNotNull(cont.codeCacheCensus, "组合池自己空 ⇒ 必须并上 base 的读数")
        assertEquals(2, census.stmtBlocks)
        assertEquals(10, census.internForms)
        assertEquals(3, census.nodeBlocks, "base 段自身的节点块（表达式池在 Program 层另并）")
        assertEquals(-1, census.stmtPinOverflow, "-1 是「无读数」哨兵，不得被加法污染成别的数")
    }

    /** 只记读数、不物化的惰性语句池替身：本用例只走三条递归入口。 */
    private class StubLazyStatements(private val total: Int) : LazyStatementPool {
        var armCalls: Int = 0
        override val totalCount: Int get() = total
        override val materializedCount: Int get() = 0
        override fun statementAt(index: Int): Statement = error("本用例不物化语句：$index")
        override fun releaseRaws() = Unit
        override fun seedInterning(roots: List<Expr?>): ArgInterner.Stats = error("本用例不去重")
        override fun buildFlatStatementsRange(from: Int, until: Int): FlatStatements =
            error("本用例不建片")
        override fun scanStatementHeaders(visit: (codeName: String, line: Int) -> Unit) = Unit
        override fun armRuntimeBudgets(
            stmtEntries: Int,
            nodeEntries: Int,
            internForms: Int,
            internStrings: Int,
        ) {
            armCalls++
        }
        override val runtimeCacheRelease: RuntimeCodeRelease
            get() = RuntimeCodeRelease(statementBlocks = 2, nodeBlocks = 3, statementEntries = 96)
        override val codeCacheCensus: CodeCacheCensus
            get() = CodeCacheCensus(
                nodeBlocks = 3,
                nodeEvictions = 1,
                internForms = 10,
                internStrings = 20,
                stmtBlocks = 2,
                stmtEvictions = 1,
                stmtPins = 4,
                stmtPinOverflow = -1,
            )
    }
}
