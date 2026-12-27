package com.kotera.port.spi.jvm

import com.kotera.port.spi.HostEnvPort

/**
 * [HostEnvPort] 的 JVM 实现：直达 `System.getProperty` / `System.getenv`。
 *
 * 逐字对齐 JDK 语义（属性表缺键返 null、`Boolean.getBoolean` 只认 `"true"`），不做缓存 ——
 * 宿主进程属性在 JVM 上可在运行期被测试改写（`System.setProperty`），缓存会引入跨测试泄漏。
 */
class JvmHostEnvPort : HostEnvPort {

    override fun property(name: String): String? = System.getProperty(name)

    override fun env(name: String): String? = System.getenv(name)
}
