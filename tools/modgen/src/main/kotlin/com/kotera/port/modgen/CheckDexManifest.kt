package com.kotera.port.modgen

import com.kotera.port.core.mod.HookTargetSelector
import com.kotera.port.core.patch.EnumSettingDeclaration
import com.kotera.port.core.patch.HookDeclaration
import com.kotera.port.core.patch.IntSettingDeclaration
import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.core.patch.ModuleDescriptor
import com.kotera.port.core.patch.SettingDeclaration
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files

/** check-dex 的 stderr 前缀；与 pack-dex 的 [PACK_DEX_ERROR_PREFIX] 同形，便于一眼分辨命令。 */
internal const val CHECK_DEX_PREFIX = "check-dex: "

/** 可选的包身份复核项（只给一次）。 */
private const val CHECK_DEX_OPTION_PACKAGE = "--package"

private const val CHECK_DEX_EXIT_OK = 0

private const val CHECK_DEX_EXIT_INVALID = 1

private const val CHECK_DEX_EXIT_USAGE = 2

/** 解析后的请求：必有一枚清单文件；packageId 只在作者显式给了 --package 时非空。 */
internal class CheckDexRequest(val manifest: File, val packageId: String?)

/** 位置参数与 --package 的收集结果；problem 非空即用法错（其余字段不再看）。 */
private class CheckDexArgs(val positional: List<String>, val packageId: String?, val problem: String?)

/** 读字节 + 解码的结果：要么拿到可判的 descriptor，要么带着退出码直接出口。 */
private sealed interface CheckDexOutcome

private data class CheckDexLoaded(val descriptor: ModuleDescriptor) : CheckDexOutcome

private data class CheckDexFailed(val exit: Int) : CheckDexOutcome

/**
 * modgen check-dex：校验一枚现成的 .manifest（不是从声明现场生成的那一枚）。
 *
 * ## 为什么要有这条子命令
 *
 * pack-dex --manifest-out 交出的清单、以及作者手写或第三方工具产出的清单，在装进包
 * 之前没人验过：能解只是第一关，真正会在装载期炸的是键重复、ENUM 默认值不在候选里、
 * hooks 槽位重复、精确键带 selector 字段这类**语义**问题。本命令把这几类判据集中在导入端之前跑一遍，
 * 让作者在本地就看到会在装载期被跳过/拒载的原因。
 *
 * ## 与 pack-dex 的关系
 *
 * pack-dex 生成时**已经**用同一套编码链回读自证过（[PackDexDeclarations]）；本命令是对
 * 已经落盘的字节再判一遍，所以不复用现场源，只依赖 [ManifestCodec.decode] 与
 * [ModuleDescriptor] 的既有语义，判据不依赖「这枚清单是谁生成的」。
 */
internal object CheckDexManifest {

    /** CLI 入口：解析 → 读字节 → 解码 → 判据；任一步按用法(2) / 校验失败(1) 分开出口。 */
    fun runCli(args: Array<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
        val request = parse(args, err) ?: return CHECK_DEX_EXIT_USAGE
        return check(request, out, err)
    }

    /** 位置参数恰好一枚 .manifest；--package 可省、给则只一次；其余 -- 选项一律未知。 */
    private fun parse(args: Array<String>, err: PrintStream): CheckDexRequest? {
        val collected = collectCheckDexArgs(args)
        val manifest = collected.positional.singleOrNull()?.let(::File)
        val shapeProblem = collected.problem ?: checkDexShapeProblem(collected.positional)
        val fileProblem = if (manifest != null && !manifest.isFile) {
            "`<file.manifest>` 路径不存在或不是普通文件：" + manifest.path
        } else {
            null
        }
        val problem = shapeProblem ?: fileProblem
        if (problem != null || manifest == null) {
            return usage(err, problem ?: "需要恰好一个 <file.manifest> 位置参数（收到 0 个）")
        }
        return CheckDexRequest(manifest, collected.packageId)
    }

    /** 用法错统一出口：打印原因 + 用法，返回 null 让调用方按退出码 2 处理。 */
    private fun usage(err: PrintStream, message: String): CheckDexRequest? {
        err.println(CHECK_DEX_PREFIX + message)
        printCheckDexUsage(err)
        return null
    }

    /** 读字节（I/O 归用法错）→ 解码（坏字节归校验失败）→ 判据；通过时打一行摘要。 */
    private fun check(request: CheckDexRequest, out: PrintStream, err: PrintStream): Int {
        val outcome = loadCheckDexManifest(request, err)
        return when (outcome) {
            is CheckDexFailed -> outcome.exit
            is CheckDexLoaded -> {
                val descriptor = outcome.descriptor
                val problems = problemsOf(descriptor, request.packageId)
                if (problems.isEmpty()) {
                    CheckDexReport.pass(descriptor, out)
                    CHECK_DEX_EXIT_OK
                } else {
                    err.println(CHECK_DEX_PREFIX + "校验失败（" + problems.size + " 项）：")
                    problems.forEach { problem -> err.println("  - " + problem) }
                    CHECK_DEX_EXIT_INVALID
                }
            }
        }
    }

    /** 三类判据汇总；顺序固定，多条问题一次报全（作者一轮就能改完）。 */
    private fun problemsOf(descriptor: ModuleDescriptor, expectedPackage: String?): List<String> = buildList {
        if (expectedPackage != null && expectedPackage != descriptor.packageId) {
            add(
                "packageId 不一致：清单是「" + descriptor.packageId +
                    "」，--package 是「" + expectedPackage + "」",
            )
        }
        addAll(settingsProblems(descriptor.settings))
        addAll(hookProblems(descriptor.packageId, descriptor.hookDeclarations))
    }

    /** settings 键唯一 + 每条默认值合自身 min/max/候选（键唯一在 ModuleDescriptor 已强制，这里是二次复核）。 */
    private fun settingsProblems(settings: List<SettingDeclaration>): List<String> = buildList {
        val seen = mutableSetOf<String>()
        settings.forEach { declaration ->
            if (!seen.add(declaration.key)) add("settings 键重复：" + declaration.key)
            addAll(defaultProblems(declaration))
        }
    }

    /** 只有 INT / ENUM 的默认值有额外判据；STR / BOOL 的形状由解码期与构造期保证。 */
    private fun defaultProblems(declaration: SettingDeclaration): List<String> = when (declaration) {
        is IntSettingDeclaration -> intProblems(declaration)
        is EnumSettingDeclaration -> enumProblems(declaration)
        else -> emptyList()
    }

    /** INT：min <= max，且默认值落在闭区间内（省缺边界视为不设限）。 */
    private fun intProblems(declaration: IntSettingDeclaration): List<String> = buildList {
        val min = declaration.min
        val max = declaration.max
        if (min != null && max != null && min > max) {
            add("settings 「" + declaration.key + "」的 min > max（" + min + " > " + max + "）")
        }
        val belowMin = min != null && declaration.default < min
        val aboveMax = max != null && declaration.default > max
        if (belowMin || aboveMax) {
            add(
                "settings 「" + declaration.key + "」的默认值 " + declaration.default +
                    " 越界（min=" + min + "，max=" + max + "）",
            )
        }
    }

    /** ENUM：候选非空、无重复，默认值在候选里。 */
    private fun enumProblems(declaration: EnumSettingDeclaration): List<String> = buildList {
        if (declaration.candidates.isEmpty()) {
            add("settings 「" + declaration.key + "」是 ENUM 但候选为空")
        } else if (declaration.default !in declaration.candidates) {
            add("settings 「" + declaration.key + "」的默认值「" + declaration.default + "」不在候选里")
        }
        if (declaration.candidates.toSet().size != declaration.candidates.size) {
            add("settings 「" + declaration.key + "」的候选值有重复")
        }
    }

    /**
     * hooks：目标键语法（空 / 全空白即错）、精确键不得带非缺省 selector 字段、槽位不重复。
     *
     * 精确键判据与 pack-dex 共用 [HookSelectorCheck.declarationProblem]，两侧文案同源；
     * selector 的命中数打包期不可知，留给装配期按运行时函数键目录展开，这里只判语法与配伍。
     */
    private fun hookProblems(packageId: String, hooks: List<HookDeclaration>): List<String> {
        val problems = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        hooks.forEach { hook ->
            val selectorProblem = HookSelectorCheck.declarationProblem(
                packageId = packageId,
                targetKey = hook.targetKey,
                phase = hook.phase.name,
                minMatches = hook.minMatches,
                allowEmpty = hook.allowEmpty,
            )
            if (selectorProblem != null) {
                problems += selectorProblem
                return@forEach
            }
            val slot = HookTargetSelector.canonical(hook.targetKey) + "|" + hook.phase.name
            if (!seen.add(slot)) {
                problems += "hooks 槽位重复：" + hook.targetKey + " / " + hook.phase.name
            }
        }
        return problems
    }
}

/**
 * check-dex 通过时的人读输出：摘要 + selector 告警 + ABI 下限提示。
 *
 * 独立成对象是为了让 [CheckDexManifest] 的判据函数留在 TooManyFunctions 阈值内；
 * 语义仍属 check-dex 的报告面，与判据同文件同源。
 */
private object CheckDexReport {

    /**
     * 通过时的一行摘要 + selector 可读告警。
     *
     * 零 selector 时输出与既有口径**逐字节一致**（不追加 `wildcardHooks`、不打告警），
     * 保证既有调用方与输出快照不受影响；有 selector 时在摘要末尾追加计数，再逐条给出
     * 原文与 minMatches / allowEmpty，最后给出 ABI 下限提示。
     */
    fun pass(descriptor: ModuleDescriptor, out: PrintStream) {
        val selectors = descriptor.hookDeclarations.filter { hook ->
            HookSelectorCheck.isSelector(hook.targetKey)
        }
        val summary = CHECK_DEX_PREFIX + "通过：packageId=" + descriptor.packageId +
            " settings=" + descriptor.settings.size +
            " hooks=" + descriptor.hookDeclarations.size
        if (selectors.isEmpty()) {
            out.println(summary)
            return
        }
        out.println(summary + " wildcardHooks=" + selectors.size)
        selectors.forEach { hook -> out.println(warningOf(descriptor.packageId, hook)) }
        out.println(minApiHint(descriptor))
    }

    /** 单条 selector 的可读告警：原文、相位、minMatches、allowEmpty，以及「命中数装配期才知道」。 */
    private fun warningOf(packageId: String, hook: HookDeclaration): String =
        CHECK_DEX_PREFIX + "警告：hook selector「" + hook.targetKey + "」（包 " + packageId +
            "，相位 " + hook.phase.name + "）minMatches=" + hook.minMatches +
            " allowEmpty=" + hook.allowEmpty +
            "；命中数在装配期按运行时函数键目录展开；minMatches 不足会导致启动失败"

    /** minApi 版本闸提示：只提示不判红（装配期由 ModChainAssembly 统一裁决）。 */
    private fun minApiHint(descriptor: ModuleDescriptor): String {
        val requirement = "该包要求内核 ABI >= " + HookSelectorCheck.SELECTOR_MIN_API +
            "（mod-api v29 起）"
        val declared = if (descriptor.minApi >= HookSelectorCheck.SELECTOR_MIN_API) {
            "清单 minApi=" + descriptor.minApi + " 已满足"
        } else {
            "清单 minApi=" + descriptor.minApi + "（0 = 不设闸），请作者补 minApi >= " +
                HookSelectorCheck.SELECTOR_MIN_API
        }
        return CHECK_DEX_PREFIX + "提示：" + requirement + "；" + declared
    }
}

/** 逐项收集位置参数与 --package；一旦发现用法问题就停下，后续项不再解析。 */
private fun collectCheckDexArgs(args: Array<String>): CheckDexArgs {
    val positional = mutableListOf<String>()
    var packageId: String? = null
    var problem: String? = null
    var index = 0
    while (index < args.size && problem == null) {
        val arg = args[index]
        if (arg == CHECK_DEX_OPTION_PACKAGE) {
            val value = args.getOrNull(index + 1)
            if (value == null || value.startsWith("--")) {
                problem = "选项 `$CHECK_DEX_OPTION_PACKAGE` 缺少取值"
            } else if (packageId != null) {
                problem = "`$CHECK_DEX_OPTION_PACKAGE` 只能给一次"
            } else {
                packageId = value
                index += 2
            }
        } else if (arg.startsWith("--")) {
            problem = "未知选项：$arg"
        } else {
            positional += arg
            index += 1
        }
    }
    return CheckDexArgs(positional, packageId, problem)
}

/** 位置参数必须恰好一枚 .manifest。 */
private fun checkDexShapeProblem(positional: List<String>): String? =
    if (positional.size == 1) {
        null
    } else {
        "需要恰好一个 <file.manifest> 位置参数（收到 ${positional.size} 个）"
    }

/** 读字节（I/O 归用法错）→ 解码（坏字节归校验失败）。 */
private fun loadCheckDexManifest(request: CheckDexRequest, err: PrintStream): CheckDexOutcome {
    val bytes = try {
        Files.readAllBytes(request.manifest.toPath())
    } catch (error: IOException) {
        err.println(CHECK_DEX_PREFIX + "读不到清单：" + error.message)
        return CheckDexFailed(CHECK_DEX_EXIT_USAGE)
    }
    return try {
        CheckDexLoaded(ManifestCodec.decode(bytes))
    } catch (error: IllegalArgumentException) {
        err.println(CHECK_DEX_PREFIX + "校验失败：清单无法解析：" + error.message)
        CheckDexFailed(CHECK_DEX_EXIT_INVALID)
    }
}

/** CLI 用法文本（stderr 打印；退出码含义见 [CheckDexManifest] 的 KDoc）。 */
internal fun printCheckDexUsage(err: PrintStream) {
    err.println("用法: modgen check-dex <file.manifest> [--package <packageId>]")
    err.println("  校验一枚现成 .manifest：ManifestCodec 可解、packageId 一致（给了 --package 时）、")
    err.println("  settings 键无重复且默认值合乎 min/max/候选、hooks 目标键非空且 (targetKey, phase) 无重复、")
    err.println("  精确键不得带 minMatches/allowEmpty（selector 命中数在装配期展开，check-dex 只告警）。")
    err.println("  退出码: 0 通过 / 1 校验失败 / 2 用法或 I/O 错误。")
}
