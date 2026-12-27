package com.kotera.port.modgen

import java.nio.file.Path
import kotlin.io.path.readText

/**
 * 从**真源源码文本**现场求值 guard 的常量（构建工具不依赖 `:app`，方向不能倒过来）。
 *
 * ## 为什么要有这个小求值器
 *
 * D4「限额单一真相」（`himera-runtime/.../ModImportLimits.kt`）把两个常量从字面量改成了**引用**：
 *
 * ```
 * ModZipGuard.MAX_TOTAL_BYTES = ModImportLimits.ARCHIVE_TOTAL_BYTES
 * ModZipGuard.BYTES_PER_MIB   = ModImportLimits.BYTES_PER_MIB
 * ```
 *
 * 而 `PackModGuardDualityTest` / `PackModLimitsSentinelTest` 原先只用
 * `const val X = (\d+)L \* …` 这种「纯字面量」正则抽值 —— D4 落地后抽不到，两个闸从那天起
 * 一直红（`:tools:modgen` 不在 `:app` 套件里，没人看见）。改判据形态本身就把「限额从哪来」
 * 钉死成「必须能被求值」，比要求它写回字面量更符合 D4 的单一真相。
 *
 * 支持的形态（只覆盖本仓常量的实际写法，不做完整 Kotlin 解析）：
 * - 数字字面量（可带 `L` 后缀与 `_` 分隔）；
 * - `+` 与 `*`（无括号；本仓常量都是这两种）；
 * - 同文件/跨文件常量引用，含 `ModImportLimits.NAME` 这种带对象前缀的写法；
 * - 行尾 `//` 注释忽略。
 *
 * 判据仍是**数值相等**：解析不出或循环引用直接抛错（闸红），绝不静默取 0。
 */
internal object GuardSourceLimits {

    /** `const val NAME(: Int|Long)? = 表达式` —— 只扫常量定义行。 */
    private val DEF = Regex("""const val ([A-Z0-9_]+)\s*(?::\s*(?:Int|Long))?\s*=\s*([^\n]+)""")

    /**
     * @param repoRoot 仓根（`kotera-android` 的上一级；测试侧统一用 `repoRoot()` 取）
     * @param sources 参与求值的源码相对路径（guard 自身 + 它引用的单一真相文件）
     */
    fun of(repoRoot: Path, sources: List<String>, name: String): Long {
        val defs = LinkedHashMap<String, String>()
        for (relative in sources) {
            val text = repoRoot.resolve(relative).readText()
            for (match in DEF.findAll(text)) {
                defs[match.groupValues[1]] = match.groupValues[2].trim()
            }
        }
        check(defs.containsKey(name)) { "源码里找不到常量定义：$name" }
        return eval(name, defs, mutableSetOf())
    }

    private fun eval(name: String, defs: Map<String, String>, seen: MutableSet<String>): Long {
        val expression = defs[name] ?: error("源码里找不到常量定义：$name")
        check(seen.add(name)) { "常量定义循环引用：$name" }
        val value = evalExpression(expression, defs, seen)
        seen.remove(name)
        return value
    }

    private fun evalExpression(raw: String, defs: Map<String, String>, seen: MutableSet<String>): Long {
        val expression = raw.substringBefore("//").trim().removeSuffix(",")
        check(expression.isNotEmpty()) { "常量表达式为空" }
        // 先按 + 拆（本仓没有括号，优先级靠顺序足够：项内全是 *）。
        return expression.split('+').sumOf { term ->
            term.split('*').fold(1L) { acc, part ->
                acc * atom(part.trim(), defs, seen)
            }
        }
    }

    private fun atom(token: String, defs: Map<String, String>, seen: MutableSet<String>): Long {
        val bare = token.substringAfterLast('.').removeSuffix("L").trim()
        check(bare.isNotEmpty()) { "无法解析常量表达式片段：$token" }
        // 数字字面量（Kotlin 允许 1_048_576 这种下划线分隔）；否则按常量名递归求值。
        val literal = bare.toLongOrNull() ?: bare.replace("_", "").toLongOrNull()
        return literal ?: eval(bare, defs, seen)
    }
}
