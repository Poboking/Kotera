package com.kotera.port.core.mod

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.vars.VarType
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.ArrayWriteApi
import com.kotera.port.modapi.CharacterWriteApi

/**
 * [CharacterWriteApi] 的生产实现：键翻译交给 [CharacterKeyAddress]（与读面同一份），
 * 授权与排队交给该包的 [ModScopedWrite] facade（v35 / REQ-2）。
 *
 * ## 两段判断的次序是刻意的
 *
 * 1. **先解析键**（变量存在 / 角色量 / 类型 / charIndex 与元素范围）：这是「作者传了什么」的问题，
 *    与授权无关 —— 键拼错时报「未定义的变量」比报「未授权」有用得多；
 * 2. **再判授权**：通过解析但没声明的键报「character-write-grants 未声明该键」。
 *
 * `canWrite` 两段都试，任一失败答 false（吞掉的异常就是答案本身，见 [CharacterWriteApi.canWrite]）。
 */
internal class StoreCharacterWriteApi(
    private val store: VariableStore,
    private val write: ModScopedWrite,
) : CharacterWriteApi {

    override fun setInt(charIndex: Int, key: String, value: Long) {
        val (name, indices) = address(charIndex, key)
        write.enqueueCharacterInt(grantKeys(key, name, indices), name, indices, value)
    }

    override fun canWrite(charIndex: Int, key: String): Boolean = try {
        val (name, indices) = address(charIndex, key)
        write.grantCharacter(grantKeys(key, name, indices))
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    /**
     * 授权匹配的候选键：原文键在前（作者声明的多半就是它），数字归一键兜底。
     *
     * `CFLAG:好感度` 与 `CFLAG:12` 指向同一格，而授权键是文本 —— 不补这条，
     * 作者「声明关键字、写数字」会被拒，同一个格变成两种身份。
     */
    private fun grantKeys(key: String, name: String, indices: LongArray): List<String> {
        val canonical = buildString {
            append(name.trim().uppercase())
            for (i in 1 until indices.size) append(':').append(indices[i])
        }
        return if (canonical == key.trim().uppercase()) listOf(key) else listOf(key, canonical)
    }

    private fun address(charIndex: Int, key: String): Pair<String, LongArray> =
        CharacterKeyAddress.resolve(store, "characterWrite", charIndex, key, expectString = false)
}

/**
 * [ArrayWriteApi] 的生产实现（v35 / REQ-3）。
 *
 * ## 为什么范围/个数在调用点判一遍
 *
 * 落库经转移边界兑现：边界里的越界只会被调度器的单动作隔离吞成日志行，作者拿不到异常，
 * 那不是「越界抛」的契约。所以这里先用 `def.dims` 与 `def.argCount` 做一遍**作者面**判断
 * （消息点名变量与下标），边界里的 `checkFlat` 只作双重防御。
 *
 * 寻址本体仍然是 `VariableStore.writeInt(name, indices, value)`：本面不自己算平铺偏移，
 * 避免第二套尺寸口径。
 */
internal class StoreArrayWriteApi(
    private val store: VariableStore,
    private val write: ModScopedWrite,
) : ArrayWriteApi {

    override fun setIntAt(name: String, indices: List<Long>, value: Long) {
        val flat = address(name, indices)
        write.enqueueArrayInt(name = name, indices = flat, value = value)
    }

    override fun canWrite(name: String, indices: List<Long>): Boolean = try {
        address(name, indices)
        write.grantArray(name)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    /** 变量名 + 显式下标 → 落库下标数组；沿途判角色量、类型、个数、每维范围。 */
    private fun address(name: String, indices: List<Long>): LongArray {
        require(name.isNotBlank()) { "arrayWrite 的 name 不能为空（形如 \"SHAFFLE_ARRAY\"）" }
        require(indices.isNotEmpty()) {
            "arrayWrite.setIntAt(\"$name\") 的 indices 不能为空（1 维写 1 个、2 维写 2 个）"
        }
        val def = store.defForAuthorFace(name)
            ?: throw IllegalArgumentException("arrayWrite 未定义的变量 \"$name\"")
        require(!def.isCharacterData) {
            "arrayWrite 只达非角色数组：\"$name\" 是角色变量（角色量写走 context.characterWrite）"
        }
        require(def.type == VarType.INT) {
            "arrayWrite 的 \"$name\" 类型不符（不是整型数组；本版只开 INT）"
        }
        require(indices.size == def.argCount) {
            "arrayWrite 的 \"$name\" 下标个数 ${indices.size} 与变量声明不符（需要 ${def.argCount} 个）"
        }
        for (dim in indices.indices) {
            val size = def.dims[dim]
            val v = indices[dim]
            require(v in 0 until size) {
                "arrayWrite 的 \"$name\" 第 ${dim + 1} 个下标 $v 越界：该维 0..${size - 1}"
            }
        }
        return indices.toLongArray()
    }
}

/**
 * [CharacterWriteApi] 未装配时的显式 fail-closed 桩（与 [FailClosedCharacterReadApi] 同口径）。
 *
 * 为什么不静默成功：写面的**静默成功是最坏的失败形态** —— 作者会基于一个不存在的投影继续
 * 算分，症状是「关系图看着对、游戏里没反应」，比一次响亮的 UOE 昂贵得多。
 */
internal class FailClosedCharacterWriteApi(private val packageId: String) : CharacterWriteApi {

    override fun setInt(charIndex: Int, key: String, value: Long): Unit = fail("setInt($charIndex, \"$key\")")

    override fun canWrite(charIndex: Int, key: String): Boolean = fail("canWrite($charIndex, \"$key\")")

    private fun fail(call: String): Nothing = throw UnsupportedOperationException(
        "角色变量写面未装配：$packageId（宿主未注入受控写闸的角色授权表，" +
            "见 ModApiCapability.CHARACTER_WRITE）；characterWrite.$call 不提供静默兜底",
    )
}

/** [ArrayWriteApi] 未装配时的显式 fail-closed 桩；理由同 [FailClosedCharacterWriteApi]。 */
internal class FailClosedArrayWriteApi(private val packageId: String) : ArrayWriteApi {

    override fun setIntAt(name: String, indices: List<Long>, value: Long): Unit =
        fail("setIntAt(\"$name\", $indices)")

    override fun canWrite(name: String, indices: List<Long>): Boolean =
        fail("canWrite(\"$name\", $indices)")

    private fun fail(call: String): Nothing = throw UnsupportedOperationException(
        "数组元素写面未装配：$packageId（宿主未注入受控写闸的数组授权表，" +
            "见 ModApiCapability.ARRAY_WRITE）；arrayWrite.$call 不提供静默兜底",
    )
}

/**
 * 会话级**作用域写**落库面（v35）：授权闸 + 转移边界兑现闭包 + 键翻译所需的 `VariableStore`。
 *
 * 宿主装配相位构造一份（与 [ModDx4WriteApplier] 同处、同一个 `store`），
 * [ModDx4WriteApplier.scoped] 登记后由 install 在 onLoad 之前按包扇出
 * （[claim] 绑包身份 + 该 context 的调度器）。
 *
 * public 而非 internal：`:app` 装配侧要构造它（跨模块注入缝，与 `ModResourceStore` 同口径）；
 * [claim] 保持 internal（扇出只在本模块 install 内发生）。
 */
class ModScopedWriteApplier(
    val gate: ModScopedWriteGate,
    /** 键翻译权威（生产 = 会话 `VariableStore`）：角色键与数组下标都从这里解析。 */
    val store: VariableStore,
    /** 整型落库（转移边界兑现点执行；生产 = `VariableStore.writeInt` 的显式下标形态）。 */
    val applyIntAt: (String, LongArray, Long) -> Unit,
) {
    /** 给一个已装配 context 注入两个写面（onLoad 之前调用；未调用即 fail-closed 桩）。 */
    internal fun claim(context: ModContextImpl, packageId: String) {
        val write = ModScopedWrite(packageId, gate, context.runtime, applyIntAt)
        context.characterWriteApi = StoreCharacterWriteApi(store, write)
        context.arrayWriteApi = StoreArrayWriteApi(store, write)
    }
}
