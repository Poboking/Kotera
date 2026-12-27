package com.kotera.port.core.async

/**
 * 延迟任务队列：最小堆 + 序号 tie-break，由**帧泵**驱动（ASYNC-PLAN §2）。
 *
 * 为什么不是 `ScheduledExecutorService`：它的时间是墙钟，单测只能真睡；这里的时间由调用方
 * 传入（生产传 [EngineClock]，测试传 [VirtualClock]），同一刻到期的任务按入队序号稳定排序。
 *
 * 线程口径：只在 VM 线程/帧泵上 `drainDue`；`schedule` 允许工作线程（内部加锁）。
 */
class TimerQueue {

    private class Entry(
        val dueMs: Long,
        val seq: Long,
        val generation: Long,
        val block: () -> Unit,
    )

    private val lock = Any()
    private val heap = ArrayList<Entry>()
    private var nextSeq = 0L

    /**
     * 排一个延迟任务。
     *
     * @param nowMs 当前时刻（来自 [EngineClock]，不要用墙钟）
     * @param delayMs 延迟毫秒（0 = 下一帧）
     */
    fun schedule(nowMs: Long, delayMs: Long, generation: Long, block: () -> Unit): Long {
        require(delayMs >= 0L) { "延迟不能为负：$delayMs" }
        synchronized(lock) {
            val seq = nextSeq++
            // 饱和加法：delayMs 接近 Long.MAX_VALUE 时 nowMs + delayMs 溢出为负，堆顶到期判定
            // （nowMs >= dueMs）会立即成立，超大延迟被提前触发；溢出时钉在 Long.MAX_VALUE。
            val fireAt = if (nowMs >= 0L && delayMs > Long.MAX_VALUE - nowMs) {
                Long.MAX_VALUE
            } else {
                nowMs + delayMs
            }
            heap.add(Entry(fireAt, seq, generation, block))
            siftUp(heap.size - 1)
            return seq
        }
    }

    /**
     * 执行所有已到期任务（至多 [max] 个），返回执行条数。
     *
     * 任务体在调用线程（帧泵 / VM 线程）执行，契约上**必须廉价**：通常是 `mailbox.post`。
     */
    fun drainDue(nowMs: Long, max: Int): Int {
        var ran = 0
        while (ran < max) {
            val entry = synchronized(lock) {
                if (heap.isEmpty() || heap[0].dueMs > nowMs) return ran
                popMin()
            }
            entry.block()
            ran++
        }
        return ran
    }

    /** 丢弃某一代际的全部延迟任务（读档/切场景/关会话）。返回丢弃条数。 */
    fun cancelGeneration(generation: Long): Int = synchronized(lock) {
        val before = heap.size
        heap.removeAll { it.generation == generation }
        heap.sortWith(ORDER)
        // 重建堆：removeAll 后数组不再满足堆序，重新自底向上 sift。
        for (i in heap.size / 2 - 1 downTo 0) siftDown(i)
        before - heap.size
    }

    fun size(): Int = synchronized(lock) { heap.size }

    fun isEmpty(): Boolean = synchronized(lock) { heap.isEmpty() }

    private fun popMin(): Entry {
        val min = heap[0]
        val last = heap.removeAt(heap.size - 1)
        if (heap.isNotEmpty()) {
            heap[0] = last
            siftDown(0)
        }
        return min
    }

    private fun siftUp(start: Int) {
        var i = start
        while (i > 0) {
            val parent = (i - 1) / 2
            if (ORDER.compare(heap[i], heap[parent]) >= 0) return
            swap(i, parent)
            i = parent
        }
    }

    private fun siftDown(start: Int) {
        var i = start
        while (true) {
            val left = i * 2 + 1
            if (left >= heap.size) return
            var smallest = left
            val right = left + 1
            if (right < heap.size && ORDER.compare(heap[right], heap[left]) < 0) smallest = right
            if (ORDER.compare(heap[smallest], heap[i]) >= 0) return
            swap(i, smallest)
            i = smallest
        }
    }

    private fun swap(a: Int, b: Int) {
        val tmp = heap[a]
        heap[a] = heap[b]
        heap[b] = tmp
    }

    private companion object {
        val ORDER: Comparator<Entry> = compareBy<Entry>({ it.dueMs }, { it.seq })
    }
}
