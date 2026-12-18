package com.eratw.port.spi
import com.eratw.port.spi.jvm.JvmClockPort
import com.eratw.port.spi.jvm.JvmCompressionPort
import com.eratw.port.spi.jvm.JvmFileSystemPort
import com.eratw.port.spi.jvm.JvmHashingPort
import com.eratw.port.spi.jvm.JvmLogPort
import com.eratw.port.spi.jvm.JvmTextCodecPort
import com.eratw.port.spi.jvm.JvmLockPort
import com.eratw.port.spi.jvm.JvmExecutorPort
import com.eratw.port.spi.jvm.JvmHostEnvPort
import org.junit.jupiter.api.Test
import kotlin.test.assertSame

class PlatformPortsTest {

    @Test
    fun `PlatformPorts 持有六个端口实例`() {
        val files = JvmFileSystemPort()
        val text = JvmTextCodecPort()
        val compression = JvmCompressionPort()
        val hashing = JvmHashingPort()
        val clock = JvmClockPort()
        val log = JvmLogPort()
        val ports = PlatformPorts(files, text, compression, hashing, clock, log, JvmLockPort(), JvmExecutorPort(), JvmHostEnvPort())
        assertSame(files, ports.files)
        assertSame(text, ports.text)
        assertSame(compression, ports.compression)
        assertSame(hashing, ports.hashing)
        assertSame(clock, ports.clock)
        assertSame(log, ports.log)
    }
}
