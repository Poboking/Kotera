package com.kotera.port.spi

/**
 * 文件窗口端口（CONTRACT-KMP-IOS-2 §2.5 E8）。
 *
 * 给 loader 侧 `ErbcStream` / `MappedErbc` / `StmtOffsetSidecar` 一类「按偏移位置读 +
 * 分块映射」的消费方提供字节级原语，替代直接依赖 `FileChannel` 位置读与 `mapWindow`。
 *
 * 端口签名不出现任何 `java.*` 类型；JVM 实现见 `com.kotera.port.spi.jvm.JvmFileWindowPort`
 * （`FileChannel.open(READ)` + `FileChannel.map(READ_ONLY, ...)`），iOS 侧后续走
 * `NSData`/`mmap` 等价物。
 *
 * 越界（`offset < 0` / `length < 0` / `offset + length > size`）一律抛
 * [PortIoException]（[PortIoKind.OTHER]），不返回半截数组。
 */
interface FileWindowPort {
    /**
     * 从 [offset] 起位置读 [length] 字节（不移动底层通道位置）；越界抛 [PortIoException]。
     */
    fun read(offset: Long, length: Int): ByteArray

    /**
     * 把 `[offset, offset + length)` 映射成只读 [ReadWindow]；越界抛 [PortIoException]。
     * 调用方用完必须 [ReadWindow.close] 释放映射视图。
     */
    fun mapWindow(offset: Long, length: Int): ReadWindow
}

/**
 * 只读字节窗口（`mapWindow` 的返回视图）。
 *
 * [get] 按窗口内索引取字节；[close] 后再访问 [get] 抛 `IllegalStateException`，
 * 索引越界抛 `IndexOutOfBoundsException`。[limit] 是窗口字节数（映射长度）。
 */
interface ReadWindow {
    /** 窗口字节数（= 映射时传入的 length）。 */
    val limit: Int

    /** 取窗口内 [index] 处字节；关闭后抛 `IllegalStateException`，越索引抛 `IndexOutOfBoundsException`。 */
    fun get(index: Int): Byte

    /**
     * 从窗口内 [srcOffset] 起读 [length] 字节，写入调用方复用缓冲 [dst] 的 [dstOffset] 起位置。
     *
     * 等价于 `buffer.position(srcOffset).get(dst, dstOffset, length)`：**不分配目标字节数组**
     * （[dst] 由调用方持有），也不移动窗口底层映射/通道的共享游标（JVM 实现走 `duplicate()`
     * 只读视图副本，position 只改副本）。[srcOffset] 是窗口内下标（0..[limit]），不是文件绝对偏移。
     * 区间越界（[srcOffset] + [length] > [limit]，或 [dstOffset] + [length] > [dst].size）抛
     * `IndexOutOfBoundsException`；窗口已关闭抛 `IllegalStateException`。
     */
    fun readInto(dst: ByteArray, dstOffset: Int, length: Int, srcOffset: Int)

    /** 关闭窗口视图；幂等。关闭后 [get] 必须抛 `IllegalStateException`。 */
    fun close()
}
