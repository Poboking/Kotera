package com.eratw.port.core.plugin

import com.eratw.port.core.fn.NativeMethod
import com.eratw.port.core.fn.NativeParam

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
 */
class AiChatPluginMethods(
    private val configProvider: () -> AiChatConfig,
    private val transport: ChatTransport,
    private val errorSink: (AiChatDiagnostic) -> Unit = {},
    private val clearOnError: Boolean = true,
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
        val config = configProvider()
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
     * `Chat(prompt, 返回对话)`：出参槽写 [NativeParam.strValue]（引擎回写变量）。
     * 第 2 参若是字面量等非变量位，引擎仍会求值但不回写，本方法照写不造成副作用。
     * 玩家自定义提示词非空时追加在 prompt 末尾（见 [composePrompt]）。
     */
    val chat: NativeMethod = NativeMethod { args ->
        if (args.isEmpty()) {
            errorSink(AiChatDiagnostic(AiChatFailure.BAD_ARGUMENT, "Chat args=0"))
            return@NativeMethod
        }
        val prompt = args.getOrNull(0)?.strValue.orEmpty()
        // ModelSet 未先调用（或上次三参为空）时回落 provider 的最新值：玩家刚在设置页填好
        // 配置、这一拍还没走 ModelSet 也能用；provider 只读内存快照，VM 线程调用安全。
        val cfg = if (effective.isComplete) effective else configProvider()
        if (!cfg.isComplete) {
            fail(AiChatDiagnostic(AiChatFailure.NOT_CONFIGURED), args)
            return@NativeMethod
        }
        // 空 prompt 不发送：发出去也只会换来一条 400，既计费又让玩家看到一个网络错误。
        // 正常语料不会走到这里（prompt 由 ERB 拼好），这是给改过语料 / 上下文为空的情况兜底。
        if (prompt.isBlank()) {
            fail(AiChatDiagnostic(AiChatFailure.EMPTY_PROMPT), args)
            return@NativeMethod
        }
        if (AiChatConfig.isSentinel(cfg.endpoint) || AiChatConfig.isSentinel(cfg.apiKey)) {
            // 理论上 resolve 已消解哨兵；这道闸防宿主配置本身写成哨兵字面值。
            fail(AiChatDiagnostic(AiChatFailure.INVALID_CONFIG, "sentinel unresolved"), args)
            return@NativeMethod
        }
        val reply = try {
            transport.complete(cfg.endpoint, cfg.apiKey, cfg.model, composePrompt(prompt, cfg.promptExtra))
        } catch (e: ChatTransportException) {
            fail(AiChatDiagnostic(e.failure, e.detail, e.httpStatus), args)
            return@NativeMethod
        } catch (e: IllegalStateException) {
            // 防御实现方违规：ChatTransport 契约只许抛 ChatTransportException；
            // 这两类是实现方最常见的状态/参数误用，仍不抛、不出 key。
            fail(AiChatDiagnostic(AiChatFailure.UNKNOWN, e::class.simpleName.orEmpty()), args)
            return@NativeMethod
        } catch (e: IllegalArgumentException) {
            fail(AiChatDiagnostic(AiChatFailure.UNKNOWN, e::class.simpleName.orEmpty()), args)
            return@NativeMethod
        }
        // 出参槽缺失是语料/引擎接线问题：静默丢结果比报错更难查，给一条诊断。
        if (args.size < 2) {
            errorSink(AiChatDiagnostic(AiChatFailure.BAD_ARGUMENT, "Chat missing out param"))
            return@NativeMethod
        }
        args[1].strValue = clampReply(reply)
    }

    /**
     * 回复长度上限：ERB 字符串变量没有硬上限，但一次写回几百 KB 会让后续 `PRINTFORM`
     * 与存档都变慢（低端机上像卡住）。正常一轮对话远小于这个数，超出按整字符截断。
     */
    private fun clampReply(reply: String): String {
        if (reply.length <= MAX_REPLY_CHARS) return reply
        var end = MAX_REPLY_CHARS
        // 截在代理对中间会留下孤立 surrogate，写回引擎后显示成「?」——退一格保证成对。
        if (Character.isHighSurrogate(reply[end - 1])) end -= 1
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

        /** 装配层登记的原生方法名（与 NativePluginData.nativeMethods 同值）。 */
        const val METHOD_MODEL_SET = "ModelSet"
        const val METHOD_CHAT = "Chat"

        /** 供 GameHost 一次构造两个方法的 map（配置快照形，测试与固定配置用）。 */
        fun methods(
            config: AiChatConfig,
            transport: ChatTransport,
            errorSink: (AiChatDiagnostic) -> Unit = {},
        ): Map<String, NativeMethod> = methods({ config }, transport, errorSink)

        /**
         * 热生效形：每次 `ModelSet` / `Chat` 兜底都重新向 [configProvider] 取值，
         * 设置页保存后无需重开一局（生产接线走这条）。
         */
        fun methods(
            configProvider: () -> AiChatConfig,
            transport: ChatTransport,
            errorSink: (AiChatDiagnostic) -> Unit = {},
        ): Map<String, NativeMethod> {
            val impl = AiChatPluginMethods(configProvider, transport, errorSink)
            return mapOf(METHOD_MODEL_SET to impl.modelSet, METHOD_CHAT to impl.chat)
        }
    }
}
