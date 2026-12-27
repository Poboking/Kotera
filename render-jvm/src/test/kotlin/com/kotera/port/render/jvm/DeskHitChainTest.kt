package com.kotera.port.render.jvm

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.host.LineBufferConsoleSink
import com.kotera.port.core.host.mouseStateOf
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.proc.GameSession
import com.kotera.port.core.proc.SessionIdentity
import com.kotera.port.core.proc.SessionRuntime
import com.kotera.port.core.proc.SessionUi
import com.kotera.port.render.HitTarget
import com.kotera.port.render.adapter.DivOverlayFrame
import com.kotera.port.render.adapter.DivOverlayPlanner
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * W8-2 Lane A 命中与指针链定点用例（契约 §2.2）。
 *
 * 直测生产装配口（真实 [ScreenAssembly] + 最小 [GameSession]），覆盖：
 * - 正文行按钮点击：按被点中目标的行带 + 列区间中点回写，并经按钮通道提交；
 * - 同值多按钮：回写被点中的那一条，不取 last 一条的行带；
 * - 指针离开客户区：清 div 指针与 MouseState 客户区标记；
 * - 画布外空白点击：不提交；
 * - div 覆盖块按钮：命中矩形中点回写；
 * - 上翻离开底部后的点击：命中按贴底前视图算，贴底动作无论是否命中都执行并回贴底。
 *
 * 行几何（`rowHeightPx` / `lineHeightPx` / `pureArtRow`）当前按等距保守给，统一行表由 B 交付后
 * 接同一 `RowLayout.Plan`；本用例不依赖压缩行纵盒。
 */
class DeskHitChainTest {

    private fun newSession(): GameSession {
        val root = Files.createTempDirectory("desk-hit-chain-")
        val b = CodeBuilder()
        val entry = b.declareFunction("ENTRY", b.here(), arity = 0, slotCount = 2)
        b.emit(Opcode._RET, 0, 0, 0, 1)
        return GameSession(
            sessionIdentity = SessionIdentity(
                gameRoot = root,
                program = b.build(entry),
                metadata = BootMetadata(functions = listOf(FuncMeta(index = 0, key = "ENTRY"))),
            ),
            sessionRuntime = SessionRuntime(),
            sessionUi = SessionUi(consoleWidth = COLUMNS),
        )
    }

    /** 装配空装配体（尚未推行 / 泵帧）；需要按实际视口行数布行的用例用它。 */
    private fun buildAssembly(): ScreenAssembly {
        val session = newSession()
        return ScreenAssembly(
            session = session,
            columns = COLUMNS,
            screenW = 2400,
            screenH = 1350,
            densityDpi = 160,
            referenceRender = false,
        )
    }

    /**
     * 装配真实 ScreenAssembly：行经生产 sink 推（`printLine`/`printButton`/`newLine`），
     * 首帧由 `feed.pump()` 适配进屏 —— 与生产发布同一条桥，不直填屏上快照。
     */
    private fun assemble(push: LineBufferConsoleSink.() -> Unit): ScreenAssembly {
        val assembly = buildAssembly()
        assembly.session.console.push()
        // 裸会话没有 VM 循环让出边界，需要手动发布一帧：`frameSnapshot()` 只读 `publishedLines`，
        // 不发布的话首帧快照为空（与生产 `publishFrame` 同一入口）。
        assembly.session.console.publishFrame()
        assertNotNull(assembly.pump(), "首帧必须产出")
        return assembly
    }

    private fun centerOf(assembly: ScreenAssembly, target: HitTarget): Pair<Int, Int>? =
        assembly.screen.buttonCenterOfTarget(
            target,
            assembly.metrics.cellPixelWidth,
            assembly.composer::rowTopPx,
            assembly.composer.canvasHeightPx,
        )

    @Test
    fun tap_row_button_writes_back_target_center_and_submits() {
        val assembly = assemble {
            printLine("見出し")
            printButton("[1] 開始", 1L)
            newLine()
        }
        val target = assembly.screen.buttons.all().single { it.value.toString() == "1" }
        val center = assertNotNull(centerOf(assembly, target))
        val pendingBefore = assembly.session.inputSink.pendingCount

        assembly.requestTap(center.first, center.second, ScreenAssembly.MOUSE_BUTTON_LEFT)
        assembly.pump()

        val mouse = mouseStateOf(assembly.session.store.aux)
        assertEquals(center, mouse.positionX to mouse.positionY, "回写点必须落在被点中目标的中心")
        val pointing = assembly.screen.hitPointingAt(
            mouse.positionX,
            mouse.positionY,
            assembly.metrics,
            assembly.composer.canvasHeightPx,
        )
        assertEquals(target, assembly.screen.focusedTarget(pointing), "焦点必须是被点中的按钮")
        assertTrue(
            assembly.session.inputSink.pendingCount > pendingBefore,
            "按钮点击必须经按钮通道提交入队",
        )
    }

    @Test
    fun duplicate_value_tap_writes_back_clicked_not_last() {
        val assembly = assemble {
            printButton("[0] 上", 0L)
            newLine()
            printLine("中段")
            printButton("[0] 下", 0L)
            newLine()
        }
        val all = assembly.screen.buttons.all().filter { it.value.toString() == "0" }
        assertEquals(2, all.size, "本用例要两段同值按钮")
        val first = all.first()
        val firstCenter = assertNotNull(centerOf(assembly, first))
        val lastCenter = assertNotNull(centerOf(assembly, all.last()))

        assembly.requestTap(firstCenter.first, firstCenter.second, ScreenAssembly.MOUSE_BUTTON_LEFT)
        assembly.pump()

        val mouse = mouseStateOf(assembly.session.store.aux)
        assertEquals(firstCenter, mouse.positionX to mouse.positionY, "回写必须落在被点中的第一条")
        assertFalse(
            lastCenter.second == firstCenter.second,
            "同值多按钮不得回写 last 一条的行带",
        )
    }

    @Test
    fun pointer_exit_clears_div_pointer_and_client_flag() {
        val assembly = assemble { printLine("现场") }
        val mouse = mouseStateOf(assembly.session.store.aux)

        assembly.requestPointer(10, 10)
        assembly.pump()
        assertTrue(mouse.isPointerInClientArea(), "指针移动后应在客户区内")

        assembly.requestPointerExit()
        assembly.pump()
        assertEquals(-1, mouse.positionX, "退出后指针 X 置 -1")
        assertEquals(-1, mouse.positionY, "退出后指针 Y 置 -1")
        assertFalse(mouse.isPointerInClientArea(), "退出后不得判定为客户区内")
        assertEquals(null, assembly.screen.focusedDiv(), "退出后 div 焦点必须清空")
    }

    @Test
    fun blank_tap_outside_canvas_submits_nothing() {
        val assembly = assemble { printLine("空白") }
        val pendingBefore = assembly.session.inputSink.pendingCount

        assembly.requestTap(-1, 0, ScreenAssembly.MOUSE_BUTTON_LEFT)
        assembly.pump()

        assertEquals(
            pendingBefore,
            assembly.session.inputSink.pendingCount,
            "画布外空白点击不得提交入队",
        )
    }

    @Test
    fun tap_div_button_writes_back_div_center() {
        val assembly = assemble { printLine("正文") }
        val block = DivOverlayPlanner.Block(
            depth = -1,
            borderRectPx = DivOverlayPlanner.Rect(20, 40, 120, 60),
            backgroundArgb = 0xFF102030.toInt(),
            borderWidthsPx = listOf(0, 0, 0, 0),
            borderColorArgb = listOf(0),
            contentBoxPx = DivOverlayPlanner.Rect(20, 40, 120, 60),
            radiusPx = emptyList(),
            children = listOf(
                DivOverlayPlanner.ChildRow(
                    html = "<div>",
                    xPx = 20,
                    yPx = 40,
                    subDivisionWidthPx = 120,
                    runs = listOf(com.kotera.port.render.view.ScreenRows.button("[7] 弹窗", 7L)),
                    cmds = emptyList(),
                    alignOffsetCells = 0,
                ),
            ),
            isRelative = false,
        )
        val overlay = DivOverlayFrame(emptyList(), listOf(block))
        assembly.screen.updateDivOverlay(overlay, assembly.metrics, assembly.composer.canvasHeightPx)
        val div = assertNotNull(assembly.screen.divTargets().singleOrNull(), "div 子行按钮没进命中表")
        // 回写点 = div 命中矩形中点（与 `writebackDiv` 同式），不用固定探针点（纵盒可能比块矮）。
        val cx = (div.xPx + div.widthPx / 2f).toInt()
        val cy = (div.yPx + div.heightPx / 2f).toInt()
        val pendingBefore = assembly.session.inputSink.pendingCount

        assembly.requestTap(cx, cy, ScreenAssembly.MOUSE_BUTTON_LEFT)
        assembly.pump()

        val mouse = mouseStateOf(assembly.session.store.aux)
        assertEquals(div, assembly.screen.divHitAt(mouse.positionX, mouse.positionY), "回写点必须命中同一条 div 按钮")
        assertTrue(
            mouse.positionX in div.xPx.toInt()..(div.xPx + div.widthPx).toInt() &&
                mouse.positionY in div.yPx.toInt()..(div.yPx + div.heightPx).toInt(),
            "回写点 $mouse 不在 div 命中矩形内",
        )
        assertTrue(
            assembly.session.inputSink.pendingCount > pendingBefore,
            "div 按钮点击必须经按钮通道提交入队",
        )
    }

    @Test
    fun blank_tap_off_bottom_snaps_back_to_bottom_without_submit() {
        val assembly = assemble {
            repeat(60) { printLine("行 $it") }
        }
        val vp = assembly.screen.viewport
        assertTrue(vp.atBottom, "首帧应贴底")

        vp.scrollUp(10)
        assertFalse(vp.atBottom, "上翻后应离开底部")
        val pendingBefore = assembly.session.inputSink.pendingCount

        // 画布内空白点击：命中按贴底前视图算（本屏无按钮），贴底动作照样执行。
        assembly.requestTap(10, 10, ScreenAssembly.MOUSE_BUTTON_LEFT)
        assembly.pump()

        assertTrue(vp.atBottom, "空白点击后必须回贴底")
        assertEquals(
            pendingBefore,
            assembly.session.inputSink.pendingCount,
            "空白点击不得提交入队",
        )
    }

    @Test
    fun button_tap_off_bottom_submits_pre_snap_target_and_snaps_back() {
        val assembly = buildAssembly()
        val vp = assembly.screen.viewport
        val h = vp.heightLines
        // 按钮放在「初始底部窗口」与「上翻 h/2 后窗口」的重叠行：初始可见末 h 行，
        // 上翻后该行仍在可见窗内，命中按贴底前视图取得到。
        with(assembly.session.console) {
            repeat(h) { printLine("filler before $it") }
            printButton("[1] 開始", 1L)
            newLine()
            repeat(h - 1) { printLine("filler after $it") }
            publishFrame()
        }
        assertNotNull(assembly.pump(), "首帧必须产出")

        val target = assembly.screen.buttons.all().single { it.value.toString() == "1" }
        val center = assertNotNull(centerOf(assembly, target))

        vp.scrollUp(h / 2)
        assertFalse(vp.atBottom, "上翻后应离开底部")

        // 命中目标按贴底前视图取好；提交照旧，贴底动作在命中判定之后执行。
        val pendingBefore = assembly.session.inputSink.pendingCount
        assembly.requestTap(center.first, center.second, ScreenAssembly.MOUSE_BUTTON_LEFT)
        assembly.pump()

        assertTrue(vp.atBottom, "按钮点击后必须回贴底")
        assertTrue(
            assembly.session.inputSink.pendingCount > pendingBefore,
            "按钮点击必须经按钮通道提交入队",
        )
        val trail = assembly.session.inputSink.recentInputTrail()
        assertTrue(
            trail.any { it.contains("btn=1") },
            "提交条目必须携带被点中的按钮值，实际=$trail",
        )
    }

    private companion object {
        const val COLUMNS = 199
    }
}
