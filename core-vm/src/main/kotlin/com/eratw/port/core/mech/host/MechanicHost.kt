package com.eratw.port.core.mech.host

import com.eratw.port.core.mech.Mechanic
import com.eratw.port.core.mech.MechanicCatalog
import com.eratw.port.core.mech.MechanicContext
import com.eratw.port.core.mech.MechanicRng
import com.eratw.port.core.mech.MechanicTier
import java.io.IOException
import java.nio.file.Path

/** 会话时钟：宿主在相位入口写，机制经 `MechanicContext.day` / `turn` 读。 */
class MechClock(
    @Volatile var day: Int = 0,
    @Volatile var turn: Long = 0L,
)

/** 上下文工厂：**只有**非 `NONE` 的机制会被要一次（宿主据此实现「关态零分配」）。 */
fun interface MechContextFactory {
    fun create(mechanic: Mechanic, tier: MechanicTier, clock: MechClock): MechanicContext
}

/** 机制被回调的相位（诊断里的定位维度）。 */
enum class MechPhase { SESSION_START, DAY_TICK, TURN_TICK, CHARA_EVENT, SAVE_ENCODE, SAVE_DECODE }

/**
 * 一条隔离诊断：哪个机制、在哪个相位、抛了什么、当时是第几天第几回合。
 *
 * 只记**事实**，不含堆栈（堆栈进日志会拖垮热路径；本类的定位靠「机制 id + 相位 + 异常类名」，
 * 复现时按 [MechPhase] 重跑即可）。
 */
class MechDiagnostic(
    val mechanicId: String,
    val phase: MechPhase,
    val message: String,
    val day: Int,
    val turn: Long,
) {
    override fun toString(): String = "[$phase] $mechanicId @ day=$day turn=$turn: $message"
}

/** 一次相位分发的读数：调了几个、跳了几个 `NONE`、有哪些失败。 */
class MechDispatchReport(
    /** 真正被回调的机制数。 */
    val called: Int,
    /** 因档位 `NONE` 被跳过的机制数。 */
    val skippedNone: Int,
    /** 本轮失败（已隔离）的机制诊断，按注册序。 */
    val failures: List<MechDiagnostic>,
) {
    /** 本轮是否干净（无隔离失败）。 */
    val isClean: Boolean get() = failures.isEmpty()

    companion object {
        /**
         * 整表全关时的共享报告（`NONE` 档的快速路径：一次分发零分配）。
         *
         * 共享实例不区分「跳过了几个」：[skippedNone] 恒 0，真实跳过数 = `catalog.entries.size`
         * （调用方若需要精确读数，看非共享报告；全关时它必然是「全都跳过」）。
         */
        val NONE: MechDispatchReport = MechDispatchReport(0, 0, emptyList())
    }
}

/** 侧车写结果。 */
sealed interface MechSaveResult {
    /** 写成功。 */
    class Written(val path: Path, val bytes: Int, val sections: Int) : MechSaveResult

    /** **fail-closed**：上次读到坏容器，拒绝覆盖旧档（判据 ③）。 */
    class Blocked(val reason: String) : MechSaveResult

    /** 编码/落盘失败；旧文件未动。 */
    class Failed(val reason: String, val diagnostic: MechDiagnostic?) : MechSaveResult
}

/** 侧车读结果。 */
sealed interface MechLoadResult {
    /** 文件不在位 / 零字节：空态，不是错误（判据 ⑥）。 */
    object Empty : MechLoadResult

    /** 读成功。 */
    class Loaded(val decodedSections: Int, val preservedSections: Int) : MechLoadResult

    /** 容器坏：宿主进入 save-blocked，且**不动**旧档（判据 ③）。 */
    class Corrupt(val reason: String) : MechLoadResult
}

/**
 * 机制宿主：注册序分发 + 档位闸 + 单机制隔离 + 侧车编排（契约 `CONTRACT-HIMERA-W2` 的 §3-M0）。
 *
 * ## 三条硬语义
 *
 * 1. **注册序分发**：`catalog.entries` 的序就是回调序 —— 两个机制都依赖顺序时行为可预测，
 *    也不必让每个机制自己声明优先级。
 * 2. **`NONE` 档零成本**：档位为 `NONE` 的机制既不回调、也**不构造 context**
 *    （`ctxFactory.create` 只在首次真正需要时调一次，之后缓存）；整表全关时连报告都是共享实例。
 * 3. **单机制异常 fail-closed 隔离**：某机制抛异常 → 记一条 [MechDiagnostic]、它本轮到此为止、
 *    其余机制照常跑。异常**不**上抛（一个机制写坏不该让整回合没发生），但 `VirtualMachineError`
 *    例外 —— OOM / 栈溢出不是「机制的小毛病」，继续跑只会把整机拖死。
 *
 * ## 侧车门禁
 *
 * `mech.bin` 坏了（[MechLoadResult.Corrupt]）⇒ 宿主记 save-blocked，此后 [saveSidecar] 一律
 * 返回 [MechSaveResult.Blocked] 且**一个字节都不写**。理由：坏容器说明「这份档的机制状态不可信」，
 * 这时候覆盖它 = 把玩家还能人工抢救的旧档抹掉。玩家换档/删侧车后重新 [loadSidecar] 即可解除。
 */
class MechanicHost(
    /** 机制清单（注册序 = 分发序）。 */
    val catalog: MechanicCatalog,
    /** 档位闸（装配时的一份快照）。 */
    val tiers: MechTierGate,
    private val ctxFactory: MechContextFactory,
    /** 会话时钟（引擎接线时共用自己的一份）。 */
    val clock: MechClock = MechClock(),
    private val sidecar: MechSaveSidecar = MechSaveSidecar(),
    diagnosticCapacity: Int = DEFAULT_DIAGNOSTIC_CAPACITY,
) {
    private val diagnosticCapacity: Int = diagnosticCapacity.coerceAtLeast(1)
    private val diagnosticRing = ArrayDeque<MechDiagnostic>()
    private val failureCounts = HashMap<String, Int>()
    private var contexts: HashMap<String, MechanicContext>? = null
    private var preservedSections: List<MechSection> = emptyList()
    private var loadedSections: Int = 0
    private var blockedReason: String? = null

    /** 最近 [diagnosticCapacity] 条隔离诊断（旧 → 新）。 */
    val diagnostics: List<MechDiagnostic> get() = diagnosticRing.toList()

    /** 某机制累计失败次数（含装配期的编解码失败）。 */
    fun failuresOf(id: String): Int = failureCounts[id] ?: 0

    /** save-blocked 原因；null = 可写。 */
    val saveBlockedReason: String? get() = blockedReason

    /** 上次 [loadSidecar] 成功解码的段数。 */
    val loadedSectionCount: Int get() = loadedSections

    /** 当前被原样保留（写回时逐字节带回）的段。 */
    val preservedSectionIds: List<String> get() = preservedSections.map { it.id }

    // ---------------------------------------------------------------- 相位分发

    /** 会话装配完成、读档之前调一次。 */
    fun sessionStart(): MechDispatchReport =
        dispatch(MechPhase.SESSION_START) { mechanic, ctx -> mechanic.onSessionStart(ctx) }

    /** `DAY` 变化后的页边界调一次；`clock.day` 随之更新。 */
    fun dayTick(day: Int): MechDispatchReport {
        clock.day = day
        return dispatch(MechPhase.DAY_TICK) { mechanic, ctx -> mechanic.onDayTick(ctx, day) }
    }

    /** 回合边界调一次；`clock.turn` 随之更新。 */
    fun turnTick(turn: Long): MechDispatchReport {
        clock.turn = turn
        return dispatch(MechPhase.TURN_TICK) { mechanic, ctx -> mechanic.onTurnTick(ctx) }
    }

    /** 宿主按需抛角色事件（事件名由机制自定义）。 */
    fun charaEvent(chara: Int, event: String): MechDispatchReport =
        dispatch(MechPhase.CHARA_EVENT) { mechanic, ctx -> mechanic.onCharaEvent(ctx, chara, event) }

    // ---------------------------------------------------------------- 侧车编排

    /**
     * 读侧车并按段解码。
     *
     * - 文件不在位 = 空态（[MechLoadResult.Empty]），不是错误；
     * - 容器坏 = [MechLoadResult.Corrupt]，并进入 save-blocked；
     * - 未知段 / 关了档的机制的段 / 解码失败的段，三者都**原样保留**，写回时逐字节带回。
     */
    fun loadSidecar(path: Path): MechLoadResult = when (val result = sidecar.load(path)) {
        is MechSidecarLoad.Missing -> {
            blockedReason = null
            preservedSections = emptyList()
            loadedSections = 0
            MechLoadResult.Empty
        }

        is MechSidecarLoad.Corrupt -> {
            // 旧档还在盘上：不动 preservedSections，也不清已有解码态（本来就还没解）。
            blockedReason = result.reason
            MechLoadResult.Corrupt(result.reason)
        }

        is MechSidecarLoad.Loaded -> loadSections(result.sections)
    }

    /**
     * 写侧车。
     *
     * 已知段按注册序编码，其后原样追加保留段（未知 / 关档 / 解码失败）。任何一段编码失败即
     * **整份不写**（fail-closed）——半份侧车比没有侧车更坏。
     */
    fun saveSidecar(path: Path): MechSaveResult {
        blockedReason?.let { return MechSaveResult.Blocked(it) }
        val sections = ArrayList<MechSection>(catalog.entries.size + preservedSections.size)
        var encodeFailure: MechDiagnostic? = null
        for (mechanic in catalog.entries) {
            val section = mechanic.saveSection
            if (encodeFailure != null || !tiers.isEnabled(mechanic.id) || section == null) continue
            try {
                sections.add(MechSection(mechanic.id, section.version, section.encode()))
            } catch (fatal: VirtualMachineError) {
                throw fatal
            } catch (ignoredError: Throwable) {
                encodeFailure = record(mechanic.id, MechPhase.SAVE_ENCODE, ignoredError)
            }
        }
        return if (encodeFailure != null) {
            MechSaveResult.Failed("机制 ${encodeFailure.mechanicId} 编码失败，旧档原样保留", encodeFailure)
        } else {
            val writtenIds = sections.mapTo(HashSet(sections.size)) { it.id }
            preservedSections.forEach { section ->
                if (!writtenIds.contains(section.id)) sections.add(section)
            }
            try {
                val bytes = sidecar.save(path, sections)
                MechSaveResult.Written(path, bytes, sections.size)
            } catch (error: IOException) {
                MechSaveResult.Failed("侧车写入失败：${error.message}", null)
            }
        }
    }

    // ---------------------------------------------------------------- 内部实现

    private fun loadSections(sections: List<MechSection>): MechLoadResult {
        blockedReason = null
        var decoded = 0
        val preserved = ArrayList<MechSection>()
        for (section in sections) {
            val mechanic = catalog.byId(section.id)
            val save = mechanic?.saveSection
            if (mechanic == null || save == null || !tiers.isEnabled(mechanic.id)) {
                preserved.add(section)
                continue
            }
            try {
                save.decode(section.payload)
                decoded++
            } catch (fatal: VirtualMachineError) {
                throw fatal
            } catch (ignoredError: Throwable) {
                record(mechanic.id, MechPhase.SAVE_DECODE, ignoredError)
                preserved.add(section)
            }
        }
        preservedSections = preserved
        loadedSections = decoded
        return MechLoadResult.Loaded(decoded, preserved.size)
    }

    private inline fun dispatch(
        phase: MechPhase,
        body: (Mechanic, MechanicContext) -> Unit,
    ): MechDispatchReport {
        var called = 0
        var skipped = 0
        var failures: MutableList<MechDiagnostic>? = null
        for (mechanic in catalog.entries) {
            if (!tiers.isEnabled(mechanic.id)) {
                skipped++
                continue
            }
            // 上下文按机制缓存：`NONE` 档在上面已经 continue，因此这里只会为真正要跑的机制构造。
            val cache = contexts ?: HashMap<String, MechanicContext>(catalog.entries.size).also { contexts = it }
            val context = cache.getOrPut(mechanic.id) {
                ctxFactory.create(mechanic, tiers.tierOf(mechanic.id), clock)
            }
            val error = invokePhase(mechanic, context, body)
            if (error != null) {
                if (failures == null) failures = ArrayList(2)
                failures.add(record(mechanic.id, phase, error))
            } else {
                called++
            }
        }
        if (called == 0 && failures == null && skipped == catalog.entries.size) return MechDispatchReport.NONE
        return MechDispatchReport(called, skipped, failures ?: emptyList())
    }

    private fun record(id: String, phase: MechPhase, error: Throwable): MechDiagnostic {
        val message = error::class.java.simpleName + ": " + (error.message ?: "")
        val diagnostic = MechDiagnostic(id, phase, message, clock.day, clock.turn)
        if (diagnosticRing.size >= diagnosticCapacity) diagnosticRing.removeFirst()
        diagnosticRing.addLast(diagnostic)
        failureCounts[id] = (failureCounts[id] ?: 0) + 1
        return diagnostic
    }

    companion object {
        /** 诊断环默认容量（够看出「谁在反复抛」。 */
        const val DEFAULT_DIAGNOSTIC_CAPACITY: Int = 16
    }
}

/**
 * 跑一个机制的一个相位回调，返回它抛出的**非致命**异常（null = 正常）。
 *
 * `VirtualMachineError`（OOM / 栈溢出）不在此吞掉：它不是「机制的小毛病」，继续跑只会把整机
 * 拖死。返回异常而不是在这里记诊断，是为了让 [MechanicHost] 仍掌握「记哪条、怎么隔离」的策略。
 */
private inline fun invokePhase(
    mechanic: Mechanic,
    context: MechanicContext,
    body: (Mechanic, MechanicContext) -> Unit,
): Throwable? =
    try {
        body(mechanic, context)
        null
    } catch (fatal: VirtualMachineError) {
        throw fatal
    } catch (ignoredError: Throwable) {
        ignoredError
    }

/** 机制私有的稀疏整数存储（`readInt` / `writeInt` 的落点；0 值不占位）。 */
interface MechStateStore {
    fun readInt(mechanicId: String, chara: Int, key: String): Int

    fun writeInt(mechanicId: String, chara: Int, key: String, value: Int)

    /** 该机制已写入的键数（诊断 / 测试用）。 */
    fun sizeOf(mechanicId: String): Int
}

/** 缺省 [MechStateStore]：全部挂在实例上的稀疏表（纯 JVM、无静态可变全局）。 */
class SparseMechState : MechStateStore {
    private val values = HashMap<StateKey, Int>()

    override fun readInt(mechanicId: String, chara: Int, key: String): Int =
        values[StateKey(mechanicId, chara, key)] ?: 0

    override fun writeInt(mechanicId: String, chara: Int, key: String, value: Int) {
        val stateKey = StateKey(mechanicId, chara, key)
        if (value == 0) values.remove(stateKey) else values[stateKey] = value
    }

    override fun sizeOf(mechanicId: String): Int = values.keys.count { it.mechanicId == mechanicId }

    private data class StateKey(val mechanicId: String, val chara: Int, val name: String)
}

/** 机制事件出口：只描述事实（谁、哪个机制、什么、参数），不决定演出。 */
fun interface MechEventSink {
    fun emit(eventId: String, mechanicId: String, chara: Int, arg: Int)
}

/** 缺省事件出口：环形缓冲（取证 / 测试用；真实装配换成引擎侧 sink）。 */
class MechEventLog(capacity: Int = DEFAULT_CAPACITY) : MechEventSink {
    /** 一条机制事件。 */
    data class Entry(val eventId: String, val mechanicId: String, val chara: Int, val arg: Int)

    private val capacity: Int = capacity.coerceAtLeast(1)
    private val ring = ArrayDeque<Entry>()

    /** 旧 → 新的最近事件。 */
    fun entries(): List<Entry> = ring.toList()

    /** 某事件 id 的出现次数。 */
    fun countOf(eventId: String): Int = ring.count { it.eventId == eventId }

    fun clear() = ring.clear()

    override fun emit(eventId: String, mechanicId: String, chara: Int, arg: Int) {
        if (ring.size >= capacity) ring.removeFirst()
        ring.addLast(Entry(eventId, mechanicId, chara, arg))
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 32
    }
}

/**
 * 每机制一条独立确定性随机流（SplitMix64）。
 *
 * 流 id = `seed xor fnv1a(mechanicId)`：同一 seed 的两台设备逐次同值，而两个机制**不会**
 * 因为共享整数流而互相拖动 —— 这是「机制不得消耗游戏 RNG」在宿主侧的实现。
 *
 * 为什么不用 `kotlin.random`：它不是 contract 上的确定性源（不同 Kotlin 版本实现可变），
 * 而存档续算要求「同 seed 同序列」逐次可复现（判据 ② 的口径）。
 */
class SplitMixMechRng(seed: Long) : MechanicRng {
    private var state: Long = seed

    override fun nextInt(bound: Int): Int {
        if (bound <= 0) return 0
        val value = nextLong() ushr 1
        return (value % bound.toLong()).toInt()
    }

    override fun nextDouble(): Double = (nextLong() ushr SHIFT_11) * DOUBLE_UNIT

    private fun nextLong(): Long {
        state += GAMMA
        var z = state
        z = (z xor (z ushr SHIFT_30)) * MIX_A
        z = (z xor (z ushr SHIFT_27)) * MIX_B
        return z xor (z ushr SHIFT_31)
    }

    private companion object {
        /** 0x9E3779B97F4A7C15。 */
        const val GAMMA: Long = -0x61c8864680b583ebL

        /** 0xBF58476D1CE4E5B9。 */
        const val MIX_A: Long = -0x40a7b892e31b1a47L

        /** 0x94D049BB133111EB。 */
        const val MIX_B: Long = -0x6b2fb644ecceee15L

        /** `2^-53`：把 53 位尾数铺成 `[0, 1)`。 */
        const val DOUBLE_UNIT: Double = 1.0 / (1L shl 53)

        /** SplitMix64 的三段异或移位位数。 */
        const val SHIFT_30: Int = 30

        /** SplitMix64 第二段移位位数。 */
        const val SHIFT_27: Int = 27

        /** SplitMix64 收尾移位位数。 */
        const val SHIFT_31: Int = 31

        /** 取 `[0,1)` 时右移掉的位数（53 位尾数）。 */
        const val SHIFT_11: Int = 11
    }
}

/** 机制随机流的构造入口。 */
object MechRngs {
    /** 按 (sessionSeed, mechanicId) 派生一条流。 */
    fun forMechanic(seed: Long, mechanicId: String): MechanicRng =
        SplitMixMechRng(seed xor fnv1a64(mechanicId))

    /** FNV-1a 64：只用来把 id 摊成种子，不参与任何玩法语义。 */
    internal fun fnv1a64(text: String): Long {
        var hash = FNV_OFFSET
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (byte.toLong() and BYTE_MASK)
            hash *= FNV_PRIME
        }
        return hash
    }

    /** 单字节掩码（把有符号 `Byte` 提成正的 0..255）。 */
    private const val BYTE_MASK: Long = 0xFFL

    /** 0xCBF29CE484222325。 */
    private val FNV_OFFSET: Long = -0x340d631b7bdddcdbL

    /** 0x100000001B3。 */
    private const val FNV_PRIME: Long = 0x100000001B3L
}

/**
 * 缺省上下文工厂：把 [MechStateStore] / [MechEventSink] / 每机制随机流接成 [MechanicContext]。
 *
 * day / turn 直接读 [MechClock]（宿主在相位入口写），因此上下文对象**一次会话只构造一次**，
 * 不必每回合重建。
 */
class DefaultMechContextFactory(
    private val state: MechStateStore = SparseMechState(),
    private val sink: MechEventSink = MechEventLog(),
    private val seed: Long = 0L,
) : MechContextFactory {
    override fun create(mechanic: Mechanic, tier: MechanicTier, clock: MechClock): MechanicContext =
        ClockedContext(mechanic.id, MechRngs.forMechanic(seed, mechanic.id), state, sink, clock)

    private class ClockedContext(
        private val mechanicId: String,
        override val rng: MechanicRng,
        private val state: MechStateStore,
        private val sink: MechEventSink,
        private val clock: MechClock,
    ) : MechanicContext {
        override val day: Int get() = clock.day

        override val turn: Long get() = clock.turn

        override fun readInt(chara: Int, key: String): Int = state.readInt(mechanicId, chara, key)

        override fun writeInt(chara: Int, key: String, value: Int) =
            state.writeInt(mechanicId, chara, key, value)

        override fun emit(eventId: String, chara: Int, arg: Int) =
            sink.emit(eventId, mechanicId, chara, arg)
    }
}
