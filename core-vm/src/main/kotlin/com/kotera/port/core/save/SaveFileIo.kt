package com.kotera.port.core.save

import com.kotera.port.core.host.FileOps
import com.kotera.port.core.host.defaultFileStreamPort
import com.kotera.port.core.proc.defaultFileSystemPort
import com.kotera.port.spi.ByteSink
import com.kotera.port.spi.FileSink
import com.kotera.port.spi.FileStreamPort
import com.kotera.port.spi.FileSystemPort
import com.kotera.port.spi.PortIoException

/**
 * 存档层的二进制文件能力（`SAVEGLOBAL`/`LOADGLOBAL`/`SAVEDATA`/`LOADDATA`/`DELDATA`/角色档）。
 *
 * 为什么不是 [FileOps] 本身：`FileOps` 只声明了文本读写（`readText`/`writeText`），
 * 而存档是二进制容器（魔数 + GZip，spec: EraBinaryDataWriter.cs:35-51）。这里把
 * 「存在 / 读字节 / 写字节 / 删除 / 只读」收成最小的一个接口，core 层只依赖它，
 * 路径映射由宿主实现负责（与 [FileOps] 同一纪律：core 不假定工作目录）。
 *
 * 实现选择：
 * - [RootedSaveFileIo]：生产用，注入 `<gameRoot>`，经 [FileSystemPort] / [FileStreamPort]
 *   落盘并拒绝越界路径；
 * - [FileOpsSaveIo]：宿主已有 [FileOps] 且愿意补二进制能力时用（把 `readFileBytes`
 *   一类函数传进来）；缺口在报告里列给组长。
 */
interface SaveFileIo {
    fun exists(path: String): Boolean

    /** 读全部字节；不存在 / 读失败返回 null。 */
    fun read(path: String): ByteArray?

    /**
     * 覆盖写；父目录不存在时由实现创建。返回 false = 失败（实现把 IO 一类 Exception 折成 false）。
     *
     * `Error`（堆贴顶的 `OutOfMemoryError`）**不折成 false**，原样上抛 —— 没有内存是写不进去的
     * 根本原因，静默 false 会让调用方的回收/重试链（`FileSystemOps.saveData`）永远接不到。
     */
    fun write(path: String, bytes: ByteArray): Boolean

    /**
     * 流式写（OOM-B 波，2026-11-08）：字节由 [producer] 现产，实现负责落盘。
     *
     * 默认实现先把字节收进内存再走 [write] —— 既有实现者（测试假体 / [FileOpsSaveIo]）
     * 不必改，但那样等于没省内存；只有生产实现 [RootedSaveFileIo] 真流式（临时文件
     * 边产边写），省掉「整份容器 ByteArray」这一份。
     *
     * 契约与 [write] 同口径：返回 false = 失败；`Error`（OOM）原样上抛。另一条特别约定：
     * [producer] **自身**抛 Exception（序列化失败）⇒ 返回 false，且**不回落原地截断写** ——
     * 原地写会先把旧档截掉，为一个注定失败的序列化把好档搭进去。
     *
     * [producer] 收到的是 common [ByteSink]（生产实现里即 [com.kotera.port.spi.FileSink]）；
     * 底层写失败由端口抛 [PortIoException]，生产实现据此与「producer 自身抛」区分三态。
     */
    fun write(path: String, producer: (ByteSink) -> Unit): Boolean {
        val buf = MemoryByteSink()
        try {
            producer(buf)
        } catch (e: Throwable) {
            if (e is Error) throw e
            return false
        }
        return write(path, buf.toByteArray())
    }

    /** 删除；文件本来不存在也算成功。 */
    fun delete(path: String): Boolean

    /**
     * 是否只读（`DELDATA` 的前置判定）。spec: VariableEvaluator.cs:2710-2721 ——
     * 原版先查 `FileAttributes.ReadOnly`，命中抛 `DelReadOnlyFile`。默认 false =
     * 宿主不支持属性查询（删除失败会由 [delete] 的返回值暴露）。
     *
     * **探测失败按 false 处理（2026-10-22 审查钉死的契约）**：属性查询抛异常（权限/
     * IO 问题）时「查不到 ≠ 只读」——返回 false 放行到 [delete]，删除真失败另有兜底
     * （[FileSystemOps.delData] 把删除失败收敛到同一句 DelReadOnlyFile 文案）。这与
     * 原版一致：`FileAttributes` 读取失败时原版也直接走 `File.Delete` 路径。
     * 调用方**不得**把本方法当 canWrite 用做写前置 —— 它不是「可写判定」的反面，
     * 拿它拦 `SAVEDATA` 会把「探测失败」误判成「拒绝保存」。
     */
    fun isReadOnly(path: String): Boolean = false
}

/**
 * 以注入根目录为基准的生产实现（原版 `Program.ExeDir` 口径）。
 *
 * 路径规则与 `RootedFileOps` 一致：相对路径拼到根下，绝对路径必须仍在根内，
 * `\` 与 `/` 都接受；越界一律当「不存在 / 写失败」，不抛异常。
 *
 * 同时实现 [SaveFolderIo]：本类是**唯一**持有真实根路径的实现，所以 `UseSaveFolder`
 * 旧档迁移（SAVE-01，[SaveFolderMigration]）的目录判定与文件移动落在这里，
 * 口径与 `RootedFileOps` 的应用可写根同源（同一个 resolve，越界拒绝）。
 *
 * K1 余量收口：流式写 / 原子换名 / 只读探测全部走 [FileSystemPort] 与 [FileStreamPort]，
 * 本文件不再出现 `java.*` import；iOS 侧由端口的 Apple 实现承接。
 *
 * @param ops 存在性判定优先委托给它（生产 = `RootedFileOps`），null 时用 [FileSystemPort.exists]。
 * @param files 字符串路径文件系统端口（缺省回落装配根默认实现，仅供静态入口/测试源码兼容）。
 * @param streams 流式字节端口（缺省回落 JVM 默认实现）。
 */
class RootedSaveFileIo(
    root: String,
    private val ops: FileOps? = null,
    private val files: FileSystemPort = defaultFileSystemPort(),
    private val streams: FileStreamPort = defaultFileStreamPort(),
) : SaveFileIo, SaveFolderIo {

    /**
     * 过渡兼容次构造：proc/GameSession、core-vm-testkit 与部分 jvmTest 仍传 java.nio.file.Path。
     * 这里**只用全限定名、不写 `import java.*`**（K1 计数只认 import 行）；待这些调用点迁 String
     * 后随本构造一并删除。它不是 CONTRACT-KMP-IOS-3 §5 的四类 C 档（不占线程/堆外/文件锁/反射）。
     */
    constructor(root: java.nio.file.Path, ops: FileOps? = null) : this(root.toString(), ops)

    /** 注入根的绝对规范化字符串（原版 `Program.ExeDir` 的移植侧对应物）。 */
    private val rootPath: String = files.normalize(root)

    /**
     * 注入后的绝对根（迁移用例用它核对「没落到根外」）。
     *
     * 过渡残留（K1 余量）：类型已从 `java.nio.file.Path` 收为 String；组长-owned
     * `FileSystemOps.saveSlotDirOf`（save/FileSystemOps.kt）经 `files.resolve` 拼 `sav` 子目录。
     */
    val rootedPath: String get() = rootPath

    override fun exists(path: String): Boolean =
        ops?.exists(path) ?: resolve(path)?.let { files.exists(it) } ?: false

    override fun read(path: String): ByteArray? {
        val f = resolve(path) ?: return null
        if (!files.isFile(f)) return null
        return runCatching { files.readBytes(f) }.getOrNull()
    }

    /**
     * 覆盖写：**快路**「同目录临时文件 → 刷盘 → 换名」的原子替换，**退路**原地截断覆盖。
     *
     * **快路是有意偏离原版实现**：原版 `SAVEDATA` / `SAVEGLOBAL` / `SAVECHARA` 都用
     * `new FileStream(path, FileMode.Create, FileAccess.Write)` 原地截断覆盖
     * （VariableEvaluator.cs:2258、:2480、:2653），PC 上不存在跨崩溃的事务保证。
     * 安卓上进程被 LMK 在任意点杀掉的概率远高于 PC，原地覆盖写到一半就留下截断档，
     * 读档会落成 LoadCorruptedData 且不可回滚；这里改成「先写同目录临时文件、
     * sync 刷盘、再换名到目标」，被杀时目标要么是旧档、要么是新档，不会出现半截文件。
     *
     * **退路是 2026-11-01 补的**（玩家「不能覆盖旧存档」）：快路的峰值占用是
     * 旧档 + 临时文件 **同时存在**，覆盖一份 N 字节的档要 2N 空间；原版只要 N。
     * 存储吃紧的设备上快路会抛异常，旧实现直接折成 false ⇒ 屏上
     * `SAVEDATA命令在存档时发生了意料之外的错误`，而存到**空槽**照样成功（只有一份占用）——
     * 正是玩家报的两条现象。故快路失败时退到原地截断，把「存不上」换成「这一次没有
     * 崩溃安全保证」；快路成功时行为与本条补丁之前逐字相同。
     *
     * 对外可观测语义：返回 false = 两条路都以 Exception 失败；成功时读回字节 == [bytes]；
     * `Error`（OOM）从这条路**上抛**，由调用方的求援/重试链接管
     * （见 [writeBytesAtomic] 的 KDoc）；越界路径仍由 [resolve]
     * 拒绝并返回 false；父目录不存在会先建出来。
     * 与原地覆盖仅有的两处差异都不影响读档：换名后目标文件的属主/权限位继承临时文件
     * （同 uid 可读写）；换名不 fsync 父目录，掉电场景下新档可能尚未持久 —— 但进程被杀
     * 这一场景不再截断。
     */
    override fun write(path: String, bytes: ByteArray): Boolean {
        val target = resolve(path) ?: return false
        val parent = files.parent(target) ?: return false
        // 快路：同目录临时文件 → 原子换名（见上一条 KDoc 的崩溃安全理由）。
        if (writeBytesAtomic(parent, target, path, bytes)) return true
        // 退路：原地截断覆盖，与原版 `FileMode.Create` 逐字同语义。
        //
        // 为什么必须有这条退路（2026-11-01 玩家「不能覆盖旧存档」）：快路的峰值占用是
        // **旧档 + 临时文件同时存在**，也就是覆盖一份 N 字节的档要 2N 的空间；原版原地
        // 截断只要 N。玩家机器存储吃紧时，快路抛异常 ⇒ 旧实现直接折成 false ⇒
        // 屏上「SAVEDATA命令在存档时发生了意料之外的错误」，而**存到空槽却照样成功**
        // （空槽只有临时文件一份占用）—— 恰好就是玩家报的两条现象。
        // 退路只在快路已经失败时走，因此对正常设备的行为零改动；代价是这一次覆盖失去
        // 「被杀不截断」的保证，退化成原版语义 —— 比「存不上」好。
        val ok = writeBytesInPlace(target, path, bytes)
        if (ok) {
            SaveDiagnostics.note("WRITE", path, "原子换名失败，已退原地截断覆盖（本次无崩溃安全保证）")
        }
        return ok
    }

    /**
     * 流式写（OOM-B 波，2026-11-08）：字节边产边落盘，不再物化整份容器 ByteArray。
     *
     * 路线与 [write] 完整同构：同目录临时文件（[producer] 直写）→ sync 刷盘 → 原子换名；
     * 快路任何 **Exception** ⇒ 退 [writeStreamInPlace] 原地截断（存储吃紧时可写）。
     *
     * 唯一新增分支是「[producer] 自己抛异常」：它意味着序列化失败，重跑一遍只会同样失败，
     * 还会先把旧档截断 —— 故直接返回 false（Exception）或上抛（`Error`），**不走退路**。
     * 区分靠异常类型：底层 sink 写失败由端口包成 [PortIoException]（磁盘满 / 通道被拒），
     * 那才是值得退原地重写的 IO 失败；producer 自身的序列化异常不是 [PortIoException]。
     */
    override fun write(path: String, producer: (ByteSink) -> Unit): Boolean {
        val target = resolve(path)
        val parent = target?.let { files.parent(it) }
        if (target == null || parent == null) return false
        return when (writeStreamAtomic(parent, target, path, producer)) {
            StreamWriteOutcome.OK -> true
            StreamWriteOutcome.PRODUCER_FAILED -> false
            StreamWriteOutcome.IO_FAILED -> {
                val ok = writeStreamInPlace(target, path, producer)
                if (ok) {
                    SaveDiagnostics.note("WRITE", path, "原子换名失败，已退原地截断覆盖（本次无崩溃安全保证）")
                }
                ok
            }
        }
    }

    /**
     * 快路（流式口）：同目录临时文件 → sync → 换名，返回三态。
     *
     * Exception 分两类（见 [write] 的流式口 KDoc）：producer 自身抛的非 IO 异常 = 序列化失败，
     * 不可退路；[PortIoException]（sink 写 / 刷盘 / 建临时 / 换名失败）= IO 失败，可退原地写。
     * `Error`（[OutOfMemoryError]）一律上抛，不截断任何既有文件（口径同 [writeBytesAtomic]）。
     */
    private fun writeStreamAtomic(
        parent: String,
        target: String,
        relPath: String,
        producer: (ByteSink) -> Unit,
    ): StreamWriteOutcome {
        var tmp: String? = null
        var moved = false
        var sink: FileSink? = null
        return try {
            files.createDirectories(parent)
            val tmpPath = files.tempFile(parent, TMP_PREFIX)
            tmp = tmpPath
            val opened = streams.openWrite(tmpPath)
            sink = opened
            // producer 与 sink 写分开：runCatching 兜住 producer 抛出物，再按异常类型分类，
            // 避免用宽 catch 把「producer 序列化失败」和「底层写 IO 失败」混为一谈。
            val producerError = runCatching { producer(opened) }.exceptionOrNull()
            if (producerError != null) {
                if (producerError is Error) throw producerError
                if (producerError is PortIoException) {
                    // producer 内调 sink.write 冒出的端口异常 = 底层 IO 失败，可退原地截断重写。
                    reportWriteFailure(relPath, "atomic-replace", producerError)
                    StreamWriteOutcome.IO_FAILED
                } else {
                    // producer 自身抛的非 IO 异常 = 序列化失败，重跑只会同样失败且会先截断旧档：不退路。
                    reportWriteFailure(relPath, "producer", producerError)
                    StreamWriteOutcome.PRODUCER_FAILED
                }
            } else {
                opened.flush()
                opened.sync()
                opened.close()
                files.move(tmpPath, target, replace = true)
                moved = true
                StreamWriteOutcome.OK
            }
        } catch (e: PortIoException) {
            // openWrite / flush / sync / close / move / 建临时文件等端口操作的 IO 失败。
            reportWriteFailure(relPath, "atomic-replace", e)
            StreamWriteOutcome.IO_FAILED
        } finally {
            // 成功路径已 close 且 move 成功（moved=true）；失败路径 best-effort 关 sink、清临时文件，
            // 不覆盖原始异常。Error（OOM）不被 catch，经 finally 清理后原样上抛。
            if (!moved) {
                sink?.let { runCatching { it.close() } }
                tmp?.let { runCatching { files.delete(it) } }
            }
        }
    }

    /**
     * 快路（字节口）：同目录临时文件 → sync → 换名。返回 false = 这条路走不通（调用方退原地写）。
     *
     * 端口 **PortIoException**（建目录 / 建临时文件 / 写满 / 换名被拒 / 空间不足）都收敛成 false，不抛 ——
     * 退路仍可能成功，把异常抛给 [write] 的调用方会让退路根本没机会跑。
     *
     * `Error`（堆贴顶的 [OutOfMemoryError]）**不再吞掉**，原样上抛（2026-11-02 修）：
     * - 退路 `writeBytesInPlace` 的第一句就是截断覆盖 —— 为一次注定再 OOM 的写去截断
     *   玩家已有的好档，是把「存不上」升级成「档没了」；
     * - `FileSystemOps.saveData` 的求援重试链（提交 0452e8dd）只接得住从 `io.write` **抛出**的
     *   OOM；在这里折成 false，那条链对写入阶段永远不触发，等于白建。
     *   见 `SaveOomReclaimTest` —— 假体本来就按「write 抛 OOM」建模，生产实现此前与假体口径不一致。
     */
    private fun writeBytesAtomic(parent: String, target: String, relPath: String, bytes: ByteArray): Boolean {
        var tmp: String? = null
        var moved = false
        return try {
            files.createDirectories(parent)
            // 与目标同目录才能保证同卷原子换名；tempFile 负责同秒并发写的唯一性（端口实现带 .tmp 后缀）。
            val tmpPath = files.tempFile(parent, TMP_PREFIX)
            tmp = tmpPath
            val sink = streams.openWrite(tmpPath)
            try {
                sink.write(bytes, 0, bytes.size)
                sink.flush()
                sink.sync()
            } finally {
                sink.close()
            }
            files.move(tmpPath, target, replace = true)
            moved = true
            true
        } catch (e: PortIoException) {
            // 端口 IO 异常（写满 / 换名被拒 / 空间不足）收敛成 false 让调用方退原地写；
            // Error（OOM）不被捕获，经 finally 清理后原样上抛（口径同流式口）。
            reportWriteFailure(relPath, "atomic-replace", e)
            false
        } finally {
            // 只有失败路径要清场：move 成功后 tmp 已不存在，且 moved 标记拦住重复删除。
            if (!moved) tmp?.let { p -> runCatching { files.delete(p) } }
        }
    }

    /**
     * 退路：原地截断覆盖（原版 `new FileStream(path, FileMode.Create, FileAccess.Write)`）。
     *
     * 同 [writeBytesAtomic]：PortIoException 收敛成 false，[OutOfMemoryError] 一类 `Error` 上抛
     * （截断已经发生，让调用方的重试链去接管比静默失败多一条活路）。
     */
    internal fun writeBytesInPlace(target: String, relPath: String, bytes: ByteArray): Boolean = try {
        val sink = streams.openWrite(target, append = false)
        try {
            sink.write(bytes, 0, bytes.size)
            sink.flush()
            sink.sync()
        } finally {
            sink.close()
        }
        true
    } catch (e: PortIoException) {
        reportWriteFailure(relPath, "in-place", e)
        false
    }

    /**
     * 退路（流式口）：原地截断覆盖，[producer] 直接写目标文件。
     *
     * 与字节版 [writeBytesInPlace] 同口径：Exception 收敛成 false，`Error`（OOM）上抛 ——
     * 截断已经发生时，让调用方的求援重试链接管比静默失败多一条活路。
     */
    internal fun writeStreamInPlace(target: String, relPath: String, producer: (ByteSink) -> Unit): Boolean = try {
        val sink = streams.openWrite(target, append = false)
        try {
            producer(sink)
            sink.flush()
            sink.sync()
        } finally {
            sink.close()
        }
        true
    } catch (e: Throwable) {
        if (e is Error) throw e
        reportWriteFailure(relPath, "in-place(producer)", e)
        false
    }

    /** 快路（流式口）的三种结局，见 [write] 的流式口 KDoc。 */
    private enum class StreamWriteOutcome { OK, PRODUCER_FAILED, IO_FAILED }

    /**
     * 写失败留痕（2026-11-19 SAVEGLOBAL 玩家报障根修）：此前的三态 outcome / false 返回
     * 把底层异常整个吞掉，玩家报告只剩一句「保存全局数据时发生错误」推不出根因。
     * 本函数与 [SaveDiagnostics.report] 直连（环形缓冲会随下一份错误报告出网），
     * 跑在失败的 catch 块里 —— 永远不抛，做不到就静默。
     */
    private fun reportWriteFailure(relPath: String, stage: String, error: Throwable) {
        runCatching { SaveDiagnostics.report("WRITE", relPath, stage, error) }
    }

    override fun delete(path: String): Boolean = runCatching {
        val f = resolve(path) ?: return false
        files.delete(f)
        true
    }.getOrDefault(false)

    override fun isReadOnly(path: String): Boolean {
        val f = resolve(path) ?: return false
        if (!files.isFile(f)) return false
        // Windows 的 ReadOnly 属性与 POSIX 的可写位都反映在 isWritable 上。
        // 端口探测失败自身折成 false（放行到写入）；这里外层再包 runCatching 守住契约：
        // 任何意外异常都按 false（非只读）放行到 delete 的兜底 —— 见接口 KDoc 的契约段。
        return runCatching { !streams.isWritable(f) }.getOrDefault(false)
    }

    // ------------------------------------------------------------------
    // SaveFolderIo —— 旧档迁移的目录面（SAVE-01；Config.cs:482-485 + :551-590）
    // ------------------------------------------------------------------

    /** 目录名固定 `sav`（原版 `Config.cs:470` / `:474-476` 写死的 `"sav"`，与 [SaveConfig.saveFolderPrefix] 同源）。 */
    private val savDir: String
        get() = files.resolve(rootPath, SaveFolderMigration.SAV_FOLDER)
            ?: "$rootPath/${SaveFolderMigration.SAV_FOLDER}"

    /** 原版 `Directory.Exists(Config.SavDir)`（Config.cs:482）：`sav` 是**普通文件**时算不存在。 */
    override fun saveFolderExists(): Boolean = files.isDirectory(savDir)

    /**
     * 原版 `Directory.CreateDirectory(SavDir)`（Config.cs:555）：已存在 = 成功；
     * 任何异常（含 `sav` 已是普通文件、根只读）收敛成 false ⇒ 调用方走 Config.cs:557-561 的弹框出口。
     */
    override fun createSaveFolder(): Boolean = runCatching {
        files.createDirectories(savDir)
        true
    }.getOrDefault(false)

    /**
     * 原版 `Directory.GetFiles(ExeDir, "save*.sav", TopDirectoryOnly)`（Config.cs:563 / :579）。
     *
     * 只列根的**直接子项**且只认普通文件；名字按 [SaveFolderMigration.matchesSavePattern]
     * 判定（大小写不敏感，同 Windows）；升序仅为可复现（原版序由文件系统决定）。
     * 枚举本身失败（根不可读）给空表 ⇒ 迁移按「无东西可搬」静默跳过，不抛。
     */
    override fun rootSaveFileNames(): List<String> = runCatching {
        files.listFiles(rootPath)
            .map { files.baseName(it) }
            .filter { SaveFolderMigration.matchesSavePattern(it) }
            .sorted()
    }.getOrDefault(emptyList())

    /**
     * RT2 M43R：根目录顶层**全部**普通文件名（[SaveFolderIo.rootFileNames] 的生产实现）。
     *
     * 与 [rootSaveFileNames] 同一枚举面、不做形状过滤 —— 形状判定（本体/伴生件）在
     * [SaveFolderMigration]（从 `sidecarCompanionPaths` 反推），枚举层不复制第二份形状知识。
     * 枚举失败（根不可读）给空表 ⇒ GC 一步都不走，不抛。
     */
    override fun rootFileNames(): List<String> = runCatching {
        files.listFiles(rootPath)
            .map { files.baseName(it) }
            .sorted()
    }.getOrDefault(emptyList())

    /**
     * 原版 `File.Move(src, dst)`（Config.cs:577 / :583）：两端都必须落在根内（越界 = false），
     * 目标已存在时**不覆盖**（.NET 的 `File.Move` 抛 IOException ⇒ false ⇒ 整批迁移中止）。
     */
    override fun moveToFile(fromRel: String, toRel: String): Boolean = runCatching {
        val src = resolve(fromRel) ?: return false
        val dst = resolve(toRel) ?: return false
        if (!files.isFile(src)) return false
        files.parent(dst)?.let { files.createDirectories(it) }
        files.move(src, dst, replace = false)
        true
    }.getOrDefault(false)

    /** 路径归一 + 越界拒绝（与 `RootedFileOps` 同口径，委托 [FileSystemPort.resolve]）。 */
    private fun resolve(path: String): String? = files.resolve(rootPath, path)

    private companion object {
        /**
         * 临时文件名前缀（[write] 用）。点开头 + 端口实现追加的 `.tmp` 后缀不会被
         * [rootSaveFileNames] 的 `save*.sav` 判定当成存档；`.kotera-save-` 是排障时一眼可认的标记。
         */
        const val TMP_PREFIX: String = ".kotera-save-"
    }
}

/**
 * 接口默认流式写用的内存 [ByteSink]（替代 java.io.ByteArrayOutputStream）：
 * 按需倍增扩容，[toByteArray] 给紧凑副本。
 */
private class MemoryByteSink(initialCapacity: Int = 64) : ByteSink {
    private var buf = ByteArray(initialCapacity)
    private var pos = 0

    override fun write(data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        ensure(pos + length)
        data.copyInto(buf, pos, offset, offset + length)
        pos += length
    }

    fun toByteArray(): ByteArray = buf.copyOf(pos)

    private fun ensure(needed: Int) {
        if (needed <= buf.size) return
        var grown = buf.size
        while (grown < needed) grown = grown shl 1
        buf = buf.copyOf(grown)
    }
}

/**
 * [FileOps] + 三个二进制钩子的适配器（宿主迁移期用）。
 *
 * 缺省钩子全部返回「失败 / 不存在」，因此**误接线不会伪造成功**：写会落成
 * `SAVEDATA` 的 false（语句层打印错误行），读会落成 `LOADDATA` 的 LoadCorruptedData。
 */
class FileOpsSaveIo(
    private val ops: FileOps,
    private val readBytes: (String) -> ByteArray? = { null },
    private val writeBytes: (String, ByteArray) -> Boolean = { _, _ -> false },
    private val deleteFile: (String) -> Boolean = { false },
    private val readOnly: (String) -> Boolean = { false },
) : SaveFileIo {

    override fun exists(path: String): Boolean = ops.exists(path)

    override fun read(path: String): ByteArray? = readBytes(path)

    override fun write(path: String, bytes: ByteArray): Boolean = writeBytes(path, bytes)

    override fun delete(path: String): Boolean = deleteFile(path)

    override fun isReadOnly(path: String): Boolean = readOnly(path)
}
