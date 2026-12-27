package com.kotera.port.modapi

/**
 * 角色变量**受控写**面（v35，REQ-MODAPI-RW-MOTIVE REQ-2 落地）。
 *
 * ## 为什么要有它
 *
 * 动机层要把自己的关系图**兼容投影**回原版槽位（`RELATION` / `CFLAG:好感度`），让旧脚本与
 * 旧存档继续按原语义工作。v34 及更早角色量**没有任何写口**（读面 [CharacterReadApi] 只读，
 * [GameStateApi] 的写面在装载期就拒角色变量），于是投影只能单向读：旧存档看不到新关系。
 *
 * ## 键语法与读面逐字一致
 *
 * 与 [CharacterReadApi] 共用同一套键写法（`CFLAG:好感度` / `RELATION:こいし` / `CDFLAG:1:発情`），
 * 同一个 `address()` 口径：`indices[0]` = charIndex，其后为元素下标；数字段按十进制、
 * 非数字段走引擎同一条关键字通道（CSV 名字表 / `RELATION` 角色名表）。
 * 读面与写面共用一套叫法，作者不需要记第二份。
 *
 * ## 只开整型
 *
 * [CFLAG] / [RELATION] / [CDFLAG] 全是整型量；字符角色量的写面（`CSTR` / `NAME`）**不在本版**。
 * 用本面写字符串量 ⇒ 当场抛 [IllegalArgumentException]（不隐式转、不静默丢弃）。
 *
 * ## 授权：按包逐名声明，未声明当场抛
 *
 * 每个键必须在 manifest 的 `character-write-grants` 段（[ModManifest.characterWriteGrants]）
 * 里声明（DSL：[characterWriteGrant]）。匹配规则两条：
 *
 * - 声明 `CFLAG:好感度` ⇒ 只放行这一格（大小写不敏感）；
 * - 声明裸变量名 `RELATION` ⇒ 放行该变量的任意元素（「全体关系格」只能这样声明，
 *   否则要逐角色写几十条）。
 *
 * 未声明 / 类型不符 / 变量不是角色量 / 常量 / `IsForbid` ⇒ 一律抛 [IllegalArgumentException]，
 * 消息点名 packageId 与键。**不静默吞写** —— 静默失败会让作者以为投影生效了。
 *
 * ## 写不即时落库：排队到转移边界
 *
 * [setInt] 经 [RuntimeScheduler.submit] 排队，在 ERB 主执行线程的转移边界兑现
 * （与 [GameStateApi.setIntVar] 同口径）：**边界前读不到新值、边界后读得到**。
 * 边界前想确认「这一格到底能不能写」，用 [canWrite]（它不排队）。
 *
 * 授权闸在**调用点当场判**（fail-fast，异常栈指到作者代码）；排进队列再判会让失败被边界的
 * 单动作隔离吞成日志行，正是本面要避免的症状。
 *
 * ## 写进去的就是游戏变量本身（不做回滚）
 *
 * 落库走 `VariableStore.writeInt` 的角色寻址，写进的是**游戏自己的变量**：ERB `PRINTVL` 立刻可见、
 * 随存档保存。这是本面的目的（旧脚本 / 旧存档要看到新关系）。
 *
 * 因此**禁用 mod 不会把值撤回**：撤回到投影前的旧值等于把已经发生过的剧情退回去，且必然覆盖
 * 投影之后 ERB 写下的合法值（事件、日常都会写 `CFLAG`）。「零残留」在本面的口径是
 * **不产生 mod 自有存储段**，不是撤销游戏变量的值。需要「会话内覆盖、卸载即丢弃」的语义，
 * 得另立 overlay 读缝，不能拿写面冒充。
 *
 * ## charIndex 是瞬时行号（沿用 [RosterProjectionApi] 纪律）
 *
 * 严禁持久化；跨帧记住某个角色只存 [EntityId]，用 [RosterProjectionApi.charIndexOfChecked] 现换。
 *
 * ## 装配状态
 *
 * 宿主在 `onLoad` 之前注入生产实现（`ModDx4WriteGate` 的按包 facade + `VariableStore`）。
 * 未装配（旧装配 / 台架未接 / 该包没有任何 grants）时 [ModContext.characterWrite] 是显式
 * fail-closed 桩：[setInt] 与 [canWrite] 都抛 [UnsupportedOperationException] 并点名 packageId，
 * 不返回静默成功 —— 写面的静默成功是**最坏**的失败形态（作者会基于不存在的投影继续算分）。
 */
interface CharacterWriteApi {

    /**
     * 按瞬时 [charIndex] 写一个整型角色量（键语法见接口 KDoc）。
     *
     * 授权与形态闸在调用点当场判，通过后排队到转移边界兑现。
     *
     * @throws IllegalArgumentException 未在 `character-write-grants` 声明 / 类型不符 /
     *   变量不是角色量 / 常量 / 键语法非法 / charIndex 越界 / 关键字在 CSV 里未定义
     */
    fun setInt(charIndex: Int, key: String, value: Long)

    /**
     * 能力探测：这一格**现在**写得进去吗？不抛、不排队、不改任何状态。
     *
     * 供 [EraMod.onEnable] 里自查（「本语料版本有 `CFLAG:好感度` 吗、我声明了吗」）。
     * 答 true 的格 [setInt] 仍可能因边界期状态变化在兑现点失败（兑现点的失败走日志与
     * 边界隔离，不回抛到作者），**不要**用它替代正常写入路径。
     */
    fun canWrite(charIndex: Int, key: String): Boolean
}
