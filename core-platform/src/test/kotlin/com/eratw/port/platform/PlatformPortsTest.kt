package com.eratw.port.platform

import com.eratw.port.platform.jvm.JvmClockPort
import com.eratw.port.platform.jvm.JvmCompressionPort
import com.eratw.port.platform.jvm.JvmFileSystemPort
import com.eratw.port.platform.jvm.JvmHashingPort
import com.eratw.port.platform.jvm.JvmLogPort
import com.eratw.port.platform.jvm.JvmTextCodecPort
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
        val ports = PlatformPorts(files, text, compression, hashing, clock, log)
        assertSame(files, ports.files)
        assertSame(text, ports.text)
        assertSame(compression, ports.compression)
        assertSame(hashing, ports.hashing)
        assertSame(clock, ports.clock)
        assertSame(log, ports.log)
    }
}
