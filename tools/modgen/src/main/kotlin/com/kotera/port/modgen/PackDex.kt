package com.kotera.port.modgen

import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files

/**
 * modgen pack-dex：把作者编译好的 classes.dex 打成一枚**内层代码包**（.mod）。
 *
 * ## 为什么要有这条子命令
 *
 * 代码 Mod 的闭环断在最后一米：作者手上只有 classes.dex，而 pack-mod --code 要的是
 * 「含 classes.dex + manifest.json 的 zip」、导入端 ModImportCodeArtifacts 认的也是这一份
 * 内层包。此前这两件得作者自己拿 zip 工具手工拼，清单键序/转义/条目名任何一处写错都会在装载期
 * 被当成坏包跳过，且报错点离作者的操作很远。本命令只做这一件事：**用自己的编码器与确定性 zip
 * 写出同一份内层包，并在落盘后立刻用导入端的校验器自证一遍**。
 *
 * ## 复用面（不造第二套）
 *
 * - 清单：[encodeInnerManifest]（键序/转义/可选键的唯一实现）；
 * - zip：[PackModZip.build]（固定 1980-01-01 时间戳、条目名字典序、不写目录条目）；
 * - 校验：[PackModCode.problemOf]（导入端那一整套判据，含身份比对与内层清单上限）。
 *
 * ## 退出码
 *
 * 0 出包；1 已拒绝（空 dex / 超上限 / 压缩比过闸 / 自证失败）；2 用法或 I/O 错误。
 * 用法层判定全在 [PackDexOptionParser]；本对象只判内容并落盘。
 */
internal object PackDex {

    /** 内层 zip 里作者编译产物的条目名（与 [PackModCode] / 导入端同值）。 */
    private const val CLASSES_DEX_ENTRY = "classes.dex"

    /** 外层一步出包里内层代码包的条目名（根级，与导入端认的外层布局同值）。 */
    private const val CODE_MOD_ENTRY = "code.mod"

    /** 外层一步出包里 manifest 的条目名后缀（全名 = <packageId>.manifest）。 */
    private const val MANIFEST_SUFFIX = ".manifest"

    private const val EXIT_OK = 0

    private const val EXIT_REFUSED = 1

    private const val EXIT_USAGE = 2

    /**
     * CLI 入口：[PackDexOptionParser] 过闸 → [emit] 落盘并自证。
     *
     * 用法错已由解析器打印用法并返回 null；这里只兜写盘期的 I/O 与再校验异常，统一按退出码 2。
     */
    fun runCli(args: Array<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
        val options = PackDexOptionParser.parse(args, err) ?: return EXIT_USAGE
        return try {
            emit(options, out, err)
        } catch (error: IllegalArgumentException) {
            err.println(PACK_DEX_ERROR_PREFIX + "参数不合法：" + error.message)
            EXIT_USAGE
        } catch (error: IOException) {
            err.println(PACK_DEX_ERROR_PREFIX + "写盘失败：" + error.message)
            EXIT_USAGE
        }
    }

    /** 内容判据 → 成包 → 落盘 → 用导入端校验器自证；任一步不过都按「已拒绝」出口（不产出坏包）。 */
    private fun emit(options: PackDexOptions, out: PrintStream, err: PrintStream): Int {
        val dexBytes = options.dex.readBytes()
        val generated = generatedOf(options, dexBytes)
        val contentRefusal = contentProblem(dexBytes.size.toLong())
        val build = PackModZip.build(emptyList(), generated)
        return when {
            contentRefusal != null -> refuse(err, contentRefusal)
            build.unsafe.isNotEmpty() -> refuse(err, gateRefusal(build.unsafe))
            options.declarationOptions == null ->
                seal(DexBuild(options, dexBytes.size.toLong(), generated), build.bytes, out, err)
            else -> sealWithDeclarations(
                DexBuild(options, dexBytes.size.toLong(), generated),
                build.bytes,
                out,
                err,
            )
        }
    }

    /** 落盘 + 自证：写出的 .mod 立刻拿导入端校验器过一遍，不过就删掉半成品再拒绝。 */
    private fun seal(built: DexBuild, bytes: ByteArray, out: PrintStream, err: PrintStream): Int {
        val outputPath = built.options.output.toPath()
        val result = PackModZip.write(outputPath, bytes)
        val problem = PackModCode.problemOf(built.options.output, built.options.packageId, built.options.entrypoint)
        if (problem != null) {
            Files.deleteIfExists(outputPath)
            return refuse(err, "产出自证校验失败（本工具写出的 .mod 过不了导入端判据）：" + problem)
        }
        printSummary(built, result, out)
        return EXIT_OK
    }

    /**
     * 带 --declarations 的落盘：先把声明编译成标准清单（内容级拒绝在这里翻成「已拒绝」），
     * 再走 [sealThenWrite]——在内存里把外层包也建好并过闸，然后才写 .mod 并自证，
     * 最后写 manifest / pack。任何拒绝都发生在第一次落盘之前，packageId 不一致时不留半成品。
     */
    private fun sealWithDeclarations(
        built: DexBuild,
        innerBytes: ByteArray,
        out: PrintStream,
        err: PrintStream,
    ): Int =
        try {
            sealThenWrite(built, innerBytes, PackDexDeclarations.build(built.options), out, err)
        } catch (error: PackDexDeclarationException) {
            refuse(err, "声明生成失败：" + (error.message ?: "声明不合法"))
        }

    /**
     * 外层一步出包（根级 code.mod 与包名清单）→ 压缩比闸 → 写 .mod 并自证 → 最后写
     * --manifest-out / --pack-out。任何一步拒绝都不产出半成品。
     */
    private fun sealThenWrite(
        built: DexBuild,
        innerBytes: ByteArray,
        manifest: PackedManifest,
        out: PrintStream,
        err: PrintStream,
    ): Int {
        val options = built.options
        val outer = PackModZip.build(
            emptyList(),
            listOf(
                GeneratedEntry(CODE_MOD_ENTRY, innerBytes),
                GeneratedEntry(options.packageId + MANIFEST_SUFFIX, manifest.bytes),
            ),
        )
        val refusal = if (outer.unsafe.isEmpty()) {
            seal(built, innerBytes, out, err)
        } else {
            refuse(err, gateRefusal(outer.unsafe))
        }
        if (refusal == EXIT_OK) {
            val declarationOptions = options.declarationOptions
            declarationOptions?.manifestOut?.let { file ->
                val written = PackModZip.write(file.toPath(), manifest.bytes)
                out.println("pack-dex: manifest " + written.output + " sha256 " + written.sha256Hex)
            }
            declarationOptions?.packOut?.let { file ->
                val written = PackModZip.write(file.toPath(), outer.bytes)
                out.println("pack-dex: pack " + written.output + " sha256 " + written.sha256Hex)
            }
            if (declarationOptions != null &&
                declarationOptions.manifestOut == null &&
                declarationOptions.packOut == null
            ) {
                out.println("pack-dex: declarations 校验通过（未指定 --manifest-out / --pack-out，未落盘）")
            }
            return EXIT_OK
        }
        return refusal
    }

    /** 两条目：classes.dex 原字节 + 规范化内层清单（键序/转义由 [encodeInnerManifest] 唯一决定）。 */
    private fun generatedOf(options: PackDexOptions, dexBytes: ByteArray): List<GeneratedEntry> {
        val manifest = encodeInnerManifest(
            packageId = options.packageId,
            entrypoint = options.entrypoint,
            version = options.version,
            apiVersion = options.compiledSurface,
        )
        return listOf(
            GeneratedEntry(CLASSES_DEX_ENTRY, dexBytes),
            GeneratedEntry(INNER_MANIFEST_ENTRY, manifest.toByteArray(Charsets.UTF_8)),
        )
    }

    /** 内容闸：空 dex（装不进引擎）与超导入端上限（导入端会整包拒收）两条。 */
    private fun contentProblem(dexBytes: Long): String? = when {
        dexBytes == 0L -> "classes.dex 是空文件（导入端要求非空编译产物）"
        dexBytes > MAX_CODE_MOD_BYTES ->
            "classes.dex 有 " + dexBytes + " 字节，超过导入端上限 " + MAX_CODE_MOD_BYTES + " 字节"
        else -> null
    }

    /** 成包后的压缩比闸（[PackLimits.ratioUnsafe]）；形态与 [PackMod] 的两处 unsafe 出口一致。 */
    private fun gateRefusal(unsafe: List<PackUnsafe>): String =
        "成包后的压缩比过不了导入端闸（疑似压缩炸弹），拒绝打包：" +
            unsafe.joinToString("\n") { "  - " + it.name + "：" + it.reason + "；建议" + it.hint }

    /** 摘要格式与 pack-mod 同形：条目数 / 身份 / 输出 / sha256（后两项供两次打包对拍）。 */
    private fun printSummary(built: DexBuild, result: PackedZip, out: PrintStream) {
        val manifestBytes = built.generated.last().bytes.size
        val entries = "pack-dex: 条目 " + built.generated.size + "（classes.dex " + built.dexBytes +
            " 字节 / manifest.json " + manifestBytes + " 字节）"
        val identity = "pack-dex: packageId=" + built.options.packageId + " version=" + built.options.version +
            " entrypoint=" + built.options.entrypoint
        out.println(entries)
        out.println(identity)
        out.println("pack-dex: 输出 " + result.output)
        out.println("pack-dex: sha256 " + result.sha256Hex)
    }

    /** 统一拒绝出口：stderr 打原因，退出码 1。 */
    private fun refuse(err: PrintStream, reason: String): Int {
        err.println(PACK_DEX_ERROR_PREFIX + "拒绝打包：" + reason)
        return EXIT_REFUSED
    }
}

/** 已通过内容闸的成包输入（压 [seal] / [PackDex.printSummary] 的形参个数）。 */
private class DexBuild(val options: PackDexOptions, val dexBytes: Long, val generated: List<GeneratedEntry>)
