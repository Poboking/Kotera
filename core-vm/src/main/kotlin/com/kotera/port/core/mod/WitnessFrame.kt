package com.kotera.port.core.mod

import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.InteractionContext

/** 布局缺省在场者上限（`WitnessLayout.maxMembers` 的默认值）。 */
private const val WITNESS_DEFAULT_MAX_MEMBERS = 32

/**
 * 在场者读数的**语料坐标布局**（领域无关注入面，形态同 `ForensicsLayout`）。
 *
 * 读数算法是通用的：读 TARGET，读每个角色的 `CFLAG:<角色>:<位置槽>`，按位置分组；
 * 但「用哪个 CFLAG 元素号当位置、关系槽叫什么」是**宿主语料的配置**而非引擎知识。做成注入后：
 * - core 主源集不出现任何具体 era 游戏的 AutoConst 数值（业务零耦合）；
 * - 宿主不注入（[DISABLED]）⇒ 读取口零调用、`read()` 恒 null，对别的 era 游戏完全隐形；
 * - 多个语料可各给一份布局，共用同一套读数算法。
 *
 * 取值口径与 C# 原版对齐：
 * - `TARGET` / `DAY` / `TIME` 是 1D 具名全局，取值 = 数组的 [scalarIndex] 号元素
 *   （spec: VariableData.cs:28-31；三者注册于 VariableData.cs:3026 / :3014 / :3034）；
 * - `CFLAG` 是角色 1D 变量，取值 = `CharacterList[角色号].DataIntegerArray[CFLAG][元素号]`
 *   （spec: VariableData.cs:451-454，注册见 :3085）。
 *
 * @property positionSlot CFLAG 的「現在位置」元素号；`null` = 关态（零读取、不产帧）。
 * @property relationSlots 关系槽：槽名 → CFLAG 元素号；输出序 = 声明序。
 * @property cflagVar CFLAG 变量名（era 系列通用系统变量，保留默认）。
 * @property targetVar TARGET 变量名（1D 全局，锚点角色号取 [scalarIndex] 号元素）。
 * @property dayVar DAY 变量名（1D 全局）。
 * @property timeVar TIME 变量名（1D 全局）。
 * @property scalarIndex 1D 全局变量取用下标（无下标即 0 号）。
 * @property relationKeyPrefix metadata 里关系键前缀：前缀 + "." + 槽名。
 * @property maxMembers 在场者上限；超出取角色号最小者并置 truncated。
 */
data class WitnessLayout(
    val positionSlot: Long?,
    val relationSlots: Map<String, Long> = emptyMap(),
    val cflagVar: String = "CFLAG",
    val targetVar: String = "TARGET",
    val dayVar: String = "DAY",
    val timeVar: String = "TIME",
    val scalarIndex: Long = 0L,
    val relationKeyPrefix: String = "witness",
    val maxMembers: Int = WITNESS_DEFAULT_MAX_MEMBERS,
) {
    init {
        require(maxMembers > 0) { "maxMembers 必须为正：$maxMembers" }
        require(scalarIndex >= 0L) { "scalarIndex 不能为负：$scalarIndex" }
        require(relationKeyPrefix.isNotBlank()) { "relationKeyPrefix 不能为空" }
        for (name in relationSlots.keys) {
            require(SLOT_NAME.matches(name)) { "关系槽名只允许 [A-Za-z][A-Za-z0-9_]{0,31}：$name" }
        }
    }

    /** 本布局是否启用（宿主是否给了位置格）；关态时读取口一次都不调用。 */
    val enabled: Boolean get() = positionSlot != null

    companion object {
        /** 关态布局：宿主未配置语料坐标时使用，`read()` 恒 null、零读取。 */
        val DISABLED: WitnessLayout = WitnessLayout(positionSlot = null)

        private val SLOT_NAME: Regex = Regex("[A-Za-z][A-Za-z0-9_]{0,31}")
    }
}

/**
 * witness 读数的**取值口**（只读）。抽成接口是为了测试能注入计数替身，
 * 证明关态下引擎对 store 零调用；生产实现见 [of]。
 */
interface WitnessStoreReader {
    /** 按变量名 + 下标读一格；变量未声明 / 下标越界 = null（**绝不抛**）。 */
    fun readInt(varName: String, indices: LongArray): Long?

    /** 角色表行数（CHARANUM）；读不到 = null。 */
    fun charaCount(): Int?

    companion object {
        /**
         * 生产实现：包一层 [VariableStore]。未声明变量在 store 侧抛 CodeEE
         * （`VariableStore.kt:770`），这里逐格 runCatching 折成 null ——
         * witness 是旁路读数，不许把主流程带死。
         */
        fun of(store: VariableStore): WitnessStoreReader = object : WitnessStoreReader {
            override fun readInt(varName: String, indices: LongArray): Long? =
                runCatching { store.readInt(varName, indices) }.getOrNull()

            override fun charaCount(): Int? =
                runCatching { store.characters.count }.getOrNull()
        }
    }
}

/**
 * 一名在场者：角色号 + 本布局声明的关系槽读数。
 *
 * [relations] 只含读得到的槽（未声明 / 越界的槽缺键）；键序 = 布局声明序。
 */
data class WitnessMember(
    val charaNo: Long,
    val relations: Map<String, Long>,
)

/**
 * 一帧在场者读数（M4）。**只读快照**：一次性算完、不持 store 引用，可跨线程传递。
 *
 * @property anchor 锚点角色号（TARGET 的 scalarIndex 号元素）。
 * @property targetPosition 锚点所在位置（CFLAG 位置槽读数）。
 * @property day DAY 读数（宿主语料用它当时段档的日期基）。
 * @property time TIME 读数（eraTW 里是时段档，语义归语料 / Mod）。
 * @property members 在场者（与锚点同位置、不含锚点），按角色号升序，最多 maxMembers 个。
 * @property relations metadata 关系键（已含布局前缀）→ 值（角色号:值 升序逗号连，未灌过的 0 也照搬）；
 *   键序 = 布局声明序，数据全空也出键（键集由布局决定，不看数据）。
 * @property truncated 在场者是否被 maxMembers 截断。
 */
data class WitnessFrame(
    val anchor: Long,
    val targetPosition: Long,
    val day: Long?,
    val time: Long?,
    val members: List<WitnessMember>,
    val relations: Map<String, String>,
    val truncated: Boolean = false,
) {
    /** 在场者角色号（升序）。 */
    val witnessNos: List<Long> get() = members.map { it.charaNo }

    /**
     * 引擎读出的只读载荷：宿主把它原样塞进 [InteractionContext.metadata]
     * （`InteractionApi.kt:74-76`：引擎不解释 metadata 含义）。
     *
     * 键序固定 = witness / witnessCount / target / targetPos / day / time + 布局关系序
     * —— 同状态逐字节确定性，可当缓存键或日志比对。
     */
    fun metadata(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out[META_WITNESS] = witnessNos.joinToString(",")
        out[META_WITNESS_COUNT] = members.size.toString()
        out[META_TARGET] = anchor.toString()
        out[META_TARGET_POS] = targetPosition.toString()
        day?.let { out[META_DAY] = it.toString() }
        time?.let { out[META_TIME] = it.toString() }
        out.putAll(relations)
        return out
    }

    /**
     * 把本帧包成交互上下文：发起者与参与者仍由宿主解析（[EntityId] 是引擎位域句柄，
     * 不能由角色号现造），本方法只负责 metadata 原样透传。
     */
    fun interactionContext(
        interactionId: String,
        actor: EntityId,
        targets: List<EntityId>,
        primaryTarget: EntityId? = null,
    ): InteractionContext =
        InteractionContext(interactionId, actor, targets, primaryTarget, metadata())

    companion object {
        /** metadata 在场者键（与宿主 `ModInteractionWire.WITNESS_KEY` 同值同义）。 */
        const val META_WITNESS: String = "witness"

        /** metadata 在场者数键（与宿主同值同义）。 */
        const val META_WITNESS_COUNT: String = "witnessCount"

        /** metadata 锚点角色号键（与宿主同值同义）。 */
        const val META_TARGET: String = "target"

        /** metadata 锚点位置键（与宿主同值同义）。 */
        const val META_TARGET_POS: String = "targetPos"

        /** metadata DAY 键（与宿主同值同义）。 */
        const val META_DAY: String = "day"

        /** metadata TIME 键（宿主既有五键之外新增：时段读数）。 */
        const val META_TIME: String = "time"
    }
}

/** 一次读数的锚点中间态（私有，不出口）。 */
internal class WitnessAnchor(
    val charaNo: Long,
    val position: Long,
    val charaCount: Int,
)
