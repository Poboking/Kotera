# AGENTS.md — AI 编程助手协助规范

先读 [README.md](README.md) 与 [CONTRIBUTING.md](CONTRIBUTING.md)；本文件只补充自动化协助者不得违反的不变量。

- **先判断仓库边界**：Kotlin/JVM 引擎语义、`specs/`、差分 Oracle 属本仓；Rust 引擎/`erbcc-rs`/原生绑定/wgpu 呈现属 `Poboking/Rusera`；Android 壳层属 `Poboking/eratw-pocket`；第三方批量出包属 `Poboking/EraPorter`。
- **规格是唯一权威**：`specs/` 与 Emuera 反编译证据（`文件:行号`）先行；未确认的语义写 Issue 讨论，不脑补。
- **纯 JVM 分层**：`core-vm` / `render` / `core-async` 等核心模块不引入 Android API、`kotlin.random` 或静态可变全局；逻辑落在归属模块，不在调用点散落副本。
- **Mod API 纪律**：`himera-api` 作者可见 API 或语义变更必须让 `ModApi.VERSION` 单调递增，绝不回退复用。
- **测试**：只跑受影响模块的定向测试并核对 XML 的 `tests` / `failures` / `skipped` 与时间戳；提交前跑 `./gradlew detekt`，直接修代码，不加 `@Suppress`、不改阈值。
- **禁止带入**游戏本体（ERB/图片/音频/存档）、个人路径、令牌或签名密钥；公共包名空间按当前 `com.kotera.port` 口径引用源码。
- **人工审查**：本仓没有分诊/评审机器人，Issue 与 PR 需自解释；PR 末尾用一句话说明 AI 参与范围。