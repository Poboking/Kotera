package com.kotera.port.core.mod

/**
 * COM 派发触发器（FAMILY-READY M4 COM 级 witness 缝，批次 3）：函数派发漏斗上的只读观察点。
 *
 * ## 语义
 *
 * 引擎在**每次按名派发**（[FunctionHookWiring.dispatchCall] 漏斗）里、路由查表 / hook 槽 /
 * 原函数**之前**询问本触发器：`matches(key)` 命中 = 玩家刚发起一次互动（语料里就是
 * `@USERCOM` 指令主入口），随后调一次 `onComDispatch(key)`。触发器只许做**只读观察 +
 * 把证据送进交互管线**；不得改游戏状态（改状态走 RuntimeScheduler 排队，§18.5 与
 * interaction handler 同口径）。
 *
 * ## 为什么键集归触发器、不归引擎
 *
 * 「哪些函数 = 一次互动发起」是**装配/语料策略**（本次 = `USERCOM`；未来可加 `COMF*` 细粒度），
 * 引擎侧只留「非空 → matches → 回调」的通用转发，不硬编码任何业务函数名（铁律 11：领域
 * 语义收敛在拥有它的层）。关态（未安装触发器）= 派发路径只多一次空判，逐字节零漂移。
 *
 * ## 失败隔离
 *
 * [onComDispatch] 抛异常由 [FunctionHookWiring] 捕获记 WARN（`[com-trigger][WARN]`），
 * **不打断**当前调用链——玩家指令照常执行。
 */
interface ComDispatchTrigger {

    /** 本次派发的函数键（调用点原样）是否算一次互动发起。热路径：禁重活，建议 O(1) 集合判断。 */
    fun matches(functionKey: String): Boolean

    /** 命中后的只读观察回调（VM 线程；禁阻塞 IO/长计算）。 */
    fun onComDispatch(functionKey: String)
}
