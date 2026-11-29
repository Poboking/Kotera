package com.eratw.port.core.screen

import com.eratw.port.core.host.ConsoleOption
import com.eratw.port.core.host.LineBufferConsoleSink

/**
 * 一行在**屏识别**口径下的稳定结构类别（HYBRID-UI-1 / W1）。
 *
 * 类别只回答「这一行承担什么角色」，不回答「它写了什么」：同屏数值变化、角色名换人、
 * 颜色块换色都必须落回同一个类别，否则 [ScreenKey] 的跨帧稳定性会被正文噪声打穿。
 * 判定顺序见 [ScreenKeyBuilder.classify]（空行 → 分隔线 → 标题 → 键值 → 步进 → 按钮 → 正文）。
 */
enum class RowShape {
    /** 空白行（含纯空白）。 */
    EMPTY,

    /** 纯分隔线：整行只由横线类字符组成，长度不小于 2。 */
    DIVIDER,

    /**
     * 标题行：以【◆■● 这类框符或项目符开头，且**行内没有控件**。
     *
     * 带控件的标题形状行不是标题：真帧里 `□ 能力 □` 这类分区标题本身带按钮
     * （CUSTOM_TERMINAL 的 162/163/164/165 号按钮），按钮必须留在按钮行里可点。
     */
    HEADER,

    /** 键值行：无按钮且前 40 个半角格内出现冒号（含全角）。 */
    KEY_VALUE,

    /** 步进行：1–2 个按钮，且全部是加减/箭头一类的步进标记。 */
    STEPPER,

    /** 按钮行：至少一个按钮，但不是步进行。 */
    BUTTON_ROW,

    /** 其余非空正文行。 */
    TEXT,
}

/**
 * 一行屏内容的只读 DTO（W1 的跨模块交接形）。
 *
 * @property text 该行的可见正文（半角格口径的字符序列，不含换行）。
 * @property controls 落在该行上的按钮/选项控件，列坐标是引擎半角格、区间半开。
 */
data class ScreenRow(
    val text: String,
    val controls: List<ScreenRowControl> = emptyList(),
)

/**
 * 一个行内控件的只读投影。
 *
 * @property label 显示标签（玩家看到的字）。
 * @property submitValue 提交值（点击后进输入队列的那一份）。
 * @property colStart 起始列（半角格，含）。
 * @property colEnd 结束列（半角格，不含）；-1 表示未知。
 */
data class ScreenRowControl(
    val label: String,
    val submitValue: String,
    val colStart: Int = -1,
    val colEnd: Int = -1,
)

/**
 * 一屏的**结构指纹**（P1-1 屏指纹解耦后分两级）。
 *
 * 字段口径（HYBRID-UI-1 / HYBRID-UI-W3B 契约）：
 * - [function] 取引擎的当前函数键（大写），跨帧不变；
 * - [shapeHash] 只由「函数键 + 逐行形状序号」决定，**不混入任何正文**：正文变而形状不变时
 *   它不变，于是依赖结构的片段身份（[stableId]）跨滚屏、数值刷新与文本替换保持稳定；
 * - [contentHash] 在形状之上再混入归一化正文（见 [ScreenKeyBuilder.normalize]），用来区分
 *   「同一结构、不同内容」的屏；缺省等于 [shapeHash]，因此三参构造仍向后兼容；
 * - [rows] 保留逐行形状，供片段提取与报告解释用。
 *
 * 哈希不读时钟、不读随机源、不依赖集合迭代顺序，因此同一输入在任何进程里都得到同一值。
 *
 * @property function 当前函数键（大写）。
 * @property shapeHash 归一化形状序列的 64-bit 指纹（不含正文）。
 * @property rows 逐行结构类别。
 * @property contentHash 形状 + 归一回正文的 64-bit 指纹。
 */
data class ScreenKey(
    val function: String,
    val shapeHash: Long,
    val rows: List<RowShape>,
    val contentHash: Long = shapeHash,
) {
    /**
     * 可读稳定标识：函数键 + 16 进制形状指纹（无符号表示，避免负数歧义）。
     *
     * 片段层把它当标识前缀用；只作标识，不参与仲裁优先级。**正文变化不改变它** ——
     * 这是 P1-1 要的稳定性：同一角色的槽位不会因为数字刷新而换宿主。
     */
    val stableId: String get() = function + "@" + shapeHash.toULong().toString(HEX_RADIX)

    /**
     * 结构 + 内容版本的可读标识：stableId + 内容指纹。
     *
     * 与 [stableId] 的分工：稳定身份按结构认人，内容版本按正文认帧。需要「正文一变就失效」
     * 的时效性声明（缓存、按内容作用域的外部片段声明）用本字段；需要跨正文存活的槽位用
     * [stableId]。缺省 contentHash 等于 shapeHash 时后缀与形状指纹同值，两种口径不冲突。
     */
    val contentId: String
        get() = stableId + CONTENT_ID_SEPARATOR + contentHash.toULong().toString(HEX_RADIX)

    /**
     * 按行形状估算的结构片段数：连续同形状的非空、非分隔行算一段。
     *
     * 这是 W1 报告用的**上界估计**（渲染层 FragmentExtractor 会把标题/步进/按钮/正文
     * 再按语义合并），不参与任何门控。
     */
    val structuralFragments: Int get() = countStructuralFragments(rows)
}

/** FNV-1a 64-bit 偏移基。 */
private const val FNV_OFFSET = -3750763034362895579L

/** FNV-1a 64-bit 素数。 */
private const val FNV_PRIME = 1099511628211L

/** 行间分隔字节（哈希喂料用）。 */
private const val ROW_SEPARATOR = 0x1E

/** 字段间分隔字节（哈希喂料用）。 */
private const val FIELD_SEPARATOR = 0x1F

/** 结构标识与内容指纹之间的分隔符（[ScreenKey.contentId]）。 */
private const val CONTENT_ID_SEPARATOR = "#"

/** 键值判定允许的冒号最大列位（半角格）。 */
private const val KEY_VALUE_COLON_MAX = 40

/** 单字节掩码：FNV 喂料按 UTF-16 码元拆低/高字节。 */
private const val BYTE_MASK = 0xFF

/** 取 UTF-16 码元高字节的右移位数。 */
private const val HIGH_BYTE_SHIFT = 8

/** 稳定标识输出的进制基数。 */
private const val HEX_RADIX = 16

/**
 * 分隔线条目：横线、等号、下划线、日文长音、星号等。
 *
 * 星号是 4.981 语料的真实分隔线：SHOW_USERCOM 首行是整行 `*`
 * （`docs/agent/RECON-HYBRID-W3-RUNTIME-SCREENS.md` 的 864 行实测），不补会被判成正文，
 * 让上方按钮行与下方正文连成一片。
 */
private const val DIVIDER_CHARS = "─━═=-_―—‐‑‒–−ー┄┈┅┉┊┋＝*"

/** 标题行首字符。 */
private const val HEADER_PREFIXES = "【◆■◇□●○▲★☆◎※"

/** 步进按钮的标记集合（去括号后比较）。 */
private val STEPPER_MARKS = setOf(
    "+", "-", "＋", "－", "▲", "▼", "◀", "▶", "←", "→", "↑", "↓", "＜", "＞", "<", ">",
)

/** 时间：时:分 或 时:分:秒，允许全角冒号与全角数字。 */
private val TIME_PATTERN = Regex("[0-9０-９]{1,2}[:：][0-9０-９]{2}(?:[:：][0-9０-９]{2})?")

/** 颜色字面量：井号 + 3–8 位十六进制。 */
private val COLOR_PATTERN = Regex("#[0-9A-Fa-f]{3,8}")

/** 按钮序号：方括号里已经被数字归一化成的井号串。 */
private val ORDINAL_PATTERN = Regex("\\[#+\\]")

/** 角色名标签：冒号后的值整体脱敏。 */
private val NAME_LABEL_PATTERN = Regex("(名前|なまえ|呼び名|NAME|Name|name)([：:])(\\S+)")

/** 颜色块：连续两个及以上的实心方块。 */
private val COLOR_SWATCH_PATTERN = Regex("■{2,}")

/** 连续空白压成单空格。 */
private val SPACE_PATTERN = Regex("\\s+")

/**
 * 从「函数键 + 行内容」构建 [ScreenKey] 的纯函数集合（W1）。
 *
 * 输入来自三板：
 * 1. 生产侧的已发布帧：DisplayLine 快照 + 已发布选项，选项按行列坐标对齐到行；
 * 2. [ScreenRow] 列表：已归一的跨模块 DTO；
 * 3. 纯文本行列表（[buildTexts]）：报告与单测里的最小构造。
 *
 * 全部无副作用、无线程状态；同一输入必得同一输出。
 */
object ScreenKeyBuilder {

    /**
     * 从生产帧构建：DisplayLine 快照 + 已发布选项。
     *
     * 选项没有行号，按「同行列区间 + 标签」对齐到 DisplayLine 的按钮；列区间对不上时退化为
     * 按钮自身的标签与提交值。对齐失败只影响标签文案，不影响行形状（形状看按钮数量）。
     *
     * @param functionKey 当前函数键。
     * @param frame 已发布帧的行快照。
     * @param options 已发布选项（可为空）。
     * @param names 需要脱敏的角色名集合；按出现即替换为 @name。
     * @return 该帧的屏结构指纹。
     */
    fun build(
        functionKey: String,
        frame: List<LineBufferConsoleSink.DisplayLine>,
        options: List<ConsoleOption> = emptyList(),
        names: Set<String> = emptySet(),
    ): ScreenKey {
        val rows = frame.map { line ->
            val text = line.segments.joinToString("") { it.text }
            val controls = line.buttons.map { button ->
                val option = options.firstOrNull {
                    it.startCol == button.startCol && it.endCol == button.endCol && it.label == button.label
                } ?: options.firstOrNull {
                    it.startCol == button.startCol && it.endCol == button.endCol
                }
                ScreenRowControl(
                    label = option?.label ?: button.label.orEmpty(),
                    submitValue = option?.submitValue ?: button.value.toString(),
                    colStart = button.startCol,
                    colEnd = button.endCol,
                )
            }
            ScreenRow(text, controls)
        }
        return build(functionKey, rows, names)
    }

    /**
     * 从行 DTO 构建。
     *
     * @param functionKey 当前函数键。
     * @param rows 行 DTO 序列。
     * @param names 需要脱敏的角色名集合。
     * @return 该帧的屏结构指纹。
     */
    fun build(functionKey: String, rows: List<ScreenRow>, names: Set<String> = emptySet()): ScreenKey {
        val normalized = rows.map { ScreenRow(normalize(it.text, names), it.controls) }
        val shapes = normalized.map { classify(it) }
        var shapeHash = FNV_OFFSET
        shapeHash = mixText(shapeHash, functionKey)
        shapeHash = mixByte(shapeHash, FIELD_SEPARATOR)
        var contentHash = shapeHash
        for (index in normalized.indices) {
            val ordinal = shapes[index].ordinal
            shapeHash = mixByte(shapeHash, ordinal)
            shapeHash = mixByte(shapeHash, ROW_SEPARATOR)
            contentHash = mixByte(contentHash, ordinal)
            contentHash = mixText(contentHash, normalized[index].text)
            contentHash = mixByte(contentHash, ROW_SEPARATOR)
        }
        return ScreenKey(functionKey, shapeHash, shapes, contentHash)
    }

    /**
     * 从纯文本行构建（无控件；按钮行无法识别，按正文处理）。
     *
     * @param functionKey 当前函数键。
     * @param texts 可见行正文。
     * @param names 需要脱敏的角色名集合。
     * @return 该帧的屏结构指纹。
     */
    fun buildTexts(functionKey: String, texts: List<String>, names: Set<String> = emptySet()): ScreenKey =
        build(functionKey, texts.map { ScreenRow(it) }, names)

    /**
     * 判定一行结构类别（纯函数，行 DTO 版本）。
     *
     * @param row 行 DTO。
     * @return 结构类别。
     */
    fun classify(row: ScreenRow): RowShape = classify(row.text, row.controls)

    /**
     * 判定一行结构类别（纯函数）。
     *
     * 顺序即优先级：空行 → 分隔线 → 标题（仅无控件行）→ 键值 → 步进 → 按钮 → 正文。
     *
     * @param text 行正文（可以是原始未归一化文本）。
     * @param controls 行内控件。
     * @return 结构类别。
     */
    fun classify(text: String, controls: List<ScreenRowControl> = emptyList()): RowShape {
        val trimmed = text.trim()
        return when {
            text.isBlank() -> RowShape.EMPTY
            isDivider(trimmed) -> RowShape.DIVIDER
            // G5：标题前缀只在**没有控件**时算标题。带按钮的 `□ 能力 □` 是四个编辑区的
            // 分区标题行 + 行内按钮（CUSTOM_TERMINAL 真帧 21/30/34/44 行），若先按首字符
            // 判 HEADER，这一行的按钮会被标题形状吞掉，下游分组与命中都找不到它们。
            controls.isEmpty() && HEADER_PREFIXES.indexOf(trimmed.first()) >= 0 -> RowShape.HEADER
            controls.isEmpty() && isKeyValue(trimmed) -> RowShape.KEY_VALUE
            controls.isNotEmpty() && controls.size <= 2 &&
                controls.all { isStepperMark(it.label) } -> RowShape.STEPPER
            controls.isNotEmpty() -> RowShape.BUTTON_ROW
            else -> RowShape.TEXT
        }
    }

    /**
     * 归一化一行正文：脱敏动态数字、角色名、颜色、时间、按钮序号，并压缩空白。
     *
     * 顺序有讲究：先按已知角色名替换，再按「名前：」标签整体脱敏，然后时间 → 颜色 →
     * 序号 → 数字（数字放后面，避免把颜色字面量的十六进制位先打碎）。
     *
     * @param text 原始行正文。
     * @param names 已知角色名集合。
     * @return 可稳定哈希的归一文。
     */
    fun normalize(text: String, names: Set<String> = emptySet()): String {
        var out = text
        for (name in names.sortedWith(compareByDescending<String> { it.length }.thenBy { it })) {
            if (name.isBlank()) continue
            out = out.replace(name, "@name")
        }
        out = NAME_LABEL_PATTERN.replace(out, "$1$2@name")
        out = TIME_PATTERN.replace(out, "@time")
        out = COLOR_SWATCH_PATTERN.replace(out, "@color")
        out = COLOR_PATTERN.replace(out, "@color")
        out = collapseDigits(out)
        out = ORDINAL_PATTERN.replace(out, "[#]")
        out = SPACE_PATTERN.replace(out, " ")
        return out.trim()
    }

}

/** 纯分隔线判定。 */
private fun isDivider(text: String): Boolean =
    text.length >= 2 && text.all { DIVIDER_CHARS.indexOf(it) >= 0 }

/** 键值行判定：冒号不在首位、不晚于第 40 格。 */
private fun isKeyValue(text: String): Boolean {
    val index = text.indexOfFirst { it == ':' || it == '：' }
    return index in 1..KEY_VALUE_COLON_MAX
}

/** 步进标记判定：去括号后落在标记集合里。 */
private fun isStepperMark(label: String): Boolean {
    val trimmed = label.trim().trim('[', ']', '【', '】', '(', ')', '（', '）')
    return trimmed in STEPPER_MARKS
}

/** 数字串（含全角）整体压成单个井号。 */
private fun collapseDigits(text: String): String {
    val out = StringBuilder(text.length)
    var inDigits = false
    for (ch in text) {
        val digit = ch in '0'..'9' || ch in '０'..'９'
        if (digit) {
            if (!inDigits) {
                out.append('#')
                inDigits = true
            }
        } else {
            out.append(ch)
            inDigits = false
        }
    }
    return out.toString()
}

/** FNV-1a 喂一个字节。 */
private fun mixByte(hash: Long, value: Int): Long =
    (hash xor (value.toLong() and BYTE_MASK.toLong())) * FNV_PRIME

/** FNV-1a 喂一段文本：按 UTF-16 码元拆低/高字节，避免平台默认编码影响。 */
private fun mixText(hash: Long, text: String): Long {
    var acc = hash
    for (ch in text) {
        val code = ch.code
        acc = mixByte(acc, code and BYTE_MASK)
        acc = mixByte(acc, (code shr HIGH_BYTE_SHIFT) and BYTE_MASK)
    }
    return acc
}

/** 连续同形状的非空、非分隔行段数（[ScreenKey.structuralFragments] 的实现）。 */
private fun countStructuralFragments(rows: List<RowShape>): Int {
    var count = 0
    var index = 0
    while (index < rows.size) {
        val shape = rows[index]
        if (shape == RowShape.EMPTY || shape == RowShape.DIVIDER) {
            index += 1
            continue
        }
        count += 1
        var next = index + 1
        while (next < rows.size && rows[next] == shape) next += 1
        index = next
    }
    return count
}
