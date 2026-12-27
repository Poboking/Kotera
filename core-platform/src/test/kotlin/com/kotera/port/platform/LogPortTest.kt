package com.kotera.port.spi
import com.kotera.port.spi.jvm.JvmClockPort
import com.kotera.port.spi.jvm.JvmLockPort
import com.kotera.port.spi.jvm.JvmExecutorPort
import com.kotera.port.spi.jvm.JvmHostEnvPort
import com.kotera.port.spi.jvm.JvmCompressionPort
import com.kotera.port.spi.jvm.JvmFileSystemPort
import com.kotera.port.spi.jvm.JvmHashingPort
import com.kotera.port.spi.jvm.JvmTextCodecPort
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * E2 LogPort 命中点可注入（CONTRACT-KMP-IOS-2 §2.5 E2）。
 *
 * 用记录型实现替代 `java.util.logging`，断言 `ModPatchLoader` 那类调用面
 * （tag + warn/info/error 三档 + error 异常链）能经 [PlatformPorts] 注入并被取到。
 */
class LogPortTest {

    private class RecordingLogPort : LogPort {
        data class Entry(
            val level: String,
            val tag: String,
            val message: String,
            val cause: Throwable?,
        )

        val entries = mutableListOf<Entry>()

        override fun warn(tag: String, message: String) {
            entries.add(Entry("WARN", tag, message, null))
        }

        override fun info(tag: String, message: String) {
            entries.add(Entry("INFO", tag, message, null))
        }

        override fun error(tag: String, message: String, cause: Throwable?) {
            entries.add(Entry("ERROR", tag, message, cause))
        }
    }

    @Test
    fun `PlatformPorts 注入 LogPort 且三档带 tag 与异常链`() {
        val log = RecordingLogPort()
        val ports = PlatformPorts(
            JvmFileSystemPort(),
            JvmTextCodecPort(),
            JvmCompressionPort(),
            JvmHashingPort(),
            JvmClockPort(),
            log,
            JvmLockPort(),
            JvmExecutorPort(),
            JvmHostEnvPort(),
        )
        assertSame(log, ports.log)

        val cause = RuntimeException("boom")
        ports.log.warn("ModPatchLoader", "warn-msg")
        ports.log.info("ModPatchLoader", "info-msg")
        ports.log.error("ModPatchLoader", "error-msg", cause)

        assertEquals(3, log.entries.size)
        assertEquals(listOf("WARN", "INFO", "ERROR"), log.entries.map { it.level })
        assertEquals(listOf("ModPatchLoader"), log.entries.map { it.tag }.distinct())
        assertEquals("warn-msg", log.entries[0].message)
        assertEquals("info-msg", log.entries[1].message)
        assertEquals("error-msg", log.entries[2].message)
        assertSame(cause, log.entries[2].cause)
    }
}
