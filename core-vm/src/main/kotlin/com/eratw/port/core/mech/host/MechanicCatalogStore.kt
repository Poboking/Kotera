package com.eratw.port.core.mech.host

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicCatalog
import com.eratw.port.core.mech.MechanicTier

/**
 * 注册表 + 装配口（契约 `CONTRACT-HIMERA-W2` 的 §3-M0）：catalog、档位覆盖、宿主构造三件事
 * 收在一处，W2.5 的接线只需拿一个实例。
 *
 * ## 为什么要有这一层
 *
 * W2 的 14 个机制分散在 14 个包里，谁都可以 `MechanicCatalog.of(...)` 拼一份自己的清单 ——
 * 那就没人说得清「玩家实际跑的是哪 14 个」。本类把「清单」与「玩家改过的档位」绑定成一个
 * 可持久化的对象：档位覆盖能落成一段 UTF-8 文本（[encodeTiers] / [applyTiers]），
 * 读回来时**未知 id 与坏行一律丢弃并计数**（[lastSkippedTierLines]），不静默、不抛。
 *
 * ## 图省事的另一面：host 是快照
 *
 * [newHost] 拿的是**当时**的档位快照；[setTier] 之后必须重建 host 才生效。这是有意的 ——
 * 会话中改档位属于 W2.5 的设置页面板，热改会引入「半数机制已换档」的不一致态。
 */
class MechanicCatalogStore(
    /** 机制清单（注册序 = 分发序）。 */
    val catalog: MechanicCatalog = MechanicCatalog.EMPTY,
    initialOverrides: Map<String, MechanicTier> = emptyMap(),
) {
    private var overrideMap: Map<String, MechanicTier> = LinkedHashMap()

    /** 最近一次 [applyTiers] 丢弃的行数（坏行 + 未知 id），供设置页/取证面读。 */
    var lastSkippedTierLines: Int = 0
        private set

    init {
        overrideMap = filterKnownTiers(initialOverrides, catalog)
    }

    /** 按注册序的机制 id。 */
    val ids: List<String> get() = catalog.entries.map { it.id }

    /** 按 id 取机制；未知 = null。 */
    fun mechanic(id: String): Mechanic? = catalog.byId(id)

    /** 文案表键（三语），未知 id = null（设置页据此跳过孤儿项）。 */
    fun displayKeyOf(id: String): String? = catalog.byId(id)?.displayKey

    /** catalog 缺省档；未知 id = null。 */
    fun defaultTierOf(id: String): MechanicTier? = catalog.byId(id)?.defaultTier

    /** 生效档位（覆盖 > 缺省 > NONE）。 */
    fun tierOf(id: String): MechanicTier = overrideMap[id] ?: defaultTierOf(id) ?: MechanicTier.NONE

    /**
     * 改一项档位。
     *
     * @return true = 真的改了；false = id 不在 catalog、或档位没变（都不算失败，但要能区分
     * 「点了没反应」与「点错了」）。
     */
    fun setTier(id: String, tier: MechanicTier): Boolean {
        val changed = catalog.byId(id) != null && tierOf(id) != tier
        if (changed) overrideMap = LinkedHashMap(overrideMap).also { it[id] = tier }
        return changed
    }

    /** 撤掉覆盖，回到 catalog 缺省档。 */
    fun resetTier(id: String): Boolean {
        if (!overrideMap.containsKey(id)) return false
        overrideMap = LinkedHashMap(overrideMap).also { it.remove(id) }
        return true
    }

    /** 按注册序的全量快照。 */
    val snapshot: Map<String, MechanicTier> get() = ids.associateWith { tierOf(it) }

    /** 当前生效的覆盖项（只含 catalog 内 id，按写入序）。 */
    val overrides: Map<String, MechanicTier> get() = LinkedHashMap(overrideMap)

    /** 档位闸快照（不可变，可安全交给 host）。 */
    val gate: MechTierGate get() = MechTierGate.fromCatalog(catalog, overrideMap)

    /**
     * 构造宿主。
     *
     * @param ctxFactory 上下文工厂（装配侧提供；见 [DefaultMechContextFactory]）。
     * @param clock 会话时钟（缺省新建；引擎接线时传自己的）。
     */
    fun newHost(
        ctxFactory: MechContextFactory,
        clock: MechClock = MechClock(),
        sidecar: MechSaveSidecar = MechSaveSidecar(),
    ): MechanicHost = MechanicHost(catalog, gate, ctxFactory, clock, sidecar)

    /**
     * 档位设置编码成文本（UTF-8）。
     *
     * 形状：首行 `HMRTIER1`，其后每行 `id<TAB>TIER`，**只写覆盖项**（缺省档不进文本，
     * 这样 catalog 换缺省值时玩家没动过的机制会跟着变）。
     */
    fun encodeTiers(): ByteArray {
        val builder = StringBuilder(TIER_HEADER).append('\n')
        overrideMap.forEach { (id, tier) -> builder.append(id).append('\t').append(tier.name).append('\n') }
        return builder.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * 应用 [encodeTiers] 的文本。
     *
     * 坏行（列数不对 / 档位名不认识）与未知 id 一律跳过并计入 [lastSkippedTierLines]；
     * 头行缺失或版本不认识时整份不生效（返回 0 且不动现有覆盖）——设置文件坏了不该把
     * 玩家已经调好的档位清空。
     *
     * @return 真正生效的行数。
     */
    fun applyTiers(bytes: ByteArray): Int {
        val lines = String(bytes, Charsets.UTF_8).lineSequence().toList()
        if (lines.isEmpty() || lines.first().trim() != TIER_HEADER) {
            lastSkippedTierLines = lines.size
            return 0
        }
        var applied = 0
        var skipped = 0
        val next = LinkedHashMap(overrideMap)
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val parsed = parseTierLine(line)
            if (parsed != null && catalog.byId(parsed.first) != null) {
                next[parsed.first] = parsed.second
                applied++
            } else {
                skipped++
            }
        }
        overrideMap = next
        lastSkippedTierLines = skipped
        return applied
    }

    private companion object {
        const val TIER_HEADER = "HMRTIER1"
    }
}

/** 丢弃 catalog 里不存在的 id（构造期一次性过滤，避免幽灵覆盖）。 */
private fun filterKnownTiers(
    source: Map<String, MechanicTier>,
    catalog: MechanicCatalog,
): Map<String, MechanicTier> {
    val known = catalog.entries.mapTo(HashSet(catalog.entries.size)) { it.id }
    val kept = LinkedHashMap<String, MechanicTier>()
    source.forEach { (id, tier) -> if (known.contains(id)) kept[id] = tier }
    return kept
}

/** 解析一行 `id<TAB>TIER`；列数不对 / 空 id / 未知档位名都返回 null（交给调用方计数）。 */
private fun parseTierLine(line: String): Pair<String, MechanicTier>? {
    val parts = line.split('\t')
    if (parts.size != 2) return null
    val id = parts[0].trim()
    val tier = MechanicTier.entries.firstOrNull { it.name == parts[1].trim() }
    return if (id.isEmpty() || tier == null) null else id to tier
}
