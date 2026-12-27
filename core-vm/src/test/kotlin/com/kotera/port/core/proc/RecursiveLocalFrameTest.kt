package com.kotera.port.core.proc

import com.kotera.port.core.code.Program
import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 局部变量**按调用帧独立**（语义漂移裁决 V2：Kotlin 旧实现按函数键共享 LOCAL/ARG/LOCALF）。
 *
 * C# 锚（4.981）：
 * - `ExecutionContext.cs:10-15` 字段 LocalIntegers/ArgIntegers/LocalStrings/ArgStrings/
 *   LocalFloats/ArgFloats 挂在上下文对象上；
 * - `Process.State.cs:650-651` 每次 CALL 新建 ExecutionContext 并压栈；
 * - `VariableToken.cs:1694-1728` LocalInt1DVariableToken.GetArrayLocal 取当前 ctx 的数组
 *   （同函数递归里 `ctx.Function.LabelName == subID` ⇒ 当前被调帧自己的数组）；
 * - `VariableToken.cs:1737-1742` SetDefault 只清当前 ctx 的数组。
 *
 * 修复前：FACT(5) 递归共享 ARG，内层 CALL 把 ARG 写成 1，外层 `ARG * RESULT` 得 1
 * （oracle：Kotlin=1 / C#=120）。修复后以下用例全绿。
 */
class RecursiveLocalFrameTest {

    private class Rig(
        val program: Program,
        val runtime: ProcessRuntime,
        val store: VariableStore,
    )

    private fun compileRig(
        bodies: LinkedHashMap<String, List<String>>,
        entry: String,
        sigs: Map<String, FuncSig> = emptyMap(),
    ): Rig {
        val parser = LineParser()
        val compiler = ErbProgramCompiler()
        for ((name, lines) in bodies) {
            val stmts = lines.mapIndexed { i, text -> parser.parseCodeLine(text, i + 1) }
            compiler.compileFunction(sigs[name] ?: FuncSig(name, arity = 0), stmts)
        }
        val program = compiler.build(entry)
        val metas = program.functions.mapIndexed { i, info ->
            FuncMeta(index = i, key = info.upperKey, name = info.name)
        }
        val store = VariableStore()
        val runtime = ProcessRuntime(program, store, FunctionTable(metas))
        return Rig(program, runtime, store)
    }

    private fun run(
        bodies: LinkedHashMap<String, List<String>>,
        entry: String,
        sigs: Map<String, FuncSig> = emptyMap(),
    ): Rig {
        val rig = compileRig(bodies, entry, sigs)
        rig.runtime.execute()
        return rig
    }

    /** 递归阶乘：MAIN: CALL FACT(5) ⇒ RESULT = 120（C# 值；旧 Kotlin 得 1）。 */
    @Test
    fun recursiveFactorialReturns120() {
        val rig = run(
            linkedMapOf(
                "MAIN" to listOf("CALL FACT(5)", "PRINTFORML result={RESULT:0}"),
                "FACT" to listOf(
                    "IF ARG:0 <= 1",
                    "RETURN 1",
                    "ENDIF",
                    "CALL FACT(ARG:0 - 1)",
                    "RETURN ARG:0 * RESULT:0",
                ),
            ),
            "MAIN",
            mapOf("FACT" to FuncSig("FACT", arity = 1, paramNames = listOf("ARG"))),
        )
        assertTrue(rig.runtime.output.toString().contains("result=120"), "输出: ${rig.runtime.output}")
    }

    /** 递归参数现场：每层 in 打印自己的 ARG，返回后 back 打印的仍是本层 ARG。 */
    @Test
    fun recursiveArgTraceIsPerFrame() {
        val rig = run(
            linkedMapOf(
                "MAIN" to listOf("CALL F(3)", "PRINTFORML main={RESULT:0}"),
                "F" to listOf(
                    "PRINTFORML in={ARG:0}",
                    "IF ARG:0 <= 1",
                    "RETURN 1",
                    "ENDIF",
                    "CALL F(ARG:0 - 1)",
                    "PRINTFORML back={ARG:0} r={RESULT:0}",
                    "RETURN ARG:0 * RESULT:0",
                ),
            ),
            "MAIN",
            mapOf("F" to FuncSig("F", arity = 1, paramNames = listOf("ARG"))),
        )
        val lines = rig.runtime.output.toString().lines().filter { it.isNotBlank() }
        assertEquals(
            listOf("in=3", "in=2", "in=1", "back=2 r=1", "back=3 r=2", "main=6"),
            lines,
            "递归 ARG/RESULT 现场",
        )
    }

    /** 嵌套 CALL 的 LOCAL：内层改写自己的 LOCAL 不影响外层。 */
    @Test
    fun nestedLocalIsPerFrame() {
        val rig = run(
            linkedMapOf(
                "MAIN" to listOf("CALL OUT", "PRINTFORML done"),
                "OUT" to listOf("LOCAL:0 = 7", "CALL INNER", "PRINTFORML out={LOCAL:0}"),
                "INNER" to listOf("LOCAL:0 = 9", "PRINTFORML inner={LOCAL:0}"),
            ),
            "MAIN",
        )
        val lines = rig.runtime.output.toString().lines().filter { it.isNotBlank() }
        assertEquals(listOf("inner=9", "out=7", "done"), lines, "嵌套 LOCAL 隔离")
    }

    /** 字符串局部 LOCALS 同样按帧独立。 */
    @Test
    fun nestedStringLocalIsPerFrame() {
        val rig = run(
            linkedMapOf(
                "MAIN" to listOf("CALL SOUT", "PRINTFORML done"),
                "SOUT" to listOf("LOCALS:0 = \"outer\"", "CALL SINNER", "PRINTFORML out=%LOCALS:0%"),
                "SINNER" to listOf("LOCALS:0 = \"inner\"", "PRINTFORML inner=%LOCALS:0%"),
            ),
            "MAIN",
        )
        val lines = rig.runtime.output.toString().lines().filter { it.isNotBlank() }
        assertEquals(listOf("inner=\"inner\"", "out=\"outer\"", "done"), lines, "嵌套 LOCALS 隔离")
    }

    /** 同函数顺序两次调用：每次 CALL 的局部从零值起步，不残留上一次的 LOCAL。 */
    @Test
    fun sequentialCallsStartFromZero() {
        val rig = run(
            linkedMapOf(
                "MAIN" to listOf("CALL SAVE", "CALL PEEK"),
                "SAVE" to listOf("LOCAL:0 = 42"),
                "PEEK" to listOf("PRINTFORML peek={LOCAL:0}"),
            ),
            "MAIN",
        )
        val lines = rig.runtime.output.toString().lines().filter { it.isNotBlank() }
        assertEquals(listOf("peek=0"), lines, "每次调用零值起步")
    }

    /** store 级：LOCAL/ARG/LOCALS/ARGS/LOCALF/ARGF 递归帧各自零值起步、返回后外层值保留。 */
    @Test
    fun storeLocalFamiliesArePerFrame() {
        val store = VariableStore()
        store.enterFunction("F")
        store.writeInt("LOCAL", longArrayOf(0), 7)
        store.writeInt("ARG", longArrayOf(0), 3)
        store.writeStr("LOCALS", longArrayOf(0), "outer")
        store.writeStr("ARGS", longArrayOf(0), "outer-arg")
        store.writeFloat("LOCALF", longArrayOf(0), 1.5)
        store.writeFloat("ARGF", longArrayOf(0), 2.5)

        store.enterFunction("F")
        assertEquals(0L, store.readInt("LOCAL", longArrayOf(0)), "内层 LOCAL 零值")
        assertEquals(0L, store.readInt("ARG", longArrayOf(0)), "内层 ARG 零值")
        assertEquals("", store.readStr("LOCALS", longArrayOf(0)), "内层 LOCALS 空串")
        assertEquals("", store.readStr("ARGS", longArrayOf(0)), "内层 ARGS 空串")
        assertEquals(0.0, store.readFloat("LOCALF", longArrayOf(0)), "内层 LOCALF 零值")
        assertEquals(0.0, store.readFloat("ARGF", longArrayOf(0)), "内层 ARGF 零值")

        store.writeInt("LOCAL", longArrayOf(0), 9)
        store.writeInt("ARG", longArrayOf(0), 4)
        store.writeStr("LOCALS", longArrayOf(0), "inner")
        store.writeStr("ARGS", longArrayOf(0), "inner-arg")
        store.writeFloat("LOCALF", longArrayOf(0), 0.5)
        store.writeFloat("ARGF", longArrayOf(0), 0.25)
        store.leaveFunction()

        assertEquals(7L, store.readInt("LOCAL", longArrayOf(0)), "外层 LOCAL 保留")
        assertEquals(3L, store.readInt("ARG", longArrayOf(0)), "外层 ARG 保留")
        assertEquals("outer", store.readStr("LOCALS", longArrayOf(0)), "外层 LOCALS 保留")
        assertEquals("outer-arg", store.readStr("ARGS", longArrayOf(0)), "外层 ARGS 保留")
        assertEquals(1.5, store.readFloat("LOCALF", longArrayOf(0)), "外层 LOCALF 保留")
        assertEquals(2.5, store.readFloat("ARGF", longArrayOf(0)), "外层 ARGF 保留")
        store.leaveFunction()
    }

    /** REF 源解析到调用方帧的数组：同函数递归时是内层调用方那一帧，不串到被调帧。 */
    @Test
    fun refBindTargetUsesCallerFrame() {
        val store = VariableStore()
        store.enterFunction("F")
        store.writeInt("LOCAL", longArrayOf(0), 7)
        val target = store.refBindTarget("LOCAL", "F")
        assertNotNull(target, "LOCAL 应可作 REF 目标")
        assertEquals(7L, target.ints!![0], "绑定的是调用方帧的数组")

        store.enterFunction("F")
        store.writeInt("LOCAL", longArrayOf(0), 9)
        assertEquals(9L, store.readInt("LOCAL", longArrayOf(0)), "被调帧自己的 LOCAL")
        target.ints[0] = 11L
        assertEquals(9L, store.readInt("LOCAL", longArrayOf(0)), "REF 写入不影响被调帧")
        store.leaveFunction()
        assertEquals(11L, store.readInt("LOCAL", longArrayOf(0)), "REF 写入落在调用方帧")
        store.leaveFunction()
    }

    /**
     * RESETDATA 面（4.981）：每个函数的局部 token 只清当前帧或栈上最内层的同名帧。
     * F→F→G 时清 G（当前帧）与内层 F；外层 F 保留原值；REF 别名数组对象不换。
     */
    @Test
    fun resetLocalValuesZeroesLiveFramesKeepingArrays() {
        val store = VariableStore()
        store.enterFunction("F")
        store.writeInt("LOCAL", longArrayOf(0), 7)
        val target = store.refBindTarget("LOCAL", "F")!!
        store.enterFunction("F")
        store.writeInt("LOCAL", longArrayOf(0), 5)
        store.enterFunction("G")
        store.writeInt("LOCAL", longArrayOf(0), 9)
        store.resetLocalValues()
        assertEquals(0L, store.readInt("LOCAL", longArrayOf(0)), "当前 G 帧 LOCAL 已清零")
        store.leaveFunction()
        assertEquals(0L, store.readInt("LOCAL", longArrayOf(0)), "最内层 F 帧 LOCAL 已清零")
        assertEquals(7L, target.ints!![0], "外层 F 帧保留原值（token 只取最内层同名帧）")
        store.writeInt("LOCAL", longArrayOf(0), 8)
        store.leaveFunction()
        assertEquals(7L, store.readInt("LOCAL", longArrayOf(0)), "内层写 8 只落内层帧")
        store.writeInt("LOCAL", longArrayOf(0), 8)
        assertEquals(8L, store.readInt("LOCAL", longArrayOf(0)), "外层数组对象未换、可继续写")
        assertEquals(8L, target.ints!![0], "REF 别名仍指外层数组")
        store.leaveFunction()
    }

    /** CLEARL 面：活帧实例丢弃，下一次读按默认长度/零值重建。 */
    @Test
    fun clearLocalValuesDropsFrameDataAndRebuildsZero() {
        val store = VariableStore()
        store.enterFunction("F")
        store.writeInt("LOCAL", longArrayOf(0), 7)
        store.writeFloat("LOCALF", longArrayOf(0), 1.5)
        store.clearLocalValues()
        assertEquals(0L, store.readInt("LOCAL", longArrayOf(0)), "CLEARL 后 LOCAL 零值")
        assertEquals(0.0, store.readFloat("LOCALF", longArrayOf(0)), "CLEARL 后 LOCALF 零值")
        store.writeInt("LOCAL", longArrayOf(0), 3)
        assertEquals(3L, store.readInt("LOCAL", longArrayOf(0)), "重建后仍可写")
        store.leaveFunction()
    }
}
