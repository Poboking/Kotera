package com.kotera.port.core.asset

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G1-P1：[AssetIndexCodec] 的规范序与 fail-closed。
 *
 * 两条硬要求：
 * 1. **写侧规范** —— 同索引两次编码逐字节相同（键升序、同键降序、字段序固定、无空白）；
 * 2. **读侧 fail-closed** —— 任何不合规形态返回 `null` / 抛异常，绝不「跳过坏条目」部分采信。
 */
class AssetIndexCodecTest {

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    private fun claim(
        path: String,
        origin: AssetOrigin = AssetOrigin.PACK,
        sha: String = shaA,
        seq: Long = 0,
        owner: AssetOwner = AssetOwner.pack("pack.a", "1"),
    ): AssetClaim = AssetClaim(AssetKey.require(path), origin, owner, bytes = 7, sha256 = sha, seq = seq)

    @Test
    fun `空索引往返`() {
        val text = AssetIndexCodec.encode(AssetIndex.EMPTY)
        assertEquals("{\"format\":1,\"entries\":[]}", text)
        val back = AssetIndexCodec.decode(text)
        assertTrue(back.isEmpty)
    }

    @Test
    fun `往返保序且二次编码逐字节相同`() {
        val index = AssetIndex.of(
            listOf(
                claim("bg/b.png", AssetOrigin.BUNDLED, shaB, owner = AssetOwner.ENGINE),
                claim("bg/a.png", AssetOrigin.USER, shaA, owner = AssetOwner.USER),
                claim("bg/a.png", AssetOrigin.PACK, shaB, owner = AssetOwner.pack("pack.b", "2")),
            ),
        )
        val text = AssetIndexCodec.encode(index)
        val back = AssetIndexCodec.decode(text)
        assertEquals(2, back.size)
        assertEquals(AssetOrigin.USER, back.winner(AssetKey.require("bg/a.png"))?.origin)
        assertEquals(text, AssetIndexCodec.encode(back), "编码必须幂等")
    }

    @Test
    fun `键按路径升序 同键候选降序`() {
        val index = AssetIndex.of(
            listOf(
                claim("b/2.png", AssetOrigin.PACK, shaA, owner = AssetOwner.pack("p1")),
                claim("a/1.png", AssetOrigin.BUNDLED, shaB, owner = AssetOwner.ENGINE),
                claim("a/1.png", AssetOrigin.USER, shaA, owner = AssetOwner.USER),
            ),
        )
        val text = AssetIndexCodec.encode(index)
        val aPos = text.indexOf("a/1.png")
        val bPos = text.indexOf("b/2.png")
        assertTrue(aPos in 0 until bPos, "键升序：a/1 必须在 b/2 之前")
        val userPos = text.indexOf("\"origin\":\"USER\"")
        val bundledPos = text.indexOf("\"origin\":\"BUNDLED\"")
        assertTrue(userPos in 0 until bundledPos, "同键降序：USER 必须在 BUNDLED 之前")
    }

    @Test
    fun `字符串转义可往返`() {
        val weird = AssetKey.require("bg/引\"号.png")
        val claim = AssetClaim(weird, AssetOrigin.USER, AssetOwner.USER, 1, shaA)
        val text = AssetIndexCodec.encode(AssetIndex.of(listOf(claim)))
        assertTrue(text.contains("\\\""), "引号必须转义")
        val back = AssetIndexCodec.decode(text)
        assertNotNull(back.winner(weird), "转义往返后键必须仍能命中")
    }

    @Test
    fun `负 priority 往返 写侧产物读侧不得整档判死`() {
        // priority 语义是「大者胜」，负值 = 明确最低档；写侧直接 append(Int)，
        // 读侧不收负号就会把本类自己写出的索引判成坏档 ⇒ 全部资产静默回落旧行为。
        val low = AssetClaim(
            AssetKey.require("a/b.png"), AssetOrigin.PACK, AssetOwner.pack("p.low", "1"),
            bytes = 7, sha256 = shaA, priority = -3, seq = 0,
        )
        val text = AssetIndexCodec.encode(AssetIndex.of(listOf(low)))
        assertTrue(text.contains("\"priority\":-3"), "写侧应原样写出负值：$text")
        val back = assertNotNull(AssetIndexCodec.decodeOrNull(text), "负 priority 必须能读回：$text")
        assertEquals(-3, back.winner(AssetKey.require("a/b.png"))?.priority)
        assertEquals(text, AssetIndexCodec.encode(back), "编码必须幂等")
    }

    @Test
    fun `坏档一律返回 null 不部分采信`() {
        val good = AssetIndexCodec.encode(AssetIndex.of(listOf(claim("a/b.png"))))
        val bad = listOf(
            "",
            "not json",
            good.dropLast(1),
            good + "x",
            good.replace("\"format\":1", "\"format\":2"),
            good.replace("\"bytes\":7", "\"bytes\":7.5"),
            good.replace("\"bytes\":7", "\"bytes\":-1"),
            good.replace(shaA, shaA.uppercase()),
            good.replace(shaA, "abc"),
            good.replace("\"origin\":\"PACK\"", "\"origin\":\"MOD\""),
            good.replace("\"origin\":\"PACK\"", "\"origin\":\"pack\""),
            good.replace("\"seq\":0", "\"seq\":0,\"extra\":1"),
            good.replace("\"key\":", "\"key2\":"),
            "[]",
            "null",
        )
        for (text in bad) {
            assertNull(AssetIndexCodec.decodeOrNull(text), "应判坏：${text.take(120)}")
        }
    }

    @Test
    fun `重复身份在解码期判坏`() {
        val one = claim("a/b.png", AssetOrigin.PACK, shaA, owner = AssetOwner.pack("p"))
        val two = claim("a/b.png", AssetOrigin.PACK, shaB, owner = AssetOwner.pack("p"))
        val text = "{\"format\":1,\"entries\":[" +
            "{\"key\":\"a/b.png\",\"origin\":\"PACK\",\"owner\":{\"kind\":\"PACK\",\"id\":\"p\",\"version\":\"1\"}," +
            "\"bytes\":7,\"sha256\":\"$shaA\",\"priority\":0,\"seq\":0}," +
            "{\"key\":\"a/b.png\",\"origin\":\"PACK\",\"owner\":{\"kind\":\"PACK\",\"id\":\"p\",\"version\":\"1\"}," +
            "\"bytes\":7,\"sha256\":\"$shaB\",\"priority\":0,\"seq\":0}]}"
        assertNull(AssetIndexCodec.decodeOrNull(text), "同键同身份重复必须判坏（$one / $two）")
    }

    @Test
    fun `MOD 不得落盘 - 编码期即拒`() {
        val mod = claim("a/b.png", AssetOrigin.MOD, shaA, owner = AssetOwner.mod("m", "1"))
        val e = assertFailsWith<AssetIndexCodec.AssetIndexFormatException> {
            AssetIndexCodec.encode(AssetIndex.of(listOf(mod)))
        }
        assertTrue(e.message!!.contains("MOD"), "报错要指名 MOD：${e.message}")
    }

    @Test
    fun `错误信息带偏移量`() {
        val e = assertFailsWith<AssetIndexCodec.AssetIndexFormatException> {
            AssetIndexCodec.decode("{\"format\":1,\"entries\":[}")
        }
        assertTrue(e.message!!.startsWith("@"), "报错要带 @offset：${e.message}")
    }

    @Test
    fun `孤立负号仍判坏`() {
        // 放宽符号位不等于放宽数字：`-` 后面必须真有数字。
        assertNull(
            AssetIndexCodec.decodeOrNull(
                "{\"format\":1,\"entries\":[{\"key\":\"a/b.png\",\"origin\":\"PACK\"," +
                    "\"owner\":{\"kind\":\"PACK\",\"id\":\"p\",\"version\":\"1\"}," +
                    "\"bytes\":7,\"sha256\":\"$shaA\",\"priority\":-,\"seq\":0}]}",
            ),
        )
    }
}
