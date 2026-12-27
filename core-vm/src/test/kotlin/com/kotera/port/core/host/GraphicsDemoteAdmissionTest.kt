package com.kotera.port.core.host

import com.kotera.port.core.image.PngDecoder
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「压 PNG 降级」的**堆准入**与编码器瞬时占用（2026-12-02 OOM 波，图形状态机层）。
 *
 * ## 这条 lane 治的残余
 *
 * 真机报告（app 0.2.487 / versionCode 31 / 构建 `ba5671b`，HONOR LGN-NX1，Android 16，
 * 512 MiB 档）里，读档路径上的两条栈帧都落在**降级编码**里：
 *
 * - ERB 栈段 java 段：`GraphicsPool.evictWithinHeapHeadroom:2118` →
 *   `evictDeferredPixelsWithinBudget:2049` → `demotePixelsToPng:857` →
 *   `toSavePng:1431` → `ByteArrayOutputStream.write:156` → `ensureCapacity:95` →
 *   `grow:120` → `Arrays.copyOf:4275`；
 * - 冻结哨兵抓到的脚本线程栈：`GraphicsPool.get:1924` →
 *   `evictWithinHeapHeadroom:2129` → `demotePixelsToPng:857` →
 *   `toSavePng:1436` → `ByteArrayOutputStream.toByteArray:211` → `Arrays.copyOf:4275`。
 *
 * 两条栈帧说的是同一件事：**「为了省堆而压 PNG」这一笔，自己要在 Java 堆里落一份编码产物。**
 * 报告现场堆已用 511/512 MiB、GC 后只剩 201 824 B（ART 的 `<1% of heap free after GC`
 * 放弃线），UI 主线程正是在这段时间里连 24 字节都拿不到而崩的。
 *
 * ## 钉的四件事
 *
 * 1. **准入算式**：额度扣不掉工作集 ⇒ 一张都不许发起 PNG（`maxEncodedBytes == 0`）；
 * 2. **准入拒绝 ⇒ PNG 一次分配都不做，改搬 native**（2026-12-08 修订）：像素离开 Java 堆、
 *    张数与逐字节内容都不变，只是住所从「堆里的 PNG」换成 direct buffer
 *    （[OffHeapPixels]）。旧契约是「额度不足就不降级、像素留在堆里」—— 那一条在映姫
 *    差し替え包的真机现场（514 张 / 149 MiB / 每语句预算 0）等于「一张也退不了」，
 *    于是堆一路贴到 511/512 交给第三档去摘名字，正是本次要根治的形状；
 * 3. **编码产物上限**：额度够开工但装不下产物 ⇒ 这一张同样改搬 native，不留半开资源；
 * 4. **PNG 字节不变**：新编码器（自有 sink、单次精确分配）与旧写法（两块 BAOS + 两次
 *    整幅拷贝）**逐字节相同** —— GSAVE 落盘字节与降级载荷字节两条契约不受影响。
 *
 * ## 反向证明
 *
 * 把 [GraphicsBuffer.demotePixelsToNative] 拿掉（额度不足时退回旧的「什么都不做」）后
 * [额度不足时搬 native 而不是留在堆里] 与 [池级逐出走准入_额度不足时改搬 native] 两例红；
 * 把新编码器换回旧写法则 [PNG 字节与旧写法逐字相同] 红。
 */
class GraphicsDemoteAdmissionTest {

    private val side = 64
    private val sheetPixels = side * side.toLong()
    private val sheetBytes = sheetPixels * 4L

    /** 一张「画过的」合成缓冲（降级档的候选，无可重解源）。 */
    private fun paintedCanvas(pool: GraphicsPool, id: Int): GraphicsBuffer {
        val buffer = pool.get(id)
        buffer.create(side, side)
        buffer.fillRect(0, 0, side, side, 0xFF336699.toInt(), false)
        return buffer
    }

    // ------------------------------------------------------------------
    // ① 准入算式
    // ------------------------------------------------------------------

    /**
     * 额度算式：扣不掉工作集 ⇒ 0（一张都不许发起）；扣得掉 ⇒ 余下三分之一当产物上限
     * （产物峰值最多物化三份：倍增扩容的容量 `C < 2×成品` + 最后一次精确分配的那一份）。
     */
    @Test
    fun `准入额度扣不掉工作集时一张都不许发起`() {
        val rowBytes = 1L + side * 4L
        val working = DemoteAdmission.DEFLATE_OUTPUT_BUFFER_BYTES + rowBytes +
            DemoteAdmission.PNG_CONTAINER_BYTES

        assertEquals(
            0L,
            DemoteAdmission(spendableBytes = working).maxEncodedBytes(rowBytes),
            "额度恰好等于工作集 ⇒ 产物一分钱都放不下 ⇒ 不许发起",
        )
        assertEquals(
            0L,
            DemoteAdmission(spendableBytes = working - 1L).maxEncodedBytes(rowBytes),
            "额度比工作集还少 ⇒ 不许发起",
        )
        val allowed = DemoteAdmission(spendableBytes = working + 1000L).maxEncodedBytes(rowBytes)
        assertEquals(
            1000L / DemoteAdmission.MATERIALIZATIONS,
            allowed,
            "额度够 ⇒ 产物上限 = 余量的三分之一（峰值物化三份）",
        )
    }

    /** 工作集随行宽走：8192 宽的工作表一行就是 32 768 B，额度判据必须跟着变。 */
    @Test
    fun `工作集随行宽变化_宽表的准入比窄表更紧`() {
        val narrow = DemoteAdmission(spendableBytes = 64L * 1024L)
        val wide = DemoteAdmission(spendableBytes = 64L * 1024L)
        assertTrue(
            wide.maxEncodedBytes(rowBytes = 1L + 8192L * 4L) < narrow.maxEncodedBytes(rowBytes = 1L + 64L * 4L),
            "同样的额度下，行宽大的表能拿到的产物上限必须更小",
        )
    }

    // ------------------------------------------------------------------
    // ② 准入拒绝 ⇒ PNG 一次分配都不做，改搬 native
    // ------------------------------------------------------------------

    /**
     * 准入拒绝时**PNG 一次分配都不做**：这一张不进「堆里挂 PNG」那条降级态，而是把像素整幅
     * 搬进 direct buffer —— 像素与驻留读数逐字不变、张数不变，只是住所出了 Java 堆。
     *
     * 这一条是本 lane 的核心反证：旧写法在死线附近仍会发起编码（真机栈帧 `toSavePng:1431`
     * / `:1436` 正落在那两处），那笔分配比它省下的更致命；而 2026-12-08 之前「额度不足 ⇒
     * 什么都不做」同样致命 —— 像素留在堆里，第三档只能摘名字，摘掉一个名字就是整批重算。
     */
    @Test
    fun `额度不足时搬 native 而不是留在堆里`() {
        val pool = GraphicsPool()
        val canvas = paintedCanvas(pool, 1)
        val residentBefore = pool.residentBytes()
        assertEquals(sheetBytes, residentBefore, "前置：一张画布驻留")

        val freed = canvas.demotePixelsToPng(admission = DemoteAdmission(spendableBytes = 0L))

        assertEquals(sheetPixels, freed, "额度不足 ⇒ 改搬 native，省下的像素条数照记")
        assertTrue(canvas.isPixelsDemoted, "必须进降级态（像素不在 Java 堆里）")
        assertEquals(0L, canvas.pixelBytes, "像素阵列已让位")
        assertEquals(0L, canvas.retainedBytes, "native 载荷不进 Java 堆账本")
        assertEquals(sheetBytes, canvas.nativePixelBytes, "native 单列读数 = 整幅字节")
        assertEquals(0L, pool.residentBytes(), "池级 Java 驻留清零")
        assertTrue(canvas.isCreated, "不许把 isCreated 打掉")
        // 像素逐字节不变（首读透明晋升）
        for (v in canvas.pixels) assertEquals(0xFF336699.toInt(), v, "像素逐字节相同")
    }

    /** 准入放开时降级照旧走（准入是闸，不是把降级功能关掉）。 */
    @Test
    fun `准入放开时降级照旧_像素逐字节复原`() {
        val pool = GraphicsPool()
        val canvas = paintedCanvas(pool, 2)

        val freed = canvas.demotePixelsToPng(admission = DemoteAdmission.unlimited())

        assertEquals(sheetPixels, freed, "降级按像素条数计")
        assertTrue(canvas.isPixelsDemoted, "必须处在降级态")
        assertEquals(0L, canvas.pixelBytes, "降级后像素阵列已让位")
        assertTrue(canvas.retainedBytes > 0L, "堆内回落载荷按真实字节入账")
        val px = canvas.pixels
        assertEquals(side * side, px.size)
        for (v in px) assertEquals(0xFF336699.toInt(), v, "降级再晋升必须逐字节相同")
    }

    // ------------------------------------------------------------------
    // ③ 产物上限之内才放行
    // ------------------------------------------------------------------

    /**
     * 额度够开工但装不下产物 ⇒ PNG 这一路放弃，**不留半开资源**，改搬 native 收场。
     *
     * 额度给到「刚够工作集 + 一点点」：编码器会开工，但产物必然超限 ⇒ 必须干净地退到
     * native（像素逐字节不变、Java 驻留归 0），而不是把半张 PNG 挂上去。
     */
    @Test
    fun `产物上限之内才放行_装不下就放弃且不留半开资源`() {
        val pool = GraphicsPool()
        val canvas = paintedCanvas(pool, 3)
        val rowBytes = 1L + side * 4L
        val working = DemoteAdmission.DEFLATE_OUTPUT_BUFFER_BYTES + rowBytes +
            DemoteAdmission.PNG_CONTAINER_BYTES
        // 额度 = 工作集 + 100 ⇒ 产物上限 33 B（100 / 3），装不下任何一张 64×64 的 PNG ⇒ 必须放弃
        val admission = DemoteAdmission(spendableBytes = working + 100L)
        assertTrue(admission.maxEncodedBytes(rowBytes) < 64L, "前置：产物上限小到装不下")

        val freed = canvas.demotePixelsToPng(admission = admission)

        assertEquals(sheetPixels, freed, "PNG 装不下 ⇒ 改搬 native")
        assertEquals(0L, canvas.retainedBytes, "没有半张 PNG 挂在堆里")
        assertEquals(sheetBytes, canvas.nativePixelBytes, "整幅搬进 native")
        assertEquals(0L, pool.residentBytes(), "池级 Java 驻留清零")
        for (v in canvas.pixels) assertEquals(0xFF336699.toInt(), v, "像素逐字节相同")
    }

    /**
     * 池级逐出走准入：额度不足时**整趟一样降级**（只是每条改走 native），
     * 额度放开时照旧走 PNG（`retainedBytes > 0`）。
     */
    @Test
    fun `池级逐出走准入_额度不足时改搬 native`() {
        val pool = GraphicsPool()
        val canvases = (0 until 4).map { paintedCanvas(pool, 10 + it) }
        val resident = pool.residentBytes()
        assertEquals(sheetBytes * 4, resident, "四张都驻留")

        pool.evictDeferredPixelsWithinBudget(0L, admission = DemoteAdmission(spendableBytes = 0L))
        assertTrue(canvases.all { it.isPixelsDemoted }, "额度不足 ⇒ 照旧降级（改搬 native）")
        assertEquals(0L, pool.residentBytes(), "池级 Java 驻留清零")
        assertTrue(canvases.all { it.nativePixelBytes == sheetBytes }, "整幅都在 native")

        // 反向：额度放开 ⇒ 走 PNG 那条（载荷按真实字节入账），一张都不进 native
        val pngPool = GraphicsPool()
        val pngCanvases = (0 until 4).map { paintedCanvas(pngPool, 20 + it) }
        pngPool.evictDeferredPixelsWithinBudget(0L, admission = DemoteAdmission.unlimited())
        assertTrue(pngCanvases.all { it.isPixelsDemoted }, "额度放开 ⇒ 整趟照旧降级")
        assertTrue(pngCanvases.all { it.retainedBytes > 0L }, "PNG 优先：载荷仍按字节进 Java 账本")
        assertTrue(pngCanvases.all { it.nativePixelBytes == 0L }, "PNG 落得下就不占 native")
    }

    // ------------------------------------------------------------------
    // ④ PNG 字节不变
    // ------------------------------------------------------------------

    /**
     * 新编码器与**旧写法**逐字节相同。
     *
     * 旧写法 = 两块 [ByteArrayOutputStream] + 两次整幅拷贝（`idat.toByteArray()` 与
     * `out.toByteArray()`）；新写法 = 一块自有 sink + 一次精确分配。字节必须一模一样 ——
     * GSAVE 落盘字节（`GsavePngTest`）与降级载荷字节（`PngPayloadStoreTest`）都靠这条。
     */
    @Test
    fun `PNG 字节与旧写法逐字相同`() {
        val pool = GraphicsPool()
        val buffer = pool.get(21)
        buffer.create(7, 5)
        buffer.fillRect(0, 0, 7, 5, 0xFF112233.toInt(), false)
        buffer.setPixel(2, 3, 0x80ABCDEF.toInt())
        buffer.setPixel(6, 4, 0x00000000.toInt())

        val actual = buffer.toSavePng()
        val expected = legacyToSavePng(buffer)

        assertTrue(
            expected.contentEquals(actual),
            "新编码器的字节必须与旧写法逐字相同（长度 ${actual.size} vs ${expected.size}）",
        )
        // 顺带钉住结构：三块 + IHDR 字段（`GsavePngTest` 另有一份）
        assertEquals(7, intAtBe(actual, 16), "IHDR 宽")
        assertEquals(5, intAtBe(actual, 20), "IHDR 高")
        assertEquals(8, actual[24].toInt() and 0xFF, "位深 8")
        assertEquals(6, actual[25].toInt() and 0xFF, "色型 6（RGBA）")
        // 解码侧仍能逐字节解回（PngDecoder 支持单块 IDAT）
        val decoded = PngDecoder.decode(actual)
        assertEquals(7, decoded.width)
        assertEquals(5, decoded.height)
        assertTrue(buffer.pixels.contentEquals(decoded.pixels), "PNG 往返像素逐字节相同")
    }

    // ------------------------------------------------------------------
    // ⑤ 紧急档的墙钟上限
    // ------------------------------------------------------------------

    /**
     * 紧急档**单发不完、逐发推进**：一次 [GraphicsPool.evictWithinHeapHeadroom] 不许把
     * 整张表降级完，但重复调用最终能降完。
     *
     * 这一条钉的是 2026-12-02 真机报告里那条「脚本线程距今 = 26 001 ms」的形状 ——
     * 单条 G 语句独占 VM 线程数十秒，玩家侧读成「读档时剧本读不到」。
     *
     * 形状取法：内容**不可压缩**（伪随机像素 ⇒ deflate 慢 ⇒ 编码墙钟才是瓶颈），
     * 载荷走 mmap 通道（降级后池级驻留归零 ⇒ 「降完没有」这个判据是干净的）。
     */
    @Test
    fun `紧急档单发不完_逐发推进最终能降完`() {
        val pool = GraphicsPool()
        val big = 256
        val count = 128
        val canvases = (0 until count).map { idx -> noisyCanvas(pool, 200 + idx, big, idx + 1) }
        val resident = pool.residentBytes()
        assertEquals(count.toLong() * big * big * 4L, resident, "$count 张 $big×$big 都驻留")

        val dir = Files.createTempDirectory("kotera-gfx-emergency-cap")
        val store = MappedPngPayloadStore(dir, maxLiveMappings = count + 8)
        try {
            // 非像素占用越过安全线 ⇒ 余量预算归零 ⇒ 走紧急档（堆余量比像素预算更紧）
            val max = 1_000_000_000L
            val nonPixel = max / 100L * GraphicsBuffer.HEAP_SAFETY_PERCENT + 64L * 1024L
            pool.evictWithinHeapHeadroom(
                usedHeapBytes = resident + nonPixel,
                maxMemoryBytes = max,
                payloadStore = store,
                admission = DemoteAdmission.unlimited(),
            )
            assertTrue(
                pool.residentBytes() > 0L,
                "单发不许把整张表降级完（紧急档有墙钟帽：${GraphicsPool.EMERGENCY_DEMOTE_PASS_BUDGET_NS} ns）",
            )

            // 逐发推进：剩下的额度交给后续语句的检查点，最终能退到零
            var pass = 0
            while (pool.residentBytes() > 0L && pass++ < 64) {
                val before = pool.residentBytes()
                pool.evictWithinHeapHeadroom(
                    usedHeapBytes = pool.residentBytes() + nonPixel,
                    maxMemoryBytes = max,
                    payloadStore = store,
                    admission = DemoteAdmission.unlimited(),
                )
                // 出堆在后台车道（2026-12-06「锁内写盘」根修）：等这一发落地再判「有没有再降」。
                assertTrue(store.awaitIdle(5_000L), "出堆任务必须在超时内跑完")
                if (pool.residentBytes() == before) break
            }
            assertEquals(0L, pool.residentBytes(), "逐发推进后紧急档最终能退到零")
            assertTrue(canvases.all { it.isPixelsDemoted }, "全部落在降级态")
        } finally {
            store.close()
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    /**
     * 一张**内容不可压缩**的画布（伪随机像素）。
     *
     * 直接写像素阵列（不走画写 API）：本用例要的是「deflate 慢」这个形状，逐格调
     * `setPixel` 要付百万次函数调用。缓冲无文件源，写代数不影响本用例的判据。
     */
    private fun noisyCanvas(pool: GraphicsPool, id: Int, side: Int, seed: Int): GraphicsBuffer {
        val buffer = pool.get(id)
        buffer.create(side, side)
        val px = buffer.pixels
        var s = seed * 2654435761L + 1L
        for (i in px.indices) {
            s = s * 6364136223846793005L + 1442695040888963407L
            px[i] = (s shr 32).toInt()
        }
        return buffer
    }

    // ------------------------------------------------------------------
    // 旧写法的参考实现（只在测试里存在，用来钉「字节不变」）
    // ------------------------------------------------------------------

    /**
     * 旧版编码器（2026-12-02 之前的写法）的**逐字复刻**：两块 [ByteArrayOutputStream]
     * + 两次整幅拷贝。
     *
     * 只作对照用：断言新编码器的字节与它完全相同，从而「字节不变」这条契约有据。
     */
    private fun legacyToSavePng(buffer: GraphicsBuffer): ByteArray {
        val width = buffer.width
        val height = buffer.height
        val out = ByteArrayOutputStream(1 shl 16)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArray(13)
        putIntBe(ihdr, 0, width)
        putIntBe(ihdr, 4, height)
        ihdr[8] = 8
        ihdr[9] = 6
        legacyWriteChunk(out, "IHDR", ihdr)
        val idat = ByteArrayOutputStream(1 shl 16)
        val deflater = Deflater()
        try {
            val row = ByteArray(1 + width * 4)
            val buf = ByteArray(1 shl 16)
            val px = buffer.pixels
            for (y in 0 until height) {
                legacyFillRow(row, px, y, width)
                deflater.setInput(row)
                legacyPump(deflater, idat, buf) { deflater.needsInput() }
            }
            deflater.finish()
            legacyPump(deflater, idat, buf) { deflater.finished() }
        } finally {
            deflater.end()
        }
        legacyWriteChunk(out, "IDAT", idat.toByteArray())
        legacyWriteChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    /** 旧写法逐行铺像素（首字节是 filter 标记）。 */
    private fun legacyFillRow(row: ByteArray, px: IntArray, y: Int, width: Int) {
        row[0] = 0
        var p = 1
        val base = y * width
        for (x in 0 until width) {
            val v = px[base + x]
            row[p++] = ((v shr 16) and 0xFF).toByte()
            row[p++] = ((v shr 8) and 0xFF).toByte()
            row[p++] = (v and 0xFF).toByte()
            row[p++] = (v ushr 24).toByte()
        }
    }

    /** 旧写法从 deflater 抽压缩输出（终止条件由调用方给）。 */
    private fun legacyPump(
        deflater: Deflater,
        idat: ByteArrayOutputStream,
        buf: ByteArray,
        done: () -> Boolean,
    ) {
        while (!done()) {
            val n = deflater.deflate(buf)
            if (n <= 0) break
            idat.write(buf, 0, n)
        }
    }

    private fun legacyWriteChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val len = ByteArray(4)
        putIntBe(len, 0, data.size)
        out.write(len)
        val tag = type.toByteArray(Charsets.US_ASCII)
        out.write(tag)
        out.write(data)
        val crc = CRC32()
        crc.update(tag)
        crc.update(data)
        val sum = ByteArray(4)
        putIntBe(sum, 0, crc.value.toInt())
        out.write(sum)
    }

    private fun putIntBe(dst: ByteArray, at: Int, v: Int) {
        dst[at] = (v ushr 24).toByte()
        dst[at + 1] = (v ushr 16).toByte()
        dst[at + 2] = (v ushr 8).toByte()
        dst[at + 3] = v.toByte()
    }

    private fun intAtBe(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 24) or
            ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or
            (bytes[at + 3].toInt() and 0xFF)
}
