package com.eratw.port.core.lineage.growth

import com.eratw.port.core.lineage.LineageEventSink

/**
 * 测试用事件记录出口：把 [LineageEventSink.emit] 调用原样记进内存列表，
 * 供里程碑只抛一次 / 事件参数 / 读档不重放等判据断言。纯测试装置，不进主产物。
 */
class RecordingGrowthSink : LineageEventSink {

    /** 一条记录的事件三元组。 */
    data class RecordedEvent(val eventId: String, val chara: Int, val arg: Int)

    val events: MutableList<RecordedEvent> = ArrayList()

    override fun emit(eventId: String, chara: Int, arg: Int) {
        events.add(RecordedEvent(eventId, chara, arg))
    }

    /** 指定事件 id 的抛出次数。 */
    fun count(eventId: String): Int = events.count { it.eventId == eventId }

    /** 指定事件 id 的全部 arg（按抛出序）。 */
    fun args(eventId: String): List<Int> =
        events.filter { it.eventId == eventId }.map { it.arg }

    /** 清空记录（用于分段推进时只看某一段）。 */
    fun clear() {
        events.clear()
    }
}
