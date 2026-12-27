/** C 档：依赖 core.screen 尚未上移 commonMain */
package com.kotera.port.render.frame

import com.kotera.port.core.screen.RowShape
import com.kotera.port.core.screen.ScreenKey
import com.kotera.port.core.screen.ScreenKeyBuilder
import com.kotera.port.core.screen.ScreenRow
import com.kotera.port.core.screen.ScreenRowControl
import com.kotera.port.render.view.ConsoleScreen

/**
 * 片段提取的**行分类**职责（P1-4 拆分之一，纯函数）。
 *
 * 只管三件事：把活屏的按钮命中表摊到「快照行」上、给出逐行形状与形状签名、以及从分隔线切出
 * 面板行窗。语义判定（状态带、读数、极性）在 [FragmentSemantics]；折窗与身份编号在 [FragmentWindowAggregator]；
 * 本类不构造片段、不碰像素。
 *
 * 形状表的单一来源是核心层 [ScreenKeyBuilder.classify]：屏指纹与当前行数一致时直接复用
 * [ScreenKey.rows]，否则逐行现算 —— 两条路判定口径相同，只是省一次重算，避免同一屏出现两种形状。
 */
internal object FragmentRowClassifier {

    /** 面板至少覆盖的行数：两条分隔线 + 至少一行内容。 */
    private const val MIN_PANEL_ROWS = 3

    /** 面板最多覆盖的行数：再大就是一块信息区，吞成一片会连带吃掉里面的可点行。 */
    private const val PANEL_MAX_ROWS = 12

    /**
     * 按钮命中表按「快照行」归集控件。
     *
     * 命中行的基址与可见行基址的差就是两套行号的偏移；落在窗口外的命中目标直接丢弃。
     *
     * @param screen 活屏（只读）。
     * @param rowCount 本帧参与提取的行数。
     * @return 每行一个控件表（可变列表，后续按行追加行内偏移）。
     */
    fun controlsByRow(screen: ConsoleScreen, rowCount: Int): Array<MutableList<FragmentControl>> {
        val result = Array(rowCount) { mutableListOf<FragmentControl>() }
        val offset = screen.hitRowBase - screen.visibleRowBase
        for (target in screen.buttons.all()) {
            val row = target.row + offset
            if (row in 0 until rowCount) {
                result[row] += FragmentControl(
                    label = target.label.orEmpty(),
                    submitValue = target.value.toString(),
                    colStart = target.colStart,
                    colEnd = target.colEnd,
                )
            }
        }
        return result
    }

    /**
     * 逐行形状表。
     *
     * @param screenKey 该屏的结构指纹。
     * @param texts 本帧行文本（长度即行数）。
     * @param controlsByRow [controlsByRow] 摊好的控件表，形状判定要看按钮数量。
     * @return 与 [texts] 等长的形状序列。
     */
    fun shapesOf(
        screenKey: ScreenKey,
        texts: List<String>,
        controlsByRow: Array<MutableList<FragmentControl>>,
    ): Array<RowShape> =
        if (screenKey.rows.size == texts.size) {
            screenKey.rows.toTypedArray()
        } else {
            Array(texts.size) { index ->
                ScreenKeyBuilder.classify(
                    ScreenRow(
                        texts[index],
                        controlsByRow[index].map {
                            ScreenRowControl(it.label, it.submitValue, it.colStart, it.colEnd)
                        },
                    ),
                )
            }
        }

    /**
     * 逐行形状的字符签名：每行一个字符码，顺序敏感、长度等于行数。
     *
     * 码表见 [codeOf]。签名只反映结构（不看正文），所以「同一片段正文刷新」不改签名、
     * 「版式换了」必然改签名 —— 上层据此判断一个片段的重绘是否真的换了版式。
     *
     * @param shapes 逐行形状。
     * @return 签名串（空屏为空串）。
     */
    fun signature(shapes: Array<RowShape>): String {
        val out = StringBuilder(shapes.size)
        for (shape in shapes) out.append(codeOf(shape))
        return out.toString()
    }

    /**
     * 分隔线围出的候选面板行窗（含收尾分隔线，两端都含）。
     *
     * 相邻面板各成一段：一块面板的收尾分隔线紧跟正文、不会与开头连号；两条连号的分隔线即下一块
     * 的开头，所以三块连续面板不会被并成一块。
     *
     * @param shapes 逐行形状。
     * @return 按行序排列的面板行窗。
     */
    fun panelSpans(shapes: Array<RowShape>): List<IntRange> {
        val spans = mutableListOf<IntRange>()
        var start = 0
        while (start < shapes.size) {
            if (shapes[start] != RowShape.DIVIDER) {
                start += 1
                continue
            }
            val end = nextDivider(shapes, start)
            if (end >= 0 && isPanelSpan(shapes, start, end)) {
                spans += start..end
                start = end + 1
            } else {
                start += 1
            }
        }
        return spans
    }

    /** 分隔线围出的段是否值得整体吞成一块面板（含可交互行或过长都不算）。 */
    private fun isPanelSpan(shapes: Array<RowShape>, start: Int, end: Int): Boolean {
        val span = end - start + 1
        val interactive = (start..end).any {
            shapes[it] == RowShape.STEPPER || shapes[it] == RowShape.BUTTON_ROW
        }
        return span in MIN_PANEL_ROWS..PANEL_MAX_ROWS && !interactive
    }

    /** 从 from 之后找下一条分隔线（找不到返回 -1）。 */
    private fun nextDivider(shapes: Array<RowShape>, from: Int): Int =
        (from + 1 until shapes.size).firstOrNull { shapes[it] == RowShape.DIVIDER } ?: -1
    /** 形状到签名码：`e` 空行、`d` 分隔线、`h` 标题、`k` 键值、`s` 步进、`b` 按钮行、`t` 正文。 */
    private fun codeOf(shape: RowShape): Char = when (shape) {
        RowShape.EMPTY -> 'e'
        RowShape.DIVIDER -> 'd'
        RowShape.HEADER -> 'h'
        RowShape.KEY_VALUE -> 'k'
        RowShape.STEPPER -> 's'
        RowShape.BUTTON_ROW -> 'b'
        RowShape.TEXT -> 't'
    }
}
