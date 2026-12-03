package com.eratw.port.core.world.economy

import java.math.BigInteger

/**
 * 据点日结定义（表驱动的一行）。
 *
 * 三个 base 分别是该据点每日的钱 / 素材 / 声望基础产出（未乘加成）。
 * 加成因子（派驻员工、关系）由 [StrongholdBook.setBonus] 聚合注入，
 * 本数据类不持有任何角色引用。
 */
data class StrongholdDef(
    val id: String,
    val baseMoney: Long,
    val baseMaterial: Long,
    val baseReputation: Long,
) {
    init {
        require(id.isNotBlank()) { "据点 id 不能为空" }
        require(baseMoney >= 0L && baseMaterial >= 0L && baseReputation >= 0L) {
            "据点基础产出不得为负：$id"
        }
    }
}

/** 单个据点一日的实际产出（已乘加成、已写入账本）。 */
data class StrongholdYield(
    val strongholdId: String,
    val money: Long,
    val material: Long,
    val reputation: Long,
)

/**
 * 据点账本：表驱动日结，每个据点 O(1)。
 *
 * 产出公式（整数基点，1000bp = 1.000，向下取整，保证跨设备逐值一致）：
 * `yield = base * staffBonusBp * relationBonusBp / 1_000_000`。
 *
 * 复杂度纪律：[settleDay] 只遍历据点定义表（S 个据点），每个据点做常数次乘除与入账，
 * **不遍历全角色**。员工加成与关系加成由上层（派驻 / 关系模块，W2.5 装配）在派驻或关系
 * 变化时聚合为两个整数因子注入；日结路径上没有任何角色集合访问，故单据点 O(1)。
 *
 * 纯 JVM、无静态可变状态；乘法走 [BigInteger] 防 Long 溢出。
 */
class StrongholdBook(defs: List<StrongholdDef>) {
    private val defsById: Map<String, StrongholdDef>
    private val staffBonusBp: MutableMap<String, Int> = LinkedHashMap()
    private val relationBonusBp: MutableMap<String, Int> = LinkedHashMap()

    init {
        val seen = HashSet<String>()
        defs.forEach { def ->
            require(seen.add(def.id)) { "据点 id 重复：${def.id}" }
        }
        defsById = defs.associateBy { it.id }
        defs.forEach {
            staffBonusBp[it.id] = DEFAULT_BONUS_BP
            relationBonusBp[it.id] = DEFAULT_BONUS_BP
        }
    }

    /** 据点当前员工加成基点（缺省 1000 = 无加成）。 */
    fun staffBonusBp(strongholdId: String): Int =
        staffBonusBp[strongholdId] ?: throw unknownStronghold(strongholdId)

    /** 据点当前关系加成基点（缺省 1000 = 无加成）。 */
    fun relationBonusBp(strongholdId: String): Int =
        relationBonusBp[strongholdId] ?: throw unknownStronghold(strongholdId)

    /**
     * 注入据点的聚合加成因子（基点，非负）。未知据点 fail-closed 抛异常。
     * 因子由上层聚合，本类不自行遍历角色。
     */
    fun setBonus(strongholdId: String, staffBonusBp: Int, relationBonusBp: Int) {
        require(staffBonusBp >= 0 && relationBonusBp >= 0) {
            "加成基点不得为负：$strongholdId staff=$staffBonusBp relation=$relationBonusBp"
        }
        require(defsById.containsKey(strongholdId)) { "未知据点：$strongholdId" }
        this.staffBonusBp[strongholdId] = staffBonusBp
        this.relationBonusBp[strongholdId] = relationBonusBp
    }

    /**
     * 纯函数：单账产出 = base * staffBp * relationBp / 1_000_000（向下取整）。
     * 任一因子为 0 时产出 0；乘法用 BigInteger 防溢出。
     */
    fun yieldOf(base: Long, staffBonusBp: Int, relationBonusBp: Int): Long {
        if (base <= 0L || staffBonusBp <= 0 || relationBonusBp <= 0) return 0L
        return BigInteger.valueOf(base)
            .multiply(BigInteger.valueOf(staffBonusBp.toLong()))
            .multiply(BigInteger.valueOf(relationBonusBp.toLong()))
            .divide(BigInteger.valueOf(BP_DENOMINATOR))
            .toLong()
    }

    /**
     * 日结：按定义表顺序逐据点计算并写入 [ledgers]，返回同序产出报告。
     * 每个据点 O(1)；本方法不遍历角色。
     */
    fun settleDay(day: Int, ledgers: EconomyLedgers): List<StrongholdYield> =
        defsById.values.map { def ->
            val staff = staffBonusBp[def.id] ?: DEFAULT_BONUS_BP
            val relation = relationBonusBp[def.id] ?: DEFAULT_BONUS_BP
            val money = yieldOf(def.baseMoney, staff, relation)
            val material = yieldOf(def.baseMaterial, staff, relation)
            val reputation = yieldOf(def.baseReputation, staff, relation)
            if (money > 0L) {
                ledgers.add(EconomyAccount.MONEY, money, day, "stronghold.day.${def.id}.money")
            }
            if (material > 0L) {
                ledgers.add(EconomyAccount.MATERIAL, material, day, "stronghold.day.${def.id}.material")
            }
            if (reputation > 0L) {
                ledgers.add(EconomyAccount.REPUTATION, reputation, day, "stronghold.day.${def.id}.reputation")
            }
            StrongholdYield(def.id, money, material, reputation)
        }

    private fun unknownStronghold(id: String): IllegalArgumentException =
        IllegalArgumentException("未知据点：$id")

    companion object {
        /** 缺省加成基点：1000bp = 1.000 倍。 */
        const val DEFAULT_BONUS_BP: Int = 1000

        /** 基点分母：1000bp 为 1.0，两因子相乘后除以 1_000_000。 */
        const val BP_DENOMINATOR: Long = 1_000_000L
    }
}
