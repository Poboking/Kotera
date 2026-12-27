package com.kotera.port.core.mod

import com.kotera.port.core.code.CodeBuilder
import com.kotera.port.core.code.Opcode
import com.kotera.port.core.code.SlotAddr
import com.kotera.port.core.proc.FuncMeta
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * CONTRACT-ERAFIN2-EMBED2 取证任务②：字节全部来自**生产写侧** ——
 * ErbModuleContainer.encode（core-vm/src/main/kotlin/com/kotera/port/core/mod/ErbModuleContainer.kt:92-115，
 * 内部 :101 调 ErbcWriter.encode，与 core-vm/src/test/kotlin/com/kotera/port/core/patch/
 * ModuleContainerFixture.kt:147 legacyErbcBytes() 同一编码器路径）。
 * 本装置用两个手写字节游标（外层大端、内层小端）逐字段扫出偏移/stride/条目数，
 * 落盘 himera-api/build/evidence/embed-read.txt，供 DESIGN-ERBM-RESOURCES v2 引用。
 *
 * 钉住三件事（v1 设计稿写错或没证的点，以实测为准）：
 * 1. version 与 flags 都是 writeShort（I2 大端）：version 占 5..6、flags 占 7..8，
 *    固定头部 = 5B magic + 4B = 9B（HEADER_FIXED_BYTES=4）。
 *    反向证明：重封尾摘要后，body[6] 翻成 3 触发「版本不符」（EMBED v2 后 2 合法、
 *    读侧收 {1,2}，翻位目标由 2 改 3），body[8] 置 0x40 触发「含未知档位位」——
 *    单字节翻转即触发对应闸，字段宽度只可能是 2 字节；v1 稿写的 I4 是错的。
 *    另手拼 v1 头（body[6]=1 重封）验证旧包读侧现行为；历史 embed-read.txt 的
 *    「version=flags=1 / 翻 2 拒」读数是 v1 时代产物，本稿重跑落 v2 时代的读数。
 * 2. 外层 FuncMeta/签名记录是变长记录（writeMeta / writeString = I4 字节数 + UTF-8），
 *    条目偏移必须逐条解析，外层表没有 O(1) 定长寻址。
 * 3. 内层 erbc 的 FUNCTION_TABLE 是小端定长记录：无标签 stride=24B（u32 nameIdx +
 *    i32 entryPc + i32 arity + i32 slotCount + u32 flags + u32 labelCount），
 *    每个标签 +8B —— 「资源索引按定长条目表 O(1) 寻址」这条路线在真产物上的字节样本。
 *
 * 读数纪律：本装置只出格式事实。旧 v1 稿引用的性能数（重叠比/驻留/us）不在这里出现，
 * 未重测的一律在 DESIGN v2 里标 UNVERIFIED。
 */
class ErbmEntryTableReadEvidenceTest {

    // ------------------------------------------------------------------
    // 手写字节游标（取证面：不复用生产 reader，独立扫才算交叉验证）
    // ------------------------------------------------------------------

    /** 大端游标：外层 .erbm 是 DataOutputStream 写的（ErbModuleContainer.kt:94-95）。 */
    private class Be(private val b: ByteArray) {
        var p = 0

        fun u16(): Int {
            val v = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
            p += 2
            return v
        }

        fun i32(): Int {
            val v = ((b[p].toInt() and 0xFF) shl 24) or
                ((b[p + 1].toInt() and 0xFF) shl 16) or
                ((b[p + 2].toInt() and 0xFF) shl 8) or
                (b[p + 3].toInt() and 0xFF)
            p += 4
            return v
        }

        /** writeString :282-287 形态：I4 字节数前缀 + UTF-8 串。 */
        fun str(into: MutableList<String>, what: String): String {
            val lenOff = p
            val n = i32()
            val off = p
            val s = String(b, off, n, Charsets.UTF_8)
            p += n
            into += what + ": 长度字段@" + lenOff + "=" + n + " 串@" + off + ".." + p
            return s
        }
    }

    /** 小端游标：内层 erbc（装载侧 CodeSource.kt:196 LITTLE_ENDIAN 同序）。 */
    private class Le(private val b: ByteArray) {
        var p = 0

        fun u16(): Int {
            val v = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
            p += 2
            return v
        }

        fun u32(): Int {
            val v = (b[p].toInt() and 0xFF) or
                ((b[p + 1].toInt() and 0xFF) shl 8) or
                ((b[p + 2].toInt() and 0xFF) shl 16) or
                ((b[p + 3].toInt() and 0xFF) shl 24)
            p += 4
            return v
        }
    }

    /** 外层 FuncMeta 记录（逐字段偏移 + 值）。 */
    private class MetaRec(val start: Int) {
        var end = start
        val fields = mutableListOf<String>()
        var index = 0
        var key = ""
        var name = ""
        var bits = 0
        var argInt = 0
        var argStr = 0
        var localSize = 0
        var localsSize = 0
        var floatLocalSize = 0
        var defIndex = 0
        var position = ""
        val size: Int get() = end - start
    }

    /** 外层签名记录。 */
    private class SigRec(val start: Int) {
        var end = start
        val fields = mutableListOf<String>()
        var key = ""
        var hash = ""
        val size: Int get() = end - start
    }

    /** 内层 erbc 函数记录。 */
    private class FnRec(val start: Int) {
        var end = start
        val fields = mutableListOf<String>()
        var name = ""
        var labelCount = 0
        val labels = mutableListOf<Pair<String, Int>>()
        val size: Int get() = end - start
    }

    // ------------------------------------------------------------------
    // 夹具：走真生产编码（零基线 Program + 长短不一的变长串，逼出 stride 差异）
    // ------------------------------------------------------------------

    /** 三函数零基线 Program；TARGET 带一个 LOOP 标签，让该条记录 24B 变 32B（标签变长项实测位）。 */
    private fun program() = CodeBuilder().let { b ->
        val e = b.declareFunction("ENTRY", b.here(), arity = 0, slotCount = 1)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 12)
        val t = b.declareFunction("TARGET", b.here(), arity = 1, slotCount = 2)
        b.emit(Opcode._CALL, e, 0, SlotAddr.NONE, 20)
        b.declareLabel(t, "LOOP", b.here())
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 21)
        b.declareFunction("LABELED", b.here(), arity = 0, slotCount = 1)
        b.emit(Opcode._RET, SlotAddr.NONE, 0, 0, 30)
        b.build(e)
    }

    private fun metas() = listOf(
        FuncMeta(
            index = 0, key = "ENTRY", name = "Entry",
            isEvent = true, argIntCount = 2, argStrCount = 3,
            localSize = 4, localsSize = 5, floatLocalSize = 6,
            defIndex = 7, position = "MOD.ERB:12",
        ),
        FuncMeta(
            index = 1, key = "TARGET", name = "T",
            isMethod = true, returnsStr = true, argIntCount = 1,
            defIndex = 21, position = "ERB 子目录/MOD_LONG_NAME_FILE.ERB:20",
        ),
        FuncMeta(
            index = 2, key = "LABELED", name = "LabeledFunc",
            isPri = true, isSingle = true,
            defIndex = 33, position = "X.ERB:3",
        ),
    )

    private fun signatures(): Map<String, String> = linkedMapOf(
        "A.SIG.KEY.LONGER" to "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        "B" to "deadbeef",
        "TARGET.SIG" to "aaaaaaaaaabbbbbbbbbbccccccccccdddddddddd",
    )

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun bitsOf(m: FuncMeta): Int {
        var bits = 0
        if (m.isEvent) bits = bits or 0x1
        if (m.isMethod) bits = bits or 0x2
        if (m.isOnly) bits = bits or 0x4
        if (m.isPri) bits = bits or 0x8
        if (m.isLater) bits = bits or 0x10
        if (m.isSingle) bits = bits or 0x20
        if (m.returnsStr) bits = bits or 0x40
        if (m.returnsFloat) bits = bits or 0x80
        return bits
    }

    private fun readMeta(c: Be): MetaRec {
        val r = MetaRec(c.p)
        val off0 = c.p
        r.index = c.i32()
        r.fields += "index@" + off0 + "=" + r.index
        val kf = mutableListOf<String>()
        r.key = c.str(kf, "key")
        r.fields += "key " + kf[0] + "=" + r.key
        val nf = mutableListOf<String>()
        r.name = c.str(nf, "name")
        r.fields += "name " + nf[0] + "=" + r.name
        val bitsOff = c.p
        r.bits = c.u16()
        r.fields += "bits@" + bitsOff + "(I2)=0x" + r.bits.toString(16)
        val rest = listOf("argIntCount", "argStrCount", "localSize", "localsSize", "floatLocalSize", "defIndex")
        val vals = ArrayList<Int>()
        rest.forEach { vals += c.i32() }
        rest.forEachIndexed { i, w ->
            r.fields += w + "@" + (bitsOff + 2 + i * 4) + "=" + vals[i]
        }
        r.argInt = vals[0]
        r.argStr = vals[1]
        r.localSize = vals[2]
        r.localsSize = vals[3]
        r.floatLocalSize = vals[4]
        r.defIndex = vals[5]
        val pf = mutableListOf<String>()
        r.position = c.str(pf, "position")
        r.fields += "position " + pf[0] + "=" + r.position
        r.end = c.p
        return r
    }

    private fun readSig(c: Be): SigRec {
        val r = SigRec(c.p)
        val kf = mutableListOf<String>()
        r.key = c.str(kf, "key")
        r.fields += "key " + kf[0] + "=" + r.key
        val hf = mutableListOf<String>()
        r.hash = c.str(hf, "hash")
        r.fields += "hash " + hf[0] + "=" + r.hash
        r.end = c.p
        return r
    }

    /** 外层扫描结果（大端）。 */
    private inner class OuterRead(val bytes: ByteArray) {
        val c = Be(bytes)
        var version = 0
        var flags = 0
        var pkg = ""
        val pkgLine = mutableListOf<String>()
        var progLen = 0
        var progOff = 0
        var fnCount = 0
        var sigCount = 0
        var digestOff = 0
        val metaRecs = mutableListOf<MetaRec>()
        val sigRecs = mutableListOf<SigRec>()
        var versionOff = 0
        var flagsOff = 0
        var pkgLenFieldOff = 0
        var progLenOff = 0
        var fnCountOff = 0
        var sigCountOff = 0

        fun scan() {
            assertEquals("ERTM1", String(bytes, 0, 5, Charsets.US_ASCII))
            c.p = 5
            versionOff = c.p
            version = c.u16()
            flagsOff = c.p
            flags = c.u16()
            pkgLenFieldOff = c.p
            pkg = c.str(pkgLine, "packageId")
            progLenOff = c.p
            progLen = c.i32()
            progOff = c.p
            c.p += progLen
            fnCountOff = c.p
            fnCount = c.i32()
            repeat(fnCount) { metaRecs += readMeta(c) }
            sigCountOff = c.p
            sigCount = c.i32()
            repeat(sigCount) { sigRecs += readSig(c) }
            digestOff = c.p
        }
    }

    private fun reportOuter(o: OuterRead, lines: MutableList<String>) {
        lines += "—— 外层 .erbm（大端）——"
        lines += "magic@0=ERTM1(5B) version@" + o.versionOff + "=" + o.version + "(I2 大端) " +
            "flags@" + o.flagsOff + "=" + o.flags + "(I2 大端) 固定头部=9B（5B magic + HEADER_FIXED_BYTES=4，" +
            "ErbModuleContainer.kt:57-58）"
        lines += o.pkgLine[0] + "（packageId 字符数 " + o.pkg.length +
            " < UTF-8 字节数：长度前缀按字节不按字符）"
        lines += "programLen@" + o.progLenOff + "=" + o.progLen + " program@" + o.progOff + ".." +
            (o.progOff + o.progLen)
        lines += "functionCount@" + o.fnCountOff + "=" + o.fnCount
        o.metaRecs.forEachIndexed { i, r ->
            lines += "meta[$i] @" + r.start + " size=" + r.size + "：" + r.fields.joinToString(" | ")
        }
        lines += "signatureCount@" + o.sigCountOff + "=" + o.sigCount
        o.sigRecs.forEachIndexed { i, r ->
            lines += "sig[$i] @" + r.start + " size=" + r.size + "：" + r.fields.joinToString(" | ")
        }
        lines += "外层 FuncMeta stride 实测：" + o.metaRecs.map { it.size } +
            "（变长：条目号×stride 的 O(1) 寻址在外层不成立，必须逐条解析）"
    }

    private fun readInner(bytes: ByteArray, off: Int, len: Int, lines: MutableList<String>): List<FnRec> {
        val view = bytes.copyOfRange(off, off + len)
        val l = Le(view)
        assertEquals("ERBC", String(view, 0, 4, Charsets.US_ASCII))
        l.p = 4
        val version = l.u16()
        val flags = l.u16()
        val sectionCount = l.u16()
        val offsets = IntArray(sectionCount) { l.u32() }
        val names = listOf(
            "STRING_POOL", "CONSTANT_POOL", "EXPRESSION_POOL", "STATEMENT_POOL",
            "FUNCTION_TABLE", "CODE", "LINE_TABLE", "CALL_ARGS", "PARAM_NAMES",
        )
        lines += "—— 内层 erbc（文件绝对偏移 " + off + " 起，长 " + len + "）——"
        lines += "magic@0=ERBC version@4=" + version + "(I2 小端) flags@6=" + flags +
            "(I2 小端，写侧调试档位位) sectionCount@8=" + sectionCount + " 段表@10 u32×" + sectionCount
        val present = offsets.indices.filter { offsets[it] > 0 }.sortedBy { offsets[it] }
        val first = offsets[present.first()]
        lines += "首个段偏移=" + first + "（ErbcFormat firstSectionOffset=10+4×" + sectionCount + "=" +
            (10 + 4 * sectionCount) + "，一致=" + (first == 10 + 4 * sectionCount) + "）"
        present.forEachIndexed { i, idx ->
            val endOff = if (i + 1 < present.size) offsets[present[i + 1]] else len
            lines += "section[" + idx + "] " + names[idx] + " 段体@文件" + (off + offsets[idx]) +
                " 长=" + (endOff - offsets[idx])
        }
        val ftOff = offsets[4]
        assertTrue(ftOff > 0, "FUNCTION_TABLE 段偏移不应为 0")
        l.p = ftOff
        val fnCount = l.u32()
        val entryFn = l.u32()
        val globalSlots = l.u32()
        lines += "FUNCTION_TABLE@文件" + (off + ftOff) + "：count@" + (off + ftOff) + "=" + fnCount +
            " entryFunction@" + (off + ftOff + 4) + "=" + entryFn +
            " globalSlots@" + (off + ftOff + 8) + "=" + globalSlots
        val stOff = l.p
        val stCount = l.u32()
        val stDataLen = l.u32()
        val stOffsets = IntArray(stCount + 1) { l.u32() }
        val stData = l.p
        l.p += stDataLen
        lines += "段内局部串表@文件" + (off + stOff) + "（ErbcFormat.kt:743-755 STRING_TABLE 形态）：" +
            "count=" + stCount + " dataLen=" + stDataLen + " 偏移表 " + (stCount + 1) + "×4B 数据@文件" + (off + stData)
        val strings = (0 until stCount).map { i ->
            String(view, stData + stOffsets[i], stOffsets[i + 1] - stOffsets[i], Charsets.UTF_8)
        }
        val recs = readFuncRecords(l, off, fnCount, strings)
        recs.forEachIndexed { i, r ->
            lines += "f[" + i + "] @文件" + (off + r.start) + " size=" + r.size + "：" + r.fields.joinToString(" | ")
        }
        lines += "erbc 函数记录 stride 实测：" + recs.map { it.size } +
            "（无标签=24B=6×u32 定长，每标签 +8B；定长面支持 条目号×stride 的 O(1) 寻址）"
        return recs
    }

    private fun readFuncRecords(
        l: Le,
        off: Int,
        fnCount: Int,
        strings: List<String>,
    ): List<FnRec> {
        val recs = ArrayList<FnRec>()
        val rest = listOf("entryPc", "arity", "slotCount", "flags", "labelCount")
        repeat(fnCount) {
            val r = FnRec(l.p)
            val o0 = l.p
            val nameIdx = l.u32()
            r.name = strings.getOrElse(nameIdx) { "?" }
            r.fields += "nameIdx@" + (off + o0) + "=" + nameIdx + "(" + r.name + ")"
            val vals = ArrayList<Int>()
            rest.forEach { vals += l.u32() }
            rest.forEachIndexed { i, w -> r.fields += w + "@" + (off + o0 + 4 + i * 4) + "=" + vals[i] }
            r.labelCount = vals[4]
            repeat(vals[4]) { li ->
                val lo = l.p
                val lIdx = l.u32()
                val lPc = l.u32()
                r.labels += strings.getOrElse(lIdx) { "?" } to lPc
                r.fields += "label[" + li + "] nameIdx@" + (off + lo) + "=" + lIdx + " pc@" + (off + lo + 4) + "=" + lPc
            }
            r.end = l.p
            recs += r
        }
        return recs
    }

    private fun crossCheck(o: OuterRead, bytes: ByteArray, fnRecs: List<FnRec>, lines: MutableList<String>) {
        val back = ErbModuleContainer.decode(bytes)
        assertEquals(o.pkg, back.packageId)
        assertEquals(o.fnCount, back.functions.size)
        assertEquals(o.sigCount, back.signatures.size)
        o.metaRecs.forEachIndexed { i, r ->
            val m = back.functions[i]
            assertEquals(r.index, m.index)
            assertEquals(r.key, m.key)
            assertEquals(r.name, m.name)
            assertEquals(r.bits, bitsOf(m))
            assertEquals(r.argInt, m.argIntCount)
            assertEquals(r.argStr, m.argStrCount)
            assertEquals(r.localSize, m.localSize)
            assertEquals(r.localsSize, m.localsSize)
            assertEquals(r.floatLocalSize, m.floatLocalSize)
            assertEquals(r.defIndex, m.defIndex)
            assertEquals(r.position, m.position)
        }
        o.sigRecs.forEach { assertEquals(it.hash, back.signatures[it.key]) }
        assertEquals(fnRecs.map { it.name }, back.program.functions.map { it.name })
        val f1 = back.program.functions[1]
        assertEquals(fnRecs[1].labels, f1.labelNames.mapIndexed { li, n -> n to f1.labelPcs[li] })
        lines += "—— 交叉对账 —— decode 回来的 packageId/3×FuncMeta 全字段/3 签名/内层函数名与标签 与手扫读数逐项相等"
    }

    private fun negativeProof(o: OuterRead, bytes: ByteArray, lines: MutableList<String>) {
        val bodyLen = bytes.size - 32
        assertEquals(o.digestOff, bodyLen)
        val digest = bytes.copyOfRange(bodyLen, bytes.size)
        assertEquals(sha256(bytes.copyOfRange(0, bodyLen)).toList(), digest.toList())
        val body = bytes.copyOfRange(0, bodyLen)
        // EMBED v2 后 2 是合法版本（读侧收 {1,2}），翻位目标改 3：单字节翻转仍能触发
        // 版本闸，I2 字段宽度证明不变。
        val vBad = body.copyOf().also { it[6] = 3 }
        val e1 = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(vBad + sha256(vBad)) }
        assertTrue("版本不符" in e1.message!!, e1.message ?: "")
        val fBad = body.copyOf().also { it[8] = (it[8].toInt() or 0x40).toByte() }
        val e2 = assertFailsWith<IllegalArgumentException> { ErbModuleContainer.decode(fBad + sha256(fBad)) }
        assertTrue("未知档位位" in e2.message!!, e2.message ?: "")
        // v1 兼容钉：手拼 v1 头（版本字节翻回 1 + 重封）→ decode 放行（旧包逐字节现行为）。
        val v1Body = body.copyOf().also { it[6] = 1 }
        val v1Decoded = ErbModuleContainer.decode(v1Body + sha256(v1Body))
        assertEquals(o.pkg, v1Decoded.packageId)
        lines += "—— 反向证明 ——（尾摘要对 body 重算一致：" +
            digest.take(8).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } + "…）"
        lines += "body[6]（version I2 低位字节）翻成 3 并重封摘要 → decode 拒：" + e1.message
        lines += "body[8]（flags I2 低位字节）置 0x40 并重封摘要 → decode 拒：" + e2.message
        lines += "手拼 v1 头（body[6]=1 重封）→ decode 放行 packageId=" + v1Decoded.packageId +
            "（读侧收 {1,2}，旧包现行为）"
        lines += "version 占 5..6、flags 占 7..8（各 2 字节）：单字节改动即触发对应闸 ⇒ 字段宽度只可能是 I2；" +
            "v1 设计稿按 I4 算的头部偏移需 -6 修正（HEADER_FIXED_BYTES=4）；EMBED v2 后 2 合法，" +
            "翻位目标由 2 改 3，历史 embed-read.txt 的「翻 2 拒」读数是 v1 时代产物"
    }

    private fun pinFacts(o: OuterRead, bytes: ByteArray, fnRecs: List<FnRec>, lines: MutableList<String>) {
        // EMBED v2：写侧恒产 version=2（历史钉 00 01 00 01 是 v1 时代产物，改钉 00 02 00 01）。
        assertEquals(2, o.version)
        assertEquals(1, o.flags)
        assertEquals(0, bytes[5].toInt())
        assertEquals(2, bytes[6].toInt())
        assertEquals(0, bytes[7].toInt())
        assertEquals(1, bytes[8].toInt())
        assertEquals(3, o.fnCount)
        assertEquals(3, o.sigCount)
        assertEquals(24, fnRecs[0].size)
        assertEquals(32, fnRecs[1].size)
        assertEquals(1, fnRecs[1].labelCount)
        assertEquals(24, fnRecs[2].size)
        assertTrue(o.metaRecs.map { it.size }.distinct().size > 1, "外层 FuncMeta 应变长")
        lines += "—— 硬钉 —— 写侧 version=2 flags=1；bytes[5..8]=00 02 00 01；" +
            "erbc 函数 stride 24/32/24（标签 +8B）；外层 meta 变长；手拼 v1 头可读（读侧收 {1,2}）"
    }

    private fun writeEvidence(lines: MutableList<String>) {
        val text = lines.joinToString("\n") + "\n"
        val cwd = Paths.get(System.getProperty("user.dir"))
        val primary = cwd.resolve("../himera-api/build/evidence/embed-read.txt").normalize()
        Files.createDirectories(primary.parent)
        Files.write(primary, text.toByteArray(Charsets.UTF_8))
        val backup = cwd.resolve("build/evidence/embed-read.txt").normalize()
        Files.createDirectories(backup.parent)
        Files.write(backup, text.toByteArray(Charsets.UTF_8))
        assertTrue(Files.readString(primary).contains("反向证明"))
        println("取证文件已写：" + primary + "（备份 " + backup + "，" + lines.size + " 行）")
    }

    @Test
    fun `取证 生产erbm逐字段偏移与条目表stride`() {
        val module = ErbModuleContainer.ErbModule(
            packageId = "com.kotera.取证.example",
            allowSuperCalls = true,
            program = program(),
            functions = metas(),
            signatures = signatures(),
        )
        val bytes = ErbModuleContainer.encode(module)
        val lines = mutableListOf<String>()
        lines += "=== ERBM 条目表取证读数（字节源：ErbModuleContainer.encode → ErbcWriter.encode 生产链；" +
            "装置：core-vm ErbmEntryTableReadEvidenceTest）==="
        lines += "容器总长 = " + bytes.size + " B；夹具：3 FuncMeta（长短不一 + CJK 串）+ 3 签名 + 3 函数（1 个带标签）"
        val o = OuterRead(bytes)
        o.scan()
        reportOuter(o, lines)
        val fnRecs = readInner(bytes, o.progOff, o.progLen, lines)
        crossCheck(o, bytes, fnRecs, lines)
        negativeProof(o, bytes, lines)
        pinFacts(o, bytes, fnRecs, lines)
        writeEvidence(lines)
    }
}
