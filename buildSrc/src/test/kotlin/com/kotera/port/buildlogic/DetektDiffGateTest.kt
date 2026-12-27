package com.kotera.port.buildlogic

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * detekt 增量闸的纯判定面单测：diff 行解析、报告解析、增量选取、声明跨度。
 *
 * 这些断言就是闸门口径本身 —— 改判据必须先改这里，别再让口径只活在散文里。
 */
class DetektDiffGateTest {

    private fun issue(rule: String, path: String, line: Int, message: String = "m") =
        DetektIssue(rule = rule, path = path, line = line, message = message)

    // ---------- git diff -U0 解析 ----------

    @Test
    fun `改动行按 hunk 新文件侧解析且纯删除 hunk 不算改动`() {
        val diff = """
            diff --git a/kotera-android/core-vm/src/A.kt b/kotera-android/core-vm/src/A.kt
            index 111..222 100644
            --- a/kotera-android/core-vm/src/A.kt
            +++ b/kotera-android/core-vm/src/A.kt
            @@ -10,0 +11,3 @@
            +one
            +two
            +three
            @@ -40,2 +43,0 @@
            -gone
            @@ -60 +62,2 @@
            +x
            +y
            diff --git a/kotera-android/core-vm/src/Gone.kt b/kotera-android/core-vm/src/Gone.kt
            deleted file mode 100644
            --- a/kotera-android/core-vm/src/Gone.kt
            +++ /dev/null
            @@ -1,5 +0,0 @@
        """.trimIndent()

        val changed = parseDiffUnifiedZero(diff)

        assertEquals(setOf("kotera-android/core-vm/src/A.kt"), changed.files.keys)
        assertEquals(listOf(11..13, 62..63), changed.rangesOf("kotera-android/core-vm/src/A.kt"))
        assertTrue(changed.touched("kotera-android/core-vm/src/A.kt", 11))
        assertTrue(changed.touched("kotera-android/core-vm/src/A.kt", 63))
        assertFalse(changed.touched("kotera-android/core-vm/src/A.kt", 14))
        assertFalse(changed.touched("kotera-android/core-vm/src/A.kt", 40))
        assertEquals(5, changed.lineCount)
        assertEquals(1, changed.fileCount)
    }

    @Test
    fun `名字带空格或中文的文件路径不被截断`() {
        val diff = """
            diff --git a/kotera-android/core-vm/src/中文 目录/B.kt b/kotera-android/core-vm/src/中文 目录/B.kt
            --- a/kotera-android/core-vm/src/中文 目录/B.kt
            +++ b/kotera-android/core-vm/src/中文 目录/B.kt
            @@ -1,0 +2,1 @@
            +added
        """.trimIndent()

        val changed = parseDiffUnifiedZero(diff)

        assertTrue(changed.touched("kotera-android/core-vm/src/中文 目录/B.kt", 2))
    }

    @Test
    fun `未跟踪新文件整文件算改动`() {
        assertEquals(listOf(1..7), wholeFileLines(7))
        assertEquals(emptyList<IntRange>(), wholeFileLines(0))
    }

    // ---------- detekt XML 解析 ----------

    @Test
    fun `报告里的绝对路径换成仓库相对路径且保留行号与规则名`() {
        val repoRoot = File("build/unit-test-repo").absoluteFile
        val absolute = (repoRoot.absolutePath + "\\kotera-android\\core-vm\\src\\Main.kt").replace('\\', '/')
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <checkstyle version="4.3">
              <file name="$absolute">
                <error line="12" column="5" severity="warning" message="MagicNumber 42" source="detekt.style.MagicNumber" />
                <error line="30" column="1" severity="warning" message="Too many functions" source="detekt.complexity.TooManyFunctions" />
              </file>
              <file name="${repoRoot.absolutePath.replace('\\', '/')}/kotera-android/render/src/Empty.kt" />
            </checkstyle>
        """.trimIndent()

        val issues = parseDetektXml(xml, repoRoot)

        assertEquals(2, issues.size)
        assertEquals("kotera-android/core-vm/src/Main.kt", issues[0].path)
        assertEquals("MagicNumber", issues[0].rule)
        assertEquals(12, issues[0].line)
        assertEquals("TooManyFunctions", issues[1].rule)
    }

    // ---------- 增量选取 ----------

    @Test
    fun `只有落在改动行上的违例判红且同处同规则去重`() {
        val changed = ChangedLines(
            mapOf(
                "a/A.kt" to listOf(10..12),
                "a/B.kt" to listOf(5..5),
            )
        )
        val issues = listOf(
            issue("MagicNumber", "a/A.kt", 11),
            issue("MagicNumber", "a/A.kt", 11),
            issue("MagicNumber", "a/A.kt", 99), // 存量：不在 diff
            issue("MagicNumber", "a/B.kt", 6), // 存量：不在 diff
            issue("MagicNumber", "a/C.kt", 1), // 未改动文件
            issue("TooManyFunctions", "a/A.kt", 10),
        )

        val offenders = selectOffenders(issues, changed)

        assertEquals(listOf("a/A.kt:10", "a/A.kt:11"), offenders.map { "${it.path}:${it.line}" })
    }

    // ---------- 声明跨度（严格档） ----------

    @Test
    fun `声明跨度从声明行数到配对收尾且忽略字符串与注释里的花括号`() {
        val source = listOf(
            "package x", // 1
            "", // 2
            "class A {", // 3
            "    fun f() {", // 4
            "        val s = \"}\"", // 5
            "        // } 这里的花括号不算", // 6
            "        if (s.isEmpty()) {", // 7
            "            println(s)", // 8
            "        }", // 9
            "    }", // 10
            "}", // 11
        )

        assertEquals(4..10, declarationSpanOf(source, 8))
        assertEquals(3..11, declarationSpanOf(source, 3))
        assertNull(declarationSpanOf(source, 2))
    }

    @Test
    fun `严格档把函数体的改动换算成声明行可用，声明级违例因此被拦`() {
        val source = listOf(
            "class A {",
            "    fun longOne() {", // 声明级规则报告在这里
            "        a()",
            "        b()",
            "    }",
            "}",
        )
        val changed = ChangedLines(mapOf("a/A.kt" to listOf(4..4)))
        val issues = listOf(issue("LongMethod", "a/A.kt", 2))

        // 保守档（默认）：声明行没动 ⇒ 不拦
        assertEquals(emptyList<DetektIssue>(), selectOffenders(issues, changed))

        // 严格档：改动行落在该声明内 ⇒ 声明行并入判定 ⇒ 拦
        val expanded = withDeclarationSpans(changed) { if (it == "a/A.kt") source else emptyList() }
        assertEquals(listOf(2), selectOffenders(issues, expanded).map { it.line })
    }

    @Test
    fun `数不平的花括号不让声明跨度膨胀`() {
        val source = listOf("fun f() {", "    val x = 1")
        assertNull(declarationSpanOf(source, 2))
    }

    @Test
    fun `braceDelta 扣掉字符串字符字面量与行注释`() {
        assertEquals(1 to 0, braceDelta("fun f() { // }"))
        assertEquals(0 to 0, braceDelta("val s = \"{\""))
        assertEquals(0 to 0, braceDelta("val c = '}'"))
        assertEquals(0 to 1, braceDelta("}"))
    }
}
