package com.kotera.port.core.sem

import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.host.InputOutcome
import com.kotera.port.core.host.InputRequest
import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.SpInputsArgument
import com.kotera.port.core.stmt.SpSwapCharaArgument
import com.kotera.port.core.stmt.SpTInputsArgument
import com.kotera.port.core.stmt.VoidArgument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * WAIT / INPUT 家族执行语义。
 * spec: FunctionIdentifier.cs:762-1099 + 2113-2529（BINPUT）。
 */
class InputStatementsTest {

    private fun inputsArg(def: Long? = null, mouse: Long? = null, canSkip: Long? = null) =
        SpInputsArgument(
            def = def?.let { com.kotera.port.core.expr.IntLiteral(it) },
            mouse = mouse?.let { com.kotera.port.core.expr.IntLiteral(it) },
            canSkip = canSkip?.let { com.kotera.port.core.expr.IntLiteral(it) },
        )

    // ---------------- WAIT 家族 ----------------

    @Test
    fun `WAIT 等待任意键且允许消息跳过`() {
        val env = SemTestEnv()
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        assertEquals(listOf(false to false), env.input.anyKeyCalls)
    }

    @Test
    fun `FORCEWAIT 禁止消息跳过中断`() {
        val env = SemTestEnv()
        env.run(instr(FunctionCode.FORCEWAIT, VoidArgument()))
        assertEquals(listOf(false to true), env.input.anyKeyCalls)
    }

    @Test
    fun `WAITANYKEY anykey 为 true`() {
        val env = SemTestEnv()
        env.run(instr(FunctionCode.WAITANYKEY, VoidArgument()))
        assertEquals(listOf(true to false), env.input.anyKeyCalls)
    }

    /**
     * 右侧选项栏的冻结入口：WAIT 系在等待前也要通知控制台（形态 = ENTER/ANY_KEY），
     * 让 `LineBufferConsoleSink.noteInputWait` 清空上一页快照，故事正文里的 `[N]` 不残留。
     */
    @Test
    fun `WAIT 等待前通知控制台清空选项快照`() {
        val env = SemTestEnv()
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        val note = env.console.waitNotes.single()
        assertEquals(InputRequest.RequestForm.ENTER_KEY, note.form)
    }

    /** 取值等待把**同一个请求**交给控制台冻结选项（INT/STR 过滤与输入队列同源）。 */
    @Test
    fun `INPUT 等待前把取值请求交给控制台冻结选项`() {
        val env = SemTestEnv()
        env.run(instr(FunctionCode.INPUT, inputsArg()))
        val note = env.console.waitNotes.single()
        assertEquals(InputRequest.RequestForm.VALUE, note.form)
        assertEquals(InputRequest.InputType.INT, note.type)
        assertEquals(env.input.requests.single(), note)
    }

    /**
     * 缺参的 `INPUT` / `INPUTS` **不带鼠标**（`InputRequest.mouseInput == false`）。
     *
     * 病灶（2026-12-10 eraKanColle 姓名屏「点不动」）：旧写法是 Kotlin 可空比较
     * `mouseTerm?.getIntValue(...) != 0L`，缺参时左边是 `null`，而 `null != 0L` 恒真
     * ⇒ 每一条无参 `INPUT`/`INPUTS` 都被标成「带鼠标」。原版口径是
     * `MouseInput = mouse != null && mouse.GetIntValue() != 0`（spec: FunctionIdentifier.cs:827-1001），
     * 缺参必假。壳层的 `InputAutoOpen.needsTyping` 正是靠这一位分辨「键盘取值」与「点击取值」，
     * 误真的那一位会让输入条在**必须打字**的页面上永远不浮出来（eraKanColle 姓名输入：
     * `SYSTEM_NEWGAME.ERB:75` 的 `CALL INPUTS_SELECT, 16` → `InPut_Select.ERB:27` 的裸 `INPUTS`）。
     */
    @Test
    fun `缺参的 INPUT 与 INPUTS 都不带鼠标`() {
        for (code in listOf(FunctionCode.INPUT, FunctionCode.INPUTS)) {
            val env = SemTestEnv()
            env.run(instr(code, inputsArg()))
            assertFalse(env.input.requests.single().mouseInput, "$code 缺 mouse 参 ⇒ 不带鼠标")
        }
    }

    /** 显式给出第 2 参时按值透传：0 = 不带，非 0 = 带（原版 `!= 0`，不是 `== 1`）。 */
    @Test
    fun `INPUT 的 mouse 参按值透传`() {
        for ((value, expected) in listOf(0L to false, 1L to true, 2L to true)) {
            val env = SemTestEnv()
            env.run(instr(FunctionCode.INPUT, inputsArg(mouse = value)))
            assertEquals(expected, env.input.requests.single().mouseInput, "mouse=$value")
        }
    }
    // ---------------- TWAIT ----------------

    /**
     * 原版只有**一次**真等待：`Console.ReadAnyKey()`（FunctionIdentifier.cs:810）与随后的
     * `Console.WaitInput(req)`（:823）都只是给控制台改字段（EmueraConsole.cs:876-895 / :858-874），
     * `DoInstruction` 不返回控制台就不重绘，所以第一次等待被第二次整个覆盖，用户答不上来；
     * 第二次是 `Timelimit = 第1参`、形态 EnterKey（第2参为 0）的限时等待。
     * 旧实现多了一次「真等一次回车」，会把 `TWAIT 1500, 0` 变成「先等按键、再等 1500ms」。
     */
    @Test
    fun `TWAIT 只有一次 EnterKey 形态限时等待并回写超时`() {
        val env = SemTestEnv(InputOutcome(isTimeout = true))
        env.run(instr(FunctionCode.TWAIT, SpSwapCharaArgument(IntLiteral(2000), IntLiteral(0))))
        assertTrue(env.input.anyKeyCalls.isEmpty(), "第 1 次 ReadAnyKey 被第 2 次 WaitInput 覆盖，不得真等（EmueraConsole.cs:864-865）")
        val req = env.input.requests.single()
        assertEquals(2000L, req.timeLimit)
        assertEquals(
            InputRequest.RequestForm.ENTER_KEY,
            req.form,
            "第2参=0 ⇒ InputType.EnterKey，不是 INT 取值请求（FunctionIdentifier.cs:814-821）",
        )
        assertTrue(env.ctx.variables.isTimeout, "超时结果要落到 ISTIMEOUT（EmueraConsole.cs:1043）")
    }

    /** y≠0 时原版把这次等待改成 Void（只等时限、不收文本），仍然只有一次（:818-821）。 */
    @Test
    fun `TWAIT y 非 0 是 Void 形态的限时等待`() {
        val env = SemTestEnv(InputOutcome(isTimeout = false))
        env.run(instr(FunctionCode.TWAIT, SpSwapCharaArgument(IntLiteral(500), IntLiteral(1))))
        assertEquals(1, env.input.requests.size, "y≠0 不得追加第二次等待")
        val req = env.input.requests.single()
        assertEquals(500L, req.timeLimit)
        assertEquals(InputRequest.RequestForm.VOID, req.form, "第2参≠0 ⇒ InputType.Void（FunctionIdentifier.cs:818-821）")
        assertFalse(req.needValue, "Void 不需要值 ⇒ 跳过态下被输入循环跑过（InputRequest.cs:31-41）")
        assertFalse(env.ctx.variables.isTimeout)
    }

    /**
     * 消息跳过中 TWAIT 不等待（:1451-1455 的 NeedValue=false 自动推进），
     * 但原版照样调了 `WaitInput` ⇒ `presetTimer`/`setTimer` 把 `isTimeout` 清零
     * （EmueraConsole.cs:866-873 / :994-996），所以 ISTIMEOUT 的旧真值在这里被抹掉。
     */
    @Test
    fun `TWAIT 在消息跳过中不等待但照旧清零 ISTIMEOUT`() {
        val env = SemTestEnv(InputOutcome(isTimeout = true))
        env.ctx.variables.isTimeout = true
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.TWAIT, SpSwapCharaArgument(IntLiteral(1000), IntLiteral(1))))
        assertTrue(env.input.requests.isEmpty(), "跳过态下这次 Void 等待被输入循环跑过")
        assertFalse(env.ctx.variables.isTimeout, "武装计时器即清零 isTimeout（EmueraConsole.cs:996）")
    }

    // ---------------- 消息跳过（MesSkip） ----------------

    @Test
    fun `WAIT 在消息跳过中不发起等待`() {
        val env = SemTestEnv()
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        assertTrue(env.input.anyKeyCalls.isEmpty(), "NeedValue=false 的等待由输入循环跑过（EmueraConsole.cs:1451-1455）")
    }

    @Test
    fun `FORCEWAIT 在消息跳过中仍等待且提交后清零`() {
        val env = SemTestEnv()
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.FORCEWAIT, VoidArgument()))
        assertEquals(listOf(false to true), env.input.anyKeyCalls, "StopMesskip 不受跳过影响")
        assertFalse(env.ctx.mesSkip, "循环后 MesSkip=false（EmueraConsole.cs:1456）")
    }

    @Test
    fun `WAIT 消费跳过提交后置 mesSkip`() {
        val env = SemTestEnv()
        env.input.nextMesSkip = true
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        assertTrue(env.ctx.mesSkip, "keySkip=true 的提交把跳过态落到 ExecContext（EmueraConsole.cs:1373）")
    }

    @Test
    fun `FORCEWAIT 的普通提交把 mesSkip 清零`() {
        val env = SemTestEnv()
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.FORCEWAIT, VoidArgument()))
        assertFalse(env.ctx.mesSkip, "FORCEWAIT 消费普通提交后跳过态结束（EmueraConsole.cs:1451-1456）")
    }

    @Test
    fun `取值输入结束后跳过态终止`() {
        val env = SemTestEnv(InputOutcome(intValue = 1))
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        assertTrue(env.input.anyKeyCalls.isEmpty(), "跳过态下 WAIT 不等待")
        env.run(instr(FunctionCode.INPUT, inputsArg()))
        assertFalse(env.ctx.mesSkip, "取值等待前的清零（EmueraConsole.cs:1451-1456）")
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        assertEquals(listOf(false to false), env.input.anyKeyCalls, "普通提交之后 WAIT 恢复等待")
    }

    @Test
    fun `取值输入消费跳过提交后 下一次 WAIT 继续跳过`() {
        val env = SemTestEnv(InputOutcome(intValue = 1))
        env.input.nextMesSkip = true
        env.run(instr(FunctionCode.INPUT, inputsArg()))
        assertTrue(env.ctx.mesSkip, "本次提交的 keySkip 在取值之后生效（EmueraConsole.cs:1373）")
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        assertTrue(env.input.anyKeyCalls.isEmpty(), "跳过态延续到下一条 WAIT")
    }

    /**
     * 快进主判据（2026-11-17 根因修复）：一次跳过态**连续跑过**所有无值等待
     * （WAIT / WAITANYKEY / TWAIT 无值形），标志不被逐次吞掉清零——原版
     * `MesSkip = false` 在 while 循环之后（EmueraConsole.cs:1451-1456 / 蛇版
     * 4.981 :1502-1515），直到撞取值等待才清零。旧口径一次长按只推进一页。
     */
    @Test
    fun `一次跳过态连续跑过无值等待直到撞取值等待`() {
        val env = SemTestEnv(InputOutcome(intValue = 7))
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        env.run(instr(FunctionCode.WAITANYKEY, VoidArgument()))
        env.run(instr(FunctionCode.TWAIT, SpSwapCharaArgument(IntLiteral(300), IntLiteral(0))))
        assertTrue(env.input.anyKeyCalls.isEmpty(), "连续无值等待全被输入循环跑过，不逐次清零")
        assertTrue(env.ctx.mesSkip, "跳过态跨连续无值等待存活")
        env.run(instr(FunctionCode.INPUT, inputsArg()))
        assertFalse(env.ctx.mesSkip, "取值等待阻塞前清标志（循环后 :1456）")
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        assertEquals(listOf(false to false), env.input.anyKeyCalls, "链终结后 WAIT 恢复阻塞")
    }

    /** FORCEWAIT（StopMesskip）终结快进链：不吞、阻塞、清标志（:1451 while 条件）。 */
    @Test
    fun `FORCEWAIT 终结快进链且其后 WAIT 恢复阻塞`() {
        val env = SemTestEnv()
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        env.run(instr(FunctionCode.FORCEWAIT, VoidArgument()))
        assertEquals(listOf(false to true), env.input.anyKeyCalls, "循环在 StopMesskip 处 break")
        assertFalse(env.ctx.mesSkip)
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        assertEquals(2, env.input.anyKeyCalls.size, "链终结后 WAIT 恢复阻塞")
    }

    /** 快进途中撞 INPUT(canSkip)：原版在 RunEmueraProgram 内读 MesSkip=true 直取默认值（:853-863）。 */
    @Test
    fun `快进连续跑过后 INPUT canSkip 取默认值`() {
        val env = SemTestEnv(InputOutcome(intValue = 99))
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.WAIT, VoidArgument()))
        env.run(instr(FunctionCode.INPUT, inputsArg(def = 42, canSkip = 1)))
        assertEquals(42L, env.store.readInt("RESULT", longArrayOf(0)), "跳过态存活到 canSkip 快路径")
        assertTrue(env.input.requests.isEmpty(), "canSkip 快路径不发起等待")
    }

    // ---------------- INPUT / INPUTS ----------------

    @Test
    fun `INPUT 结果写 RESULT`() {
        val env = SemTestEnv(InputOutcome(intValue = 123))
        env.run(instr(FunctionCode.INPUT, inputsArg()))
        assertEquals(123L, env.store.readInt("RESULT", longArrayOf(0)))
        val req = env.input.requests.single()
        assertEquals(InputRequest.InputType.INT, req.type)
        assertFalse(req.oneInput)
    }

    @Test
    fun `INPUTS 结果写 RESULTS`() {
        val env = SemTestEnv(InputOutcome(strValue = "hello"))
        env.run(instr(FunctionCode.INPUTS, inputsArg()))
        assertEquals("hello", env.store.readStr("RESULTS", longArrayOf(0)))
        assertEquals(InputRequest.InputType.STR, env.input.requests.single().type)
    }

    @Test
    fun `ONEINPUT 请求单键输入`() {
        val env = SemTestEnv(InputOutcome(intValue = 7))
        env.run(instr(FunctionCode.ONEINPUT, inputsArg()))
        val req = env.input.requests.single()
        assertTrue(req.oneInput)
        assertEquals(7L, env.store.readInt("RESULT", longArrayOf(0)))
    }

    @Test
    fun `INPUT 带默认值参数写入请求`() {
        val env = SemTestEnv(InputOutcome(intValue = 9))
        env.run(instr(FunctionCode.INPUT, inputsArg(def = 42, mouse = 1)))
        val req = env.input.requests.single()
        assertTrue(req.hasDef)
        assertEquals(42L, req.defInt)
        assertTrue(req.mouseInput)
        assertEquals(9L, env.store.readInt("RESULT", longArrayOf(0)))
    }

    @Test
    fun `INPUT 在消息跳过中直接取默认值不等待`() {
        val env = SemTestEnv()
        env.ctx.mesSkip = true
        env.run(instr(FunctionCode.INPUT, inputsArg(def = 77, canSkip = 1)))
        assertTrue(env.input.requests.isEmpty())
        assertEquals(77L, env.store.readInt("RESULT", longArrayOf(0)))
    }

    // ---------------- 带鼠标 INPUT 的附加槽（玩家子选单案） ----------------

    /**
     * `QOL_USERCOM.ERB @COM_OPTION` 的读法：
     * ```
     * INPUT -1, 1
     * INPUT_VALUES = RESULT
     * MOUSE_BTN = RESULT:1
     * IF MOUSE_BTN == 1
     *     SETVAR @"COM_ALTER_{COM_ID}", INPUT_VALUES
     * ```
     * 原版 `MainWindow.cs:834/:847` 在带鼠标等待下点按钮先写 `RESULTS:1 = selectedString`
     * 与 `RESULT:1 = 1`（左键），之后 `PressEnterKey` 才把按钮值交到 `RESULT:0`。
     * 旧 sem 只写主槽 ⇒ `MOUSE_BTN` 恒为 0，敬茶/演奏的「+」子选单点了没反应。
     */
    @Test
    fun `带鼠标 INPUT 的按钮点击把左键位写进 RESULT 1`() {
        val env = SemTestEnv(
            InputOutcome(
                intValue = 2,
                writesStr = false,
                resultIntSlots = mapOf(1 to 1L),
                resultStrSlots = mapOf(1 to "2"),
            ),
        )
        env.run(instr(FunctionCode.INPUT, inputsArg(mouse = 1)))

        assertTrue(env.input.requests.single().mouseInput)
        assertEquals(2L, env.store.readInt("RESULT", longArrayOf(0)), "按钮值 → RESULT")
        assertEquals(1L, env.store.readInt("RESULT", longArrayOf(1)), "左键位 → RESULT:1")
        assertEquals("2", env.store.readStr("RESULTS", longArrayOf(1)), "按钮文本 → RESULTS:1")
    }

    /**
     * 附加槽回写挂在 `waitInput` 单一汇聚点 ⇒ 扁平直读通道同口径，
     * 不会因产物路径不同又出现「PC 侧能切、Android 侧切不动」这类分叉。
     */
    @Test
    fun `带鼠标 INPUT 的附加槽在扁平通道同样回写`() {
        val env = SemTestEnv(
            InputOutcome(
                intValue = 3,
                writesStr = false,
                resultIntSlots = mapOf(1 to 1L),
                resultStrSlots = mapOf(1 to "3"),
            ),
        )
        env.runFlat(instr(FunctionCode.INPUT, inputsArg(mouse = 1)))

        assertEquals(3L, env.store.readInt("RESULT", longArrayOf(0)))
        assertEquals(1L, env.store.readInt("RESULT", longArrayOf(1)))
        assertEquals("3", env.store.readStr("RESULTS", longArrayOf(1)))
    }

    /** 键盘交付（附加槽为空）不得改写 `RESULT:1` 旧值：普通回车不能被误判成鼠标左键。 */
    @Test
    fun `键盘交付不带附加槽时不改写 RESULT 1 旧值`() {
        val env = SemTestEnv(InputOutcome(intValue = 7, writesStr = false))
        env.store.writeInt("RESULT", longArrayOf(1), 42L)
        env.store.writeStr("RESULTS", longArrayOf(1), "旧值")

        env.run(instr(FunctionCode.INPUT, inputsArg(mouse = 1)))

        assertEquals(7L, env.store.readInt("RESULT", longArrayOf(0)))
        assertEquals(42L, env.store.readInt("RESULT", longArrayOf(1)))
        assertEquals("旧值", env.store.readStr("RESULTS", longArrayOf(1)))
    }

    /**
     * 与语料逐字同形：`INPUT -1, 1` 的默认值 `-1` 与鼠标位共存；点中第 0 个选项
     * （`VALID_OPT:0` → 文本 "0"）时 `INRANGE(RESULT, 0, OPTIONNUM)` 必须成立，
     * 且 `MOUSE_BTN = RESULT:1` 为 1 ⇒ `SETVAR "COM_ALTER_…"` 才会执行。
     */
    @Test
    fun `INPUT -1 1 的默认值与鼠标位共存 选项 0 仍写左键位`() {
        val env = SemTestEnv(
            InputOutcome(
                intValue = 0,
                writesStr = false,
                resultIntSlots = mapOf(1 to 1L),
                resultStrSlots = mapOf(1 to "0"),
            ),
        )
        env.run(instr(FunctionCode.INPUT, inputsArg(def = -1, mouse = 1)))

        val request = env.input.requests.single()
        assertTrue(request.mouseInput, "第 2 参 = 1 ⇒ 带鼠标等待")
        assertTrue(request.hasDef, "第 1 参 = -1 ⇒ 有默认值")
        assertEquals(-1L, request.defInt)
        assertEquals(0L, env.store.readInt("RESULT", longArrayOf(0)), "选项 0 → RESULT")
        assertEquals(1L, env.store.readInt("RESULT", longArrayOf(1)), "左键位 → RESULT:1")
    }

    // ---------------- TINPUT 家族 ----------------

    @Test
    fun `TINPUT 限时与默认值语义`() {
        val env = SemTestEnv(InputOutcome(intValue = 5, isTimeout = true))
        env.run(
            instr(
                FunctionCode.TINPUT,
                SpTInputsArgument(
                    time = com.kotera.port.core.expr.IntLiteral(2000),
                    def = com.kotera.port.core.expr.IntLiteral(11),
                    disp = null,
                    timeout = null,
                    mouse = null,
                    canSkip = null,
                ),
            ),
        )
        val req = env.input.requests.single()
        assertEquals(2000L, req.timeLimit)
        assertTrue(req.hasDef)
        assertEquals(11L, req.defInt)
        assertTrue(req.displayTime) // disp 缺省为显示
        assertEquals(env.ctx.config.timeupLabel, req.timeUpMessage)
        assertEquals(5L, env.store.readInt("RESULT", longArrayOf(0)))
        assertTrue(env.ctx.variables.isTimeout)
    }

    @Test
    fun `TINPUTS 超时提示语自定义`() {
        val env = SemTestEnv(InputOutcome(strValue = "s"))
        env.run(
            instr(
                FunctionCode.TINPUTS,
                SpTInputsArgument(
                    time = com.kotera.port.core.expr.IntLiteral(100),
                    def = com.kotera.port.core.expr.StrLiteral("d"),
                    disp = com.kotera.port.core.expr.IntLiteral(0),
                    timeout = com.kotera.port.core.expr.StrLiteral("超时啦"),
                    mouse = null,
                    canSkip = null,
                ),
            ),
        )
        val req = env.input.requests.single()
        assertEquals("超时啦", req.timeUpMessage)
        assertFalse(req.displayTime)
        assertEquals("d", req.defStr)
        assertEquals("s", env.store.readStr("RESULTS", longArrayOf(0)))
    }

    /**
     * TINPUT 的 CanSkip 快速路径原版**不调** `WaitInput`（FunctionIdentifier.cs:1034-1044：
     * 直接写 RESULT/RESULT_ARRAY[1] 默认值后收工）⇒ `presetTimer` 不挂（EmueraConsole.cs:866-873）
     * ⇒ `setTimer` 不跑 ⇒ `isTimeout` 一个字节都不动，旧值原样保留。
     * 与「真等待路径武装即清零」（:994-996）互为对照，是 ISTIMEOUT 复位点逐点对齐的一环。
     */
    @Test
    fun `TINPUT 消息跳过快速路径不动 ISTIMEOUT`() {
        val env = SemTestEnv()
        env.ctx.variables.isTimeout = true
        env.ctx.mesSkip = true
        env.run(
            instr(
                FunctionCode.TINPUT,
                SpTInputsArgument(
                    time = com.kotera.port.core.expr.IntLiteral(1000),
                    def = com.kotera.port.core.expr.IntLiteral(55),
                    disp = null,
                    timeout = null,
                    mouse = com.kotera.port.core.expr.IntLiteral(0),
                    canSkip = com.kotera.port.core.expr.IntLiteral(1),
                ),
            ),
        )
        assertTrue(env.input.requests.isEmpty(), "CanSkip 路径不发起等待（FunctionIdentifier.cs:1034-1044）")
        assertEquals(55L, env.store.readInt("RESULT", longArrayOf(0)), "mouse=0 ⇒ 写 RESULT 默认值（:1036-1038）")
        assertTrue(
            env.ctx.variables.isTimeout,
            "没有 WaitInput ⇒ setTimer 不跑 ⇒ 旧值保留（EmueraConsole.cs:866-873/994-996）",
        )
    }

    // ---------------- 其他输入 ----------------

    @Test
    fun `INPUTANY 整数交付只写 RESULT 不改 RESULTS`() {
        val env = SemTestEnv(InputOutcome(intValue = 3, strValue = "any"))
        env.store.writeStr("RESULTS", longArrayOf(0), "旧值")
        env.run(instr(FunctionCode.INPUTANY, VoidArgument()))
        assertEquals(3L, env.store.readInt("RESULT", longArrayOf(0)))
        assertEquals(
            "旧值",
            env.store.readStr("RESULTS", longArrayOf(0)),
            "AnyValue 分支整数/字符串二选一交付（EmueraConsole.cs:1256-1274），本移植只产整数交付",
        )
    }

    /**
     * 非限时等待不改写 ISTIMEOUT：原版 `isTimeout` 只在限时等待开始时被 `setTimer()` 清零
     * （`presetTimer` 仅 `Timelimit > 0` 才挂起，EmueraConsole.cs:866-873 / :994-996），
     * INPUT 系不带时限 ⇒ 上一次限时等待留下的旧值一直保留到下一次限时等待。
     */
    @Test
    fun `INPUT 不改写 ISTIMEOUT 旧值`() {
        val env = SemTestEnv(InputOutcome(intValue = 1))
        env.ctx.variables.isTimeout = true
        env.run(instr(FunctionCode.INPUT, inputsArg()))
        assertTrue(env.ctx.variables.isTimeout, "INPUT 不改写 isTimeout（EmueraConsole.cs:866-873/994-996）")
        assertEquals(1L, env.store.readInt("RESULT", longArrayOf(0)))
    }

    /**
     * INPUTMOUSEKEY 超时走 `endTimer` 的 PrimitiveMouseKey 分支（EmueraConsole.cs:1044-1048）：
     * `InputMouseKey(4, 0, 0, 0, 0, 0)` → `InputResult5` 整组写 RESULT:0..5
     * （Process.cs:393-401），r0 = 4 是「超时交付」类型位。
     */
    @Test
    fun `INPUTMOUSEKEY 超时写 RESULT 类型位 4 其余清零`() {
        val env = SemTestEnv(InputOutcome(isTimeout = true))
        env.store.writeInt("RESULT", longArrayOf(1), 9L)
        env.run(instr(FunctionCode.INPUTMOUSEKEY, intArg(1000)))
        assertTrue(env.ctx.variables.isTimeout)
        assertEquals(4L, env.store.readInt("RESULT", longArrayOf(0)), "超时交付类型位（EmueraConsole.cs:1046）")
        for (i in 1L..5L) {
            assertEquals(0L, env.store.readInt("RESULT", longArrayOf(i)), "RESULT:$i 整组清零（Process.cs:393-401）")
        }
    }

    @Test
    fun `INPUTMOUSEKEY 无时限参数时不限时`() {
        val env = SemTestEnv(InputOutcome(intValue = 7))
        env.run(instr(FunctionCode.INPUTMOUSEKEY, VoidArgument()))
        assertEquals(-1L, env.input.requests.single().timeLimit, "缺参 = num=0 ⇒ Timelimit 保持 -1（FunctionIdentifier.cs:2081-2085）")
        assertEquals(7L, env.store.readInt("RESULT", longArrayOf(0)))
        assertFalse(env.ctx.variables.isTimeout, "非限时交付不改写 isTimeout")
    }

    @Test
    fun `BINPUT 先换行再等待`() {
        val env = SemTestEnv(InputOutcome(intValue = 1))
        env.run(instr(FunctionCode.BINPUT, inputsArg(def = 2)))
        assertEquals(listOf("newLine"), env.console.events)
        assertEquals(1L, env.store.readInt("RESULT", longArrayOf(0)))
    }

    @Test
    fun `AWAIT 延迟并校验范围`() {
        val env = SemTestEnv()
        val delays = mutableListOf<Long>()
        env.ctx = ExecContext(
            variables = env.store,
            eval = TestEvalContext(env.store),
            console = env.console,
            input = env.input,
            timer = object : com.kotera.port.core.host.TimerSink {
                override fun delay(millis: Long) {
                    delays.add(millis)
                }
            },
        )
        env.run(instr(FunctionCode.AWAIT, intArg(500)))
        assertEquals(listOf(500L), delays)
        org.junit.jupiter.api.assertThrows<com.kotera.port.core.err.CodeEE> {
            env.run(instr(FunctionCode.AWAIT, intArg(-1)))
        }
    }

    /**
     * M10-AWAIT：`AWAIT` 必须计成死循环闸的让出边界。
     *
     * 原版把死循环保护的复位点**唯一地**放在 `EmueraConsole.Await` 里
     * （`Process.cs:487-491` 的 `UpdateCheckInfiniteLoopState()` 全工程只被
     * `EmueraConsole.cs:849` 调用一次）。本移植若不把 `AWAIT` 记成边界，
     * `@BADAPPLE`（`TITLE.ERB:123`，`FOR count, 1, 6573` 每帧 `AWAIT`/`AWAIT 16`）
     * 这种整段只靠帧让出的动画会在一次 run 里攒满段落计数撞 `StepLimitExceeded`。
     */
    @Test
    fun `AWAIT 每次执行都推进让出边界计数`() {
        val env = SemTestEnv()
        env.ctx = ExecContext(
            variables = env.store,
            eval = TestEvalContext(env.store),
            console = env.console,
            input = env.input,
            timer = object : com.kotera.port.core.host.TimerSink {
                override fun delay(millis: Long) {}
            },
        )
        assertEquals(0L, env.executor.yieldBoundaryCount, "起点：还没跨任何边界")
        env.run(instr(FunctionCode.AWAIT, intArg(16)))
        env.run(instr(FunctionCode.AWAIT, intArg(0)))
        assertEquals(2L, env.executor.yieldBoundaryCount, "两帧 AWAIT ⇒ 两次段落交界")
        org.junit.jupiter.api.assertThrows<com.kotera.port.core.err.CodeEE> {
            env.run(instr(FunctionCode.AWAIT, intArg(-1)))
        }
        assertEquals(2L, env.executor.yieldBoundaryCount, "参数非法的 AWAIT 没有发生让出，不得记账")
    }
}
