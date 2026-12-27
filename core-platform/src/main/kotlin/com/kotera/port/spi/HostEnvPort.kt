package com.kotera.port.spi

/**
 * 宿主属性 / 环境变量端口：`System.getProperty` / `System.getenv` 的 common 折叠。
 *
 * 消费点（均为已在 jvmMain 里读进程属性的位置）：
 * `kotera.perf.noLocalSlots` / `kotera.perf.noUpperMemo`（[VariableStore]）、
 * `kotera.gfx.pixelBudget`（GraphicsBuffer 像素预算）、`kotera.lock.watch`（LockWatch）、
 * `MemoryTier.sdkInt` 档位、`NativeProvidersConfig`、`RuntimeSnapshot` 的 `build.stamp/autodump`。
 *
 * iOS 侧未来映射 `NSProcessInfo.environment` 或编译期常量；**禁止**在 common 直接读进程环境。
 * 端口无状态、无缓存：属性是宿主进程的静态输入，读语义与 `System.getProperty` 逐字一致。
 */
interface HostEnvPort {

    /** 属性值；未定义返回 null。 */
    fun property(name: String): String?

    /** 环境变量值；未定义返回 null。 */
    fun env(name: String): String?

    /**
     * 布尔属性：仅当值忽略大小写等于 `"true"` 时为 true（对齐 `java.lang.Boolean.getBoolean`，
     * 即「未定义 / 其它值一律 false」）。
     */
    fun flag(name: String): Boolean = property(name)?.equals("true", ignoreCase = true) == true

    companion object {

        /**
         * 未注入时的空实现：属性 / 环境变量一律查不到，[flag] 恒 false。
         *
         * 语义等价「宿主没设过这个 `-D`」——`java.lang.Boolean.getBoolean` 在缺键时返回 false，
         * 所以把它当缺省值不改变任何生产行为；只是让 commonMain 的类能声明端口参数而不必
         * 依赖 jvmMain 的默认工厂。无状态、可直接共享。
         */
        val Noop: HostEnvPort = object : HostEnvPort {
            override fun property(name: String): String? = null
            override fun env(name: String): String? = null
        }
    }
}
