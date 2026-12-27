package com.kotera.port.spi

/**
 * 流式文件字节端口（K1 余量收口）。
 *
 * 为什么单立一个接口而不加进 [FileSystemPort]：那个接口已被二十余个测试假体实现，
 * 加抽象方法会一次性打断它们；而这里的两条能力（边产边写、边读边解）只有真实落盘
 * 的两处消费方需要 —— `save/SaveFileIo` 的流式写（OOM-B 波：50 MiB 量级的容器不再
 * 物化成整份 ByteArray）与 `loader/BootMetadata` 的分块严格解码（49 MB 侧车两趟扫描，
 * 整份进堆会重现几百 MiB 的瞬时分配）。
 *
 * 语义与 [FileSystemPort] 同口径：路径一律字符串、`java.*` 不出现、底层 IO 失败
 * wrap 成 [PortIoException]（缺失/拒绝/已存在按 JDK 异常类型分类）。iOS 侧后续走
 * `NSFileHandle` 等价物。
 */
interface FileStreamPort {

    /** 打开只读字节源；打不开（不存在 / 无权限）抛 [PortIoException]。 */
    fun openRead(path: String): ByteSource

    /**
     * 打开覆盖写（`append = false`，对齐 `FileMode.Create` 的原地截断）或追加写
     * （`append = true`，对齐 `FileMode.Append`）字节汇；父目录不存在不自动创建 ——
     * 建目录仍是 [FileSystemPort.createDirectories] 的职责，调用方按既有顺序先建后写。
     */
    fun openWrite(path: String, append: Boolean = false): FileSink

    /**
     * 是否可写（`SAVEDATA` 一侧的只读探测）。探测失败一律 false = 放行到写入，
     * 由写入自身暴露失败 —— 与 `save/SaveFileIo.isReadOnly` 的既有契约同一条理由：
     * 查不到属性不等于只读，拿它拦写会把探测失败误判成拒绝保存。
     */
    fun isWritable(path: String): Boolean
}

/**
 * 只读字节源（[FileStreamPort.openRead] 的返回）。
 *
 * [read] 与 `InputStream.read` 同契约：返回实际读到的字节数，已到末尾返回 -1；
 * 底层读失败抛 [PortIoException]。[close] 幂等。
 */
interface ByteSource {
    fun read(target: ByteArray, offset: Int, length: Int): Int
    fun close()
}

/**
 * 可刷盘字节汇（[FileStreamPort.openWrite] 的返回）。
 *
 * 继承 [ByteSink] 的「喂字节」面（压缩端口把编码结果直接泵进来），额外给出
 * [flush]（交给下层缓冲）与 [sync]（落盘，对应 `FileChannel.force(true)` /
 * `fd.sync`）两步 —— 原子替换前必须 sync，否则掉电后换名过去的是空壳。
 * [close] 幂等；关闭后再写抛 `IllegalStateException` 由实现自行保证。
 */
interface FileSink : ByteSink {
    fun flush()
    fun sync()
    fun close()
}
