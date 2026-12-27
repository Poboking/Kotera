package com.kotera.port.erbcc.compile

import com.kotera.port.core.policy.ErbDisablePlan
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * ERB **整体禁载**的编译期行为闸（2026-12-04 解耦重构后的语义：显式声明制）。
 *
 * 判据不是 grep 源码，而是同一份合成小语料**真编译两遍**对拍：
 * - 缺省档（`patchPolicy = emptyList()`，即 CLI 不带 `--erb-disable`）= 禁载机制
 *   完全不启用，全部脚本正常编译——这是生产缺省；
 * - 规则档（`patchPolicy = listOf("DLC/AI对话补丁/")`，即清单里取消注释那一行）
 *   命中目录的 `.ERB` 一个函数体都不进产物。
 *
 * 三条例外必须同时成立，否则「整体禁载」会把游戏编坏：
 * 1. `.ERH` 变量头照常装载 —— 未被禁载的 `OTHER/正常.ERB` 引用 `PATCH_SWITCH`，
 *    若 ERH 被一起排除，规则档会出现解析失败（这条判据有判定力，不是摆设）；
 * 2. 被禁脚本的 `@` 标签仍在函数表里（编成零语句空体），目录外的静态
 *    `CALL AI_MESSAGE` 才不会撞「未定义函数」；
 * 3. 源文件清单仍登记被排除的脚本（freshness 对账口径不变），可见性由 manifest 留痕承担。
 *
 * 另钉「换一张清单就换一批补丁」：传自定义规则时 AI 目录反而正常编译 ——
 * 证明这是引擎侧通用机制，不是给任何补丁写死的特判。
 */
class ErbPatchExclusionTest {

    private val patchScriptA = "DLC/AI对话补丁/对话调用.erb"
    private val patchScriptB = "DLC/AI对话补丁/参数返回.ERB"
    private val patchHeader = "DLC/AI对话补丁/AI返回参数.ERH"
    private val outsideScript = "OTHER/正常.ERB"

    /** 与 specs/erb-disable.list 缺省示例一致的那一行规则。 */
    private val patchRule = "DLC/AI对话补丁/"

    /** 合成语料：两个被禁脚本 + 一个变量头 + 一个目录外脚本（引用变量头与空体标签）。
     *
     * 形状刻意复刻 4.981 真实面：`@AI_MESSAGE` 是**带三个命名形参**的函数，目录外
     * `CALL AI_MESSAGE(…)` 传三个实参且第三个是字符串；补丁与目录外各挂一个
     * `@EVENTCOMEND` 成员（同名事件组多定义）。这三条正是「整体禁载」最容易编坏
     * 游戏的地方：形参 arity 变窄会触发运行期 `参数过多`、事件组按函数名一刀切会
     * 误伤目录外成员。 */
    private fun writeCorpus(root: Path) {
        fun put(rel: String, text: String) {
            val p = root.resolve(rel)
            Files.createDirectories(p.parent)
            Files.write(p, text.trimIndent().toByteArray(Charsets.UTF_8))
        }
        put(
            patchHeader,
            """
            #DIM PATCH_SWITCH
            """,
        )
        put(
            patchScriptA,
            """
            @CHAT_ACTION
                PRINTL AI_PATCH_BODY_MARKER_A
                RETURN

            @EVENTCOMEND
                PRINTL AI_PATCH_EVENT_MARKER
                RETURN
            """,
        )
        put(
            patchScriptB,
            """
            @AI_MESSAGE(KOJO_NAME, COM_ID, COM_TYPE)
            #DIMS DYNAMIC KOJO_NAME
            #DIM DYNAMIC COM_ID
            #DIMS DYNAMIC COM_TYPE
                PRINTL AI_PATCH_BODY_MARKER_B
                RETURN
            """,
        )
        put(
            outsideScript,
            """
            @NORMAL
            #LOCALSSIZE 1
                LOCALS = "X"
                PATCH_SWITCH = 1
                CALL AI_MESSAGE(1, 2, LOCALS)
                PRINTL NORMAL_BODY_MARKER
                RETURN

            @EVENTCOMEND
                PRINTL OUTSIDE_EVENT_MARKER
                RETURN
            """,
        )
    }

    @Test
    fun `规则表整体禁载 两档真编译对拍`(@TempDir root: Path) {
        writeCorpus(root)
        val excluded = CorpusCompile.compile(root, patchPolicy = listOf(patchRule))
        val plain = CorpusCompile.compile(root)

        val ep = assertNotNull(excluded.program, "禁载档必须编得出 Program")
        val pp = assertNotNull(plain.program, "缺省档（零禁载）必须编得出 Program")
        assertTrue(excluded.ok, "禁载档不得有编译失败：${excluded.failures}")
        assertTrue(plain.ok, "缺省档不得有编译失败：${plain.failures}")

        assertEquals(
            setOf(patchScriptA, patchScriptB),
            excluded.disabledErbFiles.toSet(),
            "命中规则的脚本必须逐条留痕",
        )
        assertEquals(2, excluded.stats.disabledErbFiles)
        assertEquals(emptyList(), plain.disabledErbFiles, "缺省档零禁载（显式声明制）")
        assertEquals(0, plain.stats.disabledErbFiles)
        assertTrue(
            excluded.notes.any { it.contains("ERB 补丁整体禁载") },
            "禁载必须在 notes 可见（不静默少产物）",
        )

        // 行为判据：补丁脚本的函数体一条语句都没进产物（指令、字符串池都变少），
        // 但函数表条目数不变（标签保留为空体，目录外的 CALL 仍解析得过）。
        assertTrue(
            ep.instructionCount < pp.instructionCount,
            "禁载档指令数必须少于缺省档（${ep.instructionCount} < ${pp.instructionCount}）",
        )
        assertTrue(
            ep.statementCount < pp.statementCount,
            "补丁函数体的语句不得进产物（${ep.statementCount} < ${pp.statementCount}；" +
                "指令 ${ep.instructionCount}/${pp.instructionCount}，" +
                "串 ${ep.stringCount}/${pp.stringCount}，常量 ${ep.constantCount}/${pp.constantCount}，" +
                "表达式 ${ep.exprCount}/${pp.exprCount}）",
        )
        assertEquals(
            pp.functions.size,
            ep.functions.size,
            "标签必须保留（空体函数），否则目录外静态 CALL 会撞未定义函数",
        )
        assertTrue(ep.functions.any { it.name.equals("AI_MESSAGE", ignoreCase = true) })
        assertTrue(ep.functions.any { it.name.equals("NORMAL", ignoreCase = true) })

        // 形参面零变化：CALL 带 3 个实参（第三个是字符串）打进空体标签时，运行期
        // `checkTooManyArgs` 用 `argc > arity` 抛 CodeEE —— arity 若因禁载变窄就是新 bug。
        // 两档取的是同一个 LabelDef，arity / 函数表条目数必须逐字相同。
        fun arityOf(p: com.kotera.port.core.code.Program, name: String): Int =
            p.functions.first { it.name.equals(name, ignoreCase = true) }.arity
        assertEquals(3, pp.functions.first { it.name.equals("AI_MESSAGE", ignoreCase = true) }.arity,
            "合成语料必须真的复刻了 3 形参（否则这条判据没有判定力）")
        assertEquals(arityOf(pp, "AI_MESSAGE"), arityOf(ep, "AI_MESSAGE"),
            "禁载不得改变头部形参数，否则目录外 CALL 会撞『参数过多』")
        assertEquals(
            plain.failures.map { it.file to it.message },
            excluded.failures.map { it.file to it.message },
            "禁载不得新增编译失败（含 CALL 静态链接未定义函数）",
        )

        // 事件组同名多定义：补丁内成员被禁载，目录外成员必须原样保留。
        fun eventMembers(p: com.kotera.port.core.code.Program) =
            p.functions.count { it.upperKey.startsWith("EVENTCOMEND#") }
        assertEquals(eventMembers(pp), eventMembers(ep), "事件组成员数不得因禁载变化")

        // 函数体长度差分：合成小语料没有字符串常量（PRINTL 的裸文本不进 ConstantPool，
        // 串池恒 0，故不用串池做判据），改用相邻入口 pc 的间距量每个函数体长度。
        // 被禁标签变空体，目录外脚本与目录外事件成员必须逐字不变。
        fun bodyLen(p: com.kotera.port.core.code.Program, name: String): Int {
            val fs = p.functions
            val i = fs.indexOfFirst { it.name.equals(name, ignoreCase = true) }
            assertTrue(i >= 0, "函数表里必须有 $name")
            val start = fs[i].entryPc
            val end = (i + 1 until fs.size)
                .firstOrNull { fs[it].entryPc > start }
                ?.let { fs[it].entryPc } ?: p.instructionCount
            return end - start
        }
        assertTrue(
            bodyLen(ep, "AI_MESSAGE") < bodyLen(pp, "AI_MESSAGE"),
            "被禁标签必须变成空体（指令数 ${bodyLen(ep, "AI_MESSAGE")} < ${bodyLen(pp, "AI_MESSAGE")}）",
        )
        assertEquals(
            bodyLen(pp, "NORMAL"), bodyLen(ep, "NORMAL"),
            "目录外脚本的函数体不得因禁载增减一条指令",
        )
        val evNames = pp.functions.filter { it.name.startsWith("EVENTCOMEND#") }.map { it.name }
        assertEquals(
            evNames,
            ep.functions.filter { it.name.startsWith("EVENTCOMEND#") }.map { it.name },
            "事件组成员名单不得因禁载变化（不得按函数名一刀切）",
        )
        assertTrue(evNames.size >= 2, "合成语料必须真的有补丁内 + 目录外两个事件成员")
        assertEquals(
            1, evNames.count { bodyLen(ep, it) < bodyLen(pp, it) },
            "恰好一个事件成员（补丁内那个）变空体",
        )
        assertEquals(
            evNames.size - 1, evNames.count { bodyLen(ep, it) == bodyLen(pp, it) },
            "其余事件成员的函数体逐字不变",
        )
        // 例外 3：源清单照常登记（含 ERH 与被排除的脚本），两档逐条一致。
        assertEquals(
            plain.sourceFiles.map { it.relPath }.toSet(),
            excluded.sourceFiles.map { it.relPath }.toSet(),
        )
        assertTrue(excluded.sourceFiles.any { it.relPath == patchHeader })
        assertTrue(excluded.sourceFiles.any { it.relPath == patchScriptA })
        // 例外 1：ERH 变量仍被目录外脚本消费（若 ERH 被误排除，上面两档的 ok 就会是 false）。
        assertTrue(plain.ok && excluded.ok)
    }

    @Test
    fun `兼容档不得把禁载标签降级成 THROW 桩`(@TempDir root: Path) {
        writeCorpus(root)
        // Main.cmdCompile 在 compat 档传 degradedStub=true；无切片函数按既有口径会被编成
        // 「函数在装载时出错，无法使用」的 THROW 桩。禁载标签必须绕开这条链保持零语句空体，
        // 否则玩家一碰残留按钮就会吃新报错（比原缺插件形态更糟）。
        val strict = CorpusCompile.compile(root, patchPolicy = listOf(patchRule))
        val compat = CorpusCompile.compile(root, degradedStub = true, patchPolicy = listOf(patchRule))
        assertEquals(strict.disabledErbFiles, compat.disabledErbFiles)
        assertTrue(strict.ok && compat.ok)
        val a = assertNotNull(strict.program)
        val b = assertNotNull(compat.program)
        assertEquals(a.instructionCount, b.instructionCount, "禁载标签不得因编译档位多出 THROW 指令")
        assertEquals(a.statementCount, b.statementCount, "禁载标签不得因编译档位多出 THROW 语句")
        assertEquals(a.stringCount, b.stringCount, "禁载标签不得因编译档位多出报错文案串")
    }

    @Test
    fun `自定义规则换一批补丁 原规则不再生效`(@TempDir root: Path) {
        writeCorpus(root)
        val custom = listOf("OTHER/")
        val result = CorpusCompile.compile(root, patchPolicy = custom)
        val plain = CorpusCompile.compile(root)

        assertEquals(listOf(outsideScript), result.disabledErbFiles, "自定义规则只命中自己那条")
        assertTrue(result.ok, "自定义规则档不得有编译失败：${result.failures}")
        assertEquals(emptyList<String>(), result.disabledErbFiles.filter { it.startsWith("DLC/AI对话补丁/") })
        assertTrue(
            result.stats.slices < plain.stats.slices,
            "自定义规则只排除 OTHER（切片数 ${result.stats.slices} < 零禁载档 ${plain.stats.slices}；" +
                "AI 目录不受它影响、照常解析）",
        )
    }

    @Test
    fun `manifest 留痕 非空才写且空表字节不变`(@TempDir root: Path) {
        writeCorpus(root)
        val excluded = CorpusCompile.compile(root, patchPolicy = listOf(patchRule))
        val plain = CorpusCompile.compile(root)
        fun text(disabled: List<String>) = ErbcArtifacts.manifestText(
            corpusRoot = root,
            artifacts = emptyList(),
            sources = excluded.sourceFiles,
            compilerDigest = "0".repeat(64),
            compilerSources = 0,
            stats = excluded.stats,
            degraded = emptyList(),
            disabledErb = disabled,
        )
        val withTrace = text(excluded.disabledErbFiles)
        val clean = text(emptyList())
        assertTrue(withTrace.contains("disabled-erb 2\n"))
        assertTrue(withTrace.contains("disabled-erb-file $patchScriptA\n"))
        assertTrue(withTrace.contains("disabled-erb-file $patchScriptB\n"))
        assertFalse(clean.contains("disabled-erb"), "零禁载时清单字节必须与无禁载产物一致")
        assertEquals(
            clean.length + ("disabled-erb 2\n".length) +
                excluded.disabledErbFiles.sorted().sumOf { "disabled-erb-file $it\n".length },
            withTrace.length,
            "留痕段长度守恒（排序固定、无额外状态）",
        )
        assertEquals(emptyList(), plain.disabledErbFiles, "缺省档（不带 --erb-disable）零禁载")
    }

    @Test
    fun `native-plugins 段只随插件启用走 与禁载无关`(@TempDir root: Path) {
        writeCorpus(root)
        // manifest 的 native-plugins / const-overrides 段由插件装配给出（erbcc --native-plugins），
        // disabled-erb 段由 --erb-disable 清单给出：两个来源互不影响，这是解耦的产物面判据。
        val base = CorpusCompile.compile(root)
        val manifest = ErbcArtifacts.manifestText(
            corpusRoot = root, artifacts = emptyList(), sources = base.sourceFiles,
            compilerDigest = "0".repeat(64), compilerSources = 0, stats = base.stats,
            disabledErb = emptyList(),
            nativePlugins = listOf("ai-chat"),
            constOverrides = mapOf("模型API" to "native:ai-chat"),
        )
        assertTrue(manifest.contains("native-plugins 1\n"))
        assertTrue(manifest.contains("native-plugin ai-chat\n"))
        assertFalse(manifest.contains("disabled-erb"), "零禁载时不得出现 disabled-erb 段")
        assertTrue(manifest.contains("const-override 模型API native:ai-chat\n"))
    }

    @Test
    fun `两档合并成一张规则表 内核一次判定命中效果一致`(@TempDir root: Path) {
        writeCorpus(root)
        // 待适配档命中 patchScriptA 所在目录、永久档命中 patchScriptB 精确文件；
        // 两档合成 allRules 交给 CorpusCompile —— 与「直接把两条规则写一张清单」逐字节同产物。
        val plan = ErbDisablePlan(
            pendingExtra = listOf(patchRule),
            permanent = listOf("DLC/AI对话补丁/参数返回.ERB"),
        )
        val merged = CorpusCompile.compile(root, patchPolicy = plan.allRules)
        val flat = CorpusCompile.compile(root, patchPolicy = listOf(patchRule, "DLC/AI对话补丁/参数返回.ERB"))
        val plain = CorpusCompile.compile(root)

        assertEquals(
            listOf(patchScriptA, patchScriptB).sorted(),
            merged.disabledErbFiles.sorted(),
            "两档各自命中一个脚本，合并后两个都被禁",
        )
        assertEquals(flat.disabledErbFiles.sorted(), merged.disabledErbFiles.sorted(), "分档与平铺清单产物同源")
        assertEquals(flat.stats.slices, merged.stats.slices, "命中效果一致：切片数相同")
        assertTrue(merged.ok, "两档合并不得引入编译失败：${merged.failures}")
        assertTrue(merged.stats.slices < plain.stats.slices, "禁载两档确实减少了产物切片")

        // manifest 留痕仍是同一段（档位是构建期语义，产物只记被禁文件），两档命中都出现在段里。
        val manifest = ErbcArtifacts.manifestText(
            corpusRoot = root, artifacts = emptyList(), sources = merged.sourceFiles,
            compilerDigest = "0".repeat(64), compilerSources = 0, stats = merged.stats,
            disabledErb = merged.disabledErbFiles,
        )
        assertTrue(manifest.contains("disabled-erb 2\n"))
        assertTrue(manifest.contains("disabled-erb-file $patchScriptB\n"), "永久档命中的文件同样留痕")
    }

    @Test
    fun `仅永久档生效 待适配档为空时其行为与单档清单等同`(@TempDir root: Path) {
        writeCorpus(root)
        val permanentOnly = ErbDisablePlan(permanent = listOf(patchRule))
        val result = CorpusCompile.compile(root, patchPolicy = permanentOnly.allRules)
        val single = CorpusCompile.compile(root, patchPolicy = listOf(patchRule))

        assertEquals(single.disabledErbFiles, result.disabledErbFiles, "只有永久档时等价于原单档清单")
        assertEquals(single.stats.slices, result.stats.slices)
        assertTrue(result.ok)
    }
}
