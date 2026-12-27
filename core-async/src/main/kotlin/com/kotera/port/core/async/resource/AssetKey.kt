package com.kotera.port.core.async.resource

/**
 * 资源唯一键：挂载栈（mount）+ 逻辑路径（path）+ 变体（variant，如分辨率/语言/皮肤）。
 *
 * 同一 [mount] 下不同 [variant] 视为不同句柄；[variant] 为空串表示默认变体。
 * [keyId] 是表内去重/单飞/DAG 边使用的稳定字符串标识。
 */
data class AssetKey(
    val mount: String,
    val path: String,
    val variant: String = "",
) {
    val keyId: String get() = "$mount::$path::$variant"
}

/**
 * 句柄五态（ASYNC-PLAN §3.4）。
 *
 * - [QUEUED]：已登记、等待依赖/调度；
 * - [LOADING]：依赖已满足，正在 compute 线程解码/暂存；
 * - [READY]：解码完成且已在 VM 线程提交挂载，[AssetHandle.peek] 非 null；
 * - [FAILED]：解码/暂存/提交/挂载失败（已回滚暂存，旧挂载指针不动）；
 * - [CANCELLED]：被取消（槽位释放，可重新请求）。
 */
enum class AssetState { QUEUED, LOADING, READY, FAILED, CANCELLED }

/** 离屏三档优先级（ASYNC-PLAN §5.4）：档内 FIFO，远档优先被 trimTo 回收。 */
enum class LoadPriority {
    /** 玩家正在等（当前页面/首屏）。 */
    NEAR,

    /** 普通预取（切场景邻近资源）。 */
    MID,

    /** 远档预取（缩略图/遥测/低优先级），内存压力下最先被回收。 */
    FAR,
}

/**
 * 依赖成环异常：DAG 装载必须**报错**而不是互相等待死锁（ASYNC-PLAN §3.4）。
 *
 * @property cycle 检测到的环路径（keyId 序列，首尾重复），供宿主日志/诊断。
 */
class AssetDependencyCycleException(val cycle: List<String>) :
    IllegalStateException("资源依赖成环：${cycle.joinToString(" -> ")}")
