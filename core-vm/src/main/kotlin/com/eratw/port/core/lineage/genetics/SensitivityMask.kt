package com.eratw.port.core.lineage.genetics

/**
 * 敏感度位掩码（L2.1 genetics，CONTRACT-HIMERA-W3.md §2-L2.1）。
 *
 * 契约只规定 [AppearanceDescriptor.sensitivityMask] 为整数位掩码，未给语料 C# 锚；
 * 下列位是本 lane 定义的最小通道集（皮肤 / 耳 / 颈 / 胸 / 腰 / 腿 / 核心）。
 * 位序即持久化线格式，新增通道只能在 [MAX_BIT] 之后追加，不得复用旧位。
 */
object SensitivityMask {
    /** 皮肤敏感。 */
    const val SKIN: Int = 1 shl 0

    /** 耳部敏感。 */
    const val EAR: Int = 1 shl 1

    /** 颈部敏感。 */
    const val NECK: Int = 1 shl 2

    /** 胸部敏感。 */
    const val CHEST: Int = 1 shl 3

    /** 腰部敏感。 */
    const val WAIST: Int = 1 shl 4

    /** 腿部敏感。 */
    const val LEG: Int = 1 shl 5

    /** 核心敏感。 */
    const val CORE: Int = 1 shl 6

    /** 当前已定义的最高位下标（含）。 */
    const val MAX_BIT: Int = 6

    /** 全部合法位的并集；掩码中出现此集合之外的位即构造失败。 */
    const val KNOWN_MASK: Int = (1 shl (MAX_BIT + 1)) - 1

    /** 掩码是否只含已定义位。 */
    fun isKnown(mask: Int): Boolean = mask and KNOWN_MASK.inv() == 0
}
