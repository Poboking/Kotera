package com.kotera.port.spi

/**
 * 字节序（CONTRACT-KMP-IOS-2 §2.5 E8）。
 *
 * 显式端序参数供 [ByteReader] / [ByteWriter] 选择大端（BE，默认，保 E3 与
 * `DataInputStream`/`DataOutputStream` 对拍契约）或小端（LE，对齐 loader 侧
 * `StmtOffsetSidecar` / `ErbcStream` / `MappedErbc` 实际读写的小端原语）。
 */
enum class ByteOrder {
    /** 大端（高位字节在前，网络字节序）。 */
    BIG_ENDIAN,

    /** 小端（低位字节在前，x86 / 游戏 erbc 容器口径）。 */
    LITTLE_ENDIAN,
}
