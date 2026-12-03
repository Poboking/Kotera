package com.eratw.port.core.plugin

import com.eratw.port.core.fn.NativeParam
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * AI Chat 本机方法工厂的契约闸（core 侧纯 JVM，无 Android / 网络）。
 *
 * 钉死四件事：哨兵消解、出参回写、失败不抛、**失败只产错误码**（不产玩家文案、不带凭据）。
 */
class AiChatPluginMethodsTest {

    private class FakeTransport(
        private val reply: String = "【回复】",
        private val fail: AiChatFailure? = null,
    ) : ChatTransport {
        var lastCall: List<String>? = null
        override fun complete(endpoint: String, apiKey: String, model: String, prompt: String): String {
            lastCall = listOf(endpoint, apiKey, model, prompt)
            fail?.let { throw ChatTransportException(it, "invalid key", 401) }
            return reply
        }
    }

    private fun str(v: String) = NativeParam(isString = true, strValue = v)

    @Test
    fun `哨兵消解为宿主配置 三参分别取值`() {
        val cfg = AiChatConfig("https://real.example/v1", "sk-real-secret", "real-model")
        val transport = FakeTransport()
        val errors = mutableListOf<AiChatDiagnostic>()
        val impl = AiChatPluginMethods({ cfg }, transport, errors::add)

        impl.modelSet.execute(
            arrayOf(
                str(AiChatConfig.SENTINEL_PREFIX + "ai-chat"),
                str(AiChatConfig.SENTINEL_PREFIX + "settings"),
                str(AiChatConfig.SENTINEL_PREFIX + "settings"),
            ),
        )
        assertEquals(cfg, impl.currentConfig(), "三处哨兵都应换成宿主配置")

        val out = str("占位")
        impl.chat.execute(arrayOf(str("你好"), out))
        assertEquals("【回复】", out.strValue, "出参槽写入回复正文")
        assertEquals(
            listOf("https://real.example/v1", "sk-real-secret", "real-model", "你好"),
            transport.lastCall,
            "真实配置（非哨兵）透传给 transport",
        )
        assertTrue(errors.isEmpty(), "成功路径零诊断：$errors")
    }

    @Test
    fun `玩家配置过时语料字面值整组让位 烧死的作者默认值不得压过玩家`() {
        // 2026-12-03 实战反馈：老产物把官方补丁作者的 DeepSeek 默认 key / deepseek-flash
        // 字面传进 ModelSet，旧语义按字面用 → 测试连接成功、进游戏报 key 无效/无模型权限。
        val cfg = AiChatConfig("https://real.example/v1", "sk-real-secret", "real-model")
        val transport = FakeTransport()
        val impl = AiChatPluginMethods({ cfg }, transport)
        impl.modelSet.execute(
            arrayOf(
                str("https://api.deepseek.com/chat/completions"),
                str("sk-fc6f3fcb8dbb497f90a5796b4433ae55"),
                str("deepseek-flash"),
            ),
        )
        assertEquals(
            cfg,
            impl.currentConfig(),
            "玩家配置过（hasAnyField）就整组生效，语料字面值无论哨兵与否都不许掺进来",
        )
    }

    @Test
    fun `自定义提示词非空时追加到语料 prompt 末尾`() {
        // 移植版扩展项：PC 上只能手改 ERB，安卓版给玩家一个设置位。追加（非替换）：
        // 语料 prompt 的人设/状态/注意事项一个不动，玩家文本落在末尾（后置指令权重最高）。
        val cfg = AiChatConfig(
            endpoint = "https://real.example/v1",
            apiKey = "sk-real-secret",
            model = "real-model",
            promptExtra = "请用文言文写作。",
        )
        val transport = FakeTransport()
        val impl = AiChatPluginMethods({ cfg }, transport)
        val out = str("占位")
        impl.chat.execute(arrayOf(str("语料拼好的完整提示词"), out))

        assertEquals(
            "语料拼好的完整提示词\n请用文言文写作。",
            transport.lastCall?.get(3),
            "promptExtra 追加在语料 prompt 之后，换行分隔",
        )
        assertEquals("【回复】", out.strValue, "追加不改变成功路径的出参回写")
    }

    @Test
    fun `自定义提示词为空或纯空白时语料 prompt 原样发送`() {
        val cfg = AiChatConfig(
            endpoint = "https://real.example/v1",
            apiKey = "sk-real-secret",
            model = "real-model",
            promptExtra = "   \n  ",
        )
        val transport = FakeTransport()
        val impl = AiChatPluginMethods({ cfg }, transport)
        impl.chat.execute(arrayOf(str("语料拼好的完整提示词"), str("占位")))

        assertEquals(
            "语料拼好的完整提示词",
            transport.lastCall?.get(3),
            "空白 promptExtra 按没填处理，不得拼出尾随换行",
        )
    }

    @Test
    fun `promptExtra 不参与凭据裁决 只填提示词不算已配置`() {
        // isComplete / hasAnyField 只看凭据三字段：只填提示词时若误判「已配置」，
        // ModelSet 会整组让位给一把空 key，请求必 401。
        val cfg = AiChatConfig(endpoint = "", apiKey = "", model = "", promptExtra = "请用文言文写作。")
        assertFalse(cfg.isComplete, "只填提示词不算配置完整")
        assertFalse(cfg.hasAnyField, "只填提示词不算「配置过」，ModelSet 仍走语料兜底")
        assertFalse(AiChatConfig.EMPTY.copy(promptExtra = "x").isComplete)
    }

    @Test
    fun `兜底分支也带上自定义提示词 老包字面凭据不丢玩家的 prompt`() {
        // 老包（语料凭据是字面值）+ 玩家只填提示词没填凭据：走兜底分支时若漏带
        // promptExtra，玩家的自定义提示词会被静默丢掉（2026-12-03 自查发现）。
        val cfg = AiChatConfig(endpoint = "", apiKey = "", model = "", promptExtra = "请用文言文写作。")
        val transport = FakeTransport()
        val impl = AiChatPluginMethods({ cfg }, transport)
        impl.modelSet.execute(
            arrayOf(
                str("https://api.deepseek.com/chat/completions"),
                str("sk-corpus-baked"),
                str("deepseek-flash"),
            ),
        )
        val effective = impl.currentConfig()
        assertEquals("请用文言文写作。", effective.promptExtra, "兜底分支必须带上玩家的自定义提示词")
        assertEquals(
            "https://api.deepseek.com/chat/completions",
            effective.endpoint,
            "凭据仍按上游 PC 同形走语料字面值（玩家没配置）",
        )
    }

    @Test
    fun `玩家只配了部分字段也整组生效 不与语料字面值混拼`() {
        // 玩家 key + 作者模型名 = 403 陷阱，必须整组裁决：部分配置 → 不到 isComplete
        // → Chat 按 NOT_CONFIGURED 指路，而不是拿混合配置发一个注定失败的请求。
        val partial = AiChatConfig("https://real.example/v1", "sk-real-secret", "")
        val transport = FakeTransport()
        val errors = mutableListOf<AiChatDiagnostic>()
        val impl = AiChatPluginMethods({ partial }, transport, errors::add)
        impl.modelSet.execute(arrayOf(str("https://api.deepseek.com/c"), str("sk-fc6f"), str("deepseek-flash")))
        assertEquals(partial, impl.currentConfig(), "部分配置整组生效，模型名不许回落语料字面值")
        val out = str("旧对话")
        impl.chat.execute(arrayOf(str("你好"), out))
        assertEquals(1, errors.size)
        assertEquals(AiChatFailure.NOT_CONFIGURED, errors[0].failure, "缺模型名按未配置指路，不发混合请求")
        assertEquals(null, transport.lastCall, "混合配置不得发出去")
    }

    @Test
    fun `完全未配置时语料字面值兜底 老包兼容同上游`() {
        // 上游 PC 同形：玩家不配就只能用 ERH 烧死的值（作者 key / 模型）。
        val transport = FakeTransport()
        val impl = AiChatPluginMethods({ AiChatConfig.EMPTY }, transport)
        impl.modelSet.execute(arrayOf(str("https://custom.example/v1"), str("sk-custom"), str("custom-model")))
        assertEquals(
            AiChatConfig("https://custom.example/v1", "sk-custom", "custom-model"),
            impl.currentConfig(),
            "玩家完全没配置（EMPTY）→ 语料字面值兜底（老包兼容）",
        )
    }

    @Test
    fun `未配置时 Chat 不抛 出参清空且只给 NOT_CONFIGURED`() {
        val errors = mutableListOf<AiChatDiagnostic>()
        val transport = FakeTransport()
        val impl = AiChatPluginMethods({ AiChatConfig.EMPTY }, transport, errors::add)
        val out = str("旧对话")
        impl.chat.execute(arrayOf(str("你好"), out))
        assertEquals("", out.strValue, "缺省 clearOnError=true 时清空出参")
        assertEquals(1, errors.size)
        assertEquals(AiChatFailure.NOT_CONFIGURED, errors[0].failure)
        assertEquals("", errors[0].detail, "未配置不带任何技术细节（文案由 app 三语表出）")
        assertEquals(null, transport.lastCall, "未配置不得发起请求")
    }

    @Test
    fun `transport 失败不抛 apiKey 不进诊断`() {
        val secret = "sk-super-secret-key"
        val errors = mutableListOf<AiChatDiagnostic>()
        val transport = FakeTransport(fail = AiChatFailure.HTTP_STATUS)
        val impl = AiChatPluginMethods(
            { AiChatConfig("https://real.example/v1", secret, "m") },
            transport,
            errors::add,
        )
        impl.modelSet.execute(
            arrayOf(
                str(AiChatConfig.SENTINEL_PREFIX + "ai-chat"),
                str(AiChatConfig.SENTINEL_PREFIX + "settings"),
                str(AiChatConfig.SENTINEL_PREFIX + "settings"),
            ),
        )
        val out = str("旧对话")
        impl.chat.execute(arrayOf(str("你好"), out))
        assertEquals(1, errors.size)
        assertEquals(AiChatFailure.HTTP_STATUS, errors[0].failure, "失败码原样透传，不许改成 UNKNOWN")
        assertEquals(401, errors[0].httpStatus, "保留可诊断的状态码")
        assertFalse(errors[0].diagnostic.contains(secret), "API key 绝不能进诊断")
        assertFalse(errors[0].diagnostic.contains("https://"), "端点细节不进诊断")
        assertEquals("", out.strValue)
    }

    @Test
    fun `clearOnError 关闭时保留玩家已有对话`() {
        val impl = AiChatPluginMethods(
            { AiChatConfig.EMPTY },
            FakeTransport(),
            { },
            clearOnError = false,
        )
        val out = str("旧对话")
        impl.chat.execute(arrayOf(str("你好"), out))
        assertEquals("旧对话", out.strValue, "关掉清空时失败路径不写出参")
    }

    @Test
    fun `哨兵识别大小写不敏感 空配置不完整`() {
        assertTrue(AiChatConfig.isSentinel("NATIVE:SETTINGS"))
        assertTrue(AiChatConfig.isSentinel(" native:ai-chat "))
        assertFalse(AiChatConfig.isSentinel("https://real.example"))
        assertFalse(AiChatConfig.EMPTY.isComplete)
        assertFalse(AiChatConfig("https://x", "", "m").isComplete)
        assertTrue(AiChatConfig("https://x", "k", "m").isComplete)
        // hasAnyField = ModelSet 凭据优先级的裁决位：任一字段非空即「玩家配置过」。
        assertFalse(AiChatConfig.EMPTY.hasAnyField)
        assertTrue(AiChatConfig("", "k", "").hasAnyField)
        assertTrue(AiChatConfig("", "", "m").hasAnyField)
    }

    @Test
    fun `methods 工厂登记两个名字`() {
        val map = AiChatPluginMethods.methods(AiChatConfig.EMPTY, FakeTransport()) { }
        assertEquals(setOf("ModelSet", "Chat"), map.keys)
    }

    @Test
    fun `配置热生效 provider 换值后下一次 ModelSet 即取新值`() {
        // 模拟玩家在设置页改完配置：provider 指向可变快照，不重建适配器实例。
        var live = AiChatConfig("https://old.example/v1", "sk-old", "old-model")
        val transport = FakeTransport()
        val impl = AiChatPluginMethods({ live }, transport)
        val sentinel = arrayOf(
            str(AiChatConfig.SENTINEL_PREFIX + "ai-chat"),
            str(AiChatConfig.SENTINEL_PREFIX + "settings"),
            str(AiChatConfig.SENTINEL_PREFIX + "settings"),
        )
        impl.modelSet.execute(sentinel)
        assertEquals("https://old.example/v1", impl.currentConfig().endpoint)

        live = AiChatConfig("https://new.example/v1", "sk-new", "new-model")
        impl.modelSet.execute(sentinel)
        assertEquals(
            AiChatConfig("https://new.example/v1", "sk-new", "new-model"),
            impl.currentConfig(),
            "设置页保存后无需重开一局：下一次 ModelSet 必须取到新配置",
        )
        val out = str("")
        impl.chat.execute(arrayOf(str("你好"), out))
        assertEquals("https://new.example/v1", transport.lastCall?.get(0))
    }

    @Test
    fun `未先调 ModelSet 时 Chat 回落 provider 的最新配置`() {
        val transport = FakeTransport()
        val impl = AiChatPluginMethods({ AiChatConfig("https://fresh.example/v1", "sk-fresh", "m") }, transport)
        val out = str("")
        impl.chat.execute(arrayOf(str("你好"), out))
        assertEquals("【回复】", out.strValue)
        assertEquals("https://fresh.example/v1", transport.lastCall?.get(0), "兜底分支也必须用最新配置")
    }

    @Test
    fun `空 prompt 不发送请求 且给 EMPTY_PROMPT`() {
        val errors = mutableListOf<AiChatDiagnostic>()
        val transport = FakeTransport()
        val impl = AiChatPluginMethods(
            { AiChatConfig("https://x.example/v1", "k", "m") },
            transport,
            errors::add,
        )
        val out = str("旧对话")
        impl.chat.execute(arrayOf(str("   "), out))
        assertEquals(null, transport.lastCall, "空 prompt 不得发出去（只会换来 400，还会计费）")
        assertEquals(1, errors.size)
        assertEquals(AiChatFailure.EMPTY_PROMPT, errors[0].failure, "要说清为什么没发：${errors[0]}")
        assertEquals("", out.strValue, "失败路径照例清空出参")
    }

    @Test
    fun `超长回复按整字符截断 不留孤立代理`() {
        // 7999 个 'a' + 一个 emoji（2 个 char）：第 8000 个字符正好是代理对的高位，
        // 硬切会留下半个 emoji，写回引擎后显示成「?」。
        val reply = "a".repeat(7_999) + "\uD83D\uDE00" + "tail"
        val impl = AiChatPluginMethods(
            { AiChatConfig("https://x.example/v1", "k", "m") },
            FakeTransport(reply = reply),
        )
        val out = str("")
        impl.chat.execute(arrayOf(str("你好"), out))
        assertEquals(7_999, out.strValue.length, "截断必须退一格保住代理对")
        assertFalse(out.strValue.last().isHighSurrogate())
        assertFalse(out.strValue.last().isLowSurrogate())
    }

    @Test
    fun `出参槽缺失给 BAD_ARGUMENT 而不是静默丢结果`() {
        val errors = mutableListOf<AiChatDiagnostic>()
        val impl = AiChatPluginMethods(
            { AiChatConfig("https://x.example/v1", "k", "m") },
            FakeTransport(),
            errors::add,
        )
        impl.chat.execute(arrayOf(str("你好")))
        assertEquals(1, errors.size)
        assertEquals(AiChatFailure.BAD_ARGUMENT, errors[0].failure)
    }
}
