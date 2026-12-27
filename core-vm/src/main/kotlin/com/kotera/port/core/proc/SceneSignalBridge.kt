package com.kotera.port.core.proc

import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.modapi.SceneSignal

/**
 * mod-api [SceneSignal] 的 core-vm 适配器：把 Mod 显式扣扳机转发到
 * [ProcessRuntime.requestSceneChange]（只置 `@Volatile` 布尔标志，由下一条语句执行前的
 * 语句边界一次性消费并回调宿主）。
 *
 * 线程口径与幂等性完全继承 [ProcessRuntime.requestSceneChange]：任意线程可调用、同一边界前
 * 重复调用合并为一次；本类不重建会话、不直接改代际。
 */
class ProcessRuntimeSceneSignal(
    private val runtime: ProcessRuntime,
) : SceneSignal {
    override fun notifySceneChanged() {
        runtime.requestSceneChange()
    }
}

/**
 * 会话级 [ProcessRuntime] 在 `store.aux`（[com.kotera.port.core.host.RuntimeAux]）上的装配槽名。
 *
 * 写侧 = [GameSession] 构造期（`runtime` 建好后）；读侧 = app `ModRuntimeAssembly.attach`
 * 在 `ModRuntimeHost.install` 之前包成 [ProcessRuntimeSceneSignal] 注入宿主。`attach` 只拿到
 * `VariableStore`（不拿 `GameSession` / `ProcessRuntime`），故经此槽把会话 runtime 接到 Mod
 * 装配面；槽随 `store` 生命周期，与既有 `ENTITY_RUNTIME_SLOT` / `MOD_LINK_CATALOG_SLOT` 同属
 * 「core 会话 → app 装配」的 aux 弱结构通道，不是语料变量名。
 */
const val SCENE_SIGNAL_RUNTIME_SLOT: String = "scene.signal.runtime"

/** CALLSHARP 显式切场景入口名（注册表按 uppercase 归一，注册 / 查表都走 NativeMethodRegistry）。 */
const val METHOD_SCENE_CHANGED: String = "SCENECHANGED"

/**
 * 给 CALLSHARP 用的切场景方法工厂：每个方法忽略全部实参，只调
 * [ProcessRuntime.requestSceneChange]。
 *
 * 为什么可以在语句执行中置位：`requestSceneChange` 只置 `@Volatile` 布尔，标志在**下一条语句
 * 执行前**的 `executeCore` 顶部（`consumeSceneChangeBoundary`，语句体 `exec()` 之前）被一次性
 * 取走并回调 `beginHost.onSceneChanged()`，故「本语句之后才算切换完成」的时序由既有语句边界
 * 保证；方法体本身不应、也不需要立即回调宿主。
 *
 * 注册相位见 [GameSession] 构造期注册（装载期 `prefillSharpLinks` 在宿主注册完之后裁决，
 * 构造期注册必被语料 CALLSHARP 解析到）。
 */
fun sceneSignalMethods(runtime: ProcessRuntime): Map<String, NativeMethod> =
    mapOf(
        METHOD_SCENE_CHANGED to NativeMethod { _ ->
            runtime.requestSceneChange()
        },
    )
