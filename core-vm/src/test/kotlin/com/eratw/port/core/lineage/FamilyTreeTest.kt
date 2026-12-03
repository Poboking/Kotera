package com.eratw.port.core.lineage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * L0.1 族谱判据（`CONTRACT-HIMERA-W3` §2-L0.1 的六条）。
 *
 * 六条与用例的对应：
 * 1. 三代图 30 例亲属判定全对 → [三代图亲属判定三十例]；
 * 2. 位集深度上界（> 6 代 fail-closed）→ [深度上界七代拒绝六代通过]；
 * 3. 环检测 → [收养边成环拒绝]；
 * 4. 派生值逐例 → [RELATION建议值逐例]；
 * 5. 序列化往返 → [payload往返保持结构与亲属判定]；
 * 6. 与 W2 `HMRMECH1` 容器兼容 → [payload可装进HMRMECH1段表并原样读回]。
 *
 * 容器布局对拍对象：W2-M0 的 `core/mech/host/MechSaveSidecar.kt`（magic `HMRMECH1`、容器版本 1、
 * 段表 = id 长度 + id + version + payload 长度 + payload + CRC32，大端）。该类属 W2 未合并面，
 * 本测试只按同一布局手写最小编解码器做**字节级**对拍；真实侧车容器归 L7.2。
 */
class FamilyTreeTest {

    // ---- ① 三代图 30 例 ----

    @Test
    fun `三代图亲属判定三十例`() {
        val t = threeGenerationTree()
        val cases = listOf(
            // 母女（生物）
            t.kinship(20, 10) to KinshipType.MOTHER,
            t.kinship(20, 12) to KinshipType.MOTHER,
            t.kinship(10, 20) to KinshipType.DAUGHTER,
            t.kinship(12, 20) to KinshipType.DAUGHTER,
            // 全姐妹（同父同母）
            t.kinship(20, 21) to KinshipType.SISTER_FULL,
            t.kinship(21, 20) to KinshipType.SISTER_FULL,
            // 异母（只共享一位）
            t.kinship(20, 22) to KinshipType.SISTER_HALF,
            t.kinship(22, 20) to KinshipType.SISTER_HALF,
            // 外祖母（第 2 代祖先）
            t.kinship(20, 1) to KinshipType.GRANDMOTHER,
            t.kinship(20, 2) to KinshipType.GRANDMOTHER,
            t.kinship(20, 3) to KinshipType.GRANDMOTHER,
            t.kinship(21, 1) to KinshipType.GRANDMOTHER,
            t.kinship(30, 10) to KinshipType.GRANDMOTHER,
            t.kinship(30, 12) to KinshipType.GRANDMOTHER,
            // 姨母（母亲的全姐妹 / 异母姐妹）
            t.kinship(20, 11) to KinshipType.AUNT,
            t.kinship(21, 11) to KinshipType.AUNT,
            t.kinship(20, 14) to KinshipType.AUNT,
            t.kinship(30, 11) to KinshipType.NONE, // 祖母的姐妹 = 曾姨母，本枚举无对应值
            // 表姐妹（双亲互为姐妹）
            t.kinship(20, 23) to KinshipType.COUSIN,
            t.kinship(23, 20) to KinshipType.COUSIN,
            t.kinship(20, 24) to KinshipType.COUSIN,
            t.kinship(21, 23) to KinshipType.COUSIN,
            // 代内姐妹（上一代）
            t.kinship(11, 10) to KinshipType.SISTER_FULL,
            t.kinship(14, 10) to KinshipType.SISTER_HALF,
            t.kinship(14, 11) to KinshipType.SISTER_HALF,
            // 母女（下一代）
            t.kinship(30, 20) to KinshipType.MOTHER,
            t.kinship(20, 30) to KinshipType.DAUGHTER,
            // 养亲边：40 由 10 收养
            t.kinship(40, 10) to KinshipType.MOTHER,
            t.kinship(10, 40) to KinshipType.DAUGHTER,
            t.kinship(20, 40) to KinshipType.SISTER_HALF,
        )
        assertEquals(30, cases.size, "判据①要求 30 例，当前 ${cases.size} 例")
        cases.forEachIndexed { i, (actual, expected) ->
            assertEquals(expected, actual, "第 ${i + 1} 例：期望 $expected 实际 $actual")
        }
        // 无对应枚举值的逆向关系与无关节点一律 NONE（不是漏判，见 KinshipType 的 KDoc）。
        assertEquals(KinshipType.NONE, t.kinship(20, 15), "15 与 20 无血缘，应 NONE")
        assertEquals(KinshipType.NONE, t.kinship(20, 20), "自己对自己应 NONE")
    }

    // ---- ② 深度上界 ----

    @Test
    fun `深度上界七代拒绝六代通过`() {
        val t = FamilyTree()
        // 100 无祖先（深度 0）；101..106 依次深度 1..6（第 6 代通过）
        t.add(LineageNode(100, emptyList(), 0, LineageStage.ADULT, 1L))
        for (depth in 1..6) {
            val id = 100 + depth
            t.add(LineageNode(id, listOf(id - 1), 0, LineageStage.ADULT, depth.toLong()))
            assertEquals(depth, t.depthOf(id), "深度 $depth 的节点自报深度不符")
        }
        // 107 的父是 106（深度 6）⇒ 自身深度 7 ⇒ fail-closed，且不得留下半截节点
        val before = t.size
        val ex = assertFailsWith<LineageDepthException> {
            t.add(LineageNode(107, listOf(106), 0, LineageStage.ADULT, 7L))
        }
        assertTrue(ex.message!!.contains("超过上界"), "拒绝文案应点明上界：${ex.message}")
        assertEquals(before, t.size, "被拒绝的节点不得入谱")
        assertEquals(false, t.contains(107))
    }

    // ---- ③ 环检测 ----

    @Test
    fun `收养边成环拒绝`() {
        val t = threeGenerationTree()
        val before = t.size
        // 1 是 30 的曾祖母；让 1 反过来成为 30 的养女 ⇒ 环。
        assertFailsWith<LineageCycleException> { t.adopt(1, 30) }
        assertEquals(before, t.size, "拒绝后族谱规模不变")
        assertEquals(KinshipType.GRANDMOTHER, t.kinship(20, 1), "拒绝后原有关系不被破坏")
        // 自收养
        assertFailsWith<IllegalArgumentException> { t.adopt(20, 20) }
    }

    // ---- ④ 派生值 ----

    @Test
    fun `RELATION建议值逐例`() {
        val t = threeGenerationTree()
        assertEquals(200, t.suggestRelation(20, 10), "母女 = 200")
        assertEquals(200, t.suggestRelation(10, 20), "母女（反向）= 200")
        assertEquals(150, t.suggestRelation(20, 21), "全姐妹 = 150")
        assertEquals(80, t.suggestRelation(20, 22, motherCompat = 0), "异母相性 0 = 80")
        assertEquals(110, t.suggestRelation(20, 22, motherCompat = 50), "异母相性 50 = 110")
        assertEquals(140, t.suggestRelation(20, 22, motherCompat = 100), "异母相性 100 = 140")
        assertEquals(140, t.suggestRelation(20, 22, motherCompat = 200), "相性越界按 100 夹紧")
        assertNull(t.suggestRelation(20, 23), "表姐妹本波不给建议")
        assertNull(t.suggestRelation(20, 15), "无关关系不给建议")
    }

    // ---- ⑤ 序列化往返 ----

    @Test
    fun `payload往返保持结构与亲属判定`() {
        val original = threeGenerationTree()
        original.updateStage(30, LineageStage.DEAD)
        val payload = original.encodePayload()
        val restored = FamilyTree.decodePayload(payload)

        assertEquals(original.size, restored.size)
        assertEquals(original.allNodes(), restored.allNodes(), "节点快照（含阶段）逐条相同")
        assertEquals(original.childrenOf(10).toSet(), restored.childrenOf(10).toSet(), "养亲子女一并带回")
        assertEquals(original.depthOf(20), restored.depthOf(20))
        val pairs = listOf(20 to 10, 20 to 21, 20 to 22, 20 to 1, 20 to 11, 20 to 23, 40 to 10, 30 to 10)
        for ((a, b) in pairs) {
            assertEquals(original.kinship(a, b), restored.kinship(a, b), "往返后 kinship($a,$b) 漂移")
        }
        assertContentEquals(payload, restored.encodePayload(), "二次编码逐字节相同")
    }

    @Test
    fun `payload坏版本与截断fail-closed`() {
        val payload = threeGenerationTree().encodePayload()
        val badVersion = payload.copyOf()
        badVersion[3] = 9 // 大端 i32 的低字节
        assertFailsWith<LineageFormatException> { FamilyTree.decodePayload(badVersion) }
        assertFailsWith<LineageFormatException> { FamilyTree.decodePayload(payload.copyOf(payload.size - 3)) }
    }

    // ---- ⑥ HMRMECH1 容器兼容 ----

    @Test
    fun `payload可装进HMRMECH1段表并原样读回`() {
        val tree = threeGenerationTree()
        val payload = tree.encodePayload()
        val container = encodeHmrm(
            listOf(
                HmrmSegment("tree", FamilyTree.PAYLOAD_VERSION, payload),
                HmrmSegment("future.lineage", 2, byteArrayOf(1, 2, 3, 4)),
            ),
        )
        assertContentEquals(
            "HMRMECH1".toByteArray(Charsets.US_ASCII),
            container.copyOfRange(0, 8),
            "魔数必须是 HMRMECH1",
        )

        val sections = decodeHmrm(container)
        assertEquals(2, sections.size)
        assertEquals("tree", sections[0].id)
        assertEquals(FamilyTree.PAYLOAD_VERSION, sections[0].version)
        assertContentEquals(payload, sections[0].payload, "段 payload 逐字节相同")
        val restored = FamilyTree.decodePayload(sections[0].payload)
        assertEquals(tree.allNodes(), restored.allNodes())
        assertEquals(KinshipType.AUNT, restored.kinship(20, 11))
        // 未知段原样保留（L7.2 的「未知段带回」判据 ② 在 L0.1 侧的前置验证）。
        assertEquals("future.lineage", sections[1].id)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), sections[1].payload)
    }

    @Test
    fun `HMRMECH1段CRC不符必须拒绝`() {
        val tree = threeGenerationTree()
        val container = encodeHmrm(listOf(HmrmSegment("tree", 1, tree.encodePayload())))
        val corrupted = container.copyOf()
        corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1].toInt() xor 0xFF).toByte()
        assertFailsWith<IllegalStateException> { decodeHmrm(corrupted) }
    }

    // ------------------------------------------------------------------
    // 三元图夹具（全部女性；母 + 母）
    // ------------------------------------------------------------------
    private fun threeGenerationTree(): FamilyTree {
        val t = FamilyTree()
        fun n(id: Int, vararg parents: Int) {
            t.add(
                LineageNode(
                    id = id,
                    parentIds = parents.toList(),
                    birthDay = id,
                    stage = LineageStage.ADULT,
                    seed = id.toLong() * 7919L,
                ),
            )
        }
        // G0：外祖母 1 / 2 / 3；15 与 20 无血缘
        n(1); n(2); n(3); n(15)
        // G1：10 / 11 为 1+2 的全姐妹；14 为 1+3 的异母姐妹；12 为 3 之女
        n(10, 1, 2); n(11, 1, 2); n(14, 1, 3); n(12, 3)
        // G2：20 / 21 全姐妹（母 10 + 母 12）；22 与 20 异母（母 10 + 母 15）；
        //     23 是 11+15 之女、24 是 14+15 之女（都与 20 无共同双亲，故为表姐妹）
        n(20, 10, 12); n(21, 10, 12); n(22, 10, 15); n(23, 11, 15); n(24, 14, 15)
        // G3：30 是 20 之女
        n(30, 20, 15)
        // 养亲：40 无生物双亲，由 10 收养
        n(40)
        t.adopt(40, 10)
        return t
    }

    // ------------------------------------------------------------------
    // HMRMECH1 最小编解码器（只用于字节级对拍；真实容器归 L7.2）
    // ------------------------------------------------------------------
    private class HmrmSegment(val id: String, val version: Int, val payload: ByteArray)

    private fun encodeHmrm(sections: List<HmrmSegment>): ByteArray {
        val buffer = ByteArrayOutputStream()
        val out = DataOutputStream(buffer)
        out.write("HMRMECH1".toByteArray(Charsets.US_ASCII))
        out.writeInt(1) // 容器版本
        out.writeInt(sections.size)
        for (section in sections) {
            val idBytes = section.id.toByteArray(Charsets.UTF_8)
            val body = ByteArrayOutputStream()
            DataOutputStream(body).apply {
                writeInt(idBytes.size)
                write(idBytes)
                writeInt(section.version)
                writeInt(section.payload.size)
                write(section.payload)
                flush()
            }
            val bodyBytes = body.toByteArray()
            out.write(bodyBytes)
            out.writeInt(crc32(bodyBytes))
        }
        out.flush()
        return buffer.toByteArray()
    }

    private fun decodeHmrm(bytes: ByteArray): List<HmrmSegment> {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val magic = ByteArray(8)
        input.readFully(magic)
        check(magic.contentEquals("HMRMECH1".toByteArray(Charsets.US_ASCII))) { "魔数不符" }
        check(input.readInt() == 1) { "容器版本不符" }
        val count = input.readInt()
        val out = ArrayList<HmrmSegment>(count)
        repeat(count) {
            val idLength = input.readInt()
            val idBytes = ByteArray(idLength)
            input.readFully(idBytes)
            val version = input.readInt()
            val payloadLength = input.readInt()
            val payload = ByteArray(payloadLength)
            try {
                input.readFully(payload)
            } catch (e: EOFException) {
                throw IllegalStateException("段截断：${e.message}")
            }
            val expected = input.readInt()
            val body = ByteArrayOutputStream()
            DataOutputStream(body).apply {
                writeInt(idLength)
                write(idBytes)
                writeInt(version)
                writeInt(payloadLength)
                write(payload)
                flush()
            }
            val bodyBytes = body.toByteArray()
            check(crc32(bodyBytes) == expected) { "段 ${String(idBytes, Charsets.UTF_8)} CRC 不符" }
            out.add(HmrmSegment(String(idBytes, Charsets.UTF_8), version, payload))
        }
        check(input.available() == 0) { "尾部多余 ${input.available()} 字节" }
        return out
    }

    private fun crc32(bytes: ByteArray): Int {
        val crc = CRC32()
        crc.update(bytes)
        return crc.value.toInt()
    }
}
