package com.kotera.port.core.vars

import com.kotera.port.l3.StateHash
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * fix-varcapacity：角色表翻倍预留的**空尾钳制**面。
 *
 * 钉三件事：
 * 1. 建角色仍走 2× 翻倍（1→2→4→…→128 的完整阶梯一个字节不动）；
 * 2. 翻倍得到的空尾被钳到 `RESERVE_TAIL_BUDGET_BYTES / rowBytes` 行内 —— 这是移植侧多出
 *    原版的一笔（原版 `List<CharacterData>` 翻倍只预留引用位），避免一次翻倍为不存在的角色
 *    预留整行结构；
 * 3. 容量不进 `StateHash`（真跑哈希对照，不是只写断言）：同一可观测终态、**不同扩容历史**
 *    求得的 digest 逐值相等 ⇒ 「缩尾对脚本与存档不可见」的直接证据。
 */
class CharacterTableReserveTest {

    private fun idx(vararg v: Long) = v

    private fun budgetRows(table: CharacterTable): Int =
        (CharacterTable.RESERVE_TAIL_BUDGET_BYTES / table.rowBytes()).coerceAtLeast(1L).toInt()

    @Test
    fun `建角色仍是 2 倍翻倍 阶梯 1 到 128 逐字不变`() {
        val s = VariableStore(initialCharaCapacity = 1)
        val caps = ArrayList<Int>()
        repeat(128) {
            s.addPseudoCharacter()
            caps += s.characters.allocatedCapacity
        }
        // 阶梯形状：每次越界恰好 ×2（预算尾行数足够覆盖 ≤128 的整段翻倍，阶梯不受影响）。
        assertEquals(listOf(1, 2, 4, 8, 16, 32, 64, 128), caps.distinct(), "翻倍阶梯被钳制改形")
        assertEquals(2, caps[1]); assertEquals(4, caps[2]); assertEquals(8, caps[4])
        assertEquals(16, caps[8]); assertEquals(32, caps[16]); assertEquals(64, caps[32])
        assertEquals(128, caps[64])
    }

    @Test
    fun `空尾按字节预算钳制在第 129 个角色生效`() {
        val s = VariableStore(initialCharaCapacity = 1)
        repeat(129) { s.addPseudoCharacter() }
        val table = s.characters
        assertEquals(129, table.count)
        val b = budgetRows(table)
        val expectedCap = 129 + minOf(127, b)
        assertEquals(expectedCap, table.allocatedCapacity, "翻倍应被钳到 needed + 空尾预算")
        val tail = table.allocatedCapacity - table.count
        assertEquals(minOf(127, b), tail)
        assertEquals(129 + tail, table.allocatedCapacity)
        assertTrue(
            tail.toLong() * table.rowBytes() <= CharacterTable.RESERVE_TAIL_BUDGET_BYTES,
            "空尾字节超过预算：${tail * table.rowBytes()} > ${CharacterTable.RESERVE_TAIL_BUDGET_BYTES}",
        )
    }

    @Test
    fun `钳制后继续建角色 翻倍按阶梯推进且尾部不越预算`() {
        val s = VariableStore(initialCharaCapacity = 1)
        repeat(129) { s.addPseudoCharacter() }
        val table = s.characters
        val b = budgetRows(table)
        val cap1 = table.allocatedCapacity
        assertEquals(129 + minOf(127, b), cap1)
        repeat(cap1 - 129) { s.addPseudoCharacter() }
        assertEquals(cap1, s.characters.count)
        // 越界：翻倍 2*cap1，空尾 = cap1 - 1，钳到预算 b ⇒ needed + min(cap1 - 1, b)。
        s.addPseudoCharacter()
        val cap2 = s.characters.allocatedCapacity
        val cnt2 = s.characters.count
        assertEquals(cnt2 + minOf(cap1 - 1, b), cap2)
        // 全程空尾不超过字节预算折算的行数：推进到 400 抽查。
        while (s.characters.count < 400) s.addPseudoCharacter()
        val cap = s.characters.allocatedCapacity
        val cnt = s.characters.count
        assertTrue(cap - cnt <= budgetRows(s.characters), "空尾 ${cap - cnt} 越预算上限 $b")
    }

    @Test
    fun `钳制扩容后按 角色号与下标 读写逐字不变`() {
        val s = VariableStore(initialCharaCapacity = 1)
        repeat(200) { i ->
            s.addPseudoCharacter()
            s.writeInt("NO", idx(i.toLong()), (i * 3 + 1).toLong())
            s.writeInt("CFLAG", idx(i.toLong(), 3), (i * 7).toLong())
        }
        // 越界扩容（含钳制路径）+ 收缩历史：中间态逐格复核。
        val snapshot = ArrayList<Long>()
        for (i in 0 until 200) snapshot += s.readInt("NO", idx(i.toLong()))
        repeat(100) { s.addPseudoCharacter() }
        repeat(100) { k -> s.deleteCharacter(299L - k) }
        for (i in 0 until 200) {
            assertEquals((i * 3 + 1).toLong(), s.readInt("NO", idx(i.toLong())), "NO:$i 漂移")
            assertEquals(snapshot[i], s.readInt("NO", idx(i.toLong())))
            assertEquals((i * 7).toLong(), s.readInt("CFLAG", idx(i.toLong(), 3)), "CFLAG:$i:3 漂移")
        }
        assertEquals(200, s.characters.count)
        assertTrue(s.characters.allocatedCapacity >= 200)
    }

    @Test
    fun `StateHash 只看得到 count 以内的行 看不到容量`() {
        // 轮 A：130 只角色（扩容历史停在预算钳制档）。
        val a = VariableStore(initialCharaCapacity = 1)
        repeat(130) { i ->
            a.addPseudoCharacter()
            a.writeInt("NO", idx(i.toLong()), (i + 1).toLong())
            a.writeInt("CFLAG", idx(i.toLong(), 2), (i * 5).toLong())
        }
        // 轮 B：同一终态，但多走一段「超过 A 当前容量后再删回」的扩容历史（容量被推得更远）。
        // 16 MiB 字节预算下 stock 列宽可能已经容纳 256 行空尾，固定 +100 不再保证触发扩容；
        // 按 A 的实际容量动态多建 capA - 129 行即可必然越过 A 的容量。
        val capA = a.characters.allocatedCapacity
        val extra = capA - 130 + 1
        val b = VariableStore(initialCharaCapacity = 1)
        repeat(130) { i ->
            b.addPseudoCharacter()
            b.writeInt("NO", idx(i.toLong()), (i + 1).toLong())
            b.writeInt("CFLAG", idx(i.toLong(), 2), (i * 5).toLong())
        }
        repeat(extra) { b.addPseudoCharacter() }
        repeat(extra) { k -> b.deleteCharacter((130 + extra - 1 - k).toLong()) }

        // 前提自证：两轮**容量确实不同**，可观测行逐格相同 —— 否则这条哈希对照什么都没测。
        assertNotEquals(a.characters.allocatedCapacity, b.characters.allocatedCapacity,
            "两轮扩容历史没拉开容量差，对照失效")
        for (i in 0 until 130) {
            assertEquals(a.readInt("NO", idx(i.toLong())), b.readInt("NO", idx(i.toLong())))
            assertEquals(a.readInt("CFLAG", idx(i.toLong(), 2)), b.readInt("CFLAG", idx(i.toLong(), 2)))
        }

        val da = StateHash.digest(a)
        val db = StateHash.digest(b)
        assertEquals(emptyList(), da.errors, "轮 A 渲染报错：${da.errors}")
        assertEquals(emptyList(), db.errors, "轮 B 渲染报错：${db.errors}")
        assertEquals(da.total, db.total, "容量不同必须不动状态哈希（不纳入项 6），实差首簇=" + da.firstDiffCluster(db))
        assertEquals(null, da.firstDiffCluster(db), "出现首个差异簇：" + da.firstDiffCluster(db))
    }
}
