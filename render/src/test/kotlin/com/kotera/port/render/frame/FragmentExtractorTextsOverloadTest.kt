package com.kotera.port.render.frame

import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.core.screen.ScreenRow
import com.kotera.port.core.screen.ScreenRowControl
import com.kotera.port.render.RenderLine
import com.kotera.port.render.view.ConsoleScreen
import com.kotera.port.render.view.ScreenRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * [FragmentExtractor] 三参重载（HYBRID-REFACTOR-1 P1-3）的钉子：**行文本只取一次**。
 *
 * 为什么要有这条重载：覆盖层同一帧里既要 `screen.snapshotText()` 的行串、又要片段快照，
 * 而 `snapshotText()` 每次都新建整屏行串表（`:render` 的 `ConsoleScreen.snapshotText`）。
 * 二参形态内部自己取一次快照，调用方再取一次就是白抄一遍整屏。重载把「哪份文本」交给
 * 调用方，实现只读它、不再回屏。
 *
 * 两条用例分工：
 * 1. 同一屏同一份文本时，三参与二参逐项相同（重载不改变语义）；
 * 2. 屏内容变了而传入文本没变时，三参结果必须停在旧文本上（证明确实没回屏取快照）。
 */
class FragmentExtractorTextsOverloadTest {

    private fun screenOf(rows: List<RenderLine>): ConsoleScreen {
        val screen = ConsoleScreen(clientWidth = 60, maxLog = 100, heightLines = 12)
        screen.submit(rows)
        return screen
    }

    /** 按活屏的按钮命中表重建屏指纹（与生产帧同口径，照 FragmentExtractorMainLoopTest）。 */
    private fun screenKeyOf(screen: ConsoleScreen, functionKey: String): ScreenKey {
        val texts = screen.snapshotText()
        val offset = screen.hitRowBase - screen.visibleRowBase
        val controls = Array(texts.size) { mutableListOf<ScreenRowControl>() }
        for (target in screen.buttons.all()) {
            val row = target.row + offset
            if (row in texts.indices) {
                controls[row] += ScreenRowControl(
                    label = target.label.orEmpty(),
                    submitValue = target.value.toString(),
                    colStart = target.colStart,
                    colEnd = target.colEnd,
                )
            }
        }
        return ScreenKeyBuilder.build(
            functionKey,
            texts.mapIndexed { index, text -> ScreenRow(text, controls[index]) },
        )
    }

    private fun rowsWithButton(): List<RenderLine> = listOf(
        ScreenRows.textLine("▼ 主菜单"),
        ScreenRows.textLine("第1日(一)　所持金:￥99,999"),
        ScreenRows.line(
            ScreenRows.button("打招呼", 1L),
            ScreenRows.run("  "),
            ScreenRows.button("交谈", 2L),
        ),
    )

    @Test
    fun `三参重载与二参对同一屏逐项相同`() {
        val screen = screenOf(rowsWithButton())
        val key = screenKeyOf(screen, "MAIN")
        assertEquals(
            FragmentExtractor.extract(screen, key),
            FragmentExtractor.extract(screen, key, screen.snapshotText()),
            "同一屏同一份文本：重载不得改变提取语义",
        )
    }

    @Test
    fun `三参重载只读传入文本_屏内容变了也不回屏取快照`() {
        val screen = screenOf(rowsWithButton())
        val key = screenKeyOf(screen, "MAIN")
        val texts = screen.snapshotText()
        val fromTexts = FragmentExtractor.extract(screen, key, texts)
        // 屏上再追加一行：snapshotText() 现在与 texts 不同（行数变多）。
        screen.submit(listOf(ScreenRows.textLine("追加一行，把快照变长")))
        assertEquals(
            fromTexts,
            FragmentExtractor.extract(screen, key, texts),
            "重载必须只读传入文本：屏快照已经变了，结果却必须与首帧逐项一致",
        )
        assertNotEquals(
            fromTexts,
            FragmentExtractor.extract(screen, key),
            "二参形态按当前屏取快照，屏内容变了结果也必须变（否则上面那条断言不成立）",
        )
    }
}
