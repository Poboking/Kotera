package com.kotera.port.core.e2e

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.EntityKernel
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.fn.NativeMethodRegistry
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.loader.ProgramLoader
import com.kotera.port.core.mod.FunctionHookWiring
import com.kotera.port.core.mod.ModRuntimeHost
import com.kotera.port.core.patch.DeclarationRegistry
import com.kotera.port.core.code.Program
import com.kotera.port.core.proc.GameSession
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.KojoRouteDecision
import com.kotera.port.modapi.ModContext
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.ModValue
import com.kotera.port.modapi.RuntimeScheduler
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 口上四级回退路由在**真实 261111 语料**（erbcc 产物 + 生产 [ProgramLoader]/[GameSession]/真
 * [ModRuntimeHost] 生命周期）下的 e2e 锁（FAMILY-READY M2 = CONTRACT-A2-KOJO-ROUTING 判据 1）。
 *
 * 与 [HookRealCorpusE2ETest] 的分工：那边钉 hook 语义，本文件钉**路由**的四级回退真链——
 * 真语料 `M_KOJO_色情特化_MESSAGE_COM_K16_413`（蕾米莉亚色情特化 v1.4.1 `日常系指令.ERB:6302`
 * 的 `@M_KOJO_色情特化_MESSAGE_COM_K16_413`，角色号 16）派发时：
 *
 * - ② mod carrier 角色级接管 → handler 讲述（返回值生效）、原口上函数不执行（屏上 LINECOUNT
 *   不增长 = 语料文本没有上屏）；
 * - 让位（Yield）/ 卸载（shutdown 撤销接管）→ 原口上函数照常执行（LINECOUNT 增长 = ① 档接住）；
 * - ③ 全局默认框架与 ④ TRYCALLFORM 静默是语料既有语义（`KOJO_MESSAGE.ERB:17` 空中缀分支 +
 *   TRYCALLFORM miss no-op），路由层只放行不重造，本文件不重复钉。
 *
 * 环境门（硬约束，同族口径）：`KOTERA_ERBC_DIR` + `KOTERA_GAMEDIR` 缺一即 [fail]，不许静默跳过。
 */
class KojoRouteRealCorpusE2ETest {

    companion object {

        /** 真语料口上派发键：蕾米莉亚色情特化 v1.4.1 的 COM413（K16_413 = 角色 16）。 */
        const val KOJO_TARGET: String = "M_KOJO_色情特化_MESSAGE_COM_K16_413"

        /** 角色号（键尾 `_K16_` 段）。 */
        const val KOJO_CHARA: Int = 16

        const val ROUTE_PACKAGE: String = "e2e.kojo-route.mod"
        const val RAND_SEED: Long = 20261129L

        private val erbcDir: Path by lazy { requireEnvDir("KOTERA_ERBC_DIR") }
        private val gameDir: Path by lazy { requireEnvDir("KOTERA_GAMEDIR") }

        /** 真产物惰性装载一次、全会话共享（`Program` 无会话态，可跨会话复用）。 */
        private val program: Program by lazy {
            val path = erbcDir.resolve("program.erbc")
            if (!Files.isRegularFile(path)) {
                fail("真实语料 e2e 需要 erbc 产物 $path（缺失即视为没写；请导出 KOTERA_ERBC_DIR）")
            }
            ProgramLoader.loadMapped(path)
        }
        private val metadata: BootMetadata by lazy {
            val path = erbcDir.resolve("program.meta")
            if (!Files.isRegularFile(path)) fail("真实语料 e2e 需要侧车 $path（请导出 KOTERA_ERBC_DIR）")
            BootMetadata.read((path).toString())
        }

        private fun requireEnvDir(name: String): Path {
            val raw = System.getenv(name)?.takeIf { it.isNotBlank() }
                ?: fail("真实语料 e2e 需要环境变量 $name（缺变量不许静默跳过，请导出后重跑）")
            val path = Path.of(raw)
            if (!Files.isDirectory(path)) fail("$name=$path 不是目录（真实语料 e2e 不能空过）")
            return path
        }

        private fun newSession() = GameSession(
            gameRoot = gameDir,
            program = program,
            metadata = metadata,
            randSeed = RAND_SEED,
            frameGateEnabled = true,
        )

        /** 产物里必须真有这个口上函数（产物与语料不匹配 = 用例不允许空过）。 */
        private fun calleeKey(name: String): String {
            val meta = metadata.functions.firstOrNull { it.key == name }
                ?: fail("erbcc 产物里没有口上函数 $name（请用现出包语料 261111 重编 compileCorpus）")
            if (meta.isMethod) fail("$name 是 #FUNCTION（isMethod=true）：宿主 callFunction 会按 CALL 口径拒载")
            return meta.key
        }
    }

    @Test
    fun `角色级接管 真语料口上派发被 carrier 短路 屏上无语料文本`() {
        val session = newSession()
        val logs = mutableListOf<String>()
        val decisions = CopyOnWriteArrayList<String>()
        val mod = routeMod { context ->
            decisions += context.functionKey
            KojoRouteDecision.TakeOver(ModValue.IntValue(42L))
        }
        val host = newHost(logs)
        val states = host.install(listOf(ROUTE_PACKAGE to mod))
        assertTrue(states.single().active, "mod 未启用：${states.single().failure}")
        FunctionHookWiring.install(session.store, host.hookPipeline, logs::add, host.kojoRouteRegistry)
        // 真语料函数体被游戏状态门控（@M_KOJO_色情特化_MESSAGE_COM_K16_413 的
        // `SELECTCASE TFLAG:194`，语料 :6305-6529）；TFLAG:194 = 3 落 CASE 3 甜点分支，
        // 该分支无条件读 `TALENT:恋人`（语料 :6540 一带）——冷会话零注册角色 ⇒ 原函数
        // **只要真执行**必抛 CodeEE（角色数组越界）。本用例以此作「原函数执行/未执行」的
        // 反证式观察：接管 = 无异常 + 路由返回值；让位/卸载 = CodeEE 必现。
        session.store.writeInt("TFLAG", longArrayOf(194L), 3L)
        val before = session.console.lineCount

        val returned = session.runtime.callFunction(calleeKey(KOJO_TARGET), longArrayOf(), emptyArray())

        assertEquals(42L, returned, "接管返回值必须生效（路由 TakeOver 的值按调用位整型通道交割）")
        assertEquals(listOf(KOJO_TARGET), decisions.toList(), "路由 handler 没收到真语料口上派发")
        assertEquals(before, session.console.lineCount, "接管后原口上函数不该执行（语料文本不该上屏）")
        assertTrue(logs.isEmpty(), "正常接管不该有隔离日志，却有：$logs")
    }

    @Test
    fun `让位 真语料口上函数照常执行`() {
        val session = newSession()
        val logs = mutableListOf<String>()
        val mod = routeMod { KojoRouteDecision.Yield }
        val host = newHost(logs)
        host.install(listOf(ROUTE_PACKAGE to mod))
        FunctionHookWiring.install(session.store, host.hookPipeline, logs::add, host.kojoRouteRegistry)
        session.store.writeInt("TFLAG", longArrayOf(194L), 3L)

        // 让位 ⇒ 原函数真执行 ⇒ 甜点分支读 TALENT 撞冷会话零角色 ⇒ CodeEE（见上注）。
        val error = assertFailsWith<CodeEE> {
            session.runtime.callFunction(calleeKey(KOJO_TARGET), longArrayOf(), emptyArray())
        }
        assertTrue(
            error.message!!.contains("TALENT"),
            "崩溃点必须是原函数体内的 TALENT 角色读数（证明执行到了原函数），实为：${error.message}",
        )
    }

    @Test
    fun `shutdown 卸载后回退到语料口上 四级回退链 可观测`() {
        val session = newSession()
        val logs = mutableListOf<String>()
        val mod = routeMod { KojoRouteDecision.TakeOver(ModValue.IntValue(42L)) }
        val host = newHost(logs)
        host.install(listOf(ROUTE_PACKAGE to mod))
        FunctionHookWiring.install(session.store, host.hookPipeline, logs::add, host.kojoRouteRegistry)
        session.store.writeInt("TFLAG", longArrayOf(194L), 3L)
        val key = calleeKey(KOJO_TARGET)

        val takenOver = session.runtime.callFunction(key, longArrayOf(), emptyArray())
        assertEquals(42L, takenOver, "接管期 = ② 档讲述（原函数未执行，无 CodeEE）")

        host.shutdown()
        // 卸载 ⇒ 回退到语料口上（① 档）⇒ 原函数真执行 ⇒ TALENT 读数 CodeEE 必现（见上注）。
        val error = assertFailsWith<CodeEE> {
            session.runtime.callFunction(key, longArrayOf(), emptyArray())
        }
        assertTrue(
            error.message!!.contains("TALENT"),
            "卸载后原函数必须重新执行（四级回退 ②→① 链），实为：${error.message}",
        )
    }

    /** 真生命周期 mod：onLoad 里经 `context.kojoRoute` 角色级接管（生产装配同一对 API）。 */
    private fun routeMod(handler: (com.kotera.port.modapi.KojoRouteContext) -> KojoRouteDecision): EraMod =
        object : EraMod {
            // packageId 不在 EraMod 上：归属包由 ModRuntimeHost.install 的清单键给定（同族 E2E 口径）。

            override fun onLoad(context: ModContext) {
                context.kojoRoute.claimCharacter(KOJO_CHARA) { context ->
                    handler(context)
                }
            }

            override fun onEnable() = Unit
            override fun onDisable() = Unit
            override fun onUnload() = Unit
        }

    private fun newHost(logs: MutableList<String>): ModRuntimeHost = ModRuntimeHost(
        snapshot = declarationSnapshot(),
        entityKernel = entityKernel(),
        nativeMethods = NativeMethodRegistry(),
        logSink = logs::add,
        runtime = FakeRuntime(),
    )

    /** `ModRuntimeHost` 的最小装配件（本用例不碰实体声明，同 [HookRealCorpusE2ETest] 口径）。 */
    private fun entityKernel(): EntityKernel = EntityKernel(
        schemas = listOf(
            ComponentSchema(
                packageId = "e2e",
                name = "Stats",
                fields = listOf(ComponentFieldSpec("hp", ComponentFieldType.INT)),
            ),
        ),
        relationshipSchemas = listOf(RelationshipSchema(name = "PARENT")),
        archetypes = listOf(EntityArchetype("Child", listOf("Stats"))),
    )

    /** 声明快照：路由 mod 不声明 hook 槽（路由是运行期表，不走链接期槽）。 */
    private fun declarationSnapshot(): com.kotera.port.core.patch.DeclarationSnapshot {
        val registry = DeclarationRegistry()
        registry.addPackage(
            com.kotera.port.core.mod.ModDeclarationAdapter.toDescriptor(
                ModManifest(packageId = ROUTE_PACKAGE),
            ),
        )
        return registry.freeze()
    }

    /** 合成 `RuntimeScheduler`：与 `HookRealCorpusE2ETest.FakeRuntime` 同口径（同步执行）。 */
    private class FakeRuntime : RuntimeScheduler {
        override val isOnMainThread: Boolean get() = true
        val actions = mutableListOf<() -> Unit>()

        override fun submit(action: () -> Unit) {
            actions += action
            action()
        }
    }
}
