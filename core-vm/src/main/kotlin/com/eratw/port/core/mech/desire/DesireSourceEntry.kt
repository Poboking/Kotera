package com.eratw.port.core.mech.desire

/**
 * 一条来源归因记录（取证环形账条目，契约 §3-M1「source 进环形账 16 条用于取证」）。
 *
 * @property axis 被改动的轴
 * @property appliedDelta 经档位缩放并钳制后实际落到轴上的增量（可为负；NONE 档不产生条目）
 * @property source 调用方给的来源标签（稳定短串，如 `event:xxx`）；机制不解释其语义
 * @property seq 该角色账本内单调递增序号（从 0 起，跨存档持久化）
 */
data class DesireSourceEntry(
    val axis: DesireAxis,
    val appliedDelta: Int,
    val source: String,
    val seq: Long,
)
