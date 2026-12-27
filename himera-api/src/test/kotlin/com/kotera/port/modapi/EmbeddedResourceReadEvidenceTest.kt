package com.kotera.port.modapi

import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.Test

/**
 * 判词 12/13 的取证装置（**只出读数，不立契约**）：DESIGN-ERBM-RESOURCES.md §0/§4 引用的每个数
 * 都必须能在 ``himera-api/build/evidence/embed-read-jdk.txt`` 里找到同名标签行，找不到就是没跑过。
 *
 * 为什么放 ``:himera-api`` 测试源集：本装置只测 JDK 读取形态（FileChannel pread / 每次开通道 /
 * 共享 ZipFile / 索引驻留字节 / zip 坏包行为），不需要 ``:core-vm`` 的生产类型；
 * 而 build.gradle.kts 里 ``:himera-api`` 对 ``:core-vm`` 是零依赖，放别处会逼出反向依赖。
 *
 * 三条读数口径（组长裁决原文拆句）：
 * 1. 内存：装载期一次性中央目录索引的每条目驻留字节，按重复构造后的净增堆实测；
 * 2. 并发：重叠比 =（各线程 busy 之和）/（span）。2.0 = 完全并行，1.0 = 第二线程几乎全程等锁；
 *    只报比值与 span/busy 原值，不换算成别的口径；
 * 3. 句柄：取件后同目录 ``.tmp → 正式名`` 的 ATOMIC_MOVE 必须成功（Windows 上残留句柄直接让它失败），
 *    连续 N 次「开通道→读→关」闭环后原容器必须可删，另附 direct BufferPool 前后差。
 *
 * 读数只支撑设计取舍，不构成契约断言；阈值形态由组长在收口判据里定。
 */
class EmbeddedResourceReadEvidenceTest {

    @Test
    fun `读数 双线程取件重叠比 共享FileChannel 每次开通道 ZipFile 与解包后读散装`() {
        val dir = Files.createTempDirectory("kotera-embed-read")
        try {
            val entryBytes = 256 * 1024
            val entryCount = READ_THREADS * READS_PER_THREAD
            val blob = dir.resolve("blob.bin")
            writeBlob(blob, entryBytes, entryCount)
            val zip = dir.resolve("blob.zip")
            writeZipFilled(zip, entryBytes, entryCount)

            val offsets = (0 until entryCount).map { MAGIC_LEN + HEADER_LEN + it.toLong() * entryBytes }
            val names = (0 until entryCount).map { "res/img/" + it + ".png" }
            val half = entryCount / READ_THREADS
            val shardA = (0 until half).toList()
            val shardB = (half until entryCount).toList()

            val single = serialRun(shardA + shardB) { shard, lat -> preadSharedChannel(blob, offsets, shard, lat) }
            val sharedCh = concurrentRun(shardA, shardB) { shard, lat -> preadSharedChannel(blob, offsets, shard, lat) }
            val perOpenCh = concurrentRun(shardA, shardB) { shard, lat ->
                preadChannelPerRead(blob, offsets, shard, lat)
            }
            ZipFile(zip.toFile()).use { shared ->
                concurrentRun(shardA, shardB) { shard, lat -> zipReadFromShared(shared, names, shard, lat) }
                    .let { recordShape("C 共享 ZipFile getInputStream（契约判死的形态）", it) }
            }
            concurrentRun(shardA, shardB) { shard, lat ->
                ZipFile(zip.toFile()).use { zf -> zipReadFromShared(zf, names, shard, lat) }
            }.let { recordShape("D 每读新开 ZipFile", it) }
            val outDir = dir.resolve("unzipped")
            Files.createDirectories(outDir)
            concurrentRun(shardA, shardB) { shard, lat ->
                ZipFile(zip.toFile()).use { zf -> zipReadFromShared(zf, names, shard, lat) }
                shard.forEach { i -> readFromDisk(outDir.resolve(names[i]), lat) }
            }.let { recordShape("E 解包到磁盘一次 之后读散装（组长禁的导入期全量解）", it) }

            record(
                "参数 READ_THREADS=" + READ_THREADS + " 每条目=" + entryBytes + " 字节 总条数=" +
                    entryCount + " 容器≈" + blob.toFile().length() / (1024 * 1024) + " MiB",
            )
            recordShape("A 共享 FileChannel + position pread（拟采用）", sharedCh)
            recordShape("B 每次取件新开 FileChannel pread", perOpenCh)
            recordShape("单线程基准（同序列不分片）", single)
            record("口径 重叠比2.0=完全并行 1.0=完全串行 span/busy 为毫秒原值 未换算")
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `读数 中央目录索引每条目驻留字节 三形态与 ZipEntry 表对照`() {
        val dir = Files.createTempDirectory("kotera-embed-mem")
        try {
            val nameLen = NAME_LEN
            val count = INDEX_ENTRIES
            val names = syntheticNames(count, nameLen)
            val sizes = LongArray(count) { 64L * 1024 }
            val offsets = LongArray(count) { it.toLong() * (64 * 1024) }

            record("索引条目数=" + count + " 条目名长度=" + nameLen + "（宿主 image 目录名长分布的中位档，见 DESIGN §4 注）")
            recordHeap("形态1 平行数组 names+offsets+sizes+crcs（拟采用）", count) {
                Triple(syntheticNames(count, nameLen), Pair(sizes.copyOf(), offsets.copyOf()), IntArray(count) { it })
            }
            recordHeap("形态2 HashMap 名字到定长记录", count) {
                HashMap<String, IntArray>().apply {
                    syntheticNames(count, nameLen).forEachIndexed { i, s -> put(s, intArrayOf(i)) }
                }
            }
            recordHeap("形态3 TreeMap 名字到定长记录（保序）", count) {
                java.util.TreeMap<String, IntArray>().apply {
                    syntheticNames(count, nameLen).forEachIndexed { i, s -> put(s, intArrayOf(i)) }
                }
            }

            val zipCount = INDEX_ENTRIES / 10
            val zip = dir.resolve("many.zip")
            writeZipNames(zip, names.take(zipCount), 1024)
            ZipFile(zip.toFile()).use { zf ->
                recordHeap("对照 ZipAssetTree 形态 Map 名字到 ZipEntry（" + zipCount + " 条）", zipCount) {
                    val map = HashMap<String, ZipEntry?>()
                    syntheticNames(zipCount, nameLen).forEach { s -> map[s] = zf.getEntry(s) ?: error("夹具缺条目") }
                    map
                }
            }
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `读数 zip 装置在截断包与坏字节包上的行为`() {
        val dir = Files.createTempDirectory("kotera-embed-bad")
        try {
            val good = dir.resolve("good.zip")
            writeZipFilled(good, 64 * 1024, 32)
            val raw = Files.readAllBytes(good)
            listOf(
                "中央目录中部" to (raw.size * 95 / 100),
                "数据区中部" to (raw.size * 60 / 100),
            ).forEach { (label, cut) ->
                val part = dir.resolve("cut-" + cut + ".zip")
                Files.write(part, raw.copyOf(cut))
                val listing = runCatching { ZipFile(part.toFile()).use { z -> z.entries().asSequence().count() } }
                val one = runCatching {
                    ZipFile(part.toFile()).use { z ->
                        val entry = z.getEntry("res/img/0.png") ?: error("缺条目")
                        z.getInputStream(entry).readBytes().size
                    }
                }
                record(
                    "ZipFile 截断到 " + label + "（" + cut + "/" + raw.size + " 字节）：整档列举 " +
                        outcome(listing) + "；单条目取 " + outcome(one),
                )
            }
            val flipped = raw.copyOf()
            flipped[(raw.size * 60 / 100)] = (flipped[raw.size * 60 / 100].toInt() xor FLIP_MASK).toByte()
            val crcBad = dir.resolve("crc-bad.zip")
            Files.write(crcBad, flipped)
            val read = runCatching {
                ZipFile(crcBad.toFile()).use { z ->
                    val entry = z.getEntry("res/img/0.png") ?: error("缺条目")
                    z.getInputStream(entry).readBytes().size
                }
            }
            record("ZipFile 数据区一字节被改（CRC 失效）：" + outcome(read))
            record("对照锚 ErbModuleContainer 现口径 尾部摘要不符整包拒 ErbModuleContainer.kt:129-134 记录区之后多余字节整包拒 :176")
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `读数 取件后同目录原子改名与连续开关闭环后容器可删`() {
        val dir = Files.createTempDirectory("kotera-embed-handle")
        try {
            val entryBytes = 64 * 1024
            val count = 512
            val blob = dir.resolve("blob.bin")
            writeBlob(blob, entryBytes, count)
            val offsets = (0 until count).map { MAGIC_LEN + HEADER_LEN + it.toLong() * entryBytes }

            var renameOk = 0
            var firstRenameFailure = "无"
            repeat(count) { i ->
                val tmp = dir.resolve("out-" + i + ".bin.tmp")
                val out = dir.resolve("out-" + i + ".bin")
                val buf = ByteBuffer.allocate(entryBytes)
                FileChannel.open(blob, StandardOpenOption.READ).use { ch -> drain(ch, buf, offsets[i]) }
                Files.write(tmp, buf.array().copyOf(buf.position()))
                val moved = runCatching { Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE) }
                if (moved.isSuccess) {
                    renameOk++
                } else if (firstRenameFailure == "无") {
                    firstRenameFailure = moved.exceptionOrNull().toString().take(120)
                }
            }
            record(
                "取件后同目录 .tmp→正式名 ATOMIC_MOVE：" + renameOk + "/" + count +
                    " 成功（首个失败：" + firstRenameFailure + "）",
            )

            var loops = 0
            var busyMs = 0L
            val buf = ByteBuffer.allocate(entryBytes)
            val t0 = System.nanoTime()
            while (loops < HANDLE_LOOP_TRIES) {
                FileChannel.open(blob, StandardOpenOption.READ).use { ch ->
                    buf.clear()
                    drain(ch, buf, offsets[loops % count])
                }
                loops++
                busyMs = (System.nanoTime() - t0) / 1_000_000
            }
            val deleted = runCatching { Files.delete(blob) }
            record(
                "连续开关闭环取件 " + loops + " 次（合计 " + busyMs + " ms）后删原容器：" +
                    outcome(deleted) + "（这条是句柄不累积的可判真假证据）",
            )
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `读数 单条取件成本与容器摘要校验吞吐`() {
        val dir = Files.createTempDirectory("kotera-embed-cost")
        try {
            val entryBytes = 64 * 1024
            val count = 2_048
            val blob = dir.resolve("blob.bin")
            writeBlob(blob, entryBytes, count)
            val offsets = (0 until count).map { MAGIC_LEN + HEADER_LEN + it.toLong() * entryBytes }
            val whole = Files.readAllBytes(blob)

            val digest = MessageDigest.getInstance("SHA-256")
            val t0 = System.nanoTime()
            repeat(SHA_ROUNDS) { digest.update(whole) }
            val shaMs = ((System.nanoTime() - t0) / 1_000_000) / SHA_ROUNDS
            val mib = whole.size.toDouble() / (1024 * 1024)
            record(
                "SHA-256 全容器一遍 " + mib + " MiB：" + shaMs + " ms（≈" +
                    (mib * 1000 / shaMs.coerceAtLeast(1)) + " MiB/s）",
            )

            val shared = ArrayList<Long>()
            FileChannel.open(blob, StandardOpenOption.READ).use { ch ->
                val buf = ByteBuffer.allocate(entryBytes)
                repeat(COST_TRIES) { i ->
                    buf.clear()
                    val t = System.nanoTime()
                    drain(ch, buf, offsets[i % count])
                    shared.add((System.nanoTime() - t) / 1_000)
                }
            }
            record("共享通道 pread 单条 " + entryBytes / 1024 + " KiB：" + stats(shared))

            val perOpen = ArrayList<Long>()
            val buf2 = ByteBuffer.allocate(entryBytes)
            repeat(COST_TRIES) { i ->
                buf2.clear()
                val t = System.nanoTime()
                FileChannel.open(blob, StandardOpenOption.READ).use { ch -> drain(ch, buf2, offsets[i % count]) }
                perOpen.add((System.nanoTime() - t) / 1_000)
            }
            record("每读新开通道 单条 " + entryBytes / 1024 + " KiB：" + stats(perOpen))
        } finally {
            deleteTree(dir)
        }
    }

    // ================================================================ 读取装置

    private fun preadSharedChannel(blob: Path, offsets: List<Long>, shard: List<Int>, lat: ArrayList<Long>) {
        FileChannel.open(blob, StandardOpenOption.READ).use { ch ->
            val buf = ByteBuffer.allocate(256 * 1024)
            shard.forEach { i ->
                buf.clear()
                val t = System.nanoTime()
                drain(ch, buf, offsets[i])
                checksum(buf.array(), buf.position())
                lat.add((System.nanoTime() - t) / 1_000)
            }
        }
    }

    private fun preadChannelPerRead(blob: Path, offsets: List<Long>, shard: List<Int>, lat: ArrayList<Long>) {
        val buf = ByteBuffer.allocate(256 * 1024)
        shard.forEach { i ->
            buf.clear()
            val t = System.nanoTime()
            FileChannel.open(blob, StandardOpenOption.READ).use { ch -> drain(ch, buf, offsets[i]) }
            checksum(buf.array(), buf.position())
            lat.add((System.nanoTime() - t) / 1_000)
        }
    }

    private fun zipReadFromShared(zf: ZipFile, names: List<String>, shard: List<Int>, lat: ArrayList<Long>) {
        shard.forEach { i ->
            val t = System.nanoTime()
            val entry = zf.getEntry(names[i]) ?: error("缺条目")
            val bytes = zf.getInputStream(entry).use { it.readBytes() }
            checksum(bytes, bytes.size)
            lat.add((System.nanoTime() - t) / 1_000)
        }
    }

    private fun readFromDisk(file: Path, lat: ArrayList<Long>) {
        val t = System.nanoTime()
        val bytes = Files.readAllBytes(file)
        checksum(bytes, bytes.size)
        lat.add((System.nanoTime() - t) / 1_000)
    }

    private fun drain(ch: FileChannel, buf: ByteBuffer, at: Long) {
        while (buf.hasRemaining()) {
            val n = ch.read(buf, at + buf.position())
            if (n <= 0) break
        }
    }

    // ================================================================ 样件生成

    private fun writeBlob(path: Path, entryBytes: Int, count: Int) {
        val chunk = ByteArray(entryBytes)
        Files.newOutputStream(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
            .buffered().use { out ->
            out.write(MAGIC_BYTES)
            out.write(shortLE(1))
            out.write(shortLE(FLAG_ALLOW_SUPER_CALLS))
            repeat(count) { out.write(chunk) }
        }
    }

    private fun writeZipFilled(path: Path, entryBytes: Int, count: Int) {
        writeZipNames(path, (0 until count).map { "res/img/" + it + ".png" }, entryBytes)
    }

    private fun writeZipNames(path: Path, names: List<String>, entryBytes: Int) {
        val chunk = ByteArray(entryBytes)
        Files.newOutputStream(path).buffered().use { fos ->
            ZipOutputStream(fos).use { z ->
                names.forEach { name ->
                    val entry = ZipEntry(name)
                    val crc = CRC32()
                    crc.update(chunk)
                    entry.size = entryBytes.toLong()
                    entry.compressedSize = entryBytes.toLong()
                    entry.crc = crc.value
                    entry.method = ZipEntry.STORED
                    z.putNextEntry(entry)
                    z.write(chunk)
                    z.closeEntry()
                }
            }
        }
    }

    private fun syntheticNames(count: Int, len: Int): List<String> {
        val prefix = "era/mod/res/img_"
        val suffix = ".png"
        val width = (len - prefix.length - suffix.length).coerceAtLeast(1)
        return (0 until count).map { prefix + it.toString().padStart(width, PAD_CHAR) + suffix }
    }

    private fun shortLE(value: Int): ByteArray =
        byteArrayOf((value and MASK_BYTE).toByte(), ((value shr SHORT_SHIFT) and MASK_BYTE).toByte())

    // ================================================================ 并发与读数

    private class Shape(
        val spanMs: Long,
        val busySumMs: Long,
        val meanUs: Long,
        val p95Us: Long,
        val poolKbDelta: Double,
    )

    private fun concurrentRun(vararg shards: List<Int>, reader: (List<Int>, ArrayList<Long>) -> Unit): Shape {
        val latencies = shards.map { ArrayList<Long>(it.size) }
        val busyNs = LongArray(shards.size)
        val ready = CountDownLatch(shards.size)
        val go = CountDownLatch(1)
        val poolBefore = directPoolBytes()
        val threads = shards.mapIndexed { index, shard ->
            Thread {
                ready.countDown()
                go.await()
                val t = System.nanoTime()
                reader(shard, latencies[index])
                busyNs[index] = System.nanoTime() - t
            }.apply { isDaemon = true }
        }
        threads.forEach { it.start() }
        ready.await()
        val begin = System.nanoTime()
        go.countDown()
        threads.forEach { it.join() }
        val spanMs = (System.nanoTime() - begin) / 1_000_000
        val all = ArrayList<Long>()
        latencies.forEach { all.addAll(it) }
        return Shape(
            spanMs,
            busyNs.sum() / 1_000_000,
            meanUs(all),
            p95Us(all),
            (directPoolBytes() - poolBefore) / 1024.0,
        )
    }

    private fun serialRun(shard: List<Int>, reader: (List<Int>, ArrayList<Long>) -> Unit): Shape {
        val lat = ArrayList<Long>(shard.size)
        val begin = System.nanoTime()
        reader(shard, lat)
        val spanMs = (System.nanoTime() - begin) / 1_000_000
        return Shape(spanMs, spanMs, meanUs(lat), p95Us(lat), 0.0)
    }

    private fun meanUs(all: List<Long>): Long = if (all.isEmpty()) 0L else all.fold(0L) { acc, v -> acc + v } / all.size

    private fun p95Us(all: List<Long>): Long {
        if (all.isEmpty()) return 0L
        return percentile(all, 95)
    }

    private fun stats(all: List<Long>): String =
        all.size.toString() + " 次 mean=" + meanUs(all) + " µs p50=" + percentile(all, 50) +
            " µs p95=" + percentile(all, 95) + " µs"

    private fun percentile(all: List<Long>, percent: Int): Long {
        if (all.isEmpty()) {
            return 0L
        }
        val sorted = all.sorted()
        return sorted[(sorted.size * percent / 100).coerceAtMost(sorted.size - 1)]
    }

    private fun recordHeap(label: String, entries: Int, allocate: () -> Any) {
        val per = retainedPerCopy(HEAP_COPIES, allocate)
        record(
            pad(label) + " 每条目≈" + (per.toDouble() / entries) + " 字节（" + HEAP_COPIES +
                " 副本净增堆 " + (per.toDouble() / (1024 * 1024)) + " MiB）",
        )
    }

    private fun retainedPerCopy(copies: Int, allocate: () -> Any): Long {
        val hold = allocate()
        if (hold.toString().isEmpty()) {
            println("sink")
        }
        val before = heapUsed()
        val list = ArrayList<Any>(copies)
        repeat(copies) { list.add(allocate()) }
        val after = heapUsed()
        val net = (after - before).coerceAtLeast(0L)
        list.clear()
        return net / copies
    }

    private fun heapUsed(): Long {
        repeat(HEAP_GC_ROUNDS) {
            System.gc()
            Thread.sleep(HEAP_SLEEP_MS)
        }
        val runtime = Runtime.getRuntime()
        return runtime.totalMemory() - runtime.freeMemory()
    }

    private fun recordShape(label: String, s: Shape) {
        val ratio = if (s.spanMs <= 0L) 0.0 else s.busySumMs.toDouble() / s.spanMs
        record(
            pad(label) + " span=" + s.spanMs + "ms busySum=" + s.busySumMs + "ms 重叠比=" + ratio +
                "× mean=" + s.meanUs + "µs p95=" + s.p95Us + "µs direct池差=" + s.poolKbDelta.toInt() + "KB",
        )
    }

    private fun pad(label: String): String = label + " ".repeat((LABEL_WIDTH - label.length).coerceAtLeast(1))

    private fun outcome(result: Result<*>): String {
        val value = result.getOrNull()
        if (value != null) return "成功(" + value + ")"
        val error = result.exceptionOrNull()
        return (error?.javaClass?.simpleName ?: "Unknown") + ": " + (error?.message?.take(MESSAGE_TAKE) ?: "无message")
    }

    private fun directPoolBytes(): Long =
        ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java)
            .filter { it.name.startsWith("direct") }
            .fold(0L) { acc, pool -> acc + pool.memoryUsed }

    private fun checksum(bytes: ByteArray, len: Int): Int {
        var h = FNV_OFFSET
        val limit = len.coerceAtMost(bytes.size)
        for (i in 0 until limit) {
            h = h xor bytes[i].toInt()
            h *= FNV_PRIME
        }
        return h
    }

    private fun deleteTree(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.toList().sortedBy { it.nameCount }.reversed().forEach { path ->
                runCatching { Files.deleteIfExists(path) }
            }
        }
    }

    private fun record(line: String) {
        val path = evidence()
        Files.createDirectories(path.parent)
        Files.write(
            path,
            (line + System.lineSeparator()).toByteArray(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
        println(line)
    }

    private fun evidence(): Path = Path.of("build", "evidence", "embed-read-jdk.txt").toAbsolutePath()

    private companion object {
        const val MAGIC_LEN = 5
        const val HEADER_LEN = 4
        const val SHORT_SHIFT = 8
        const val MASK_BYTE = 0xFF
        const val FLIP_MASK = 0xFF
        const val FNV_OFFSET = 0x811C9DC5.toInt()
        const val FNV_PRIME = 0x01000193
        const val NAME_LEN = 40
        const val INDEX_ENTRIES = 20_000
        const val READ_THREADS = 2
        const val READS_PER_THREAD = 64
        const val HANDLE_LOOP_TRIES = 20_000
        const val HEAP_COPIES = 8
        const val HEAP_GC_ROUNDS = 3
        const val HEAP_SLEEP_MS = 60L
        const val COST_TRIES = 2_000
        const val SHA_ROUNDS = 4
        const val LABEL_WIDTH = 58
        const val MESSAGE_TAKE = 90
        const val PAD_CHAR = 'z'
        val MAGIC_BYTES = "ERTM1".toByteArray(StandardCharsets.US_ASCII)
        const val FLAG_ALLOW_SUPER_CALLS = 1
    }
}
