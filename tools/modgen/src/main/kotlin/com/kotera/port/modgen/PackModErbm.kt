package com.kotera.port.modgen

import com.kotera.port.core.mod.ErbModuleContainer
import com.kotera.port.core.mod.ErbResourceInput
import com.kotera.port.erbcc.compile.ErbModuleCompiler
import com.kotera.port.modapi.SettingDecl
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files

/** --with-erbm 的两种结局：已备好（编译产物态包）或拒绝（理由点名判据，退出码 1）。 */
internal sealed interface ErbmArtifact {

    /**
     * 编译产物条目（.erbm + .manifest）与**剔源后的收集计划**。
     *
     * 剔源是成品包形态的硬要求：zip 里只要还有 .ERB 源，导入端就按源态处理（ModFinC3PackagedImport
     * 的两套识别判据互斥），本波新写的 manifest 会被静默忽略。只针对被剔条目的 unsafe 项一并摘掉。
     */
    class Ready(val plan: PackPlan, val generated: List<GeneratedEntry>) : ErbmArtifact

    /** 拒绝理由（身份/版本缺失、没有 .ERB 源、零基线编译失败）；由 [PackMod] 走 refuse 出口。 */
    class Refused(val reason: String) : ErbmArtifact
}

/** --with-erbm 需要从包声明里拿到的东西（打包器已经扫过一遍，这里只做取值）。 */
internal class ErbmInput(val packageId: String?, val version: String?, val minApi: Int)

/** .ERB 源判定结果：可编译的文件表，或拒绝理由。 */
internal sealed interface ErbSource {

    class Ready(val packageId: String, val version: String, val files: List<PackEntry>) : ErbSource

    class Refused(val reason: String) : ErbSource
}

/**
 * modgen pack-mod --with-erbm：把模块里的 .ERB 源编成零基线 .erbm，并配一份钉了 artifact-sha256 的
 * <packageId>.manifest，作为 zip 根级两条目随包写出。
 *
 * ## 与成品包合同的对应（100% 对齐，不自造格式）
 *
 * 复刻 DemoModuleBuild 的两件套路径：ErbModuleCompiler 编译（allowSuperCalls = true 是 Mod 包唯一档位）
 * ⇒ ErbModuleContainer.encode 得 .erbm 字节 ⇒ sha256 ⇒ ManifestSource(artifactSha256 = sha) ⇒
 * ManifestBuild.build 得 .manifest。文件名惯例同样是 packageId + 扩展名。因此包内自带的两件与
 * DemoModuleBuild 写进 assets-samples/mods/rt2 的资产**同源同格式**；导入端 ModFinC3PackagedImport 的身份闸
 * （manifest 解得开 / .erbm 解得开 / 两边 packageId 相等 / artifact-sha256 与 .erbm 实际摘要相符）逐条成立。
 *
 * ## 为什么 .ERB 源不进包
 *
 * 成品包 = 编译产物态；源态 = 作者包（pack-mod 的默认产物，走导入端编译链）。两者识别判据互斥，
 * 混在一起会被导入端按源态处理：作者拿到的「成品包」实际又走了一遍编译链，本波新增的 manifest
 * （含 settings/artifact-sha256）被静默忽略。故 --with-erbm 一律剔源，并在摘要里点名剔了几条。
 *
 * ## 内嵌资源段（EMBED v2 产线接线）
 *
 * `.erbm` 经 [ErbModuleContainer.encode] 的资源项重载写 v2 资源段：实参来自收集计划的
 * `<packageId>.assets/` 条目（[resourceInputsOf]，产线恒 stored）。zip 里的资源条目**保留**
 * （既有钉：资源条目不许被剔源带掉）—— 导入端照旧落盘 `.assets`，运行期资源面按
 * `ModResourceStore.apiFor` 的既有路由段优先，磁盘副本是 detach / 回滚的回落源。
 * 无资源项 = 不写段 = 产物字节与接线前逐字相同（对拍钉在 PackModWithErbmTest 与
 * core-vm 容器测试）。格式权威 = specs 下的 erbm-format 规约 §2.3/§5。
 *
 * ## 边缘
 *
 * - 只有 .ERH、没有 .ERB ⇒ 拒绝（没有可编的函数）；
 * - 某个 .ERB 里一行 @ 函数头都没有 ⇒ 该文件跳过并 WARN（常见于纯注释/占位文件），全部跳过 ⇒ 拒绝；
 * - 零基线编译档是**最小 ERB 前端**（宏 / #DIM 声明事务 / CSV-ERH 预扫尚未落地，见 ErbModuleCompiler 的 KDoc）：
 *   吃不下时以编译期的 IllegalArgumentException 原文拒绝，不产出半个包。
 */
internal object PackModErbm {

    /** 编译产物扩展名（与 DemoModuleBuild.erbmFileName 同源口径）。 */
    private const val ERBM_EXTENSION = ".erbm"

    /** 非 UTF-8 源文件的回退编码：ERB 语料惯例是 CP932（Shift-JIS 超集，与 erbcc 产线同口径）。 */
    private const val FALLBACK_CHARSET = "windows-31j"

    /**
     * 判定 + 编译 + 清单生成；不写盘（由 [PackMod.emitPackage] 统一成包，压缩比闸只有成包后才知道）。
     *
     * @param sources 已扫描的 Kotlin 声明源（只为抽 settings 段，见 [PackErbmSettings]）
     * @param plan 既有收集计划（源 + 资源），本对象只剔除源条目
     */
    fun artifactsOf(
        sources: List<SourceFile>,
        plan: PackPlan,
        input: ErbmInput,
        out: PrintStream,
    ): ErbmArtifact {
        // minApi 只能进 kotera-pack.json：清单编码面（ManifestSource）当前没有这个字段，不猜写。
        if (input.minApi > 0) out.println(
            "pack-mod: WARN --min-api " + input.minApi +
                " 只写进 kotera-pack.json（清单编码面当前没有 minApi 字段）",
        )
        return when (val source = PackModErbmSource.sourceOf(plan, input)) {
            is ErbSource.Ready -> build(sources, plan, source, out)
            is ErbSource.Refused -> ErbmArtifact.Refused(source.reason)
        }
    }

    /** 编译相位：失败即拒绝（带编译器原文），成功才往下算摘要与清单。 */
    private fun build(
        sources: List<SourceFile>,
        plan: PackPlan,
        source: ErbSource.Ready,
        out: PrintStream,
    ): ErbmArtifact {
        // EMBED v2 产线接线：包资源项（<packageId>.assets/ 收集面）随 .erbm 写进内嵌资源段。
        val resourceInputs = resourceInputsOf(source.packageId, plan)
        return when (val compiled = compileOrRefuse(source.packageId, source.files, resourceInputs, out)) {
            is CompileResult.Failed -> ErbmArtifact.Refused(compiled.reason)
            is CompileResult.Ready -> readyArtifact(sources, plan, source, resourceInputs, compiled.bytes, out)
        }
    }

    /** 两件套 + 摘要：.erbm 已编译好，这里钉摘要、出清单、算剔源计划。 */
    private fun readyArtifact(
        sources: List<SourceFile>,
        plan: PackPlan,
        source: ErbSource.Ready,
        resourceInputs: List<ErbResourceInput>,
        bytes: ByteArray,
        out: PrintStream,
    ): ErbmArtifact {
        val sha = sha256Hex(bytes)
        val settings = PackErbmSettings.extract(sources, out)
        val manifest = manifestOf(source, settings, sha)
        val generated = listOf(
            GeneratedEntry(source.packageId + ERBM_EXTENSION, bytes),
            GeneratedEntry(source.packageId + BuiltinManifestBuild.MANIFEST_EXTENSION, manifest),
        )
        summaryOf(source.packageId, bytes.size, manifest.size, sha, plan).forEach { out.println(it) }
        if (resourceInputs.isNotEmpty()) out.println(EMBED_SUMMARY.format(resourceInputs.size, source.packageId))
        return ErbmArtifact.Ready(stripSources(plan), generated)
    }

    /**
     * 包资源项 → 内嵌资源段实参（EMBED v2 产线接线的唯一映射点）：收集计划里
     * `<packageId>.assets/` 前缀的条目，zip 内相对名剥前缀 = 资源名，文件字节 = 明文。
     * 只收**导入端合同收得下**的条目（[PackModZip.resourceUnsafeReason] 为 null）：unsafe 条目
     * 保持既有收集闸的拒绝路径（消息与顺序都不变），不在这里抢先改判。产线恒 stored
     * （deflate = false）：与 modgen 既有单文件/总量闸同一口径（明文 = 落盘），字节确定性同源。
     */
    private fun resourceInputsOf(packageId: String, plan: PackPlan): List<ErbResourceInput> {
        val prefix = packageId + ModResourceLimits.ASSET_DIR_SUFFIX + "/"
        return plan.entries
            .filter { entry -> entry.name.startsWith(prefix) && PackModZip.resourceUnsafeReason(entry.name) == null }
            .map { entry ->
                ErbResourceInput(
                    name = entry.name.removePrefix(prefix),
                    bytes = Files.readAllBytes(entry.path),
                )
            }
    }

    /** 编译 / 编码相位：失败即拒绝（带原文），成功才往下算摘要与清单。 */
    private fun compileOrRefuse(
        packageId: String,
        erbFiles: List<PackEntry>,
        resourceInputs: List<ErbResourceInput>,
        out: PrintStream,
    ): CompileResult {
        val module = try {
            ErbModuleCompiler.compile(moduleSpecOf(packageId, erbFiles, out))
        } catch (error: IllegalArgumentException) {
            return CompileResult.Failed("零基线编译失败（" + error.message + "）")
        }
        // 编码相位（含资源段打包闸）：名字/条数/单条/总量四类闸在 encode 期即拒（D5 双向），
        // 拒绝文案点名实际值 vs 上限；check-mod 的资源阈值闸在前，这里只是纵深防御的第二侧。
        return try {
            CompileResult.Ready(
                ErbModuleContainer.encode(module, allowSuperCalls = true, resourceInputs = resourceInputs),
            )
        } catch (error: IllegalArgumentException) {
            CompileResult.Failed("成品包编码失败（" + error.message + "）")
        }
    }

    /** 多文件合一个 ModuleSpec：函数表按文件序拼接，函数名去重交给 ErbModuleCompiler.compile 判。 */
    private fun moduleSpecOf(
        packageId: String,
        files: List<PackEntry>,
        out: PrintStream,
    ): ErbModuleCompiler.ModuleSpec {
        val functions = mutableListOf<ErbModuleCompiler.FunctionSpec>()
        val contributing = mutableListOf<String>()
        var skipped = 0
        for (entry in files) {
            val lines = readLines(entry, out)
            if (lines.none { it.trimStart().startsWith("@") }) {
                skipped += 1
                continue
            }
            functions += ErbModuleCompiler.specFromErb(packageId, entry.name, lines).functions
            contributing += entry.name
        }
        if (skipped > 0) out.println(SKIP_WARN.format(skipped))
        require(functions.isNotEmpty()) { "所有 .ERB 文件都不含 @ 函数头，编不出零基线模块" }
        return ErbModuleCompiler.ModuleSpec(packageId, contributing.joinToString(","), functions)
    }

    /** 读源文件并按 ERB 惯例解码：先严格 UTF-8，非 UTF-8 回落 CP932（与 erbcc 编码探测同口径）。 */
    private fun readLines(entry: PackEntry, out: PrintStream): List<String> =
        decode(Files.readAllBytes(entry.path), entry, out).split("\n").map { it.removeSuffix("\r") }

    /** 严格 UTF-8 解不开 ⇒ 打一条 WARN（点名文件与原因）再按 CP932 解，不静默换编码。 */
    private fun decode(bytes: ByteArray, entry: PackEntry, out: PrintStream): String =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (error: CharacterCodingException) {
            out.println(FALLBACK_WARN.format(entry.name, error.message))
            Charset.forName(FALLBACK_CHARSET).decode(ByteBuffer.wrap(bytes)).toString()
        }

    /** <pkg>.manifest 的唯一生产者：复用 ManifestBuild（不自造清单编码），artifact-sha256 在这里钉死。 */
    private fun manifestOf(source: ErbSource.Ready, settings: List<SettingDecl>, sha: String): ByteArray {
        val input = ManifestSource(
            packageId = source.packageId,
            version = source.version,
            artifactSha256 = sha,
            settings = settings,
        )
        return ManifestBuild.build(input)
    }

    /** 剔源：条目只剩资源与其他生成物；只针对被剔条目的 unsafe 项一并摘掉。 */
    private fun stripSources(plan: PackPlan): PackPlan {
        val kept = plan.entries.filterNot { PackModErbmSource.isSourceName(it.name) }
        val dropped = plan.entries.map { it.name }.toSet() - kept.map { it.name }.toSet()
        return PackPlan(kept, 0, plan.resourceCount, plan.skipped, plan.unsafe.filterNot { it.name in dropped })
    }

    /** 摘要三行（打印交给调用方，便于与控制台流解耦）。 */
    private fun summaryOf(
        packageId: String,
        erbmBytes: Int,
        manifestBytes: Int,
        sha: String,
        plan: PackPlan,
    ): List<String> {
        val erbmLine = "pack-mod: 编译产物 " + packageId + ERBM_EXTENSION +
            "（" + erbmBytes + " 字节，packageId=" + packageId + "）"
        val manifestLine = "pack-mod: 随包清单 " + packageId + BuiltinManifestBuild.MANIFEST_EXTENSION +
            "（" + manifestBytes + " 字节，artifact-sha256=" + sha + "）"
        val stripLine = "pack-mod: 成品包剔源 " + plan.entries.count { PackModErbmSource.isSourceName(it.name) } +
            " 条（.ERB/.ERH 源不进编译产物态包）"
        return listOf(erbmLine, manifestLine, stripLine)
    }

    private const val SKIP_WARN = "pack-mod: WARN 跳过 %d 个不含 @ 函数头的 .ERB（占位/纯注释文件）"

    private const val FALLBACK_WARN = "pack-mod: WARN %s 不是 UTF-8，按 CP932 读回（%s）"

    /** 内嵌资源段摘要行（只在真的带了资源项时出；无资源包不打印，stdout 也逐字不变）。 */
    private const val EMBED_SUMMARY =
        "pack-mod: 内嵌资源 %d 条进 %s.erbm 资源段（stored 直存；zip 资源条目保留，运行期路由段优先）"
}

/** 编译相位的结果：要么字节，要么拒绝理由（不抛，交给 CLI 统一出口）。 */
private sealed interface CompileResult {

    class Ready(val bytes: ByteArray) : CompileResult

    class Failed(val reason: String) : CompileResult
}

/**
 * --with-erbm 的源判定：身份/版本是否可落盘、包里有没有可编的 .ERB。
 *
 * 拆成独立对象只是为了让「判定」与「编译 + 出清单」各自短到能读；两边共用同一套扩展名口径。
 */
internal object PackModErbmSource {

    private const val ERB_EXTENSION = ".ERB"

    private const val ERH_EXTENSION = ".ERH"

    /** 判定：可编译的 .ERB 文件表，或拒绝理由。 */
    fun sourceOf(plan: PackPlan, input: ErbmInput): ErbSource {
        val packageId = input.packageId
        val version = input.version
        val files = plan.entries.filter { isSourceName(it.name) && hasExtension(it.name, ERB_EXTENSION) }
        return when {
            packageId == null -> ErbSource.Refused(NO_PACKAGE_ID)
            version == null || !PackModMeta.versionAccepted(version) -> ErbSource.Refused(NO_VERSION)
            files.isEmpty() -> ErbSource.Refused(NO_ERB_SOURCE)
            else -> ErbSource.Ready(packageId, version, files)
        }
    }

    /** .ERB/.ERH 源条目（剔源与收集两侧共用这一个判据）。 */
    fun isSourceName(name: String): Boolean =
        hasExtension(name, ERB_EXTENSION) || hasExtension(name, ERH_EXTENSION)

    /** 扩展名判定：大小写不敏感、主名必须非空（与 PackModZip / ModStore 同口径）。 */
    private fun hasExtension(name: String, extension: String): Boolean {
        val start = name.length - extension.length
        return start > 0 && name.regionMatches(start, extension, 0, extension.length, ignoreCase = true)
    }

    private const val NO_PACKAGE_ID =
        "--with-erbm 需要模块声明 const val PACKAGE_ID（成品包身份取自它，不能靠文件名猜）"

    private const val NO_VERSION =
        "--with-erbm 需要可落盘的模块版本号（@ModCarrier 的 version 须非空、≤32 字符、不含控制字符）"

    private const val NO_ERB_SOURCE =
        "--with-erbm 需要模块里有 .ERB 源（本包只有代码或资源，编不出零基线 .erbm；只要资源态请去掉 --with-erbm）"
}
