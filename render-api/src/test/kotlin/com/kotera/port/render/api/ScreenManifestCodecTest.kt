package com.kotera.port.render.api

import com.kotera.port.render.frame.HitPolicy
import com.kotera.port.render.frame.LayerKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** RT2SCREENS/1 编解码与全量 fail-closed 负例（v2 的 theme 属性另见 ScreenManifestCodecThemeTest）。 */
class ScreenManifestCodecTest {
    private fun claim(
        role: FragmentRole = FragmentRole.STATUS,
        suffix: String = "",
        instance: Int = -1,
        content: RenderContent = RenderContent.Template(RenderTemplate.BADGE_ROW, 4),
    ): FragmentClaimDecl = FragmentClaimDecl(
        role = role,
        roleSuffix = suffix,
        instance = instance,
        layer = LayerKind.DECOR,
        priority = 10,
        hitPolicy = HitPolicy.SWALLOW,
        content = content,
    )

    private fun decl(
        screenId: String = "hud.decor",
        function: String = "*",
        minRows: Int = 4,
        shapeHash: Long? = null,
        claims: List<FragmentClaimDecl> = listOf(claim()),
    ): RenderDecl = RenderDecl(screenId, ScreenMatch(function, minRows, shapeHash), claims)

    private fun manifest(vararg screens: RenderDecl): PackageScreenManifest =
        PackageScreenManifest("kotera.demo.hud", screens.toList())

    private fun lines(vararg body: String): String = body.joinToString("\n") + "\n"

    private fun validLines(): List<String> = listOf(
        "RT2SCREENS/1",
        "package kotera.demo.hud",
        "count 1",
        "screen hud.decor",
        "match * 4 0",
        "claim status \"\" -1 decor 10 swallow badge_row 4",
        "end",
    )

    @Test
    fun 编码是确定性行式文本() {
        val text = ScreenManifestCodec.encode(manifest(decl()))
        assertEquals(lines(*validLines().toTypedArray()), text)
    }

    @Test
    fun 解码示例文本还原结构() {
        val decoded = ScreenManifestCodec.decode(lines(*validLines().toTypedArray()))
        assertEquals("kotera.demo.hud", decoded.packageId)
        assertEquals(listOf(decl()), decoded.screens)
    }

    @Test
    fun 编解码往返保持结构() {
        val source = manifest(
            decl(screenId = "hud.decor"),
            decl(
                screenId = "shop.list",
                function = "SHOP",
                minRows = 2,
                claims = listOf(claim(role = FragmentRole.BUTTONS).copy(layer = LayerKind.PANEL)),
            ),
        )
        val expected = source.copy(screens = source.screens.sortedBy { it.screenId })
        assertEquals(expected, ScreenManifestCodec.decode(ScreenManifestCodec.encode(source)))
    }

    @Test
    fun 结构指纹往返() {
        val source = manifest(decl(function = "TRAIN_*", minRows = 3, shapeHash = 0x1234L))
        val text = ScreenManifestCodec.encode(source)
        assertTrue(text.contains("match TRAIN_* 3 1 0000000000001234"), text)
        assertEquals(source, ScreenManifestCodec.decode(text))
    }

    /** R02：高位为 1 的指纹（encode 成 `8…`/`f…`）必须按无符号往返，不能被判成非法数字。 */
    @Test
    fun 负指纹往返不被当作非法数字() {
        for (hash in longArrayOf(Long.MIN_VALUE, -1L, -0x1234_5678L)) {
            val source = manifest(decl(function = "TRAIN_*", minRows = 3, shapeHash = hash))
            assertEquals(source, ScreenManifestCodec.decode(ScreenManifestCodec.encode(source)))
        }
    }

    @Test
    fun 魔数未知带行号拒载() {
        val bad = validLines().toMutableList()
        bad[0] = "RT2SCREENS/9"
        val error = assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.decode(lines(*bad.toTypedArray()))
        }
        assertEquals(1, error.lineNumber)
    }

    @Test
    fun 头序错拒载() {
        val bad = validLines().toMutableList()
        val pkg = bad[1]
        bad[1] = bad[2]
        bad[2] = pkg
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 块未闭合拒载() {
        assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.decode(lines(*validLines().dropLast(1).toTypedArray()))
        }
    }

    @Test
    fun 屏块排序错拒载() {
        val bad = lines(
            "RT2SCREENS/1",
            "package kotera.demo.hud",
            "count 2",
            "screen hud.zed",
            "match * 4 0",
            "claim status \"\" -1 decor 10 swallow badge_row 4",
            "end",
            "screen hud.abc",
            "match * 4 0",
            "claim status \"\" -1 decor 10 swallow badge_row 4",
            "end",
        )
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(bad) }
    }

    @Test
    fun 重复屏标识拒载() {
        val bad = lines(
            "RT2SCREENS/1",
            "package kotera.demo.hud",
            "count 2",
            "screen hud.decor",
            "match * 4 0",
            "claim status \"\" -1 decor 10 swallow badge_row 4",
            "end",
            "screen hud.decor",
            "match * 4 0",
            "claim status \"\" -1 decor 10 swallow badge_row 4",
            "end",
        )
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(bad) }
    }

    @Test
    fun 空认领拒载() {
        val bad = lines(*validLines().subList(0, 5).toTypedArray(), "end")
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(bad) }
    }

    @Test
    fun 认领数超过八拒载() {
        val body = ArrayList(validLines().subList(0, 5))
        repeat(9) { body += "claim status \"\" -1 decor 10 swallow badge_row 4" }
        body += "end"
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*body.toTypedArray())) }
    }

    @Test
    fun 非法角色拒载() {
        val bad = validLines().toMutableList()
        bad[5] = "claim dialog \"\" -1 decor 10 swallow badge_row 4"
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 后缀含空格拒载() {
        val bad = validLines().toMutableList()
        bad[5] = "claim stepper \"上 下\" -1 decor 10 swallow badge_row 4"
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 非步进角色带后缀拒载() {
        val bad = validLines().toMutableList()
        bad[5] = "claim status \"x\" -1 decor 10 swallow badge_row 4"
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 优先级越界拒载() {
        val bad = validLines().toMutableList()
        bad[5] = "claim status \"\" -1 decor 101 swallow badge_row 4"
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 行数上限越界拒载() {
        val bad = validLines().toMutableList()
        bad[5] = "claim status \"\" -1 decor 10 swallow badge_row 33"
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 实例号越界拒载() {
        val bad = validLines().toMutableList()
        bad[5] = "claim status \"\" 64 decor 10 swallow badge_row 4"
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 同屏重复认领拒载() {
        val bad = lines(
            "RT2SCREENS/1",
            "package kotera.demo.hud",
            "count 1",
            "screen hud.decor",
            "match * 4 0",
            "claim status \"\" -1 decor 10 swallow badge_row 4",
            "claim status \"\" -1 panel 20 forward status_bar 2",
            "end",
        )
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(bad) }
    }

    @Test
    fun 空行与行尾空格拒载() {
        val blank = validLines().toMutableList()
        blank.add(6, "")
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*blank.toTypedArray())) }
        val trailing = validLines().toMutableList()
        trailing[4] = trailing[4] + " "
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*trailing.toTypedArray())) }
    }

    @Test
    fun CR行尾拒载() {
        assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.decode(validLines().joinToString("\r\n") + "\r\n")
        }
    }

    @Test
    fun 未知段标记拒载() {
        val bad = validLines().toMutableList()
        bad.add(5, "extra value")
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 计数与实际屏数不符拒载() {
        val bad = validLines().toMutableList()
        bad[2] = "count 2"
        assertFailsWith<ScreenManifestFormatException> { ScreenManifestCodec.decode(lines(*bad.toTypedArray())) }
    }

    @Test
    fun 自定义渲染体不可编码() {
        val custom = FragmentClaimDecl(role = FragmentRole.STATUS, content = RenderContent.Custom({ null }))
        assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.encode(manifest(decl(claims = listOf(custom))))
        }
    }

    @Test
    fun 声明hud屏节点拒载并点名预留字段() {
        val bad = validLines().toMutableList()
        bad[3] = "screen hud"
        val error = assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.decode(lines(*bad.toTypedArray()))
        }
        assertEquals(4, error.lineNumber)
        assertTrue(error.detail.contains("hud 为预留字段"), error.detail)
        assertTrue(error.detail.contains("节点 hud"), error.detail)
    }

    @Test
    fun 顶层hud段标记拒载并点名预留字段() {
        val bad = validLines().toMutableList()
        bad.add(3, "hud money 1200")
        val error = assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.decode(lines(*bad.toTypedArray()))
        }
        assertEquals(4, error.lineNumber)
        assertTrue(error.detail.contains("hud 为预留字段"), error.detail)
    }

    @Test
    fun hud角色认领拒载并点名预留字段() {
        val bad = validLines().toMutableList()
        bad[5] = "claim hud \"\" -1 decor 10 swallow badge_row 4"
        val error = assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.decode(lines(*bad.toTypedArray()))
        }
        assertEquals(6, error.lineNumber)
        assertTrue(error.detail.contains("hud 为预留字段"), error.detail)
    }

    @Test
    fun 编码拒绝声明hud节点的manifest() {
        val error = assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.encode(manifest(decl(screenId = "hud")))
        }
        assertTrue(error.detail.contains("hud 为预留字段"), error.detail)
    }
}
