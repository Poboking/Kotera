package com.kotera.port.modgen

import com.kotera.port.core.mod.HookTargetSelector
import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.core.patch.ModuleDescriptor
import com.kotera.port.core.patch.SettingDeclaration
import com.kotera.port.modapi.BoolSettingDecl
import com.kotera.port.modapi.DimType
import com.kotera.port.modapi.EnumSettingDecl
import com.kotera.port.modapi.GlobalDimDecl
import com.kotera.port.modapi.HookDecl
import com.kotera.port.modapi.HookPhase
import com.kotera.port.modapi.IntSettingDecl
import com.kotera.port.modapi.InteractionHookDecl
import com.kotera.port.modapi.InteractionPhase
import com.kotera.port.modapi.JobDecl
import com.kotera.port.modapi.PhaseDecl
import com.kotera.port.modapi.SettingDecl
import com.kotera.port.modapi.StrSettingDecl
import com.kotera.port.modapi.WriteGrantDecl

/**
 * 作者声明 JSON 的**内容级**拒绝：JSON 语法、字段形态、枚举取值、packageId 不一致、
 * 产物自证失败都从这里出，调用方统一按「已拒绝」（退出码 1）处理，与用法错（2）分开。
 */
internal class PackDexDeclarationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 作者声明 JSON 的解析与映射：JSON → [ManifestSource] → [ManifestBuild.build] 的标准
 * RT2MANIFEST 字节，再用 [ManifestCodec.decode] 回读自证一遍。
 *
 * ## 唯一单源
 *
 * 不造第二套声明格式：声明 JSON 只是**书写形态**，落盘前全部翻译成 [ManifestSource]，
 * 之后与内置 mod / pack-mod 走同一条 `ManifestFactory.create` → `ModDeclarationAdapter` →
 * `ManifestCodec.encode` 链。字段名与 mod-api 声明类型一一对应，映射本身不做二次语义校验
 * （构造器 [SettingDecl] / [HookDecl] / [JobDecl] 等已经在 init 里 fail-closed）。
 *
 * ## 失败面
 *
 * - JSON 语法错 / 未知字段 / 类型不符 / 枚举值非法 → [PackDexDeclarationException]（退出码 1）；
 * - 声明文件读不出来（路径消失、权限）→ IOException 上抛，由 CLI 按用法或 I/O 错（退出码 2）。
 */
internal class PackedManifest(val bytes: ByteArray, val descriptor: ModuleDescriptor)

/** 声明 JSON → 标准 Manifest 的唯一入口。 */
internal object PackDexDeclarations {

    /** 读声明文件、建描述符、编码、回读自证；任一步不过都抛 [PackDexDeclarationException]。 */
    fun build(options: PackDexOptions): PackedManifest {
        val declarationOptions = options.declarationOptions
            ?: throw PackDexDeclarationException("未提供 --declarations")
        val text = declarationOptions.declarations.readText(Charsets.UTF_8)
        val source = PackDexDeclarationMapper.read(text, options.packageId, options.version)
        val bytes = ManifestBuild.build(source)
        val descriptor = ManifestCodec.decode(bytes)
        PackDexManifestVerifier.verify(source, descriptor)
        return PackedManifest(bytes, descriptor)
    }
}

/**
 * 声明 JSON 的结构映射：每个清单段一个方法，方法内只做「取字段 → 调 mod-api 构造器」。
 *
 * 未知字段一律拒（作者打错键时不静默丢弃）；枚举取值只认精确的大写名，未知值 fail-closed。
 */
internal object PackDexDeclarationMapper {

    private val TOP_LEVEL_KEYS = setOf(
        "packageId", "version", "displayName", "author", "description",
        "requires", "loadAfter", "settings", "hooks", "interactionHooks",
        "phases", "jobs", "globalDims", "writeGrants",
    )

    private val SETTING_KEYS = setOf(
        "key", "type", "defaultValue", "label", "description", "min", "max", "enumValues",
    )

    private val HOOK_KEYS = setOf(
        "targetKey", "phase", "priority", "mayMutateArgs", "mayMutateReturn",
        "runOnFailure", "continueOnHandlerFailure", "minMatches", "allowEmpty",
    )

    private val INTERACTION_HOOK_KEYS = setOf("phase", "priority")

    private val PHASE_KEYS = setOf("name", "priority")

    private val JOB_KEYS = setOf("jobId", "phase", "firstDay", "everyDays", "priority")

    private val GLOBAL_DIM_KEYS = setOf("name", "type", "dims", "isSaved")

    private val WRITE_GRANT_KEYS = setOf("name", "type")

    /** JSON 文本 → [ManifestSource]。[packageId] 是 CLI 权威值，声明里出现就必须严格一致。 */
    fun read(text: String, packageId: String, fallbackVersion: String): ManifestSource {
        val root = declObject(parsePackDexJson(text), "声明 JSON 顶层")
        declKnownKeys(root, "声明 JSON 顶层", TOP_LEVEL_KEYS)
        val declaredPackage = declString(root, "packageId", "声明 JSON 顶层")
        if (declaredPackage != null && declaredPackage != packageId) {
            throw PackDexDeclarationException(
                "声明 JSON 的 packageId「" + declaredPackage + "」与 --package「" + packageId + "」不一致",
            )
        }
        return ManifestSource(
            packageId = packageId,
            version = declString(root, "version", "声明 JSON 顶层") ?: fallbackVersion,
            requires = declStrings(root, "requires", "声明 JSON 顶层"),
            loadAfter = declStrings(root, "loadAfter", "声明 JSON 顶层"),
            displayName = declString(root, "displayName", "声明 JSON 顶层") ?: "",
            author = declString(root, "author", "声明 JSON 顶层") ?: "",
            description = declString(root, "description", "声明 JSON 顶层") ?: "",
            settings = settingsOf(root),
            hooks = hooksOf(root, packageId),
            interactionHooks = interactionHooksOf(root),
            phases = phasesOf(root),
            jobs = jobsOf(root),
            globalDims = globalDimsOf(root),
            writeGrants = writeGrantsOf(root),
        )
    }

    private fun settingsOf(root: Map<String, Any?>): List<SettingDecl> =
        declObjectList(root, "settings", "声明 JSON 顶层").map { item -> settingOf(item) }

    private fun settingOf(item: Map<String, Any?>): SettingDecl {
        declKnownKeys(item, "settings 元素", SETTING_KEYS)
        val key = declString(item, "key", "settings 元素")
        val type = declString(item, "type", "settings 元素")
        if (key == null || type == null) {
            throw PackDexDeclarationException(
                if (key == null) {
                    "settings 元素缺少 `key`"
                } else {
                    "settings 元素 `" + key + "` 缺少 `type`"
                },
            )
        }
        val title = declString(item, "label", "settings 元素") ?: ""
        val description = declString(item, "description", "settings 元素") ?: ""
        return when (type) {
            "INT" -> IntSettingDecl(
                key = key,
                default = declLong(item, "defaultValue", "settings 元素") ?: 0L,
                min = declLong(item, "min", "settings 元素"),
                max = declLong(item, "max", "settings 元素"),
                title = title,
                description = description,
            )
            "STR", "STRING" -> StrSettingDecl(
                key = key,
                default = declString(item, "defaultValue", "settings 元素") ?: "",
                title = title,
                description = description,
            )
            "BOOL" -> BoolSettingDecl(
                key = key,
                default = declBool(item, "defaultValue", "settings 元素") ?: false,
                title = title,
                description = description,
            )
            "ENUM" -> enumSettingOf(item, key, title, description)
            else -> throw PackDexDeclarationException(
                "settings 元素 `" + key + "` 的 type「" + type + "」非法（只支持 INT / STR / STRING / BOOL / ENUM）",
            )
        }
    }

    private fun enumSettingOf(
        item: Map<String, Any?>,
        key: String,
        title: String,
        description: String,
    ): EnumSettingDecl {
        val candidates = declStrings(item, "enumValues", "settings 元素")
        if (candidates.isEmpty()) {
            throw PackDexDeclarationException("settings 元素 `" + key + "` 是 ENUM，必须给非空 enumValues")
        }
        val declared = declString(item, "defaultValue", "settings 元素") ?: candidates.first()
        return EnumSettingDecl(key, declared, candidates, title, description)
    }

    private fun hooksOf(root: Map<String, Any?>, packageId: String): List<HookDecl> =
        declObjectList(root, "hooks", "声明 JSON 顶层").map { item ->
            declKnownKeys(item, "hooks 元素", HOOK_KEYS)
            val targetKey = declString(item, "targetKey", "hooks 元素")
                ?: throw PackDexDeclarationException("hooks 元素缺少 `targetKey`")
            val phaseName = declString(item, "phase", "hooks 元素") ?: "PREFIX"
            val phase = when (phaseName) {
                "PREFIX" -> HookPhase.PREFIX
                "POSTFIX" -> HookPhase.POSTFIX
                else -> throw PackDexDeclarationException(
                    "hooks 元素 `" + targetKey + "` 的 phase「" + phaseName + "」非法（只支持 PREFIX / POSTFIX）",
                )
            }
            val minMatches = declInt(item, "minMatches", "hooks 元素") ?: HookSelectorCheck.DEFAULT_MIN_MATCHES
            val allowEmpty = declBool(item, "allowEmpty", "hooks 元素") ?: false
            val selectorProblem = HookSelectorCheck.declarationProblem(
                packageId = packageId,
                targetKey = targetKey,
                phase = phase.name,
                minMatches = minMatches,
                allowEmpty = allowEmpty,
            )
            if (selectorProblem != null) throw PackDexDeclarationException(selectorProblem)
            HookDecl(
                targetKey = targetKey,
                phase = phase,
                priority = declInt(item, "priority", "hooks 元素") ?: 0,
                mayMutateArgs = declBool(item, "mayMutateArgs", "hooks 元素") ?: false,
                mayMutateReturn = declBool(item, "mayMutateReturn", "hooks 元素") ?: false,
                runOnFailure = declBool(item, "runOnFailure", "hooks 元素") ?: false,
                continueOnHandlerFailure =
                    declBool(item, "continueOnHandlerFailure", "hooks 元素") ?: true,
                minMatches = minMatches,
                allowEmpty = allowEmpty,
            )
        }

    private fun interactionHooksOf(root: Map<String, Any?>): List<InteractionHookDecl> =
        declObjectList(root, "interactionHooks", "声明 JSON 顶层").map { item ->
            declKnownKeys(item, "interactionHooks 元素", INTERACTION_HOOK_KEYS)
            val phaseName = declString(item, "phase", "interactionHooks 元素")
                ?: throw PackDexDeclarationException("interactionHooks 元素缺少 `phase`")
            val phase = when (phaseName) {
                "PRECONDITION" -> InteractionPhase.PRECONDITION
                "PRE" -> InteractionPhase.PRE
                "MAIN" -> InteractionPhase.MAIN
                "POST" -> InteractionPhase.POST
                "SETTLEMENT" -> InteractionPhase.SETTLEMENT
                else -> throw PackDexDeclarationException(
                    "interactionHooks 元素的 phase「" + phaseName + "」非法" +
                        "（只支持 PRECONDITION / PRE / MAIN / POST / SETTLEMENT）",
                )
            }
            InteractionHookDecl(phase, declInt(item, "priority", "interactionHooks 元素") ?: 0)
        }

    private fun phasesOf(root: Map<String, Any?>): List<PhaseDecl> =
        declObjectList(root, "phases", "声明 JSON 顶层").map { item ->
            declKnownKeys(item, "phases 元素", PHASE_KEYS)
            val name = declString(item, "name", "phases 元素")
                ?: throw PackDexDeclarationException("phases 元素缺少 `name`")
            PhaseDecl(name, declInt(item, "priority", "phases 元素") ?: 0)
        }

    private fun jobsOf(root: Map<String, Any?>): List<JobDecl> =
        declObjectList(root, "jobs", "声明 JSON 顶层").map { item ->
            declKnownKeys(item, "jobs 元素", JOB_KEYS)
            val jobId = declString(item, "jobId", "jobs 元素")
                ?: throw PackDexDeclarationException("jobs 元素缺少 `jobId`")
            JobDecl(
                jobId = jobId,
                phase = declString(item, "phase", "jobs 元素") ?: "DAY_END",
                firstDay = declLong(item, "firstDay", "jobs 元素") ?: 0L,
                everyDays = declLong(item, "everyDays", "jobs 元素"),
                priority = declInt(item, "priority", "jobs 元素") ?: 0,
            )
        }

    private fun globalDimsOf(root: Map<String, Any?>): List<GlobalDimDecl> =
        declObjectList(root, "globalDims", "声明 JSON 顶层").map { item ->
            declKnownKeys(item, "globalDims 元素", GLOBAL_DIM_KEYS)
            val name = declString(item, "name", "globalDims 元素")
                ?: throw PackDexDeclarationException("globalDims 元素缺少 `name`")
            val rawDims = item["dims"]
            val dims = if (rawDims == null) {
                emptyList()
            } else {
                val values = rawDims as? List<*> ?: throw PackDexDeclarationException(
                    "globalDims 元素 `" + name + "` 的 dims 必须是整数数组",
                )
                values.map { value ->
                    val size = (value as? Long)?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }
                        ?: throw PackDexDeclarationException(
                            "globalDims 元素 `" + name + "` 的 dims 必须只含正整数（1.." +
                                Int.MAX_VALUE + "）：" + value,
                        )
                    size.toInt()
                }
            }
            GlobalDimDecl(
                name = name,
                type = declDimType(declString(item, "type", "globalDims 元素") ?: "INT", name),
                dims = dims,
                isSaved = declBool(item, "isSaved", "globalDims 元素") ?: true,
            )
        }

    private fun writeGrantsOf(root: Map<String, Any?>): List<WriteGrantDecl> =
        declObjectList(root, "writeGrants", "声明 JSON 顶层").map { item ->
            declKnownKeys(item, "writeGrants 元素", WRITE_GRANT_KEYS)
            val name = declString(item, "name", "writeGrants 元素")
                ?: throw PackDexDeclarationException("writeGrants 元素缺少 `name`")
            WriteGrantDecl(name, declDimType(declString(item, "type", "writeGrants 元素") ?: "INT", name))
        }
}

/**
 * 打包期 hook selector 静态体检（pack-dex 与 check-dex 共用同一段判据）。
 *
 * ## 判据
 *
 * 只认 core-vm [HookTargetSelector] 的语法：归一（trim + 大写）后含 `*` 或 `?` 的才是
 * selector，其余是精确键。精确键声明 `minMatches` / `allowEmpty` 在装配期拿不到展开语义，
 * [com.kotera.port.core.mod.HookTargetExpansion] 必抛 `HookDeclarationException`；这里把同一
 * 判据提前到打包期，作者不用装到机器上才发现。
 *
 * selector 的**展开数在打包期不可知**（没有运行时函数键目录），所以不在这里算命中数：
 * 只校验语法与字段配伍，命中下限留给装配期按真实函数键宇宙展开。
 */
internal object HookSelectorCheck {

    /** 与 mod-api `HookDecl.minMatches` 的缺省值一致。 */
    const val DEFAULT_MIN_MATCHES = 1

    /** selector 声明要求作者前置的内核 ABI 下限（CONTRACT-HOOKGLOB1 §3：mod-api v29 起）。 */
    const val SELECTOR_MIN_API = 29

    /** 归一后含星号或问号即 selector；语法判定全程只走 core-vm 的唯一实现。 */
    fun isSelector(targetKey: String): Boolean =
        HookTargetSelector.hasWildcard(HookTargetSelector.canonical(targetKey))

    /**
     * 打包期拒载原因；返回 null = 合法。
     *
     * 文案点名包 id、函数键、相位与实际字段值：pack-dex 把它当 [PackDexDeclarationException]
     * 抛出，check-dex 把它当 problem 逐条列出，两侧作者看到的是同一句。
     */
    fun declarationProblem(
        packageId: String,
        targetKey: String,
        phase: String,
        minMatches: Int,
        allowEmpty: Boolean,
    ): String? {
        val prefix = "hook 声明非法（包 " + packageId + "，相位 " + phase +
            "，函数键「" + targetKey + "」）："
        val syntaxProblem = syntaxProblemOf(targetKey)
        val exactKeyMisuse = !isSelector(targetKey) &&
            (minMatches != DEFAULT_MIN_MATCHES || allowEmpty)
        return when {
            syntaxProblem != null -> prefix + syntaxProblem
            exactKeyMisuse -> prefix + "精确键不含星号/问号，不支持 minMatches/allowEmpty" +
                "（实际 minMatches=" + minMatches + "、allowEmpty=" + allowEmpty + "）；" +
                "selector 请写成含 * 或 ? 的形式"
            minMatches < 0 -> prefix + "minMatches 不能为负（实际 " + minMatches + "）"
            minMatches == 0 && !allowEmpty -> prefix + "minMatches=0 必须同时 allowEmpty=true"
            allowEmpty && minMatches > 0 -> prefix + "allowEmpty=true 时 minMatches 必须为 0" +
                "（实际 " + minMatches + "）"
            else -> null
        }
    }

    /** 空键 / 全空白键的语法判定；合法返回 null，否则返回可读原因。 */
    private fun syntaxProblemOf(targetKey: String): String? = try {
        HookTargetSelector.validate(targetKey)
        null
    } catch (error: IllegalArgumentException) {
        error.message ?: "目标键不能为空"
    }
}

/**
 * dims / globalDims / writeGrants 共用的 type 取值映射：未知值 fail-closed。
 */
private fun declDimType(type: String, name: String): DimType = when (type) {
    "INT" -> DimType.INT
    "STR" -> DimType.STR
    else -> throw PackDexDeclarationException(
        "`" + name + "` 的 type「" + type + "」非法（只支持 INT / STR）",
    )
}

/**
 * 编码后的回读自证：把 [ManifestSource] 与 [ManifestCodec.decode] 的产物逐段对拍。
 *
 * 这里比的是「作者写进去的」与「从字节里读回来的」，任何一处不等都说明编码链丢了字段，
 * 按内容级拒绝（退出码 1）而不是带着坏声明出包。
 */
internal object PackDexManifestVerifier {

    fun verify(source: ManifestSource, descriptor: ModuleDescriptor) {
        requireEqual("packageId", source.packageId, descriptor.packageId)
        requireEqual("version", source.version, descriptor.version)
        requireEqual("displayName", source.displayName, descriptor.displayName)
        requireEqual("author", source.author, descriptor.author)
        requireEqual("description", source.description, descriptor.description)
        requireEqual("requires", source.requires, descriptor.requires)
        requireEqual("loadAfter", source.loadAfter, descriptor.loadAfter)
        requireSettings(source.settings, descriptor.settings)
        requireHooks(source.hooks, descriptor.hookDeclarations)
        requireInteractionHooks(source.interactionHooks, descriptor.interactionHookDeclarations)
        requirePhases(source.phases, descriptor.phaseDeclarations)
        requireJobs(source.jobs, descriptor.jobDeclarations)
        requireGlobalDims(source.globalDims, descriptor.globalDims)
        requireWriteGrants(source.writeGrants, descriptor.writeGrants)
    }

    private fun requireSettings(source: List<SettingDecl>, decoded: List<SettingDeclaration>) {
        requireEqual("settings 条数", source.size, decoded.size)
        source.zip(decoded).forEachIndexed { index, pair ->
            requireEqual("settings[$index].key", pair.first.key, pair.second.key)
            requireEqual("settings[$index].type", pair.first.kind.name, pair.second.type.name)
            requireEqual("settings[$index].default", pair.first.defaultText(), pair.second.defaultText())
        }
    }

    private fun requireHooks(source: List<HookDecl>, decoded: List<com.kotera.port.core.patch.HookDeclaration>) {
        requireEqual("hooks 条数", source.size, decoded.size)
        source.zip(decoded).forEachIndexed { index, pair ->
            requireEqual("hooks[$index].targetKey", pair.first.targetKey, pair.second.targetKey)
            requireEqual("hooks[$index].phase", pair.first.phase.name, pair.second.phase.name)
            requireEqual("hooks[$index].priority", pair.first.priority, pair.second.priority)
            requireEqual("hooks[$index].minMatches", pair.first.minMatches, pair.second.minMatches)
            requireEqual("hooks[$index].allowEmpty", pair.first.allowEmpty, pair.second.allowEmpty)
        }
    }

    private fun requireInteractionHooks(
        source: List<InteractionHookDecl>,
        decoded: List<com.kotera.port.core.patch.InteractionHookDeclaration>,
    ) {
        requireEqual("interactionHooks 条数", source.size, decoded.size)
        source.zip(decoded).forEachIndexed { index, pair ->
            requireEqual("interactionHooks[$index].phase", pair.first.phase.name, pair.second.phase.name)
            requireEqual("interactionHooks[$index].priority", pair.first.priority, pair.second.priority)
        }
    }

    private fun requirePhases(
        source: List<PhaseDecl>,
        decoded: List<com.kotera.port.core.patch.PhaseDeclaration>,
    ) {
        requireEqual("phases 条数", source.size, decoded.size)
        source.zip(decoded).forEachIndexed { index, pair ->
            requireEqual("phases[$index].name", pair.first.name, pair.second.name)
            requireEqual("phases[$index].priority", pair.first.priority, pair.second.priority)
        }
    }

    private fun requireJobs(
        source: List<JobDecl>,
        decoded: List<com.kotera.port.core.patch.JobDeclaration>,
    ) {
        requireEqual("jobs 条数", source.size, decoded.size)
        source.zip(decoded).forEachIndexed { index, pair ->
            requireEqual("jobs[$index].jobId", pair.first.jobId, pair.second.jobId)
            requireEqual("jobs[$index].phase", pair.first.phase, pair.second.phase)
            requireEqual("jobs[$index].firstDay", pair.first.firstDay, pair.second.firstDay)
            requireEqual("jobs[$index].everyDays", pair.first.everyDays, pair.second.everyDays)
            requireEqual("jobs[$index].priority", pair.first.priority, pair.second.priority)
        }
    }

    private fun requireGlobalDims(
        source: List<GlobalDimDecl>,
        decoded: List<com.kotera.port.core.vars.DimSpec>,
    ) {
        requireEqual("globalDims 条数", source.size, decoded.size)
        source.zip(decoded).forEachIndexed { index, pair ->
            requireEqual("globalDims[$index].name", pair.first.name, pair.second.name)
            requireEqual("globalDims[$index].isStr", pair.first.type == DimType.STR, pair.second.isStr)
            requireEqual("globalDims[$index].dims", pair.first.dims, pair.second.dims.toList())
            requireEqual("globalDims[$index].isSaved", pair.first.isSaved, pair.second.isSavedata)
        }
    }

    private fun requireWriteGrants(
        source: List<WriteGrantDecl>,
        decoded: List<com.kotera.port.core.patch.WriteGrantDeclaration>,
    ) {
        requireEqual("writeGrants 条数", source.size, decoded.size)
        source.zip(decoded).forEachIndexed { index, pair ->
            requireEqual("writeGrants[$index].name", pair.first.name, pair.second.name)
            requireEqual("writeGrants[$index].isStr", pair.first.type == DimType.STR, pair.second.isStr)
        }
    }

    private fun requireEqual(name: String, expected: Any?, actual: Any?) {
        if (expected != actual) {
            throw PackDexDeclarationException(
                "自证失败：解码后的 " + name + " 与声明不一致（期望 " + expected + "，实际 " + actual + "）",
            )
        }
    }
}

/** JSON 语法错：只在本文件的严格解析面里用，[parsePackDexJson] 会把它翻成作者可读的拒绝。 */
internal fun parsePackDexJson(text: String): Any? =
    try {
        PackDexJsonReader(PackDexJsonLexer(text)).document()
    } catch (error: JsonSyntaxException) {
        throw PackDexDeclarationException("声明 JSON 语法错误：" + error.message, error)
    }

internal fun declObject(value: Any?, what: String): Map<String, Any?> =
    value as? Map<String, Any?> ?: throw PackDexDeclarationException(what + " 必须是 JSON 对象")

internal fun declObjectList(
    root: Map<String, Any?>,
    key: String,
    what: String,
): List<Map<String, Any?>> {
    val value = root[key] ?: return emptyList()
    val list = value as? List<*> ?: throw PackDexDeclarationException(what + " 的 " + key + " 必须是数组")
    return list.map { item -> declObject(item, what + " 的 " + key + " 元素") }
}

internal fun declKnownKeys(obj: Map<String, Any?>, what: String, known: Set<String>) {
    val unknown = obj.keys.firstOrNull { key -> key !in known }
    if (unknown != null) {
        throw PackDexDeclarationException(
            what + " 含未知字段 " + unknown + "（支持：" + known.joinToString(", ") + "）",
        )
    }
}

internal fun declString(obj: Map<String, Any?>, key: String, what: String): String? {
    val value = obj[key] ?: return null
    return value as? String ?: throw PackDexDeclarationException(what + " 的 " + key + " 必须是字符串")
}

internal fun declStrings(obj: Map<String, Any?>, key: String, what: String): List<String> {
    val value = obj[key] ?: return emptyList()
    val list = value as? List<*> ?: throw PackDexDeclarationException(what + " 的 " + key + " 必须是字符串数组")
    return list.map { item ->
        item as? String ?: throw PackDexDeclarationException(what + " 的 " + key + " 必须只含字符串")
    }
}

internal fun declLong(obj: Map<String, Any?>, key: String, what: String): Long? {
    val value = obj[key] ?: return null
    return value as? Long
        ?: throw PackDexDeclarationException(what + " 的 " + key + " 必须是整数（不带小数点与指数）")
}

internal fun declInt(obj: Map<String, Any?>, key: String, what: String): Int? {
    val value = declLong(obj, key, what) ?: return null
    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
        throw PackDexDeclarationException(what + " 的 " + key + " 超出 32 位整数范围：" + value)
    }
    return value.toInt()
}

internal fun declBool(obj: Map<String, Any?>, key: String, what: String): Boolean? {
    val value = obj[key] ?: return null
    return value as? Boolean ?: throw PackDexDeclarationException(what + " 的 " + key + " 必须是 true / false")
}

/**
 * 严格 JSON 词法游标：只做「读一个字符 / 跳空白 / 读字符串 / 读数字」，不碰对象与数组结构。
 *
 * 数字按 RFC 8259 校验形状后，整数形态返回 [Long]、带小数或指数返回 [Double]；数值溢出即语法错。
 */
internal class PackDexJsonLexer(private val text: String) {

    private var index = 0

    fun peek(): Char? = text.getOrNull(index)

    fun take(): Char {
        val char = peek() ?: fail("JSON 意外结束")
        index += 1
        return char
    }

    fun skipWhitespace() {
        while (peek()?.let { it in JSON_WHITESPACE } == true) index += 1
    }

    fun stringValue(): String {
        if (take() != '"') fail("字符串必须以引号开始")
        val sink = StringBuilder()
        while (true) {
            val char = take()
            when {
                char == '"' -> return sink.toString()
                char == '\\' -> escape(sink)
                char.code < JSON_CONTROL_LIMIT -> fail("字符串里有未转义控制字符")
                else -> sink.append(char)
            }
        }
    }

    fun numberValue(): Any {
        val start = index
        if (peek() == '-') index += 1
        if (peek() == '0') {
            index += 1
        } else {
            if (peek()?.let { it in JSON_NONZERO_DIGITS } != true) fail("数字整数部分非法")
            skipDigits()
        }
        var fractional = false
        if (peek() == '.') {
            fractional = true
            takeFractionDigits()
        }
        if (peek() == 'e' || peek() == 'E') {
            fractional = true
            takeExponentDigits()
        }
        val token = text.substring(start, index)
        return if (fractional) {
            token.toDoubleOrNull() ?: fail("数字超出可表示范围：" + token)
        } else {
            token.toLongOrNull() ?: fail("数字超出 64 位整数范围：" + token)
        }
    }

    private fun takeFractionDigits() {
        index += 1
        val digitsStart = index
        skipDigits()
        if (index == digitsStart) fail("数字的小数部分缺位")
    }

    private fun takeExponentDigits() {
        index += 1
        if (peek() == '+' || peek() == '-') index += 1
        val digitsStart = index
        skipDigits()
        if (index == digitsStart) fail("数字的指数部分缺位")
    }

    private fun skipDigits() {
        while (peek()?.let { it in JSON_DIGITS } == true) index += 1
    }

    private fun escape(sink: StringBuilder) {
        val escaped = take()
        when (escaped) {
            '"' -> sink.append('"')
            '\\' -> sink.append('\\')
            '/' -> sink.append('/')
            'b' -> sink.append('\b')
            'f' -> sink.append('\u000C')
            'n' -> sink.append('\n')
            'r' -> sink.append('\r')
            't' -> sink.append('\t')
            'u' -> {
                var code = 0
                repeat(JSON_UNICODE_DIGITS) {
                    val digit = Character.digit(take(), JSON_HEX_RADIX)
                    if (digit < 0) fail("\\u 转义含非十六进制字符")
                    code = code * JSON_HEX_RADIX + digit
                }
                sink.append(code.toChar())
            }
            else -> fail("非法转义：" + escaped)
        }
    }

    private fun fail(message: String): Nothing = throw JsonSyntaxException(message)
}

/** JSON 结构解析：对象 / 数组 / 文档边界；重复键按语法错拒（不做 last-wins 静默覆盖）。 */
internal class PackDexJsonReader(private val lexer: PackDexJsonLexer) {

    fun document(): Any? {
        lexer.skipWhitespace()
        val value = value()
        lexer.skipWhitespace()
        if (lexer.peek() != null) fail("JSON 末尾有多余内容")
        return value
    }

    private fun value(): Any? {
        val char = lexer.peek() ?: fail("JSON 意外结束")
        return when {
            char == '{' -> objectValue()
            char == '[' -> arrayValue()
            char == '"' -> lexer.stringValue()
            char == 't' -> literal("true", true)
            char == 'f' -> literal("false", false)
            char == 'n' -> literal("null", null)
            char == '-' || char in JSON_DIGITS -> lexer.numberValue()
            else -> fail("非法字符「" + char + "」")
        }
    }

    private fun objectValue(): Map<String, Any?> {
        lexer.take()
        lexer.skipWhitespace()
        val fields = LinkedHashMap<String, Any?>()
        if (lexer.peek() == '}') {
            lexer.take()
            return fields
        }
        while (true) {
            lexer.skipWhitespace()
            if (lexer.peek() != '"') fail("对象键必须是字符串")
            val key = lexer.stringValue()
            if (fields.containsKey(key)) fail("对象键重复：" + key)
            lexer.skipWhitespace()
            if (lexer.take() != ':') fail("对象键值之间缺少冒号")
            lexer.skipWhitespace()
            fields[key] = value()
            lexer.skipWhitespace()
            when (lexer.take()) {
                ',' -> Unit
                '}' -> return fields
                else -> fail("对象成员之间缺少逗号，或对象未闭合")
            }
        }
    }

    private fun arrayValue(): List<Any?> {
        lexer.take()
        lexer.skipWhitespace()
        val items = mutableListOf<Any?>()
        if (lexer.peek() == ']') {
            lexer.take()
            return items
        }
        while (true) {
            lexer.skipWhitespace()
            items += value()
            lexer.skipWhitespace()
            when (lexer.take()) {
                ',' -> Unit
                ']' -> return items
                else -> fail("数组元素之间缺少逗号，或数组未闭合")
            }
        }
    }

    private fun literal(word: String, value: Any?): Any? {
        word.forEach { expected -> if (lexer.take() != expected) fail("非法字面量") }
        return value
    }

    private fun fail(message: String): Nothing = throw JsonSyntaxException(message)
}

/** JSON 允许的四种空白。 */
private const val JSON_WHITESPACE = " \t\n\r"

/** 数字后续位可用的十进制字符。 */
private val JSON_DIGITS = '0'..'9'

/** 数字整数部分可用的非零首位。 */
private val JSON_NONZERO_DIGITS = '1'..'9'

/** 字符串里必须转义的最小字符码。 */
private const val JSON_CONTROL_LIMIT = 0x20

/** 反斜杠 u 转义的十六进制位宽。 */
private const val JSON_UNICODE_DIGITS = 4

/** 十六进制基数。 */
private const val JSON_HEX_RADIX = 16
