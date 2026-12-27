package com.kotera.port.vmdbg

import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase
import com.kotera.port.core.patch.JobDeclaration
import com.kotera.port.core.patch.JobTemplateDeclaration
import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.core.patch.ModuleDescriptor
import com.kotera.port.core.patch.PhaseDeclaration
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `modlist` 按包声明清单命令的机制锁（framework 审查清单 C1 残项清偿）。
 *
 * 六件事：① 真 manifest 按生产 `ManifestCodec` 往返后逐域行齐全（hook/任务/变量/设置/
 * 覆盖/依赖）；② 多包按 packageId 确定性排序；③ 坏 manifest 只上 `mod.decl.error` 一行
 * 且不中断其余包（退出码仍 0）；④ 空目录合法（packages=0）；⑤ 缺 `mods/rt2` 目录折
 * 退出码 1；⑥ 缺位置参数给用法。
 *
 * 经 [Cli.run] 走真实注册分支：命令没注册时用例①的 `mod.decl.pkg` 行就会红。
 */
class CmdModListTest {

    private lateinit var tmp: Path

    @BeforeTest
    fun setUp() {
        tmp = Files.createTempDirectory("vmdbg-modlist-test")
    }

    @AfterTest
    fun tearDown() {
        tmp.toFile().deleteRecursively()
    }

    private fun run(vararg args: String): Pair<Int, String> {
        val buf = ByteArrayOutputStream()
        val ebuf = ByteArrayOutputStream()
        val code = Cli.run(
            arrayOf(*args),
            out = PrintStream(buf, true, Charsets.UTF_8),
            err = PrintStream(ebuf, true, Charsets.UTF_8),
        )
        return code to (buf.toString(Charsets.UTF_8) + ebuf.toString(Charsets.UTF_8))
    }

    private fun rt2Of(root: Path): Path =
        root.resolve("mods").resolve("rt2").also { Files.createDirectories(it) }

    private fun writeManifest(root: Path, d: ModuleDescriptor) {
        Files.write(rt2Of(root).resolve("${d.packageId}.manifest"), ManifestCodec.encode(d))
    }

    /** 声明面覆盖各域一件的代表包（断言逐域行都在）。 */
    private fun richDescriptor(): ModuleDescriptor = ModuleDescriptor(
        packageId = "mod.rich",
        version = "1.2.3",
        displayName = "丰盈包",
        author = "作者甲",
        minApi = 21,
        requires = listOf("mod.base"),
        loadAfter = listOf("mod.order"),
        externalCalls = listOf("EXT_FN"),
        overrideFunctions = setOf("OVR_FN"),
        hookDeclarations = listOf(
            HookDeclaration("targetfn", HookPhase.PREFIX, priority = 5, mayMutateArgs = true),
        ),
        phaseDeclarations = listOf(PhaseDeclaration("evening", priority = 2)),
        jobDeclarations = listOf(JobDeclaration(jobId = "daily", phase = "evening", everyDays = 1L)),
        jobTemplateDeclarations = listOf(JobTemplateDeclaration(templateKey = "evt", phase = "evening")),
        componentSchemas = listOf(ComponentSchema(packageId = "mod.rich", name = "mood")),
    )

    @Test
    fun `真manifest逐域清单行齐全`() {
        writeManifest(tmp, richDescriptor())
        val (code, text) = run("modlist", tmp.toString())
        assertEquals(0, code, text)
        assertTrue(text.contains("packages=1") && text.contains("failed=0"), "头三行：$text")
        assertTrue(
            text.contains("mod.decl.pkg package=mod.rich version=1.2.3"),
            "包身份行含版本与 minApi：$text",
        )
        assertTrue(
            text.contains("mod.decl.hook package=mod.rich target=TARGETFN phase=PREFIX priority=5 mutateArgs=true"),
            "hook 槽行（大写归一目标键 + 相位 + 权限位）：$text",
        )
        assertTrue(
            text.contains("mod.decl.phase package=mod.rich name=EVENING priority=2"),
            "相位行（名称按 BuiltinPhases.canonical 大写归一）：$text",
        )
        assertTrue(
            text.contains("mod.decl.job package=mod.rich id=daily phase=EVENING"),
            "任务槽行（相位引用同口径大写归一）：$text",
        )
        assertTrue(
            text.contains("mod.decl.job-template package=mod.rich key=evt"),
            "任务模板行：$text",
        )
        assertTrue(
            text.contains("mod.decl.schema package=mod.rich name=mood fields=0"),
            "组件 schema 行：$text",
        )
        assertTrue(
            text.contains("mod.decl.override package=mod.rich function=OVR_FN"),
            "覆盖函数行：$text",
        )
        assertTrue(
            text.contains("mod.decl.requires package=mod.rich entry=mod.base"),
            "依赖行：$text",
        )
        assertTrue(
            text.contains("mod.decl.external-call package=mod.rich function=EXT_FN"),
            "外部调用行：$text",
        )
        assertTrue(
            text.contains("hooks=1") && text.contains("phases=1") && text.contains("jobs=1"),
            "域计数行：$text",
        )
    }

    @Test
    fun `多包按packageId确定性排序`() {
        writeManifest(tmp, ModuleDescriptor(packageId = "mod.zzz"))
        writeManifest(tmp, ModuleDescriptor(packageId = "mod.aaa"))
        val (code, text) = run("modlist", tmp.toString())
        assertEquals(0, code, text)
        val pkgLines = text.lines().filter { it.startsWith("mod.decl.pkg ") }
        assertEquals(
            listOf("mod.aaa", "mod.zzz"),
            pkgLines.map { it.removePrefix("mod.decl.pkg package=").substringBefore(' ') },
            "按 packageId 升序（与文件名序解耦）：$text",
        )
    }

    @Test
    fun `坏manifest只上error行且不中断其余包`() {
        writeManifest(tmp, ModuleDescriptor(packageId = "mod.good"))
        Files.write(rt2Of(tmp).resolve("mod.bad.manifest"), byteArrayOf(0, 1, 2, 3, 0x7F))
        val (code, text) = run("modlist", tmp.toString())
        assertEquals(0, code, "坏包不改变退出码（工具面不因单包损坏失败）：$text")
        assertTrue(text.contains("packages=1") && text.contains("failed=1"), "头行记失败数：$text")
        assertTrue(text.contains("mod.decl.error file=mod.bad.manifest message="), "坏包一行归因：$text")
        assertTrue(text.contains("mod.decl.pkg package=mod.good"), "好包照常列出：$text")
    }

    @Test
    fun `空目录合法零包`() {
        rt2Of(tmp)
        val (code, text) = run("modlist", tmp.toString())
        assertEquals(0, code, text)
        assertTrue(text.contains("packages=0") && text.contains("failed=0"), text)
    }

    @Test
    fun `缺rt2目录折退出码1并给用法`() {
        val (code, text) = run("modlist", tmp.toString())
        assertEquals(1, code, text)
        assertTrue(text.contains("mods/rt2 目录不存在"), "错误含目录路径：$text")
    }

    @Test
    fun `缺位置参数给用法`() {
        val (code, text) = run("modlist")
        assertEquals(1, code, text)
        assertTrue(text.contains("用法: modlist <gameRoot>"), "用法消息：$text")
    }
}
