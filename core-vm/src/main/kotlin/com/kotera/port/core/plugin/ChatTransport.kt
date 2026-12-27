package com.kotera.port.core.plugin

/**
 * AI 对话失败的结构化分类（core 层**只产错误码，不产玩家文案**）。
 *
 * 分层理由：core 是纯 JVM，没有三语表也不该有；错误文案属 app 的 UI 面
 * （`AiChatCopy.errorText`）。core 只回答「哪一类失败」，[detail] / `httpStatus`
 * 只带语言中立的技术细节（异常类名、HTTP 状态码），供日志与诊断，不作为玩家文案。
 */
enum class AiChatFailure {
    /** 宿主没填完整配置（endpoint / apiKey / model 任一为空）。 */
    NOT_CONFIGURED,

    /** 语料侧实参形状不对（ModelSet 参数不足、Chat 缺 prompt 或出参槽）。 */
    BAD_ARGUMENT,

    /** prompt 为空白：不发请求（发出去只会换来 400，还计费）。 */
    EMPTY_PROMPT,

    /** 配置本身是哨兵字面值（constOverrides 没生效 / 玩家手填了 native 前缀）。 */
    INVALID_CONFIG,

    /** 整次调用超过硬上限（含 DNS / 握手 / 读体）。 */
    TIMEOUT,

    /** 调用被中断或取消（不是网络失败）。 */
    CANCELLED,

    /** 并发请求数超上限：池拒绝，不是网络问题。 */
    BUSY,

    /** 传输层 IO 失败（连接被拒、DNS、TLS、断流）。 */
    NETWORK,

    /** 服务商返回非 2xx；[ChatTransportException.httpStatus] 带状态码。 */
    HTTP_STATUS,

    /** 端点发生了重定向（本实现不跟随）。 */
    REDIRECT,

    /** 响应体超过上限，已中止读取。 */
    RESPONSE_TOO_LARGE,

    /** 响应为空（204 / 空 body）。 */
    EMPTY_RESPONSE,

    /** 响应不是可解析的 chat completions 结构（缺 choices / content）。 */
    BAD_RESPONSE,

    /** 其他未归类失败（保留可诊断的类型名在 [ChatTransportException.detail]）。 */
    UNKNOWN,
}

/**
 * 一条玩家面失败的结构化描述：**码 + 诊断细节**。
 *
 * app 的 errorSink 收到它之后做两件事：日志打 [diagnostic]（技术面），
 * 上屏用 `AiChatCopy.errorText(failure, detail, httpStatus)`（玩家面、三语）。
 * 这样 core 不需要知道设置页有哪几种语言。
 */
data class AiChatDiagnostic(
    val failure: AiChatFailure,
    val detail: String = "",
    val httpStatus: Int = 0,
) {
    /** 日志/取证用的一行技术描述（不含凭据，不上屏）。 */
    val diagnostic: String
        get() = buildString {
            append(failure.name)
            if (httpStatus != 0) append(" HTTP ").append(httpStatus)
            if (detail.isNotEmpty()) append(": ").append(detail)
        }
}

/**
 * AI Chat 的传输抽象（core 侧接口，app 侧实现）。把「怎么发 HTTP」与「CALLSHARP 参数怎么
 * 解析、失败怎么分类」彻底解耦：core 只认这个窄接口，网络/证书/超时/取消全由宿主实现。
 *
 * 返回值是纯字符串（模型回复正文），失败由实现方抛 [ChatTransportException]，
 * 工厂函数 [AiChatPluginMethods] 统一转成结构化诊断 —— 不打断脚本。
 */
fun interface ChatTransport {
    /**
     * 发一次 OpenAI-compatible chat completions 请求。
     *
     * @param endpoint 完整 URL（app 侧实现必须校验 https，http 直接拒）。
     * @param apiKey API key（**绝不进日志 / 上报 / 异常文案**）。
     * @param model 模型名。
     * @param prompt 完整 prompt（`AI对话返回信息`，已含人设与上下文）。
     * @return 模型回复正文（取 `choices[0].message.content`）。
     * @throws ChatTransportException 网络失败 / 非 2xx / 响应体不可解析 / 被取消。
     */
    fun complete(endpoint: String, apiKey: String, model: String, prompt: String): String
}

/**
 * [ChatTransport] 的可控失败。
 *
 * [message] 由 [failure] + [detail] + [httpStatus] 生成，**是给日志看的技术描述**，
 * 不再是玩家文案 —— 玩家面文案由 app 按 [failure] 查三语表。
 */
class ChatTransportException(
    val failure: AiChatFailure,
    val detail: String = "",
    val httpStatus: Int = 0,
    cause: Throwable? = null,
) : Exception(AiChatDiagnostic(failure, detail, httpStatus).diagnostic, cause)

/** 关态传输（未配置 / 未启用）：任何调用直接按「未配置」失败，工厂层据此给一行提示。 */
object NoopChatTransport : ChatTransport {
    override fun complete(endpoint: String, apiKey: String, model: String, prompt: String): String =
        throw ChatTransportException(AiChatFailure.NOT_CONFIGURED, "noop transport")
}
