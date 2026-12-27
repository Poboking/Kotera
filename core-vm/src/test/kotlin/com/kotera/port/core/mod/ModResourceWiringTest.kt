package com.kotera.port.core.mod

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.code.SlotAddr
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.RuntimeScheduler
import com.kotera.port.modapi.modDeclarations
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * mod 资源面的**宿主装配**钉子（task-24）：`ModRuntimeHost.resources` 在 `onLoad` 之前
 * adopt 到每个 context，未注入时 `context.resources` 显式 fail-closed。
 *
 * 反向证明（交付消息记录）：把 [ModRuntimeHost.install] 里
 * `resources?.let { context.resourceApi = it.apiFor(packageId) }` 摘掉 ⇒ 判据 1/3 立红
 * （退化成 fail-closed）；把 [ModContext.resources] 的接口缺省实现改成返回空表 ⇒ 判据 2 红。
 */
class ModResourceWiringTest {

    private fun withTempRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("kotera-mod-res-wiring").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writeAsset(root: File, packageId: String, name: String, text: String) {
        val file = File(root, packageId + ModResourceStore.ASSET_DIR_SUFFIX + "/" + name)
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    private fun newSnapshot(vararg packages: String): DeclarationSnapshot {
        val registry = DeclarationRegistry()
        for (pkg in packages) {
            registry.addPackage(ModDeclarationAdapter.toDescriptor(modDeclarations(pkg, version = "1.0") {}))
        }
        return registry.freeze()
    }

    private fun newHost(vararg packages: String): ModRuntimeHost = ModRuntimeHost(
        snapshot = newSnapshot(*packages),
        entityKernel = EntityKernel(
            schemas = emptyList(),
            relationshipSchemas = emptyList(),
            archetypes = emptyList(),
        ),
        nativeMethods = NativeMethodRegistry(),
        logSink = {},
        runtime = FakeRuntime(),
    )

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true

        override fun submit(action: () -> Unit) = action()
    }

    private class ScriptedMod(private val script: (ModContext) -> Unit) : EraMod {
        override fun onLoad(context: ModContext) = script(context)

        override fun onEnable() = Unit

        override fun onDisable() = Unit

        override fun onUnload() = Unit
    }

    @Test
    fun `注入资源存储后onLoad按名读到本包资源`() {
        withTempRoot { root ->
            writeAsset(root, "mod.a", "hello.txt", "hi")
            val host = newHost("mod.a")
            host.resources = ModResourceStore(rt2Dir = root)
            var keys: List<String> = emptyList()
            var content: String? = null
            var packageId: String? = null
            val report = host.install(
                listOf(
                    "mod.a" to ScriptedMod { context ->
                        keys = context.resources.keys()
                        content = context.resources.open("hello.txt")?.let { String(it) }
                        packageId = context.resources.packageId
                    },
                ),
            )
            assertTrue(report.single().active, "注入资源后 mod 必须安装成功：$report")
            assertEquals(listOf("hello.txt"), keys)
            assertEquals("hi", content)
            assertEquals("mod.a", packageId)
        }
    }

    @Test
    fun `两个包各自只读到自己的资源`() {
        withTempRoot { root ->
            writeAsset(root, "mod.a", "id.txt", "A")
            writeAsset(root, "mod.b", "id.txt", "B")
            val host = newHost("mod.a", "mod.b")
            host.resources = ModResourceStore(rt2Dir = root)
            val reads = mutableMapOf<String, String>()
            val report = host.install(
                listOf(
                    "mod.a" to ScriptedMod { reads[it.packageId] = String(it.resources.open("id.txt")!!) },
                    "mod.b" to ScriptedMod { reads[it.packageId] = String(it.resources.open("id.txt")!!) },
                ),
            )
            assertTrue(report.all { it.active }, "两包都应安装成功：$report")
            assertEquals(mapOf("mod.a" to "A", "mod.b" to "B"), reads)
        }
    }

    @Test
    fun `未注入资源存储时contextresources显式fail_closed`() {
        withTempRoot {
            val host = newHost("mod.a")
            var failure: UnsupportedOperationException? = null
            val report = host.install(
                listOf(
                    "mod.a" to ScriptedMod { context ->
                        failure = try {
                            context.resources.keys()
                            null
                        } catch (t: UnsupportedOperationException) {
                            t
                        }
                    },
                ),
            )
            assertTrue(report.single().active, "资源面 fail-closed 不应连带 mod 装配失败：$report")
            val thrown = assertNotNull(failure, "未注入时 context.resources.keys() 必须显式抛")
            assertTrue(thrown.message.orEmpty().contains("资源面未装配"), "错误必须点名装配缺口：${thrown.message}")
            assertTrue(thrown.message.orEmpty().contains("mod.a"), "错误必须点名 packageId：${thrown.message}")
        }
    }

    @Test
    fun `注入存储但包目录缺失时资源面为空且不崩`() {
        withTempRoot { root ->
            val host = newHost("mod.a")
            host.resources = ModResourceStore(rt2Dir = root)
            var keys: List<String>? = null
            var content: ByteArray? = byteArrayOf(1)
            val report = host.install(
                listOf(
                    "mod.a" to ScriptedMod { context ->
                        keys = context.resources.keys()
                        content = context.resources.open("nope.txt")
                    },
                ),
            )
            assertTrue(report.single().active, "缺资源目录 = 空资源面，不应影响装载：$report")
            assertEquals(emptyList<String>(), keys)
            assertEquals(null, content)
        }
    }

    /**
     * 注入①（EMBED v2）：host.resources 带 v2 段 store → context.resources.open()
     * 逐字节读到段内明文；段面为单一真相（.assets 的同名/异名文件都不参与）。
     */
    @Test
    fun `注入v2内嵌资源段后onLoad经context读到段内字节`() {
        withTempRoot { root ->
            writeAsset(root, "mod.a", "disk-only.txt", "disk")
            val embeddedBytes = "embedded-payload".toByteArray()
            val packed = ErbResourceSection.pack(
                "mod.a",
                listOf(ErbResourceInput("embedded.txt", embeddedBytes)),
            )
            val decoded = ErbModuleContainer.decode(
                ErbModuleContainer.encode(v2Module("mod.a", packed)),
            )
            val store = ModResourceStore(rt2Dir = root)
            store.attachEmbeddedResources(decoded)
            val host = newHost("mod.a")
            host.resources = store
            var keys: List<String> = emptyList()
            var content: ByteArray? = byteArrayOf(1)
            val report = host.install(
                listOf(
                    "mod.a" to ScriptedMod { context ->
                        keys = context.resources.keys()
                        content = context.resources.open("embedded.txt")
                    },
                ),
            )
            assertTrue(report.single().active, "v2 段注入不应影响装载：$report")
            assertEquals(listOf("embedded.txt"), keys, "段面为单一真相：磁盘文件不参与")
            assertContentEquals(embeddedBytes, content, "open 逐字节 = 段内明文")
        }
    }

    /**
     * 注入②（EMBED v2）：容器摘要破 ⇒ 装载（decode）抛整包拒、attach 不发生，
     * 资源面到不了 mod（fail-closed 不外溢半成品索引），宿主装配不受波及。
     */
    @Test
    fun `容器摘要破时装载抛且资源面不外溢`() {
        withTempRoot { root ->
            val packed = ErbResourceSection.pack(
                "mod.a",
                listOf(ErbResourceInput("embedded.txt", "payload".toByteArray())),
            )
            val encoded = ErbModuleContainer.encode(v2Module("mod.a", packed))
            val broken = encoded.copyOf()
            broken[10] = (broken[10] + 1).toByte()
            val e = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(broken) }
            assertTrue(e.message!!.contains("SHA-256"), "装载抛（整包拒）：${e.message}")

            val store = ModResourceStore(rt2Dir = root)
            val host = newHost("mod.a")
            host.resources = store
            var content: ByteArray? = byteArrayOf(1)
            val report = host.install(
                listOf(
                    "mod.a" to ScriptedMod { context ->
                        content = context.resources.open("embedded.txt")
                    },
                ),
            )
            assertTrue(report.single().active, "宿主不被破容器波及：$report")
            assertNull(content, "资源面到不了 mod：无内嵌段也无 .assets 文件")
        }
    }

    /** v2 无段（条目数 0）模块 attach 后 [ModResourceStore.apiFor] 回落磁盘通道（T3 宿主面）。 */
    @Test
    fun `注入v2无段模块后context仍走assets磁盘通道`() {
        withTempRoot { root ->
            writeAsset(root, "mod.a", "from-disk.txt", "disk-payload")
            val decoded = ErbModuleContainer.decode(
                ErbModuleContainer.encode(v2Module("mod.a", resources = null)),
            )
            val store = ModResourceStore(rt2Dir = root)
            store.attachEmbeddedResources(decoded)
            val host = newHost("mod.a")
            host.resources = store
            var keys: List<String> = emptyList()
            var content: ByteArray? = byteArrayOf(1)
            val report = host.install(
                listOf(
                    "mod.a" to ScriptedMod { context ->
                        keys = context.resources.keys()
                        content = context.resources.open("from-disk.txt")
                    },
                ),
            )
            assertTrue(report.single().active, "无段 v2 不应影响装载：$report")
            assertEquals(listOf("from-disk.txt"), keys, "N=0 路由 = .assets 磁盘通道")
            assertEquals("disk-payload", content?.let { String(it) })
        }
    }

    /** 带零基线 Program 的最小 v2 模块（供容器 encode/decode 往返夹具用）。 */
    private fun v2Module(packageId: String, resources: ErbResourceIndex? = null): ErbModuleContainer.ErbModule {
        val b = CodeBuilder()
        val entry = b.declareFunction("X", b.here(), arity = 0, slotCount = 1)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 0)
        return ErbModuleContainer.ErbModule(
            packageId = packageId,
            allowSuperCalls = true,
            program = b.build(entry),
            functions = listOf(FuncMeta(index = 0, key = "X")),
            signatures = emptyMap(),
            resources = resources,
        )
    }
}
