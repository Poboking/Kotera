package com.kotera.port.modfamily.lineage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 父母分型血缘图（LINEAGE-S1）：亲缘分型逐类、环拒绝、稳定序。
 *
 * 夹具家谱（初祖母锚 = R1/R2；实体键 = 任意正 Long）：
 * R1 → {A, B}（初代全姐妹，父同为 MASTER 缺省）、R2 → {C}、A → {D, E}、B → {F}、D → {G}。
 */
class MaternalGraphTest {

    private val r1 = LineageKey.ofMatriarchCsv(300)
    private val r2 = LineageKey.ofMatriarchCsv(17)
    private val a = LineageKey(101)
    private val b = LineageKey(102)
    private val c = LineageKey(103)
    private val d = LineageKey(104)
    private val e = LineageKey(105)
    private val f = LineageKey(106)
    private val g = LineageKey(107)

    private fun record(id: LineageKey, mother: LineageKey, father: LineageKey = LineageKey.NULL) =
        MaternalGraph.ChildRecord(id, mother, father)

    private fun graph(vararg records: MaternalGraph.ChildRecord): MaternalGraph =
        MaternalGraph.of(records.toList())

    private val family = graph(
        record(a, r1), record(b, r1), record(c, r2),
        record(d, a), record(e, a), record(f, b), record(g, d),
    )

    @Test
    fun selfAndMatrilinealDirectLine() {
        assertEquals(KinshipKind.SELF, family.kinshipKind(a, a))
        assertEquals(KinshipKind.MOTHER, family.kinshipKind(r1, a), "初祖母锚是初代孩子的生母")
        assertEquals(KinshipKind.DAUGHTER, family.kinshipKind(a, r1))
        assertEquals(KinshipKind.MOTHER, family.kinshipKind(a, d))
        assertEquals(KinshipKind.DAUGHTER, family.kinshipKind(d, a))
    }

    @Test
    fun maternalGrandmotherLine() {
        assertEquals(KinshipKind.GRANDMOTHER, family.kinshipKind(a, g), "a 是 g 的外祖母（g→d→a）")
        assertEquals(KinshipKind.GRANDDAUGHTER, family.kinshipKind(g, a))
        assertEquals(KinshipKind.GRANDMOTHER, family.kinshipKind(r1, d), "初祖母锚同样走母系链到第二代")
        assertEquals(KinshipKind.GRANDDAUGHTER, family.kinshipKind(d, r1))
    }

    @Test
    fun firstGenerationSistersOfSameMatriarchAreFullSisters() {
        assertEquals(KinshipKind.FULL_SISTER, family.kinshipKind(a, b), "同初祖母 + 父同为 MASTER = 全姐妹")
        assertEquals(KinshipKind.FULL_SISTER, family.kinshipKind(b, a))
    }

    @Test
    fun differentMatriarchSameMasterFatherIsPaternalHalfSister() {
        assertEquals(KinshipKind.HALF_SISTER_PATERNAL, family.kinshipKind(a, c), "异母 + 同为 MASTER 之女")
        assertEquals(KinshipKind.HALF_SISTER_PATERNAL, family.kinshipKind(c, a))
    }

    @Test
    fun secondGenerationSistersShareEntityMother() {
        assertEquals(KinshipKind.FULL_SISTER, family.kinshipKind(d, e))
    }

    @Test
    fun crossGenerationSameMasterFatherIsPaternalHalfSister() {
        assertEquals(KinshipKind.HALF_SISTER_PATERNAL, family.kinshipKind(d, f), "母为姐妹的两女仍同为 MASTER 之女")
        assertEquals(KinshipKind.HALF_SISTER_PATERNAL, family.kinshipKind(b, g), "跨代同父（MASTER）异母同理")
    }

    @Test
    fun maternalAuntAndNieceMirrorPair() {
        assertEquals(KinshipKind.MATERNAL_AUNT, family.kinshipKind(e, g), "e 与 g 的生母 d 同母（a）→ e 是 g 的姨母")
        assertEquals(KinshipKind.MATERNAL_NIECE, family.kinshipKind(g, e), "镜像位 = 甥女")
    }

    @Test
    fun unrelatedAcrossDisjointLineages() {
        val e1 = LineageKey(201)
        val isolated = graph(record(a, r1), record(c, r2, e1))
        assertEquals(
            KinshipKind.UNRELATED,
            isolated.kinshipKind(a, c),
            "异母 + 一方有实体父一方缺省 = 父不同 → 无关",
        )
    }

    @Test
    fun matriarchAnchorsAreMutuallyUnrelated() {
        assertEquals(KinshipKind.UNRELATED, family.kinshipKind(r1, r2))
    }

    @Test
    fun childrenOfReturnsRawAscendingStableOrder() {
        val reGraph = graph(record(b, r1), record(a, r1))
        assertEquals(listOf(a, b), reGraph.childrenOf(r1), "构建顺序无关，按 raw 升序")
        assertEquals(listOf(d, e), family.childrenOf(a))
        assertEquals(listOf(a, b), family.childrenOf(r1))
        assertEquals(emptyList(), family.childrenOf(g), "无子女返回空表")
    }

    @Test
    fun motherAndFatherLookup() {
        assertEquals(r1, family.motherOf(a))
        assertEquals(null, family.motherOf(r1), "初祖母锚无母边")
        assertEquals(null, family.fatherOf(a), "缺省父 = MASTER，无父边")
        val e1 = LineageKey(201)
        val withFather = graph(record(a, r1, e1))
        assertEquals(e1, withFather.fatherOf(a))
    }

    @Test
    fun paternalDirectLineIsOutOfS1Scope() {
        val e1 = LineageKey(201)
        val withFather = graph(record(a, r1, e1))
        assertEquals(
            KinshipKind.UNRELATED,
            withFather.kinshipKind(e1, a),
            "父系直系枚举 S1 未开（KinshipKind KDoc 边界）；父实体键仍进图作姐妹分型输入",
        )
    }

    @Test
    fun motherCycleIsRejected() {
        val p = LineageKey(301)
        val q = LineageKey(302)
        val ex = assertFailsWith<MaternalCycleException> { graph(record(p, q), record(q, p)) }
        assertTrue(ex.message.orEmpty().contains("母系环"), "环异常应指明环形态：${ex.message}")
    }

    @Test
    fun selfParentIsRejected() {
        val p = LineageKey(303)
        assertFailsWith<IllegalArgumentException> { graph(record(p, p)) }
    }

    @Test
    fun nullMotherIsRejected() {
        val p = LineageKey(304)
        assertFailsWith<IllegalArgumentException> { graph(record(p, LineageKey.NULL)) }
    }

    @Test
    fun matriarchAnchorAsFatherIsRejected() {
        val p = LineageKey(305)
        assertFailsWith<IllegalArgumentException> { graph(record(p, r1, r2)) }
    }

    @Test
    fun duplicateChildIsRejected() {
        val p = LineageKey(306)
        assertFailsWith<IllegalArgumentException> { graph(record(p, r1), record(p, r2)) }
    }

    @Test
    fun unknownNodeFailsClosed() {
        val stranger = LineageKey(999)
        assertFailsWith<IllegalArgumentException> { family.kinshipKind(stranger, a) }
    }
}
