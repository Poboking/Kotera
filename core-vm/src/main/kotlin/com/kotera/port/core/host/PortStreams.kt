package com.kotera.port.core.host

import com.kotera.port.spi.FileStreamPort
import com.kotera.port.spi.jvm.JvmFileStreamPort

/**
 * 流式文件字节端口的缺省工厂（K1 余量收口；与 `proc/BootHosts` 里那组 `default*Port()`
 * 同一口径：装配层的过渡默认值，iOS 侧到位后由宿主注入替换）。
 *
 * 消费方目前两处：`save/SaveFileIo` 的流式写（边产边落盘，避免整份容器物化）与
 * `loader/BootMetadata` 的分块严格解码（49 MB 侧车不许整份进堆）。
 */
fun defaultFileStreamPort(): FileStreamPort = JvmFileStreamPort()
