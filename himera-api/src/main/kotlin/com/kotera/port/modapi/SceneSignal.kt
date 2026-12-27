package com.kotera.port.modapi

/**
 * 切场景显式信号端口（ASYNC-B2，作者面 v31）。
 *
 * ## 调用方是谁
 *
 * 由 **Mod（Kotlin facade）** 在确认「同一局内换地图 / 换场景真正完成」的那一刻调用**一次**
 * [notifySceneChanged]。典型时机：Mod 自己的传送 / 地图切换流程走完、新地图的实体与背景已就位
 * 之后。引擎**不做任何语料推断**，也不替 Mod 判断切换是否完成——扳机只由 Mod 或剧本
 * （CALLSHARP `SCENECHANGED`）显式扣一次。
 *
 * ## 线程口径
 *
 * VM 线程或任意线程调用都安全：实现只写一个 `@Volatile` 布尔标志，**不重建会话、不直接改代际、
 * 不触碰语句执行栈**；真正的回调在 VM 线程下一条语句执行前的语句边界统一发生。Mod 若在后台
 * 线程确认切换完成，可直接调用，无需自行切回 VM 线程。
 *
 * ## 幂等性
 *
 * 同一语句边界之前重复调用会被合并为一次：标志是布尔量，重复置位不累积；下一条语句执行前
 * 标志被一次性取走并回调宿主。多次**真实切换**各自落在不同语句边界时，分别触发一次。
 *
 * ## 为什么引擎不做语料自动推断（ASYNC-B2 结论）
 *
 * 对复刻目标语料（3818 个 ERB）的取证表明，不存在可靠的单一语料信号：
 *
 * - `BGIMAGE` / `CLEARBGIMAGE` / `SETBGIMAGE` / `REMOVEBGIMAGE` 指令族在全部 ERB **零命中**，
 *   背景切换指令不能作为切场景扳机；
 * - `現在位置` 是**逐角色 CFLAG**（`CFLAG:MASTER:現在位置` 真赋值约 160 处），写入点混杂
 *   工作开始 / 结束、睡眠起床、约会、宴会、DLC 地图重映射、踢出等非切场景传送，
 *   `MAIN_MAP` 仅地区号且含调试测试与存档恢复写入，均非可靠单一信号；
 * - `@CHARA_MOVEMENT` 是时间推进时遍历全部角色的 **simulation tick**（MOVEMENT.ERB 的 FOR 循环
 *   调十余个 NPC 例程），`@MOVEMENT共通処理` / `@強制移動` / `@同行処理` 多为 NPC 洗澡 / 清理 /
 *   跟随，不是「玩家地图移动完成」事件。
 *
 * 因此本端口只承接显式调用，引擎侧不读取任何语料变量名、不内置自动检测器。
 *
 * ## per-character tick 相位（REQ-6，v34 取证结论）
 *
 * 上面说的「`@CHARA_MOVEMENT` 是 simulation tick」再精确一层：真语料 261116
 * `MOVEMENTS/MOVEMENT.ERB:22-33` / `:42-66` / `:70-…` 有**三个** `FOR LOCAL, 1, CHARANUM`
 * 循环，每个循环里都调 `MOVEMENT共通処理(LOCAL)`（工作信息更新、被赶出、强制移动、起床就寝
 * 等，分别在不同 FOR 段）。[HookApi] 的 PREFIX 挂 `MOVEMENT共通処理` 即得 per-character 相位：
 * `HookContext.args[0]` 就是**瞬时 charIndex**，顺序与 FOR 逐项一致（1..CHARANUM-1），
 * 且正好在移动决策之前——这就是「在角色移动前写引力点/停留率输入」要的挂点。
 *
 * 因此本面**不新增** per-character 回调 API：现成 hook 相位零漂移、不重复造第二套派发。
 * 需要「一天一次」而非「每角色一次」时用 [MilestoneApi.onDaily]；需要切场景信号时用本面。
 * 注意：charIndex 是瞬时行号，禁止持久化（沿用 [RosterProjectionApi] 纪律）。
 *
 * 装配状态：宿主在 `onLoad` 之前注入实现；**未注入时 [ModContext.sceneSignal] 是显式
 * fail-closed 桩**（抛 [UnsupportedOperationException]，不返回静默 no-op）。
 */
interface SceneSignal {
    /**
     * 显式扣一次切场景扳机。只置位、不阻塞、不抛业务异常；同一边界前重复调用合并为一次。
     */
    fun notifySceneChanged()
}
