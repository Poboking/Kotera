package com.eratw.port.core.mech.exposure

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng
import com.eratw.port.core.mech.MechanicSaveSection
import com.eratw.port.core.mech.MechanicTier

/**
 * M5 暴露机制：场所私密度 + 清醒目击者 + 暴露值累计与 caught 事件（CONTRACT-HIMERA-W2.md §3-M5）。
 *
 * 语义口径（契约原文）：
 * - 私密度：场所分 0..100，由 [ExposureConfig.privacyScores] 参数表注入。
 * - 目击者：同场候选角色中「清醒且非参与者」；清醒判定走构造注入的 [awake] 谓词，
 *   本包不 import M6 bodystate / M3 stage 等任何兄弟机制包，避免未合流编译红。
 * - 暴露增量：ΔE = clamp(noise + nowEx·25/(1+selfControl)·privacyFactor − stealth, min=5)。
 *   noise 取自 [MechanicRng]（机制独立确定性流，不消耗游戏 RNG）；selfControl / stealth
 *   由构造注入的取值器提供（机制不直接拿 CharacterTable）；[tick] 的 intensity 乘在
 *   动作驱动的增长项 nowEx·25/(1+selfControl)·privacyFactor 上（契约公式未显式写 intensity
 *   的位置，此为实现口径，见交付 TODO(verify)）。
 * - 累计 ≥ 阈值：emit("mech.exposure.caught", chara, witnesses.size)，并把该角色暴露值
 *   清零 50%（保留 [ExposureConfig.catchRetainRatio]，默认 0.5）。SPI 的 emit 只有单 Int
 *   载荷，目击者完整名单与前后暴露值挂在 [lastCaughtRecord] 供 W2.5 宿主读取。
 *
 * 场景瞬时态（场所 / 参与者 / 候选目击者 / 各角色暴露值 / tick 幂等键 / caught 标记）全部
 * 挂实例；[endScene] 与重入 [beginScene] 时清空，无幽灵。本机制无持久段（[saveSection] = null）。
 *
 * 纯 JVM：无 Android API、无 kotlin.random、无静态可变全局。
 */
class ExposureMechanic(
    private val config: ExposureConfig = ExposureConfig(),
    private val awake: (Int) -> Boolean,
    private val selfControlOf: (Int) -> Double = { ZERO },
    private val stealthOf: (Int) -> Double = { ZERO },
    private val rngOverride: MechanicRng? = null,
) : Mechanic {

    override val id: String = ID
    override val displayKey: String = DISPLAY_KEY
    override val defaultTier: MechanicTier = MechanicTier.STANDARD
    override val saveSection: MechanicSaveSection? = null

    private var ctx: MechanicContext? = null

    // ---- 场景瞬时态（endScene / 重入 beginScene 时整体清空）----
    private var sceneActive: Boolean = false
    private var place: String? = null
    private var participants: Set<Int> = emptySet()
    private var candidateWitnesses: Set<Int> = emptySet()
    private val exposureByActor: MutableMap<Int, Double> = LinkedHashMap()
    private val processedTickKeys: MutableSet<String> = HashSet()
    private var caughtFlag: Boolean = false
    private var lastCaught: CaughtRecord? = null

    override fun onSessionStart(ctx: MechanicContext) {
        this.ctx = ctx
    }

    /**
     * 开启一个暴露场景。重入（场景未结束再次调用）等价于先 [endScene] 再开新场景，
     * 旧场景的暴露值 / caught 标记 / 幂等键全部丢弃，不携带幽灵状态。
     *
     * @param place 场所 id，须能在 [ExposureConfig.privacyScores] 或默认私密度下取值。
     * @param participants 参与者角色下标（目击者排除集合）。
     * @param witnesses 同场候选目击者角色下标；是否真为目击者由 [awake] 谓词实时过滤。
     */
    fun beginScene(place: String, participants: Collection<Int>, witnesses: Collection<Int>) {
        resetScene()
        require(place.isNotBlank()) { "place 不能为空" }
        sceneActive = true
        this.place = place
        this.participants = participants.toSet()
        this.candidateWitnesses = witnesses.toSet()
    }

    /**
     * 推进一次暴露结算，返回该 actor 结算后的累计暴露值。
     *
     * 幂等：同一 tick 重复调用不重复累计、不重复发事件。去重键优先用显式 [tickId]，
     * 否则用 [MechanicContext.turn]（同回合同 actor 同 intensity 视为同一 tick）；
     * 两者皆无（无 ctx 且未传 tickId）时每次调用都视为新 tick。
     *
     * @param intensity 动作强度（非负有限数），乘在动作驱动增长项上。
     * @param tickId 可选 tick 幂等标识（宿主有稳定 tick id 时传入）。
     */
    fun tick(actor: Int, intensity: Double, tickId: Long? = null): Double {
        check(sceneActive) { "beginScene 未调用：tick 只能在场景进行中调用" }
        require(intensity.isFinite() && intensity >= ZERO) { "intensity 必须为非负有限数：$intensity" }

        val dedupeScope = tickId?.let { "id:$it" } ?: ctx?.turn?.let { "turn:$it" }
        if (dedupeScope != null) {
            val dedupeKey = "$dedupeScope|$actor|$intensity"
            if (!processedTickKeys.add(dedupeKey)) {
                return exposureByActor[actor] ?: ZERO
            }
        }

        val scenePlace = place ?: error("场景已激活但 place 为空，状态不一致")
        val nowEx = exposureByActor[actor] ?: ZERO
        val selfControl = selfControlOf(actor).coerceAtLeast(ZERO)
        val stealth = stealthOf(actor).coerceAtLeast(ZERO)
        val rng = rngOverride ?: ctx?.rng ?: error("ExposureMechanic 缺少 MechanicRng：构造注入 rng 或先 onSessionStart")
        val noise = rng.nextDouble() * config.noiseScale
        val privacyFactor = privacyFactor(scenePlace)

        val growth = nowEx * GROWTH_COEFFICIENT * privacyFactor * intensity / (ONE + selfControl)
        val delta = maxOf(config.minDelta, noise + growth - stealth)
        val accumulated = nowEx + delta
        exposureByActor[actor] = accumulated

        if (accumulated >= config.catchThreshold) {
            val witnesses = resolveWitnesses()
            val retained = accumulated * config.catchRetainRatio
            exposureByActor[actor] = retained
            caughtFlag = true
            lastCaught = CaughtRecord(
                chara = actor,
                witnesses = witnesses,
                exposureBeforeCatch = accumulated,
                exposureAfterCatch = retained,
            )
            // SPI emit 仅单 Int 载荷：目击者数走 arg，完整名单挂 lastCaughtRecord。
            ctx?.emit(EVENT_CAUGHT, actor, witnesses.size)
        }
        return exposureByActor[actor] ?: ZERO
    }

    /** 本场景是否已触发过 caught（粘性标记，[endScene] / 重入 [beginScene] 时复位）。 */
    fun caught(): Boolean = caughtFlag

    /** 结束场景：清空全部瞬时态（暴露值、目击者缓存、幂等键、caught 标记、最近记录）。 */
    fun endScene() {
        resetScene()
    }

    /**
     * 当前有效目击者：候选中「清醒且非参与者」，按角色下标升序返回（确定性顺序便于断言）。
     * 每次调用都实时过 [awake] 谓词，场景中角色入睡 / 醒来即时反映。
     */
    fun resolveWitnesses(): List<Int> =
        candidateWitnesses.asSequence()
            .filter { it !in participants }
            .filter { awake(it) }
            .sorted()
            .toList()

    /** 某角色当前累计暴露值；场景结束后恒为 0。 */
    fun exposureOf(actor: Int): Double = exposureByActor[actor] ?: ZERO

    /** 最近一次 caught 记录；本场景未触发过返回 null。 */
    fun lastCaughtRecord(): CaughtRecord? = lastCaught

    /** 场所隐私因子 = 场所分 / 100；未登记场所用配置的默认私密度。 */
    private fun privacyFactor(place: String): Double =
        (config.privacyScores[place] ?: config.defaultPrivacy).toDouble() / ExposureConfig.PRIVACY_SCALE

    private fun resetScene() {
        sceneActive = false
        place = null
        participants = emptySet()
        candidateWitnesses = emptySet()
        exposureByActor.clear()
        processedTickKeys.clear()
        caughtFlag = false
        lastCaught = null
    }

    /**
     * 一次 caught 的事实记录。[MechanicContext.emit] 仅携带目击者数量，
     * 完整目击者名单与触发前后暴露值挂在这里，供 W2.5 宿主在事件后读取。
     */
    data class CaughtRecord(
        val chara: Int,
        val witnesses: List<Int>,
        val exposureBeforeCatch: Double,
        val exposureAfterCatch: Double,
    )

    companion object {
        const val ID: String = "mech.exposure"
        const val DISPLAY_KEY: String = "mech.exposure.display"
        const val EVENT_CAUGHT: String = "mech.exposure.caught"

        /** 公式中 nowEx 增长项的基础系数 25。 */
        const val GROWTH_COEFFICIENT: Double = 25.0

        private const val ZERO: Double = 0.0
        private const val ONE: Double = 1.0
    }
}
