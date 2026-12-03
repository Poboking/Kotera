package com.eratw.port.core.mech.jealousy

import com.eratw.port.core.mech.MechanicSaveSection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * M8 两张稀疏矩阵的读写与持久段（占有度 / 察觉度）。
 *
 * 只负责存储、钳位与段内编解码；阈值上升沿在这里只做「旧值 < 阈值 ≤ 新值」的判定，
 * 真正的 spike 请求与导演节流由 [JealousyMechanic] 经 [onRising] 接入。
 * 拆出本类是为了让「矩阵存储」与「导演节流」各自保持可读的职责边界。
 */
abstract class JealousyMatrixStore protected constructor(
    /** spike 阈值：占有度从阈值下方升到阈值及以上时触发 [onRising]。 */
    protected val spikeThreshold: Int,
) : MechanicSaveSection {

    private val possessMat = SparsePairMatrix()
    private val awareMat = SparsePairMatrix()

    override val sectionId: String = SECTION_ID
    override val version: Int = SECTION_VERSION

    /** 占有度非零条目数（稀疏性断言用）。 */
    val possessivenessEntryCount: Int get() = possessMat.size

    /** 察觉度非零条目数（稀疏性断言用）。 */
    val awarenessEntryCount: Int get() = awareMat.size

    /** 占有度越过阈值上升沿时的回调，由 [JealousyMechanic] 接到导演节流。 */
    internal abstract val onRising: (Int, Int) -> Unit

    /** 读 a 对 b 的占有度；未写过返回 0。 */
    fun possessiveness(a: Int, b: Int): Int = possessMat.get(a, b)

    /** 读 a 对 b 的察觉度；未写过返回 0。 */
    fun awareness(a: Int, b: Int): Int = awareMat.get(a, b)

    /** 增加占有度（amount ≥ 0）；越过阈值上升沿时请求 spike。 */
    fun addPossessiveness(a: Int, b: Int, amount: Int) {
        val before = possessMat.get(a, b)
        possessMat.add(a, b, amount)
        if (before < spikeThreshold && possessMat.get(a, b) >= spikeThreshold) onRising(a, b)
    }

    /** 直接设置占有度（value ≥ 0，0 = 删除）；越过阈值上升沿时请求 spike。 */
    fun setPossessiveness(a: Int, b: Int, value: Int) {
        val before = possessMat.get(a, b)
        possessMat.set(a, b, value)
        if (before < spikeThreshold && possessMat.get(a, b) >= spikeThreshold) onRising(a, b)
    }

    /** 衰减占有度（amount ≥ 0），钳到 0 并删条目；衰减不触发 spike。 */
    fun decayPossessiveness(a: Int, b: Int, amount: Int) = possessMat.decay(a, b, amount)

    /** 增加察觉度（amount ≥ 0）；察觉度不触发 spike。 */
    fun addAwareness(a: Int, b: Int, amount: Int) = awareMat.add(a, b, amount)

    /** 直接设置察觉度（value ≥ 0，0 = 删除）。 */
    fun setAwareness(a: Int, b: Int, value: Int) = awareMat.set(a, b, value)

    /** 衰减察觉度（amount ≥ 0），钳到 0 并删条目。 */
    fun decayAwareness(a: Int, b: Int, amount: Int) = awareMat.decay(a, b, amount)

    override fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(SECTION_VERSION)
            possessMat.encodeTo(d)
            awareMat.encodeTo(d)
        }
        return out.toByteArray()
    }

    override fun decode(bytes: ByteArray) {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val incomingVersion = input.readInt()
        require(incomingVersion == SECTION_VERSION) {
            "jealousy 段版本不兼容：$incomingVersion（支持 $SECTION_VERSION）"
        }
        val loadedPoss = SparsePairMatrix.decodeFrom(input, "possessiveness")
        val loadedAware = SparsePairMatrix.decodeFrom(input, "awareness")
        possessMat.copyFrom(loadedPoss)
        awareMat.copyFrom(loadedAware)
    }

    companion object {
        /** 段 id，与 [JealousyMechanic.id] 同值。 */
        const val SECTION_ID: String = "mech.jealousy"

        /** 段版本号；升版必须在 [decode] 里兼容旧版。 */
        const val SECTION_VERSION: Int = 1
    }
}
