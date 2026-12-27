package com.kotera.port.vmdbg

import com.kotera.port.core.mod.HookTargetSelector
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.ModuleDescriptor
import java.io.PrintStream

/**
 * `modlist` 的输出族（[CmdModList] 的 emit 一组；object 内函数数贴 detekt 阈值时拆到顶层
 * 私有作用域的既有手法，与 app 侧 chara 路由供给缝同源）。
 *
 * 行格式契约（全部 `mod.decl.` 前缀、单行、可 grep，`package=` 恒为第二字段）：
 *
 * - [modListEmitPackage]：`mod.decl.pkg`（身份/版本/显示名/作者/minApi）+ `mod.decl.count`
 *   （各声明域计数，一行全量；有 selector 声明时才在 `hooks=` 之后追加
 *   `wildcardHooks=<条数>`）+ 三族明细；
 * - [emitSchedules]：`mod.decl.hook` / `.interaction-hook` / `.phase` / `.job` /
 *   `.job-template`（时间与事件面）；
 * - [emitVarsAndEntities]：`mod.decl.global-dim` / `.private-dim` / `.entity-ref` /
 *   `.archetype` / `.schema` / `.relationship`（变量与实体面）；
 * - [emitAuthoring]：`mod.decl.setting` / `.chara-route` / `.grant` / `.macro` / `.override` /
 *   `.csv-patch` / `.requires` / `.load-after` / `.external-call`（作者面杂项）。
 */

/** 一条错误消息的最大上屏长度（换行压平后；超长截断照报告面口径）。 */
private const val MOD_LIST_MAX_MESSAGE: Int = 200

/** 错误消息压成单行（换行会破坏 canonical 行可 grep 性；超长截断照报告面口径）。 */
internal fun modListOneLine(text: String): String {
    val flat = text.replace('\r', ' ').replace('\n', ' ').trim()
    return if (flat.length <= MOD_LIST_MAX_MESSAGE) flat else flat.take(MOD_LIST_MAX_MESSAGE) + "…"
}

/**
 * selector 声明的「命中数归谁算」提示，措辞与 modgen `check-dex` 的告警同源。
 *
 * vmdbg 的 `modlist` 读的是盘上 manifest 静态快照，装配前没有可 hook 函数键目录；在这里
 * 编一个命中数只会骗人，故行尾只给这句口径。
 */
private const val HOOK_SELECTOR_HINT: String = "命中数在装配期按运行时函数键目录展开"

/**
 * `mod.decl.count` 的 selector 后缀：有 selector 声明时为 ` wildcardHooks=<条数>`，
 * **零 selector 时为空串**（既有输出逐字节不变，S12 兼容口径）。
 */
private fun wildcardHookSuffix(d: ModuleDescriptor): String {
    val count = d.hookDeclarations.count { isHookSelector(it) }
    return if (count == 0) "" else " wildcardHooks=$count"
}

/**
 * `mod.decl.hook` 行的 selector 声明态后缀：`selector=true minMatches=… allowEmpty=… note=…`。
 *
 * 精确键声明返回**空串**（旧行逐字节不变）。`minMatches` / `allowEmpty` 原样上屏声明值：
 * 它们是装配期校验下限，不在本命令里预判合法性（非法声明由解码/装配面各自拒）。
 */
private fun hookSelectorFields(h: HookDeclaration): String {
    if (!isHookSelector(h)) return ""
    return " selector=true minMatches=${h.minMatches} allowEmpty=${h.allowEmpty}" +
        " note=$HOOK_SELECTOR_HINT"
}

/** 通配判定单源 = core-vm [HookTargetSelector.hasWildcard]（canonical 与声明面同口径）。 */
private fun isHookSelector(h: HookDeclaration): Boolean =
    HookTargetSelector.hasWildcard(h.normalizedTargetKey())

/** 单包一整块输出（身份 + 计数 + 三族明细）。 */
internal fun modListEmitPackage(out: PrintStream, d: ModuleDescriptor) {
    out.println(
        "mod.decl.pkg package=${d.packageId} version=${d.version} " +
            "name=${d.displayName} author=${d.author} minApi=${d.minApi}",
    )
    out.println(
        "mod.decl.count package=${d.packageId} requires=${d.requires.size} " +
            "hooks=${d.hookDeclarations.size}${wildcardHookSuffix(d)} " +
            "interactionHooks=${d.interactionHookDeclarations.size} " +
            "phases=${d.phaseDeclarations.size} jobs=${d.jobDeclarations.size} " +
            "jobTemplates=${d.jobTemplateDeclarations.size} globalDims=${d.globalDims.size} " +
            "privateDims=${d.privateDims.values.sumOf { it.size }} entityRefs=${d.entityRefs.size} " +
            "archetypes=${d.entityArchetypes.size} schemas=${d.componentSchemas.size} " +
            "relationships=${d.relationshipSchemas.size} settings=${d.settings.size} " +
            "charaRoutes=${d.charaRoutes.size} grants=${d.writeGrants.size} " +
            "macros=${d.exportedMacros.size} overrides=${d.overrideFunctions.size} " +
            "csvPatches=${d.csvPatches.size}",
    )
    emitSchedules(out, d)
    emitVarsAndEntities(out, d)
    emitAuthoring(out, d)
}

/**
 * 时间/事件族：hook 槽、交互钩子、自定义相位、任务槽、任务模板。
 *
 * `mod.decl.hook` 行对 **selector 声明**（目标键归一后含 `*` 或 `?`）追加
 * `selector=true minMatches=<n> allowEmpty=<b> note=<装配期展开提示>`；精确键声明**不追加任何
 * 字段**（与加 selector 前逐字节一致）。vmdbg 只看静态声明面、装配前没有函数键目录，故这里
 * **不**展开命中数、也不打印命中键：命中数归装配期（口径与 modgen `check-dex` 同源）。
 */
private fun emitSchedules(out: PrintStream, d: ModuleDescriptor) {
    val p = d.packageId
    for (h in d.hookDeclarations) {
        out.println(
            "mod.decl.hook package=$p target=${h.normalizedTargetKey()} phase=${h.phase.name} " +
                "priority=${h.priority} mutateArgs=${h.mayMutateArgs} " +
                "mutateReturn=${h.mayMutateReturn} runOnFailure=${h.runOnFailure} " +
                "keepOnHandlerFailure=${h.continueOnHandlerFailure}" + hookSelectorFields(h),
        )
    }
    for (h in d.interactionHookDeclarations) {
        out.println("mod.decl.interaction-hook package=$p phase=${h.phase.name} priority=${h.priority}")
    }
    for (ph in d.phaseDeclarations) {
        out.println("mod.decl.phase package=$p name=${ph.normalizedName()} priority=${ph.priority}")
    }
    for (j in d.jobDeclarations) {
        out.println(
            "mod.decl.job package=$p id=${j.jobId} phase=${j.normalizedPhase()} " +
                "firstDay=${j.firstDay} everyDays=${j.everyDays ?: "once"} priority=${j.priority}",
        )
    }
    for (t in d.jobTemplateDeclarations) {
        out.println(
            "mod.decl.job-template package=$p key=${t.templateKey} phase=${t.normalizedPhase()} " +
                "priority=${t.priority} catchUp=${t.catchUp.name} " +
                "maxCatchUp=${t.maxCatchUp ?: "-"}",
        )
    }
}

/** 变量与实体族：全局/私有变量声明、实体引用键、原型、组件 schema、关系 schema。 */
private fun emitVarsAndEntities(out: PrintStream, d: ModuleDescriptor) {
    val p = d.packageId
    for (v in d.globalDims) out.println("mod.decl.global-dim package=$p " + dimBody(v))
    for ((owner, list) in d.privateDims) {
        for (v in list) out.println("mod.decl.private-dim package=$p owner=$owner " + dimBody(v))
    }
    for (ref in d.entityRefs) out.println("mod.decl.entity-ref package=$p key=$ref")
    for (a in d.entityArchetypes) {
        out.println("mod.decl.archetype package=$p name=${a.name} components=${a.components.joinToString(",")}")
    }
    for (s in d.componentSchemas) {
        out.println("mod.decl.schema package=$p name=${s.name} fields=${s.fields.size}")
    }
    for (r in d.relationshipSchemas) {
        out.println(
            "mod.decl.relationship package=$p name=${r.name} directed=${r.directed} " +
                "autoInverse=${r.autoInverse} inverse=${r.inverseName ?: "-"} " +
                "cascadeOnDestroy=${r.cascadeOnDestroy}",
        )
    }
}

/** 作者面杂项：设置项、chara 路由、写授权、宏、覆盖、CSV 补丁、依赖/软序/外部调用。 */
private fun emitAuthoring(out: PrintStream, d: ModuleDescriptor) {
    val p = d.packageId
    for (s in d.settings) out.println("mod.decl.setting package=$p key=${s.key} type=${s.type.name}")
    for (r in d.charaRoutes) {
        out.println("mod.decl.chara-route package=$p variable=${r.variable} cells=${r.cells.joinToString(",")}")
    }
    for (g in d.writeGrants) {
        out.println("mod.decl.grant package=$p key=${g.canonicalName} type=${if (g.isStr) "STR" else "INT"}")
    }
    for ((name, body) in d.exportedMacros) {
        out.println("mod.decl.macro package=$p name=$name body=${modListOneLine(body)}")
    }
    for (f in d.overrideFunctions) out.println("mod.decl.override package=$p function=$f")
    for (c in d.csvPatches) {
        out.println(
            "mod.decl.csv-patch package=$p table=${c.tableName} index=${c.index} " +
                "keyword=${c.keyword} alias=${c.isAlias}",
        )
    }
    for (r in d.requires) out.println("mod.decl.requires package=$p entry=$r")
    for (r in d.loadAfter) out.println("mod.decl.load-after package=$p entry=$r")
    for (c in d.externalCalls) out.println("mod.decl.external-call package=$p function=$c")
}

/**
 * manifest 声明面的 `core.vars.DimSpec` 的 canonical 一段（无包名前缀）。
 *
 * 注意与前端符号层的同名 `frontend.DimSpec` 区分：manifest 这一份的 `dims` 是已求值的
 * 整数尺寸（装载期常量折叠后的产物），不是原文表达式。
 */
private fun dimBody(v: com.kotera.port.core.vars.DimSpec): String =
    "var=${v.name} str=${v.isStr} dims=${v.dims.joinToString(",")} " +
        "const=${v.isConst} ref=${v.isRef} global=${v.isGlobal} savedata=${v.isSavedata} " +
        "chara=${v.isCharaData} private=${v.isPrivate}"
