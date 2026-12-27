package com.kotera.port.core.plugin

import com.kotera.port.core.fn.NativeMethod
import com.kotera.port.core.fn.NativeParam
import com.kotera.port.core.host.async.AsyncCallContext
import com.kotera.port.core.host.async.AsyncNativeMethod
import com.kotera.port.core.host.async.StreamSink
import kotlin.concurrent.Volatile
import com.kotera.port.core.host.PortChars

/**
 * AI 对话插件的 `ModelSet` / `Chat` 两个 `CALLSHARP` 本机方法的工厂（core 侧纯逻辑，可单测）。
 *
 * ## 与语料的契约
 *
 * 4.981 `ERB/DLC/AI对话补丁/对话调用.erb:35-36`：
 * ```
 * CALLSHARP ModelSet(模型API, 模型Key, 模型名称)
 * CALLSHARP Chat(AI对话返回信息, 返回对话)
 * ```
 * - `ModelSet` 三个实参来自 ERH 的 `#DIMS CONST`。编译期 constOverrides 把烧死的字面值
 *   换成哨兵（[AiChatConfig.isSentinel]），适配器见哨兵就从宿主配置取真实值。**玩家配置过
 *   就整组优先**（见 [modelSet] 的凭据优先级）：语料字面值（官方补丁烧死的作者 key / 模型名）
 *   只在玩家完全没配置时兜底 —— 老包字面值压过玩家设置曾导致「测试连接成功、进游戏报
 *   key 无效」（2026-12-03 实战反馈）。
 * - `Chat` 第 1 参是完整 prompt（入），第 2 参是变量出参位：引擎按 `NativeParam.isString`
 *   决定回写侧，本工厂写 [NativeParam.strValue]，引擎回写进 `返回对话`。
 *
 * ## 失败纪律（沿用移植版 CALLSHARP「不抛、不打断脚本」通则）
 *
 * 未配置 / transport 失败 / 参数形态不对 ⇒ 经 [errorSink] 交一条 [AiChatDiagnostic]，
 * `Chat` 的出参写空串（不清空玩家已有对话时用 [clearOnError] 控制），**不抛异常**。
 *
 * 诊断里只有**错误码与语言中立的技术细节**（HTTP 状态、异常类名），既无 apiKey / endpoint，
 * 也没有任何玩家文案 —— 三语文案由 app 的 `AiChatCopy.errorText` 负责。
 *
 * ## 会话状态
 *
 * 每次 `GameHost` 装配建一对新实例（每会话一份可变 [effective]），不挂静态全局
 * （AGENTS §2 铁律 4）。`ModelSet` 先于 `Chat` 调用（语料保证），未先调时 [effective]
 * 为 [AiChatConfig.EMPTY]，[Chat] 回落 [configProvider] 的最新值。
 *
 * ## 配置热生效
 *
 * [configProvider] 每次 `ModelSet`（以及 `Chat` 的兜底分支）都重新求值，所以玩家在设置页
 * 改完 endpoint / key / model 后**不必重开一局**：下一次行动结束时语料照例先 `ModelSet`
 * 再 `Chat`，新配置自然生效。provider 由 app 侧实现为**只读内存快照**
 * （`AiChatRuntimeConfig`），UI 线程写入、VM 线程读取 —— 适配器自身绝不摸
 * SharedPreferences / Keystore。
 *
 * @param configProvider 取当前宿主配置；**每次调用都可能返回新值**，实现方须保证线程安全
 *   （app 侧用 volatile 内存快照），且不得在 VM 线程做磁盘/Keystore IO。
 * @param errorSink 失败诊断出口：日志面由 app 打技术描述，玩家面由 app 查三语文案。
 * @param clearOnError 失败时是否清空出参槽（默认 true；测试/保留玩家已有对话的档位可关）。
 * @param chatTimeoutMs 异步 Chat 的单次超时（毫秒，默认 30s 级）；仅异步等待点使用，
 *   同步降级路径（无 AsyncDispatcher）仍按阻塞 transport 自身超时执行。
 */
class AiChatPluginMethods(
    private val configProvider: () -> AiChatConfig,
    private val transport: ChatTransport,
    private val errorSink: (AiChatDiagnostic) -> Unit = {},
    private val clearOnError: Boolean = true,
    private val chatTimeoutMs: Long = DEFAULT_CHAT_TIMEOUT_MS,
) {
    /** ModelSet 之后生效的配置快照（每会话一份）；volatile 让 UI 线程可读诊断。 */
    @Volatile
    private var effective: AiChatConfig = AiChatConfig.EMPTY

    /** 供诊断/测试读取当前生效配置（apiKey 原样返回，调用方负责不打印）。 */
    fun currentConfig(): AiChatConfig = effective

    /**
     * `ModelSet(模型API, 模型Key, 模型名称)`：三参全入。
     *
     * **凭据优先级（2026-12-03 实战反馈定的语义）**：玩家在设置页配置过（[AiChatConfig.hasAnyField]）
     * 就整组用玩家配置 —— 语料烧死的字面值（官方补丁作者的 DeepSeek 默认 key / `deepseek-flash`
     * 模型名）无论是哨兵还是老产物字面值都不许掺进来，否则「测试连接成功、进游戏报 key 无效 /
     * 无模型权限」。只有玩家完全没碰过设置（[AiChatConfig.EMPTY]）时才走哨兵消解 + 语料字面值
     * 兜底（老包兼容，上游 PC 同形：不配就只能用作者烧死的值）。
     *
     * 每个位置：哨兵 → 宿主配置值，非哨兵 → 字面值。空串按「未设置」记入快照
     * （与语料 `模型X == ""` 判定同口径）。
     */
    val modelSet: NativeMethod = NativeMethod { args ->
        if (args.size < MODEL_SET_ARG_COUNT) {
            errorSink(AiChatDiagnostic(AiChatFailure.BAD_ARGUMENT, "ModelSet args=${args.size}"))
            return@NativeMethod
        }
        // 每行动作都重新取一次：玩家在设置页改完配置后，下一次行动即生效（无需重开一局）。
        // provider 异常也守「不抛给语料」契约：记诊断后本次 ModelSet 不生效（F-K2-03）。
        val config = try {
            configProvider()
        } catch (t: Throwable) {
            errorSink(AiChatDiagnostic(AiChatFailure.UNKNOWN, t::class.simpleName.orEmpty()))
            return@NativeMethod
        }
        effective = if (config.hasAnyField) {
            // 玩家配置整组优先：不许语料字面值按字段混拼（玩家 key + 作者模型名 = 403 陷阱）。
            config
        } else {
            AiChatConfig(
                endpoint = resolve(args[0].strValue, config.endpoint),
                apiKey = resolve(args[1].strValue, config.apiKey),
                model = resolve(args[2].strValue, config.model),
                // 自定义提示词不属凭据，两条路径都要带上：老包（语料凭据是字面值）且玩家
                // 只填了提示词没填凭据时，漏了这行会把它静默丢掉（2026-12-03 自查发现）。
                promptExtra = config.promptExtra,
            )
        }
    }

    /**
     * `Chat(prompt, 返回对话)` 的**同步阻塞形态**：出参槽写 [NativeParam.strValue]（引擎回写变量）。
     *
     * 保留给直接调用 / 既有单测，以及无异步运行时时 AsyncWait 的同步降级路径；生产装配在
     * [methods] 里登记的是 [chatAsync]（[AsyncNativeMethod]）。第 2 参若是字面量等非变量位，
     * 引擎仍会求值但不回写，本方法照写不造成副作用。玩家自定义提示词非空时追加在 prompt
     * 末尾（见 [composePrompt]）。本类自身不碰控制台。
     */
    val chat: NativeMethod = NativeMethod { args ->
        executeChat(args, stream = null, ctx = null)
    }

    /**
     * 异步 Chat 本机方法（ASYNC-A 第一期）：suspend 体在工作线程执行，经 [AsyncCallContext.stream]
     * 把回复分片 emit 到流式临时行；超时 / 取消由 AsyncWait 统一收口（Fail 时等待点回写空串）。
     *
     * 出参固定在 args[1]（语料 `CALLSHARP Chat(AI对话返回信息, 返回对话)`），故覆盖
     * [AsyncNativeMethod.outParamIndices]；超时取构造注入的 [chatTimeoutMs]（30s 级、可配置）。
     */
    val chatAsync: AsyncNativeMethod = object : AsyncNativeMethod {
        override val defaultTimeoutMs: Long get() = chatTimeoutMs

        override fun outParamIndices(args: Array<NativeParam>): IntArray = intArrayOf(CHAT_OUT_PARAM_INDEX)

        override suspend fun run(args: Array<NativeParam>, ctx: AsyncCallContext) {
            executeChat(args, ctx.stream, ctx)
        }
    }

    /**
     * Chat 调用的共享实现：同步 [chat] 与异步 [chatAsync] 走同一份校验 / 传输 / 回写逻辑，
     * 差别只在 [stream]（非 null 时把回复分片上屏）与 [ctx]（非 null 时响应取消令牌）。
     *
     * 失败纪律与旧阻塞版一致：未配置 / 空 prompt / 哨兵未消解 / transport 异常 / 出参槽缺失
     * 都经 [errorSink] 交诊断、按 [clearOnError] 清空出参，**不抛异常**给语料。
     * 异步取消（[AsyncCancelledException]）不在此吞：它由 AsyncWait 映射为 Fail(cancelled=true)，
     * 等待点静默回写空串、不写诊断行。
     *
     * @return true=成功写出回复；false=已按失败纪律收口（调用方无需再处理）
     */
    private fun executeChat(args: Array<NativeParam>, stream: StreamSink?, ctx: AsyncCallContext?): Boolean {
        if (args.isEmpty()) {
            errorSink(AiChatDiagnostic(AiChatFailure.BAD_ARGUMENT, "Chat args=0"))
            return false
        }
        val prompt = args.getOrNull(0)?.strValue.orEmpty()
        // ModelSet 未先调用（或上次三参为空）时回落 provider 的最新值：玩家刚在设置页填好
        // 配置、这一拍还没走 ModelSet 也能用；provider 只读内存快照，VM 线程调用安全。
        // 配置解析在网络 try 之外，但同样受「不抛异常给语料」契约约束：provider 实现方异常
        // （设置快照读取/线程问题）必须经 fail 回写空串收口，不能穿出 executeChat（F-K2-03）。
        val cfg = try {
            if (effective.isComplete) effective else configProvider()
        } catch (t: Throwable) {
            fail(AiChatDiagnostic(AiChatFailure.UNKNOWN, t::class.simpleName.orEmpty()), args)
            return false
        }
        if (!cfg.isComplete) {
            fail(AiChatDiagnostic(AiChatFailure.NOT_CONFIGURED), args)
            return false
        }
        // 空 prompt 不发送：发出去也只会换来一条 400，既计费又让玩家看到一个网络错误。
        // 正常语料不会走到这里（prompt 由 ERB 拼好），这是给改过语料 / 上下文为空的情况兜底。
        if (prompt.isBlank()) {
            fail(AiChatDiagnostic(AiChatFailure.EMPTY_PROMPT), args)
            return false
        }
        if (AiChatConfig.isSentinel(cfg.endpoint) || AiChatConfig.isSentinel(cfg.apiKey)) {
            // 理论上 resolve 已消解哨兵；这道闸防宿主配置本身写成哨兵字面值。
            fail(AiChatDiagnostic(AiChatFailure.INVALID_CONFIG, "sentinel unresolved"), args)
            return false
        }
        val composedPrompt = composePrompt(prompt, cfg.promptExtra)
        val reply = try {
            if (stream != null && transport is StreamingChatTransport) {
                // 宿主实现了流式 transport：增量直接 emit 到 StreamSink（工作线程，只入队）。
                transport.stream(cfg.endpoint, cfg.apiKey, cfg.model, composedPrompt) { chunk ->
                    stream.emit(chunk)
                }
            } else {
                transport.complete(cfg.endpoint, cfg.apiKey, cfg.model, composedPrompt)
            }
        } catch (e: ChatTransportException) {
            fail(AiChatDiagnostic(e.failure, e.detail, e.httpStatus), args)
            return false
        } catch (e: IllegalStateException) {
            // 防御实现方违规：ChatTransport 契约只许抛 ChatTransportException；
            // 这两类是实现方最常见的状态/参数误用，仍不抛、不出 key。
            fail(AiChatDiagnostic(AiChatFailure.UNKNOWN, e::class.simpleName.orEmpty()), args)
            return false
        } catch (e: IllegalArgumentException) {
            fail(AiChatDiagnostic(AiChatFailure.UNKNOWN, e::class.simpleName.orEmpty()), args)
            return false
        }
        // 取消检查放在网络往返之后、写回之前：阻塞 transport 不可中断，返回后若已被
        // 玩家/超时取消则抛 AsyncCancelledException，由 AsyncWait 统一静默收口。
        ctx?.token?.throwIfCancelled()
        // 出参槽缺失是语料/引擎接线问题：静默丢结果比报错更难查，给一条诊断。
        if (args.size < 2) {
            errorSink(AiChatDiagnostic(AiChatFailure.BAD_ARGUMENT, "Chat missing out param"))
            return false
        }
        val clamped = clampReply(reply)
        // 非流式 transport（或同步降级）：把整段回复切成小片经 StreamSink 上屏，
        // 让等待期临时行也有「首字先出」的流式观感；流式 transport 已自行 emit，不重复发。
        if (stream != null && transport !is StreamingChatTransport) {
            emitSlices(stream, clamped)
        }
        args[CHAT_OUT_PARAM_INDEX].strValue = clamped
        return true
    }

    /** 把完整回复按 [STREAM_CHUNK_CHARS] 字符切成增量分片 emit（不做人为延迟）。 */
    private fun emitSlices(stream: StreamSink, text: String) {
        if (text.isEmpty()) return
        var i = 0
        while (i < text.length) {
            val end = minOf(i + STREAM_CHUNK_CHARS, text.length)
            stream.emit(text.substring(i, end))
            i = end
        }
    }

    /**
     * 回复长度上限：ERB 字符串变量没有硬上限，但一次写回几百 KB 会让后续 `PRINTFORM`
     * 与存档都变慢（低端机上像卡住）。正常一轮对话远小于这个数，超出按整字符截断。
     */
    private fun clampReply(reply: String): String {
        if (reply.length <= MAX_REPLY_CHARS) return reply
        var end = MAX_REPLY_CHARS
        // 截在代理对中间会留下孤立 surrogate，写回引擎后显示成「?」——退一格保证成对。
        if (reply[end - 1].isHighSurrogate()) end -= 1
        return reply.substring(0, end)
    }

    /**
     * 组装最终 prompt：语料拼好的文本在前，玩家的自定义提示词（[AiChatConfig.promptExtra]）
     * 非空时**追加**在末尾 —— 语料 prompt 的结尾是注意事项段，后置指令的模型权重最高，
     * 玩家用它补人设细节 / 改文风 / 加自己的规则最有效。空白串按「没填」处理（trim 后判空）。
     */
    private fun composePrompt(corpusPrompt: String, promptExtra: String): String {
        val extra = promptExtra.trim()
        return if (extra.isEmpty()) corpusPrompt else "$corpusPrompt\n$extra"
    }

    /** 哨兵 → 宿主配置值；非哨兵（含空串）→ 原值。**仅在玩家完全没配置时**的兜底路径使用。 */
    private fun resolve(fromCorpus: String, fromConfig: String): String =
        if (AiChatConfig.isSentinel(fromCorpus)) fromConfig else fromCorpus

    private fun fail(diagnostic: AiChatDiagnostic, args: Array<NativeParam>) {
        errorSink(diagnostic)
        if (clearOnError && args.size >= 2) args[1].strValue = ""
    }

    companion object {
        /** `ModelSet(endpoint, key, model)` 的实参数量（语料 `对话调用.erb:35`）。 */
        private const val MODEL_SET_ARG_COUNT = 3

        /** 回复写回上限（字符）：正常一轮对话几 KB，8000 已远高于语料需要的长度。 */
        private const val MAX_REPLY_CHARS = 8_000

        /** Chat 出参槽下标（语料 `CALLSHARP Chat(prompt, 返回对话)`，返回对话 = args[1]）。 */
        const val CHAT_OUT_PARAM_INDEX = 1

        /** 非流式 transport 下把整段回复切片 emit 的分片大小（字符），仅用于临时行流式观感。 */
        const val STREAM_CHUNK_CHARS = 32

        /** 异步 Chat 缺省超时（毫秒，30s 级）；宿主可经构造参数 / methods 工厂覆盖。 */
        const val DEFAULT_CHAT_TIMEOUT_MS = 30_000L

        /** 装配层登记的原生方法名（与 NativePluginData.nativeMethods 同值）。 */
        const val METHOD_MODEL_SET = "ModelSet"
        const val METHOD_CHAT = "Chat"

        /**
         * 供 GameHost 一次构造两个方法的 map（配置快照形，测试与固定配置用）。
         *
         * 参数顺序刻意把 [errorSink] 放在末位：保留 `methods(config, transport) { ... }`
         * 的 trailing-lambda 约定（基线即如此）；[chatTimeoutMs] 插在 errorSink 之前且带默认值，
         * 既有命名实参调用（app NativePluginWiring）不受影响。
         */
        fun methods(
            config: AiChatConfig,
            transport: ChatTransport,
            chatTimeoutMs: Long = DEFAULT_CHAT_TIMEOUT_MS,
            errorSink: (AiChatDiagnostic) -> Unit = {},
        ): Map<String, NativeMethod> = methods({ config }, transport, chatTimeoutMs, errorSink)

        /**
         * 热生效形：每次 `ModelSet` / `Chat` 兜底都重新向 [configProvider] 取值，
         * 设置页保存后无需重开一局（生产接线走这条）。
         *
         * `Chat` 登记为 [chatAsync]（[AsyncNativeMethod]）：语句层 AsyncWait 在 VM 线程泵事件，
         * 工作线程跑网络往返，分片首字上屏、可取消、可超时；无 AsyncDispatcher 时等待点静默
         * 降级同步（等价旧 BlockingNativeMethod 行为）。调用窗内忙碌横带由语句层统一点亮。
         */
        fun methods(
            configProvider: () -> AiChatConfig,
            transport: ChatTransport,
            chatTimeoutMs: Long = DEFAULT_CHAT_TIMEOUT_MS,
            errorSink: (AiChatDiagnostic) -> Unit = {},
        ): Map<String, NativeMethod> {
            val impl = AiChatPluginMethods(
                configProvider = configProvider,
                transport = transport,
                errorSink = errorSink,
                chatTimeoutMs = chatTimeoutMs,
            )
            return mapOf(
                METHOD_MODEL_SET to impl.modelSet,
                METHOD_CHAT to impl.chatAsync,
            )
        }
    }
}

/**
 * 可选的**流式** ChatTransport 能力（ASYNC-A 第一期）。
 *
 * 宿主 transport 实现本接口后，异步 Chat 走增量回调 [stream]：每收到一段模型输出就在
 * **工作线程**调 [onChunk]（实现只允许非阻塞入队，[com.kotera.port.core.host.async.StreamSink.emit]
 * 契约），最终返回完整回复。未实现时 core 侧把 [ChatTransport.complete] 的完整回复按
 * [AiChatPluginMethods.STREAM_CHUNK_CHARS] 切片模拟分片（首字上屏的等待观感；真实网络流式
 * 由 app/platform 路的 transport 实现补齐）。
 *
 * 线程：[stream] 在 AsyncWait 派发的工作线程协程内执行；阻塞式实现应自行响应
 * [com.kotera.port.core.host.async.CancellationToken]（协作式取消），core 侧在返回后也会
 * 再查一次令牌。
 */
interface StreamingChatTransport : ChatTransport {
    fun stream(
        endpoint: String,
        apiKey: String,
        model: String,
        prompt: String,
        onChunk: (String) -> Unit,
    ): String
}
