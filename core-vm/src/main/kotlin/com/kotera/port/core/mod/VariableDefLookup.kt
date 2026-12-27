package com.kotera.port.core.mod

import com.kotera.port.core.err.CodeEE
import com.kotera.port.core.vars.VarDef
import com.kotera.port.core.vars.VariableStore

/**
 * 作者面按名查变量定义的**唯一口径**：系统变量表（[VariableStore.registry]）∪ 用户变量表。
 *
 * ## 为什么不能只用 registry
 *
 * 语料里 `#DIM SAVEDATA SHAFFLE_ARRAY, 1000` 这类声明进的是**用户变量表**（`userVars`），
 * 不进系统变量表。只查 `registry.def(name)` 会让 REQ-3 的整条面在真机上百分之百「键不存在」——
 * 而单测里若用系统变量当夹具，还会全绿。这正是 2026-12 那一轮踩过的坑（W2 的
 * `knownGlobals` 初版只扫 registry，用例全红）。
 *
 * 解析次序与变量层 `bindOf` 一致：**先用户变量、后系统变量**（同名时用户变量优先，虽然装载期
 * 已有重名闸）；写面与读面因此看到同一个定义。
 *
 * public：`:app` 装配侧构造两个写授权闸（`ModDx4WriteGate.build` / `ModScopedWriteGate.build`）
 * 时要用**同一条** defOf 口径，否则闸说「键不存在」而变量层写得进去（或反过来）。
 */
fun VariableStore.defForAuthorFace(name: String): VarDef? {
    val key = name.trim().substringBefore(':')
    return if (key.isEmpty()) null else userVar(key)?.def ?: registry.def(key)
}

/**
 * 作用域授权键的**归一键**：`CFLAG:好感度` → `CFLAG:12`（数字下标原样保留），裸变量名 → 大写。
 *
 * ## 为什么授权匹配不能用原文
 *
 * 授权键是作者手写的文本，而 `CFLAG:好感度` 与 `CFLAG:12` 是**同一格**。按原文匹配会让
 * 「声明关键字、写数字」（或反过来）被拒 —— 那不是安全，是把一格拆成两种身份，症状是
 * 「我明明声明了却写不进去」。
 *
 * 归一在**装载期对授权表**做一次、在**调用点对写键**做一次，两边落到同一个数字形态。
 * 解析失败（关键字不在本局 CSV / 角色名表里）返回 null：装载期 = 坏 grant 整包拒，
 * 调用点 = 未授权（fail-closed）。
 */
fun VariableStore.canonicalScopedKey(key: String): String? {
    val parts = key.trim().split(':')
    val name = parts[0].trim().uppercase()
    return when {
        name.isEmpty() -> null
        parts.size == 1 -> name
        defForAuthorFace(name) == null -> null
        else -> numericKey(name, parts)
    }
}

/** 下标段逐个归一到数字；任一解析不出来即 null（装载期 = 坏 grant，调用点 = 未授权）。 */
private fun VariableStore.numericKey(name: String, parts: List<String>): String? {
    val out = StringBuilder(name)
    for (dim in 1 until parts.size) {
        val raw = parts[dim].trim()
        val resolved = raw.toLongOrNull() ?: try {
            keywordToInteger(name, dim, raw)
        } catch (expected: CodeEE) {
            null
        }
        if (resolved == null) return null
        out.append(':').append(resolved)
    }
    return out.toString()
}
