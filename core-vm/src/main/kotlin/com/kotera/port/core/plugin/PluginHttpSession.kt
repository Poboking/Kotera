package com.kotera.port.core.plugin

import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeParam

/**
 * `HttpSharp.dll` 在 ERB 侧暴露的 5 个方法（`HttpHeader` / `HttpGet` / `HttpStatus` /
 * `HttpError` / `HttpPostDownload`）的会话状态与实现。
 *
 * 状态按上游静态类 `HttpState` 逐字段对应，每局一份（挂在 [AiChatNativeMethods] 实例上，
 * 不落静态全局）：
 * - 会话请求头表（大小写不敏感，`HttpHeader(name, "")` = 删除该头）；
 * - 最近一次请求的插件状态码（0 成功 / 1 失败 / 2 参数错）、错误文本、响应体、HTTP 状态码。
 *
 * 与上游的差异只在「保存路径」：上游 `HttpPostDownload` 用 `Path.GetFullPath(path)` 相对
 * 进程工作目录落盘，Android 侧工作目录不是游戏根，故相对路径统一按**游戏根**解析
 * （ERB 传的就是 `"sound/" + 文件名`，落点仍是 `<游戏根>/sound/`），越界路径由 app 端口拒绝。
 */
internal class PluginHttpSession(private val http: PluginHttpPort) {

    private val headers = java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)

    @Volatile
    private var lastStatus: Long = 0L

    @Volatile
    private var lastError: String = ""

    /** `HttpStatus(out)` 方法体（0 成功 / 1 失败 / 2 参数错）。 */
    val statusMethod: NativeMethod = NativeMethod { args ->
        if (args.isNotEmpty()) args[0].intValue = lastStatus
    }

    /** `HttpError(out)` 方法体：最近一次失败的错误文本（成功时为空串）。 */
    val errorMethod: NativeMethod = NativeMethod { args ->
        if (args.isNotEmpty()) args[0].strValue = lastError
    }

    /** `HttpHeader(name, value)`：设置/删除默认请求头。 */
    val headerMethod: NativeMethod = NativeMethod { args ->
        if (args.size < HEADER_ARGS) {
            setResult(STATUS_ARG_ERROR, "缺少请求头参数")
        } else {
            val name = args[0].strValue
            val value = args[1].strValue
            if (name.isBlank()) {
                setResult(STATUS_ARG_ERROR, "请求头名称不能为空")
            } else {
                val trimmed = name.trim()
                if (value.isEmpty()) headers.remove(trimmed) else headers[trimmed] = value
                setResult(STATUS_OK, "")
            }
        }
    }

    /** `HttpGet(url, output)`：GET 请求，响应体文本写出参（失败写空串）。 */
    val getMethod: NativeMethod = NativeMethod { args ->
        if (args.size >= GET_ARGS) {
            args[1].strValue = request("GET", args[0].strValue, null)
        }
    }

    /** `HttpPostDownload(url, json, path)`：POST JSON 并把二进制响应保存到文件。 */
    val postDownloadMethod: NativeMethod = NativeMethod { args ->
        if (args.size < POST_DOWNLOAD_ARGS) {
            setResult(STATUS_ARG_ERROR, "缺少 URL、JSON 或保存路径")
        } else {
            postDownload(args[0].strValue, args[1].strValue, args[2].strValue)
        }
    }

    private fun request(method: String, endpoint: String, body: String?): String {
        val result = invoke {
            PluginHttpRequest(
                method = method,
                url = resolveUrl(endpoint),
                headers = headersSnapshot(),
                body = body,
                contentType = if (body != null) CONTENT_TYPE_JSON else null,
                timeoutMs = HTTP_TIMEOUT_MS,
            )
        } ?: return ""
        return finish(result, savedBody = true)
    }

    private fun postDownload(endpoint: String, body: String, path: String) {
        val result = invoke {
            if (path.isBlank()) error("保存路径不能为空")
            PluginHttpRequest(
                method = "POST",
                url = resolveUrl(endpoint),
                headers = headersSnapshot(),
                body = body,
                contentType = CONTENT_TYPE_JSON,
                timeoutMs = HTTP_TIMEOUT_MS,
                downloadPath = path,
            )
        } ?: return
        finish(result, savedBody = false)
    }

    /** 组装请求 + 端口往返，任何异常收成状态 1 并返回 null。 */
    private fun invoke(build: () -> PluginHttpRequest): PluginHttpResult? =
        runCatching { http.request(build()) }.getOrElse { t ->
            setResult(STATUS_FAIL, t.message ?: t::class.simpleName.orEmpty())
            null
        }

    /**
     * 把端口结果收成上游 `HttpState` 语义：
     * - 传输失败：`error` 非空 ⇒ 状态 1、错误文本 = error；
     * - 非 2xx：状态 1、错误文本 = `HTTP <code> <reason>: <body>`（上游同格式）；
     * - 2xx：状态 0、清空错误，返回响应体（下载成功时响应体按上游置空）。
     */
    private fun finish(result: PluginHttpResult, savedBody: Boolean): String {
        val (status, error, body) = when {
            result.error.isNotEmpty() -> Triple(STATUS_FAIL, result.error, "")
            result.httpStatus !in PluginHttpResult.HTTP_OK_RANGE -> {
                val reason = if (result.reasonPhrase.isBlank()) "" else " ${result.reasonPhrase}"
                Triple(STATUS_FAIL, "HTTP ${result.httpStatus}$reason: ${result.body}", "")
            }
            else -> Triple(STATUS_OK, "", if (savedBody) result.body else "")
        }
        setResult(status, error)
        return body
    }

    private fun headersSnapshot(): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) out[k] = v
        return out
    }

    /**
     * 上游 `HttpState.Resolve`：绝对 URL 直接用；相对路径需拼基础地址（`HttpSet` 未在
     * 本补丁的 18 个方法里，基础地址恒为空 ⇒ 相对 endpoint 一律报错）。
     */
    private fun resolveUrl(endpoint: String): String =
        if (ABSOLUTE_URL.containsMatchIn(endpoint)) endpoint
        else error("未设置基础地址，且 endpoint 不是绝对 URL")

    private fun setResult(status: Long, error: String) {
        lastStatus = status
        lastError = error
    }

    private companion object {
        const val STATUS_OK = 0L
        const val STATUS_FAIL = 1L
        const val STATUS_ARG_ERROR = 2L
        const val HEADER_ARGS = 2
        const val GET_ARGS = 2
        const val POST_DOWNLOAD_ARGS = 3
        const val HTTP_TIMEOUT_MS = 60_000L
        const val CONTENT_TYPE_JSON = "application/json; charset=utf-8"
        val ABSOLUTE_URL = Regex("^[A-Za-z][A-Za-z0-9+.\\-]*://.*")
    }
}
