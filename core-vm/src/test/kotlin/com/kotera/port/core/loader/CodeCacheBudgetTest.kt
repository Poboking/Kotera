package com.kotera.port.core.loader

import com.kotera.port.core.code.ErbcFormat
import com.kotera.port.core.code.ErbcWriter
import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.stmt.ArgInterner
import com.kotera.port.core.stmt.ExpressionArgument
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.InstructionStmt
import com.kotera.port.core.stmt.LineParser
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 统一代码缓存预算协调器（[CodeCacheBudget]）与其接线的定向单测（2026-12-24 根源重构）。
 *
 * 覆盖五条根因面：
 * 1. 五簇缓存共用同一个字节上界与 `HeapReserve` 准入（不再是语句一套、节点表按块一套、interner 无人管）；
 * 2. 停摆迟滞：保留线还不回来就直通，空闲必须回到保留线 + [CodeCacheBudget.RESUME_MARGIN_BYTES] 才恢复，
 *    绝不每 16 KiB 清空一次缓存；
 * 3. `ArgInterner` 代表表与 `StringPool` 去重表：武装后扩容过保留线（不够就整表重置回小表）、
 *    可随堆压完整回收释放，未武装（装载趟）零动作；
 * 4. [RecordSource] 惰性节点表：保留线下不写新块、重武装清旧块不漂账；
 * 5. 端到端惰性 `Program`：完整 `releaseRuntimeCodeCaches` 把规范表与去重串池一起归还。
 */
class CodeCacheBudgetTest {

    private val mib = 1024L * 1024L
    private val blockBytes = BlockRefs.BLOCK_BYTES.toLong()
    private val max512 = 512L * mib
    private val reserve512 = 32L * mib

    // ------------------------------------------------------------------
    // 1. CodeCacheBudget 纯判式
    // ------------------------------------------------------------------

    @Test
    fun unarmed_budget_never_blocks_or_evicts_even_at_zero_free() {
        var evicts = 0
        var internReleases = 0
        val budget = CodeCacheBudget(freeBytes = { 0L }, maxBytes = { max512 })
        budget.configureStatementPool(
            residentBytes = { 999L * mib },
            evictColdBlocks = { evicts++; 0 },
            internResidentBytes = { 999L * mib },
            internReleaseTables = { internReleases++ },
        )
        assertTrue(budget.admitBlock(blockAllocated = false), "未武装装载趟一律放行")
        assertFalse(budget.isArmed)
        budget.onCacheGrown()
        assertEquals(0, evicts, "未武装不触发任何逐出回调")
        assertEquals(0, internReleases)
    }

    @Test
    fun reserve_closed_interval_and_allocated_block_reuse() {
        var free = reserve512 + blockBytes
        val budget = CodeCacheBudget(freeBytes = { free }, maxBytes = { max512 })
        budget.arm(internForms = 1024, internStrings = 1024)
        assertTrue(budget.admitBlock(blockAllocated = false), "free - blockBytes == 保留线（闭区间）放行")

        free -= 1L
        assertFalse(budget.admitBlock(blockAllocated = false), "少一个字节落进保留线，还不回来即拒绝并停摆")
        assertTrue(budget.isSuspended, "还不回来时进入停摆态")
        assertFalse(budget.admitBlock(blockAllocated = false), "停摆态下新块继续直通，不反复触发逐出")
    }

    @Test
    fun pressure_evicts_bounded_blocks_and_intern_tables_then_admits_when_recovered() {
        var free = 10L * mib
        val nodeLimits = ArrayList<Int>()
        var stmtLimit = -1
        var internReleases = 0
        val budget = CodeCacheBudget(freeBytes = { free }, maxBytes = { max512 })
        budget.registerNodeTable(
            CodeCacheBudget.NodeTableHandle(
                residentBytes = { 20L * mib },
                evictColdestBlocks = { limit -> nodeLimits.add(limit); free += 30L * mib; 2 },
            ),
        )
        budget.configureStatementPool(
            residentBytes = { 20L * mib },
            evictColdBlocks = { stmtLimit = it; 0 },
            internResidentBytes = { 0L },
            internReleaseTables = { internReleases++ },
        )
        budget.arm(internForms = 1024, internStrings = 1024)

        assertTrue(budget.admitBlock(blockAllocated = false), "逐出后空闲回到保留线之上必须当场放行、不进停摆")
        assertEquals(listOf(CodeCacheBudget.PRESSURE_NODE_BLOCKS_PER_TABLE), nodeLimits)
        assertEquals(CodeCacheBudget.PRESSURE_STMT_BLOCKS, stmtLimit)
        assertEquals(1, internReleases, "保留线被击穿时 intern 表参与有界回收")
        assertFalse(budget.isSuspended)
    }

    @Test
    fun suspension_hysteresis_requires_resume_margin_above_reserve() {
        var free = 4L * mib
        val budget = CodeCacheBudget(freeBytes = { free }, maxBytes = { max512 })
        budget.arm(internForms = 1024, internStrings = 1024)
        assertFalse(budget.admitBlock(blockAllocated = false))
        assertTrue(budget.isSuspended)

        // 只回到保留线 + 2 MiB（高于保留线但低于迟滞余量）：不得解除停摆反复长缓存。
        free = reserve512 + 2L * mib
        assertFalse(budget.admitBlock(blockAllocated = false), "未达迟滞余量前保持直通")
        assertTrue(budget.isSuspended)

        // 到达保留线 + 8 MiB（闭区间）解除停摆。
        free = reserve512 + CodeCacheBudget.RESUME_MARGIN_BYTES
        assertTrue(budget.admitBlock(blockAllocated = false), "回到保留线+8MiB 后恢复缓存")
        assertFalse(budget.isSuspended)
    }

    @Test
    fun byte_envelope_and_intern_share_trim_oversized_tables() {
        // 构造节点表驻留估算超过总字节上界（512 MiB / 4 = 128 MiB）：上报 144 MiB（超额 16 MiB）。
        var nodeBytes = 144L * mib
        val droppedLimits = ArrayList<Int>()
        var internDropped = 0
        var internBytes = 0L
        val budget = CodeCacheBudget(freeBytes = { 200L * mib }, maxBytes = { max512 })
        budget.registerNodeTable(
            CodeCacheBudget.NodeTableHandle(
                residentBytes = { nodeBytes },
                evictColdestBlocks = { limit ->
                    droppedLimits.add(limit)
                    nodeBytes -= limit * blockBytes
                    limit
                },
            ),
        )
        budget.configureStatementPool(
            residentBytes = { 0L },
            evictColdBlocks = { 0 },
            internResidentBytes = { internBytes },
            internReleaseTables = { internDropped++; internBytes = 0L },
        )
        budget.arm(internForms = 262_144, internStrings = 262_144)

        budget.onCacheGrown()
        // 超额 16 MiB 需 ~1,024 块，但单次有界修剪上限为 MAX_BUDGET_EVICT_BLOCKS(32)：
        // 语句表分一半(16)，节点表分另一半(16)。
        assertEquals(listOf(16), droppedLimits)
        assertEquals(144L * mib - 16 * blockBytes, budget.estimatedResidentBytes())

        // intern 软份额 = (262144*256 + 262144*64) 夹到 [cap/8, cap/4] = 32 MiB；报 40 MiB 稳超。
        internBytes = 40L * mib
        budget.onCacheGrown()
        assertEquals(1, internDropped, "intern 驻留超软份额必须释放规范表")
    }

    @Test
    fun total_byte_cap_is_quarter_heap_clamped() {
        assertEquals(128L * mib, CodeCacheBudget.totalByteCapFor(512L * mib))
        assertEquals(16L * mib, CodeCacheBudget.totalByteCapFor(64L * mib))
        assertEquals(256L * mib, CodeCacheBudget.totalByteCapFor(4096L * mib))
        assertEquals(16L * mib, CodeCacheBudget.totalByteCapFor(0L))
    }

    // ------------------------------------------------------------------
    // 2. ArgInterner / StringPool 扩容准入与堆压释放
    // ------------------------------------------------------------------

    private fun distinctStatements(n: Int): List<InstructionStmt> =
        List(n) { i ->
            InstructionStmt(FunctionCode.PRINT, ExpressionArgument(IntLiteral(i.toLong())), i, "print $i")
        }

    @Test
    fun arg_interner_release_is_noop_when_unarmed_and_clears_tables_when_armed() {
        val interner = ArgInterner()
        interner.internOne(InstructionStmt(FunctionCode.PRINT, ExpressionArgument(IntLiteral(42)), 1, "p"))
        interner.strings.intern("shared-label")
        val formsBefore = interner.formCount
        assertTrue(formsBefore > 0)

        assertFalse(interner.releaseRuntimeTables(), "未武装（装载趟）禁止释放规范表")
        assertEquals(formsBefore, interner.formCount)

        interner.armRuntimeBudget(Int.MAX_VALUE)
        assertTrue(interner.releaseRuntimeTables(), "武装后堆压释放必须生效")
        assertEquals(0, interner.formCount)
        assertEquals(0, interner.strings.distinct)
    }

    @Test
    fun arg_interner_grow_respects_reserve_and_resets_table_instead() {
        val highFree = ArgInterner(freeBytes = { 128L * mib }, maxBytes = { max512 })
        highFree.armRuntimeBudget(Int.MAX_VALUE)
        highFree.run(distinctStatements(2_200))
        assertEquals(0, highFree.runtimeFormResets, "余量充足时正常扩容，不应重置表")
        assertTrue(highFree.formCount > 2_000, "余量充足时 2200 条不同形态都应入表，实际 ${highFree.formCount}")

        val lowFree = ArgInterner(freeBytes = { 30L * mib }, maxBytes = { max512 })
        lowFree.armRuntimeBudget(Int.MAX_VALUE)
        lowFree.run(distinctStatements(2_200))
        assertTrue(lowFree.runtimeFormResets > 0, "保留线以下扩容必须改为整表重置，而不是硬分翻倍数组")
        assertTrue(lowFree.formCount < 2048, "整表重置后规模应回落到小表以内，实际 ${lowFree.formCount}")
    }

    @Test
    fun string_pool_can_grow_hook_and_release_only_after_arm() {
        val pool = StringPool()
        pool.canGrowAtRuntime = { false }
        pool.armRuntimeDistinctBudget(Int.MAX_VALUE)
        for (i in 0 until 3_000) pool.intern("str-$i")
        assertTrue(pool.runtimeDistinctResets > 0, "canGrowAtRuntime=false 时扩容应改为整表重置")
        assertTrue(pool.distinct < 2731, "重置后桶表仍应保持小容量，实际 distinct=${pool.distinct}")

        assertTrue(pool.releaseRuntimeTable())
        assertEquals(0, pool.distinct)

        val unarmed = StringPool()
        unarmed.intern("keep")
        assertFalse(unarmed.releaseRuntimeTable(), "未武装 StringPool 的堆压释放必须零动作")
        assertEquals(1, unarmed.distinct)
    }

    // ------------------------------------------------------------------
    // 3. RecordSource 惰性节点表真接线
    // ------------------------------------------------------------------

    private class LazyNodesFixture(nodes: Int, freeInit: Long, max: Long) : AutoCloseable {
        val file = Files.createTempFile("erbc-code-budget", ".erbc")
        val mapped: MappedErbc
        val window: SectionWindow
        val source: RecordSource
        val budget: CodeCacheBudget
        var free: Long = freeInit

        init {
            val program = LineParser().let { parser ->
                val stmts = listOf(parser.parseCodeLine("PRINTFORM 1", 1))
                val compiler = ErbProgramCompiler()
                compiler.compileFunction(FuncSig("MAIN", 0), stmts)
                compiler.build("MAIN")
            }
            val head = ErbcWriter.encode(program)
            val recordBytes = 17
            val base = head.size
            val body = ByteArray(nodes * recordBytes)
            for (i in 0 until nodes) {
                val off = i * recordBytes
                body[off] = ErbcFormat.ExprTag.INT_LITERAL.toByte()
                val v = (1000L + i)
                for (k in 0 until 8) body[off + 1 + k] = ((v ushr (8 * k)) and 0xFF).toByte()
                for (k in 0 until 4) body[off + 9 + k] = ((i ushr (8 * k)) and 0xFF).toByte()
                val col = 7
                for (k in 0 until 4) body[off + 13 + k] = ((col ushr (8 * k)) and 0xFF).toByte()
            }
            Files.write(file, head + body)
            mapped = MappedErbc.open(file)
            window = SectionWindow(mapped, 0, mapped.byteSize)
            val strings = StreamStringTable(window, 0, intArrayOf(0, 0))
            source = RecordSource(strings = strings, nodeCount = nodes)
            val offsets = IntArray(nodes) { base + it * recordBytes }
            source.enableLazyNodes(window, NodeOffsets.of(offsets), mapped.byteSize)

            budget = CodeCacheBudget(freeBytes = { free }, maxBytes = { max })
            source.attachCodeCacheBudget(budget)
            source.armRuntimeNodeBudget(1 shl 19)
            budget.arm(internForms = 1024, internStrings = 1024)
        }

        override fun close() {
            runCatching { mapped.close() }
            runCatching { Files.deleteIfExists(file) }
        }
    }

    @Test
    fun record_source_bypasses_node_cache_below_reserve_and_resumes_above_margin() {
        LazyNodesFixture(nodes = 2, freeInit = 4L * mib, max = max512).use { f ->
            val node = f.source.nodeAt(0)
            assertTrue(node is IntLiteral)
            assertEquals(1000L, node.value)
            assertEquals(0, f.source.cachedNodeBlocks(), "保留线以下不得分配节点块背衬")
            assertEquals(0, f.source.liveNodeBlocks(), "直通条目不计入 liveBlocks")

            // 高于保留线但低于迟滞余量：仍保持直通。
            f.free = 34L * mib
            assertEquals(1000L, (f.source.nodeAt(0) as IntLiteral).value)
            assertEquals(0, f.source.cachedNodeBlocks())

            f.free = 48L * mib
            assertEquals(1000L, (f.source.nodeAt(0) as IntLiteral).value)
            assertEquals(1, f.source.cachedNodeBlocks(), "余量恢复到迟滞线以上后缓存恢复")
            assertEquals(1, f.source.liveNodeBlocks())
        }
    }

    @Test
    fun rearming_node_budget_clears_old_blocks_so_counts_never_drift() {
        LazyNodesFixture(nodes = 4, freeInit = 200L * mib, max = max512).use { f ->
            f.source.nodeAt(0)
            f.source.nodeAt(1)
            assertEquals(1, f.source.cachedNodeBlocks())
            assertEquals(1, f.source.liveNodeBlocks())

            // 模拟宿主 applyRuntimeCacheTier 二次武装：旧块清空、计数归零，不留幽灵块。
            f.source.armRuntimeNodeBudget(1 shl 19)
            assertEquals(0, f.source.cachedNodeBlocks())
            assertEquals(0, f.source.liveNodeBlocks())

            f.source.nodeAt(2)
            assertEquals(1, f.source.cachedNodeBlocks())
            assertEquals(1, f.source.liveNodeBlocks())
            assertTrue(f.budget.estimatedResidentBytes() > 0L)
        }
    }

    // ------------------------------------------------------------------
    // 4. 端到端：惰性 Program 完整堆压回收连带清 interner 与串池表
    // ------------------------------------------------------------------

    @Test
    fun lazy_program_full_release_clears_interner_and_string_tables() {
        val parser = LineParser()
        val lines = (0 until 60).map { i -> "RESULT = ${i + 1}" }
        val stmts = lines.mapIndexed { i, text -> parser.parseCodeLine(text, i + 1) }
        val compiler = ErbProgramCompiler()
        compiler.compileFunction(FuncSig("MAIN", 0), stmts)
        val erbc = ErbcWriter.encode(compiler.build("MAIN"))
        val file = Files.createTempFile("lazy-budget-program", ".erbc")
        Files.write(file, erbc)
        try {
            val p = ProgramLoader.loadMapped(file)
            p.setRuntimeInternForDiag(true)
            val before = ArrayList<String>()
            for (i in 0 until p.statementCount) {
                p.statement(i)
                before.add(p.statement(i).toString())
            }
            val c1 = p.codeCacheCensus!!
            assertTrue(c1.internForms > 0, "开启运行期 interning 后规范表应有代表形态，实际 ${c1.internForms}")

            p.releaseRuntimeCodeCaches(1)
            val c2 = p.codeCacheCensus!!
            assertEquals(0, c2.internForms, "完整堆压回收必须把规范代表表一并归还（旧实现只清语句/节点块）")
            assertEquals(0, c2.internStrings, "完整堆压回收必须把内建去重串池一并归还")
            assertEquals(0, c2.nodeBlocks, "节点表缓存块应清空")

            // 归还后重新物化：值与结构完全一致（去重表清空只损失跨代合并，不改语义）。
            p.setRuntimeInternForDiag(false)
            for (i in 0 until p.statementCount) {
                assertEquals(before[i], p.statement(i).toString())
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
