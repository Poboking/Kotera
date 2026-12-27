package com.kotera.port.core.mod

import com.kotera.port.core.host.SoundResourcePaths
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 覆盖素材安全闸的钉子（Wave 2E）：生产聚合口 [EraA3AssetOverlay.collect] 与消费面
 * [EraA3AssetOverlay.Target.resolveSafeFile] / [SoundResourcePaths.resolveInGameRoot]
 * 必须**同一道闸**判可信，任一不可信即 fail-closed 回落官方素材。
 *
 * 反向证明（交付消息记录）：把 resolveSafePackageAsset 的符号链接 / canonical 包含性
 * 两条判据摘掉 ⇒ 逃逸用例红；把「超字节上限」摘掉 ⇒ 超限用例红；把生产 collect 的
 * 逐条过闸摘掉 ⇒ 缺文件条目会被采信，丢弃用例红。
 *
 * 夹具一律临时目录 + finally 清理，不碰真实游戏目录；符号链接建不出来（老 Windows /
 * 无权限）时该用例直接返回，不制造假绿（同 [ModResourceStoreTest] 口径）。
 */
class EraA3AssetOverlayTest {

    private fun withTempRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("kotera-asset-gate").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun rt2Of(root: File): File = File(root, "mods/rt2")

    private fun writeSidecar(root: File, packageId: String, entries: List<ModDx3AssetMap.Entry>) {
        val rt2 = rt2Of(root).apply { mkdirs() }
        File(rt2, packageId + ModDx3AssetMap.SIDECAR_EXTENSION)
            .writeText(ModDx3AssetMap.encode(packageId, entries))
    }

    private fun writeAsset(
        root: File,
        packageId: String,
        modName: String,
        bytes: ByteArray = byteArrayOf(1, 2, 3),
    ): File {
        val target = File(File(rt2Of(root), packageId + ModResourceStore.ASSET_DIR_SUFFIX), modName)
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        return target
    }

    private fun sprite(official: String, modName: String) =
        ModDx3AssetMap.Entry(ModDx3AssetMap.Kind.SPRITE, official, modName)

    private fun bgm(official: String, modName: String) =
        ModDx3AssetMap.Entry(ModDx3AssetMap.Kind.BGM, official, modName)

    @Test
    fun 合法覆盖经单源安全闸命中且图像音频两面一致() {
        withTempRoot { root ->
            writeSidecar(
                root,
                "mod.a",
                listOf(sprite("A_1", "sprites/a.png"), bgm("gamebgm/x.mp3", "bgm/x.mp3")),
            )
            val spriteFile = writeAsset(root, "mod.a", "sprites/a.png")
            writeAsset(root, "mod.a", "bgm/x.mp3")

            val map = EraA3AssetOverlay.collect(rt2Of(root), listOf("mod.a"))

            val spriteTarget = assertNotNull(map.sprite("A_1"), "合法覆盖必须命中")
            assertEquals(
                spriteFile.canonicalFile,
                assertNotNull(spriteTarget.resolveSafeFile(root)).canonicalFile,
            )
            val soundFile = assertNotNull(
                SoundResourcePaths.resolveInGameRoot(root.toString(), "gamebgm/X.MP3", map),
                "BGM 大小写不敏感命中并过闸",
            )
            assertEquals(
                File(root, "mods/rt2/mod.a.assets/bgm/x.mp3").canonicalFile, File(soundFile).canonicalFile,
            )
        }
    }

    @Test
    fun 穿越名绝对名与非法包名一律拒绝() {
        withTempRoot { root ->
            assertNull(resolveSafePackageAsset(root, "mod.a", "../evil.png"), "父目录穿越")
            assertNull(resolveSafePackageAsset(root, "mod.a", "/etc/passwd"), "绝对路径")
            assertNull(resolveSafePackageAsset(root, "mod.a", "a\b.png"), "反斜杠")
            assertNull(resolveSafePackageAsset(root, "..", "x.png"), "包名漂浮")
            assertNull(resolveSafePackageAsset(root, "mod.a", ""), "空资源名")
        }
    }

    @Test
    fun 超字节上限被拒且显式放宽后放行() {
        withTempRoot { root ->
            writeAsset(root, "mod.a", "sprites/big.png", ByteArray(32))
            assertNull(
                resolveSafePackageAsset(root, "mod.a", "sprites/big.png", maxFileBytes = 16),
                "超上限必须 fail-closed",
            )
            assertNotNull(
                resolveSafePackageAsset(root, "mod.a", "sprites/big.png", maxFileBytes = 64),
                "放宽上限后同一文件放行（闸按参数判定，不是硬编码）",
            )
        }
    }

    @Test
    fun 目标缺失或包目录缺失即fail_closed() {
        withTempRoot { root ->
            assertNull(resolveSafePackageAsset(root, "mod.a", "sprites/a.png"), "包资源目录缺失")
            writeSidecar(root, "mod.a", listOf(sprite("A_1", "sprites/a.png")))
            assertNull(resolveSafePackageAsset(root, "mod.a", "sprites/a.png"), "侧车声明了但盘上没文件")
        }
    }

    @Test
    fun 符号链接文件逃逸游戏根即拒绝() {
        withTempRoot { root ->
            val outsideDir = Files.createTempDirectory("kotera-asset-gate-out").toFile()
            try {
                val secret = File(outsideDir, "secret.png").apply { writeBytes(byteArrayOf(9)) }
                val link = File(
                    File(rt2Of(root), "mod.a" + ModResourceStore.ASSET_DIR_SUFFIX),
                    "sprites/leak.png",
                )
                link.parentFile?.mkdirs()
                // 无符号链接特权（Windows 非管理员 / 未开开发者模式）时跳过，不制造假绿。
                val denied = runCatching {
                    Files.createSymbolicLink(link.toPath(), secret.toPath())
                }.isFailure
                if (denied) return@withTempRoot
                assertNull(resolveSafePackageAsset(root, "mod.a", "sprites/leak.png"), "符号链接逃逸必须拒绝")
            } finally {
                outsideDir.deleteRecursively()
            }
        }
    }

    @Test
    fun 包资源目录本身是符号链接即拒绝() {
        withTempRoot { root ->
            val outsideDir = Files.createTempDirectory("kotera-asset-gate-dirlink").toFile()
            try {
                File(outsideDir, "sprites/ok.png").apply {
                    parentFile?.mkdirs()
                    writeBytes(byteArrayOf(7))
                }
                val rt2 = rt2Of(root).apply { mkdirs() }
                val link = File(rt2, "mod.a" + ModResourceStore.ASSET_DIR_SUFFIX)
                val denied = runCatching {
                    Files.createSymbolicLink(link.toPath(), outsideDir.toPath())
                }.isFailure
                if (denied) return@withTempRoot
                assertNull(resolveSafePackageAsset(root, "mod.a", "sprites/ok.png"), "目录符号链接必须拒绝")
            } finally {
                outsideDir.deleteRecursively()
            }
        }
    }

    @Test
    fun 生产聚合丢弃不可信条目并保留可信条目() {
        withTempRoot { root ->
            writeSidecar(
                root,
                "mod.a",
                listOf(sprite("A_1", "sprites/good.png"), sprite("A_2", "sprites/missing.png")),
            )
            writeAsset(root, "mod.a", "sprites/good.png")
            val warnings = mutableListOf<String>()

            val map = EraA3AssetOverlay.collect(rt2Of(root), listOf("mod.a"), warnings::add)

            assertNotNull(map.sprite("A_1"), "可信条目保留")
            assertNull(map.sprite("A_2"), "盘上缺文件的条目必须被闸丢掉")
            assertTrue(warnings.any { it.contains("WARN") }, "被拒必须留 WARN：" + warnings)
        }
    }

    @Test
    fun rt2目录不在mods下即整表fail_closed() {
        withTempRoot { root ->
            val stray = Files.createTempDirectory("kotera-asset-gate-stray").toFile()
            try {
                val warnings = mutableListOf<String>()
                val map = EraA3AssetOverlay.collect(stray, listOf("mod.a"), warnings::add)
                assertNull(map.sprite("A_1"))
                assertNull(map.sound("gamebgm/x.mp3"))
                assertTrue(warnings.any { it.contains("WARN") }, "推不出 gameRoot 必须留 WARN：" + warnings)
            } finally {
                stray.deleteRecursively()
            }
        }
    }
}
