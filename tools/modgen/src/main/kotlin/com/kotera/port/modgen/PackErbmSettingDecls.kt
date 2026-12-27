package com.kotera.port.modgen

import com.kotera.port.modapi.BoolSettingDecl
import com.kotera.port.modapi.EnumSettingDecl
import com.kotera.port.modapi.IntSettingDecl
import com.kotera.port.modapi.SettingDecl
import com.kotera.port.modapi.StrSettingDecl

/** 一次声明的解析结果：装出来了，或解不出（原因点名到实参，不猜）。 */
internal sealed interface SettingParse {

    class Ok(val decl: SettingDecl) : SettingParse

    class Invalid(val reason: String) : SettingParse
}

/**
 * 声明装配面：把 `kind(实参…)` 的实参列表拼成 [SettingDecl]。
 *
 * 命名实参与位置实参都认（先归位命名，再按 DSL 位置序取；两者都没有 ⇒ 空串交给字面量解析判失败）。
 * 各字段的**语义校验不在这里**：键形态、int 区间、enum 候选非空都由 mod-api 的构造与清单编码自己判，
 * 抛出来（IllegalArgumentException）就折算成 [SettingParse.Invalid]——复制一套判据只会让两边漂移。
 *
 * 可省字段（default / title / description）省缺时不报错而是取各自的零值：DSL 里它们是带默认值的形参，
 * 作者写 `strSetting(KEY, default = "x")` 不给 description 是合法写法，判失败会把整段设置面丢掉。
 * 解不出的实参（非字面量/非常量）一律**抛** IllegalArgumentException，出口只有一个。
 */
internal object PackErbmSettingDecls {

    /** 命名实参：`key = <表达式>`（`=` 两侧可空白）。 */
    private val NAMED_ARGUMENT = Regex("^([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*(.+)$", RegexOption.DOT_MATCHES_ALL)

    private const val ARG_KEY = 0

    private const val ARG_DEFAULT = 1

    private const val ARG_TITLE = 2

    private const val ARG_DESCRIPTION = 3

    /** intSetting 的第 3 个位置实参是 range（已由命名实参单独取，位置序里跳过），故 title/description 顺延。 */
    private const val INT_TITLE = 3

    private const val INT_DESCRIPTION = 4

    private const val ENUM_CANDIDATES = 2

    private const val ENUM_TITLE = 3

    private const val ENUM_DESCRIPTION = 4

    /** 实参列表 → 声明；解不出或过不了 mod-api 校验 ⇒ Invalid（带原因）。 */
    fun declarationOf(kind: String, args: List<String>, constants: PackErbmConstants): SettingParse {
        val named = mutableMapOf<String, String>()
        val positional = mutableListOf<String>()
        for (arg in args) {
            val matched = NAMED_ARGUMENT.matchEntire(arg)
            if (matched != null) {
                named[matched.groupValues[1]] = matched.groupValues[2].trim()
            } else {
                positional += arg
            }
        }
        return try {
            SettingParse.Ok(
                when (kind) {
                    "intSetting", "IntSettingDecl" -> intOf(named, positional, constants)
                    "strSetting", "StrSettingDecl" -> strOf(named, positional, constants)
                    "boolSetting", "BoolSettingDecl" -> boolOf(named, positional, constants)
                    else -> enumOf(named, positional, constants)
                },
            )
        } catch (error: IllegalArgumentException) {
            SettingParse.Invalid(kind + " 声明过不了 mod-api 校验：" + error.message)
        }
    }

    private fun intOf(
        named: Map<String, String>,
        positional: List<String>,
        constants: PackErbmConstants,
    ): SettingDecl {
        val range = named["range"]?.let { expression ->
            PackErbmSettingValues.rangeOf(expression, constants)
                ?: throw IllegalArgumentException("range 实参「" + expression + "」解不出区间（须形如 -5L..5L）")
        }
        return IntSettingDecl(
            key = valueOrEmpty(argNamed(named, positional, "key", ARG_KEY), constants),
            default = longOrZero(argNamed(named, positional, "default", ARG_DEFAULT), constants),
            min = range?.first,
            max = range?.second,
            title = valueOrEmpty(argNamed(named, positional, "title", INT_TITLE), constants),
            description = valueOrEmpty(argNamed(named, positional, "description", INT_DESCRIPTION), constants),
        )
    }

    private fun strOf(
        named: Map<String, String>,
        positional: List<String>,
        constants: PackErbmConstants,
    ): SettingDecl = StrSettingDecl(
        key = valueOrEmpty(argNamed(named, positional, "key", ARG_KEY), constants),
        default = valueOrEmpty(argNamed(named, positional, "default", ARG_DEFAULT), constants),
        title = valueOrEmpty(argNamed(named, positional, "title", ARG_TITLE), constants),
        description = valueOrEmpty(argNamed(named, positional, "description", ARG_DESCRIPTION), constants),
    )

    private fun boolOf(
        named: Map<String, String>,
        positional: List<String>,
        constants: PackErbmConstants,
    ): SettingDecl = BoolSettingDecl(
        key = valueOrEmpty(argNamed(named, positional, "key", ARG_KEY), constants),
        default = booleanOrDefault(argNamed(named, positional, "default", ARG_DEFAULT), constants),
        title = valueOrEmpty(argNamed(named, positional, "title", ARG_TITLE), constants),
        description = valueOrEmpty(argNamed(named, positional, "description", ARG_DESCRIPTION), constants),
    )

    /** enum 的 default 与 candidates 都是必填语义：解不出就整条声明 Invalid，不拿空表兜底。 */
    private fun enumOf(
        named: Map<String, String>,
        positional: List<String>,
        constants: PackErbmConstants,
    ): SettingDecl {
        val candidatesExpression = argNamed(named, positional, "candidates", ENUM_CANDIDATES)
        val candidates = PackErbmSettingValues.candidatesOf(candidatesExpression, constants)
            ?: throw IllegalArgumentException(
                "candidates 实参「" + candidatesExpression + "」解不出候选表（须形如 listOf(\"a\", \"b\")）",
            )
        return EnumSettingDecl(
            key = valueOrEmpty(argNamed(named, positional, "key", ARG_KEY), constants),
            default = valueOrEmpty(argNamed(named, positional, "default", ARG_DEFAULT), constants),
            candidates = candidates,
            title = valueOrEmpty(argNamed(named, positional, "title", ENUM_TITLE), constants),
            description = valueOrEmpty(argNamed(named, positional, "description", ENUM_DESCRIPTION), constants),
        )
    }

    /** 命名实参优先，否则取位置实参；两者都没有 ⇒ 空串（交给下面的零值/校验各自处理）。 */
    private fun argNamed(named: Map<String, String>, positional: List<String>, name: String, index: Int): String =
        named[name] ?: positional.getOrNull(index) ?: ""

    /** 字符串实参：空串 = 作者省缺了个可省字段（取 DSL 零值），非空但解不出 ⇒ 抛。 */
    private fun valueOrEmpty(expression: String, constants: PackErbmConstants): String {
        if (expression.isBlank()) return ""
        return PackErbmSettingValues.stringOf(expression, constants)
            ?: throw IllegalArgumentException("字符串实参「" + expression + "」解不出真值（非字面量/非常量）")
    }

    /** 整数实参：空串 = 省缺（0），非空但解不出 ⇒ 抛。 */
    private fun longOrZero(expression: String, constants: PackErbmConstants): Long {
        if (expression.isBlank()) return 0L
        return PackErbmSettingValues.longOf(expression, constants)
            ?: throw IllegalArgumentException("整数实参「" + expression + "」解不出真值（非字面量/非常量）")
    }

    /** 布尔实参：空串 = 省缺（false），非空但解不出 ⇒ 抛。 */
    private fun booleanOrDefault(expression: String, constants: PackErbmConstants): Boolean {
        if (expression.isBlank()) return false
        return PackErbmSettingValues.booleanOf(expression, constants)
            ?: throw IllegalArgumentException("布尔实参「" + expression + "」解不出真值（非字面量/非常量）")
    }
}
