package com.kotera.port.vmdbg

import com.kotera.port.core.patch.ManifestCodec
import com.kotera.port.core.patch.ModuleDescriptor
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * `modlist <gameRoot>`：只读的**按包声明清单**命令（framework 审查清单 C1 的清单型缺口清偿）。
 *
 * 与 [CmdModDiag] 的分工：`moddiag` 消费**运行期**诊断导出（失败归因摘要），本命令消费
 * **盘上** `mods/rt2` 目录里的 manifest 快照（静态声明面）。两者拼成作者排错的两面：
 * 「装了哪些包、各自声明了什么」+「跑起来哪些失败了、为什么」。
 *
 * 输入 = 游戏根（读 `<gameRoot>/mods/rt2` 下的 `.manifest` 文件，解码走生产同一个
 * [ManifestCodec.decode]，不另写解析，工具面与引擎面不漂移）。
 *
 * 输出：三行头（`source=` / `packages=` / `failed=`），随后逐包一块，行前缀统一 `mod.decl.`
 * （逐域行的具体形状见 [modListEmitPackage] 一族）：
 *
 * - `mod.decl.pkg package=<P> version=<V> name=<N> author=<A> minApi=<n>`
 * - `mod.decl.count package=<P> requires=.. hooks=.. interactionHooks=.. phases=.. jobs=..
 *   jobTemplates=.. globalDims=.. privateDims=.. entityRefs=.. archetypes=.. schemas=..
 *   relationships=.. settings=.. charaRoutes=.. grants=.. macros=.. overrides=.. csvPatches=..`
 * - 明细行：`mod.decl.hook` / `.interaction-hook` / `.phase` / `.job` / `.job-template` /
 *   `.global-dim` / `.private-dim` / `.entity-ref` / `.archetype` / `.schema` / `.relationship` /
 *   `.setting` / `.chara-route` / `.grant` / `.macro` / `.override` / `.csv-patch` /
 *   `.requires` / `.load-after` / `.external-call`
 * - 解码失败的文件：`mod.decl.error file=<名> message=<一行错误>`（不中断其余包）。
 *
 * 只读铁律：只列目录、读 manifest 字节、解码；不装配会话、不读 --erbc / --game、不写任何
 * 文件、不碰 VM 执行路径。坏路径 / 目录不存在折 [CliError]（退出码 1 + 清晰中文错误）。
 *
 * 函数数纪律：输出族（emit 一组）住在同包的 [modListEmitPackage] 系列（顶层 internal /
 * private），本 object 只留守卫与 I/O —— object 内函数数贴 detekt 阈值时的既有手法。
 */
object CmdModList {

    /** manifest 载体扩展名（与 app 侧 `ModRuntimeAssembly.MANIFEST_EXTENSION` 同值，工具面自持常量）。 */
    private const val MANIFEST_SUFFIX: String = ".manifest"

    fun run(a: Args, out: PrintStream): Int {
        val rt2 = rt2DirOf(rootArgOf(a))
        val files = manifestFilesOf(rt2)
        val decoded = files.map { file -> file to decodeOrNull(file, out) }
        val descriptors = decoded.mapNotNull { it.second }.sortedBy { it.packageId }
        out.println("source=$rt2")
        out.println("packages=${descriptors.size}")
        out.println("failed=${files.size - descriptors.size}")
        for (d in descriptors) modListEmitPackage(out, d)
        return 0
    }

    /** 位置参数 → 游戏根；缺失 / 非法路径都折用法错误（cli 面统一口径）。 */
    private fun rootArgOf(a: Args): Path {
        val raw = a.positional.getOrNull(1)
            ?: throw CliError("用法: modlist <gameRoot>（读 <gameRoot>/mods/rt2 下的 manifest）")
        return try {
            Path.of(raw)
        } catch (e: InvalidPathException) {
            throw CliError("非法目录路径: $raw", e)
        }
    }

    /** 游戏根 → 岗位目录：`<gameRoot>/mods/rt2`，不存在即用法错误（只读命令不现造目录）。 */
    private fun rt2DirOf(root: Path): Path {
        val rt2 = root.resolve("mods").resolve("rt2")
        if (!Files.isDirectory(rt2)) throw CliError("mods/rt2 目录不存在: $rt2")
        return rt2
    }

    /** 目录内全部 `.manifest` 文件（文件名序，确定性输出）；列目录失败折 [CliError]。 */
    private fun manifestFilesOf(rt2: Path): List<Path> = try {
        Files.list(rt2).use { stream ->
            stream.filter { p ->
                Files.isRegularFile(p) && p.fileName.toString().endsWith(MANIFEST_SUFFIX)
            }.sorted().toList()
        }
    } catch (e: java.io.IOException) {
        throw CliError("列目录失败: $rt2（${e.message ?: e.javaClass.simpleName}）", e)
    }

    /**
     * 解码单件；失败只上屏一行 `mod.decl.error` 并返回 null（坏包不拖垮其余包）。
     *
     * 三类失败面逐类接住：读盘 [java.io.IOException]、字节不合法
     * [com.kotera.port.core.patch.ManifestFormatException]（含其父类
     * [IllegalArgumentException] = 构造期 require）、以及编码器对超界字节的其它
     * [IllegalStateException] 形态；不接 [Throwable]（Error 照平台惯例上抛）。
     */
    private fun decodeOrNull(file: Path, out: PrintStream): ModuleDescriptor? = try {
        ManifestCodec.decode(Files.readAllBytes(file))
    } catch (e: java.io.IOException) {
        emitError(out, file, e)
        null
    } catch (e: IllegalArgumentException) {
        emitError(out, file, e)
        null
    } catch (e: IllegalStateException) {
        emitError(out, file, e)
        null
    }

    /** 坏包的一行归因（换行压平、超长截断；只上屏不抛）。 */
    private fun emitError(out: PrintStream, file: Path, e: Exception) {
        val reason = modListOneLine(e.message ?: e.javaClass.simpleName)
        out.println("mod.decl.error file=${file.fileName} message=$reason")
    }
}
