package com.kotera.port.core.mod

/**
 * 装配期 hook 声明错误（HOOKGLOB1 波次，CONTRACT-HOOKGLOB1 S8/S9）。
 *
 * 触发点全部在**装配期**——VM 启动前、mod install 之前，声明已冻结、槽表尚未定型：
 * selector 展开失败（缺函数键宇宙、命中数为 0 或超上限）、精确键误用 selector 专用字段
 * （`minMatches` / `allowEmpty`）、同包内两条声明展开到同一 `(函数键, 相位)`。
 * 任一条件成立即**启动失败**，不做部分注册、不做静默截断、不退化成「没有 hook」。
 *
 * 继承 [IllegalArgumentException] 是契约要求（S8）：装配链与作者面既有的声明校验都按
 * `IllegalArgumentException` 兜底，统一成同一个可捕获类型，避免壳层再分一档。
 *
 * 消息面必须点名：包 id、原声明目标（selector 原文或精确键）、相位、失败原因，并给
 * 可操作提示（零命中时附至多 3 个「最长字面前缀相近」的候选键）。
 *
 * @param message 已组装好的装配期失败文案（含包 / 目标 / 相位 / 原因 / 提示）
 * @param cause 触发本异常的底层异常（如目标键语法校验失败），无则 null
 */
class HookDeclarationException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)
