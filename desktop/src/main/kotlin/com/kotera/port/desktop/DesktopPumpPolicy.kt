package com.kotera.port.desktop

/**
 * 桌面帧泵的收摊判定（[DesktopHost] 每帧问一次）。
 *
 * 抽成纯函数是为了把「窗口已关 / 宽限到点 / 自动推进 / 交互游玩 / 就位停 / VM 终局」
 * 这组优先级从线程循环里独立出来做真值表验证：交互游玩档停在输入等待只是等玩家，
 * 窗口存活期间不构成退出条件（对应原版 WinForms 宿主以 `Application.Run(mainWindow)`
 * 保持消息循环，`Program.cs:193`）。
 *
 * @param windowClosed 窗口已关闭（用户点 X 或等价关窗事件）
 * @param graceExpired pump 宽限到点（防挂死兜底，交互档同样适用）
 * @param autoAdvanced 本帧已消耗一次自动推进额度（补回车）
 * @param interactive 交互游玩档（有窗且非截图）
 * @param terminalReached VM 已终局
 * @param atIdleStop 帧泵判定「就位且该收摊」（无人值守档语义）
 * @param screenshot 截图/参考验收档（落盘路径非 null）
 */
internal fun pumpShouldStop(
    windowClosed: Boolean,
    graceExpired: Boolean,
    autoAdvanced: Boolean,
    interactive: Boolean,
    terminalReached: Boolean,
    atIdleStop: Boolean,
    screenshot: Boolean,
): Boolean = when {
    // 关窗先判：用户意图是结束本轮，不等下一个节拍。
    windowClosed -> true
    // 时间上限先判：它存在的意义就是「无论如何都要退出去」。
    graceExpired -> true
    autoAdvanced -> false
    // 交互档：就位=等玩家操作，窗口存活期间继续泵；只有 VM 终局或关窗/时限才收。
    interactive -> terminalReached
    // 没有可交互窗口（无人值守/截图档）⇒ 没人能「关窗」，就位即收。
    atIdleStop -> true
    // 脚本终局即走。
    else -> !screenshot && terminalReached
}
