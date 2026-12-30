package com.kotera.port.core.plugin

import com.kotera.port.core.fn.BlockingNativeMethod
import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.host.async.AsyncCallContext
import com.kotera.port.core.host.async.AsyncNativeMethod
import com.kotera.port.core.host.async.StreamSink

/**
 * 261220 上游 AI 对话补丁的 18 个 `CALLSHARP` 原生方法（core 侧纯逻辑，可单测）。
 *
 * ## 上游语义权威
 *
 * `ERB/DLC/AI对话补丁/` 在 261220 同时调用 3 个随包 DLL，本类逐个复刻它们的 ERB 可见行为：
 * - `ChatCallSharp.dll`（v2.2）：`ModelSet` / `Chat` / `LastStatus` / `LastError` /
 *   `RegexGet` / `Replace` / `JsonEncode` / `JsonGet` / `JsonCount`；
 * - `HttpSharp.dll`（v1.1）：`HttpHeader` / `HttpGet` / `HttpStatus` / `HttpError` /
 *   `HttpPostDownload`（实现见 [PluginHttpSession]）；
 * - `AiKeyProtect.dll`（v1.0）：`AiKeySeal` / `AiKeyUnprotect` / `AiKeySelfTest` /
 *   `AiDefaultConfig`（实现见 [PluginKeyMethods]）。
 *
 * ## 配置权威
 *
 * 261220 起 `模型API` / `模型Key` / `模型名称` 是 `#DIMS GLOBAL SAVEDATA`（`AI返回参数.ERH`），
 * 由游戏内 `[AI/TTS设置]` 菜单写入 `global.sav`，ERB 在 `@AI_CHAT_RESOLVE` 里把它们经
 * `ModelSet` 传入。**宿主设置页不再持有 endpoint/apiKey/model**，本类也没有「宿主配置优先」
 * 之类的移植版私货 —— 传什么用什么，与上游一致。
 *
 * ## 两套独立状态（与上游两个 DLL 各自静态类同形）
 *
 * - `ChatCallSharp`：`chatUrl` / `chatApiKey` / `chatModel` / `chatOptions`、`lastStatus`
 *   （0 成功 / 1 传输或解析失败 / 2 参数或 JSON 路径错误；**HTTP 非 2xx 返回 HTTP 状态码**）/
 *   `lastError` / `lastJson`；
 * - `HttpSharp`：会话请求头与 `HttpStatus`（0 成功 / 1 失败 / 2 参数错）/ `HttpError`。
 *
 * 关于 `Chat` 的 HTTP 非 2xx 状态码：上游 `ChatCallSharp 2.2` 一律返 1，但 261220 的
 * `对话调用.erb:76` 明确依赖 `LastStatus == 402` 触发免费额度耗尽换备用 key 的分支。
 * 本实现按 ERB 的契约把 HTTP 状态码透出（402 可被识别），其余调用点只判 `!= 0`，
 * 语义兼容且让上游设计的降级路径真正可达。
 *
 * ## 线程与异步
 *
 * `Chat` 登记为 [AsyncNativeMethod]：工作线程跑网络往返，VM 线程在 `AsyncWait` 里泵事件，
 * 回复按 [STREAM_CHUNK_CHARS] 切片经 [StreamSink] 上屏（首字观感），可取消、可超时；
 * 超时上限 120 s（上游 `ChatCallSharp` 的 `HttpClient.Timeout`）。`HttpGet` /
 * `HttpPostDownload` 用 [BlockingNativeMethod] 包一层，让语句层点亮运行中横带。
 *
 * 每局 `GameHost` 装配建一个新实例，状态全在实例字段（不挂静态全局，AGENTS §2 铁律 4）。
 */
class AiChatNativeMethods(
    private val http: PluginHttpPort,
    vault: PluginKeyVaultPort,
    builtin: PluginBuiltinConfigPort,
) {
    private val httpSession = PluginHttpSession(http)
    private val keyMethods = PluginKeyMethods(vault, builtin)
    private val textMethods = PluginTextMethods(::setChatResult)

    @Volatile
    private var chatUrl: String = DEFAULT_CHAT_URL

    @Volatile
    private var chatApiKey: String = ""

    @Volatile
    private var chatModel: String = ""

    @Volatile
    private var chatOptions: Map<String, PluginJson> = emptyMap()

    @Volatile
    private var lastStatus: Long = 0L

    @Volatile
    private var lastError: String = ""

    @Volatile
    private var lastJson: String = ""

    /**
     * 18 个原生方法的方法表（名字与 `specs/native-plugins.input.yaml` 的 `nativeMethods`
     * 逐项一致，`devtools/test_native_plugins.py` 钉死）。
     */
    fun methods(): Map<String, NativeMethod> = linkedMapOf<String, NativeMethod>(
        METHOD_MODEL_SET to NativeMethod(::modelSet),
        METHOD_CHAT to chatAsync,
        METHOD_LAST_STATUS to NativeMethod { args ->
            if (args.isNotEmpty()) args[0].intValue = lastStatus
        },
        METHOD_LAST_ERROR to NativeMethod { args ->
            if (args.isNotEmpty()) args[0].strValue = lastError
        },
    ) + textMethods.methods() + linkedMapOf(
        METHOD_HTTP_HEADER to httpSession.headerMethod,
        METHOD_HTTP_GET to BlockingNativeMethod(httpSession.getMethod),
        METHOD_HTTP_STATUS to httpSession.statusMethod,
        METHOD_HTTP_ERROR to httpSession.errorMethod,
        METHOD_HTTP_POST_DOWNLOAD to BlockingNativeMethod(httpSession.postDownloadMethod),
        METHOD_AI_KEY_SEAL to keyMethods.sealMethod,
        METHOD_AI_KEY_UNPROTECT to keyMethods.unprotectMethod,
        METHOD_AI_KEY_SELF_TEST to keyMethods.selfTestMethod,
        METHOD_AI_DEFAULT_CONFIG to keyMethods.defaultConfigMethod,
    )

    // ------------------------------------------------------------------ ChatCallSharp

    /**
     * `ModelSet(api, key[, model[, optionsJson]])`：三/四参全入，无出参。
     *
     * 与上游 `ChatClient.Configure` 同口径：api 空白回落本地默认地址；key/model 均 trim；
     * 第四参可选 JSON 对象（合并进请求体，`show_reasoning` / `stream` 除外）；选项非法时
     * 保留上一份选项并置状态 2。
     */
    private fun modelSet(args: Array<NativeParam>) {
        if (args.size < MODEL_SET_MIN_ARGS) {
            setChatResult(STATUS_ARG_ERROR, "ModelSet 至少需要 api 和 key")
            return
        }
        val api = args[0].strValue
        chatUrl = if (api.isBlank()) DEFAULT_CHAT_URL else api.trim()
        chatApiKey = args[1].strValue.trim()
        chatModel = if (args.size >= MODEL_SET_MODEL_ARGS) args[MODEL_SET_MODEL_INDEX].strValue.trim() else ""
        val optionsRaw = if (args.size >= MODEL_SET_OPTIONS_ARGS) args[MODEL_SET_OPTIONS_INDEX].strValue else ""
        val parsed = if (optionsRaw.isBlank()) {
            emptyMap<String, PluginJson>()
        } else {
            parseOptions(optionsRaw)
        }
        if (parsed == null) return
        chatOptions = parsed
        setChatResult(STATUS_OK, "")
    }

    /** 解析第四参选项 JSON；失败置状态 2 并返回 null（保留上一份选项）。 */
    private fun parseOptions(optionsRaw: String): Map<String, PluginJson>? {
        val parsed = runCatching { PluginJsonCodec.parse(optionsRaw) }
        val error = parsed.exceptionOrNull()
        val obj = parsed.getOrNull()
        val message = when {
            error != null -> "ModelSet: 选项必须是合法 JSON：${error.message.orEmpty()}"
            obj !is PluginJson.Obj -> "ModelSet: 选项必须是 JSON 对象，例如 {\"temperature\":0.8}"
            else -> ""
        }
        if (message.isNotEmpty()) {
            setChatResult(STATUS_ARG_ERROR, message)
            return null
        }
        return (obj as PluginJson.Obj).members
    }

    /**
     * `Chat(message, output)` 的异步形态（兼容上游 7+ 参旧格式的出参回填）。
     *
     * 出参：`args[1]` 为回复正文（失败写空串）；`args.size >= 7` 时额外按上游旧版字段
     * 回填 `args[2..6]` = `favor` / `trust` / `command_exists` / `command_type` / `disgust`
     * （261220 语料里这段调用在 `[SKIPSTART]` 块内，按上游插件行为保留兼容）。
     */
    private val chatAsync: AsyncNativeMethod = object : AsyncNativeMethod {
        override val defaultTimeoutMs: Long get() = CHAT_TIMEOUT_MS

        override fun outParamIndices(args: Array<NativeParam>): IntArray =
            if (args.size >= LEGACY_CHAT_ARG_COUNT) LEGACY_CHAT_OUT_INDICES.copyOf()
            else intArrayOf(CHAT_OUT_PARAM_INDEX)

        override suspend fun run(args: Array<NativeParam>, ctx: AsyncCallContext) {
            if (args.size < CHAT_MIN_ARGS) return
            val message = args[0].strValue
            val reply = sendChat(message)
            ctx.token.throwIfCancelled()
            val ok = lastStatus == 0L
            val text = if (ok) reply else ""
            args[CHAT_OUT_PARAM_INDEX].strValue = text
            if (args.size >= LEGACY_CHAT_ARG_COUNT) fillLegacyFields(lastJson, args)
            if (ok && text.isNotEmpty()) emitSlices(ctx.stream, text)
        }
    }

    /**
     * 发一次 Chat 请求：按端点形态组装请求体（OpenAI 兼容 vs 自定义 `message` 协议），
     * 走 [PluginHttpPort] POST，解析回复并更新 [lastStatus] / [lastError] / [lastJson]。
     *
     * @return 模型回复正文；失败返回空串（状态与错误已写好）
     */
    private fun sendChat(message: String): String {
        val body = ChatRequestBuilder.buildBody(message, chatUrl, chatModel, chatOptions)
        val headers = if (chatApiKey.isNotBlank()) {
            mapOf(HEADER_AUTHORIZATION to "Bearer $chatApiKey")
        } else {
            emptyMap()
        }
        val result = runCatching {
            http.request(
                PluginHttpRequest(
                    method = "POST",
                    url = ChatRequestBuilder.resolveEndpoint(chatUrl),
                    headers = headers,
                    body = body,
                    contentType = CONTENT_TYPE_JSON,
                    timeoutMs = CHAT_TIMEOUT_MS,
                ),
            )
        }.getOrElse { t ->
            lastJson = ""
            setChatResult(STATUS_FAIL, t.message ?: t::class.simpleName.orEmpty())
            return ""
        }
        return handleChatResult(result)
    }

    /** 把端口结果收成上游 `ChatClient.SendJson` 语义，返回 reply（失败空串）。 */
    private fun handleChatResult(result: PluginHttpResult): String {
        if (result.error.isNotEmpty()) {
            lastJson = ""
            setChatResult(STATUS_FAIL, result.error)
        } else {
            lastJson = result.body
            if (result.httpStatus !in PluginHttpResult.HTTP_OK_RANGE) {
                setChatResult(result.httpStatus.toLong().coerceAtLeast(1L), "HTTP ${result.httpStatus}: ${result.body}")
            } else {
                return extractReplyText(result.body)
            }
        }
        return ""
    }

    /** 从 2xx 响应体提取回复正文；解析失败或找不到内容时置状态 1 并返回空串。 */
    private fun extractReplyText(body: String): String {
        val reply = runCatching { ChatReplyParser.extract(PluginJsonCodec.parse(body)) }
        val error = reply.exceptionOrNull()
        val text = reply.getOrNull()
        val failure = when {
            error != null -> error.message ?: "响应不是合法 JSON"
            text == null -> "响应中没有找到 content、response 或 choices[0] 内容"
            else -> ""
        }
        if (failure.isNotEmpty()) {
            setChatResult(STATUS_FAIL, failure)
            return ""
        }
        setChatResult(STATUS_OK, "")
        return text.orEmpty()
    }

    /** 旧版 7+ 参 `Chat` 的附加字段回填（上游 `SetLegacyFields`）。 */
    private fun fillLegacyFields(json: String, args: Array<NativeParam>) {
        val root = runCatching { PluginJsonCodec.parse(json) }.getOrNull() as? PluginJson.Obj
        for ((offset, name) in LEGACY_FIELD_NAMES.withIndex()) {
            val index = LEGACY_FIELD_BASE_INDEX + offset
            if (index >= args.size) break
            args[index].strValue = if (root == null) "" else PluginTextMethods.legacyFieldText(root, name)
        }
    }

    /** 非流式请求完成后把整段回复切片 emit 到流式临时行（首字上屏的等待观感）。 */
    private fun emitSlices(stream: StreamSink, text: String) {
        var i = 0
        while (i < text.length) {
            val end = minOf(i + STREAM_CHUNK_CHARS, text.length)
            stream.emit(text.substring(i, end))
            i = end
        }
    }

    private fun setChatResult(status: Long, error: String) {
        lastStatus = status
        lastError = error
    }

    companion object {
        const val METHOD_MODEL_SET: String = "ModelSet"
        const val METHOD_CHAT: String = "Chat"
        const val METHOD_LAST_STATUS: String = "LastStatus"
        const val METHOD_LAST_ERROR: String = "LastError"
        const val METHOD_REGEX_GET: String = "RegexGet"
        const val METHOD_REPLACE: String = "Replace"
        const val METHOD_JSON_ENCODE: String = "JsonEncode"
        const val METHOD_JSON_GET: String = "JsonGet"
        const val METHOD_JSON_COUNT: String = "JsonCount"
        const val METHOD_HTTP_HEADER: String = "HttpHeader"
        const val METHOD_HTTP_GET: String = "HttpGet"
        const val METHOD_HTTP_STATUS: String = "HttpStatus"
        const val METHOD_HTTP_ERROR: String = "HttpError"
        const val METHOD_HTTP_POST_DOWNLOAD: String = "HttpPostDownload"
        const val METHOD_AI_KEY_SEAL: String = "AiKeySeal"
        const val METHOD_AI_KEY_UNPROTECT: String = "AiKeyUnprotect"
        const val METHOD_AI_KEY_SELF_TEST: String = "AiKeySelfTest"
        const val METHOD_AI_DEFAULT_CONFIG: String = "AiDefaultConfig"

        /** 上游 `ChatCallSharp` 的默认端点（api 空白时回落）。 */
        const val DEFAULT_CHAT_URL: String = "http://127.0.0.1:9000/chat"

        /** Chat 单次请求 / 异步等待超时（毫秒）：对齐上游 `HttpClient.Timeout = 120s`。 */
        const val CHAT_TIMEOUT_MS: Long = 120_000L

        /** Chat 出参槽下标（语料 `CALLSHARP Chat(prompt, 返回对话)`）。 */
        const val CHAT_OUT_PARAM_INDEX: Int = 1

        /** 非流式回复切分上屏的分片字符数。 */
        const val STREAM_CHUNK_CHARS: Int = 32

        private const val STATUS_OK = 0L
        private const val STATUS_FAIL = 1L
        private const val STATUS_ARG_ERROR = 2L
        private const val CONTENT_TYPE_JSON: String = "application/json; charset=utf-8"
        private const val HEADER_AUTHORIZATION: String = "Authorization"
        private const val MODEL_SET_MIN_ARGS: Int = 2
        private const val MODEL_SET_MODEL_ARGS: Int = 3
        private const val MODEL_SET_MODEL_INDEX: Int = 2
        private const val MODEL_SET_OPTIONS_ARGS: Int = 4
        private const val MODEL_SET_OPTIONS_INDEX: Int = 3
        private const val CHAT_MIN_ARGS: Int = 2
        private const val LEGACY_CHAT_ARG_COUNT: Int = 7
        private const val LEGACY_FIELD_BASE_INDEX: Int = 2
        private val LEGACY_CHAT_OUT_INDICES: IntArray = intArrayOf(1, 2, 3, 4, 5, 6)
        private val LEGACY_FIELD_NAMES: List<String> =
            listOf("favor", "trust", "command_exists", "command_type", "disgust")
    }
}
