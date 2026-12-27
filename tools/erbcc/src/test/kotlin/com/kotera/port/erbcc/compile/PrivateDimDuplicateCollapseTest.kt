package com.kotera.port.erbcc.compile

import com.kotera.port.core.loader.BootMetaFormatException
import com.kotera.port.core.loader.BootMetadata
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * 「同名函数重复定义 ⇒ 侧车 private-dim 出现重复行」的写出侧回归夹具。
 *
 * ## 缺陷原型（eraMegaten 实测，2026-12-10）
 *
 * @EVENTLOAD 被定义 3 次，其中两条各带 #DIM LCOUNT（SYSTEM.ERB:1491 静态、
 * 不在スキル削除.ERB:4 DYNAMIC），旧写出侧只跳过「被遮蔽的非事件定义」，
 * 事件多定义的三份 #DIM 照单全发 ⇒ program.meta 出现两行
 * private-dim "EVENTLOAD" "LCOUNT"（常量位 1 1 0 1 / 0 1 0 1，正是 static 的有无），
 * 装载读侧抛 BootMetaFormatException: private-dim 声明重复，
 * 包能编出来但装不上。
 *
 * ## 语义锚（本夹具断言的三种形态）
 *
 * 1. **同函数重复 #DIM**：同名事件的多条定义都**可能**被执行（4 桶派发，
 *    spec: CalledFunction.cs:228-243），原版为此把同组 LocalLength/LocalsLength
 *    统一取组内最大值（LabelDictionary.cs:87-119）⇒ 写出侧折成一条、**维数逐维取最大**。
 * 2. **重复 #DIM CONST**：同名同维时取**装载序首条**（= 原版 list[0] 口径），
 *    初值差异必须进 load-warnings（静默折损比缺一维更坏）。
 * 3. **一个定义有 #DIM 另一个没有**：变量照发一条（有声明者的），无声明的那条不产生
 *    任何额外行；若照「每条定义各发一份」就会重（= 本缺陷的另一半）。
 *
 * 另有非事件重名的回归位：被遮蔽定义（@CALLEE 第一条）的 #DIM 不注册、且同样不能
 * 产生第二行 —— 这是既有口径（VariableStore.declareUserVar 同名即抛），一条断言锁死。
 *
 * ## 不给读侧开后门
 *
 * 读侧重复校验不许放宽：手工把侧车文本里的一条 private-dim 复制一份并同步段头计数，
 * BootMetadata.parse 必须照样抛。
 */
class PrivateDimDuplicateCollapseTest {

    /** 三条事件定义 + 一对非事件重名（覆盖上文的 3 种重复声明形态）。 */
    private fun writeCorpus(root: Path) {
        Files.createDirectories(root)
        // ① 首条事件定义：LCOUNT 走默认（静态）、WIDE 窄、CFDIM 初值 1
        Files.write(
            root.resolve("01_first.ERB"),
            """
            @EVENTLOAD
            #DIM LCOUNT
            #DIM WIDE, 2
            #DIM CONST CFDIM = 1
            PRINTL FIRST
            """.trimIndent().toByteArray(Charsets.UTF_8) + "\n".toByteArray(),
        )
        // ② 第二条：同组 LCOUNT 声明成 DYNAMIC（标志位分叉）、WIDE 更宽、CFDIM 初值不同，
        //    外加一个只有本条才声明的变量（形态 3 的反向：另一条没有它）
        Files.write(
            root.resolve("02_second.ERB"),
            """
            @EVENTLOAD
            #DIM DYNAMIC LCOUNT
            #DIM WIDE, 7
            #DIM CONST CFDIM = 2
            #DIM ONLYSECOND, 3
            PRINTL SECOND
            """.trimIndent().toByteArray(Charsets.UTF_8) + "\n".toByteArray(),
        )
        // ③ 第三条：一条 #DIM 都没有（形态 3：有 / 没有 混在一起）
        Files.write(
            root.resolve("03_third.ERB"),
            """
            @EVENTLOAD
            PRINTL THIRD
            """.trimIndent().toByteArray(Charsets.UTF_8) + "\n".toByteArray(),
        )
        // ④ 非事件重名：两条定义各带同名 #DIM，被遮蔽那条不许注册（既有口径的回归位）
        Files.write(
            root.resolve("04_nonevt.ERB"),
            """
            @CALLEE
            #DIM HIDDEN, 5
            RETURN
            @CALLEE
            #DIM HIDDEN, 9
            RETURN
            """.trimIndent().toByteArray(Charsets.UTF_8) + "\n".toByteArray(),
        )
    }

    private fun BootMetadata.privateDimSpecs(key: String, name: String) =
        privateDims.filter { it.functionKey.equals(key, ignoreCase = true) && it.spec.name == name }
            .map { it.spec }

    // ------------------------------------------------------------------

    @Test
    fun `三种重复声明形态都折成一条且不产生重复行`(@TempDir dir: Path) {
        val root = dir.resolve("corpus")
        writeCorpus(root)
        val result = CorpusCompile.compile(root)
        assertTrue(result.ok, "合成语料必须编译通过；失败: ${result.failures.take(5)}")

        val meta = result.bootMetadata

        // 形态 1：同函数重复 #DIM —— 只剩一条，维数取组内最宽（2 vs 7 ⇒ 7），
        //         static 取首条（首条是裸 #DIM ⇒ 静态；第二条 DYNAMIC 被折掉但留痕）
        val lcount = meta.privateDimSpecs("EVENTLOAD", "LCOUNT")
        assertEquals(1, lcount.size, "LCOUNT 必须只剩一条")
        assertEquals(listOf(1), lcount[0].dims.toList(), "裸 #DIM 是 1 格")
        assertTrue(lcount[0].isStatic, "static 取装载序首条（第一条是裸 #DIM ⇒ 静态）")

        // 形态 2：重复 #DIM CONST —— 一条，初值取首条（1），维度不被砍 + const 位保留
        val wide = meta.privateDimSpecs("EVENTLOAD", "WIDE")
        assertEquals(1, wide.size, "WIDE 必须只剩一条")
        assertEquals(
            listOf(7),
            wide[0].dims.toList(),
            "维数逐维取最大（2 vs 7 ⇒ 7，取小的会把宽定义的量程砍掉）",
        )
        val cfdim = meta.privateDimSpecs("EVENTLOAD", "CFDIM")
        assertEquals(1, cfdim.size, "CFDIM 必须只剩一条")
        assertTrue(cfdim[0].isConst, "#DIM CONST 的 const 位保留")
        assertEquals(listOf(1L), cfdim[0].defaultsInt?.toList(), "初值取装载序首条（1，不是 2）")

        // 形态 3：只有一条定义声明过的变量照样发（另一条没有它也不会把它吃掉）
        val only = meta.privateDimSpecs("EVENTLOAD", "ONLYSECOND")
        assertEquals(1, only.size, "单侧声明也必须发出去")
        assertEquals(listOf(3), only[0].dims.toList())

        // 非事件重名：被遮蔽定义的 #DIM 不注册 —— 且不允许出现第二行
        assertEquals(
            1,
            meta.privateDimSpecs("CALLEE", "HIDDEN").size,
            "被遮蔽定义不注册，#DIM 只发胜者那一条",
        )

        // 侧车文本侧：键面 (函数键, 变量名) 全局唯一（读侧的闸口径）
        val text = BootMetaWriter.text(meta)
        val privLines = text.lines().filter { it.startsWith("private-dim ") }
        val keys = privLines.map { line ->
            val q = Regex("^private-dim \"([^\"]*)\" \"([^\"]*)\"").find(line)
            assertNotNull(q, "解析不出的 private-dim 行: " + line)
            q.groupValues[1].uppercase() + "/" + q.groupValues[2].uppercase()
        }
        assertEquals(
            keys.size,
            keys.toSet().size,
            "侧车不得含重复 (函数键, 变量名): " + keys.groupBy { it }.filterValues { it.size > 1 },
        )

        // 读侧必须能装（本缺陷的原始症状就是这里抛）
        val back = BootMetadata.parse(text)
        assertEquals(meta.privateDims.size, back.privateDims.size, "侧车读回条数一致")
        assertEquals(
            meta.privateDims.map { it.functionKey to it.spec.name },
            back.privateDims.map { it.functionKey to it.spec.name },
            "侧车读回键面与顺序一致",
        )
    }

    @Test
    fun `被并掉的声明按既有load_warnings口径留痕`(@TempDir dir: Path) {
        val root = dir.resolve("corpus")
        writeCorpus(root)
        val result = CorpusCompile.compile(root)
        assertTrue(result.ok, "合成语料必须编译通过；失败: ${result.failures.take(5)}")

        val merged = result.warnings.filter { it.message.contains("的重复声明已折成一条") }
        // 三条被并的声明：LCOUNT（02 的 DYNAMIC）、WIDE（02 的 7）、CFDIM（02 的初值 2）；
        // 03 没有 #DIM ⇒ 不产生留痕；非事件被遮蔽定义走另一条既有告警（函数已经被定义过）。
        assertEquals(3, merged.size, "每条被并声明一条留痕；实得: " + merged.map { it.message })
        for (w in merged) {
            assertEquals("02_second.ERB", w.file, "留痕定位在**被并掉**的那条定义")
            assertEquals(1, w.line, "只能定位到 @行（切片不保 #DIM 各行行号）")
            assertTrue(
                w.message.contains("函数\"@EVENTLOAD\"已经被定义过(01_first.ERB的1行)"),
                "文案沿用既有「函数已被定义过」句式: " + w.message,
            )
            assertTrue(
                w.message.contains("spec: LabelDictionary.cs:87-119"),
                "合并口径必须带原版锚: " + w.message,
            )
        }
        val lcountW = merged.single { it.message.contains("\"LCOUNT\"") }
        assertTrue(
            lcountW.message.contains("isStatic 是≠否"),
            "static 分叉必须逐项列出（本缺陷的原始两行就是靠这一位区分的）: " + lcountW.message,
        )
        val wideW = merged.single { it.message.contains("\"WIDE\"") }
        assertTrue(wideW.message.contains("dims 2≠7"), "维数差异必须留痕: " + wideW.message)
        val cfdimW = merged.single { it.message.contains("\"CFDIM\"") }
        assertTrue(cfdimW.message.contains("初值"), "初值被首定义覆盖必须留痕: " + cfdimW.message)

        // 留痕进侧车（load-warnings 段）且读回一致
        val text = BootMetaWriter.text(result.bootMetadata)
        val back = BootMetadata.parse(text)
        val backMerged = back.loadWarningsOrEmpty().filter { it.message.contains("的重复声明已折成一条") }
        assertEquals(3, backMerged.size, "侧车 load-warnings 段必须带上这三条")
        assertEquals(
            merged.map { it.file + ":" + it.line + " " + it.message },
            backMerged.map { it.file + ":" + it.line + " " + it.message },
            "读回逐条一致（保序）",
        )
    }

    @Test
    fun `读侧重复校验一格不放宽`(@TempDir dir: Path) {
        val root = dir.resolve("corpus")
        writeCorpus(root)
        val result = CorpusCompile.compile(root)
        assertTrue(result.ok, "合成语料必须编译通过；失败: ${result.failures.take(5)}")

        val text = BootMetaWriter.text(result.bootMetadata)
        val lines = text.lines().toMutableList()
        val iHeader = lines.indexOfFirst { it.startsWith("private-dims ") }
        val iFirst = iHeader + 1
        assertTrue(iHeader >= 0 && lines[iFirst].startsWith("private-dim "), "夹具必须自带 private-dim 段")
        val count = lines[iHeader].removePrefix("private-dims ").trim().toInt()
        lines[iHeader] = "private-dims " + (count + 1)
        lines.add(iFirst + 1, lines[iFirst])   // 人为制造一行重复
        val broken = lines.joinToString("\n")
        assertFailsWith<BootMetaFormatException>("读侧必须照样拒绝重复 private-dim（闸不许放宽）") {
            BootMetadata.parse(broken)
        }
    }
}
