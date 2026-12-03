package com.eratw.port.core.mech.desire

/**
 * 单角色来源环形账与序号计数器（纯实例状态，无静态可变全局）。
 *
 * 每个角色一条容量 [capacity] 的环形队列：超出容量时最旧条目被丢弃，
 * 只保留最近 [capacity] 条（契约判据③）。
 */
internal class DesireLedger(private val capacity: Int) {
    private val entries = HashMap<Int, ArrayDeque<DesireSourceEntry>>()
    private val seqCounters = HashMap<Int, Long>()

    /** 追加一条来源记录；超容量时丢弃最旧。 */
    fun append(chara: Int, entry: DesireSourceEntry) {
        val deque = entries.getOrPut(chara) { ArrayDeque(capacity) }
        deque.addLast(entry)
        while (deque.size > capacity) {
            deque.removeFirst()
        }
    }

    /** 快照（拷贝），按追加顺序返回；无记录返回空表。 */
    fun snapshot(chara: Int): List<DesireSourceEntry> =
        entries[chara]?.toList() ?: emptyList()

    /** 取下一个单调序号（从 0 起）。 */
    fun nextSeq(chara: Int): Long {
        val next = seqCounters[chara] ?: 0L
        seqCounters[chara] = next + 1L
        return next
    }

    /** 当前序号计数器值（持久化用）。 */
    fun seqOf(chara: Int): Long = seqCounters[chara] ?: 0L

    /** 直接装载持久化数据（decode 用）；超出容量的旧记录被裁掉。 */
    fun load(chara: Int, records: List<DesireSourceEntry>, nextSeq: Long) {
        val deque = ArrayDeque<DesireSourceEntry>(capacity)
        records.forEach { deque.addLast(it) }
        while (deque.size > capacity) {
            deque.removeFirst()
        }
        entries[chara] = deque
        seqCounters[chara] = nextSeq
    }

    fun clear() {
        entries.clear()
        seqCounters.clear()
    }

    fun knownCharas(): Set<Int> = entries.keys.toSet()
}
