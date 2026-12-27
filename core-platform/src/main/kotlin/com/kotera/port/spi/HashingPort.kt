package com.kotera.port.spi

interface HashingPort {
    fun sha256(bytes: ByteArray): ByteArray
    fun sha256Hex(bytes: ByteArray): String
}
