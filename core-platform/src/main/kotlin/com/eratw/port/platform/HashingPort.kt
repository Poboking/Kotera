package com.eratw.port.platform

interface HashingPort {
    fun sha256(bytes: ByteArray): ByteArray
    fun sha256Hex(bytes: ByteArray): String
}
