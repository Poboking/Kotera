package com.kotera.port.core.mod

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.code.SlotAddr
import com.kotera.port.core.proc.FuncMeta
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * EMBED v2 端到端接线钉（lane-embedwire 判据 1/2，core-vm 面）：**产线 encode 入口**带资源项
 * 写 v2 资源段 → `decodeFile`（索引 rebind 文件 pread）→ `ModResourceStore.attachEmbeddedResources`
 * → `apiFor` 取件（明文逐字节 = 输入）→ `detachEmbeddedResources` 后回落磁盘通道；
 * 以及判据 2 的容器级对拍：三参 encode 空 resourceInputs = 旧两参形态逐字节相同。
 *
 * 判据锚 = specs 下的 erbm-format 规约 §2.3（段布局/闸/路由）+ §5.1（产线写侧 schema）。
 */
class ModResourceEmbedWireTest {

    @Test
    fun `产线encode带段真包_decodeFile_attach_apiFor取件_detach回落磁盘通道`() {
        withTempRoot { root ->
            val plain = "embedded-payload-αβγ".toByteArray(Charsets.UTF_8)
            val deflatePlain = "deflated-payload-".toByteArray() +
                ByteArray(DEFLATE_TAIL_BYTES) { (it % DEFLATE_BODY_MODULUS).toByte() }
            // 产线 encode 面：三参重载（资源项 → pack → 段）；一条 stored 一条 deflate 覆盖两形。
            val bytes = ErbModuleContainer.encode(
                compiledModule("mod.a"),
                allowSuperCalls = true,
                resourceInputs = listOf(
                    ErbResourceInput("dir/hello.txt", plain),
                    ErbResourceInput("packed.bin", deflatePlain, deflate = true),
                ),
            )
            val container = File(root, "mod.a.erbm").apply { writeBytes(bytes) }
            val decoded = ErbModuleContainer.decodeFile(container)
            val index = assertNotNull(decoded.resources, "v2 有段解码产物必带索引")
            assertEquals(2, index.count)
            assertTrue(index.exists("dir/hello.txt") && index.exists("packed.bin"))

            val diskBytes = "from-disk-channel".toByteArray()
            val store = ModResourceStore(rt2Dir = root)
            writeAsset(root, "mod.a", "disk-only.txt", diskBytes)
            store.attachEmbeddedResources(decoded)
            val api = store.apiFor("mod.a")

            // 段面为单一真相：keys 只含段内条目，磁盘同名/异名不参与（§2.3 路由）。
            assertEquals(listOf("dir/hello.txt", "packed.bin"), api.keys())
            assertContentEquals(plain, api.open("dir/hello.txt"), "stored 条取件 = 输入明文（sha16 取件期判）")
            assertContentEquals(deflatePlain, api.open("packed.bin"), "deflate 条解回明文逐字节一致")
            assertEquals(plain.size.toLong(), api.size("dir/hello.txt"))
            assertEquals(deflatePlain.size.toLong(), api.size("packed.bin"), "deflate 逻辑长度 = 解压长度")
            assertNull(api.open("disk-only.txt"), "段面不读磁盘通道")
            assertNull(api.open("absent.txt"))

            // 卸载/回滚对称面：detach 后 apiFor 回落 .assets 磁盘通道（逐字现行为）。
            store.detachEmbeddedResources("mod.a")
            val diskApi = store.apiFor("mod.a")
            assertEquals(listOf("disk-only.txt"), diskApi.keys())
            assertContentEquals(diskBytes, diskApi.open("disk-only.txt"))
            assertNull(diskApi.open("dir/hello.txt"))
        }
    }

    /** 判据 2（容器级对拍）：空 resourceInputs = 不写段，产物字节与旧两参 encode 逐字相同。 */
    @Test
    fun `产线encode空资源项与旧两参形态逐字节相同`() {
        val withoutResources = ErbModuleContainer.encode(compiledModule("mod.b"), allowSuperCalls = true)
        val withEmptyInputs = ErbModuleContainer.encode(
            compiledModule("mod.b"),
            allowSuperCalls = true,
            resourceInputs = emptyList(),
        )
        assertContentEquals(withoutResources, withEmptyInputs, "无资源项 = 不写段 = 字节零变化")
        assertNull(ErbModuleContainer.decode(withEmptyInputs).resources)
        // 带段重载仍走同一产线头（版本/档位不变），只是签名区之后多出资源段。
        val withSection = ErbModuleContainer.encode(
            compiledModule("mod.b"),
            allowSuperCalls = true,
            resourceInputs = listOf(ErbResourceInput("x.txt", byteArrayOf(1))),
        )
        assertTrue(withSection.size > withEmptyInputs.size, "有资源项才写段")
        assertEquals(1, assertNotNull(ErbModuleContainer.decode(withSection).resources).count)
    }

    /** decodeFile 后取件走文件 pread：容器字节可变（索引已 rebind，读的是盘上文件）。 */
    @Test
    fun `decodeFile后取件读盘上文件而非内存片`() {
        withTempRoot { root ->
            val plain = "pread-payload".toByteArray()
            val container = File(root, "mod.c.erbm")
            container.writeBytes(
                ErbModuleContainer.encode(
                    compiledModule("mod.c"),
                    allowSuperCalls = true,
                    resourceInputs = listOf(ErbResourceInput("a.txt", plain)),
                ),
            )
            val index = assertNotNull(ErbModuleContainer.decodeFile(container).resources)
            assertContentEquals(plain, assertNotNull(index.open("a.txt")))
            // 容器文件被删 = 落盘字节不可读 ⇒ 该条按不可用处理（fail-closed 不炸宿主）。
            assertTrue(container.delete(), "索引不持常驻句柄（裁决 3）：取件后容器可删")
            assertNull(index.open("a.txt"), "文件已删 ⇒ pread 失败 = 该条不可用")
        }
    }

    /** 资源段四类闸在产线 encode 期即拒（D5 双向）：超单条上界整包拒，产物不落半个包。 */
    @Test
    fun `产线encode资源超单条上界时整包拒绝`() {
        val oversized = ByteArray(OVERSIZED_SINGLE_BYTES)
        val e = assertFailsWith<IllegalArgumentException> {
            ErbModuleContainer.encode(
                compiledModule("mod.d"),
                allowSuperCalls = true,
                resourceInputs = listOf(ErbResourceInput("big.bin", oversized)),
            )
        }
        assertTrue(
            e.message.orEmpty().contains("资源段单条超过上界"),
            "encode 期闸文案点名上界：${e.message}",
        )
    }

    // ---- 夹具 ----

    private fun compiledModule(packageId: String): CompiledModule {
        val b = CodeBuilder()
        val entry = b.declareFunction("X", b.here(), arity = 0, slotCount = 1)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 0)
        return CompiledModule(packageId, b.build(entry), listOf(FuncMeta(index = 0, key = "X")))
    }

    private fun writeAsset(root: File, packageId: String, name: String, content: ByteArray) {
        val file = File(root, packageId + ModResourceStore.ASSET_DIR_SUFFIX + "/" + name)
        file.parentFile?.mkdirs()
        file.writeBytes(content)
    }

    private fun withTempRoot(block: (File) -> Unit) {
        val root = kotlin.io.path.createTempDirectory("kotera-embed-wire").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}

/** deflate 条的尾部填充长度与取模底数：制造一段可压缩的伪随机体（const 声明豁免 MagicNumber）。 */
private const val DEFLATE_TAIL_BYTES = 2048
private const val DEFLATE_BODY_MODULUS = 251

/** 超单条上界的负控体积：5 MiB > 4 MiB 闸。 */
private const val OVERSIZED_SINGLE_BYTES = 5 * 1024 * 1024
