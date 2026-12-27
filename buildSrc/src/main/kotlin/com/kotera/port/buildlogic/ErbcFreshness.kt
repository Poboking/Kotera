package com.kotera.port.buildlogic

import com.kotera.port.freshness.FreshExpectation
import com.kotera.port.freshness.FreshJudgment
import com.kotera.port.freshness.judge
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.gradle.api.GradleException
import org.gradle.api.logging.Logger

/**
 * 随包清单（erbc.v1/manifest.txt）认识的格式版本，与 erbcc 的 ErbcArtifacts.MANIFEST_FORMAT 同值：
 * buildSrc（与 app 的 buildscript classpath）上没有 erbcc 的编译产物（配置期也拿不到那个对象），
 * 所以写真值；改格式要两边一起改（CMP-74）。
 *
 * - 缺 manifest-format 行 = 旧格式 v1（artifacts 1 只登记 program.erbc）；
 * - 大于本值 = 打包脚本还不认识的未来格式，拒绝，而不是猜字段。
 */
const val KOTERA_MANIFEST_FORMAT = 2

/**
 * 当前 erbcc 版本的单源 = `core-vm/.../Version.kt` 的 `const val VERSION`。
 *
 * 为什么读源码而不是复用某个常量：buildSrc（与 app 的 buildscript classpath）上没有
 * core-vm 的编译产物（配置期也拿不到 `com.kotera.port.core.Version` 这个对象），
 * 而再手写一遍版本串必然漂移。这个文件是 `Version` 的唯一落点
 * （`Version.NAME` 在下一行，正则只认 `VERSION`）。
 */
fun expectedErbccVersion(repoRoot: File): String {
    val src = File(repoRoot, "core-vm/src/main/kotlin/com/kotera/port/core/Version.kt")
    if (!src.isFile) {
        throw GradleException("找不到版本单源 ${src}：CMP-66 的 version 对账没有判据")
    }
    val m = Regex("""\bVERSION\s*:\s*String\s*=\s*"([^"]+)"""").find(src.readText())
    return m?.groupValues?.get(1)
        ?: throw GradleException("无法从 ${src} 解析 Version.VERSION（CMP-66 的 version 对账没有判据）")
}

/** 文件 SHA-256 小写十六进制（流式，328 MB 的 program.erbc 不整份进堆）。 */
fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    RandomAccessFile(file, "r").use { input ->
        val buffer = ByteArray(1 shl 20)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** 摘要字节 → 小写十六进制（staging 清单 / package.report 的唯一写法）。 */
fun ByteArray.hexLower(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

/**
 * 编译器源码根集合（相对仓库根），与 erbcc 的 `ErbcCompilerDigest.SOURCE_ROOTS_REL` 同值同序：
 * core-vm 主源集 + erbcc 驱动两棵整树。缺一根 = 判据缺一角，[compilerDigestOf] 直接抛
 * [GradleException]，不许静默降级成单根继续算。
 */
private val COMPILER_SOURCE_ROOTS = listOf("core-vm/src/main/kotlin", "tools/erbcc/src/main/kotlin")

/**
 * M7 生产编译器指纹的 Rust 腿：与 `digest.rs::production_compiler_digest`、
 * `devtools/erbc_freshness_probe.py::compiler_digest` 同口径 —— 三棵 Kotlin 树之外，
 * 把 `tools/erbcc-rs/src/**/*.rs` 与三件构建输入一起纳入同一帧摘要。
 * 切到 Rust 前端后只改 `.rs` 必须让指纹变化，否则新鲜度闸会把旧字节码误判成新鲜。
 */
private val RUST_COMPILER_SOURCE_ROOT = "tools/erbcc-rs/src"

private val RUST_COMPILER_BUILD_INPUTS = listOf(
    "tools/erbcc-rs/Cargo.toml",
    "tools/erbcc-rs/Cargo.lock",
    "tools/erbcc-rs/rust-toolchain.toml",
)

/**
 * 编译器指纹（CMP-66 的另一半）：与 erbcc 的 `ErbcCompilerDigest` **同口径** ——
 * 取 [COMPILER_SOURCE_ROOTS] 两棵整树 .kt（编译链跨 compile/code/expr/lexer/stmt/vars 等包，
 * 逐包枚举会漏；erbcc 驱动 `CorpusCompile`/`CorpusScan` 也是「读语料 → 落产物」的编排者，
 * 改驱动不改 core-vm 同样改变落盘方式），按相对**仓库根**的路径（`\`→`/`）做**合流后全局**
 * 字典序，逐文件
 * `u32be(路径字节数) ‖ 路径 UTF-8 ‖ u32be(文件字节数) ‖ 文件字节` 喂 SHA-256。
 *
 * 为什么在构建逻辑里重写一遍而**不**依赖 erbcc 的类：app 的 buildscript classpath 上没有
 * erbcc/core-vm 的编译产物（同 [expectedErbccVersion] 的处境），而给 `stageGameAssets` 挂
 * 跨项目 `dependsOn` 会撞 classloader scope 竞态（见 [verifyErbcFreshness] 的说明）。
 * **换文件集或换编码口径必须两处一起改**（erbc 的 `ErbcCompilerDigest.kt` 与本函数），
 * 否则清单与打包期会互相判红。
 *
 * @param repoRoot 仓库根（[COMPILER_SOURCE_ROOTS] 两棵源码树挂在其下）。
 * @return digest（小写十六进制）与参与计算的文件数
 */
fun compilerDigestOf(repoRoot: File): Pair<String, Int> {
    val srcRoots = COMPILER_SOURCE_ROOTS.map { File(repoRoot, it) }
    for (srcRoot in srcRoots) {
        if (!srcRoot.isDirectory) {
            throw GradleException("找不到编译器源码树 $srcRoot：compiler-digest 没有判据")
        }
    }
    val files = srcRoots.flatMap { srcRoot ->
        srcRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .map { it.toRelativeString(repoRoot).replace('\\', '/') to it }
            .toList()
    }.plus(
        run {
            val rustRoot = File(repoRoot, RUST_COMPILER_SOURCE_ROOT)
            if (!rustRoot.isDirectory) {
                throw GradleException("找不到 Rust 编译器源码树 $rustRoot：compiler-digest 没有判据")
            }
            val rustFiles = rustRoot.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".rs") }
                .map { it.toRelativeString(repoRoot).replace('\\', '/') to it }
                .toList()
            if (rustFiles.isEmpty()) {
                throw GradleException("Rust 编译器源码树 $rustRoot 里没有 .rs 文件：compiler-digest 没有判据")
            }
            val buildInputs = RUST_COMPILER_BUILD_INPUTS.map { rel ->
                val f = File(repoRoot, rel)
                if (!f.isFile) {
                    throw GradleException("Rust 编译器构建输入缺失 $f：compiler-digest 没有判据")
                }
                rel to f
            }
            rustFiles + buildInputs
        }
    ).sortedBy { it.first }
    if (files.isEmpty()) {
        throw GradleException("编译器源码树 $srcRoots 里没有 .kt 文件：compiler-digest 没有判据")
    }
    val digest = MessageDigest.getInstance("SHA-256")
    for ((rel, file) in files) {
        val relBytes = rel.toByteArray(Charsets.UTF_8)
        val bytes = file.readBytes()
        digest.update(ByteBuffer.allocate(4).putInt(relBytes.size).array())
        digest.update(relBytes)
        digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } to files.size
}

/**
 * CMP-66：显式 erbc 目录的**新鲜度对账**消费面（CONTRACT-ERBCGATE1 的 buildSrc 侧）。
 *
 * 判定本体 = `:tools/freshness-parity` 的 `ErbcFreshnessKernel.judge`（经源码目录挂载，
 * 见 buildSrc/build.gradle.kts）——五重验语义、判定顺序与 detail 文案逐字单源在 kernel，
 * 本函数只做三件事：
 *
 * 1. **算指纹**：[expectedErbccVersion] / [compilerDigestOf] / [corpusPatchesDigest]
 *    组装调用方侧的当前编译器指纹与补丁资产指纹（kernel 只判 manifest × 磁盘 × 指纹，
 *    不算指纹 —— buildscript classpath 拿不到 erbcc/core-vm 产物，这两个纯函数只能留在
 *    buildSrc，口径与探针/erbcc 三处同源）；
 * 2. **翻译结论**：kernel 的 [FreshJudgment] → GradleException（hard）/ warn（soft），
 *    reject 文案 = [ERBC_FRESHNESS_REJECT_PREFIX] + 首条 detail（判据面，一字不许漂；
 *    mirror 套件以该等式钉死）；
 * 3. **分流告警**：note 按 [com.kotera.port.freshness.FreshNote.lifecycle] 分流
 *    lifecycle（补丁留痕放行）/ warn（旧格式、语料根缺席），统一带 stageGameAssets 前缀。
 *
 * 五重验判据本身（version/build-mode/manifest-format、compiler-digest、corpus-patches-digest、
 * 容器头、产物自证、源文件集 + 逐文件 sha + 补丁链、version-only 形态）的说明与理由见
 * kernel 同名分支的 KDoc，此处不再复述第二份。
 *
 * @param dir erbc 产物目录（manifest.txt 所在，非它下面的子目录）
 * @param corpusRoot 优先用调用方给的「本次随包语料根」（`<gameRoot>/ERB`）；给不出时退回
 *   manifest 里登记的 `corpus-root`（编译机路径，同一台机器上可用）。
 * @param hard true = 显式 pin（用户意图就是「用这一份」），任何不符直接 [GradleException]；
 *   false = 兜底目录（保持既有政策：警告 + `package.report` 标记，正式包由
 *   `-PkoteraRequireComplete` 在别处挡）。
 * @param repoRoot 仓库根（指纹三件的源码树/补丁树挂在其下）。
 * @param logger 告警出口（任务动作里传任务自己的 logger；文案带 stageGameAssets 前缀）。
 * @return 写进 `package.report` 的 `erbc-freshness` 值；null = 未能验证（已按 hard 处理）。
 */
fun verifyErbcFreshness(
    dir: File,
    corpusRoot: File?,
    hard: Boolean,
    repoRoot: File,
    logger: Logger,
): String? {
    val fingerprint = compilerDigestOf(repoRoot)
    val judgment = judge(
        dir,
        corpusRoot,
        FreshExpectation(
            version = expectedErbccVersion(repoRoot),
            digest = fingerprint.first,
            fileCount = fingerprint.second,
        ),
        corpusPatchesDigest(repoRoot),
    )
    judgment.notes.forEach { note ->
        val text = "stageGameAssets: ${note.text}"
        if (note.lifecycle) logger.lifecycle(text) else logger.warn(text)
    }
    val first = judgment.first
    if (first != null) {
        if (hard) throw GradleException(ERBC_FRESHNESS_REJECT_PREFIX + first.detail)
        logger.warn("stageGameAssets: ${first.detail}")
        return null
    }
    return judgment.summary
}

/**
 * buildSrc 侧 reject 文案前缀（hard 分支拼在 kernel 首条 detail 之前）。
 * ScenarioMirrorTest 以「message == 本前缀 + kernel 首条 detail」逐字钉死两侧镜像。
 */
const val ERBC_FRESHNESS_REJECT_PREFIX = "CMP-66 新鲜度对账失败："
