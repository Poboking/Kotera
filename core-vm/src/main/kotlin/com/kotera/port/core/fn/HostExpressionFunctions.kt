package com.kotera.port.core.fn

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.Value
import com.kotera.port.core.host.RuntimeAux
import java.util.TreeMap

/**
 * 宿主**表达式函数**通道（lane-07b / B 原生函数）。
 *
 * 与 [NativeMethodRegistry]（CALLSHARP 语句，void + 可变实参槽，PluginMethods.kt:37-49）互补：
 * 表达式函数出现在 `NAME(...)` 位置、**有返回类型**，原版只允许内建方法表 + 用户
 * `#FUNCTION`（IdentifierDictionary.cs:538-586），没有宿主注册口 —— 本通道是移植侧为
 * 第三方引擎（emuera-Anchor 的 `TR_*` 一类）扩展出来的能力，**无原版 C# 对应语义**，
 * 行为锚点应取 Anchor/Eremuera 反编译树（lane-12 取证）。设计见
 * `compat-series/research/HOST-FN-DESIGN.md`。
 *
 * 载荷复用 [BuiltinMethod] 描述符（名字 / [OperandType] 返回类型 / 个数边界 /
 * [BuiltinMethod.checkArity] / eval 求值约定），因此宿主函数的 arity 错误文案与内建**逐字
 * 相同**，不会长出第二套语义。限制：**不支持引用形参**（`evalRef` 必须为 null）。
 *
 * 挂点 = 每 VM 一份的 [RuntimeAux]（AGENTS.md §2 铁律 4：禁静态可变全局），槽名
 * [HOST_EXPR_FN_SLOT]。派发优先级：[com.kotera.port.core.fn.BuiltinEvalContext] 的
 * 用户 #FUNCTION > 内建 > 宿主 > Undefined；注册期与内建重名直接 fail-closed。
 *
 * 线程：VM 单线程（ADR-003），本表无锁；宿主须在装配段（任何表达式解析/执行之前）
 * 单线程完成注册（相位同 CALLSHARP 的 wire → attach → prefill → drive，PluginMethods.kt:226-232）。
 */
fun interface HostExpressionFunction {
    /** 已求值实参 → 返回值；空位实参以 null 传入（与内建 eval 同形）。 */
    fun invoke(args: List<Value?>): Value
}

/**
 * 宿主表达式函数注册表（每 VM 一份，挂 [RuntimeAux]）。
 *
 * 名字归一 = `String.CASE_INSENSITIVE_ORDER`（与 [Builtins.registry] 的 OrdinalIgnoreCase
 * 同口径，Builtins.kt:913-914）。[generation] 供 `BuiltinEvalContext` 的派发记忆失效
 * （register/unregister/clear 各递增一次）。
 *
 * 冲突语义（fail-closed，全部可诊断）：
 * - 与内建函数重名 → 注册即抛 [CodeEE]（内建表静态可查）；
 * - 表内重复注册 → 抛 [CodeEE]（同 [NativeMethodRegistry.register] 口径，PluginMethods.kt:89-93）；
 * - 与脚本用户函数重名 → 装配段调 [validateAgainst] 立即抛；不做静默遮蔽。
 */
class HostExpressionFunctionRegistry {
    /** 名字 → 方法描述符；TreeMap 给排序稳定的 [names]（调试/报告用）。 */
    private val table = TreeMap<String, BuiltinMethod>(String.CASE_INSENSITIVE_ORDER)

    /** 注册面代数：每次可见变更 +1，供派发记忆失效；0 = 从未注册过。 */
    private var gen = 0

    /**
     * 注册一个宿主表达式函数。
     *
     * 校验顺序 = 名字非空 → 不可引用形参 → 函数体存在 → 撞内建 → 重复注册；
     * 任一不过关都抛 [CodeEE]，**不落表**（失败不留半态）。
     */
    fun register(method: BuiltinMethod) {
        val rejection = rejectionOf(method)
        if (rejection != null) throw CodeEE(rejection)
        table[method.name] = method
        gen++
    }

    /** 注册前校验；返回 null = 通过，否则为拒绝原因文案（单点 throw，失败不留半态）。 */
    private fun rejectionOf(method: BuiltinMethod): String? = when {
        method.name.isBlank() -> "宿主表达式函数名不能为空"
        method.evalRef != null -> "宿主表达式函数 ${method.name} 不支持引用形参（evalRef 必须为 null）"
        method.eval == null -> "宿主表达式函数 ${method.name} 缺少函数体（eval 不能为 null）"
        Builtins.registry[method.name] != null -> "宿主表达式函数 ${method.name} 与内建函数重名"
        table.containsKey(method.name) -> "宿主表达式函数 ${method.name} 重复注册"
        else -> null
    }

    /** 便捷注册（构造 [BuiltinMethod] 的糖，arity 语义与内建一致）。 */
    fun register(
        name: String,
        retType: OperandType,
        minArgs: Int,
        maxArgs: Int,
        impl: HostExpressionFunction,
    ) {
        register(hostExpressionFunction(name, retType, minArgs, maxArgs, impl))
    }

    /**
     * 撤销一次注册（重载 / 安装失败回滚 / shutdown）。
     *
     * 只在当前槽**仍指向** [expected]（引用相等）时移除并返回 true：后续注册已覆盖/替换该名字
     * 时不动它（防误删他人注册），返回 false 让调用方如实知道本次撤销没落上
     * （同 [NativeMethodRegistry.unregister] 口径，PluginMethods.kt:115-120）。
     */
    fun unregister(name: String, expected: BuiltinMethod): Boolean {
        val current = table[name]
        val removed = current != null && current === expected
        if (removed) {
            table.remove(name)
            gen++
        }
        return removed
    }

    /** 清空（RESTART / 重载插件 / 会话结束）；重复调用幂等（空表不递增代数）。 */
    fun clear() {
        if (table.isEmpty()) return
        table.clear()
        gen++
    }

    /** 查表；未注册返回 null（调用方决定报错口径 = 原「未定义的函数」）。 */
    fun find(name: String): BuiltinMethod? = table[name]

    /** 已注册名字（大小写不敏感排序，稳定输出）。 */
    fun names(): List<String> = table.keys.toList()

    /** 已注册描述符快照（profile / 兼容报告的 `native_functions` 消费面）。 */
    fun specs(): List<BuiltinMethod> = table.values.toList()

    /** 已注册条数（属性形式，避免与查询函数共用 TooManyFunctions 预算）。 */
    val size: Int get() = table.size

    /** 空表短路谓词（派发热路径的唯一判断）。 */
    val isEmpty: Boolean get() = table.isEmpty()

    /** 注册面代数；变化即派发记忆需失效。 */
    fun generation(): Int = gen

    /**
     * 与脚本用户函数名表对账（装配段调用，相位同 CALLSHARP 装载趟裁决）。
     *
     * 用户 `#FUNCTION` 名在注册期还没装载，故冲突只能在装配段发现：命中即抛 [CodeEE]，
     * 不静默让用户函数遮蔽宿主函数（也不让宿主遮蔽用户函数）。[reserved] 按名字大小写不敏感比较。
     */
    fun validateAgainst(reserved: Collection<String>) {
        if (table.isEmpty() || reserved.isEmpty()) return
        for (key in table.keys) {
            if (reserved.any { it.equals(key, ignoreCase = true) }) {
                throw CodeEE("宿主表达式函数 $key 与脚本函数重名")
            }
        }
    }
}

/** 注册表挂的 aux 槽名（全小写前缀约定，同 `sharpMethods` / `sharpLink`）。 */
const val HOST_EXPR_FN_SLOT: String = "hostExpressionFunctions"

/** 取（首次访问即建）挂在 [aux] 上的注册表；宿主装配段用。 */
fun hostExpressionFunctions(aux: RuntimeAux): HostExpressionFunctionRegistry =
    aux.slot(HOST_EXPR_FN_SLOT) { HostExpressionFunctionRegistry() }

/**
 * 只查不建（派发热路径的空表短路）：null = 宿主从未注册过表达式函数 ⇒ 走原路径，
 * 不建槽、不分配（空表零成本）。
 */
fun hostExpressionFunctionsOrNull(aux: RuntimeAux): HostExpressionFunctionRegistry? =
    aux.peek(HOST_EXPR_FN_SLOT)

/** 构造一条宿主表达式函数描述符（arity 语义复用 [BuiltinMethod]）。 */
fun hostExpressionFunction(
    name: String,
    retType: OperandType,
    minArgs: Int,
    maxArgs: Int,
    impl: HostExpressionFunction,
): BuiltinMethod = BuiltinMethod(name, retType, minArgs, maxArgs) { _, args -> impl.invoke(args) }
