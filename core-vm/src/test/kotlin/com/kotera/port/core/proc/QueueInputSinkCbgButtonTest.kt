package com.kotera.port.core.proc

import com.kotera.port.core.host.InputOutcome
import com.kotera.port.core.host.InputRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CAP-73b：CBG 按钮值与鼠标键等待的交付 / 丢弃 / 跨等待残留闭环。
 *
 * C# 锚（4.981 蛇版 `reference/emuera-skia-4.981`）：
 * - `EmueraConsole.cs:1336-1338`：`MouseDown` 一进门 `if (!IsWaitingPrimitive) return;`，
 *   CBG 取色与 `InputMouseKey` 全在这道闸之后 ⇒ 只有 INPUTMOUSEKEY 等待消费按钮值；
 * - `EmueraConsole.cs:1344-1355`：`pixel.A == 255` 才命中，值 = `pixel.ToArgb() & 0xFFFFFF`；
 * - `EmueraConsole.cs:1341-1342`、`:1368-1378`：底左原点负 Y（`clientPoint.Y = point.Y - ClientHeight`），
 *   无文本 `selectingButton` 时调 `InputMouseKey(1, (int)button, clientPoint.X, clientPoint.Y, buttonNum, 0)`；
 * - `Process.cs:306-315`：`InputResult5` 把六元组整组写进 `RESULT[0..5]`。
 *
 * 移植侧分派口径落在 [QueueInputSink.interpretCbgButton]：仅
 * [InputRequest.RequestForm.PRIMITIVE_MOUSE_KEY] 交付（`RESULT:0 = 1` 走主通道、`1..5` 走
 * [InputOutcome.resultIntSlots]），其余形态出队丢弃、不留给下一次等待。
 *
 * 测试纪律：`waitInput` 在队空且非限时路径上会阻塞；限时等待用默认真实时钟 + 小真实限时，
 * 可能阻塞的等待一律放进后台线程 join（3 s 上限），禁止在 JUnit 主线程裸调空队列阻塞等待。
 */
class QueueInputSinkCbgButtonTest {

    private companion object {
        /** 取色图命中值（`& 0xFFFFFF` 之后），RGB 形态。 */
        const val CBG_VALUE: Long = 0x00FF00A5

        /** 真实毫秒限时：真机/CI 上几毫秒即超时，避免假时钟把截止点钉死。 */
        const val SHORT_TIMEOUT_MS: Long = 5L

        private fun primitiveRequest(timeLimit: Long = -1L) = InputRequest(
            type = InputRequest.InputType.INT,
            form = InputRequest.RequestForm.PRIMITIVE_MOUSE_KEY,
            timeLimit = timeLimit,
        )

        /** 后台线程跑一次可能阻塞的等待，join 收口；返回产出（join 超时即判死锁）。 */
        private fun runWait(sink: QueueInputSink, request: InputRequest): InputOutcome {
            var outcome: InputOutcome? = null
            val thread = Thread { outcome = sink.waitInput(request) }
                .apply { name = "cap73b-wait" }
            thread.start()
            thread.join(3_000L)
            assertFalse(thread.isAlive, "waitInput 3 s 内未返回，疑似阻塞死等；join 后线程仍存活")
            return outcome!!
        }
    }

    @Test
    fun cbgButtonValue_deliveredInPrimitiveMouseKeyWait() {
        val sink = QueueInputSink()
        sink.submitCbgButtonValue(CBG_VALUE, clientX = 120, clientYFromTop = 300, clientHeightPx = 900)

        val outcome = sink.waitInput(primitiveRequest())

        // InputResult5(1, MouseButtons.Left, 120, 300 - 900, buttonNum, 0)（Process.cs:309-314）
        assertEquals(1L, outcome.intValue)
        assertTrue(outcome.writesInt)
        assertFalse(outcome.writesStr)
        assertFalse(outcome.isTimeout)
        assertEquals(
            mapOf(1 to 0x100000L, 2 to 120L, 3 to -600L, 4 to CBG_VALUE, 5 to 0L),
            outcome.resultIntSlots,
        )
        assertEquals(0, sink.pendingCount)
    }

    @Test
    fun cbgButtonValue_discardedInValueIntWait() {
        val sink = QueueInputSink()
        // 陈旧 CBG 条目先入队；紧随一条合法整数提交，等待方应当把 CBG 丢弃后吃进这条整数。
        sink.submitCbgButtonValue(CBG_VALUE)
        sink.submit("42")

        val outcome = sink.waitInput(
            InputRequest(InputRequest.InputType.INT, InputRequest.RequestForm.VALUE),
        )

        assertEquals(42L, outcome.intValue)
        assertEquals(0, sink.pendingCount)
    }

    @Test
    fun cbgButtonValue_discardedInEnterKeyWait() {
        val sink = QueueInputSink()
        sink.submitCbgButtonValue(CBG_VALUE)
        sink.submit("x")

        val outcome = sink.waitInput(
            InputRequest(InputRequest.InputType.STR, InputRequest.RequestForm.ENTER_KEY),
        )

        // 回车推进不写 RESULT/RESULTS（switch 无对应 case）。
        assertFalse(outcome.writesInt)
        assertFalse(outcome.writesStr)
        assertEquals(0, sink.pendingCount)
    }

    @Test
    fun cbgButtonValue_discardedInAnyValueWait() {
        val sink = QueueInputSink()
        sink.submitCbgButtonValue(CBG_VALUE)
        sink.submit("7")

        val outcome = sink.waitInput(
            InputRequest(InputRequest.InputType.INT, InputRequest.RequestForm.ANY_VALUE),
        )

        assertEquals(7L, outcome.intValue)
        assertEquals(0, sink.pendingCount)
    }

    @Test
    fun cbgButtonValue_notResidueAcrossWaits() {
        val sink = QueueInputSink()
        sink.submitCbgButtonValue(CBG_VALUE)
        sink.waitInput(primitiveRequest())

        // 跨到一个回车等待：队列里不应残留上一轮的 CBG 值自动推进。
        sink.submit("keep")
        val outcome = sink.waitInput(
            InputRequest(InputRequest.InputType.STR, InputRequest.RequestForm.ENTER_KEY),
        )

        assertFalse(outcome.writesInt)
        assertFalse(outcome.writesStr)
        assertEquals(0, sink.pendingCount)
    }

    @Test
    fun timeoutIsStickyWithinWaitButResetOnNextWait() {
        val sink = QueueInputSink()

        // 第一次限时等待：无提交，计时器先到 ⇒ 超时交付（事件类型位 = 4，见 :1044-1056）。
        val timed = runWait(sink, primitiveRequest(SHORT_TIMEOUT_MS))
        assertTrue(timed.isTimeout)
        assertEquals(4L, timed.intValue)

        // 第二次等待：粘滞位只在本条等待内成立；新等待局部 timerFired 必须复位。
        sink.submitCbgButtonValue(CBG_VALUE)
        val next = sink.waitInput(primitiveRequest())

        assertEquals(1L, next.intValue)
        assertEquals(CBG_VALUE, next.resultIntSlots[4])
        assertFalse(next.isTimeout)
    }

    @Test
    fun lateEntryAfterTimeout_leavesForNextWait() {
        val sink = QueueInputSink()

        // 第一次限时等待：队空，计时器先到 ⇒ 超时交付，不吞掉之后才到的提交。
        val timed = runWait(sink, primitiveRequest(SHORT_TIMEOUT_MS))
        assertTrue(timed.isTimeout)
        assertEquals(0, sink.pendingCount)

        // 超时收尾之后玩家才按下的提交，进下一次等待消费（不被上一轮超时误清）。
        sink.submit("late")
        val next = sink.waitInput(
            InputRequest(InputRequest.InputType.STR, InputRequest.RequestForm.ENTER_KEY),
        )
        assertFalse(next.writesInt)
        assertFalse(next.writesStr)
        assertEquals(0, sink.pendingCount)
    }
}
