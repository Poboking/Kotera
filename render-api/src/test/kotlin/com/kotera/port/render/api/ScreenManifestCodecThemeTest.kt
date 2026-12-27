package com.kotera.port.render.api

import com.kotera.port.render.frame.HitPolicy
import com.kotera.port.render.frame.LayerKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RT2SCREENS/2 根级 theme 属性（SKIN-1 二期）：版本闸、词法闸、往返确定性与 v1 逐字节兼容。
 *
 * 七条反向用例各锁一条硬约束：
 * 1. 没声明 theme 的包，编码输出必须**逐字节**等同 v1（旧内核照旧能读，不许顺手升版本号）；
 * 2. v1 里写 theme 属性必须整包拒载并点名升 v2（不许靠宿主版本号静默兜兼容）；
 * 3. theme 值与 takeover 同位置约束：放在首个 screen 之后只诊断、不连坐整包；
 * 4. 重复 theme 行按首行为准，只诊断一次；
 * 5. 词法非法拒载并点名行号（格式错就是格式错），语义未知的合法 token **原样保留**给壳层闭集；
 * 6. v2 允许省略 theme 行（解码 null，再编码自然退回 v1）；
 * 7. 编码器自己也不许把非法值写进侧车。
 */
class ScreenManifestCodecThemeTest {

    @Test
    fun 无声明主题的包编码逐字节等同v1() {
        val manifest = PackageScreenManifest(CLASSIC_PACKAGE, listOf(decl("skin.classic")))

        assertEquals(EXPECTED_V1_TEXT, ScreenManifestCodec.encode(manifest))
        assertTrue(!ScreenManifestCodec.encode(manifest).contains("theme="))
    }

    @Test
    fun 声明主题的包升v2且属性行排在takeover之后() {
        val manifest = PackageScreenManifest(
            packageId = THEMED_PACKAGE,
            screens = listOf(decl("skin.themed")),
            takeover = PackageScreenManifest.TAKEOVER_FULLSCREEN,
            theme = "modern",
        )

        assertEquals(EXPECTED_V2_TEXT, ScreenManifestCodec.encode(manifest))
    }

    @Test
    fun v2往返逐字节稳定() {
        val manifest = PackageScreenManifest(THEMED_PACKAGE, listOf(decl("skin.themed")), theme = "modern")
        val text = ScreenManifestCodec.encode(manifest)

        assertEquals(manifest, ScreenManifestCodec.decode(text))
        assertEquals(text, ScreenManifestCodec.encode(ScreenManifestCodec.decode(text)))
    }

    @Test
    fun v1侧车写主题属性整包拒载并点名升v2() {
        val bad = listOf(
            ScreenManifestCodec.MAGIC,
            "package " + THEMED_PACKAGE,
            "count 1",
            "theme=\"modern\"",
            "screen skin.themed",
            "match * 4 0",
            CLAIM,
            "end",
        )

        val error = assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.decode(lines(*bad.toTypedArray()))
        }

        assertEquals(4, error.lineNumber)
        assertTrue(error.detail.contains("RT2SCREENS/2"), error.detail)
    }

    @Test
    fun 主题属性值词法非法拒载并点名行号() {
        val bad = listOf(
            ScreenManifestCodec.MAGIC_V2,
            "package " + THEMED_PACKAGE,
            "count 1",
            "theme=\"hello world\"",
            "screen skin.themed",
            "match * 4 0",
            CLAIM,
            "end",
        )

        val error = assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.decode(lines(*bad.toTypedArray()))
        }

        assertEquals(4, error.lineNumber)
        assertTrue(error.detail.contains("theme"), error.detail)
    }

    @Test
    fun 未知名字的合法token原样保留() {
        val text = themedText("theme=\"bogus\"")

        assertEquals("bogus", ScreenManifestCodec.decode(text).theme)
    }

    @Test
    fun 键与值大小写不敏感且值归一小写() {
        val text = themedText("THEME=\"Modern\"")

        assertEquals("modern", ScreenManifestCodec.decode(text).theme)
    }

    @Test
    fun 主题属性位置非法只诊断不拒载() {
        val text = lines(
            ScreenManifestCodec.MAGIC_V2,
            "package " + THEMED_PACKAGE,
            "count 1",
            "screen skin.themed",
            "match * 4 0",
            CLAIM,
            "end",
            "theme=\"modern\"",
        )
        val diagnostics = ArrayList<String>()

        val decoded = ScreenManifestCodec.decode(text) { diagnostics += it }

        assertNull(decoded.theme)
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics.single().contains("位置非法"), diagnostics.single())
    }

    @Test
    fun 重复主题属性按首行为准只诊断一次() {
        val text = lines(
            ScreenManifestCodec.MAGIC_V2,
            "package " + THEMED_PACKAGE,
            "count 1",
            "theme=\"modern\"",
            "theme=\"classic\"",
            "screen skin.themed",
            "match * 4 0",
            CLAIM,
            "end",
        )
        val diagnostics = ArrayList<String>()

        val decoded = ScreenManifestCodec.decode(text) { diagnostics += it }

        assertEquals("modern", decoded.theme)
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics.single().contains("重复"), diagnostics.single())
    }

    @Test
    fun v2允许省略主题属性且再编码退回v1() {
        val text = lines(
            ScreenManifestCodec.MAGIC_V2,
            "package " + THEMED_PACKAGE,
            "count 1",
            "screen skin.themed",
            "match * 4 0",
            CLAIM,
            "end",
        )

        val decoded = ScreenManifestCodec.decode(text)

        assertNull(decoded.theme)
        assertTrue(ScreenManifestCodec.encode(decoded).startsWith(ScreenManifestCodec.MAGIC + "\n"))
    }

    @Test
    fun 编码器拒绝非法主题值() {
        val manifest = PackageScreenManifest(THEMED_PACKAGE, listOf(decl("skin.themed")), theme = "hello world")

        val error = assertFailsWith<ScreenManifestFormatException> {
            ScreenManifestCodec.encode(manifest)
        }

        assertEquals(0, error.lineNumber)
        assertTrue(error.detail.contains("theme"), error.detail)
    }

    @Test
    fun 魔数常量与v1布局保持不变() {
        assertEquals("RT2SCREENS/1", ScreenManifestCodec.MAGIC)
        assertEquals("RT2SCREENS/2", ScreenManifestCodec.MAGIC_V2)
    }

    private fun themedText(themeLine: String): String = lines(
        ScreenManifestCodec.MAGIC_V2,
        "package " + THEMED_PACKAGE,
        "count 1",
        themeLine,
        "screen skin.themed",
        "match * 4 0",
        CLAIM,
        "end",
    )

    private fun decl(screenId: String): RenderDecl = RenderDecl(
        screenId = screenId,
        match = ScreenMatch("*", 4),
        claims = listOf(
            FragmentClaimDecl(
                role = FragmentRole.PANEL,
                layer = LayerKind.PANEL,
                priority = 10,
                hitPolicy = HitPolicy.SWALLOW,
                content = RenderContent.Template(RenderTemplate.INFO_CARD, 6),
            ),
        ),
    )

    private fun lines(vararg body: String): String = body.joinToString("\n") + "\n"

    private companion object {
        const val CLASSIC_PACKAGE = "example.skin_classic"
        const val THEMED_PACKAGE = "example.skin_themed"
        const val CLAIM = "claim panel \"\" -1 panel 10 swallow info_card 6"

        const val EXPECTED_V1_TEXT = "RT2SCREENS/1\n" +
            "package example.skin_classic\n" +
            "count 1\n" +
            "screen skin.classic\n" +
            "match * 4 0\n" +
            "claim panel \"\" -1 panel 10 swallow info_card 6\n" +
            "end\n"

        const val EXPECTED_V2_TEXT = "RT2SCREENS/2\n" +
            "package example.skin_themed\n" +
            "count 1\n" +
            "takeover=\"fullscreen\"\n" +
            "theme=\"modern\"\n" +
            "screen skin.themed\n" +
            "match * 4 0\n" +
            "claim panel \"\" -1 panel 10 swallow info_card 6\n" +
            "end\n"
    }
}
