package com.kotera.port.modapi

/**
 * 实体里程碑面（FAMILY-READY M5 实体里程碑波，v28）：跨日实体遍历钩子。
 *
 * ## 机制/策略分工（本系列架构验收本体）
 *
 * 引擎供机制：**每日一次**遍历全部存活角色实体（角色号 → [EntityId] 投射），对每个实体
 * 把本包注册的 handler 调一遍；遍历频率归引擎（跟 `DAY` 变化，页边界一次——与回合级
 * 交互节拍同一频率纪律），失败隔离归引擎（单 handler 抛异常只记失败、跳过该 handler、
 * 其余照常，§18.4 同口径）。Mod 供策略：**阈值条件全在 handler 里自判**（年龄/关系/好感
 * 里程碑），引擎不认任何业务字段——机制只保证「每个存活实体每天都有人来看一眼」。
 *
 * ## 口径
 *
 * - handler 只读观察 + 经 [RuntimeScheduler] 排队改状态（与 interaction / hook 同一条
 *   线程纪律，§18.5）；禁阻塞 IO；
 * - 实体枚举源 = 引擎角色表（`store.characters`）经投射器取 [EntityId]；未投射实体的
 *   角色不进遍历（引擎侧看不到 mod 身份，不发明）——mod 自建角色在投射后自动进入；
 * - 未装配宿主：接口缺省 fail-closed 抛 [UnsupportedOperationException]（不静默空遍历）；
 * - 按包作用域：handler 只被本包注册收集，删包即注销（Registration 撤销由宿主代撤）。
 *
 * TODO(verify)：跨日节拍的「日变」判定源 = 宿主页边界的 `DAY` 读数（与回合级交互同源）；
 * 长会话跨日零点行为（读档后 DAY 回退）未测，卡点 = 需要真档样本。
 */
interface MilestoneApi {

    /**
     * 注册每日实体遍历 handler：每个存活实体每天收到一次回调。
     *
     * @return 撤销句柄（宿主在包卸载/禁用前批量代撤）。
     */
    fun onDaily(handler: MilestoneHandler): Registration

    /** 缺省实现显式 fail-closed（未接线宿主不静默空遍历）。 */
    companion object {
        /** 未装配桩：注册入口一律 UOE。 */
        fun failClosed(packageId: String): MilestoneApi = object : MilestoneApi {
            override fun onDaily(handler: MilestoneHandler): Registration =
                throw UnsupportedOperationException(
                    "实体里程碑面未装配：$packageId（宿主未接 MilestoneRegistry；本会话/旧装配路径不提供）。" +
                        "不返回静默空注册兜底。",
                )
        }
    }
}

/** 每日实体遍历的只读回调上下文。 */
class MilestoneContext(
    /** 本实体的扩展身份（投射所得；未投射的角色不进入遍历）。 */
    val entity: EntityId,
    /** 引擎角色号（CFLAG 等角色数组的第一维下标）。 */
    val charaNo: Int,
    /** 当前游戏日（宿主 `DAY` 读数；读数不可用时遍历不触发——见 [MilestoneApi] KDoc）。 */
    val day: Long,
)

/** 每日实体遍历处理器（[MilestoneApi.onDaily] 的回调本体）。 */
fun interface MilestoneHandler {
    fun onDaily(context: MilestoneContext)
}
