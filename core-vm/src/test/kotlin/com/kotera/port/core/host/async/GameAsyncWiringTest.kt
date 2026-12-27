package com.kotera.port.core.host.async

import com.kotera.port.core.host.RuntimeAux
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * [GameAsyncWiring] 装配门面契约（ASYNC-A 第二期）：
 * - install 把 dispatcher 装进 aux 异步槽，语句层 [asyncDispatcher] 读得到；
 * - 包装器代际随门面 [GameAsyncWiring.bumpGeneration] 走，真实实现自带的 currentGeneration 被覆盖；
 * - pump/dispatch 原样委托；uninstall 摘槽并复位代际；单参 install 走最近 bind 的 aux。
 */
class GameAsyncWiringTest {

    private class RecordingDispatcher : AsyncDispatcher {
        var pumpCalls = 0
        var dispatchCalls = 0

        override fun dispatch(
            generation: Long,
            deadlineMs: Long,
            token: CancellationToken,
            sink: AsyncEventSink,
            block: suspend (AsyncCallContext) -> Unit,
        ): Boolean {
            dispatchCalls++
            return false
        }

        override fun pump(budgetMs: Long): Int {
            pumpCalls++
            return 7
        }

        // 真实 B 路实现可能自带 EngineScope 代际；门面包装器必须以 core-vm 计数器为准。
        override fun currentGeneration(): Long = 999L
    }

    @Test
    fun `install 装槽 包装器代际随 bump pump 委托 uninstall 摘槽复位`() {
        val aux = RuntimeAux()
        val delegate = RecordingDispatcher()

        GameAsyncWiring.install(aux, delegate)
        try {
            val installed = asyncDispatcher(aux)
            assertNotSame(NoopAsyncDispatcher, installed, "install 后语句层必须读到真实 dispatcher")
            assertEquals(0L, GameAsyncWiring.currentGeneration())
            assertEquals(0L, installed.currentGeneration(), "新装会话代际归零")

            assertEquals(1L, GameAsyncWiring.bumpGeneration("读档"))
            assertEquals(1L, installed.currentGeneration(), "包装器代际必须随门面 bump")
            assertEquals(7, installed.pump(2L), "pump 必须原样委托真实实现")
            assertEquals(1, delegate.pumpCalls)

            // 重复安装（同 aux）不抛、替换为新包装器且代际归零。
            GameAsyncWiring.install(aux, RecordingDispatcher())
            assertEquals(0L, GameAsyncWiring.currentGeneration())
            assertNotSame(NoopAsyncDispatcher, asyncDispatcher(aux))
        } finally {
            GameAsyncWiring.uninstall()
        }

        assertEquals(NoopAsyncDispatcher, asyncDispatcher(aux), "uninstall 后 aux 槽必须摘除回 Noop")
        assertEquals(0L, GameAsyncWiring.currentGeneration(), "uninstall 后代际复位")
    }

    @Test
    fun `单参 install 走最近 bind 的 aux`() {
        val aux = RuntimeAux()
        GameAsyncWiring.bind(aux)
        try {
            GameAsyncWiring.install(RecordingDispatcher())
            assertNotSame(NoopAsyncDispatcher, asyncDispatcher(aux))
        } finally {
            GameAsyncWiring.uninstall()
        }
        assertEquals(NoopAsyncDispatcher, asyncDispatcher(aux))
    }

    @Test
    fun `未 bind 时单参 install 快速失败而非静默装空`() {
        GameAsyncWiring.uninstall() // 清掉其它用例可能留下的绑定
        val error = runCatching { GameAsyncWiring.install(RecordingDispatcher()) }
        assertTrue(error.isFailure, "未绑定 aux 时必须抛 IllegalStateException")
    }
}
