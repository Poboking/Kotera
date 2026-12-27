/** C 档：java.util.concurrent.atomic.AtomicLong（JVM 并发原语），commonMain 无等价，待并发端口化。 */
package com.kotera.port.core.async

import com.kotera.port.core.host.async.VmApplyContext
import com.kotera.port.core.host.async.VmCommand
import com.kotera.port.core.host.async.VmCommandSink
import java.util.concurrent.atomic.AtomicLong

/**
 * VM 命令邮箱（ASYNC-PLAN §3.2）：工作线程 `post`，VM 线程 `drain`。
 *
 * ## 契约
 *
 * - **顺序**：FIFO，应用顺序 = 入队顺序（同代际内）。这是可复现性的全部依据。
 * - **代际**：`generation` 与当前 `ctx.generation` 不符的命令**丢弃**（读档/切场景后旧结果）。
 * - **背压**：满即 `false`，绝不阻塞生产者。
 * - **预算**：`drain` 有墙钟预算，且至少应用 1 条（避免预算 0 时永远排不空）。
 *
 * 线程口径：`post` 多线程；`drain` 只允许 VM 线程。`droppedStale` 只做诊断，用原子量。
 */
class VmMailbox(capacity: Int = DEFAULT_CAPACITY) : VmCommandSink {

    private class Envelope(val cmd: VmCommand, val generation: Long)

    private val ring = MpscRing<Envelope>(capacity)
    private val dropped = AtomicLong(0L)

    override fun post(cmd: VmCommand, generation: Long): Boolean = ring.offer(Envelope(cmd, generation))

    /**
     * 应用至多 [budgetMs] 毫秒的命令，返回实际应用条数。
     *
     * 至少应用 1 条：否则 `budgetMs=0`（"这一帧不给预算"）会变成永久的排队饿死。
     */
    fun drain(budgetMs: Long, ctx: VmApplyContext): Int {
        val deadline = System.nanoTime() + budgetMs.coerceAtLeast(0L) * 1_000_000L
        var applied = 0
        while (applied < MAX_PER_DRAIN) {
            val envelope = ring.poll() ?: return applied
            if (envelope.generation != ctx.generation) {
                dropped.incrementAndGet()
                continue
            }
            envelope.cmd.apply(ctx)
            applied++
            if (applied > 0 && System.nanoTime() >= deadline) return applied
        }
        return applied
    }

    fun size(): Int = ring.size()

    /** 诊断：累计丢弃的过期命令（旧代际）。 */
    fun droppedStale(): Long = dropped.get()

    fun isEmpty(): Boolean = ring.size() == 0

    companion object {
        const val DEFAULT_CAPACITY: Int = 1024

        /** 单次 `drain` 的上限：防止一次预算内长尾（例如 500 条诊断镜像）霸占帧。 */
        const val MAX_PER_DRAIN: Int = 64
    }
}
