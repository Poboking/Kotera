/** C 档：依赖 core.host 尚未上移 commonMain */
package com.kotera.port.render

import com.kotera.port.core.host.Alignment
import com.kotera.port.core.host.DisplayDivBlock

/**
 * 一条显示行。
 *
 * @property isLogicalLine 本行是否是一个逻辑行的**首行**（折行时只有首段为 true，
 *   spec: `PrintStringBuffer.cs:193,206`）
 * @property isLineEnd 本行是否结束一个逻辑行：PRINTN（`lineEnd=false`）的末行为 false，
 *   下一批内容并入本行（spec: `EmueraConsole.cs:2948-2977`）
 * @property align 本行的对齐方式快照（ALIGNMENT，spec: `Process.cs:1536-1552` 与
 *   `DisplayLineAlignment.cs:3-8`；列偏移的换算见 `adapter/ConsoleAdapter` 的 alignmentShift）。
 *   原版把它存在 `ConsoleDisplayLine.align`（spec: `ConsoleDisplayLine.cs:20,30`），
 *   入列时用 `SetAlignment` 换成按钮的 `PointX` 偏移（spec: `ConsoleDisplayLine.cs:50-91`）。
 * @property temporary REUSELASTLINE 产生的临时行标记（spec: `EmueraConsole.cs:2891-2893`：
 *   下一条正常输出入列前先把末行的临时行删掉）。源侧是 `DisplayLine.isTemporary`。
 * @property noBreak 本行**不参与折行**（原版 `nobr`）。源侧是 `DisplayLine.noBreak`。
 *
 * 原版 `nobr` 是 `Flush` 的调用参数而不是行字段（`FlushSingleLine` 传 true，
 * spec: `PrintStringBuffer.cs:173`；普通 `Flush` 传 false，`:182`；折行判定读它，`:217`），
 * 因为那边布局一次做完。本仓渲染层的 `LineFolder` 会**再折一次**，所以这个事实必须随行带过来，
 * 否则 PRINTSINGLE / REUSELASTLINE / 错误行会被按宽度二次拆开（原版一行不折：
 * `PrintStringBuffer.cs:217`；调用点 `EmueraConsole.cs:3147-3165`、`:3053-3056`、`:3098-3115`）。
 */
data class RenderLine(
    val runs: List<TextRun>,
    val isLogicalLine: Boolean,
    val isLineEnd: Boolean,
    val align: Alignment = Alignment.LEFT,
    val temporary: Boolean = false,
    val noBreak: Boolean = false,
    /**
     * 本行内嵌的**零宽覆盖块**（CONTRACT-HTMLDIV-B1 D3，源侧
     * `core/host/LineBufferConsoleSink.kt` 的 `DisplayLine.divBlocks`，原版
     * `ConsoleDivPart`）：几何/depth/IsRelative/IsEscaped/子行全量透传，适配层不做
     * 任何再解析（与 [runs] 的搬运约定同一条）。消费方是 `adapter/DivOverlayPlanner`
     * —— 按原版逃逸覆盖绘制管线（ConsoleButtonString.cs:165-185 登记、
     * EmueraConsole.cs:1829-1873 depth 降序、ConsoleDivPart.cs:174-206 块内几何）
     * 产出绘制清单；正文行绘制路径**不**画它（原版 `ConsoleButtonString.DrawTo`
     * 对 div 节点整体跳过，ConsoleButtonString.cs:361-364）。
     */
    val divBlocks: List<DisplayDivBlock> = emptyList(),
)

/** 渲染层的数据来源（CONSOLE-2 落地前由测试假实现驱动）。 */
interface RenderSource {
    val lines: List<RenderLine>

    /** 逻辑行计数（LINECOUNT 口径，与是否折行无关）。 */
    val lineCount: Long
}

/**
 * 折行后的一行显示单元 —— `grid` 路的产物，`displaylist`/`scroll`/`button` 路的输入。
 *
 * @property runs 本显示行的段序（跨行按钮在每一行各成一条段，`ConsoleButtonString.DivideAt`
 *   语义，spec: `ConsoleButtonString.cs:187-215`、`PrintStringBuffer.cs:224-236`）
 * @property cells 本行占用的半角格总数（小于等于 `clientWidth`）
 * @property align 本行的对齐方式（从 [RenderLine.align] 透传；折行产生的每一行**各自**对齐，
 *   因为原版 `SetAlignment` 是在 `addDisplayLine` 里对每条显示行分别调用的，
 *   spec: `EmueraConsole.cs:2937-2944` + `ConsoleDisplayLine.cs:50-91`）
 * @property indentCells 本行的**列偏移**（半角格，可为负）：绘制与命中都要在段列号上加上它。
 *   对应原版 `SetAlignment` 算出的 `num3 = num2 - pointX` 并经 `ShiftPositionX` 加到
 *   每个 `ConsoleButtonString.PointX` 上的那一步（spec: `ConsoleDisplayLine.cs:70-90`、
 *   `ConsoleButtonString.cs:307-315`）。PRINTC 的定宽补齐不走这里（它在核心层就被补成空格，
 *   spec: `EmueraConsole.cs:3247-3291`），本字段只承载 ALIGNMENT CENTER/RIGHT 的整行平移。
 *   默认 0 表示未对齐（LEFT 且无偏移），既有生产者不传即保持原行为。
 * @property temporary 临时行标记（从 [RenderLine.temporary] 透传，spec: `EmueraConsole.cs:2891-2893`）
 * @property divBlocks 锚在本行**行条**上的零宽覆盖块（CONTRACT-DIV-WIRE W1）：折行时按
 *   [DisplayDivBlock.anchorCol] 落到「锚列所在的排」（折点边界归前一排 —— 原版零宽节点的
 *   `PointX + Width <= num` 在 `PointX == num` 时留在本行，PrintStringBuffer.cs:217），
 *   多块按各自锚列各归各排；PRINTN 并入时两行的块按序拼接（`adapter/ConsoleAdapter.mergedRow`）。
 *   消费方是 `adapter/DivOverlayPlanner.planFrame` —— 以本行行条顶为锚画覆盖块
 *   （ConsoleDivPart.cs:178 的 pointY 即原版传给 DrawTo 的行条顶，EmueraConsole.cs:1870）。
 *   空表 = 本行无块（绝大多数行的常态，零分配）。
 */
data class DisplayRow(
    val runs: List<TextRun>,
    val cells: Int,
    val isLogicalLine: Boolean,
    val isLineEnd: Boolean,
    val align: Alignment = Alignment.LEFT,
    val indentCells: Int = 0,
    val temporary: Boolean = false,
    val divBlocks: List<DisplayDivBlock> = emptyList(),
)
