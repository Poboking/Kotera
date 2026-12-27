package com.kotera.port.modtesting

import com.kotera.port.modapi.CharacterReadApi

/**
 * 台架版角色只读面（v32 / REQ-1）：纯内存表 + **未预置即抛**。
 *
 * ## 为什么台架不做 CSV 关键字解析
 *
 * 生产实现把 `CFLAG:好感度` 解析成元素下标，靠的是**语料装载出来的** CSV 名字表 —— 台架没有
 * 语料，凭空造一张「好感度 = 12」的映射只会让作者在台架上绿、上真机红。所以台架按**字面键**
 * 匹配：用例预置什么键，就读什么键；没预置就抛，不在台架上伪造读数。
 *
 * 需要验证「关键字解析」本身的用例，应当注入 `:core-vm` 的真实现
 * （`StoreCharacterReadApi`）而不是台架。
 *
 * ## 失败语义与生产一致
 *
 * 未预置 / charIndex 为负 ⇒ [IllegalArgumentException]；[canRead] 不抛，只在预置过时答 true。
 * 「读不到就抛」这条纪律在台架上也成立 —— 否则作者会把台架的宽松当成生产行为。
 */
class TestCharacterRead : CharacterReadApi {

    private val ints = HashMap<Pair<Int, String>, Long>()

    private val strs = HashMap<Pair<Int, String>, String>()

    override fun intOf(charIndex: Int, key: String): Long {
        require(charIndex >= 0) { "characterRead.intOf 的 charIndex=$charIndex 不能为负" }
        return ints[charIndex to normalize(key)]
            ?: throw IllegalArgumentException(
                "台架未预置角色整型量 charIndex=$charIndex key=\"$key\"（用例里先 presetInt）",
            )
    }

    override fun strOf(charIndex: Int, key: String): String {
        require(charIndex >= 0) { "characterRead.strOf 的 charIndex=$charIndex 不能为负" }
        return strs[charIndex to normalize(key)]
            ?: throw IllegalArgumentException(
                "台架未预置角色字符串量 charIndex=$charIndex key=\"$key\"（用例里先 presetStr）",
            )
    }

    override fun relationOf(from: Int, to: Int): Long {
        // F-M2-05：生产 StoreCharacterReadApi.relationOf 对 from/to 双端 assertCharaRange；
        // 台架旧形只经 intOf 校验 from，负 to 会落到字面键查找（异常类型同为 IAE 但口径分叉）。
        require(to >= 0) { "characterRead.relationOf 的 to=$to 不能为负" }
        return intOf(from, "RELATION:$to")
    }

    override fun canRead(charIndex: Int, key: String): Boolean {
        if (charIndex < 0) return false
        val slot = charIndex to normalize(key)
        return ints.containsKey(slot) || strs.containsKey(slot)
    }

    /** arrange 手段：预置一格的整型读数（不经任何授权闸 —— 它不是被测 API）。 */
    fun presetInt(charIndex: Int, key: String, value: Long) {
        ints[charIndex to normalize(key)] = value
    }

    /** arrange 手段：预置一格的字符串读数（口径同 [presetInt]）。 */
    fun presetStr(charIndex: Int, key: String, value: String) {
        strs[charIndex to normalize(key)] = value
    }

    /**
     * 键归一：变量名大小写不敏感（与引擎按名寻址同口径），元素段原样保留
     * （CSV 关键字是区分大小写的中文/日文串，不能跟着 uppercase）。
     */
    private fun normalize(key: String): String {
        val parts = key.split(':', limit = 2)
        return if (parts.size == 1) parts[0].trim().uppercase() else parts[0].trim().uppercase() + ":" + parts[1]
    }
}
