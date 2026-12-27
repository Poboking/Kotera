package com.kotera.port.core.proc

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 架构守卫：五视图与派生屏蔽位图只能经 `ProcessRuntime` 的不可变视图快照发布。
 *
 * 拦的反模式是「回到若干个散字段、换装时逐个赋值」——新增派生面时只要漏一行，
 * 就会出现「program 换了、屏蔽表还是旧的」这类半发布。
 */
class ModHotViewSnapshotAuditTest {

    @Test
    fun `五视图只经不可变快照发布`() {
        val text = sourceFile().readText()
        assertTrue(
            text.contains("private var view: EngineView"),
            "ProcessRuntime 必须持有单一视图快照",
        )
        // `table` 是唯一允许的镜像字段：崩溃采集器在崩溃线程上靠反射
        // `getDeclaredField("table")` 读运行期函数表（`ErrorReportVmStackTest` 钉死字段名/类型），
        // 计算属性没有 backing field 会让报告静默降级成「读不到调用栈」。它不参与状态发布，
        // 只跟着 `view` 在同一段换装代码里改指——下面单独钉它必须与 `view = newView` 同段赋值。
        assertTrue(
            text.contains("private var table: FunctionTable"),
            "崩溃采集依赖的 table 镜像字段必须在原地（去掉它 = 设备上静默丢掉调用栈）",
        )
        val scattered = listOf(
            "private var stubTable: StubTable",
            "var program: Program = program",
            "var functionDispatch: IntArray? = functionDispatch",
            "var eventRegistry: EventRegistry? = eventRegistry",
            "var symbolCatalog: SymbolCatalog? = symbolCatalog",
        )
        for (field in scattered) {
            assertFalse(text.contains(field), "视图字段不得散落：$field")
        }
        val install = text
            .substringAfter("fun installHotViews(")
            .substringBefore("sealed interface HotViewChange")
        assertTrue(install.contains("view = newView"), "换装必须一次发布快照")
        assertTrue(
            install.contains("table = newView.functionTable"),
            "table 镜像必须在同一段换装里跟着 view 改指（漏一行 = program 换了、table 还是旧的）",
        )
    }

    private fun sourceFile(): File = listOf(
        File("src/main/kotlin/com/kotera/port/core/proc/ProcessRuntime.kt"),
        File("../core-vm/src/main/kotlin/com/kotera/port/core/proc/ProcessRuntime.kt"),
        File("../../core-vm/src/main/kotlin/com/kotera/port/core/proc/ProcessRuntime.kt"),
    ).firstOrNull { it.isFile }
        ?: error("找不到 ProcessRuntime.kt（工作目录 ${File(".").absolutePath}）")
}
