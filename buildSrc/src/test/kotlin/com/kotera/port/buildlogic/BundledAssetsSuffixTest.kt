package com.kotera.port.buildlogic

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * noCompress 后缀表的两个反向口径：
 * - `txt` 永不进表（`bad/` 6,572 帧 × 42.9 MiB 走 DEFLATE，APK 省约 40 MiB）；
 * - 其余文本后缀（csv/xml/als）仍按语料扫描进表，保持 STORED 的既有幂等口径。
 */
class BundledAssetsSuffixTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `txt 永不进 noCompress`() {
        val root = tmp.newFolder("game")
        File(root, "bad").mkdirs()
        File(root, "bad/bad_apple1.txt").writeText("frame")
        File(root, "resources").mkdirs()
        File(root, "resources/readme.txt").writeText("x")
        File(root, "emuera.config").writeText("k:v")

        val suffixes = bundledSuffixes(root, stagedDataDirs(includeBadFrames = true), stagedConfigFiles)

        assertFalse("bad/ 帧是 42.9 MiB 纯文本，必须 DEFLATE：$suffixes", "txt" in suffixes)
        assertTrue("config 仍要 STORED：$suffixes", "config" in suffixes)
    }

    @Test
    fun `其他文本后缀仍按语料扫进表`() {
        val root = tmp.newFolder("game")
        File(root, "CSV").mkdirs()
        File(root, "CSV/a.csv").writeText("x")
        File(root, "CSV/a.als").writeText("x")
        File(root, "plugins").mkdirs()
        File(root, "plugins/a.xml").writeText("<x/>")

        val suffixes = bundledSuffixes(root, listOf("CSV", "plugins"), emptyList())

        assertTrue("csv：$suffixes", "csv" in suffixes)
        assertTrue("als：$suffixes", "als" in suffixes)
        assertTrue("xml：$suffixes", "xml" in suffixes)
    }
}
