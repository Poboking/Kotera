package com.kotera.port.core.host

import com.kotera.port.spi.ByteReader
import com.kotera.port.spi.ByteWriter

/**
 * core-vm 字节面补全（K1-P2）：[ByteReader]/[ByteWriter] 未覆盖、但清单内编解码调用点
 * 实际使用的原版 `DataInput/Output` 原语。每个成员都对应既有调用点，不预设用途。
 *
 * 端序与 [ByteWriter]/[ByteReader] 一致（缺省大端；小端由构造参数选择）。
 * 截断/越界仍由 [ByteReader] 的边界闸抛 [IllegalArgumentException]，与其余读原语同口径。
 */

/**
 * 等价 `DataOutput.writeBoolean`：true 写 `0x01`、false 写 `0x00`（单字节）。
 *
 * 调用点：`JobSchedulerStateCodec` 任务实例的 payload 存在旗标。
 */
fun ByteWriter.writeBoolean(value: Boolean) {
    writeByte(if (value) 1 else 0)
}

/**
 * 等价 `DataInput.readBoolean`：读到非 0 字节即 true。
 *
 * 调用点：`JobSchedulerStateCodec` 任务实例的 payload 存在旗标。
 */
fun ByteReader.readBoolean(): Boolean = readUnsignedByte() != 0
