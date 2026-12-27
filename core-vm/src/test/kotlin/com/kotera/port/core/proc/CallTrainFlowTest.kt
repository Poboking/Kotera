package com.kotera.port.core.proc

import com.kotera.port.core.code.Assembler
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * CALLTRAIN / STOPCALLTRAIN 闭环单测（原型 `Process.SetCommnds` / `ClearCommands` /
 * `endCallEventTrain` / `endCallShowUserCom` / `trainWaitInput` / `endCallEventComEnd`，
 * `reference/Emuera1824+v24/src1824/Emuera/GameProc/Process.cs:217-239, 278-285, 376-430, 495-512`）。
 */
class CallTrainFlowTest {

    private class FakeCalls : BeginCallPort {
        val functions = HashSet<String>()
        val events = HashSet<String>()
        val called = ArrayList<String>()

        var ct = false
        var skip = false
        val queue = ArrayList<Long>()
        var cursor = 0
        var resultValue = 0L
        var systemResultValue = 0L
        var selectComValue = -1L
        var nextComValue = -1L
        var pending: BeginType? = null
        var trainCount = 0
        val trainNames = HashMap<Int, String>()

        override fun callFunction(name: String, force: Boolean, isEvent: Boolean): Boolean {
            val key = name.uppercase()
            val exists = if (isEvent) events.contains(key) else functions.contains(key)
            if (!exists) {
                if (force) throw CodeEE("找不到函数\"@$name\"")
                return false
            }
            called.add(name)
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
            queue.clear()
            cursor = 0
            return was
        }

        override fun callTrainTotal(): Int = queue.size
        override fun callTrainCount(): Int = cursor
        override fun callTrainCommandAt(index: Int): Long = queue[index]
        override fun advanceCallTrainCount() {
            if (cursor < queue.size) cursor++
        }

        override fun skipPrint(): Boolean = skip
        override fun setSkipPrint(value: Boolean) {
            skip = value
        }

        override fun commandsConsumed(): Boolean = cursor >= queue.size
        override fun beginTrainReset() {}
        override fun afterShowUserComReset() {}
        override fun afterInputComReset() {}
        override fun afterSourceCheckReset() {}
        override fun trainName(code: Int): String? = trainNames[code]
        override fun trainNameCount(): Int = trainCount
        override fun pendingBegin(): BeginType? = pending
        override fun takePendingBegin(): BeginType? = pending.also { pending = null }
        override fun clearPendingBegin() {
            pending = null
        }
    }

    private class FakeHost : BeginHost {
        val singleLines = ArrayList<String>()
        var inputCalls = 0
        override fun printSingleLine(text: String) {
            singleLines += text
        }
        override fun awaitUserComInput(): Long? {
            inputCalls++
            return null
        }
    }

    /** 驱动到「SHOW_USERCOM 已返回、下一 handler = endCallShowUserCom」的最小训练链。 */
    private fun atShowUserComReturn(calls: FakeCalls): BeginFlow {
        val flow = BeginFlow(calls, FakeHost())
        flow.select(BeginType.TRAIN)
        flow.step() // beginTrain
        flow.step() // endCallEventTrain → SHOW_STATUS
        flow.step() // endCallShowStatus
        flow.step() // endCallComAbleXX → SHOW_USERCOM
        return flow
    }

    @Test
    fun `CTrain 时 showUserCom 消费队列并清 skipPrint`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            functions += "SHOW_USERCOM"
            trainCount = 1
            trainNames[0] = "前戯"
        }
        val host = FakeHost()
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        flow.step()
        flow.step()
        flow.step()
        flow.step()
        calls.ct = true
        calls.skip = true
        calls.queue += 60L
        val step = flow.step()

        assertEquals(StepOutcome.CONTINUE, step.outcome)
        assertEquals(SystemStateCode.Train_WaitInput, flow.state)
        assertEquals(60L, calls.systemResultValue)
        assertEquals(1, calls.cursor)
        assertFalse(calls.skip, "Process.cs:2323-2326 清 skipPrint")
        assertEquals(0, host.inputCalls, "CTrain 不向宿主等输入")
    }

    @Test
    fun `CTrain 时 trainWaitInput 命中 comAble 派发 EVENTCOM 并打进度`() {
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
        flow.step()
        flow.step()
        flow.step()
        flow.step()
        calls.ct = true
        calls.queue += 0L
        flow.step() // endCallShowUserCom: systemResult=0, count=1
        val step = flow.step() // trainWaitInput CTrain 支：comAble[0]=0 命中

        assertEquals(StepOutcome.CALLED, step.outcome)
        assertEquals("EVENTCOM", step.calledFunction)
        assertEquals(0L, calls.selectComValue)
        assertEquals(SystemStateCode.Train_CallEventCom, flow.state)
        assertEquals(listOf("＜コマンド連続実行：1/1＞"), host.singleLines)
    }

    @Test
    fun `CTrain 时 trainWaitInput 未命中打提示并交 USERCOM`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            functions += "SHOW_USERCOM"
            functions += "USERCOM"
            trainCount = 1
            trainNames[0] = "前戯"
        }
        val host = FakeHost()
        val flow = BeginFlow(calls, host)
        flow.select(BeginType.TRAIN)
        flow.step()
        flow.step()
        flow.step()
        flow.step()
        calls.ct = true
        calls.queue += 600L
        flow.step() // systemResult=600, count=1
        val step = flow.step()

        assertEquals(StepOutcome.CALLED, step.outcome)
        assertEquals("USERCOM", step.calledFunction)
        assertEquals(600L, calls.resultValue, "Process.cs:2372 RESULT = systemResult")
        assertEquals(SystemStateCode.Train_CallEventComEnd, flow.state)
        assertEquals(-1L, calls.selectComValue, "不可用不改 SELECTCOM")
        assertEquals(
            listOf("＜コマンド連続実行：1/1＞", "コマンドを実行できませんでした"),
            host.singleLines,
        )
    }

    @Test
    fun `CALLTRAIN 队列耗尽时 ComEnd 清 skipPrint 并派发 CALLTRAINEND`() {
        val calls = FakeCalls().apply {
            functions += "CALLTRAINEND"
            ct = true
            skip = true
            queue += 60L
            cursor = 1
        }
        val flow = BeginFlow(calls, FakeHost())
        flow.enterState(SystemStateCode.Train_CallEventComEnd)
        val step = flow.step()

        assertEquals(StepOutcome.CALLED, step.outcome)
        assertEquals("CALLTRAINEND", step.calledFunction)
        assertEquals(SystemStateCode.Train_CallEventComEnd, flow.state, "Process.cs:2446 原地返回")
        assertFalse(calls.ct)
        assertFalse(calls.skip, "Process.cs:2440 清 skipPrint")
        assertTrue(calls.queue.isEmpty())

        val tail = flow.step()
        assertEquals(StepOutcome.CONTINUE, tail.outcome)
        assertEquals(SystemStateCode.Train_CallEventTrain, flow.state)
    }

    @Test
    fun `beginShop 的 CTrain 早退先派发 CALLTRAINEND 再进 EVENTSHOP`() {
        val calls = FakeCalls().apply {
            functions += "CALLTRAINEND"
            events += "EVENTSHOP"
            ct = true
            skip = false
        }
        val flow = BeginFlow(calls, FakeHost())
        flow.enterState(SystemStateCode.Shop_Begin)

        val first = flow.step()
        assertEquals(StepOutcome.CALLED, first.outcome)
        assertEquals("CALLTRAINEND", first.calledFunction)
        assertEquals(SystemStateCode.Shop_Begin, flow.state)
        assertFalse(calls.ct)
        assertTrue(calls.skip, "ClearCommands 置 skipPrint=true 再调 CALLTRAINEND")

        val second = flow.step()
        assertEquals("EVENTSHOP", second.calledFunction)
        assertFalse(calls.skip, "Process.cs:2544 skipPrint=false")
        assertEquals(listOf("CALLTRAINEND", "EVENTSHOP"), calls.called)
    }

    @Test
    fun `beginShop 的 CTrain 在 CALLTRAINEND 缺失时同一步落回正常支`() {
        val calls = FakeCalls().apply {
            events += "EVENTSHOP"
            ct = true
        }
        val flow = BeginFlow(calls, FakeHost())
        flow.enterState(SystemStateCode.Shop_Begin)
        val step = flow.step()

        assertEquals("EVENTSHOP", step.calledFunction)
        assertFalse(calls.ct)
        assertFalse(calls.skip, "CALLTRAINEND 缺失仍落 skipPrint=false 的正规支")
        assertEquals(listOf("EVENTSHOP"), calls.called)
    }

    @Test
    fun `CTrain 时 endCallEventTrain 置 skipPrint 再派发 SHOW_STATUS`() {
        val calls = FakeCalls().apply {
            functions += "SHOW_STATUS"
            ct = true
        }
        val flow = BeginFlow(calls, FakeHost())
        flow.enterState(SystemStateCode.Train_CallEventTrain)
        val step = flow.step()

        assertEquals(StepOutcome.CALLED, step.outcome)
        assertEquals("SHOW_STATUS", step.calledFunction)
        assertEquals(SystemStateCode.Train_CallShowStatus, flow.state)
        assertTrue(calls.skip, "Process.cs:2236-2237 isCTrain ⇒ skipPrint=true")
    }

    @Test
    fun `ProcessRuntime 的 CALLTRAIN 钩子按 SELECTCOM 拷贝队列并校验长度`() {
        val store = VariableStore()
        val program = Assembler.assemble(
            """
            .func main slots=1
              _HALT
            """.trimIndent(),
        )
        val rt = ProcessRuntime(program, store, FunctionTable(emptyList()))
        store.writeInt("SELECTCOM", longArrayOf(1), 60L)
        store.writeInt("SELECTCOM", longArrayOf(2), 61L)

        val hook = rt.execContext.callTrainHook
        assertNotNull(hook)
        hook.invoke(2L)
        assertEquals(true to listOf(60L, 61L), rt.callTrainQueueForTest())
        assertFalse(
            rt.execContext.stopCallTrainHook == null,
            "STOPCALLTRAIN 钩子必须接线",
        )
        rt.execContext.stopCallTrainHook!!.invoke()
        assertEquals(false to emptyList<Long>(), rt.callTrainQueueForTest())

        val err = assertFailsWith<CodeEE> { hook.invoke(1000L) }
        assertEquals("CALLTRAIN命令的参数值超过SELECTCOM的元素数", err.message)
    }
}
