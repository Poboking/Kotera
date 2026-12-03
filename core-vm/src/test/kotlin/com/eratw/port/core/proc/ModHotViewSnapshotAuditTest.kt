package com.eratw.port.core.proc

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
        val scattered = listOf(
            "private var table: FunctionTable",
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
    }

    private fun sourceFile(): File = listOf(
        File("src/main/kotlin/com/eratw/port/core/proc/ProcessRuntime.kt"),
        File("../core-vm/src/main/kotlin/com/eratw/port/core/proc/ProcessRuntime.kt"),
        File("../../core-vm/src/main/kotlin/com/eratw/port/core/proc/ProcessRuntime.kt"),
    ).firstOrNull { it.isFile }
        ?: error("找不到 ProcessRuntime.kt（工作目录 ${File(".").absolutePath}）")
}
