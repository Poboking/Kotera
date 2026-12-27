/**
 * C 档：引 mod-api jvmMain 的 ModLogger（mod-api/src/jvmMain/kotlin/com/kotera/port/modapi/ModContext.kt）；依赖 jvmMain
 * 生成代码 FamilyFacade（samples/family/src/generated/kotlin/com/kotera/port/modfamily/generated/Family.kt；generated 仅经
 * jvmMain srcDir 接入）
 */
package com.kotera.port.modfamily.succession

import com.kotera.port.modapi.EntityApi
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.ModLogger
import com.kotera.port.modapi.SettingsApi
import com.kotera.port.modapi.StorageApi
import com.kotera.port.modfamily.generated.FamilyFacade

/**
 * [chooseSuccessor] 与继任清扫的**只读依赖快照**，由 [FamilyMod.successionView] 产出，只在 mod-family 内部接线。
 *
 * 与可变名册 [ChildRoster] 分开：名册是写路径（登记/摘除/写穿），本类只服务「选人 + 结算」这条读路径，
 * 两者共用同一份 `children` 内容（调用方传 [ChildRoster.snapshot] 的副本），避免一个视图同时服务
 * 死亡与继任两套语义。
 *
 * [logger] 走既有的 `context.logger` 面（不是自建日志通道）：继任结算只记一条 INFO，测试用台架的
 * `logEntries` 断言，生产面进宿主统一日志。
 */
internal data class SuccessionView(
    val settings: SettingsApi,
    val children: List<EntityId>,
    val entities: EntityApi,
    val family: FamilyFacade,
    val logger: ModLogger,
    val storage: StorageApi,
)
