package com.kotera.port.core.async.resource

/**
 * 资源源字节读取端口。
 *
 * 线程口径：在 **compute 线程**被调用（协程跑在 EngineScope 的 JobSystem 派发器上）；
 * 宿主 platform 层实现（AssetManager / 文件系统 / 挂载栈）。core-async 是纯 JVM，
 * **不引任何 android.\*** API，也不直接碰文件系统。
 */
fun interface AssetSource {
    fun read(key: AssetKey): ByteArray
}

/**
 * 解码端口：suspend，跑在 compute 派发器。
 *
 * 三段提交不可合并（ASYNC-PLAN §3.4）：解码在 compute；Bitmap 等 Android 对象创建留给宿主
 * （platform 层）；挂载走 [AssetMountPort] 的 VmCommand。core-async 只持有解码后的纯 JVM 产物 T。
 */
fun interface AssetDecoder<T : Any> {
    suspend fun decode(bytes: ByteArray): T
}

/**
 * 暂存区端口（暂存目录提交语义，ASYNC-PLAN §3.4「回滚」）。
 *
 * 解码产物先 [write] 到暂存区（临时文件/内存暂存），提交成功才允许动正式挂载指针；
 * 失败或取消只调用 [discard] 丢暂存产物，**已挂载指针保持不动**。
 *
 * 实现方需保证 [commit] 原子性（tmp + rename 语义由 platform 层负责）；[commit] 返回 false
 * 表示提交失败且不得改动既有正式产物。
 */
interface AssetStaging {

    /** 写入暂存产物，返回暂存令牌（路径/版本号）；同一 key 重复写应覆盖旧暂存。 */
    fun write(key: AssetKey, value: Any): String

    /** 原子提交暂存产物为正式挂载位置；失败返回 false 且不得改动既有挂载。 */
    fun commit(key: AssetKey, stagingToken: String): Boolean

    /** 丢弃暂存产物（失败/取消回滚）；已挂载的正式指针不受影响。 */
    fun discard(key: AssetKey, stagingToken: String)
}

/**
 * 挂载端口：**只在 VM 线程**经 VmCommand 调用（铁律 1：工作线程绝不碰资源表/VariableStore）。
 *
 * core-async 不直接改宿主资源表，而是把 mount/unmount 封装成 VmCommand 投进 VmCommandSink，
 * 由 VM 线程在语句边界应用，顺序 = 入队序号（铁律 2）。
 */
interface AssetMountPort {

    /**
     * 本端口是否允许**在 compute 线程直接挂载**（不经 `VmCommand`）。
     *
     * 缺省 `false` = 只能由 VM 线程在语句边界挂载（改 VM 数据面时的唯一安全解）。
     * 置 `true` 的条件是「挂载目标只碰宿主自己那套并发容器」：目标本身要线程安全，
     * 且**不读不写** `VariableStore` / 控制台 / 事件四桶等 VM 独占状态。
     *
     * 为什么需要这个口（2026-12-06 审计 A-2）：VM 线程只在**执行语句**时泵邮箱
     * （`midPageCheckpoint` / 回合边界），而 eraTW 绝大多数时间停在输入等待 ——
     * 取图请求却来自绘制期。若位图挂载只能等 VM 泵，解码完成的图在玩家按键之前根本不可见。
     * 位图池（`ConcurrentHashMap` 的 `put`）没有任何 VM 数据面，允许离线程挂载后，
     * 「解码完成即可见」与「VM 是否在跑语句」解耦。
     */
    val mountsOffVmThread: Boolean get() = false

    /**
     * 把已解码产物挂到 [key] 的正式指针；返回 true = 挂载成功。
     *
     * 线程：缺省只在 VM 线程（语句边界经 `VmCommand`）调用；[mountsOffVmThread] 为 true 时
     * 由解码协程在 compute 线程直接调用（目标必须满足该属性 KDoc 里的两条前提）。
     */
    fun mount(key: AssetKey, value: Any?, generation: Long): Boolean

    /**
     * 回收/卸载正式指针（trimTo 回收 READY 句柄时经 VmCommand 调用）；缺省 no-op。
     *
     * @param expected 本次挂载的产物身份（[AssetHandle.peek] 捕获的挂载值，或 mount 成功后
     *   复核失败回滚时的 decoded）。实现方必须**按身份**卸载：目标池当前值与 [expected] 匹配
     *   才移除并回收；不匹配说明同键已被新挂载替换，旧 unmount 命令晚到时不得回收新值
     *   （F-L-02）。null = 调用方放弃身份校验（兼容旧实现，目标按 key 移除当前值）。
     */
    fun unmount(key: AssetKey, generation: Long, expected: Any?): Boolean = true
}
