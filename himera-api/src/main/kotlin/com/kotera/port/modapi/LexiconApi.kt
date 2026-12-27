package com.kotera.port.modapi

/**
 * 词库插排作者面（FAMILY-READY M3 作者面波）：把 core 的「槽 → 加权池 + 防重复抽取」原语
 * （ModDX-4 Lane M3-1）接给 mod 作者。
 *
 * ## 机制/策略分工（本系列架构验收本体）
 *
 * 引擎供机制：加权不放回抽取（Anti-Repeat Deck，轮内不重复、抽尽整栈重置）与池校验
 * （weight ≥ 1、同槽同文本拒）都在 core `LexiconRegistry`，作者面只是它的**按包作用域**
 * 投影——槽键对作者透明地加上本包命名空间（跨包撞槽名互不可见，删包即整片摘除）。
 * Mod 供策略：词条的文本与权重全由作者给（运行期 [define] / 或经 [defineCsv] 解析
 * 资源文本后灌入，ADR-014 资源轨的读取由作者经 [ModContext.resources] 自理）。
 *
 * ## 口径
 *
 * - [define] 追加批次：同槽内重复 `text` 拒（[IllegalArgumentException]，与 core 原语
 *   同判据）；`weight` ≤ 0 拒；
 * - [pick] 抽取一条：池空/未知槽返回 null（查询面空集语义）；状态（本轮已抽走的牌堆）
 *   随会话，**不随存档**（持久化归后续波，TODO(verify)）；
 * - 随机源与 [RandomApi] 同源（core `LexiconRegistry` 构造注入的同一 Sfmt19937 缝），
 *   抽取不消耗游戏 RNG（与 NARR-1 悬停选角同一条纪律）；
 * - 未装配宿主：接口缺省 fail-closed 抛 [UnsupportedOperationException]（不静默空池）。
 *
 * TODO(verify)：词库池的存档持久化（Anti-Repeat Deck 断点续抽）未落；卡点 = 侧车格式与
 * 读档重置语义需单独立项（`.rt2` 侧车段 v 规划）。
 */
interface LexiconApi {

    /**
     * 向 [slot] 池追加一批词条（同槽去重跨批次生效；重复文本/非法权重当场
     * [IllegalArgumentException]）。
     */
    fun define(slot: String, entries: List<LexiconEntryDecl>)

    /**
     * 从 [slot] 池抽取一条（加权、本轮不放回、抽尽整栈重置）。
     *
     * @return 词条文本；未知槽 / 空池 = null。
     */
    fun pick(slot: String): String?

    /** [slot] 池的只读词条文本快照（池落表序；未知槽 = 空表）。 */
    fun entries(slot: String): List<String>

    /**
     * 从 CSV 文本解析并追加词条（ADR-014 资源轨的便捷装载口）：每行 `<weight>,<text>`，
     * `#` 开头与空行跳过，文本允许含逗号（只按首逗号切分）。解析失败的行抛
     * [IllegalArgumentException]（附行号，fail-closed 不静默丢条）。
     */
    fun defineCsv(slot: String, csvText: String) {
        val parsed = ArrayList<LexiconEntryDecl>()
        csvText.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val comma = line.indexOf(',')
            require(comma > 0) { "词库 CSV 第 ${index + 1} 行缺少 `weight,text` 两段：$line" }
            val weight = line.substring(0, comma).trim().toIntOrNull()
                ?: throw IllegalArgumentException("词库 CSV 第 ${index + 1} 行 weight 不是整数：$line")
            val text = line.substring(comma + 1).trim()
            require(text.isNotEmpty()) { "词库 CSV 第 ${index + 1} 行 text 为空：$line" }
            parsed += LexiconEntryDecl(text, weight)
        }
        define(slot, parsed)
    }

    /** 缺省实现显式 fail-closed（未接线宿主不静默答空池）。 */
    companion object {
        /** 未装配桩：三入口一律 UOE。 */
        fun failClosed(packageId: String): LexiconApi = object : LexiconApi {
            private fun boom(): Nothing = throw UnsupportedOperationException(
                "词库面未装配：$packageId（宿主未接 LexiconRegistry；本会话/旧装配路径不提供词库）。" +
                    "不返回静默空池兜底。",
            )

            override fun define(slot: String, entries: List<LexiconEntryDecl>) = boom()
            override fun pick(slot: String): String? = boom()
            override fun entries(slot: String): List<String> = boom()
        }
    }
}

/** 作者面词条声明（[text] 非空白、[weight] ≥ 1；校验在作者面入口即 fail-closed）。 */
data class LexiconEntryDecl(val text: String, val weight: Int)
