package com.eratw.port.modapi

/**
 * HIMERA 计划的框架身份（品牌面的唯一来源）。
 *
 * ## 三条规矩
 *
 * - 品牌是**壳**：改名不动公开包名、不动 [ModApi.VERSION]、不动存档与市场字段。
 *   包名一旦跟着品牌走，一次改名就是一次断代，第三方 mod 全部要重编。
 * - 版本号**只有一个**：这里不另立 `FRAMEWORK_VERSION`，直接引用 [ModApi.VERSION]。
 *   两个版本号并存的那天，就是「到底哪个才算兼容」扯不清的那天。
 * - 展示文案（设置页「关于」、mod 导入页标识）从这三个常量取，**不要**在 UI 里再抄一遍字面量。
 */
object HimeraFramework {

    /** 框架名（英文，唯一写法）。 */
    const val NAME: String = "Himera Mod Framework"

    /** 一句话说明（英文）：家族扩展框架，不是通用 mod 加载器。 */
    const val TAGLINE_EN: String = "Eisei Hime Family Expansion Framework for EraTW"

    /** 一句话说明（中文）：与 [TAGLINE_EN] 同指，不得各自发挥。 */
    const val TAGLINE_ZH: String = "永世娘Mod框架 — EraTW 家族扩展 Mod 框架"

    /**
     * 框架版本 = 内核 API 版本。
     *
     * 引用而不是复制：`ModApi.VERSION` 递增时这里自动跟随，不存在「框架 2.0 / API 29」这种对不上的读数。
     */
    val VERSION: Int
        get() = ModApi.VERSION

    /** 计划名（波次与文档里用；不是产品名，别往 UI 上放）。 */
    const val PROGRAM: String = "HIMERA"
}
