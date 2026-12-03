package com.eratw.port.core.mech.bodystate

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * M6 判据⑤：越界值 fail-closed（契约 §3-M6）。
 * 非法强度、非法衣物位、负回合、负角色下标、坏版本/截断/尾部多余字节/重复下标等
 * 一律抛异常，不静默钳制；读档失败不得破坏本机已有状态（原子提交）。
 */
class BodyStateValidationTest {
    @Test
    fun `激活强度越界拒绝`() {
        val machine = BodyStateMachine()
        listOf(ZERO_STRENGTH, NEGATIVE_STRENGTH, OVER_MAX_STRENGTH, ABSURD_STRENGTH).forEach { value ->
            assertFailsWith<IllegalArgumentException> { machine.activate(BodyState.DRUNK, value) }
        }
    }

    @Test
    fun `直接激活 EXPOSED_CLOTH 拒绝`() {
        val machine = BodyStateMachine()
        assertFailsWith<IllegalArgumentException> {
            machine.activate(BodyState.EXPOSED_CLOTH, FULL_STRENGTH)
        }
    }

    @Test
    fun `衣物掩码非法位与负数拒绝`() {
        val machine = BodyStateMachine()
        assertFailsWith<IllegalArgumentException> { machine.clothing.setRaw(UNKNOWN_BIT) }
        assertFailsWith<IllegalArgumentException> { machine.clothing.setRaw(NEGATIVE_MASK) }
    }

    @Test
    fun `负回合拒绝`() {
        val machine = BodyStateMachine()
        assertFailsWith<IllegalArgumentException> { machine.tickTurn(NEGATIVE_TURNS) }
        assertFailsWith<IllegalArgumentException> { machine.strengthAfter(BodyState.DRUNK, NEGATIVE_TURNS) }
    }

    @Test
    fun `负角色下标拒绝`() {
        val mechanic = BodyStateMechanic()
        assertFailsWith<IllegalArgumentException> { mechanic.machine(NEGATIVE_CHARA) }
    }

    @Test
    fun `空字节与截断字节读档失败`() {
        val mechanic = BodyStateMechanic()
        assertFailsWith<EOFException> { mechanic.saveSection.decode(EMPTY_BYTES) }
        val valid = validSection()
        assertFailsWith<EOFException> { mechanic.saveSection.decode(valid.copyOf(valid.size / HALF_DIVISOR)) }
    }

    @Test
    fun `坏版本与负角色数拒绝`() {
        val mechanic = BodyStateMechanic()
        assertFailsWith<IllegalArgumentException> {
            mechanic.saveSection.decode(sectionFrame(version = BAD_VERSION, count = ZERO_COUNT, entries = emptyList()))
        }
        assertFailsWith<IllegalArgumentException> {
            mechanic.saveSection.decode(
                sectionFrame(
                    version = BodyStateMechanic.SECTION_VERSION,
                    count = NEGATIVE_COUNT,
                    entries = emptyList(),
                ),
            )
        }
    }

    @Test
    fun `负角色下标与重复角色下标拒绝`() {
        val mechanic = BodyStateMechanic()
        val payload = machinePayload()
        assertFailsWith<IllegalArgumentException> {
            mechanic.saveSection.decode(
                sectionFrame(
                    version = BodyStateMechanic.SECTION_VERSION,
                    count = ONE_COUNT,
                    entries = listOf(SectionEntry(NEGATIVE_CHARA, payload)),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            mechanic.saveSection.decode(
                sectionFrame(
                    version = BodyStateMechanic.SECTION_VERSION,
                    count = TWO_COUNT,
                    entries = listOf(
                        SectionEntry(CHARA_ZERO, payload),
                        SectionEntry(CHARA_ZERO, payload),
                    ),
                ),
            )
        }
    }

    @Test
    fun `载荷内越界强度与非法掩码拒绝`() {
        val mechanic = BodyStateMechanic()
        val badStrength = machinePayload(strengths = intArrayOf(OVER_MAX_STRENGTH, 0, 0, 0))
        assertFailsWith<IllegalArgumentException> {
            mechanic.saveSection.decode(wrapSection(CHARA_ZERO, badStrength))
        }
        val badMask = machinePayload(mask = UNKNOWN_BIT)
        assertFailsWith<IllegalArgumentException> {
            mechanic.saveSection.decode(wrapSection(CHARA_ZERO, badMask))
        }
    }

    @Test
    fun `载荷与机制段尾部多余字节拒绝`() {
        val mechanic = BodyStateMechanic()
        val trailingPayload = machinePayload(trailing = byteArrayOf(TRAILING_BYTE))
        assertFailsWith<IllegalArgumentException> {
            mechanic.saveSection.decode(wrapSection(CHARA_ZERO, trailingPayload))
        }
        val valid = validSection()
        val withTrailing = valid + byteArrayOf(TRAILING_BYTE)
        assertFailsWith<IllegalArgumentException> { mechanic.saveSection.decode(withTrailing) }
    }

    @Test
    fun `读档失败不破坏本机已有状态`() {
        val mechanic = BodyStateMechanic()
        mechanic.machine(CHARA_ZERO).activate(BodyState.DRUNK, EXISTING_STRENGTH)
        assertFailsWith<IllegalArgumentException> {
            mechanic.saveSection.decode(sectionFrame(version = BAD_VERSION, count = ZERO_COUNT, entries = emptyList()))
        }
        assertEquals(EXISTING_STRENGTH, mechanic.machine(CHARA_ZERO).strength(BodyState.DRUNK))
    }

    private fun wrapSection(chara: Int, payload: ByteArray): ByteArray =
        sectionFrame(
            version = BodyStateMechanic.SECTION_VERSION,
            count = ONE_COUNT,
            entries = listOf(SectionEntry(chara, payload)),
        )

    private fun validSection(): ByteArray = wrapSection(CHARA_ZERO, machinePayload())

    private fun sectionFrame(version: Int, count: Int, entries: List<SectionEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(version)
            data.writeInt(count)
            entries.forEach { entry ->
                data.writeInt(entry.chara)
                data.writeInt(entry.payload.size)
                data.write(entry.payload)
            }
        }
        return out.toByteArray()
    }

    private fun machinePayload(
        mask: Int = 0,
        strengths: IntArray = intArrayOf(0, 0, 0, 0),
        version: Int = BodyStateCodec.PAYLOAD_VERSION,
        trailing: ByteArray = ByteArray(0),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(version)
            data.writeInt(mask)
            strengths.forEach { data.writeInt(it) }
            data.write(trailing)
        }
        return out.toByteArray()
    }

    private class SectionEntry(val chara: Int, val payload: ByteArray)

    private companion object {
        const val ZERO_STRENGTH = 0
        const val NEGATIVE_STRENGTH = -1
        const val OVER_MAX_STRENGTH = 101
        const val ABSURD_STRENGTH = 1_000
        const val FULL_STRENGTH = 100
        const val NEGATIVE_MASK = -1
        const val UNKNOWN_BIT = 1 shl 5
        const val NEGATIVE_TURNS = -1
        const val NEGATIVE_CHARA = -1
        const val CHARA_ZERO = 0
        const val ZERO_COUNT = 0
        const val ONE_COUNT = 1
        const val TWO_COUNT = 2
        const val BAD_VERSION = 999
        const val NEGATIVE_COUNT = -1
        const val HALF_DIVISOR = 2
        const val TRAILING_BYTE: Byte = 1
        const val EXISTING_STRENGTH = 50
        val EMPTY_BYTES = ByteArray(0)
    }
}
