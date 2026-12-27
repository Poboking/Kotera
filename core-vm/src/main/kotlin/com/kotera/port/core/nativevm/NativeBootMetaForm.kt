package com.kotera.port.core.nativevm

import com.kotera.port.core.expr.Expr
import com.kotera.port.core.expr.FormConversion
import com.kotera.port.core.expr.FormPart

/** form 节点（Text / Embedded / Curly / Percent / YenAt）的装配（独立对象控函数数）。 */
internal object NativeBootMetaFormReader {
    fun readParts(t: NodeSlices, i: Int, vals: Array<Any?>): List<FormPart> {
        val n = t.childCnt[i]
        val off = t.childOff[i]
        val parts = ArrayList<FormPart>(n)
        for (k in 0 until n) {
            parts.add(vals[t.children[off + k]] as FormPart)
        }
        return parts
    }

    fun readNode(t: NodeSlices, i: Int, vals: Array<Any?>): Any {
        val off = t.childOff[i]
        return when (t.tag[i]) {
            META_NODE_PART_TEXT -> FormPart.Text(t.strings[t.str1[i]])
            META_NODE_PART_EMB -> FormPart.Embedded(
                vals[t.children[off]] as Expr,
                vals[t.children[off + 1]] as FormConversion,
            )
            META_NODE_CONV_CURLY -> FormConversion.Curly(readWidth(t, i, vals, off), t.aux[i] != 0)
            META_NODE_CONV_PERCENT -> FormConversion.Percent(readWidth(t, i, vals, off), t.aux[i] != 0)
            META_NODE_CONV_YENAT -> FormConversion.YenAt(
                vals[t.children[off]] as Expr,
                vals[t.children[off + 1]] as Expr,
            )
            else -> throw IllegalArgumentException("未知 form 节点标签: ${t.tag[i]}")
        }
    }

    private fun readWidth(t: NodeSlices, i: Int, vals: Array<Any?>, off: Int): Expr? =
        if (t.childCnt[i] == 0) null else vals[t.children[off]] as Expr
}
