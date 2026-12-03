package com.eratw.port.core.mech

/**
 * HIMERA 机制层唯一接缝（W2，`CONTRACT-HIMERA-W2.md` §0）。
 *
 * ## 为什么是这张面
 *
 * 十四个机制同时开工，唯一能保证互不踩的办法是：每个机制一个包，全部只对着这一张窄接口写。
 * 机制**不允许**直接拿 `VariableStore` / `ProcessRuntime` / `CharacterTable`——那会把「机制」
 * 和「引擎内部结构」焊死，以后任何一处引擎改动都要改十四个包。
 *
 * ## 纪律
 *
 * - 纯 JVM：禁 Android API、禁 `kotlin.random`、禁静态可变全局（状态全部挂在实例上）。
 * - 随机一律走 [MechanicRng]：每机制一条独立确定性流，**不得消耗游戏 RNG**
 *   （否则同一存档在两台设备上会走偏）。
 * - 档位 [MechanicTier.NONE] 表示「关」：宿主不得构造 [MechanicContext]，机制不得被回调，
 *   也不得分配任何对象——关态必须是零成本，而不是「跑了再丢掉」。
 * - 只写机制，不写内容：一切玩家可见文本走三语文案表，[Mechanic.displayKey] 只是键。
 */
enum class MechanicTier {
    /** 关闭：零回调、零分配。 */
    NONE,

    /** 轻度：系数 0.45。 */
    LIGHT,

    /** 标准：系数 1.0（既有行为的等价档）。 */
    STANDARD,

    /** 强化：系数 1.6。 */
    INTENSE,
    ;

    /** 档位对「强度类数值」的缩放系数。`NONE` 为 0，调用方据此可断言关态无副作用。 */
    val weightScale: Double
        get() = when (this) {
            NONE -> 0.0
            LIGHT -> 0.45
            STANDARD -> 1.0
            INTENSE -> 1.6
        }
}

/**
 * 机制专用随机流（确定性，独立于游戏 RNG）。
 *
 * 实现方由宿主注入（同 seed 的两台设备必须逐次同值）；机制侧只许用这两个方法。
 */
interface MechanicRng {
    /** `[0, bound)`；`bound <= 0` 返回 0（不抛，便于公式防御）。 */
    fun nextInt(bound: Int): Int

    /** `[0.0, 1.0)`。 */
    fun nextDouble(): Double
}

/**
 * 机制上下文：机制能看见的**全部**引擎面。
 *
 * [readInt] / [writeInt] 的 `key` 是机制自带命名空间下的短键（如 `desire.core`），
 * 宿主负责加上机制 id 前缀并落到稀疏容器；`chara` 是**运行期角色下标**，
 * 跨存档的稳定引用在 W3 走 EntityId / 虚拟 NO，本层不发明身份。
 */
interface MechanicContext {
    /** 游戏内天数（`DAY`）。 */
    val day: Int

    /** 会话内回合计数（单调递增，读档后从 0 重启；持久语义归机制自己的存档段）。 */
    val turn: Long

    /** 本机制独占的确定性随机流。 */
    val rng: MechanicRng

    /** 读一条机制私有整数（未写过 = 0）。 */
    fun readInt(chara: Int, key: String): Int

    /** 写一条机制私有整数。 */
    fun writeInt(chara: Int, key: String, value: Int)

    /** 抛一条机制事件（只描述事实，不决定演出）。 */
    fun emit(eventId: String, chara: Int, arg: Int)
}

/**
 * 一个机制的持久段。
 *
 * 容器由宿主写进存档侧车 `mech.bin`（魔数 + 段表 + CRC32），**不写进** `SaveData` / `SaveFormat`
 * ——那会让 917 条全局条目对账漂移。未知段读侧跳过并保留原字节，写回原样带回。
 */
interface MechanicSaveSection {
    /** 全局唯一段 id，与 [Mechanic.id] 同值。 */
    val sectionId: String

    /** 段内版本号；升版必须在 [decode] 里兼容旧版。 */
    val version: Int

    fun encode(): ByteArray

    fun decode(bytes: ByteArray)
}

/**
 * 机制本体。
 *
 * [onSessionStart] 在会话装配完成、读档之前调一次；[onDayTick] 在 `DAY` 变化后的页边界调一次；
 * [onTurnTick] 在回合边界调；[onCharaEvent] 由宿主按需调（事件名由机制自定义）。
 * 默认实现全为空——不具备某个相位的机制不用重写。
 */
interface Mechanic {
    /** 全局唯一 id，小写点分（如 `mech.desire`）。 */
    val id: String

    /** 文案表键（三语），用于设置页档位面板。 */
    val displayKey: String

    /** 缺省档位。 */
    val defaultTier: MechanicTier

    /** 持久段；无持久态的机制返回 null。 */
    val saveSection: MechanicSaveSection?
        get() = null

    fun onSessionStart(ctx: MechanicContext) {}

    fun onDayTick(ctx: MechanicContext, day: Int) {}

    fun onTurnTick(ctx: MechanicContext) {}

    fun onCharaEvent(ctx: MechanicContext, chara: Int, event: String) {}
}

/**
 * 显式机制清单（W2 不做自动发现：目录扫描会让「新增一个包」静默变成「玩家可见行为」，
 * 这正是 framework 层被样例包撑胖的同一个病）。
 */
class MechanicCatalog private constructor(
    /** 按注册序（= 分发序）。 */
    val entries: List<Mechanic>,
) {
    init {
        val ids = entries.map { it.id }
        require(ids.size == ids.toSet().size) { "机制 id 重复：$ids" }
        require(ids.none { it.isBlank() }) { "机制 id 不能为空" }
    }

    fun byId(id: String): Mechanic? = entries.firstOrNull { it.id == id }

    companion object {
        fun of(vararg mechanics: Mechanic): MechanicCatalog = MechanicCatalog(mechanics.toList())

        /** 空清单：装配未接时用它，行为等价「全关」。 */
        val EMPTY: MechanicCatalog = MechanicCatalog(emptyList())
    }
}
