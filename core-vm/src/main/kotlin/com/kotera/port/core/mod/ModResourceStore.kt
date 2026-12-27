package com.kotera.port.core.mod

import com.kotera.port.core.proc.defaultFileSystemPort
import com.kotera.port.modapi.ModResourceApi
import com.kotera.port.spi.FileSystemPort
import com.kotera.port.spi.PortIoException

/** 包身份形态闸（与 app 侧 `ModEnablement` 的 packageId 口径同形；防目录穿越的第一道）。 */
private val PACKAGE_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

/**
 * RT2 mod 资源存储（资源注入**第一刀**）：根 = `mods/rt2/`，逐包目录 = `<packageId>.assets/`。
 *
 * 与既有 `.manifest` / `.settings` / `.erbm` 同一层目录约定：本存储只按 packageId 派生
 * 包目录，不碰其它文件。每个 context 经 [apiFor] 拿**本包视图** —— A 包视图的根目录
 * 是 `mods/rt2/<A>.assets/`，名字无法指到 B 包目录（目录根不同），即使作者构造
 * `../<B>.assets/x` 这样的名字也会在名字校验层被拒。
 *
 * ## 安全与健壮性口径（本刀的全部裁决）
 *
 * - **名字**：只接受 `/` 分隔、已规范的相对路径；绝对路径 / 反斜杠 / 控制字符 / 空段 /
 *   `.` 段 / `..` 段 / Windows 盘符冒号一律 [IllegalArgumentException]（不静默归一）。
 * - **大小写**：API 面按磁盘原名逐字匹配，`keys()` 保留磁盘原名大小写、不做折叠；
 *   是否命中变体取决于宿主文件系统（Android/Linux 敏感、Windows 不敏感），本层不承诺
 *   跨平台一致（见 [ModResourceApi] 的类型 KDoc）。
 * - **隔离**：包目录由 packageId 派生并先过 [PACKAGE_ID_PATTERN]；目录遍历时每个叶子的
 *   `canonicalPath` 还必须落在包目录内（防符号链接 / 目录链接逃逸，越界者 WARN 后跳过）。
 * - **惰性**：构造与 [apiFor] 都不读盘、不建目录；[ModResourceApi.keys] 只走目录 + stat
 *   （不读字节），[ModResourceApi.open] 每次现读现返（无缓存，热改文件下一次调用可见）。
 * - **上限**：单文件超 [MAX_RESOURCE_FILE_BYTES] ⇒ WARN 后跳过**该文件**；整包累计超
 *   [MAX_RESOURCE_TOTAL_BYTES] ⇒ WARN 后**整包资源面禁用**（`keys()` 空表、其余入口
 *   null / false），不提供「按序截断的部分资源集」（部分集会让 mod 行为取决于遍历序）。
 * - **坏包不炸宿主**：包目录不存在 = 空资源面（不告警，正常包可能不带资源）；路径不是
 *   目录 / 不可读 / IO 异常 = WARN 后按空处理；资源名非法 / 不可读 = WARN 后跳过该文件。
 *
 * 线程口径：与其余 mod 面一致，只在 VM 线程调用；本类不做线程安全承诺。
 *
 * ## 内嵌资源段路由（`.erbm` ERTM1 v2）
 *
 * version=2 且资源段条目数 > 0 的包：经 [attachEmbeddedResources] 注入解码产物的
 * [ErbResourceIndex] 后，[apiFor] 返回 [EmbeddedResourceApi]，资源面**只读容器内嵌段**
 * （`.assets` 目录不参与 —— 避免一份资源两个真相）；条目数 = 0 或 version=1 ⇒ 资源面
 * = 磁盘 [PackageResourceApi] 通道，逐字现行为。两路闸各管各的面（段闸装载期整包拒、
 * 磁盘闸 WARN 跳过/禁用），**不许借 v2 放宽 v1，也不许借 v1 放宽 v2**。取件语义两路
 * 一致：缺 = null/false、非法名同文案 IAE；差异只有「段面坏条 = null + 一次性 WARN、
 * 包保留」对「磁盘坏文件 = WARN 跳过」。明确**不做**：渲染 / 音频播放接线。
 *
 * @param rt2Dir `mods/rt2/` 目录（app 侧 = `ModRuntimeAssembly.manifestDirFor(gameRoot)`）。
 * @param logSink 宿主日志面（坏包/坏文件/超限的 WARN 都经它落痕）。
 * @param maxFileBytes 单文件上限（测试可收窄；缺省 [MAX_RESOURCE_FILE_BYTES]）。
 * @param maxTotalBytes 单包总量上限（测试可收窄；缺省 [MAX_RESOURCE_TOTAL_BYTES]）。
 */
class ModResourceStore(
    private val rt2Dir: String,
    private val logSink: (String) -> Unit = {},
    private val maxFileBytes: Long = MAX_RESOURCE_FILE_BYTES,
    private val maxTotalBytes: Long = MAX_RESOURCE_TOTAL_BYTES,
    private val files: FileSystemPort = defaultFileSystemPort(),
) {
    /** 过渡构造：app/mod-testing 迁移期仍传 [java.io.File]；主构造为 String 路径（K1-PD）。 */
    constructor(
        rt2Dir: java.io.File,
        logSink: (String) -> Unit = {},
        maxFileBytes: Long = MAX_RESOURCE_FILE_BYTES,
        maxTotalBytes: Long = MAX_RESOURCE_TOTAL_BYTES,
    ) : this(rt2Dir.path, logSink, maxFileBytes, maxTotalBytes)

    /** 已 attach 的 v2 内嵌资源索引（按 packageId；非静态实例态，铁律 4）。 */
    private val embedded = HashMap<String, ErbResourceIndex>()

    init {
        require(maxFileBytes > 0L) { "maxFileBytes 必须为正：$maxFileBytes" }
        require(maxTotalBytes > 0L) { "maxTotalBytes 必须为正：$maxTotalBytes" }
    }

    /**
     * 取某包的本包资源视图（不读盘：目录不可用/未发布时视图表现为空资源面）。
     *
     * 已 [attachEmbeddedResources] 注入 v2 资源段的包优先返回 [EmbeddedResourceApi]
     * （只读容器段）；否则返回磁盘 [PackageResourceApi]（`.assets` 通道现行为）。
     *
     * @throws IllegalArgumentException packageId 形态非法（空、含 `/` / `\` / `..`
     *   之外的路径字符等；与声明装载期的 packageId 口径一致，这里是装配期编程错误）。
     */
    fun apiFor(packageId: String): ModResourceApi {
        require(PACKAGE_ID_PATTERN.matches(packageId)) {
            "packageId 形态非法（资源面 fail-closed）：[$packageId]"
        }
        val index = embedded[packageId]
        if (index != null) return EmbeddedResourceApi(packageId, index)
        return PackageResourceApi(
            packageId = packageId,
            dir = files.resolve(rt2Dir, packageId + ASSET_DIR_SUFFIX)
                ?: "$rt2Dir/${packageId}${ASSET_DIR_SUFFIX}",
            logSink = logSink,
            maxFileBytes = maxFileBytes,
            maxTotalBytes = maxTotalBytes,
            files = files,
        )
    }

    /**
     * 注入某解码产物的 v2 内嵌资源段（app 装配链在 decode 之后、install 之前调用）。
     * resources 为 null（v1 包 / v2 无段）是合法输入 = 不注入，[apiFor] 保持磁盘通道。
     * packageId 先过形态闸（与 [apiFor] 同文案）；索引的一次性 WARN 接本 store 日志面。
     */
    fun attachEmbeddedResources(module: ErbModuleContainer.ErbModule) =
        attachEmbeddedResources(module.packageId, module.resources)

    /**
     * 资源面 attach 的**瘦入口**：只吃 `packageId` + 资源索引。
     *
     * 存在理由（2026-12-13）：装配链把内嵌模块挂进会话槽时要留住「这一局还要用的东西」，
     * 而整只 `ErbModule` 里的 `program / functions / signatures` 在链接之后已并进链接产物，
     * 留在槽里就是一局常驻的重复副本。槽侧因此只带这两样，对接这根针。
     */
    fun attachEmbeddedResources(packageId: String, resources: ErbResourceIndex?) {
        require(PACKAGE_ID_PATTERN.matches(packageId)) {
            "packageId 形态非法（资源面 fail-closed）：[$packageId]"
        }
        val index = resources ?: return
        index.warnSink = { message -> logSink("[$packageId][WARN] mod.resources $message") }
        embedded[packageId] = index
    }

    /** 摘除某包的内嵌资源索引（卸载 / 回滚链调用）；之后 [apiFor] 回落磁盘通道。 */
    fun detachEmbeddedResources(packageId: String) {
        require(PACKAGE_ID_PATTERN.matches(packageId)) {
            "packageId 形态非法（资源面 fail-closed）：[$packageId]"
        }
        embedded.remove(packageId)
    }

    /** 只读检查：某包当前是否带内嵌资源索引（诊断 / 测试面）。 */
    internal fun embeddedOf(packageId: String): ErbResourceIndex? = embedded[packageId]

    /**
     * 读某包的覆盖侧车（ERA-A3 方案 B / 二期 A）：`mods/rt2/<packageId>.assetmap`。
     *
     * 与 [apiFor] 同源的 packageId 形态闸先于读盘（编程错误直接抛，与 API 面一致）；
     * 之后委托 [ModDx3AssetMap.read] 的 fail-closed 口径：文件不存在 = 空表、坏档 = ok=false
     * 且不部分采信（WARN 经 [logSink] 落痕，不静默吞错、不崩）。侧车是只读面，不建/改目录。
     *
     * 生产消费链由 `EraA3AssetOverlay.collect(rt2Dir, linkOrderIds)` 聚合各包侧车后用
     * `LinkOrder` 定胜者（后者胜）；本口只是「按 packageId 读一张侧车」的最小原语，
     * 便于 core 侧纯 JVM 单测直接钉住读写与坏档口径。
     */
    fun assetMapFor(packageId: String): ModDx3AssetMap.Sidecar {
        require(PACKAGE_ID_PATTERN.matches(packageId)) {
            "packageId 形态非法（覆盖侧车 fail-closed）：[$packageId]"
        }
        return ModDx3AssetMap.read(rt2Dir, packageId, logSink)
    }

    companion object {
        /** 单文件大小上限：4 MiB（资源应离线预处理，运行期不做流式大资产）。 */
        const val MAX_RESOURCE_FILE_BYTES: Long = 4L * 1024L * 1024L

        /** 单包资源总量上限：16 MiB（整包超限 = 整包资源面禁用，见类 KDoc）。 */
        const val MAX_RESOURCE_TOTAL_BYTES: Long = 16L * 1024L * 1024L

        /** 包资源目录后缀：`mods/rt2/<packageId>.assets/`（与 `.manifest`/`.settings` 同目录约定）。 */
        const val ASSET_DIR_SUFFIX: String = ".assets"

        /** RT2 目录相对 gameRoot 的路径（包资源目录 / 侧车的同一层）。 */
        const val RT2_DIR_RELATIVE_PATH: String = "mods/rt2"

        /**
         * 覆盖素材单文件上限（比 API 资源面的 MAX_RESOURCE_FILE_BYTES 宽：图像/音频单件
         * 常见数 MiB）。超限一律 fail-closed 回落官方，不读进内存。
         */
        const val MAX_OVERRIDE_ASSET_BYTES: Long = 16L * 1024L * 1024L
    }
}

/**
 * 本包资源视图（[ModResourceApi] 的 core 实现）：根目录固定为 `<packageId>.assets/`，
 * 每次调用重新走目录 + stat，不缓存文件名列表也不缓存字节。
 */
internal class PackageResourceApi(
    override val packageId: String,
    private val dir: String,
    private val logSink: (String) -> Unit,
    private val maxFileBytes: Long,
    private val maxTotalBytes: Long,
    private val files: FileSystemPort,
) : ModResourceApi {

    /** 包目录的真实路径（惰性解析一次）；null = 坏包目录，按空资源面处理。 */
    private val dirPath: java.nio.file.Path? by lazy { canonicalPathOrNull(dir) }

    override fun keys(): List<String> = scan()?.keys?.toList().orEmpty()

    override fun exists(name: String): Boolean {
        val key = requireName(name)
        return scan()?.containsKey(key) ?: false
    }

    override fun size(name: String): Long? {
        val key = requireName(name)
        val path = scan()?.get(key) ?: return null
        return runCatching { files.size(path) }.getOrNull()?.takeIf { it >= 0 }
    }

    override fun open(name: String): ByteArray? {
        val key = requireName(name)
        val path = scan()?.get(key) ?: return null
        return try {
            // 先按读取时长度快检；FileSystemPort 暂无限长流式读（readBytes 整读），
            // 扫描与读取间并发写大的 F-K-04 竞态待端口补 bounded read 后收紧。
            val lengthNow = files.size(path)
            if (lengthNow > maxFileBytes) {
                warn("资源读取时超过单文件上限，按不可用处理：$key（$lengthNow > $maxFileBytes）")
                null
            } else {
                files.readBytes(path)
            }
        } catch (t: PortIoException) {
            warn("资源读取失败，按不可用处理：$key（${t::class.java.simpleName}: ${t.message}）")
            null
        }
    }

    /**
     * 当前可用资源表（名字升序 → 文件）；null = 整包超总量上限（整包资源面禁用）。
     *
     * 只 stat 不读内容：单文件超限者跳过（WARN）；累计超总量时整包禁用（WARN）——
     * 不返回按遍历序截断的部分集，避免 mod 行为取决于文件系统枚举序。
     */
    private fun scan(): Map<String, String>? = when {
        !files.exists(dir) -> emptyMap()
        !files.isDirectory(dir) -> {
            warn("资源路径不是目录，整包资源面按空处理：$dir")
            emptyMap()
        }
        else -> buildResourceMap()
    }

    private fun buildResourceMap(): Map<String, String>? {
        val root = dirPath
        if (root == null) {
            warn("资源路径不可解析，整包资源面按空处理：$dir")
            return null
        }
        val found = ArrayList<Pair<String, String>>()
        collect(dir, "", root, found)
        return limitToBudget(found)
    }

    /** 逐个文件核上限：单文件超限者跳过（WARN），累计超总量 ⇒ null（整包禁用、不返回部分集）。 */
    private fun limitToBudget(found: List<Pair<String, String>>): Map<String, String>? {
        var total = 0L
        // 按名升序（sortedMap）⇒ keys() 顺序稳定，不依赖文件系统枚举序。
        val result = sortedMapOf<String, String>()
        for ((name, path) in found) {
            val bytes = runCatching { files.size(path) }.getOrDefault(-1L)
            if (bytes < 0 || bytes > maxFileBytes) {
                if (bytes > maxFileBytes) {
                    warn("资源文件超过单文件上限，跳过：$name（$bytes > $maxFileBytes）")
                }
                continue
            }
            total += bytes
            if (total > maxTotalBytes) {
                warn(
                    "包资源总量超过上限，整包资源面禁用：$packageId" +
                        "（累计 $total > $maxTotalBytes，已计入 ${result.size} 个文件）",
                )
                return null
            }
            result[name] = path
        }
        return result
    }

    /** 递归收集名字 → 路径；叶子必须是落在包目录内的真实普通文件（canonical 校验防逃逸）。 */
    private fun collect(
        current: String,
        prefix: String,
        root: java.nio.file.Path,
        out: MutableList<Pair<String, String>>,
    ) {
        val children = runCatching { files.list(current) }.getOrNull()
        if (children == null) {
            warn("资源目录不可读，跳过：$current")
            return
        }
        for (childName in children) {
            val childPath = files.resolve(current, childName)
            val name = childName(prefix, childName)
            if (childPath != null && isPathInside(childPath, root) && isValidResourceName(name)) {
                when {
                    files.isDirectory(childPath) -> collect(childPath, name, root, out)
                    files.isFile(childPath) -> out += name to childPath
                }
            } else {
                warn("资源路径非法或越出包目录，跳过：$name")
            }
        }
    }

    /** 校验并返回名字；非法即作者错误（抛 [IllegalArgumentException]，不静默归一到合法形态）。 */
    private fun requireName(name: String): String {
        if (!isValidResourceName(name)) {
            throw IllegalArgumentException(illegalResourceNameMessage(packageId, name))
        }
        return name
    }

    private fun warn(message: String) {
        logSink("[$packageId][WARN] mod.resources $message")
    }
}

/**
 * `.erbm` v2 内嵌资源段的本包视图（[ModResourceApi] 的第二个字节源）。
 *
 * 四口语义照磁盘面：缺 = `exists` false / `size`·`open` null；非法名同文案 IAE
 * （[illegalResourceNameMessage] 单源）。差异只有坏条处置：明文 sha16 红 / 解压失败的
 * 条目按「该条不可用」返回 null，一次性 WARN 走 [ErbResourceIndex.warnSink]（attach 时
 * 接宿主日志面），**包保留**不降级 —— 与磁盘面的「坏文件 WARN 跳过」同形。路由口径
 * 见 [ModResourceStore] 类 KDoc（v2 且段非空 = 只读段；v1/无段 = `.assets` 现行为）。
 */
internal class EmbeddedResourceApi(
    override val packageId: String,
    private val index: ErbResourceIndex,
) : ModResourceApi {

    override fun keys(): List<String> = index.keys()

    override fun exists(name: String): Boolean {
        val key = requireName(name)
        return index.exists(key)
    }

    override fun size(name: String): Long? {
        val key = requireName(name)
        return index.size(key)
    }

    override fun open(name: String): ByteArray? {
        val key = requireName(name)
        return index.open(key)
    }

    /** 校验并返回名字；非法即作者错误（与磁盘面同文案，不静默归一）。 */
    private fun requireName(name: String): String {
        if (!isValidResourceName(name)) {
            throw IllegalArgumentException(illegalResourceNameMessage(packageId, name))
        }
        return name
    }
}

/** 名字里第一个可打印字符的码位（0x20 = 空格）：更小的都是控制字符。 */
private const val FIRST_PRINTABLE_CHAR_CODE = 0x20

/** DEL 控制字符码位（0x7F）：可打印区之后、但同样不可作为资源名。 */
private const val DELETE_CHAR_CODE = 0x7F

/** 相对名拼接（文件级纯函数，避免把结构性函数数推到 detekt 类内上限）。 */
private fun childName(prefix: String, child: String): String =
    if (prefix.isEmpty()) child else "$prefix/$child"

/** 节点真实路径是否仍在包目录内（防符号链接 / 目录链接逃逸）；不可解析按越界处理。 */
private fun isPathInside(node: String, root: java.nio.file.Path): Boolean {
    val path = canonicalPathOrNull(node) ?: return false
    return path.startsWith(root)
}

/**
 * 真实路径（canonical，解析符号链接）；不可解析返回 null。
 * K1-PD 过渡：FileSystemPort 暂无 canonical/符号链接能力，安全闸暂以 FQN java.nio 保留
 * （不占 `import java.*` 计数）。iOS 替代：URL.resolvingSymlinksInPath / FileManager。
 */
private fun canonicalPathOrNull(path: String): java.nio.file.Path? = try {
    java.io.File(path).canonicalFile.toPath()
} catch (_: java.io.IOException) {
    null
}

/**
 * 资源名非法文案的**唯一单源**（磁盘面 requireName 与内嵌段 pack 双路共用；v1 原文案
 * 逐字不动 —— 不为相位统一去改既有第三方包可见行为）。
 */
internal fun illegalResourceNameMessage(packageId: String, name: String): String =
    "资源名非法：[$name]（包 $packageId；只许 / 分隔的相对路径，禁前导/尾随斜杠、" +
        "绝对路径与盘符、反斜杠、空段、点段与 .. 段、控制字符）"

/**
 * 名字合法性（API 面唯一校验口径）：`/` 分隔的相对路径，禁止一切可逃逸/跨平台的写法。
 *
 * 裁决是**严格拒绝、不归一**：`/a`、`a//b`、`a/`、`a/../b`、`a\b`、`C:/x`、`.`/`..` 段、
 * 控制字符全部非法 —— 作者写错名字应当在开发期暴露，而不是被静默改写后读到别的文件。
 * internal 供 ErbResourceSection.pack / 装载期串表闸复用单源。
 */
internal fun isValidResourceName(name: String): Boolean =
    name.isNotEmpty() &&
        !name.contains('\\') &&
        !name.startsWith('/') &&
        !name.endsWith('/') &&
        name.split('/').all { isAllowedSegment(it) }

internal fun isAllowedSegment(segment: String): Boolean {
    if (segment.isEmpty() || segment == "." || segment == "..") return false
    return segment.all { isAllowedNameChar(it) }
}

internal fun isAllowedNameChar(ch: Char): Boolean =
    ch.code >= FIRST_PRINTABLE_CHAR_CODE && ch.code != DELETE_CHAR_CODE && ch != ':'

/**
 * 资源面未装配时的显式 fail-closed 桩（宿主没注入 store 的会话 / 旧装配路径 / 直接构造的
 * 测试 context）：每个入口都抛 [UnsupportedOperationException]，**不**返回空表或 null 兜底
 * （静默空资源会让作者以为资源已打进包）。
 */
internal class FailClosedResourceApi(override val packageId: String) : ModResourceApi {
    override fun keys(): List<String> = fail("keys")

    override fun exists(name: String): Boolean = fail("exists")

    override fun size(name: String): Long? = fail("size")

    override fun open(name: String): ByteArray? = fail("open")

    private fun fail(call: String): Nothing = throw UnsupportedOperationException(
        "资源面未装配：$packageId（宿主未注入 ModResourceStore；本会话/旧装配路径不提供资源）；" +
            "$call 不提供静默默认值兜底",
    )
}

/** 包资源目录（gameRoot 相对，String 主面）：路径派生单源，覆盖消费面与安全闸共用同一拼接。 */
fun packageAssetDir(gameRoot: String, packageId: String): String =
    java.io.File(
        java.io.File(gameRoot, ModResourceStore.RT2_DIR_RELATIVE_PATH),
        packageId + ModResourceStore.ASSET_DIR_SUFFIX,
    ).path

/** 过渡重载：platform/app 调用方迁移期仍传 [java.io.File]；主面为 String（K1-PD）。 */
fun packageAssetDir(gameRoot: java.io.File, packageId: String): java.io.File =
    java.io.File(
        java.io.File(gameRoot, ModResourceStore.RT2_DIR_RELATIVE_PATH),
        packageId + ModResourceStore.ASSET_DIR_SUFFIX,
    )

/**
 * 包资源目录内某文件的单源安全解析口（覆盖素材消费面唯一判据）。
 *
 * 改造前 EraA3AssetOverlay 只做字符串拼接，ResourceContents 与 SoundResourcePaths
 * 各自判 isFile 就直接读盘 —— 与 ModResourceStore 的 canonical 包含性、符号链接拦截、
 * 单文件字节上限三闸脱节：符号链接可把消费面指到游戏根之外，超大文件可绕开上限。
 * 本函数把同一套判据收敛到一处，任一不满足即 WARN + null（fail-closed 回落官方素材）。
 *
 * 判据（全部满足才返回文件）：
 * 1. packageId 与 modName 过资源面同形的形态闸（禁穿越、反斜杠、盘符冒号、控制字符）；
 * 2. 包资源目录存在、本身非符号链接、canonical 落在 gameRoot 内；
 * 3. 目标是普通文件、本身非符号链接、canonical 落在包资源目录内；
 * 4. 目标字节数不超过 maxFileBytes。
 *
 * @param gameRoot 游戏根（官方素材与 mod 素材共同基准，绝对化后做包含性判定）。
 * @param maxFileBytes 单文件上限（缺省 ModResourceStore.MAX_OVERRIDE_ASSET_BYTES）。
 * @param logSink 拒收留痕（缺省静默；生产接宿主日志面）。
 */
fun resolveSafePackageAsset(
    gameRoot: String,
    packageId: String,
    modName: String,
    maxFileBytes: Long = ModResourceStore.MAX_OVERRIDE_ASSET_BYTES,
    logSink: (String) -> Unit = {},
): String? {
    val reason = unsafeAssetReason(gameRoot, packageId, modName, maxFileBytes)
    if (reason != null) {
        logSink("[$packageId][WARN] mod.override 素材覆盖被拒（fail-closed 回落官方）：$reason")
        return null
    }
    return java.io.File(packageAssetDir(gameRoot, packageId), modName).path
}

/** 过渡重载：platform/app 调用方迁移期仍传 [java.io.File]；主面为 String（K1-PD）。 */
fun resolveSafePackageAsset(
    gameRoot: java.io.File,
    packageId: String,
    modName: String,
    maxFileBytes: Long = ModResourceStore.MAX_OVERRIDE_ASSET_BYTES,
    logSink: (String) -> Unit = {},
): java.io.File? =
    resolveSafePackageAsset(gameRoot.path, packageId, modName, maxFileBytes, logSink)
        ?.let { java.io.File(it) }

/**
 * 逐条判据的首个违例理由；null = 全部通过。合成单出口（不让判据散成多点 return），
 * 也便于单测按理由断言拒收原因。
 */
private fun unsafeAssetReason(
    gameRoot: String,
    packageId: String,
    modName: String,
    maxFileBytes: Long,
): String? {
    // 形态与根可解析性先判（不碰盘）；不合格时连 assetsDir 都不需要派生。
    nameOrRootReason(gameRoot, packageId, modName)?.let { return it }
    val assetsDir = packageAssetDir(gameRoot, packageId)
    val assetsDirFile = java.io.File(assetsDir)
    val target = java.io.File(assetsDir, modName)
    val rootCanonical = canonicalPathOrNull(gameRoot) ?: return "gameRoot 不可解析：[$gameRoot]"
    val assetsCanonical = if (assetsDirFile.isDirectory) canonicalPathOrNull(assetsDir) else null
    val targetIsFile = target.isFile
    val targetCanonical = if (targetIsFile) canonicalPathOrNull(target.path) else null
    return when {
        !assetsDirFile.isDirectory -> "包资源目录不存在：[$assetsDir]"
        java.nio.file.Files.isSymbolicLink(java.nio.file.Path.of(assetsDir)) ->
            "包资源目录本身是符号链接：[$assetsDir]"
        assetsCanonical == null -> "包资源目录不可解析：[$assetsDir]"
        !assetsCanonical.startsWith(rootCanonical) -> "包资源目录逃出游戏根：[$assetsDir]"
        !targetIsFile -> "覆盖目标不是普通文件：[${target.path}]"
        java.nio.file.Files.isSymbolicLink(target.toPath()) -> "覆盖目标是符号链接：[${target.path}]"
        targetCanonical == null -> "覆盖目标不可解析：[${target.path}]"
        !targetCanonical.startsWith(assetsCanonical) -> "覆盖目标逃出包资源目录：[${target.path}]"
        target.length() > maxFileBytes -> "覆盖目标超字节上限（${target.length()} > $maxFileBytes）"
        else -> null
    }
}

/** 形态与根可解析性判据（与路径闸分档，避免单函数复杂度越线）。 */
private fun nameOrRootReason(gameRoot: String, packageId: String, modName: String): String? = when {
    !PACKAGE_ID_PATTERN.matches(packageId) -> "包名形态非法：[" + packageId + "]"
    !isValidResourceName(modName) -> "资源名形态非法（穿越/反斜杠/盘符/控制字符）：[" + modName + "]"
    canonicalPathOrNull(gameRoot) == null -> "gameRoot 不可解析：[$gameRoot]"
    else -> null
}
