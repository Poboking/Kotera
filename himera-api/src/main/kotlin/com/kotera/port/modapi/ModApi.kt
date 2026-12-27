package com.kotera.port.modapi

/**
 * Kotlin mod SDK 的**作者面契约版本**（RT2 波 Lane E：API/ABI 版本协商）。
 *
 * ## 是什么 / 不是什么
 *
 * 这是「内核向 mod 作者承诺的 API 面」的版本号，与 [ModManifest.version]（mod 自己的语义版本，
 * 形如 `1.4.2`，用于展示/更新提示）是**两件独立的事**，互不推导：
 *
 * - [VERSION] 由**本体内核**发布：内核升级到某个 SDK 版本，这个常量跟着递增；
 * - mod 侧 [EraMod.apiVersion] / [ModCarrierDeclaration.apiVersion] 的缺省值就是作者**编译时**
 *   所对的那版 [VERSION]（作者不改代码就自动跟随）。
 *
 * 两者都只存在于 **Kotlin 代码声明 + `.rt2` 侧车**里，**不写进 `ModManifest` 的线格式**
 * （manifest 列集由 manifest 线格式维护，版本协商不占它的列 —— 避免与 manifest 格式升级相撞；
 * 作者不要试图把 apiVersion/dataVersion 塞进 manifest 字段，宿主不从那读）。
 *
 * ## 装载期规则（单向兼容）
 *
 * 宿主装载时比较 `mod.apiVersion > ModApi.VERSION`：
 *
 * - `>` ⇒ 这个 mod 需要更新的契约：**只拒这一个 mod**（`active=false`，原因经
 *   `mod.install pkg=… active=false failure=…` 日志通道上屏），其余 mod 与本体照常装载；
 * - `<=` ⇒ 正常装载（老 mod 不声明时取编译期缺省值，等价于「与编译它的内核同版」）。
 *
 * ## 递增规则（发布纪律）
 *
 * 1. 只增不减；发布过的值不复用、不回退。
 * 2. 任何**作者可见 API 面**的新增或变更（[ModContext] 的新属性、[EraMod] 的新回调、既有签名/语义
 *    的破坏性调整、SDK 行为约定变化）都要 +1 —— 老内核不认识这些面，必须能按上面的规则拒绝新 mod。
 * 3. 纯内部实现、日志文案、性能优化、不改变作者面契约的 bug 修复**不** +1。
 * 4. 与 [ModManifest.version] / [EraMod.dataVersion] 的递增完全独立，不由它们推出。
 *
 * ## 当前取值
 *
 * `2` = 在 v1 之上追加两处作者面：per-mod 设置面（[ModContext.settings]，RT2 波 Lane D）与
 * 跨 mod Kotlin 服务注册面（[ModContext.services]，Lane S）。两者都是**新增**：v1 编译的 mod
 * 不读它们、照常装载；反过来按 v2 编译的 mod 用到这两个属性时，v1 内核不认识 ⇒ 装载期按
 * 上面的单向兼容规则只拒这一个 mod。
 *
 * `1` = 首个冻结的作者面契约：全部 [ModContext] 属性（logger/runtime/entities/relationships/roster/
 * events/hooks/phases/jobs/interactions/actions/query/functions/storage/gameState/rng/timing/ui）
 * 加 [EraMod] 的六个生命周期回调，即 RT2 波 A–G 收口后的形态。
 *
 * `3` = 新增作者面属性 [ModContext.resources]（RT2 mod 资源注入第一刀：按包只读
 * `mods/rt2/<packageId>.assets/` 的字节存储面，语义与边界见 [ModResourceApi]）；
 * 其余 [ModContext] 属性与 [EraMod] 回调签名不变。老 mod（apiVersion 缺省 1）照常装载。
 *
 * `4` = [EventApi.trigger] 新增「mod 主动触发事件」作者面（v4 时点只允许两次 VM run 之间调用；
 * 线程/重入/装配边界见该方法 KDoc）。既有方法签名与语义不变；按 v3 及更早编译的 mod
 * 不调它即完全不受影响。
 *
 * `5` = [HookOptions.continueOnHandlerFailure] 新增「处理器失败后撤销该槽」作者面（缺省 `true`
 * = 与历史逐位一致）。旧 mod 不声明即维持既有行为；按 v5 编译且显式设 `false` 的 mod 要求内核
 * 认识这个语义，故按第 2 条递增。
 *
 * `6` = [EventApi.trigger] 的调用位置语义放宽：VM run 进行中调用不再是「拒绝」，而是**延迟到该 run
 * 收尾后按 FIFO 派发**（v6 时点：两次 run 之间仍是当刻立即派发；非 VM 线程与事件派发中仍拒）。
 * 这是作者面语义变更（v5 内核会抛 ISE 的位置 v6 受理），故 +1；按 v5 编译的 mod 只要不在 run 内
 * 依赖「抛异常」这一行为即不受影响。
 *
 * `7` = 新增浮层图片元素作者面 [ModUiElement] / [modUiImage]（结构化元素 + 资源名引用；
 * 只为**新增**面，既有 `UiApi.registerInteraction` 文本项语义不变）。渲染降级由宿主承担，
 * 接线见 app 侧 `ModUiSurface`；按 v6 及更早编译的 mod 不声明元素即不受影响。
 *
 * `8` = [EventApi.trigger] 的拒绝面再收窄：**事件派发过程中**（事件桶处理器 / hook 处理器里）调用
 * 不再抛 ISE，而是并入同一条延迟队列，**在本轮事件派发收尾后按 FIFO 补派**；连环触发（A 触发 B、
 * B 再触发 A）受每轮 64 条的链上限硬闸约束，到顶停止入队并落一条 WARN。至此只剩「非 VM 线程」与
 * 「装配缺失」两种拒绝。按 v7 及更早编译、依赖「派发中抛异常」这一行为的 mod 需留意（其余不受影响）。
 * `9` = `UiApi` 新增 [UiApi.registerImage] 声明面：作者把浮层图片元素**注册**进宿主浮层（v7 只给了
 * [ModUiElement] 元素模型，但当时没有任何作者可用的注册入口，元素只能靠测试注入）。声明期校验与
 * v7 元素模型同口径；未接线/未装配时渲染侧仍按 v7 的降级纪律处理。按 v8 及更早编译的 mod 不调用
 * 即不受影响。
 *
 * `10` = [StringsApi] 新增「mod 自带三语文案」作者面：[ModContext.strings] 的声明/解析入口
 * （`declare`/`of`/`has`/`language`），浮层标签先问作者文案、未声明回落既有技术标识。宿主侧语言码
 * 由壳层注入（`ModRuntimeHost.language`）。按 v9 及更早编译的 mod 不声明文案即不受影响（缺省
 * getter fail-closed 抛 UOE，不为老装配静默兜底）。
 *
 * `11` = [AudioApi] 新增「mod 自带音频」作者面：[ModContext.audio] 的 `play`/`stop`，播放汇由
 * 壳层注入（`ModRuntimeHost.audioSink`）。与引擎 `SoundChannel` 完全隔离：不抢既有 10 声道、
 * 不受 `STOPSOUND`/`BGMCONTROL` 影响，`stop()` 只停本包自己放的声音。按 v10 及更早编译的 mod
 * 不放声音即不受影响（缺省 getter fail-closed 抛 UOE，不为老装配静默兜底）。
 *
 * `12` = [EraMod] 新增依赖声明作者面 [EraMod.requires]：packageId 列表，装载期按它做稳定拓扑排序，
 * 缺依赖 / 成环 / 依赖未成功启用一律 fail-closed 拒载（原因经既有
 * `mod.install pkg=… active=false failure=…` 上屏）。缺省空列表 = 装载顺序与 v11 逐位一致；
 * 按 v11 及更早编译的 mod 不声明即不受影响，按 v12 编译且声明依赖的 mod 由装载期单向兼容规则
 * 挡在老内核外（老内核的 `EraMod` 没有这个属性）。
 *
 * `13` = 耗时归因面从「只读」扩到**读写**：[TimingApi.record] 与扩展
 * [com.kotera.port.modapi.measure] 让作者把自己的代码段记进与引擎四个测量点**同一张表**（同
 * `(packageId, scope)` 聚合、同 `count/total/max/average/last` 口径），因此作者 scope 也会出现在
 * `samples()` 的降序表与宿主 `mod.timing …` 日志里。`record` 接口方法带缺省实现且 fail-closed 抛
 * UOE（未接账本的老装配不静默丢弃作者计时）。按 v12 及更早编译的 mod 不调用即完全不受影响。
 *
 * `14` = [EventApi] 新增事件名**只读查询**面：[EventApi.exists] 与 [EventApi.knownEventKeys]，
 * 让作者在 `register`/`trigger` 之前就能自查「引擎认不认这个事件名」。真源仍是装载期注入的已知事件集
 * （与既有 known 闸同源同归一规则 `trim().uppercase`），查询面只是它的只读投影，不新增第二份真相。
 * 两个方法都带缺省实现且 fail-closed 抛 UOE（未接线的老装配不静默答「没有这个事件」——
 * 那会让作者把「引擎没这个事件」和「宿主没接线」混为一谈）。按 v13 及更早编译的 mod 不调用即不受影响。
 *
 * `15` = ModDX 创作体感系列三面（各自带缺省实现/缺省参数，互不强制）：
 * - [EraMod.onSettingsChanged]：玩家改本包设置并持久化成功后的热通知回调（缺省空实现；
 *   宿主派发前经内部重注缝刷新 `context.settings`，回调里读到的已是新值）；
 * - [GameStateApi.hasIntVar] / [GameStateApi.hasStrVar]：全局变量存在性探测（缺省 false =
 *   台架/未接线口径；既有 getIntVar/getStrVar 哨兵语义不变，专治拼错变量名静默 0）；
 * - [UiApi.registerInteraction] 增 `visible` 谓词形参（缺省 null = 恒可见）：交互项动态显隐，
 *   谓词在宿主查询/命中时现求值，不可见项不出快照、click 不命中。
 * 按 v14 及更早编译的 mod 不使用新面即完全不受影响。
 *
 * `16` = [HookApi] 新增函数钩子**只读查询**面：[HookApi.registrations] 与 [HookRegistration]
 * （ModDX2-G3），让作者在运行前后都能自查「谁在钩同一函数、什么顺序、priority 撞没撞」。
 * 投影序 = functionKey 字典序 → priority → 声明序，与钩子派发的槽确定性序（HookPipeline 同源）
 * 一致；真源仍是链接期槽表，查询面只是它的只读投影，不新增第二份真相。`registrations` 带缺省实现
 * 且 fail-closed 抛 UOE（未接线的老装配不静默答「没有钩子」——口径与 v14 的 [EventApi.exists]
 * 同形）。按 v15 及更早编译的 mod 不调用即完全不受影响。
 *
 * `17` = [EraMod] 新增**存档升级回调** [EraMod.onPackageUpgrade]（ModDX2-A）：装载既有存档且本包
 * 记账版本 ≠ 当前 manifest 版本时、在 onSaveLoaded 之后派发，供作者迁移 per-package storage
 * 旧数据（对标 Factorio migrations.lua；首次见到本包只记账不回调，记账键 `__kotera.pkgVersion`
 * 为宿主保留）。缺省空实现；按 v16 及更早编译的 mod 不覆写即完全不受影响。
 *
 * `18` = [modDeclarations] 新增 `minApi: Int = 0` 形参（缺省 0 = 不设闸 ⇒ 既有调用点源码零改动、
 * 产物字节逐字不变）：Kotlin 载体终于能像口上包（`pack-mod --min-api`）一样声明「最低引擎 API」，
 * 装配期由内核侧的 `ModuleDescriptor.minApi` 走既有整链拒载闸。manifest 只在 `minApi > 0` 时升
 * `RT2MANIFEST/6` 并写 `min-api` 段；`minApi = 0` 仍是原来那个版本号、原来那些字节。
 *
 * `19` = [ModManifest] 新增 `declarationPositions: Map<String, String> = emptyMap()` 作者面
 * （ModDX-3 DX3-C）：声明原文 → `文件:行号` 的可选位置表。写侧由 `modgen` 透传进 manifest 的
 * `RT2MANIFEST/7 declaration-positions` 段，读侧由内核 `DeclarationRegistry` 在声明冲突消息里
 * 回显定位（无位置则沿用旧文案，逐字不变）。空表不升 manifest 版本、产物字节与 `/3`–`/6`
 * 逐字相同；引擎不解析、不猜、不从反射造行号，值完全由作者填写，仅用于诊断。按 v18 及更早
 * 编译的 mod 不声明该字段即完全不受影响；老内核不认识该字段，故按第 2 条递增。
 *
 * `20` = [GameStateApi] 新增**受控写**作者面（ModDX4-B1）：[GameStateApi.setIntVar] /
 * [GameStateApi.setStrVar]，配套 [ModManifest.writeGrants] 声明域（`RT2MANIFEST/8` 的
 * `write-grants` 可选段 + [WriteGrantDecl]）与声明 DSL `writeGrant(key, type)`。写经
 * RuntimeScheduler 排队到转移边界（API 层禁止即时写）；授权 fail-closed：本包 global-dims
 * 变量免授权，原版键须 writeGrant 声明且类型一致，未声明键写当场抛 IllegalArgumentException
 * （文案对齐 SettingsApi 未声明键口径）；两个写方法都带缺省实现且 fail-closed 抛 UOE
 * （未接线/旧装配不静默吞写）。空 writeGrants 不升 manifest 版本、产物字节与 /3–/7 逐字相同。
 * 按 v19 及更早编译的 mod 不调用新方法即不受影响。
 *
 * `21` = [HookApi] 新增 hook 可挂函数键**只读查询**面（ModDX4-B3）：[HookApi.knownFunctionKeys]，
 * 作者在声明/绑定 hook 之前就能自查「能钩什么」——与 v14 的 [EventApi.knownEventKeys] 完全同构：
 * 真源 = 链接期 `SymbolCatalog.bindings` 的非事件胜者键集，经宿主 `ModRuntimeHost.knownFunctionKeys`
 * 灌入；查询面只是它的只读投影，不新增第二份真相。配套 [HookApi.register] 拼错闸：宿主灌入函数
 * 目录后，绑定到目录外目标键当场抛 IllegalArgumentException 并附最近 3 候选（编辑距离 → 名字序，
 * 口径与 events 未知名拒绝一致）；未灌源（台架/旧装配）= 空集，查询面答空集、register 不校验，
 * 与加闸前逐位一致。knownFunctionKeys 带缺省实现且 fail-closed 抛 UOE（未接线的老装配不静默
 * 返回空集）。按 v20 及更早编译的 mod 不调用即不受影响。
 *
 * `22` = [FunctionApi.register] / [FunctionApi.override] 返回 [Registration]（卸载撤销与覆盖
 * 回滚）：两条写口原先返回 Unit，宿主 onDisable / shutdown / 安装失败回滚对 CALLSHARP 函数
 * 无法撤销（卸载后仍可被调用 = 越权）。现在 register 的 unregister() 幂等移除本函数（槽已被
 * 后续覆盖者换掉时不动），override 的 unregister() 把槽恢复为覆盖前实现（宿主内建或先注册
 * 者）并在覆盖前未被覆盖过时清「已覆盖」留痕。**注意：v22 当时把这两个口的返回类型从 Unit
 * 改成 [Registration]，在 dex/JVM 描述符层是破坏性变更（旧预编译 mod 调用点是 `(…)V`，新宿主上
 * 首次调用即 NoSuchMethodError）；该破坏在 v35 已修复——旧口恢复 Unit 描述符并标 deprecated，
 * 带回执的新口改名 [FunctionApi.registerTracked] / [FunctionApi.overrideTracked]。见下方 `35` 段。
 *
 * `23` = 冻前收口三面（互不强制，各自缺省即维持 v22 行为）：
 * - [ModApiCapability] 能力位枚举（15 位）+ [EraMod.requiredCapabilities] 声明面 + [ModApi.ALL_CAPABILITIES]
 *   只读全集：把「契约版本够」细分成「这些面真的接线了」，装载期按声明集与真实接线集求差，
 *   缺位只拒该 mod（详见 [ModApiCapability] 的装载期规则）。缺省空集 = 不协商，按 v22 及更早
 *   编译的 mod 逐位不变。
 * - [ReservationKey] 的 kind 契约工厂：[ReservationKey.KIND_CHARA] 常量 +
 *   [ReservationKey.forChara] / [ReservationKey.custom]。此前作者只能手拼 `"chara"` 与
 *   `raw.toString()`，拼错即变成另一个预留域（静默不互斥）；工厂把 key 契约（十进制 raw 串、
 *   拒绝空实体）收进 SDK，构造语义零变化（老构造仍然可用、旧调用点逐位兼容）。
 * - [TimingScopes] 作用域名常量与 [TimingScopes.author] 拼接器：v13/v22 只给了 [TimingApi.record]
 *   这个写口，作用域名全靠作者自己拼、拼法各异导致读数表不可聚合。常量表只是**命名约定**的
 *   固化，不改变 [TimingApi] 的任何校验与上限语义。
 *
 * `24` = 宿主桥窄契约面（Wave 2D，v36 起三个令牌更名为 [SuccessionBridge] / [SuccessionCapable] /
 * `successionBridge`，成员与语义一个不变；v24–v35 的旧名见 `36` 段）：[NestedDecisionDriver] /
 * [NestedArbitrationCapable] / [OuterRoundDomainProvider] 三项自 v24 起名字未变。
 * 让宿主（app 壳层）经能力接口探测与转发，彻底斩断壳层对具体业务 mod 的编译期依赖。纯新增接口，
 * 按 v23 及更早编译的 mod 不实现即不受影响。
 *
 * `25` = 声明式渲染面（[ModContext.render]，详见 [com.kotera.port.modapi.render.RenderApi]）：
 * 作者用 [com.kotera.port.render.api.RenderDecl] 声明「哪一屏的哪个片段由本包接管」，
 * 节点树校验与 RT2SCREENS 屏声明格式（声明了根级 \`theme=\` 的包写 /2，其余仍写 /1）由 :render-api 提供。新增能力位
 * [ModApiCapability.RENDER]；宿主未接线时该属性是显式 fail-closed 桩（点名 packageId 抛
 * UnsupportedOperationException），不返回静默空实现。纯新增面，按 v24 及更早编译的 mod
 * 不调用即不受影响。
 *
 * `26` = 口上四级回退路由面（FAMILY-READY M2 = CONTRACT-A2-KOJO-ROUTING 实现波）：
 * [ModContext.kojoRoute]（[KojoRouteApi]：claimCharacter / claimFunctionKey / routes /
 * knownFunctionKeys，配套 [KojoRouteHandler] / [KojoRouteContext] / [KojoRouteDecision] /
 * [KojoRouteRegistration] / [KojoRouteKind]）+ [ModApiCapability.KOJO_ROUTE] 能力位。
 * 按角色 / 按函数键接管语料口上派发，让位即放行到 ①语料口上 → ③全局默认 → ④引擎静默
 * （A2 契约 §1 语义真源）；挂点复用 hooks 同一条派发漏斗，不新增第二加载面。接口缺省
 * fail-closed 抛 UOE（未装配口径与 [ModContext.audio] 同形）。按 v25 及更早编译的 mod
 * 不调用本面即完全不受影响。
 *
 * `27` = 词库插排作者面（FAMILY-READY M3 作者面波）：[ModContext.lexicon]（[LexiconApi]：
 * define / pick / entries / defineCsv，按包作用域投影 core LexiconRegistry 的「槽 → 加权池 +
 * 防重复抽取」原语；随机源与 [RandomApi] 同源 Sfmt19937 缝，抽取不消耗游戏 RNG）+
 * [ModApiCapability.LEXICON] 能力位。接口缺省 fail-closed UOE（不静默空池）。按 v26 及更早
 * 编译的 mod 不调用本面即完全不受影响。
 *
 * `28` = 实体里程碑面（FAMILY-READY M5 实体里程碑波）：[ModContext.milestones]（[MilestoneApi]：
 * onDaily 每日一次跨日实体遍历——引擎枚举已投射实体并隔离失败，阈值判断归 mod 策略）+
 * [ModApiCapability.MILESTONES] 能力位。接口缺省 fail-closed UOE（不静默空遍历）。按 v27
 * 及更早编译的 mod 不调用本面即完全不受影响。
 *
 * `29` = hook 目标键 selector 面（HOOKGLOB1 波）：[HookDecl] 新增 [HookDecl.minMatches]（命中下限，
 * 缺省 1）与 [HookDecl.allowEmpty]（只与 `minMatches = 0` 合法共存）两个声明字段，
 * [HookOptions] 同名透传。[HookDecl.targetKey] 含 `*` / `?` 时按整键 glob 在**装配期**展开成
 * 命中键集合（`*` = 任意长含 0、`?` = 恰好一个 UTF-16 code unit、连续星号折叠；禁正则、禁转义）；
 * 零命中不再静默建空槽 —— 命中数低于 [HookDecl.minMatches] 即装配期硬失败。为什么必须升：这两个
 * 字段与展开语义都是作者可见新面，老内核不认识它们会把 selector 当精确键并在命中数为 0 时给出
 * 与作者意图相反的结论。按 v28 及更早编译且不声明 selector 的 mod 逐位不受影响：缺省即精确键、
 * 命中数恒为 1，manifest 产物字节不变（仍写 `RT2MANIFEST/9`，无 `hook-targets` 侧表）。
 *
 * `30` = ERB 可见物面（MOD-OWN-1 B）：manifest 里的 `#DIM ... GLOBAL` 声明（`globalDims`）从
 * 「只进 `DeclarationRegistry` 快照」变成**装配期真声明** —— 内核在 `install` 内、`onLoad` 之前
 * 按包序把每条声明落进 `VariableStore`，于是 mod 的 ERB 脚本可以按裸名读写这些变量；同包任一条
 * 声明失败即整包 fail-closed（`active = false`，拒绝装载而不是带病运行，冲突在声明相位判死）。
 * 为什么必须升：v29 及更早内核只登记不消费，同一份 manifest 在旧内核上变量面**静默缺失** ——
 * 脚本读到未声明变量得到的 `CodeEE` 会被作者误判成自己写错，无法与「内核不支持」区分。
 * 按 v29 及更早编译且不使用 `#DIM ... GLOBAL` 的 mod 逐位不受影响。
 *
 * `31` = 切场景显式信号面（ASYNC-B2）：新增 [ModContext.sceneSignal]（[SceneSignal.notifySceneChanged]）
 * 作者面。Mod 在确认同一局内换地图 / 换场景真正完成后显式扣一次扳机，信号经 core-vm 既有
 * `ProcessRuntime.requestSceneChange()` 在**下一条语句执行前**的语句边界回调宿主；引擎不做任何
 * 语料变量推断（BGIMAGE 指令族在 3818 个 ERB 零命中、`現在位置` 是写入点混杂的逐角色 CFLAG、
 * `@CHARA_MOVEMENT` 是时间 tick 而非玩家移动事件，详见 [SceneSignal] KDoc）。接口缺省 fail-closed
 * 抛 UOE（未装配的台架 / 旧实现不改）；按 v30 及更早编译的 mod 不调用即完全不受影响。
 *
 * `32` = 角色只读面（REQ-MODAPI-RW-MOTIVE REQ-1，P0）：新增 [ModContext.characterRead]
 * （[CharacterReadApi]：`intOf` / `strOf` / `relationOf` / `canRead`）+ 能力位
 * [ModApiCapability.CHARACTER_READ]。按**瞬时 charIndex** 读原版角色量（CFLAG / ABL / TALENT /
 * MARK / EXP / BASE / TCVAR / CSTR / RELATION …），键语法就是 ERB 写法省掉角色槽
 * （`CFLAG:好感度` / `CDFLAG:1:発情` / `RELATION:こいし`），关键字走引擎同一条 CSV / 角色名通道。
 *
 * 为什么必须升：这是一块**新的作者可见读面**，而且它的失败口径与 [GameStateApi] **相反**
 * （缺变量抛 [IllegalArgumentException] 而非返哨兵 0）—— 老内核不认识这个属性，按 v32 编译
 * 并使用打分器的 mod 在 v31 内核上会读不到角色状态；若按哨兵语义静默降级，「所有人好感度都是 0」
 * 会变成查不出根因的软故障，正是本面要根治的那种。装载期按单向兼容规则只拒该 mod。
 * 按 v31 及更早编译的 mod 不读该属性即逐位不受影响（`GameStateApi` 的既有哨兵语义一字未改）。
 *
 * `33` = mod-api 发现面三件套（REQ-MODAPI-RW-MOTIVE 的 P2 余项）：
 * ① [HookContext.declaredArity] / [HookContext.isOmitted] 明文化「缺省形参不进 args」
 *   —— args 恒为调用点实参，省略形参走引擎私有 ARG/ARGS 默认值绑定（C#
 *   `Runtime/Script/ExecutionContext.cs:28-60`），形参数取 `FuncMeta.argIntCount + argStrCount`；
 * ② [GameStateApi.knownGlobals] 给出当前会话可读全局变量全集（真源 = 运行期声明表的
 *   0 维 / 1 维非角色投影，未灌源空集不猜）；
 * ③ [EventApi] KDoc 钉死「语料事件直接 register、不需要 manifest 声明事件成员；自造键走 declare」。
 * 为什么必须升：①② 是作者可见的新方法 / 新字段，v32 内核不认识它们会把 `isOmitted` 判据退化成
 * 猜 `args.size`、把「不知道全集」误判成「没有全局变量」。按 v32 及更早编译的 mod 不调用
 * 新面即逐位不受影响。
 *
 * `34` = Kotlin → ERB 函数调用面（REQ-MODAPI-RW-MOTIVE REQ-4）：新增 [ModContext.eraCall]
 * （[EraCallApi]：`call(functionKey, args)`）+ 能力位 [ModApiCapability.ERA_CALL]，让 mod 按
 * 函数键复用已装载的非事件 ERB 函数并取回 RESULT 投影。可在 VM 执行中（hook 处理器里）调用
 * —— 借派生 VM、位置实参绑定、独立深度上限 8、不经过函数 hook 桶（避免自身调用链递归触发）。
 * 为什么必须升：v33 内核没有这个属性，按 v34 编译并使用它的 mod 在老内核上无从调用；
 * 「靠二次实现 ERB 语义」正是本面要消除的零漂移风险。按 v33 及更早编译的 mod 不调用本面即
 * 逐位不受影响。
 *
 * `35` = 受控写面两条（REQ-MODAPI-RW-MOTIVE 的 P1 余项）：新增 [ModContext.characterWrite]
 * （[CharacterWriteApi]：按瞬时 charIndex 写角色整型量）+ [ModContext.arrayWrite]
 * （[ArrayWriteApi]：按显式下标写数组元素），配套能力位 [ModApiCapability.CHARACTER_WRITE] /
 * [ModApiCapability.ARRAY_WRITE]，授权来自 manifest 新段 `character-write-grants` /
 * `array-write-grants`（`RT2MANIFEST/11`，两段末尾追加、空表不写）。
 * 为什么必须升：① 两个 `ModContext` 新属性是作者可见面；② 新 manifest 段要求内核认识 `/11`
 * （老内核读到首行 magic 即 fail-closed 拒载，不会误读成「授权为空」而静默拒写）；
 * ③ 授权语义与既有 `write-grants` **刻意不同**（角色量 / 显式下标 / 需 SAVEDATA），
 * 老内核没有这套闸，按 v35 编译的包在老内核上会「声明了却写不进去」。按 v34 及更早编译的
 * mod 不调用这两个面即逐位不受影响。
 *
 * `35`（续，F-M-01 二进制兼容修复）= [FunctionApi.register] / [FunctionApi.override] 恢复为返回
 * `Unit` 的旧描述符 `(…)V` 并标 [Deprecated]（WARNING），新源码改用
 * [FunctionApi.registerTracked] / [FunctionApi.overrideTracked] 取 [Registration] 撤销回执。
 * 旧 Unit 口在宿主包装层内部转调 tracked 口并把回执收进 registrationSink，故旧 dex 走旧口注册的
 * 函数在卸载 / 安装失败回滚 / shutdown 时仍被撤销。**surface 整数版本单调增不等于二进制兼容**：
 * 返回类型 / 参数描述符 / 常量值 / 默认参数的变更都可能让已发布第三方 mod 在调用点
 * NoSuchMethodError / NoSuchFieldError；这类变更必须新开方法名（或新常量名），不得改旧口签名。
 *
 * `36` = 宿主桥去业务词（MODAPI-UNBRAND 续）：`HeirSelectionBridge` / `HeirSelectionCapable` /
 * `heirSelectionBridge` 更名为 [SuccessionBridge] / [SuccessionCapable] / `successionBridge`。
 * 成员签名、返回语义、调用时机一个不变，**只换名字**——动机是这三个词带着具体玩法的业务设定
 * 挂在框架公共面上（源码业务词闸此前靠路径 + 令牌精确豁免挡着），框架面不该被单一业务玩法染色。
 * 为什么必须升：这是**源码级破坏性变更**，按 v35 及更早编译的 mod（实现或引用这三个名字的）
 * 在老内核上仍是旧接口，在新内核上编译不过 ⇒ 必须重编并改三处名字。不引用这三个名字的 mod
 * 逐位不受影响（其余宿主桥接口与全部既有 API 面零变化）。
 *
 * `37` = 跨 mod 服务注册面 [ModServiceRegistry] 的类型键由 JVM-only 的 `Class<T>` 迁移为跨平台
 * `KClass<T>`（作者侧调用由 `Foo::class.java` 改为 `Foo::class`）。这是 iOS/Native 可编的必要迁移：
 * `java.lang.Class` 在 Kotlin/Native 不存在，commonMain 无法继续引用。**源码级破坏性变更**：按 v36
 * 及更早编译、调用 `publish` / `find` / `owners` 并传 `Foo::class.java` 的 mod 在新内核上编译不过，
 * 必须改传 `Foo::class` 并**整体重编**（v36 及更早的编译产物与新签名不二进制兼容）；JVM 侧另在
 * jvmMain 提供 `Class<T>` 收口扩展，让旧 `Foo::class.java` 调用形状在 JVM 源码层仍可编译（仅源码
 * 兼容，不承诺二进制兼容，mod 本就随内核每版重编）。`publishedTypes()` 的全限定名字符串口径不变：
 * JVM 实现仍取 `Class.name`，嵌套类的 `$` 分隔符原样保留，观测面不悄悄变形。不使用服务面的 mod
 * 逐位不受影响。
 */
object ModApi {
    /** 本内核向 mod 作者承诺的 API 面版本（递增规则见本对象 KDoc）。 */
    const val VERSION: Int = 37

    /**
     * 本内核认识的全部能力位（= [ModApiCapability] 枚举全集）。
     *
     * 供作者自查与诊断面使用：`requiredCapabilities ⊆ ALL_CAPABILITIES` 恒成立（声明集本来就是
     * 这个枚举的子集），真正的判据是装载期与宿主支持集求差。别把它当「本机支持集」——宿主支持
     * 集是装配事实（`ModRuntimeHost.supportedCapabilities`），可用位可能远少于全集。
     */
    val ALL_CAPABILITIES: Set<ModApiCapability> = ModApiCapability.entries.toSet()
}
