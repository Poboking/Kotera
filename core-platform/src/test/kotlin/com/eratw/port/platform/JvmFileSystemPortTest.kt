package com.eratw.port.platform

import com.eratw.port.platform.jvm.JvmFileSystemPort
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmFileSystemPortTest {

    private val fs = JvmFileSystemPort()

    @TempDir
    lateinit var dir: Path

    @Test
    fun `写后读回`() {
        val path = dir.resolve("a.txt").toString()
        fs.writeBytes(path, "hello".toByteArray())
        assertEquals("hello", String(fs.readBytes(path)))
        assertTrue(fs.exists(path))
        assertTrue(fs.isFile(path))
        assertFalse(fs.isDirectory(path))
    }

    @Test
    fun `atomic 覆盖不出现半截且无临时文件残留`() {
        val path = dir.resolve("f.txt").toString()
        fs.writeBytes(path, "old-content".toByteArray(), atomic = true)

        fs.writeBytes(path, "new-content-longer".toByteArray(), atomic = true)
        assertEquals("new-content-longer", String(fs.readBytes(path)))
        assertEquals(listOf("f.txt"), fs.list(dir.toString()))

        fs.writeBytes(path, "short".toByteArray(), atomic = true)
        assertEquals("short", String(fs.readBytes(path)))
        assertEquals(listOf("f.txt"), fs.list(dir.toString()))
    }

    @Test
    fun `atomic=false 直写覆盖`() {
        val path = dir.resolve("direct.txt").toString()
        fs.writeBytes(path, "first".toByteArray(), atomic = false)
        fs.writeBytes(path, "second-longer".toByteArray(), atomic = false)
        assertEquals("second-longer", String(fs.readBytes(path)))
    }

    @Test
    fun `size 不存在返回 -1 且不抛`() {
        assertEquals(-1L, fs.size(dir.resolve("missing").toString()))
    }

    @Test
    fun `list 纯文件名已排序且不存在返回空表`() {
        fs.writeBytes(dir.resolve("c.txt").toString(), "c".toByteArray())
        fs.writeBytes(dir.resolve("a.txt").toString(), "a".toByteArray())
        fs.writeBytes(dir.resolve("b.txt").toString(), "b".toByteArray())
        assertEquals(listOf("a.txt", "b.txt", "c.txt"), fs.list(dir.toString()))
        assertEquals(emptyList<String>(), fs.list(dir.resolve("no-such-dir").toString()))
    }

    @Test
    fun `delete move copy 行为`() {
        val src = dir.resolve("src.txt").toString()
        fs.writeBytes(src, "data".toByteArray())
        assertTrue(fs.delete(src))
        assertFalse(fs.delete(src))

        val a = dir.resolve("a.txt").toString()
        val b = dir.resolve("b.txt").toString()
        fs.writeBytes(a, "move-me".toByteArray())
        fs.move(a, b)
        assertFalse(fs.exists(a))
        assertEquals("move-me", String(fs.readBytes(b)))

        val c = dir.resolve("c.txt").toString()
        fs.copy(b, c)
        assertEquals("move-me", String(fs.readBytes(c)))
    }

    @Test
    fun `createDirectories 建嵌套目录`() {
        val nested = dir.resolve("x/y/z").toString()
        fs.createDirectories(nested)
        assertTrue(fs.isDirectory(nested))
    }

    @Test
    fun `availableBytes 为正`() {
        assertTrue(fs.availableBytes(dir.toString()) > 0L)
    }

    @Test
    fun `fsync 目标不存在静默返回`() {
        fs.fsync(dir.resolve("never-created").toString())
        val existing = dir.resolve("f.txt").toString()
        fs.writeBytes(existing, "x".toByteArray())
        fs.fsync(existing)
    }

    @Test
    fun `tempFile 创建并可删`() {
        val temp = fs.tempFile(dir.toString(), "pre")
        assertTrue(fs.exists(temp))
        assertTrue(fs.delete(temp))
    }
}
