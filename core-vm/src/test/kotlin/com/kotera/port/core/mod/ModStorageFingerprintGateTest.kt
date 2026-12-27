package com.kotera.port.core.mod

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.patch.DeclarationSnapshot
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookPhase
import com.kotera.port.modapi.InteractionHookDecl
import com.kotera.port.modapi.InteractionPhase
import com.kotera.port.modapi.JobDecl
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.RuntimeScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MST1 存档段包指纹闸（Wave 2G 防串档）。
 *
 * 钉四件事：
 * 1. **记账时机**：安装成功那一刻就落 [MOD_STORAGE_PACKAGE_FINGERPRINT_KEY]，不等有作者数据 ——
 *    否则「A 写完数据、B 冒名装载」的窗口在第一局就开着；同一实现重启/重装不重写记账值。
 * 2. **旧档兼容**：段里没有指纹的旧档照常放行，放行即补写，作者数据原值可见。
 * 3. **异实现拒载且零破坏**：同 packageId 换一份实现装载 ⇒ 该包不进入生命周期，段内条目逐键保留；
 *    原实现回头再装载，数据与指纹都在（闭环验证拒载路径一个字节都没动）。
 * 4. **按包隔离**：一包指纹不符只拒该包，同批其余包照常装载。
 *
 * 指纹的取值语义（覆盖 packageId + 实现类名、SHA-256 小写 hex）在 [packageFingerprintOf] 的 KDoc，
 * 本套只钉闸门行为；容器自身行为归 ModStorageStoreTest，版本闸归 ModVersionNegotiationTest。
 */
class ModStorageFingerprintGateTest {

    // ---------------- 夹具（照 ModStorageRebindTest 同构，最小化） ----------------

    private fun newKernel(): EntityKernel = EntityKernel(
        schemas = listOf(
            ComponentSchema(
                packageId = "demo",
                name = "Stats",
                fields = listOf(ComponentFieldSpec("hp", ComponentFieldType.INT)),
            ),
        ),
        relationshipSchemas = listOf(RelationshipSchema(name = "PARENT")),
        archetypes = listOf(EntityArchetype("Child", listOf("Stats"))),
    )

    private fun newSnapshot(vararg packages: String): DeclarationSnapshot {
        val registry = DeclarationRegistry()
        for (pkg in packages) {
            registry.addPackage(
                ModDeclarationAdapter.toDescriptor(
                    ModManifest(
                        packageId = pkg,
                        hooks = listOf(HookDecl("COM300", HookPhase.PREFIX)),
                        interactionHooks = listOf(InteractionHookDecl(InteractionPhase.PRE)),
                        jobs = listOf(JobDecl("j1", phase = "DAY_END", firstDay = 0, everyDays = 1)),
                    ),
                ),
            )
        }
        return registry.freeze()
    }

    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true
        override fun submit(action: () -> Unit) = action()
    }

    /** 实现 A：某个包的一份具体实现（类全名进指纹）。 */
    private class ImplA : EraMod {
        override fun onLoad(context: ModContext) = Unit
        override fun onEnable() = Unit
        override fun onDisable() = Unit
        override fun onUnload() = Unit
    }

    /** 实现 B：与 [ImplA] 声明同一个 packageId，但类不同 ⇒ 指纹不同（冒名形态）。 */
    private class ImplB : EraMod {
        override fun onLoad(context: ModContext) = Unit
        override fun onEnable() = Unit
        override fun onDisable() = Unit
        override fun onUnload() = Unit
    }

    private fun newHost(
        vararg packages: String,
        storage: ModStorageStore = ModStorageStore(),
        logs: MutableList<String> = mutableListOf(),
    ): ModRuntimeHost = ModRuntimeHost(
        snapshot = newSnapshot(*packages),
        entityKernel = newKernel(),
        nativeMethods = NativeMethodRegistry(),
        logSink = { logs += it },
        runtime = FakeRuntime(),
        storage = storage,
    )

    private fun readFingerprint(host: ModRuntimeHost, packageId: String): String? =
        host.storage.peekReservedKey(packageId, MOD_STORAGE_PACKAGE_FINGERPRINT_KEY)

    // ---------------- 判据 1：安装即记账、同实现不重写 ----------------

    @Test
    fun `安装成功即落实现指纹且同一实现重启后不重写`() {
        val host = newHost("mod.a")
        assertTrue(host.install(listOf("mod.a" to ImplA())).single().active)
        val recorded = readFingerprint(host, "mod.a")
        assertEquals(packageFingerprintOf("mod.a", ImplA()), recorded, "记账值 = 当前实现的指纹")
        assertTrue(recorded!!.matches(Regex("[0-9a-f]{64}")), "指纹是小写十六进制 SHA-256：$recorded")

        val reloaded = ModStorageStore.load(host.storage.encode(), knownPackages = setOf("mod.a"))
        val host2 = newHost("mod.a", storage = reloaded)
        assertTrue(host2.install(listOf("mod.a" to ImplA())).single().active, "同一实现的新会话必须放行")
        assertEquals(recorded, readFingerprint(host2, "mod.a"), "同实现重装不重写记账值")
    }

    // ---------------- 判据 2：旧档无指纹放行并补写 ----------------

    @Test
    fun `旧档无指纹时放行并补写且作者数据原值可见`() {
        // 模拟加指纹之前落盘的档：段存在、有作者数据、没有 pkgHash。
        val old = ModStorageStore()
        old.activate("mod.a")
        old.apiFor("mod.a").put("k", "v1")
        val host = newHost("mod.a", storage = ModStorageStore.load(old.encode(), knownPackages = setOf("mod.a")))

        assertTrue(host.install(listOf("mod.a" to ImplA())).single().active, "无指纹的旧档按兼容口径放行")
        assertEquals("v1", (host.contextOf("mod.a") as ModContextImpl).storage.get("k"))
        assertEquals(
            packageFingerprintOf("mod.a", ImplA()),
            readFingerprint(host, "mod.a"),
            "放行即补写，下一次装载起就有闸",
        )
    }

    // ---------------- 判据 3：异实现拒载、零破坏、原实现可回装载 ----------------

    @Test
    fun `异实现冒名装载被拒且旧数据整段保留`() {
        val host = newHost("mod.a")
        assertTrue(host.install(listOf("mod.a" to ImplA())).single().active)
        (host.contextOf("mod.a") as ModContextImpl).storage.put("k", "v1")
        val before = host.storage.sectionsSnapshot().single().entries

        val logs = mutableListOf<String>()
        val host2 = newHost(
            "mod.a",
            storage = ModStorageStore.load(host.storage.encode(), knownPackages = setOf("mod.a")),
            logs = logs,
        )
        val refused = host2.install(listOf("mod.a" to ImplB())).single()
        assertFalse(refused.active, "另一个实现冒用同 packageId 必须拒载")
        // 构造段失败不登记 entry（ModRuntimeHostReinstallTest:402 同口径）：失败读数只在报告项上。
        val failure = assertIs<ModPackageFingerprintMismatchException>(refused.failure)
        assertEquals("mod.a", failure.packageId)
        assertEquals(packageFingerprintOf("mod.a", ImplA()), failure.storedFingerprint)
        assertEquals(packageFingerprintOf("mod.a", ImplB()), failure.currentFingerprint)
        assertTrue(logs.any { it.contains("mod.a") && it.contains("存档指纹不符") }, "拒载原因必须上日志")
        assertFalse(host2.storage.isActive("mod.a"), "拒载路径必须把激活位撤掉")

        assertEquals(before, host2.storage.sectionsSnapshot().single().entries, "拒载不动旧数据：段内条目逐键保留")

        // 原实现回头装载：数据与指纹都在，读回仍是原值 —— 拒绝路径零破坏的闭环。
        val host3 = newHost(
            "mod.a",
            storage = ModStorageStore.load(host2.storage.encode(), knownPackages = setOf("mod.a")),
        )
        assertTrue(host3.install(listOf("mod.a" to ImplA())).single().active, "原实现必须仍能装载回旧数据")
        assertEquals("v1", (host3.contextOf("mod.a") as ModContextImpl).storage.get("k"))
    }

    // ---------------- 判据 4：按包隔离 ----------------

    @Test
    fun `一包指纹不符不阻断同批其他包装载`() {
        val seeded = ModStorageStore()
        seeded.activate("mod.a")
        seeded.putReservedKey("mod.a", MOD_STORAGE_PACKAGE_FINGERPRINT_KEY, packageFingerprintOf("mod.a", ImplA()))
        seeded.apiFor("mod.a").put("k", "v1")

        val host = newHost(
            "mod.a",
            "mod.b",
            storage = ModStorageStore.load(seeded.encode(), knownPackages = setOf("mod.a", "mod.b")),
        )
        val states = host.install(listOf("mod.a" to ImplB(), "mod.b" to ImplA()))
        val refused = states.single { it.packageId == "mod.a" }
        assertFalse(refused.active)
        assertTrue(states.single { it.packageId == "mod.b" }.active, "别的包照常进入生命周期")
        assertIs<ModPackageFingerprintMismatchException>(refused.failure)

        val contextB = host.contextOf("mod.b") as ModContextImpl
        contextB.storage.put("bk", "bv")
        assertEquals("bv", contextB.storage.get("bk"))
    }

    // ---------------- 判据 5：读侧容忍缺段/墓碑，只收保留前缀 ----------------

    @Test
    fun `读指纹容忍缺段与墓碑且只走保留前缀`() {
        val store = ModStorageStore()
        assertNull(store.peekReservedKey("mod.none", MOD_STORAGE_PACKAGE_FINGERPRINT_KEY), "缺段 = 无记录（旧档口径）")

        store.sections["mod.tomb"] = mutableMapOf(MOD_STORAGE_PACKAGE_FINGERPRINT_KEY to null)
        assertNull(store.peekReservedKey("mod.tomb", MOD_STORAGE_PACKAGE_FINGERPRINT_KEY), "墓碑不参与比对")

        assertFailsWith<IllegalArgumentException> { store.peekReservedKey("mod.a", "plain.key") }

        assertNotEquals(packageFingerprintOf("mod.a", ImplA()), packageFingerprintOf("mod.b", ImplA()), "身份含 packageId")
        assertNotEquals(packageFingerprintOf("mod.a", ImplA()), packageFingerprintOf("mod.a", ImplB()), "身份含实现类名")
    }

    // ---------------- 判据 6：失败回滚对称清理未落数据的瞬态指纹 ----------------

    @Test
    fun `首次安装失败且未写作者数据时回滚清理瞬态指纹允许重装其他实现`() {
        val host = newHost("mod.a")
        val failingMod = object : EraMod {
            override fun onLoad(context: ModContext) = Unit
            override fun onEnable() = error("故意在 onEnable 抛异常")
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        assertFalse(host.install(listOf("mod.a" to failingMod)).single().active)
        assertNull(readFingerprint(host, "mod.a"), "未落任何数据时失败回滚必须撤掉瞬态指纹")
        assertTrue(host.install(listOf("mod.a" to ImplB())).single().active, "清理后应允许重装其他实现")
    }

    @Test
    fun `首次安装 onLoad 已写作者数据后失败时保留指纹守住归属`() {
        val host = newHost("mod.a")
        val dirtyFailingMod = object : EraMod {
            override fun onLoad(context: ModContext) {
                context.storage.put("dirty", "1")
            }

            override fun onEnable() = error("写完数据后在 onEnable 抛异常")
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }
        assertFalse(host.install(listOf("mod.a" to dirtyFailingMod)).single().active)
        assertEquals(
            packageFingerprintOf("mod.a", dirtyFailingMod),
            readFingerprint(host, "mod.a"),
            "已写入作者数据时必须保留指纹，避免后续异实现串档",
        )
        val refused = host.install(listOf("mod.a" to ImplB())).single()
        assertFalse(refused.active)
        assertIs<ModPackageFingerprintMismatchException>(refused.failure)
    }
}
