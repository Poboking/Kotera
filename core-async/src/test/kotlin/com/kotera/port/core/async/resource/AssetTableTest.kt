package com.kotera.port.core.async.resource

import com.kotera.port.core.async.EngineScope
import com.kotera.port.core.async.JobSystem
import com.kotera.port.core.async.VirtualClock
import com.kotera.port.core.async.VmMailbox
import com.kotera.port.core.host.NoopConsoleSink
import com.kotera.port.core.host.async.VmApplyContext
import com.kotera.port.core.vars.VariableStore
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 资源句柄表验收（ASYNC-PLAN §3.4）：
 * 单飞、取消释放槽位可重请、代际切换丢弃旧结果、DAG 成环报错/依赖先成、
 * 引用计数归还后回收、优先级降档后 trimTo 回收、暂存失败回滚不动旧挂载、挂载走 VmCommand。
 *
 * 全部用 JobSystem + 虚拟时钟 + 测试线程手动 drain 邮箱驱动，无长睡眠。
 */
class AssetTableTest {

    private class TestContext(override val generation: Long) : VmApplyContext {
        override val console = NoopConsoleSink
        override val store = VariableStore()
    }

    private class FakeSource : AssetSource {
        val reads = AtomicInteger(0)
        override fun read(key: AssetKey): ByteArray {
            reads.incrementAndGet()
            return ByteArray(0)
        }
    }

    private class FakeStaging : AssetStaging {
        val written = mutableMapOf<String, String>()
        val discarded = mutableListOf<String>()
        var commitResult: Boolean = true

        override fun write(key: AssetKey, value: Any): String {
            val token = "tmp-${key.keyId}-${written.size}"
            written[key.keyId] = token
            return token
        }

        override fun commit(key: AssetKey, stagingToken: String): Boolean = commitResult

        override fun discard(key: AssetKey, stagingToken: String) {
            discarded += "${key.keyId}:$stagingToken"
        }
    }

    private class FakeMount : AssetMountPort {
        val mounted = mutableMapOf<String, Any?>()
        val unmounted = mutableListOf<String>()
        val mountThreads = mutableListOf<String>()
        var mountResult: Boolean = true

        override fun mount(key: AssetKey, value: Any?, generation: Long): Boolean {
            mountThreads += Thread.currentThread().name
            if (!mountResult) return false
            mounted[key.keyId] = value
            return true
        }

        override fun unmount(key: AssetKey, generation: Long, expected: Any?): Boolean {
            unmounted += key.keyId
            mounted.remove(key.keyId)
            return true
        }
    }

    private class Harness(
        private val sizeEstimator: (AssetHandle<*>) -> Long = { 0L },
    ) {
        val jobs = JobSystem(computeThreads = 2)
        val clock = VirtualClock()
        val scope = EngineScope.overJobSystem(jobs, clock = clock, graceMs = 200L)
        val mailbox = VmMailbox()
        val source = FakeSource()
        val staging = FakeStaging()
        val mount = FakeMount()
        val table = AssetTable(scope, mailbox, source, staging, mount, sizeEstimator)

        fun begin(generation: Long = 1L) = scope.beginSession(generation)

        fun drainUntil(handle: AssetHandle<*>, generation: Long = 1L, timeoutMs: Long = 5_000L) {
            val ctx = TestContext(generation)
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (!handle.terminal.isCompleted && System.nanoTime() < deadline) {
                mailbox.drain(10L, ctx)
                Thread.sleep(5)
            }
            mailbox.drain(10L, ctx)
        }

        fun shutdown() {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    private val fastDecoder: AssetDecoder<String> = AssetDecoder { "v" }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        error("waitUntil 超时（${timeoutMs}ms）")
    }

    @Test
    fun `同键并发 load 单飞 解码只发生一次`() {
        val h = Harness()
        try {
            h.begin(1L)
            val calls = AtomicInteger(0)
            val decoder = AssetDecoder<String> { calls.incrementAndGet(); "v" }

            val h1 = h.table.load(AssetKey("m", "a"), decoder = decoder)
            val h2 = h.table.load(AssetKey("m", "a"), decoder = decoder)

            assertSame(h1, h2, "同键并发应返回同一单飞句柄")
            h.drainUntil(h1)

            assertEquals(1, calls.get(), "单飞：解码只能执行一次")
            assertEquals(AssetState.READY, h1.state)
            assertEquals("v", h1.peek())
            h1.release()
            h2.release()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `取消后释放槽位且同键可被重新请求`() {
        val h = Harness()
        try {
            h.begin(1L)
            val entered = CountDownLatch(1)
            val gate = CompletableDeferred<Unit>()
            val blocking = AssetDecoder<String> {
                entered.countDown()
                gate.await()
                "unreachable"
            }

            val first = h.table.load(AssetKey("m", "cancel"), decoder = blocking)
            assertTrue(entered.await(2, TimeUnit.SECONDS), "解码应已启动")

            assertTrue(h.table.cancel(AssetKey("m", "cancel")))
            assertNull(h.table.get(AssetKey("m", "cancel")), "取消后槽位应释放")

            val second = h.table.load(AssetKey("m", "cancel"), decoder = fastDecoder)
            h.drainUntil(second)
            assertEquals(AssetState.READY, second.state)
            assertEquals("v", second.peek())
            second.release()
            first.release()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `代际切换后旧代际结果被丢弃 新代际正常装载`() {
        val h = Harness()
        try {
            h.begin(1L)
            val entered = CountDownLatch(1)
            val gate = CompletableDeferred<Unit>()
            val blocking = AssetDecoder<String> {
                entered.countDown()
                gate.await()
                "old"
            }

            val old = h.table.load(AssetKey("m", "gen"), generation = 1L, decoder = blocking)
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            h.begin(2L) // 切换会话：旧根 job 取消
            waitUntil { old.state == AssetState.CANCELLED || old.state == AssetState.FAILED }
            assertTrue(h.mount.mounted.isEmpty(), "旧代际不应挂载")

            val fresh = h.table.load(AssetKey("m", "gen"), generation = 2L, decoder = fastDecoder)
            h.drainUntil(fresh, generation = 2L)
            assertEquals(AssetState.READY, fresh.state)
            assertEquals("v", fresh.peek())
            fresh.release()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `依赖成环同步报错而不是死等`() {
        val h = Harness()
        try {
            h.begin(1L)
            val a = AssetKey("m", "a")
            val b = AssetKey("m", "b")
            val c = AssetKey("m", "c")

            h.table.load(a, dependencies = listOf(b), decoder = fastDecoder)
            assertFailsWith<AssetDependencyCycleException> {
                h.table.load(b, dependencies = listOf(a), decoder = fastDecoder)
            }
            assertFailsWith<AssetDependencyCycleException> {
                h.table.load(c, dependencies = listOf(c), decoder = fastDecoder)
            }
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `DAG 依赖先成 主资源等依赖 READY 后才解码`() {
        val h = Harness()
        try {
            h.begin(1L)
            val dep = AssetKey("m", "dep")
            val main = AssetKey("m", "main")

            val depHandle = h.table.load(dep, decoder = fastDecoder)
            h.drainUntil(depHandle)
            assertEquals(AssetState.READY, depHandle.state)

            val mainHandle = h.table.load(main, dependencies = listOf(dep), decoder = fastDecoder)
            h.drainUntil(mainHandle)
            assertEquals(AssetState.READY, mainHandle.state)
            assertEquals("v", mainHandle.peek())
            depHandle.release()
            mainHandle.release()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `引用计数归还后 trimTo 可回收并经 VmCommand 卸载`() {
        val h = Harness()
        try {
            h.begin(1L)
            val key = AssetKey("m", "refcount")
            val handle = h.table.load(key, decoder = fastDecoder)
            h.drainUntil(handle)
            assertEquals(AssetState.READY, handle.state)

            handle.release()
            assertNotNull(h.table.get(key), "归还后短时间内仍可命中缓存")

            val evicted = h.table.trimTo(0L)
            assertEquals(1, evicted)
            assertNull(h.table.get(key))
            assertNull(handle.peek(), "回收后产物引用应清空")

            h.mailbox.drain(10L, TestContext(1L))
            assertTrue(h.mount.unmounted.contains(key.keyId), "READY 回收应经 VmCommand 卸载")
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `trimTo 按 FAR 到 NEAR 顺序回收 降档后可被回收`() {
        val h = Harness(sizeEstimator = { 100L })
        try {
            h.begin(1L)
            val nearKey = AssetKey("m", "near")
            val farKey = AssetKey("m", "far")

            val near = h.table.load(nearKey, priority = LoadPriority.NEAR, decoder = fastDecoder)
            val far = h.table.load(farKey, priority = LoadPriority.FAR, decoder = fastDecoder)
            h.drainUntil(near)
            h.drainUntil(far)
            near.release()
            far.release()

            // 总 200 字节、预算 100：远档先被回收，近档保留。
            val evicted = h.table.trimTo(100L)
            assertEquals(1, evicted)
            assertNull(h.table.get(farKey))
            assertNotNull(h.table.get(nearKey))

            // 近档降为远档后，trimTo(0) 可回收。
            assertTrue(h.table.downgrade(nearKey, LoadPriority.FAR))
            assertEquals(1, h.table.trimTo(0L))
            assertNull(h.table.get(nearKey))
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `暂存提交失败只丢暂存产物 既有挂载指针不动`() {
        val h = Harness()
        try {
            h.begin(1L)
            val key = AssetKey("m", "commit-fail")
            // 模拟上一版已挂载的正式指针。
            h.mount.mounted[key.keyId] = "old-pointer"
            h.staging.commitResult = false

            val handle = h.table.load(key, decoder = fastDecoder)
            h.drainUntil(handle)

            assertEquals(AssetState.FAILED, handle.state)
            assertEquals("old-pointer", h.mount.mounted[key.keyId], "提交失败不得覆盖既有挂载")
            assertTrue(h.staging.discarded.any { it.startsWith(key.keyId) }, "失败应丢弃暂存产物")
            assertTrue(h.mount.mountThreads.isEmpty(), "提交失败不应调用 mount")
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `挂载只在 VM 线程经 VmCommand 发生`() {
        val h = Harness()
        try {
            h.begin(1L)
            val key = AssetKey("m", "vm-thread")
            val handle = h.table.load(key, decoder = fastDecoder)

            assertTrue(h.mount.mountThreads.isEmpty(), "drain 前 compute 线程不得挂载")
            h.drainUntil(handle)

            assertEquals(listOf(Thread.currentThread().name), h.mount.mountThreads)
            assertEquals(AssetState.READY, handle.state)
            handle.release()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `声明离线程安全的挂载目标 不等邮箱泵即可 READY`() {
        // 2026-12-06 审计 A-2 的反向证明：同一份解码，目标声明 mountsOffVmThread 时
        // **一次邮箱 drain 都不给**也必须 READY —— 否则「解码完成」会被绑在 VM 是否执行语句上，
        // 玩家停在输入等待时新图永远上不了屏。
        val jobs = JobSystem(computeThreads = 2)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock(), graceMs = 200L)
        val mount = object : AssetMountPort {
            override val mountsOffVmThread: Boolean get() = true
            val mounted = java.util.concurrent.ConcurrentHashMap<String, Any?>()
            val mountThreads = java.util.Collections.synchronizedList(mutableListOf<String>())
            override fun mount(key: AssetKey, value: Any?, generation: Long): Boolean {
                mountThreads += Thread.currentThread().name
                mounted[key.keyId] = value
                return true
            }
            override fun unmount(key: AssetKey, generation: Long, expected: Any?): Boolean =
                mounted.remove(key.keyId) != null
        }
        val table = AssetTable(scope, VmMailbox(), FakeSource(), FakeStaging(), mount) { 0L }
        try {
            scope.beginSession(1L)
            val key = AssetKey("m", "off-vm")
            val handle = table.load(key, decoder = fastDecoder)

            waitUntil(5_000L) { handle.state == AssetState.READY }
            assertEquals(AssetState.READY, handle.state, "离线程挂载不得依赖邮箱泵")
            assertEquals("v", mount.mounted[key.keyId], "产物应在 compute 线程直接挂入池")
            assertTrue(
                mount.mountThreads.none { it == Thread.currentThread().name },
                "离线程挂载不得发生在测试（VM 代入）线程上",
            )
            handle.release()
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    @Test
    fun `trimTo 不回收仍被引用的句柄`() {
        val h = Harness(sizeEstimator = { 100L })
        try {
            h.begin(1L)
            val key = AssetKey("m", "in-use")
            val handle = h.table.load(key, decoder = fastDecoder)
            h.drainUntil(handle)
            // 不 release：引用计数为 1，trimTo 不得回收。
            assertEquals(0, h.table.trimTo(0L))
            assertNotNull(h.table.get(key))
            assertEquals(AssetState.READY, handle.state)
            handle.release()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun `onTrimMemory UI 隐藏档位回收无引用句柄`() {
        val h = Harness()
        try {
            h.begin(1L)
            val key = AssetKey("m", "trim-memory")
            val handle = h.table.load(key, decoder = fastDecoder)
            h.drainUntil(handle)
            handle.release()

            assertEquals(1, h.table.onTrimMemory(AssetTable.TRIM_MEMORY_UI_HIDDEN))
            assertNull(h.table.get(key))
            // 低档位不触发回收。
            val key2 = AssetKey("m", "low")
            val h2 = h.table.load(key2, decoder = fastDecoder)
            h.drainUntil(h2)
            h2.release()
            assertEquals(0, h.table.onTrimMemory(AssetTable.TRIM_MEMORY_RUNNING_LOW))
            assertNotNull(h.table.get(key2))
        } finally {
            h.shutdown()
        }
    }

    /**
     * R-09 回归：**换代之后的 trimTo 仍必须把卸载送到挂载池**。
     *
     * 失效模式（卸载命令按句柄代际投递）：`SceneAssets.onGenerationChanged` 在换代后立刻
     * `trimTo(0)` 清空旧代句柄，但每条 unmount 都打着旧代际，`VmMailbox.drain` 一比对
     * 就整条丢弃 —— 句柄没了、挂载池里的 Bitmap 还在（强引用 + 从不 recycle）。每换一次场景
     * 就多留一批再也不会被同键覆盖的图，长游玩下 native 内存单增。
     */
    @Test
    fun `换代后 trimTo 的卸载命令仍会被应用`() {
        val h = Harness()
        try {
            h.begin(1L)
            val key = AssetKey("m", "stale-mount")
            val handle = h.table.load(key, decoder = fastDecoder)
            h.drainUntil(handle, generation = 1L)
            assertEquals(AssetState.READY, handle.state)
            assertTrue(h.mount.mounted.contains(key.keyId))
            handle.release() // 与渲染侧同形：取到图就放引用，回收面才够得着它

            h.begin(2L) // 换代：旧代在途命令会被丢弃
            val evicted = h.table.trimTo(0)
            assertEquals(1, evicted, "旧代 READY 句柄应被回收")
            h.mailbox.drain(50L, TestContext(2L)) // 由新代际的 VM 泵出

            assertTrue(
                h.mount.unmounted.contains(key.keyId),
                "卸载是清理不是结果落地：换代后也必须真的卸到挂载池",
            )
        } finally {
            h.shutdown()
        }
    }

    /**
     * R-05 回归：失败句柄在冷却期内**不重投**，冷却过后才重投。
     *
     * 失效模式（冷却前）：渲染侧 `frameOf` 每帧每张可见图调一次 provider→`table.load`，
     * FAILED 槽被删掉重投 ⇒ 资源缺失/解码失败时是 60 fps 的「读源 + 解码 + 异常 + 诊断行」风暴
     * （legacy 路有 `SpriteBitmapSource.missingFiles` 负缓存兜着，ASYNC-P2 收口到表后把这一层丢了）。
     */
    @Test
    fun `失败句柄冷却期内不重投 冷却过后重投`() {
        val jobs = JobSystem(computeThreads = 2)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock(), graceMs = 200L)
        val mailbox = VmMailbox()
        val source = FakeSource()
        val staging = FakeStaging()
        val mount = FakeMount()
        val now = AtomicLong(1_000L)
        val table = AssetTable(
            scope = scope,
            sink = mailbox,
            source = source,
            staging = staging,
            mountPort = mount,
            retryCooldownMs = 5_000L,
            nowMs = { now.get() },
        )
        try {
            scope.beginSession(1L)
            val key = AssetKey("m", "decode-fail")
            val failing = AssetDecoder<String> { error("boom") }

            val first = table.load(key, decoder = failing)
            waitUntil { first.state == AssetState.FAILED }
            val readsAfterFirst = source.reads.get()

            now.addAndGet(1_000L) // 仍在 5 s 冷却内
            val second = table.load(key, decoder = failing)
            assertSame(first, second, "冷却期内必须复用同一失败句柄")
            Thread.sleep(60L)
            assertEquals(readsAfterFirst, source.reads.get(), "冷却期内不得重新读源")

            now.addAndGet(10_000L) // 冷却已过
            val third = table.load(key, decoder = failing)
            assertTrue(third !== first, "冷却过后应重投新句柄")
            waitUntil { third.state == AssetState.FAILED }
            assertEquals(readsAfterFirst + 1, source.reads.get(), "重投应恰好再读一次源")
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }

    /** 旧代际的失败句柄不得被新代际复用（换会话后失败理由一律作废）。 */
    @Test
    fun `旧代际失败句柄不被新代际冷却复用`() {
        val jobs = JobSystem(computeThreads = 2)
        val scope = EngineScope.overJobSystem(jobs, clock = VirtualClock(), graceMs = 200L)
        val table = AssetTable(
            scope = scope,
            sink = VmMailbox(),
            source = FakeSource(),
            staging = FakeStaging(),
            mountPort = FakeMount(),
            retryCooldownMs = 60_000L,
        )
        try {
            scope.beginSession(1L)
            val key = AssetKey("m", "gen-fail")
            val failing = AssetDecoder<String> { error("boom") }
            val old = table.load(key, generation = 1L, decoder = failing)
            waitUntil { old.state == AssetState.FAILED }

            scope.beginSession(2L)
            val fresh = table.load(key, generation = 2L, decoder = fastDecoder)
            assertTrue(fresh !== old, "新代际必须重投，不得复用旧代际失败句柄")
            fresh.release()
        } finally {
            scope.close()
            jobs.shutdown(200L)
        }
    }
}
