package com.kotera.port.modapi

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * v23 能力位协商面的作者侧契约闸（:himera-api，纯 JVM、零 core 依赖）。
 *
 * 钉三件事：
 * 1. [ModApiCapability] 的取值全集与**声明序**属 ABI 的一部分 —— 顺序变 = 拒载文案与缺失位列表
 *    的稳定序变，作者侧与诊断面的断言会跟着乱；
 * 2. [ModApi.ALL_CAPABILITIES] 是枚举全集的只读投影（作者自查 `requiredCapabilities ⊆` 它）；
 * 3. [EraMod.requiredCapabilities] 缺省空集 = 不协商（v22 及更早编译的 mod 逐位不变），
 *    以及 v23 另两面（[ReservationKey] 工厂 / [TimingScopes] 常量与拼接器）的形状。
 *
 * 「声明集 vs 宿主真实接线集」的装载期判定在 :core-vm 的 ModCapabilityGateTest；本模块不依赖
 * core，故只钉作者面形状。
 */
class ModApiCapabilityTest {

    /** 最小可实现 mod：只实现四个必需生命周期，其余走接口缺省。 */
    private class MinimalMod(
        override val requiredCapabilities: Set<ModApiCapability> = emptySet(),
    ) : EraMod {
        override fun onLoad(context: ModContext) = Unit

        override fun onEnable() = Unit

        override fun onDisable() = Unit

        override fun onUnload() = Unit
    }

    @Test
    fun `能力位全集是二十三项且声明序即稳定序`() {
        val expected = listOf(
            "CORE", "HOOKS", "EVENTS", "INTERACTIONS", "ACTIONS", "ROSTER", "STORAGE",
            "SETTINGS", "SERVICES", "RESOURCES", "STRINGS", "AUDIO", "UI_SURFACE",
            "DURABLE_STORY", "TIMING", "RENDER", "KOJO_ROUTE", "LEXICON", "MILESTONES",
            "CHARACTER_READ", "ERA_CALL", "CHARACTER_WRITE", "ARRAY_WRITE",
        )
        assertEquals(expected.size, ModApiCapability.entries.size)
        assertEquals(expected, ModApiCapability.entries.map { it.name })
        assertEquals(expected.size, ModApiCapability.entries.toSet().size)
    }

    @Test
    fun `ALL_CAPABILITIES 是枚举全集的只读投影`() {
        assertEquals(ModApiCapability.entries.toSet(), ModApi.ALL_CAPABILITIES)
        assertEquals(ModApiCapability.entries.size, ModApi.ALL_CAPABILITIES.size)
        assertTrue(ModApi.ALL_CAPABILITIES.containsAll(MinimalMod().requiredCapabilities))
    }

    @Test
    fun `requiredCapabilities 缺省空集即不协商`() {
        assertTrue(MinimalMod().requiredCapabilities.isEmpty())
        val declaring = MinimalMod(
            requiredCapabilities = linkedSetOf(ModApiCapability.TIMING, ModApiCapability.AUDIO),
        )
        assertEquals(
            setOf(ModApiCapability.TIMING, ModApiCapability.AUDIO),
            declaring.requiredCapabilities,
        )
    }

    @Test
    fun `forChara 把实体 raw 十进制串与 KIND_CHARA 拼成契约键`() {
        assertEquals("chara", ReservationKey.KIND_CHARA)
        val entity = EntityId(42L)
        val claim = ReservationKey.forChara(entity)
        assertEquals(ReservationKey.KIND_CHARA, claim.kind)
        assertEquals("42", claim.key)
        assertEquals(claim, ReservationKey("chara", entity.raw.toString()))
        assertEquals(claim.hashCode(), ReservationKey("chara", "42").hashCode())
    }

    @Test
    fun `forChara 拒绝空实体而不是静默造一个锁不住任何槽的键`() {
        assertThrows<IllegalArgumentException> { ReservationKey.forChara(EntityId.NULL) }
    }

    @Test
    fun `custom 与直接构造逐位等价且保留非空校验`() {
        assertEquals(ReservationKey("slot", "2"), ReservationKey.custom("slot", "2"))
        assertThrows<IllegalArgumentException> { ReservationKey.custom("", "2") }
        assertThrows<IllegalArgumentException> { ReservationKey.custom("slot", " ") }
    }

    @Test
    fun `TimingScopes 常量表与引擎测量点同字面量`() {
        assertEquals("lifecycle.onLoad", TimingScopes.LIFECYCLE_ON_LOAD)
        assertEquals("lifecycle.onEnable", TimingScopes.LIFECYCLE_ON_ENABLE)
        assertEquals("lifecycle.onDisable", TimingScopes.LIFECYCLE_ON_DISABLE)
        assertEquals("lifecycle.onUnload", TimingScopes.LIFECYCLE_ON_UNLOAD)
        assertEquals("lifecycle.onNewGame", TimingScopes.LIFECYCLE_ON_NEW_GAME)
        assertEquals("lifecycle.onSaveLoaded", TimingScopes.LIFECYCLE_ON_SAVE_LOADED)
        assertEquals("tick", TimingScopes.TICK)
        assertEquals("hook.", TimingScopes.PREFIX_HOOK)
        assertEquals("event.", TimingScopes.PREFIX_EVENT)
        assertEquals("interaction.", TimingScopes.PREFIX_INTERACTION)
        assertEquals("decision.", TimingScopes.PREFIX_DECISION)
        assertEquals("phase.", TimingScopes.PREFIX_PHASE)
        assertEquals("job.", TimingScopes.PREFIX_JOB)
    }

    @Test
    fun `TimingScopes author 拼 author 前缀且拒绝空白段`() {
        assertEquals("author.mod.a.craft", TimingScopes.author("mod.a", "craft"))
        assertThrows<IllegalArgumentException> { TimingScopes.author("", "craft") }
        assertThrows<IllegalArgumentException> { TimingScopes.author("  ", "craft") }
        assertThrows<IllegalArgumentException> { TimingScopes.author("mod.a", "") }
        assertThrows<IllegalArgumentException> { TimingScopes.author("mod.a", " ") }
    }
}
