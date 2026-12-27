package com.kotera.port.modapi

/**
 * 数组元素**显式下标**写面（v35，REQ-MODAPI-RW-MOTIVE REQ-3 落地）。
 *
 * ## 为什么要有它
 *
 * [GameStateApi.setIntVar] 的寻址只到「0 维标量」与「1 维非角色数组的 **0 号元素**」
 * （ERB 裸引用同形）。语料里 `#DIM SAVEDATA SHAFFLE_ARRAY, 1000`（`DIM.ERH`）这种数组写不进去，
 * 于是「洗牌后按序重排」只能退回 glob 否决器 —— 更粗、更容易随语料更新失效。
 *
 * 本面把「按显式下标写一格」变成契约：原函数零重写，语料更新无需跟随。
 *
 * ## 显式下标，不隐式展开
 *
 * [setIntAt] 的 `indices` 必须与变量声明的 `argCount` **逐个对上**（1 维一个、2 维两个）：
 * 个数不符当场抛 [IllegalArgumentException]（保留引擎 `checkFlat` 的原文与 cause），越界同理由
 * 引擎判 —— 本面不自己算一遍尺寸，避免两套尺寸口径。
 *
 * 角色变量**不走本面**（那是 [CharacterWriteApi]，`indices[0]` 是 charIndex，语义完全不同）；
 * 键指向角色量 ⇒ 当场抛，不做跨面转发。
 *
 * ## 只开整型
 *
 * `SHAFFLE_ARRAY` / `MORIYA_BOX` 一类都是整型数组；字符串数组写面**不在本版**。
 *
 * ## 授权：按包逐名声明，且必须是 SAVEDATA
 *
 * 每个数组必须在 manifest 的 `array-write-grants` 段（[ModManifest.arrayWriteGrants]）里声明
 * （DSL：[arrayWriteGrant]）。装载期额外校验两条：
 *
 * - **必须是 `SAVEDATA`**：非 SAVEDATA 数组每次读档重建，写进去下一帧就没了 ——
 *   「写成功但没意义」的洞比明确拒绝更贵；
 * - `argCount ∈ 1..2`（2 维以上不在本版，显式拒而非静默降级）。
 *
 * 未声明 ⇒ 当场抛 [IllegalArgumentException]，点名 packageId 与键，不静默吞写。
 *
 * ## 写不即时落库：排队到转移边界
 *
 * 与 [GameStateApi.setIntVar] / [CharacterWriteApi.setInt] 同口径：经 [RuntimeScheduler.submit]
 * 排队，边界前读不到、边界后读得到。授权闸在调用点当场判。
 *
 * 落库写的是**游戏自己的变量**：ERB 立即可见、随存档保存；因此禁用 mod 不回滚（理由同
 * [CharacterWriteApi] 的口径裁定：本面的目的是让旧脚本看到值，不是会话内覆盖）。
 *
 * ## 装配状态
 *
 * 未装配（旧装配 / 台架未接）时 [ModContext.arrayWrite] 是显式 fail-closed 桩：
 * 两个入口都抛 [UnsupportedOperationException] 并点名 packageId。
 */
interface ArrayWriteApi {

    /**
     * 按显式下标写一个整型数组元素。
     *
     * @throws IllegalArgumentException 未在 `array-write-grants` 声明 / 键指向角色量 /
     *   下标个数与声明不符 / 下标越界 / 类型不符 / 变量是常量或 `IsForbid`
     */
    fun setIntAt(name: String, indices: List<Long>, value: Long)

    /**
     * 1 维数组的单下标便捷形，等价 `setIntAt(name, listOf(index), value)`。
     *
     * 默认实现而非独立契约：2 维数组只能走 [setIntAt] 的 `indices` 形，
     * 不另立 `setIntAt2` 制造两套签名。
     */
    fun setIntAt(name: String, index: Long, value: Long) {
        setIntAt(name, listOf(index), value)
    }

    /**
     * 能力探测：这一格**现在**写得进去吗？不抛、不排队、不改任何状态。
     *
     * 供 [EraMod.onEnable] 里自查（「本语料版本有这个数组吗、我声明了吗、长度够吗」）。
     * 与 [CharacterWriteApi.canWrite] 同口径：不替代正常写入路径。
     */
    fun canWrite(name: String, indices: List<Long>): Boolean
}
