package com.eratw.port.core.mech.host

import com.eratw.port.core.mech.MechanicCatalog
import com.eratw.port.core.mech.MechanicTier

/**
 * 档位闸：机制 id 到 [MechanicTier] 的**唯一**解析点（契约 `CONTRACT-HIMERA-W2` 的 §3-M0）。
 *
 * ## 为什么单独一层
 *
 * 档位是玩家可见的开关，而「关」必须是零成本：宿主每个相位只问一次 [isEnabled]，被关掉的机制
 * 连 context 都不构造。把解析埋进宿主分发代码会让两条边界规则散落各处 —— 本类把它们钉成一条：
 *
 * - **未知 id 一律 [MechanicTier.NONE]**（fail-closed：装配漏了某个机制，也不会因为「查不到就
 *   当默认档」而把它开着跑）；
 * - 指向不存在机制的覆盖项在构造期计入 [droppedOverrides]，**不静默生效**（存档里残留的旧机制
 *   id 因此可以诊断，而不是等它某天突然回来）。
 *
 * 不可变：改档返回新实例（[withOverride] / [withoutOverride]），一次会话装配一份快照。
 */
class MechTierGate private constructor(
    /** 缺省档位（来自 catalog 的 `defaultTier`），保持注册序。 */
    private val defaults: Map<String, MechanicTier>,
    private val overrides: Map<String, MechanicTier>,
    /** 构造期因「id 不在 catalog 里」被丢弃的覆盖项；空的覆盖表是常态。 */
    val droppedOverrides: Map<String, MechanicTier>,
) {
    /** 实际档位：覆盖 > 缺省 > [MechanicTier.NONE]（未知 id 恒 NONE）。 */
    fun tierOf(id: String): MechanicTier = overrides[id] ?: defaults[id] ?: MechanicTier.NONE

    /**
     * 是否参与分发。
     *
     * 宿主只问这一句 —— `NONE` 的机制因此既不被回调，也不会被构造 context（零分配的关键）。
     */
    fun isEnabled(id: String): Boolean = tierOf(id) != MechanicTier.NONE

    /** 强度系数：`NONE` 为 0，机制可直接把它乘进公式而无需自行判档。 */
    fun weightScale(id: String): Double = tierOf(id).weightScale

    /** 按注册序的全量快照（设置页档位面板读它）。 */
    fun snapshot(): Map<String, MechanicTier> = defaults.keys.associateWith { tierOf(it) }

    /** 当前生效的覆盖项（只含 catalog 内 id，按写入序）。 */
    fun overrides(): Map<String, MechanicTier> = LinkedHashMap(overrides)

    /** 按注册序列出非 `NONE` 的 id。 */
    fun enabledIds(): List<String> = defaults.keys.filter { isEnabled(it) }

    /** 覆盖一项；id 不在 catalog 里时原样返回（不制造幽灵覆盖）。 */
    fun withOverride(id: String, tier: MechanicTier): MechTierGate {
        if (!defaults.containsKey(id)) return this
        val next = LinkedHashMap(overrides)
        next[id] = tier
        return MechTierGate(LinkedHashMap(defaults), next, LinkedHashMap(droppedOverrides))
    }

    /** 撤掉一项覆盖（回到 catalog 缺省档）。 */
    fun withoutOverride(id: String): MechTierGate {
        if (!overrides.containsKey(id)) return this
        val next = LinkedHashMap(overrides)
        next.remove(id)
        return MechTierGate(LinkedHashMap(defaults), next, LinkedHashMap(droppedOverrides))
    }

    companion object {
        /**
         * 直接给一张「id 到档位」的缺省表。
         *
         * @param defaults 缺省档位，迭代序 = 注册序（宿主分发按这份序）。
         * @param overrides 覆盖项；不在 [defaults] 里的键进 [droppedOverrides]。
         */
        fun of(
            defaults: Map<String, MechanicTier>,
            overrides: Map<String, MechanicTier> = emptyMap(),
        ): MechTierGate {
            val kept = LinkedHashMap<String, MechanicTier>()
            val dropped = LinkedHashMap<String, MechanicTier>()
            overrides.forEach { (id, tier) ->
                if (defaults.containsKey(id)) kept[id] = tier else dropped[id] = tier
            }
            return MechTierGate(LinkedHashMap(defaults), kept, dropped)
        }

        /** 从 [catalog] 取缺省档（注册序即表序）。 */
        fun fromCatalog(
            catalog: MechanicCatalog,
            overrides: Map<String, MechanicTier> = emptyMap(),
        ): MechTierGate = of(catalog.entries.associate { it.id to it.defaultTier }, overrides)

        /** 空闸：任何 id 都是 `NONE`（装配未接时的等价物）。 */
        val EMPTY: MechTierGate = MechTierGate(emptyMap(), emptyMap(), emptyMap())
    }
}
