//! # 全局分配器
//!
//! PERF-12/13 第 3 轮（2026-12-07）：换掉系统堆，**这是本项目最大的一处单点提速**。
//!
//! 依据：`probe_max_argc` 是纯计算、纯私有内存、不碰任何共享结构，8 线程下却只有
//! 2.0× 扩展比（串行约 17.7 s → 并行 8.6 s）。这种「核数翻倍、吞吐不动」的形态只有一个
//! 常见成因：分配器竞争。全量一次要新分配 122,289 套 per-unit 临时结构（指令向量 +
//! 四池 + 标签表），系统堆在这个规模上退化成热点。
//!
//! 实测（同一语料，四件套 sha 逐字节不变，连跑两轮）：
//!
//! | 相位 | 系统堆 | mimalloc |
//! |---|---|---|
//! | `probe-parallel`（8 线程） | 8,638 ms | **844 ms** |
//! | `units-emit`（串行） | 21,858 ms | **12,245 ms** |
//! | `param-names` | 1,389 ms | **99 ms** |
//! | `collect-total` | 7,518 ms | **3,882 ms** |
//! | 总计 | 59,884 ms | **34,077 ms** |
//! | 墙钟 | 63.1 s | **35.8 s** |
//!
//! 声明在 `lib` 而不是各个 `main` 里：本 crate 有 12 个 `[[bin]]`（`erbcc` / `semdiff` /
//! `family-cmp` / `ir-replay` …），它们都在做同量级的池化工作，装一处全覆盖。
#[global_allocator]
static GLOBAL_ALLOC: mimalloc::MiMalloc = mimalloc::MiMalloc;

pub mod args;
pub mod audit;
pub mod cli;
pub mod cmd_audit;
pub mod color_names;
pub mod cmd_check;
pub mod cmd_compile;
pub mod cmd_scan;
pub mod cmd_symbols;
pub mod config;
pub mod container;
pub mod corpus_cache;
pub mod expr;
pub mod family;
pub mod form_brace;
pub mod form_call;
pub mod fxhash;
pub mod instr_args;
pub mod instr_noarg;
pub mod lexer;
pub mod locate;
pub mod logical;
pub mod stmt;
pub mod meta_files;
pub mod tables;
pub mod timing;
pub mod digest;
pub mod emit_driver;
pub mod engine_profile;
pub mod engine_report;
pub mod meta_build;
pub mod meta_gen;
pub mod native_plugins;
pub mod freshness;
pub mod incremental;
pub mod ir;
pub mod kernel;
pub mod keywords;
pub mod manifest;
pub mod pipeline;
pub mod parse_cache;
pub mod probe_cache;
pub mod rewrite;
pub mod rustcompile;
pub mod scan;
pub mod shard_relocation;
pub mod sidecars;
pub mod symbols;
pub mod symbols_native;
pub mod types;
pub mod java_float;
pub mod utf16_order;
pub mod java_unicode_upper;
pub mod ms932;
