package com.eratw.port.modfamily.lineage

/**
 * 子嗣基因种子的确定性派生（LINEAGE-S1，蓝图 §4.2 geneticSeed 的落地面）。
 *
 * 纯函数：无 IO、无时钟、不用 kotlin.random（铁律 4）、无静态可变全局；**与调用顺序无关** ——
 * 同一四元组逐位复现，任一输入变化即全变。判例 = core-vm `DeterministicDeriver`
 * （SplitMix64 finalizer + FNV-1a 64，引擎侧 KDoc 明点名它是 K5 子嗣/ENTITY_RAND 遗传派生的地基）；
 * 本实现与其同族但独立成物：mod main 只许依赖 `:himera-api`（Gradle 依赖方向闸），引擎内部类不可 import。
 *
 * 蓝图原案的 `java.util.Random(geneticSeed)` 已裁定撤销（契约 §0.4）：java.util.Random 的
 * 48 位 LCG 状态空间窄、跨输入碰撞面大，且宿主平台语义不受本项目控制。
 *
 * 母键为初祖母锚时，[deriveChildSeed] 的 `motherRaw` 传锚 raw（负数，见 [LineageKey]）——
 * 不同初祖母的孩子种子自然分离；父亲缺省 MASTER 传 0L（[EntityId.NULL.raw]）。
 */
object GeneticSeed {

    /** FNV-1a 64 位偏移基。 */
    private val FNV_OFFSET: Long = 0xcbf29ce484222325uL.toLong()

    /** FNV-1a 64 位质数。 */
    private const val FNV_PRIME: Long = 0x100000001b3L

    /** SplitMix64 finalizer 第一乘子。 */
    private val SPLITMIX_MUL_1: Long = 0xbf58476d1ce4e5b9uL.toLong()

    /** SplitMix64 finalizer 第二乘子。 */
    private val SPLITMIX_MUL_2: Long = 0x94d049bb133111ebuL.toLong()

    /** 单字节掩码（FNV-1a 逐字节折叠用）。 */
    private const val BYTE_MASK: Long = 0xFFL

    /** 单字节位移（小端折叠用）。 */
    private const val BYTE_SHIFT: Int = 8

    /** SplitMix64 finalizer 三段 xor-shift 位移。 */
    private const val SPLITMIX_SHIFT_1: Int = 30
    private const val SPLITMIX_SHIFT_2: Int = 27
    private const val SPLITMIX_SHIFT_3: Int = 31

    /**
     * 从（世界种子, 生母键, 生父键, 全局出生序）四元组派生子嗣基因种子。
     *
     * 四输入按 FNV-1a 逐字段折叠（字段顺序即域分隔，无需额外标签），末经 SplitMix64 finalizer
     * 雪崩。`motherRaw`/`fatherRaw` 是 [LineageKey.raw]（实体身份或初祖母锚），不是任意业务数。
     *
     * @param worldSeed 世界种子（LineageMod 派生并持久化在 storage 的 worldSeed 键）。
     * @param motherRaw 生母节点键 raw；初祖母的孩子传锚 raw。
     * @param fatherRaw 生父节点键 raw；缺省 MASTER 传 0。
     * @param globalBirthOrder 全局出生序（1 起，本世界内唯一、单调）。
     */
    fun deriveChildSeed(
        worldSeed: Long,
        motherRaw: Long,
        fatherRaw: Long,
        globalBirthOrder: Long,
    ): Long {
        var h = FNV_OFFSET
        h = foldByteLE(h, worldSeed)
        h = foldByteLE(h, motherRaw)
        h = foldByteLE(h, fatherRaw)
        h = foldByteLE(h, globalBirthOrder)
        return splitMix64Finalize(h)
    }

    /** FNV-1a 单 Long 折叠：按小端逐字节异或混合进哈希态。 */
    private fun foldByteLE(h: Long, value: Long): Long {
        var acc = h
        var v = value
        repeat(BYTES_PER_LONG) {
            acc = (acc xor (v and BYTE_MASK)) * FNV_PRIME
            v = v ushr BYTE_SHIFT
        }
        return acc
    }

    /** SplitMix64 finalizer（三层 xor-shift 乘法雪崩）。 */
    private fun splitMix64Finalize(x: Long): Long {
        var z = x
        z = (z xor (z ushr SPLITMIX_SHIFT_1)) * SPLITMIX_MUL_1
        z = (z xor (z ushr SPLITMIX_SHIFT_2)) * SPLITMIX_MUL_2
        return z xor (z ushr SPLITMIX_SHIFT_3)
    }

    private const val BYTES_PER_LONG: Int = 8
}
