# rust-manifest 钉表口径（compiler-digest / compiler-sources）

本目录 `erbc.v1/manifest.txt` 是**入库钉表**：`compiler-digest` / `compiler-sources`
两行登记基准产出那一刻的编译器指纹，供 Rust 侧 parity 闸回读对拍。

## 什么时候必须重跑 regen

`COMPILER_SOURCE_ROOTS` 三棵源树根下的任何 `.kt` ——

- **内容变更**（改实现）、**新增文件**、**删除文件**、**改名/移动文件** —— 都会让
  钉表过期；过期后 parity 闸会以 `COMPILER_STALE` / 指纹不符判红，这是**预期的前置红**，
  不是闸坏了。

源树根（相对 `eratw-android/`，与 `types.rs::COMPILER_SOURCE_ROOTS` 同值同序）：

1. `core-vm/src/commonMain/kotlin`
2. `core-vm/src/jvmMain/kotlin`
3. `tools/erbcc/src/main/kotlin`

> 测试源集（`src/test`、`src/jvmTest` 等）不进指纹；app 层 Kotlin 也不在树根内。

## 重生成命令（走既有生成器，禁止手改钉表数字）

在 `eratw-android/` 下，环境变量 `JAVA_HOME` / `KOTERA_CORPUS` / `KOTERA_GAMEDIR` 就位后：

```bash
# 1) 先把 install/erbcc/lib 的 jar 刷到当前源码（离线）
./gradlew --configure-on-demand --offline :tools:erbcc:installDist

# 2) 既有对拍驱动重生 manifest / kernel / roundtrip 三档入库基准
python devtools/erbcc_rs_parity.py regen --lane all --use-cli-kotlin
```

sidecar-fuzz 种子（另一套钉表）另按 `../rust-sidecar-fuzz/REPRODUCE.txt` 的配方重出。

## 失败信息怎么自证

`digest_parity` / `manifest_parity` 读钉表时由 `tests/digest_self_proof.rs` 并排打印：

- 钉表登记的 `digest` / `sources`；
- 当前树重算的 `digest` / `sources`；
- 源树根三元组；基准清单路径。

比对分两步，先判源数（`compiler-sources` 不等 = 增删/改名漂移），计数相等再判内容
（`compiler-digest` 不等 = 编译器内容漂移）。**断言口径不放宽**，只让红变得可读、可定位。

## 复跑校验

```bash
cd tools/erbcc-rs
cargo test --offline --test digest_parity --test manifest_parity \
  --test freshness_parity --test roundtrip_parity \
  --test malformed_diff --test sidecar_fuzz_diff --test meta_deep_parity
```
