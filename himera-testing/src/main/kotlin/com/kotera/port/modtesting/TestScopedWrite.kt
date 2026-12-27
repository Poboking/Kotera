package com.kotera.port.modtesting

import com.kotera.port.modapi.ArrayWriteApi
import com.kotera.port.modapi.CharacterWriteApi

/**
 * 台架版受控写两面（v35 / REQ-2 + REQ-3）：纯内存账本 + **未授权即抛**。
 *
 * ## 台架模拟什么、不模拟什么
 *
 * 模拟的：**授权闸**（未声明的键当场 IAE）与**写入账本**（写进去什么、作者能读回什么）。
 * 这两条是作者真正会踩的契约面 —— 台架上「没声明也能写」会让作者上真机才炸。
 *
 * 不模拟的：**转移边界排队**（台架没有 VM 线程与页边界 drain）、**CSV 关键字解析**（台架没有
 * 语料，凭空造「好感度 = 12」只会让用例台架绿、真机红）、**越界与尺寸判定**（那是
 * `VariableStore` 的权威）。所以本实现的写**立即生效**，时序类用例请注入 `:core-vm` 的真实现。
 *
 * ## 键匹配口径与生产一致
 *
 * 角色键：大写归一后**逐字命中**，或命中**裸变量名**授权（声明 `RELATION` 放行 `RELATION:任意`）。
 * 数组键：变量名大写归一后命中。
 *
 * 构造期不给任何默认授权：台架的默认值必须是「最严格的合法口径」，否则用例会在无声明时也绿。
 */
class TestScopedWrite(
    characterGrants: Set<String> = emptySet(),
    arrayGrants: Set<String> = emptySet(),
) {

    /** 授权表（arrange 手段：用例里声明「我这个包被授了哪些键」）。 */
    val characterGrants: MutableSet<String> = characterGrants.map { canonical(it) }.toMutableSet()

    val arrayGrants: MutableSet<String> = arrayGrants.map { canonical(it) }.toMutableSet()

    /** 角色量写入账本：`(charIndex, 归一键) → 最后写入值`。读回用 [characterValue]。 */
    private val charValues = HashMap<Pair<Int, String>, Long>()

    /** 数组写入账本：`(归一变量名, 下标表) → 最后写入值`。读回用 [arrayValue]。 */
    private val arrayValues = HashMap<Pair<String, List<Long>>, Long>()

    val characterWrite: CharacterWriteApi = object : CharacterWriteApi {
        override fun setInt(charIndex: Int, key: String, value: Long) {
            authorizeCharacter(key)
            require(charIndex >= 0) { "台架 characterWrite.setInt 的 charIndex=$charIndex 不能为负" }
            charValues[charIndex to canonical(key)] = value
        }

        override fun canWrite(charIndex: Int, key: String): Boolean =
            charIndex >= 0 && isCharacterGranted(key)
    }

    val arrayWrite: ArrayWriteApi = object : ArrayWriteApi {
        override fun setIntAt(name: String, indices: List<Long>, value: Long) {
            authorizeArray(name)
            require(indices.isNotEmpty()) { "台架 arrayWrite.setIntAt(\"$name\") 的 indices 不能为空" }
            arrayValues[canonical(name) to indices.toList()] = value
        }

        override fun canWrite(name: String, indices: List<Long>): Boolean =
            indices.isNotEmpty() && isArrayGranted(name)
    }

    /** 读回角色量（用例断言用；未写过返回 null，**不**伪造 0）。 */
    fun characterValue(charIndex: Int, key: String): Long? = charValues[charIndex to canonical(key)]

    /** 读回数组格（口径同 [characterValue]）。 */
    fun arrayValue(name: String, indices: List<Long>): Long? = arrayValues[canonical(name) to indices.toList()]

    /** arrange 手段：追加一条授权（等价 manifest 声明）。 */
    fun grantCharacter(key: String) {
        characterGrants += canonical(key)
    }

    /** arrange 手段：追加一条数组授权（等价 manifest 声明）。 */
    fun grantArray(name: String) {
        arrayGrants += canonical(name)
    }

    private fun isCharacterGranted(key: String): Boolean {
        val k = canonical(key)
        return characterGrants.contains(k) || characterGrants.contains(k.substringBefore(':'))
    }

    private fun isArrayGranted(name: String): Boolean = arrayGrants.contains(canonical(name))

    private fun authorizeCharacter(key: String) {
        require(isCharacterGranted(key)) {
            "台架角色量写未授权：$key（用例里先 grantCharacter 等价 manifest 声明）"
        }
    }

    private fun authorizeArray(name: String) {
        require(isArrayGranted(name)) {
            "台架数组写未授权：$name（用例里先 grantArray 等价 manifest 声明）"
        }
    }

    /** 键归一：变量名大写、元素段原样（与 [TestCharacterRead.normalize] 同口径）。 */
    private fun canonical(key: String): String {
        val parts = key.split(':', limit = 2)
        return if (parts.size == 1) parts[0].trim().uppercase() else parts[0].trim().uppercase() + ":" + parts[1]
    }
}
