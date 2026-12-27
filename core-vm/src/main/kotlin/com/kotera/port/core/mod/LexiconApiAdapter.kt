package com.kotera.port.core.mod

import com.kotera.port.modapi.LexiconApi
import com.kotera.port.modapi.LexiconEntryDecl

/**
 * 词库作者面适配器（FAMILY-READY M3 作者面波）：把会话级共享的 [LexiconRegistry]
 * 投影成本包作用域。
 *
 * ## 按包命名空间
 *
 * 槽键对作者透明地改写为 `"<packageId>/<slot>"`——跨包撞槽名互不可见（甲包的同名槽
 * 在乙包眼里是另一个池），删包（[evictPackage]）即整片摘除。改写只发生在适配器，
 * core 原语的槽语义不变（判定仍按最终键，与 `LexiconRegistry.define/pick` 单源）。
 *
 * ## 校验链
 *
 * 作者面入口先把 [LexiconEntryDecl] 转成 core 的 [LexiconEntry]（构造期校验 weight ≥ 1 /
 * 文本非空白），再交原语；`define` 的同槽去重仍由原语按最终键判——两层判据不重复实现，
 * 抛出的 IAE 文案带原语口径。
 */
class LexiconApiAdapter(
    private val registry: LexiconRegistry,
    private val packageId: String,
) : LexiconApi {

    private fun scoped(slot: String): String {
        val trimmed = slot.trim()
        require(trimmed.isNotEmpty()) { "词库槽名不能空白（packageId=$packageId）" }
        return "$packageId/$trimmed"
    }

    override fun define(slot: String, entries: List<LexiconEntryDecl>) {
        if (entries.isEmpty()) return
        val converted = entries.map { LexiconEntry(it.text, it.weight) }
        registry.define(scoped(slot), converted)
    }

    override fun pick(slot: String): String? = registry.pick(scoped(slot))

    override fun entries(slot: String): List<String> = registry.entries(scoped(slot))

    /** 摘除本包全部槽（包卸载 / 禁用；由宿主按包调用）；返回摘掉的槽数，幂等。 */
    fun evictPackage(): Int = registry.evictPrefix("$packageId/")
}
