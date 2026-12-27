package com.kotera.port.vmdbg

import com.kotera.port.core.host.InputOutcome
import com.kotera.port.core.host.InputRequest
import com.kotera.port.core.host.InputSink

/** 页面跑到输入等待时的终止信号（批次口径：一页 = 跑到第一个等待点）。 */
class PlanInputExhausted : RuntimeException("页面到达输入等待（批次口径：该页结束）")

/**
 * 计划输入 sink：`shots` 批量出图用。
 *
 * 与 [ScriptedInputSink] 的差别只有一处语义：**脚本耗尽不再回落 0/默认值，而是抛
 * [PlanInputExhausted]** —— 因为批量扫页要的是「一页跑到它的输入等待点就收」，
 * 而不是让菜单拿 0 当选择无限重画（`OPTION` 这类页在 [ImmediateInputSink] 下会挂死，
 * 2026-12-12 实测）。
 *
 * 每页调用前 [feed] 换一份脚本（`inputs=` 段）；空脚本 = 页面在第一个等待点收束。
 */
class PlanInputSink(private val strict: Boolean = true) : InputSink {

    private val script = ArrayDeque<String>()
    private val fallback = ImmediateInputSink()

    /** 换装本页脚本（清空上一页残留）。 */
    fun feed(items: List<String>) {
        script.clear()
        script.addAll(items)
    }

    override fun readAnyKey(anyKey: Boolean, stopMesSkip: Boolean) =
        fallback.readAnyKey(anyKey, stopMesSkip)

    override fun waitInput(request: InputRequest): InputOutcome {
        if (script.isEmpty()) {
            if (strict) throw PlanInputExhausted()
            return fallback.waitInput(request)
        }
        val raw = script.removeFirst()
        return when (request.type) {
            InputRequest.InputType.INT -> {
                val v = raw.trim().toLongOrNull()
                    ?: throw CliError("计划输入项不是整数: " + raw + "（该等待点是 INT 取值面）")
                InputOutcome(intValue = v)
            }
            InputRequest.InputType.STR -> InputOutcome(strValue = raw)
        }
    }
}
