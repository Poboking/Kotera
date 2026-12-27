package com.kotera.port.modfamily.lineage

import com.kotera.port.modapi.EntityId

/**
 * 血缘图节点键（LINEAGE-S1）。
 *
 * 图里有两类节点：**血统子嗣实体**（底层身份 = [EntityId.raw]，位域由引擎 [EntityIdCodec] 发放，
 * 恒为非负）与 **CSV 初祖母锚**（原作角色不是扩展实体，没有 [EntityId]；本 mod 用负数空间
 * `-(csvNo)` 表达，csvNo ∈ 1..999 是原作 CSV 编号域）。两段数值空间天然不相交，零编码假设。
 *
 * [EntityId.NULL]（raw == 0）不作为图节点出现：母键为空时由登记面折算成初祖母锚
 * （见 [MaternalGraph.ChildRecord] 的 KDoc），父键为空表示「父亲 = MASTER（玩家）」，即缺省语义。
 */
@JvmInline
value class LineageKey(val raw: Long) {

    /** 是否初祖母锚节点（负数空间）。 */
    val isMatriarch: Boolean get() = raw < 0

    /** 是否空键哨兵（[NULL]，raw == 0）：图节点校验用它挡「无节点」的输入。 */
    val isNull: Boolean get() = raw == 0L

    /** 初祖母锚的原作 CSV 编号；仅 [isMatriarch] 为 true 时有意义。 */
    val matriarchCsvNo: Int
        get() {
            require(raw < 0) { "matriarchCsvNo 只对初祖母锚有意义：$raw" }
            return (-raw).toInt()
        }

    override fun toString(): String =
        if (isMatriarch) "LineageKey(matriarch#$matriarchCsvNo)" else "LineageKey(entity#$raw)"

    companion object {
        /** 空键：表示「无父」（父亲 = MASTER）或「该位置不适用」。永不作为图节点。 */
        val NULL: LineageKey = LineageKey(0L)

        /** 实体节点键。空引用抛 [IllegalArgumentException]（空值语义见类 KDoc）。 */
        fun ofEntity(id: EntityId): LineageKey {
            require(!id.isNull) { "LineageKey.ofEntity 拒绝空引用" }
            return LineageKey(id.raw)
        }

        /** 初祖母锚节点键。csvNo 必须落在原作 CSV 编号域 1..999。 */
        fun ofMatriarchCsv(csvNo: Int): LineageKey {
            require(csvNo in MATRIARCH_CSV_MIN..MATRIARCH_CSV_MAX) {
                "初祖母 CSV 编号越界（应为 1..999）：$csvNo"
            }
            return LineageKey(-csvNo.toLong())
        }

        /** 原作 CSV 编号域下界（eraTW 角色编号从 1 起）。 */
        const val MATRIARCH_CSV_MIN: Int = 1

        /** 原作 CSV 编号域上界（蓝图 §4.2 的 virtualCsvNo = 10000+ 从 1000 以上让路）。 */
        const val MATRIARCH_CSV_MAX: Int = 999
    }
}

/** 亲子边的家长角色。本系统子嗣恒为女儿（蓝图语境），故无「儿子」枚举位。 */
enum class ParentRole { MOTHER, FATHER }

/**
 * 亲缘分型（LINEAGE-S1 首版口径，对应蓝图 §4.1 的伦理判定输入面）。
 *
 * `kinshipKind(a, b)` 语义 = **a 相对 b 的亲缘身份**：MOTHER = a 是 b 的生母、
 * DAUGHTER = a 是 b 的亲生女儿、MATERNAL_AUNT = a 是 b 的姨母（a 与 b 的生母同母）。
 * 对称询问取补集即可：`kinshipKind(a, b)` 与 `kinshipKind(b, a)` 互为镜像位。
 *
 * S1 边界（刻意不扩）：
 * - 直系枚举只走**母系链**（MOTHER 边）；父系直系（父之母 = 祖母等）与姨甥以外的旁系
 *   （堂表、伯叔姑）S2 按伦理判定真实需要再扩 —— 蓝图 §8.1/§8.2 的判定面全部落在
 *   母女/姐妹/祖孙/姨甥四族上。
 * - 姐妹分型的「同父」把 **双空父键 = 同为 MASTER 之女** 计入：本系统所有子嗣的缺省父都是
 *   玩家（蓝图 §4.2 fatherUuid 默认 0L），异母同 MASTER 正是蓝图「异母姐妹」的主形态。
 */
enum class KinshipKind {
    SELF,
    MOTHER,
    DAUGHTER,
    GRANDMOTHER,
    GRANDDAUGHTER,
    FULL_SISTER,
    HALF_SISTER_MATERNAL,
    HALF_SISTER_PATERNAL,
    MATERNAL_AUNT,
    MATERNAL_NIECE,
    UNRELATED,
}
