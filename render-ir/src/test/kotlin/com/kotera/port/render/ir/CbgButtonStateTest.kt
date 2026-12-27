package com.kotera.port.render.ir

import com.kotera.port.core.host.CbgLayerSnapshot
import com.kotera.port.render.adapter.DivOverlayFrame
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenScene
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * CAP-32：CBG 按钮按下/焦点/松开三态的装配契约。
 *
 * 旧 Canvas 的判式（`CanvasConsoleView.kt:5443`）：
 * `cbgPressedValue != null && layer.isButton && layer.buttonValue == cbgPressedValue`
 * ⇒ 取 `spriteNameB`（null 时照主图）。wgpu 侧 `FrameIrSceneAssembly.cbgQuad` 必须同口径：
 * - 按下（以及旧路径的悬停/焦点同走 `cbgPressedValue` 这一条通道）→ 同值的**所有**按钮层一起换图；
 * - 松开（`pressedCbgButtons` 空）→ 全部回主图；
 * - 非按钮层即使 `buttonValue` 撞值也不换图；
 * - `spriteNameB == null` 的按钮层按下也保持主图。
 */
class CbgButtonStateTest {

    private val metrics = CellMetrics.DEFAULT

    private class Registry(private val names: Set<String>) : FrameSceneImageResolver {
        override fun image(resource: String, upload: Boolean): FrameImage? {
            if (resource !in names) return null
            return FrameImage(
                resource = resource,
                textureId = FrameIrIds.textureId(resource, 64, 64),
                tex = TexSize(64, 64),
                src = SourceBox(0, 0, 64, 64),
                pixels = null,
            )
        }
    }

    private val names = setOf(
        "cbg_a", "cbg_ab",
        "cbg_c", "cbg_cb",
        "cbg_e", "cbg_eb",
        "cbg_n", "cbg_nb",
    )

    private fun assembler() = FrameIrSceneAssembler(
        geometry = FrameSceneGeometry(
            widthPx = 300,
            heightPx = 300,
            metrics = metrics,
            scriptFontPixelSize = metrics.fontPixelSize,
            shapeShiftPx = 0,
            area = PixelArea(0f, 0f, 300f, 300f),
        ),
        images = Registry(names),
    )

    private fun button(
        sprite: String,
        spriteB: String?,
        value: Int,
        depth: Int,
        isButton: Boolean = true,
    ) = CbgLayerSnapshot(
        depth = depth,
        x = 0,
        y = 0,
        spriteName = sprite,
        gid = -1,
        widthPx = 64,
        heightPx = 64,
        spriteNameB = spriteB,
        isButton = isButton,
        buttonValue = value,
        baseHeightPx = 64,
    )

    private fun pick(pressed: Set<Int>): Map<Int, String> {
        // 两个按钮层共享同一 buttonValue（0x112233），另有一个同值但非按钮的层（depth 区分）。
        val layers = listOf(
            button("cbg_a", "cbg_ab", 0x112233, depth = 3),
            button("cbg_c", "cbg_cb", 0x112233, depth = 2),
            button("cbg_e", "cbg_eb", 0x112233, depth = 1, isButton = false),
            button("cbg_n", null, 0x445566, depth = 0),
        )
        val frame = assembler().build(
            FrameSceneRequest(
                scene = ScreenScene(cbgLayers = layers, pressedCbgButtons = pressed),
                background = emptyList(),
                div = DivOverlayFrame.EMPTY,
                imageLayers = emptyList(),
                commands = emptyList(),
                screen = ConsoleScreen(100, 100),
            ),
        )
        return frame.scene.associate { it.z.toInt() to it.image.resource }
    }

    @Test
    fun released_state_uses_base_sprite_for_every_layer() {
        val picked = pick(emptySet())
        assertEquals(4, picked.size, "四层各出一条 quad")
        assertEquals(setOf("cbg_a", "cbg_c", "cbg_e", "cbg_n"), picked.values.toSet())
    }

    @Test
    fun pressed_state_swaps_all_matching_button_layers_only() {
        val picked = pick(setOf(0x112233))
        assertEquals(4, picked.size)
        val used = picked.values.toSet()
        assertEquals(setOf("cbg_ab", "cbg_cb", "cbg_e", "cbg_n"), used, "同值按钮层一起换图；非按钮/撞值无关层不换")
    }

    @Test
    fun pressed_value_without_matching_button_changes_nothing() {
        val picked = pick(setOf(0x999999))
        assertEquals(setOf("cbg_a", "cbg_c", "cbg_e", "cbg_n"), picked.values.toSet())
    }

    @Test
    fun press_then_release_restores_base_sprite() {
        val pressed = pick(setOf(0x445566))
        assertEquals(setOf("cbg_a", "cbg_c", "cbg_e", "cbg_n"), pressed.values.toSet(), "spriteNameB 为 null 时不换图")
        val released = pick(emptySet())
        assertEquals(pressed, released, "松开后与基线逐层一致")
    }
}
