package com.kotera.port.core.sem

import com.kotera.port.core.stmt.FunctionCode
import com.kotera.port.core.stmt.VoidArgument
import com.kotera.port.core.vars.CharacterTemplate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * UPCHECK / CUPCHECK 语义（Process.ScriptProc.cs:246-254 → VariableEvaluator.cs:1528-1625）：
 * 两条路（对象树 / 扁平）一致，参数结算、清零范围、越界与 skipPrint 口径逐项钉住。
 */
class UpCheckTest {

    private fun envWithChara(): SemTestEnv {
        val env = SemTestEnv()
        env.store.registerTemplate(CharacterTemplate(no = 0, name = "T0", csvNo = 0))
        env.store.addCharacter(0)
        env.store.registry.csvTable("PALAM").set(0, "快感")
        env.store.writeInt("TARGET", longArrayOf(0), 0)
        return env
    }

    @Test
    fun `UPCHECK 将 UP DOWN 结算进 TARGET 的 PALAM 并清零两表`() {
        val tree = envWithChara()
        val flat = envWithChara()
        for (env in listOf(tree, flat)) {
            env.store.writeInt("UP", longArrayOf(0), 10)
            env.store.writeInt("DOWN", longArrayOf(0), 3)
            env.store.writeInt("UP", longArrayOf(1), 4)
            env.store.writeInt("PALAM", longArrayOf(0, 0), 100)
            env.store.writeInt("PALAM", longArrayOf(0, 1), 50)
        }
        val stmt = instr(FunctionCode.UPCHECK, VoidArgument())
        tree.run(stmt)
        flat.runFlat(stmt)

        assertEquals(107L, tree.store.readInt("PALAM", longArrayOf(0, 0)))
        assertEquals(54L, tree.store.readInt("PALAM", longArrayOf(0, 1)))
        assertEquals(0L, tree.store.readInt("UP", longArrayOf(0)))
        assertEquals(0L, tree.store.readInt("UP", longArrayOf(1)))
        assertEquals(0L, tree.store.readInt("DOWN", longArrayOf(0)))
        assertEquals(listOf("print(快感 100+10-3=107)", "newLine", "print( 50+4=54)", "newLine"), tree.console.events)
        // 两路一致
        assertEquals(tree.console.events, flat.console.events)
        assertEquals(107L, flat.store.readInt("PALAM", longArrayOf(0, 0)))
        assertEquals(0L, flat.store.readInt("UP", longArrayOf(0)))
    }

    @Test
    fun `UPCHECK skipPrint 只结算不打印`() {
        val env = envWithChara()
        env.ctx.skipPrint = true
        env.store.writeInt("UP", longArrayOf(0), 5)
        env.store.writeInt("PALAM", longArrayOf(0, 0), 10)
        env.run(instr(FunctionCode.UPCHECK, VoidArgument()))
        assertEquals(15L, env.store.readInt("PALAM", longArrayOf(0, 0)))
        assertEquals(0L, env.store.readInt("UP", longArrayOf(0)))
        assertTrue(env.console.events.isEmpty(), "skipPrint 不得输出：${env.console.events}")
    }

    @Test
    fun `UPCHECK TARGET 越界仍清 UP DOWN 但不动 PALAM`() {
        val env = envWithChara()
        env.store.writeInt("TARGET", longArrayOf(0), 9)
        env.store.writeInt("UP", longArrayOf(0), 10)
        env.store.writeInt("DOWN", longArrayOf(0), 2)
        env.store.writeInt("PALAM", longArrayOf(0, 0), 100)
        env.run(instr(FunctionCode.UPCHECK, VoidArgument()))
        assertEquals(100L, env.store.readInt("PALAM", longArrayOf(0, 0)))
        assertEquals(0L, env.store.readInt("UP", longArrayOf(0)))
        assertEquals(0L, env.store.readInt("DOWN", longArrayOf(0)))
        assertTrue(env.console.events.isEmpty())
    }

    @Test
    fun `CUPCHECK 结算指定角色 CUP CDOWN 并只清该角色`() {
        val tree = envWithChara()
        val flat = envWithChara()
        for (env in listOf(tree, flat)) {
            env.store.registerTemplate(CharacterTemplate(no = 1, name = "T1", csvNo = 1))
            env.store.addCharacter(1)
            env.store.writeInt("PALAM", longArrayOf(0, 0), 20)
            env.store.writeInt("CUP", longArrayOf(0, 0), 7)
            env.store.writeInt("CDOWN", longArrayOf(0, 0), 2)
            env.store.writeInt("CUP", longArrayOf(1, 0), 9)
        }
        val stmt = instr(FunctionCode.CUPCHECK, intArg(0))
        tree.run(stmt)
        flat.runFlat(stmt)

        assertEquals(25L, tree.store.readInt("PALAM", longArrayOf(0, 0)))
        assertEquals(0L, tree.store.readInt("CUP", longArrayOf(0, 0)))
        assertEquals(0L, tree.store.readInt("CDOWN", longArrayOf(0, 0)))
        assertEquals(9L, tree.store.readInt("CUP", longArrayOf(1, 0)), "其他角色 CUP 不受影响")
        assertEquals(listOf("print(快感 20+7-2=25)", "newLine"), tree.console.events)
        assertEquals(tree.console.events, flat.console.events)
        assertEquals(25L, flat.store.readInt("PALAM", longArrayOf(0, 0)))
    }

    @Test
    fun `CUPCHECK 目标越界直接 no-op 且不清 CUP`() {
        val env = envWithChara()
        env.store.writeInt("PALAM", longArrayOf(0, 0), 20)
        env.store.writeInt("CUP", longArrayOf(0, 0), 7)
        env.run(instr(FunctionCode.CUPCHECK, intArg(5)))
        assertEquals(20L, env.store.readInt("PALAM", longArrayOf(0, 0)))
        assertEquals(7L, env.store.readInt("CUP", longArrayOf(0, 0)))
        assertTrue(env.console.events.isEmpty())
    }
}
