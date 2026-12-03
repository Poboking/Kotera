package com.eratw.port.core.lineage.lexicon

import com.eratw.port.core.mod.LexiconEntry
import com.eratw.port.core.mod.LexiconRegistry
import com.eratw.port.core.rand.Sfmt19937
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertSame

// detekt MagicNumber 防线：非平凡字面量一律落具名常量。
private const val SEED = 20261203L
private const val WEIGHT = 1
private const val CHARA_ONE = 7
private const val CHARA_TWO = 9
private const val SALT_A = "ctx-a"
private const val SALT_B = "ctx-b"
private const val SLOT = "greeting"
private const val PKG = "pkg-family"
private const val SCENE = "morning"
private const val TEXT_PKG = "pkg"
private const val TEXT_GLOBAL = "global"
private const val TEXT_CHARA = "chara"
private const val TEXT_SCENE = "scene"
private const val TEXT_A = "alpha"
private const val TEXT_B = "beta"
private const val PICKS = 3
private const val SEQUENCE_LEN = 20
private const val TEMPLATE_PLAIN = "no primitive here"
private const val TEMPLATE_SINGLE = "hi \$L(name)!"
private const val TEMPLATE_MULTI = "\$L(a)-\$L(b)-\$L(a)"
private const val TEMPLATE_BAD_EMPTY = "x \$L()"
private const val TEMPLATE_BAD_CHAR = "x \$L(a-b)"
private const val TEMPLATE_BAD_OPEN = "x \$L(name"
private const val TEMPLATE_DOLLAR_ONLY = "cost 100$ and \$x"
private const val ARG_NAME = "name"
private const val ARG_A = "a"
private const val ARG_B = "b"
private const val VALUE_NAME = "Aoi"
private const val VALUE_A = "X"
private const val VALUE_B = "Y"
private const val IDX_SCENE = 0
private const val IDX_CHARA = 1
private const val IDX_GLOBAL = 2
private const val IDX_PKG = 3
private const val LAYER_COUNT = 4
private const val PARITY_EVEN = 0
private const val PARITY_ODD = 1

/**
 * L4.2 词库插值薄层定向钉（判据①–⑤ + 反向证明）。
 *
 * ① 四层覆盖：同名槽四层全定义取场景层，逐层删最具体即回退，全空返空串。
 * ② 同 seed 同序列；salt 走键派生 ⇒ 交错调用下各 salt 独立牌堆（反向：salt 若消费 rng，必串池）。
 * ③ 耗尽重洗 +1；define 追加不计；salt 隔离计数。
 * ④ 缺参 / 语法残缺 fail-closed，不静默留空；非原语 `$` 原样保留。
 * ⑤ 无原语模板返回同一引用（零分配）；空词库返回空串不抛。
 */
class LexiconInterpTest {

    private fun registry() = LexiconRegistry(Sfmt19937(SEED))

    private fun entry(text: String) = LexiconEntry(text, WEIGHT)

    private fun key(chara: Int = CHARA_ONE, scene: String = SCENE) =
        LexiconScope.Key(PKG, SLOT, chara, scene)

    // ① 四层覆盖：最具体层优先，逐层删最具体即回退，全空返空串
    @Test
    fun `four layers resolve most specific then fall back then empty`() {
        val keys = LexiconScope.keys(key())
        assertEquals(LAYER_COUNT, keys.size) // scene → chara → global → pkg
        // 四层全定义：取场景层
        val all = registry().also { r ->
            r.define(keys[IDX_SCENE], listOf(entry(TEXT_SCENE)))
            r.define(keys[IDX_CHARA], listOf(entry(TEXT_CHARA)))
            r.define(keys[IDX_GLOBAL], listOf(entry(TEXT_GLOBAL)))
            r.define(keys[IDX_PKG], listOf(entry(TEXT_PKG)))
        }
        assertEquals(TEXT_SCENE, LexiconDraw(all).draw(key()))
        // 逐层删最具体：各建一个只落剩余层的 registry（define 空批对已有槽是 no-op，不能用它删词条）
        assertEquals(TEXT_CHARA, LexiconDraw(registry().also { r ->
            r.define(keys[IDX_CHARA], listOf(entry(TEXT_CHARA)))
            r.define(keys[IDX_GLOBAL], listOf(entry(TEXT_GLOBAL)))
            r.define(keys[IDX_PKG], listOf(entry(TEXT_PKG)))
        }).draw(key()))
        assertEquals(TEXT_GLOBAL, LexiconDraw(registry().also { r ->
            r.define(keys[IDX_GLOBAL], listOf(entry(TEXT_GLOBAL)))
            r.define(keys[IDX_PKG], listOf(entry(TEXT_PKG)))
        }).draw(key()))
        assertEquals(TEXT_PKG, LexiconDraw(registry().also { r ->
            r.define(keys[IDX_PKG], listOf(entry(TEXT_PKG)))
        }).draw(key()))
        // 全空 → 空串不抛
        assertEquals("", LexiconDraw(registry()).draw(key()))
    }

    // ① 补：缺省层不生成键（无 chara 时无 scene/chara 键，只有 global+pkg）
    @Test
    fun `absent layers produce no keys`() {
        val keys = LexiconScope.keys(LexiconScope.Key(PKG, SLOT))
        assertEquals(2, keys.size)
        assertEquals("global/$PKG/$SLOT", keys[IDX_SCENE])
        assertEquals("pkg/$PKG/$SLOT", keys[IDX_CHARA])
    }

    // ② 同 seed 同序列
    @Test
    fun `same seed yields same sequence`() {
        val physical = LexiconScope.keys(key())[1]
        fun seeded() = registry().also {
            it.define("$physical#$SALT_A", listOf(entry(TEXT_A), entry(TEXT_B)))
        }
        // 两个同 seed 实例各自连抽整条序列，逐条相同
        val d1 = LexiconDraw(seeded())
        val d2 = LexiconDraw(seeded())
        assertEquals(List(SEQUENCE_LEN) { d1.draw(key(), SALT_A) }, List(SEQUENCE_LEN) { d2.draw(key(), SALT_A) })
    }

    // ② 反向证明：salt 键派生 ⇒ 交错调用各 salt 独立牌堆（salt 若消费 rng 必串池）
    @Test
    fun `salt is key derived so interleaved draws stay isolated`() {
        val physical = LexiconScope.keys(key())[1]
        val r = registry().also { reg ->
            reg.define("$physical#$SALT_A", listOf(entry(TEXT_A)))
            reg.define("$physical#$SALT_B", listOf(entry(TEXT_B)))
        }
        val draw = LexiconDraw(r)
        val interleaved = buildList {
            repeat(PICKS) {
                add(draw.draw(key(), SALT_A))
                add(draw.draw(key(), SALT_B))
            }
        }
        assertEquals(List(PICKS) { TEXT_A }, interleaved.filterIndexed { i, _ -> i % 2 == PARITY_EVEN })
        assertEquals(List(PICKS) { TEXT_B }, interleaved.filterIndexed { i, _ -> i % 2 == PARITY_ODD })
    }

    // ③ 耗尽重洗 +1；define 追加不计
    @Test
    fun `reshuffle count increments on deck exhaustion only`() {
        val physical = LexiconScope.keys(key(chara = CHARA_TWO))[1]
        val r = registry().also { it.define(physical, listOf(entry(TEXT_A))) }
        val draw = LexiconDraw(r)
        val k = key(chara = CHARA_TWO)
        assertEquals(0, draw.reshuffleCount(k))
        draw.draw(k)
        assertEquals(1, draw.reshuffleCount(k))
        draw.draw(k)
        assertEquals(2, draw.reshuffleCount(k))
        // define 追加重置牌堆但不是重洗，计数不动
        r.define(physical, listOf(entry(TEXT_B)))
        assertEquals(2, draw.reshuffleCount(k))
    }

    // ③ 补：salt 隔离重洗计数
    @Test
    fun `reshuffle count is salt isolated`() {
        val physical = LexiconScope.keys(key())[1]
        val r = registry().also { reg ->
            reg.define("$physical#$SALT_A", listOf(entry(TEXT_A)))
            reg.define(physical, listOf(entry(TEXT_B)))
        }
        val draw = LexiconDraw(r)
        draw.draw(key(), SALT_A)
        assertEquals(1, draw.reshuffleCount(key(), SALT_A))
        assertEquals(0, draw.reshuffleCount(key()))
    }

    // ④ 插值：正常 / 多原语 / 缺参 / 语法残缺 / 非原语 `$`
    @Test
    fun `interpolate substitutes and fails closed on missing arg or broken syntax`() {
        val args = mapOf(ARG_NAME to VALUE_NAME, ARG_A to VALUE_A, ARG_B to VALUE_B)
        assertEquals("hi $VALUE_NAME!", LexiconInterpolator.interpolate(TEMPLATE_SINGLE, args))
        assertEquals("$VALUE_A-$VALUE_B-$VALUE_A", LexiconInterpolator.interpolate(TEMPLATE_MULTI, args))
        assertThrows<IllegalArgumentException> { LexiconInterpolator.interpolate(TEMPLATE_SINGLE, emptyMap()) }
        assertThrows<IllegalArgumentException> { LexiconInterpolator.interpolate(TEMPLATE_BAD_EMPTY, args) }
        assertThrows<IllegalArgumentException> { LexiconInterpolator.interpolate(TEMPLATE_BAD_CHAR, args) }
        assertThrows<IllegalArgumentException> { LexiconInterpolator.interpolate(TEMPLATE_BAD_OPEN, args) }
        assertEquals(TEMPLATE_DOLLAR_ONLY, LexiconInterpolator.interpolate(TEMPLATE_DOLLAR_ONLY, args))
    }

    // ⑤ 关态零分配：无原语返回同一引用；空词库返回空串
    @Test
    fun `no primitive returns same reference and empty lexicon returns empty string`() {
        val template = TEMPLATE_PLAIN
        assertSame(template, LexiconInterpolator.interpolate(template, emptyMap()))
        assertEquals("", LexiconDraw(registry()).draw(LexiconScope.Key(PKG, SLOT)))
    }
}
