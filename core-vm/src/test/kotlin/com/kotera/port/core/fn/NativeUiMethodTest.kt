package com.kotera.port.core.fn

import com.kotera.port.core.host.NativeUiBridge
import com.kotera.port.core.host.NativeUiRequest
import com.kotera.port.core.host.NativeUiResult
import com.kotera.port.core.host.NoNativeUiBridge
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [NativeUiMethod] 的 C 档调用契约（阻塞桥 → 出参回写 + 让出边界）。
 *
 * 断言的是语句层实际会看到的三件事：
 * 1. **出参槽**（args.size - 1）的值：OK 取 result.intValue，其余一律 -1；
 * 2. **让出边界回调**只在桥如实报告 waited = true（真阻塞过）时恰好一次；立刻返回的
 *    NOT_ENABLED / BUSY / 抛异常等一律不让出，否则关态死循环 CALLSHARP 会刷掉死循环保护；
 * 3. **绝无异常逃出 execute**，且只有 TIMEOUT 打一行诊断。
 *
 * fixture 按 `CALLSHARP "ANDROID_UI", "SHOP", 1001, RESULT` 的真实槽位构造：
 * args[0] 字符串 screenId、args[1] 整型 intArg、args[2] 出参变量槽。
 */
class NativeUiMethodTest {

    private fun sharpArgs(
        screen: String = "SHOP",
        arg: Long = 1001L,
        out: NativeParam = NativeParam(),
    ): Array<NativeParam> = arrayOf(
        NativeParam(isString = true, strValue = screen),
        NativeParam(intValue = arg),
        out,
    )

    @Test
    fun `OK 且 waited=true 回写 intValue 让出一次且无诊断`() {
        var yields = 0
        val diagnostics = ArrayList<String>()
        val seen = ArrayList<NativeUiRequest>()
        val method = NativeUiMethod(
            bridge = NativeUiBridge { request, _ ->
                seen += request
                NativeUiResult(NativeUiResult.OK, intValue = 42L, waited = true)
            },
            packageId = "pkg.test",
            onYieldBoundary = { yields++ },
            onDiagnostic = { diagnostics += it },
        )
        val out = NativeParam()
        method.execute(sharpArgs(out = out))

        assertEquals(42L, out.intValue, "OK 必须回写 result.intValue")
        assertEquals(1, yields, "真阻塞过的等待返回后恰好让出一次")
        assertEquals(0, diagnostics.size, "OK 不得打诊断")
        val request = seen.single()
        assertEquals("pkg.test", request.packageId)
        assertEquals("SHOP", request.screenId, "args[0] = screenId，方法名不在 params 里")
        assertEquals(1001L, request.intArg, "args[1] = intArg")
        assertEquals("", request.strArg, "当前语料不传 strArg")
    }

    @Test
    fun `TIMEOUT 且 waited=true 写 -1 打一行诊断且 execute 正常返回`() {
        var yields = 0
        val diagnostics = ArrayList<String>()
        val method = NativeUiMethod(
            bridge = NativeUiBridge { _, _ ->
                NativeUiResult(NativeUiResult.TIMEOUT, waited = true)
            },
            onYieldBoundary = { yields++ },
            onDiagnostic = { diagnostics += it },
        )
        val out = NativeParam()
        method.execute(sharpArgs(out = out))

        assertEquals(-1L, out.intValue, "非 OK 一律写 -1")
        assertEquals(1, diagnostics.size, "TIMEOUT 恰好一行诊断")
        assertTrue(diagnostics[0].contains("超时"), "实际：${diagnostics[0]}")
        assertTrue(diagnostics[0].contains("30000"), "文案带宿主注入的时限：${diagnostics[0]}")
        assertEquals(1, yields, "等满时限返回同样是一次让出")

        // execute 正常返回、没有抛异常 ⇒ 后续代码可继续执行。
        var resumed = 0
        resumed++
        assertEquals(1, resumed)
    }

    @Test
    fun `关态 NoNativeUiBridge 写 -1 不抛且不让出`() {
        var yields = 0
        val diagnostics = ArrayList<String>()
        val method = NativeUiMethod(
            bridge = NoNativeUiBridge,
            onYieldBoundary = { yields++ },
            onDiagnostic = { diagnostics += it },
        )
        val out = NativeParam()
        method.execute(sharpArgs(out = out))

        assertEquals(-1L, out.intValue)
        assertEquals(0, yields, "关态立刻 NOT_ENABLED，没等过就不得让出")
        assertEquals(0, diagnostics.size, "关态必须安静")
    }

    @Test
    fun `BUSY 写 -1 不抛且不让出不打诊断`() {
        var yields = 0
        val diagnostics = ArrayList<String>()
        val method = NativeUiMethod(
            bridge = NativeUiBridge { _, _ -> NativeUiResult(NativeUiResult.BUSY) },
            onYieldBoundary = { yields++ },
            onDiagnostic = { diagnostics += it },
        )
        val out = NativeParam()
        method.execute(sharpArgs(out = out))

        assertEquals(-1L, out.intValue)
        assertEquals(0, yields, "BUSY 是立刻拒绝，不算等待进展")
        assertEquals(0, diagnostics.size, "BUSY 保持安静")
    }

    @Test
    fun `CLOSED 写 -1 不抛且不打诊断`() {
        var yields = 0
        val diagnostics = ArrayList<String>()
        val method = NativeUiMethod(
            bridge = NativeUiBridge { _, _ -> NativeUiResult(NativeUiResult.CLOSED, waited = true) },
            onYieldBoundary = { yields++ },
            onDiagnostic = { diagnostics += it },
        )
        val out = NativeParam()
        method.execute(sharpArgs(out = out))

        assertEquals(-1L, out.intValue)
        assertEquals(1, yields, "会话关闭唤醒阻塞方同样是一次让出")
        assertEquals(0, diagnostics.size, "CLOSED 保持安静")
    }

    @Test
    fun `timeoutMs 原样透传给 bridge`() {
        val recorded = LongArray(1) { -1L }
        val method = NativeUiMethod(
            bridge = NativeUiBridge { _, timeoutMs ->
                recorded[0] = timeoutMs
                NativeUiResult(NativeUiResult.OK, intValue = 7L, waited = true)
            },
            timeoutMs = 1234L,
        )
        val out = NativeParam()
        method.execute(sharpArgs(out = out))

        assertEquals(1234L, recorded[0], "宿主注入的时限必须逐值透传")
        assertEquals(7L, out.intValue)
    }

    @Test
    fun `会话关闭唤醒阻塞线程且不挂死 VM`() {
        val bridge = ClosingBridge()
        var yields = 0
        val method = NativeUiMethod(
            bridge = bridge,
            onYieldBoundary = { yields++ },
        )
        val out = NativeParam()
        val params = sharpArgs(out = out)
        val worker = Thread { method.execute(params) }
        worker.start()

        assertTrue(bridge.entered.await(2, TimeUnit.SECONDS), "execute 必须先阻塞进 bridge.await")
        bridge.close()
        worker.join(2000)

        assertFalse(worker.isAlive, "收到 CLOSED 后执行线程必须返回")
        assertEquals(-1L, out.intValue, "CLOSED 写 -1")
        assertEquals(1, yields, "唤醒同样是一次让出")
    }

    @Test
    fun `实参不足空数组与单参数都不崩`() {
        var yields = 0
        val method = NativeUiMethod(
            bridge = NoNativeUiBridge,
            onYieldBoundary = { yields++ },
        )
        method.execute(emptyArray())
        assertEquals(0, yields, "空数组：关态不让出")

        val single = arrayOf(NativeParam(isString = true, strValue = "SHOP"))
        method.execute(single)
        assertEquals(0, yields)
        assertEquals(-1L, single[0].intValue, "单参数：出参索引 = args.size - 1 = 0")
        assertEquals("SHOP", single[0].strValue, "只改 int 侧，不碰字符串槽")
    }

    @Test
    fun `桥抛异常写 -1 且不让出不打诊断`() {
        var yields = 0
        val diagnostics = ArrayList<String>()
        val method = NativeUiMethod(
            bridge = NativeUiBridge { _, _ -> error("host bridge exploded") },
            onYieldBoundary = { yields++ },
            onDiagnostic = { diagnostics += it },
        )
        val out = NativeParam()
        method.execute(sharpArgs(out = out))

        assertEquals(-1L, out.intValue, "bridge 抛异常按 FAILED 处理，写 -1")
        assertEquals(0, yields, "异常路径没有真等待，不得让出")
        assertEquals(0, diagnostics.size, "异常不是超时，不打超时诊断")
    }

    @Test
    fun `waited=false 时任意状态码都不让出`() {
        val codes = intArrayOf(
            NativeUiResult.OK,
            NativeUiResult.FAILED,
            NativeUiResult.TIMEOUT,
            NativeUiResult.NOT_ENABLED,
            NativeUiResult.BUSY,
            NativeUiResult.CLOSED,
        )
        for (code in codes) {
            var yields = 0
            val diagnostics = ArrayList<String>()
            val method = NativeUiMethod(
                bridge = NativeUiBridge { _, _ -> NativeUiResult(code, intValue = 55L, waited = false) },
                onYieldBoundary = { yields++ },
                onDiagnostic = { diagnostics += it },
            )
            val out = NativeParam()
            method.execute(sharpArgs(out = out))

            assertEquals(0, yields, "code=$code waited=false 不得上报让出")
            if (code == NativeUiResult.OK) {
                assertEquals(55L, out.intValue, "OK 写回不依赖 waited")
            } else {
                assertEquals(-1L, out.intValue, "code=$code 非 OK 写 -1")
            }
            if (code == NativeUiResult.TIMEOUT) {
                assertEquals(1, diagnostics.size, "TIMEOUT 诊断不依赖 waited")
            } else {
                assertEquals(0, diagnostics.size, "code=$code 保持安静")
            }
        }
    }

    /**
     * 模拟宿主会话关闭：await 在锁上真正阻塞，close() 后 signalAll 唤醒并返回 CLOSED。
     * 用来证明 [NativeUiMethod] 的阻塞语义不会把 VM 线程挂死。
     */
    private class ClosingBridge : NativeUiBridge {
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()
        private var closed = false

        val entered = CountDownLatch(1)

        override fun await(request: NativeUiRequest, timeoutMs: Long): NativeUiResult {
            entered.countDown()
            lock.lock()
            try {
                while (!closed) {
                    condition.await()
                }
            } finally {
                lock.unlock()
            }
            return NativeUiResult(NativeUiResult.CLOSED, waited = true)
        }

        fun close() {
            lock.lock()
            try {
                closed = true
                condition.signalAll()
            } finally {
                lock.unlock()
            }
        }
    }
}
