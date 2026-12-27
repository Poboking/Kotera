/** C 档：依赖 core.screen 尚未上移 commonMain */
package com.kotera.port.render.frame

import com.kotera.port.core.screen.RowShape
import com.kotera.port.core.screen.ScreenKey

/**
 * 片段提取的**窗口聚合**职责（P1-4 拆分之三，纯函数）。
 *
 * 把已归类的连续行窗折成 [FragmentSnapshot]：几何（半角格半开矩形）、控件（带片段内行号与步进极性）、
 * 读数、正文与标题、浮岛感知（[FragmentSnapshot.hasGraphic]）、形状签名，最后按**稳定身份**编 instance。
 *
 * 稳定身份口径（HYBRID-UI-W3B P1-1）：
 * - role 只由语义类别决定（status / panel / header / buttons / text 与 stepper.标签），
 *   **绝不拼行号**；
 * - 同屏同 role 按出现顺序分配 instance = 0, 1, 2…，于是滚屏时同一个槽位仍然认同一片段，
 *   只有「同类片段多出一个」才会新增实例；
 * - 片段身份前缀用 [ScreenKey.stableId]（只由结构决定），正文刷新不换宿主。
 *
 * 函数无副作用、不读时钟、不依赖哈希表迭代顺序。
 */
internal object FragmentWindowAggregator {

    /**
     * 折窗并编身份。
     *
     * @param frame 活屏、结构指纹与可见行（只读）。
     * @param tables 逐行文本、控件、形状与类别。
     * @return 片段表 + 覆盖率读数。
     */
    fun aggregate(frame: FragmentFrameView, tables: FragmentRowTables): FragmentExtractionResult {
        val fragments = mutableListOf<FragmentSnapshot>()
        var lastSection = ""
        var start = 0
        while (start < tables.buckets.size) {
            val category = tables.buckets[start]
            if (category == null) {
                start += 1
                continue
            }
            val end = runEnd(tables, start, category)
            val section = if (category == FragmentCategory.BUTTONS) lastSection else ""
            fragments += fragmentOf(frame, tables, FragmentWindow(category, start, end, section))
            if (category == FragmentCategory.HEADER) {
                lastSection = FragmentSemantics.sectionOf(fragments.last().fullText)
            }
            start = end + 1
        }
        return FragmentExtractionResult(
            fragments = assignInstances(fragments),
            stats = statsOf(frame, tables),
        )
    }

    /**
     * 同类行的连续终点（含起点）；步进行逐行独立，面板按分隔线成块，都不跨块合并。
     *
     * 面板块在类别表里是连着的（一块的收尾分隔线紧挨下一块的开头分隔线，两行同类），所以
     * 光看类别会把相邻面板吞成一片；判据落在形状上：**上一行也是分隔线**的分隔线就是新面板的
     * 开头（老面板的收尾分隔线紧跟在正文之后，不会连号）。
     */
    private fun runEnd(tables: FragmentRowTables, start: Int, category: FragmentCategory): Int {
        if (category == FragmentCategory.STEPPER) return start
        val buckets = tables.buckets
        var end = start
        while (end + 1 < buckets.size && buckets[end + 1] == category) {
            if (category == FragmentCategory.PANEL && startsPanel(tables.shapes, end + 1)) break
            end += 1
        }
        return end
    }

    /** 这一行是不是一块新面板的开头分隔线（前一行也是分隔线）。 */
    private fun startsPanel(shapes: Array<RowShape>, index: Int): Boolean =
        shapes[index] == RowShape.DIVIDER && shapes[index - 1] == RowShape.DIVIDER

    /** 同 role 按出现序编 instance：首个为 0，后续递增；跨角色互不干扰。 */
    private fun assignInstances(fragments: List<FragmentSnapshot>): List<FragmentSnapshot> {
        if (fragments.isEmpty()) return fragments
        val nextByRole = HashMap<String, Int>(fragments.size)
        return fragments.map { fragment ->
            val role = fragment.id.role
            val instance = nextByRole[role] ?: 0
            nextByRole[role] = instance + 1
            if (instance == 0) fragment else fragment.copy(id = fragment.id.copy(instance = instance))
        }
    }

    /** 把一段连续同类行折成一个片段。 */
    private fun fragmentOf(
        frame: FragmentFrameView,
        tables: FragmentRowTables,
        window: FragmentWindow,
    ): FragmentSnapshot {
        val category = window.category
        val start = window.start
        val end = window.end
        val controls = mutableListOf<FragmentControl>()
        for (index in start..end) {
            for (control in tables.controlsByRow[index]) {
                controls += control.copy(rowInFragment = index - start)
            }
        }
        val stepper = category == FragmentCategory.STEPPER
        val gauges = FragmentSemantics.gauges(category, tables.texts, start, end)
        val width = frame.screen.clientWidth
        val colStart = if (stepper || controls.isEmpty()) 0 else controls.minOf { it.colStart }.coerceIn(0, width)
        val colEnd = if (stepper || controls.isEmpty()) width else controls.maxOf { it.colEnd }.coerceIn(0, width)
        val fullText = tables.texts.subList(start, end + 1)
            .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return FragmentSnapshot(
            id = FragmentId(frame.screenKey.stableId, roleOf(category, gauges.firstOrNull())),
            rect = FragmentRect(start, end + 1, colStart, colEnd),
            kind = category.kind,
            title = FragmentSemantics.titleOf(fullText, category),
            controls = FragmentSemantics.controlRoles(controls, stepper),
            gauge = gauges.firstOrNull(),
            fullText = fullText,
            extraGauges = gauges.drop(1),
            section = window.section,
            hasGraphic = (start..end).any { rowHasGraphic(frame.rows.getOrNull(it)) },
            shapeSignature = FragmentRowClassifier.signature(
                Array(end - start + 1) { tables.shapes[start + it] },
            ),
        )
    }

    /** 片段身份里的稳定角色：步进优先用读数标签，读不出退回类别角色（不再带回退行号）。 */
    private fun roleOf(category: FragmentCategory, firstGauge: FragmentGauge?): String {
        if (category != FragmentCategory.STEPPER) return category.role
        val label = firstGauge?.label.orEmpty()
        return if (label.isBlank()) category.role else category.role + "." + label
    }

    /** 覆盖率读数：未识别行 = 没有归入任何类别的行（空行与纯分隔线天然落在这里）。 */
    private fun statsOf(frame: FragmentFrameView, tables: FragmentRowTables): ExtractionStats {
        val recognized = tables.buckets.count { it != null }
        return ExtractionStats(
            totalRows = tables.texts.size,
            recognizedRows = recognized,
            unrecognizedRows = tables.texts.size - recognized,
            graphicRows = tables.texts.indices.count { rowHasGraphic(frame.rows.getOrNull(it)) },
            shapeSignature = FragmentRowClassifier.signature(tables.shapes),
        )
    }

    /** 一行是否携带图元：行内内联图元（图片/色块）或零宽 div 覆盖块任一命中即算。 */
    private fun rowHasGraphic(row: com.kotera.port.render.DisplayRow?): Boolean =
        row != null && (row.divBlocks.isNotEmpty() || row.runs.any { it.graphic != null })
}

/**
 * 一个待折的行窗：类别、首末行与分区名。
 *
 * @property category 行窗类别。
 * @property start 首行（含）。
 * @property end 末行（含）。
 * @property section 按钮组的分区名（取最近上方标题的归一化文本），其余类别为空串。
 */
private class FragmentWindow(
    val category: FragmentCategory,
    val start: Int,
    val end: Int,
    val section: String,
)
