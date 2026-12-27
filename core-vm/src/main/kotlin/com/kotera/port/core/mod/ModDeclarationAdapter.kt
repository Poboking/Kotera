package com.kotera.port.core.mod

import com.kotera.port.core.entity.ComponentFieldSpec
import com.kotera.port.core.entity.ComponentFieldType
import com.kotera.port.core.entity.ComponentSchema
import com.kotera.port.core.entity.EntityArchetype
import com.kotera.port.core.entity.RelationshipSchema
import com.kotera.port.core.patch.BuiltinPhases
import com.kotera.port.core.patch.CharaRouteDeclaration
import com.kotera.port.core.patch.CsvKeywordPatch
import com.kotera.port.core.patch.CsvPatchOp
import com.kotera.port.core.patch.CsvValuePatch
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.HookPhase
import com.kotera.port.core.patch.InteractionHookDeclaration
import com.kotera.port.core.patch.InteractionPhase
import com.kotera.port.core.patch.JobCatchUp
import com.kotera.port.core.patch.JobDeclaration
import com.kotera.port.core.patch.JobTemplateDeclaration
import com.kotera.port.core.patch.ModuleDescriptor
import com.kotera.port.core.patch.PhaseDeclaration
import com.kotera.port.core.patch.SettingDeclaration
import com.kotera.port.core.patch.WriteGrantDeclaration
import com.kotera.port.core.patch.BoolSettingDeclaration
import com.kotera.port.core.patch.EnumSettingDeclaration
import com.kotera.port.core.patch.IntSettingDeclaration
import com.kotera.port.core.patch.StrSettingDeclaration
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.modapi.ArchetypeDecl
import com.kotera.port.modapi.BoolSettingDecl
import com.kotera.port.modapi.CharaRouteDecl
import com.kotera.port.modapi.ComponentDecl
import com.kotera.port.modapi.CsvKeywordDecl
import com.kotera.port.modapi.CsvOp
import com.kotera.port.modapi.CsvValueDecl
import com.kotera.port.modapi.DimType
import com.kotera.port.modapi.WriteGrantDecl
import com.kotera.port.modapi.EnumSettingDecl
import com.kotera.port.modapi.FieldType
import com.kotera.port.modapi.GlobalDimDecl
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.IntSettingDecl
import com.kotera.port.modapi.InteractionHookDecl
import com.kotera.port.modapi.JobCatchUp as ModJobCatchUp
import com.kotera.port.modapi.JobDecl
import com.kotera.port.modapi.JobTemplateDecl
import com.kotera.port.modapi.ModManifest
import com.kotera.port.modapi.PhaseDecl
import com.kotera.port.modapi.PrivateDimDecl
import com.kotera.port.modapi.RelationshipDecl
import com.kotera.port.modapi.SettingDecl
import com.kotera.port.modapi.StrSettingDecl
import com.kotera.port.modapi.HookPhase as ModHookPhase
import com.kotera.port.modapi.InteractionPhase as ModInteractionPhase

/**
 * Kotlin mod 声明 → 引擎五域声明事务的适配器（K2，era-arch-v61u.md §18.6/§18.8/§5）。
 *
 * 把 mod 侧 [ModManifest]（:himera-api 干净声明形态）翻译成引擎权威 [ModuleDescriptor]，喂进
 * **同一个** `DeclarationRegistry`（五域：global-dims / csv-patches / component-schemas /
 * entity-archetypes / relationship-schemas）。mod 声明不绕过 DeclarationRegistry 另搞一套——
 * 统一声明、冲突检测、冻结流程（§5）；双 mod 抢号 = 整包拒绝（无部分注册），复用 M1 判据。
 *
 * ## 翻译即校验边界
 *
 * mod 侧只做最基础非空校验；完整不变量（字段去重、entityRef⇒整型、op/value 配对、autoInverse
 * 反向边可解析、CSV 两阶段动态 ID、命名空间冲突）由 core 类型构造期与 [DeclarationRegistry.freeze]
 * 承担。本适配器逐域直译，不另造校验逻辑（避免两套真相）。
 *
 * ## 宿主接线边界
 *
 * 本对象只做翻译；[DeclarationRegistry] 的构造（builtinVariableNames / csvTableCapacities /
 * baseCsvKeywords）与冻结时序由宿主掌握（K3 把本适配器接进 mod 装载生命周期）。用法：
 * ```
 * registry.addPackage(ModDeclarationAdapter.toDescriptor(manifest), source).freeze()
 * ```
 *
 * clean 语义（§18.7）：声明取干净语义；命名空间口径与引擎一致（标识符大写归一、CSV 关键字
 * 区分大小写，由引擎 NamePolicy 承担），不复刻官方 bug。
 */
object ModDeclarationAdapter {
    /** artifact-sha256 的十六进制长度（小写 64 位，见 [validateArtifactSha256]）。 */
    private const val ARTIFACT_SHA256_HEX_LENGTH = 64


    /** 把一个 mod 的声明 bundle 翻译成引擎 [ModuleDescriptor]（进 DeclarationRegistry 五域）。 */
    fun toDescriptor(manifest: ModManifest): ModuleDescriptor {
        validateJobTemplatePhases(manifest)
        validateArtifactSha256(manifest)
        return toDescriptorUnchecked(manifest)
    }

    /**
     * 动态任务模板的相位引用校验（§21.1，同 JobDeclaration 口径）：相位必须是引擎固定相位
     * 或本 Manifest 声明的相位；未声明 ⇒ 翻译期 fail-closed。
     *
     * 说明：完整声明事务的相位表跨包合流，故多包相位引用在 DeclarationRegistry 接入
     * jobTemplateDeclarations 后由其统一裁决（本波属组长接线）；本检查先在本包内拦住
     * 「明明没声明却引用」的写错。
     */
    private fun validateJobTemplatePhases(manifest: ModManifest) {
        val declared = manifest.phases.mapTo(HashSet()) { BuiltinPhases.canonical(it.name) }
        for (template in manifest.jobTemplates) {
            val key = BuiltinPhases.canonical(template.phase)
            require(key in BuiltinPhases.ALL || key in declared) {
                "任务模板引用了未声明的相位：${template.phase}" +
                    "（须为固定相位或本 Manifest 声明的相位）"
            }
        }
    }

    private fun toDescriptorUnchecked(manifest: ModManifest): ModuleDescriptor = ModuleDescriptor(
        packageId = manifest.packageId,
        version = manifest.version,
        minApi = manifest.minApi,
        requires = manifest.requires,
        loadAfter = manifest.loadAfter,
        entityRefs = manifest.entityRefs,
        globalDims = manifest.globalDims.map { toDimSpec(it) },
        csvPatches = manifest.csvKeywords.map { toCsvKeyword(it) },
        csvValuePatches = manifest.csvValues.map { toCsvValue(it) },
        componentSchemas = manifest.components.map { toComponentSchema(manifest.packageId, it) },
        entityArchetypes = manifest.archetypes.map { toArchetype(it) },
        relationshipSchemas = manifest.relationships.map { toRelationship(it) },
        hookDeclarations = manifest.hooks.map { toHookDeclaration(it) },
        interactionHookDeclarations = manifest.interactionHooks.map { toInteractionHookDeclaration(it) },
        phaseDeclarations = manifest.phases.map { toPhaseDeclaration(it) },
        jobDeclarations = manifest.jobs.map { toJobDeclaration(it) },
        jobTemplateDeclarations = manifest.jobTemplates.map { toJobTemplateDeclaration(it) },
        externalCalls = manifest.externalCalls,
        overrideFunctions = manifest.overrideFunctions,
        privateDims = manifest.privateDims.mapValues { (_, dims) -> dims.map { toPrivateDimSpec(it) } },
        exportedMacros = manifest.exportedMacros,
        artifactSha256 = manifest.artifactSha256,
        charaRoutes = manifest.charaRoutes.map { toCharaRouteDeclaration(it) },
        displayName = manifest.displayName,
        author = manifest.author,
        description = manifest.description,
        settings = manifest.settings.map { toSettingDeclaration(it) },
        declarationPositions = manifest.declarationPositions,
        writeGrants = manifest.writeGrants.map { toWriteGrantDeclaration(it) },
        characterWriteGrants = manifest.characterWriteGrants.map { toWriteGrantDeclaration(it) },
        arrayWriteGrants = manifest.arrayWriteGrants.map { toWriteGrantDeclaration(it) },
    )

    /**
     * 产物 sha256 的格式闸（`artifact-sha256` 域）：空串 = 未提供；否则必须是小写 64 位十六进制。
     *
     * 在翻译期拒的理由：这个值只喂 [com.kotera.port.core.patch.LinkFingerprint]，大写或短串
     * 进了链接期只会变成「指纹对不上」的静默失配；在入口点名原因才符合 fail-closed。
     */
    private fun validateArtifactSha256(manifest: ModManifest) {
        val v = manifest.artifactSha256
        if (v.isEmpty()) return
        require(v.length == ARTIFACT_SHA256_HEX_LENGTH && v.all { it in '0'..'9' || it in 'a'..'f' }) {
            "artifact-sha256 必须是 64 位小写十六进制（当前 ${v.length} 字符：$v）"
        }
    }

    private fun toComponentSchema(packageId: String, decl: ComponentDecl): ComponentSchema =
        ComponentSchema(
            packageId = packageId,
            name = decl.name,
            fields = decl.fields.map {
                ComponentFieldSpec(
                    name = it.name,
                    type = when (it.type) {
                        FieldType.INT -> ComponentFieldType.INT
                        FieldType.STR -> ComponentFieldType.STR
                    },
                    isEntityRef = it.isEntityRef,
                )
            },
        )

    private fun toArchetype(decl: ArchetypeDecl): EntityArchetype =
        EntityArchetype(name = decl.name, components = decl.components)

    private fun toRelationship(decl: RelationshipDecl): RelationshipSchema =
        RelationshipSchema(
            name = decl.name,
            directed = decl.directed,
            dedupeEdges = decl.dedupeEdges,
            cascadeOnDestroy = decl.cascadeOnDestroy,
            autoInverse = decl.autoInverse,
            inverseName = decl.inverseName,
        )

    private fun toCsvKeyword(decl: CsvKeywordDecl): CsvKeywordPatch =
        CsvKeywordPatch(
            tableName = decl.table,
            index = decl.index,
            keyword = decl.keyword,
            isAlias = decl.isAlias,
        )

    private fun toCsvValue(decl: CsvValueDecl): CsvValuePatch =
        CsvValuePatch(
            table = decl.table,
            row = decl.row,
            column = decl.column,
            op = when (decl.op) {
                CsvOp.ADD -> CsvPatchOp.ADD
                CsvOp.REPLACE -> CsvPatchOp.REPLACE
                CsvOp.REMOVE -> CsvPatchOp.REMOVE
            },
            value = decl.value,
        )

    private fun toDimSpec(decl: GlobalDimDecl): DimSpec =
        DimSpec(
            name = decl.name,
            isStr = decl.type == DimType.STR,
            dims = decl.dims.toIntArray(),
            isGlobal = true,
            isSavedata = decl.isSaved,
        )

    /** 私有 `#DIM`：`isPrivate=true`（函数私有，与 ERB 内 `#DIM` 同口径）、`isGlobal=false`、`isSavedata=false`。 */
    private fun toPrivateDimSpec(decl: PrivateDimDecl): DimSpec =
        DimSpec(
            name = decl.name,
            isStr = decl.type == DimType.STR,
            dims = decl.dims.toIntArray(),
            isGlobal = false,
            isSavedata = false,
            isPrivate = true,
        )

    private fun toHookDeclaration(decl: HookDecl): HookDeclaration =
        HookDeclaration(
            targetKey = decl.targetKey,
            phase = when (decl.phase) {
                ModHookPhase.PREFIX -> HookPhase.PREFIX
                ModHookPhase.POSTFIX -> HookPhase.POSTFIX
            },
            priority = decl.priority,
            mayMutateArgs = decl.mayMutateArgs,
            mayMutateReturn = decl.mayMutateReturn,
            runOnFailure = decl.runOnFailure,
            continueOnHandlerFailure = decl.continueOnHandlerFailure,
            minMatches = decl.minMatches,
            allowEmpty = decl.allowEmpty,
        )

    private fun toInteractionHookDeclaration(decl: InteractionHookDecl): InteractionHookDeclaration =
        InteractionHookDeclaration(
            phase = when (decl.phase) {
                ModInteractionPhase.PRECONDITION -> InteractionPhase.PRECONDITION
                ModInteractionPhase.PRE -> InteractionPhase.PRE
                ModInteractionPhase.MAIN -> InteractionPhase.MAIN
                ModInteractionPhase.POST -> InteractionPhase.POST
                ModInteractionPhase.SETTLEMENT -> InteractionPhase.SETTLEMENT
            },
            priority = decl.priority,
        )

    private fun toPhaseDeclaration(decl: PhaseDecl): PhaseDeclaration =
        PhaseDeclaration(name = decl.name, priority = decl.priority)

    private fun toJobDeclaration(decl: JobDecl): JobDeclaration =
        JobDeclaration(
            jobId = decl.jobId,
            phase = decl.phase,
            firstDay = decl.firstDay,
            everyDays = decl.everyDays,
            priority = decl.priority,
        )

    private fun toJobTemplateDeclaration(decl: JobTemplateDecl): JobTemplateDeclaration =
        JobTemplateDeclaration(
            templateKey = decl.templateKey,
            phase = decl.phase,
            priority = decl.priority,
            catchUp = when (decl.catchUp) {
                ModJobCatchUp.MISS_ONCE -> JobCatchUp.MISS_ONCE
                ModJobCatchUp.MISS_SKIP -> JobCatchUp.MISS_SKIP
                ModJobCatchUp.REPLAY -> JobCatchUp.REPLAY
            },
            maxCatchUp = decl.maxCatchUp,
        )

    /**
     * 角色变量路由直译（M5-4 刀 1）：变量族原文与格下标原样过桥，大小写归一、拒载名单、
     * 全跨度展开与镜像派生都归 [DeclarationRegistry.freeze]（chara-field-routes 域）。
     */
    private fun toCharaRouteDeclaration(decl: CharaRouteDecl): CharaRouteDeclaration =
        CharaRouteDeclaration(variable = decl.variable, cells = decl.cells)

    /**
     * 写授权直译（MODDX4-B1 组长接线）：`DimType.INT|STR` 折成 descriptor 侧的 `isStr`
     * 位（与 [toSettingDeclaration] 同款「只搬字段不二次校验」——键非空与包内唯一在
     * `ModManifest` init 已拒，descriptor 侧 init 再兜一道）。
     */
    private fun toWriteGrantDeclaration(decl: WriteGrantDecl): WriteGrantDeclaration =
        WriteGrantDeclaration(name = decl.name, isStr = decl.type == DimType.STR)

    /**
     * 设置项声明直译（RT2 per-mod 配置）：四类密封子类型逐一映射。
     *
     * 只搬字段、不做第二套校验：键字符集 / 枚举默认值在候选里 / min ≤ max 等不变量由
     * core `*SettingDeclaration` 的 init 在构造期拒载（这里会抛 IllegalArgumentException，
     * 装载期整包拒绝而不是吞掉一个非法声明让设置页渲染出怪控件）。
     */
    private fun toSettingDeclaration(decl: SettingDecl): SettingDeclaration = when (decl) {
        is IntSettingDecl -> IntSettingDeclaration(
            key = decl.key,
            default = decl.default,
            min = decl.min,
            max = decl.max,
            title = decl.title,
            description = decl.description,
        )
        is StrSettingDecl -> StrSettingDeclaration(
            key = decl.key,
            default = decl.default,
            title = decl.title,
            description = decl.description,
        )
        is BoolSettingDecl -> BoolSettingDeclaration(
            key = decl.key,
            default = decl.default,
            title = decl.title,
            description = decl.description,
        )
        is EnumSettingDecl -> EnumSettingDeclaration(
            key = decl.key,
            default = decl.default,
            candidates = decl.candidates,
            title = decl.title,
            description = decl.description,
        )
    }

    /**
     * 设置项声明的反向投影（core `SettingDeclaration` → mod-api `SettingDecl`；host 读数面
     * `ModRuntimeHost.declaredSettings` 专用）。
     *
     * 单一真源口径：宿主登记面（[ModRuntimeHost.settings] 里的 `ModSettingsSnapshot`）持有的是
     * 装载期翻译产物（core 形态，[toSettingDeclaration] 的输出）；读数缝要还给消费方的是作者面
     * 形态（与 `DeclDslSettings` 声明的同一套类型），本函数就是那段唯一的反向翻译，与
     * [toSettingDeclaration] 成对 —— 四型映射知识只落在这一个文件，不出第二份。
     *
     * 只搬字段、不做第二套校验：两边的构造期不变量逐条一致（键字符集 / min≤max / 默认值在界内 /
     * 枚举候选非空去重且默认值在候选里），能通过 core 侧 init 的合法声明在 mod-api 侧重构必然
     * 同样合法，不会二次抛。
     */
    fun toSettingDecl(declaration: SettingDeclaration): SettingDecl = when (declaration) {
        is IntSettingDeclaration -> IntSettingDecl(
            key = declaration.key,
            default = declaration.default,
            min = declaration.min,
            max = declaration.max,
            title = declaration.title,
            description = declaration.description,
        )
        is StrSettingDeclaration -> StrSettingDecl(
            key = declaration.key,
            default = declaration.default,
            title = declaration.title,
            description = declaration.description,
        )
        is BoolSettingDeclaration -> BoolSettingDecl(
            key = declaration.key,
            default = declaration.default,
            title = declaration.title,
            description = declaration.description,
        )
        is EnumSettingDeclaration -> EnumSettingDecl(
            key = declaration.key,
            default = declaration.default,
            candidates = declaration.candidates,
            title = declaration.title,
            description = declaration.description,
        )
    }
}
