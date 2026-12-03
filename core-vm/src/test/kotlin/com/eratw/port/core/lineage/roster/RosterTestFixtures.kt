package com.eratw.port.core.lineage.roster

import com.eratw.port.core.lineage.LineageEventSink
import com.eratw.port.core.lineage.LineageNode
import com.eratw.port.core.lineage.LineageStage
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** 测试用热态：除稀疏节点外带引擎运行期瞬态字段（HP / 位置标签）。 */
internal data class FakeHot(
    val id: Int,
    val sparse: LineageNode,
    val hp: Int,
    val runtimeTag: String,
)

/** 记录全部转发事件的下游 sink。 */
internal class RecordingSink : LineageEventSink {
    val events = mutableListOf<Triple<String, Int, Int>>()

    override fun emit(eventId: String, chara: Int, arg: Int) {
        events.add(Triple(eventId, chara, arg))
    }
}

private const val SEED_MULTIPLIER = 7919L
private const val LCG_MULTIPLIER = 6364136223846793005L
private const val LCG_INCREMENT = 1442695040888963407L

/** 构造确定性测试节点：1、2 为根（无双亲），其余双亲为 1、2；阶段轮转覆盖全部枚举。 */
internal fun rosterTestNode(id: Int): LineageNode {
    val parents = if (id <= 2) emptyList() else listOf(1, 2)
    val stage = LineageStage.entries[id % LineageStage.entries.size]
    return LineageNode(
        id = id,
        parentIds = parents,
        birthDay = id * 3,
        stage = stage,
        seed = id.toLong() * SEED_MULTIPLIER + 1L,
    )
}

/** 构造测试池：loader 造带运行期字段的热态，extractor 重建稀疏节点。 */
internal fun buildTestPool(
    capacityHot: Int = 60,
    capacityCold: Int = 340,
    sink: RecordingSink? = null,
): RosterPool<FakeHot> = RosterPool<FakeHot>(
    capacityHot = capacityHot,
    capacityCold = capacityCold,
    loader = { id, sparse ->
        FakeHot(id, sparse, hp = 100 + id, runtimeTag = "hot-$id")
    },
    extractor = { hot ->
        val s = hot.sparse
        LineageNode(s.id, s.parentIds, s.birthDay, s.stage, s.seed)
    },
    eventSink = sink,
)

/** 确定性 LCG 推进（禁 kotlin.random；状态挂调用方局部变量）。 */
internal fun nextTestLcg(seed: Long): Long =
    (seed * LCG_MULTIPLIER + LCG_INCREMENT) and Long.MAX_VALUE

/** 用 LCG 序列对池做 rounds 次 swapIn，覆盖反复换入与超容淘汰。 */
internal fun runLcgSwaps(pool: RosterPool<FakeHot>, total: Int, rounds: Int, seed0: Long) {
    var seed = seed0
    repeat(rounds) {
        seed = nextTestLcg(seed)
        val id = 1 + (seed % total.toLong()).toInt()
        pool.swapIn(id)
    }
}

/** 逐 id 逐字段比对：热态取其稀疏快照，冷态直接取节点。 */
internal fun assertAllFieldsPreserved(
    original: Map<Int, LineageNode>,
    pool: RosterPool<FakeHot>,
) {
    for ((id, expected) in original) {
        val hot = pool.inspector.hotState(id)
        val cold = pool.inspector.coldNode(id)
        val actual = hot?.sparse ?: cold
        assertNotNull(actual, "id=$id 既不在热槽也不在冷态")
        assertEquals(expected.id, actual.id, "id=$id 字段 id 丢失")
        assertEquals(expected.parentIds, actual.parentIds, "id=$id 双亲数组丢失/错位")
        assertEquals(expected.birthDay, actual.birthDay, "id=$id 出生日丢失")
        assertEquals(expected.stage, actual.stage, "id=$id 阶段丢失")
        assertEquals(expected.seed, actual.seed, "id=$id 种子丢失")
    }
}
