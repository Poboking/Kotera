package com.eratw.port.platform.jvm

import com.eratw.port.platform.LogPort
import java.util.logging.Level
import java.util.logging.Logger

/**
 * [LogPort] 的 JVM 实现（CONTRACT-KMP-IOS-2 §2.5 E2）。
 *
 * 委托 `java.util.logging`：logger 名取 [tag]（对齐 `ModPatchLoader` 用
 * `Logger.getLogger(ModPatchLoader::class.java.name)` 的调用面）；
 * warn→[Level.WARNING]、info→[Level.INFO]、error→[Level.SEVERE] 并带异常链。
 */
class JvmLogPort : LogPort {

    override fun warn(tag: String, message: String) {
        logger(tag).log(Level.WARNING, message)
    }

    override fun info(tag: String, message: String) {
        logger(tag).log(Level.INFO, message)
    }

    override fun error(tag: String, message: String, cause: Throwable?) {
        logger(tag).log(Level.SEVERE, message, cause)
    }

    private fun logger(tag: String): Logger = Logger.getLogger(tag)
}
