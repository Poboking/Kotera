package com.eratw.port.core.mech.jealousy

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicSaveSection
import com.eratw.port.core.mech.MechanicTier

/**
 * M8 嫉妒机制（CONTRACT-HIMERA-W2.md §3 M8 jealousy）。
 *
 * 两张**稀疏有向矩阵**（占有度 / 察觉度）由 [JealousyMatrixStore] 承载，只存非零条目。
 * 占有度越过 [DEFAULT_SPIKE_THRESHOLD] 一类阈值的上升沿触发 `mech.jealousy.spike`（a, b）；
 * 导演节流两道：同 pair 每 [pairCooldownTurns] 回合最多一次、全图每回合最多
 * [maxSpikesPerTurn] 次。节流只压事件发射，不压数值累积。
 *
 * 纯 JVM：无 Android API、无 kotlin.random、无静态可变全局；状态全在实例。
 * 本机制不需要随机：阈值与节流均为确定性规则。
 *
 * 持久化：本类同时是 [MechanicSaveSection]（段 id = [JealousyMatrixStore.SECTION_ID]，
 * 版本 = [JealousyMatrixStore.SECTION_VERSION]），段载荷只写两张矩阵的非零条目；
 * 容器侧 mech.bin 段框由 M0 host 负责，本类只管段内字节。
 */
class JealousyMechanic(
    spikeThreshold: Int = DEFAULT_SPIKE_THRESHOLD,
    private val pairCooldownTurns: Int = DEFAULT_PAIR_COOLDOWN_TURNS,
    private val maxSpikesPerTurn: Int = DEFAULT_MAX_SPIKES_PER_TURN,
    private val emitter: (eventId: String, a: Int, b: Int) -> Unit = { _, _, _ -> },
) : JealousyMatrixStore(spikeThreshold), Mechanic {

    init {
        require(spikeThreshold in 1..SparsePairMatrix.MAX_VALUE) {
            "阈值必须在 1..${SparsePairMatrix.MAX_VALUE}：$spikeThreshold"
        }
        require(pairCooldownTurns >= 1) { "pair 冷却回合数必须 ≥1：$pairCooldownTurns" }
        require(maxSpikesPerTurn >= 1) { "全图每回合上限必须 ≥1：$maxSpikesPerTurn" }
    }

    override val id: String = JealousyMatrixStore.SECTION_ID
    override val displayKey: String = "mech.jealousy.display"
    override val defaultTier: MechanicTier = MechanicTier.STANDARD
    override val saveSection: MechanicSaveSection = this

    /** 每 pair 最近一次实际发射 spike 的回合（节流用，不进存档段）。 */
    private val lastSpikeTurn = HashMap<Long, Long>()

    private var currentTurn: Long = 0L
    private var spikesThisTurn: Int = 0
    private var boundEmitter: ((String, Int, Int) -> Unit)? = null

    /** 本实例累计实际发射的 spike 数（测试与取证用）。 */
    var totalEmitted: Int = 0
        private set

    /** 本回合已发射数（导演节流读数）。 */
    val spikeCountThisTurn: Int get() = spikesThisTurn

    /** 阈值上升沿接入导演节流：是否真的发射由 [requestSpike] 的节流规则决定。 */
    internal override val onRising: (Int, Int) -> Unit = { a, b -> requestSpike(a, b) }

    /** 某 pair 最近一次 spike 回合；从未发射返回 null。 */
    fun lastSpikeTurn(a: Int, b: Int): Long? = lastSpikeTurn[SparsePairMatrix.key(a, b)]

    /**
     * 回合推进：重置全图本回合发射计数并记录当前回合。
     * 回合单调递增；读档后回合从 0 重启，节流瞬态随 [decode] 清空。
     */
    fun advanceTurn(turn: Long) {
        require(turn >= 0) { "回合数不能为负：$turn" }
        if (turn != currentTurn) spikesThisTurn = 0
        currentTurn = turn
    }

    /**
     * 导演显式请求某 pair 的 spike（阈值已达时）。
     * 节流规则：同 pair 距上次实际发射不足 [pairCooldownTurns] 回合 → 压制；
     * 本回合全图已达 [maxSpikesPerTurn] 次 → 压制。返回是否实际发射。
     */
    fun requestSpike(a: Int, b: Int): Boolean {
        val k = SparsePairMatrix.key(a, b)
        val last = lastSpikeTurn[k]
        val eligible = possessiveness(a, b) >= spikeThreshold &&
            (last == null || currentTurn - last >= pairCooldownTurns) &&
            spikesThisTurn < maxSpikesPerTurn
        if (eligible) fireSpike(a, b)
        return eligible
    }

    /**
     * 导演每回合扫一遍全部有序 pair（不含自环），对达阈值者尝试发射；
     * 全图上限 [maxSpikesPerTurn] 由 [requestSpike] 兜底。返回本回合实际发射数。
     */
    fun evaluateDueSpikes(charaCount: Int): Int {
        require(charaCount >= 0) { "角色数不能为负：$charaCount" }
        var fired = 0
        for (a in 0 until charaCount) {
            for (b in 0 until charaCount) {
                if (a != b && possessiveness(a, b) >= spikeThreshold && requestSpike(a, b)) fired++
            }
        }
        return fired
    }

    override fun onSessionStart(ctx: MechanicContext) {
        // 宿主上下文的 emit 只带一个 chara 与一个 int arg：b 走 arg 位。
        boundEmitter = { eventId, a, b -> ctx.emit(eventId, a, b) }
    }

    override fun onTurnTick(ctx: MechanicContext) {
        advanceTurn(ctx.turn)
    }

    override fun decode(bytes: ByteArray) {
        super.decode(bytes)
        // 节流瞬态不跨档：读档后回合从 0 重启，冷却表清空避免旧回合号误压。
        lastSpikeTurn.clear()
        spikesThisTurn = 0
        currentTurn = 0L
    }

    private fun fireSpike(a: Int, b: Int) {
        lastSpikeTurn[SparsePairMatrix.key(a, b)] = currentTurn
        spikesThisTurn++
        totalEmitted++
        val callback = boundEmitter ?: emitter
        callback(EVENT_SPIKE, a, b)
    }

    companion object {
        /** 全局唯一 id，与段 id（[JealousyMatrixStore.SECTION_ID]）同值。 */
        const val ID: String = "mech.jealousy"

        /** spike 事件 id。 */
        const val EVENT_SPIKE: String = "mech.jealousy.spike"

        /** 缺省 spike 阈值：占有度达到 700（0..1000）的上升沿触发。 */
        const val DEFAULT_SPIKE_THRESHOLD: Int = 700

        /** 缺省同 pair 节流：每 3 回合最多一次。 */
        const val DEFAULT_PAIR_COOLDOWN_TURNS: Int = 3

        /** 缺省全图节流：每回合最多 2 次 spike。 */
        const val DEFAULT_MAX_SPIKES_PER_TURN: Int = 2
    }
}
