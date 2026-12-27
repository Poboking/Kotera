package com.kotera.port.core.nativevm

import com.kotera.port.core.expr.Binary
import com.kotera.port.core.expr.Expr
import com.kotera.port.core.expr.FloatLiteral
import com.kotera.port.core.expr.FormStringTerm
import com.kotera.port.core.expr.FuncCall
import com.kotera.port.core.expr.IntLiteral
import com.kotera.port.core.expr.KeywordIndexArg
import com.kotera.port.core.expr.NullTerm
import com.kotera.port.core.expr.OperandType
import com.kotera.port.core.expr.OperatorCode
import com.kotera.port.core.expr.StrLiteral
import com.kotera.port.core.expr.Ternary
import com.kotera.port.core.expr.Unary
import com.kotera.port.core.expr.UnaryAfter
import com.kotera.port.core.expr.VarRef

/** 原生数组束中表达式节点相关表的只读切片（一次转型，循环内零转型）。 */
@Suppress("UNCHECKED_CAST")
internal class NodeSlices(raw: Array<Any>) {
    val strings = raw[META_SLOT_STRINGS] as Array<String>
    val tag = raw[META_SLOT_NODE_TAG] as IntArray
    val line = raw[META_SLOT_NODE_LINE] as IntArray
    val col = raw[META_SLOT_NODE_COL] as IntArray
    val ival = raw[META_SLOT_NODE_IVAL] as LongArray
    val str1 = raw[META_SLOT_NODE_STR1] as IntArray
    val str2 = raw[META_SLOT_NODE_STR2] as IntArray
    val aux = raw[META_SLOT_NODE_AUX] as IntArray
    val childOff = raw[META_SLOT_NODE_CHILD_OFF] as IntArray
    val childCnt = raw[META_SLOT_NODE_CHILD_CNT] as IntArray
    val children = raw[META_SLOT_CHILDREN] as IntArray
}

/**
 * 把扁平节点表按下标升序装配成 `Expr` / `FormPart` / `FormConversion` 对象表。
 *
 * 原生侧保证子节点下标恒小于父节点下标（后序发射），故一遍顺序扫描不需要递归。
 */
internal object NativeBootMetaExprReader {
    fun buildNodes(raw: Array<Any>): Array<Any?> {
        val t = NodeSlices(raw)
        val vals = arrayOfNulls<Any>(t.tag.size)
        for (i in vals.indices) {
            vals[i] = readNode(t, i, vals)
        }
        return vals
    }

    private fun readNode(t: NodeSlices, i: Int, vals: Array<Any?>): Any {
        return when (t.tag[i]) {
            META_NODE_INT -> IntLiteral(t.ival[i], t.line[i], t.col[i])
            META_NODE_FLOAT -> FloatLiteral(Double.fromBits(t.ival[i]), t.line[i], t.col[i])
            META_NODE_STR -> StrLiteral(t.strings[t.str1[i]], t.line[i], t.col[i])
            META_NODE_NULL -> NullTerm(t.aux[i] != 0, t.line[i], t.col[i])
            META_NODE_VAR -> readVar(t, i, vals)
            META_NODE_KIDX -> KeywordIndexArg(
                expr = childExpr(t, i, vals),
                varName = t.strings[t.str1[i]],
                dim = t.aux[i],
                line = t.line[i],
                col = t.col[i],
            )
            META_NODE_CALL -> readCall(t, i, vals)
            META_NODE_UNARY, META_NODE_UNARYA -> readUnary(t, i, vals, t.tag[i])
            META_NODE_BINARY -> readBinary(t, i, vals)
            META_NODE_TERN -> readTernary(t, i, vals)
            META_NODE_FORM -> FormStringTerm(
                NativeBootMetaFormReader.readParts(t, i, vals),
                t.line[i],
                t.col[i],
            )
            else -> NativeBootMetaFormReader.readNode(t, i, vals)
        }
    }

    private fun readVar(t: NodeSlices, i: Int, vals: Array<Any?>): VarRef {
        val aux = t.aux[i]
        val ty = if ((aux and META_TYPE_MASK) == META_TYPE_STR) OperandType.STR else OperandType.INT
        return VarRef(
            name = t.strings[t.str1[i]],
            indices = childExprList(t, i, vals),
            isNoArg = (aux and META_VAR_NOARG) != 0,
            operandType = ty,
            isConst = (aux and META_VAR_CONST) != 0,
            subKey = if (t.str2[i] < 0) null else t.strings[t.str2[i]],
            line = t.line[i],
            col = t.col[i],
        )
    }

    private fun readCall(t: NodeSlices, i: Int, vals: Array<Any?>): FuncCall {
        val off = t.childOff[i]
        val n = t.childCnt[i]
        val args = ArrayList<Expr?>(n)
        for (k in 0 until n) {
            val cid = t.children[off + k]
            args.add(if (cid < 0) null else vals[cid] as Expr)
        }
        val ty = if ((t.aux[i] and META_TYPE_MASK) == META_TYPE_STR) OperandType.STR else OperandType.INT
        return FuncCall(
            name = t.strings[t.str1[i]],
            args = args,
            operandType = ty,
            line = t.line[i],
            col = t.col[i],
        )
    }

    private fun readUnary(t: NodeSlices, i: Int, vals: Array<Any?>, tag: Int): Expr {
        val op = readOperator(t.aux[i])
        val operand = childExpr(t, i, vals)
        return if (tag == META_NODE_UNARY) {
            Unary(op, operand, t.line[i], t.col[i])
        } else {
            UnaryAfter(op, operand, t.line[i], t.col[i])
        }
    }

    private fun readBinary(t: NodeSlices, i: Int, vals: Array<Any?>): Binary {
        val off = t.childOff[i]
        val aux = t.aux[i]
        val op = readOperator(aux ushr META_BINARY_OP_SHIFT)
        val ty = if ((aux and META_TYPE_MASK) == META_TYPE_STR) OperandType.STR else OperandType.INT
        return Binary(
            op,
            vals[t.children[off]] as Expr,
            vals[t.children[off + 1]] as Expr,
            ty,
            t.line[i],
            t.col[i],
        )
    }

    private fun readTernary(t: NodeSlices, i: Int, vals: Array<Any?>): Ternary {
        val off = t.childOff[i]
        val ty = if ((t.aux[i] and META_TYPE_MASK) == META_TYPE_STR) OperandType.STR else OperandType.INT
        return Ternary(
            cond = vals[t.children[off]] as Expr,
            ifTrue = vals[t.children[off + 1]] as Expr,
            ifFalse = vals[t.children[off + 2]] as Expr,
            operandType = ty,
            line = t.line[i],
            col = t.col[i],
        )
    }

    private fun childExpr(t: NodeSlices, i: Int, vals: Array<Any?>): Expr =
        vals[t.children[t.childOff[i]]] as Expr

    private fun childExprList(t: NodeSlices, i: Int, vals: Array<Any?>): List<Expr> {
        val n = t.childCnt[i]
        val off = t.childOff[i]
        val out = ArrayList<Expr>(n)
        for (k in 0 until n) {
            out.add(vals[t.children[off + k]] as Expr)
        }
        return out
    }

    private fun readOperator(ord: Int): OperatorCode = OperatorCode.entries[ord]
}
