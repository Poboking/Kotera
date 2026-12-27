package com.kotera.port.core.patch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val SCREENS_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

/**
 * RT2MANIFEST/9 的 screens 段（v25 渲染开放面）：
 * - 带侧车指针才升 /9，段落在末尾、恒 2 行，往返无损；
 * - 不带指针的包仍按 /3 至 /8 既有规则落盘（首行与段表逐位不变，不出现 screens 段）；
 * - 读侧 fail-closed：sha 非法 / 文件名与包名不符 / 缺段 / 段内多余行都带行号拒载。
 */
class ManifestCodecScreensTest {

    private fun withScreens(packageId: String = "mod.render"): ModuleDescriptor = ModuleDescriptor(
        packageId = packageId,
        screenManifest = ScreenManifestRef("$packageId.screens", SCREENS_SHA),
    )

    private fun text(d: ModuleDescriptor): String = String(ManifestCodec.encode(d), Charsets.UTF_8)

    private fun lines(d: ModuleDescriptor): MutableList<String> = text(d).split("\n").dropLast(1).toMutableList()

    @Test
    fun `带屏声明指针时升 9 且末段恒两行`() {
        val d = withScreens()
        val lines = lines(d)
        assertEquals("RT2MANIFEST/9", lines.first(), "带 screens 侧车的包必须升到 /9")
        assertTrue(lines.contains("@screens"), "screens 段必须写在段表末尾")
        val head = lines.indexOf("@screens")
        assertEquals("S" + hex("mod.render.screens"), lines[head + 1], "第 1 行是侧车文件名")
        assertEquals("S" + hex(SCREENS_SHA), lines[head + 2], "第 2 行是内容 sha256")
        assertEquals("/", lines[head + 3], "screens 段只有 2 行")
        assertEquals(23, lines.count { it.startsWith("@") }, "段数 = /8 的 22 段 + screens")
    }

    @Test
    fun `带屏声明指针的 9 档往返无损`() {
        val d = withScreens()
        val decoded = ManifestCodec.decode(ManifestCodec.encode(d))
        assertEquals(d, decoded, "screens 指针必须原样往返")
    }

    @Test
    fun `9 档按前缀段恒在场口径写空 write-grants 与空 settings`() {
        val lines = lines(withScreens())
        val grants = lines.indexOf("@write-grants")
        assertTrue(grants > 0, "/9 必须沿用 /8 的前缀段恒在场口径")
        assertEquals("I0", lines[grants + 1], "空授权表写计数 0")
        val settings = lines.indexOf("@settings")
        assertEquals("I0", lines[settings + 1], "空设置表写计数 0")
    }

    @Test
    fun `无屏声明指针仍按 8 档落盘且不出现 screens 段`() {
        val d = ModuleDescriptor(
            packageId = "mod.grants",
            writeGrants = listOf(WriteGrantDeclaration("G_STATE", isStr = false)),
        )
        val lines = lines(d)
        assertEquals("RT2MANIFEST/8", lines.first())
        assertTrue(lines.none { it == "@screens" }, "未带指针的包不许凭空多出 screens 段")
    }

    @Test
    fun `无屏声明指针的空包仍是 3 档`() {
        val lines = lines(ModuleDescriptor(packageId = "mod.empty"))
        assertEquals("RT2MANIFEST/3", lines.first())
        assertTrue(lines.none { it == "@screens" })
    }

    @Test
    fun `大写 sha256 在读侧带行号拒载`() {
        val bytes = ManifestCodec.encode(withScreens())
        val broken = String(bytes, Charsets.UTF_8)
            .replace(hex(SCREENS_SHA), hex(SCREENS_SHA.uppercase()))
            .toByteArray(Charsets.UTF_8)
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(broken) }
        assertTrue(e.message.orEmpty().contains("第 "), "失败必须带行号：${e.message}")
    }

    @Test
    fun `侧车文件名与包名不符时带行号拒载`() {
        val bytes = ManifestCodec.encode(withScreens())
        val broken = String(bytes, Charsets.UTF_8)
            .replace("S" + hex("mod.render.screens"), "S" + hex("other.screens"))
            .toByteArray(Charsets.UTF_8)
        val e = assertFailsWith<ManifestFormatException> { ManifestCodec.decode(broken) }
        assertTrue(
            e.message.orEmpty().contains(".screens"),
            "必须点名侧车文件名约束：${e.message}",
        )
    }

    @Test
    fun `9 档缺 screens 段时拒载`() {
        val all = lines(withScreens())
        val head = all.indexOf("@screens")
        val truncated = (all.subList(0, head) + "/").joinToString("\n") + "\n"
        assertFailsWith<ManifestFormatException> {
            ManifestCodec.decode(truncated.toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun `screens 段内多余行时拒载`() {
        val all = lines(withScreens())
        val head = all.indexOf("@screens")
        all.add(head + 3, "S" + hex("extra"))
        val broken = all.joinToString("\n") + "\n"
        val e = assertFailsWith<ManifestFormatException> {
            ManifestCodec.decode(broken.toByteArray(Charsets.UTF_8))
        }
        assertTrue(e.message.orEmpty().contains("段尾"), "必须报段尾不符：${e.message}")
    }

    @Test
    fun `构造期就拒绝与包名不符的侧车指针`() {
        assertFailsWith<IllegalArgumentException> {
            ModuleDescriptor(
                packageId = "mod.render",
                screenManifest = ScreenManifestRef("other.screens", SCREENS_SHA),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ScreenManifestRef("modrender.screens", SCREENS_SHA.uppercase())
        }
    }

    private fun hex(value: String): String = value.toByteArray(Charsets.UTF_8).joinToString("") {
        "%02x".format(it.toInt() and 0xFF)
    }
}
