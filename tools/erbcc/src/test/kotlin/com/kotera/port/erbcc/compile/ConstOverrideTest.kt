package com.kotera.port.erbcc.compile

import com.kotera.port.core.loader.BootMetadata
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * NativePlugin 编译期常量覆盖（PLUGIN-POLICY 装配层第三格）。
 *
 * 第三方插件在 ERH 里烧死 API key 一类字面值（4.981 `AI返回参数.ERH` 的
 * `#DIMS CONST 模型Key = "sk-..."` 就是活例）。装配层用哨兵值覆盖这些常量，
 * **不改磁盘语料字节**，只在两处折叠面生效：
 *
 * 1. [foldErhStringConsts] → `ParamConsts.strs`：解析期默认值折叠；
 * 2. [foldStringConstants] → `dimCfg.strConstants` → [BootMetadata.dimParseConfig]：
 *    侧车面，运行期 `SystemVariableBootstrap.install` 据此初始化 CONST 变量。
 *
 * 判据是真编译两遍对拍：覆盖档的解析期折叠表、侧车常量表、函数内别名折叠都必须
 * 是哨兵值，真实 key 一处都不留；不传覆盖的对照档保持原值（证明覆盖确实有判定力，
 * 不是恒为空表）。缺省空表时产物与老编译逐字节一致由 [DeterministicCompileTest] 等既有闸守。
 */
class ConstOverrideTest {

    private val secret = "sk-realkey1234567890abcdef"
    private val sentinel = "native:settings"

    private fun writeCorpus(root: Path) {
        Files.createDirectories(root)
        Files.write(
            root.resolve("AI返回参数.ERH"),
            """
            #DIMS CONST 模型API = "https://example.invalid/v1"
            #DIMS CONST 模型Key = "$secret"
            #DIMS CONST 模型名称 = "deepseek-flash"
            #DIMS CONST 别名Key = 模型Key
            """.trimIndent().toByteArray(Charsets.UTF_8),
        )
        Files.write(
            root.resolve("CHAT.ERB"),
            """
            @AI_CHAT
            #DIMS CONST C_KEY = 模型Key
            PRINTL C_KEY
            """.trimIndent().toByteArray(Charsets.UTF_8),
        )
    }

    private val overrides = mapOf(
        "模型API" to "native:ai-chat",
        "模型Key" to sentinel,
        "模型名称" to sentinel,
    )

    @Test
    fun `覆盖档两处折叠面都是哨兵 真实 key 不进产物`(@TempDir dir: Path) {
        val corpus = dir.resolve("corpus")
        writeCorpus(corpus)
        val result = CorpusCompile.compile(corpus, constOverrides = overrides)
        assertTrue(result.ok, "覆盖档必须编译通过；失败 ${result.failures.take(5)}")

        // 面 2：侧车常量表（运行期 CONST 变量初始化的唯一来源）必须是哨兵，真实 key 清零。
        val strs = result.bootMetadata.dimParseConfig.strConstants
        assertEquals(sentinel, strs["模型KEY"], "侧车模型Key 必须被覆盖成哨兵")
        assertEquals("native:ai-chat", strs["模型API"], "侧车模型API 必须被覆盖")
        assertEquals(sentinel, strs["模型名称"], "侧车模型名称必须被覆盖")
        assertFalse(strs.values.any { it.contains(secret) }, "侧车不得残留真实 key")
        assertEquals(sentinel, strs["别名KEY"], "ERH 内前向引用别名也必须折到哨兵（不动点重算在覆盖之后）")

        // 函数内 `#DIMS CONST C_KEY = 模型Key`：别名链末端应是哨兵，不是原始字面值。
        val cKey = result.bootMetadata.privateDims.single { it.spec.name == "C_KEY" }
        assertEquals(listOf(sentinel), cKey.spec.defaultsStr, "函数内 CONST 别名必须折到哨兵")
        val program = assertNotNull(result.program)
        val allStrings = (0 until program.stringCount).map { program.string(it) }
        assertFalse(
            allStrings.any { it.contains(secret) },
            "产物串池不得含真实 key（实测串池 ${allStrings.size} 条）",
        )

        // 侧车文本往返：覆盖值必须原样落盘再读回。
        val back = BootMetadata.parse(result.bootMetadata.encodeText())
        assertEquals(sentinel, back.dimParseConfig.strConstants["模型KEY"], "覆盖值侧车往返")
    }

    @Test
    fun `不传覆盖时保持原值 证明覆盖有判定力`(@TempDir dir: Path) {
        val corpus = dir.resolve("corpus")
        writeCorpus(corpus)
        val result = CorpusCompile.compile(corpus)
        assertTrue(result.ok, "对照档必须编译通过；失败 ${result.failures.take(5)}")
        val strs = result.bootMetadata.dimParseConfig.strConstants
        assertEquals(secret, strs["模型KEY"], "对照档模型Key 保持语料原值")
        assertEquals(secret, strs["别名KEY"], "对照档别名折到语料原值")
        val cKey = result.bootMetadata.privateDims.single { it.spec.name == "C_KEY" }
        assertEquals(listOf(secret), cKey.spec.defaultsStr, "对照档函数内 CONST 折到语料原值")
    }

    @Test
    fun `大小写归一化与未命中名`(@TempDir dir: Path) {
        val corpus = dir.resolve("corpus")
        writeCorpus(corpus)
        // 小写名也应命中（大写归一）；未命中名进表但无害（语料里没有对应 CONST）。
        val result = CorpusCompile.compile(
            corpus,
            constOverrides = mapOf("模型key" to sentinel, "不存在的常量" to "x"),
        )
        assertTrue(result.ok, "大小写混合覆盖档必须编译通过；失败 ${result.failures.take(5)}")
        assertEquals(sentinel, result.bootMetadata.dimParseConfig.strConstants["模型KEY"])
        assertEquals("x", result.bootMetadata.dimParseConfig.strConstants["不存在的常量"])
    }

    @Test
    fun `manifest 留痕 覆盖非空才写 且空表字节不变`(@TempDir dir: Path) {
        val corpus = dir.resolve("corpus")
        writeCorpus(corpus)
        val result = CorpusCompile.compile(corpus, constOverrides = overrides)
        fun text(native: List<String>, consts: Map<String, String>) = ErbcArtifacts.manifestText(
            corpusRoot = corpus,
            artifacts = emptyList(),
            sources = result.sourceFiles,
            compilerDigest = "0".repeat(64),
            compilerSources = 0,
            stats = result.stats,
            nativePlugins = native,
            constOverrides = consts,
        )
        val traced = text(listOf("ai-chat"), overrides)
        assertTrue(traced.contains("native-plugins 1\n"))
        assertTrue(traced.contains("native-plugin ai-chat\n"))
        assertTrue(traced.contains("const-overrides 3\n"))
        assertTrue(traced.contains("const-override 模型Key $sentinel\n"))
        assertFalse(traced.contains(secret), "留痕段不得把真实 key 写进 manifest")
        val clean = text(emptyList(), emptyMap())
        assertFalse(clean.contains("native-plugin"), "空表时清单字节必须与老产物一致")
        assertFalse(clean.contains("const-override"), "空表时清单字节必须与老产物一致")
        assertEquals(
            clean.length +
                "native-plugins 1\n".length + "native-plugin ai-chat\n".length +
                "const-overrides 3\n".length +
                overrides.entries.sortedBy { it.key }.sumOf {
                    "const-override ${it.key} ${it.value}\n".length
                },
            traced.length,
            "留痕段长度守恒（排序固定、无额外状态）",
        )
    }
}
