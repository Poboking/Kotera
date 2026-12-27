package com.kotera.port.modgen

import com.kotera.port.modapi.SettingDecl
import java.io.PrintStream

/**
 * 从模块 Kotlin 源里抽模组设置声明（intSetting / strSetting / boolSetting / enumSetting，以及
 * IntSettingDecl 一族的直接构造），供 --with-erbm 生成的 <pkg>.manifest 带上 settings 段。
 *
 * ## 为什么是「文本抽取」而不是反射
 *
 * modgen 是独立 CLI，模块源在打包时**尚未编译**（作者包场景），类都还没生成，反射无对象可取。
 * mod-api DSL 的声明面是纯 Kotlin 源码形状（DeclDslSettings），与 ModCheckSettings 对作者包做
 * 「键读取 ↔ 声明键」对拍用的是同一种手法：读源码文本、认调用形状。这里沿用那条产线的调用点
 * 正则，不另造一套解析器。
 *
 * ## 能解什么，解不出就整段放弃
 *
 * 认得两类实参：**纯字面量**（字符串/整数/布尔/区间/listOf）与**同包源码里的 `const val` 常量引用**
 * （`Keys.SETTING_VOLUME` 这类作者惯例写法，按末段名查表）。骨架工程本身就是 `Keys.*` 形态，
 * 不认常量会让 --with-erbm 出来的设置页永远空表。
 *
 * 其余形态（函数调用、条件表达式、字符串模板、运行时属性）一律解不出真值——此时**整个设置面放弃**
 * （返回空表）并打 WARN + 前几条原因：猜一个默认值塞进 manifest 比没有更糟（设置页显示错的默认值、
 * 上线后改不回来）。半份设置也绝不写进清单。
 *
 * 三个子面相（文本扫描 / 声明装配 / 字面量与常量解析）各自独立成对象，只是为了让每段都短到能读；
 * 组合点只有本对象的 [extract]。
 */
internal object PackErbmSettings {

    /** 设置 DSL 调用点（与 ModCheckSettings.DECL_SITE 同形：四种方法名 + 左括号）。 */
    private val DECL_SITE = Regex("\\b(intSetting|strSetting|boolSetting|enumSetting)\\s*\\(")

    /** 直接构造 SettingDecl 的调用点（也认 XxxSettingDecl(...) 形态）。 */
    private val CONSTRUCTOR_SITE = Regex("\\b(IntSettingDecl|StrSettingDecl|BoolSettingDecl|EnumSettingDecl)\\s*\\(")

    private const val WARN_OPAQUE =
        "pack-mod: WARN 设置声明含解不出真值的实参（非字面量/非常量），成品包 manifest 的 settings 段整体留空"

    private const val REASON_PREFIX = "pack-mod: WARN   - "

    /** WARN 后面最多跟几条原因（够了就停，不刷屏）。 */
    private const val MAX_REASONS = 3

    /**
     * 抽取全部设置声明；顺序沿用源码出现序（= 作者声明序 = 设置页展示序）。
     *
     * 返回空表有两种含义：模块没声明设置（正常），或声明面抽不出真值（已 WARN）。
     */
    fun extract(sources: List<SourceFile>, out: PrintStream): List<SettingDecl> {
        val constants = PackErbmSettingValues.constantsOf(sources)
        val results = callsOf(sources).map { call -> parse(call, constants) }
        val invalid = results.filterIsInstance<SettingParse.Invalid>()
        if (invalid.isNotEmpty()) {
            out.println(WARN_OPAQUE)
            invalid.take(MAX_REASONS).forEach { out.println(REASON_PREFIX + it.reason) }
            return emptyList()
        }
        return results.filterIsInstance<SettingParse.Ok>().map { it.decl }
    }

    /** 单个调用点 → 声明或原因；实参括号不配对也算解不出（源已被 check-mod 判过，仍防御）。 */
    private fun parse(call: Call, constants: PackErbmConstants): SettingParse {
        val args = PackErbmSettingText.argumentsOf(call.text, call.openIndex)
        return if (args == null) {
            SettingParse.Invalid(call.kind + " 的实参括号不配对")
        } else {
            PackErbmSettingDecls.declarationOf(call.kind, args, constants)
        }
    }

    /** 收集声明调用点，按源码出现序（同源内按文本偏移，跨源按源顺序）。 */
    private fun callsOf(sources: List<SourceFile>): List<Call> {
        val calls = mutableListOf<Call>()
        for (source in sources) {
            val text = sourceCodeText(source)
            val hits = mutableListOf<Pair<Int, Call>>()
            for (match in DECL_SITE.findAll(text)) {
                hits += match.range.first to Call(text, match.groupValues[1], match.range.last)
            }
            for (match in CONSTRUCTOR_SITE.findAll(text)) {
                hits += match.range.first to Call(text, match.groupValues[1], match.range.last)
            }
            calls += hits.sortedBy { it.first }.map { it.second }
        }
        return calls
    }

    /** 一个声明调用点：所在源文本 + 左括号下标 + 种类名（DSL 方法名或构造名）。 */
    private class Call(val text: String, val kind: String, val openIndex: Int)
}
