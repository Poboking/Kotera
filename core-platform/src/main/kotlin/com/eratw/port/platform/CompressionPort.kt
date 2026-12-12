package com.eratw.port.platform

interface CompressionPort {
    fun gzipInflate(data: ByteArray): ByteArray
    fun gzipDeflate(data: ByteArray): ByteArray
    fun zlibInflate(data: ByteArray): ByteArray
    fun zlibDeflate(data: ByteArray, level: Int): ByteArray
    fun crc32(data: ByteArray, offset: Int, length: Int): Long
}
