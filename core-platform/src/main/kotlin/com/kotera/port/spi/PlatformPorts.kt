package com.kotera.port.spi

/**
 * 端口集合（CONTRACT-KMP-IOS-2 §2.2，§2.5 E2 增第 6 个字段 [log]；
 * CONTRACT-KMP-IOS-3 §7.1 增第 7、8 个字段 [lock] / [executor]；
 * K1-P4 增第 9 个字段 [env]（宿主属性 / 环境变量）。
 *
 * 仅作装配容器；W1-ext 不接进 `BootHosts`（接线归 W4 / K1 后续 lane）。
 */
class PlatformPorts(
    val files: FileSystemPort,
    val text: TextCodecPort,
    val compression: CompressionPort,
    val hashing: HashingPort,
    val clock: ClockPort,
    val log: LogPort,
    val lock: LockPort,
    val executor: ExecutorPort,
    val env: HostEnvPort,
)
