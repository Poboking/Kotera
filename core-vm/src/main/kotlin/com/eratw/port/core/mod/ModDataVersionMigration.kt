package com.eratw.port.core.mod

import com.eratw.port.modapi.EraMod
import com.eratw.port.modapi.ModApi
import com.eratw.port.modapi.ModApiCapability
import com.eratw.port.modapi.Registration

/**
 * 会话级撤销面：服务发布表 + 自带三语文案表。
 *
 * 绑成一个值传：这两者必须同进同退（撤注册项的同时撤文案、撤服务发布），而文件级的
 * `revokeEntry` / `rejectEntryOnRestore` / `reconcileDataVersions` 已经把参数表顶到
 * detekt `LongParameterList` 阈值上沿，再各加一个 `strings` 形参就过不了闸。
 */
internal class RevokeFaces(
    val services: ModServiceRegistryImpl,
    val strings: ModStringsRegistry,
    val render: ModRenderSink? = null,
)

/**
 * 撤销单个 mod 的全部注册项：委托 [revokeRegistrations] 逐个撤销，单个抛错不中断其余但要记录。
 * 只处理传入的 entry，绝不触碰其它 mod（双 mod 失败隔离的回滚面）。
 *
 * 放文件级而非宿主类内：宿主类函数数已被 detekt `TooManyFunctions` 压到阈值上沿（10 个），
 * 这类无第二份状态的单 entry 操作挪出来才不撑爆；实现只读 entry 自身字段，不摸宿主其它状态。
 *
 * [faces] 的文案半是「本包自带文案表的清空面」：`onLoad` 里声明的文案必须随卸载/失败回滚一起消失
 * （否则重新装载前的旧键还能被渲染侧解析到，与注册项撤销不同步）。
 */
internal fun revokeEntry(
    entry: ModRuntimeHost.Entry,
    reason: String,
    faces: RevokeFaces,
) {
    // 契约边界 4：撤销注册项与撤销服务发布是同一件事的两半（卸载/失败回滚后不允许再被查到）。
    faces.services.revokePackage(entry.context.packageId)
    // 渲染面同步：撤掉本包文案，避免「贡献项没了但旧文案仍出现在别处」的错位。
    faces.render?.revokeAll(entry.context.packageId)
    entry.context.adoptRender(FailClosedRenderApi(entry.context.packageId))
    faces.strings.clear(entry.context.packageId)
    val pending = entry.registrations.toList()
    entry.registrations.clear()
    revokeRegistrations(pending) { t ->
        entry.context.logger.warn(
            "$reason：单个 unregister 抛错已记录并跳过，继续撤销其余项" +
                "（${t::class.java.simpleName}: ${t.message}）",
        )
    }
}

/**
 * 相位通知的公共扇出（文件级私有：宿主类自身函数数已被 detekt 阈值压到 11，这类纯循环
 * 放外面才不撑爆 `TooManyFunctions`，同时不引入任何第二份状态）。
 *
 * 隔离口径：只发已启用且未关闭的 mod；单个抛异常记录后继续，不 revoke、不改 enabled/failure。
 */
internal fun notifyEntries(
    entries: Collection<ModRuntimeHost.Entry>,
    tag: String,
    ledger: ModTimingLedger?,
    call: (EraMod) -> Unit,
) {
    for (entry in entries) {
        if (!entry.enabled || entry.shutDown) continue
        // mod 的相位回调可能抛任何 Throwable（含 VM 抛出的 Error 子类），隔离口径就是全兜；
        // 用 runCatching 而非 catch(Throwable)，既保住全兜语义又不必引入 detekt 抑制。
        runCatching { runMeasured(ledger, entry.context.packageId, "lifecycle.$tag") { call(entry.mod) } }
            .onFailure { t ->
                entry.context.logger.warn(
                    "$tag 异常已隔离（不二次抛）：${t::class.java.simpleName}: ${t.message}",
                )
            }
    }
}

/**
 * 有账本时测量、无账本时零开销直调（文件级私有：宿主类内函数数已到 detekt 阈值上沿，
 * 这类无状态包装放外面才不撑爆 `TooManyFunctions`）。
 *
 * 旁路零点：`ledger == null` 时不取时钟、不建对象、不进 HashMap ⇒ golden 与关态零日志逐位不变。
 */
internal fun runMeasured(
    ledger: ModTimingLedger?,
    packageId: String,
    scope: String,
    block: () -> Unit,
) {
    if (ledger == null) block() else ledger.measureValue(packageId, scope, block)
}

/** 随机派生种子的公共扇出：已关闭的 mod 不再跟着换（与 [notifyEntries] 同口径）。 */
internal fun fanoutRandomSeed(entries: Collection<ModRuntimeHost.Entry>, decisionSeed: Long) {
    for (entry in entries) {
        if (entry.shutDown) continue
        entry.context.adoptRandomSeed(decisionSeed)
    }
}

/**
 * 逐个撤销注册项：单个 unregister 抛错只经 [onError] 记录，不中断其余撤销。
 *
 * 纯函数式工具（不持有任何状态），故放在宿主类外：宿主类自身的函数数已被 detekt 的
 * `TooManyFunctions` 压到阈值上沿，这类无状态循环不该再占一个名额。
 * 用 `runCatching` 全兜 Throwable，与「注册项回滚不能因单个坏项中断」的既有语义一致。
 */
fun revokeRegistrations(registrations: List<Registration>, onError: (Throwable) -> Unit) {
    for (registration in registrations) {
        runCatching { registration.unregister() }.onFailure(onError)
    }
}

/**
 * 版本门（Lane E）：先判作者面契约版（mod 要求比本体内核新 ⇒ 拒），再判数据版降级
 * （档内记录版本高于 mod 声明 ⇒ 拒，避免旧版 mod 写坏新版数据），v23 起再判能力位闸
 * （作者声明了 [EraMod.requiredCapabilities] 而 [supportedCapabilities] 没这一面 ⇒ 拒）。
 * 三道闸同一个失败通道：只拒该 mod、storage 数据整段留下、其余 mod 照常。放行则直接返回。
 *
 * 拒绝时的处置：落非 canonical 错误行（canonical 的 `mod.install … active=false failure=…`
 * 行由装配侧按 [ModRuntimeState] 报告打，这里不重复），把该包段退回非激活，然后抛出交给
 * install 的构造段围栏统一记报告。fail-closed：即使包在容器里本来是激活态（预置/读档容器），
 * 被拒的 mod 也不许留激活段，否则它的数据会被后续写出当成「在用」。
 *
 * 文件级私有：宿主类内函数数已抵 detekt `TooManyFunctions` 阈值，这类无状态判定放外面，
 * 与 [notifyEntries] / [runMeasured] 同一取舍。
 */
internal fun enforceVersionGate(
    packageId: String,
    mod: EraMod,
    storage: ModStorageStore,
    supportedCapabilities: Set<ModApiCapability>,
    logSink: (String) -> Unit,
) {
    // 指纹闸（Wave 2G）先于版本闸：换成另一个实现时，版本闸可能全部放行（API/数据版本都够），
    // 只有身份指纹能认出「这份段不是你在写」。失败文案独立于版本闸，避免既有的版本失败断言错认。
    val fingerprintFailure = storageFingerprintMismatch(packageId, mod, storage)
    if (fingerprintFailure != null) {
        logSink(
            "[$packageId][ERROR] 存档指纹不符，本 mod 不进入生命周期 " +
                "cause=${fingerprintFailure::class.java.simpleName}:${fingerprintFailure.message}",
        )
        storage.deactivate(packageId)
        throw fingerprintFailure
    }
    val failure = when {
        mod.apiVersion > ModApi.VERSION ->
            ModApiVersionMismatchException(packageId, mod.apiVersion, ModApi.VERSION)
        else -> {
            val stored = storage.dataVersionsByPackage[packageId]
            when {
                stored != null && stored > mod.dataVersion ->
                    ModDataVersionDowngradeException(packageId, stored, mod.dataVersion)
                else -> {
                    // 能力闸（v23）：版本闸放行后按作者声明集判「有没有这一面」。缺失位按枚举声明序
                    // （= 稳定序）列出；未声明任何能力位的 mod 走同一路径但差集恒空，行为零变化。
                    val missing = ModApiCapability.entries.filter {
                        it in mod.requiredCapabilities && it !in supportedCapabilities
                    }
                    if (missing.isEmpty()) return
                    ModCapabilityMissingException(packageId, missing)
                }
            }
        }
    }
    logSink(
        "[$packageId][ERROR] 版本协商失败，本 mod 不进入生命周期 " +
            "cause=${failure::class.java.simpleName}:${failure.message}",
    )
    storage.deactivate(packageId)
    throw failure
}

/**
 * 迁移窗口的调用器：成功返回 null，失败返回 [ModDataMigrationException]（装载期原样抛给既有
 * per-mod 隔离 catch，读档缝据此拒载）。
 *
 * 用 `runCatching` 全兜 Throwable：mod 回调可能抛任何 Throwable，隔离口径就是全兜；例外零开销
 * 口径与 [runMeasured] 相同（有账本记账、无账本不取时钟）。
 */
internal fun runMigration(
    entry: ModRuntimeHost.Entry,
    fromDataVersion: Int,
    toDataVersion: Int,
    ledger: ModTimingLedger?,
): Throwable? = runCatching {
    runMeasured(ledger, entry.context.packageId, "lifecycle.onMigrate") {
        entry.mod.onMigrate(fromDataVersion, toDataVersion)
    }
}.exceptionOrNull()?.let {
    ModDataMigrationException(entry.context.packageId, fromDataVersion, toDataVersion, it)
}

/**
 * 迁移 + 失败回滚：迁移前快照该包存储段，[runMigration] 失败时把段键值与版本号恢复到迁移前，
 * 避免 onMigrate 中途抛错留下半迁移写入（版本号本就只在成功后写回，这里补上数据段的原子性）。
 * 快照缺失（段不存在）时不回滚——迁移路径上段必然存在。
 */
internal fun runMigrationWithRollback(
    entry: ModRuntimeHost.Entry,
    fromDataVersion: Int,
    toDataVersion: Int,
    storage: ModStorageStore,
    ledger: ModTimingLedger?,
): Throwable? {
    val packageId = entry.context.packageId
    val snapshot = storage.snapshotSection(packageId)
    val failure = runMigration(entry, fromDataVersion, toDataVersion, ledger)
    if (failure != null && snapshot != null) {
        storage.restoreSection(packageId, snapshot)
    }
    return failure
}

/**
 * 装载期数据版本门与迁移（onLoad 之后、onEnable 之前的窗口）：返回失败原因，null = 窗口可以放行。
 *
 * - 无记录（新局 / 无侧车 / 档里没有本包分段）⇒ 直接落 declared，不迁移；
 * - 记录 == declared ⇒ 什么都不做；
 * - 记录 < declared ⇒ 调 `onMigrate`，成功后落 declared；
 * - 记录 > declared ⇒ 降级，已在进生命周期之前拒过，这里按 fail-closed 也返回失败。
 *
 * 用 when 表达式而非多 return，规避 detekt 的 ReturnCount 上限；迁移异常已由 [runMigration]
 * 包成 [ModDataMigrationException]。
 */
internal fun migrateForInstall(
    entry: ModRuntimeHost.Entry,
    storedDataVersion: Int?,
    declaredDataVersion: Int,
    storage: ModStorageStore,
    ledger: ModTimingLedger?,
): Throwable? = when {
    storedDataVersion == null -> {
        storage.setDataVersion(entry.context.packageId, declaredDataVersion)
        null
    }
    storedDataVersion > declaredDataVersion ->
        ModDataVersionDowngradeException(entry.context.packageId, storedDataVersion, declaredDataVersion)
    storedDataVersion < declaredDataVersion ->
        runMigrationWithRollback(entry, storedDataVersion, declaredDataVersion, storage, ledger) ?: run {
            storage.setDataVersion(entry.context.packageId, declaredDataVersion)
            null
        }
    else -> null
}

/**
 * 读档缝的数据版本核对/迁移（Lane E）。逐「已启用且未关闭」的 mod：
 * 无记录 ⇒ 落 declared（不迁移）；落后 ⇒ 迁移成功后落 declared；降级/迁移失败 ⇒ 只拒该 mod。
 *
 * 单个 mod 的任何失败都不影响其余 mod（per-mod 隔离口径与 install/shutdown 一致）。
 */
internal fun reconcileDataVersions(
    entries: Collection<ModRuntimeHost.Entry>,
    store: ModStorageStore,
    ledger: ModTimingLedger?,
    logSink: (String) -> Unit,
    faces: RevokeFaces,
) {
    for (entry in entries) {
        if (!entry.enabled || entry.shutDown) continue
        val packageId = entry.context.packageId
        val declared = entry.mod.dataVersion
        val stored = store.dataVersionsByPackage[packageId]
        when {
            stored == null -> store.setDataVersion(packageId, declared)
            stored > declared -> {
                val failure = ModDataVersionDowngradeException(packageId, stored, declared)
                rejectEntryOnRestore(entry, failure, store, logSink, faces)
            }
            stored < declared -> {
                val failure = runMigrationWithRollback(entry, stored, declared, store, ledger)
                if (failure == null) {
                    store.setDataVersion(packageId, declared)
                } else {
                    rejectEntryOnRestore(entry, failure, store, logSink, faces)
                }
            }
        }
    }
}

/**
 * 读档缝版本门的拒载：撤销该 mod 全部注册项、标失败/停用、把它的段退回非激活（数据整段留下，
 * 后续按孤儿段原样写回 —— 不删数据、不静默降级），并打 canonical 失败行。
 *
 * 生产读档缝没有 install 报告可复用，这行日志就是「原因上屏」的唯一通道；格式必须与装配侧
 * `mod.install pkg=… active=false failure=<简单类名>: <消息>` 逐字一致（诊断面按它解析）。
 */
internal fun rejectEntryOnRestore(
    entry: ModRuntimeHost.Entry,
    failure: Throwable,
    store: ModStorageStore,
    logSink: (String) -> Unit,
    faces: RevokeFaces,
) {
    entry.failure = failure
    entry.enabled = false
    // 读档拒载同样是「本包不再启用」：服务发布与自带文案一并撤销（渲染侧不许再解析到停用包的键）。
    faces.render?.revokeAll(entry.context.packageId)
    entry.context.adoptRender(FailClosedRenderApi(entry.context.packageId))
    faces.services.revokePackage(entry.context.packageId)
    faces.strings.clear(entry.context.packageId)
    val pending = entry.registrations.toList()
    entry.registrations.clear()
    revokeRegistrations(pending) { t ->
        entry.context.logger.warn(
            "读档版本拒载回滚：单个 unregister 抛错已记录并跳过（${t::class.java.simpleName}: ${t.message}）",
        )
    }
    store.deactivate(entry.context.packageId)
    logSink(
        "mod.install pkg=${entry.context.packageId} active=false failure=" +
            "${failure::class.java.simpleName}: ${failure.message}",
    )
}
