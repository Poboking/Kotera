package com.kotera.port.core.host

import com.kotera.port.core.data.text.DetectedTextDecoder
import com.kotera.port.core.image.PngImage
import com.kotera.port.core.mod.EraA3AssetOverlay
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.IdentityHashMap

/**
 * CSV 资源表的数据面：宿主只负责扫盘、读字节、读图片头、解码，语义全在 [ResourceContents]。
 *
 * 这样 core 语义可以用假宿主做纯 JVM 定向测试，Android 侧（minSdk 21，无 `java.nio.file`）
 * 也不被 `CsvLoader` 的 `Path` 依赖挡住。
 */
interface ResourceFileHost {

    /** `resources` 子树下全部 csv 的相对路径（`/` 分隔，含目录本身）。对应 `AppContents.cs:115`。 */
    fun listCsvFiles(): List<String>

    fun readBytes(path: String): ByteArray?

    /**
     * 只读文件头取 `[width, height]`。原版在 `AppContents.cs:273-283` 直接 `LoadImage`
     * 拿到 `Bitmap.Width/Height`，这里只需尺寸（像素延迟到首访问，见 [GraphicsBuffer.createDeferred]）。
     *
     * [bytes] 为 null 时宿主必须**按 [path] 读文件头**、不许把整份内容读进堆
     * （Android 侧即 `BitmapFactory.decodeFile` + `inJustDecodeBounds`）。装载期一律传 null：
     * 4.981 的 CSV 引用图共 570.6 MB，整份读进堆就是 512 MiB 挡上的必死局（见 [ResourceContents]）。
     */
    fun imageSize(path: String, bytes: ByteArray?): IntArray?

    /** 解码成 `0xAARRGGBB` 像素；失败返回 null（对应原版 `LoadImage` 返回 null，`:274-278`）。 */
    fun decode(path: String, bytes: ByteArray): PngImage?

    /**
     * **只解码** `(x, y, w, h)` 这块子矩形（`0xAARRGGBB`）；失败/不支持返回 null。
     *
     * ## 实现方契约（必须遵守，调用侧按此断言）
     *
     * - 返回的 [PngImage] **尺寸必须精确等于 `w × h`**（越界部分补透明、解码器多给的列/行由实现丢弃）。
     *   调用侧 `ResourceContents` 对尺寸做严格相等校验，不精确就当失败。
     *   Android 上 `BitmapRegionDecoder.decodeRegion` 会**返回略大**的位图（真机读数：要
     *   `288x244` 得 `289x244`），实现必须自己裁掉多出来的列/行。
     * - 允许实现内部**整张解码一次**再裁（lossy WebP 没有真正的子集解码，逐笔全解会让一屏
     *   20+ 层的合成等 5~6 秒），但整张解码的内存账由实现自己兜（见 `ResourceCsvHost.wholeSheetBitmap`）。
     * - 解码器实例不要跨调用复用给不同文件；同一文件的复用要注意 Skia 的偶发失败可重试。
     *
     * 为什么要这个能力：CSV 资源表把成千上万 sprite 打包在**一张拼图**里，而个别拼图极大 —— 4.981 的
     * `resources/汎用モブ子dairi版/汎用モブ子dairi版.webp` 是 6962x6189，整张 ARGB 要 164.4 MiB，
     * 超过解码像素预算 128 MiB ⇒ 整张解码被预算闸拒（真机实测「解码像素预检不足 … 按缺图降级」），
     * 于是所有 `GDRAWSPRITE` 合成都拿不到源像素、画出来全透明（布娃娃预览整页空白）。
     *
     * 合成一次只用一层 sprite 的子矩形（该表最大 850x1280 ≈ 4.3 MiB），所以按区域解就够了。
     * 宿主若没有区域解码能力（纯 JVM 闸的 PNG 解码器），返回 null ⇒ 调用方退回整张 [decode]，
     * 行为与没有本方法时逐字相同。
     */
    fun decodeRegion(path: String, x: Int, y: Int, w: Int, h: Int): PngImage? = null

    /**
     * 覆盖图源的宿主层安全闸：packageId / modName 是否允许作为 mod 资源被读取。
     *
     * 为什么在宿主层：覆盖目标是否符号链接逃逸、是否逃出游戏根与包目录、是否超字节上限，
     * 只有持有 gameRoot 的宿主判得了；核心语义层拿到的只是相对路径。生产宿主
     * （platform 的 ResourceCsvHost）必须实现为调用 resolveSafePackageAsset 同一判据，
     * 不许在这里另写一套。
     *
     * 缺省 false = fail-closed：未实现的宿主（含纯内存假宿主）不采信任何覆盖、回落官方；
     * 假宿主若要在单测里验「映射生效」，须显式放行并注明无盘可判。
     */
    fun isOverrideAssetSafe(packageId: String, modName: String): Boolean = false

    /**
     * 宿主实现是否线程安全、允许 [ResourceContents.load] 多线程并行解析各 CSV 文件。
     * 生产宿主返回 true；纯 JVM 测试假宿主默认 false 保持原有串行读取顺序与调用计数。
     */
    val supportsParallelLoad: Boolean get() = false

    /**
     * CSV 资源表解析结果缓存的资格键（版本/文件戳）；null = 宿主不支持缓存。
     * 缓存只在无资产覆盖表时使用，键变化即判失效重新解析。
     */
    fun resourceCacheKey(): String? = null

    fun readResourceCache(): ByteArray? = null

    fun writeResourceCache(bytes: ByteArray) {}
}

/**
 * 资源相对路径形态闸（F-J-01）：core 装载侧 CSV 第二列与 platform 快通道
 * （`ResourceCaseFold.resolve`）共用这一份单源判据。
 *
 * 只接受**相对、无盘符/冒号、不含 `.`/`..` 段**的路径：`File(gameRoot, path)` 遇到绝对
 * 路径会忽略 gameRoot，`..` 段可逃出资源根，必须在进文件系统前拦下。合法资源名
 * （如 `a.b.webp`、`As06MARK-IV/9_com.webp`）按 `/`、`\` 切段后是普通段，不受影响。
 */
fun isSafeResourceRelativePath(path: String): Boolean {
    if (path.isEmpty()) return false
    if (path[0] == '/' || path[0] == '\\') return false
    if (path.indexOf(':') >= 0) return false
    var segStart = 0
    val len = path.length
    var i = 0
    while (i <= len) {
        val c = if (i < len) path[i] else '/'
        if (c == '/' || c == '\\') {
            val segLen = i - segStart
            if (segLen == 1 && path[segStart] == '.') return false
            if (segLen == 2 && path[segStart] == '.' && path[segStart + 1] == '.') return false
            segStart = i + 1
        }
        i++
    }
    return true
}

/**
 * `String.uppercase()` 的热路径替代：CSV sprite 名、表键查找与运行时 `SPRITE*` 查名
 * 绝大多数是 ASCII/日文汉字假名，逐字符走 Android ICU 的 CaseMapper 是头号热点。
 * 只对确定恒等的 CJK/全角字符与 ASCII 做快速映射；遇到其它可能受 Unicode
 * 大小写规则影响的字符一律回落原 `uppercase()`，保持逐字符等价。
 */
fun fastUpperResourceName(s: String): String {
    val len = s.length
    if (len == 0) return s
    var hasAsciiLower = false
    var i = 0
    while (i < len) {
        val c = s[i]
        if (c in 'a'..'z') {
            hasAsciiLower = true
            break
        }
        val code = c.code
        if (code >= 128 && !isCaseIdentityCommonCode(code)) {
            return s.uppercase()
        }
        i++
    }
    if (!hasAsciiLower && i >= len) return s
    val chars = CharArray(len)
    var j = 0
    while (j < len) {
        val c = s[j]
        val code = c.code
        chars[j] = when {
            c in 'a'..'z' -> (code - 32).toChar()
            code < 128 -> c
            code in 0xFF41..0xFF5A -> (code - 32).toChar()
            isCaseIdentityCommonCode(code) -> c
            else -> return s.uppercase()
        }
        j++
    }
    return String(chars)
}

private fun isCaseIdentityCommonCode(code: Int): Boolean =
    code in 0x3000..0x303F ||
        code in 0x3040..0x30FF ||
        code in 0x4E00..0x9FFF ||
        code in 0xFF01..0xFF20 ||
        code in 0xFF21..0xFF3A ||
        code in 0xFF3B..0xFF40 ||
        code in 0xFF5B..0xFF65 ||
        code in 0xFF66..0xFF9F ||
        code in 0x20000..0x2FA1F

/**
 * `AppContents.LoadContents` 的语义移植（`AppContents.cs:107-178` + `CreateFromCsv` `:232-370`）。
 *
 * ## 为什么必须装
 *
 * `resources` 下 CSV 声明的图片**只**存在于这张表：`SPRITECREATED` / `RM_RESOURCECHECK_LOAD`
 * 查的就是它（`AppContents.GetSprite`）。本作立绘的 XRAY 图层链是
 * `AAZ_OVERLAY_IMAGES_BY_STRING` → `RM_RESOURCECHECK_LOAD(图层名)`（`ALTER_IMAGE_SET.ERB:82`）
 * → `GDRAWSPRITE グラフィックID, リソース名`（`グラフィック合成.ERB:51`）；不装表时
 * `RM_RESOURCECHECK_LOAD` 恒 0、每层都被 `CONTINUE` 跳过，合成结果是一张空图，
 * 屏上就是「XRAY 不生效」。CSV 里声明的动画（如 `30_BG1`）同理。
 *
 * ## 与原版的逐条对齐
 *
 * - 递归扫 `resources` 下 csv（`:115`），每个文件按 `EncodingHandler.DetectEncoding` 读行（`:141`）；
 * - 行过滤：整行 `Trim()` 后空或首字符 `;` 跳过（`:147-151`）；
 * - 名字 `Trim().ToUpper`（`:238`）；第二列 `ANIME`（忽略大小写）可声明动画尺寸（`:244-262`）；
 * - 第二列必须含 `.`（`:264-268`）；同一文件内**按完整路径缓存一份解码图**，
 *   所有 sprite 共享像素（`resourceDic`，`:270-293`）；
 * - 矩形缺省整图（`:300-301`）；给满 6 列才解析矩形，宽/高非正或与父图无交集 ⇒ 丢行
 *   （`:304-325`）；8 列起解析 pos（`:327-337`）；9 列起解析帧间隔（`:338-344`）；
 *   11 列起解析目标尺寸（`:345-356`）；
 * - 名字等于当前动画 ⇒ 追加帧（`SpriteAnime.AddFrame`，`:360-368`，帧矩形裁剪口径见
 *   `SpriteAnime.cs:24-36`）；否则建静态 sprite（`:369`）；
 * - 同名重复 ⇒ 告警并丢弃后一个（`:157-165`）。
 *
 * 唯一刻意偏离：像素**延迟解码**（见 [GraphicsBuffer.createDeferred]）。原版立即解码，
 * 4.980 的 4 个 CSV 引用 134 张图全解码约 105 MiB，真机 512 MiB 堆不能常驻；
 * 尺寸/`IsCreated` 与依赖它的 `SPRITEWIDTH` 等读数不变。
 *
 * ## 装载期一条硬纪律：不读图字节
 *
 * 4.981 把 CSV 引用面从 4 个文件 / 134 张（4.3 MB）扩到 266 个 / 2,795 张（570.6 MB）。
 * 登记期的内存只剩「文件头 + path 字符串」这一档——一旦像旧实现那样 `readBytes(path)` 再让
 * 延迟 lambda 捕获那份数组，570.6 MB 会整份钉在 Java 堆上，装载在 `installGraphics` 里必 OOM
 * （2026-11-03 真机堆 510/512 MiB，抛在 `parseRow` 的串拼接上）。字节只在像素首次落地时读，
 * 解完即弃；`ResourceContentsTest` 的「装载期零字节读」用例钉住这条。
 */
object ResourceContents {

    /**
     * 装载结果。
     *
     * @param fileCount 实际打开的 csv 数
     * @param spriteCount 登记进资源表的 sprite 数（含动画声明）
     * @param animeCount 其中动画 sprite 数
     * @param warnings 逐行告警（路径:行号 + 原因），宿主负责落日志
     */
    class Report(
        val fileCount: Int,
        val spriteCount: Int,
        val animeCount: Int,
        val warnings: List<String>,
    )

    /** 端点取证行的行首：收件箱按它分桶，改前缀等于换桶，别随手改。 */
    const val CENSUS_LINE_PREFIX = "CSV 资源表"

    /**
     * 把装载结果折成**一行**端点读数，进崩溃报告的「补充现场」，不是 logcat。
     *
     * 现网 0.2.39 的实证是 erbc 编 4.981 语料、却随 4.980 的 CSV 资源表，屏上表现是立绘
     * 整块不出现，而报告里一个字都看不出来，只能靠上报端点编号反推。完整 4.981 的
     * [Report.fileCount] 应在 266 附近、[Report.spriteCount] 在 2795 附近；读出个位数就是
     * 随包数据又装错了。逐条告警仍由宿主落 logcat，这里只给条数，免得把几十行路径
     * 塞进尾部保留的窗口里。
     *
     * 纯函数、零 Android 依赖，形状由 core 的定向单测钉住。
     */
    fun censusLine(report: Report): String =
        "${CENSUS_LINE_PREFIX}：文件=${report.fileCount} sprite=${report.spriteCount} 警告=${report.warnings.size}"

    /** 尚未装配图形通路时给的那一行：把「没装表」与「这一行被窗口剪掉」区分开。 */
    fun censusUnloadedLine(): String = "${CENSUS_LINE_PREFIX}：未装载（脚本开跑前）"

    /** 单行解析结果（[CreateFromCsv] 的返回语义，`AppContents.cs:232-370`）。 */
    private sealed interface Row {
        class Anime(val sprite: SpritePool.Sprite) : Row
        class Static(val sprite: SpritePool.Sprite) : Row
        class Frame(val animeName: String, val frame: SpritePool.Frame) : Row
    }

    /**
     * 既有装载口（映射关掉的反向证明锚）：传空覆盖表，行为与改造前逐字相同。
     *
     * 生产装配点在 `GameHost.installGraphics`（`GameHost.kt:1451`）——该文件不在本波独占面，
     * 覆盖表注入属「需组长接线」；本口保留即保证未接线时零行为变化。
     */
    fun load(pool: SpritePool, host: ResourceFileHost): Report =
        load(pool, host, EraA3AssetOverlay.AssetMap.EMPTY)

    /**
     * 带官方素材覆盖表的装载口（ERA-A3 方案 B / 二期 B）。
     *
     * CSV 行登记成 sprite 时，sprite 名即官方资源名；查 [assetOverlay] 命中 [Kind.SPRITE] 映射后，
     * 把这份 sprite 的**图源路径**改指向 mod 资源（`mods/rt2/<pkg>.assets/...`，与官方资源同处一个
     * gameRoot，见 [ResourceFileHost] 的 path 口径）。官方消费面 `SPRITECREATED` / `RM_RESOURCECHECK_LOAD`
     * 查的仍是原 sprite 名（`ResourceContents.kt:62-65`），故「换皮不改脚本」。
     *
     * fail-closed：映射目标文件打不开（[ResourceFileHost.imageSize] 返回 null）⇒ 回落官方路径、
     * 加一条 WARN；侧车坏档时上层聚合给的是空表 ⇒ 全链回落、逐字不变（不静默吞错、不崩）。
     */
    fun load(pool: SpritePool, host: ResourceFileHost, assetOverlay: EraA3AssetOverlay.AssetMap): Report {
        val csvFiles = host.listCsvFiles().sorted()
        val cacheKey = if (assetOverlay.hasNoSpriteOverrides()) host.resourceCacheKey() else null
        if (cacheKey != null) {
            val tCache = System.nanoTime()
            val cached = loadResourceCache(pool, host, cacheKey)
            if (cached != null) {
                println("StartupPerf resourceCache hit=${(System.nanoTime() - tCache) / 1_000_000}ms")
                return cached
            }
        }
        val outcome = if (!host.supportsParallelLoad) {
            loadSequential(pool, host, assetOverlay, csvFiles)
        } else {
            val csvOnly = csvFiles.filter { it.endsWith(".csv", ignoreCase = true) }
            if (csvOnly.size < 2) loadSequential(pool, host, assetOverlay, csvFiles)
            else loadParallel(pool, host, assetOverlay, csvOnly)
        }
        if (cacheKey != null) {
            val tSave = System.nanoTime()
            saveResourceCache(host, cacheKey, outcome)
            println("StartupPerf resourceCache write=${(System.nanoTime() - tSave) / 1_000_000}ms")
        }
        return outcome.report
    }

    private class LineEvent(
        val warnings: List<String>,
        val sprite: SpritePool.Sprite?,
        val isAnime: Boolean,
        val lineNo: Int,
    )

    private class FileParseResult(
        val fileCount: Int,
        val failureWarning: String?,
        val events: List<LineEvent>,
    )

    private class LoadOutcome(
        val report: Report,
        val sprites: List<SpritePool.Sprite>,
    )

    private fun loadParallel(
        pool: SpritePool,
        host: ResourceFileHost,
        assetOverlay: EraA3AssetOverlay.AssetMap,
        csvFiles: List<String>,
    ): LoadOutcome {
        val warnings = ArrayList<String>()
        val registered = LinkedHashMap<String, SpritePool.Sprite>()
        val buffers = ConcurrentHashMap<String, GraphicsBuffer>()
        val bufferLock = Any()
        val nextBufferId = AtomicInteger(0)
        val threads = minOf(
            4,
            maxOf(1, Runtime.getRuntime().availableProcessors() - 1),
            csvFiles.size,
        )
        val executor = Executors.newFixedThreadPool(threads) { runnable ->
            Thread(runnable, "eratw-csv-parse").apply { isDaemon = true }
        }
        try {
            val parseBegan = System.nanoTime()
            val futures = ArrayList<Future<FileParseResult>>(csvFiles.size)
            for (csv in csvFiles) {
                futures += executor.submit(
                    Callable {
                        parseCsvFile(csv, host, assetOverlay, buffers, bufferLock, nextBufferId)
                    },
                )
            }
            val results = ArrayList<FileParseResult>(csvFiles.size)
            for (future in futures) {
                results += try {
                    future.get()
                } catch (e: ExecutionException) {
                    futures.forEach { it.cancel(true) }
                    throw e.cause ?: e
                }
            }
            val parsedAt = System.nanoTime()
            var fileCount = 0
            var animeCount = 0
            for ((index, result) in results.withIndex()) {
                val csv = csvFiles[index]
                if (result.failureWarning != null) {
                    warnings += result.failureWarning
                    continue
                }
                fileCount += result.fileCount
                for (event in result.events) {
                    if (event.warnings.isNotEmpty()) warnings += event.warnings
                    val sprite = event.sprite ?: continue
                    if (registered.containsKey(sprite.name)) {
                        warnings += "$csv:${event.lineNo}: sprite 名 ${sprite.name} 已存在，后一个被丢弃"
                        continue
                    }
                    registered[sprite.name] = sprite
                    if (event.isAnime) animeCount++
                }
            }
            val accepted = ArrayList(registered.values)
            pool.putResourcesBatch(accepted)
            println(
                "StartupPerf csvParallel threads=$threads files=${csvFiles.size} " +
                    "parse=${(parsedAt - parseBegan) / 1_000_000}ms merge=${(System.nanoTime() - parsedAt) / 1_000_000}ms",
            )
            return LoadOutcome(Report(fileCount, accepted.size, animeCount, warnings), accepted)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun parseCsvFile(
        csv: String,
        host: ResourceFileHost,
        assetOverlay: EraA3AssetOverlay.AssetMap,
        buffers: ConcurrentHashMap<String, GraphicsBuffer>,
        bufferLock: Any,
        nextBufferId: AtomicInteger,
    ): FileParseResult {
        val raw = host.readBytes(csv)
        if (raw == null) {
            return FileParseResult(0, "$csv: 打开失败，已跳过", emptyList())
        }
        val text = DetectedTextDecoder.decode(raw)
        if (text == null) {
            return FileParseResult(0, "$csv: 无法识别编码（BOM / 严格 UTF-8 / CP932 均失败），已跳过", emptyList())
        }
        val events = ArrayList<LineEvent>()
        val dir = if (csv.indexOf('/') >= 0) csv.substringBeforeLast('/', "") else ""
        var currentAnime: SpritePool.Sprite? = null
        val lineWarnings = ArrayList<String>()
        val tokens = Array(11) { "" }
        val n = text.length
        val hasCR = text.indexOf('\r') >= 0
        var pos = 0
        var lineNo = 0
        while (pos < n) {
            val rawEnd: Int
            val next: Int
            if (!hasCR) {
                val nl = text.indexOf('\n', pos)
                if (nl < 0) {
                    rawEnd = n
                    next = n
                } else {
                    rawEnd = nl
                    next = nl + 1
                }
            } else {
                val nl = text.indexOf('\n', pos)
                val cr = text.indexOf('\r', pos)
                if (nl < 0 && cr < 0) {
                    rawEnd = n
                    next = n
                } else if (cr >= 0 && (nl < 0 || cr < nl)) {
                    rawEnd = cr
                    next = if (cr + 1 < n && text[cr + 1] == '\n') cr + 2 else cr + 1
                } else {
                    rawEnd = nl
                    next = nl + 1
                }
            }
            lineNo++
            if (rawEnd > pos) {
                val line = trimRange(text, pos, rawEnd)
                if (line.isNotEmpty() && line[0] != ';') {
                    val tokenCount = splitColumnsInto(line, tokens)
                    lineWarnings.clear()
                    val row = parseRow(
                        tokens, tokenCount, dir, csv, lineNo,
                        currentAnime, host, buffers, bufferLock, nextBufferId,
                        lineWarnings, assetOverlay,
                    )
                    var sprite: SpritePool.Sprite? = null
                    var isAnime = false
                    when (row) {
                        null -> Unit
                        is Row.Frame -> {
                            if (row.animeName == currentAnime?.name) currentAnime?.frames?.add(row.frame)
                        }
                        is Row.Anime -> {
                            currentAnime = row.sprite
                            sprite = row.sprite
                            isAnime = true
                        }
                        is Row.Static -> {
                            currentAnime = null
                            sprite = row.sprite
                        }
                    }
                    if (lineWarnings.isNotEmpty() || sprite != null) {
                        events += LineEvent(
                            warnings = if (lineWarnings.isEmpty()) emptyList() else ArrayList(lineWarnings),
                            sprite = sprite,
                            isAnime = isAnime,
                            lineNo = lineNo,
                        )
                    }
                }
            }
            pos = next
        }
        return FileParseResult(1, null, events)
    }

    private fun loadSequential(
        pool: SpritePool,
        host: ResourceFileHost,
        assetOverlay: EraA3AssetOverlay.AssetMap,
        csvFiles: List<String>,
    ): LoadOutcome {
        val warnings = ArrayList<String>()
        val registered = LinkedHashMap<String, SpritePool.Sprite>()
        val buffers = ConcurrentHashMap<String, GraphicsBuffer>()
        val bufferLock = Any()
        val nextBufferId = AtomicInteger(0)
        var animeCount = 0
        var fileCount = 0

        for (csv in csvFiles) {
            if (!csv.endsWith(".csv", ignoreCase = true)) continue
            val raw = host.readBytes(csv)
            if (raw == null) {
                warnings += "$csv: 打开失败，已跳过"
                continue
            }
            val text = DetectedTextDecoder.decode(raw)
            if (text == null) {
                warnings += "$csv: 无法识别编码（BOM / 严格 UTF-8 / CP932 均失败），已跳过"
                continue
            }
            fileCount++
            val dir = csv.substringBeforeLast('/', "")
            // 每个文件的 currentAnime 从 null 起：同名概率由文件内局部名决定（AppContents.cs:138）。
            var currentAnime: SpritePool.Sprite? = null
            val tokens = Array(11) { "" }
            splitLines(text).forEachIndexed { index, physical ->
                if (physical.isEmpty()) return@forEachIndexed
                val line = physical.trim()
                if (line.isEmpty() || line.startsWith(';')) return@forEachIndexed
                val tokenCount = splitColumnsInto(line, tokens)
                when (val row = parseRow(
                    tokens, tokenCount, dir, csv, index + 1,
                    currentAnime, host, buffers, bufferLock, nextBufferId,
                    warnings, assetOverlay,
                )) {
                    null -> Unit
                    is Row.Frame -> {
                        if (row.animeName == currentAnime?.name) currentAnime?.frames?.add(row.frame)
                    }
                    is Row.Anime -> {
                        currentAnime = row.sprite
                        if (register(registered, row.sprite, csv, index + 1, warnings)) animeCount++
                    }
                    is Row.Static -> {
                        currentAnime = null
                        register(registered, row.sprite, csv, index + 1, warnings)
                    }
                }
            }
        }
        val accepted = ArrayList(registered.values)
        pool.putResourcesBatch(accepted)
        return LoadOutcome(Report(fileCount, accepted.size, animeCount, warnings), accepted)
    }

    /** 同名后到者丢弃（`resourceImageDictionary.TryAdd` 失败告警，`AppContents.cs:157-165`）。 */
    private fun register(
        registered: MutableMap<String, SpritePool.Sprite>,
        sprite: SpritePool.Sprite,
        csv: String,
        lineNo: Int,
        warnings: MutableList<String>,
    ): Boolean {
        if (registered.containsKey(sprite.name)) {
            warnings += "$csv:$lineNo: sprite 名 ${sprite.name} 已存在，后一个被丢弃"
            return false
        }
        registered[sprite.name] = sprite
        return true
    }

    private fun fastUpper(s: String): String = fastUpperResourceName(s)

    /** Unicode 中大小写映射恒为自身的常用字符区（CJK 汉字/假名/全角标点数字大写字母）。 */
    private fun isCaseIdentityCommon(code: Int): Boolean = isCaseIdentityCommonCode(code)

    private fun obtainBuffer(
        path: String,
        fileName: String,
        csv: String,
        lineNo: Int,
        host: ResourceFileHost,
        buffers: ConcurrentHashMap<String, GraphicsBuffer>,
        bufferLock: Any,
        nextBufferId: AtomicInteger,
        useOverride: Boolean,
        overrideSize: IntArray?,
        warnings: MutableList<String>,
    ): GraphicsBuffer? {
        buffers[path]?.let { return it }
        val size = if (useOverride) overrideSize else host.imageSize(path, null)
        if (size == null || size.size < 2) {
            warnings += "$csv:$lineNo: 打开或解码 $fileName 失败"
            return null
        }
        buffers[path]?.let { return it }
        synchronized(bufferLock) {
            buffers[path]?.let { return it }
            // id 必须每张父图唯一：`SpriteBitmapSource.bufferCache` 以 `buffer.id` 为键。
            val created = GraphicsBuffer(-nextBufferId.incrementAndGet())
            if (!created.createDeferredFromFile(
                    size[0], size[1], path,
                    load = { host.readBytes(path)?.let { host.decode(path, it)?.pixels } },
                    region = { x, y, w, h ->
                        host.decodeRegion(path, x, y, w, h)?.let { img ->
                            if (img.width == w && img.height == h) img.pixels else null
                        }
                    },
                )) {
                warnings += "$csv:$lineNo: $fileName 尺寸非法（${size[0]}x${size[1]}）"
                return null
            }
            buffers[path] = created
            return created
        }
    }

    private fun parseRow(
        tokens: Array<String>,
        tokenCount: Int,
        dir: String,
        csv: String,
        lineNo: Int,
        currentAnime: SpritePool.Sprite?,
        host: ResourceFileHost,
        buffers: ConcurrentHashMap<String, GraphicsBuffer>,
        bufferLock: Any,
        nextBufferId: AtomicInteger,
        warnings: MutableList<String>,
        assetOverlay: EraA3AssetOverlay.AssetMap,
    ): Row? {
        if (tokenCount < 2) return null
        val name = fastUpper(trimString(tokens[0]))
        val second = tokens[1]
        if (name.isEmpty() || second.isEmpty()) return null

        if (second.length == 5 && second.equals("ANIME", ignoreCase = true)) {
            if (tokenCount < 4) {
                warnings += "$csv:$lineNo: 动画 $name 未声明尺寸"
                return null
            }
            val w = tokens[2].toIntOrNull()
            val h = tokens[3].toIntOrNull()
            if (w == null || h == null || w <= 0 || h <= 0 || w > GraphicsBuffer.MAX_IMAGE_SIZE || h > GraphicsBuffer.MAX_IMAGE_SIZE) {
                warnings += "$csv:$lineNo: 动画 $name 尺寸非法"
                return null
            }
            return Row.Anime(SpritePool.Sprite(name, w, h, frames = ArrayList()))
        }
        if (second.indexOf('.') < 0) {
            warnings += "$csv:$lineNo: 第二列 $second 缺少扩展名"
            return null
        }

        val fileName = if (second.indexOf('\\') >= 0) second.replace('\\', '/') else second
        // F-J-01：CSV 第二列是玩家可写的不可信输入，`../`、绝对路径、盘符不得拼进资源根。
        // 形态非法直接 WARN 并跳过本行（不读盘、不登记 sprite），与平台快通道同一判据。
        if (!isSafeResourceRelativePath(fileName)) {
            warnings += "$csv:$lineNo: 图片路径形态非法（拒绝绝对路径/盘符/.. 穿越）：$second"
            return null
        }
        val officialPath = if (dir.isEmpty()) fileName else "$dir/$fileName"

        // ERA-A3 覆盖：官方 sprite 名命中侧车映射时，图源改指向 mod 资源（同名换皮）。
        // 先探 mod 资源文件头；打不开则 WARN 并回落官方路径（fail-closed，不静默吞错）。
        // 映射关掉（空表）时 targetPath 恒 null ⇒ 下面 path 就是 officialPath，逐字等同改造前。
        val override = assetOverlay.sprite(name)
        // 宿主层安全闸：不通过即不采信（回落官方），符号链接逃逸 / 超限 / 形态非法的目标
        // 根本不会进 imageSize / readBytes。
        val overridePath = override
            ?.takeIf { host.isOverrideAssetSafe(it.packageId, it.modName) }
            ?.resourcePath
        if (override != null && overridePath == null) {
            warnings += "$csv:$lineNo: 覆盖资源未过安全闸，回落官方图：" + override.resourcePath
        }
        val overrideSize = overridePath?.let { host.imageSize(it, null) }
        if (overridePath != null && (overrideSize == null || overrideSize.size < 2)) {
            warnings += "$csv:$lineNo: 覆盖资源打不开，回落官方图：$overridePath"
        }
        val useOverride = overridePath != null && overrideSize != null && overrideSize.size >= 2
        val path = if (useOverride) overridePath!! else officialPath

        val buffer = obtainBuffer(
            path, fileName, csv, lineNo, host, buffers, bufferLock, nextBufferId,
            useOverride, overrideSize, warnings,
        ) ?: return null

        var rx = 0
        var ry = 0
        var rw = buffer.width
        var rh = buffer.height
        var posX = 0
        var posY = 0
        var delay = 1000
        var destW = rw
        var destH = rh

        if (tokenCount >= 6) {
            val x = tokens[2].toIntOrNull()
            val y = tokens[3].toIntOrNull()
            val w = tokens[4].toIntOrNull()
            val h = tokens[5].toIntOrNull()
            if (x != null && y != null && w != null && h != null) {
                if (w <= 0 || h <= 0) {
                    warnings += "$csv:$lineNo: sprite $name 宽高非正"
                    return null
                }
                // Rectangle.IntersectsWith（`:321`）：只要求有交集，不要求完全落在父图内。
                val overlap = x < buffer.width && x + w > 0 && y < buffer.height && y + h > 0
                if (!overlap) {
                    warnings += "$csv:$lineNo: sprite $name 超出父图"
                    return null
                }
                rx = x
                ry = y
                rw = w
                rh = h
                destW = w
                destH = h
            }
            if (tokenCount >= 8) {
                val px = tokens[6].toIntOrNull()
                val py = tokens[7].toIntOrNull()
                if (px != null && py != null) {
                    posX = px
                    posY = py
                }
                if (tokenCount >= 9) {
                    val d = tokens[8].toIntOrNull()
                    if (d != null && d <= 0) {
                        warnings += "$csv:$lineNo: 动画 $name 帧间隔非正"
                        return null
                    }
                    // C# `int.TryParse(tokens[8], out result)` 解析失败会把 result **置 0**
                    // （不是保持初值 1000），随后 AddFrame 把 <= 0 夹到 1ms
                    // （AppContents.cs:340 / SpriteAnime.cs:72-76）。空列要照抄成 1ms。
                    delay = d ?: 0
                    if (tokenCount >= 11) {
                        val dw = tokens[9].toIntOrNull()
                        val dh = tokens[10].toIntOrNull()
                        if (dw != null && dh != null) {
                            destW = dw
                            destH = dh
                        }
                    }
                }
            }
        }

        if (currentAnime != null && currentAnime.name == name) {
            return Row.Frame(
                name,
                normalizedFrame(buffer, rx, ry, rw, rh, posX, posY, delay, currentAnime.width, currentAnime.height),
            )
        }
        return Row.Static(SpritePool.Sprite(name, destW, destH, buffer, rx, ry, rw, rh, posX, posY))
    }

    private fun trimString(s: String): String {
        var start = 0
        var end = s.length
        while (start < end && s[start].isWhitespace()) start++
        while (end > start && s[end - 1].isWhitespace()) end--
        return if (start == 0 && end == s.length) s else s.substring(start, end)
    }

    private fun trimRange(text: String, startIn: Int, endIn: Int): String {
        var start = startIn
        var end = endIn
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        return text.substring(start, end)
    }

    /**
     * 追加帧的裁剪口径（`SpriteAnime.AnimeFrame.Normalize`，`SpriteAnime.cs:24-36`）：
     * 把 `(Offset, SrcSize)` 与 `(0,0,DestBaseSize)` 求交，偏移取交集原点、源尺寸取交集尺寸
     * （源矩形 x/y **不动** —— 这是原版行为，照抄）。交集为空时保留帧但尺寸 0
     * （原版把 `BaseImage` 置 null，仍计入 `totaltime`，`SpriteAnime.cs:65-80`）。
     */
    private fun normalizedFrame(
        buffer: GraphicsBuffer,
        srcX: Int, srcY: Int, srcW: Int, srcH: Int,
        posX: Int, posY: Int, delay: Int,
        destW: Int, destH: Int,
    ): SpritePool.Frame {
        val left = maxOf(posX, 0)
        val top = maxOf(posY, 0)
        val right = minOf(posX + srcW, destW)
        val bottom = minOf(posY + srcH, destH)
        val w = if (right > left && bottom > top) right - left else 0
        val h = if (right > left && bottom > top) bottom - top else 0
        return SpritePool.Frame(buffer, srcX, srcY, w, h, left, top, if (delay <= 0) 1 else delay)
    }

    /**
     * C# `string.Split(',')`：保留结尾空列（`"a,b,,"` ⇒ `["a","b","",""]`）。
     *
     * Kotlin 的 `split(',')` 会吞掉结尾空串，列数一变，`tokens.size >= 9` 这类门就跟着变；
     * 而空列在原版里有语义：`int.TryParse("")` 失败会把帧间隔折成 1ms（AppContents.cs:340）。
     */
    /** C# `string.Split(',')`：保留结尾空列；只取前 11 列（parseRow 只消费到第 11 列）。 */
    private fun splitColumnsInto(line: String, out: Array<String>): Int {
        var count = 0
        var start = 0
        while (count < 11) {
            val comma = line.indexOf(',', start)
            if (comma < 0) {
                out[count++] = line.substring(start)
                break
            }
            out[count++] = line.substring(start, comma)
            start = comma + 1
        }
        return count
    }

    /** C# `File.ReadAllLines`：`\r\n` / `\r` / `\n` 都是换行，末尾换行不产生空行。 */
    private fun splitLines(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\r' || c == '\n') {
                out += text.substring(start, i)
                if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                start = i + 1
            }
            i++
        }
        if (start < text.length) out += text.substring(start)
        return out
    }

    private const val RESOURCE_CACHE_MAGIC = 0x45525443
    private const val RESOURCE_CACHE_VERSION = 1

    /** 紧凑字节读写器：绕开 DataInputStream.readUTF/writeUTF 的逐串解码器开销。 */
    private class CacheReader(private val b: ByteArray) {
        private var pos = 0
        fun readInt(): Int {
            if (pos + 4 > b.size) throw IllegalStateException("eof")
            val v = ((b[pos].toInt() and 0xFF) shl 24) or
                ((b[pos + 1].toInt() and 0xFF) shl 16) or
                ((b[pos + 2].toInt() and 0xFF) shl 8) or
                (b[pos + 3].toInt() and 0xFF)
            pos += 4
            return v
        }
        fun readByte(): Byte {
            if (pos >= b.size) throw IllegalStateException("eof")
            return b[pos++]
        }
        fun readUTF(): String {
            val n = readInt()
            if (n < 0 || pos + n > b.size) throw IllegalStateException("eof")
            val s = String(b, pos, n, Charsets.UTF_8)
            pos += n
            return s
        }
    }

    private class CacheWriter(private val out: ByteArrayOutputStream) {
        fun writeInt(v: Int) {
            out.write(v ushr 24)
            out.write(v ushr 16)
            out.write(v ushr 8)
            out.write(v)
        }
        fun writeByte(v: Int) { out.write(v) }
        fun writeUTF(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            out.write(bytes)
        }
        fun flush() {}
    }

    /** 恢复上次解析好的资源表（仅无覆盖表、宿主键一致时）；任何损坏回落完整解析。 */
    private fun loadResourceCache(
        pool: SpritePool,
        host: ResourceFileHost,
        key: String,
    ): Report? {
        val raw = host.readResourceCache() ?: return null
        return try {
            val din = CacheReader(raw)
            if (din.readInt() != RESOURCE_CACHE_MAGIC) return null
            if (din.readInt() != RESOURCE_CACHE_VERSION) return null
            if (din.readUTF() != key) return null
            val fileCount = din.readInt()
            val animeCount = din.readInt()
            val warningCount = din.readInt()
            if (fileCount < 0 || warningCount < 0 || warningCount > 1_000_000) return null
            val warnings = ArrayList<String>(warningCount)
            for (i in 0 until warningCount) warnings += din.readUTF()
            val bufferCount = din.readInt()
            if (bufferCount < 0 || bufferCount > 1_000_000) return null
            val buffers = ArrayList<GraphicsBuffer>(bufferCount)
            for (i in 0 until bufferCount) {
                val id = din.readInt()
                val w = din.readInt()
                val h = din.readInt()
                val path = din.readUTF()
                val created = GraphicsBuffer(id)
                if (!created.createDeferredFromFile(
                        w, h, path,
                        load = { host.readBytes(path)?.let { host.decode(path, it)?.pixels } },
                        region = { x, y, rw, rh ->
                            host.decodeRegion(path, x, y, rw, rh)?.let { img ->
                                if (img.width == rw && img.height == rh) img.pixels else null
                            }
                        },
                    )
                ) return null
                buffers += created
            }
            val spriteCount = din.readInt()
            if (spriteCount < 0 || spriteCount > 2_000_000) return null
            val sprites = ArrayList<SpritePool.Sprite>(spriteCount)
            for (i in 0 until spriteCount) {
                val name = din.readUTF()
                val width = din.readInt()
                val height = din.readInt()
                val type = din.readByte().toInt()
                if (type == 0) {
                    val buf = buffers.getOrNull(din.readInt()) ?: return null
                    val sx = din.readInt()
                    val sy = din.readInt()
                    val sw = din.readInt()
                    val sh = din.readInt()
                    val px = din.readInt()
                    val py = din.readInt()
                    sprites += SpritePool.Sprite(name, width, height, buf, sx, sy, sw, sh, px, py)
                } else if (type == 1) {
                    val frameCount = din.readInt()
                    if (frameCount < 0 || frameCount > 1_000_000) return null
                    val frames = ArrayList<SpritePool.Frame>(frameCount)
                    for (f in 0 until frameCount) {
                        val buf = buffers.getOrNull(din.readInt()) ?: return null
                        frames += SpritePool.Frame(
                            buf,
                            din.readInt(), din.readInt(), din.readInt(), din.readInt(),
                            din.readInt(), din.readInt(), din.readInt(),
                        )
                    }
                    sprites += SpritePool.Sprite(name, width, height, frames = frames)
                } else {
                    return null
                }
            }
            pool.putResourcesBatch(sprites)
            Report(fileCount, sprites.size, animeCount, warnings)
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveResourceCache(host: ResourceFileHost, key: String, outcome: LoadOutcome) {
        runCatching {
            val buffers = ArrayList<GraphicsBuffer>()
            val bufferIndex = IdentityHashMap<GraphicsBuffer, Int>()
            fun indexOf(buffer: GraphicsBuffer): Int {
                bufferIndex[buffer]?.let { return it }
                val idx = buffers.size
                buffers += buffer
                bufferIndex[buffer] = idx
                return idx
            }
            for (sprite in outcome.sprites) {
                val frames = sprite.frames
                if (frames != null) {
                    for (f in frames) indexOf(f.buffer)
                } else {
                    sprite.buffer?.let { indexOf(it) }
                }
            }
            val bos = ByteArrayOutputStream(256 * 1024)
            val out = CacheWriter(bos)
            out.writeInt(RESOURCE_CACHE_MAGIC)
            out.writeInt(RESOURCE_CACHE_VERSION)
            out.writeUTF(key)
            val report = outcome.report
            out.writeInt(report.fileCount)
            out.writeInt(report.animeCount)
            out.writeInt(report.warnings.size)
            for (w in report.warnings) out.writeUTF(w)
            out.writeInt(buffers.size)
            for (buf in buffers) {
                out.writeInt(buf.id)
                out.writeInt(buf.width)
                out.writeInt(buf.height)
                out.writeUTF(buf.fileSource ?: "")
            }
            out.writeInt(outcome.sprites.size)
            for (sprite in outcome.sprites) {
                out.writeUTF(sprite.name)
                out.writeInt(sprite.width)
                out.writeInt(sprite.height)
                val frames = sprite.frames
                if (frames == null) {
                    out.writeByte(0)
                    out.writeInt((sprite.buffer?.let { bufferIndex[it] } ?: -1))
                    out.writeInt(sprite.srcX)
                    out.writeInt(sprite.srcY)
                    out.writeInt(sprite.srcW)
                    out.writeInt(sprite.srcH)
                    out.writeInt(sprite.posX)
                    out.writeInt(sprite.posY)
                } else {
                    out.writeByte(1)
                    out.writeInt(frames.size)
                    for (f in frames) {
                        out.writeInt(bufferIndex[f.buffer] ?: -1)
                        out.writeInt(f.srcX)
                        out.writeInt(f.srcY)
                        out.writeInt(f.srcW)
                        out.writeInt(f.srcH)
                        out.writeInt(f.offsetX)
                        out.writeInt(f.offsetY)
                        out.writeInt(f.delayMs)
                    }
                }
            }
            out.flush()
            host.writeResourceCache(bos.toByteArray())
        }
    }
}
