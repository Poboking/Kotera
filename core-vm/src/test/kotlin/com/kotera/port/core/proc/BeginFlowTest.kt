package com.kotera.port.core.proc

import com.kotera.port.core.err.CodeEE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 可执行状态机：TITLE→FIRST、TRAIN 的缺失分支、脚本 BEGIN 的重入、SHOP 自动存档链、
 * Normal 的失败返回、以及每步阻塞点五元组。
 *
 * 每条断言的 C# 依据见 [SystemStateGraph] 的节点 evidence。
 */
class BeginFlowTest {

    // ------------------------------------------------------------------
    // 假体
    // ------------------------------------------------------------------

    private class FakeCalls : BeginCallPort {
        val functions = HashSet<String>()
        val events = HashSet<String>()
        val called = ArrayList<String>()

        var resultValue: Long = 0L
        var systemResultValue: Long = 0L
        var nextComValue: Long = -1L
        var selectComValue: Long = 7L
        var ct: Boolean = false
        var pending: BeginType? = null
        var trainCount: Int = 0
        val trainNames = HashMap<Int, String>()
        var afterCall: ((String) -> Unit)? = null

        override fun callFunction(name: String, force: Boolean, isEvent: Boolean): Boolean {
            val key = name.uppercase()
            val exists = if (isEvent) events.contains(key) else functions.contains(key)
            if (!exists) {
                // 假体复刻生产侧文案（Lang.Error.FuncIsNotFound，zhs:736 / Lang.cs:3126；
                // 真抛点 Process.cs:2090-2099 的 force 分支），不得留旧自造串。
                if (force) throw CodeEE("找不到函数\"@$name\"")
                return false
            }
            called.add(name)
            afterCall?.invoke(key)
            return true
        }

        override fun result(): Long = resultValue
        override fun setResult(value: Long) {
            resultValue = value
        }
        override fun systemResult(): Long = systemResultValue
        override fun setSystemResult(value: Long) {
            systemResultValue = value
        }

        override fun nextCom(): Long = nextComValue
        override fun setNextCom(value: Long) {
            nextComValue = value
        }

        override fun selectCom(): Long = selectComValue
        override fun setSelectCom(value: Long) {
            selectComValue = value
        }

        override fun isCTrain(): Boolean = ct
        override fun clearCommands(): Boolean {
            val was = ct
            ct = false
            trainQueue.clear()
            trainCursor = 0
            return was
        }

        var skip = false
        val trainQueue = ArrayList<Long>()
        var trainCursor = 0
        override fun callTrainTotal(): Int = trainQueue.size
        override fun callTrainCount(): Int = trainCursor
        override fun callTrainCommandAt(index: Int): Long = trainQueue[index]
        override fun advanceCallTrainCount() {
            if (trainCursor < trainQueue.size) trainCursor++
        }
        override fun skipPrint(): Boolean = skip
        override fun setSkipPrint(value: Boolean) {
            skip = value
        }

        override fun beginTrainReset() {
            nextComValue = -1L
        }

        /** 回合复位流水（`VariableEvaluator.UpdateAfter*`）。 */
        val resets = ArrayList<String>()

        override fun afterShowUserComReset() {
            resets += "afterShowUserCom"
        }

        override fun afterInputComReset() {
            resets += "afterInputCom"
        }

        override fun afterSourceCheckReset() {
            resets += "afterSourceCheck"
        }

        override fun trainName(code: Int): String? = trainNames[code]
        override fun trainNameCount(): Int = trainCount

        override fun pendingBegin(): BeginType? = pending
        override fun takePendingBegin(): BeginType? = pending.also { pending = null }
        override fun clearPendingBegin() {
            pending = null
        }
    }

    private class FakeHost : BeginHost {
        var openingInput: Long? = null
        var userComInput: Long? = null
        var ablupInput: Long? = null
        var shopInput: Long? = null
        var defaultTitleCount = 0
        var newGameCount = 0
        var autoSaveEnabled = false
        var temporaryLine = false
        var resetStyleCount = 0

        /** `setWait()`（`Process.cs:2047-2050`）被调到的次数：一次指令至多等一次按键。 */
        var anyKeyCalls = 0

        /** `awaitUserComInput` 被调到的次数：一条指令只许吃一次提交（`Process.cs:426-430`）。 */
        var userComInputCalls = 0

        val singleLines = ArrayList<String>()
        override fun printSingleLine(text: String) {
            singleLines += text
        }

        override fun printDefaultTitle() {
            defaultTitleCount++
        }

        override fun resetStyle() {
            resetStyleCount++
        }

        override fun awaitOpeningInput(): Long? = openingInput

        override fun onNewGameSelected() {
            newGameCount++
        }

        /** `BeginHost.onNewGameStarted`（mod 侧新局通知）被调到的次数。 */
        var newGameStartedCount = 0

        /** `BeginHost.onSaveLoaded`（mod 侧读档通知）被调到的次数。 */
        var saveLoadedCount = 0

        override fun onNewGameStarted() {
            newGameStartedCount++
        }

        override fun onSaveLoaded() {
            saveLoadedCount++
        }

        override fun autoSave(): Boolean = autoSaveEnabled
        override fun awaitUserComInput(): Long? {
            userComInputCalls++
            return userComInput
        }
        override fun awaitAblupInput(): Long? = ablupInput
        override fun awaitShopInput(): Long? = shopInput
        override fun lastLineIsTemporary(): Boolean = temporaryLine

        override fun readAnyKey() {
            anyKeyCalls++
        }

        /**
         * 本假体默认模拟「控制台上真有 `getTrainComString` 打出来的 `前戯[  0]` 这类下标按钮」
         * （`Process.cs:2257-2261`），即原版口径 —— 与接口缺省 true 一致。
         * 生产宿主 [ConsoleBeginHost] 覆写成 false（它从不渲染这组按钮，
         * 按钮值是训练码），见 [BeginHost.systemResultIsComAbleIndex]。
         */
        var comAbleIndexInput: Boolean = true
        override val systemResultIsComAbleIndex: Boolean get() = comAbleIndexInput

        /**
         * [BeginHost.shouldWaitAfterCommand] 的假体口径：null = 接口缺省（每条指令都等，
         * 原版口径）；非 null = 记下判定输入并按其返回值走。
         */
        var waitPolicy: ((Int, Long) -> Boolean)? = null
        override fun shouldWaitAfterCommand(comCode: Int, result: Long): Boolean =
            waitPolicy?.invoke(comCode, result) ?: true
    }

    // ------------------------------------------------------------------
    // 标题
    // ------------------------------------------------------------------

    @Test
    fun `TITLE 有 SYSTEM_TITLE 时调用一次并回到 Normal`() {
        val calls = FakeCalls().apply { functions += "SYSTEM_TITLE" }
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.TITLE)
        val step = flow.step()

        assertEquals(StepOutcome.CALLED, step.outcome)
        assertEquals("SYSTEM_TITLE", step.calledFunction)
        assertEquals(SystemStateCode.Normal, flow.state)
        assertEquals(listOf("SYSTEM_TITLE"), calls.called)
        assertEquals("Process.cs:2136-2140", step.evidence)
    }

    /**
     * `beginTitle` 的样式复位（组长接线 M4-M，落点 `BeginFlow.stepTitle` → `BeginHost.resetStyle`）：
     * 原版方法体 `Process.cs:2105-2113` 的次序是 `:2111 skipPrint = false` →
     * `:2112 console.ResetStyle()` → `:2113 deleteAllPrevState()`，复位在 **SYSTEM_TITLE 派发（:2136）之前**，
     * 与 `Process.cs:2107-2110` 的 CTrain 早退**之后**。复位集四项口径见 `BeginHost.resetStyle` KDoc
     * （`EmueraConsole.cs:2838-2842`）。
     */
    @Test
    fun `TITLE 分支在派发 SYSTEM_TITLE 之前先复位样式`() {
        val calls = FakeCalls().apply { functions += "SYSTEM_TITLE" }
        val host = FakeHost()
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TITLE)
        flow.step()

        assertEquals(1, host.resetStyleCount, "Process.cs:2112 console.ResetStyle() 每进入 beginTitle 一次复位一次")
        assertEquals(listOf("SYSTEM_TITLE"), calls.called, "复位不打掉派发")
    }

    /**
     * `beginTitle` 的 CTrain 早退（`Process.cs:2107-2110`）：`isCTrain && ClearCommands()`
     * 调到 `CALLTRAINEND` 则当步返回、STATE 仍在 `Title_Begin`（复位 `:2112` 不发生）；
     * 下一次 `step()` 时 `isCTrain` 已 false，走 `skipPrint=false` + 复位 + SYSTEM_TITLE。
     */
    @Test
    fun `TITLE 的 CTrain 早退先清队列并派发 CALLTRAINEND`() {
        val calls = FakeCalls().apply {
            functions += "SYSTEM_TITLE"
            functions += "CALLTRAINEND"
            ct = true
            skip = false
        }
        val host = FakeHost()
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TITLE)
        val step = flow.step()

        assertEquals(StepOutcome.CALLED, step.outcome)
        assertEquals("CALLTRAINEND", step.calledFunction)
        assertEquals("Process.cs:2107-2110", step.evidence)
        assertEquals(SystemStateCode.Title_Begin, flow.state, "Process.cs:2108 return：状态不动")
        assertFalse(calls.ct, "ClearCommands 先清 isCTrain")
        assertTrue(calls.skip, "ClearCommands 置 skipPrint=true 再调 CALLTRAINEND")
        assertEquals(0, host.resetStyleCount, "早退路径不触发 :2112 的复位")

        val next = flow.step()
        assertFalse(calls.skip, "回本状态后 :2111 skipPrint=false")
        assertEquals("SYSTEM_TITLE", next.calledFunction)
        assertEquals(SystemStateCode.Normal, flow.state)
        assertEquals(1, host.resetStyleCount)
    }

    @Test
    fun `TITLE 缺失时画默认标题并在无输入宿主上阻塞`() {
        val calls = FakeCalls()
        val host = FakeHost()
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TITLE)
        val step = flow.step()

        assertEquals(StepOutcome.BLOCKED, step.outcome)
        assertEquals(1, host.defaultTitleCount)
        assertEquals(SystemStateCode.Openning, flow.state)
        val blocker = assertNotNull(step.blocker)
        assertEquals(BlockerKind.HOST_MISSING, blocker.kind)
        assertEquals("SYSTEM_TITLE", blocker.function)
        assertEquals(-1, blocker.line)
        assertEquals(-1, blocker.pc)
        assertTrue(blocker.tuple().startsWith("function=SYSTEM_TITLE"))
    }

    @Test
    fun `Openning 的 systemResult 0 走新游戏并派发 EVENTFIRST`() {
        val calls = FakeCalls().apply { events += "EVENTFIRST" }
        val host = FakeHost().apply { openingInput = 0L }
        val flow = BeginFlow(calls, host)

        flow.select(BeginType.TITLE)
        assertEquals(StepOutcome.AWAIT_INPUT, flow.step().outcome)
        assertEquals(SystemStateCode.Openning, flow.state)
        assertEquals(0L, calls.systemResultValue)

        val newGame = flow.step()
        assertEquals(StepOutcome.CONTINUE, newGame.outcome)
        assertEquals(SystemStateCode.First_Begin, newGame.to)
        assertEquals(1, host.newGameCount)

        val first = flow.step()
        assertEquals(StepOutcome.CALLED, first.outcome)
        assertEquals("EVENTFIRST", first.calledFunction)
        assertEquals(SystemStateCode.Normal, flow.state)
    }

    @Test
    fun `Openning 的 systemResult 非法时重等输入`() {
        val calls = FakeCalls()
        val host = FakeHost().apply { openingInput = 2L }
        val flow = BeginFlow(calls, host)

        flow.select(BeginType.TITLE)
        assertEquals(StepOutcome.AWAIT_INPUT, flow.step().outcome)

        val retry = flow.step()
        assertEquals(StepOutcome.AWAIT_INPUT, retry.outcome)
        assertEquals(SystemStateCode.Openning, retry.to)
        assertEquals(BlockerKind.HOST_INPUT, assertNotNull(retry.blocker).kind)
    }

    @Test
    fun `FIRST 缺失且 force 时抛 CodeEE`() {
        val calls = FakeCalls()
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.FIRST)
        assertFailsWith<CodeEE> { flow.step() }
    }

    // ------------------------------------------------------------------
    // 训练
    // ------------------------------------------------------------------

    @Test
    fun `TRAIN 的 EVENTTRAIN 缺失返回 NOT_CALLED 且下一步走 SHOW_STATUS`() {
        val calls = FakeCalls().apply { functions += "SHOW_STATUS" }
        val flow = BeginFlow(calls, FakeHost())

        flow.select(BeginType.TRAIN)
        val begin = flow.step()
        assertEquals(StepOutcome.NOT_CALLED, begin.outcome)
        assertEquals(SystemStateCode.Train_CallEventTrain, flow.state)
        assertEquals(-1L, calls.nextComValue) // beginTrainReset 必须先于 NEXTCOM 判定

        val status = flow.step()
        assertEquals(StepOutcome.CALLED, status.outcome)
        assertEquals("SHOW_STATUS", status.calledFunction)
        assertEquals(SystemStateCode.Train_CallShowStatus, flow.state)
    }

    /**
     * 真机 0.2.35 红（2026-11-01 玩家「接任务时多点了两下，过一会儿弹启动失败」）：
     * `Train_CallComAbleXX` 一度把「读不到 TrainName 长度」判成 `HOST_MISSING` 终局，
     * 而原版在 `TrainName.Length == 0` 时**整趟枚举不进**、直接 `SHOW_USERCOM`
     * （`Process.cs:2263` 的 `while (++lastCalledComable < TrainName.Length)` 一次不成立
     * → `:2312` 的 `lastCalledComable >= TrainName.Length` 成立）。
     * 本例钉住：表空 = 照常走 SHOW_USERCOM，不是 BLOCKED。
     */
    @Test
    fun `TrainName 表为空时跳过整表枚举直接 SHOW_USERCOM`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            // 表空时原版照样 force 调 SHOW_USERCOM（Process.cs:2317），语料缺它会抛
            // FuncIsNotFound —— 那是另一条语义，本例不测。
            functions += "SHOW_USERCOM"
        }
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.TRAIN)
        flow.step() // beginTrain: EVENTTRAIN 缺失
        flow.step() // endCallEventTrain: NEXTCOM=-1 → SHOW_STATUS
        flow.step() // endCallShowStatus → Train_CallComAbleXX

        val step = flow.step()
        assertEquals(StepOutcome.CALLED, step.outcome)
        assertEquals("SHOW_USERCOM", step.calledFunction)
        assertEquals(SystemStateCode.Train_CallShowUserCom, step.to)
        assertNull(step.blocker)
        // 一格 COM_ABLE 都不许枚举（原版 0 长度数组）。
        assertEquals(emptyList<String>(), calls.called.filter { it.startsWith("COM_ABLE") })
    }

    @Test
    fun `TrainName 表存在时逐个 COM_ABLE 并在遍历完后 SHOW_USERCOM`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            functions += "COM_ABLE1"
            functions += "SHOW_USERCOM"
            trainCount = 2
            trainNames[0] = "愛撫"
            trainNames[1] = "舐陰"
        }
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.TRAIN)
        flow.step()
        flow.step()
        flow.step() // → Train_CallComAbleXX

        // n=0（COM_ABLE0 缺失，走 ComAbleDefault 登记）→ n=1（存在，调用后返回）
        val first = flow.step()
        assertEquals(StepOutcome.CALLED, first.outcome)
        assertEquals("COM_ABLE1", first.calledFunction)
        assertEquals(SystemStateCode.Train_CallComAbleXX, flow.state)

        val done = flow.step()
        assertEquals(StepOutcome.CALLED, done.outcome)
        assertEquals("SHOW_USERCOM", done.calledFunction)
        assertEquals(SystemStateCode.Train_CallShowUserCom, flow.state)
    }

    @Test
    fun `NEXTCOM 非负时先派发 EVENTCOM`() {
        val calls = FakeCalls().apply {
            events += "EVENTCOM"
            nextComValue = 5L
        }
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.TRAIN)
        flow.step()
        calls.nextComValue = 5L // beginTrainReset 会清成 -1；模拟脚本随后写入 NEXTCOM

        val step = flow.step()
        assertEquals(StepOutcome.CALLED, step.outcome)
        assertEquals("EVENTCOM", step.calledFunction)
        assertEquals(SystemStateCode.Train_CallEventCom, flow.state)
        assertEquals(5L, calls.selectComValue)
        assertEquals(0L, calls.nextComValue)
    }

    /**
     * `trainWaitInput`（`Process.cs:2341-2375`，M10-PLAY 落地）：按钮号命中 comAble 登记
     * ⇒ `SELECTCOM = 训练码` 并派发 EVENTCOM（`:2344-2349` + `:2361-2364`）；
     * 没命中 ⇒ `Train_CallEventComEnd` + USERCOM force（`:2366-2373`）。
     * 登记点两处：`:2270`（COM_ABLE 返回且 RESULT!=0）与 `:2297`（COM_ABLE 缺失且
     * ComAbleDefault!=0）——本用例全走 `:2297`（两个 COM_ABLE 都未定义）。
     * **按钮号从 0 起**：`endCallShowStatus` 置 `lastAddCom = -1`（`:2248`），
     * `:2292` 先自增再写 `comAble[lastAddCom]`（`:2297`）⇒ `comAble[0]=0`、`comAble[1]=1`
     * （界面上就是「前戯[  0]」「本戯[  1]」，`getTrainComString` `:2257-2261`）。
     */
    @Test
    fun `trainWaitInput 命中登记派发 EVENTCOM 未登记走 USERCOM`() {
        fun freshFlow(userComInput: Long): Triple<FakeCalls, FakeHost, BeginFlow> {
            val calls = FakeCalls().apply {
                functions += "SHOW_STATUS"
                functions += "SHOW_USERCOM"
                functions += "USERCOM"
                events += "EVENTCOM"
                trainCount = 2
                trainNames[0] = "前戯"
                trainNames[1] = "本戯"
            }
            val host = FakeHost().apply { this.userComInput = userComInput }
            val flow = BeginFlow(calls, host)
            flow.select(BeginType.TRAIN)
            flow.step() // beginTrain：EVENTTRAIN 缺失
            flow.step() // endCallEventTrain：NEXTCOM=-1 -> SHOW_STATUS
            flow.step() // endCallShowStatus：lastCalledComable=-1、lastAddCom=-1、comAble 清空
            flow.step() // COM_ABLE0/1 均缺失 -> 登记 comAble[0]=0、comAble[1]=1，SHOW_USERCOM 后到 Train_CallShowUserCom
            flow.step() // endCallShowUserCom：消费提交写 systemResult -> Train_WaitInput
            return Triple(calls, host, flow)
        }

        val (hitCalls, hitHost, hitFlow) = freshFlow(userComInput = 1L)
        val hit = hitFlow.step()
        assertEquals(StepOutcome.CALLED, hit.outcome, "按钮 1 登记为训练码 1 => EVENTCOM")
        assertEquals("EVENTCOM", hit.calledFunction)
        assertEquals(SystemStateCode.Train_CallEventCom, hitFlow.state)
        assertEquals(1L, hitCalls.selectComValue)
        assertEquals(
            1, hitHost.userComInputCalls,
            "整条链只向宿主取一次输入：trainWaitInput 读 systemResult，不再等第二次（Process.cs:426-430 / :2346-2348）",
        )

        // 登记号 0 也是有效按钮：num = 0 走 `num >= 0` 那支（:2362），不得当成无效值。
        val (zeroCalls, zeroHost, zeroFlow) = freshFlow(userComInput = 0L)
        assertEquals("EVENTCOM", zeroFlow.step().calledFunction)
        assertEquals(0L, zeroCalls.selectComValue)
        assertEquals(1, zeroHost.userComInputCalls)

        val (missCalls, missHost, missFlow) = freshFlow(userComInput = 99L)
        val miss = missFlow.step()
        assertEquals(StepOutcome.CALLED, miss.outcome, "按钮 99 未登记 => USERCOM（force）")
        assertEquals("USERCOM", miss.calledFunction)
        assertEquals(SystemStateCode.Train_CallEventComEnd, missFlow.state)
        assertEquals(99L, missCalls.systemResultValue)
        assertEquals(1, missHost.userComInputCalls)
        // Process.cs:2372 —— 原版在这条 else 支里先写**脚本变量** `vEvaluator.RESULT =
        // systemResult` 再调 USERCOM。USERCOM 的分派全靠它：语料 USERCOM.ERB:15 的
        // `LOCAL = RESULT`、:85 的 `SELECTCOM = RESULT`、:109 的
        // `TRYCALLFORM COM_ABLE{SELECTCOM}`。漏写 ⇒ SELECTCOM 取陈旧值、
        // COM_ABLE<n> 永不命中 ⇒ 点指令零输出静默退回（真机红 O 的根因）。
        assertEquals(99L, missCalls.resultValue, "RESULT 必须等于提交的指令号，USERCOM 靠它分派")
        assertEquals(99L, missCalls.systemResultValue, "systemResult 槽独立保留同一个值")
    }

    /**
     * 生产口径回归（玩家报「时停 + 咲夜 + 扒光但内裤未脱 + 乳交/啪啪啪 → 点了没反应」）：
     * **语料按钮值就是训练码**时，绝不能拿它去查 `comAble`。
     *
     * 证据链：
     * - 画蛇添足版 `@BUILD_COM_BUTTON_HTML`（`魔改内容/PRINT系/HTML_PRINT_Components.ERB:200`）
     *   打的是 `<button value='{COM_VAL}'>%COM_TEXT%[{COM_VAL,3}]</button>`，菜单上写 `乳交[ 82]`；
     * - `comAble` 是「菜单位置 → 训练码」，因为 `CSV/Train.csv` 有空档、`lastAddCom` 只对**非空**
     *   名字自增（`Process.cs:2263-2282`）⇒ 实测 `comAble[82] = 180`、`comAble[60]` 无此项；
     * - 于是点 `乳交[ 82]` 走反查会派发 `COM180`（潤滑液）；而语料 `USERCOM.ERB:84-86`
     *   （`SELECTCOM = RESULT` / `TFLAG:3 = SELECTCOM`）明写「输入值就是训练码」，
     *   `@SOURCE_CHECK`（`SOURCE.ERB:25`）再把它还原回来抵消 `DOTRAIN 999` —— 两处都指向
     *   「按钮值当 `RESULT` 交 `USERCOM`」这一条支。
     *
     * 生产宿主不渲染 `乳交[ 51]` 这类下标按钮（`ConsoleBeginHost.onComAble` 缺省 no-op），
     * 故 `systemResultIsComAbleIndex` 为 false。本组用例把**两条口径**各自钉死。
     */
    private fun flowAtWaitInput(
        trainNames: Map<Int, String>,
        trainCount: Int,
        comAbleIndexInput: Boolean,
        userComInput: Long,
    ): Triple<FakeCalls, FakeHost, BeginFlow> {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            functions += "SHOW_USERCOM"
            functions += "USERCOM"
            events += "EVENTCOM"
            this.trainCount = trainCount
            this.trainNames.putAll(trainNames)
        }
        val host = FakeHost().apply {
            this.comAbleIndexInput = comAbleIndexInput
            this.userComInput = userComInput
        }
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        flow.step() // beginTrain -> EVENTTRAIN
        flow.step() // endCallEventTrain -> SHOW_STATUS
        flow.step() // endCallShowStatus -> COM_ABLE 逐个登记
        while (flow.state == SystemStateCode.Train_CallComAbleXX) flow.step()
        flow.step() // endCallShowUserCom -> Train_WaitInput
        assertEquals(SystemStateCode.Train_WaitInput, flow.state, "前置：应停在等指令输入")
        return Triple(calls, host, flow)
    }

    @Test
    fun `生产口径：按钮值是指令号时一律交 USERCOM 不查 comAble`() {
        // 训练名表留一个空档（真语料 `CSV/Train.csv` 就有：`;10` `;14` …）⇒
        // `lastAddCom` 只对非空名自增（Process.cs:2263-2282），`comAble` 因此错位成 {0:0, 1:2, 2:3}。
        val (calls, _, flow) = flowAtWaitInput(
            trainNames = mapOf(0 to "愛撫", 2 to "乳交", 3 to "正常位"),
            trainCount = 4,
            comAbleIndexInput = false,
            userComInput = 2L,
        )
        val step = flow.step()
        assertEquals("USERCOM", step.calledFunction, "生产口径下按钮值必须当 RESULT 交 USERCOM，不得查 comAble")
        assertEquals(SystemStateCode.Train_CallEventComEnd, flow.state)
        assertEquals(2L, calls.resultValue, "RESULT 必须是按钮上的训练码本身（USERCOM.ERB:15/85）")
        assertEquals(2L, calls.systemResultValue, "systemResult 槽另存同一个值（两槽语义不同，不得合并）")
        assertEquals(7L, calls.selectComValue, "不得反查 comAble（若反查，这里会变成 3 = 正常位）")
    }

    @Test
    fun `下标口径：宿主渲染下标按钮时仍按 comAble 反查派发 EVENTCOM`() {
        // 同一张错位表：菜单位置 2 上登记的是指令 3（正常位）
        val (calls, _, flow) = flowAtWaitInput(
            trainNames = mapOf(0 to "愛撫", 2 to "乳交", 3 to "正常位"),
            trainCount = 4,
            comAbleIndexInput = true,
            userComInput = 2L,
        )
        val step = flow.step()
        assertEquals("EVENTCOM", step.calledFunction, "下标口径照原版走 EVENTCOM（Process.cs:2344-2349）")
        assertEquals(SystemStateCode.Train_CallEventCom, flow.state)
        assertEquals(3L, calls.selectComValue, "SELECTCOM = comAble[2] = 3")
    }

    /**
     * 红 O 回归钉桩：真机「点移动[400] 零输出静默退回」的根因是 `trainWaitInput` 的
     * else 支漏写脚本变量 `RESULT`（`Process.cs:2372` 的 `vEvaluator.RESULT = systemResult`）。
     *
     * 语料 `USERCOM.ERB` 的三步全押在这个变量上：`:15 LOCAL = RESULT`、
     * `:85 SELECTCOM = RESULT`、`:109 TRYCALLFORM COM_ABLE{SELECTCOM}`。
     * 只要没写，`SELECTCOM` 就取上一次脚本残留值，`COM_ABLE400` 永不命中，
     * `:110 SIF RESULT == 0 / RETURN 0` 静默退出 —— 屏幕上一行不出。
     *
     * 这里用真实指令号 400（`CSV/Train.csv:190` 的 `400,移動`）走完整条
     * 未登记 → USERCOM 分支，钉死「交给脚本的 RESULT 就是提交值」。
     */
    @Test
    fun `未登记指令走 USERCOM 时 RESULT 必须是提交的指令号（红 O）`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            functions += "SHOW_USERCOM"
            functions += "USERCOM"
            trainCount = 401
            trainNames[400] = "移動"
        }
        val host = FakeHost().apply { userComInput = 400L }
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        flow.step() // beginTrain：EVENTTRAIN 缺失
        flow.step() // endCallEventTrain：NEXTCOM=-1 -> SHOW_STATUS
        flow.step() // endCallShowStatus：comAble 清空
        flow.step() // 枚举 COM_ABLE<n>：仅 400 有名字；COM_ABLE400 缺失 ⇒ 按 ComAbleDefault 登记
        flow.step() // endCallShowUserCom：消费提交写 systemResult -> Train_WaitInput

        val step = flow.step() // trainWaitInput：按钮 400 未登记（comAble 只有 1 格）=> USERCOM
        assertEquals("USERCOM", step.calledFunction, "按钮 400 不在 comAble 里 => USERCOM 兜底")
        assertEquals(SystemStateCode.Train_CallEventComEnd, flow.state)
        assertEquals(
            400L, calls.resultValue,
            "Process.cs:2372 —— USERCOM 看到的 RESULT 必须是 400，否则 SELECTCOM 落陈旧值、COM_ABLE400 不命中",
        )
    }

    /**
     * CTrain 队列消费（`Process.cs:2333-2338` → `:2351-2364`）：`endCallShowUserCom` 从
     * `coms` 队列取 `systemResult`、`count++`；下一步 `trainWaitInput` 在 `comAble` 里
     * 反查到「训练码 = systemResult」⇒ `SELECTCOM = systemResult` + `EVENTCOM`，并打进度行。
     */
    @Test
    fun `CTrain 时 showUserCom 消费队列并派发 EVENTCOM`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            functions += "SHOW_USERCOM"
            events += "EVENTCOM"
            trainCount = 1
            trainNames[0] = "前戯"
        }
        val host = FakeHost()
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        flow.step() // beginTrain
        flow.step() // SHOW_STATUS
        flow.step() // endCallShowStatus
        flow.step() // COM_ABLE0 缺失 → ComAbleDefault 登记 comAble[0]=0 → SHOW_USERCOM
        // SHOW_USERCOM 执行期间 CALLTRAIN 2? 这里模拟脚本内 CALLTRAIN 已把队列填成 [0]
        calls.ct = true
        calls.skip = true
        calls.trainQueue += 0L
        val show = flow.step() // endCallShowUserCom（CTrain 取队列）
        assertEquals(StepOutcome.CONTINUE, show.outcome)
        assertEquals(SystemStateCode.Train_WaitInput, flow.state)
        assertEquals(0L, calls.systemResultValue)
        assertEquals(1, calls.trainCursor)
        assertFalse(calls.skip, "Process.cs:2323-2326 showUserCom 开头清 skipPrint")

        val wait = flow.step() // trainWaitInput CTrain 支
        assertEquals(StepOutcome.CALLED, wait.outcome)
        assertEquals("EVENTCOM", wait.calledFunction)
        assertEquals(0L, calls.selectComValue, "SELECTCOM = systemResult（训练码本身）")
        assertEquals(SystemStateCode.Train_CallEventCom, flow.state)
        assertEquals(listOf("＜コマンド連続実行：1/1＞"), host.singleLines)
    }

    // ------------------------------------------------------------------
    // 回合/输入后变量复位（P1：VariableEvaluator.UpdateAfter*）
    // ------------------------------------------------------------------

    /**
     * 三处回合复位按时机触发：`endCallShowUserCom`（`Process.cs:2327`）→
     * `UpdateAfterShowUsercom`；`callEventCom`（`:2386`）→ `UpdateAfterInputCom`；
     * `endCallSourceCheck`（`:2415`）→ `UpdateAfterSourceCheck`
     * （实现在 `VariableEvaluator.cs:1719-1778`）。
     */
    @Test
    fun `回合复位在 ShowUserCom callEventCom 与 SourceCheck 三处按时机触发`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            functions += "SHOW_USERCOM"
            functions += "COM0"
            functions += "SOURCE_CHECK"
            events += "EVENTCOM"
            trainCount = 1
            trainNames[0] = "前戯"
            resultValue = 1L // endCallComXX 走 SOURCE_CHECK 分支（Process.cs:2404-2410）
        }
        val host = FakeHost().apply { userComInput = 0L }
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        flow.step() // beginTrain：EVENTTRAIN 缺失
        flow.step() // endCallEventTrain：NEXTCOM=-1 -> SHOW_STATUS
        flow.step() // endCallShowStatus -> Train_CallComAbleXX
        flow.step() // COM_ABLE0 缺失 -> 登记 comAble[0]=0 -> SHOW_USERCOM
        assertEquals(emptyList<String>(), calls.resets, "endCallShowUserCom 之前不得复位")

        flow.step() // endCallShowUserCom：复位 + 消费提交
        assertEquals(listOf("afterShowUserCom"), calls.resets)

        flow.step() // trainWaitInput -> EVENTCOM（callEventCom）
        assertEquals(listOf("afterShowUserCom", "afterInputCom"), calls.resets)

        flow.step() // endEventCom -> COM0
        flow.step() // endCallComXX：RESULT!=0 -> SOURCE_CHECK
        assertEquals(
            listOf("afterShowUserCom", "afterInputCom"), calls.resets,
            "SOURCE 只在 endCallSourceCheck 复位（Process.cs:2415），SOURCE_CHECK 之前不动",
        )

        flow.step() // endCallSourceCheck：复位 SOURCE + EVENTCOMEND
        assertEquals(
            listOf("afterShowUserCom", "afterInputCom", "afterSourceCheck"), calls.resets,
        )
    }

    /**
     * `NeedWaitToEventComEnd` 的三条口径（`Process.cs:2417` 置位、`:2450-2454` 消费并清位、
     * `setWait()` = `Process.cs:2047-2050` → `EmueraConsole.cs:876-895` 的 `ReadAnyKey()`）。
     *
     * 玩家侧症状（画蛇添足版清掃 = `COM410`）：语料自己判定「还不该扫」时只 `DRAWLINE` +
     * 打一行提示就 `RETURN -1`，零状态变化（`COMF410 掃除.ERB:18-26`）。PC 紧接着就是这次
     * 等待，提示被钉在屏上；本仓此前没接，手机上一次回合整帧一次刷屏 ⇒ 提示行一冒出来就滚进
     * 历史 ⇒ 玩家只看到「点了没反应」。
     */
    @Test
    fun `指令走 SOURCE_CHECK 之后回菜单前恰好等一次按键`() {
        val calls = refusedCommandCalls()
        val host = FakeHost().apply { userComInput = 0L }
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        repeat(9) { flow.step() } // beginTrain … endCallSourceCheck
        assertEquals(SystemStateCode.Train_CallEventComEnd, flow.state, "到位才谈等待")
        assertEquals(0, host.anyKeyCalls, "等待只在 endCallEventComEnd 发起，不在 endCallSourceCheck")

        flow.step() // endCallEventComEnd：setWait() 之后才 endCallEventTrain
        assertEquals(1, host.anyKeyCalls, "RESULT!=0 经 SOURCE_CHECK 的指令必须等一次（Process.cs:2450-2453）")
        assertEquals(SystemStateCode.Train_CallEventTrain, flow.state)

        // 清位一次即生效：同一条链再走一遍仍是「每条指令一次」，不是每步累加。
        repeat(9) { flow.step() }
        assertEquals(2, host.anyKeyCalls, "第二条指令再等一次，不多不少")
    }

    /**
     * 收尾等待**可被宿主策略否掉**（[BeginHost.shouldWaitAfterCommand]，2026-11-02「点击移动卡顿」）：
     * 状态机照常推进，只是不发起 `readAnyKey`。
     */
    @Test
    fun `宿主策略否掉收尾等待时状态机照常推进`() {
        val calls = refusedCommandCalls()
        val host = FakeHost().apply {
            userComInput = 0L
            waitPolicy = { _, _ -> false }
        }
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        repeat(9) { flow.step() } // beginTrain … endCallSourceCheck
        assertEquals(SystemStateCode.Train_CallEventComEnd, flow.state, "策略只影响等待，不影响状态迁移")

        flow.step() // endCallEventComEnd
        assertEquals(0, host.anyKeyCalls, "策略说不等就不等")
        assertEquals(SystemStateCode.Train_CallEventTrain, flow.state)
    }

    /**
     * 判定输入必须是**指令自己的**训练码与返回值：`SOURCE_CHECK` 一返回就把 `RESULT` 覆盖成
     * 自己的返回值、`SELECTCOM` 也要靠它还原（`ステータス計算関連/SOURCE/SOURCE.ERB:1`），
     * 到收尾点再读会读到别人的值。
     */
    @Test
    fun `收尾等待的判定拿到的是指令自己的训练码与返回值`() {
        val seen = ArrayList<Pair<Int, Long>>()
        // 移动（训练码 400）成功：`QOL_COM400` 每走一步 `RETURN 1`（魔改内容/qol/qol_MAP.ERB:59-66）
        val calls = refusedCommandCalls()
        val host = FakeHost().apply {
            userComInput = 0L
            waitPolicy = { code, result ->
                seen += code to result
                false
            }
        }
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        repeat(7) { flow.step() } // beginTrain … endEventCom
        assertEquals(SystemStateCode.Train_CallComXX, flow.state)
        // 指令体（COM400）跑完，SELECTCOM 停在被调用的训练码上；RESULT = 它自己的 RETURN。
        calls.selectComValue = 400L
        calls.resultValue = 1L
        flow.step() // endCallComXX：判定就在这一步算

        assertEquals(listOf(400 to 1L), seen, "判定输入 = SOURCE_CHECK 之前的 SELECTCOM 与 RESULT")
    }

    /** `endCallComXX` 的 RESULT==0 支直接跳 `endCallEventComEnd`（`Process.cs:2404-2407`），不经 `endCallSourceCheck` ⇒ 不等待。 */
    @Test
    fun `指令 RESULT 为 0 时不经 SOURCE_CHECK 因而不等待`() {
        val calls = refusedCommandCalls().apply { resultValue = 0L }
        val host = FakeHost().apply { userComInput = 0L }
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        repeat(8) { flow.step() } // 少一步：endCallComXX 自己就把状态切成 Train_CallEventComEnd
        assertEquals(SystemStateCode.Train_CallEventComEnd, flow.state)

        flow.step() // endCallEventComEnd
        assertEquals(0, host.anyKeyCalls, "原版这条支没有 setWait，不得凭空多一个等待点")
        assertEquals(SystemStateCode.Train_CallEventTrain, flow.state)
    }

    /**
     * 生产口径（[BeginHost.systemResultIsComAbleIndex] = false）下指令走 `USERCOM` 支
     * （`Process.cs:2366-2373`），状态直接落 `Train_CallEventComEnd`。这条没经 `SOURCE_CHECK`
     * ⇒ 不该等待；也顺带钉住「闩锁不会从开局就粘着真」。
     */
    @Test
    fun `USERCOM 支进入 EventComEnd 不经 SOURCE_CHECK 因而不等待`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            functions += "SHOW_USERCOM"
            functions += "USERCOM"
            trainCount = 1
            trainNames[0] = "前戯"
            resultValue = 0L
        }
        val host = FakeHost().apply {
            userComInput = 410L // 训练码，不在 comAble 表里
            comAbleIndexInput = false
        }
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        repeat(6) { flow.step() } // … endCallShowUserCom -> trainWaitInput -> USERCOM
        assertEquals(SystemStateCode.Train_CallEventComEnd, flow.state)

        flow.step() // endCallEventComEnd
        assertEquals(0, host.anyKeyCalls)
        assertEquals(SystemStateCode.Train_CallEventTrain, flow.state)
    }

    /** 一条「被拒的指令」：COM0 存在、SOURCE_CHECK 存在、EVENTCOMEND 缺失（派发即返回，状态机照常走到 EventComEnd）。 */
    private fun refusedCommandCalls() = FakeCalls().apply {
        functions += "SHOW_STATUS"
        functions += "SHOW_USERCOM"
        functions += "COM0"
        functions += "SOURCE_CHECK"
        events += "EVENTCOM"
        trainCount = 1
        trainNames[0] = "前戯"
        resultValue = 1L // endCallComXX 走 SOURCE_CHECK 分支（Process.cs:2404-2410）
    }

    /** `endCallEventTrain` 走 NEXTCOM 时同样经 `callEventCom`（`Process.cs:2233 → :2386`）复位 NOWEX。 */
    @Test
    fun `NEXTCOM 派发 EVENTCOM 之前同样复位 NOWEX`() {
        val calls = FakeCalls().apply { events += "EVENTCOM" }
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.TRAIN)
        flow.step() // beginTrain：EVENTTRAIN 缺失（beginTrainReset 把 NEXTCOM 清成 -1）
        calls.nextComValue = 5L // 模拟 EVENTTRAIN 里写了 NEXTCOM

        val step = flow.step()
        assertEquals("EVENTCOM", step.calledFunction)
        assertEquals(listOf("afterInputCom"), calls.resets)
    }

    // ------------------------------------------------------------------
    // 脚本 BEGIN 的重入
    // ------------------------------------------------------------------

    @Test
    fun `脚本 BEGIN 在下一次 step 开头切换状态`() {
        val calls = FakeCalls().apply { functions += "SYSTEM_TITLE" }
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.TITLE)
        flow.step()
        assertEquals(SystemStateCode.Normal, flow.state)

        calls.pending = BeginType.SHOP
        val step = flow.step()
        assertEquals(StepOutcome.REENTERED, step.outcome)
        assertEquals("(script BEGIN)", step.handler)
        assertEquals(SystemStateCode.Shop_Begin, flow.state)
        assertEquals(null, calls.pending)
    }

    /**
     * P0（BEGIN 延迟消费）：`SYSTEM_TITLE` 里 `BEGIN FIRST`（语料 TITLE.ERB:117）。
     *
     * 原版 `BEGIN` 在语句里就 `state.Return(0L)`（`FunctionIdentifier.cs:2930-2936`），
     * `Return` 在函数栈清空当刻判 `begintype != 0` 并当场 `Begin()`（`ProcessState.cs:352-362`）
     * ⇒ 脚本一返回状态就是 `First_Begin`，宿主 `while (state != Normal)`
     * （`GameHost.kt:518`）不会提前退出。此前移植侧把状态写回 Normal 再留下 pending，
     * 宿主看到「Normal + pending」直接退出，FIRST 永不执行（真机选「开始游戏」后卡住）。
     */
    @Test
    fun `SYSTEM_TITLE 里 BEGIN FIRST 在脚本返回时立即转态`() {
        val calls = FakeCalls().apply {
            functions += "SYSTEM_TITLE"
            events += "EVENTFIRST"
        }
        calls.afterCall = { name -> if (name == "SYSTEM_TITLE") calls.pending = BeginType.FIRST }
        val host = FakeHost()
        val flow = BeginFlow(calls, host)

        flow.select(BeginType.TITLE)
        val step = flow.step()
        assertEquals(StepOutcome.REENTERED, step.outcome)
        assertEquals("beginTitle", step.handler)
        assertEquals("SYSTEM_TITLE", step.calledFunction)
        assertEquals(SystemStateCode.First_Begin, flow.state)
        assertEquals(SystemStateCode.First_Begin, step.to)
        assertEquals(null, calls.pending, "pending 必须在脚本返回同一步被消费掉")
        // 这条路径就是 eraTW 的真实形态（`BEGIN FIRST` 使 onNewGameSelected 永不执行）：
        // 新局通知必须在这里发，且必须已排在 pending BEGIN 消费之后。
        assertEquals(0, host.newGameCount, "onNewGameSelected 在 eraTW 路径上不执行")
        assertEquals(0, host.newGameStartedCount, "通知要等 EVENTFIRST 跑完再发")

        // 下一次 step 直接进 beginFirst（不再有额外的「先消费 pending」空转步）。
        val first = flow.step()
        assertEquals(StepOutcome.CALLED, first.outcome)
        assertEquals("EVENTFIRST", first.calledFunction)
        assertEquals(SystemStateCode.Normal, flow.state)
        assertEquals(1, host.newGameStartedCount, "新开一局恰好发一次 mod 通知")
    }

    /**
     * P0 同形：`EVENTFIRST` 里 `BEGIN SHOP`（语料 SYSTEM.ERB:30）。
     *
     * `beginFirst` 先写 Normal（`Process.cs:2203-2207`）再派发事件，所以 `Begin()` 时刻
     * `sysStateCode == Normal` ⇒ `calledWhenNormal = true`（`ProcessState.cs:227-236`），
     * 自动存档（`:2556`）按正常回合处理。
     */
    @Test
    fun `EVENTFIRST 里 BEGIN SHOP 在事件返回时立即转态并记正常回合`() {
        val calls = FakeCalls().apply { events += "EVENTFIRST" }
        calls.afterCall = { name -> if (name == "EVENTFIRST") calls.pending = BeginType.SHOP }
        val flow = BeginFlow(calls, FakeHost())

        flow.select(BeginType.FIRST)
        val step = flow.step()
        assertEquals(StepOutcome.REENTERED, step.outcome)
        assertEquals("beginFirst", step.handler)
        assertEquals("EVENTFIRST", step.calledFunction)
        assertEquals(SystemStateCode.Shop_Begin, flow.state)
        assertEquals(null, calls.pending)
        assertTrue(flow.calledWhenNormal, "Begin() 时刻状态是 Normal（ProcessState.cs:227-236）")
    }

    /**
     * P0 同形：`EVENTTURNEND` 里 `BEGIN SHOP`（语料 EVENTTURNEND.ERB:300，逐回合必经）。
     *
     * 原版 `beginTurnend` 的 `state.SystemState = Normal` 排在 `callFunction` 之后
     * （`Process.cs:2535-2536`），而 `callFunction` 只推帧 ⇒ 脚本体执行时状态已是 Normal。
     * 移植侧必须把这次赋值提前到调用前，否则 `calledWhenNormal` 会误判为 false。
     */
    @Test
    fun `EVENTTURNEND 里 BEGIN SHOP 在事件返回时立即转态并记正常回合`() {
        val calls = FakeCalls().apply { events += "EVENTTURNEND" }
        calls.afterCall = { name -> if (name == "EVENTTURNEND") calls.pending = BeginType.SHOP }
        val flow = BeginFlow(calls, FakeHost())

        flow.select(BeginType.TURNEND)
        val step = flow.step()
        assertEquals(StepOutcome.REENTERED, step.outcome)
        assertEquals(SystemStateCode.Shop_Begin, flow.state)
        assertEquals(null, calls.pending)
        assertTrue(flow.calledWhenNormal, "脚本执行期间状态已回到 Normal（Process.cs:2535-2536）")
    }

    // ------------------------------------------------------------------
    // 商店 / 自动存档
    // ------------------------------------------------------------------

    @Test
    fun `SHOP 的 EVENTSHOP 缺失时 endCallEventShop 落到 SHOW_SHOP`() {
        val calls = FakeCalls().apply { functions += "SHOW_SHOP" }
        val flow = BeginFlow(calls, FakeHost())

        flow.select(BeginType.SHOP)
        assertEquals(StepOutcome.NOT_CALLED, flow.step().outcome)
        assertEquals(SystemStateCode.Shop_CallEventShop, flow.state)

        val show = flow.step()
        assertEquals(StepOutcome.CALLED, show.outcome)
        assertEquals("SHOW_SHOP", show.calledFunction)
        assertEquals(SystemStateCode.Shop_CallShowShop, flow.state)
    }

    @Test
    fun `EVENTSHOP 里执行 BEGIN TURNEND 时 endAutoSave 不切状态`() {
        val calls = FakeCalls().apply { events += "EVENTSHOP" }
        calls.afterCall = { name -> if (name == "EVENTSHOP") calls.pending = BeginType.TURNEND }
        val flow = BeginFlow(calls, FakeHost())

        flow.select(BeginType.SHOP)
        assertEquals(StepOutcome.CALLED, flow.step().outcome)
        assertEquals(SystemStateCode.Shop_CallEventShop, flow.state)

        val autoSave = flow.step()
        assertEquals(StepOutcome.CONTINUE, autoSave.outcome)
        assertEquals(SystemStateCode.AutoSave_Skipped, flow.state)

        val reenter = flow.step()
        assertEquals(StepOutcome.REENTERED, reenter.outcome)
        assertEquals(SystemStateCode.Turnend_Begin, flow.state)
    }

    // ------------------------------------------------------------------
    // 失败返回
    // ------------------------------------------------------------------

    @Test
    fun `宿主 begin SHOP 的 calledWhenNormal 恒为 false 而脚本 BEGIN SHOP 可为 true`() {
        // 宿主入口 Begin(type)：ProcessState.cs:276 先把 sysStateCode 置 Title_Begin，
        // 于是 :228 的 `== Normal` 恒 false（官方怪行为，ADR-005 照抄）。
        val hostFlow = BeginFlow(FakeCalls(), FakeHost())
        assertEquals(SystemStateCode.Normal, hostFlow.state)
        hostFlow.select(BeginType.SHOP)
        assertEquals(false, hostFlow.calledWhenNormal)

        // 脚本入口（无参 Begin()）：当前状态原样保留，所以从 Normal 进商店为 true。
        val calls = FakeCalls().apply { functions += "SYSTEM_TITLE" }
        val scriptFlow = BeginFlow(calls, FakeHost())
        scriptFlow.select(BeginType.TITLE)
        scriptFlow.step()
        assertEquals(SystemStateCode.Normal, scriptFlow.state)
        calls.pending = BeginType.SHOP
        scriptFlow.step()
        assertEquals(true, scriptFlow.calledWhenNormal)
    }

    @Test
    fun `Normal 且无挂起 BEGIN 时返回 FAILED 而不是抛异常`() {
        val calls = FakeCalls().apply { functions += "SYSTEM_TITLE" }
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.TITLE)
        flow.step()

        val step = flow.step()
        assertEquals(StepOutcome.FAILED, step.outcome)
        assertEquals("endNormal", step.handler)
        val blocker = assertNotNull(step.blocker)
        assertEquals(BlockerKind.OFFICIAL_FAILURE, blocker.kind)
        assertTrue(blocker.tuple().contains("line=-1 pc=-1"))
        assertTrue(blocker.message.contains("予期しないスクリプトの終了"))
    }

    /**
     * 终局粘滞：endNormal 的 FAILED 是一次性的错误终局（EmueraConsole.cs:1094 的
     * `state != ConsoleState.Error` 门控让下一次回车不再重跑 DoScript，:1280-1287
     * 只回显不喂程序），第一次之后重复 step 必须幂等返回同一终局——不复活、
     * 不消费挂起 BEGIN、不进任何输入等待（宿主「崩一次还能玩」口径的收口点）。
     */
    @Test
    fun `endNormal FAILED 是终局 重复 step 不复活不消费挂起 BEGIN`() {
        val calls = FakeCalls().apply { functions += "SYSTEM_TITLE" }
        val host = FakeHost()
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TITLE)
        flow.step() // SYSTEM_TITLE 正常返回，栈空

        val first = flow.step()
        assertEquals(StepOutcome.FAILED, first.outcome)
        assertEquals("endNormal", first.handler)

        // 终局之后再补一个挂起 BEGIN、再泵：不得被「复活」成重入。
        calls.pending = BeginType.SHOP
        val hostBefore = host.userComInputCalls
        val again = flow.step()
        assertEquals(StepOutcome.FAILED, again.outcome)
        assertEquals("endNormal", again.handler)
        assertEquals(first.blocker, again.blocker, "终局步必须幂等（同一 FAILED 读数）")
        assertEquals(BeginType.SHOP, calls.pending, "粘滞终局不得消费挂起 BEGIN")
        assertEquals(hostBefore, host.userComInputCalls, "终局后不得进入任何输入等待")
    }

    /**
     * `DOTRAIN <n>`（`Process.cs:1931-1954`）：doTrain 步必须把参数写进 SELECTCOM
     * （`:2380`），再派发 EVENTCOM。语料的 `USERCOM → DOTRAIN 999` 主链就靠这条
     * （真正命令号由 `@SOURCE_CHECK` 从 TFLAG:3 还原，SOURCE.ERB:26）。
     */
    @Test
    fun `DOTRAIN 置 doTrainSelectCom 并在 doTrain 步把 SELECTCOM 写成参数`() {
        val calls = FakeCalls().apply {
            events += "EVENTCOM"
            trainCount = 1000
        }
        val flow = BeginFlow(calls, FakeHost())
        flow.enterState(SystemStateCode.Train_CallShowUserCom)
        flow.doTrain(999)
        assertEquals(SystemStateCode.Train_DoTrain, flow.state)

        val step = flow.step()
        assertEquals("EVENTCOM", step.calledFunction)
        assertEquals(SystemStateCode.Train_CallEventCom, flow.state)
        assertEquals(999L, calls.selectComValue, "doTrain 先 SELECTCOM = doTrainSelectCom（Process.cs:2380）")
        assertEquals(listOf("afterShowUserCom", "afterInputCom"), calls.resets)
    }

    /** 状态门与两条参数边界文案（`Process.cs:1934-1953` / zhs `:730-732`）。 */
    @Test
    fun `DOTRAIN 状态门与参数边界文案`() {
        val calls = FakeCalls().apply { trainCount = 10 }
        val flow = BeginFlow(calls, FakeHost())

        val e1 = assertFailsWith<CodeEE> { flow.doTrain(0) }
        assertEquals("DOTRAIN命令不能在此位置执行", e1.message)

        flow.enterState(SystemStateCode.Train_CallShowUserCom)
        val e2 = assertFailsWith<CodeEE> { flow.doTrain(-1) }
        assertEquals("对DOTRAIN命令传入了小于0的值", e2.message)
        val e3 = assertFailsWith<CodeEE> { flow.doTrain(10) }
        assertEquals("对DOTRAIN命令传入了大于TRAINNAME数组元素数的值", e3.message)
        assertEquals(SystemStateCode.Train_CallShowUserCom, flow.state, "参数非法不得转态")
    }
}
