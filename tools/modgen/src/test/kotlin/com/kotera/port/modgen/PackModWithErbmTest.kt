package com.kotera.port.modgen

import com.kotera.port.core.mod.ErbModuleContainer
import com.kotera.port.core.patch.ManifestCodec
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `pack-mod --with-erbm` 的收口用例：包根两件套（<pkg>.erbm + <pkg>.manifest）与导入端成品包
 * 合同逐条对齐（身份自洽 + artifact-sha256 钉的是包里那份 .erbm），且不带旗标时行为与老包一致。
 *
 * 断言基准 = `ModFinC3PackagedImport.packagedPairOf` 的识别判据（zip 根级同名主名成对、包内无 .ERB 源）
 * 与 `ManifestCodec` 的线格式；用例只把产物喂给这些生产侧判据，不另写一份。
 */
class PackModWithErbmTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `with-erbm 产出两件套且不再带 ERB 源`() {
        val module = packableModule(tmp)
        val zip = outZip(tmp)
        val run = runPack(module.toString(), "--out", zip.toString(), "--with-erbm")
        assertEquals(0, run.exit, "out=${run.out} err=${run.err}")
        val names = entryNames(zip)
        val erbmName = TEST_PACKAGE_ID + ".erbm"
        val manifestName = TEST_PACKAGE_ID + BuiltinManifestBuild.MANIFEST_EXTENSION
        assertTrue(erbmName in names, "包根缺编译产物：$names")
        assertTrue(manifestName in names, "包根缺随包清单：$names")
        assertTrue(
            names.none { it.endsWith(".ERB", ignoreCase = true) || it.endsWith(".ERH", ignoreCase = true) },
            "成品包不得带 ERB 源（否则导入端按源态处理）：$names",
        )
        assertTrue(TEST_ASSET_README in names, "资源条目不许被剔源带掉：$names")
    }

    @Test
    fun `包内两件套身份自洽且 manifest 钉的是包内 erbm 摘要`() {
        val module = packableModule(tmp)
        val zip = outZip(tmp)
        assertEquals(0, runPack(module.toString(), "--out", zip.toString(), "--with-erbm").exit)
        val erbm = entryBytes(zip, TEST_PACKAGE_ID + ".erbm")
        val container = ErbModuleContainer.decode(erbm)
        assertEquals(TEST_PACKAGE_ID, container.packageId)
        assertTrue(container.allowSuperCalls, "Mod 包编译档（allowSuperCalls=true）")
        val manifest = entryBytes(zip, TEST_PACKAGE_ID + BuiltinManifestBuild.MANIFEST_EXTENSION)
        val descriptor = ManifestCodec.decode(manifest)
        assertEquals(TEST_PACKAGE_ID, descriptor.packageId)
        assertEquals(sha256Hex(erbm), descriptor.artifactSha256, "钉值必须等于包内 .erbm 实际摘要")
    }

    @Test
    fun `不带 with-erbm 时仍是源态包且同输入两次字节一致`() {
        val module = packableModule(tmp)
        val first = outZip(tmp, "out/a.zip")
        val second = outZip(tmp, "out/b.zip")
        val one = runPack(module.toString(), "--out", first.toString())
        val two = runPack(module.toString(), "--out", second.toString())
        assertEquals(0, one.exit, one.err)
        assertEquals(0, two.exit, two.err)
        assertEquals(sha256Of(one), sha256Of(two), "老路径的确定性不许被新旗标带坏")
        assertEquals(
            zipContentDigest(Files.readAllBytes(first)),
            zipContentDigest(Files.readAllBytes(second)),
        )
        val names = entryNames(first)
        assertTrue(TEST_SOURCE in names, "源态包必须带 ERB 源：$names")
        assertTrue(names.none { it.endsWith(".erbm") }, "不带旗标时不许出现编译产物：$names")
        assertTrue(
            names.none { it.endsWith(BuiltinManifestBuild.MANIFEST_EXTENSION) },
            "不带旗标时不许出现随包清单：$names",
        )
    }

    @Test
    fun `只有资源没有 ERB 源时拒绝并点名原因`() {
        val module = scaffoldModule(tmp)
        writeGenerated(module)
        val zip = outZip(tmp)
        val run = runPack(module.toString(), "--out", zip.toString(), "--with-erbm")
        assertEquals(1, run.exit, "out=${run.out} err=${run.err}")
        assertTrue(run.err.contains("需要模块里有 .ERB 源"), run.err)
        assertFalse(Files.exists(zip), "拒绝时不得产出坏包")
    }

    @Test
    fun `字面量与常量声明的设置项随 manifest 落进包里`() {
        val module = packableModule(tmp)
        writeModuleFile(module, SETTINGS_SOURCE, settingsSource())
        val zip = outZip(tmp)
        val run = runPack(module.toString(), "--out", zip.toString(), "--with-erbm")
        assertEquals(0, run.exit, "out=${run.out} err=${run.err}")
        val descriptor = ManifestCodec.decode(
            entryBytes(zip, TEST_PACKAGE_ID + BuiltinManifestBuild.MANIFEST_EXTENSION),
        )
        val keys = descriptor.settings.map { it.key }
        assertTrue("kotera.mymod.volume" in keys && "kotera.mymod.title" in keys, "两条声明都要进清单：$keys")
        val volume = descriptor.settings.first { it.key == "kotera.mymod.volume" }
        assertEquals("50", volume.defaultText(), "常量端点的默认值要解出来")
    }

    @Test
    fun `设置实参解不出真值时整段留空并打 WARN`() {
        val module = packableModule(tmp)
        writeModuleFile(
            module,
            SETTINGS_SOURCE,
            "package kotera.mymod\n\nobject MySettings {\n" +
                "    fun declare(dsl: Any) {\n" +
                "        dsl.intSetting(\"kotera.mymod.volume\", default = computeDefault())\n" +
                "    }\n}\n",
        )
        val zip = outZip(tmp)
        val run = runPack(module.toString(), "--out", zip.toString(), "--with-erbm")
        assertEquals(0, run.exit, "设置抽不出不是打包失败：${run.err}")
        assertTrue(run.out.contains("WARN 设置声明含解不出真值"), run.out)
        val descriptor = ManifestCodec.decode(
            entryBytes(zip, TEST_PACKAGE_ID + BuiltinManifestBuild.MANIFEST_EXTENSION),
        )
        assertTrue(descriptor.settings.isEmpty(), "半份设置不许写进清单：${descriptor.settings}")
    }

    /** EMBED v2 产线接线：包资源项随 .erbm 写进内嵌资源段（name = 前缀后相对路径，明文逐字节）。 */
    @Test
    fun `带资源模块的产物把资源项写进内嵌段且zip条目保留`() {
        val module = packableModule(tmp)
        val nested = "kotera.mymod.assets/data/sub.bin"
        val nestedBytes = "nested-payload".toByteArray()
        writeModuleFile(module, nested, nestedBytes.decodeToString())
        val zip = outZip(tmp)
        val run = runPack(module.toString(), "--out", zip.toString(), "--with-erbm")
        assertEquals(0, run.exit, "out=${run.out} err=${run.err}")
        val container = ErbModuleContainer.decode(entryBytes(zip, TEST_PACKAGE_ID + ".erbm"))
        val resources = assertNotNull(container.resources, "带资源项的产物必须带资源段")
        assertEquals(listOf("README.txt", "data/sub.bin"), resources.keys(), "资源名 = 前缀后相对路径（升序）")
        val readme = module.resolve(TEST_ASSET_DIR).resolve("README.txt")
        assertContentEquals(Files.readAllBytes(readme), resources.open("README.txt"), "README 明文逐字节 = 磁盘文件")
        assertContentEquals(nestedBytes, resources.open("data/sub.bin"), "嵌套资源逐字节一致")
        // zip 资源条目保留（既有钉）：导入端 .assets 通道照旧落盘，运行期路由段优先、磁盘副本是回落源。
        assertTrue(TEST_ASSET_README in entryNames(zip), "资源条目不许被内嵌带掉")
        assertTrue(
            run.out.contains("内嵌资源 2 条进"),
            "带段打包要打一行摘要：${run.out}",
        )
    }

    /** 判据 2（产线对拍）：无资源项 = 不写段 = 产物与接线前同形（resources null + 无摘要行）。 */
    @Test
    fun `无资源模块的 with-erbm 产物不写资源段`() {
        val module = packableModule(tmp)
        module.resolve(TEST_ASSET_DIR).toFile().deleteRecursively()
        val zip = outZip(tmp)
        val run = runPack(module.toString(), "--out", zip.toString(), "--with-erbm")
        assertEquals(0, run.exit, "out=${run.out} err=${run.err}")
        val container = ErbModuleContainer.decode(entryBytes(zip, TEST_PACKAGE_ID + ".erbm"))
        assertNull(container.resources, "无资源项 = 不写段（v2 无段合法形态）")
        assertFalse(run.out.contains("内嵌资源"), "无段产物不打内嵌摘要行：${run.out}")
    }

    /** 骨架之外的额外声明源（样例设置面：一条 int + 一条 str，含 const val 端点与字面量）。 */
    private fun settingsSource(): String =
        "package kotera.mymod\n\n" +
            "object MySettings {\n" +
            "    const val VOLUME = 50L\n" +
            "    const val TITLE_KEY = \"kotera.mymod.title\"\n\n" +
            "    fun declare(dsl: Any) {\n" +
            "        dsl.intSetting(\"kotera.mymod.volume\", default = VOLUME, range = 0L..100L, " +
            "title = \"音量\", description = \"界面音量\")\n" +
            "        dsl.strSetting(TITLE_KEY, default = \"默认标题\", title = \"标题\")\n" +
            "    }\n}\n"

    private companion object {
        const val SETTINGS_SOURCE = "src/main/kotlin/kotera/mymod/MySettings.kt"
    }
}
