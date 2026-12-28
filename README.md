> **架构边界更新（2026-12-28）**：持续开发的 Rust 引擎、编译器、原生绑定与 wgpu/canvas 呈现层已统一迁入 MIT 的 [Rusera](https://github.com/Poboking/Rusera)。本仓继续维护 Kotlin/JVM 兼容引擎、差分 Oracle 与过渡期门面；`crates/` 及 `render-wgpu` 的 Rust 桥为冻结的遗留副本，仅供现有宿主切换，不再承接新功能。Kotlin 包名已迁至 `com.kotera.port`，旧命名空间不再作为公共 API。

<div align="center">

# Kotera

**简体中文** | [English](README_EN.md) | [日本語](README_JA.md)

[![License: MIT](https://img.shields.io/badge/license-MIT-263146?style=flat-square)](LICENSE)
[![CI](https://github.com/Poboking/Kotera/actions/workflows/ci.yml/badge.svg)](https://github.com/Poboking/Kotera/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.0.20-7F52FF?style=flat-square)
![JDK](https://img.shields.io/badge/JDK-17-263146?style=flat-square)
![Platform](https://img.shields.io/badge/platform-JVM-6a737d?style=flat-square)
![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen?style=flat-square)

**Kotlin 实现的纯 JVM ERA 引擎。**

</div>

Kotera 是用 Kotlin 编写的纯 JVM ERA 游戏运行时。它以 Emuera 的实际运行行为为兼容性基准，负责 ERB 脚本编译、字节码执行、游戏状态管理、存档读写和渲染数据输出。

Kotera 负责游戏运行逻辑，不负责具体界面。脚本执行、变量和角色状态、存档读写等工作由引擎处理；引擎把画面组织成显示列表等数据，再交给宿主应用呈现。因此，Kotera 不依赖 Android 或 Compose，宿主也可以使用自己的 UI 和图形方案。

Kotera 最初是为 EraTW 的 Android 移植而开发的。[EraTW Pocket](https://github.com/Poboking/eratw-pocket)（上游：画蛇添足版 4.981）是第一个接入 Kotera 的项目。引擎不包含游戏数据，也不依赖 Android，可以在桌面环境、服务器和 CI 中独立构建和测试。

## 核心特性

- **独立的 ERA 运行时**：实现 ERB 字节码执行、变量与角色系统、内建函数、随机数（含 SFMT19937）、存档读写及补丁运行时等核心能力。
- **Emuera 兼容性**：兼容性结论记录在 [`specs/`](specs/) 中，并尽可能附上 Emuera 源码的文件和行号，再通过差分测试检查实现是否符合这些结论。
- **AOT 字节码编译**：`tools/erbcc` 编译器将 ERB / ERH 脚本在构建阶段编译为 `.erbc` 容器，运行时通过 mmap 直接装载，避免重复解析脚本文本。
- **前端与引擎分离**：核心运行时不依赖 Android API，画面经显示列表输出，同一份引擎可以被 Android、桌面预览或无窗口测试宿主复用。
- **可扩展的运行时**：支持可链接 ERB 补丁（`.erbc` 模块链接）和 Himera Kotlin Mod API，配套 Mod 样例、模板、生成工具和免起引擎的单测台架。
- **跨平台运行与测试**：核心模块为纯 JVM，可在桌面环境与无图形 CI 中构建、测试；SQLite 会话通过端口与 `sqlite-adapter` 接线真实数据库。
- **可验证的编译结果**：编译器产物逐字节可复现，构建期核对编译器版本与源码指纹，防止「旧字节码配新引擎」的错配进入产物。

## 实际应用

[EraTW Pocket](https://github.com/Poboking/eratw-pocket) 是基于 Kotera 开发的首个 Android 原生 EraTW 应用。它将 Kotera 的游戏运行时、渲染模型与 Android 平台能力结合，提供无需模拟器即可运行 EraTW 的移动端体验，目前已作为实际游戏应用发布。

两个项目独立维护、分工明确：

| 项目 | 职责 |
|---|---|
| [Kotera](https://github.com/Poboking/Kotera)（MIT） | 游戏语义、虚拟机、脚本编译器、渲染模型与 Mod 扩展接口 |
| [EraTW Pocket](https://github.com/Poboking/eratw-pocket)（GPL-3.0） | Android 平台适配、界面交互、资源管理、Mod 宿主装配与应用生命周期 |

Kotera 与 EraTW Pocket 分开维护。其他 ERA 项目或宿主应用也可以接入 Kotera，不必依赖 EraTW Pocket 的 Android 实现。

## 架构概览

Kotera 将游戏语义、异步调度、渲染模型和宿主平台放在不同模块中。下游宿主目前通过 Gradle 复合构建（composite build）直接使用本仓库的模块：

```text
Kotera（本仓库，MIT）—— 游戏运行时与语义层
  ├── core-vm                  字节码执行、变量与角色、内建函数、存档、补丁运行时
  ├── core-async               帧泵、任务调度与运行时消息
  ├── render / render-api      纯 JVM 显示列表、文本网格、按钮命中与声明接口
  ├── render-ir / render-wgpu  帧图 IR、wgpu 渲染门面（底层由 crates/ 提供 Rust 实现）
  ├── himera-api               Mod API 契约（零 core-vm 依赖）
  └── tools/erbcc              ERB / ERH → erbc.v1 字节码编译器
              ▲
              │  Git 子模块 + Gradle includeBuild 源码消费
              ▼
EraTW Pocket（GPL-3.0）—— Android 宿主壳层
  ├── platform-android / platform-common   资源解包、音频、存档与平台能力实现
  ├── render-canvas / ui-contract          屏幕呈现、触摸命中与界面契约
  ├── mod-runtime                          Mod 宿主装配与内置载体注册表
  └── app                                  Jetpack Compose 界面与应用生命周期
```

脚本行为、内建函数、变量语义和存档格式由本仓库的 `core-vm` 与 `specs/` 定义，Android 宿主不应自行改变这些规则。遇到游戏行为与原版不一致的问题，请提交到 Kotera 仓库，即使问题是在手机上发现的。安装包、资源解包、界面交互或 Android 平台适配问题，则请提交到 [EraTW Pocket](https://github.com/Poboking/eratw-pocket)。

## 构建与测试

环境要求：

- JDK 17 或更高版本。Gradle Wrapper 已随仓库提供，无需单独安装 Gradle。
- **Git LFS**：仓库内置字体以 Git LFS 存储。如果本地未启用 LFS，请先执行 `git lfs install` 并 `git lfs pull`，否则测试会读到 LFS 指针文本而非真实字体文件。
- 如需编译 Android 兼容面测试或运行相关用例，需本机具备 Android SDK（CI runner 自带 SDK）。

```bash
git clone https://github.com/Poboking/Kotera.git
cd Kotera
```

常用命令（均从仓库根目录执行）：

```bash
./gradlew :core-vm:test             # 核心虚拟机模块测试
./gradlew :render:test              # 渲染模块测试
./gradlew :tools:erbcc:installDist   # 构建 erbcc 编译器 CLI
./gradlew :tools:vmdbg:installDist   # 构建虚拟机调试 CLI
```

编译游戏语料（需要自行合法获得游戏的 `ERB/` 目录）：

```bash
./gradlew :tools:erbcc:compileCorpus -Pcorpus=<ERB目录> -Pout=<输出目录>
```

产物写入 `<输出目录>/erbc.v1/`（含 `program.erbc`、`program.meta`、`program.stmt.idx` 与 `manifest.txt`）。也可以直接用上面 `installDist` 生成的 CLI：

```bash
tools/erbcc/build/install/erbcc/bin/erbcc compile --corpus <ERB目录> --out <输出目录> --mode strict
```

（Windows 下可执行文件为 `tools\erbcc\build\install\erbcc\bin\erbcc.bat`。）

CI 等价测试命令（与 `.github/workflows/ci.yml` 一致）：

```bash
./gradlew --no-daemon \
  :core-vm:test :core-async:test :render:test :render-ir:test :render-jvm:test :render-wgpu:test :sqlite-adapter:test \
  :himera-api:test :himera-testing:test \
  :samples:family:test :samples:memory:test :samples:livingworld:test :samples:template:test \
  :desktop:test \
  :tools:erbcc:test :tools:modgen:test :tools:modgen-accessors:test \
  :tools:vmdbg:test :tools:uipreview:test :tools:wgpu-parity:test
```

部分测试需要真实游戏语料、编译产物、存档样本、反编译参考代码或其他仓库的源码。没有配置这些外部输入时，相关测试会由根目录的 `build.gradle.kts` 过滤（具体名单见 `externalInputTestClasses`）；其余测试可以独立运行。公开仓库的 CI 执行的就是这组自足测试。

<details>
<summary>外部测试输入与完整测试配置</summary>

| 环境变量 / 属性 | 作用 |
|---|---|
| `KOTERA_CORPUS` | 游戏 `ERB/` 目录；真实语料编译与语料审计用例 |
| `KOTERA_GAMEDIR` | 游戏根目录（含 `CSV/`、`resources/`、`emuera.config`）；XML / 配置 / 图像实测用例 |
| `KOTERA_ERBC_DIR` | 已编译的 `erbc.v1` 产物目录；装载 / 侧车 / mmap 用例 |
| `KOTERA_SAVE_SAMPLES` / `-PsaveSamples` | 真实 `.sav` 样本目录；存档回环与变异写入用例 |
| `KOTERA_ANDROID_JAR` | Android `android.jar`；未设置时自动探测 `ANDROID_HOME` / `ANDROID_SDK_ROOT`，仍找不到才排除 `AndroidApiCompatTest` |
| `KOTERA_ROOT` | 可选的共享检出根目录；仅少数内部重放用例使用，公开仓无默认值 |

导出任一 `KOTERA_GAMEDIR` / `KOTERA_CORPUS` / `KOTERA_ERBC_DIR` / `KOTERA_SAVE_SAMPLES`，把 `reference/emuera-cs` 放到仓库同级目录 `../reference/`，或显式传入 `-PkoteraFullTests`，即可启用外部输入测试档。

</details>

### erbcc-rs 编译器对拍

仓库还提供了 Rust 版 `erbcc`，代码位于 `tools/erbcc-rs`，用于与 Kotlin 编译器进行逐字节比对。运行对拍需要 Cargo 和 Python（默认命令为 `python3`；Windows 下为 `python`，也可以通过 `-PparityPython=<路径>` 指定）：

```bash
cargo build --release --manifest-path tools/erbcc-rs/Cargo.toml --bin erbcc
./gradlew :tools:erbcc:erbccClasspathFile
./gradlew :tools:erbcc:rsParity
```

`rsParity` 默认使用仓库自带的测试语料 `tools/erbcc-rs/tests/data/rust-manifest/corpus`，比较 Kotlin 和 Rust 两版编译器生成的四类文件的 SHA-256。也可以通过 `-Pcorpus=<ERB目录>` 指定真实语料。只有在确实需要更新基准文件时，才运行 `./gradlew :tools:erbcc:regenRsBaselines -Plane=all`。

## 如何使用 Kotera

Kotera 目前尚未向 Maven Central 等公共仓库发布稳定的二进制 SDK。现阶段可以通过 Git 子模块 + Gradle composite build 接入源码。下面分别介绍宿主和 Mod 的接入方式。

### 1. 接入为自己的 ERA 宿主

下面以宿主工程将 Kotera 放在 `Kotera/` 子目录（或 Git 子模块）中为例，在宿主的 `settings.gradle.kts` 中引入复合构建，并将依赖坐标替换为本地项目：

```kotlin
includeBuild("Kotera") {
    dependencySubstitution {
        substitute(module("com.kotera.port:core-vm")).using(project(":core-vm"))
        substitute(module("com.kotera.port:core-async")).using(project(":core-async"))
        substitute(module("com.kotera.port:render")).using(project(":render"))
        substitute(module("com.kotera.port:render-api")).using(project(":render-api"))
        substitute(module("com.kotera.port:erbcc")).using(project(":tools:erbcc"))
        substitute(module("com.kotera.port:sqlite-adapter")).using(project(":sqlite-adapter"))
        substitute(module("com.kotera.port:mod-api")).using(project(":himera-api"))
    }
}
```

然后在宿主模块的 `build.gradle.kts` 中声明需要的模块（复合构建会完成坐标替换，因此这里不需要写版本号）：

```kotlin
dependencies {
    implementation("com.kotera.port:core-vm")
    implementation("com.kotera.port:render")
    implementation("com.kotera.port:sqlite-adapter")
}
```

宿主通常会用到以下接口：

- **装载与执行**：`ProgramLoader`（`core-vm` 中 `core/loader/ProgramLoader.kt`）负责堆预算预检与 `loadMapped` 装载；`BootMetadata` 读取元数据侧车；`GameSession`（`core/proc/GameSession.kt`）装配会话、推进 `BEGIN` 流程与回合。
- **输入与控制台**：通过会话的输入汇提交玩家输入，读取 `console` 缓冲或画面快照。
- **图形与显示列表**：需要 `GRAPH_*` 图层能力的宿主可实现 `core-vm` 的纯 JVM 接口 `GraphicsSink`；使用文字网格与按钮命中模型时消费 `render` 模块的 `ConsoleScreen`、`FragmentExtractor` 与 `DisplayList`（以及 `GraphicsSinkBridge`）。
- **参考实现**：可以先看本仓库的 `desktop` 模块：
  - `desktop/src/main/kotlin/com/kotera/port/desktop/DesktopBootMain.kt`：只用 `core-vm` 公共 API 完成装载、boot（`BEGIN TITLE`）与回合推进的无窗口宿主；
  - `tools/uipreview`：在桌面驱动真实 `core-vm` + `render` 并在浏览器查看画面的预览宿主。

编译得到 `erbc.v1` 目录后，可以运行桌面宿主，检查从装载到游戏回合推进的完整流程。运行时还需要一份合法获得的游戏目录：

```bash
./gradlew :desktop:run \
  -Pdesktop.erbcDir=<输出目录>/erbc.v1 \
  -Pdesktop.gameDir=<游戏根目录>
```

其他参数（如 `--turns`、`--input`、`--work`）见 [`desktop/README.md`](desktop/README.md)。如需了解完整的 Mod 注册和宿主装配方式，可以参考下游 `EraTW Pocket` 的 `mod-runtime` 模块。

### 2. 开发 Himera Mod

Kotera 的 Kotlin Mod 接口位于 `himera-api` 模块（包名 `com.kotera.port.modapi`）。这个模块**不依赖 `:core-vm`**，Mod 只需要使用公开接口和值类型，不必直接调用虚拟机内部实现。

- **从模板开始**：可以复制 [`samples/template`](samples/template) 并在此基础上修改。[`samples/family`](samples/family)、[`samples/memory`](samples/memory) 和 [`samples/livingworld`](samples/livingworld) 则展示了更完整的 Mod 实现。
- **实现方式**：实现 `EraMod` 接口，并按需提供 `onLoad`、`onEnable`、`onDisable`、`onUnload` 等生命周期回调，以及 `onNewGame`、`onSaveLoaded`、`onTurnBoundary` 等事件回调。Mod 可以通过 `ModContext` 使用实体、事件、Hook、任务、存储、随机数、三语文案、设置和 UI 扩展等接口；声明类资源则使用 `modDeclarations` 等 DSL。
- **独立测试**：使用 `himera-testing` 模块提供的内存测试环境（`runMod`），无需启动完整 VM 就能测试 Mod 逻辑。
- **本地 SDK 坐标**：`himera-api` 配置了 `maven-publish`，执行 `./gradlew :himera-api:publishToMavenLocal` 后会发布到本机 `~/.m2`，坐标为 `com.kotera.port:mod-api:1.0.0-api35`（包名与 artifactId 刻意保留 `mod-api`；具体版本号以 `himera-api/build.gradle.kts` 的 `publishing` 配置为准）。宿主用复合构建接入时，该坐标会自动替换为源码 `:himera-api` 项目。
- **骨架生成与自检工具**：`tools/modgen` 源码中提供 `new-mod` 骨架生成器（`NewModScaffold.kt`）与 `check-mod` 一致性自检（`ModCheck.kt`），命令行主入口见 `tools/modgen/src/main/kotlin/com/kotera/port/modgen/ManifestBuild.kt`。

**当前限制**：Kotlin Mod 目前会和宿主一起编译并打包为 JVM 类，不支持在设备端动态加载外部 dex。装载时会检查 `apiVersion`：如果 Mod 声明的版本高于引擎的 `ModApi.VERSION`，只会拒绝加载这个 Mod，不影响游戏本体。当前版本号为 37，见 [`ModApi.kt`](himera-api/src/main/kotlin/com/kotera/port/modapi/ModApi.kt)。如果需要在不重新编译宿主的情况下扩展游戏脚本，可以使用可链接 ERB 补丁。格式和规则见 `specs/patch-format.yaml`。

## 核心模块

常用模块如下：

| 模块 | 职责 |
|---|---|
| `core-vm` | ERA 语义虚拟机：ERB 字节码执行、变量与角色系统、存档、内建函数、补丁与 Mod 运行时 |
| `core-platform` | 跨端平台端口契约（时钟、压缩、文件系统、哈希、编码等，纯 JVM 端口与 JVM 实现） |
| `core-async` | 引擎异步底座：帧泵、任务调度、邮箱与定时队列（纯 JVM） |
| `render` / `render-api` | 纯 JVM 显示列表、文字网格与命中区模型，以及前端与 Mod 共享的声明接口 |
| `himera-api` / `himera-testing` | Himera Mod SDK 契约层，以及不启动引擎即可用的 Mod 单元测试台架 |
| `samples/*` | 内置官方 Mod 样例（family、memory、livingworld）与作者模板（template） |
| `desktop` | JVM 桌面宿主：装载真实 `erbc.v1` 产物并跑通 boot 与回合，也可经 `wgpu` 任务起桌面渲染窗口 |
| `tools/erbcc` | ERB / ERH → `erbc.v1` 字节码容器编译器 |
| `tools/vmdbg` / `tools/uipreview` | 无交互虚拟机调试 CLI、浏览器可视化渲染预览工具 |
| `specs/` / `fixtures/` | 游戏语义规格与源码行号依据、自包含测试夹具与对拍数据 |

<details>
<summary>查看完整模块、工具与构建目录说明</summary>

| 路径 | 说明 |
|---|---|
| `core-vm` | ERA 语义虚拟机：ERB 字节码执行、变量与角色系统、存档读写、内建函数、SFMT 随机数、补丁 / Mod 运行时 |
| `core-platform` | 跨端平台端口契约（Byte / Clock / Compression / FileSystem / Hashing / Log / TextCodec 等端口与 JVM 实现，目前处于端口骨架阶段） |
| `core-async` | 引擎异步底座：帧泵 / JobSystem / VmMailbox / TimerQueue（纯 JVM，无 Android） |
| `sqlite-adapter` | `SqlDriver` 端口的 AndroidX SQLite 适配器：seed 库落成可写副本、原子刷新；桌面测试通过 bundled-jvm 驱动使用真实 SQLite |
| `render` | 纯 JVM 渲染层：字形缓存、文本网格、按钮命中区、显示列表、图形层 |
| `render-api` | 渲染开放面：纯 JVM 片段值类型与屏声明线格式（RT2SCREENS/1）；`core-vm` / `himera-api` / `render` 的共同上游，只依赖 JDK |
| `render-ir` | 帧图 IR（FrameIR）：场景装配与字节编码 |
| `render-jvm` | 桌面与工具共用的纯 JVM 渲染配件：AWT 字形光栅、取图、GraphicsSink 与文字后处理 |
| `render-wgpu` | wgpu 渲染层 JVM 门面（JNI 出口与门面语义；Android SurfaceView 绑定留在下游壳层仓） |
| `crates/` | Rust 工作区：`frame-ir`（帧图编码）、`canvas`（wgpu 画布与文字渲染）、`host-ffi`、`android-jni`、`vm-native`（扁平语句原生解码）与 `kotera-tools` |
| `himera-api` | Himera Mod SDK 契约层：实体 / 事件 / 函数 / Hook 等声明与宿主上下文（目录由 `mod-api` 更名，包名 `com.kotera.port.modapi` 与坐标 `mod-api` 不变） |
| `himera-testing` | Mod 作者单测台架：内存能力面与 `runMod` 装配，不启动引擎即可验业务逻辑 |
| `samples/family` / `samples/memory` / `samples/livingworld` | 内置官方 Mod 参考实现：家族谱系、记忆、生界 |
| `samples/template` | 可直接复制修改的最小 Mod 骨架（不进入产品注册表） |
| `desktop` | JVM 桌面宿主：无窗口 boot / 回合验证（`:desktop:run`）与桌面 wgpu 渲染壳（`:desktop:wgpu`） |
| `tools/erbcc` | ERB / ERH → `erbc.v1` 字节码容器编译器；含语料编译、符号审计与 Rust 对拍接线 |
| `tools/erbcc-rs` | `erbcc` 的 Rust 侧实现（Cargo 工程）及 Gradle 对拍脚本，与 Kotlin 编译器做逐字节对拍 |
| `tools/freshness-parity` | erbc 产物新鲜度判定内核：编译器指纹、补丁面与期望值（`buildSrc` 与 `vmdbg` 共用源码） |
| `tools/modgen` | Mod manifest 生成、模块打包与作者辅助工具（含 `new-mod` 骨架、`check-mod` 自检入口） |
| `tools/modgen-accessors` | 从 Mod schema 声明生成类型安全访问器 |
| `tools/vmdbg` | 无交互调试 CLI：call / trace / where / var / disasm / sweep / ledger |
| `tools/uipreview` | 桌面渲染预览：驱动真实的 `core-vm` + `render`，在浏览器查看画面 |
| `tools/wgpu-parity` | wgpu 渲染层对拍工具（Java2D 参考图与 FrameIR 几何/渲染对比） |
| `tools/fontsubset` | 字体子集再生成脚本（Python，非 Gradle 模块），维护内置字体资源 |
| `tools/kotera-render` | 早期 wgpu 窗口初始化演示 crate（最小窗口清屏探针，非主渲染入口） |
| `tools/apkpack` | 随包资源与 APK 形态检查脚本（供下游 Android 打包链使用） |
| `specs/` | 语义规格与对拍证据（ISA、内建函数、变量、装载、存档、RNG、补丁容器、引擎配置档、错误文案） |
| `fixtures/` | 自包含测试夹具：golden ERB、回放轨迹、Rust 对拍数据等 |
| `buildSrc/` | 构建期任务与纯函数（语料补丁、erbc 新鲜度、资产 staging 等） |
| `devtools/` | 语料内容补丁、引擎配置档生成、性能基线与 `erbcc-rs` 对拍驱动脚本 |
| `config/detekt/` | detekt 静态检查配置 |
| `gradle/libs.versions.toml` | 全仓依赖坐标与 JVM / 工具链版本的唯一落点 |

</details>

## 架构与设计原则

下面列出几项影响引擎整体设计的原则。相关实现细节可查看表中的文档和代码：

| 设计原则 | 解决的问题 | 权威依据 / 深入入口 |
|---|---|---|
| **规格先行，行为可验证** | 游戏语义不能只靠口口相传，每一项行为都有明确、可核查的依据 | [`specs/`](specs/)（ISA、内建、变量、装载、存档、RNG 等），结论附 Emuera C# `文件:行号` |
| **编译期 AOT，运行时装载字节码** | ERB 文本在构建阶段编译，运行时直接装载字节码，减少启动时的文本解析工作 | [`specs/erbc-format.md`](specs/erbc-format.md)、`tools/erbcc` 与 `ProgramLoader.loadMapped` |
| **可链接补丁与分层 Mod** | 在不改本体脚本的前提下支持游戏内容与逻辑扩展，并隔离单个模块故障 | [`specs/patch-format.yaml`](specs/patch-format.yaml)、[`specs/mod-save.yaml`](specs/mod-save.yaml)、`himera-api` |
| **确定性编译** | 检查不同机器和文件系统下的编译结果是否逐字节一致，减少构建环境差异带来的问题 | `ErbcDeterminismTest` 与装载顺序审计（`core-vm` 测试源集） |
| **纯 JVM 分层** | 引擎可以脱离 Android 在桌面和 CI 中测试，不同宿主也能复用同一套渲染模型 | `core-vm` 与 `render`（禁用 Android API 与静态可变全局） |
| **构建期版本校验** | 检查编译器版本和字节码产物，避免旧产物被新引擎误加载 | `core-vm` 的 `Version.kt` 与 `tools/freshness-parity` |

规格和实现按以下顺序维护：

> 规格与实现不一致时，以规格为准；如果实现证明规格有误，先修订规格，再修改实现，顺序不能反。

<details>
<summary>深入实现细节（对拍、装载与 Mod 链接机制）</summary>

- **随机数生成器**：Emuera 使用的不是 `java.util.Random` 或 `System.Random`，而是 SFMT19937（周期为 2^19937−1）。Kotera 按 Emuera 的实现复刻了这一算法，说明见 `specs/rng.md`。
- **AOT 字节码与 mmap 装载**：`erbcc` 将 ERB / ERH 编译为小端 `.erbc` 容器，包含 i64 数值、驻留字符串、定长 `4×u32` 指令和段表。运行时通过 mmap 访问字节码，不再解析 ERB 文本。装载层还包括 `FlatPoolBudget` 堆预算预检、取指页缓存和热路径融合指令等优化，相关行为由 `core-vm` 测试覆盖。
- **可链接补丁**：补丁容器中包含完整的 `.erbc` 模块。装载时由 `ModuleLinker`、`CallRelocation` 和 `ExternalImportTable` 负责模块链接、调用重定位与外部导入解析；`PatchCompiler` 则将补丁源码编译为可链接模块。
- **确定性测试**：`ErbcDeterminismTest` 检查编译产物能否逐字节复现；装载顺序审计则检查重名定义文件的顺序是否会受文件系统枚举结果影响。出现未预期差异时，测试会失败。
- **三级状态哈希回归（L3）**：测试工具通过 `VariableStore` 的公开读写接口读取 VM 状态，包括变量、XML、精灵池和驻留表，再按类别生成哈希链，与 PC 版 Emuera 的执行结果比较。测试不依赖 VM 的内部布局，因此内部重构不会改变比较口径；游戏行为发生变化时，哈希结果也会随之变化。

</details>

## 兼容性与项目状态

**Kotera 是一个以 Emuera 行为为兼容基准、当前重点服务 EraTW 的 ERA 游戏运行时，而不是已经完整兼容所有 Emuera 行为或任意 ERA 游戏的通用成品。** 项目目前已具备运行完整 ERA 游戏所需的核心运行时，并通过 EraTW Pocket 的真实使用持续检验；但不同游戏、DLC 或第三方脚本对 Emuera 特性的依赖不同，兼容性对拍仍在进行中。

目前各项能力的状态如下：

| 能力 | 状态 | 说明 |
|---|---|---|
| ERB 虚拟机、变量/角色系统、内建函数、存档 | 已用于实际项目 | EraTW Pocket 日常游玩路径，Emuera 差分对拍持续收口 |
| `erbcc` AOT 编译与 mmap 字节码装载 | 已用于实际项目 | 编译确定性、产物新鲜度与指纹校验齐备 |
| 纯 JVM 显示列表渲染与 Android 呈现 | 已用于实际项目 | `render` / `render-api` 输出模型，宿主 Canvas 呈现 |
| SQLite 会话与数据库初始化 | 已用于实际项目 | 经 `sqlite-adapter` 接入真实 SQLite（桌面 bundled-jvm / Android AndroidX） |
| wgpu 渲染栈（`render-wgpu` + `crates/`） | 已接入下游，持续完善 | 已在下游提供 wgpu 渲染路径并带 Canvas 自动回退兜底；配套对拍工具 `tools/wgpu-parity` |
| Himera Kotlin Mod API | 契约已版本化，生态持续完善 | 内置 Mod 样例实际运行；支持同包编译集成与 `himera-testing` 单测，外部独立分发链仍在演进 |
| 可链接 ERB 补丁 | 已实现，持续完善 | 装载期链接与重定位已落地，格式权威见 `specs/patch-format.yaml` |
| 跨端平台端口 `core-platform` | 骨架阶段 | 端口接口已定义并接入部分下游模块，跨端（如 iOS 原生端）消费仍在早期 |

另外，以下文件记录了当前支持范围和限制：

- **引擎档位与语料版本分开核对**：目标引擎方言由档位档案表达（见下节三张表），语料根与启用/退役状态记录在 [`specs/engine-profiles.input.yaml`](specs/engine-profiles.input.yaml) 的 `corpora` 段。当前唯一未退役语料根为 `V4_981`（`261116` 快照）；`V4_980`、`261111`、`261017` 均标记为 `retired: true` 的参考语料。
- **未适配与受限路径透明可查**：部分特殊脚本或 DLC 路径在适配完成前会被列入禁载或原生插件账本——待适配项见 [`specs/erb-disable.list`](specs/erb-disable.list)（默认不生效，需显式开启），原生插件与派生禁载规则见 [`specs/native-plugins.yaml`](specs/native-plugins.yaml)（如 AI 对话等原生插件接管的 ERB 路径）。永久禁载清单 `specs/erb-disable-permanent.list` 当前没有生效规则。
- **Mod 接口有明确版本纪律**：`ModApi.VERSION`（当前 37）单调递增、绝不回退复用，任何作者可见 API 面的新增或语义变更都会触发版本递增，并在装载期拦截「要求更高契约版本」的 Mod，避免静默出错。

### 引擎档位与能力面

引擎档位和兼容能力以 [`specs/engine-profiles.input.yaml`](specs/engine-profiles.input.yaml) 为准。构建时，`devtools/gen_engine_profiles.py` 会据此生成 `EngineProfileData.kt`，其中包含函数表、命令表、方言设置和目标档。运行时通过 [`EngineProfiles.kt`](core-vm/src/main/kotlin/com/kotera/port/core/proc/EngineProfiles.kt) 读取这些配置。目前支持三个目标档：

| 档位 `profileId` | 印章 `engine` / `version` | 对应的 PC 引擎系 | 函数与语句能力面特征 |
|---|---|---|---|
| `snake_4981`（缺省） | `snake` / `4.981` | eraTW 4.981 / Skia 系 | 按 `SNAKE_*` 函数/命令表核对；声明 `full_statement_coverage: true`（覆盖全部语句枚举），含 `PLAYBGM` / `STOPBGM` |
| `em_ee_1824_v22` | `em_ee` / `1824+v22+EMv18+EEv57` | EM + EE 系（`1824+v22` 基底） | 按 `EM_EE_*` 函数/命令表核对；含 `PLAYBGM` / `STOPBGM`，不含蛇版专属语句面 |
| `v24_1824` | `v24` / `1824+v24` | Emuera 1.824 / `1824+vN` / `1.824cn` 系 | 按 `V24_*` 函数/命令表核对；**不含** `PLAYBGM` / `STOPBGM`，越界语句头在审计期直接判不匹配 |

这些档位会同时影响运行时和编译期：

- **运行期装配**：宿主通过 `SessionIdentity.compatProfile` 和 `SessionIdentity.engineSurface` 传给 `GameSession`（纯 JVM，`core-vm` 自身不读 Android 资源）。下游 Android 宿主的惯例是在 APK `assets/engine-profile.json` 写入四字段印章，例如 `{"schema":1,"profile":"snake_4981","engine":"snake","version":"4.981"}`，由 [`EngineStamp.kt`](core-vm/src/main/kotlin/com/kotera/port/core/proc/EngineStamp.kt) 严格解析：无印章（`Missing`）＝`LEGACY_KOTERA_4981` 且不建函数过滤面（eraTW 零干扰）；印章格式错误或值不自洽（`Malformed`）＝直接判非法报错，绝不静默回落缺省档（防止「包做错了却跑着另一家引擎」）。
- **函数可见性**：[`EngineSurface.kt`](core-vm/src/main/kotlin/com/kotera/port/core/fn/EngineSurface.kt) 把可见内建函数限定为「该档声明函数集 ∪ `PORT_EXTENSIONS` ∩ 实际注册表」。被裁掉的名字走与原版一致的「未定义的函数」路径（编译期报未定义、运行期 `CodeEE`），不另造专属报错文案。
- **语句头审计与编译期过滤**：语句头合法集 = 命令集 ∪ 函数集 ∪ `PORT_EXTENSIONS` ∪ 结构码（`__NULL__` / `SET` / `METHOD`）。存在显式 `engineSurface` 时，`GameSession` 装载期经 `CompatCommandAudit` 扫描，越界语句抛 `CompatProfileMismatchException`（`snake_4981` 因声明全覆盖短路跳过扫描）。编译期 `erbcc --engine-profile <profile_id>`（`scan` / `compile` / `audit` 通用）按同一权威表做行首过滤；不带该参数则零过滤，产物逐字节不变。

### 已取证的引擎方言分歧

不同 Emuera 分支在少数表达式和变量查询规则上存在行为差异。Kotera 将这些差异集中放在 [`RuntimeCompatibilityProfile.kt`](core-vm/src/main/kotlin/com/kotera/port/core/proc/RuntimeCompatibilityProfile.kt) 中管理，不在各个调用位置分别判断引擎家族。三个差异项均已接入运行时，具体取值由生成的 `DIALECT` 配置提供：

| 运行期 facet | `v24_1824` | `em_ee_1824_v22` | `snake_4981`（缺省） |
|---|---|---|---|
| 字符串 `>=`/`<=`（`stringCompare`） | `LEGACY_BOTH_LT`（两者都退化成 `<`） | `FIXED`（正常 `>=` / `<=`） | `FIXED`（正常 `>=` / `<=`） |
| `GETNUM` 昵称关键字（`nicknameKeywords`） | `WITH_NICKNAME_MASTERNAME`（四个名字键都可查） | `NAME_CALLNAME_ONLY`（仅 `NAME`/`CALLNAME`，查 `NICKNAME`/`MASTERNAME` 得 `-1`） | `NAME_CALLNAME_ONLY`（同左） |
| `RELATION` 逆引是否收主人称呼（`relationMastername`） | `INCLUDED`（`RELATION:1:"主人称呼"` 可解析） | `INCLUDED`（可解析） | `EXCLUDED`（不可解析） |

后两项不能合并为一个开关。EM+EE 系会把 `MASTERNAME` 加入 `relationDic`，因此 `RELATION` 逆向查询可以查到主名；但 `GetKeywordDictionary` 没有处理 `MASTERNAME`，所以 `GETNUM(MASTERNAME, …)` 仍会返回 `-1`。

- **C# 分叉锚**（相对各自原版引擎树根）：字符串比较见 v24 `GameData/Expression/OperatorMethod.cs:487`/`:518`，em 同名方法 `Runtime/Script/Statements/Expression/OperatorMethod.cs:478`/`:509`，snake 同路径 `:547`/`:578`；`GETNUM` 关键字表见 v24 `GameData/ConstantData.cs:874-878`、em `ConstantData.cs:1075-1080`、snake `ConstantData.cs:1454-1459`；`RELATION` 逆引表建表循环见 v24 `ConstantData.cs:634-641`、em `ConstantData.cs:705-712`、snake `ConstantData.cs:858-863`。
- **实跑对拍证据**：以上三条均经 PC 原版差分实跑取证（2026-11-10 用 `SAVETEXT` 导出读数对拍，结论与读数记录在 `specs/engine-profiles.input.yaml` 的 `dialect.*.evidence`），并由 `StrCompareDialectTest`、`EngineProfileDataTest` 等定向单测钉住。

### 跨档通用的运行期行为与已知限制

除上述方言差异外，`RuntimeCompatibilityProfile` 还记录了各档共用的运行时行为。这里的枚举值用于描述当前实现状态，并不代表所有能力都已经实现；表中也会明确列出尚未支持的部分：

| 方面（facet） | 当前口径 | 含义与边界 |
|---|---|---|
| 标识符归一（`identifierFolding`） | `ORDINAL_IGNORE_CASE` | 对齐原版 `StringComparer.OrdinalIgnoreCase`（`Config.cs:33`），移植侧实现为 trim + 大写；CSV 关键字的大小写区分属数据层规则，不在此处 |
| 函数重名解析（`functionResolution`） | 引擎档为 `LEGACY_LAST_WINS`；另有 `MODERN` | 三个引擎目标档默认都用「后注册者胜」；Mod 覆盖模式 `MODERN`（同名须显式声明覆盖）由调用方经 `RuntimeCompatibilityProfile.modern(...)` 或 `ModuleLinker.link` 的 `ResolverPolicy` 显式传入 |
| 事件注册执行序（`eventRegistration`） | `FOUR_BUCKET` | 固定四桶顺序 `ONLY → PRI → NORMAL → LATER`，同桶按链接序（`LabelDictionary.cs:90-105`）；玩家可改的 `CompatiCallEvent` 是 Config 键，不属于 profile |
| 存档装载 / 脚本重载（`saveLoad` / `reload`） | `RESET_THEN_PARSE` / `RE_REGISTER` | 读档先复位默认值再解析角色块（`VariableEvaluator.cs:2626-2627`）；`ReloadErb` 重注册到既有标签字典，胜者可随之改变（`Process.cs:350-358`） |
| 语料版本声明（`corpusVersion`） | `V4_981` / `V4_980` | `LEGACY_KOTERA_4981` 与 `LEGACY_KOTERA_4980` 目前**除 `corpusVersion` 字段外逐字段相同**，没有暗藏的版本分叉代码路径 |
| 懒加载（`lazyLoading`） | `EAGER_ONLY`（未实现 `UseLazyLoading`） | **当前尚未实现原版按需懒装载**，脚本按立即装载处理（全仓只有 config 键，无消费代码，见 `RuntimeCompatibilityProfile.kt:60-67`） |
| 能力查询面 `capabilities`（schema v2） | 只读查询已就绪，消费门控未接线 | `LOCALF`/`ARGF`/`RESULTF` 保留名、`LOCALFSIZE` 语法扩展等查询接口（`EngineProfiles.capabilitiesOf` 等）已可查，但**编译器/运行期尚未据此放行或拒绝**（`EngineProfiles.kt:120-124`、`EngineProfileCapabilityTest.kt:27-31`） |

### 下游实测矩阵（EraPorter）

除本仓库的测试外，下游打包项目 [EraPorter](https://github.com/Poboking/EraPorter)（基于冻结的 `eratw-pocket` fork，并通过子模块接入 Kotera）也对多款第三方 ERA 游戏进行了测试。下表整理自其 `ports/<id>/compat.yaml`、`batch/games.tsv` 和 `MANIFEST.tsv`。数据对应 EraPorter 提交 `7b64a2c`、Kotera 子模块版本 `1543e29`，截至 2026-12-13：

| Port（游戏） | 引擎档（实测印章） | 降级清单条数 | 语料补丁数 | ERB/ERH 补层 | 记录状态 |
|---|---|---:|---:|---|---|
| `akumamaid`（eraAkumaMaid） | `v24_1824` | 11 | 0 | 1（`COMPAT_TR.ERB`） | `MANIFEST.tsv` PASS |
| `eraav`（eraAV） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eraawt`（eraAWT） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erafgok`（eraFGOK） | `v24_1824` | 4 | 0 | 1（`VARIABLE_DAILY.ERH`） | `MANIFEST.tsv` PASS |
| `erafl`（eraFL） | `em_ee_1824_v22` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erainschool`（eraInSchool） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erakancolle`（eraKanColle） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eramaouex`（eraMaouEx） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eramegaten`（eraMegaten） | `em_ee_1824_v22` | 5 | 1 | — | `MANIFEST.tsv` PASS |
| `eraocg2`（eraOCG2） | `em_ee_1824_v22` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eraqueenaplus`（eraQueenA+ 人外扩展版） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `erasqc`（eraSQC） | `em_ee_1824_v22` | 11 | 0 | — | `MANIFEST.tsv` PASS |
| `eratk`（eratk 魔改版） | `em_ee_1824_v22` | 0 | 1 | — | `MANIFEST.tsv` PASS |
| `eratohoreverse`（eratohoReverse） | `v24_1824` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eratohoreverse-r9a`（eratohoReverse R9A） | `em_ee_1824_v22` | 0 | 0 | — | `games.tsv` PASS（未进 `MANIFEST.tsv`） |
| `eratohoymaem`（eratohoYMAEM） | `em_ee_1824_v22` | 0 | 8 | — | `MANIFEST.tsv` PASS |
| `eratwmaou`（eratw 魔王改版） | `snake_4981` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `eratwt4`（eratw 画蛇添足版 4.980） | `snake_4981` | 0 | 0 | — | `MANIFEST.tsv` PASS |
| `rorona`（Rorona） | `em_ee_1824_v22` | 0 | 1 | — | `MANIFEST.tsv` PASS |

这份下游测试记录有几个口径需要先说明：

- **清单口径**：EraPorter 根目录 `MANIFEST.tsv` 只收录打包机 `out/` 里现存 APK 对应的 **18 款已发布包**（引擎档分布为 `v24_1824` 9 / `em_ee_1824_v22` 7 / `snake_4981` 2）；`batch/games.tsv` 与 `ports/` 已登记到 **19 款**（多出 `eratohoreverse-r9a`，引擎档分布变成 `9 / 8 / 2`），状态均为 `PASS`。
- **零补层直接跑的比例**：19 个端口中有 **12 款**（已发布 18 款中占 11 款）**零降级切片、零补丁、零 ERB 补层**，只靠选对引擎档和运行时本身编过并跑起来。
- **31 条降级记录中，大部分来自原版同样会拒绝的调试代码**：4 款共 31 条降级（`akumamaid` 11、`erasqc` 11、`erafgok` 4、`eramegaten` 5），其中 26 条集中在隐藏调试代码（`SYSTEM_DEBUG.ERB` 中 `#DIMS VARS` 与调试命令同名、`DEBUG.ERB` 的 `@CSTR_DEBUG` 往 `{}` 里放字符串），原版 Emuera 同样判错（`IdentifierDictionary.cs:389-394`、`StrForm.cs:310-315`）；剩下 5 条为 `eramegaten` 的 `ArgSubscriptOnlyConst`（四棵原版树同拒）。这些函数被替换为调用时抛出对应原版错误的桩，不会静默返回虚假结果；正常游戏流程不会调用它们。11 份补丁则分布在 4 款（`eratohoymaem` 8 / `eramegaten` 1 / `eratk` 1 / `rorona` 1），主要用于修语料自带笔误；其中 `eramegaten` 有 1 份补丁修的是原版词法器接受 `@` 后带空格函数标签、而 Kotera 预扫描未识别的差异（补丁 `reason` 里已留 `TODO(verify)`，后续在引擎预扫描层收口后可撤）。补层 2 份分别是 `akumamaid` 用纯 ERB 复刻第三方宿主原生函数 `TR_NAME`，以及 `erafgok` 补一条跨语料常量声明。
- **验证范围与快照边界**：据 EraPorter README，已发布的 18 个包均通过 Android 模拟器（AVD `eratw_api34`，x86_64 + `libndk_translation`）**首事件冒烟**（装得上、冷启动、进正片、能推进、无脚本红字、被测进程无 FATAL）与桌面 `vmdbg` 检查；**真机机型差异尚未覆盖**，也不代表全流程零缺陷。这些读数来自固定的下游快照，是「已验证过的基线」，不是对任意第三方游戏或后续版本的自动承诺。

兼容性缺口和已知限制会随测试进展更新。详细依据见 [`specs/`](specs/)，也可以在 [Issues](https://github.com/Poboking/Kotera/issues) 中反馈问题或参与讨论。

## 参与贡献

欢迎参与 Kotera 的开发和维护（详细开发约定与本地测试规则见 [CONTRIBUTING.md](CONTRIBUTING.md)）。你可以通过以下方式贡献代码、测试或文档：

- 提交 [Issue](https://github.com/Poboking/Kotera/issues) 反馈兼容性问题、运行错误或功能建议；
- 提交 [Pull Request](https://github.com/Poboking/Kotera/pulls) 改进引擎、工具链、测试或文档；
- 补充 `specs/` 中的语义规格与 Emuera 源码行号对拍证据；
- 探索新的宿主接入方式与基于 Himera API 的 Mod 扩展。

修改游戏语义前，请先在 `specs/` 中记录依据，并附上 Emuera 源码的文件和行号，再调整实现。如果发现某个行为可能与 Emuera 不一致，但暂时无法确认正确结果，可以直接提交 Issue 讨论，不必先补写规格。反馈兼容性问题时，最好提供：

1. 对应的最小 ERB 复现脚本或触发片段；
2. 在 PC 版 Emuera 中的实际表现；
3. 在 Kotera 中的实际表现与差异；
4. 相关错误日志或运行环境信息。

提交代码前，请运行受影响模块的定向测试，例如 `./gradlew :core-vm:test --tests "*相关测试类*"`，并执行 `./gradlew detekt`。Detekt 的增量检查只会将本次改动涉及的行标记为错误。涉及 Emuera 兼容性的修改，还请在提交说明中注明对应的规格条目。

安全问题请不要公开贴出漏洞细节，按 [SECURITY.md](SECURITY.md) 私下报告。本仓没有自动分诊/评审机器人，Issue 与 PR 均由维护者人工查看，协助方式见 [CONTRIBUTING.md](CONTRIBUTING.md) 的「协助规范」。

## 游戏数据与版权

Kotera 不包含也不分发 ERA 游戏本体或第三方游戏资源，例如脚本、图片、音频、存档和配置文件。

`fixtures/` 中的 `GOLDEN_*.ERB`、回放轨迹和对拍数据均为项目测试材料，不包含游戏本体文本。运行完整游戏，或执行依赖真实语料的测试时，需要自行准备合法获得的游戏数据，并通过环境变量或命令行参数指定其位置。

Emuera 的出处声明与相关修改说明见 [NOTICE.md](NOTICE.md)。

## 致谢

Kotera 的开发参考了 era 社区和前辈项目多年来积累的成果。

- **MinorShift** 与 **妊）|дﾟ)の中の人**：Emuera 的作者。本引擎的一切兼容性判断都以他们的作品为参考。
- **まだ名前は無い人**：eraThe World（eraTW）在 `GameBase.csv` 中署名的修改／制作者；以及所有为 eraTW 撰写口上、事件、数据与文档的创作者。
- **Era 社区的创作者与工具维护者**：感谢所有为游戏编写脚本、制作内容、开发工具的作者。
- **所有测试者与贡献者**：感谢每一位使用、测试、反馈问题和改进项目的人。

致谢不代表取得第三方材料的使用或再分发授权。相关内容仍应遵循其原有版权和许可条件，具体以随附文件为准。

## 许可

本仓库代码采用 [MIT 许可证](LICENSE)。内置字体等第三方资源适用各自独立的开源许可证，详见 [NOTICE.md](NOTICE.md) 的内置字体说明。
