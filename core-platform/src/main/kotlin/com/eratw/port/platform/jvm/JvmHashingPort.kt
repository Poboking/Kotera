package com.eratw.port.platform.jvm

import com.eratw.port.platform.HashingPort
import com.eratw.port.platform.PortIoException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException

/**
 * [HashingPort] 的 JVM 实现：SHA-256 走 JDK [MessageDigest]，hex 小写手工编码（不依赖 locale）。
 */
class JvmHashingPort : HashingPort {

    override fun sha256(bytes: ByteArray): ByteArray =
        try {
            MessageDigest.getInstance(SHA256_ALGORITHM).digest(bytes)
        } catch (e: NoSuchAlgorithmException) {
            throw PortIoException("SHA-256 算法不可用", e)
        }

    override fun sha256Hex(bytes: ByteArray): String {
        val digest = sha256(bytes)
        val builder = StringBuilder(digest.size * HEX_WIDTH)
        for (b in digest) {
            val value = b.toInt() and BYTE_MASK
            builder.append(HEX_DIGITS[value ushr NIBBLE_SHIFT])
            builder.append(HEX_DIGITS[value and NIBBLE_MASK])
        }
        return builder.toString()
    }

    private companion object {
        const val SHA256_ALGORITHM = "SHA-256"
        const val HEX_WIDTH = 2
        const val BYTE_MASK = 0xFF
        const val NIBBLE_MASK = 0x0F
        const val NIBBLE_SHIFT = 4
        val HEX_DIGITS = "0123456789abcdef".toCharArray()
    }
}
