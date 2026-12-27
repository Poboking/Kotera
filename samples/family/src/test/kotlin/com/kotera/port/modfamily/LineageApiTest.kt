package com.kotera.port.modfamily

import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.get
import com.kotera.port.modfamily.generated.FamilyFacade
import com.kotera.port.modfamily.lineage.GeneticSeed
import com.kotera.port.modfamily.lineage.KinshipKind
import com.kotera.port.modfamily.lineage.LineageKey
import com.kotera.port.modtesting.TestModSession
import com.kotera.port.modtesting.TestWorld
import com.kotera.port.modtesting.runMod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * 血统登记面（S1 并入后的 family 作者面，台架跑法照 FamilyApiTest）：字段落列、序号现算、
 * 母系继承、亲缘查询、存读往返、新局重派、拒绝路径零写盘。
 */
class LineageApiTest {

    private class Fixture(val world: TestWorld, val mod: FamilyMod, val session: TestModSession) {
        val api: LineageApi get() = mod.lineage
    }

    private fun fixture(): Fixture {
        val world = TestWorld.of(FamilyDeclarations)
        val mod = FamilyMod()
        val session = runMod(mod, world, FamilyDeclarations)
        return Fixture(world, mod, session)
    }

    private fun bareEntity(f: Fixture): EntityId = FamilyFacade(f.world.entities).create().id

    @Test
    fun firstGenerationWritesFullFieldSet() {
        val f = fixture()
        val child = f.api.firstGeneration(300, 5)
        val view = f.api.child(child)

        assertEquals(1L, view.linGeneration)
        assertEquals(1L, view.linBirthOrder)
        assertEquals(1L, view.linGlobalBirthOrder)
        assertEquals(300L, view.linRootMatriarchNo)
        assertEquals(5L, view.linBirthDay)
        assertEquals(EntityId.NULL, view.linMother, "初代生母 = CSV 初祖母本体，实体引用列保持 NULL")
        assertEquals(EntityId.NULL, view.linFather, "缺省父 = MASTER")
        assertEquals(FamilyDeclarations.DEFAULT_ARCHETYPE_ID, view.linArchetypeId)
        assertEquals("csv:300=1000", view.linBloodComp)

        val worldSeed = f.session.context.storage.get(FamilyDeclarations.WORLD_SEED)
            ?.trim()?.toLongOrNull()
        assertNotNull(worldSeed, "首次登记必须派生并持久世界种子")
        assertEquals(
            GeneticSeed.deriveChildSeed(worldSeed, LineageKey.ofMatriarchCsv(300).raw, 0L, 1L),
            view.linGeneticSeed,
            "基因种子 =（世界种子, 初祖母锚, MASTER, 全局出生序）纯函数派生",
        )
    }

    @Test
    fun sameMatriarchSiblingsGetSequentialBirthOrder() {
        val f = fixture()
        val first = f.api.firstGeneration(300, 1)
        val second = f.api.firstGeneration(300, 2)
        val otherMatriarch = f.api.firstGeneration(17, 3)

        assertEquals(1L, f.api.child(first).linBirthOrder)
        assertEquals(2L, f.api.child(second).linBirthOrder, "同初祖母在册序递增")
        assertEquals(1L, f.api.child(otherMatriarch).linBirthOrder, "异初祖母序独立")
        assertEquals(3L, f.api.child(otherMatriarch).linGlobalBirthOrder, "全局出生序跨初祖母单调")
        assertEquals("csv:17=1000", f.api.child(otherMatriarch).linBloodComp)
    }

    @Test
    fun descendantInheritsMatrilinealLine() {
        val f = fixture()
        val mother = f.api.firstGeneration(300, 5)
        val child = f.api.descendant(mother, 10)
        val view = f.api.child(child)

        assertEquals(2L, view.linGeneration, "代数 = 生母 + 1")
        assertEquals(1L, view.linBirthOrder)
        assertEquals(2L, view.linGlobalBirthOrder, "全局出生序 = 世界内第几个血统子嗣")
        assertEquals(300L, view.linRootMatriarchNo, "始祖母沿母系链继承")
        assertEquals(mother, view.linMother)
        assertEquals(EntityId.NULL, view.linFather)
        assertEquals(f.api.child(mother).linBloodComp, view.linBloodComp, "血统组成母系全继承")
        assertNotEquals(
            f.api.child(mother).linGeneticSeed,
            view.linGeneticSeed,
            "母子种子分离（出生序与母键不同）",
        )
    }

    @Test
    fun descendantBirthOrderCountsOnlySameMother() {
        val f = fixture()
        val mother = f.api.firstGeneration(300, 5)
        val aunt = f.api.firstGeneration(300, 6)
        assertEquals(2L, f.api.child(aunt).linBirthOrder)
        val first = f.api.descendant(mother, 10)
        val second = f.api.descendant(mother, 11)
        assertEquals(1L, f.api.child(first).linBirthOrder)
        assertEquals(2L, f.api.child(second).linBirthOrder, "同母在册序递增，异母不串号")
        assertNotEquals(
            f.api.child(first).linGeneticSeed,
            f.api.child(second).linGeneticSeed,
            "同母连生种子仍按全局序分离",
        )
    }

    @Test
    fun kinshipKindResolvesThroughApi() {
        val f = fixture()
        val a = f.api.firstGeneration(300, 1)
        val b = f.api.firstGeneration(300, 2)
        val c = f.api.firstGeneration(17, 3)
        val d = f.api.descendant(a, 4)
        val g = f.api.descendant(d, 5)

        assertEquals(KinshipKind.FULL_SISTER, f.api.kinshipKind(a, b))
        assertEquals(KinshipKind.HALF_SISTER_PATERNAL, f.api.kinshipKind(a, c))
        assertEquals(KinshipKind.MOTHER, f.api.kinshipKind(a, d))
        assertEquals(KinshipKind.DAUGHTER, f.api.kinshipKind(d, a))
        assertEquals(KinshipKind.GRANDMOTHER, f.api.kinshipKind(a, g))
        assertEquals(KinshipKind.GRANDDAUGHTER, f.api.kinshipKind(g, a))
    }

    @Test
    fun kinshipUnknownOrNullIsUnrelatedSentinel() {
        val f = fixture()
        val child = f.api.firstGeneration(300, 1)
        val bare = bareEntity(f)
        assertEquals(KinshipKind.UNRELATED, f.api.kinshipKind(EntityId.NULL, child))
        assertEquals(KinshipKind.UNRELATED, f.api.kinshipKind(bare, child), "未登记实体不进图，判无关")
        assertEquals(KinshipKind.UNRELATED, f.api.kinshipKind(child, bare))
    }

    @Test
    fun saveLoadedRoundtripKeepsFieldsAndContinuesOrder() {
        val f = fixture()
        val mother = f.api.firstGeneration(300, 5)
        val child = f.api.descendant(mother, 10)
        val before = f.api.child(child)

        f.session.saveLoaded()

        val after = f.api.child(child)
        assertEquals(before.linGeneration, after.linGeneration)
        assertEquals(before.linGeneticSeed, after.linGeneticSeed, "基因种子跨存读逐位一致")
        assertEquals(before.linBloodComp, after.linBloodComp)
        assertEquals(mother, after.linMother)
        assertEquals(2L, f.api.globalChildCount(), "读档不重放随机流，也不重算序号")
        val next = f.api.firstGeneration(300, 20)
        assertEquals(3L, f.api.child(next).linGlobalBirthOrder, "读档后登记续接全局出生序")
    }

    @Test
    fun newGameReseedsWorldSeed() {
        val f = fixture()
        val first = f.api.firstGeneration(300, 1)
        val seedBefore = f.session.context.storage.get(FamilyDeclarations.WORLD_SEED)

        f.session.newGame()

        val second = f.api.firstGeneration(300, 1)
        val seedAfter = f.session.context.storage.get(FamilyDeclarations.WORLD_SEED)
        assertNotEquals(seedBefore, seedAfter, "新局清世界种子并重派")
        assertNotEquals(
            f.api.child(first).linGeneticSeed,
            f.api.child(second).linGeneticSeed,
            "重派后新娃种子与旧世界分离",
        )
    }

    @Test
    fun rejectedRegistrationsFailClosedWithZeroWrites() {
        val f = fixture()
        val bare = bareEntity(f)
        val keysBefore = f.session.context.storage.keys()
        val countBefore = f.api.globalChildCount()

        assertFailsWith<IllegalArgumentException> { f.api.descendant(EntityId.NULL, 1) }
        assertFailsWith<IllegalArgumentException> { f.api.descendant(EntityId(4242), 1) }
        assertFailsWith<IllegalArgumentException> { f.api.descendant(bare, 1) }
        assertFailsWith<IllegalArgumentException> { f.api.firstGeneration(0, 1) }
        assertFailsWith<IllegalArgumentException> { f.api.firstGeneration(1000, 1) }

        assertEquals(keysBefore, f.session.context.storage.keys(), "拒绝路径零写盘（存储键集合不变）")
        assertEquals(countBefore, f.api.globalChildCount(), "拒绝路径不产生实体")
    }
}
