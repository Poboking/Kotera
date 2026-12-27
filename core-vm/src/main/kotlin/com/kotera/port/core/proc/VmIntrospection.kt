package com.kotera.port.core.proc

import com.kotera.port.core.code.VirtualMachine

/**
 * 崩溃 / 调试面 VM 现场取面的**唯一反射适配器**（铁律 11：反射模板不许在各调用点各留一份副本）。
 *
 * 收口的反射面：
 * - [ProcessRuntime] 私有字段 [RUNTIME_VM_FIELD]（主 VM）/ [RUNTIME_BEGIN_FLOW_FIELD]（BEGIN 状态机实例）；
 * - [VirtualMachine] 私有字段 [VM_FUNC_STACK_FIELD]（函数下标栈）/ [VM_DEPTH_FIELD]（栈顶帧下标）；
 * - [BeginFlow] 私有 set 背写字段 [BEGIN_FLOW_STATE_FIELD]（当前状态；装置侧锚点复位缝）；
 * - [VirtualMachine] / [QueueInputSink] 观察面挂载点 [VM_PAGE_TRAIL_FIELD] / [SINK_PAGE_TRAIL_FIELD]
 *   （公开 var，登记仅为改名自检钉住，装配侧直读直写、不再反射）；
 * - [VirtualMachine] 公开方法 [VM_THROW_METHOD]（抛点镜像；已是公开口，直接委托、不再反射方法）。
 *
 * 字段改名 ⇒ 本适配器单处退化返回 null / 空栈；调用方只做优雅降级，不在各自文件里重复
 * `getDeclaredField` 模板。反射字段 / 方法名登记表见下方常量与 [registeredFields]，自检用例
 * 逐名断言存在，改名即在自检处判红，不许在崩溃路径上静默降级成「名不可读」。
 */
object VmIntrospection {

    /** [ProcessRuntime] 主 VM 字段名。 */
    const val RUNTIME_VM_FIELD = "vm"

    /** [ProcessRuntime] BEGIN 状态机实例字段名（私有）。 */
    const val RUNTIME_BEGIN_FLOW_FIELD = "beginFlow"

    /** [VirtualMachine] 函数下标栈字段名。 */
    const val VM_FUNC_STACK_FIELD = "funcStack"

    /** [VirtualMachine] 栈顶帧下标字段名。 */
    const val VM_DEPTH_FIELD = "depth"

    /** [BeginFlow] 当前状态字段名（私有 set 的背写字段）。 */
    const val BEGIN_FLOW_STATE_FIELD = "state"

    /** [VirtualMachine] 页函数流水挂载点字段名（公开 var）。 */
    const val VM_PAGE_TRAIL_FIELD = "pageTrail"

    /** [QueueInputSink] 页函数流水挂载点字段名（公开 var）。 */
    const val SINK_PAGE_TRAIL_FIELD = "pageTrail"

    /** [VirtualMachine] 抛点镜像方法名（公开读口）。 */
    const val VM_THROW_METHOD = "funcStackAtThrow"

    /** 一条登记在案的反射字段：字段名 + 所属 owner 类（自检逐名断言仍在原地）。 */
    data class FieldRef(val name: String, val owner: Class<*>)

    /** 枚举的反射字段登记表（新增反射面在此登记一处；owner 类不许漏）。 */
    val registeredFields: List<FieldRef> = listOf(
        FieldRef(RUNTIME_VM_FIELD, ProcessRuntime::class.java),
        FieldRef(RUNTIME_BEGIN_FLOW_FIELD, ProcessRuntime::class.java),
        FieldRef(VM_FUNC_STACK_FIELD, VirtualMachine::class.java),
        FieldRef(VM_DEPTH_FIELD, VirtualMachine::class.java),
        FieldRef(BEGIN_FLOW_STATE_FIELD, BeginFlow::class.java),
        FieldRef(VM_PAGE_TRAIL_FIELD, VirtualMachine::class.java),
        FieldRef(SINK_PAGE_TRAIL_FIELD, QueueInputSink::class.java),
    )

    /** 枚举的反射方法名（自检用例遍历）。 */
    val declaredMethodNames: List<String> = listOf(VM_THROW_METHOD)

    /** 取主 VM；反射不可得 / 会话未装配 → null。 */
    fun vmOf(runtime: ProcessRuntime): VirtualMachine? = runCatching {
        val field = ProcessRuntime::class.java.getDeclaredField(RUNTIME_VM_FIELD)
        field.isAccessible = true
        field.get(runtime) as? VirtualMachine
    }.getOrNull()

    /** 主 VM 本次 run 已执行步数（公开属性直读；反射不可得 / 未装配 → null）。 */
    fun executedStepsOf(runtime: ProcessRuntime): Long? = vmOf(runtime)?.executedSteps

    /** 取 BEGIN 状态机实例（私有字段反射；未装配 / 反射不可得 → null）。 */
    fun beginFlowOf(runtime: ProcessRuntime): BeginFlow? = runCatching {
        val field = ProcessRuntime::class.java.getDeclaredField(RUNTIME_BEGIN_FLOW_FIELD)
        field.isAccessible = true
        field.get(runtime) as? BeginFlow
    }.getOrNull()

    /**
     * 反射写 [BeginFlow.state]（私有 set 的背写字段；装置侧锚点复位缝）。
     *
     * @return true = 写入成功；false = 反射不可得。调用方必须按装置失败上报，
     *   不许静默降级成「状态已回锚」。
     */
    fun setBeginFlowState(flow: BeginFlow, code: SystemStateCode): Boolean = runCatching {
        val field = BeginFlow::class.java.getDeclaredField(BEGIN_FLOW_STATE_FIELD)
        field.isAccessible = true
        field.set(flow, code)
        true
    }.getOrElse { false }

    /**
     * 实时帧表快照：函数下标栈 + 栈顶下标；无活帧 / 反射不可得 → null。
     *
     * 调用方仍须按 `depth < 0` 与 `depth >= funcStack.size` 收口（与原反射口径一致）。
     */
    fun liveFrames(vm: VirtualMachine): LiveFrames? {
        val stack = runCatching {
            val field = VirtualMachine::class.java.getDeclaredField(VM_FUNC_STACK_FIELD)
            field.isAccessible = true
            field.get(vm) as? IntArray
        }.getOrNull() ?: return null
        val depth = runCatching {
            val field = VirtualMachine::class.java.getDeclaredField(VM_DEPTH_FIELD)
            field.isAccessible = true
            field.getInt(vm)
        }.getOrNull()
        // F-I-04：funcStack 是 VM 内部可变 IntArray，必须 copyOf 成快照——调用方改返回数组
        // 不得回写 VM 运行态（崩溃/调试面只许读）。depth 是 Int 值拷贝，无需额外处理。
        return if (depth == null) null else LiveFrames(stack.copyOf(), depth)
    }

    /** 抛点镜像帧表（委托公开方法 [VirtualMachine.funcStackAtThrow]；无快照 → null）。 */
    fun throwFrames(vm: VirtualMachine): IntArray? = vm.funcStackAtThrow()

    /**
     * 实时帧表快照载体（下标序与 [VirtualMachine.funcStack] 一致：最外层在前）。
     * [funcStack] 是构建时拷贝，调用方对它的任何改写都不影响 VM 内部栈。
     */
    data class LiveFrames(val funcStack: IntArray, val depth: Int)
}
