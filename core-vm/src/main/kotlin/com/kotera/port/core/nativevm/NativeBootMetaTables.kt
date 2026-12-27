package com.kotera.port.core.nativevm

import com.kotera.port.core.expr.Expr
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.proc.FuncMeta
import com.kotera.port.core.vars.DimParseConfig

/** 除表达式节点外的各段对象图装配（每段一个函数，保持逐字段语义与 Kotlin 读侧一致）。 */
@Suppress("UNCHECKED_CAST")
internal object NativeBootMetaTables {
    fun readLabels(raw: Array<Any>): Map<String, Map<String, Int>> {
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val keys = raw[META_SLOT_LABEL_SET_KEYS] as IntArray
        val offs = raw[META_SLOT_LABEL_SET_OFF] as IntArray
        val names = raw[META_SLOT_LABEL_NAMES] as IntArray
        val pcs = raw[META_SLOT_LABEL_PCS] as IntArray
        val out = LinkedHashMap<String, Map<String, Int>>()
        for (i in keys.indices) {
            val table = LinkedHashMap<String, Int>()
            for (j in offs[i] until offs[i + 1]) {
                table[strings[names[j]]] = pcs[j]
            }
            out[strings[keys[i]]] = table
        }
        return out
    }

    fun readFiles(raw: Array<Any>): Map<String, String> {
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val keys = raw[META_SLOT_FILE_KEYS] as IntArray
        val values = raw[META_SLOT_FILE_VALUES] as IntArray
        val out = LinkedHashMap<String, String>()
        for (i in keys.indices) {
            out[strings[keys[i]]] = strings[values[i]]
        }
        return out
    }

    fun readDataSections(raw: Array<Any>, vals: Array<Any?>): Map<Int, List<List<Expr>>> {
        val idxs = raw[META_SLOT_DATASEC_IDX] as IntArray
        val groupOff = raw[META_SLOT_DATASEC_GROUP_OFF] as IntArray
        val exprOff = raw[META_SLOT_GROUP_EXPR_OFF] as IntArray
        val ids = raw[META_SLOT_GROUP_EXPR_IDS] as IntArray
        val out = LinkedHashMap<Int, List<List<Expr>>>()
        for (i in idxs.indices) {
            val groups = ArrayList<List<Expr>>(groupOff[i + 1] - groupOff[i])
            for (g in groupOff[i] until groupOff[i + 1]) {
                val exprs = ArrayList<Expr>(exprOff[g + 1] - exprOff[g])
                for (e in exprOff[g] until exprOff[g + 1]) {
                    exprs.add(vals[ids[e]] as Expr)
                }
                groups.add(exprs)
            }
            out[idxs[i]] = groups
        }
        return out
    }

    fun readFunctions(raw: Array<Any>): List<FuncMeta> {
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val data = raw[META_SLOT_FUNCTIONS] as IntArray
        val n = data.size / META_FUNC_STRIDE
        val out = ArrayList<FuncMeta>(n)
        for (i in 0 until n) {
            val b = i * META_FUNC_STRIDE
            val flags = data[b + META_FUNC_F_FLAGS]
            out.add(
                FuncMeta(
                    index = data[b + META_FUNC_F_INDEX],
                    key = strings[data[b + META_FUNC_F_KEY]],
                    name = strings[data[b + META_FUNC_F_NAME]],
                    isEvent = (flags and META_FUNC_FLAG_EVENT) != 0,
                    isMethod = (flags and META_FUNC_FLAG_METHOD) != 0,
                    isOnly = (flags and META_FUNC_FLAG_ONLY) != 0,
                    isPri = (flags and META_FUNC_FLAG_PRI) != 0,
                    isLater = (flags and META_FUNC_FLAG_LATER) != 0,
                    isSingle = (flags and META_FUNC_FLAG_SINGLE) != 0,
                    returnsStr = (flags and META_FUNC_FLAG_RETURNS_STR) != 0,
                    argIntCount = data[b + META_FUNC_F_ARG_INT],
                    argStrCount = data[b + META_FUNC_F_ARG_STR],
                    localSize = data[b + META_FUNC_F_LOCAL_SIZE],
                    localsSize = data[b + META_FUNC_F_LOCALS_SIZE],
                    returnsFloat = data[b + META_FUNC_F_RETURNS_FLOAT] != 0,
                    floatLocalSize = data[b + META_FUNC_F_FLOAT_LOCAL_SIZE],
                    defIndex = data[b + META_FUNC_F_DEF_INDEX],
                    position = strings[data[b + META_FUNC_F_POSITION]],
                ),
            )
        }
        return out
    }

    fun readGlobalDims(raw: Array<Any>): List<BootMetadata.RawDim> {
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val data = raw[META_SLOT_GLOBAL_DIMS] as IntArray
        val n = data.size / META_GLOBAL_DIM_STRIDE
        val out = ArrayList<BootMetadata.RawDim>(n)
        for (i in 0 until n) {
            val b = i * META_GLOBAL_DIM_STRIDE
            out.add(
                BootMetadata.RawDim(
                    raw = strings[data[b + META_GDIM_F_RAW]],
                    file = strings[data[b + META_GDIM_F_FILE]],
                    line = data[b + META_GDIM_F_LINE],
                ),
            )
        }
        return out
    }

    fun readDimParseConfig(raw: Array<Any>): DimParseConfig {
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val header = raw[META_SLOT_HEADER] as IntArray

        val macroKeys = raw[META_SLOT_MACRO_KEYS] as IntArray
        val macroValues = raw[META_SLOT_MACRO_VALUES] as IntArray
        val macros = LinkedHashMap<String, String>()
        for (i in macroKeys.indices) {
            macros[strings[macroKeys[i]]] = strings[macroValues[i]]
        }

        val constKeys = raw[META_SLOT_CONST_KEYS] as IntArray
        val constValues = raw[META_SLOT_CONST_VALUES] as LongArray
        val ints = LinkedHashMap<String, Long>()
        for (i in constKeys.indices) {
            ints[strings[constKeys[i]]] = constValues[i]
        }

        val strKeys = raw[META_SLOT_STR_CONST_KEYS] as IntArray
        val strValues = raw[META_SLOT_STR_CONST_VALUES] as IntArray
        val strs = LinkedHashMap<String, String>()
        for (i in strKeys.indices) {
            strs[strings[strKeys[i]]] = strings[strValues[i]]
        }
        return DimParseConfig(
            systemSaveInBinary = header[META_HEAD_SYS_SAVE] != 0,
            macros = macros,
            intConstants = ints,
            strConstants = strs,
        )
    }

    fun readLoadWarnings(raw: Array<Any>): List<BootMetadata.LoadWarning>? {
        val header = raw[META_SLOT_HEADER] as IntArray
        if (header[META_HEAD_WARN_PRESENT] == 0) {
            return null
        }
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val files = raw[META_SLOT_LOAD_WARN_FILE] as IntArray
        val lines = raw[META_SLOT_LOAD_WARN_LINE] as IntArray
        val msgs = raw[META_SLOT_LOAD_WARN_MSG] as IntArray
        val out = ArrayList<BootMetadata.LoadWarning>(files.size)
        for (i in files.indices) {
            out.add(BootMetadata.LoadWarning(strings[files[i]], lines[i], strings[msgs[i]]))
        }
        return out
    }

    fun readParamDefaults(raw: Array<Any>, vals: Array<Any?>): Map<String, List<Expr?>> {
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val keys = raw[META_SLOT_PARAM_KEYS] as IntArray
        val offs = raw[META_SLOT_PARAM_ARG_OFF] as IntArray
        val nodes = raw[META_SLOT_PARAM_ARG_NODES] as IntArray
        val out = LinkedHashMap<String, List<Expr?>>()
        for (i in keys.indices) {
            val from = offs[i]
            val to = offs[i + 1]
            val defs: List<Expr?> = if (from == to) {
                emptyList()
            } else {
                val list = ArrayList<Expr?>(to - from)
                for (j in from until to) {
                    val nid = nodes[j]
                    list.add(if (nid < 0) null else vals[nid] as Expr)
                }
                list
            }
            out[strings[keys[i]]] = defs
        }
        return out
    }

    fun readMethodTypes(raw: Array<Any>): Map<String, BootMetadata.MethodType> {
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val keys = raw[META_SLOT_METHOD_KEYS] as IntArray
        val codes = raw[META_SLOT_METHOD_CODES] as IntArray
        val out = LinkedHashMap<String, BootMetadata.MethodType>()
        for (i in keys.indices) {
            val t = when (codes[i]) {
                META_METHOD_INT -> BootMetadata.MethodType.INT
                META_METHOD_STR -> BootMetadata.MethodType.STR
                else -> BootMetadata.MethodType.UNKNOWN
            }
            out[strings[keys[i]]] = t
        }
        return out
    }
}
