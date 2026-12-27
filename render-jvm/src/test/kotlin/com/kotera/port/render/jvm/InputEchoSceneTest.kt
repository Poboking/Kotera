package com.kotera.port.render.jvm

import com.kotera.port.core.host.InputRequest
import com.kotera.port.core.host.InputRequest.InputType
import com.kotera.port.render.ir.SceneText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W13 桌面输入行回显构件定点用例：等待 `INT`/`STR` 时把缓冲 + 光标落到帧底，
 * 代理对不被切断；无等待 / 非数值字符串等待时静默。
 */
class InputEchoSceneTest {

    private val fontFamily = "Saitamaar"

    @Test
    fun echo_splits_codepoints_including_surrogate_pair_and_places_caret() {
        // 光标在「测试」之后、emoji 之前：前缀 测试，光标 |，后缀 😀。
        val scene: SceneText = InputEchoScene.sceneTexts(
            typed = "测试😀",
            cursor = 2,
            awaiting = InputRequest(InputType.STR),
            fontFamily = fontFamily,
            rowTop = 48f,
        ).single()

        // 😀 = 单码位 128512，不被切成两个代理单元；光标 `|` = 124。
        assertEquals(listOf(27979, 35797, 124, 128512), scene.glyphs.map { it.codePoint })
        assertEquals("Saitamaar", scene.glyphs.first().fontName)
        assertEquals(0f, scene.originX)
        assertEquals(48f, scene.rowTopPx)
        assertEquals(InputEchoScene.ECHO_FORE, scene.colorArgb)
        assertEquals(InputEchoScene.ECHO_Z, scene.z)
    }

    @Test
    fun no_awaiting_stays_silent() {
        assertTrue(
            InputEchoScene.sceneTexts(
                typed = "abc",
                cursor = 1,
                awaiting = null,
                fontFamily = fontFamily,
                rowTop = 48f,
            ).isEmpty(),
        )
    }

    @Test
    fun empty_buffer_still_shows_caret_for_int_await() {
        val scene = InputEchoScene.sceneTexts(
            typed = "",
            cursor = 0,
            awaiting = InputRequest(InputType.INT),
            fontFamily = fontFamily,
            rowTop = 30f,
        ).single()

        assertEquals(listOf(124), scene.glyphs.map { it.codePoint })
        assertEquals(30f, scene.rowTopPx)
    }
}
