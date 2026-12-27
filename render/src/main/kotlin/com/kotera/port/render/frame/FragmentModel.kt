/** C 档：内联全限定名依赖 core.screen 尚未上移 */
package com.kotera.port.render.frame

/**
 * 一次提取的「活屏」半边输入：活屏、结构指纹与当前可见行。
 *
 * @property screen 活屏（只读，取宽度与按钮命中表基址）。
 * @property screenKey 该屏的结构指纹（取稳定身份前缀）。
 * @property rows 可见行（只读，用来判定行内图元与 div 覆盖块）。
 */
internal class FragmentFrameView(
    val screen: com.kotera.port.render.view.ConsoleScreen,
    val screenKey: com.kotera.port.core.screen.ScreenKey,
    val rows: List<com.kotera.port.render.DisplayRow>,
)

/**
 * 一次提取的「纯表」半边输入：逐行文本、控件、形状与类别。
 *
 * @property texts 本帧行文本（长度即行数）。
 * @property controlsByRow 逐行控件表。
 * @property shapes 逐行形状。
 * @property buckets 逐行类别（null 表示该行不进任何片段）。
 */
internal class FragmentRowTables(
    val texts: List<String>,
    val controlsByRow: Array<MutableList<FragmentControl>>,
    val shapes: Array<com.kotera.port.core.screen.RowShape>,
    val buckets: Array<FragmentCategory?>,
)
