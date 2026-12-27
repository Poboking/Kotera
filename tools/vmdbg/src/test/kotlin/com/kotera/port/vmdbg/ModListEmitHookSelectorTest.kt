package com.kotera.port.vmdbg

import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase
import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.core.patch.ModuleDescriptor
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
 * `modlist` 的 hook selector 声明展示（HOOKGLOB1 波次 L11）。
 *
 * 三件事（对应契约 L11 验收）：① **无 selector 时逐字节不变** —— 精确键声明的
 * `mod.decl.count` / `mod.decl.hook` 行与加 selector 前完全一致（这里用整段期望串钉死，
 * 不靠 `contains` 网开一面）；② **selector 只打声明态** —— 汇总行 `wildcardHooks=N`、逐条行
 * `selector=true minMatches=… allowEmpty=…`，行尾给「命中数在装配期按运行时函数键目录展开」
 * 的提示，且**不**虚假展开命中数（vmdbg 装配前没有函数键目录）；③ **混合多包 / 多声明的顺序**
 * 沿用既有稳定序：包按 `packageId` 升序、包内 hook 行按声明序。
 *
 * 「逐字节不变」的对照基准 = 本文件里手写的旧格式整段期望串（不由被测实现反向生成，否则改坏
 * 判定也自证绿）。
 */
class ModListEmitHookSelectorTest {

    private lateinit var tmp: Path

    @BeforeTest
    fun setUp() {
        tmp = Files.createTempDirectory("vmdbg-modlist-selector-test")
    }

    @AfterTest
    fun tearDown() {
        tmp.toFile().deleteRecursively()
    }

    /**
     * 单包 emit 的整段输出（走生产 [modListEmitPackage]，不看 CLI 包装层）。
     *
     * 行分隔符统一折成 `\n`：生产侧用 `println` 的平台分隔符（Windows = CRLF），改造前后
     * 同源，折行只为了断言串可读，不比「平台 EOL」这层。
     */
    private fun emitBlock(d: ModuleDescriptor): String {
        val buf = ByteArrayOutputStream()
        PrintStream(buf, true, Charsets.UTF_8).use { out -> modListEmitPackage(out, d) }
        return buf.toString(Charsets.UTF_8).replace("\r\n", "\n")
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

    private fun writeManifest(root: Path, d: ModuleDescriptor) {
        val rt2 = root.resolve("mods").resolve("rt2").also { Files.createDirectories(it) }
        Files.write(rt2.resolve("${d.packageId}.manifest"), ManifestCodec.encode(d))
    }

    /** ① 只有精确键声明 ⇒ 输出与加 selector 前逐字节相同（整段期望串对照）。 */
    @Test
    fun `只有精确键声明时输出与加selector前逐字节相同`() {
        val d = ModuleDescriptor(
            packageId = "mod.exact",
            version = "1.0.0",
            displayName = "精确包",
            author = "作者甲",
            minApi = 21,
            hookDeclarations = listOf(
                HookDeclaration("targetfn", HookPhase.PREFIX, priority = 5, mayMutateArgs = true),
            ),
        )
        val expected = "" +
            "mod.decl.pkg package=mod.exact version=1.0.0 name=精确包 author=作者甲 minApi=21\n" +
            "mod.decl.count package=mod.exact requires=0 hooks=1 interactionHooks=0 phases=0 " +
            "jobs=0 jobTemplates=0 globalDims=0 privateDims=0 entityRefs=0 archetypes=0 schemas=0 " +
            "relationships=0 settings=0 charaRoutes=0 grants=0 macros=0 overrides=0 csvPatches=0\n" +
            "mod.decl.hook package=mod.exact target=TARGETFN phase=PREFIX priority=5 " +
            "mutateArgs=true mutateReturn=false runOnFailure=false keepOnHandlerFailure=true\n"
        assertEquals(expected, emitBlock(d), "精确键路径不得多出 wildcardHooks/selector 字段")
        assertTrue(!expected.contains("wildcardHooks="), "对照串本身不该含 selector 计数")
    }

    /** ② 一条 selector 声明 ⇒ 汇总带 wildcardHooks=1，逐条带 selector/minMatches/allowEmpty。 */
    @Test
    fun `selector声明打汇总计数与逐条声明态但不展开命中数`() {
        val d = ModuleDescriptor(
            packageId = "mod.glob",
            version = "1.0.0",
            minApi = 29,
            hookDeclarations = listOf(
                HookDeclaration("M_KOJO_K1_*", HookPhase.PREFIX, priority = 2, minMatches = 2),
            ),
        )
        val text = emitBlock(d)
        assertTrue(
            text.contains("requires=0 hooks=1 wildcardHooks=1 interactionHooks=0"),
            "汇总行在 hooks 计数后追加 wildcardHooks=1：$text",
        )
        assertTrue(
            text.contains(
                "mod.decl.hook package=mod.glob target=M_KOJO_K1_* phase=PREFIX priority=2 " +
                    "mutateArgs=false mutateReturn=false runOnFailure=false " +
                    "keepOnHandlerFailure=true selector=true minMatches=2 allowEmpty=false " +
                    "note=命中数在装配期按运行时函数键目录展开",
            ),
            "逐条行原样保留 selector 原文 + 声明态 + 装配期提示：$text",
        )
        assertTrue(!text.contains("hits="), "装配前不得编造命中数：$text")
    }

    /** ② 补：`minMatches=0 + allowEmpty=true` 的声明态原样上屏（不预判合法性）。 */
    @Test
    fun `allowEmpty声明原样上屏`() {
        val d = ModuleDescriptor(
            packageId = "mod.empty",
            hookDeclarations = listOf(
                HookDeclaration("M_KOJO_?1_*", HookPhase.POSTFIX, minMatches = 0, allowEmpty = true),
            ),
        )
        val text = emitBlock(d)
        assertTrue(text.contains("hooks=1 wildcardHooks=1"), "汇总计数：$text")
        assertTrue(
            text.contains("target=M_KOJO_?1_* phase=POSTFIX") &&
                text.contains("selector=true minMatches=0 allowEmpty=true"),
            "问号通配与空展开放行位都要上屏：$text",
        )
    }

    /** ③ 混合多包 ⇒ 包按 packageId 升序、包内 hook 行按声明序（既有稳定序）。 */
    @Test
    fun `混合多包与多声明的顺序保持既有稳定序`() {
        writeManifest(
            tmp,
            ModuleDescriptor(
                packageId = "mod.zzz",
                hookDeclarations = listOf(HookDeclaration("Z_*", HookPhase.PREFIX)),
            ),
        )
        writeManifest(
            tmp,
            ModuleDescriptor(
                packageId = "mod.aaa",
                hookDeclarations = listOf(HookDeclaration("A_FN", HookPhase.PREFIX)),
            ),
        )
        writeManifest(
            tmp,
            ModuleDescriptor(
                packageId = "mod.mmm",
                hookDeclarations = listOf(
                    HookDeclaration("M_KOJO_?1_*", HookPhase.PREFIX, priority = 3),
                    HookDeclaration("M_FN", HookPhase.POSTFIX, priority = 1),
                ),
            ),
        )
        val (code, text) = run("modlist", tmp.toString())
        assertEquals(0, code, text)
        val hookLines = text.lines().filter { it.startsWith("mod.decl.hook ") }
        assertEquals(
            listOf("mod.aaa", "mod.mmm", "mod.mmm", "mod.zzz"),
            hookLines.map { it.removePrefix("mod.decl.hook package=").substringBefore(' ') },
            "包序按 packageId 升序：$text",
        )
        assertEquals(
            listOf("M_KOJO_?1_*", "M_FN"),
            hookLines.filter { it.startsWith("mod.decl.hook package=mod.mmm ") }.map {
                it.substringAfter("target=").substringBefore(" phase=")
            },
            "包内保持 manifest 声明序（不按通配/精确重排）：$text",
        )
        assertEquals(
            1,
            text.lines().count { it.startsWith("mod.decl.count package=mod.mmm ") && it.contains("wildcardHooks=1") },
            "只有带 selector 的包出 wildcardHooks：$text",
        )
        assertTrue(
            text.lines().none { it.startsWith("mod.decl.count package=mod.aaa ") && it.contains("wildcardHooks=") },
            "纯精确键包的汇总行不得出现 wildcardHooks：$text",
        )
    }
}
