package com.kotera.port.core.asset

import kotlin.jvm.JvmInline

/**
 * 资产键 = **归一化相对路径**（`/` 分隔、大小写敏感）。
 *
 * ## 为什么不 GUID 化
 *
 * 语料里立绘/背景引用是 XML 的 `src` 路径（`ResourceManager.ERB:46-66` → `RM_G_ID(画像パス)`），
 * `resources` 下全部 XML 命中 1,672 处；引入 GUID 等于要求语料改写 + 上游补丁，代价与收益不成比例。
 * 故键继续用路径，**内容版本**用 sha256（[AssetClaim.sha256]），**胜负**用 origin（[AssetOrigin]）。
 *
 * ## 合法口径（与 `ModResourceStore.isValidResourceName` 同形，不另造一套）
 *
 * - 非空、长度 ≤ [MAX_LENGTH]；
 * - 禁反斜杠、禁前导/尾随 `/`、禁空段/`.`/`..` 段、禁 `:`；
 * - 每个字符必须是可打印 ASCII 以上（`>= 0x20`）且不是 DEL（`0x7F`）。
 *
 * 归一化只做**拒绝**不做**改写**：盘符、反斜杠、点段一律判非法，而不是悄悄转成 `/` ——
 * 静默改写会让「索引里的键」与「盘上真实路径」出现两套事实，正是本轮要消灭的形态。
 */
@JvmInline
value class AssetKey private constructor(val path: String) {

    override fun toString(): String = path

    companion object {

        /** 单键长度上限（真实资源路径远小于此；超限按坏键，不读进堆）。 */
        const val MAX_LENGTH: Int = 512

        private const val FIRST_PRINTABLE_CHAR_CODE: Int = 0x20
        private const val DELETE_CHAR_CODE: Int = 0x7F

        /** 合法则返回键，非法返回 `null`（供 fail-closed 读档用，不抛）。 */
        fun of(raw: String): AssetKey? = if (isValidPath(raw)) AssetKey(raw) else null

        /** 非法即抛（供调用方已确信合法的位置用，错误信息带原串便于定位）。 */
        fun require(raw: String): AssetKey =
            of(raw) ?: throw IllegalArgumentException("非法资产键：'${raw.take(120)}'（见 AssetKey 口径）")

        /** 只判定不构造：索引解码逐条校验时用它给「哪一条坏了」的精确报错。 */
        fun isValidPath(raw: String): Boolean {
            if (raw.isEmpty() || raw.length > MAX_LENGTH) return false
            if (raw.contains('\\') || raw.contains(':')) return false
            if (raw.startsWith('/') || raw.endsWith('/')) return false
            var segmentStart = 0
            var i = 0
            while (i <= raw.length) {
                val atEnd = i == raw.length
                if (atEnd || raw[i] == '/') {
                    val len = i - segmentStart
                    if (len == 0) return false // 空段（含 `//` 与前导/尾随斜杠的兜底）
                    if (len == 1 && raw[segmentStart] == '.') return false
                    if (len == 2 && raw[segmentStart] == '.' && raw[segmentStart + 1] == '.') return false
                    segmentStart = i + 1
                } else {
                    val code = raw[i].code
                    if (code < FIRST_PRINTABLE_CHAR_CODE || code == DELETE_CHAR_CODE) return false
                }
                i++
            }
            return true
        }
    }
}
