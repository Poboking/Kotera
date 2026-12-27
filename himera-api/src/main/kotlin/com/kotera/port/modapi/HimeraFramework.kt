package com.kotera.port.modapi

/**
 * 引擎侧 Mod 框架的身份面（品牌字符串的唯一来源）。
 *
 * ## 说明
 *
 * 本对象描述的是引擎级 mod 机制：装载、生命周期、能力位、声明面、派发面，
 * 服务所有业务 mod。
 *
 * ## 三条规矩（沿用 HIMERA-W1 的 ABI 分家裁定）
 *
 * - 品牌是**壳**：改名不动公开包名、不动 [ModApi.VERSION]、不动存档与市场字段。
 *   包名一旦跟着品牌走，一次改名就是一次断代，第三方 mod 全部要重编。
 * - 版本号**只有一个**：这里不另立 `FRAMEWORK_VERSION`，直接引用 [ModApi.VERSION]。
 *   两个版本号并存的那天，就是「到底哪个才算兼容」扯不清的那天。
 * - 展示文案（设置页「关于」、mod 导入页标识）从这三个常量取，**不要**在 UI 里再抄一遍字面量。
 */
object HimeraFramework {

    /** 框架名（英文，唯一写法）：引擎级，与任何具体玩法包无关。 */
    const val NAME: String = "EraTW Mod Framework"

    /** 一句话说明（英文）：引擎级 mod 机制，不是某个玩法包。 */
    const val TAGLINE_EN: String = "Engine-level mod framework for the EraTW Android port"

    /** 一句话说明（中文）：与 [TAGLINE_EN] 同指，不得各自发挥。 */
    const val TAGLINE_ZH: String = "EraTW 引擎级 Mod 框架 — 所有玩法包共用的装载与能力机制"

    /**
     * 框架版本 = 内核 API 版本。
     *
     * 引用而不是复制：`ModApi.VERSION` 递增时这里自动跟随，不存在「框架 2.0 / API 29」这种对不上的读数。
     */
    val VERSION: Int
        get() = ModApi.VERSION

    /** 计划名（波次与文档里用；不是产品名，别往 UI 上放）。 */
    const val PROGRAM: String = "KOTERA"
}

/**
 * 历史别名（v31 及更早的作者面身份对象），仅为二进制兼容保留。
 * 取值转发到 [HimeraFramework]，不再演进。
 */
@Deprecated(
    message = "compat alias; use HimeraFramework",
    replaceWith = ReplaceWith("HimeraFramework", "com.kotera.port.modapi.HimeraFramework"),
)
object ModFramework {

    const val NAME: String = HimeraFramework.NAME
    const val TAGLINE_EN: String = HimeraFramework.TAGLINE_EN
    const val TAGLINE_ZH: String = HimeraFramework.TAGLINE_ZH
    val VERSION: Int get() = HimeraFramework.VERSION
    const val PROGRAM: String = HimeraFramework.PROGRAM
}