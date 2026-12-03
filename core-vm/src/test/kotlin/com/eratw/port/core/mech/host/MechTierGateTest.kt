package com.eratw.port.core.mech.host

import com.eratw.port.core.mech.MechanicCatalog
import com.eratw.port.core.mech.MechanicTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 档位闸与注册表（契约 `CONTRACT-HIMERA-W2` 的 §3-M0 装配面）。
 *
 * 这一组钉的是**装配期的 fail-closed 口径**：未知 id 恒 `NONE`、指向已消失机制的覆盖项
 * 被丢弃并可见、档位文本坏掉时不清空玩家已调好的档位。
 */
class MechTierGateTest {
    private fun catalog(): MechanicCatalog = MechanicCatalog.of(
        FakeMechanic("mech.a", defaultTier = MechanicTier.STANDARD),
        FakeMechanic("mech.b", defaultTier = MechanicTier.LIGHT),
        FakeMechanic("mech.c", defaultTier = MechanicTier.NONE),
    )

    @Test
    fun `缺省档来自 catalog 且保持注册序`() {
        val gate = MechTierGate.fromCatalog(catalog())
        assertEquals(listOf("mech.a", "mech.b", "mech.c"), gate.snapshot().keys.toList())
        assertEquals(MechanicTier.STANDARD, gate.tierOf("mech.a"))
        assertEquals(MechanicTier.LIGHT, gate.tierOf("mech.b"))
        assertFalse(gate.isEnabled("mech.c"))
        assertEquals(listOf("mech.a", "mech.b"), gate.enabledIds())
    }

    @Test
    fun `未知 id 恒 NONE`() {
        val gate = MechTierGate.fromCatalog(catalog())
        assertEquals(MechanicTier.NONE, gate.tierOf("mech.ghost"))
        assertFalse(gate.isEnabled("mech.ghost"))
        assertEquals(0.0, gate.weightScale("mech.ghost"))
    }

    @Test
    fun `覆盖生效且不污染原实例`() {
        val base = MechTierGate.fromCatalog(catalog())
        val intense = base.withOverride("mech.a", MechanicTier.INTENSE)
        assertEquals(MechanicTier.INTENSE, intense.tierOf("mech.a"))
        assertEquals(1.6, intense.weightScale("mech.a"))
        assertEquals(MechanicTier.STANDARD, base.tierOf("mech.a"), "改档必须返回新实例（不可变）")
        assertEquals(MechanicTier.STANDARD, intense.withoutOverride("mech.a").tierOf("mech.a"))
    }

    @Test
    fun `指向已消失机制的覆盖项被丢弃且可见`() {
        val gate = MechTierGate.fromCatalog(
            catalog(),
            overrides = mapOf("mech.a" to MechanicTier.LIGHT, "mech.retired" to MechanicTier.INTENSE),
        )
        assertEquals(MechanicTier.LIGHT, gate.tierOf("mech.a"))
        assertEquals(setOf("mech.retired"), gate.droppedOverrides.keys)
        assertEquals(setOf("mech.a"), gate.overrides().keys)
        assertEquals(gate, gate.withOverride("mech.retired", MechanicTier.NONE), "幽灵覆盖不许生效")
    }

    @Test
    fun `空闸任何 id 都关`() {
        assertEquals(MechanicTier.NONE, MechTierGate.EMPTY.tierOf("mech.a"))
        assertTrue(MechTierGate.EMPTY.enabledIds().isEmpty())
    }

    @Test
    fun `注册表改档与还原`() {
        val store = MechanicCatalogStore(catalog())
        assertEquals(MechanicTier.STANDARD, store.tierOf("mech.a"))
        assertTrue(store.setTier("mech.a", MechanicTier.INTENSE))
        assertFalse(store.setTier("mech.a", MechanicTier.INTENSE), "同值不算改（要能区分点了没反应）")
        assertFalse(store.setTier("mech.ghost", MechanicTier.INTENSE), "未知 id 不许造覆盖")
        assertTrue(store.resetTier("mech.a"))
        assertEquals(MechanicTier.STANDARD, store.tierOf("mech.a"))
    }

    @Test
    fun `档位文本只写覆盖项且能读回`() {
        val store = MechanicCatalogStore(catalog())
        store.setTier("mech.b", MechanicTier.INTENSE)
        val text = String(store.encodeTiers(), Charsets.UTF_8)
        assertEquals("HMRTIER1\nmech.b\tINTENSE\n", text, "只写覆盖项（缺省档不进文本）")

        val restored = MechanicCatalogStore(catalog())
        assertEquals(1, restored.applyTiers(store.encodeTiers()))
        assertEquals(MechanicTier.INTENSE, restored.tierOf("mech.b"))
        assertEquals(0, restored.lastSkippedTierLines)
    }

    @Test
    fun `坏行与未知 id 跳过并计数`() {
        val store = MechanicCatalogStore(catalog())
        val text = "HMRTIER1\nmech.a\tLIGHT\nmech.ghost\tINTENSE\nmech.b\tNOT_A_TIER\nbroken-line\n"
        assertEquals(1, store.applyTiers(text.toByteArray(Charsets.UTF_8)))
        assertEquals(MechanicTier.LIGHT, store.tierOf("mech.a"))
        assertEquals(MechanicTier.LIGHT, store.tierOf("mech.b"), "坏档位名不许改档")
        assertEquals(3, store.lastSkippedTierLines)
    }

    @Test
    fun `头行缺失整份不生效`() {
        val store = MechanicCatalogStore(catalog())
        store.setTier("mech.a", MechanicTier.INTENSE)
        assertEquals(0, store.applyTiers("mech.a\tNONE\n".toByteArray(Charsets.UTF_8)))
        assertEquals(MechanicTier.INTENSE, store.tierOf("mech.a"), "设置文件坏了不许清空玩家的档位")
    }
}
