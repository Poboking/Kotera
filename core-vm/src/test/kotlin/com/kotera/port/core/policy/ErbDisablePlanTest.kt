package com.kotera.port.core.policy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ErbDisablePlan]（两档禁载规则计划）的形状闸。
 *
 * 本类只钉「规则收集 / 去重 / 合成」这一层；路径判定的边界（目录边界、ERH 保留、
 * 大小写）由 [ErbPatchPolicyTest] 钉，真编译两档对拍由 `:tools:erbcc` 的
 * `ErbPatchExclusionTest` 钉。三层职责不重叠。
 */
class ErbDisablePlanTest {

    @Test
    fun `空计划零禁载 且两档各自独立收集`() {
        assertTrue(ErbDisablePlan.EMPTY.isEmpty())
        assertEquals(emptyList(), ErbDisablePlan.EMPTY.allRules)

        val plan = ErbDisablePlan(
            ledgerDerived = listOf("DLC/LEDGER/"),
            pendingExtra = listOf("DLC/PENDING/"),
            permanent = listOf("DLC/PERMANENT/"),
        )
        assertFalse(plan.isEmpty())
        assertEquals(listOf("DLC/LEDGER/", "DLC/PENDING/"), plan.pending)
        assertEquals(listOf("DLC/PERMANENT/"), plan.permanent)
        assertEquals(
            listOf("DLC/LEDGER/", "DLC/PENDING/", "DLC/PERMANENT/"),
            plan.allRules,
            "判定入口必须按 账本派生 → 待适配追加 → 永久 的来源顺序合成",
        )
    }

    @Test
    fun `跨档重复规则只保留一次 归一后相同即视为同一条`() {
        val plan = ErbDisablePlan(
            ledgerDerived = listOf("DLC/X/"),
            pendingExtra = listOf("./DLC\\X/", "DLC/X/"),
            permanent = listOf("dlc/x/"),
        )
        assertEquals(listOf("DLC/X/"), plan.allRules, "同一路径在两档、多种写法出现，判定表只留一条")
        assertEquals(listOf("DLC/X/"), plan.pending, "待适配档内部也去重")
    }

    @Test
    fun `合成表直接喂给判定内核 两档命中效果一致`() {
        val plan = ErbDisablePlan(
            pendingExtra = listOf("DLC/PENDING/"),
            permanent = listOf("DLC/PERMANENT/精确.ERB"),
        )
        assertTrue(ErbPatchPolicy.isExcluded("DLC/PENDING/a.ERB", plan.allRules))
        assertTrue(ErbPatchPolicy.isExcluded("DLC/PERMANENT/精确.ERB", plan.allRules))
        assertFalse(ErbPatchPolicy.isExcluded("DLC/PERMANENT/别的.ERB", plan.allRules))
        assertFalse(ErbPatchPolicy.isExcluded("DLC/未登记/a.ERB", plan.allRules))
        // ERH 例外在两档规则下同样成立（判定内核不变）。
        assertFalse(ErbPatchPolicy.isExcluded("DLC/PERMANENT/变量.ERH", plan.allRules))
    }

    @Test
    fun `单条规则不触发去重分支 保持原样`() {
        val one = ErbDisablePlan(permanent = listOf("DLC/ONLY/"))
        assertEquals(listOf("DLC/ONLY/"), one.allRules)
    }
}
