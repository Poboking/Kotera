package com.kotera.port.modfamily.lineage

/**
 * 血统组成（LINEAGE-S1，蓝图 §4.2 bloodlineComposition 的落地面）。
 *
 * 形态 = 种族标签 → 千分比整数（0..1000，总和恒 [FULL]）。整数 permille 而非 Float：
 * 存进实体 STR 列（linBloodComp）跨存档逐位复现，无浮点漂移、无排序抖动。
 *
 * 编码 = 「键=permille」按键升序分号拼接，如 `csv:4001=1000`、`csv:17=600;csv:4001=400`。
 * S1 的键只有 `csv:<no>`（初祖母锚来源）；S2 引入命名种族（蓝图 §5.1 种族特征）后键扩为
 * `race:<name>`，解析器按前缀分派，旧档 `csv:` 键语义不变。
 *
 * 继承口径（S1 裁定，契约 §3）：**纯母系**。初代 = 初祖母全量；后代 = 生母组成原样继承。
 * 蓝图的父系 0.5/0.5 合并暂不实现——本系统父恒为 MASTER（无血统组成数据源），
 * 实现了也没有真实输入，属蓝图推测面；S2 引入父系数据源后再扩（届时加 merge 双亲函数）。
 */
object BloodComposition {

    /** 满额 permille：组成总和恒等于它。 */
    const val FULL: Long = 1000L

    /** 单键 permille 上界（= [FULL]，单键即全量）。 */
    const val MAX_PERMILLE: Long = 1000L

    /** 单键 permille 下界（0 不出现：0 贡献的键直接省略）。 */
    const val MIN_PERMILLE: Long = 1L

    private const val KEY_VALUE_SEPARATOR = "="
    private const val ENTRY_SEPARATOR = ";"
    private const val CSV_KEY_PREFIX = "csv:"

    /** 初代组成：初祖母种族全量。 */
    fun firstGeneration(rootMatriarchCsvNo: Int): Map<String, Long> =
        mapOf(csvKey(rootMatriarchCsvNo) to FULL)

    /** 母系继承：返回生母组成的独立拷贝（防御性，调用方改动不回写生母）。 */
    fun inheritMatrilineal(mother: Map<String, Long>): MutableMap<String, Long> =
        LinkedHashMap(mother)

    /**
     * 编码。键升序拼接（读档往返与跨设备逐位一致的前提）。
     *
     * @throws IllegalArgumentException 空、permille 越界、总和不为 [FULL]、键非法。
     */
    fun encode(composition: Map<String, Long>): String {
        require(composition.isNotEmpty()) { "血统组成不允许为空" }
        composition.forEach { (key, permille) ->
            requireKey(key)
            require(permille in MIN_PERMILLE..MAX_PERMILLE) {
                "permille 越界（$MIN_PERMILLE..$MAX_PERMILLE）：key=$key value=$permille"
            }
        }
        val total = composition.values.sum()
        require(total == FULL) { "血统组成总和必须为 $FULL：$total" }
        return composition.toSortedMap()
            .entries.joinToString(ENTRY_SEPARATOR) { "${it.key}$KEY_VALUE_SEPARATOR${it.value}" }
    }

    /**
     * 解码。空串 / 空白串返回空表（失败哨兵口径，读档不该被脏值弄崩）；
     * 形态非法（无分隔符、非数字、permille 越界、键重复、总和不为 [FULL]）逐条抛
     * [IllegalArgumentException]。总和闸与 [encode] 同口径：截断 / 手改 / 旧格式的侧车在读取期
     * fail-fast，不把脏组成延迟到下次 encode 才炸。
     */
    fun decode(encoded: String): Map<String, Long> {
        val text = encoded.trim()
        if (text.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, Long>()
        text.split(ENTRY_SEPARATOR).forEach { entry ->
            val pair = entry.split(KEY_VALUE_SEPARATOR)
            require(pair.size == 2) { "血统组成条目形态非法：$entry" }
            val key = pair[0].trim()
            requireKey(key)
            val permille = pair[1].trim().toLongOrNull()
                ?: throw IllegalArgumentException("血统组成 permille 非数字：$entry")
            require(permille in MIN_PERMILLE..MAX_PERMILLE) {
                "permille 越界（$MIN_PERMILLE..$MAX_PERMILLE）：$entry"
            }
            require(key !in result) { "血统组成键重复：$key" }
            result[key] = permille
        }
        val total = result.values.sum()
        require(total == FULL) { "血统组成总和必须为 $FULL：$total（侧车截断 / 手改 / 旧格式）" }
        return result
    }

    /** 初祖母种族键（S1 唯一键形）。 */
    fun csvKey(rootMatriarchCsvNo: Int): String = "$CSV_KEY_PREFIX$rootMatriarchCsvNo"

    private fun requireKey(key: String) {
        require(key.startsWith(CSV_KEY_PREFIX) && key.length > CSV_KEY_PREFIX.length) {
            "S1 只接受 csv: 前缀种族键：$key"
        }
        val no = key.removePrefix(CSV_KEY_PREFIX).toIntOrNull()
            ?: throw IllegalArgumentException("csv: 键的编号非数字：$key")
        require(no in LineageKey.MATRIARCH_CSV_MIN..LineageKey.MATRIARCH_CSV_MAX) {
            "csv: 键编号越界（${LineageKey.MATRIARCH_CSV_MIN}..${LineageKey.MATRIARCH_CSV_MAX}）：$key"
        }
    }
}
