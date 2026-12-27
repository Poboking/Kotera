package com.kotera.port.core.mod

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 覆盖侧车条目数上限的钉子（Wave 2E）：字节上限之外的第二道闸 [ModDx3AssetMap.MAX_ENTRIES]。
 *
 * 头行声明的条目数超上限即整张判坏（fail-closed 不部分采信），编码面同样拒绝，避免
 * 写出自己都读不回的坏档。
 *
 * 反向证明（交付消息记录）：把 decode 里的超上限判据摘掉 ⇒ 超限用例红（会返回 ok=true）；
 * 把 encode 的 require 摘掉 ⇒ 编码拒绝用例红。
 */
class ModDx3AssetMapTest {

    private fun fill(count: Int): List<ModDx3AssetMap.Entry> =
        (0 until count).map {
            ModDx3AssetMap.Entry(ModDx3AssetMap.Kind.SPRITE, "A_" + it, "sprites/" + it + ".png")
        }

    @Test
    fun 条目数超上限的侧车整张判坏() {
        val count = ModDx3AssetMap.MAX_ENTRIES + 1
        val text = StringBuilder()
            .append(ModDx3AssetMap.MAGIC).append(LF)
            .append("mod.a").append(LF)
            .append(count).append(LF)
        for (i in 0 until count) {
            text.append("SPRITE").append(TAB).append("A_").append(i)
                .append(TAB).append("sprites/").append(i).append(".png").append(LF)
        }

        val sidecar = ModDx3AssetMap.decode(text.toString())

        assertFalse(sidecar.ok, "超上限必须整张判坏")
        assertTrue(sidecar.entries.isEmpty(), "fail-closed 不变量：坏档条目恒空")
        assertTrue(sidecar.diagnostics.any { it.contains("超上限") }, sidecar.diagnostics.toString())
    }

    @Test
    fun 条目数等于上限仍可往返且全量保留() {
        val entries = fill(ModDx3AssetMap.MAX_ENTRIES)

        val sidecar = ModDx3AssetMap.decode(ModDx3AssetMap.encode("mod.a", entries))

        assertTrue(sidecar.ok, sidecar.diagnostics.toString())
        assertEquals(ModDx3AssetMap.MAX_ENTRIES, sidecar.entries.size)
    }

    @Test
    fun 超过上限的编码请求被拒() {
        val entries = fill(ModDx3AssetMap.MAX_ENTRIES + 1)

        val rejected = assertFailsWith<IllegalArgumentException> {
            ModDx3AssetMap.encode("mod.a", entries)
        }

        assertTrue(rejected.message!!.contains("超上限"), rejected.message)
    }

    private companion object {
        const val LF: Char = '\n'
        const val TAB: Char = '\t'
    }
}
