package com.kotera.port.modtesting

import com.kotera.port.core.mod.WitnessFrame
import com.kotera.port.core.mod.WitnessLayout
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.InteractionPhase
import com.kotera.port.modapi.InteractionResult
import com.kotera.port.modapi.modDeclarations
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BENCH_PACKAGE: String = "test.witness"
private const val POSITION_SLOT: Long = 300L
private const val AFFECTION_SLOT: Long = 5L
private const val TARGET_CHARA: Long = 3L
private const val MEMBER_LAST: Long = 5L
private const val POSITION_STAND: Long = 7L
private const val POSITION_SEAT: Long = 9L
private const val DAY_VALUE: Long = 12L
private const val TIME_VALUE: Long = 2L
private const val AFFECTION_VALUE: Long = 8L
private const val CHARA_COUNT: Int = 6
private const val ACTOR_RAW: Long = 1L

/**
 * witness 台架镜像测试（FAMILY-READY M4 批次 3）。
 *
 * 钉两件事：① 台架灌值后读到的帧 = 引擎同一实现的结果（含 metadata 键序）；
 * ② 帧 metadata 原样进 [com.kotera.port.modapi.InteractionContext]，经交互相位机派发到处理器。
 */
class WitnessBenchTest {

    private fun benchLayout(): WitnessLayout = WitnessLayout(
        positionSlot = POSITION_SLOT,
        relationSlots = linkedMapOf("affection" to AFFECTION_SLOT),
    )

    private fun manifest() = modDeclarations(BENCH_PACKAGE, version = "0.1") {
        interactionHook(InteractionPhase.PRE)
    }

    /** 六角色，0/1/5 与锚点 3 同位置；0 号带一个 affection 关系位。 */
    private fun seededBench(): WitnessBench {
        val bench = WitnessBench(benchLayout())
        repeat(CHARA_COUNT) { bench.addChara() }
        bench.setTarget(TARGET_CHARA)
        bench.setDay(DAY_VALUE)
        bench.setTime(TIME_VALUE)
        val positions = listOf(
            POSITION_STAND, POSITION_STAND, POSITION_SEAT,
            POSITION_STAND, POSITION_SEAT, POSITION_STAND,
        )
        positions.forEachIndexed { index, position -> bench.setPosition(index, position) }
        bench.setRelation(0, "affection", AFFECTION_VALUE)
        return bench
    }

    @Test
    fun `台架灌值后帧形状与引擎口径一致`() {
        val bench = seededBench()
        val frame = assertNotNull(bench.frame())

        assertEquals(listOf(0L, 1L, MEMBER_LAST), frame.witnessNos)
        assertEquals(TARGET_CHARA, frame.anchor)
        assertEquals(POSITION_STAND, frame.targetPosition)
        assertEquals(
            listOf("witness", "witnessCount", "target", "targetPos", "day", "time", "witness.affection"),
            bench.metadata().keys.toList(),
        )
        // 关系槽按「全在场者原样搬数」出键：未灌过的是 0（引擎不解释 0 的含义），故不是只有 0 号
        assertEquals("0:$AFFECTION_VALUE,1:0,5:0", bench.metadata()["witness.affection"])
        assertEquals(frame.metadata(), bench.metadata())
    }

    @Test
    fun `帧 metadata 原样进交互上下文并经相位机派发`() {
        val bench = seededBench()
        val frame = assertNotNull(bench.frame())
        val world = TestWorld.ofManifests(manifest())
        var seen: Map<String, String>? = null
        try {
            val context = world.newContext(BENCH_PACKAGE)
            context.interactionsRecorder.registerHook(InteractionPhase.PRE) { hook ->
                seen = hook.interaction.metadata
                InteractionResult.CONTINUE
            }
            val actor = EntityId(ACTOR_RAW)
            val targets = listOf(EntityId(TARGET_CHARA))

            val result = context.interactionsRecorder.run(
                frame.interactionContext("test.witness.run", actor, targets),
            ) { null }

            assertTrue(result.failures.isEmpty(), "处理器不得失败")
            assertEquals(frame.metadata(), seen, "处理器收到的 metadata 必须与帧逐键一致")
            // 相位机一次 run 会走完五相位；本台架只注册 PRE，断言它确实被走到
            assertTrue(
                context.interactionsRecorder.lastPhaseOrder.contains(InteractionPhase.PRE),
                "PRE 相位必须被走：${context.interactionsRecorder.lastPhaseOrder}",
            )
        } finally {
            world.close()
        }
    }

    @Test
    fun `关态台架不产帧且上下文点名报错`() {
        val bench = WitnessBench(WitnessLayout.DISABLED)

        assertNull(bench.frame(), "关态不产帧")
        assertTrue(bench.metadata().isEmpty(), "关态 metadata 为空")
        assertFailsWith<IllegalArgumentException> {
            bench.context("test.witness.run", EntityId(ACTOR_RAW), emptyList())
        }
    }

    @Test
    fun `未声明的槽与关态位置槽直接点名报错`() {
        val bench = WitnessBench(benchLayout())

        assertFailsWith<IllegalStateException> { bench.setRelation(0, "unknown", AFFECTION_VALUE) }
        assertFailsWith<IllegalStateException> {
            WitnessBench(WitnessLayout.DISABLED).setPosition(0, POSITION_STAND)
        }
    }

    @Test
    fun `metadata 五键加 time 与关系的取值口径`() {
        val bench = seededBench()
        val meta = bench.metadata()

        assertEquals(WitnessFrame.META_WITNESS, "witness")
        assertEquals("0,1,$MEMBER_LAST", meta[WitnessFrame.META_WITNESS])
        assertEquals(3.toString(), meta[WitnessFrame.META_WITNESS_COUNT])
        assertEquals(TARGET_CHARA.toString(), meta[WitnessFrame.META_TARGET])
        assertEquals(POSITION_STAND.toString(), meta[WitnessFrame.META_TARGET_POS])
        assertEquals(DAY_VALUE.toString(), meta[WitnessFrame.META_DAY])
        assertEquals(TIME_VALUE.toString(), meta[WitnessFrame.META_TIME])
    }
}
