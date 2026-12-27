package com.kotera.port.modfamily.generated

import com.kotera.port.modapi.ArchetypeKey
import com.kotera.port.modapi.ComponentKey
import com.kotera.port.modapi.EntityApi
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.FieldKey
import com.kotera.port.modapi.create
import com.kotera.port.modapi.getInt
import com.kotera.port.modapi.getRef
import com.kotera.port.modapi.getStr
import com.kotera.port.modapi.intKey
import com.kotera.port.modapi.refKey
import com.kotera.port.modapi.setInt
import com.kotera.port.modapi.setRef
import com.kotera.port.modapi.setStr
import com.kotera.port.modapi.strKey

/**
 * 生成物，请勿手改。
 *
 * 源 = `<base>.schema.tsv`（`schema` com.kotera.port.modfamily.generated，组件 `family`），由 `:tools:modgen-accessors` 生成。
 *
 * 字段键 = **字段名本身**，不带组件名前缀：引擎的字段命名空间是全局一张表，按名字大写寻址，
 * 组件名不参与。拼成带前缀的键不报错，只会静默读回失败哨兵（读 0 / 读空串 / 写 false）。
 */
object FamilyKeys {
    val component: ComponentKey = ComponentKey("family")

    val archetype: ArchetypeKey = ArchetypeKey("family.child")

    /** INT 字段。 */
    val age: FieldKey<Long> = intKey("age")

    /** STR 字段。 */
    val title: FieldKey<String> = strKey("title")

    /** INT 字段。 */
    val father: FieldKey<EntityId> = refKey("father")

    /** INT 字段。 */
    val linFather: FieldKey<EntityId> = refKey("linFather")

    /** INT 字段。 */
    val linMother: FieldKey<EntityId> = refKey("linMother")

    /** INT 字段。 */
    val linBirthDay: FieldKey<Long> = intKey("linBirthDay")

    /** INT 字段。 */
    val linGeneration: FieldKey<Long> = intKey("linGeneration")

    /** INT 字段。 */
    val linBirthOrder: FieldKey<Long> = intKey("linBirthOrder")

    /** INT 字段。 */
    val linGlobalBirthOrder: FieldKey<Long> = intKey("linGlobalBirthOrder")

    /** INT 字段。 */
    val linRootMatriarchNo: FieldKey<Long> = intKey("linRootMatriarchNo")

    /** INT 字段。 */
    val linGeneticSeed: FieldKey<Long> = intKey("linGeneticSeed")

    /** INT 字段。 */
    val linOrderAxis: FieldKey<Long> = intKey("linOrderAxis")

    /** INT 字段。 */
    val linAffectionAxis: FieldKey<Long> = intKey("linAffectionAxis")

    /** INT 字段。 */
    val linInstinctAxis: FieldKey<Long> = intKey("linInstinctAxis")

    /** INT 字段。 */
    val linChildJealousy: FieldKey<Long> = intKey("linChildJealousy")

    /** STR 字段。 */
    val linArchetypeId: FieldKey<String> = strKey("linArchetypeId")

    /** STR 字段。 */
    val linBloodComp: FieldKey<String> = strKey("linBloodComp")
}

/** `family` 组件的类型化视图：`var` 属性的读写直接落到实体列上。 */
class FamilyView internal constructor(
    private val entities: EntityApi,
    /** 实体身份。 */
    val id: EntityId,
) {
    var age: Long
        get() = entities.getInt(id, FamilyKeys.age)
        set(value) {
            entities.setInt(id, FamilyKeys.age, value)
        }

    var title: String
        get() = entities.getStr(id, FamilyKeys.title)
        set(value) {
            entities.setStr(id, FamilyKeys.title, value)
        }

    var father: EntityId
        get() = entities.getRef(id, FamilyKeys.father)
        set(value) {
            entities.setRef(id, FamilyKeys.father, value)
        }

    var linFather: EntityId
        get() = entities.getRef(id, FamilyKeys.linFather)
        set(value) {
            entities.setRef(id, FamilyKeys.linFather, value)
        }

    var linMother: EntityId
        get() = entities.getRef(id, FamilyKeys.linMother)
        set(value) {
            entities.setRef(id, FamilyKeys.linMother, value)
        }

    var linBirthDay: Long
        get() = entities.getInt(id, FamilyKeys.linBirthDay)
        set(value) {
            entities.setInt(id, FamilyKeys.linBirthDay, value)
        }

    var linGeneration: Long
        get() = entities.getInt(id, FamilyKeys.linGeneration)
        set(value) {
            entities.setInt(id, FamilyKeys.linGeneration, value)
        }

    var linBirthOrder: Long
        get() = entities.getInt(id, FamilyKeys.linBirthOrder)
        set(value) {
            entities.setInt(id, FamilyKeys.linBirthOrder, value)
        }

    var linGlobalBirthOrder: Long
        get() = entities.getInt(id, FamilyKeys.linGlobalBirthOrder)
        set(value) {
            entities.setInt(id, FamilyKeys.linGlobalBirthOrder, value)
        }

    var linRootMatriarchNo: Long
        get() = entities.getInt(id, FamilyKeys.linRootMatriarchNo)
        set(value) {
            entities.setInt(id, FamilyKeys.linRootMatriarchNo, value)
        }

    var linGeneticSeed: Long
        get() = entities.getInt(id, FamilyKeys.linGeneticSeed)
        set(value) {
            entities.setInt(id, FamilyKeys.linGeneticSeed, value)
        }

    var linOrderAxis: Long
        get() = entities.getInt(id, FamilyKeys.linOrderAxis)
        set(value) {
            entities.setInt(id, FamilyKeys.linOrderAxis, value)
        }

    var linAffectionAxis: Long
        get() = entities.getInt(id, FamilyKeys.linAffectionAxis)
        set(value) {
            entities.setInt(id, FamilyKeys.linAffectionAxis, value)
        }

    var linInstinctAxis: Long
        get() = entities.getInt(id, FamilyKeys.linInstinctAxis)
        set(value) {
            entities.setInt(id, FamilyKeys.linInstinctAxis, value)
        }

    var linChildJealousy: Long
        get() = entities.getInt(id, FamilyKeys.linChildJealousy)
        set(value) {
            entities.setInt(id, FamilyKeys.linChildJealousy, value)
        }

    var linArchetypeId: String
        get() = entities.getStr(id, FamilyKeys.linArchetypeId)
        set(value) {
            entities.setStr(id, FamilyKeys.linArchetypeId, value)
        }

    var linBloodComp: String
        get() = entities.getStr(id, FamilyKeys.linBloodComp)
        set(value) {
            entities.setStr(id, FamilyKeys.linBloodComp, value)
        }
}

/** `family` 组件的创建/绑定门面。 */
class FamilyFacade(private val entities: EntityApi) {
    /** 建实体。`create` 必须是多步写的第一步：freeze 之后唯一的失败模式是实体不存在。 */
    fun create(): FamilyView = FamilyView(entities, entities.create(FamilyKeys.archetype))

    /** 绑定一个已存在的实体。 */
    fun of(id: EntityId): FamilyView = FamilyView(entities, id)
}
