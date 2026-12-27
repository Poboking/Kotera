package com.kotera.port.core.mod

import com.kotera.port.core.diag.RuntimeDiagnostics
import com.kotera.port.core.vars.DimSpec
import com.kotera.port.modapi.ModApiCapability

/**
 * mod 存储的宿主保留键前缀（ModDX2-A）：以 `__kotera.` 开头的 storage 键归宿主记账专用，作者不得
 * put/remove。分层强拒已由 ModDX-4 BS 落地（方案 A 宿主专用门）：作者面 BoundStorage
 * put/remove 对保留前缀 fail-closed 拒；宿主记账只经 `putReservedKey`（ModStorageStore 唯一
 * 宿主写门，非保留前缀键同样拒——双向 fail-closed）。本常量为该前缀的单源。
 */
const val MOD_STORAGE_RESERVED_KEY_PREFIX: String = "__kotera."

/**
 * per-package 版本记账键（ModDX2-A）：每包 storage 段里记录「宿主最后一次记账的本包 manifest
 * 版本」的保留键，值 = 版本原文字符串。落在 [ModStorageStore] 的普通分段里，随 `.rt2` 侧车
 * 免费往返（零格式变更）。保留前缀约定见 [MOD_STORAGE_RESERVED_KEY_PREFIX]。
 */
const val MOD_STORAGE_PACKAGE_VERSION_KEY: String = "__kotera.pkgVersion"

/** 单 mod 的终局状态：是否启用成功、失败原因（进交付报告，不吞异常）。 */
data class ModRuntimeState(
    val packageId: String,
    val active: Boolean,
    val failure: Throwable?,
)

/**
 * 宿主一次性装配快照（[ModRuntimeHost.configure] 的唯一入参）。
 *
 * 全部字段带缺省值 = 与「逐属性零散赋值前」逐位等价；装配侧只填真接上的那几面即可。
 * 用 data class 是刻意的：拷贝一份改一项（copy）就能表达台架 / 单测的局部装配，
 * 且 detekt 的参数个数规则对 data class 不设阈值。
 */
data class ModHostWiring(
    val timing: ModTimingLedger? = null,
    val handlerBudget: ModHandlerBudget? = null,
    val durableInteractionHost: DurableInteractionHost? = null,
    val settings: Map<String, ModSettingsSnapshot> = emptyMap(),
    val knownEventKeys: Set<String> = emptySet(),
    val knownFunctionKeys: Set<String> = emptySet(),
    val gameStateWriteApplier: ModDx4WriteApplier? = null,
    /**
     * 无前缀变量段的目标注册面（MOD-OWN-1 B）：mod manifest 里 `globalDims` 声明的全局变量，
     * 在 install 段、onLoad 之前逐条交给它，使 ERB 侧能按裸名（无前缀）读写。
     *
     * 生产接线 = `{ spec -> store.declareUserVar(spec) }`（VariableStore.kt:2707：声明期自带
     * 系统变量重名 / 重复定义 / 形状闸的 fail-closed）。null（缺省）= 本宿主没有变量面，
     * globalDims 只停在 DeclarationRegistry（即 FileSystemOps.kt:920-926 记载的旧断链状态，
     * 与加本字段前逐位等价：不建表、不查表、零开销）。
     */
    val erbGlobalDimDeclarer: ((DimSpec) -> Unit)? = null,
    val resources: ModResourceStore? = null,
    val strings: ModStringsRegistry = ModStringsRegistry(),
    val language: String = DEFAULT_MOD_LANGUAGE,
    val audioSink: ModAudioSink? = null,
    /**
     * 声明式渲染汇（v25 渲染开放面）：非 null 时宿主把 [ModApiCapability.RENDER] 计入
     * `supportedCapabilities`，并在每个 context 装配时下发绑定 `render`；卸载 / 回滚 /
     * 重装替换自动撤销本包全部屏声明。null（缺省）= 本宿主没有渲染面，
     * `context.render` 保持 fail-closed 桩。
     */
    val renderSink: ModRenderSink? = null,
    val diagnostics: RuntimeDiagnostics? = null,
    /**
     * 显式声明「本宿主支持哪些能力位」（v23 能力闸的信息面）。null（缺省）= 由
     * [ModRuntimeHost] 按真实接线推导；壳层比 core 更清楚自己接了哪些面时在这里写死 —— 典型
     * 是 SETTINGS：首次装载时设置快照表还是空表，推导会误判「未接线」而把声明了它的新装包
     * 拒掉。
     */
    val supportedCapabilities: Set<ModApiCapability>? = null,
)
