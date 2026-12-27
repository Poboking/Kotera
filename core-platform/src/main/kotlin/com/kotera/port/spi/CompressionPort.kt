package com.kotera.port.spi

/**
 * 压缩输出字节汇（common 侧最小流式落点）。
 *
 * 压缩会话只经此接口写字节，不依赖任何 JVM IO 类型；JVM 实现可桥接 `java.io.OutputStream`，
 * 其它平台可桥接各自的流。单抽象方法，允许 SAM lambda。
 */
fun interface ByteSink {
    fun write(data: ByteArray, offset: Int, length: Int)

    /** 整段写入便捷口（等价于 write(bytes, 0, bytes.size)）。 */
    fun write(bytes: ByteArray) = write(bytes, 0, bytes.size)
}

/**
 * 增量 deflate 编码会话（zlib / raw / gzip 壳由 [CompressionPort] 工厂方法决定）。
 *
 * 实现无状态压缩器之外的可变状态；[write] 边喂边泵出压缩字节到构造时给定的 [ByteSink]，
 * **不中途 flush**（输出只取决于输入字节序列，与分块切分无关）。[finish] 刷出 deflate 尾与
 * 容器壳尾（gzip 的 CRC/ISIZE）；[abort] 仅释放底层压缩器状态、不写尾（异常路径产物作废）。
 * [finish] / [abort] 均幂等。
 */
interface DeflateSession {
    fun write(data: ByteArray, offset: Int, length: Int)
    fun finish()
    fun abort()
}

/** 增量 CRC32 校验会话（PNG 块「类型 + 数据」两段喂入，避免拼接拷贝）。 */
interface Crc32Session {
    fun update(data: ByteArray, offset: Int, length: Int)
    val value: Long
}

/** [CompressionPort.gzipInflatePrefix] 的结果：[bytes] 为已解压前缀，[reachedLimit] 表示是否解满上限。 */
class GzipPrefix(
    val bytes: ByteArray,
    val reachedLimit: Boolean,
)

interface CompressionPort {
    fun gzipInflate(data: ByteArray): ByteArray
    fun gzipDeflate(data: ByteArray): ByteArray
    fun zlibInflate(data: ByteArray): ByteArray
    fun zlibDeflate(data: ByteArray, level: Int): ByteArray
    fun crc32(data: ByteArray, offset: Int, length: Int): Long

    // ---- K1-P4 流式 / 有界扩展（每个方法都对应 core-vm 内真实调用点，CONTRACT §4）----

    /**
     * 有界 zlib inflate（PngDecoder 口径）：把 [data] 整体作为 zlib 流解压到**恰好** [expected]
     * 字节；不足 / 停滞 / 需要字典 / 截断 ⇒ 抛 [PortIoException]（调用方翻成领域异常）。
     * 多余尾部字节忽略（PNG 多块 IDAT 拼接后容忍尾杂）。
     */
    fun zlibInflateExact(data: ByteArray, expected: Int): ByteArray

    /**
     * 有界 gzip 解压（SaveFormat.gunzip 口径）：从 [offset] 起读 gzip 流，边解边计数，
     * 超过 [maxBytes] 抛 [PortIoException]（解压炸弹）；[initialCapacity] 为调用方按 gzip 尾
     * ISIZE / 压缩比估算的预分配容量（<=0 时实现取安全下限），超容按 2× 扩容并夹在 [maxBytes]。
     * 正常读到流尾时校验 gzip trailer（CRC/ISIZE），损坏由实现抛 [PortIoException]。
     */
    fun gzipInflateBounded(
        data: ByteArray,
        offset: Int,
        maxBytes: Long,
        initialCapacity: Int,
    ): ByteArray

    /**
     * 只解压 gzip 流的前 [maxOutputBytes] 字节（SaveFormat.peekGzipHeader 口径）：读到上限或
     * 流结束即返回，**不校验尾部 CRC/ISIZE**（头探测不应读完整正文）。流损坏抛 [PortIoException]。
     */
    fun gzipInflatePrefix(data: ByteArray, offset: Int, maxOutputBytes: Int): GzipPrefix

    /**
     * 自定义 gzip 壳一次性压缩（SaveFormat.gzipTo 口径）：[header] 为调用方给定的 10 字节 gzip
     * 头（MTIME/XFL/OS 由调用方定），body 以 raw deflate（[level]，nowrap）压缩，尾接 CRC32 +
     * ISIZE（小端 u32）。产物与 JDK `Deflater(level, true)` + 同头 + CRC32 逐字节一致。
     */
    fun gzipDeflateWithHeader(body: ByteArray, header: ByteArray, level: Int): ByteArray

    /**
     * 增量 gzip 编码器会话（SaveFormat.GzipSink 口径）：开流即写 [header]，[DeflateSession.write]
     * 边喂 raw deflate 边把压缩字节写入 [sink]（不中途 flush），[DeflateSession.finish] 写 deflate
     * 尾 + CRC32 + ISIZE。与 [gzipDeflateWithHeader] 同参同源，流式与一次性产物逐字节相同。
     */
    fun openGzipEncoder(header: ByteArray, level: Int, sink: ByteSink): DeflateSession

    /**
     * 增量 zlib 编码器会话（GraphicsBuffer.deflateInto 口径）：[nowrap]=false 走 PNG IDAT 的
     * zlib 包装（`Deflater(level, false)`），[nowrap]=true 走 raw deflate。逐行喂入、输出写 [sink]。
     */
    fun openZlibEncoder(level: Int, nowrap: Boolean, sink: ByteSink): DeflateSession

    /** 增量 CRC32（PNG 块类型 + 数据两段更新）。 */
    fun openCrc32(): Crc32Session

    /**
     * raw deflate（nowrap，无 zlib / gzip 头）有界解压（ErbResourceSection.erbResourceInflate 口径）：
     * 边解边计数，输出超 [maxOutputBytes]、数据格式坏（`DataFormatException`）、或需要预置字典
     * ⇒ 返回 null（**不回退 stored**：zlib 头流在此必然失败，该条按「不可用」fail-closed）。
     *
     * 与 [openZlibEncoder] 的 `nowrap = true` 互为编码 / 解码对；实现必须用
     * `Deflater(level, true)` 同族的口径（raw，不认头）。
     */
    fun inflateRawBounded(data: ByteArray, maxOutputBytes: Int): ByteArray?

    companion object {
        /** JDK `Deflater.DEFAULT_COMPRESSION`（-1）：实现映射到默认级别 6。 */
        const val DEFAULT_LEVEL: Int = -1
    }
}
