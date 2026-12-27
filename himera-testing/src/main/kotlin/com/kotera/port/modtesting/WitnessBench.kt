/** C 档：引 core-vm jvmMain 的 core.mod.WitnessFrame/WitnessLayout 等与 core.vars.VariableStore（core.mod/core.vars 未上移）。 */
package com.kotera.port.modtesting

import com.kotera.port.core.mod.WitnessFrame
import com.kotera.port.core.mod.WitnessFrameReader
import com.kotera.port.core.mod.WitnessLayout
import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.InteractionContext

/**
 * witness 帧台架镜像（FAMILY-READY M4 批次 3）。
 *
 * **直复用引擎真类**：[WitnessFrameReader] + [WitnessLayout] + 真 [VariableStore] ——
 * 台架不写第二份读数语义（同 [KojoRouteRegistry] 的复用口径：mod-testing main → core-vm main）。
 * 台架只补两件事：
 * 1. **灌值口**：加角色行、设 TARGET / DAY / TIME、按坐标写 CFLAG 位置与关系位；
 * 2. **读口**：[frame] / [metadata] / [context]，让作者用例直接对拍引擎读数。
 *
 * 坐标（位置元素号、关系槽名）由用例经 [WitnessLayout] 给，台架不含任何语料常量；
 * 关态布局（[WitnessLayout.DISABLED]）下 [frame] 恒 null、写位置会点名报错。
 *
 * @param layout 语料坐标布局（位置槽 / 关系槽 / 变量名）。
 * @param store 会话 store 替身；写值走引擎 [VariableStore.writeInt]，与生产同一入口。
 */
class WitnessBench(
    layout: WitnessLayout,
    val store: VariableStore = VariableStore(),
) {
    private val reader = WitnessFrameReader.of(store, layout)

    /** 台架布局（只读）。 */
    val layout: WitnessLayout get() = reader.layout

    /** 加一个裸角色行，返回角色号。 */
    fun addChara(): Int = store.characters.addBare()

    /** 设 TARGET（锚点角色号）。 */
    fun setTarget(charaNo: Long) {
        store.writeInt(layout.targetVar, longArrayOf(layout.scalarIndex), charaNo)
    }

    /** 设 DAY（宿主语料的日期基）。 */
    fun setDay(day: Long) {
        store.writeInt(layout.dayVar, longArrayOf(layout.scalarIndex), day)
    }

    /** 设 TIME（宿主语料的时段档）。 */
    fun setTime(time: Long) {
        store.writeInt(layout.timeVar, longArrayOf(layout.scalarIndex), time)
    }

    /** 按布局的位置槽写某角色的位置。 */
    fun setPosition(charaNo: Int, position: Long) {
        store.writeInt(layout.cflagVar, longArrayOf(charaNo.toLong(), requirePositionSlot()), position)
    }

    /** 按布局声明的关系槽名写某角色的关系位（未声明的槽名直接点名报错）。 */
    fun setRelation(charaNo: Int, name: String, value: Long) {
        val slot = layout.relationSlots[name] ?: error("布局没声明关系槽：$name")
        store.writeInt(layout.cflagVar, longArrayOf(charaNo.toLong(), slot), value)
    }

    /** 读一帧（与引擎同一实现）。 */
    fun frame(): WitnessFrame? = reader.read()

    /** 帧的 metadata（无帧 = 空）。 */
    fun metadata(): Map<String, String> = frame()?.metadata().orEmpty()

    /** 帧包成的交互上下文；无帧即点名报错（用例应先保证布局与 TARGET 可读）。 */
    fun context(
        interactionId: String,
        actor: EntityId,
        targets: List<EntityId>,
        primaryTarget: EntityId? = null,
    ): InteractionContext {
        val frame = requireNotNull(frame()) { "witness 帧读不出来（检查布局、TARGET 与位置槽）" }
        return frame.interactionContext(interactionId, actor, targets, primaryTarget)
    }

    private fun requirePositionSlot(): Long =
        layout.positionSlot ?: error("布局关态（positionSlot = null），没有位置槽可写")
}
