/**
 * C 档：依赖 jvmMain 生成代码 FamilyFacade、FamilyKeys、
 * FamilyView（samples/family/src/generated/kotlin/com/kotera/port/modfamily/generated/Family.kt；generated 仅经
 * jvmMain srcDir 接入）；依赖同模块 jvmMain 兄弟
 * FamilyDeclarations（samples/family/src/jvmMain/kotlin/com/kotera/port/modfamily/FamilyDeclarations.kt）
 */
package com.kotera.port.modfamily

import com.kotera.port.modapi.EntityApi
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.RandomApi
import com.kotera.port.modapi.StorageApi
import com.kotera.port.modapi.get
import com.kotera.port.modapi.put
import com.kotera.port.modapi.query
import com.kotera.port.modfamily.generated.FamilyFacade
import com.kotera.port.modfamily.generated.FamilyKeys
import com.kotera.port.modfamily.generated.FamilyView
import com.kotera.port.modfamily.lineage.BloodComposition
import com.kotera.port.modfamily.lineage.GeneticSeed
import com.kotera.port.modfamily.lineage.KinshipKind
import com.kotera.port.modfamily.lineage.LineageKey
import com.kotera.port.modfamily.lineage.MaternalGraph

/**
 * 血统登记面（作者面）：初代与后代登记、母系继承、亲缘判定、母系图谱。
 *
 * 只依赖三个窄接口（实体、存储、随机），不持载体、不读设置；子嗣数据全落
 * family 组件的 lin* 列（.rt2），storage 只放世界种子一项。
 *
 * @param entities 实体面（family 原型下的子嗣实体）
 * @param storage 存储面（仅 [FamilyDeclarations.WORLD_SEED]）
 * @param rng 随机面（首次登记时派生世界种子）
 */
class LineageApi internal constructor(
    private val entities: EntityApi,
    private val storage: StorageApi,
    private val rng: RandomApi,
) {

    /** 登记一名初代子嗣：母 = CSV 初祖母锚（实体引用列留空），父 = MASTER。 */
    fun firstGeneration(rootMatriarchCsvNo: Int, birthDay: Long): EntityId {
        val motherKey = LineageKey.ofMatriarchCsv(rootMatriarchCsvNo)
        val worldSeed = loadOrDeriveWorldSeed()
        val globalOrder = globalChildCount() + FIRST_BIRTH_ORDER
        val birthOrder = firstGenerationCountOf(motherKey) + FIRST_BIRTH_ORDER
        val view = FamilyFacade(entities).create()
        view.linArchetypeId = FamilyDeclarations.DEFAULT_ARCHETYPE_ID
        view.linMother = EntityId.NULL
        view.linFather = EntityId.NULL
        view.linBirthDay = birthDay
        view.linGeneration = FIRST_GENERATION
        view.linBirthOrder = birthOrder
        view.linGlobalBirthOrder = globalOrder
        view.linRootMatriarchNo = rootMatriarchCsvNo.toLong()
        view.linGeneticSeed = GeneticSeed.deriveChildSeed(
            worldSeed,
            motherKey.raw,
            EntityId.NULL.raw,
            globalOrder,
        )
        view.linBloodComp = BloodComposition.encode(BloodComposition.firstGeneration(rootMatriarchCsvNo))
        return view.id
    }

    /** 登记一名后代：代数 = 生母 + 1，始祖母沿母系链继承，血统组成母系全继承。 */
    fun descendant(mother: EntityId, birthDay: Long, father: EntityId = EntityId.NULL): EntityId {
        require(!mother.isNull) { "生母不能为空引用" }
        require(entities.exists(mother)) { "生母实体不存在：" + mother }
        require(father.isNull || entities.exists(father)) { "父实体不存在：" + father }
        val motherView = FamilyFacade(entities).of(mother)
        require(motherView.linGeneration >= FIRST_GENERATION) { "生母不是血统在册子嗣：" + mother }
        val motherComp = BloodComposition.decode(motherView.linBloodComp)
        require(motherComp.isNotEmpty()) { "生母血统组成为空：" + mother }
        val motherKey = LineageKey.ofEntity(mother)
        val fatherKey = if (father.isNull) LineageKey.NULL else LineageKey.ofEntity(father)
        val worldSeed = loadOrDeriveWorldSeed()
        val globalOrder = globalChildCount() + FIRST_BIRTH_ORDER
        val birthOrder = childrenOfMother(mother).size.toLong() + FIRST_BIRTH_ORDER
        val view = FamilyFacade(entities).create()
        view.linArchetypeId = FamilyDeclarations.DEFAULT_ARCHETYPE_ID
        view.linMother = mother
        view.linFather = father
        view.linBirthDay = birthDay
        view.linGeneration = motherView.linGeneration + 1
        view.linBirthOrder = birthOrder
        view.linGlobalBirthOrder = globalOrder
        view.linRootMatriarchNo = motherView.linRootMatriarchNo
        view.linGeneticSeed = GeneticSeed.deriveChildSeed(
            worldSeed,
            motherKey.raw,
            fatherKey.raw,
            globalOrder,
        )
        view.linBloodComp = BloodComposition.encode(BloodComposition.inheritMatrilineal(motherComp))
        return view.id
    }

    /** 绑定一名子嗣实体的血统视图（只读宿主面，写入仍走登记方法）。 */
    fun child(id: EntityId): FamilyView = FamilyFacade(entities).of(id)

    /** 同一生母名下的全部在册子嗣（不含初代：初代生母列留空）。 */
    fun childrenOfMother(mother: EntityId): List<EntityId> =
        entities.query(FamilyKeys.archetype).filter { FamilyFacade(entities).of(it).linMother == mother }

    /**
     * 全局在册血统子嗣数（含初代；跨初祖母单调，用于全局出生序）。
     *
     * 只数 linGeneration >= 1 的实体：adoptChild 建立的家族子嗣与裸 FamilyFacade 实体
     * 都没有血统列，计进来会让全局出生序跳号。
     */
    fun globalChildCount(): Long =
        entities.query(FamilyKeys.archetype).count { FamilyFacade(entities).of(it).linGeneration >= 1 }.toLong()

    /** 亲缘判定：a 相对 b（直系只走母系链，双空父键计同父）。 */
    fun kinshipKind(a: EntityId, b: EntityId): KinshipKind {
        if (a.isNull || b.isNull) return KinshipKind.UNRELATED
        val graph = buildGraph()
        val keyA = LineageKey.ofEntity(a)
        val keyB = LineageKey.ofEntity(b)
        // 不在图内的节点是干净哨兵 UNRELATED（纯库侧对应实现会 fail-closed 抛异常）。
        return if (graph.contains(keyA) && graph.contains(keyB)) {
            graph.kinshipKind(keyA, keyB)
        } else {
            KinshipKind.UNRELATED
        }
    }

    /** 依当前在册子嗣重建母系图谱（无缓存：读数即真）。 */
    fun buildGraph(): MaternalGraph = MaternalGraph.of(childRecords(entities))

    /** 同一初祖母锚名下已登记的初代数（只数生母列为空者）。 */
    private fun firstGenerationCountOf(matriarch: LineageKey): Long =
        entities.query(FamilyKeys.archetype).count {
            val view = FamilyFacade(entities).of(it)
            view.linMother.isNull && view.linRootMatriarchNo == matriarch.matriarchCsvNo.toLong()
        }.toLong()

    /** 读-派-写世界种子：存储可解析即沿用；否则抽 60 位新种子并持久。 */
    private fun loadOrDeriveWorldSeed(): Long {
        storage.get(FamilyDeclarations.WORLD_SEED)?.trim()?.toLongOrNull()?.let { return it }
        val high = rng.nextInt(0, 1 shl WORLD_SEED_DRAW_BITS).toLong()
        val low = rng.nextInt(0, 1 shl WORLD_SEED_DRAW_BITS).toLong()
        val seed = (high shl WORLD_SEED_DRAW_BITS) or low
        storage.put(FamilyDeclarations.WORLD_SEED, seed.toString())
        return seed
    }

    private companion object {
        const val FIRST_GENERATION: Long = 1L
        const val FIRST_BIRTH_ORDER: Long = 1L
        const val WORLD_SEED_DRAW_BITS: Int = 30
    }
}

/** 把在册子嗣折成母系图输入：初代以 CSV 初祖母锚为母，其余以实体引用为母。 */
internal fun childRecords(entities: EntityApi): List<MaternalGraph.ChildRecord> =
    entities.query(FamilyKeys.archetype).mapNotNull { id ->
        val view = FamilyFacade(entities).of(id)
        if (view.linGeneration < 1L) return@mapNotNull null
        val mother = if (view.linMother.isNull) {
            val csvNo = view.linRootMatriarchNo
            require(csvNo in LineageKey.MATRIARCH_CSV_MIN.toLong()..LineageKey.MATRIARCH_CSV_MAX.toLong()) {
                "初代子嗣缺少合法初祖母锚：" + id + " -> " + csvNo
            }
            LineageKey.ofMatriarchCsv(csvNo.toInt())
        } else {
            LineageKey.ofEntity(view.linMother)
        }
        val father = if (view.linFather.isNull) LineageKey.NULL else LineageKey.ofEntity(view.linFather)
        MaternalGraph.ChildRecord(id = LineageKey.ofEntity(id), mother = mother, father = father)
    }
