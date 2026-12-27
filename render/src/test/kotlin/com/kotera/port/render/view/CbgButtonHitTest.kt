package com.kotera.port.render.view

import com.kotera.port.core.host.CbgLayerSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CAP-73b：CBG 取色图命中原语与 C# 4.981 蛇版逐式对齐。
 *
 * C# 锚（`reference/emuera-skia-4.981/Emuera/UI/Game/EmueraConsole.cs`）：
 * - `:1342` `clientPoint.Y = point.Y - ClientHeight`（画布 y → CBG 坐标，下沿为原点）；
 * - `:1348` `mapPoint.Y = clientPoint.Y + cbgButtonMap.Height`（取色图与画布底对齐）；
 * - `:1349` 三条界判；`:1352` `c.A == 255` 才命中；`:1354` `buttonNum = c.ToArgb() & 0xFFFFFF`；
 * - `:1968` / `:2096` 按下/悬停换 `ImgB` 的判式 = `isButton && buttonValue == selectingCBGButtonInt`。
 *
 * 排序口径：`ClientBackGroundImage.CompareTo`（`:158` `-zdepth.CompareTo(other.zdepth)`）+
 * `cbgList.Sort()`（`:238`/`:269`）= zdepth 降序；移植侧 `CbgPool` 同序降序出快照，
 * 故 [CbgDrawOrder.hitCbgButton] 收集的 `layerIndices` 必须跟随快照入参序（降序在前）。
 */
class CbgButtonHitTest {

    private fun layer(
        depth: Int,
        value: Int,
        isButton: Boolean = true,
        mapGid: Int = 7,
    ) = CbgLayerSnapshot(
        depth = depth,
        x = 0,
        y = 0,
        spriteName = null,
        gid = -1,
        widthPx = 10,
        heightPx = 10,
        isButton = isButton,
        buttonValue = value,
        buttonMapGid = mapGid,
    )

    @Test
    fun samplePoint_isBottomAligned_whenMapTallerThanCanvas() {
        // 画布高 8、取色图高 12：sampleY = py - 8 + 12 = py + 4（底对齐，不是顶对齐）。
        val point = CbgDrawOrder.buttonMapSamplePoint(
            px = 1, py = 1, canvasHeightPx = 8, mapWidthPx = 10, mapHeightPx = 12,
        )
        requireNotNull(point)
        assertEquals(1, point[0])
        assertEquals(5, point[1])
    }

    @Test
    fun samplePoint_outOfBoundsReturnsNull() {
        // py 落到取色图底沿之外 ⇒ 不取色（原版 :1349 界判）。
        assertNull(
            CbgDrawOrder.buttonMapSamplePoint(
                px = 1, py = 8, canvasHeightPx = 8, mapWidthPx = 10, mapHeightPx = 12,
            ),
        )
        assertNull(
            CbgDrawOrder.buttonMapSamplePoint(
                px = -1, py = 1, canvasHeightPx = 8, mapWidthPx = 10, mapHeightPx = 12,
            ),
        )
    }

    @Test
    fun opaquePixel_hit_stripsAlphaAndKeepsRgbMask() {
        val hit = CbgDrawOrder.hitCbgButton(
            px = 1, py = 1, canvasHeightPx = 8, mapWidthPx = 10, mapHeightPx = 12,
            colorAt = { _, _ -> 0xFF123456.toInt() },
            layers = listOf(layer(depth = 3, value = 0x123456)),
        )
        requireNotNull(hit)
        assertEquals(0x123456, hit.value)
        assertEquals(7, hit.buttonMapGid)
        assertEquals(1, hit.layerIndices.size)
    }

    @Test
    fun transparentPixel_doesNotHit() {
        val hit = CbgDrawOrder.hitCbgButton(
            px = 1, py = 1, canvasHeightPx = 8, mapWidthPx = 10, mapHeightPx = 12,
            colorAt = { _, _ -> 0x7F123456.toInt() },
            layers = listOf(layer(depth = 3, value = 0x123456)),
        )
        assertNull(hit)
    }

    @Test
    fun emptyLayersOrMissingMapGid_returnNull() {
        assertNull(
            CbgDrawOrder.hitCbgButton(
                px = 1, py = 1, canvasHeightPx = 8, mapWidthPx = 10, mapHeightPx = 12,
                colorAt = { _, _ -> 0xFF123456.toInt() },
                layers = emptyList(),
            ),
        )
        assertNull(
            CbgDrawOrder.hitCbgButton(
                px = 1, py = 1, canvasHeightPx = 8, mapWidthPx = 10, mapHeightPx = 12,
                colorAt = { _, _ -> 0xFF123456.toInt() },
                layers = listOf(layer(depth = 3, value = 0x123456, mapGid = -1)),
            ),
        )
    }

    @Test
    fun layerIndices_followDescendingDepthOrder_andExcludeNonButton() {
        // 快照入参已是 zdepth 降序（CbgPool 维持）：同值两层按钮 + 一层同值非按钮。
        val layers = listOf(
            layer(depth = 3, value = 0xAABBCC),
            layer(depth = 1, value = 0xAABBCC),
            layer(depth = 0, value = 0xAABBCC, isButton = false),
        )
        val hit = CbgDrawOrder.hitCbgButton(
            px = 1, py = 1, canvasHeightPx = 8, mapWidthPx = 10, mapHeightPx = 12,
            colorAt = { _, _ -> 0xFFAABBCC.toInt() },
            layers = layers,
        )
        requireNotNull(hit)
        assertEquals(0xAABBCC, hit.value)
        // 降序在前：depth 3 → 下标 0；depth 1 → 下标 1；非按钮层不进命中表。
        assertEquals(listOf(0, 1), hit.layerIndices)
        assertTrue(2 !in hit.layerIndices)
    }
}
