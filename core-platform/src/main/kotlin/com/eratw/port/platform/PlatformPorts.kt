package com.eratw.port.platform

/**
 * 端口集合（CONTRACT-KMP-IOS-2 §2.2，§2.5 E2 增第 6 个字段 [log]）。
 *
 * 仅作装配容器；W1-ext 不接进 `BootHosts`（接线归 W4）。
 */
class PlatformPorts(
    val files: FileSystemPort,
    val text: TextCodecPort,
    val compression: CompressionPort,
    val hashing: HashingPort,
    val clock: ClockPort,
    val log: LogPort,
)
