package com.eratw.port.core.mech.host

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32

/** 侧车格式错误（魔数 / 版本 / 截断 / 长度越界 / CRC 不符 / 重复段 id / 尾部垃圾）。 */
class MechSidecarException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 侧车容器里的一段：`id` + `version` + `payload`。
 *
 * 未知段（catalog 里没有对应机制）**按原样**保留成 [MechSection]，写回时逐字节带回 ——
 * 这是「换一版机制清单不丢别人的档」的唯一保证。
 */
class MechSection(
    val id: String,
    val version: Int,
    val payload: ByteArray,
)

/** 读侧结果。 [Missing] 与 [Corrupt] 必须分开：前者是空态，后者是 fail-closed。 */
sealed interface MechSidecarLoad {
    /** 文件不在位（或零字节）：**空态**，不是错误（判据 ⑥）。 */
    object Missing : MechSidecarLoad

    /** 读成功；段按文件序给出，是否已知由调用方判。 */
    class Loaded(val sections: List<MechSection>) : MechSidecarLoad

    /** 容器坏了：调用方必须 fail-closed，且**不许**拿新内容盖掉旧档（判据 ③）。 */
    class Corrupt(val reason: String) : MechSidecarLoad
}

/**
 * 机制存档侧车 `mech.bin` 的容器编解码（契约 `CONTRACT-HIMERA-W2` 的 §3-M0）。
 *
 * ## 为什么不进 `SaveData` / `SaveFormat`
 *
 * 那会把 917 条全局条目对账整体漂移（进一条字段就要重钉全部对账基线）。机制层的持久态是
 * **可丢弃的软状态**，用独立侧车文件跟存档槽走：坏了、缺了、版本不认，都只影响机制，不影响
 * 玩家能不能读档。侧车门禁由此而来：
 *
 * - **写入是原子的**：先落同目录临时文件再 `ATOMIC_MOVE`，断电不会留半个容器；
 * - **读坏不写**：坏容器的判定由宿主记账（[MechanicHost] 的 save-blocked），本类只负责如实报；
 * - **未知段原样带回**：更新机制清单后，旧档里别人写的段不参与解码、但逐字节写回（判据 ②）。
 *
 * ## 容器布局（大端，与 Kotlin/JVM 默认 `DataOutputStream` 一致）
 *
 * ```
 * magic       8 字节  'H' 'M' 'R' 'M' 'E' 'C' 'H' '1'
 * 容器版本     i32     当前 1
 * 段数         i32     [0, 4096]
 * 段 × N：
 *   id 字节数  i32     (0, 512]
 *   id         UTF-8
 *   version    i32
 *   payload    i32 长度 + 字节，(0, 16 MiB]
 *   CRC32      i32     覆盖「id 字节数 .. payload 末字节」这一段 body
 * ```
 *
 * 尾部多一个字节也算坏（前向兼容靠升容器版本，不靠「读不懂就跳过」）。
 */
class MechSaveSidecar {
    /**
     * 把段表编码成容器字节。
     *
     * @throws IllegalArgumentException 段表本身不合法（空 id / 重复 id / payload 超上限）。
     */
    fun encode(sections: List<MechSection>): ByteArray {
        require(sections.size <= MAX_SECTIONS) { "段数超上限：${sections.size}" }
        val seen = HashSet<String>(sections.size)
        val buffer = ByteArrayOutputStream(HEADER_BYTES + sections.size * MIN_SECTION_BYTES)
        val out = DataOutputStream(buffer)
        out.write(MAGIC)
        out.writeInt(CONTAINER_VERSION)
        out.writeInt(sections.size)
        for (section in sections) {
            require(section.id.isNotEmpty()) { "段 id 不能为空" }
            require(seen.add(section.id)) { "段 id 重复：${section.id}" }
            writeSection(out, section)
        }
        out.flush()
        return buffer.toByteArray()
    }

    /**
     * 解码容器字节。
     *
     * @throws MechSidecarException 任何形状不符（调用方据此 fail-closed）。
     */
    fun decode(bytes: ByteArray): List<MechSection> {
        if (bytes.size < HEADER_BYTES) fail("容器过短：${bytes.size} 字节")
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val magic = ByteArray(MAGIC.size)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) fail("魔数不匹配（不是 mech.bin）")
        val version = input.readInt()
        if (version != CONTAINER_VERSION) fail("容器版本不认识：$version")
        val count = input.readInt()
        if (count < 0 || count > MAX_SECTIONS) fail("段数越界：$count")
        val sections = ArrayList<MechSection>(count)
        val seen = HashSet<String>(count)
        for (index in 0 until count) {
            val section = try {
                readSection(input)
            } catch (error: IOException) {
                fail("第 $index 段损坏：${error.message}", error)
            }
            if (!seen.add(section.id)) fail("段 id 重复：${section.id}")
            sections.add(section)
        }
        val trailing = input.available()
        if (trailing != 0) fail("尾部多余 $trailing 字节")
        return sections
    }

    /**
     * 读文件：不在位 / 零字节 = [MechSidecarLoad.Missing]，坏容器 = [MechSidecarLoad.Corrupt]。
     *
     * 本方法**不修改**文件（坏容器要留给宿主决定：既不覆盖，也不删除）。
     */
    fun load(path: Path): MechSidecarLoad {
        if (!Files.exists(path)) return MechSidecarLoad.Missing
        return try {
            val bytes = Files.readAllBytes(path)
            when {
                bytes.isEmpty() -> MechSidecarLoad.Missing
                else -> try {
                    MechSidecarLoad.Loaded(decode(bytes))
                } catch (error: MechSidecarException) {
                    MechSidecarLoad.Corrupt(error.message ?: "格式错误")
                }
            }
        } catch (error: IOException) {
            MechSidecarLoad.Corrupt("读取失败：${error.message}")
        }
    }

    /**
     * 原子写文件：同目录临时文件 + `ATOMIC_MOVE`（不支持时退化为 `REPLACE_EXISTING`）。
     *
     * @return 落盘字节数。
     */
    fun save(path: Path, sections: List<MechSection>): Int {
        val bytes = encode(sections)
        val target = path.toAbsolutePath()
        val parent = target.parent ?: throw IOException("侧车路径没有父目录：$target")
        Files.createDirectories(parent)
        val temp = Files.createTempFile(parent, "mech", ".bin.tmp")
        try {
            Files.write(temp, bytes)
            moveInto(temp, target)
        } finally {
            Files.deleteIfExists(temp)
        }
        return bytes.size
    }

    private fun moveInto(temp: Path, target: Path) {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun writeSection(out: DataOutputStream, section: MechSection) {
        require(section.payload.size <= MAX_PAYLOAD_BYTES) {
            "段 ${section.id} payload 超上限：${section.payload.size}"
        }
        val idBytes = section.id.toByteArray(Charsets.UTF_8)
        require(idBytes.size <= MAX_ID_BYTES) { "段 id 过长：${idBytes.size} 字节" }
        val bodyBuffer = ByteArrayOutputStream(idBytes.size + section.payload.size + SECTION_NUMBERS_BYTES)
        val body = DataOutputStream(bodyBuffer)
        body.writeInt(idBytes.size)
        body.write(idBytes)
        body.writeInt(section.version)
        body.writeInt(section.payload.size)
        body.write(section.payload)
        body.flush()
        val bodyBytes = bodyBuffer.toByteArray()
        out.write(bodyBytes)
        out.writeInt(crc32(bodyBytes))
    }

    private fun readSection(input: DataInputStream): MechSection {
        val idLength = input.readInt()
        if (idLength <= 0 || idLength > MAX_ID_BYTES) ioFail("段 id 长度越界：$idLength")
        val idBytes = ByteArray(idLength)
        input.readFully(idBytes)
        val version = input.readInt()
        val payloadLength = input.readInt()
        if (payloadLength < 0 || payloadLength > MAX_PAYLOAD_BYTES) {
            ioFail("段 payload 长度越界：$payloadLength")
        }
        val payload = ByteArray(payloadLength)
        input.readFully(payload)
        val expected = input.readInt()
        val bodyBuffer = ByteArrayOutputStream(idLength + payloadLength + SECTION_NUMBERS_BYTES)
        val body = DataOutputStream(bodyBuffer)
        body.writeInt(idLength)
        body.write(idBytes)
        body.writeInt(version)
        body.writeInt(payloadLength)
        body.write(payload)
        body.flush()
        val actual = crc32(bodyBuffer.toByteArray())
        if (actual != expected) ioFail("段 ${String(idBytes, Charsets.UTF_8)} CRC 不匹配")
        return MechSection(String(idBytes, Charsets.UTF_8), version, payload)
    }

    /** 侧车格式错误的统一出口：让调用点不出现裸 `throw`（便于统一文案与原因链）。 */
    private fun fail(message: String, cause: Throwable? = null): Nothing =
        throw MechSidecarException(message, cause)

    /** 段内截断 / 长度越界的统一出口（IOException 由 [decode] 包成「第 N 段损坏」）。 */
    private fun ioFail(message: String): Nothing = throw IOException(message)

    private fun crc32(bytes: ByteArray): Int {
        val crc = CRC32()
        crc.update(bytes)
        return crc.value.toInt()
    }

    companion object {
        /** 侧车文件名（存档槽旁边）。 */
        const val FILE_NAME: String = "mech.bin"

        /** 魔数：`HMRMECH1`（一眼能在十六进制转储里认出来）。 */
        val MAGIC: ByteArray = byteArrayOf(
            'H'.code.toByte(), 'M'.code.toByte(), 'R'.code.toByte(), 'M'.code.toByte(),
            'E'.code.toByte(), 'C'.code.toByte(), 'H'.code.toByte(), '1'.code.toByte(),
        )

        /** 容器版本；升版必须在 [decode] 里兼容旧版（机制段各自的 [MechSection.version] 另算）。 */
        const val CONTAINER_VERSION: Int = 1

        /** 段数上限：14 个机制 + 余量，够用且能挡住坏文件把内存打爆。 */
        const val MAX_SECTIONS: Int = 4096

        /** 单段 payload 上限（16 MiB）：机制软状态不该到这个量级。 */
        const val MAX_PAYLOAD_BYTES: Int = 16 * 1024 * 1024

        /** 段 id 上限（512 字节 UTF-8）。 */
        const val MAX_ID_BYTES: Int = 512

        private const val HEADER_BYTES = 16
        private const val SECTION_NUMBERS_BYTES = 12
        private const val MIN_SECTION_BYTES = 32
    }
}
