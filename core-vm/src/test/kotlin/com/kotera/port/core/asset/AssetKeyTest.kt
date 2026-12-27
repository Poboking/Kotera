package com.kotera.port.core.asset

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G1-P1：[AssetKey] 的合法口径。
 *
 * 口径与 `ModResourceStore.isValidResourceName` 同形（`/` 分隔相对路径、禁反斜杠/点段/冒号/
 * 控制字符），本用例把每一条都钉成一条断言：这些规则是「索引键 == 盘上真实路径」的前提，
 * 放宽一条就会出现两套事实。
 */
class AssetKeyTest {

    @Test
    fun `合法相对路径可构造且原样保留`() {
        val samples = listOf(
            "bg/教室.png",
            "sound/bgm01.ogg",
            "resources/画像/通常/灵梦_0.png",
            "a",
            "a/b/c/d.txt",
            "with space/and-dash_1.png",
        )
        for (s in samples) {
            val key = AssetKey.of(s)
            assertNotNull(key, "应合法：$s")
            assertEquals(s, key.path, "归一化只拒绝不改写")
        }
    }

    @Test
    fun `反斜杠与盘符判非法`() {
        assertNull(AssetKey.of("bg\\教室.png"), "反斜杠不做转换，直接拒")
        assertNull(AssetKey.of("C:/game/bg.png"), "盘符冒号非法")
        assertNull(AssetKey.of("bg:stream.png"), "任意位置冒号都非法")
    }

    @Test
    fun `绝对路径与空段判非法`() {
        assertNull(AssetKey.of(""), "空串")
        assertNull(AssetKey.of("/bg/a.png"), "前导斜杠")
        assertNull(AssetKey.of("bg/a.png/"), "尾随斜杠")
        assertNull(AssetKey.of("bg//a.png"), "空段")
    }

    @Test
    fun `点段与父目录段判非法`() {
        assertNull(AssetKey.of("./bg/a.png"), "点段")
        assertNull(AssetKey.of("bg/../a.png"), "父目录段")
        assertNull(AssetKey.of(".."), "纯父目录段")
        assertEquals("bg/.hidden", AssetKey.of("bg/.hidden")?.path, "点开头的文件名仍合法")
    }

    @Test
    fun `控制字符与 DEL 判非法`() {
        assertNull(AssetKey.of("bg/a\u0001.png"), "0x01")
        assertNull(AssetKey.of("bg/a\u007F.png"), "DEL")
        assertNull(AssetKey.of("bg/a\n.png"), "换行")
    }

    @Test
    fun `超长键判非法`() {
        val ok = "a".repeat(AssetKey.MAX_LENGTH)
        assertNotNull(AssetKey.of(ok), "恰好上限应合法")
        assertNull(AssetKey.of("a".repeat(AssetKey.MAX_LENGTH + 1)), "超一位即非法")
    }

    @Test
    fun `require 非法时抛且信息带原串`() {
        val e = assertFailsWith<IllegalArgumentException> { AssetKey.require("../etc/passwd") }
        assertTrue(e.message!!.contains("../etc/passwd"), "报错要能定位到原串：${e.message}")
        assertEquals("bg/a.png", AssetKey.require("bg/a.png").path)
    }

    @Test
    fun `isValidPath 与 of 同判`() {
        for (s in listOf("a/b", "", "/a", "a//b", "a/./b", "a\\b")) {
            assertEquals(AssetKey.of(s) != null, AssetKey.isValidPath(s), "两者必须同判：'$s'")
        }
        assertFalse(AssetKey.isValidPath("a/b/"))
    }
}
