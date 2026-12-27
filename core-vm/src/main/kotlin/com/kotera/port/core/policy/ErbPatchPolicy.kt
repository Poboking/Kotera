package com.kotera.port.core.policy

/**
 * ERB 整体禁载的**纯路径判定**（2026-12-04 重构：与 NativePlugin 彻底解耦）。
 *
 * ## 机制与配置的关系
 *
 * 本对象只提供机制：给定一张**路径规则表**，判定某个相对 ERB 根的脚本是否被整体排除。
 * 规则有两个来源，由 erbcc 合成后传入（本对象不读文件、不认任何具体补丁）：
 *
 * 1. **账本派生**：`specs/native-plugins.input.yaml` 里 `enabled: false` 的插件，其
 *    `erbPathPrefixes` 由生成器投影成 `NativePluginData.DERIVED_ERB_DISABLE_RULES`，
 *    **恒生效**——插件没启用就必然整体禁载，不依赖任何人记得传参数；
 * 2. **追加清单**：`specs/erb-disable.list`（非插件补丁），仅当 `--erb-disable <file>` 显式给出。
 *
 * 第 1 条是「启用状态只有一个布尔」的落地：改 `enabled` 就同时改了「编不编这个目录」。
 * 追加清单不得覆盖已启用插件拥有的路径（erbcc 在落盘前判红），否则「启用却被另一处禁掉」
 * 会重新变成静默失效。
 *
 * ## 三条通用例外（不是为某个补丁开的特例，是语料完整性约束）
 *
 * 1. **`.ERH` 变量声明头不排除**：ERH 装载先于 ERB、是全局符号面（例如 4.981 的
 *    `DLC/AI对话补丁/AI返回参数.ERH` 被主语料 5 处静态引用），把 ERH 一起删会让全量
 *    编译直接判红。规则统一为「只对 `.ERB` 生效」。
 * 2. **标签定义仍保留为空体函数**：[com.kotera.port.core.frontend.LabelTable] 独立扫全量
 *    ERB 登记 `@` 标签，禁载只发生在切片阶段。被禁脚本的标签仍在函数表里、编译成零语句
 *    空体——目录外的静态 `CALL` 才能解析通过，不会比缺插件报错更糟。
 * 3. **源文件清单仍登记被排除的脚本**：`sourceFiles` / freshness 对账按「磁盘上有什么」
 *    走（同 CMP-64 二进制跳过的「登记但不解析」口径）。禁载的可见性由 manifest 的
 *    `disabled-erb` 段承担（留痕，非门闸），不靠从清单里抹掉文件。
 */
object ErbPatchPolicy {

    /** 路径归一：`\` → `/`，去掉前导 `./` 与 `/`。用于所有判定与留痕。 */
    fun normalize(relPath: String): String =
        relPath.replace('\\', '/').removePrefix("./").trimStart('/')

    /** 只对脚本生效；`.ERH` 变量头一律保留（见类 KDoc 例外 1）。 */
    fun isErbScript(relPath: String): Boolean = normalize(relPath).endsWith(".erb", ignoreCase = true)

    /**
     * 命中该路径的规则；未命中 / 路径是 ERH / 规则表为空 ⇒ null。
     *
     * 规则语法：`/` 分隔、大小写不敏感；以 `/` 结尾 = 目录前缀（**目录边界**，
     * `"DLC/X/"` 不误伤 `"DLC/XY/a.ERB"`）；不以 `/` 结尾 = 精确文件相对路径。
     *
     * @param rules 相对 ERB 根的路径规则表（erbcc `--erb-disable` 清单原文，逐行归一后传入）。
     */
    fun ownerOf(
        relPath: String,
        rules: List<String>,
    ): String? {
        if (rules.isEmpty() || !isErbScript(relPath)) return null
        val rel = normalize(relPath)
        return rules.firstOrNull { raw ->
            val r = normalize(raw)
            if (r.endsWith("/")) rel.startsWith(r, ignoreCase = true)
            else rel.equals(r, ignoreCase = true)
        }
    }

    /** [ownerOf] 的布尔形（编译期切片判定的唯一入口）。 */
    fun isExcluded(
        relPath: String,
        rules: List<String>,
    ): Boolean = ownerOf(relPath, rules) != null
}
