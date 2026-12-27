package com.kotera.port.core.nativevm

import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.core.vars.DimSpec

/** private-dim 段（含默认值三态 null/empty/present 与默认浮点）的装配。 */
@Suppress("UNCHECKED_CAST")
internal object NativeBootMetaPrivateDimReader {
    fun read(raw: Array<Any>): List<BootMetadata.PrivateDim> {
        val strings = raw[META_SLOT_STRINGS] as Array<String>
        val data = raw[META_SLOT_PRIVATE_DIMS] as IntArray
        val dimsPool = raw[META_SLOT_PRIVATE_DIMS_DIMS] as IntArray
        val intsPool = raw[META_SLOT_PRIVATE_DEF_INTS] as LongArray
        val strIds = raw[META_SLOT_PRIVATE_DEF_STR_IDS] as IntArray
        val floatBits = raw[META_SLOT_PRIVATE_DEF_FLOAT_BITS] as LongArray
        val n = data.size / META_PRIVATE_DIM_STRIDE
        val out = ArrayList<BootMetadata.PrivateDim>(n)
        for (i in 0 until n) {
            val b = i * META_PRIVATE_DIM_STRIDE
            val flags = data[b + META_PRIV_F_FLAGS]
            val dimsOff = data[b + META_PRIV_F_DIMS_OFF]
            val dimsLen = data[b + META_PRIV_F_DIMS_LEN]
            val dims = dimsPool.copyOfRange(dimsOff, dimsOff + dimsLen)
            val spec = DimSpec(
                name = strings[data[b + META_PRIV_F_NAME]],
                isStr = (flags and META_PRIV_FLAG_STR) != 0,
                dims = dims,
                isConst = (flags and META_PRIV_FLAG_CONST) != 0,
                isRef = (flags and META_PRIV_FLAG_REF) != 0,
                isGlobal = (flags and META_PRIV_FLAG_GLOBAL) != 0,
                isSavedata = (flags and META_PRIV_FLAG_SAVEDATA) != 0,
                isCharaData = (flags and META_PRIV_FLAG_CHARA) != 0,
                isStatic = (flags and META_PRIV_FLAG_STATIC) != 0,
                isPrivate = (flags and META_PRIV_FLAG_PRIVATE) != 0,
                isFloat = (flags and META_PRIV_FLAG_FLOAT) != 0,
                defaultsInt = decodeDefaultsInt(data, b, intsPool),
                defaultsStr = decodeDefaultsStr(data, b, strings, strIds),
                defaultsFloat = if (data[b + META_PRIV_F_DEF_FLOAT_KIND] == META_DEF_PRESENT) {
                    Double.fromBits(floatBits[i])
                } else {
                    null
                },
            )
            out.add(BootMetadata.PrivateDim(strings[data[b + META_PRIV_F_FUNC_KEY]], spec))
        }
        return out
    }

    private fun decodeDefaultsInt(data: IntArray, b: Int, pool: LongArray): LongArray? {
        val kind = data[b + META_PRIV_F_DEF_INT_KIND]
        val off = data[b + META_PRIV_F_DEF_INT_OFF]
        val len = data[b + META_PRIV_F_DEF_INT_LEN]
        return when (kind) {
            META_DEF_NULL -> null
            META_DEF_EMPTY -> LongArray(0)
            else -> pool.copyOfRange(off, off + len)
        }
    }

    private fun decodeDefaultsStr(data: IntArray, b: Int, strings: Array<String>, ids: IntArray): List<String>? {
        val kind = data[b + META_PRIV_F_DEF_STR_KIND]
        val off = data[b + META_PRIV_F_DEF_STR_OFF]
        val len = data[b + META_PRIV_F_DEF_STR_LEN]
        return when (kind) {
            META_DEF_NULL -> null
            META_DEF_EMPTY -> emptyList()
            else -> {
                val list = ArrayList<String>(len)
                for (j in 0 until len) {
                    list.add(strings[ids[off + j]])
                }
                list
            }
        }
    }
}
