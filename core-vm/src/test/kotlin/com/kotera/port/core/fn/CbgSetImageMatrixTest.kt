package com.kotera.port.core.fn

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.expr.EvalContext
import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.expr.Value
import com.kotera.port.core.expr.VarRef
import com.kotera.port.core.host.CBG_SLOT
import com.kotera.port.core.host.CbgPool
import com.kotera.port.core.host.GraphicsBuffer
import com.kotera.port.core.host.SPRITE_SLOT
import com.kotera.port.core.host.SpritePool
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.core.vars.VariableStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CBGSETSPRITE / CBGSETCIMG 8 参语义定向回归（CAP-70M）。
 *
 * 锚点：`Creator.Method.cs:8852-8888`（CBGSetCIMGMethod 1..8 参、OmitStart=1、缺省
 * x/y=0、depth=1、w/h=0、opacity=255、depth=0 抛 CodeEE、精灵不存在返 0）；
 * `ColorMatrixHelper.cs:70-82`（矩阵元素 /256，第 5 列偏移 ×255）。
 *
 * CBGSETCIMG 在 C# 是 CBGSETSPRITE 的内部别名（`Creator.cs:231` methodList 只注册
 * CBGSETSPRITE），本侧两条注册面走同一处理器，这里钉两条名产出行语义逐字等价。
 */
class CbgSetImageMatrixTest {

    private class BaseCtx(override var variables: VariableStore) : EvalContext {
        override fun callFunction(name: String, args: List<Value?>): Value =
            throw CodeEE("CbgSetImageMatrixTest 不应调用用户函数：$name")
    }

    private class Env(
        val store: VariableStore = VariableStore(),
    ) {
        val ctx: BuiltinContext = BuiltinEvalContext(BaseCtx(store), store)
        val sprites: SpritePool = store.aux.slot(SPRITE_SLOT) { SpritePool() }
        val cbg: CbgPool = store.aux.slot(CBG_SLOT) { CbgPool() }

        fun registerSprite(name: String) {
            val buffer = GraphicsBuffer(-1)
            buffer.create(2, 2)
            sprites.put(SpritePool.Sprite(name, 2, 2, buffer))
        }

        /** 值路径调用（矩阵位在值路径恒为 null，与原版 ArgType 引用口径一致）。 */
        fun callValue(name: String, args: List<Value?>): Value {
            val method = Builtins.registry[name] ?: error("missing builtin $name")
            method.checkArity(args.size)
            return method.eval!!(ctx, args)
        }

        /** 引用路径调用（矩阵位保留 [Expr] 身份）。 */
        fun callRef(name: String, args: List<com.kotera.port.core.expr.Expr?>): Value {
            val method = Builtins.registry[name] ?: error("missing builtin $name")
            method.checkArity(args.size)
            return method.evalRef!!(ctx, args)
        }

        val lastLayer: CbgPool.Layer get() = cbg.layers.last()
    }

    @Test
    fun `both aliases are registered and produce equivalent layer`() {
        val env = Env()
        env.registerSprite("FACE")

        val rImg = env.callRef("CBGSETCIMG", listOf(StrLiteral("FACE")))
        val rSprite = env.callRef("CBGSETSPRITE", listOf(StrLiteral("FACE")))

        assertEquals(Value.IntV(1), rImg)
        assertEquals(Value.IntV(1), rSprite)
        assertEquals(2, env.cbg.layers.size)
        val img = env.cbg.layers[0]
        val sprite = env.cbg.layers[1]
        assertEquals("FACE", img.spriteName)
        assertEquals("FACE", sprite.spriteName)
        assertEquals(1, img.depth)
        assertEquals(1, sprite.depth)
        assertEquals(0, img.x)
        assertEquals(0, img.y)
        assertEquals(0, img.width)
        assertEquals(0, img.height)
        assertEquals(1.0f, img.opacity)
        assertEquals(1.0f, sprite.opacity)
        assertNull(img.colorMatrix)
        assertNull(sprite.colorMatrix)
    }

    @Test
    fun `omitted slots take C# defaults and explicit zero opacity stays zero`() {
        val env = Env()
        env.registerSprite("FACE")

        // 6 参：name, x, y, depth, w, h；opacity 省略 → 缺省 255（1.0）。
        env.callValue(
            "CBGSETSPRITE",
            listOf(
                Value.StrV("FACE"), Value.IntV(3), Value.IntV(4),
                Value.IntV(2), Value.IntV(8), Value.IntV(6),
            ),
        )
        val sixArg = env.lastLayer
        assertEquals(3, sixArg.x)
        assertEquals(4, sixArg.y)
        assertEquals(2, sixArg.depth)
        assertEquals(8, sixArg.width)
        assertEquals(6, sixArg.height)
        assertEquals(1.0f, sixArg.opacity, "省略的 opacity 缺省 255 ⇒ 1.0")

        // 7 参显式 opacity=0：不得被当成省略位回填 255，必须保持 0.0。
        env.callValue(
            "CBGSETCIMG",
            listOf(
                Value.StrV("FACE"), Value.IntV(0), Value.IntV(0),
                Value.IntV(2), Value.IntV(0), Value.IntV(0), Value.IntV(0),
            ),
        )
        val zeroOpacity = env.lastLayer
        assertEquals(0.0f, zeroOpacity.opacity, "显式 opacity=0 不得被回填成 255")

        // 7 参显式 opacity=128：128/255。
        env.callValue(
            "CBGSETSPRITE",
            listOf(
                Value.StrV("FACE"), Value.IntV(0), Value.IntV(0),
                Value.IntV(2), Value.IntV(0), Value.IntV(0), Value.IntV(128),
            ),
        )
        assertEquals(128f / 255f, env.lastLayer.opacity, 1e-6f)
    }

    @Test
    fun `depth zero throws CodeEE`() {
        val env = Env()
        env.registerSprite("FACE")
        val err = assertFailsWith<CodeEE> {
            env.callValue(
                "CBGSETSPRITE",
                listOf(Value.StrV("FACE"), Value.IntV(0), Value.IntV(0), Value.IntV(0)),
            )
        }
        assertTrue(err.message!!.contains("第 4 个参数"), err.message)
        assertTrue(env.cbg.layers.isEmpty(), "depth=0 失败后不得入层")
    }

    @Test
    fun `missing sprite returns zero and adds no layer`() {
        val env = Env()
        val r = env.callValue("CBGSETCIMG", listOf(Value.StrV("NO_SUCH")))
        assertEquals(Value.IntV(0), r)
        assertTrue(env.cbg.layers.isEmpty())
    }

    @Test
    fun `color matrix elements divide by 256 and offset column multiplies 255`() {
        val env = Env()
        env.registerSprite("FACE")
        env.store.declareUserVar(DimSpec("CM", false, intArrayOf(5, 5)))
        // 对角 256 ⇒ 1.0；[0,4] 偏移列 128 ⇒ 128/256*255 = 127.5；其余 0。
        env.store.writeInt("CM", longArrayOf(0, 0), 256)
        env.store.writeInt("CM", longArrayOf(1, 1), 256)
        env.store.writeInt("CM", longArrayOf(0, 4), 128)

        val matrixRef = VarRef("CM", listOf(IntLiteral(0), IntLiteral(0)), operandType = OperandType.INT)
        env.callRef(
            "CBGSETSPRITE",
            listOf(
                StrLiteral("FACE"), null, null, null, null, null, null, matrixRef,
            ),
        )
        val matrix = env.lastLayer.colorMatrix
        assertNotNull(matrix)
        assertEquals(20, matrix.size)
        assertEquals(1.0f, matrix[0], 1e-6f, "对角 [0,0]/256")
        assertEquals(1.0f, matrix[6], 1e-6f, "对角 [1,1]/256")
        assertEquals(127.5f, matrix[4], 1e-6f, "偏移列 [0,4] 128/256*255")
        assertEquals(0.0f, matrix[1], 1e-6f)
    }

    @Test
    fun `invalid matrix silently yields null without CodeEE`() {
        val env = Env()
        env.registerSprite("FACE")
        // 一维整数数组：矩阵只接受二维/三维，静默 null。
        env.store.declareUserVar(DimSpec("ONE_D", false, intArrayOf(5)))
        env.store.writeInt("ONE_D", longArrayOf(0), 256)

        val oneD = VarRef("ONE_D", listOf(IntLiteral(0)), operandType = OperandType.INT)
        env.callRef(
            "CBGSETCIMG",
            listOf(StrLiteral("FACE"), null, null, null, null, null, null, oneD),
        )
        assertNull(env.lastLayer.colorMatrix, "一维数组不是合法矩阵")

        // 未声明变量引用：静默 null。
        env.callRef(
            "CBGSETSPRITE",
            listOf(
                StrLiteral("FACE"), null, null, null, null, null, null,
                VarRef("NO_SUCH_CM", listOf(IntLiteral(0), IntLiteral(0)), operandType = OperandType.INT),
            ),
        )
        assertNull(env.lastLayer.colorMatrix, "未声明矩阵变量静默 null")

        // 非引用（字符串字面量）：静默 null。
        env.callRef(
            "CBGSETSPRITE",
            listOf(StrLiteral("FACE"), null, null, null, null, null, null, StrLiteral("not-a-ref")),
        )
        assertNull(env.lastLayer.colorMatrix, "非数组引用静默 null")
    }
}
