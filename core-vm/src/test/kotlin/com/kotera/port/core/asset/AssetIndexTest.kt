package com.kotera.port.core.asset

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G1-P1：[AssetIndex] 的裁决序与冲突记账。
 *
 * 排序键写死为 `(originRank, priority, seq)`，大者胜（RECON-G1-G6 §1.3 裁决规则 2）；
 * 败者必须能从 [AssetIndex.conflicts] 取到 —— 静默丢弃会让「为什么是这张图」无法解释。
 */
class AssetIndexTest {

    private val key = AssetKey.require("bg/教室.png")
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    private fun claim(
        origin: AssetOrigin,
        sha: String = shaA,
        priority: Int = 0,
        seq: Long = 0,
        owner: AssetOwner = when (origin) {
            AssetOrigin.BUNDLED -> AssetOwner.ENGINE
            AssetOrigin.USER -> AssetOwner.USER
            AssetOrigin.PACK -> AssetOwner.pack("pack.a", "1")
            AssetOrigin.MOD -> AssetOwner.mod("mod.a", "1")
        },
    ): AssetClaim = AssetClaim(key, origin, owner, bytes = 10, sha256 = sha, priority = priority, seq = seq)

    @Test
    fun `四类 origin 的优先级 USER 最高`() {
        val index = AssetIndex.of(
            listOf(
                claim(AssetOrigin.BUNDLED),
                claim(AssetOrigin.PACK),
                claim(AssetOrigin.MOD),
                claim(AssetOrigin.USER),
            ),
        )
        assertEquals(AssetOrigin.USER, index.winner(key)?.origin, "USER 必须压过 MOD/PACK/BUNDLED")
        assertEquals(
            listOf(AssetOrigin.USER, AssetOrigin.MOD, AssetOrigin.PACK, AssetOrigin.BUNDLED),
            index.claims(key).map { it.origin },
            "候选表必须降序",
        )
    }

    @Test
    fun `同 origin 内 priority 大者胜`() {
        val index = AssetIndex.of(
            listOf(
                claim(AssetOrigin.PACK, sha = shaA, priority = 0, owner = AssetOwner.pack("p0")),
                claim(AssetOrigin.PACK, sha = shaB, priority = 5, owner = AssetOwner.pack("p5")),
            ),
        )
        assertEquals(shaB, index.winner(key)?.sha256, "priority=5 应胜")
        assertEquals(listOf("p0"), index.conflicts(key).map { it.owner.id }, "败者是 priority=0 的 p0")
    }

    @Test
    fun `同 origin 同 priority 时后装者胜`() {
        val index = AssetIndex.of(
            listOf(
                claim(AssetOrigin.PACK, sha = shaA, seq = 1, owner = AssetOwner.pack("old")),
                claim(AssetOrigin.PACK, sha = shaB, seq = 9, owner = AssetOwner.pack("new")),
            ),
        )
        assertEquals("new", index.winner(key)?.owner?.id, "seq 大者 = 后装者胜")
    }

    @Test
    fun `未命中返回空表与 null 而不是抛`() {
        val index = AssetIndex.of(listOf(claim(AssetOrigin.PACK)))
        val missing = AssetKey.require("bg/不存在.png")
        assertNull(index.winner(missing))
        assertTrue(index.claims(missing).isEmpty())
        assertFalse(index.contains(missing))
    }

    @Test
    fun `plus 返回新实例不改原索引`() {
        val base = AssetIndex.of(listOf(claim(AssetOrigin.BUNDLED)))
        val next = base.plus(claim(AssetOrigin.USER))
        assertEquals(AssetOrigin.BUNDLED, base.winner(key)?.origin, "原索引不得被改")
        assertEquals(AssetOrigin.USER, next.winner(key)?.origin, "新索引应含新 claim")
        assertEquals(1, base.claims(key).size)
        assertEquals(2, next.claims(key).size)
    }

    @Test
    fun `重复身份（同键同 origin 同 owner）判非法`() {
        val e = assertFailsWith<IllegalArgumentException> {
            AssetIndex.of(
                listOf(
                    claim(AssetOrigin.PACK, sha = shaA),
                    claim(AssetOrigin.PACK, sha = shaB),
                ),
            )
        }
        assertTrue(e.message!!.contains("重复声明"), "报错要说清是重复声明：${e.message}")
    }

    @Test
    fun `不同 owner 可共存且 keys 升序`() {
        val other = AssetKey.require("bg/0.png")
        val index = AssetIndex.of(
            listOf(
                AssetClaim(other, AssetOrigin.PACK, AssetOwner.pack("p1"), 1, shaA),
                AssetClaim(key, AssetOrigin.PACK, AssetOwner.pack("p2"), 1, shaB),
            ),
        )
        assertEquals(2, index.size)
        assertEquals(listOf("bg/0.png", "bg/教室.png"), index.keys().map { it.path }, "keys 按路径升序")
    }

    @Test
    fun `全序稳定 - 同分时结果不依赖插入顺序`() {
        val a = claim(AssetOrigin.PACK, sha = shaA, owner = AssetOwner.pack("p1"))
        val b = claim(AssetOrigin.PACK, sha = shaB, owner = AssetOwner.pack("p2"))
        assertEquals(
            AssetIndex.of(listOf(a, b)).claims(key).map { it.sha256 },
            AssetIndex.of(listOf(b, a)).claims(key).map { it.sha256 },
            "插入顺序不得影响裁决",
        )
    }

    @Test
    fun `空索引是合法 miss`() {
        assertTrue(AssetIndex.EMPTY.isEmpty)
        assertEquals(0, AssetIndex.EMPTY.size)
        assertNull(AssetIndex.EMPTY.winner(key))
    }
}
