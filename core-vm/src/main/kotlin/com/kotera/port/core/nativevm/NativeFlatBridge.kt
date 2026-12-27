package com.kotera.port.core.nativevm

import com.kotera.port.core.code.FlatStatements
import com.kotera.port.core.code.FlatStatements.NativeFlatParts
import com.kotera.port.core.expr.Expr
import com.kotera.port.core.expr.OperatorCode
import com.kotera.port.core.loader.RecordSource
import com.kotera.port.core.stmt.ArgType
import com.kotera.port.core.stmt.FunctionCode

/**
 * Kotlin 侧唯一的原生扁平块桥（高内聚：库装载 / 开关 / 句柄 / 枚举名表 / 失败收口都在这里）。
 *
 * 设计约束：
 * - 只在「块构建」这一冷边界做 JNI（每 4096 条语句一次），执行热路径零 JNI；
 * - 原生只产出与 `FlatStatements` 逐槽同形的块数据，表达式旁表仍按 `RecordSource.nodeAt`
 *   在调用方 `materializeLock` 内物化（与原增量路径同口径、同实例来源）；
 * - 任何原生失败：`auto` 档回退 Kotlin 原路径（一次性 stderr 提示），`strict` 档直接抛出；
 *   不在中途切换执行语义。
 */
internal object NativeFlatBridge {
    private object LoadState {
        val error: String?
        init {
            var err: String? = null
            val explicit = System.getProperty("kotera.vm.native.lib")?.takeIf { it.isNotBlank() }
                ?: System.getenv("KOTERA_VM_NATIVE_LIB")?.takeIf { it.isNotBlank() }
            try {
                if (explicit != null) {
                    System.load(explicit)
                } else {
                    // 桌面/vmdbg 未显式给库路径时按仓库相对位置找 host 产物；找不到再走
                    // 系统库名（Android 的 jniLibs 打包路径走 System.loadLibrary）。
                    val libName = System.mapLibraryName("kotera_vm_native")
                    val rel = listOf(
                        "crates/target/release/$libName",
                        "../crates/target/release/$libName",
                        "kotera-android/crates/target/release/$libName",
                    ).map { java.io.File(it) }.firstOrNull { it.isFile }
                    if (rel != null) System.load(rel.absolutePath) else System.loadLibrary("kotera_vm_native")
                }
            } catch (e: UnsatisfiedLinkError) {
                err = e.javaClass.name + ": " + (e.message ?: "")
            } catch (e: SecurityException) {
                err = e.javaClass.name + ": " + (e.message ?: "")
            }
            error = err
        }
    }

    private const val RAW_OPS = 0
    private const val RAW_HEADS = 1
    private const val RAW_LINES = 2
    private const val RAW_STREAM = 3
    private const val RAW_EXTRA = 4
    private const val RAW_STRINGS = 5
    private const val BYTE_MASK = 0xFF
    private const val SHIFT_8 = 8
    private const val SHIFT_16 = 16
    private const val SHIFT_24 = 24
    private const val LEN_FIELD_BYTES = 4

    private val offWords = setOf("0", "off", "false", "no", "kotlin", "none")

    private val engineMode: String? by lazy {
        System.getProperty("kotera.vm.native") ?: System.getenv("KOTERA_VM_NATIVE")
    }

    private val strictMode: Boolean by lazy {
        engineMode == "strict" ||
            System.getProperty("kotera.vm.native.strict") == "true" ||
            System.getenv("KOTERA_VM_NATIVE_STRICT") == "true"
    }

    private val flatEnabled: Boolean by lazy {
        if (engineMode?.lowercase() in offWords) {
            false
        } else {
            val flat = System.getProperty("kotera.vm.native.flat") ?: System.getenv("KOTERA_VM_NATIVE_FLAT")
            flat?.lowercase() !in offWords
        }
    }

    private val enumBlob: ByteArray by lazy { encodeEnumBlob() }

    private class HandleEntry(val key: String, val handle: Long)

    private val handles = HashMap<String, HandleEntry>()
    private var nativeBlocks = 0L
    private var warned = false

    /** 仅测试用：强制走 Kotlin 原路径，用于同进程 A/B 逐槽对拍。 */
    @Volatile
    internal var forceKotlinForTest: Boolean = false

    /** 诊断/测试读数：本进程内经原生构建的块数（回退路径不计数）。 */
    internal fun nativeBlocksBuilt(): Long = synchronized(handles) { nativeBlocks }

    internal fun resetForTest() {
        synchronized(handles) {
            nativeBlocks = 0L
            warned = false
        }
    }

    /** 返回 null 表示原生库可用；否则为装载失败原因（仅测试/诊断）。 */
    internal fun checkNativeAvailableForTest(): String? = LoadState.error

    /**
     * 尝试用原生内核构建 `[from, until)` 扁平块；返回 null 表示「应走 Kotlin 原路径」。
     * 调用方必须已持有 `LazyStatementRecords.materializeLock`（`arena.nodeAt` 的并发契约）。
     */
    internal fun buildBlock(
        sourcePath: String?,
        arena: RecordSource,
        from: Int,
        until: Int,
    ): FlatStatements? {
        val skip = !flatEnabled || forceKotlinForTest
        val badRange = sourcePath == null || from >= until
        val path = if (badRange) null else sourcePath
        return if (skip || path == null) {
            null
        } else {
            val loadErr = LoadState.error
            if (loadErr != null) {
                fail("原生库不可用: $loadErr")
            } else {
                runCatching { buildNativeBlock(path, arena, from, until) }
                    .getOrElse { e -> fail("原生扁平块构建失败: " + (e.message ?: e.javaClass.name)) }
            }
        }
    }

    private fun buildNativeBlock(
        sourcePath: String,
        arena: RecordSource,
        from: Int,
        until: Int,
    ): FlatStatements {
        val handle = handleFor(sourcePath)
        val raw = NativeFlatApi.buildBlock(handle, from, until)
            ?: error("buildBlock 失败: " + (NativeFlatApi.lastError() ?: "未知错误"))
        val ops = raw[RAW_OPS] as IntArray
        val heads = raw[RAW_HEADS] as IntArray
        val lines = raw[RAW_LINES] as IntArray
        val stream = raw[RAW_STREAM] as IntArray
        val extraIds = raw[RAW_EXTRA] as IntArray
        @Suppress("UNCHECKED_CAST")
        val strings = raw[RAW_STRINGS] as Array<String>
        if (ops.size != until - from || heads.size != ops.size + 1 || lines.size != ops.size) {
            error("原生块数组形状不符: ops=${ops.size} heads=${heads.size} 期望=${until - from}")
        }
        val extra = ArrayList<Expr>(extraIds.size)
        // 正常按需递归补链：只建本块真正引用的表达式节点，不把 0..maxId 整段前缀都物化
        // （旧写法恒开 loadReplayIterative ⇒ 走 buildPrefixThrough，跨块累计会白建大量
        // 未用节点）。递归上限 MAX_ENSURE_DEPTH=256 对语料几十层深度有 8× 余量；
        // 极端小栈下若仍 SOE，退回迭代补链重来一次（值逐字段不变）。
        try {
            for (i in extraIds.indices) extra.add(arena.nodeAt(extraIds[i]))
        } catch (e: StackOverflowError) {
            extra.clear()
            materializeIteratively(arena, extraIds, extra, e)
        }
        synchronized(handles) { nativeBlocks++ }
        return FlatStatements.fromNative(NativeFlatParts(ops, heads, lines, stream, strings, extra))
    }

    /** 小栈兜底：迭代补链；若第二次仍溢出则带着首次栈溢出作为原因上报。 */
    private fun materializeIteratively(
        arena: RecordSource,
        extraIds: IntArray,
        out: ArrayList<Expr>,
        cause: StackOverflowError,
    ) {
        arena.setLoadReplayIterative(true)
        try {
            for (i in extraIds.indices) out.add(arena.nodeAt(extraIds[i]))
        } catch (e: StackOverflowError) {
            val failure = IllegalStateException("迭代补链仍栈溢出: ${e.message}", e)
            failure.addSuppressed(cause)
            throw failure
        } finally {
            arena.setLoadReplayIterative(false)
        }
    }

    private fun fail(message: String): FlatStatements? {
        if (strictMode) throw IllegalStateException(message)
        synchronized(handles) {
            if (!warned) {
                warned = true
                System.err.println("[vm-native] $message（回退 Kotlin 原路径）")
            }
        }
        return null
    }

    private fun handleFor(path: String): Long = synchronized(handles) {
        val file = java.io.File(path)
        val key = path + "|" + file.length() + "|" + file.lastModified()
        val existing = handles[path]
        if (existing != null && existing.key == key) return existing.handle
        if (existing != null) NativeFlatApi.closeImage(existing.handle)
        val handle = NativeFlatApi.openImage(path, enumBlob)
        if (handle == 0L) {
            throw IllegalStateException("openImage 失败: " + (NativeFlatApi.lastError() ?: "未知错误"))
        }
        handles[path] = HandleEntry(key, handle)
        handle
    }

    private fun encodeEnumBlob(): ByteArray {
        val sections = listOf(
            FunctionCode.entries.map { it.name },
            ArgType.entries.map { it.name },
            OperatorCode.entries.map { it.name },
        )
        val utf8 = sections.map { sec -> sec.map { it.toByteArray(Charsets.UTF_8) } }
        var size = 0
        for (sec in utf8) {
            size += LEN_FIELD_BYTES
            for (b in sec) size += LEN_FIELD_BYTES + b.size
        }
        val out = ByteArray(size)
        var p = 0
        fun putInt(v: Int) {
            out[p++] = (v and BYTE_MASK).toByte()
            out[p++] = ((v ushr SHIFT_8) and BYTE_MASK).toByte()
            out[p++] = ((v ushr SHIFT_16) and BYTE_MASK).toByte()
            out[p++] = ((v ushr SHIFT_24) and BYTE_MASK).toByte()
        }
        for (sec in utf8) {
            putInt(sec.size)
            for (b in sec) {
                putInt(b.size)
                for (x in b) out[p++] = x
            }
        }
        return out
    }
}
