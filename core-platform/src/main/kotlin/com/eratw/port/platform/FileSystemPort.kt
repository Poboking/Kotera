package com.eratw.port.platform

// 14 方法 = CONTRACT-KMP-IOS-2 §2.2 逐字冻结，不可删减
@Suppress("TooManyFunctions")
interface FileSystemPort {
    fun exists(path: String): Boolean
    fun isFile(path: String): Boolean
    fun isDirectory(path: String): Boolean
    fun size(path: String): Long                      // 不存在 → -1（对齐 File.length()），不抛
    fun readBytes(path: String): ByteArray            // 不存在/不可读 → PortIoException
    fun writeBytes(path: String, bytes: ByteArray, atomic: Boolean = true)
    fun list(path: String): List<String>              // 纯文件名，已排序；不存在 → 空表
    fun delete(path: String): Boolean
    fun move(from: String, to: String, replace: Boolean = true)
    fun copy(from: String, to: String)
    fun createDirectories(path: String)
    fun availableBytes(path: String): Long
    fun fsync(path: String)
    fun tempFile(dir: String, prefix: String): String
}
