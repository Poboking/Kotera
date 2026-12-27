package com.kotera.port.core.mod

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 能力声明枚举与解析纪律（路 B S4「只登记不强制」）。
 *
 * 断言钉的是**不拒载**这一面：未知名字留原文、类型怪 / 空表 / 超量都不抛、已知名字归一后去重。
 * 这些都不该影响任何装载判定（装载链另有用例），所以这里只测解析面本身。
 *
 * 断言库用 kotlin.test（本模块 test 源集只挂了 `kotlin("test")` + jupiter，没有 junit4 的
 * `org.junit.Assert`），故消息是**末位**参数。
 */
class ModPermissionTest {

    @Test
    fun `线上名唯一且是小写连字符形`() {
        val names = ModPermission.entries.map { it.wireName }
        assertEquals(names.size, names.toSet().size, "线上名必须唯一（重复会让 byWire 静默丢一个）")
        for (name in names) {
            assertTrue(Regex("[a-z][a-z-]*").matches(name), "线上名 " + name + " 必须是小写连字符形")
        }
        assertEquals(11, names.size, "值域来源固定为宿主 5 面 + 引擎 6 面")
    }

    @Test
    fun `数组形态按声明顺序收进枚举`() {
        val declared = ModPermission.parseDeclared(listOf("network", "files", "random"))
        assertEquals(listOf(ModPermission.NETWORK, ModPermission.FILES, ModPermission.RANDOM), declared.known)
        assertTrue(declared.unknown.isEmpty())
        assertFalse(declared.isEmpty)
    }

    @Test
    fun `单个字符串按空白逗号分号切分`() {
        val declared = ModPermission.parseDeclared(listOf("network, files; audio\tui-surface"))
        assertEquals(
            listOf(
                ModPermission.NETWORK,
                ModPermission.FILES,
                ModPermission.AUDIO,
                ModPermission.UI_SURFACE,
            ),
            declared.known,
        )
    }

    @Test
    fun `未知名字原样保留不报错`() {
        val declared = ModPermission.parseDeclared(listOf("network", "future-cap", "NETWORK_STATE"))
        assertEquals(listOf(ModPermission.NETWORK, ModPermission.NETWORK_STATE), declared.known)
        assertEquals(listOf("future-cap"), declared.unknown, "未知名字按作者原文保留（不改大小写、不丢弃）")
    }

    @Test
    fun `大小写与下划线归一`() {
        val declared = ModPermission.parseDeclared(listOf("NETWORK_STATE", "network_state", "Network-State"))
        assertEquals(listOf(ModPermission.NETWORK_STATE), declared.known)
        assertTrue(declared.unknown.isEmpty())
    }

    @Test
    fun `去重保序且空项丢弃`() {
        val declared = ModPermission.parseDeclared(listOf("files", "", "  ", "network", "files"))
        assertEquals(listOf(ModPermission.FILES, ModPermission.NETWORK), declared.known)
    }

    @Test
    fun `空表就是未声明`() {
        assertEquals(DeclaredPermissions.EMPTY, ModPermission.parseDeclared(emptyList()))
        assertTrue(ModPermission.parseDeclared(listOf("")).isEmpty)
        assertTrue(DeclaredPermissions.EMPTY.isEmpty)
    }

    @Test
    fun `超量声明与超长名字截断而不是报错`() {
        val many = (0 until 100).map { "cap-" + it }
        val declared = ModPermission.parseDeclared(many)
        assertEquals(
            ModPermission.MAX_DECLARED,
            declared.known.size + declared.unknown.size,
            "上限 MAX_DECLARED 之后不再登记（多出来的直接不登记，不报错）",
        )
        val long = ModPermission.parseDeclared(listOf("x".repeat(200)))
        assertEquals(1, long.unknown.size)
        assertEquals(ModPermission.MAX_TOKEN_CHARS, long.unknown[0].length)
        assertTrue(long.unknown[0].endsWith("\u2026"), "截断要留可辨认的前缀与省略号")
    }

    @Test
    fun `任意垃圾字符串都不抛`() {
        val junk = listOf(
            ",",
            " ;;" + "\t\n",
            "-",
            "-- network --",
            "\u0000network",
            "网络",
            "{}",
            "[]",
            "network(".repeat(3),
            "\"network\"",
        )
        for (raw in junk) {
            val declared = ModPermission.parseDeclared(listOf(raw))
            assertTrue(declared.known.size <= 1, "解析不许把一条垃圾拆成多个已知能力")
            assertTrue(declared.unknown.size <= 1)
        }
    }

    @Test
    fun `ofWire 对未知名字返回 null 而不是抛`() {
        assertEquals(ModPermission.NETWORK, ModPermission.ofWire("NETWORK"))
        assertEquals(ModPermission.FOREGROUND_SERVICE, ModPermission.ofWire("foreground_service"))
        assertNull(ModPermission.ofWire("no-such-capability"))
        assertNull(ModPermission.ofWire(""))
    }
}
