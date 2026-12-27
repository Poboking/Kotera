package com.kotera.port.render.ir

import com.kotera.port.render.displaylist.DrawCmd

/**
 * 帧命令双缓冲池（三槽：双缓冲轮换 + 一只在途）：UI 线程单写、泵线程单读并在编码后归还，
 * 稳态零命令容器分配。
 *
 * 三只可复用 [ArrayList]，状态机由 [lock] 守护：
 * - 生产者 [acquire]：**只取 FREE 槽**，`clear` 后逐元素拷入命令（不用 `addAll`，避免每帧
 *   额外分配 `toArray` 临时数组）；绝不触碰 PENDING/ENCODING。
 * - 泵线程 [beginEncode] / [release]：take 到快照后标记 ENCODING，编码结束（含异常）归还 FREE。
 * - 泵顶替旧 pending 时由 [published] 把旧 PENDING 槽立即归还 FREE（与 [FrameIrPump.publish]
 *   的 dropped 计数同一次发布）。
 *
 * ## 为什么是三槽而不是两槽
 *
 * 泵 `FrameIrPump.take()`（FrameIrPump.kt:112-124）在泵锁内把 `pending = null` 并返回快照，
 * 而池状态要等到 encode lambda 里调用 [beginEncode] 才从 PENDING 转 ENCODING —— 两者之间有一个
 * 「泵已取走、池里仍标 PENDING」的窗口。若只有两槽，泵编码 A 期间 UI 又发布 B（A=ENCODING、
 * B=PENDING），`acquire` 的「无 FREE 则原地覆盖 PENDING」回退会选中 B；更糟的是泵 take 走某只
 * 处于该窗口的槽时，UI 线程可能把它当可写缓冲 `clear()`+拷贝，而泵线程随即用它编码，
 * 读到被改写一半的命令表（帧字节撕裂）。
 *
 * 三槽下泵串行编码 ⇒ 至多一只 ENCODING、泵 pending 槽至多一只 PENDING，合计至多两只非 FREE，
 * 故 [acquire] 恒有 FREE 槽可取：既不覆盖在途/待取缓冲，也不需要加锁等待或让 publish 阻塞，
 * 任何负载下都不新建命令容器。
 */
internal class FrameCommandPool {

    private enum class BufferState { FREE, PENDING, ENCODING }

    private val buffers = arrayOf(
        ArrayList<DrawCmd>(INITIAL_CAPACITY),
        ArrayList<DrawCmd>(INITIAL_CAPACITY),
        ArrayList<DrawCmd>(INITIAL_CAPACITY),
    )
    private val states = arrayOf(BufferState.FREE, BufferState.FREE, BufferState.FREE)
    private val lock = platformLock()

    /** 最近一次交给泵、尚未被 take 或归还的缓冲下标；-1 = 泵 pending 槽为空。 */
    private var pendingIndex = -1

    /**
     * 生产者（UI 线程）取一只**确定无人持有**的 FREE 缓冲：清空并拷入 [commands]，返回该缓冲。
     *
     * 只认 FREE；PENDING（泵 pending 或 take→beginEncode 窗口）与 ENCODING（泵编码中）一律不碰。
     * 三槽 + 泵串行保证恒有 FREE；若真的一只 FREE 都没有，说明不变量被破坏，直接 `check` 失败，
     * 而不是阻塞等待或覆盖在途缓冲（publish 非阻塞是契约）。
     */
    fun acquire(commands: List<DrawCmd>): ArrayList<DrawCmd> {
        lock.lock()
        try {
            val index = states.indexOf(BufferState.FREE)
            check(index >= 0) { "三槽池无 FREE 缓冲：PENDING/ENCODING 占用超过两只（泵线程不应并发编码）" }
            val buffer = buffers[index]
            buffer.clear()
            val count = commands.size
            var i = 0
            while (i < count) {
                buffer.add(commands[i])
                i++
            }
            states[index] = BufferState.PENDING
            return buffer
        } finally {
            lock.unlock()
        }
    }

    /**
     * 发布到泵之后回调：[dropped] 为 `FrameIrPump.publish` 的返回值。
     *
     * 当 [dropped] = true，旧 pending 缓冲在**同一把泵锁内**被新快照替换：`FrameIrPump.publish`
     * 先判定 `pending != null` 再 `pending = snapshot`，旧快照在替换瞬间已离开泵的 pending 槽；
     * 泵线程只能经 `take()` 读取当前 `pending`（同样在泵锁内），替换之后任何 take 都只会取到新缓冲，
     * 因此旧 PENDING 缓冲此后不可能再被 take 或编码，可安全归还 FREE。
     *
     * 若泵已抢先 take（新缓冲状态已是 ENCODING），pending 跟踪复位为 -1，不回退状态。
     */
    fun published(buffer: ArrayList<DrawCmd>, dropped: Boolean) {
        lock.lock()
        try {
            val index = indexOf(buffer)
            if (dropped && pendingIndex >= 0 && pendingIndex != index) {
                val oldIndex = pendingIndex
                if (states[oldIndex] == BufferState.PENDING) {
                    states[oldIndex] = BufferState.FREE
                }
            }
            pendingIndex = if (states[index] == BufferState.PENDING) index else -1
        } finally {
            lock.unlock()
        }
    }

    /** 泵线程：快照已被 take、编码开始。 */
    fun beginEncode(buffer: List<DrawCmd>) {
        lock.lock()
        try {
            val index = indexOf(buffer)
            if (index >= 0) {
                states[index] = BufferState.ENCODING
                if (pendingIndex == index) pendingIndex = -1
            }
        } finally {
            lock.unlock()
        }
    }

    /** 泵线程：编码结束（含异常）归还缓冲；仅 ENCODING 状态可归还，避免误清在途缓冲。 */
    fun release(buffer: List<DrawCmd>) {
        lock.lock()
        try {
            val index = indexOf(buffer)
            if (index >= 0 && states[index] == BufferState.ENCODING) {
                states[index] = BufferState.FREE
            }
        } finally {
            lock.unlock()
        }
    }

    private fun indexOf(buffer: List<DrawCmd>): Int {
        for (i in buffers.indices) {
            if (buffers[i] === buffer) return i
        }
        return -1
    }

    private companion object {
        const val INITIAL_CAPACITY = 64
    }
}
