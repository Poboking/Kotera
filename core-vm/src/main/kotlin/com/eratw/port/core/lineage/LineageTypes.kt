package com.eratw.port.core.lineage

/**
 * 家族阶段的**数据枚举**（`CONTRACT-HIMERA-W3` §2-L0.1）。
 *
 * 本枚举只承载「某个节点处于哪一档」这一事实；**判定逻辑不在这里**——`stageFor(ageDays)`
 * 的四段边界（0-14 / 15-29 / 30-44 / 45+）归 L3.1 growth 路，里程碑与向量推进也在那一路。
 * 放在核心包的理由：L3.1 / L7.2 / 角色池三路都要引用同一个阶段类型，各自再发明一个枚举
 * 会在装配层变成三套映射表。
 *
 * [minAgeDay] / [maxAgeDay] 是阶段的名义年龄区间（闭区间，单位 = 游戏内天），
 * [DEAD] 没有年龄区间（`-1..-1`）且**不参与**年龄映射。
 */
enum class LineageStage(val minAgeDay: Int, val maxAgeDay: Int) {
    /** 婴儿：0-14 天。 */
    INFANT(0, 14),

    /** 幼女：15-29 天。 */
    JUVENILE(15, 29),

    /** 少女：30-44 天。 */
    MAIDEN(30, 44),

    /** 成年：45 天起（子嗣类机制一律以此档为前置）。 */
    ADULT(45, Int.MAX_VALUE),

    /** 已故：终态，不再推进阶段。 */
    DEAD(-1, -1),
    ;

    /** 是否仍在世（[DEAD] 为 false）。 */
    val alive: Boolean
        get() = this != DEAD

    /** 名义年龄区间是否覆盖 [ageDays]（[DEAD] 恒 false）。 */
    fun coversAge(ageDays: Int): Boolean = alive && ageDays in minAgeDay..maxAgeDay
}

/**
 * 亲属类型（**b 相对 a 的关系**，见 [FamilyTree.kinship]）。
 *
 * 只收录本波需要的 8 枚。枚举里没有的逆向关系（如「侄女」「孙女」）按 [NONE] 返回并在
 * KDoc 里注明——**不**为了凑对称再造一个枚举值，那是装配层的事。
 */
enum class KinshipType {
    /** b 是 a 的母亲（含养母）。 */
    MOTHER,

    /** b 是 a 的外祖母（2 代祖先；3 代及以上本枚举无对应值，返回 [NONE]）。 */
    GRANDMOTHER,

    /** b 与 a 同父同母（生物双亲集合完全相同且非空）。 */
    SISTER_FULL,

    /** b 与 a 至少共享一位双亲（生物或养亲），但不是 [SISTER_FULL]。 */
    SISTER_HALF,

    /** b 是 a 的女儿（含养女）。 */
    DAUGHTER,

    /** b 是 a 的姨母（a 的双亲之一的姐妹）。 */
    AUNT,

    /** b 是 a 的表姐妹（双亲互为姐妹/兄妹）。 */
    COUSIN,

    /** 以上皆非（含反向无对应枚举值的关系，如 b 是 a 的侄女）。 */
    NONE,
    ;

    /** 直系（母 / 女）：装配层写 RELATION 时按 200 折算。 */
    val isDirect: Boolean
        get() = this == MOTHER || this == DAUGHTER

    /** 姐妹系（全 / 异母）。 */
    val isSister: Boolean
        get() = this == SISTER_FULL || this == SISTER_HALF
}

/**
 * 家族事件 id（抛点常量）。
 *
 * 只描述**事实**（出生 / 阶段变化 / 死亡），不决定演出；消费方（叙事后处理、弹幕、记录）
 * 自行决定是否表现。事件名与本仓既有小写点分命名一致，且与 `MechanicContext.emit` 的
 * `eventId` 同一形状——装配层可以直接把它们转成机制事件。
 */
object LineageEvents {
    /** 新节点加入族谱。`arg` = 出生日。 */
    const val BORN: String = "lineage.born"

    /** 阶段跃迁。`arg` = 新阶段的 ordinal。 */
    const val STAGE: String = "lineage.stage"

    /** 死亡。`arg` = 死亡日。 */
    const val DIED: String = "lineage.died"
}

/**
 * 事件出口（窄面）。
 *
 * 不直接依赖 `MechanicContext`：核心包要保持可单测、零宿主依赖；装配层用一行适配器把
 * 本接口接到 `MechanicContext.emit` 即可（`chara` 语义 = 节点 id 的运行期映射，由装配层负责）。
 */
interface LineageEventSink {
    /** 抛一条家族事件（只描述事实）。 */
    fun emit(eventId: String, chara: Int, arg: Int)
}

/**
 * 族谱节点（不可变值对象）。
 *
 * @property id 稳定身份（正数；跨存档不变，装配层负责与运行期角色下标互映）。
 * @property parentIds **生物学**双亲 id（0..2 位；母 + 母的多母家庭即两位）。养亲不在
 *   节点里，走 [FamilyTree.adopt] 的独立边——两者在亲属判定里都算「双亲」，但
 *   [KinshipType.SISTER_FULL] 只认生物双亲集合完全相同。
 * @property birthDay 出生日（游戏内 `DAY`，非负）。
 * @property stage 当前阶段；推进归 L3.1，本类只存事实。
 * @property seed 该节点的确定性种子（基因 / 外观 / 词库抽取都从这里派生，禁止读全局随机）。
 */
data class LineageNode(
    val id: Int,
    val parentIds: List<Int>,
    val birthDay: Int,
    val stage: LineageStage,
    val seed: Long,
) {
    init {
        require(id > 0) { "节点 id 必须为正数（实际 $id）" }
        require(parentIds.size <= MAX_BIOLOGICAL_PARENTS) {
            "生物双亲最多 $MAX_BIOLOGICAL_PARENTS 位（实际 ${parentIds.size}）"
        }
        require(parentIds.none { it == id }) { "节点 $id 不能把自己列为双亲" }
        require(parentIds.size == parentIds.toSet().size) { "双亲 id 重复：$parentIds" }
        require(parentIds.all { it > 0 }) { "双亲 id 必须为正数：$parentIds" }
        require(birthDay >= 0) { "出生日不能为负（实际 $birthDay）" }
    }

    companion object {
        /** 生物双亲上限：母 + 母。 */
        const val MAX_BIOLOGICAL_PARENTS: Int = 2
    }
}
