package com.kotera.port.core.compat

import com.kotera.port.core.proc.EngineProfiles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * lane-05：能力面（schema v2）的**契约钉** —— 命令轴 / 变量保留名轴 / 语法扩展轴。
 *
 * 事实唯一出处 = `specs/engine-profiles.input.yaml` 的 `engines.<engine>.capabilities`，
 * 经 `devtools/gen_engine_profiles.py` 投影成 `EngineProfileData.CAPABILITIES`；
 * 本文件只钉「生成物与四树取证一致」+「公开门面 [EngineProfiles.capabilitiesOf] /
 * [EngineProfiles.capabilitiesOfProfile] 与生成物逐字段一致、未知档位不抛」。
 *
 * ## 本 lane 的三条能力行（C# 取证见 harness 交付报告 / CAPABILITY-ROWS.md）
 *
 * | 轴 | 名 | snake | em_ee | v24 | C# 锚（snake/em 注册面，v24 缺席） |
 * |---|---|---|---|---|---|
 * | commands | STOPBGM | supported | supported | missing | snake FunctionIdentifier.cs:430；em :411；v24 全文件零命中 |
 * | commands | PLAYBGM | supported | supported | missing | snake :429；em :410；v24 全文件零命中 |
 * | variable_reservations | LOCALF | reserved | free | free | snake VariableDescriptor.cs:154；em/v24 全谱零命中 |
 * | syntax_extensions | LOCALFSIZE | supported | missing | missing | snake LogicalLineParser:204/:257-266；em/v24 零命中 |
 *
 * ## 本波不做消费门控（lead 裁决）
 *
 * 门面与能力面**没有运行期消费点** ⇒ 零行为变化；「v24/em_ee 上 LOCALF 落未定义、
 * `#LOCALFSIZE` 不识别」的消费接线列为需接线事项，后续波次落地。因此本文件**不**
 * 断言「编译期已按档拒绝」（现状仍接受，见 CAPABILITY-ROWS.md §2）。
 */
class EngineProfileCapabilityTest {

    @Test
    fun `命令轴两条音频命令按档位与四树取证一致`() {
        val expected = mapOf(
            EngineFamily.SNAKE_4981 to CapabilityStatus.SUPPORTED,
            EngineFamily.EM_EE_1824_V22 to CapabilityStatus.SUPPORTED,
            EngineFamily.V24_1824 to CapabilityStatus.MISSING,
        )
        for ((family, status) in expected) {
            val caps = EngineProfiles.capabilitiesOf(family)
            for (name in listOf("PLAYBGM", "STOPBGM")) {
                val entry = caps.commands[name]
                assertNotNull(entry, "$family 的能力面缺 $name（四树取证见类 KDoc 表）")
                assertEquals(status, entry.status, "$family 的 $name 状态与取证不一致")
                assertNotNull(entry.anchor, "$family 的 $name 必须带 C# 锚（铁律 1）")
                // 命令轴能力行必须与命令集投影互相印证（同一事实的两次投影，不许漂移）。
                assertEquals(
                    entry.status == CapabilityStatus.SUPPORTED,
                    name in EngineProfileData.commandsOf(family),
                    "$family 的 $name：capabilities.commands 与 commandsOf 投影不一致",
                )
            }
        }
    }

    @Test
    fun `变量保留名轴 LOCALF 与同族按档位 reserved 或 free`() {
        val forkNames = listOf("LOCALF", "ARGF", "RESULTF")
        // 仅 snake（4.981 fork）登记这三个浮点系统变量（VariableDescriptor.cs:154/:155/:108）。
        for (name in forkNames) {
            val entry = EngineProfiles.capabilitiesOf(EngineFamily.SNAKE_4981).variableReservations[name]
            assertNotNull(entry, "snake 缺保留名行 $name")
            assertEquals(CapabilityStatus.RESERVED, entry.status, "snake 的 $name 必须是 reserved")
        }
        // em_ee / v24：三棵上游树全谱零命中 ⇒ 名字自由（未保留）。
        for (family in listOf(EngineFamily.EM_EE_1824_V22, EngineFamily.V24_1824)) {
            for (name in forkNames) {
                val entry = EngineProfiles.capabilitiesOf(family).variableReservations[name]
                assertNotNull(entry, "$family 缺保留名行 $name")
                assertEquals(CapabilityStatus.FREE, entry.status, "$family 的 $name 必须是 free")
                assertNotNull(entry.anchor, "$family 的 $name 必须带「全谱零命中」类锚")
            }
        }
        // 保留名集合 = 只有 RESERVED 进；FREE / 缺键都不进。
        assertEquals(
            forkNames.toSet(),
            EngineProfiles.reservedVariableNames(EngineFamily.SNAKE_4981),
            "snake 的保留名集合必须恰为三个 4.981 fork 浮点名",
        )
        for (family in listOf(EngineFamily.EM_EE_1824_V22, EngineFamily.V24_1824)) {
            assertEquals(
                emptySet(),
                EngineProfiles.reservedVariableNames(family),
                "$family 已核实不保留任何 fork 浮点名 ⇒ 集合为空",
            )
        }
    }

    @Test
    fun `语法扩展轴 LOCALFSIZE 按档位与四树取证一致`() {
        val expected = mapOf(
            EngineFamily.SNAKE_4981 to CapabilityStatus.SUPPORTED,
            EngineFamily.EM_EE_1824_V22 to CapabilityStatus.MISSING,
            EngineFamily.V24_1824 to CapabilityStatus.MISSING,
        )
        for ((family, status) in expected) {
            assertEquals(
                status,
                EngineProfiles.syntaxExtensionStatus(family, "LOCALFSIZE"),
                "$family 的 LOCALFSIZE 状态与取证不一致（snake 4.981 fork 才有）",
            )
            assertEquals(
                status == CapabilityStatus.SUPPORTED,
                EngineProfiles.supportsSyntax(family, "LOCALFSIZE"),
                "$family 的 supportsSyntax(LOCALFSIZE)",
            )
        }
        // 其余两条既有扩展的取值作为对照（DIMS_VARS 在 em/snake 有、v24 无）。
        assertTrue(EngineProfiles.supportsSyntax(EngineFamily.SNAKE_4981, "DIMS_VARS"))
        assertTrue(EngineProfiles.supportsSyntax(EngineFamily.EM_EE_1824_V22, "DIMS_VARS"))
        assertTrue(!EngineProfiles.supportsSyntax(EngineFamily.V24_1824, "DIMS_VARS"))
        // 未宣称的 id = null / false，绝不抛（消费方保持现行为）。
        assertNull(EngineProfiles.syntaxExtensionStatus(EngineFamily.SNAKE_4981, "NO_SUCH_SYNTAX"))
        assertTrue(!EngineProfiles.supportsSyntax(EngineFamily.SNAKE_4981, "NO_SUCH_SYNTAX"))
    }

    @Test
    fun `未知档位返回空能力面且不抛`() {
        // 缺键 = 「本档未宣称」：门面按空能力面返回，不发明报错/第二套语义。
        assertEquals(EngineCapabilities(), EngineProfiles.capabilitiesOfProfile("no_such_profile"))
        assertEquals(EngineCapabilities(), EngineProfiles.capabilitiesOfProfile(""))
        assertEquals(emptySet(), EngineProfiles.capabilitiesOfProfile("no_such_profile").commands.keys)
        // 引擎家族是枚举、三档全覆盖；family 入口的「未登记」分支由生成物 helper 兜底，
        // 本用例用档位 id 路径钉「未知不抛」，family 路径钉「三档都非空」（下方用例）。
    }

    @Test
    fun `公开门面与生成物逐字段一致且三档都非空`() {
        for (target in EngineProfiles.TARGETS) {
            val byFamily = EngineProfiles.capabilitiesOf(target.family)
            val byProfile = EngineProfiles.capabilitiesOfProfile(target.profileId)
            assertEquals(
                EngineProfileData.capabilitiesOf(target.family),
                byFamily,
                "${target.profileId}: capabilitiesOf(family) 必须逐字段委托生成物",
            )
            assertEquals(byFamily, byProfile, "${target.profileId}: 两条门面必须同源同值")
            assertTrue(
                byFamily.commands.isNotEmpty(),
                "${target.profileId}: 本波三档都应有命令轴能力行（否则生成物回退到空能力）",
            )
        }
    }

    @Test
    fun `缺省档能力面全为 supported 与 reserved 保证 eraTW 零干扰`() {
        // 缺省档 = 无印章 eraTW 包（snake，4.981 语料）。凡是将来可能被用作门控依据的
        // 能力行，缺省档必须一律 supported/reserved —— 否则 4.981 玩法会被「按档门控」改动。
        val defaultFamily = EngineProfiles.DEFAULT_TARGET.family
        val caps = EngineProfiles.capabilitiesOf(defaultFamily)
        for ((name, entry) in caps.commands) {
            assertEquals(CapabilityStatus.SUPPORTED, entry.status, "缺省档命令 $name 必须是 supported")
        }
        for ((id, entry) in caps.syntaxExtensions) {
            assertEquals(CapabilityStatus.SUPPORTED, entry.status, "缺省档语法扩展 $id 必须是 supported")
        }
        for ((name, entry) in caps.variableReservations) {
            assertEquals(CapabilityStatus.RESERVED, entry.status, "缺省档保留名 $name 必须是 reserved")
        }
        assertTrue(caps.nativeFunctions.isEmpty(), "缺省档不得凭空声明原生函数（A 类取证归 lane-07/09）")
    }
}
