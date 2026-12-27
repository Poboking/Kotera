package com.kotera.port.core.asset

/**
 * 一条资产声明（claim）—— 「某个 owner 声称 [key] 的内容是 [sha256]」的可裁决事实。
 *
 * ## 排序（写死，可单测；[compareTo] 升序，**大者胜**）
 *
 * 1. [AssetOrigin.rank]：`USER(3) > MOD(2) > PACK(1) > BUNDLED(0)`；
 * 2. [priority]：同 origin 内显式优先级，大者胜；
 * 3. [seq]：同 origin 同 priority 时**后装者胜**（装配期单调递增序号）；
 * 4. [sha256] / [AssetOwner.id]：仅用于**全序稳定**（同分时结果不依赖插入顺序），
 *    不代表语义优先级。
 *
 * 败者不静默丢弃：[AssetIndex.conflicts] 把它们交出去，由可观测面记 `AssetConflict`。
 *
 * ## 为什么 sha 必填且校验
 *
 * 「内容版本 = sha256」是本设计的核心：heal / 删除 / 双通道对拍全按它判等。
 * 缺 sha 的 claim 等于回到「按长度猜」，故构造期就要求 64 位小写十六进制。
 */
data class AssetClaim(
    val key: AssetKey,
    val origin: AssetOrigin,
    val owner: AssetOwner,
    val bytes: Long,
    val sha256: String,
    val priority: Int = 0,
    val seq: Long = 0,
) : Comparable<AssetClaim> {

    init {
        require(bytes >= 0) { "bytes 不得为负：$bytes" }
        require(isSha256Hex(sha256)) { "sha256 必须是 64 位小写十六进制：'${sha256.take(80)}'" }
    }

    /** 是否胜过 [other]（严格大于；相等表示两条 claim 完全同权，应由 [compareTo] 的稳定尾键分开）。 */
    fun winsOver(other: AssetClaim): Boolean = compareTo(other) > 0

    override fun compareTo(other: AssetClaim): Int {
        val byOrigin = origin.rank.compareTo(other.origin.rank)
        if (byOrigin != 0) return byOrigin
        val byPriority = priority.compareTo(other.priority)
        if (byPriority != 0) return byPriority
        val bySeq = seq.compareTo(other.seq)
        if (bySeq != 0) return bySeq
        val bySha = sha256.compareTo(other.sha256)
        if (bySha != 0) return bySha
        val byOwnerKind = owner.kind.ordinal.compareTo(other.owner.kind.ordinal)
        if (byOwnerKind != 0) return byOwnerKind
        return owner.id.compareTo(other.owner.id)
    }

    /** 身份三元组：同键同 origin 同 owner 只允许一条（重复声明按坏档处理）。 */
    val identity: String get() = "${origin.token}\u0000${owner.kind.token}\u0000${owner.id}"

    companion object {
        /** 小写十六进制 sha256 判定（大写拒收：写侧恒小写，避免同内容两种写法）。 */
        fun isSha256Hex(value: String): Boolean {
            if (value.length != 64) return false
            for (ch in value) {
                val ok = (ch in '0'..'9') || (ch in 'a'..'f')
                if (!ok) return false
            }
            return true
        }
    }
}
