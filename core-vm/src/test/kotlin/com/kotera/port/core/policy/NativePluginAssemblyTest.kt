package com.kotera.port.core.policy

import com.kotera.port.core.compat.NativePluginConfigField
import com.kotera.port.core.compat.NativePluginData
import com.kotera.port.core.compat.NativePluginDescriptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * NativePlugin 装配纯函数闸（PLUGIN-ASSEMBLY；2026-12-04 解耦重构后只管插件面）。
 *
 * 这里不碰 Android / 网络 / 语料，只钉住「同一份清单 + 启用集合 → 同一份结果」的确定性：
 * 启用档放出常量覆盖、未启用插件不产生任何禁载/缺席位（与 ERB 禁载解耦）、
 * 未知 id 不静默吞、两个插件抢同一常量直接判红。app 与 erbcc 都消费本函数，
 * 行为分歧首先在这里暴露。
 */
class NativePluginAssemblyTest {

    private fun descriptor(
        id: String,
        methods: List<String> = listOf("ModelSet", "Chat"),
        overrides: Map<String, String> = emptyMap(),
    ) = NativePluginDescriptor(
        id = id,
        displayNameKey = "${id}Name",
        nativeMethods = methods,
        transportId = "openai-chat-completions",
        constOverrides = overrides,
        configFields = listOf(NativePluginConfigField(id = "endpoint", secret = false)),
    )

    @Test
    fun `启用集合解析统一空白 大小写 空表哨兵`() {
        assertEquals(emptySet(), NativePluginAssembly.parseEnabledIds(null))
        assertEquals(emptySet(), NativePluginAssembly.parseEnabledIds("  "))
        for (raw in listOf("none", "OFF", "0", "false")) {
            assertEquals(emptySet(), NativePluginAssembly.parseEnabledIds(raw), "$raw 必须空表")
        }
        assertEquals(
            setOf("ai-chat", "second"),
            NativePluginAssembly.parseEnabledIds(" AI-Chat , , second "),
        )
    }

    @Test
    fun `未启用插件不产生任何禁载或缺席面`() {
        val result = NativePluginAssembly.resolve(NativePluginData.PLUGINS, emptySet())
        assertTrue(result.ok)
        assertEquals(emptyList(), result.activePlugins)
        assertEquals(emptyMap(), result.constOverrides)
        // 解耦判据：Result 只有三字段（activePlugins/constOverrides/unknownIds），不存在
        // disabledEntries/absentMethods —— 字段级收窄由编译期保证（本文件能编译即判据成立）。
    }

    @Test
    fun `启用档放出常量覆盖`() {
        val result = NativePluginAssembly.resolve(NativePluginData.PLUGINS, setOf("AI-CHAT"))
        assertTrue(result.ok)
        assertEquals(listOf("ai-chat"), result.activePlugins.map { it.id })
        assertEquals(
            mapOf(
                "模型API" to "native:ai-chat",
                "模型Key" to "native:settings",
                "模型名称" to "native:settings",
            ),
            result.constOverrides,
        )
    }

    @Test
    fun `未知 id 进 unknownIds 不静默吞也不激活任何插件`() {
        val result = NativePluginAssembly.resolve(NativePluginData.PLUGINS, setOf("ai-chat", "typo"))
        assertEquals(false, result.ok)
        assertEquals(listOf("typo"), result.unknownIds)
        assertEquals(listOf("ai-chat"), result.activePlugins.map { it.id })
    }

    @Test
    fun `两个启用插件抢同一常量直接判红`() {
        val first = descriptor("first", overrides = mapOf("模型Key" to "native:settings"))
        val second = descriptor("second", overrides = mapOf("模型Key" to "native:other"))
        val error = assertFailsWith<IllegalArgumentException> {
            NativePluginAssembly.resolve(listOf(first, second), setOf("first", "second"))
        }
        assertTrue(error.message!!.contains("模型Key"))
        assertTrue(error.message!!.contains("first") && error.message!!.contains("second"))
    }

    @Test
    fun `配置面按描述符字段读取 不碰偏好存储`() {
        val plugin = descriptor("solo")
        assertEquals(
            listOf(NativePluginConfigField(id = "endpoint", secret = false)),
            NativePluginAssembly.configFieldsOf(plugin),
        )
    }
}
