package com.eratw.port.core.policy

import java.util.Locale

/**
 * ERB 整体禁载的**两档规则计划**（2026-12-05 立）。
 *
 * 本类是纯数据 + 纯函数：把「规则从哪来」与「怎么判定」彻底分开。判定仍由
 * [ErbPatchPolicy] 对一张扁平规则表完成，本类只负责按档位收集、去重、合成那张表；
 * 引擎侧没有「档位」分支，也没有任何具体补丁的名字。
 *
 * ## 两档语义
 *
 * - **待适配档**（[pending]）：现在不编译、将来**可能重新适配**的脚本。两个来源：
 *   1. [ledgerDerived] —— 账本 `enabled: false` 插件的 `erbPathPrefixes`，经生成器投影成
 *      `NativePluginData.DERIVED_ERB_DISABLE_RULES`，恒生效；把 `enabled` 改回 true 即适配回来。
 *   2. [pendingExtra] —— `specs/erb-disable.list` 追加清单，erbcc 显式 `--erb-disable` 读入；
 *      删掉规则即适配回来。
 * - **永久档**（[permanent]）：**以后都不打算适配**的脚本，来自 `specs/erb-disable-permanent.list`。
 *   构建期（gradle `compileCorpus`）与出包链默认强制加载，调用方无需也不可绕过的显式开关；
 *   要解禁必须改清单本身并走一次产物重编，不能靠运行期或构建参数。
 *
 * ## 为什么档位不进判定内核
 *
 * 两档对编译的产物效果完全相同（命中脚本零切片、ERH 与标签保留、manifest 留痕），差别只在
 * 「谁能改、改了多久生效」。把差别留在构建期配置层、判定层只认合并后的规则表，才能让
 * [ErbPatchPolicy] 与编译驱动的切片阶段保持单一实现——
 * 不为某个补丁写死特例，是本项目禁载机制从一开始就守住的边界。
 *
 * ## 不变量
 *
 * - [allRules] 是唯一判定入口：两档 ∪ 账本派生，按首次出现顺序去重；空表 ⇒ 零禁载。
 * - 任一档清单命中「已启用插件拥有的路径」都不是本类能判定的（本类不认插件账本），
 *   由 erbcc 的 `rejectEnabledPluginConflicts` 与出包闸在落盘前判红（防「启用却被禁掉」）。
 */
data class ErbDisablePlan(
    /** 账本 `enabled: false` 派生规则（恒生效，待适配档）。 */
    val ledgerDerived: List<String> = emptyList(),
    /** 待适配追加清单 `specs/erb-disable.list` 的规则（显式 `--erb-disable`，待适配档）。 */
    val pendingExtra: List<String> = emptyList(),
    /** 永久清单 `specs/erb-disable-permanent.list` 的规则（构建/出包默认加载，永久档）。 */
    val permanent: List<String> = emptyList(),
) {
    /** 待适配档全量 = 账本派生 ∪ 追加清单（去重，保持来源顺序）。 */
    val pending: List<String> get() = dedup(ledgerDerived + pendingExtra)

    /** 判定入口：两档并集，去重，保持「账本派生 → 待适配追加 → 永久」的来源顺序。 */
    val allRules: List<String> get() = dedup(pending + permanent)

    /** 本次计划是否完全不禁用任何脚本。 */
    fun isEmpty(): Boolean = allRules.isEmpty()

    companion object {
        /** 零禁载计划：对拍装置、单测直接给定规则时用。 */
        val EMPTY = ErbDisablePlan()

        private fun dedup(rules: List<String>): List<String> {
            if (rules.size < 2) return rules
            val seen = HashSet<String>(rules.size * 2)
            return buildList(rules.size) {
                for (raw in rules) {
                    // 去重口径必须与判定同构：[ErbPatchPolicy.ownerOf] 用 ignoreCase 匹配，
                    // 所以「DLC/X/」与「dlc/x/」是同一条规则；若这里大小写敏感地去重，
                    // 判定表会留两条等价规则、读数虚高，却没人报错——正是最难查的那种静默漂移。
                    val key = ErbPatchPolicy.normalize(raw).lowercase(Locale.ROOT)
                    if (seen.add(key)) add(raw)
                }
            }
        }
    }
}
