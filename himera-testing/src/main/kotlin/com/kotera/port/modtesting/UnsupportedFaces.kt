/** C 档：引 mod-api jvmMain 的 ActionApi/ActionConstraint/ActionHandler/ActionProvider（ActionApi.kt）。 */
package com.kotera.port.modtesting

import com.kotera.port.modapi.ActionApi
import com.kotera.port.modapi.ActionConstraint
import com.kotera.port.modapi.ActionHandler
import com.kotera.port.modapi.ActionProvider
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.FunctionApi
import com.kotera.port.modapi.ModFunction
import com.kotera.port.modapi.Registration
import com.kotera.port.modapi.RosterProjectionApi

/**
 * 台架未覆盖的能力面统一 fail-closed：**抛 `UnsupportedOperationException`，不返回假值**。
 *
 * 为什么不通通给空实现：空实现会让作者用例在台架上「绿」，但同一份 mod 装进真引擎却因为面没接线
 * 而崩——这正是本台架要消灭的假绿。作者真需要这些面时，用 `:core-vm` 的宿主级装配（照
 * `mod-family` 既有用例），别在台架上偷看引擎内部。
 *
 * ModDX4-B6 起另有第三条路（不推翻 fail-closed 缺省）：经 [BenchFaces]（`runMod` /
 * [TestWorld.newContext] 的可选参数）把某个面换成作者自备实现；不注 = 本文件桩行为逐位不变。
 *
 * 界面贡献面（`roster` 之外的 `ui`）不在本文件：它已从 fail-closed 升级为录制型替身
 * [RecordingUi]（生产登记表本就支持交互项与可见性谓词，台架此前是缺口），见该类型 KDoc。
 */
internal fun unsupported(feature: String): Nothing = throw UnsupportedOperationException(
    "mod-testing 台架未实现 $feature（不在实体/关系/查询/存储最小闭环内）；" +
        "需要该能力面请改用 :core-vm 宿主级装配",
)

/** 角色槽投射面桩（缺省桩；可经 [BenchFaces.roster] 注入自备实现。投射是真内核职责，台架不伪造行号）。 */
internal class TestRoster : RosterProjectionApi {

    override fun project(id: EntityId): Int = unsupported("roster.project")

    override fun unproject(id: EntityId): Boolean = unsupported("roster.unproject")

    override val rosterGeneration: Long get() = unsupported("roster.rosterGeneration")

    override fun charIndexOfChecked(id: EntityId, expectedGeneration: Long): Int =
        unsupported("roster.charIndexOfChecked")
}

/** 决策/仲裁面桩（缺省桩；可经 [BenchFaces.actions] 注入自备实现，典型来源 = core-vm 真仲裁器）。 */
internal class TestActions : ActionApi {

    override fun provide(domain: String, provider: ActionProvider): Registration =
        unsupported("actions.provide")

    override fun on(handlerKey: String, handler: ActionHandler): Registration = unsupported("actions.on")

    override fun constraint(key: String, predicate: ActionConstraint): Registration =
        unsupported("actions.constraint")
}

/** ERB 可调函数面桩（缺省桩；可经 [BenchFaces.functions] 注入自备实现）。 */
internal class TestFunctions : FunctionApi {

    // 旧 Unit 口与 NativeFunctionApi 同形：内部转调 tracked 口（fail-closed 桩下同样抛 UOE，
    // 但调用形状与生产一致，避免旧 dex 走 (…)V 描述符时在桩上分叉）。
    @Deprecated("二进制兼容保留：新代码用 registerTracked。", level = DeprecationLevel.WARNING)
    override fun register(name: String, function: ModFunction) {
        registerTracked(name, function)
    }

    @Deprecated("二进制兼容保留：新代码用 overrideTracked。", level = DeprecationLevel.WARNING)
    override fun override(name: String, function: ModFunction) {
        overrideTracked(name, function)
    }

    override fun registerTracked(name: String, function: ModFunction): Registration =
        unsupported("functions.registerTracked")

    override fun overrideTracked(name: String, function: ModFunction): Registration =
        unsupported("functions.overrideTracked")

    override fun has(name: String): Boolean = unsupported("functions.has")
}

