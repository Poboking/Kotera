package com.kotera.port.core.mod

import com.kotera.port.core.proc.defaultHashingPort
import com.kotera.port.modapi.EraMod
import com.kotera.port.modapi.ModValue
import com.kotera.port.spi.HashingPort

/**
 * 宿主保留键：某包的「实现指纹」（Wave 2G 防串档）。
 *
 * 与 [MOD_STORAGE_PACKAGE_VERSION_KEY] 并列落在同一份 MST1 段里（保留前缀命名空间只收宿主记账，
 * 作者面 [ModStorageStore.apiFor] 写侧对前缀 fail-closed 拒），随段走 .rt2 侧车。
 */
internal const val MOD_STORAGE_PACKAGE_FINGERPRINT_KEY: String = "__kotera.pkgHash"

/**
 * 某包当前实现的身份指纹：SHA-256（小写 hex）覆盖「packageId + 实现类全名」。
 *
 * ## 为什么是这两样
 *
 * packageId 是段的所有权声明，实现类全名是「谁在写这份数据」的事实来源 —— 两者一起才能区分
 * 「同一个 mod 的新版本」与「另一个 mod 冒用了同一个 packageId」。串档事故的形态正是后者：
 * 两个作者各自声明同名包，后装的那份把前一份的数据当自己的读，读到的键值与预期结构不符。
 *
 * ## 为什么版本号刻意不进指纹
 *
 * 包版本（manifest）、数据版本（[ModStorageStore.dataVersionsByPackage]）、API 版本都会在合法升级
 * 时变：数据版本有 `EraMod.onMigrate` 闸、包版本有 onPackageUpgrade 通知。把它们编进指纹，
 * 等于每次正常升级都判成串档、把老档整段拒掉。版本演进由既有版本闸各自负责，指纹只答「同一个
 * 作者的同一份实现吗」这一问。
 *
 * 稳定性：SHA-256 只依赖字符串内容，跨会话、跨进程、跨设备一致（不掺任何本地状态）。
 */
internal fun packageFingerprintOf(
    packageId: String,
    mod: EraMod,
    hashing: HashingPort = defaultHashingPort(),
): String {
    val identity = packageId + '\u0000' + mod.javaClass.name
    return hashing.sha256Hex(identity.encodeToByteArray())
}

/**
 * 只读窥视一个保留键：不建段、不改激活态、不记账。
 *
 * 容忍三种「没有值」：段不存在、键不存在、键是 ABSENT 墓碑（值为 null）—— 三者都返回 null，
 * 因为对「档里有没有记录」这一问它们同义（区分它们只会让调用方重复实现同一套判空）。
 * 键形状仍 fail-closed：非保留前缀键 require 拒，防止读出普通数据的第二通道。
 */
internal fun ModStorageStore.peekReservedKey(packageId: String, key: String): String? {
    require(key.startsWith(MOD_STORAGE_RESERVED_KEY_PREFIX)) {
        "peekReservedKey 只收保留前缀（$MOD_STORAGE_RESERVED_KEY_PREFIX）键，普通键走 apiFor 作者面：$key"
    }
    return (sections[packageId]?.get(key) as? ModValue.StrValue)?.value
}

/**
 * 指纹闸的判定（装载期，在版本闸之前跑）：一致或档里没有记录 ⇒ null（放行/待补写）；
 * 有记录且不一致 ⇒ 返回拒载原因，由调用方决定日志、退激活与抛出。
 *
 * 「档里没有记录」放行是零破坏的关键：本闸上线前的旧档一律没有该键，它们必须照常装载，
 * 装成功后由 [recordStorageFingerprint] 补写一次即可收敛（heal 一次，此后每次都判）。
 */
internal fun storageFingerprintMismatch(
    packageId: String,
    mod: EraMod,
    store: ModStorageStore,
    hashing: HashingPort = defaultHashingPort(),
): ModPackageFingerprintMismatchException? {
    val stored = store.peekReservedKey(packageId, MOD_STORAGE_PACKAGE_FINGERPRINT_KEY) ?: return null
    val current = packageFingerprintOf(packageId, mod, hashing)
    return if (stored == current) null else ModPackageFingerprintMismatchException(packageId, stored, current)
}

/**
 * 装载期补写指纹（幂等）：已有相同记录时是纯读 no-op，只有「档里没有」或「墓碑」才真写；
 * 返回本次是否实际写入了指纹（供失败回滚对称撤销：若本次只是新占空段且 onLoad/onEnable 失败
 * 且作者未写入任何业务键，应把这枚试探指纹一并清掉，不让一次失败安装把未落数据的包永久锁死）。
 *
 * 调用点在 [ModRuntimeHost] 的 runLoadEnable 开头（storage 已激活、onLoad 之前）：指纹要先于
 * 任何一次作者写落盘，否则 onLoad 半途失败留下的数据会没有归属记录。**不覆盖不同指纹** ——
 * 那种情况上游闸已拒载，本函数不会被叫到；若将来调用点变动，这里也守住「换实现不换记账」。
 */
internal fun ModStorageStore.recordStorageFingerprint(
    packageId: String,
    mod: EraMod,
    hashing: HashingPort = defaultHashingPort(),
): Boolean {
    val current = packageFingerprintOf(packageId, mod, hashing)
    if (peekReservedKey(packageId, MOD_STORAGE_PACKAGE_FINGERPRINT_KEY) == current) return false
    putReservedKey(packageId, MOD_STORAGE_PACKAGE_FINGERPRINT_KEY, current)
    return true
}

/**
 * 安装失败回滚时的指纹对称清理：仅当本次安装刚写入了指纹、且段里除这枚指纹外没有任何其他键
 * （说明该包在本次失败前没有任何持久化状态，作者在 onLoad 里也没写过任何数据）时移除指纹键。
 *
 * 若作者在 onLoad 中确实写过数据、或段里原本就有旧档/版本元数据，则保留指纹（已写数据仍需归属）。
 */
internal fun ModStorageStore.clearTransientFingerprintIfEmpty(packageId: String) {
    val section = sections[packageId] ?: return
    if (section.size == 1 && section.containsKey(MOD_STORAGE_PACKAGE_FINGERPRINT_KEY)) {
        section.remove(MOD_STORAGE_PACKAGE_FINGERPRINT_KEY)
    }
}
