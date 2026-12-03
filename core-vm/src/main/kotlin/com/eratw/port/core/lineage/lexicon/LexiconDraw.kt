package com.eratw.port.core.lineage.lexicon

import com.eratw.port.core.mod.LexiconRegistry

/**
 * 确定性词库抽取（L4.2 薄层第二片）：作用域解析 + salt 键派生，委托唯一词库原语。
 *
 * 本类**不持有词库、不消费随机流**——抽取与重洗全在 [registry]。salt 只参与**键派生**
 * （`物理键#salt`），让同一槽在不同调用上下文拥有独立牌堆；绝不用 salt 去 `rng.next()`，
 * 那会改变随机流消费次序、破坏「同 seed 同序列」（判据②的反向证明）。
 *
 * 抽取语义：按最具体层优先逐层探测，首个非空命中即停；四层全空返回空串（判据⑤，不抛）。
 */
class LexiconDraw(private val registry: LexiconRegistry) {
    private val scope = LexiconScope

    /**
     * 按 [key] 的作用域抽一条词；[salt] 编进键以隔离调用上下文。
     *
     * @return 词条文本；四层全空 = 空串（fail-open 查询语义，与 `LexiconRegistry.pick` 的 null 同口径，
     *   薄层统一成字符串域的空值）。
     */
    fun draw(key: LexiconScope.Key, salt: String = ""): String {
        for (physicalKey in scope.keys(key)) {
            val picked = registry.pick(salted(physicalKey, salt))
            if (picked != null) return picked
        }
        return ""
    }

    /** 只读重洗计数：取首个命中层的计数，与 [draw] 的探测顺序一致；全空 = 0。 */
    fun reshuffleCount(key: LexiconScope.Key, salt: String = ""): Int {
        for (physicalKey in scope.keys(key)) {
            val count = registry.reshuffleCount(salted(physicalKey, salt))
            if (count != 0) return count
        }
        return 0
    }

    /** salt 非空才派生独立键；空 salt = 与既有 `LexiconApi` 槽键逐字兼容（零漂移）。 */
    private fun salted(physicalKey: String, salt: String): String =
        if (salt.isEmpty()) physicalKey else "$physicalKey#$salt"
}
