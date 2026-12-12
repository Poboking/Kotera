package com.eratw.port.platform

/**
 * 日志端口（CONTRACT-KMP-IOS-2 §2.5 E2）。
 *
 * 三档 [warn] / [info] / [error]，均带 [tag]（通常取调用方类名，等价 JUL 的 logger 名）。
 * [tag] 是 logger 分类名，**不参与 message 拼接**；[error] 可携带 [cause] 异常链。
 *
 * 公共契约包保持纯 Kotlin（禁 java.*）；JVM 实现见 `com.eratw.port.platform.jvm.JvmLogPort`
 * （委托 `java.util.logging`），iOS 侧后续走 `os_log`。
 */
interface LogPort {
    fun warn(tag: String, message: String)

    fun info(tag: String, message: String)

    fun error(tag: String, message: String, cause: Throwable? = null)
}
