package com.kotera.port.core.plugin

import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.host.async.AsyncCallContext
import com.kotera.port.core.host.async.AsyncNativeMethod
import com.kotera.port.core.host.async.NeverCancelled
import com.kotera.port.core.host.async.StreamSink
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 261220 AI 对话补丁 18 个原生方法的定向测试。
 *
 * 钉的语义全部来自上游 DLL 反编译（`ChatCallSharp.dll` v2.2 / `HttpSharp.dll` v1.1 /
 * `AiKeyProtect.dll` v1.0）与 261220 ERB 调用点，重点：
 * 1. 方法名集合与账本 18 项逐字一致；
 * 2. `ModelSet` / `Chat`：OpenAI 与自定义端点两种请求体、端点解析（`/v1` 补全）、
 *    回复提取顺序、`LastStatus`（HTTP 状态码透出 402）/ `LastError`、失败清空出参；
 * 3. `JsonEncode` / `JsonGet` / `JsonCount` / `RegexGet` / `Replace` 的取值与失败状态；
 * 4. `HttpHeader` / `HttpGet` / `HttpPostDownload` / `HttpStatus` / `HttpError` 会话语义；
 * 5. `AiKeySeal` 往返校验、`AiKeyUnprotect` fail-closed、`AiKeySelfTest` 文本结构、
 *    `AiDefaultConfig` 内置配置解析与 XOR 混淆 key 解码；
 * 6. 旧版 7+ 参 `Chat` 的附加字段回填与出参槽声明。
 */
class AiChatNativeMethodsTest {

    // ------------------------------------------------------------------ 测试替身

    private class FakeHttp : PluginHttpPort {
        val requests = mutableListOf<PluginHttpRequest>()
        var responder: (PluginHttpRequest) -> PluginHttpResult = { PluginHttpResult(httpStatus = 200, body = "{}") }

        override fun request(spec: PluginHttpRequest): PluginHttpResult {
            requests += spec
            return responder(spec)
        }
    }

    private class FakeVault : PluginKeyVaultPort {
        var sealFails = false
        var unprotectBroken = false

        override fun seal(plain: String): String =
            if (sealFails) "" else "ENC(" + plain.reversed() + ")"

        override fun unprotect(cipher: String): String = when {
            unprotectBroken -> ""
            !cipher.startsWith("ENC(") || !cipher.endsWith(")") -> ""
            else -> cipher.substring(4, cipher.length - 1).reversed()
        }
    }

    private class FakeBuiltin(var text: String? = null) : PluginBuiltinConfigPort {
        override fun readText(): String? = text
    }

    private class RecordingContext : AsyncCallContext {
        val chunks = StringBuilder()
        override val token = NeverCancelled
        override val stream = object : StreamSink {
            override fun emit(chunk: String) {
                chunks.append(chunk)
            }

            override fun finish(finalText: String?) = Unit
        }
        override val deadlineMs: Long = Long.MAX_VALUE
        override fun diagnostics(line: String) = Unit
    }

    private class Fixture(
        val http: FakeHttp = FakeHttp(),
        val vault: FakeVault = FakeVault(),
        val builtin: FakeBuiltin = FakeBuiltin(),
    ) {
        val methods: Map<String, NativeMethod> = AiChatNativeMethods(http, vault, builtin).methods()
        val chatAsync: AsyncNativeMethod get() = methods.getValue("Chat") as AsyncNativeMethod

        fun call(name: String, vararg args: NativeParam) {
            methods.getValue(name).execute(arrayOf(*args))
        }
    }

    private fun str(value: String = "") = NativeParam(isString = true, strValue = value)

    private fun int(value: Long = 0L) = NativeParam(isString = false, intValue = value)

    private fun runChat(fixture: Fixture, args: Array<NativeParam>): RecordingContext {
        val ctx = RecordingContext()
        runSuspend { fixture.chatAsync.run(args, ctx) }
        return ctx
    }

    private fun runSuspend(block: suspend () -> Unit) {
        var done = false
        block.startCoroutine(
            object : Continuation<Unit> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Unit>) {
                    result.getOrThrow()
                    done = true
                }
            },
        )
        assertTrue(done, "测试用 suspend 块不应真挂起")
    }

    private fun statusOf(fixture: Fixture): Long {
        val out = int()
        fixture.call("LastStatus", out)
        return out.intValue
    }

    private fun lastErrorOf(fixture: Fixture): String {
        val out = str()
        fixture.call("LastError", out)
        return out.strValue
    }

    private fun httpStatusOf(fixture: Fixture): Long {
        val out = int()
        fixture.call("HttpStatus", out)
        return out.intValue
    }

    private fun httpErrorOf(fixture: Fixture): String {
        val out = str()
        fixture.call("HttpError", out)
        return out.strValue
    }

    // ------------------------------------------------------------------ 方法表

    @Test
    fun `方法表与账本 18 项逐字一致`() {
        val expected = setOf(
            "ModelSet", "Chat", "LastStatus", "LastError", "RegexGet", "Replace",
            "JsonEncode", "JsonGet", "JsonCount", "HttpHeader", "HttpGet", "HttpStatus",
            "HttpError", "HttpPostDownload", "AiKeySeal", "AiKeyUnprotect", "AiKeySelfTest",
            "AiDefaultConfig",
        )
        assertEquals(expected, Fixture().methods.keys)
    }

    // ------------------------------------------------------------------ ModelSet / Chat

    @Test
    fun `ModelSet 与 Chat 走 OpenAI 端点并解析回复`() {
        val f = Fixture()
        f.http.responder = {
            PluginHttpResult(
                httpStatus = 200,
                body = """{"choices":[{"message":{"content":"角色台词"}}]}""",
            )
        }
        val api = str("https://api.example.com/v1/chat/completions")
        val key = str("  sk-test  ")
        val model = str("  model-x  ")
        f.call("ModelSet", api, key, model)
        assertEquals(0L, statusOf(f))
        assertEquals("", lastErrorOf(f))

        val prompt = str("你好")
        val out = str("旧内容")
        val ctx = runChat(f, arrayOf(prompt, out))
        assertEquals("角色台词", out.strValue)
        assertEquals("角色台词", ctx.chunks.toString())
        assertEquals(0L, statusOf(f))
        assertEquals("", lastErrorOf(f))

        val req = f.http.requests.single()
        assertEquals("POST", req.method)
        assertEquals("https://api.example.com/v1/chat/completions", req.url)
        assertEquals("Bearer sk-test", req.headers["Authorization"])
        assertEquals(120_000L, req.timeoutMs)
        val body = PluginJsonCodec.parse(req.body.orEmpty()) as PluginJson.Obj
        assertEquals("model-x", (body.members["model"] as PluginJson.Str).value)
        val messages = body.members["messages"] as PluginJson.Arr
        val message = messages.items.single() as PluginJson.Obj
        assertEquals("user", (message.members["role"] as PluginJson.Str).value)
        assertEquals("你好", (message.members["content"] as PluginJson.Str).value)
    }

    @Test
    fun `Chat HTTP 非 2xx 透出状态码并清空出参`() {
        val f = Fixture()
        f.http.responder = {
            PluginHttpResult(httpStatus = 402, reasonPhrase = "Payment Required", body = """{"error":"quota"}""")
        }
        f.call("ModelSet", str("https://api.example.com/chat/completions"), str("k"), str("m"))
        val out = str("旧内容")
        runChat(f, arrayOf(str("hi"), out))
        assertEquals("", out.strValue)
        assertEquals(402L, statusOf(f))
        assertTrue(lastErrorOf(f).contains("HTTP 402"))
        assertTrue(lastErrorOf(f).contains("quota"))
    }

    @Test
    fun `Chat 传输失败状态为 1 且错误文本来自端口`() {
        val f = Fixture()
        f.http.responder = { PluginHttpResult(error = "connect failed") }
        f.call("ModelSet", str("https://api.example.com/chat/completions"), str("k"), str("m"))
        val out = str("旧内容")
        runChat(f, arrayOf(str("hi"), out))
        assertEquals("", out.strValue)
        assertEquals(1L, statusOf(f))
        assertEquals("connect failed", lastErrorOf(f))
    }

    @Test
    fun `Chat 端点解析 自定义协议与 v1 补全`() {
        val f = Fixture()
        f.http.responder = { PluginHttpResult(httpStatus = 200, body = """{"content":"自定义回复"}""") }
        f.call("ModelSet", str("http://127.0.0.1:9000/chat"), str(""), str(""))
        val out1 = str()
        runChat(f, arrayOf(str("hello"), out1))
        assertEquals("自定义回复", out1.strValue)
        val req1 = f.http.requests.single()
        assertEquals("http://127.0.0.1:9000/chat", req1.url)
        val body1 = PluginJsonCodec.parse(req1.body.orEmpty()) as PluginJson.Obj
        assertEquals("hello", (body1.members["message"] as PluginJson.Str).value)
        assertTrue(!body1.members.containsKey("messages"))
        assertTrue(!req1.headers.containsKey("Authorization"))

        f.http.responder = { PluginHttpResult(httpStatus = 200, body = """{"response":"r"}""") }
        f.call("ModelSet", str("https://api.example.com/v1/"), str("k"), str(""))
        val out2 = str()
        runChat(f, arrayOf(str("hi"), out2))
        assertEquals("r", out2.strValue)
        assertEquals("https://api.example.com/v1/chat/completions", f.http.requests.last().url)
    }

    @Test
    fun `ModelSet 选项非法保留旧状态并置 2`() {
        val f = Fixture()
        f.call("ModelSet", str("https://x/chat/completions"), str("k"), str("m"), str("{bad"))
        assertEquals(2L, statusOf(f))
        assertTrue(lastErrorOf(f).contains("ModelSet:"))
        f.call("ModelSet", str("https://x/chat/completions"), str("k"), str("m"), str("[1]"))
        assertEquals(2L, statusOf(f))
        assertTrue(lastErrorOf(f).contains("JSON 对象"))
        f.call("ModelSet", str("https://x/chat/completions"))
        assertEquals(2L, statusOf(f))
        assertTrue(lastErrorOf(f).contains("至少需要 api 和 key"))
    }

    @Test
    fun `Chat 旧版 7 参回填字段与出参槽声明`() {
        val f = Fixture()
        f.http.responder = {
            PluginHttpResult(
                httpStatus = 200,
                body = """{"choices":[{"message":{"content":"hi"}}],""" +
                    """"favor":"10","trust":"5","command_exists":"1","command_type":"a","disgust":"0"}""",
            )
        }
        f.call("ModelSet", str("https://x/chat/completions"), str("k"), str("m"))
        val args = arrayOf(str("p"), str(), str(), str(), str(), str(), str())
        assertEquals(listOf(1, 2, 3, 4, 5, 6), f.chatAsync.outParamIndices(args).toList())
        runChat(f, args)
        assertEquals("hi", args[1].strValue)
        assertEquals(listOf("10", "5", "1", "a", "0"), args.slice(2..6).map { it.strValue })
        assertEquals(listOf(1), f.chatAsync.outParamIndices(arrayOf(str("p"), str())).toList())
    }

    // ------------------------------------------------------------------ JSON / 正则 / 替换

    @Test
    fun `JsonEncode 与 JsonGet JsonCount 语义`() {
        val f = Fixture()
        val encoded = str()
        f.call("JsonEncode", str("a\"b\\c\n中"), encoded)
        assertEquals("\"a\\\"b\\\\c\\n中\"", encoded.strValue)
        assertEquals(0L, statusOf(f))

        val json = """{"data":[{"id":"m-0"},{"id":"m-1"}],"obj":{"a":1,"b":2},"num":42}"""
        val id = str()
        f.call("JsonGet", str(json), str("data[1].id"), id)
        assertEquals("m-1", id.strValue)
        assertEquals(0L, statusOf(f))
        val num = str()
        f.call("JsonGet", str(json), str("num"), num)
        assertEquals("42", num.strValue)

        val count = int()
        f.call("JsonCount", str(json), str("data"), count)
        assertEquals(2L, count.intValue)
        assertEquals(0L, statusOf(f))
        val objCount = int()
        f.call("JsonCount", str(json), str("obj"), objCount)
        assertEquals(2L, objCount.intValue)

        val missing = str("旧值")
        f.call("JsonGet", str(json), str("data[9].id"), missing)
        assertEquals("", missing.strValue)
        assertEquals(2L, statusOf(f))
        assertTrue(lastErrorOf(f).contains("JsonGet:"))
        assertTrue(lastErrorOf(f).contains("找不到 JSON 路径"))

        val badCount = int(7)
        f.call("JsonCount", str(json), str("num"), badCount)
        assertEquals(0L, badCount.intValue)
        assertEquals(2L, statusOf(f))
        assertTrue(lastErrorOf(f).contains("目标值不是数组或对象"))

        val badJson = str("旧值")
        f.call("JsonGet", str("{oops"), str("a"), badJson)
        assertEquals("", badJson.strValue)
        assertEquals(2L, statusOf(f))
    }

    @Test
    fun `RegexGet 捕获组 内联标志 与失败状态`() {
        val f = Fixture()
        val full = str()
        val pattern = "[「“\"『]([^」”\"』]+)[」”\"』]"
        f.call("RegexGet", str("旁白「你好」后续"), str(pattern), int(0), full)
        assertEquals("「你好」", full.strValue)
        val group1 = str()
        f.call("RegexGet", str("旁白「你好」后续"), str(pattern), int(1), group1)
        assertEquals("你好", group1.strValue)
        val none = str("旧值")
        f.call("RegexGet", str("无引号"), str(pattern), int(0), none)
        assertEquals("", none.strValue)

        val ja = str()
        // 261220 AI_TTS.ERB:85 原样正则（.NET 允许 [] ] 作「含 ] 的字符类」）
        f.call("RegexGet", str("x[JA]こんにちは\n世界[/JA]y"), str("(?s)[[]JA[]](.*?)[[]/JA[]]"), int(1), ja)
        assertEquals("こんにちは\n世界", ja.strValue)

        val insensitive = str()
        f.call("RegexGet", str("As an AI language model"), str("(?i)as an ai"), int(0), insensitive)
        assertEquals("As an AI", insensitive.strValue)

        val badPattern = str("旧值")
        f.call("RegexGet", str("abc"), str("["), int(0), badPattern)
        assertEquals("", badPattern.strValue)
        assertEquals(2L, statusOf(f))
        assertTrue(lastErrorOf(f).contains("RegexGet:"))
    }

    @Test
    fun `Replace 字面量替换与同槽输入输出`() {
        val f = Fixture()
        val slot = str("https://x/chat/completions")
        f.call("Replace", slot, str("/chat/completions"), str("/models"), slot)
        assertEquals("https://x/models", slot.strValue)

        val emptyOld = str("旧值")
        f.call("Replace", str("abc"), str(""), str("x"), emptyOld)
        assertEquals("", emptyOld.strValue)
        assertEquals(2L, statusOf(f))
    }

    // ------------------------------------------------------------------ HttpSharp

    @Test
    fun `HttpSharp 会话头 GET 与错误读取`() {
        val f = Fixture()
        f.http.responder = { PluginHttpResult(httpStatus = 200, reasonPhrase = "OK", body = """{"data":[]}""") }
        f.call("HttpHeader", str("Authorization"), str("Bearer k"))
        val out = str()
        f.call("HttpGet", str("https://api.example.com/v1/models"), out)
        assertEquals("""{"data":[]}""", out.strValue)
        assertEquals(0L, httpStatusOf(f))
        assertEquals("", httpErrorOf(f))
        val req = f.http.requests.single()
        assertEquals("GET", req.method)
        assertEquals("Bearer k", req.headers["Authorization"])
        assertEquals("https://api.example.com/v1/models", req.url)
        assertEquals(60_000L, req.timeoutMs)

        f.call("HttpHeader", str("Authorization"), str(""))
        f.http.responder = { PluginHttpResult(httpStatus = 404, reasonPhrase = "Not Found", body = "nope") }
        val out2 = str("旧值")
        f.call("HttpGet", str("https://api.example.com/x"), out2)
        assertEquals("", out2.strValue)
        assertEquals(1L, httpStatusOf(f))
        assertEquals("HTTP 404 Not Found: nope", httpErrorOf(f))
        assertTrue(!f.http.requests.last().headers.containsKey("Authorization"))
    }

    @Test
    fun `HttpSharp 传输失败与相对地址报错`() {
        val f = Fixture()
        f.http.responder = { PluginHttpResult(error = "boom") }
        val out = str()
        f.call("HttpGet", str("https://x/y"), out)
        assertEquals("", out.strValue)
        assertEquals(1L, httpStatusOf(f))
        assertEquals("boom", httpErrorOf(f))

        val out2 = str("旧值")
        f.call("HttpGet", str("models"), out2)
        assertEquals("", out2.strValue)
        assertEquals(1L, httpStatusOf(f))
        assertEquals("未设置基础地址，且 endpoint 不是绝对 URL", httpErrorOf(f))
        assertEquals(1, f.http.requests.size)
    }

    @Test
    fun `HttpPostDownload 成功与失败路径`() {
        val f = Fixture()
        f.http.responder = { PluginHttpResult(httpStatus = 200, body = "") }
        f.call(
            "HttpPostDownload",
            str("http://127.0.0.1:9880/tts"),
            str("""{"text":"hi"}"""),
            str("sound/ai_tts_1.wav"),
        )
        assertEquals(0L, httpStatusOf(f))
        assertEquals("", httpErrorOf(f))
        val req = f.http.requests.single()
        assertEquals("POST", req.method)
        assertEquals("sound/ai_tts_1.wav", req.downloadPath)
        assertEquals("""{"text":"hi"}""", req.body)

        f.http.responder = { PluginHttpResult(httpStatus = 500, reasonPhrase = "Server Error", body = "tts down") }
        f.call("HttpPostDownload", str("http://127.0.0.1:9880/tts"), str("{}"), str("sound/a.wav"))
        assertEquals(1L, httpStatusOf(f))
        assertEquals("HTTP 500 Server Error: tts down", httpErrorOf(f))

        f.call("HttpPostDownload", str("http://127.0.0.1:9880/tts"), str("{}"), str("  "))
        assertEquals(1L, httpStatusOf(f))
        assertEquals("保存路径不能为空", httpErrorOf(f))

        f.call("HttpPostDownload", str("http://127.0.0.1:9880/tts"))
        assertEquals(2L, httpStatusOf(f))
        assertTrue(httpErrorOf(f).contains("缺少 URL"))
    }

    // ------------------------------------------------------------------ AiKeyProtect

    @Test
    fun `AiKeySeal 往返校验与 Unprotect fail-closed`() {
        val f = Fixture()
        val sealed = str()
        f.call("AiKeySeal", str("sk-abc"), sealed)
        assertEquals("ENC(cba-ks)", sealed.strValue)
        val plain = str()
        f.call("AiKeyUnprotect", sealed, plain)
        assertEquals("sk-abc", plain.strValue)

        val emptySeal = str("旧值")
        f.call("AiKeySeal", str(""), emptySeal)
        assertEquals("", emptySeal.strValue)

        f.vault.unprotectBroken = true
        val brokenSeal = str("旧值")
        f.call("AiKeySeal", str("sk-abc"), brokenSeal)
        assertEquals("", brokenSeal.strValue, "解不回原值时不得输出密文")
        val brokenPlain = str("旧值")
        f.call("AiKeyUnprotect", str("ENC(cba-ks)"), brokenPlain)
        assertEquals("", brokenPlain.strValue)

        f.vault.sealFails = true
        val failSeal = str("旧值")
        f.call("AiKeySeal", str("sk-abc"), failSeal)
        assertEquals("", failSeal.strValue)
    }

    @Test
    fun `AiKeySelfTest 文本结构`() {
        val ok = Fixture()
        val out = str()
        ok.call("AiKeySelfTest", out)
        assertTrue(out.strValue.startsWith("OK（密文 "), out.strValue)
        assertTrue(out.strValue.contains("可解回原值"), out.strValue)
        assertTrue(out.strValue.contains("｜Seal 正常("), out.strValue)

        val broken = Fixture()
        broken.vault.unprotectBroken = true
        val fail = str()
        broken.call("AiKeySelfTest", fail)
        assertTrue(fail.strValue.startsWith("FAIL: 解不回原值"), fail.strValue)
        assertTrue(fail.strValue.endsWith("｜Seal 不可用"), fail.strValue)
    }

    @Test
    fun `AiDefaultConfig 解析内置文件与回退`() {
        val f = Fixture()
        val api = str()
        val key = str()
        val model = str()

        f.builtin.text = "api=https://v6api.com/v1/chat/completions\n" +
            "model=deepseek-v4.1-flash-1214\n" +
            "key=KTF3PG5rYmk7PjtiaWtiaj5qPzw7bj9oY2tvOT48PGw8P2hvaDw7aWw7Pm04P21raTs+\n"
        f.call("AiDefaultConfig", api, key, model)
        assertEquals("https://v6api.com/v1/chat/completions", api.strValue)
        assertEquals("deepseek-v4.1-flash-1214", model.strValue)
        assertEquals("sk-f4183ada83180d0efa4e2915cdff6fe252fa36ad7be713ad", key.strValue)

        f.builtin.text = "# comment\nAPI = https://a/b\nmodel=m1\nkey=sk-raw-key\n"
        f.call("AiDefaultConfig", api, key, model)
        assertEquals("https://a/b", api.strValue)
        assertEquals("m1", model.strValue)
        assertEquals("sk-raw-key", key.strValue)

        f.builtin.text = "key=!!!not-base64!!!\n"
        f.call("AiDefaultConfig", api, key, model)
        assertEquals(BuiltinAiConfig.FALLBACK_API, api.strValue)
        assertEquals(BuiltinAiConfig.FALLBACK_MODEL, model.strValue)
        assertEquals("", key.strValue)

        f.builtin.text = null
        f.call("AiDefaultConfig", api, key, model)
        assertEquals(BuiltinAiConfig.FALLBACK_API, api.strValue)
        assertEquals(BuiltinAiConfig.FALLBACK_MODEL, model.strValue)
        assertEquals("", key.strValue)
    }

    @Test
    fun `Json 解析器边界与路径解析`() {
        val root = PluginJsonCodec.parse("""{"a":{"b":[10,{"c":"x"}]},"s":"中\n文"}""")
        assertEquals("x", PluginJsonCodec.toText(assertNotNull(PluginJsonCodec.resolvePath(root, "a.b[1].c"))))
        assertEquals("10", PluginJsonCodec.toText(assertNotNull(PluginJsonCodec.resolvePath(root, "a.b[0]"))))
        assertEquals("中\n文", PluginJsonCodec.toText(assertNotNull(PluginJsonCodec.resolvePath(root, "s"))))
        assertEquals(root, PluginJsonCodec.resolvePath(root, "$"))
        assertEquals(null, PluginJsonCodec.resolvePath(root, "a.b[2]"))
        assertEquals(null, PluginJsonCodec.resolvePath(root, "a..b"))
        assertEquals(null, PluginJsonCodec.resolvePath(root, "a."))
        assertEquals(null, PluginJsonCodec.resolvePath(root, "a[1]"))
    }
}
