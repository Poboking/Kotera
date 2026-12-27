package com.kotera.port.render.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 根级 takeover 属性的编解码口径（架构组裁决 1）：认属性、对称写出、未知值与非法位置不拒载。
 *
 * 逐屏盖章是装载器的职责（裁决 2），本类只钉文档级解析结果。
 */
class ScreenManifestCodecTakeoverTest {

    @Test
    fun 根级属性解码到容器并往返不丢() {
        val decoded = ScreenManifestCodec.decode(fullscreenText())

        assertEquals(FULLSCREEN, decoded.takeover)
        assertEquals(FULLSCREEN_PACKAGE, decoded.packageId)
        assertEquals(listOf("takeover.full"), decoded.screens.map { it.screenId })

        val again = ScreenManifestCodec.decode(ScreenManifestCodec.encode(decoded))
        assertEquals(FULLSCREEN, again.takeover)
        assertEquals(decoded.screens, again.screens)
    }

    @Test
    fun 根级属性编码位置在count之后首个屏之前() {
        val encoded = ScreenManifestCodec.encode(
            PackageScreenManifest(FULLSCREEN_PACKAGE, listOf(decl("takeover.full")), FULLSCREEN),
        )
        val lines = encoded.split("\n")

        assertEquals(ScreenManifestCodec.MAGIC, lines[0])
        assertEquals("package $FULLSCREEN_PACKAGE", lines[1])
        assertEquals("count 1", lines[2])
        assertEquals("takeover=\"fullscreen\"", lines[3])
        assertTrue(lines[4].startsWith("screen "), encoded)
    }

    @Test
    fun 老侧车无属性往返逐字节不变() {
        val text = absentText()

        assertEquals(text, ScreenManifestCodec.encode(ScreenManifestCodec.decode(text)))
    }

    @Test
    fun 未知属性值按未声明并给一行诊断() {
        val diagnostics = ArrayList<String>()
        val text = fullscreenText().replace("\"fullscreen\"", "\"bogus\"")

        val decoded = ScreenManifestCodec.decode(text) { diagnostics += it }

        assertNull(decoded.takeover)
        assertEquals(listOf("takeover.full"), decoded.screens.map { it.screenId })
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics.single().contains("takeover"), diagnostics.single())
    }

    @Test
    fun 属性写在首个屏之后按未声明且其余屏正常解出() {
        val text = lines(
            ScreenManifestCodec.MAGIC,
            "package kotera.demo.hud",
            "count 2",
            "screen hud.abc",
            "match * 4 0",
            CLAIM,
            "end",
            "takeover=\"fullscreen\"",
            "screen hud.zed",
            "match * 4 0",
            CLAIM,
            "end",
        )
        val diagnostics = ArrayList<String>()

        val decoded = ScreenManifestCodec.decode(text) { diagnostics += it }

        assertNull(decoded.takeover)
        assertEquals(listOf("hud.abc", "hud.zed"), decoded.screens.map { it.screenId })
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics.single().contains("位置非法"), diagnostics.single())
    }

    @Test
    fun 属性键大小写不敏感且值按单一口径归一() {
        val text = lines(
            ScreenManifestCodec.MAGIC,
            "package kotera.demo.hud",
            "count 1",
            "TAKEOVER=\"FullScreen\"",
            "screen hud.takeover",
            "match * 4 0",
            CLAIM,
            "end",
        )

        assertEquals(FULLSCREEN, ScreenManifestCodec.decode(text).takeover)
    }

    private fun decl(screenId: String): RenderDecl = RenderDecl(
        screenId = screenId,
        match = ScreenMatch("*", 4),
        claims = listOf(FragmentClaimDecl(role = FragmentRole.STATUS)),
    )

    private fun fullscreenText(): String = lines(
        ScreenManifestCodec.MAGIC,
        "package $FULLSCREEN_PACKAGE",
        "count 1",
        "takeover=\"fullscreen\"",
        "screen takeover.full",
        "match * 4 0",
        CLAIM,
        "end",
    )

    private fun absentText(): String = lines(
        ScreenManifestCodec.MAGIC,
        "package $ABSENT_PACKAGE",
        "count 1",
        "screen takeover.absent",
        "match * 4 0",
        CLAIM,
        "end",
    )

    private fun lines(vararg body: String): String = body.joinToString("\n") + "\n"

    private companion object {
        const val FULLSCREEN = "fullscreen"
        const val FULLSCREEN_PACKAGE = "example.takeover_fullscreen"
        const val ABSENT_PACKAGE = "example.takeover_absent"
        const val CLAIM = "claim panel \"\" -1 panel 10 swallow info_card 6"
    }
}
