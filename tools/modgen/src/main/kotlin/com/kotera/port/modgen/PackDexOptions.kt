package com.kotera.port.modgen

import java.io.File
import java.io.PrintStream

/**
 * `pack-dex` 的 stderr 文案前缀；拒绝 / 用法错两条出口共用（与 [ERROR_PREFIX] 同形态，
 * 只是子命令名不同，便于作者一眼分清是哪条命令拒的）。
 */
internal const val PACK_DEX_ERROR_PREFIX = "pack-dex: "

/** 作者编译好的 `classes.dex`（必填、只给一次）：打进内层 zip 的根级条目。 */
internal const val OPTION_DEX = "--dex"

/** 包身份（必填、只给一次）：写进内层清单 `packageId`，形态与模块 `const val PACKAGE_ID` 同一闸。 */
internal const val OPTION_DEX_PACKAGE = "--package"

/** 作者版本号（必填、只给一次）：写进内层清单 `version`（[encodeInnerManifest] 的可选键）。 */
internal const val OPTION_DEX_VERSION = "--version"

/**
 * 作者声明的编译期 mod-api surface（可选、只给一次、0..[PACK_META_MAX_COMPILED_SURFACE]）：
 * 写进内层清单的可选 `apiVersion` 键（与 `pack-mod --surface` 同一个版本口径）。
 * 缺省 = 不写该键，内层清单字节与不带本参数逐字相同。
 */
internal const val OPTION_COMPILED_SURFACE = "--compiled-surface"

/** 作者声明 JSON（可选、只给一次）：与 --version 缺省值、--manifest-out / --pack-out 配合使用。 */
internal const val OPTION_DEX_DECLARATIONS = "--declarations"

/** 声明编译出的 manifest 单独落盘路径（可选、只给一次、必须配合 --declarations）。 */
internal const val OPTION_MANIFEST_OUT = "--manifest-out"

/** 一步出包的外层 zip（可选、只给一次、必须配合 --declarations）：根级 code.mod 与包名清单。 */
internal const val OPTION_PACK_OUT = "--pack-out"

/**
 * 声明生成相关的三个新选项。收成一个字段是为了不把 [PackDexOptions] 的构造参数堆过 detekt
 * 的构造器阈值，同时让「只校验 / 只落 manifest / 落整套包」三种用法在类型上就分得清。
 */
internal class PackDexDeclarationOptions(
    val declarations: File,
    val manifestOut: File?,
    val packOut: File?,
)

/**
 * [PackDexOptions] 的可选扩展面：编译期 surface 与声明生成选项同属「可以缺省、缺省即旧路径」
 * 的一组，打包成一个参数既守住构造器阈值，也让「旧路径逐字节不变」这条口径在类型上看得见。
 */
internal class PackDexOptionals(
    val compiledSurface: Int? = null,
    val declarationOptions: PackDexDeclarationOptions? = null,
)

/** 解析出的全部选项；路径相对当前工作目录，落盘前统一绝对化。 */
internal class PackDexOptions(
    val dex: File,
    val output: File,
    val packageId: String,
    val version: String,
    val entrypoint: String,
    val optionals: PackDexOptionals = PackDexOptionals(),
) {
    val compiledSurface: Int? get() = optionals.compiledSurface

    val declarationOptions: PackDexDeclarationOptions? get() = optionals.declarationOptions
}

/**
 * `pack-dex` 的命令行解析入口：拆选项 / 交 [PackDexOptionChecks] 过闸 / 组 [PackDexOptions]。
 *
 * 与 [PackOptionParser] 的差别只有一条：本子命令**没有模块目录位置参数**（它不读模块源码，
 * 只吃一枚现成的 `classes.dex`），所以出现位置参数一律按用法错拒，不静默忽略。
 *
 * ## 退出码口径（与 [PackMod] 对齐）
 *
 * - 缺选项 / 重复给 / 未知选项 / 形态非法 / `--dex` 路径不存在或不是普通文件：**用法错**（退出码 2）；
 * - `classes.dex` 是空文件、超导入端上限、成包后压缩比过闸、产出自证校验失败：**已拒绝**（退出码 1）。
 */
internal object PackDexOptionParser {

    /**
     * 解析失败（含用法错误）返回 null，已打印原因与用法；调用方按退出码 2 处理。
     *
     * 与 [PackOptionParser] 同口径：本命令的选项**全部带取值**，下一个实参以 `--` 开头即判
     * 「本选项缺取值」——不判就会把后面的选项静默吃成本选项取值。
     */
    fun parse(args: Array<String>, err: PrintStream): PackDexOptions? {
        val positional = mutableListOf<String>()
        val flags = mutableMapOf<String, MutableList<String>>()
        var failure: String? = null
        var index = 0
        while (index < args.size && failure == null) {
            val arg = args[index]
            val value = args.getOrNull(index + 1)
            when {
                !arg.startsWith(OPTION_VALUE_PREFIX) -> {
                    positional += arg
                    index += 1
                }
                value == null -> failure = "选项 `$arg` 缺少取值"
                value.startsWith(OPTION_VALUE_PREFIX) ->
                    failure = "选项 `$arg` 缺少取值（下一个实参是选项：$value）"
                else -> {
                    flags.getOrPut(arg) { mutableListOf() } += value
                    index += 2
                }
            }
        }
        val message = failure ?: PackDexOptionChecks.problem(positional, flags)
        return if (message == null) {
            buildOptions(flags)
        } else {
            err.println(PACK_DEX_ERROR_PREFIX + message)
            printPackDexUsage(err)
            null
        }
    }

    /** 全部闸都过了才构造：这里不做任何再校验，否则错误文案会走两条路。 */
    private fun buildOptions(flags: Map<String, List<String>>): PackDexOptions =
        PackDexOptions(
            dex = File(flags.getValue(OPTION_DEX).single()),
            output = File(flags.getValue(OPTION_OUT).single()),
            packageId = flags.getValue(OPTION_DEX_PACKAGE).single(),
            version = flags.getValue(OPTION_DEX_VERSION).single(),
            entrypoint = flags.getValue(OPTION_ENTRYPOINT).single(),
            optionals = PackDexOptionals(
                compiledSurface = flags[OPTION_COMPILED_SURFACE]?.single()?.toInt(),
                declarationOptions = declarationOptionsOf(flags),
            ),
        )

    /** 三个声明面选项打包成一个字段；三个都缺省时仍走逐字节相同的旧路径。 */
    private fun declarationOptionsOf(flags: Map<String, List<String>>): PackDexDeclarationOptions? {
        val declarations = flags[OPTION_DEX_DECLARATIONS]?.single() ?: return null
        return PackDexDeclarationOptions(
            declarations = File(declarations),
            manifestOut = flags[OPTION_MANIFEST_OUT]?.single()?.let { path -> File(path) },
            packOut = flags[OPTION_PACK_OUT]?.single()?.let { path -> File(path) },
        )
    }
}

/**
 * `pack-dex` 的判定链（与解析动作分开：判定全是纯函数，拆出来才不会把解析器堆成一坨）。
 *
 * 顺序即优先级：位置参数 → 未知选项 → 必填项 → 取值形态 → `--dex` 落盘形态。首个命中的原因
 * 即返回，后面不再判——一次只报一条，作者改完再跑能看到下一条。
 */
internal object PackDexOptionChecks {

    fun problem(positional: List<String>, flags: Map<String, List<String>>): String? {
        val positionalProblem = if (positional.isEmpty()) {
            null
        } else {
            "不接受位置参数（收到 `${positional.joinToString(" ")}`）"
        }
        return positionalProblem
            ?: unknownProblem(flags)
            ?: requiredProblem(flags)
            ?: shapeProblem(flags)
            ?: dexFileProblem(flags[OPTION_DEX]?.single())
            ?: declarationOptionProblem(flags)
    }

    private fun unknownProblem(flags: Map<String, List<String>>): String? {
        val known = setOf(
            OPTION_DEX, OPTION_DEX_PACKAGE, OPTION_DEX_VERSION,
            OPTION_ENTRYPOINT, OPTION_OUT, OPTION_COMPILED_SURFACE,
            OPTION_DEX_DECLARATIONS, OPTION_MANIFEST_OUT, OPTION_PACK_OUT,
        )
        val unknown = flags.keys.firstOrNull { it !in known }
        return if (unknown == null) null else "未知选项：$unknown"
    }

    /** 五个必填项各判「给没给 / 给几次」；文案里的取值占位符与用法行一致。 */
    private fun requiredProblem(flags: Map<String, List<String>>): String? {
        val required = listOf(
            OPTION_DEX to "<classes.dex>",
            OPTION_DEX_PACKAGE to "<packageId>",
            OPTION_DEX_VERSION to "<ver>",
            OPTION_ENTRYPOINT to "<fqn>",
            OPTION_OUT to "<输出.mod>",
        )
        return required.firstNotNullOfOrNull { (name, placeholder) ->
            when (flags[name]?.size) {
                null -> "`$name $placeholder` 必填"
                1 -> null
                else -> "`$name` 只能给一次"
            }
        }
    }

    /** 取值形态闸：三个身份/入口字段各用与运行期同源的形状判据，surface 用元数据上限。 */
    private fun shapeProblem(flags: Map<String, List<String>>): String? =
        packageIdProblem(flags.getValue(OPTION_DEX_PACKAGE).single())
            ?: versionProblem(flags.getValue(OPTION_DEX_VERSION).single())
            ?: entrypointProblem(flags.getValue(OPTION_ENTRYPOINT).single())
            ?: surfaceProblem(flags[OPTION_COMPILED_SURFACE]?.single())

    private fun packageIdProblem(value: String): String? =
        if (value.matches(PACKAGE_ID_SHAPE)) {
            null
        } else {
            "`$OPTION_DEX_PACKAGE` 取值「$value」形态非法（须匹配 [A-Za-z0-9][A-Za-z0-9._-]*）"
        }

    private fun versionProblem(value: String): String? =
        if (PackModMeta.versionAccepted(value)) {
            null
        } else {
            "`$OPTION_DEX_VERSION` 取值「$value」形态非法" +
                "（非空、≤ $PACK_META_MAX_VERSION_LENGTH 字符、不含控制字符）"
        }

    private fun entrypointProblem(value: String): String? =
        if (value.matches(CODE_ENTRYPOINT_SHAPE)) {
            null
        } else {
            "`$OPTION_ENTRYPOINT` 取值「$value」形态非法（须是 <小写包名>.<大写类名>）"
        }

    private fun surfaceProblem(value: String?): String? {
        if (value == null) return null
        return if (value.toIntOrNull()?.let { PackModMeta.compiledSurfaceAccepted(it) } == true) {
            null
        } else {
            "`$OPTION_COMPILED_SURFACE` 取值必须是 0..$PACK_META_MAX_COMPILED_SURFACE 的整数"
        }
    }

    /** `--dex` 必须是**已存在的普通文件**；空文件属内容面，由 [PackDex] 按「已拒绝」挡（退出码 1）。 */
    private fun dexFileProblem(value: String?): String? {
        val file = value?.let { File(it) } ?: return null
        return if (file.isFile) null else "`$OPTION_DEX <classes.dex>` 路径不存在或不是普通文件：${file.path}"
    }

    /**
     * 新增三个选项的用法闸：重复给 → 依赖关系 → 声明文件落地形态。
     * --manifest-out / --pack-out 必须配合 --declarations，单给按用法错拒。
     */
    private fun declarationOptionProblem(flags: Map<String, List<String>>): String? {
        val duplicated = listOf(OPTION_DEX_DECLARATIONS, OPTION_MANIFEST_OUT, OPTION_PACK_OUT)
            .firstOrNull { name -> (flags[name]?.size ?: 0) > 1 }
        val declarationsFile = flags[OPTION_DEX_DECLARATIONS]?.firstOrNull()?.let(::File)
        val orphan = listOf(OPTION_MANIFEST_OUT, OPTION_PACK_OUT)
            .firstOrNull { name -> flags.containsKey(name) }
        return when {
            duplicated != null -> "`$duplicated` 只能给一次"
            declarationsFile != null && !declarationsFile.isFile ->
                "`$OPTION_DEX_DECLARATIONS <声明.json>` 路径不存在或不是普通文件：" +
                    declarationsFile.path
            declarationsFile == null && orphan != null ->
                "`$orphan` 必须配合 `$OPTION_DEX_DECLARATIONS <声明.json>` 使用"
            else -> null
        }
    }
}

/** 选项前缀：与 [PackModOptions] 同一判据（取值以它开头即判「缺取值」）。 */
private const val OPTION_VALUE_PREFIX = "--"

/** CLI 用法文本（stderr 打印；退出码含义见 [PackDexOptionParser] 的 KDoc）。 */
internal fun printPackDexUsage(err: PrintStream) {
    err.println(
        "用法: modgen pack-dex --dex <classes.dex> --package <packageId> --version <ver> " +
            "--entrypoint <fqn> --out <输出.mod> [--compiled-surface <N>]",
    )
    err.println("  把作者编译好的 classes.dex 打成 code.mod（内层 zip：classes.dex + manifest.json），")
    err.println("  即 pack-mod --code 与导入端 ModImportCodeArtifacts 认的那一份内层包。")
    err.println("  输出确定：条目按名字典序、时间戳固定 1980-01-01、不写目录条目，同输入两次字节相同。")
    err.println("  --package / --entrypoint 形态与模块 PACKAGE_ID、装载期入口类同一闸；")
    err.println("  --compiled-surface <N> 写进内层清单可选 apiVersion 键（省缺 = 不写该键）。")
    err.println("  可选声明面（作者声明 JSON；只给 --declarations = 仅校验，不落盘）：")
    err.println("  --declarations <声明.json>  声明 packageId/version/displayName/author/description、")
    err.println("      requires/loadAfter/settings/hooks/interactionHooks/phases/jobs/globalDims/writeGrants，")
    err.println("      编译成标准 RT2MANIFEST 字节后立刻回读自证；packageId 与 --package 不一致即拒。")
    err.println("  --manifest-out <路径>  把编译出的 manifest 单独落盘（必须配合 --declarations）。")
    err.println("  --pack-out <zip>  外层确定性 zip：根级 code.mod + <packageId>.manifest（必须配合 --declarations）。")
    err.println("  产出后会用导入端同一套校验器（PackModCode）自证一遍；过不了就删掉产物并拒绝。")
    err.println("  退出码: 0 成功 / 1 已拒绝（空 dex、超上限、压缩比过闸、自证失败）/ 2 用法或 I/O 错误。")
}
