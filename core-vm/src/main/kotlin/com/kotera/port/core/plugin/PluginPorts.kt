package com.kotera.port.core.plugin

/**
 * AI 对话补丁（261220 上游 4 个 DLL）在 core 侧的**窄端口面**。
 *
 * 分层：core 只实现「ERB 看到的语义」（参数校验、JSON/正则、状态码、错误文案、密钥
 * 封装校验、内置配置解码）；网络 IO、Android Keystore、游戏根文件读取全部由 app 侧
 * 实现这三个接口并注入。core 是纯 JVM，不碰 Android API，也不建线程池 / 全局状态。
 */

/**
 * 通用 HTTP 端口：同时承接 `ChatCallSharp`（Chat 的非流式 POST）与 `HttpSharp`
 * （HttpGet / HttpPostDownload）两条上游通道，避免为两套插件各写一份网络栈。
 *
 * 实现方（app 侧）必须：
 * - 不抛异常：连接/IO/保存失败一律收进 [PluginHttpResult.error]（httpStatus = 0）；
 * - 允许 http 与 https（上游 TTS 默认就是 `http://127.0.0.1:9880`）；
 * - 收到 HTTP 响应就如实回 [PluginHttpResult.httpStatus] / [reasonPhrase] / [body]，
 *   2xx 与否由 core 判定（状态码口径由 core 按各方法语义决定）；
 * - [PluginHttpRequest.downloadPath] 非空且响应 2xx 时把响应体按二进制写到该路径
 *   （相对游戏根），此时 [PluginHttpResult.body] 留空。
 */
interface PluginHttpPort {
    fun request(spec: PluginHttpRequest): PluginHttpResult
}

/**
 * 一次插件 HTTP 请求（不可变值对象）。
 *
 * @property method 大写 HTTP 方法（`GET` / `POST`）
 * @property url 绝对 URL
 * @property headers 会话默认请求头（`HttpHeader` 累积的键值）
 * @property body 请求体文本；`null` 表示无请求体
 * @property contentType 请求体 Content-Type；`null` 时实现方可省略
 * @property timeoutMs 单次请求超时（毫秒）
 * @property downloadPath 二进制保存路径（相对游戏根）；`null` 表示把响应体按文本回传
 */
data class PluginHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val contentType: String? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val downloadPath: String? = null,
) {
    companion object {
        /** HttpSharp 的 HttpClient 超时（60 s）。 */
        const val DEFAULT_TIMEOUT_MS: Long = 60_000L
    }
}

/**
 * 一次插件 HTTP 请求的结果（事实面，不含玩家文案）。
 *
 * @property httpStatus HTTP 状态码；0 = 没拿到 HTTP 响应（连接/IO/保存失败）
 * @property reasonPhrase HTTP 原因短语（可空）
 * @property body 响应体文本（下载成功时为空串）
 * @property error 传输/保存失败描述；空串 = 请求已拿到 HTTP 响应
 */
data class PluginHttpResult(
    val httpStatus: Int = 0,
    val reasonPhrase: String = "",
    val body: String = "",
    val error: String = "",
) {
    /** 是否拿到 2xx 且无传输错误。 */
    val ok: Boolean get() = error.isEmpty() && httpStatus in HTTP_OK_RANGE

    companion object {
        val HTTP_OK_RANGE: IntRange = 200..299
    }
}

/**
 * 密钥封装端口（上游 `AiKeyProtect.dll` 的 DPAPI 对应物）。
 *
 * 契约：
 * - [seal] 把明文加密成可存进 `global.sav` 的文本（实现方选 Keystore AES-GCM 等），
 *   空串 / 失败返回空串，**不抛异常**；
 * - [unprotect] 解不开（跨机、跨账户、密文损坏、格式不认）一律返回空串，**不抛异常**
 *   （上游 ERB `AI_KEY_SYNC` 靠「空串 = 解不开」决定置 `AI_KEY_BAD`）。
 *
 * 往返一致性校验（加密后当场解回比对）由 core 的 `AiKeySeal` / `AiKeySelfTest` 负责，
 * 端口实现不需要自己再解一次。
 */
interface PluginKeyVaultPort {
    fun seal(plain: String): String
    fun unprotect(cipher: String): String
}

/**
 * 内置公用配置读取端口：读游戏根下 `plugins/AiKeyBuiltin.txt` 全文。
 *
 * 文件缺失 / 读失败返回 `null`（core 回落到上游同款默认地址与模型、空 key）。
 * 解析、混淆解码（Base64 后逐字节 XOR 0x5A）、回退与缓存都在 core 的
 * [BuiltinAiConfig] 里，app 只负责「按游戏根把文件读成 UTF-8 文本」。
 */
fun interface PluginBuiltinConfigPort {
    fun readText(): String?
}
