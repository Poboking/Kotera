package com.kotera.port.core.plugin

import com.kotera.port.spi.ExecutorPort
import com.kotera.port.spi.ExecutorRejectedException
import com.kotera.port.spi.jvm.JvmExecutorPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [TimeoutGuardedTransport] 的契约闸（core 侧纯 JVM）。
 *
 * 钉死五件事：
 * 1. 快请求原样返回，不额外包装；
 * 2. **超时立刻返回**，不等不可中断的阻塞线程（这是它存在的唯一理由：语料 `CALLSHARP Chat`
 *    同步跑在 VM 线程上，socket 超时管不到域名解析，卡住 = 整屏死住）；
 * 3. 委托的 [ChatTransportException] 原样透传（失败码不能被改写）；
 * 4. 委托的运行时异常收成 UNKNOWN 且保留类型名；
 * 5. `Error` 不伪装成网络失败（OOM 被包成可重试错误比崩溃更难查）；
 * 6. 池拒绝 ⇒ BUSY，而不是排队把「超时」变成假的。
 *
 * 线程池由测试注入（core 不再持有静态池，AGENTS §2 铁律 4）。
 */
class TimeoutGuardedTransportTest {

    private val pool = JvmExecutorPort(corePoolSize = 2, threadNamePrefix = "chat-timeout-test")

    @Test
    fun `快请求原样返回`() {
        val transport = TimeoutGuardedTransport({ _, _, _, _ -> "ok" }, timeoutMs = 2_000, executor = pool)
        assertEquals("ok", transport.complete("https://x.example/v1", "k", "m", "p"))
    }

    @Test
    fun `超时不再等阻塞线程`() {
        val transport = TimeoutGuardedTransport(
            { _, _, _, _ ->
                // 模拟卡住的 socket read：调用方不该等它。
                Thread.sleep(10_000)
                "late"
            },
            timeoutMs = 200,
            executor = pool,
        )
        val startedAt = System.nanoTime()
        val error = assertFailsWith<ChatTransportException> {
            transport.complete("https://x.example/v1", "k", "m", "p")
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertEquals(AiChatFailure.TIMEOUT, error.failure, "超时必须给 TIMEOUT 错误码：${error.message}")
        assertTrue(elapsedMs < 3_000, "超时后必须立刻返回（实测 ${elapsedMs}ms）")
    }

    @Test
    fun `委托的可控异常原样透传`() {
        val boom = ChatTransportException(AiChatFailure.HTTP_STATUS, "invalid key", 401)
        val transport = TimeoutGuardedTransport({ _, _, _, _ -> throw boom }, timeoutMs = 2_000, executor = pool)
        val error = assertFailsWith<ChatTransportException> {
            transport.complete("https://x.example/v1", "k", "m", "p")
        }
        assertSame(boom, error, "不许再包一层，否则失败码与状态码会丢")
    }

    @Test
    fun `委托的运行时异常收成可控异常`() {
        val transport = TimeoutGuardedTransport(
            { _, _, _, _ -> throw IllegalArgumentException("bad header") },
            timeoutMs = 2_000,
            executor = pool,
        )
        val error = assertFailsWith<ChatTransportException> {
            transport.complete("https://x.example/v1", "k", "m", "p")
        }
        assertEquals(AiChatFailure.UNKNOWN, error.failure)
        assertTrue(error.detail.contains("IllegalArgumentException"), "要留下可诊断的类型名：${error.detail}")
    }

    @Test
    fun `Error 不被伪装成网络失败`() {
        val transport = TimeoutGuardedTransport(
            { _, _, _, _ -> throw AssertionError("boom") },
            timeoutMs = 2_000,
            executor = pool,
        )
        assertFailsWith<AssertionError> {
            transport.complete("https://x.example/v1", "k", "m", "p")
        }
    }

    @Test
    fun `池拒绝给 BUSY 而不是排队`() {
                val rejecting = object : ExecutorPort {
            override fun submit(task: () -> Unit): Long = throw ExecutorRejectedException("full")
            override fun schedule(delayMillis: Long, task: () -> Unit) = throw ExecutorRejectedException("full")
            override fun shutdown() {}
            override fun awaitTermination(timeoutMillis: Long): Boolean = true
        }
        val transport = TimeoutGuardedTransport({ _, _, _, _ -> "ok" }, timeoutMs = 2_000, executor = rejecting)
        val error = assertFailsWith<ChatTransportException> {
            transport.complete("https://x.example/v1", "k", "m", "p")
        }
        assertEquals(AiChatFailure.BUSY, error.failure)
    }
}