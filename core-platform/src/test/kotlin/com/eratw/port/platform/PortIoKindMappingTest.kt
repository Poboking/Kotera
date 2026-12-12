package com.eratw.port.platform

import com.eratw.port.platform.jvm.JvmFileSystemPort
import com.eratw.port.platform.jvm.classifyIo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * E1 错误分类映射单测（CONTRACT-KMP-IOS-2 §2.5 E1）。
 *
 * MISSING / EXISTS 走真实文件系统条件（缺失读取、不覆盖 move 撞已存在目标）；
 * DENIED / OTHER 在分类函数层用真实异常类型断言（跨平台稳定的权限造数不可靠，
 * 分类逻辑本身是生产代码，喂真实 `AccessDeniedException` / `IOException` 即覆盖 instanceof 映射）。
 */
class PortIoKindMappingTest {

    private val fs = JvmFileSystemPort()

    @TempDir
    lateinit var dir: Path

    @Test
    fun `缺失文件 readBytes 映射 MISSING`() {
        val ex = assertFailsWith<PortIoException> {
            fs.readBytes(dir.resolve("does-not-exist.txt").toString())
        }
        assertEquals(PortIoKind.MISSING, ex.kind)
    }

    @Test
    fun `AccessDeniedException 映射 DENIED`() {
        assertEquals(PortIoKind.DENIED, classifyIo(AccessDeniedException("denied")))
    }

    @Test
    fun `目标已存在且 replace=false 的 move 映射 EXISTS`() {
        val src = dir.resolve("src.txt")
        val dst = dir.resolve("dst.txt")
        fs.writeBytes(src.toString(), "a".toByteArray())
        fs.writeBytes(dst.toString(), "b".toByteArray())

        val ex = assertFailsWith<PortIoException> {
            fs.move(src.toString(), dst.toString(), replace = false)
        }
        assertEquals(PortIoKind.EXISTS, ex.kind)
    }

    @Test
    fun `普通 IOException 映射 OTHER`() {
        assertEquals(PortIoKind.OTHER, classifyIo(IOException("boom")))
    }
}
