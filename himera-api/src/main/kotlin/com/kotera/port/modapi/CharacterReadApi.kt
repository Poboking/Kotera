package com.kotera.port.modapi

/**
 * 角色变量**只读**面（v32，REQ-MODAPI-RW-MOTIVE REQ-1 落地）。
 *
 * ## 为什么要有它
 *
 * 动机层 / 打分器一类 mod 的分数必须由**角色当前状态**算出（好感度、疲劳、位置、能力值…）。
 * v31 及更早的 [GameStateApi] 只按「变量名」寻址，角色变量与 2 维以上一律落到哨兵 0，
 * 于是「按好感度决定去找谁」在作者侧根本写不出来，只能退化成按角色号哈希的伪随机。
 * 本面把「按瞬时 charIndex 读原版角色量」变成**契约**，不做任何推断、不做隐式兜底。
 *
 * ## 键语法（就是 ERB 的写法，只是省掉角色槽）
 *
 * [intOf] / [strOf] / [canRead] 的 `key` 一律：
 *
 * | key | 等价 ERB | 说明 |
 * |---|---|---|
 * | `CFLAG:好感度` | `CFLAG:<charIndex>:好感度` | 1 维角色变量；关键字按 CSV 口径解析 |
 * | `CFLAG:12` | `CFLAG:<charIndex>:12` | 数字下标原样 |
 * | `CFLAG` | `CFLAG:<charIndex>` | 0 维角色变量（`ISASSI` 一类） |
 * | `CDFLAG:1:発情` | `CDFLAG:<charIndex>:1:発情` | 2 维角色变量（关键字按维取表） |
 * | `RELATION:1` / `RELATION:こいし` | `RELATION:<charIndex>:1` | 角色间量；也可直接用 [relationOf] |
 * | `NAME` | `NAME:<charIndex>` | 0 维角色字符串量 |
 *
 * 关键字解析走**引擎同一条**通道（CSV 名字表 / `RELATION` 的角色名表），不另立第二份真相；
 * 数字形态与关键字形态都接受，判据与 ERB 表达式里写字符串下标时完全一致。
 *
 * 键里的变量名与**声明面** [CharaVar] 的常量同名（`CFLAG` / `ABL` / `TALENT` / `MARK` /
 * `RELATION` …）：声明面决定「哪些角色量参与投射」（[charaRoutes]），本面决定「怎么读一格」。
 * 两面共用同一套变量名，不引入第二套叫法。
 *
 * 全局变量**不**走本面（那是 [GameStateApi]）：键里出现全局量 ⇒ 当场抛，不做跨面转发 ——
 * 「这个键归哪个面」必须由作者写清，而不是由引擎猜。
 *
 * ## charIndex 是瞬时行号（沿用 [RosterProjectionApi] 的纪律）
 *
 * `charIndex` 是**当前这一刻**的角色行号：行排列 / 删行随时发生，**严禁持久化**。
 * 要跨帧记住某个角色，只存 [EntityId]，用 [RosterProjectionApi.charIndexOfChecked] 现换。
 *
 * ## 失败语义：抛，不返哨兵
 *
 * 越界 charIndex / 未投射 / 变量不存在 / 类型不符（用 [intOf] 读字符串量）/ 键语法非法
 * ⇒ 一律抛 [IllegalArgumentException]，消息点名 `charIndex` 与 `key`。
 *
 * 这与 [GameStateApi.getIntVar] 的哨兵语义**刻意不同**，理由只有一条：本面读的是「角色状态」，
 * 打分器必须能区分「值就是 0」与「读不到」。哨兵会让两种情形在分数上完全一样，作者无从察觉，
 * 最终表现为「明明有好感度却永远不选她」这种查不出根因的软故障。
 * 需要「先探再读」的作者用 [canRead]（它不抛）。
 *
 * ## 只读
 *
 * 本面**没有写口**（写角色量是另一条受控写面，见 [GameStateApi] 的写侧纪律；角色变量写面
 * 独立立项，不在本面偷偷开一条缝）。读返回的是当刻值，不可变。
 *
 * ## 装配状态
 *
 * 生产装配由宿主注入 `VariableStore` 之上的只读实现；台架（`:mod-testing`）给内存实现。
 * 未装配（旧装配 / 台架未接）时 [ModContext.characterRead] 是显式 fail-closed 桩：
 * 四个入口都抛 [UnsupportedOperationException] 并点名 packageId，**不返回静默 0**。
 */
interface CharacterReadApi {

    /**
     * 按瞬时 [charIndex] 读一个整型角色量（键语法见接口 KDoc）。
     *
     * @throws IllegalArgumentException 变量不存在 / 键语法非法 / 该键属于字符串量 /
     *   charIndex 越界或不可解析 / 关键字在 CSV 里未定义
     */
    fun intOf(charIndex: Int, key: String): Long

    /**
     * 按瞬时 [charIndex] 读一个字符串角色量（`NAME` / `CALLNAME` / `CSTR:…` 一类）。
     *
     * @throws IllegalArgumentException 同 [intOf]（类型方向相反：该键是整型量时抛）
     */
    fun strOf(charIndex: Int, key: String): String

    /**
     * 读「[from] 眼中的 [to]」这一格角色间量，等价 `RELATION:from:to`。
     *
     * 单独开一条入口而不是让作者拼 `"RELATION:$to"`：关系是动机层的核心输入，拼错了
     * （少一层引号、把 from/to 写反）在读面上不会报警，只会让关系图静默反向。
     *
     * @throws IllegalArgumentException from / to 任一越界或不可解析
     */
    fun relationOf(from: Int, to: Int): Long

    /**
     * 能力探测：这一格**现在**读得到吗？不抛（越界 / 变量不存在 / 类型不符 / 键语法非法 ⇒ false）。
     *
     * 与 [intOf] 的差别只有异常口径：`canRead` 答 false 的那些情形，`intOf` 必抛。
     * 供作者在 [EraMod.onEnable] 里自查（「这个语料版本有 `TCVAR:xxx` 吗」），
     * 不要用它替代正常读取路径。
     */
    fun canRead(charIndex: Int, key: String): Boolean
}
