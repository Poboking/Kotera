# 参与 Kotera 开发

感谢愿意为 Kotera 做贡献。本文只讲「怎么提一个能被快速看懂的改动」，不重复 README 里的模块介绍与外部测试环境变量表。

## 先判断改动该落在哪个仓

- **游戏语义、内建函数、变量系统、ERB 编译、装载、存档格式、引擎方言**：在 Kotera 提 Issue 或 PR。
- **Android APK 打包、资源解包、触摸界面、Mod/口上包导入体验**：在 [EraTW Pocket](https://github.com/Poboking/eratw-pocket) 处理；宿主层不应自行改写游戏规则。
- **第三方 ERA 游戏的批量出包声明、降级清单或出包工具**：在 [EraPorter](https://github.com/Poboking/EraPorter) 处理。

## 两条硬规矩

1. **规格与 Emuera 证据先行**
   - 兼容性判断的基准是 Emuera 实际行为。语义结论应记录在 `specs/`，并附对应的 Emuera 反编译源码 `文件:行号`（写清楚是哪个引擎分支的锚）。
   - 规格与实现不一致时，以规格为准；如果实现证明规格本身有误，先修订规格，再改实现。
   - 暂时无法确认正确行为时，直接开 Issue 提供最小复现脚本即可讨论，不必硬写规格。
2. **纯 JVM 与分层边界**
   - `core-vm`、`render`、`core-async` 等核心模块不依赖 Android API，不使用 `kotlin.random`、不引入静态可变全局（状态挂会话/辅助状态对象）。
   - 新逻辑收敛到归属它的模块和类，不要在各调用方散落副本或让壳层替引擎兜底。

## 本地构建与定向测试

环境要求：JDK 17+，以及随仓的 Gradle Wrapper。首次克隆如缺字体，先执行 `git lfs install && git lfs pull`。

普通改动**只跑受影响模块的定向测试**，不必每次跑全量：

```bash
./gradlew :core-vm:test --tests "*VariableEvaluatorTest*"
./gradlew :render:test --tests "*DisplayListTest*"
```

- 纯 JVM 模块若因本机无 Android SDK 在配置阶段报错，可加 `--configure-on-demand`。
- `--tests` 通配尽量精确到类名，跑完同时核对结果 XML 的 `tests` / `failures` / `skipped` 与时间戳，确认用例确实执行而非 UP-TO-DATE 或漏匹配。
- 提交前运行 `./gradlew detekt`：增量检查只针对本次改动行报错，请直接修好代码，不要往抑制文件里加豁免。
- 部分测试依赖真实游戏语料（`KOTERA_GAMEDIR`、`KOTERA_CORPUS`、`KOTERA_ERBC_DIR` 等），未配置时会被根目录构建脚本自动过滤；公开 CI 跑的正是自足的测试集。如果你改了被外部语料覆盖的逻辑，建议在 PR 里说明是否带真实语料验证过。
- 若修改了 `Builtins` 注册面、指令别名或常量折叠器，请同步重导 `tools/erbcc-rs` 使用的 TSV 表，并运行 `:core-vm:test --tests "*EngineProfileDataTest*"` 和 `rsParity` 对拍。

## Mod API 版本纪律

`himera-api` 中作者可见 API 的新增或语义变更必须让 `ModApi.VERSION` **单调递增、绝不回退复用**。如果改了 Mod API 或内建坐标，记得核对 `himera-api/build.gradle.kts` 的发布版本号与 `ModApi.kt` 的说明是否一致。

## 提交 PR

- 每个 PR 聚焦一个主题；大重构或改变公开契约前，先开一个简短 Issue 说明动机与边界，避免方向不合白写。
- 代码里注释保持克制：只解释「为什么这样做」、不变量和非显而易见的 Emuera 兼容约束，不复述代码本身。
- 按 `.github/pull_request_template.md` 填好 `specs/` 条目、C# 锚和定向测试读数。涉及 Emuera 兼容性的修改，建议在提交说明里注明对应规格条目。
