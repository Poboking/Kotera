package com.eratw.port.core.world.economy

import java.util.EnumMap

/**
 * 三账种类：金钱、素材、声望。
 *
 * 三账均为非负 Long：支出统一走 [EconomyLedgers.spend] 的 fail-closed 路径，
 * 不允许直接写负数，避免余额被静默扣成负的超支状态。
 */
enum class EconomyAccount {
    MONEY,
    MATERIAL,
    REPUTATION,
}

/**
 * 一笔流水。[delta] 为正表示入账、为负表示出账；[reason] 是取证标签（日志面，非玩家可见文案）。
 */
data class EconomyEntry(
    val day: Int,
    val account: EconomyAccount,
    val delta: Long,
    val reason: String,
)

/**
 * 钱 / 素材 / 声望三账账本（HIMERA-W2 G2 economy）。
 *
 * 纯 JVM、无静态可变状态，所有余额挂在实例上。账本只负责记账与复算；
 * 据点日结在 [StrongholdBook]，解锁花费在 [UnlockTree]，三者互不依赖对方实现细节。
 *
 * 收支可复算：[recomputeBalance] 从初始余额逐笔重放流水，结果必须与 [balance] 一致，
 * 测试据此钉死「余额 = 初始余额 + 流水代数和」。
 */
class EconomyLedgers(
    initial: Map<EconomyAccount, Long> = emptyMap(),
) {
    private val initialBalances: Map<EconomyAccount, Long> =
        EconomyAccount.entries.associateWith { 0L } + initial

    private val balances: MutableMap<EconomyAccount, Long> =
        EnumMap<EconomyAccount, Long>(EconomyAccount::class.java).apply {
            EconomyAccount.entries.forEach { put(it, initialBalances[it] ?: 0L) }
        }

    private val entries: MutableList<EconomyEntry> = mutableListOf()

    init {
        initial.forEach { (account, value) ->
            require(value >= 0L) { "初始余额不得为负：$account=$value" }
        }
    }

    /** 读某账当前余额；未出现过的账种按 0 处理。 */
    fun balance(account: EconomyAccount): Long = balances[account] ?: 0L

    /** 入账；[amount] 必须为正（扣款请走 [spend]）。返回入账后余额。 */
    fun add(account: EconomyAccount, amount: Long, day: Int, reason: String): Long {
        require(amount > 0L) { "入账金额必须为正：$account=$amount" }
        require(reason.isNotEmpty()) { "流水原因不能为空" }
        val next = balance(account) + amount
        balances[account] = next
        entries.add(EconomyEntry(day, account, amount, reason))
        return next
    }

    /**
     * 出账：余额不足时 fail-closed 返回 false，且不写任何流水、不动余额；
     * 成功则扣减并记一笔负向流水，返回 true。
     */
    fun spend(account: EconomyAccount, amount: Long, day: Int, reason: String): Boolean {
        require(amount > 0L) { "出账金额必须为正：$account=$amount" }
        require(reason.isNotEmpty()) { "流水原因不能为空" }
        if (balance(account) < amount) return false
        val next = balance(account) - amount
        balances[account] = next
        entries.add(EconomyEntry(day, account, -amount, reason))
        return true
    }

    /** 流水只读快照（按入账顺序）。用 toMutableList 避免单元素时 toList 返回不可变单例。 */
    fun entries(): List<EconomyEntry> = entries.toMutableList()

    /** 三账余额快照。 */
    fun snapshot(): Map<EconomyAccount, Long> =
        EconomyAccount.entries.associateWith { balance(it) }

    /** 从初始余额重放全部流水复算余额（收支可复算判据）。 */
    fun recomputeBalance(account: EconomyAccount): Long {
        var total = initialBalances[account] ?: 0L
        for (entry in entries) {
            if (entry.account == account) total += entry.delta
        }
        return total
    }
}
