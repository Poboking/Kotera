package com.kotera.port.spi

// 基础 14 方法 = CONTRACT-KMP-IOS-2 §2.2 逐字冻结，不可删减；
// K1-P3 按 CONTRACT-KMP-IOS-3 §4 追加（每个新方法必须对应一个已存在调用点）。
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

    /**
     * 目标所在卷的可用字节。路径自身不存在时沿祖先向上找第一个存在的目录取其卷；
     * 连一个存在的祖先都没有时抛 [PortIoException]（[PortIoKind.MISSING]）——
     * 不得返 0（0 会被空间预算门误读成「盘满」，CONTRACT-KMP-IOS-2 §8.2）。
     */
    fun availableBytes(path: String): Long
    fun fsync(path: String)
    fun tempFile(dir: String, prefix: String): String

    // ---- K1-P3 扩展（CONTRACT-KMP-IOS-3 §4：每个新方法对应一个已存在调用点）----

    /** 绝对路径规范化（toAbsolutePath().normalize()）；不做越界判定、不要求存在。 */
    fun normalize(path: String): String

    /**
     * 以 [base] 为根解析 [child]：相对路径拼到 base 后规范化，绝对路径规范化后必须仍在
     * base 内（组件级前缀判定），否则返回 null；空串 / 非法路径返回 null。
     * 对应 RootedFileOps 的根内越界闸（原 java.nio Path 实现）。
     */
    fun resolve(base: String, child: String): String?

    /** 路径字符串是否可被平台解析（空串 / 非法字符返回 false）；不判存在性。 */
    fun isValidPath(path: String): Boolean

    /** 父目录绝对路径；根级文件（无父段）返回 null。 */
    fun parent(path: String): String?

    /** 路径最后一段（等价 `Path.fileName.toString()`）；根路径 / 空串原样返回。 */
    fun baseName(path: String): String

    /** 目录下直接的常规文件（绝对路径，已排序）；目录不存在 / 非目录返回空表。 */
    fun listFiles(dir: String): List<String>

    /** 递归列出目录下全部常规文件（绝对路径，已排序）；目录不存在 / 非目录返回空表。 */
    fun walkFiles(dir: String): List<String>

    /** 追加写字节（CREATE + APPEND）；父目录需已存在（调用方先 [createDirectories]）。 */
    fun appendBytes(path: String, bytes: ByteArray)

    /**
     * 定位读：从 [offset] 起读满 [length] 字节（pread 语义，不移动任何共享游标、不持常驻句柄）。
     * 越界、文件不存在 / 不可读、或读不足 [length] ⇒ 返回 null（**不抛**）。
     * 消费点：ErbResourceSection.FilePayloadSource（每次取件新开、读满即关）。
     */
    fun readBytesAt(path: String, offset: Long, length: Int): ByteArray?
}
