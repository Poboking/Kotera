package com.kotera.port.core.async

/**
 * 有界环形队列：多生产者、单消费者（MPSC）。
 *
 * ## P0 的实现取舍
 *
 * 现在是**短临界区**（一次 `synchronized` + 数组下标运算，实测 post 在 100 ns 量级），
 * 不是无锁。理由：P0 的正确性优先，先用最容易审的版本把契约钉住；调用面（`offer/poll/size`）
 * 与无锁实现一致，P4 换 Vyukov 槽位版不需要改任何调用方，也不需要改测试。
 *
 * 关键性质：**满即失败，不阻塞**（ASYNC-PLAN §7 死锁免疫）。生产者是工作线程，绝不允许
 * 它在等消费者。
 */
internal class MpscRing<T>(capacity: Int) {

    init {
        require(capacity > 0) { "capacity 必须为正：$capacity" }
    }

    private val items = arrayOfNulls<Any?>(capacity)
    private val lock = Any()
    private var head = 0
    private var count = 0

    fun offer(value: T): Boolean = synchronized(lock) {
        if (count == items.size) return false
        items[(head + count) % items.size] = value
        count++
        true
    }

    fun poll(): T? = synchronized(lock) {
        if (count == 0) return null
        @Suppress("UNCHECKED_CAST")
        val value = items[head] as T
        items[head] = null
        head = (head + 1) % items.size
        count--
        value
    }

    fun size(): Int = synchronized(lock) { count }
}
