package com.kotera.port.core.compat

import com.kotera.port.core.compile.ErbProgramCompiler
import com.kotera.port.core.compile.FuncSig
import com.kotera.port.core.lexer.LineKind
import com.kotera.port.core.lexer.LogicalLine
import com.kotera.port.core.proc.CompatCommandAudit
import com.kotera.port.core.proc.EngineProfiles
import com.kotera.port.core.stmt.LineParser
import com.kotera.port.core.stmt.SymbolTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * lane-05：命令档位能力面（STOPBGM / PLAYBGM）的**证据钉**与行为钉。
 *
 * ## 取证（C# 反编译树，四棵逐条核过）
 *
 * 原版把命令装进 `funcDic`：`FunctionIdentifier` 静态构造器里 `addFunction(FunctionCode.X, …)`
 * 逐条注册，枚举侧见各树的 `BuiltInFunctionCode` / `FunctionCode`（`enum_to_erb` 恒等映射，
 * 见 `specs/engine-profiles.input.yaml` 的 `registration_anchors`）。两条音频命令的分布：
 *
 * | 树 | 枚举 | 注册 | 结论 |
 * |---|---|---|---|
 * | em_ee | BuiltInFunctionCode.cs:363（PLAYBGM）/:364（STOPBGM） | FunctionIdentifier.cs:410/:411 | 有 |
 * | snake（4.981，缺省档） | BuiltInFunctionCode.cs:378/:379 | FunctionIdentifier.cs:429/:430 | 有 |
 * | cs_reference（EM+EE 线系，非目标引擎） | FunctionCode.cs:277/:278 | FunctionIdentifier.cs:4101/:4102 | 有 |
 * | v24 | 枚举与注册均**无**（`FunctionIdentifier.cs` 里 PLAYSOUND/STOPSOUND 之后没有这两条） | — | 无 |
 *
 * 生成物侧 `EngineProfileData.commandsOf` 已按上述事实分档（SNAKE/EM_EE 含、V24 不含），
 * 消费点 = [CompatCommandAudit.allowedNames]（运行期 B4 审计）与 erbcc `--engine-profile`
 * 行首过滤（`EngineProfileView.statementAllowedNames` 同一委托）。
 *
 * ## 为什么用「语句头审计」钉行为而不是 erbcc 行首过滤
 *
 * erbcc 的行首过滤属 `tools/erbcc`（lane-05 文件所有权外，且由 B6 通道用例
 * `EngineProfileMiniCorpusTest` 覆盖 PLAYBGM）；core-vm 侧能独立复现同一判决的消费点就是
 * B4 启动期审计：两处读同一份 [EngineProfiles.legalStatementNames]，任一处名单漂移都会被
 * 本用例或 `CompatCommandAuditTest` 抓住。
 *
 * ## lane-04 capabilities 接线（TODO(contract)）
 *
 * SCHEMA-CONTRACT v2 的 `capabilities.commands` 已落地（lane-04）：命令集与能力行的
 * 互证在 [EngineProfileCapabilityTest] 里钉；本文件继续钉**行为面**（审计按档放行/拒绝），
 * 因为命令集是审计的唯一真源、能力行是检索/报告面，两个投影不许漂移。**不得**手改
 * `EngineProfileData.kt`（生成物）。
 */
class EngineProfileCommandGateTest {

    @Test
    fun `STOPBGM 与 PLAYBGM 按档位可用性符合四树取证`() {
        // em_ee / snake：两树 addFunction 注册 ⇒ 命令面合法、审计放行。
        for (family in listOf(EngineFamily.EM_EE_1824_V22, EngineFamily.SNAKE_4981)) {
            for (name in AUDIO_COMMANDS) {
                assertTrue(
                    name in EngineProfileData.commandsOf(family),
                    "$family 命令表缺 $name（C#：该树 addFunction 逐条注册；见类 KDoc 表）",
                )
                assertTrue(
                    name in CompatCommandAudit.allowedNames(family),
                    "$family 的语句头合法集漏了 $name ⇒ 运行期审计会把合法语料误拒",
                )
            }
        }
        // v24：枚举与注册都没有这两条 ⇒ 命令面/合法集均不得出现。
        for (name in AUDIO_COMMANDS) {
            assertTrue(
                name !in EngineProfileData.commandsOf(EngineFamily.V24_1824),
                "v24 命令表出现了 $name：四树取证为「无」（BuiltInFunctionCode/FunctionIdentifier 无此名）",
            )
            assertTrue(
                name !in CompatCommandAudit.allowedNames(EngineFamily.V24_1824),
                "v24 合法集出现了 $name ⇒ 目标外命令漏过审计（D14 硬拒失效）",
            )
        }
    }

    @Test
    fun `三档最小语料 音频命令按档放行或拒绝且行号准确`() {
        // 与 erbcc 的 minimal corpus 同形：@标签 + 一条通用命令 + 两条音频命令。
        val program = compiled(
            listOf(
                "@SYSTEM_TITLE",
                "PRINTL start",
                "STOPBGM",
                "PLAYBGM \"bgm.ogg\"",
                "RETURN 0",
            ),
        )
        // snake 声明 full_statement_coverage（扫描短路）与 em_ee 实际逐条扫，都必须零命中。
        for (family in listOf(EngineFamily.SNAKE_4981, EngineFamily.EM_EE_1824_V22)) {
            assertEquals(
                emptyList(),
                CompatCommandAudit.scan(program, family),
                "$family 不得把 ${AUDIO_COMMANDS.joinToString()} 记为未知命令",
            )
        }
        // v24 逐条命中，行号 = 语句池里的 1 基源行（STOPBGM 第 3 行、PLAYBGM 第 4 行）。
        assertEquals(
            listOf(
                CompatCommandAudit.Hit("STOPBGM", 3),
                CompatCommandAudit.Hit("PLAYBGM", 4),
            ),
            CompatCommandAudit.scan(program, EngineFamily.V24_1824),
            "v24 必须按语句池序给两条目标外命令 + 行号（这是 D14 硬拒的玩家可见依据）",
        )
    }

    @Test
    fun `缺省档对含音频命令的产物零干扰`() {
        // I7/I1：无印章 = 缺省档（snake，4.981 语料口径）。STOPBGM/PLAYBGM 在 4.981 里就是
        // 普通合法命令，缺省档既不许拒绝、也不许变成「需要显式档位」。
        assertEquals(EngineFamily.SNAKE_4981, EngineProfiles.DEFAULT_TARGET.family)
        assertTrue(EngineProfiles.DEFAULT_TARGET.fullStatementCoverage, "前置：缺省档声明全覆盖")
        val program = compiled(
            listOf("@SYSTEM_TITLE", "STOPBGM", "PLAYBGM \"bgm.ogg\"", "RETURN 0"),
        )
        assertEquals(
            emptyList(),
            CompatCommandAudit.scan(program, EngineProfiles.DEFAULT_TARGET.family),
            "缺省档必须放行 4.981 语料里的音频命令（eraTW 零干扰）",
        )
    }

    private companion object {
        /** 本 lane 负责的两条音频命令（取证表见类 KDoc）。 */
        val AUDIO_COMMANDS = listOf("STOPBGM", "PLAYBGM")

        /** 把 `@标签 + 若干语句` 编译成产物，供语句头审计；口径同 [CompatCommandAuditTest]。 */
        fun compiled(texts: List<String>): com.kotera.port.core.code.Program {
            val compiler = ErbProgramCompiler()
            val stmts = texts.mapIndexedNotNull { i, text ->
                val kind = if (text.startsWith("@")) LineKind.FUNCTION_LABEL else LineKind.CODE
                LineParser(SymbolTable()).parseLogicalLine(LogicalLine(kind, "TEST.ERB", i + 1, text))
            }
            val fb = compiler.compileFunction(FuncSig("SYSTEM_TITLE"), stmts, setOf("SYSTEM_TITLE"))
            check(fb.index == 0)
            return compiler.build("SYSTEM_TITLE")
        }
    }
}
