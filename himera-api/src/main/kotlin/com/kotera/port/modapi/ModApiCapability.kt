package com.kotera.port.modapi

/**
 * 作者面**能力位**（v23 新增）：把 [ModApi] 的单条版本闸细分到「这个 mod 到底用到哪些面」。
 *
 * ## 为什么要有它
 *
 * v22 之前内核只有一条粗闸：契约版本够就放行。可是同一个契约版本下，**某些面是否真的接线**是
 * 装配参数决定的 —— 台架替身、无声壳、未装决策管线的宿主，都能把 [ModApi.VERSION] 报到当前值
 * 而实际缺掉一整块。作者按契约写了调用，失败要等到运行期才炸，症状还是「宿主没接线」而不是
 * 「本包声明有误」，排查成本极高。
 *
 * ## 作者怎么用
 *
 * 在 [EraMod.requiredCapabilities] 里声明本包**用到**的能力位；缺省空集 = 与 v22 之前逐位一致
 * （不声明就不协商，老 mod 一行都不用改）。装载期内核把声明集与**真实接线集**求差：
 *
 * - 差集为空 ⇒ 正常装载；
 * - 差集非空 ⇒ **只拒这一个 mod**（`active=false`，原因经 `mod.install … failure=…` 日志通道上屏），
 *   其余 mod 与本体照常；被拒的 mod 不建 context、不激活 storage、不进生命周期，与版本门拒载
 *   同一条回滚口径（见 [EraMod.apiVersion] 的装载期规则）。
 *
 * 拒载消息里的缺失位按**本枚举声明序**升序列出（可复现、可对拍，不受 HashSet 迭代序影响）。
 *
 * ## 能力位是装配事实的投影，不是新开关
 *
 * 宿主支持集由自己**真实持有的接线**推导（`ModRuntimeHost.supportedCapabilities`），壳层也可
 * 显式覆盖（`ModHostWiring.supportedCapabilities`）。所以「声明了就能用」不靠信任，而靠
 * 「没接线就进不来」：本机制只做**准入**，不改变任何面的运行时语义。
 *
 * ## 与 [ModApi.VERSION] 的分工
 *
 * - [ModApi.VERSION]：**契约文本**版本 —— 这个内核认识哪些属性/回调/签名（编译期即可判定）。
 * - 本枚举：**装配可用性** —— 这个内核实例此刻真的接上了哪些面（运行期装配决定）。
 *
 * 两闸串联：先过版本闸，再过能力闸；任一不过都只拒该 mod。
 */
enum class ModApiCapability {

    /** 最小共同面：日志器、运行时调度、生命周期回调（[EraMod.onLoad] 等）。任何内核恒有。 */
    CORE,

    /** 函数钩子面（[ModContext.hooks]）：需要链接期槽表与派发管线。 */
    HOOKS,

    /** 事件面（[ModContext.events]）：需要已知事件集与派发注册表。 */
    EVENTS,

    /** 交互项面（[ModContext.interactions]）：需要交互注册表与命中/快照管线。 */
    INTERACTIONS,

    /** 行动仲裁面（[ModContext.actions]）：需要决策管线（候选池、优先级、预留、处理器）。 */
    ACTIONS,

    /** 名册投影面（[ModContext.roster]）：需要角色槽位投影器。 */
    ROSTER,

    /** 包内存储面（[ModContext.storage]）：需要侧车读写与激活/停用生命周期。本面恒接线。 */
    STORAGE,

    /** per-mod 设置面（[ModContext.settings]）：需要壳层注入的设置快照表（读档后才有值）。 */
    SETTINGS,

    /** 跨 mod 服务注册面（[ModContext.services]）：需要服务注册表。 */
    SERVICES,

    /** 包内只读资源面（[ModContext.resources]）：需要资源存储（`mods/rt2/<packageId>.assets/`）。 */
    RESOURCES,

    /** 包内三语文案面（[ModContext.strings]）：需要文案注册表与宿主语言码。 */
    STRINGS,

    /** 包内音频面（[ModContext.audio]）：需要壳层注入的播放汇（与引擎声道隔离）。 */
    AUDIO,

    /** 浮层 UI 面（[ModContext.ui]）：需要宿主 UI 表面接线（交互项与图片元素落到宿主浮层）。 */
    UI_SURFACE,

    /** 长时交互面（[ModContext.ui] 的 durable 语义 / 宿主持久交互绑定）：需要持久交互宿主。 */
    DURABLE_STORY,

    /** 耗时归因面（[ModContext.timing]）：需要宿主耗时账本。 */
    TIMING,

    /** 声明式渲染面（[ModContext.render]）：需要宿主渲染汇与片段注册表接线。v25 新增。 */
    RENDER,

    /** 口上路由面（[ModContext.kojoRoute]）：需要派发漏斗上的路由表接线（角色/按键接管）。v26 新增。 */
    KOJO_ROUTE,

    /** 词库插排面（[ModContext.lexicon]）：需要会话级 LexiconRegistry 与按包投影。v27 新增。 */
    LEXICON,

    /** 实体里程碑面（[ModContext.milestones]）：需要跨日遍历器与投射器接线。v28 新增。 */
    MILESTONES,

    /**
     * 角色只读面（[ModContext.characterRead]）：需要宿主把角色变量读缝（`VariableStore` 的角色
     * 寻址）接到 context 上。v32 新增（REQ-MODAPI-RW-MOTIVE REQ-1）。
     */
    CHARACTER_READ,

    /**
     * Kotlin → ERB 函数调用面（[ModContext.eraCall]）：需要宿主把会话 `ProcessRuntime` 包成
     * [EraCallApi] 接到 context 上。v34 新增（REQ-MODAPI-RW-MOTIVE REQ-4）。
     */
    ERA_CALL,

    /**
     * 角色变量受控写面（[ModContext.characterWrite]）：需要宿主把受控写闸的角色授权表与
     * `VariableStore` 角色寻址接到 context 上。v35 新增（REQ-MODAPI-RW-MOTIVE REQ-2）。
     */
    CHARACTER_WRITE,

    /**
     * 数组显式下标写面（[ModContext.arrayWrite]）：需要宿主把受控写闸的数组授权表与
     * `VariableStore` 元素寻址接到 context 上。v35 新增（REQ-MODAPI-RW-MOTIVE REQ-3）。
     */
    ARRAY_WRITE,
}
