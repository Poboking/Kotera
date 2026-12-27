package com.kotera.port.core.debug

import com.kotera.port.modapi.ModValue

/**
 * Kojo 口上派发的**只读观察口**（DEBUG-API v1 的 P2 第 9 项）。
 *
 * ## 为什么只读、且只有一处
 *
 * 口上路由的裁决权归 `KojoRouteRegistry`（谁来讲这一段），hook 的裁决权归
 * `FunctionHookWiring`（对讲述做什么）。调试器想回答的是「玩家点这一下，最后是谁讲的」，
 * 而不是「让调试器改这一段的讲法」。所以本口**只能看**：参数是拷贝，返回值不回灌，
 * 实现抛错一律吞掉（观测口故障不许掐玩家指令，与 COM 触发器同一条隔离纪律）。
 *
 * 唯一出口 = `FunctionHookWiring.dispatchCall`（三类调用点共用的裁决面），因此一条
 * `_CALL` 只可能产生一条事件，不会因为嵌套通道重复计数。
 *
 * ## 与需求单字面签名（`onDispatch(ctx: KojoRouteContext)`）的偏差
 *
 * `KojoRouteContext`（himera-api 的 `com.kotera.port.modapi`）是**裁决输入**而不是派发结果：
 * 它只有 `functionKey` / `charaNo` / `args` / `packageId` 四个字段，且在
 * `KojoRouteRegistry` 里**命中接管之后**才被构造（`packageId` 才有值）。照字面用它，
 * 观察口就只能看见「已被接管」的那一档 —— 旁路 / 让位 / hook 三条去向（恰恰是排查
 * 「为什么没接管」要看的那三条）全部看不见，也拿不到最终返回值。故这里用等价的只读
 * 值类型 [KojoDispatchEvent] 承载「键 + 双桶实参 + 返回通道 + 去向 + 返回值」。
 */
fun interface KojoDispatchObserver {
    fun onDispatch(event: KojoDispatchEvent)
}

/** 一次口上派发的去向（宿主 UI 用它画「本回合这条 CALL 由谁负责」）。 */
enum class KojoDispatchOutcome {
    /** 该键没有任何 mod 接线（路由/hook/COM 触发器全空）⇒ 直接原函数。 */
    BYPASS,

    /** 路由接管（`KojoRouteDecision.TakeOver`）：原函数与 hook 链都被跳过。 */
    TAKE_OVER,

    /** 路由让位 / 无接管，且没有该键的 hook ⇒ 原函数。 */
    ORIGINAL,

    /** hook 链处理完（可能返回替换值，也可能放行到原函数）。 */
    HOOK,
}

/**
 * 一次派发的现场（**拷贝**：`intArgs`/`strArgs` 与引擎侧数组不共享）。
 *
 * [key] 是调用时的原样键（未归一）；[strRet] = 调用位期望的返回通道（true = 字符串）；
 * [ret] 是本次派发实际交回调用位的值（投影后口径），BYPASS/ORIGINAL/HOOK 都可能为
 * `null`（原函数无返回值）；[charaNo] = 键里解析出的角色号（`M_KOJO…_K<n>…`，非口上键为 null）。
 */
data class KojoDispatchEvent(
    val key: String,
    val intArgs: LongArray,
    val strArgs: Array<String>,
    val strRet: Boolean,
    val outcome: KojoDispatchOutcome,
    val ret: ModValue?,
    val charaNo: Int? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KojoDispatchEvent) return false
        return key == other.key &&
            strRet == other.strRet &&
            outcome == other.outcome &&
            ret == other.ret &&
            charaNo == other.charaNo &&
            intArgs.contentEquals(other.intArgs) &&
            strArgs.contentEquals(other.strArgs)
    }

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + intArgs.contentHashCode()
        result = 31 * result + strArgs.contentHashCode()
        result = 31 * result + strRet.hashCode()
        result = 31 * result + outcome.hashCode()
        result = 31 * result + (ret?.hashCode() ?: 0)
        result = 31 * result + (charaNo?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "KojoDispatchEvent(key=$key, intArgs=${intArgs.toList()}, strArgs=${strArgs.toList()}, " +
            "strRet=$strRet, outcome=$outcome, ret=$ret, charaNo=$charaNo)"
}
