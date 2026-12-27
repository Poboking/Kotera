package com.kotera.port.core.mod

import com.kotera.port.core.diag.DiagnosticDomain
import com.kotera.port.core.diag.DiagnosticOutcome
import com.kotera.port.core.diag.RuntimeDiagnostics
import com.kotera.port.core.patch.DeclaredHook
import com.kotera.port.core.patch.DeclaredJob
import com.kotera.port.core.patch.DeclaredPhase
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase
import com.kotera.port.core.patch.JobDeclaration
import com.kotera.port.core.patch.PhaseDeclaration
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.ActionCandidate
import com.kotera.port.modapi.ActionSelectionContext
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.EventBucket
import com.kotera.port.modapi.EventResult
import com.kotera.port.modapi.GameTime
import com.kotera.port.modapi.HookResult
import com.kotera.port.modapi.ModValue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.kotera.port.modapi.HookPhase as ModHookPhase

/**
 * 派发公共层（[ModDispatchRunner] / [DispatchDepthGuard]）与四条管线接入的契约闸（Wave 2C）。
 *
 * 钉住四件事：
 * 1. 深度守卫越界抛 [DispatchDepthExceededException]、[DispatchDepthGuard.enter] 的 onExceeded
 *    只触发一次、异常展开时 finally 必归还深度（后续派发不中毒）；
 * 2. [ModDispatchRunner.runMeasured] 在预算与耗时账本都为空时完全零开销（不读时钟、不建作用域）；
 * 3. hook / decision / phase / job 的预算与账本键空间逐字不变（`hook.<targetKey>.<PHASE>` 与
 *    `<targetKey>.<PHASE>`、`decision.provider.<domain>` 等），慢诊断落各自诊断域；
 * 4. 深度越界**不当作「处理器抛错」吞掉**：异常抛给调用方；事件面则记一条 HANDLER_THREW 后继续
 *    跑后续处理器（既有日志行与 CONTINUE 语义不变）。
 *
 * 本车是功能新增（不是 bug 修复），根因层断言不适用 AGENTS §3.1。
 */
class ModDispatchRunnerTest {

    /** 共享假时钟：处理器体推进 100ns，供预算与账本在同一块里同时观测。 */
    private class FakeClock {
        var now: Long = 0L

        fun tick() {
            now += 100L
        }
    }

    private fun hookDecl(
        pkg: String = "pkg.a",
        target: String = "COM300",
        phase: HookPhase = HookPhase.PREFIX,
    ): DeclaredHook = DeclaredHook(pkg, HookDeclaration(targetKey = target, phase = phase))

    private fun phaseDecl(pkg: String, name: String): DeclaredPhase =
        DeclaredPhase(pkg, PhaseDeclaration(name, 0))

    private fun jobDecl(pkg: String, jobId: String, firstDay: Long, everyDays: Long?): DeclaredJob =
        DeclaredJob(pkg, JobDeclaration(jobId, "DAY_END", firstDay, everyDays, 0))

    private fun candidate(key: String = "k", pkg: String = "pkg.a"): ActionCandidate = ActionCandidate(
        providerPackage = pkg,
        candidateKey = key,
        actor = EntityId(1L),
        priority = 0,
        weight = 1,
        constraints = emptyList(),
        cooldownKey = null,
        cooldownDays = null,
        perDay = null,
        perActorPerDay = null,
        reservationClaims = emptyList(),
        handlerKey = key,
        payloadRef = null,
    )

    private fun ctx(domain: String = "ACTION"): ActionSelectionContext = ActionSelectionContext(
        domain = domain,
        time = GameTime(10L, "DAY_START"),
        actor = null,
        metadata = emptyMap(),
    )

    private fun budgetFor(
        clock: FakeClock,
        diagnostics: RuntimeDiagnostics,
    ): ModHandlerBudget = ModHandlerBudget(clock = { clock.now }, thresholdNanos = 5L, diagnostics = diagnostics)

    // ------------------------------------------------------------ 深度守卫单体

    @Test
    fun `深度守卫越界抛专用异常且展开时归还深度`() {
        val guard = DispatchDepthGuard(maxDepth = 2, domainName = "unit")
        assertEquals(0, guard.depth, "新守卫深度从 0 起")

        var exceeded = 0
        fun descend(level: Int): Int = guard.enter({ exceeded++; throw guard.exceeded() }) {
            if (level == 0) 1 else descend(level - 1)
        }
        val thrown = assertThrows<DispatchDepthExceededException> { descend(2) }

        assertEquals(1, exceeded, "只有真正越界的那一层触发 onExceeded")
        assertEquals("unit", thrown.domain)
        assertEquals(2, thrown.maxDepth)
        assertTrue(thrown is IllegalStateException, "越界异常是 IllegalStateException 子类")
        assertEquals(0, guard.depth, "异常展开后 finally 必须把深度归还")
    }

    @Test
    fun `深度守卫拒收非正上限`() {
        assertThrows<IllegalArgumentException> { DispatchDepthGuard(maxDepth = 0, domainName = "unit") }
        assertThrows<IllegalArgumentException> { DispatchDepthGuard(maxDepth = -1, domainName = "unit") }
    }

    // ------------------------------------------------------------ runMeasured

    @Test
    fun `runMeasured双空时零时钟读且不记账`() {
        val clock = FakeClock()
        var reads = 0
        val diagnostics = RuntimeDiagnostics()
        val budget = ModHandlerBudget(clock = { reads++; clock.now }, thresholdNanos = 5L, diagnostics = diagnostics)
        val ledger = ModTimingLedger(clock = { reads++; clock.now })

        val value = ModDispatchRunner.runMeasured(
            packageId = "pkg.a",
            domain = DiagnosticDomain.HOOK,
            operation = "COM300.PREFIX",
            metrics = ModDispatchRunner.metrics(null, null),
        ) {
            clock.tick()
            7L
        }

        assertEquals(7L, value)
        assertEquals(0, reads, "预算与账本都为空时不得读时钟（完全零开销）")
        assertTrue(diagnostics.snapshot().isEmpty(), "不得写诊断")
        assertTrue(ledger.snapshot().isEmpty(), "不得记账")
        assertEquals(0L, budget.slowCount("pkg.a"), "未使用的预算不累计")
    }

    @Test
    fun `runMeasured只装预算时只记慢诊断`() {
        val clock = FakeClock()
        val diagnostics = RuntimeDiagnostics()
        val budget = budgetFor(clock, diagnostics)
        val ledger = ModTimingLedger()

        val value = ModDispatchRunner.runMeasured(
            packageId = "pkg.a",
            domain = DiagnosticDomain.HOOK,
            operation = "COM300.PREFIX",
            metrics = ModDispatchRunner.metrics(budget, null),
        ) {
            clock.tick()
            7L
        }

        assertEquals(7L, value)
        val record = diagnostics.snapshot().single()
        assertEquals(DiagnosticDomain.HOOK, record.domain)
        assertEquals("COM300.PREFIX", record.key, "预算键空间是操作名，不带域前缀")
        assertEquals("pkg.a", record.packageId)
        assertEquals(DiagnosticOutcome.OK, record.outcome)
        assertEquals(ModHandlerBudget.REASON_SLOW, record.reasonCode)
        assertEquals(1L, budget.slowCount("pkg.a"))
        assertTrue(ledger.snapshot().isEmpty(), "只装预算不得记账")
    }

    @Test
    fun `runMeasured只装账本时只记账`() {
        val clock = FakeClock()
        val diagnostics = RuntimeDiagnostics()
        val ledger = ModTimingLedger(clock = { clock.now })

        val value = ModDispatchRunner.runMeasured(
            packageId = "pkg.a",
            domain = DiagnosticDomain.HOOK,
            operation = "COM300.PREFIX",
            metrics = ModDispatchRunner.metrics(null, ledger),
        ) {
            clock.tick()
            7L
        }

        assertEquals(7L, value)
        val sample = ledger.forPackage("pkg.a").single()
        assertEquals("hook.COM300.PREFIX", sample.scope, "账本作用域必须与既有逐字相同")
        assertEquals(1L, sample.count)
        assertEquals(100L, sample.totalNanos)
        assertTrue(diagnostics.snapshot().isEmpty(), "只装账本不得写诊断")
    }

    @Test
    fun `runMeasured两者都装时预算在外账本在内`() {
        val clock = FakeClock()
        val diagnostics = RuntimeDiagnostics()
        val budget = budgetFor(clock, diagnostics)
        val ledger = ModTimingLedger(clock = { clock.now })

        ModDispatchRunner.runMeasured(
            packageId = "pkg.a",
            domain = DiagnosticDomain.JOB,
            operation = "job1",
            metrics = ModDispatchRunner.metrics(budget, ledger),
        ) {
            clock.tick()
        }

        assertEquals("job1", diagnostics.snapshot().single().key)
        assertEquals("job.job1", ledger.forPackage("pkg.a").single().scope)
        assertEquals(1L, budget.slowCount("pkg.a"))
    }

    // ------------------------------------------------------------ hook

    @Test
    fun `hook递归越界记DEPTH_EXCEEDED并把异常抛给调用方`() {
        val diagnostics = RuntimeDiagnostics()
        val pipeline = HookPipeline.of(
            listOf(hookDecl()),
            diagnostics = diagnostics,
            maxDepth = 3,
        )
        var recurse = true
        pipeline.bind("COM300", ModHookPhase.PREFIX, "pkg.a") {
            if (recurse) {
                pipeline.dispatch("COM300", emptyArray()) { ModValue.of(1L) }
            }
            HookResult.Continue
        }

        val thrown = assertThrows<DispatchDepthExceededException> {
            pipeline.dispatch("COM300", emptyArray()) { ModValue.of(1L) }
        }

        assertEquals("hook", thrown.domain)
        assertEquals(3, thrown.maxDepth)
        val record = diagnostics.snapshot().single()
        assertEquals(DiagnosticDomain.HOOK, record.domain)
        assertEquals(DiagnosticOutcome.FAILED, record.outcome)
        assertEquals(DispatchDepthGuard.REASON_DEPTH_EXCEEDED, record.reasonCode)
        assertEquals("COM300", record.key)
        assertTrue(record.detail.orEmpty().contains("maxDepth=3"), "detail 带深度读数：${record.detail}")

        recurse = false
        val outcome = pipeline.dispatch("COM300", emptyArray()) { ModValue.of(2L) }
        assertTrue(outcome.originalRan, "越界后深度必须已归还，后续派发照常跑原函数")
        assertEquals(ModValue.of(2L), outcome.returnValue)
        assertTrue(outcome.failures.isEmpty(), "深度越界不得留失败条目（不是普通处理器抛错）")
        assertTrue(pipeline.hasHooks("COM300"), "深度越界不得撤销槽位")
    }

    @Test
    fun `hook普通异常仍按失败隔离处理`() {
        val pipeline = HookPipeline.of(listOf(hookDecl()))
        pipeline.bind("COM300", ModHookPhase.PREFIX, "pkg.a") { error("boom") }

        val outcome = pipeline.dispatch("COM300", emptyArray()) { ModValue.of(3L) }

        assertEquals(1, outcome.failures.size, "普通异常仍在既有隔离里收敛")
        assertEquals("pkg.a", outcome.failures.single().packageId)
        assertEquals(ModValue.of(3L), outcome.returnValue)
        assertTrue(outcome.originalRan)
    }

    // ------------------------------------------------------------ decision

    @Test
    fun `decision回调走预算与账本且键空间正确`() {
        val clock = FakeClock()
        val diagnostics = RuntimeDiagnostics()
        val budget = budgetFor(clock, diagnostics)
        val ledger = ModTimingLedger(clock = { clock.now })
        val pipeline = DecisionPipeline.of(listOf("pkg.a"), decisionSeed = 1L, diagnostics = diagnostics)
        pipeline.handlerBudget = budget
        pipeline.timing = ledger
        val api = pipeline.actionApi("pkg.a")
        api.provide("ACTION") {
            clock.tick()
            listOf(candidate())
        }
        api.on("k") { clock.tick() }

        val report = pipeline.run(ctx())

        assertEquals(ActionExecutionOutcome.COMPLETED, report.outcome)
        val records = diagnostics.snapshot().filter { it.reasonCode == ModHandlerBudget.REASON_SLOW }
        assertEquals(
            setOf("provider.ACTION", "handler.k"),
            records.map { it.key }.toSet(),
            "只数回调预算的慢诊断；决策自身的结论记录不算回调预算",
        )
        assertTrue(records.all { it.domain == DiagnosticDomain.DECISION }, "决策回调诊断落 DECISION 域")
        assertEquals(
            setOf("decision.provider.ACTION", "decision.handler.k"),
            ledger.forPackage("pkg.a").map { it.scope }.toSet(),
            "账本作用域与既有逐字相同",
        )
    }

    @Test
    fun `decision递归越界抛专用异常并记DEPTH_EXCEEDED`() {
        val diagnostics = RuntimeDiagnostics()
        val pipeline = DecisionPipeline.of(listOf("pkg.a"), decisionSeed = 2L, diagnostics = diagnostics)
        pipeline.actionApi("pkg.a").provide("ACTION") {
            pipeline.run(ctx())
            listOf(candidate())
        }

        val thrown = assertThrows<DispatchDepthExceededException> { pipeline.run(ctx()) }

        assertEquals("decision", thrown.domain)
        assertEquals(DispatchDepthGuard.DEFAULT_MAX_DEPTH, thrown.maxDepth)
        val record = diagnostics.snapshot().last()
        assertEquals(DiagnosticDomain.DECISION, record.domain)
        assertEquals(DiagnosticOutcome.FAILED, record.outcome)
        assertEquals(DispatchDepthGuard.REASON_DEPTH_EXCEEDED, record.reasonCode)
        assertEquals("ACTION", record.key)
    }

    // ------------------------------------------------------------ phase / job

    @Test
    fun `phase回调走预算与账本且键空间正确`() {
        val clock = FakeClock()
        val diagnostics = RuntimeDiagnostics()
        val budget = budgetFor(clock, diagnostics)
        val ledger = ModTimingLedger(clock = { clock.now })
        val registry = PhaseRegistry.of(
            listOf(phaseDecl("pkg.a", "FAMILY_TICK")),
            packageOrder = listOf("pkg.a"),
            diagnostics = diagnostics,
        )
        registry.handlerBudget = budget
        registry.timing = ledger
        registry.subscribe("FAMILY_TICK", "pkg.a") { clock.tick() }

        val report = registry.dispatch(GameTime(3L, "FAMILY_TICK"))

        assertEquals(1, report.fired)
        assertTrue(report.failures.isEmpty())
        val record = diagnostics.snapshot().single { it.reasonCode == ModHandlerBudget.REASON_SLOW }
        assertEquals(DiagnosticDomain.PHASE, record.domain)
        assertEquals("FAMILY_TICK", record.key)
        assertEquals("pkg.a", record.packageId)
        assertEquals("phase.FAMILY_TICK", ledger.forPackage("pkg.a").single().scope)
    }

    @Test
    fun `phase递归越界抛专用异常并记DEPTH_EXCEEDED`() {
        val diagnostics = RuntimeDiagnostics()
        val registry = PhaseRegistry.of(
            listOf(phaseDecl("pkg.a", "FAMILY_TICK")),
            packageOrder = listOf("pkg.a"),
            diagnostics = diagnostics,
        )
        registry.subscribe("FAMILY_TICK", "pkg.a") {
            registry.dispatch(GameTime(3L, "FAMILY_TICK"))
        }

        val thrown = assertThrows<DispatchDepthExceededException> {
            registry.dispatch(GameTime(3L, "FAMILY_TICK"))
        }

        assertEquals("phase", thrown.domain)
        val record = diagnostics.snapshot().single()
        assertEquals(DiagnosticDomain.PHASE, record.domain)
        assertEquals(DiagnosticOutcome.FAILED, record.outcome)
        assertEquals(DispatchDepthGuard.REASON_DEPTH_EXCEEDED, record.reasonCode)
        assertEquals("FAMILY_TICK", record.key)
    }

    @Test
    fun `job回调走预算与账本且键空间正确`() {
        val clock = FakeClock()
        val diagnostics = RuntimeDiagnostics()
        val budget = budgetFor(clock, diagnostics)
        val ledger = ModTimingLedger(clock = { clock.now })
        val scheduler = JobScheduler.of(
            listOf(jobDecl("pkg.a", "j1", firstDay = 10L, everyDays = null)),
            diagnostics = diagnostics,
        )
        scheduler.handlerBudget = budget
        scheduler.timing = ledger
        scheduler.bind("pkg.a", "j1") { clock.tick() }

        val report = scheduler.runDue(GameTime(10L, "DAY_END"))

        assertEquals(1, report.fired.size)
        assertTrue(report.failures.isEmpty())
        val record = diagnostics.snapshot().single { it.reasonCode == ModHandlerBudget.REASON_SLOW }
        assertEquals(DiagnosticDomain.JOB, record.domain)
        assertEquals("j1", record.key)
        assertEquals("pkg.a", record.packageId)
        assertEquals("job.j1", ledger.forPackage("pkg.a").single().scope)
    }

    @Test
    fun `job递归越界抛专用异常并记DEPTH_EXCEEDED`() {
        val diagnostics = RuntimeDiagnostics()
        val scheduler = JobScheduler.of(
            listOf(jobDecl("pkg.a", "j9", firstDay = 0L, everyDays = 1L)),
            diagnostics = diagnostics,
        )
        var day = 10L
        scheduler.bind("pkg.a", "j9") {
            day += 1L
            scheduler.runDue(GameTime(day, "DAY_END"))
        }

        val thrown = assertThrows<DispatchDepthExceededException> {
            scheduler.runDue(GameTime(10L, "DAY_END"))
        }

        assertEquals("job", thrown.domain)
        val record = diagnostics.snapshot().single()
        assertEquals(DiagnosticDomain.JOB, record.domain)
        assertEquals(DiagnosticOutcome.FAILED, record.outcome)
        assertEquals(DispatchDepthGuard.REASON_DEPTH_EXCEEDED, record.reasonCode)
        assertEquals("runDue", record.key)
    }

    // ------------------------------------------------------------ event

    @Test
    fun `event处理器异常记HANDLER_THREW且后续处理器继续`() {
        val diagnostics = RuntimeDiagnostics()
        val store = VariableStore()
        val registry = EventDispatchRegistry()
        registry.register("EVT", EventBucket.NORMAL, "modE") { error("boom") }
        var later = 0
        registry.register("EVT", EventBucket.NORMAL, "modF") {
            later++
            EventResult.CONTINUE
        }
        val logs = mutableListOf<String>()
        ModEventWiring.install(store, registry, { line -> logs += line }, null, null, diagnostics)

        ModEventWiring.runBucket(store, "EVT", EventBucket.NORMAL.ordinal)

        assertEquals(1, later, "前一个处理器抛错不得挡住后续处理器")
        val record = diagnostics.snapshot().single()
        assertEquals(DiagnosticDomain.EVENT, record.domain)
        assertEquals(DiagnosticOutcome.FAILED, record.outcome)
        assertEquals("HANDLER_THREW", record.reasonCode)
        assertEquals("EVT.NORMAL", record.key)
        assertEquals("modE", record.packageId)
        assertTrue(record.detail.orEmpty().contains("IllegalStateException"), "detail 带异常类型：${record.detail}")
        assertTrue(logs.single().startsWith("[modE][WARN]"), "既有日志行原样保留：${logs.single()}")
    }

    @Test
    fun `event未装诊断时只落日志不抛错`() {
        val store = VariableStore()
        val registry = EventDispatchRegistry()
        registry.register("EVT", EventBucket.PRI, "modE") { error("boom") }
        var later = 0
        registry.register("EVT", EventBucket.PRI, "modF") {
            later++
            EventResult.CONTINUE
        }
        val logs = mutableListOf<String>()
        ModEventWiring.install(store, registry, { line -> logs += line })

        ModEventWiring.runBucket(store, "EVT", EventBucket.PRI.ordinal)

        assertEquals(1, later)
        assertEquals(1, logs.size)
        assertTrue(logs.single().startsWith("[modE][WARN]"))
    }
}
