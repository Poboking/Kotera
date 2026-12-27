package com.kotera.port.core.mod

import com.kotera.port.core.host.TextCase

/**
 * 函数 hook 目标键的整键 glob 语法与匹配器（HOOKGLOB1 波次 L1）。
 *
 * 语义口径 = `docs/CONTRACT-HOOKGLOB1.md` 第 1 节：
 * - 先 [canonical]（trim + ROOT 大写）再判定通配；
 * - 星号 = 任意长度（含 0）的 UTF-16 code unit 序列，问号 = 恰好一个 UTF-16 code unit；
 * - 连续多个星号等价于单个星号；
 * - 不含通配符 = 精确键，走相等比较，与加通配前的既有语义逐位一致；
 * - 其余字符（方括号、花括号、反斜杠、点、加号、脱字符、美元符、竖线、圆括号）一律按**字面量**
 *   处理，不解析、不转义、不报错。因此本文件**不使用正则**：正则元字符不会被误解析；
 * - 匹配为手写贪心 + 星号回溯（记忆上一个星号之后的 selector 游标与它已吃到的 key 长度下界），
 *   不走递归，任意长键都不爆栈。
 *
 * 本类只做纯语法与匹配，不依赖 hook 声明模型、槽表与诊断面：命中数校验、排序、冲突判定、
 * 失败文案都归 HookTargetExpansion。无静态可变全局，线程安全。
 */
object HookTargetSelector {

    /** 星号通配符：任意长度（含 0）的 code unit 序列。 */
    private const val STAR: Char = '*'

    /** 问号通配符：恰好一个 UTF-16 code unit。 */
    private const val QUESTION: Char = '?'

    /**
     * 目标键归一：`trim()` 后经 [TextCase.upper] 做 ROOT 大写。
     *
     * 与 `HookDeclaration.normalizedTargetKey()` 同一口径；selector 与 universe 两侧都走这里。
     */
    fun canonical(key: String): String = TextCase.upper(key.trim())

    /**
     * [canonicalKey] 是否含通配符（星号或问号）。
     *
     * 入参须已 [canonical]（小写的通配判定没有意义：其余字符全按字面量）。
     */
    fun hasWildcard(canonicalKey: String): Boolean =
        canonicalKey.indexOf(STAR) >= 0 || canonicalKey.indexOf(QUESTION) >= 0

    /**
     * 声明期语法校验：归一后为空即抛 [IllegalArgumentException]（两类都是装配期失败）。
     *
     * 通配符以外的字符全是字面量，**不做**任何合法性拒绝：方括号、反斜杠、加号等都不报错，
     * 也不会被当成转义或字符类。
     */
    fun validate(selector: String) {
        require(canonical(selector).isNotEmpty()) { "hook 目标选择器不能为空" }
    }

    /**
     * 整键匹配：两侧先 [canonical]；selector 不含通配符时等价于相等比较
     * （`foo` 命中 `FOO`，不命中 `FOOBAR`）。
     *
     * 单次匹配为线性量级的两指针扫描（星号回溯只回退到最近一个星号之后）。
     */
    fun matches(selector: String, key: String): Boolean {
        val pattern = canonical(selector)
        val target = canonical(key)
        if (!hasWildcard(pattern)) return pattern == target
        return globMatches(pattern, target)
    }

    /**
     * 通配符之前的字面前缀（已 [canonical]）。
     *
     * 无通配符 = 整串；selector 以通配符开头 = 空串。供展开器做 universe 候选剪枝与
     * 「零命中」诊断使用。
     */
    fun literalPrefix(selector: String): String {
        val pattern = canonical(selector)
        val head = pattern.indexOfFirst { it == STAR || it == QUESTION }
        return if (head < 0) pattern else pattern.substring(0, head)
    }

    /**
     * 「零命中」诊断候选：按与 [literalPrefix] 的公共前缀长度降序取前 [limit] 个 canonical 键，
     * 同长度按字典序；前缀为空时退化为字典序前 [limit] 个。
     *
     * 返回的是 **canonical 键**（可直接进诊断文案）。universe 侧先 [canonical] 归一再算，
     * 归一后重复的键只出现一次；[limit] 非正数返回空表。
     */
    fun suggest(selector: String, universe: Collection<String>, limit: Int = 3): List<String> {
        if (limit <= 0) return emptyList()
        val prefix = literalPrefix(selector)
        val keys: Set<String> = universe.mapTo(LinkedHashSet()) { canonical(it) }
        return if (prefix.isEmpty()) {
            keys.sorted().take(limit)
        } else {
            keys.sortedWith(
                compareByDescending<String> { commonPrefixLength(prefix, it) }.thenBy { it },
            ).take(limit)
        }
    }

    /**
     * 经典 glob 匹配：贪心前进，不匹配时把最近一个星号的展开长度加一后重试。
     *
     * [starAt] = 最近一个星号之后（连续星号已折叠）的 pattern 游标，[resumeFrom] = 该星号当前
     * 已吃到的 key 长度下界；回溯只把 [resumeFrom] 递增，故指针不会回退到更早的星号重扫。
     *
     * 分支顺序有语义约束：星号必须排在字面相等之前。selector 里的星号永远是通配符，
     * key 里的星号只能是字面量；若先判相等，pattern 游标处的星号会被 key 里的星号「相等」吃掉，
     * 既漏记 [starAt]，又让后续回溯失效（A* 对 A*Z 会错判不命中）。
     */
    private fun globMatches(selector: String, key: String): Boolean {
        var patternAt = 0
        var keyAt = 0
        var starAt = -1
        var resumeFrom = 0
        while (keyAt < key.length) {
            when {
                patternAt < selector.length && selector[patternAt] == STAR -> {
                    while (patternAt < selector.length && selector[patternAt] == STAR) patternAt++
                    starAt = patternAt
                    resumeFrom = keyAt
                }
                patternAt < selector.length &&
                    (selector[patternAt] == QUESTION || selector[patternAt] == key[keyAt]) -> {
                    patternAt++
                    keyAt++
                }
                starAt >= 0 -> {
                    resumeFrom++
                    keyAt = resumeFrom
                    patternAt = starAt
                }
                else -> return false
            }
        }
        while (patternAt < selector.length && selector[patternAt] == STAR) patternAt++
        return patternAt == selector.length
    }

    /** 两个串的公共前缀长度（按 UTF-16 code unit 逐一比）。 */
    private fun commonPrefixLength(prefix: String, key: String): Int {
        val max = minOf(prefix.length, key.length)
        var i = 0
        while (i < max && prefix[i] == key[i]) i++
        return i
    }
}
