# :desktop —— 纯 JVM 桌面宿主（DS-2 最小闭环）

> 本模块在 DS-2 由「惰性占位」接线为**能真跑起来的最小闭环**：在 Windows 上用一条
> `:desktop:run` 命令起一个桌面 JVM 进程，消费**同一份** `erbc.v1` 四件套，跑通
> boot（`BEGIN TITLE`）与至少一个回合，并把可核对读数打到 stdout。
>
> 契约：桌面宿主消费点表与落点约定见开发侧契约归档（DS-2 棒）；
> 派工：引擎自治路线 DS-2 行。
>
> DS-3（2026-12-05）在 DS-2 闭环上叠加 **headless 渲染事件捕获**：不产出像素、不开窗口，
> 只把 core-vm 真实渲染调用序列化成 JSONL 落盘（见「DS-3 headless 渲染事件捕获」）。

## 边界（重要）

- **本模块不建窗口**：AWT 壳层已删除（2026-12-08）。窗口与呈现归 `kotera-render` crate
  （`docs/CONTRACT-RENDER-WGPU-1.md` §6，R5a 落地）。本模块保留 `--pump` 帧泵
  （`ScreenAssembly.pump` → PNG / 压测读数）供无人值守核对；DS-3 的 headless 渲染事件捕获仍在。
- **不改 core-vm / app / platform**：desktop 只 `implementation(project(":core-vm"))`，
  走 core-vm main 公共 API（`ProgramLoader` / `BootMetadata` / `GameSession` /
  `QueueInputSink` 等）。`StmtOffsetSidecar` 由 `ProgramLoader.loadMapped` 内部消费，
  桌面侧不另造解析。
- **不写桩、不 mock**：真实装载、真实 boot、真实向 `inputSink` 喂输入。
- **真实 SQLite**：TITLE 链 `@SYSTEM_TITLE → QOL_DB_INIT → GRAPH_DB_INIT` 会执行 SQL，
  故接 `:sqlite-adapter` 的 `AndroidXSqliteDriver` + `sqlite-bundled-jvm`（与 `tools:vmdbg`
  同一适配器/引擎）。读根 = 游戏根（只读 seed），写根 = 沙箱 `--work/sql`（默认
  `%TEMP%/eratw-desktop/sql`），游戏语料不被改写；缺驱动会在 `SQL_CONNECT` 抛 `CodeEE`。

## 运行

工程根 = 本仓根目录（`settings.gradle.kts` 所在处），环境变量按自己的机器填：

```powershell
$env:JAVA_HOME='<你的 JDK 17 目录>'
$env:Path="$env:JAVA_HOME\bin;$env:Path"

.\gradlew.bat :desktop:run -PkoteraArtProfile=dummy.prof `
  -Pdesktop.erbcDir=<erbc.v1 目录> `
  -Pdesktop.gameDir=<游戏根目录>
```

可选：

- `-Pdesktop.xmx=3g`（默认 3g；全量 `program.erbc` ≈ 402 MB 映射 + `program.meta` ≈ 60 MB）。
- main 参数：`--erbc-dir=<dir>`、`--game-dir=<dir>`、`--work=<dir>`（SQLite 等写盘沙箱根，
  默认 `%TEMP%/eratw-desktop`）、`--turns=N`（默认 1，上限 5）、
  `--input=<text>`（强制每回合输入；缺省按等待点类型取默认值，INT→`0`，STR→默认串）。
- 环境变量：`KOTERA_ERBC_DIR` / `KOTERA_GAMEDIR`；缺省候选路径相对 `eratw.projectRoot`
  （由 Gradle 经 `-Deratw.projectRoot` 传入）解析。

> 已知配置期坑：缺 `-PkoteraArtProfile` 时既有 `convertArtProfile` 会在配置期抛错
> （与本模块无关），故命令带 `-PkoteraArtProfile=dummy.prof` 绕开。

## stdout 读数（`[desktop]` 前缀，便于 grep）

- 环境：JVM 版本、最大堆、解析出的 `erbcDir` / `gameDir`。
- 装载清单：运行时消费的三件（`program.erbc` / `program.meta` / `program.stmt.idx`）
  字节数；`manifest.txt` 仅桌面侧读取做核对（core-vm 运行时不读它）。
- manifest 头：`manifest-format` / `format-version` / `container-magic` /
  `container-version` / `build-mode` / `artifacts` / `source-files` 与 `program.*` 统计。
- 交叉核对：每个 `artifact` 行的字节数与 SHA-256 对磁盘文件；`container-version` 对
  core-vm `MappedErbc.header.version`；`program.instructionCount` 对 manifest 指令数。
- 阶段耗时：`estimateHeap` 预检、`loadMapped` 总耗时与各 `load-stage`、`BootMetadata.read`、
  `GameSession` 装配、boot、每回合。
- boot 结果：是否到达输入等待点、`terminal`、`systemState`、`currentFunction`、
  控制台行数、等待请求类型、首个返回 `StateStep`、控制台尾部。
- 回合指标：提交文本与是否被接受、`seqConsumedDelta`（输入序号增量）、
  `consoleLinesDelta`（控制台行数增量）、回合墙钟、`lastStep`、反射读到的
  `VM.executedSteps`（脚本停在输入等待点时该计数可能为 0，因它仅在 run 正常出口写；
  回合可观测性以序号/控制台增量/耗时/`lastStep` 为准）。
- 收尾：`RESULT=OK|FAIL` 与 `bootOk` / `turnOk`；进程退出码 0/1/2。

## 实测结果（2026-12-05，全量 402 MB `program.erbc`，本机工作树 @ `75e39f440`）

`BUILD SUCCESSFUL`、Java 进程退出码 0、`RESULT=OK bootOk=true turnOk=true`。关键原文读数：

- 装载：`runtimeLoadedArtifactCount=3`；三件字节与 SHA-256 对 `manifest.txt` 全部
  `bytesMatch=true shaMatch=true`，`allBytesAndShaMatch=true`；
  `manifest.container-version=2` 对 `MappedErbc.header.version=2` `match=true`；
  `loaded program.instructionCount=5399858` 对 manifest `match=true`。
- 耗时（进程内 `[desktop]` 分段，冷启动）：`estimateHeap ms=39`、`loadMapped total ms=1645`、
  `BootMetadata.read ms=5237`、`GameSession assemble ms=15384`、`boot ms=74390`（TITLE 建图链，
  到达首个输入等待点）、`turn#1 ms=2008`。首次 `gradlew :desktop:run` 因编译 `:sqlite-adapter`
  与 `:desktop`，Gradle 墙钟 9m17s（非 JVM 运行耗时；增量复跑编译为 UP-TO-DATE）。
- boot：`reachedInputWait=true terminal=null systemState=Normal currentFunction=SYSTEM_TITLE
  consoleLines=48`，等待 `INT form=VALUE`；控制台尾部为真实 eraTW 标题画面（`[0] 开始游戏` 等）。
- 回合：`submit='0' submitted=true consumed=true reachedNextWait=true seqConsumedDelta=1`，
  `currentFunction=ASK_CHOICES`，`lastStep outcome=REENTERED handler=beginTitle
  from=Title_Begin to=First_Begin calledFunction=SYSTEM_TITLE`，控制台切到「★★请选择游戏模式★★」。
- SQLite 实证：沙箱 `sql/plugins/qol_data.db` 全新生成 1,409,024 B（游戏种子目录原本无此文件），
  其余 `img_index.db / portrait_map.db / qol_card.db` 由适配器从种子复制。
- 说明：`consoleLinesDelta` 是当前屏幕缓冲行数，清屏/切屏可为负（本回合 -42），不是回合失败信号；
  回合推进以 `seqConsumedDelta`、`reachedNextWait`、`lastStep` 状态迁移与控制台内容切换为准。
  `vmExecutedSteps=0` 为预期：该计数仅在 `VM.run` 正常出口写，脚本停在输入等待点时不更新。

## DS-3 headless 渲染事件捕获（无像素、无窗口）

`RenderEventRecorder` + `RecordingGraphicsSink` 实现 core-vm 纯 JVM 接口
`com.kotera.port.core.host.GraphicsSink`（GRAPH_* 语句的宿主缝），在 `GameSession` 装配后经
**与 Android 完全相同的注入点** `session.runtime.execContext.graphics = ...` 安装
（Android 侧 `app/.../GameHost.kt:2383` 即同一赋值；`ExecContext.graphics` 的 setter 同步
aux 的 `GRAPHICS_SINK_SLOT`）。每次调用写一条 JSONL，含方法名、参数摘要、**调用方
core-vm 类/方法/行号与调用链**、线程、相对/墙钟时间、phase。

另有 `ConsoleFramePoller` 只读轮询 `session.console.tailText/displayLineCount`，在控制台帧变化时
补一条 `console-frame` 快照（**轮询采样，不是逐调用 sink**，`source` 字段明确标注）。

- 输出文件：默认 `%TEMP%/eratw-desktop/render-events.jsonl`，可用 main 参数
  `--render-events=<path>` 覆盖；首行为 `_meta` 自描述头，其后每行一个事件。
- 字段：`seq / tsMs / epochMs / phase(boot|turn|done) / source / method / caller /
  callerChain[] / thread / args{}`。
- 2026-12-05 实测（工作树 @ `8e830bed9`，全量 402 MB 产物，boot + 1 回合）：文件 9 行
  = 1 meta + **8 data**，`ConvertFrom-Json` 逐行解析 0 失败；分布
  `console-frame=6`、`setTextBgColor=1`、`setCbgLayers=1`。
- 调用来源实证（`callerChain` 原文）：
  - `setCbgLayers` ← `com.kotera.port.core.fn.GraphicsMethodsKt#pushCbgLayers:1968`
    ← `registerGraphicsMethods$lambda$58:1181` ← `BuiltinEvalContext#callFunctionRef:1318`
    ← `ProcessRuntime$evalContext$1#callFunctionRef:1365`（VM 线程 `desktop-eratw-vm`）。
  - `setTextBgColor` ← `com.kotera.port.core.sem.StatementExecutor#execInstructionFlat:620`
    ← `StatementExecutor#execute:338` ← `ProcessRuntime#executeStatementFlatRaw:1967`
    ← `VirtualMachine#execute:2621`。
- 控制台快照来自 core-vm `LineBufferConsoleSink`（如 boot 中 `字典加载完毕 用时6932毫秒`、
  标题 HTML 48 行、回合后 50 行含 `<button value='0'>[0] 开始游戏</button>`）。

### DS-3 契约缺口（决定 DS-4 / 渲染核心设计）

1. **`:render-api` 是纯声明式作者契约，没有 host 逐帧 sink**：全模块仅 `RenderNode`、
   `RenderContent` 两个 sealed 数据模型接口（`RenderNode.kt:14`、`RenderDeclModel.kt:58`），
   其余为 ScreenManifest/ScreenStateSnapshot/Fragment 值类型与 codec/validator；
   且 `render-api/build.gradle.kts` 不依赖 `core-vm`（仅 kotlinx-serialization-json），
   无法直接实现引擎渲染缝。
2. **引擎真实渲染缝在 core-vm `host.GraphicsSink` 与 `host.ConsoleSink`**：
   `GraphicsSink`（10 个方法，参数全为 Long/Int/String/List/`CbgLayerSnapshot` 纯 JVM 值类型，
   **无 Android Bitmap/Canvas 泄漏**）由 `GraphicsMethods`/`StatementExecutor` 调用；
   Android 经 `:render` 的纯 JVM 共享桥 `GraphicsSinkBridge` + `:platform.AndroidGraphicsSink`
   （`AndroidGraphicsSink.kt:47` `: GraphicsSink by GraphicsSinkBridge(...)`），桌面预览
   `tools/uipreview/JvmGraphicsSink.kt:34` 同构。desktop headless 直接实现 `GraphicsSink` 记录。
3. **`ConsoleSink` 无法从 desktop 注入**：`GameSession` 内部硬编码 `LineBufferConsoleSink`，
   `ProcessRuntime.consoleSink` 为 private（`ProcessRuntime.kt:195`）且无 public setter；
   `LineBufferConsoleSink` 也无 listener 钩子（仅 `frameSnapshot():699`、`loggedLines():1440`
   只读方法）。TITLE 主路径的 HTML shape/button 实际走 ConsoleSink，desktop 只能**轮询采样**，
   不能逐调用记录；逐调用需 core-vm 开放 ConsoleSink 注入点（核心改动，本棒红线不动 core-vm）。
4. **`ScreenStateSnapshot` 在 core-vm/desktop 无生产者**：它由 app 层
   `ScreenStateSnapshotBuilder`（`app/.../hybrid/ScreenStateSnapshotBuilder.kt:26`）从 `:render`
   的 `ConsoleScreen` + `FragmentExtractor` 片段每帧构造；desktop 若要产出 render-api 快照，
   需依赖纯 JVM 的 `:render`（`ConsoleScreen`/`FragmentExtractor`）并自建 builder，本棒未做。

## 源码

- `src/main/kotlin/com/kotera/port/desktop/DesktopBootMain.kt`：参数/路径解析、manifest
  核对、装载计时、会话装配、boot+回合驱动、渲染记录器安装与读数输出。
- `src/main/kotlin/com/kotera/port/desktop/RenderEventRecorder.kt`：JSONL 事件记录器、
  `RecordingGraphicsSink`（core-vm `GraphicsSink` headless 实现）、`ConsoleFramePoller`。
- `src/main/kotlin/com/kotera/port/desktop/ScriptPump.kt`：守护线程上的
  `beginStep(TITLE) -> resumeSystem()` 状态机泵（只读参照 core-vm 测试源集 VmPump 形态）。
