package com.eratw.port.core.mod

import com.eratw.port.modapi.ModApiCapability

/**
 * 版本协商的失败类型（Lane E：API/ABI 版本 + 每 mod 数据版本）。
 *
 * 五个类型都继承 [IllegalStateException]，并且**消息本身就是玩家/作者可读的失败原因**：
 * 装配侧把它们按既有 `mod.install pkg=… active=false failure=<简单类名>: <消息>` 行打到日志面，
 * [com.eratw.port.android.ModManageDiagnostics] 只解析这条通道、不改格式。v23 起多出能力位闸
 * （[ModCapabilityMissingException]），排在前两个版本闸之后、同一个失败通道。
 */
class ModApiVersionMismatchException(
    packageId: String,
    requiredApiVersion: Int,
    kernelApiVersion: Int,
) : IllegalStateException(
    "mod $packageId 需要 mod API v$requiredApiVersion，本体内核只到 v$kernelApiVersion",
)

/** 存档数据版本高于 mod 声明（用户装了旧版 mod 打开新档）：拒绝该 mod，不静默降级写坏新版数据。 */
class ModDataVersionDowngradeException(
    packageId: String,
    storedDataVersion: Int,
    declaredDataVersion: Int,
) : IllegalStateException(
    "mod $packageId 的数据版本降级：存档记录 v$storedDataVersion，mod 只声明到 v$declaredDataVersion" +
        "（拒绝装载，避免旧版 mod 写坏新版数据）",
)

/** [com.eratw.port.modapi.EraMod.onMigrate] 抛异常：per-mod 隔离后作为该 mod 的失败原因。 */
class ModDataMigrationException(
    packageId: String,
    fromDataVersion: Int,
    toDataVersion: Int,
    cause: Throwable,
) : IllegalStateException(
    "mod $packageId 数据迁移 v$fromDataVersion→v$toDataVersion 失败：" +
        "${cause::class.java.simpleName}: ${cause.message}",
    cause,
)

/**
 * 能力位闸（v23，[ModRuntimeHost] 装载期在版本闸之后判）：「作者声明了 [EraMod.requiredCapabilities]、
 * 本宿主没接这一面」时的拒载原因。与版本闸同形 —— 只拒该 mod（active=false），storage 数据整段
 * 留下不破坏；[missingCapabilities] 按 [ModApiCapability] 声明序给出，稳定可断言。
 */
class ModCapabilityMissingException(
    val packageId: String,
    val missingCapabilities: List<ModApiCapability>,
) : IllegalStateException(
    "mod $packageId 声明了本宿主未接线的能力位：" +
        missingCapabilities.joinToString("、") { it.name },
)

/**
 * 包指纹闸（Wave 2G 防串档）：档里记录的实现指纹与当前装载的实现不一致。
 *
 * 判据是「packageId + 实现类全名」的 SHA-256（见 [packageFingerprintOf]），与版本号无关 ——
 * 正常升级（包版本 / 数据版本 / API 版本变化）不会触发本闸，只有「另一个实现占了同一个
 * packageId」才会。与其余闸同形：只拒该 mod（active=false），storage 段整段留下不破坏。
 *
 * [storedFingerprint] / [currentFingerprint] 原样进消息，便于作者对照是哪个实现占了这份数据。
 */
class ModPackageFingerprintMismatchException(
    val packageId: String,
    val storedFingerprint: String,
    val currentFingerprint: String,
) : IllegalStateException(
    "mod $packageId 的存档指纹不符：旧数据属于另一个实现（档里记录 $storedFingerprint，" +
        "当前装载 $currentFingerprint）—— 拒绝装载，旧数据整段保留不破坏（防串档）",
)

