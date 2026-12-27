package com.kotera.port.core.mod

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.CharacterReadApi

/**
 * [CharacterReadApi] 的生产实现：把作者面的键（ERB 写法，只是省掉角色槽）翻译成
 * `VariableStore` 的角色寻址（v32，REQ-MODAPI-RW-MOTIVE REQ-1）。
 *
 * ## 为什么落在 core-vm 而不是 app 壳
 *
 * 语义只有一份：角色变量的**寻址**（`indices[0]` = charIndex、其后为元素下标、关键字经 CSV
 * 名字表 / `RELATION` 角色名表解析）本来就是 `VariableStore` 的事。壳层只做装配转发
 * （AGENTS.md §2 铁律 11）—— 壳里再写一份「拼 indices 再调 readInt」的副本，等于让每个调用点
 * 自己记得口径，迟早分叉。
 *
 * ## 失败语义
 *
 * 本实现把 `VariableStore` 的 [CodeEE] 统一折算成 [IllegalArgumentException]：
 * 作者面的契约（[CharacterReadApi]）不允许引擎异常类型漏进 mod 代码，而 IAE 是「你给的
 * charIndex / key 有问题」这一类错误的正确归属。消息保留引擎原文（点名变量与下标），
 * 便于按语料对账。
 *
 * charIndex 范围判在本类显式做一遍（而不是等 `checkFlat` 抛）：引擎的越界文案是给玩家/脚本看的，
 * 作者需要的是「你传了 37，本局只有 0..20」这种能直接定位的读数。
 */
class StoreCharacterReadApi(private val store: VariableStore) : CharacterReadApi {

    override fun intOf(charIndex: Int, key: String): Long = guarded("intOf", charIndex, key) {
        val (name, indices) = address(charIndex, key, expectString = false)
        store.readInt(name, indices)
    }

    override fun strOf(charIndex: Int, key: String): String = guarded("strOf", charIndex, key) {
        val (name, indices) = address(charIndex, key, expectString = true)
        store.readStr(name, indices)
    }

    override fun relationOf(from: Int, to: Int): Long =
        guarded("relationOf", from, "RELATION:$to") {
            assertCharaRange("relationOf from", from)
            assertCharaRange("relationOf to", to)
            store.readInt(RELATION, longArrayOf(from.toLong(), to.toLong()))
        }

    /** 「能不能读」= 试读一次；吞掉的异常就是本面的答案本身，不是丢掉证据（详见 [CharacterReadApi.canRead]）。 */
    override fun canRead(charIndex: Int, key: String): Boolean = try {
        intOf(charIndex, key)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    /**
     * 统一异常口径：引擎 [CodeEE] ⇒ IAE（保留原文与 cause），其余异常原样透传
     * （OOM / 栈溢出不是「作者传错了参数」，不该被本面改写）。
     */
    private inline fun <T> guarded(op: String, charIndex: Int, key: String, body: () -> T): T = try {
        body()
    } catch (engine: CodeEE) {
        throw IllegalArgumentException(
            "characterRead.$op(charIndex=$charIndex, key=\"$key\") 读不到：${engine.message}",
            engine,
        )
    }

    /**
     * 键 → `(变量名, 完整下标数组)`。翻译本体在 [CharacterKeyAddress]（读写两面共用一份：
     * 作者读写同一格必须落到同一处存储，两份实现迟早分叉成「读到的不是写的那格」）。
     */
    private fun address(charIndex: Int, key: String, expectString: Boolean): Pair<String, LongArray> =
        CharacterKeyAddress.resolve(store, "characterRead", charIndex, key, expectString)

    /** charIndex 是否落在本局角色行区间；越界直接 IAE（不落到引擎的脚本面越界文案）。 */
    private fun assertCharaRange(what: String, charIndex: Int) {
        val count = store.characters.count
        require(charIndex in 0 until count) {
            "characterRead $what=$charIndex 越界：本局角色行 0..${count - 1}" +
                "（charIndex 是瞬时行号，禁止持久化；跨帧请用 EntityId + roster.charIndexOfChecked）"
        }
    }

    private companion object {
        const val RELATION = "RELATION"
    }
}

/**
 * [CharacterReadApi] 未装配时的显式 fail-closed 桩（与 [FailClosedRandomApi] / [FailClosedResourceApi]
 * 同口径，§12.1）。
 *
 * 为什么不返哨兵 0 / ""：本面的整条存在理由就是「读不到必须能与值为 0 区分」。桩若静默答 0，
 * 打分器会把「宿主没接线」算成「全员好感度 0」，症状是「明明有好感度却永远不选她」——
 * 那是查不出根因的软故障，比一次响亮的 UOE 昂贵得多。
 */
internal class FailClosedCharacterReadApi(private val packageId: String) : CharacterReadApi {

    override fun intOf(charIndex: Int, key: String): Long = fail("intOf($charIndex, \"$key\")")

    override fun strOf(charIndex: Int, key: String): String = fail("strOf($charIndex, \"$key\")")

    override fun relationOf(from: Int, to: Int): Long = fail("relationOf($from, $to)")

    override fun canRead(charIndex: Int, key: String): Boolean = fail("canRead($charIndex, \"$key\")")

    private fun fail(call: String): Nothing = throw UnsupportedOperationException(
        "角色只读面未装配：$packageId（宿主未注入 VariableStore 读缝，见 ModApiCapability.CHARACTER_READ）；" +
            "characterRead.$call 不提供静默兜底",
    )
}
