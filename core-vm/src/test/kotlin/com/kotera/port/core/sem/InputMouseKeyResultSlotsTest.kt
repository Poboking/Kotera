package com.kotera.port.core.sem

import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.proc.QueueInputSink
import com.kotera.port.core.stmt.ArgValueType
import com.kotera.port.core.stmt.ExpressionsArgument
import com.kotera.port.core.stmt.FunctionCode
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * CAP-73b：CBG 按钮点击经 [QueueInputSink] → 语句层 `INPUTMOUSEKEY` → `RESULT:0..5` 的整组写回闭环。
 *
 * 蛇版锚（`reference/emuera-skia-4.981`）：
 * - `Emuera/UI/Game/EmueraConsole.cs:1377`：
 *   `InputMouseKey(1, (int)button, clientPoint.X, clientPoint.Y, buttonNum, 0)`；
 * - `EmueraConsole.cs:1341-1342`：`clientPoint.Y = point.Y - ClientHeight`（底左原点负 Y）；
 * - `Process.cs:306-315`（`Emuera/Runtime/Script/Process.cs`）：`result[0..5]` 依次写
 *   `(类型, 按钮位, clientX, 底左Y, 取色值, 0)`。
 */
class InputMouseKeyResultSlotsTest {

    private companion object {
        const val CBG_COLOR: Long = 0x00123456L
        const val CLIENT_X: Int = 120
        const val CLIENT_Y_TOP: Int = 300
        const val CLIENT_HEIGHT: Int = 900
    }

    private fun newEnvWithQueue(): Pair<SemTestEnv, QueueInputSink> {
        val sink = QueueInputSink()
        val env = SemTestEnv()
        env.ctx = ExecContext(
            variables = env.store,
            eval = TestEvalContext(env.store),
            console = env.console,
            input = sink,
        )
        return env to sink
    }

    private fun assertSixTuple(store: com.kotera.port.core.vars.VariableStore) {
        val expected = listOf(1L, 0x100000L, 120L, -600L, CBG_COLOR, 0L)
        for (slot in 0..5) {
            assertEquals(expected[slot], store.readInt("RESULT", longArrayOf(slot.toLong())), "RESULT:$slot")
        }
    }

    private fun mouseKeyStmt() = instr(
        FunctionCode.INPUTMOUSEKEY,
        ExpressionsArgument(listOf(ArgValueType.INT), listOf(IntLiteral(0L))),
    )

    @Test
    fun cbgClick_writesFullInputResult5Tuple_objectTree() {
        val (env, sink) = newEnvWithQueue()
        sink.submitCbgButtonValue(
            CBG_COLOR,
            clientX = CLIENT_X,
            clientYFromTop = CLIENT_Y_TOP,
            clientHeightPx = CLIENT_HEIGHT,
        )
        env.run(mouseKeyStmt())
        assertSixTuple(env.store)
    }

    @Test
    fun cbgClick_writesFullInputResult5Tuple_flat() {
        val (env, sink) = newEnvWithQueue()
        sink.submitCbgButtonValue(
            CBG_COLOR,
            clientX = CLIENT_X,
            clientYFromTop = CLIENT_Y_TOP,
            clientHeightPx = CLIENT_HEIGHT,
        )
        env.runFlat(mouseKeyStmt())
        assertSixTuple(env.store)
    }
}
