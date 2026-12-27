package com.kotera.port.core.mod

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.vars.VarDef
import com.kotera.port.core.vars.VarType
import com.kotera.port.core.vars.VariableStore

/**
 * 角色量作者面键（`CFLAG:好感度` / `RELATION:こいし` / `CDFLAG:1:発情`）→ `VariableStore`
 * 角色寻址的**唯一翻译点**（v35 抽自 `StoreCharacterReadApi`，读写两面共用）。
 *
 * ## 为什么必须只有一份
 *
 * 读面与写面必须是同一个键语法：作者读写同一格时用的字符串**必须**指向同一处存储。
 * 两份实现（各抄一遍 `split(':')` + 关键字解析）在第一次改语料口径时就会分叉，
 * 而分叉的症状是「读到的和写到的不是同一格」—— 没有任何异常、没有任何日志，只有对不上的数。
 *
 * ## 翻译规则
 *
 * `indices[0]` 恒 = charIndex（由调用方给），其后为元素下标；数字段按十进制，非数字段走
 * 引擎同一条关键字通道（[VariableStore.keywordToInteger]：CSV 名字表 / `RELATION` 角色名表），
 * 与 ERB 表达式里写字符串下标时的判据完全一致。
 *
 * ## 失败语义
 *
 * 引擎 [CodeEE] 一律折算成 [IllegalArgumentException]（保留原文与 cause）：作者面的契约不允许
 * 引擎异常类型漏进 mod 代码，而 IAE 是「你给的 charIndex / key 有问题」这类错误的正确归属。
 * 其余异常（OOM / 栈溢出）原样透传 —— 那不是作者传错了参数。
 *
 * [apiLabel] 只用于消息前缀（`characterRead` / `characterWrite`），让异常栈一眼看出是哪个面。
 */
internal object CharacterKeyAddress {

    /**
     * 把 [key] 解析成 `(变量名, 完整下标数组)`。
     *
     * 沿途显式判：键非空 / charIndex 落在本局角色行区间 / 变量已定义 / 是角色量 / 类型与
     * [expectString] 一致 / 下标个数与声明一致 / 每个元素下标在 `def.dims` 区间内。
     * **元素范围在调用点判**（而不是留给落库的 `checkFlat`）：写面经转移边界兑现，
     * 边界里的越界只会被隔离成日志行，作者拿不到异常 —— 那不是「越界抛」的契约。
     */
    fun resolve(
        store: VariableStore,
        apiLabel: String,
        charIndex: Int,
        key: String,
        expectString: Boolean,
    ): Pair<String, LongArray> {
        val parts = key.split(':')
        val name = parts[0].trim()
        require(name.isNotEmpty()) { "$apiLabel 的 key 不能为空（形如 \"CFLAG:好感度\"）" }
        assertCharaRange(store, apiLabel, "charIndex", charIndex)
        val def = store.defForAuthorFace(name)
            ?: throw IllegalArgumentException("$apiLabel 未定义的变量 \"$name\"（key=\"$key\"）")
        require(def.isCharacterData) {
            "$apiLabel 只达角色量：\"$name\" 不是角色变量（全局量走 context.gameState）"
        }
        val want = if (expectString) VarType.STR else VarType.INT
        require(def.type == want) {
            "$apiLabel 的键 \"$key\" 类型不符（$name 不是${if (expectString) "字符串" else "整型"}量）"
        }
        val indices = LongArray(parts.size)
        indices[0] = charIndex.toLong()
        for (dim in 1 until parts.size) {
            indices[dim] = try {
                resolveSubscript(store, name, dim, parts[dim])
            } catch (engine: CodeEE) {
                throw IllegalArgumentException(
                    "$apiLabel 的键 \"$key\" 第 $dim 个下标 \"${parts[dim]}\" 解析失败：${engine.message}",
                    engine,
                )
            }
        }
        require(parts.size == def.argCount) {
            "$apiLabel 的键 \"$key\" 下标个数 ${parts.size - 1} 与变量声明不符" +
                "（$name 需要 ${def.argCount - 1} 个元素下标）"
        }
        assertElementRange(apiLabel, def, indices, key)
        return name to indices
    }

    /**
     * 单个元素下标：先按十进制整数解读，失败再走 ERB 关键字通道（CSV 表 / `RELATION` 角色名）。
     *
     * 只抛引擎 [CodeEE]，消息折叠（哪个面哪个键）由调用点做 —— 这样本函数不必背 6 个参数，
     * 也让「面名 + 键」只在一条消息里出现一次。
     */
    private fun resolveSubscript(store: VariableStore, name: String, dim: Int, raw: String): Long =
        raw.trim().toLongOrNull() ?: store.keywordToInteger(name, dim, raw)

    /** 元素下标是否落在声明尺寸内（`def.dims` 不含角色槽 ⇒ 下标从 1 起对 `dims[0]`）。 */
    private fun assertElementRange(apiLabel: String, def: VarDef, indices: LongArray, key: String) {
        for (dim in 1 until indices.size) {
            val size = def.dims[dim - 1]
            val v = indices[dim]
            require(v in 0 until size) {
                "$apiLabel 的键 \"$key\" 第 $dim 个下标 $v 越界：${def.name} 该维 0..${size - 1}"
            }
        }
    }

    /** charIndex 是否落在本局角色行区间；越界直接 IAE（不落到引擎的脚本面越界文案）。 */
    private fun assertCharaRange(store: VariableStore, apiLabel: String, what: String, charIndex: Int) {
        val count = store.characters.count
        require(charIndex in 0 until count) {
            "$apiLabel $what=$charIndex 越界：本局角色行 0..${count - 1}" +
                "（charIndex 是瞬时行号，禁止持久化；跨帧请用 EntityId + roster.charIndexOfChecked）"
        }
    }
}
