package com.eratw.port.platform

import com.eratw.port.platform.jvm.JvmHashingPort
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class JvmHashingPortTest {

    private val hashing = JvmHashingPort()

    @Test
    fun `sha256 abc 已知向量`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hashing.sha256Hex("abc".toByteArray()),
        )
    }

    @Test
    fun `sha256 原始字节长度 32`() {
        assertEquals(32, hashing.sha256("abc".toByteArray()).size)
    }
}
