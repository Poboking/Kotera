package com.kotera.port.render.api

import com.kotera.port.render.frame.HitPolicy
import com.kotera.port.render.frame.LayerKind

/**
 * RT2SCREENS 确定性行式编解码（v1 / v2 双版本）。
 *
 * 线格式：首行魔数，随后固定顺序的 package / count 两行头；两行头之后可有根级
 * takeover 属性与根级 theme 属性（都只允许在首个 screen 行之前）；每个屏一个块，
 * 块内固定 screen / match / claim 若干 / end 行序，块间按 screenId 升序。
 * 字段一律单空格分隔，禁止空行、行首行尾空格与制表符。任何结构违规都抛
 * [ScreenManifestFormatException] 并点名行号，整包拒载。
 *
 * 版本标记按「侧车里是否真有新属性」选，不按编码器版本选：v2 才允许根级 theme 属性，
 * 因此只有声明了 theme 的 manifest 才写 [MAGIC_V2]；没声明 theme 的一律逐字节等同 v1。
 * 解码两个版本都认，v1 里出现 theme 行则整包拒载并点名「应升 v2」——旧内核读新侧车
 * 会把它当未知段标记拒载（本对象 v1 的解析面同样如此），所以版本标记必须跟着属性走，
 * 不能靠宿主版本号兜。反过来 v2 里没写 theme 行是合法的（属性可缺省），解码得 null。
 *
 * hud 是预留节点（W4B）：声明 hud 段、screen hud 块或 claim hud 认领的 manifest
 * 一律拒载并点名原因，不做静默忽略、也不降级成空列表。
 *
 * C 档：encode/decode 依赖 java.lang.Long.parseUnsignedLong 与 toHexString（16 位无符号十六进制）；
 * iOS 侧需补 kotlin.ULong 解析/格式化端口（JVM 上为同一无符号语义）。
 */
object ScreenManifestCodec {
    /** v1：只有 takeover 一个根级属性。 */
    const val MAGIC: String = "RT2SCREENS/1"

    /** v2：在 v1 基础上增加根级 theme 属性（其余字节布局不变）。 */
    const val MAGIC_V2: String = "RT2SCREENS/2"

    private const val ROOT_TAKEOVER_PREFIX = "takeover="
    private const val ROOT_THEME_PREFIX = "theme="
    private const val TAG_SCREEN = "screen "
    private const val TAG_CLAIM = "claim "
    private const val TAG_END = "end"
    private const val SHAPE_HASH_HEX_WIDTH = 16
    private const val SHAPE_HASH_RADIX = 16

    private const val HEADER_MIN_LINES = 3
    private const val HEADER_PACKAGE_LINE = 2
    private const val HEADER_COUNT_LINE = 3
    private const val DECL_START_INDEX = 3

    private const val MATCH_FUNCTION_GROUP = 1
    private const val MATCH_MIN_ROWS_GROUP = 2
    private const val MATCH_HAS_SHAPE_GROUP = 3
    private const val MATCH_SHAPE_HEX_GROUP = 4

    private const val CLAIM_ROLE_GROUP = 1
    private const val CLAIM_SUFFIX_GROUP = 2
    private const val CLAIM_INSTANCE_GROUP = 3
    private const val CLAIM_LAYER_GROUP = 4
    private const val CLAIM_PRIORITY_GROUP = 5
    private const val CLAIM_HIT_GROUP = 6
    private const val CLAIM_TEMPLATE_GROUP = 7
    private const val CLAIM_MAX_ROWS_GROUP = 8

    private val countPattern = Regex("count (\\d{1,3})")

    private val matchPattern = Regex("match (\\*|[A-Z][A-Z0-9_]*\\*?) (\\d{1,3}) ([01])(?: ([0-9a-f]{16}))?")
    private val claimPattern = Regex(
        "claim (status|panel|header|stepper|buttons|text) \"([^\"\\s]{0,32})\" " +
            "(-?\\d{1,3}) (base|panel|decor) (\\d{1,3}) (swallow|forward) " +
            "([a-z_]{1,32}) (\\d{1,3})",
    )
    private val packagePattern = Regex("package [A-Za-z0-9._-]{1,64}")

    /**
     * 根级属性行识别：键名大小写不敏感，值与一对双引号的归一仍只经
     * [PackageScreenManifest.parseTakeover] 一处。
     */
    private fun rootTakeoverRaw(line: String): String? = rootAttributeRaw(line, ROOT_TAKEOVER_PREFIX)

    /** 根级 theme 属性行识别；归一仍只经 [PackageScreenManifest.parseTheme] 一处。 */
    private fun rootThemeRaw(line: String): String? = rootAttributeRaw(line, ROOT_THEME_PREFIX)

    private fun rootAttributeRaw(line: String, prefix: String): String? =
        if (line.length >= prefix.length && line.regionMatches(0, prefix, 0, prefix.length, ignoreCase = true)) {
            line.substring(prefix.length)
        } else {
            null
        }

    /**
     * 编码为确定性文本；末尾固定一个换行。
     *
     * 版本标记跟着属性走：没声明根级 theme 的 manifest 输出逐字节等同 v1（旧内核照旧能读），
     * 声明了才写 [MAGIC_V2]。属性值词法非法（[PackageScreenManifest.parseTheme] 归一为 null
     * 而作者确实写了值）按格式错误拒载，不静默丢掉作者意图。
     */
    fun encode(manifest: PackageScreenManifest): String {
        val violations = ScreenDeclValidator.validate(manifest)
        if (violations.isNotEmpty()) {
            throw ScreenManifestFormatException(0, violations.first())
        }
        val theme = PackageScreenManifest.parseTheme(manifest.theme)
        if (theme == null && manifest.theme != null) {
            throw ScreenManifestFormatException(0, "根级 theme 属性值非法：" + manifest.theme)
        }
        val out = StringBuilder()
        out.append(if (theme == null) MAGIC else MAGIC_V2).append('\n')
        out.append("package ").append(manifest.packageId).append('\n')
        out.append("count ").append(manifest.screens.size).append('\n')
        PackageScreenManifest.parseTakeover(manifest.takeover)?.let { takeover ->
            out.append(ROOT_TAKEOVER_PREFIX).append('"').append(takeover).append("\"\n")
        }
        theme?.let { out.append(ROOT_THEME_PREFIX).append('"').append(it).append("\"\n") }
        manifest.screens.sortedBy { it.screenId }.forEach { appendDecl(out, it) }
        return out.toString()
    }

    /**
     * 解码并做全量结构校验；任一违规抛带行号的异常。
     *
     * 根级 takeover 属性只允许出现在首个 screen 行之前：未知值与非法位置都不拒载，一律按
     * 未声明处理，并逐条回调 [onDiagnostic]（本对象不决定日志面）。
     *
     * 根级 theme 属性同一位置约束，但**版本闸**不同：它只属于 [MAGIC_V2]，v1 侧车写它要拒载
     * （点名应升 v2），否则「旧内核静默忽略未知根属性」就成了隐形的兼容谎言；位置非法与重复
     * 与 takeover 同档（只诊断、按首行为准），词法非法（[PackageScreenManifest.parseTheme]
     * 归一为 null）则拒载点名行号——词法错是格式错，语义未知（合法 token 但词表里没有）留给宿主闭集。
     *
     * @param text 侧车原文
     * @param onDiagnostic 非拒载型诊断回调（缺省丢弃）
     */
    fun decode(text: String, onDiagnostic: (String) -> Unit = {}): PackageScreenManifest {
        val lines = splitChecked(text)
        val header = parseHeader(lines)
        val packageId = header.packageId
        val count = header.count
        val screens = ArrayList<RenderDecl>()
        val scan = TakeoverScan()
        val themeScan = ThemeScan(header.themeDeclarable)
        var index = DECL_START_INDEX
        var previousId: String? = null
        while (index < lines.size) {
            val rawTakeover = rootTakeoverRaw(lines[index])
            if (rawTakeover != null) {
                consumeTakeoverLine(rawTakeover, index + 1, screens.isNotEmpty(), scan, onDiagnostic)
                index += 1
                continue
            }
            val rawTheme = rootThemeRaw(lines[index])
            if (rawTheme != null) {
                consumeThemeLine(
                    raw = rawTheme,
                    lineNumber = index + 1,
                    hasScreens = screens.isNotEmpty(),
                    scan = themeScan,
                    onDiagnostic = onDiagnostic,
                )
                index += 1
                continue
            }
            if (!lines[index].startsWith(TAG_SCREEN)) {
                if (isReservedHudSegment(lines[index])) {
                    fail(index + 1, ScreenDeclValidator.reservedHudViolation())
                }
                fail(index + 1, "未知段标记：${lines[index]}")
            }
            val screenId = lines[index].removePrefix(TAG_SCREEN)
            if (screenId == ScreenDeclValidator.RESERVED_HUD_NODE) {
                fail(index + 1, ScreenDeclValidator.reservedHudViolation())
            }
            if (previousId != null && previousId >= screenId) {
                fail(index + 1, "屏块未按 screenId 升序或重复：$screenId")
            }
            val parsed = parseDecl(screenId, lines, index + 1)
            screens += parsed.first
            previousId = screenId
            index = parsed.second
        }
        if (screens.size != count) {
            fail(HEADER_COUNT_LINE, "count 与实际屏数不符：$count 对 ${screens.size}")
        }
        val manifest = PackageScreenManifest(packageId, screens, scan.value, themeScan.value)
        val violations = ScreenDeclValidator.validate(manifest)
        if (violations.isNotEmpty()) {
            fail(1, violations.first())
        }
        return manifest
    }

    /** 头部三行（魔数 / package / count）+ 版本闸：只有 v2 允许根级 theme 属性。 */
    private class Header(val packageId: String, val count: Int, val themeDeclarable: Boolean)

    private fun parseHeader(lines: List<String>): Header {
        if (lines.size < HEADER_MIN_LINES) {
            fail(1, "头部不完整")
        }
        val themeDeclarable = when (lines[0]) {
            MAGIC -> false
            MAGIC_V2 -> true
            else -> fail(1, "魔数或版本未知")
        }
        if (!packagePattern.matches(lines[1])) {
            fail(HEADER_PACKAGE_LINE, "头部缺少合法的 package 行")
        }
        val countMatch = countPattern.matchEntire(lines[HEADER_COUNT_LINE - 1])
            ?: fail(HEADER_COUNT_LINE, "头部缺少合法的 count 行")
        return Header(lines[1].removePrefix("package "), countMatch.groupValues[1].toInt(), themeDeclarable)
    }

    /** 根级 takeover 的扫描态：首行有效值为准，后续重复只诊断。 */
    private class TakeoverScan(var value: String? = null, var seen: Boolean = false)

    /**
     * 根级 theme 的扫描态：首行有效值为准，后续重复只诊断。
     *
     * [declarable] 是头部版本闸（v2 才允许 theme），与扫描态同生共死 —— 放进这里而不是单开一个形参，
     * 是因为它只在这一次 decode 里有效，且消费函数已经到 detekt 的形参上限（LongParameterList）。
     */
    private class ThemeScan(
        val declarable: Boolean,
        var value: String? = null,
        var seen: Boolean = false,
    )

    /**
     * 消费一行根级 takeover 属性：位置非法与重复都不拒载，只回调诊断。
     *
     * @param raw 属性原文（未解析档位值）
     * @param lineNumber 1 基行号（报错面）
     * @param hasScreens 该行之前是否已出现过 screen 块
     */
    private fun consumeTakeoverLine(
        raw: String,
        lineNumber: Int,
        hasScreens: Boolean,
        scan: TakeoverScan,
        onDiagnostic: (String) -> Unit,
    ) {
        when {
            hasScreens -> onDiagnostic("第 $lineNumber 行根级 takeover 属性位置非法（必须在首个 screen 行之前），按未声明处理")
            scan.seen -> onDiagnostic("第 $lineNumber 行根级 takeover 属性重复，按首行为准")
            else -> {
                scan.seen = true
                scan.value = PackageScreenManifest.parseTakeover(raw)
                if (scan.value == null) {
                    onDiagnostic("第 $lineNumber 行根级 takeover 属性值未知：$raw，按未声明处理")
                }
            }
        }
    }

    /**
     * 消费一行根级 theme 属性。
     *
     * 与 takeover 的差别只有两处：版本闸（v1 直接拒载）与词法闸（归一失败拒载并点名行号）。
     * 位置非法与重复仍按 takeover 的口径只诊断——那是「放错地方」，改位置就能修，不必连坐整包。
     *
     * @param raw 属性原文（未解析 token）
     * @param lineNumber 1 基行号（报错面）
     * @param hasScreens 该行之前是否已出现过 screen 块
     */
    private fun consumeThemeLine(
        raw: String,
        lineNumber: Int,
        hasScreens: Boolean,
        scan: ThemeScan,
        onDiagnostic: (String) -> Unit,
    ) {
        if (!scan.declarable) {
            fail(lineNumber, "v1 侧车不得声明根级 theme 属性（应写 " + MAGIC_V2 + "）")
        }
        when {
            hasScreens -> onDiagnostic(
                "第 " + lineNumber + " 行根级 theme 属性位置非法（必须在首个 screen 行之前），按未声明处理",
            )
            scan.seen -> onDiagnostic("第 " + lineNumber + " 行根级 theme 属性重复，按首行为准")
            else -> {
                scan.seen = true
                scan.value = PackageScreenManifest.parseTheme(raw)
                    ?: fail(lineNumber, "根级 theme 属性值非法：" + raw)
            }
        }
    }

    private fun appendDecl(out: StringBuilder, decl: RenderDecl) {
        out.append(TAG_SCREEN).append(decl.screenId).append('\n')
        out.append("match ").append(decl.match.function).append(' ')
            .append(decl.match.minRows).append(' ').append(if (decl.match.shapeHash == null) 0 else 1)
        decl.match.shapeHash?.let { out.append(' ').append(shapeHashHex(it)) }
        out.append('\n')
        decl.claims.forEach { out.append(claimLine(it)) }
        out.append(TAG_END).append('\n')
    }

    private fun claimLine(claim: FragmentClaimDecl): String {
        val template = claim.content as? RenderContent.Template
            ?: fail(0, "自定义渲染体不可编码为磁盘声明")
        return buildString {
            append(TAG_CLAIM)
            append(claim.role.wireName).append(' ')
            append('"').append(claim.roleSuffix).append("\" ")
            append(claim.instance).append(' ')
            append(claim.layer.wireName).append(' ')
            append(claim.priority).append(' ')
            append(claim.hitPolicy.wireName).append(' ')
            append(template.template.wireName).append(' ')
            append(template.maxRows)
            append('\n')
        }
    }

    private fun parseDecl(screenId: String, lines: List<String>, start: Int): Pair<RenderDecl, Int> {
        if (start >= lines.size) {
            fail(start + 1, "屏块未闭合")
        }
        val match = parseMatch(lines[start], start + 1)
        var index = start + 1
        val claims = ArrayList<FragmentClaimDecl>()
        while (index < lines.size && lines[index].startsWith(TAG_CLAIM)) {
            if (claims.size >= ScreenDeclValidator.MAX_CLAIMS_PER_SCREEN) {
                fail(index + 1, "单屏认领数超过 ${ScreenDeclValidator.MAX_CLAIMS_PER_SCREEN}")
            }
            claims += parseClaim(lines[index], index + 1)
            index += 1
        }
        if (claims.isEmpty()) {
            fail(index + 1, "屏 $screenId 未声明任何片段")
        }
        if (index >= lines.size || lines[index] != TAG_END) {
            fail(index + 1, "屏块未以 end 收口")
        }
        return RenderDecl(screenId, match, claims) to (index + 1)
    }

    private fun parseMatch(line: String, lineNumber: Int): ScreenMatch {
        val matched = matchPattern.matchEntire(line) ?: fail(lineNumber, "match 行格式非法：$line")
        val groups = matched.groupValues
        val hasShape = groups[MATCH_HAS_SHAPE_GROUP] == "1"
        val shapeHex = groups[MATCH_SHAPE_HEX_GROUP]
        if (hasShape && shapeHex.isEmpty()) {
            fail(lineNumber, "match 行声明有 shapeHash 但缺指纹")
        }
        if (!hasShape && shapeHex.isNotEmpty()) {
            fail(lineNumber, "match 行未声明 shapeHash 却带指纹")
        }
        // encode 侧用 java.lang.Long.toHexString（16 位无符号），高位为 1 的哈希会写成
        // `8…`/`f…` 开头；decode 必须同口径按**无符号**解析，否则合法的自产声明在解码时
        // 抛 NumberFormatException，被宿主折成整包拒载（R02 的 round-trip 不对称）。
        val shapeHash = if (hasShape) java.lang.Long.parseUnsignedLong(shapeHex, SHAPE_HASH_RADIX) else null
        return ScreenMatch(
            function = groups[MATCH_FUNCTION_GROUP],
            minRows = groups[MATCH_MIN_ROWS_GROUP].toInt(),
            shapeHash = shapeHash,
        )
    }

    private fun parseClaim(line: String, lineNumber: Int): FragmentClaimDecl {
        if (isReservedHudClaim(line)) {
            fail(lineNumber, ScreenDeclValidator.reservedHudViolation())
        }
        val matched = claimPattern.matchEntire(line) ?: fail(lineNumber, "claim 行格式非法：$line")
        val groups = matched.groupValues
        val roleWire = groups[CLAIM_ROLE_GROUP]
        val role = FragmentRole.fromWire(roleWire) ?: fail(lineNumber, "未知片段角色：$roleWire")
        val layerWire = groups[CLAIM_LAYER_GROUP]
        val layer = LayerKind.entries.firstOrNull { it.wireName == layerWire }
            ?: fail(lineNumber, "未知图层：$layerWire")
        val hitWire = groups[CLAIM_HIT_GROUP]
        val hitPolicy = HitPolicy.entries.firstOrNull { it.wireName == hitWire }
            ?: fail(lineNumber, "未知命中策略：$hitWire")
        val templateWire = groups[CLAIM_TEMPLATE_GROUP]
        val template = RenderTemplate.fromWire(templateWire) ?: fail(lineNumber, "未知模板：$templateWire")
        return FragmentClaimDecl(
            role = role,
            roleSuffix = groups[CLAIM_SUFFIX_GROUP],
            instance = groups[CLAIM_INSTANCE_GROUP].toInt(),
            layer = layer,
            priority = groups[CLAIM_PRIORITY_GROUP].toInt(),
            hitPolicy = hitPolicy,
            content = RenderContent.Template(
                template = template,
                maxRows = groups[CLAIM_MAX_ROWS_GROUP].toInt(),
            ),
        )
    }

    /**
     * 预留 hud 段标记：行内容为 hud，或 hud 后接一个空格与内容。
     *
     * 线格式顶层只允许 screen 块；作者若按 HUD 键值节点写法声明，必须落进「预留字段」
     * 诊断，而不是笼统的「未知段标记」——后者分不清是拼错还是本版未支持。
     */
    private fun isReservedHudSegment(line: String): Boolean {
        val node = ScreenDeclValidator.RESERVED_HUD_NODE
        return line == node || line.startsWith(node + " ")
    }

    /** 预留 hud 认领行：claim hud 或 claim hud 后接内容。判据在角色词元上，不依赖行内其余字段。 */
    private fun isReservedHudClaim(line: String): Boolean {
        val head = TAG_CLAIM + ScreenDeclValidator.RESERVED_HUD_NODE
        return line == head || line.startsWith(head + " ")
    }

    private fun splitChecked(text: String): List<String> {
        if (text.indexOf('\r') >= 0) {
            fail(1, "禁止 CR 行尾")
        }
        if (text.startsWith("\uFEFF")) {
            fail(1, "禁止 BOM")
        }
        val body = if (text.endsWith("\n")) text.dropLast(1) else text
        if (body.isEmpty()) {
            fail(1, "空文件")
        }
        val lines = body.split('\n')
        lines.forEachIndexed { index, line ->
            if (line.isEmpty()) {
                fail(index + 1, "禁止空行")
            }
            if (line.startsWith(" ") || line.endsWith(" ")) {
                fail(index + 1, "禁止行首或行尾空格")
            }
            if (line.indexOf('\t') >= 0) {
                fail(index + 1, "禁止制表符")
            }
        }
        return lines
    }

    private fun shapeHashHex(value: Long): String =
        java.lang.Long.toHexString(value).padStart(SHAPE_HASH_HEX_WIDTH, '0')

    private fun fail(lineNumber: Int, detail: String): Nothing = throw ScreenManifestFormatException(lineNumber, detail)
}

/**
 * RT2SCREENS/1 结构异常，lineNumber 为 1 基行号；0 表示非行定位（如编码入参非法）。
 */
class ScreenManifestFormatException(
    val lineNumber: Int,
    val detail: String,
) : IllegalArgumentException(
    if (lineNumber > 0) "RT2SCREENS 第 $lineNumber 行：$detail" else "RT2SCREENS 声明非法：$detail",
)
