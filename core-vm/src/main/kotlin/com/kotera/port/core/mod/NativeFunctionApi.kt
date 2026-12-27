package com.kotera.port.core.mod

import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.modapi.FunctionApi
import com.kotera.port.modapi.ModCallArg
import com.kotera.port.modapi.ModFunction
import com.kotera.port.modapi.Registration

/**
 * [FunctionApi] 的引擎侧适配器（K1 原型，era-arch-v61u.md §18.3/§18.8）：wrap [NativeMethodRegistry]
 * （CALLSHARP 通道，core/fn/PluginMethods.kt）。
 *
 * ## 证手感原型（K1 的「起手接 1–2 NativeMethod」）
 *
 * 这是「双执行环境，一个 Runtime」的 ERB→Kotlin 半边的最小可运行证明：mod 经 mod-api 的
 * [ModFunction] 注册一个 Kotlin 函数，本适配器把它包成引擎 [NativeMethod] 进 [NativeMethodRegistry]；
 * ERB `CALLSHARP "名字", 实参…` 经语句层调到它。生产生命周期接线（onEnable 注册、卸载 /
 * 安装失败回滚 / shutdown 撤销）由 `ModContextImpl` 的 registrationSink 收集本类的 Registration
 * 统一兑现（v22）。
 *
 * ## 出参回写桥（铁边界 §18.2）
 *
 * mod 不持有引擎 [com.kotera.port.core.fn.NativeParam] 对象。适配器把引擎实参拷进 mod 侧
 * [ModCallArg]，调 mod 函数，再把 mod 改后的值**回写**进引擎实参数组——语句层据此把变量实参
 * 位置的值带回 ERB（与原版 IPluginMethod.Execute 无返回值、全靠改实参槽的口径一致）。
 *
 * clean 语义（§18.7）：[register] 重名经 [require] 抛 [IllegalArgumentException]（mod 侧干净报错），
 * 不静默覆盖；[override]（B3，2026-11-26）只认已存在的名字——mod 显式覆盖宿主内建的合法通道，
 * 拼错的名字在替换口当场红。不复刻官方装载期怪癖（ADR-005 仍约束 ERB 语句面）。
 */
class NativeFunctionApi(private val registry: NativeMethodRegistry) : FunctionApi {

    override fun registerTracked(name: String, function: ModFunction): Registration {
        require(!registry.has(name)) { "函数 $name 重复注册" }
        val wrapped = wrap(function)
        registry.register(name, wrapped)
        return registration { registry.unregister(name, wrapped) }
    }

    override fun overrideTracked(name: String, function: ModFunction): Registration {
        require(registry.has(name)) {
            "函数 $name 未注册，override 只能替换已存在的注册（新增用 register）"
        }
        val wasOverridden = registry.isOverridden(name)
        val wrapped = wrap(function)
        val previous = registry.replaceReturningPrevious(name, wrapped)
        return registration { registry.restore(name, wrapped, previous, wasOverridden) }
    }

    // 二进制兼容旧口（v35 恢复 Unit 描述符）：旧预编译 dex 走 (…)V 调用点。内部转调 tracked
    // 并丢弃回执；生产装配由 ModContextImpl 的包装层把 tracked 回执收进 registrationSink，
    // 故旧口注册的函数在卸载/失败回滚时同样被撤销，语义不丢。
    @Deprecated(
        "二进制兼容保留：dex 描述符必须是 (…)V；新代码用 registerTracked。",
        level = DeprecationLevel.WARNING,
    )
    override fun register(name: String, function: ModFunction) {
        registerTracked(name, function)
    }

    @Deprecated(
        "二进制兼容保留：dex 描述符必须是 (…)V；新代码用 overrideTracked。",
        level = DeprecationLevel.WARNING,
    )
    override fun override(name: String, function: ModFunction) {
        overrideTracked(name, function)
    }

    override fun has(name: String): Boolean = registry.has(name)

    /**
     * 幂等注册句柄：unregister() 成功撤销一次后即失效，宿主 revoke 列表重复兑现是 no-op。
     * 若这次没撤成（槽已被后续覆盖者换掉，注册表 fail-closed 未动它），句柄保持有效，
     * 待覆盖者回滚后再撤仍能生效——链式覆盖逐层回滚就靠这一点。
     */
    private fun registration(revert: () -> Boolean): Registration = object : Registration {
        private var active = true

        override fun unregister() {
            if (!active) return
            if (revert()) active = false
        }
    }

    /** mod 侧 [ModFunction] → 引擎 [NativeMethod] 适配（拷进 / 回写桥，铁边界 §18.2）。 */
    private fun wrap(function: ModFunction): NativeMethod =
        NativeMethod { nativeArgs ->
            val modArgs = Array(nativeArgs.size) { i ->
                val a = nativeArgs[i]
                ModCallArg(isString = a.isString, intValue = a.intValue, strValue = a.strValue)
            }
            function.call(modArgs)
            for (i in nativeArgs.indices) {
                nativeArgs[i].intValue = modArgs[i].intValue
                nativeArgs[i].strValue = modArgs[i].strValue
            }
        }
}