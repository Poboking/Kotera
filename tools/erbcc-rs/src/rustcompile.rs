//! R9-H-E1：**不启动 java** 的源码侧编译装配（`erbcc compile --rust`）。
//!
//! 目标：吃 ERB 语料 + 随仓排序表，经 [`crate::family`] 前端产出与 Kotlin 腿逐字节等价的
//! `erbc.v1` 四件套。本模块是**生产装配接线**，不是闸：
//!
//! - 语料前端 [`family::collect_jobs`] 已按 R9-A 装载序（= Kotlin defIndex 序）产出 `Unit`；
//! - [`family::emit_unit_at`] 把串/常量/表达式根/调用点写进共享 [`CodeBuilder`]，但**指令流
//!   `em.out`（`Pred`）只返回给调用方**（旧 family-cmp/pool-gate 都不 `cb.emit`，故从未落容器）；
//!   本模块负责把 `Pred` 流按序 `cb.emit` 进同一份 builder；
//! - 每个 unit 发射后按运行期绝对 pc 声明函数与 `$标签`；全部声明完再把静态 `_CALL` 的
//!   目标名回填成函数表下标（family 发射期 `a=0`、目标名挂在 `Pred.target`）；
//! - 收尾 `cb.build(entry)` → `Program::encode()` 落 `program.erbc`，
//!   [`crate::sidecars::stmt_idx_from_program`] 落 `program.stmt.idx`。
//!
//! 已知未闭合面（逐字节收敛的后续棒，见 `docs/agent/TASKLIST-ENGINE-AUTONOMY.md`）：
//! 1. 语料里本就未定义的静态 `_CALL` 目标尚无 0 参空体桩重试（Kotlin `CorpusCompile.kt:1468-1480`）；
//! 2. 表达式池根的 span 敏感 memo / Binary / FormString / 尾根逐站点回填仍在 family 侧；
//! 3. `manifest` 的 compiler-digest / 语料路径锚点随构建环境变化。
//!
//! 本模块不读基线、不灌池、不做容差；所有值来自语料与随仓表。

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use crate::family::{self, Calls, Unit};
use crate::ir::CodeBuilder;
use crate::stmt::FunctionTables;
use crate::tables::OpcodeTable;
use crate::types::{ErbccError, Outcome, EXIT_OK};

/// 无 java 编译入口（`erbcc compile --rust --corpus <dir> --out <dir> [--jobs N]`）。
///
/// `repo_root` 用于两件与语料无关的清单判据：`compiler-digest`（`digest::compiler_digest`）
/// 与引擎版本串（`types::erbcc_version` 读 `Version.kt`），以及 NativePlugin 账本
/// （[`crate::native_plugins::load`]）。
/// 语料缓存装载的并发度：与 CPU 侧 `jobs` 分开可调（缓存是纯 open 型 I/O，与解析/发射的
/// 内存带宽模型不同；本机实测放大到 `jobs×4` 更快、缩到 `jobs` 更慢）。`ERBCC_CACHE_JOBS`
/// 可在不改命令行的前提下实测调参，缺省 = `jobs×4`（上限 32）。
fn cache_jobs_for(jobs: usize) -> usize {
    if let Some(n) = std::env::var("ERBCC_CACHE_JOBS").ok().and_then(|s| s.parse::<usize>().ok()) {
        return n.max(1);
    }
    (jobs * 4).clamp(8, 32)
}

pub fn run_rust_only(
    repo_root: &Path,
    corpus_root: &str,
    out_dir: &Path,
    jobs: usize,
    // 上游 PERF 波：CLI 档成功时 `process::exit(0)` 省析构；进程内档（集成测试）走正常返回。
    exit_on_success: bool,
    // `--engine-profile` 三档门控（见 `engine_profile` 模块 KDoc）。
    profile: Option<&'static crate::engine_profile::Profile>,
    // `--engine-report <json 路径>`：目标档缺口报告（见 `engine_report` 模块 KDoc）。
    // `None` = 不写报告，收集层不开（零开销、产物与行为逐字节不变）。
    report_path: Option<&Path>,
) -> Outcome<i32> {
    let corpus = PathBuf::from(corpus_root);
    if !corpus.is_dir() {
        return Err(ErbccError::Usage(format!("corpus 不是目录: {corpus_root}")));
    }
    // ERB 语料根：传入游戏根（含 `ERB/` 子目录）时下钻到 `ERB/`；直接传 ERB 根则原样。
    // 基线 manifest 的 `corpus-root` 即 `<game>/ERB`（R9-A walk_erb 只接受 ERB 树，
    // 游戏根下的 `CSV/` 数据目录会触发 fail-closed 缺键 panic，故必须分离）。
    let erb_root = if corpus.join("ERB").is_dir() {
        corpus.join("ERB")
    } else {
        corpus.clone()
    };
    // game-root（`CSV/`、`emuera.config`）：ERB 根的父目录；传入本身即游戏根时就是它自己。
    let game_root = if erb_root == corpus {
        corpus
            .parent()
            .map(Path::to_path_buf)
            .unwrap_or_else(|| corpus.clone())
    } else {
        corpus.clone()
    };

    // PERF-12/13 极端优化（2026-12-07，第 2 轮）：计时器**上移到进程入口**。
    //
    // 旧版在 `collect_jobs` 返回之后才建 `Timing`，导致 `form_brace::init`（第 6 遍全量
    // 读盘 + 切行，串行）、ERH 宏装载、关键字表装载全部落在打点之外 —— 实测 100.6 s 墙钟
    // 只有 70.7 s 有归属，30 s 是黑箱。计时为零成本（关闭态一次布尔判断），故铺满入口段。
    let mut tm = crate::timing::Timing::from_env("emit");

    // ---- compiler-digest 提前到进程入口（PERF-12/13 第 4 轮）----
    //
    // 它只依赖 `repo_root`（两棵 `.kt` 树的 447 份文件），与语料、与本次编译的任何中间
    // 结果都无关，却一直被排在 `manifest` 相位、在写盘之后——实测 `manifest-src` 那
    // 1,007–1,339 ms 里有 950–1,030 ms 是它（不是 I/O 阻塞，§9 第 7 条悬案到此结掉）。
    // 提前到最前面后台跑，整段藏进 boot 与编译期。
    let digest_handle = {
        let root = repo_root.to_path_buf();
        std::thread::spawn(move || crate::digest::compiler_digest(&root))
    };

    // ---- 语料字节缓存（PERF-12/13 第 2 轮；第 5 轮改为**同步先装载**）----
    //
    // 六个相位原本各自把整棵语料树重读一遍（193 MB × 6）。这里一次读入 + 一次 sha256，
    // 后续 `form_brace` / `collect` / `param-names` / `scan_corpus` / `manifest` 全部查表。
    // 查不到一律回退读盘（见 `corpus_cache` 的契约），故最坏情况只是没加速，不会改产物。
    //
    // **为什么从后台线程改成同步先装（第 5 轮实测）**：旧版让它与宏表 / 关键字表重叠，
    // 但宏表装载（217 份 ERH）与关键字 `.erd` 直方图判据都**依赖它已完成**——
    // `.erd` 那一步的 `has_extension` 在缓存未就绪时返回 `None`，于是照旧 walk 整棵
    // 4,517 文件 / 193 MB 的树去找 0 个 `.erd`（本机 14.4 s），同时与缓存线程抢盘；
    // ERH 装载也在同一窗口里逐份 `open`（本机 6.6 s）。先装缓存后两条都变成查表。
    //
    // 实测代价：缓存装载自身 4.5–6 s（4,517 次 open），收益：kw-erd 14.4 s + ERH 6.6 s
    // 归零、去掉「缓存未就绪」这一竞态分支。净收益 ≈ 13–16 s。
    let cached = crate::corpus_cache::init(&erb_root, cache_jobs_for(jobs));
    tm.lap("boot-cache");

    // ---- 随仓排序表（与 family-cmp 同一单源）----
    let data = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/data");
    let funcs = FunctionTables::from_tsv(&std::fs::read_to_string(data.join("funcodes.tsv")).map_err(
        |e| ErbccError::Io(format!("读 funcodes.tsv 失败: {e}")),
    )?)
    .map_err(|e| ErbccError::Io(format!("funcodes.tsv 解析失败: {e}")))?;
    // `--engine-profile`：装上本轮档位（进程级只读配置，见 `engine_profile::active` 的 KDoc）。
    // 生效点在**下游两处**，不在这里改表：
    // - 语句层行首分派（`StmtParser::parse_code_line`：命令/方法腿按档位放行）；
    // - 表达式层函数面（`LooseTables::profile_blocked`：只进报告，不改类型判定）。
    // 这样全量表始终在手上，被裁名才认得出「本来是内建、只是本档没有」，不会静默退化成变量。
    if let Some(p) = profile {
        crate::engine_profile::install(Some(p))
            .map_err(|e| ErbccError::Io(format!("档位装载失败: {e}")))?;
        eprintln!(
            "engine-profile: {}（engine={} version={} family={}）；函数面 {} 个 / 行首合法 {} 个",
            p.target.profile_id,
            p.target.engine,
            p.target.version,
            p.target.family,
            p.functions.len(),
            p.commands.len()
        );
    }
    // `--engine-report`：开启缺口收集（只在本轮真要写报告时开；关闭态热路径只读一次原子量）。
    // 语料文件表同时提前算出来 —— 报告的 `files` 与「按装载序排行」都要它，而清单相位
    // 本来也要同一份（最后那段 `source_entries` 直接复用，不重复走树）。
    let mut report_sources: Option<Vec<crate::types::HashEntry>> = None;
    if report_path.is_some() {
        if profile.is_none() {
            // 参数面已经挡过（Kotlin `engineReportArgError` 同判决），这里只是防御性兜底。
            return Err(ErbccError::Usage(
                "--engine-report 需要配合 --engine-profile 使用".into(),
            ));
        }
        crate::engine_report::arm();
        report_sources = Some(crate::manifest::source_entries(&erb_root)?);
    }
    let ops = OpcodeTable::from_tsv(&std::fs::read_to_string(data.join("opcodes.tsv")).map_err(
        |e| ErbccError::Io(format!("读 opcodes.tsv 失败: {e}")),
    )?)
    .map_err(|e| ErbccError::Io(format!("opcodes.tsv 解析失败: {e}")))?;
    tm.lap("boot-tables");

    // ---- 词法器配置（三层配置链，对齐 Kotlin `CorpusCompile.kt:624-626`）+ ERH 宏表 ----
    // 口径 = `EmueraConfigParser.loadChainFromDisk`（spec: `ConfigData.cs:479-510`）：
    // `CSV/_default.config`（缺则 `default.config`）→ `emuera.config` → `CSV/_fixed.config`
    // （缺则 `fixed.config`），后层覆盖前层、缺层静默跳过。此前只读 `<game-root>/emuera.config`
    // 一层 ⇒ 第三方语料把 `SystemIgnoreTripleSymbol` 写在 CSV 里时全部漏读（eraMaouEx 判例：
    // `CSV/_fixed.config` 的 `FORM中の三連記号を展開しない:YES` 读不到，FORM 串的 `===`/`***`
    // 被当三连记号展开点，段 3 差 124 B、meta 差 8 B）。
    //
    // 已无 `--emuera-config` 单文件通道：单文件是三层链的真子集，链才是权威口径。
    let (flags, lex_warnings) = crate::config::SystemLexerFlags::from_game_root(&game_root);
    for w in &lex_warnings {
        eprintln!("警告: {w}");
    }
    let chain = crate::config::chain_files(&game_root);
    let mut cfg = crate::lexer::LexerConfig::from_system(flags);
    eprintln!(
        "lexer-config: {}（配置链命中 {} 层：{}）",
        crate::config::describe_flags(flags, "三层链 CSV/_default → emuera → CSV/_fixed"),
        chain.len(),
        chain
            .iter()
            .map(|(_, p)| p.display().to_string())
            .collect::<Vec<_>>()
            .join(" → ")
    );
    let macros = crate::config::attach_erh_macros(&mut cfg, &erb_root);
    eprintln!(
        "erh-macros: {} 个 / ERH {} 份 / 留痕 {} 条",
        macros.macros.len(),
        macros.files,
        macros.issues.len()
    );
    if let Some(n) = macros.abort_note() {
        eprintln!("erh-macros: {n}");
    }
    tm.lap("boot-macros");

    // ---- 关键字名表（CSV/.als/ERD）----
    let csv_dir = if game_root.join("CSV").is_dir() {
        Some(game_root.join("CSV"))
    } else if erb_root.join("CSV").is_dir() {
        Some(erb_root.join("CSV"))
    } else {
        None
    };
    if let Some(csv) = &csv_dir {
        let mut kt = crate::keywords::KeywordTables::load(csv);
        tm.lap("kw-csv");
        kt.load_erd(&[erb_root.clone()], &[csv.clone()]);
        tm.lap("kw-erd");
        crate::expr::set_keyword_tables(kt);
        tm.lap("kw-install");
        eprintln!("keyword-tables: 已装载（{}）", csv.display());
    } else {
        eprintln!("keyword-tables: 空（未找到 CSV/ 目录）");
    }
    tm.lap("boot-keywords");

    // 语料缓存已在入口同步装载（见上）；这里只把读数打出来。
    let (_, cached_bytes) = crate::corpus_cache::stats();
    eprintln!(
        "corpus-cache: {cached} 份 / {:.1} MB（sha256 随读入一次算完）",
        cached_bytes as f64 / (1024.0 * 1024.0)
    );

    // ---- 语料前端（R9-A 装载序 = defIndex 序）----
    let units = family::collect_jobs(&erb_root, &funcs, &ops, &cfg, jobs)
        .map_err(|e| ErbccError::Io(format!("语料前端失败: {e}")))?;
    eprintln!("source-units: {}", units.len());
    // ---- 未支持 / 未测量语句 fail-closed（GOTOFORM-FAMILY-1 收口面）----
    //
    // 旧口径：`note_unsupported`（`family.rs` 的 `u.unsupported`）与 `form_skips` 的语句
    // 在 `run_unit` 里被 `body` 缺席 / 形态跳过，**语句静默消失、退出码仍 0**。GATE-BASELINE-1
    // 的 `TRYCGOTOFORM` 就是这样把整个 unit 拖红却没人拦。这里在发射前拦截：只要语料里有
    // 一条未接族的语句，就拒绝出包并列出分布（补实现 / 语料侧登记二者之一）。
    //
    // 判据只认**将要发射的 unit**（`units` 已是装载序、已排除禁载文件），不存在
    // "被禁载文件里的未支持语句也拦人"的误红。
    //
    // 报告上下文（`--engine-report`）：文件数/装载序都取自上面提前算好的语料文件表。
    let report_ctx = match (&report_path, profile, &report_sources) {
        (Some(p), Some(prof), Some(sources)) => {
            let mut file_rank = std::collections::HashMap::with_capacity(sources.len());
            for (i, e) in sources.iter().enumerate() {
                file_rank.insert(e.rel_path.clone(), i);
                file_rank.insert(e.rel_path.replace('/', "\\"), i);
            }
            Some(ReportCtx {
                path: p.to_path_buf(),
                corpus_root: corpus_root.to_string(),
                profile: prof,
                files: sources.len(),
                file_rank,
            })
        }
        _ => None,
    };
    // 顺序（归并裁决）：解析失败的 strict 判决先于覆盖率闸 —— 两类都拦（都 exit 1、都不落产物），
    // 但先报的那一面必须是 `文件:行号` 的精确面。
    //
    // **只在显式给 `--engine-profile` 时生效**（硬约束 I7）：缺省档不做这道判决，覆盖率闸
    // 照旧是唯一闸门，退出码与产物与接线前逐字节一致 —— 上游缺省档对「有切片解析失败」的
    // 语料仍是「跳过该切片 + 覆盖率闸兜底」，本路不改变它。
    if profile.is_some() {
        if let Err(e) = strict_parse_fail_precheck(&units) {
            // Kotlin `Main.kt:644-688`：先写报告、后取退出码（strict 拒落盘也要完整落盘命中）。
            if let Some(ctx) = &report_ctx {
                write_engine_report(ctx, &units, 0)?;
            }
            return Err(e);
        }
    }
    if let Err(e) = fail_closed_on_uncovered(&units) {
        if let Some(ctx) = &report_ctx {
            write_engine_report(ctx, &units, 0)?;
        }
        return Err(e);
    }
    // 本 lap 含 `form_brace::init`（在 `collect_jobs` 内部、其自带计时之前）—— 这就是
    // 旧版打点表里那 30 s 黑箱的落点。
    tm.lap("collect-total");
    // PERF-12/13 极端优化（2026-12-07）：形参名**一次预计算**。
    //
    // 旧实现 `extract_param_names` 在主循环里对每个 unit 回源 `std::fs::read` + `split_lines`
    // 整文件切行（`logical.rs:105` 每行一个 `String`）。122,289 unit / 4,300 文件意味着
    // **同一文件被读切约 28 次**，实测占全量墙钟三分之二（570 s 里 485 s 落在无打点区，
    // 502 s 到落盘才开始）。这里按 `u.file` 分组：每文件只读一次、只切一次行，
    // 再按 `u.line` 取标签行。解析口径与旧实现逐字相同（同一 `find_label_line_in` +
    // `parse_label_param_names`，含 BOM 剥离与 10 行窗口回退）。
    let all_param_names = precompute_param_names(&erb_root, &units);
    tm.lap("param-names");
    let calls = Calls::from_units(&units);
    tm.lap("calls");
    // 记忆版：`collect_impl` 已扫过同一根，这里直接拿 `Arc`（省一次 1.0–1.6 s 的 ERH 全扫）。
    let decls = family::scan_decl_types_cached(&erb_root);
    tm.lap("decl-scan");

    // ---- 共享 builder：按 collect/defIndex 序逐 unit 发射 ----
    let mut cb = CodeBuilder::new();
    // (绝对 pc, 目标函数名)：全部函数声明完后回填 `_CALL` 的 a 操作数。
    let mut call_targets: Vec<(i32, String)> = Vec::new();
    // R9-F：全部成功发射 unit 的 REF 实参站点（`patchRefArgEvals` 的输入）。
    let mut ref_sites: Vec<family::RefArgSite> = Vec::new();
    let mut emitted = 0usize;
    let mut skipped = 0usize;
    // 被跳过的切片逐条留痕（严格档拒落盘时要原样上屏，见收尾处的 strict 判决）。
    let mut skip_notes: Vec<String> = Vec::new();
    let mut with_params = 0usize;

    // 每个名字在 units 里的**最后出现下标**：非事件重名组只有它持裸名，其余持 `name#defIndex`
    // （Kotlin `sigKeyOf`，`CorpusCompile.kt:1002-1010` 的 `winner = group.lastOrNull()`）。
    let mut last_seen: HashMap<String, usize> = HashMap::new();
    for (uidx, u) in units.iter().enumerate() {
        last_seen.insert(u.name.clone(), uidx);
    }
    // 主循环发的函数表下标（按 uidx 存表；发射失败留 None）。
    let mut fn_by_uidx: Vec<Option<u32>> = vec![None; units.len()];
    // 与 units 对齐的 sigKey（meta 的 labels/files/functions/signatures 键口径）。
    let mut sig_keys: Vec<Option<String>> = vec![None; units.len()];

    // PERF-12 W1-1a/1b：四池分片归并读数（局部池 → 全局去重 + 基线平移）。
    // `shard_pool_slots` 是**四池合计**改写槽数（串 + 常量 + 语句 + 表达式），别当成只串。
    let mut shard_strings_introduced = 0u64;
    let mut shard_strings_reused = 0u64;
    let mut shard_consts_introduced = 0u64;
    let mut shard_consts_reused = 0u64;
    let mut shard_stmts = 0u64;
    let mut shard_pool_slots = 0u64;
    let mut shard_expr_nodes_introduced = 0u64;
    let mut shard_expr_nodes_reused = 0u64;
    let mut shard_expr_roots_introduced = 0u64;
    let mut shard_expr_roots_reused = 0u64;

    // ---- 阶段 A：并行 probe 遍（只量 `maxArgc`，纯函数、不碰全局池）----
    //
    // PERF-12/13 第 2 轮（2026-12-07）：`emit_unit_at` 原本是「probe 遍 + 正式遍」两遍连跑，
    // 串行 122,289 次 ⇒ 实测 33.3 s（全量墙钟最大单点）。probe 遍除 `maxArgc` 外全部丢弃，
    // 且用的是自己的 `CodeBuilder::new()`，**从不触碰全局四池** —— 因此可以整段并行前置。
    // 正式遍仍严格按装载序串行（它写全局段 3 节点 arena 与串池，顺序即产物）。
    // PERF-13 候选 1（2026-12-09）：probe 遍结果内容寻址缓存。
    //
    // probe 只量 `maxArgc`，是「unit AST + 三张环境表」的纯函数；全量 122,288 次实测
    // 1.16–1.28 s。环境表摘要（`Calls` / `DeclTypes` 表面 + 解析摘要）拼成一个键，条目按
    // `rel + sha` 存 ⇒ 单文件改动只作废该文件的条目。键或 sha 对不上就退回原并行 probe。
    // `Err` 文案一并缓存（缺族 unit 的 stderr 必须逐字复刻）。
    let probe_cache_on = std::env::var("ERBCC_PROBE_CACHE").map_or(true, |v| v != "0");
    let cache_dir = crate::corpus_cache::cache_dir(&erb_root);
    let probe_cache = if probe_cache_on && crate::corpus_cache::root_matches(&erb_root) {
        let key = crate::probe_cache::ProbeCache::key(
            family::last_parse_digest(),
            &calls.surface_digest(),
            &decls.surface_digest(),
        );
        crate::probe_cache::ProbeCache::load(&cache_dir, &key)
            .unwrap_or_else(|| crate::probe_cache::empty(&cache_dir, &key))
    } else {
        crate::probe_cache::empty(&cache_dir, "off")
    };
    tm.lap("probe-cache");

    // 文件 sha（条目校验）+ 每文件内的 unit 序（= 装载序下的第几个 unit）。
    let shas: HashMap<&str, &str> = crate::corpus_cache::entries()
        .iter()
        .map(|e| (e.rel.as_str(), e.sha256.as_str()))
        .collect();
    // 先按「文件 → 命中/未命中」分流；未命中的 unit 下标 + 文件内格位留给并行 probe 补齐。
    let mut probes: Vec<Result<usize, String>> = Vec::with_capacity(units.len());
    // `(uidx, res_per_file 槽, 文件内序)`：只对未命中的 unit 记录。
    let mut misses: Vec<(usize, usize, usize)> = Vec::new();
    let mut res_per_file: Vec<(String, String, Vec<crate::probe_cache::ProbeRes>)> = Vec::new();
    let mut file_slot: HashMap<&str, usize> = HashMap::new();
    for (uidx, u) in units.iter().enumerate() {
        let slot = *file_slot.entry(u.file.as_str()).or_insert_with(|| {
            res_per_file.push((
                u.file.clone(),
                shas.get(u.file.as_str()).copied().unwrap_or("").to_string(),
                Vec::new(),
            ));
            res_per_file.len() - 1
        });
        let pos = res_per_file[slot].2.len();
        let hit = match shas.get(u.file.as_str()) {
            Some(sha) => probe_cache.get(&u.file, sha, pos),
            None => None,
        };
        match hit {
            Some(crate::probe_cache::ProbeRes::Ok(t)) => {
                res_per_file[slot].2.push(crate::probe_cache::ProbeRes::Ok(*t));
                probes.push(Ok(*t as usize));
            }
            Some(crate::probe_cache::ProbeRes::Err(e)) => {
                res_per_file[slot].2.push(crate::probe_cache::ProbeRes::Err(e.clone()));
                probes.push(Err(e.clone()));
            }
            None => {
                res_per_file[slot].2.push(crate::probe_cache::ProbeRes::Ok(0));
                misses.push((uidx, slot, pos));
                probes.push(Err(String::new()));
            }
        }
    }
    tm.lap("probe-lookup");
    // 未命中部分照旧整段并行（probe 不碰全局四池，纯局部 builder）。
    if !misses.is_empty() {
        let computed: Vec<((usize, usize, usize), Result<usize, String>)> =
            crate::pipeline::map_preserving_order(
                &misses,
                jobs,
                |_| (),
                |_i, cell| {
                    Ok((
                        *cell,
                        family::probe_max_argc(&units[cell.0], &ops, &calls, &decls),
                    ))
                },
            )
            .map_err(ErbccError::Io)?;
        for ((uidx, slot, pos), res) in computed {
            probes[uidx] = res.clone();
            res_per_file[slot].2[pos] = match res {
                Ok(t) => crate::probe_cache::ProbeRes::Ok(t as u32),
                Err(e) => crate::probe_cache::ProbeRes::Err(e),
            };
        }
    }
    tm.lap("probe-parallel");
    // 整份写回（只有 sha 齐全时才写：缺 sha 的条目下次也校验不了，写进去只会让整份作废）。
    if probe_cache_on && crate::corpus_cache::root_matches(&erb_root) && !res_per_file.iter().any(|f| f.1.is_empty()) {
        probe_cache.store(res_per_file);
        tm.lap("probe-store");
    }


    // ---- 阶段 B：并行正式发射（W1-1c 段 3 分片之后才可能）----
    //
    // 旧形态是「probe 并行前置 + 正式遍严格串行」：正式遍必须串行是因为它在发射期就写
    // **全局段 3**（`build_stmt` 的 `seed_stmt_string` / `intern_stmt_node`，而
    // `Stmt.raw/code` 与 `body/arg` 存的就是那两个池的下标）。段 3 分片（W1-1c）之后，
    // 正式遍变成对 `cb` 的**纯局部写**（段 0/1/2 早已分片，段 3 现在也分片），于是它可以
    // 像 probe 一样按 unit 并行 —— 每个 unit 发进自己的一次性 `CodeBuilder`，
    // 主线程再按装载序归并（四池提交 + 指令平移 + 函数/标签声明）。
    //
    // 并行产物刻意**不带 `Pred`**：`Pred` 只在发射器内部有用（`target` 回填 `_CALL`、
    // `hint` 供探查器），归并只需要 `Inst` + 行号。在 worker 里就地压成 16 B 的 `Inst`，
    // 122,289 × `Vec<Pred>` 同时驻留的峰值内存随之砍掉三分之二。
    struct UnitEmit {
        code: Vec<crate::ir::Inst>,
        lines: Vec<i32>,
        /// `(本 unit 局部 pc, 目标函数名)`：归并期加 `entry` 后回填 `_CALL.a`。
        call_targets: Vec<(u32, String)>,
        labels: Vec<(String, i32)>,
        next_temp: usize,
        /// 静态调用点实参站点（`eval_pc` 是**局部** pc，发射时 `base_pc=0`）。
        ref_sites: Vec<family::RefArgSite>,
        /// 段 7 调用点（`pc` 是局部 pc）。
        call_args: Vec<crate::ir::CallSite<'static>>,
        pools: crate::shard_relocation::UnitPools,
    }

    // 待发射清单：probe 失败的 unit 在旧实现里连正式遍都不进（「probe 先失败」口径），
    // 这里在调度前就滤掉，归并期保持 uidx 升序（= ADR-006 装载序）。
    let mut todo: Vec<(usize, &Unit, usize)> = Vec::with_capacity(units.len());
    for (uidx, u) in units.iter().enumerate() {
        // 先看**解析失败**：这一类不是「本版没实现」，而是「这行根本解析不了」——Kotlin
        // `--mode strict` 下整包拒落盘。原来它被 `note_unsupported` 静默吞掉，于是
        // `--engine-profile` 挡下的行既不报错也不影响退出码，产物却少了几条语句（实测
        // eratohoymaem v24 档下 6 处 TRYCALLFORMF/UPDATECHECK/EXISTFUNCTION 就是这样消失的）。
        if let Some((line_no, msg)) = u.parse_fails.first() {
            report_skip(
                &mut skip_notes,
                &mut skipped,
                &u.name,
                &u.file,
                &format!(
                    "解析失败 {} 条，首条 {}:{}: {msg}",
                    u.parse_fails.len(),
                    u.file,
                    line_no + 1
                ),
            );
            continue;
        }
        match &probes[uidx] {
            Ok(t) => todo.push((uidx, u, *t)),
            Err(e) => {
                report_skip(&mut skip_notes, &mut skipped, &u.name, &u.file, &e);
            }
        }
    }
    let mut emitted_all: Vec<Result<UnitEmit, String>> = crate::pipeline::map_preserving_order(
        &todo,
        jobs,
        |_| (),
        |_i, (_uidx, u, temp_base)| {
            let mut scratch = CodeBuilder::new();
            let out = family::emit_unit_at_with_temp_base(
                u,
                &ops,
                &calls,
                &decls,
                &mut scratch,
                0, // 局部 pc：绝对 pc 在归并期统一 + entry
                *temp_base,
            );
            let (preds, labels, next_temp, ref_sites, pools) = match out {
                Ok(v) => v,
                // 对齐 Kotlin 单函数编译期异常 → 降级空体（CorpusCompile.kt:564-574）：
                // run_unit 出错时 allocate_unit_pools 尚未执行，且本 unit 用的是**私有**
                // builder，全局池零半写 ⇒ 丢弃整份 scratch 即可。
                Err(e) => return Ok(Err(e)),
            };
            let mut code = Vec::with_capacity(preds.len());
            let mut lines = Vec::with_capacity(preds.len());
            let mut call_targets: Vec<(u32, String)> = Vec::new();
            for (local_pc, p) in preds.iter().enumerate() {
                code.push(p.inst);
                lines.push(p.line);
                if let Some(target) = &p.target {
                    call_targets.push((local_pc as u32, target.clone()));
                }
            }
            Ok(Ok(UnitEmit {
                code,
                lines,
                call_targets,
                labels,
                next_temp,
                ref_sites,
                call_args: scratch.into_call_args(),
                pools,
            }))
        },
    )
    .map_err(ErbccError::Io)?;
    tm.lap("emit-parallel");

    // ---- 阶段 C：按装载序归并（四池提交 + 指令平移 + 声明）----
    //
    // 这一步必须**按装载序**：全局四池的下标是跨 unit 累积的（按值去重会回指更早 unit），
    // 归并序 = ADR-006 装载序 = 产物字节序。但工作量只与「池条目数 + 指令数」成正比，
    // 不含任何重新解析 / 重新降级。
    //
    // PERF-12 W1-1c（2026-12-07 第 4 轮）：**段 2 归并拆到独立线程**。
    //
    // 段 2（表达式池：串 + 节点 + 根）与段 0（串）/ 段 1（常量）/ 段 3（语句）**不共享
    // 任何下标**：容器的六个池是各自独立的段，编码期只按段写，没有任何跨段引用。
    // 于是「在另一份 builder 里按同一装载序单独归并、最后整体搬回」与「在主 builder 里
    // 逐 unit 归并」逐字节等价（见 `CodeBuilder::absorb_expr_pools`）—— 临界路径因此
    // 从「段 3 + 段 2」变成 max(段 3, 段 2)。实测全量：段 3 arena 3.4–4.2 s、段 2 2.0 s。
    //
    // 代价是**指令平移延后**到 join 之后（它要用段 2 的根映射）：先按装载序把指令搬进
    // 全局，join 完再按每 unit 的记录切片重定位。全量 540 万条指令的平移只要 80 ms，
    // 而这一拆省掉 2 s。
    let mut expr_pools: Vec<Option<crate::shard_relocation::LocalExprPool>> =
        Vec::with_capacity(emitted_all.len());
    let pre_t = if std::env::var("ERBCC_TIMING").is_ok() { Some(Instant::now()) } else { None };
    let mut t_pre = Duration::ZERO;
    {
        let (mut strs, mut consts, mut s_strs, mut s_nodes, mut stmts) =
            (0usize, 0usize, 0usize, 0usize, 0usize);
        let (mut e_strs, mut e_nodes, mut e_roots) = (0usize, 0usize, 0usize);
        for e in emitted_all.iter_mut() {
            match e {
                Ok(w) => {
                    strs += w.pools.strings.len();
                    consts += w.pools.constants.len();
                    s_strs += w.pools.stmt_arena.string_count();
                    s_nodes += w.pools.stmt_arena.node_count();
                    stmts += w.pools.statements.len();
                    e_strs += w.pools.expr.string_count();
                    e_nodes += w.pools.expr.node_count();
                    e_roots += w.pools.expr.root_count();
                    // 把段 2 池摘出来交给另一路（`take` 而非 clone：205 万条语句那条路上
                    // 不能让两份段 2 池同时存在）。
                    expr_pools.push(Some(std::mem::replace(
                        &mut w.pools.expr,
                        crate::shard_relocation::LocalExprPool::default(),
                    )));
                }
                Err(_) => expr_pools.push(None),
            }
        }
        // 归并期容量预置：局部池总量就是全局池的上界（按值去重只会更少）。
        if std::env::var("ERBCC_TIMING").is_ok() {
            eprintln!(
                "[emit-pools] strs={strs} consts={consts} s_strs={s_strs} s_nodes={s_nodes} stmts={stmts} e_strs={e_strs} e_nodes={e_nodes} e_roots={e_roots}"
            );
        }
        cb.reserve_for_merge(
            strs, consts, s_strs, s_nodes, stmts, 0, 0, 0,
        );
        let expr_handle = std::thread::spawn(move || {
            let mut expr_cb = CodeBuilder::new();
            expr_cb.reserve_expr_pools(e_strs, e_nodes, e_roots);
            let mut commits = Vec::with_capacity(expr_pools.len());
            for p in expr_pools {
                match p {
                    Some(pool) => commits.push(pool.commit(&mut expr_cb)),
                    None => commits.push(crate::shard_relocation::ExprCommit::default()),
                }
            }
            (expr_cb, commits)
        });
        // 延后平移的记录：每 unit 的段 0/1/3 映射 + 已搬入的指令区间。
        if let Some(t) = pre_t { t_pre = t.elapsed(); }
        let mut deferred: Vec<(usize, crate::shard_relocation::PoolMaps3, usize, usize)> =
            Vec::with_capacity(emitted_all.len());

        // 归并分项探针（PERF-TAIL-1）：`units-emit` 5.3 s 里到底哪一段最贵，先量再改。
        // 只在 `ERBCC_TIMING=1` 时取时刻，关掉时零成本（`Option` 为 `None`）。
        let merge_timing = std::env::var("ERBCC_TIMING").is_ok();
        let mut t_str = Duration::ZERO;
        let mut t_arena = Duration::ZERO;
        let mut t_nodes = Duration::ZERO;
        let mut t_stmt = Duration::ZERO;
        let mut t_code = Duration::ZERO;
        let mut t_decl = Duration::ZERO;
        let mut t_relink = Duration::ZERO;
        let mut t_join = Duration::ZERO;
        let mut t_loop = Duration::ZERO;

        let loop_t = if merge_timing { Some(Instant::now()) } else { None };
        for (slot_idx, ((uidx, u, _temp_base), slot)) in
            todo.iter().zip(emitted_all.into_iter()).enumerate()
        {
        let (uidx, u) = (*uidx, *u);
        let work = match slot {
            Ok(w) => w,
            Err(e) => {
                report_skip(&mut skip_notes, &mut skipped, &u.name, &u.file, &e);
                continue;
            }
        };
        let UnitEmit {
            mut code,
            mut lines,
            call_targets: unit_calls,
            labels,
            next_temp,
            ref_sites: unit_ref_sites,
            call_args: unit_call_args,
            pools,
        } = work;
        let entry = cb.here();

        // PERF-12 W1-1a/1b 归并：按 ADR-006 装载序把本 unit 的**局部四池**重放进全局池
        // （串/常量按值去重、语句身份追加），再把该 unit 指令里各池槽的局部下标翻成全局
        // 下标。单元边界外的池/指令一律不碰 —— 容器的全局下标由此复原。
        let t = if merge_timing { Some(Instant::now()) } else { None };
        let sc = pools.strings.commit(&mut cb);
        let cc = pools.constants.commit(&mut cb);
        if let Some(t) = t { t_str += t.elapsed(); }
        // W1-1c：段 3 的段内串池 + 节点区先重放进全局，再让语句记录按映射翻下标（顺序不可反）。
        let (a_strings, a_nodes) = pools.stmt_arena.into_strings_nodes();
        let t = if merge_timing { Some(Instant::now()) } else { None };
        let string_map = crate::shard_relocation::seed_all_strings(&mut cb, a_strings);
        if let Some(t) = t { t_arena += t.elapsed(); }
        let t = if merge_timing { Some(Instant::now()) } else { None };
        let node_map = crate::shard_relocation::intern_all_nodes(&mut cb, a_nodes);
        if let Some(t) = t { t_nodes += t.elapsed(); }
        let sa = crate::shard_relocation::StmtArenaCommit {
            strings: string_map.len() as u32,
            nodes: node_map.len() as u32,
            string: string_map,
            node: node_map,
        };
        let smaps = crate::shard_relocation::StmtMaps {
            string: &sa.string,
            node: &sa.node,
        };
        let t = if merge_timing { Some(Instant::now()) } else { None };
        let tc = pools
            .statements
            .commit_relinked(&mut cb, &smaps)
            .map_err(|e| ErbccError::Io(format!("unit {} 池归并: {e}", u.name)))?;
        if let Some(t) = t { t_stmt += t.elapsed(); }
        shard_strings_introduced += sc.introduced as u64;
        shard_strings_reused += sc.reused as u64;
        shard_consts_introduced += cc.introduced as u64;
        shard_consts_reused += cc.reused as u64;
        shard_stmts += tc.count as u64;
        // 指令先按装载序搬进全局（等价于逐条 `cb.emit`，但走一次 memcpy）；池槽平移延后到
        // 段 2 线程 join 之后的统一一遍（那时才有段 2 的根映射）。
        let code_len = code.len();
        let t = if merge_timing { Some(Instant::now()) } else { None };
        cb.append_code(code, std::mem::take(&mut lines));
        if let Some(t) = t { t_code += t.elapsed(); }
        let code_start = cb.here() as usize - code_len;
        deferred.push((
            slot_idx,
            crate::shard_relocation::PoolMaps3 {
                string: sc.map,
                constant: cc.map,
                statement: tc.map,
            },
            code_start,
            code_len,
        ));

        // 段 7：发射期在私有 builder 里记的是**局部** pc，这里补 entry 后登记。
        let t = if merge_timing { Some(Instant::now()) } else { None };
        for site in unit_call_args {
            cb.declare_call_args(site.pc + entry as u32, site.args);
        }
        // 静态 `_CALL` 站点：绝对 pc = entry + 局部 pc。
        for (local_pc, target) in unit_calls {
            call_targets.push((entry + local_pc as i32, target));
        }
        // REF 实参站点：`eval_pc` 在发射期按 `base_pc=0` 记的局部值，同样补 entry。
        for mut site in unit_ref_sites {
            site.eval_pc += entry;
            ref_sites.push(site);
        }

        // 唯一函数签名键（Kotlin `sigKeyOf`，`CorpusCompile.kt:1002-1010`）：
        // 事件定义恒 `name#defIndex`；非事件重名组只有最后一条持裸名，之前被覆盖的持后缀。
        let def_index = uidx as i32 + 1;
        let is_event = crate::symbols_native::is_event_label_name(&u.name);
        let is_last = last_seen.get(u.name.as_str()) == Some(&uidx);
        let sig_key = if is_event || !is_last {
            format!("{}#{}", u.name, def_index)
        } else {
            u.name.clone()
        };
        sig_keys[uidx] = Some(sig_key.clone());

        // 形参名：驱动侧按 u.file/u.line 回源标签行解析（方案①，纯增量；不改动 familycmp）。
        let param_names = all_param_names[uidx].clone();
        if !param_names.is_empty() {
            with_params += 1;
        }
        // 帧槽上限 = max(arity, 正式遍 next_temp)（`ErbProgramCompiler.kt:523`：
        // `slotCount = maxOf(arity, pass.maxTemp + 1)`；`next_temp` 从 `maxArgc` 起只增）。
        let slot_count = std::cmp::max(u.arity, next_temp as i32);
        let fn_idx = cb
            .declare_function(&sig_key, entry, u.arity, slot_count, param_names)
            .map_err(|e| ErbccError::Io(format!("declare_function {sig_key}: {e}")))?;
        for (name, local_pc) in &labels {
            cb.declare_label(fn_idx, name, local_pc + entry)
                .map_err(|e| ErbccError::Io(format!("declare_label {sig_key}/{name}: {e}")))?;
        }
        fn_by_uidx[uidx] = Some(fn_idx);
        emitted += 1;
        if let Some(t) = t { t_decl += t.elapsed(); }
        }

        // 收段 2 线程：搬回表达式池，再拿它的根映射把已搬入的指令统一定位一遍。
        let t = if merge_timing { Some(Instant::now()) } else { None };
        let (expr_cb, expr_commits) = expr_handle
            .join()
            .map_err(|_| ErbccError::Io("段 2 归并线程异常退出（panic）".to_string()))?;
        cb.absorb_expr_pools(expr_cb);
        if let Some(t) = t { t_join += t.elapsed(); }
        for ec in &expr_commits {
            shard_expr_nodes_introduced += ec.nodes_introduced as u64;
            shard_expr_nodes_reused += ec.nodes_reused as u64;
            shard_expr_roots_introduced += ec.roots_introduced as u64;
            shard_expr_roots_reused += ec.roots_reused as u64;
        }
        let t = if merge_timing { Some(Instant::now()) } else { None };
        for (slot_idx, maps3, start, len) in &deferred {
            let ec = &expr_commits[*slot_idx];
            let maps = crate::shard_relocation::PoolMaps {
                string: &maps3.string,
                constant: &maps3.constant,
                statement: &maps3.statement,
                expr: &ec.root,
            };
            let insts = cb.code_range_mut(*start, *len);
            shard_pool_slots += crate::shard_relocation::relink_pool_slots(insts, &maps)
                .map_err(|e| {
                    ErbccError::Io(format!("unit {} 池归并: {e}", todo[*slot_idx].1.name))
                })? as u64;
        }
        if let Some(t) = t { t_relink += t.elapsed(); }
        if let Some(t) = loop_t { t_loop = t.elapsed(); }
        if merge_timing {
            eprintln!(
                "[emit-merge] loop={}ms prologue={}ms str+const={}ms stmt-str={}ms stmt-nodes={}ms stmts={}ms code={}ms decl={}ms join+absorb={}ms relink={}ms",
                t_loop.as_millis(),
                t_pre.as_millis(),
                t_str.as_millis(),
                t_arena.as_millis(),
                t_nodes.as_millis(),
                t_stmt.as_millis(),
                t_code.as_millis(),
                t_decl.as_millis(),
                t_join.as_millis(),
                t_relink.as_millis()
            );
        }
    }
    tm.lap("units-emit");

    // ---- 事件合成入口（`CorpusCompile.kt:1435-1466` + `ErbProgramCompiler.kt:561-586`）----
    // 事件键 = 11 名事件标签里在 units 中出现 ≥2 次的键，按首次出现序；成员按四桶
    // ONLY→PRI→NORMAL(!pri && !later)→LATER 拼接（桶内 uidx 升序，多旗标成员重复出现，
    // `Symbols.kt:457-473` / `:628-638`）。
    let mut event_order: Vec<String> = Vec::new();
    let mut event_count: HashMap<String, usize> = HashMap::new();
    for u in &units {
        if crate::symbols_native::is_event_label_name(&u.name) {
            let n = event_count.entry(u.name.clone()).or_insert(0);
            if *n == 0 {
                event_order.push(u.name.clone());
            }
            *n += 1;
        }
    }
    let mut event_entries = 0usize;
    // (函数表下标, 事件键)：meta 的 functions/files 要连同合成入口一起登记。
    let mut event_meta: Vec<(u32, String)> = Vec::new();
    for ev_key in &event_order {
        if event_count.get(ev_key).copied().unwrap_or(0) < 2 {
            continue;
        }
        let mut buckets: [Vec<usize>; 4] = std::array::from_fn(|_| Vec::new());
        for (uidx, u) in units.iter().enumerate() {
            if &u.name != ev_key {
                continue;
            }
            if u.is_only {
                buckets[0].push(uidx);
            }
            if u.is_pri {
                buckets[1].push(uidx);
            }
            if !u.is_pri && !u.is_later {
                buckets[2].push(uidx);
            }
            if u.is_later {
                buckets[3].push(uidx);
            }
        }
        let members: Vec<u32> = buckets
            .iter()
            .flatten()
            .filter_map(|uidx| fn_by_uidx[*uidx])
            .collect();
        family::emit_event_entry(&mut cb, &ops, ev_key, &members)
            .map_err(|e| ErbccError::Io(format!("事件入口 {ev_key}: {e}")))?;
        let ev_idx = cb.function_index(ev_key);
        if ev_idx >= 0 {
            event_meta.push((ev_idx as u32, ev_key.clone()));
        }
        event_entries += 1;
    }

    // ---- REF 形参位实参回填（`patchRefArgEvals`，`ErbProgramCompiler.kt:665-690`）----
    // 布局口径 = `DimSpecLayout.refParamNamesOf`：非事件裸键取**最后定义者**（胜者），
    // 事件成员键 `KEY#defIndex` 不参与裸名查询；胜者无任何 `#DIM` 时不清除前一条的定义
    // （`buildFuncDims` 的 `if (dims.isNotEmpty())` 口径）。
    let mut ref_names: HashMap<String, Vec<String>> = HashMap::new();
    for (uidx, u) in units.iter().enumerate() {
        if u.local_vars.is_empty() {
            continue;
        }
        let key = if crate::symbols_native::is_event_label_name(&u.name) {
            format!("{}#{}", u.name, uidx + 1)
        } else {
            u.name.clone()
        };
        if u.local_refs.is_empty() {
            ref_names.remove(&key);
        } else {
            ref_names.insert(key, u.local_refs.clone());
        }
    }
    let mut ref_targets: Vec<String> = ref_sites
        .iter()
        .map(|s| s.target.clone())
        .filter(|t| ref_names.contains_key(t))
        .collect();
    ref_targets.sort();
    ref_targets.dedup();
    let mut ref_param_names: HashMap<String, Vec<String>> = HashMap::new();
    for t in &ref_targets {
        let Some(&uidx) = last_seen.get(t.as_str()) else { continue };
        let u = &units[uidx];
        if crate::symbols_native::is_event_label_name(&u.name) || fn_by_uidx[uidx].is_none() {
            continue;
        }
        let names = all_param_names[uidx].clone();
        if !names.is_empty() {
            ref_param_names.insert(t.clone(), names);
        }
    }
    let ref_patched = family::patch_ref_arg_evals(&mut cb, &ref_sites, &ref_names, &ref_param_names)
        .map_err(|e| ErbccError::Io(format!("patchRefArgEvals: {e}")))?;
    tm.lap("ref-patch");

    // ---- 静态 `_CALL` 目标名 → 函数表下标回填 ----
    let mut unresolved = 0usize;
    for (pc, target) in &call_targets {
        let idx = cb.function_index(target);
        if idx >= 0 {
            cb.patch(*pc, 1, idx)
                .map_err(|e| ErbccError::Io(format!("patch call@{pc}: {e}")))?;
        } else {
            // 内建/运行期按名调用（_CALL_BY_NAME/_CALL_STR）不走静态 a；保留 a=0。
            unresolved += 1;
        }
    }

    let entry_function = family::default_entry_function(&units).unwrap_or(0);
    tm.lap("call-fixup");
    // ---- 严格档判决（Kotlin `--mode strict` 的等价物）----
    //
    // Kotlin 的 strict 档：任何切片解析失败都**拒落盘**（`Main.kt` 的 `--mode` 说明：
    // 「防编译器回归被吞」）。2026-12-09 实测：`--engine-profile v24_1824` 下 eratohoymaem
    // 有 6 个切片被门控挡下，旧行为仍 exit 0 并落了一份少 6 个函数的产物；Kotlin 同语料
    // 同档位是**拒落盘**。
    //
    // **只在显式给 `--engine-profile` 时生效**（硬约束 I7）：缺省档保持上游「跳过 + 覆盖率闸」
    // 的既有行为，退出码与产物与接线前逐字节一致。
    //
    // 诊断口子：`ERBCC_RS_ALLOW_SKIP=1` 临时放行（只为对拍/探针，不进产线）。
    if profile.is_some() && skipped > 0 {
        let allow = std::env::var("ERBCC_RS_ALLOW_SKIP").map(|v| v == "1").unwrap_or(false);
        if !allow {
            // 同上：发射期才暴露的跳过也先把报告落盘，再取退出码。
            if let Some(ctx) = &report_ctx {
                write_engine_report(ctx, &units, emitted)?;
            }
            return Err(strict_refusal(skipped, &skip_notes));
        }
        eprintln!("警告：ERBCC_RS_ALLOW_SKIP=1，{skipped} 个失败切片按跳过处理（产物不完整，勿用作出包）");
    }
    let program = cb
        .build(entry_function)
        .map_err(|e| ErbccError::Io(format!("CodeBuilder.build: {e}")))?;
    tm.lap("build");
    let erbc = std::sync::Arc::new(
        program
            .encode()
            .map_err(|e| ErbccError::Io(format!("program.encode: {e}")))?,
    );
    tm.lap("encode");
    let erbc_bytes = erbc.len();
    let art_dir = out_dir.join(crate::types::ERBC_DIR_NAME);
    std::fs::create_dir_all(&art_dir)
        .map_err(|e| ErbccError::Io(format!("建产物目录 {} 失败: {e}", art_dir.display())))?;
    let erbc_path = art_dir.join("program.erbc");
    let idx_path = art_dir.join("program.stmt.idx");
    let meta_path = art_dir.join("program.meta");
    // 403 MB 的 erbc 落盘**不依赖 sha**，`encode` 一收就能开始写 —— 把它提到并行块之前，
    // 于是整段写盘藏进「stmt.idx + sha + meta」那 3.2 s 里（实测写 0.8–6.6 s，最坏情况
    // 也只露出超出部分）。`Arc` 让 sha 线程与写线程共用同一份缓冲，不多占内存。
    let write_handle = {
        let (p, b) = (erbc_path.clone(), std::sync::Arc::clone(&erbc));
        std::thread::spawn(move || -> Result<(), String> {
            std::fs::write(&p, &b[..]).map_err(|e| format!("写 {} 失败: {e}", p.display()))
        })
    };
    // PERF-12/13 第 4 轮（2026-12-07）：**三路并行收尾**。
    //
    // 陈量测出来的三个大项互不依赖，却严格串行：
    //   · `stmt.idx` 从 `program` 派生（0.3 s）；
    //   · `erbc` / `stmt.idx` 的 sha256（403 MB + 8 MB，实测 ~2.2 s —— 这段以前被记在
    //     `write` 那 2.5 s 里当成磁盘时间，其实是 SHA-256 的吞吐只有 ~180 MB/s）；
    //   · `meta` 装配（2.9–3.0 s，只读 `program` + 串化三张表）。
    //
    // `meta` 唯一对 sha 的依赖是头部那一行 `program-sha256`，而 meta 是**同长**替换的
    // 文本 —— 于是先按占位串装配、拿到真 sha 后原地钉回 64 字节。这样临界路径从
    // 「sha + meta」变成 `max(sha, meta)`，实测省 2.0–2.2 s。
    //
    // 占位串必须是**纯字母数字**：meta 的字符串写侧会转义不可打印字符（控制字符会变
    // `\uXXXX`），于是控制字符占位串在产物里根本不以原样出现。用 64 个十六进制字母，
    // 等长替换不动偏移；命中数为 0 时 fail-closed 报错，绝不把占位串写进产物。
    const SHA_PLACEHOLDER: &str =
        "e782d1f60b3a4c9e8d5f0a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1d";
    let (mut meta, stmt_idx, erbc_sha, stmt_idx_sha) = std::thread::scope(|s| {
        let meta_h = s.spawn(|| {
            crate::meta_build::build(&crate::meta_build::MetaInputs {
                program: &program,
                units: &units,
                fn_by_uidx: &fn_by_uidx,
                sig_keys: &sig_keys,
                events: &event_meta,
                funcs: &funcs,
                macros: &macros.macros,
                erb_root: &erb_root,
                game_root: &game_root,
                repo_root,
                program_sha256: SHA_PLACEHOLDER,
            })
        });
        let idx_h = s.spawn(|| {
            let idx = crate::sidecars::stmt_idx_from_program(&program);
            let erbc_sha = crate::types::sha256_hex(&erbc[..]);
            let idx_sha = match &idx {
                Ok(b) => Some(crate::types::sha256_hex(b)),
                Err(_) => None,
            };
            (idx, erbc_sha, idx_sha)
        });
        let (idx, erbc_sha, idx_sha) = idx_h
            .join()
            .map_err(|_| ErbccError::Io("stmt.idx 线程异常退出（panic）".to_string()))?;
        let stmt_idx = idx.map_err(|e| ErbccError::Io(format!("stmt_idx: {e}")))?;
        let stmt_idx_sha = idx_sha.expect("stmt_idx 成功时 sha 必然已算");
        let meta = meta_h
            .join()
            .map_err(|_| ErbccError::Io("meta 装配线程异常退出（panic）".to_string()))?
            .map_err(|e| ErbccError::Io(format!("meta 装配: {e}")))?;
        Ok::<_, ErbccError>((meta, stmt_idx, erbc_sha, stmt_idx_sha))
    })?;
    let stmt_idx_sha = stmt_idx_sha;
    tm.lap("stmtidx+sha+meta");
    // 原地钉回真 sha（占位串 64 字节 ↔ sha 64 字节，等长替换不动任何偏移）。
    {
        let pat = SHA_PLACEHOLDER.as_bytes();
        let rep = erbc_sha.as_bytes();
        debug_assert_eq!(pat.len(), rep.len());
        let mut hits = 0usize;
        let mut i = 0usize;
        while i + pat.len() <= meta.len() {
            if &meta[i..i + pat.len()] == pat {
                meta[i..i + pat.len()].copy_from_slice(rep);
                hits += 1;
                i += pat.len();
            } else {
                i += 1;
            }
        }
        if hits == 0 {
            return Err(ErbccError::Io(
                "meta 的 program-sha256 占位串未命中（装配侧口径变了？）".to_string(),
            ));
        }
    }

    // ---- 落盘 meta / stmt.idx（小件，留在主线程；大的那份已经在写）----
    let meta_sha = crate::types::sha256_hex(&meta);
    let meta_bytes = meta.len();
    let idx_bytes = stmt_idx.len();
    std::fs::write(&meta_path, &meta)
        .map_err(|e| ErbccError::Io(format!("写 {} 失败: {e}", meta_path.display())))?;
    std::fs::write(&idx_path, &stmt_idx)
        .map_err(|e| ErbccError::Io(format!("写 {} 失败: {e}", idx_path.display())))?;
    tm.lap("meta");
    println!("program.meta: {meta_bytes} 字节 sha256 {meta_sha}");

    eprintln!(
        "rust-only 装配：unit 发射 {emitted} / 跳过 {skipped}；事件入口 {event_entries}；有形参函数 {with_params}；指令 {} 条；_CALL 站点 {}（未解析 {unresolved}）；REF 回填 {ref_patched}；entry={entry_function}",
        program.code.len(),
        call_targets.len()
    );
    eprintln!(
        "四池分片(W1-1b)：归并 unit {emitted}；串 引入 {} / 命中 {}｜常量 引入 {} / 命中 {}｜语句 追加 {shard_stmts}｜表达式节点 引入 {} / 命中 {} / 根 引入 {} / 命中 {}｜改写池槽 {shard_pool_slots} 处；全局 串 {} 项 / 常量 {} 项 / 语句 {} 条",
        shard_strings_introduced,
        shard_strings_reused,
        shard_consts_introduced,
        shard_consts_reused,
        shard_expr_nodes_introduced,
        shard_expr_nodes_reused,
        shard_expr_roots_introduced,
        shard_expr_roots_reused,
        program.strings.len(),
        program.constants.len(),
        program.stmts.as_ref().map_or(0, |p| p.stmts.len())
    );
    println!("program.erbc: {erbc_bytes} 字节 sha256 {erbc_sha}");
    println!("program.stmt.idx: {idx_bytes} 字节 sha256 {stmt_idx_sha}");

    // ---- manifest.txt（`ErbcArtifacts.write` 的清单段落，`ErbcArtifacts.kt:224-239`）----
    // 内容寻址的判据面：compiler-digest 只由 .kt 源码树决定（Rust 改动不参与），
    // source 行 = 语料静态表（`source_entries`），artifact 行 = 本目录实际落盘的文件
    // （erbc → meta → stmt.idx 固定序；meta 由元数据棒写出，缺席时如实不登记）。
    // 清单**最后**落：它是「这一版产物齐了」的提交记录。
    // 源清单先算：它只读语料树（~1.3 s），正好与写盘线程（403 MB）重叠。
    let sources = match report_sources.take() {
        Some(s) => s, // `--engine-report` 档：本段与报告共用同一份语料文件表（不重复走树）。
        None => crate::manifest::source_entries(&erb_root)?,
    };
    tm.lap("manifest-src");
    // 写盘线程收工（`container_version_of` 要回读落盘的容器头，故必须在此 join）。
    write_handle
        .join()
        .map_err(|_| ErbccError::Io("写盘线程异常退出（panic）".to_string()))?
        .map_err(ErbccError::Io)?;
    tm.lap("write");
    let version = crate::types::erbcc_version(repo_root)?;
    let container_version = crate::manifest::container_version_of(&erbc_path)?;
    let compiler = digest_handle
        .join()
        .map_err(|_| ErbccError::Io("compiler-digest 线程异常退出（panic）".to_string()))??;
    tm.lap("manifest-digest");
    let ledger = crate::native_plugins::load(repo_root)?;
    let mut artifacts = vec![crate::types::HashEntry {
        rel_path: format!("{}/program.erbc", crate::types::ERBC_DIR_NAME),
        bytes: erbc_bytes as u64,
        sha256: erbc_sha,
    }];
    if meta_path.is_file() {
        // 不重读盘：`meta` 就是刚写下去的那份字节（同一 `Vec`），摘要已由 `meta_sha` 给出。
        artifacts.push(crate::types::HashEntry {
            rel_path: format!("{}/{}", crate::types::ERBC_DIR_NAME, crate::manifest::META_FILE_NAME),
            bytes: meta_bytes as u64,
            sha256: meta_sha,
        });
    }
    artifacts.push(crate::types::HashEntry {
        rel_path: format!("{}/program.stmt.idx", crate::types::ERBC_DIR_NAME),
        bytes: idx_bytes as u64,
        sha256: stmt_idx_sha,
    });
    let stats = crate::manifest::ProgramStats {
        instructions: program.code.len() as u64,
        statements: program.stmts.as_ref().map_or(0, |p| p.stmts.len()) as u64,
        functions: program.functions.len() as u64,
        strings: program.strings.len() as u64,
        constants: program.constants.len() as u64,
        expressions: program.exprs.as_ref().map_or(0, |p| p.roots.len()) as u64,
        global_slots: program.global_slots as u64,
        entry_function: program.entry_function as u64,
        binary_skipped: 0,
        file_limit: None,
    };
    let extras = crate::manifest::ManifestExtras {
        degraded: Vec::new(),
        disabled_erb: Vec::new(),
        native_plugins: ledger.enabled_ids.clone(),
        const_overrides: ledger.const_overrides.clone(),
    };
    let build_mode = crate::manifest::ProgramStats::build_mode_of(Some(&stats), None);
    let manifest = crate::manifest::manifest_text(
        container_version,
        &version,
        &compiler.digest,
        compiler.file_count,
        build_mode,
        None,
        corpus_root,
        &sources,
        &artifacts,
        Some(&stats),
        &extras,
    )?;
    tm.lap("manifest-build");
    let manifest_path = art_dir.join("manifest.txt");
    crate::manifest::atomic_write(&manifest_path, manifest.as_bytes())?;
    println!(
        "manifest.txt: {} 字节 sha256 {}",
        manifest.len(),
        crate::types::sha256_hex(manifest.as_bytes())
    );
    tm.lap("manifest");
    // 收尾（成功路径）：报告最后落 —— 此时 `emitted` 与语料文件表都已是终值。
    if let Some(ctx) = &report_ctx {
        write_engine_report(ctx, &units, emitted)?;
    }
    tm.report();

    // PERF-12/13 极端优化（2026-12-07）：**跳过 9 GB 中间结构的析构**。
    //
    // 实测（03:47:55 写完备产物 → 03:48:06 进程退出）= 11.1 s，占全量墙钟 9.2%。
    // 这 11 s 全部花在 drop `Vec<Unit>` / `Program` / 四池 / 各种 `HashMap` 上，
    // 而进程马上退出、OS 会整段回收页表 —— 析构是纯浪费。
    // 只保证两条流已 flush（`process::exit` 不跑 Rust 的 stdio 析构）。
    // **进程内档**（`exit_on_success=false`，集成测试用）：照常析构并返回 —— 旧实现用
    // `cfg!(test)` 判定，但集成测试链接的是**非 test 档的库**，判据恒假 ⇒ 对拍测试被
    // 成功路径的 `exit(0)` 当场带走，比较段一行都跑不到（GATE-BASELINE-1 真因，2026-12-08）。
    if exit_on_success {
        use std::io::Write as _;
        let _ = std::io::stdout().flush();
        let _ = std::io::stderr().flush();
        std::process::exit(EXIT_OK);
    }

    Ok(EXIT_OK)
}

/// 一次性预计算全部 unit 的形参名：按 `u.file` 分组，**每文件只读一次、只切一次行**。
///
/// 旧实现（[`extract_param_names`]，已删）在主循环里对每个 unit 回源读整文件 + `split_lines`
/// 整文件切行；122,289 unit / 4,300 文件 ⇒ 同一文件被读切约 28 次。口径不变：仍走
/// 「按逻辑行号取行（含 BOM 剥离）→ ±10 行窗口回退 → `parse_label_param_names`」，
/// 只把「读盘 + 切行」从 per-unit 降到 per-file。
/// 记一条「切片被跳过」：上屏 + 收进严格档的失败清单。
///
/// 单独成函数是为了让两个跳过点（probe 失败 / 正式发射失败）用同一份留痕形状 ——
/// 严格档收尾时要把它们原样逐条打出来给用户看，两处文案分叉就等于有两套失败口径。
fn report_skip(notes: &mut Vec<String>, skipped: &mut usize, name: &str, file: &str, err: &str) {
    eprintln!("skip unit {name} ({file}): {err}");
    notes.push(format!("{file} · {name}: {err}"));
    *skipped += 1;
}

/// 严格档拒落盘的**唯一文案**（前置判决与收尾判决共用，避免两套失败口径）。
///
/// 锚：Kotlin `--mode strict` 的同判决是「有切片解析不了 ⇒ 整包拒落盘」，
/// `ERBCC_RS_ALLOW_SKIP=1` 只为对拍/探针放行。
fn strict_refusal(failed: usize, notes: &[String]) -> ErbccError {
    ErbccError::Io(format!(
        "严格档拒落盘：{failed} 个切片解析失败（Kotlin strict 同判决，不落任何产物）。逐条 ↓\n{}\n\
         （仅为对拍/探针可设 ERBCC_RS_ALLOW_SKIP=1 临时放行）",
        notes.join("\n")
    ))
}

/// 解析失败的 strict 前置判决（**先于**上游的 [`fail_closed_on_uncovered`]）。
///
/// 归并冲突面（上游 × 本仓）：
///
/// - 上游 PERF 波在 `collect_jobs` 之后立刻拦「未接族语句」（`u.unsupported > 0`）；
/// - `family::note_parse_failure` 为了让覆盖率读数口径不变，**也**把解析失败
///   计进 `u.unsupported`（`classes` 里记 `解析失败/-`）。
///
/// 两条叠起来的效果：`--engine-profile` 挡下的行被上游那道闸报成「覆盖率缺口分布」，
/// 用户拿到的是聚合条数，看不到真正要修的那几行（eratohoymaem v24 档实测：应报 3 行
/// `IMAGE.ERB:262/287`、`TITLE.ERB:185`，实际被吞进 29 条的分布里）。
///
/// 裁决：解析失败更硬（Kotlin strict 的判据就是它），失败面必须精确到 `文件:行号`，
/// 故提前到覆盖率闸之前；退出码与「不落产物」不变，覆盖率闸仍是第二道。收尾处
/// `skipped > 0` 的判决保留，负责 emit 期才暴露的跳过（probe / 正式发射失败）。
fn strict_parse_fail_precheck(units: &[family::Unit]) -> Result<(), ErbccError> {
    let mut notes: Vec<String> = Vec::new();
    let mut failed = 0usize;
    for u in units {
        if let Some((line_no, msg)) = u.parse_fails.first() {
            report_skip(
                &mut notes,
                &mut failed,
                &u.name,
                &u.file,
                &format!(
                    "解析失败 {} 条，首条 {}:{}: {msg}",
                    u.parse_fails.len(),
                    u.file,
                    line_no + 1
                ),
            );
        }
    }
    if failed == 0 {
        return Ok(());
    }
    if std::env::var("ERBCC_RS_ALLOW_SKIP").map(|v| v == "1").unwrap_or(false) {
        eprintln!("警告：ERBCC_RS_ALLOW_SKIP=1，{failed} 个解析失败切片按跳过处理（产物不完整，勿用作出包）");
        return Ok(());
    }
    Err(strict_refusal(failed, &notes))
}

/// `--engine-report` 的落盘上下文（一次编译只建一份；数据面见 [`crate::engine_report`]）。
struct ReportCtx {
    path: PathBuf,
    /// Kotlin `root` 的口径（绝对化 + 归一的语料路径原文，报告 `corpus` 字段）。
    corpus_root: String,
    profile: &'static crate::engine_profile::Profile,
    /// 语料文件数（= Kotlin `listCorpusFiles` 口径；与清单 `source-files` 同一份）。
    files: usize,
    /// 相对路径 → 装载序下标（命令缺口行按它排序，复刻 Kotlin 的「文件序 × 行号」）。
    file_rank: std::collections::HashMap<String, usize>,
}

/// 装配并落盘 `--engine-report`，然后打一行 Kotlin 同形的回执。
///
/// 调用点只能有一次（收集层是 `take` 语义，drain 之后第二次就空了）：收尾的成功路径与
/// 三个失败早退点各自互斥。顺序照 `Main.kt:644-688`：**先写报告、后取退出码**
/// （strict 拒落盘时报告也要完整落盘已收集的命中）。
fn write_engine_report(ctx: &ReportCtx, units: &[family::Unit], compiled: usize) -> Result<(), ErbccError> {
    let mut failures: Vec<crate::engine_report::FailureRow> = Vec::new();
    let mut parse_failures = 0usize;
    for u in units {
        for (line0, msg) in &u.parse_fails {
            parse_failures += 1;
            failures.push(crate::engine_report::FailureRow {
                message: msg.clone(),
                file: u.file.clone(),
                line: *line0 as i64 + 1,
                // Kotlin `FailLineSource.PARSE_EXCEPTION` 的正文（本腿的失败都源自语句/表达式
                // 解析抛错，同一个标注）。
                line_source: "解析异常.line(0基)",
            });
        }
    }
    let unknown_commands = crate::engine_report::take_commands(&ctx.file_rank);
    // Kotlin `CorpusCompile.kt:1268-1270`：函数面缺口先按「语料自己定义过的名字」过滤，
    // 否则 `@ROUND(...)` 一类用户函数会被当成被裁内建误报（假缺口）。定义面取本次编译的
    // unit 名（每个 unit = 一个 `@标签` 定义），大写归一后与 `note_gated_function` 的键同口径。
    let user_defs: std::collections::BTreeSet<String> = units
        .iter()
        .map(|u| crate::java_unicode_upper::uppercase_str(&u.name))
        .collect();
    let unknown_functions =
        crate::engine_report::drop_user_defined(crate::engine_report::take_functions(), &user_defs);
    let report = crate::engine_report::build(crate::engine_report::Inputs {
        profile_id: &ctx.profile.target.profile_id,
        engine: &ctx.profile.target.engine,
        version: &ctx.profile.target.version,
        corpus_root: &ctx.corpus_root,
        files: ctx.files,
        compiled,
        parse_failures,
        unknown_commands,
        unknown_functions,
        failures,
    })
    .map_err(ErbccError::Io)?;
    report.write_json(&ctx.path).map_err(ErbccError::Io)?;
    eprintln!(
        "[engine-profile] 报告已写出: {}（unknownCommands {} 条 / unknownFunctions {} 条 / unsupported {} 条 / nativeFunctions {} 条）",
        crate::types::kotlin_path_string(&crate::types::absolutize(&ctx.path)),
        report.unknown_commands.len(),
        report.unknown_functions.len(),
        report.unsupported.len(),
        report.native_functions.len(),
    );
    Ok(())
}

fn fail_closed_on_uncovered(units: &[family::Unit]) -> Result<(), ErbccError> {
    // 开发/对拍逃生门：`compile_parity` 的 13 份金标语料**故意**含本版尚未纳族的语句
    // （FUNC…ENDFUNC 块、RETURNFORM 等），它们正是闸要比对的对象。正式链（gradle / 出包）
    // 绝不设这个变量 ⇒ 静默丢语句仍然拦人。
    if std::env::var("ERBCC_ALLOW_UNCOVERED").map(|v| v == "1").unwrap_or(false) {
        return Ok(());
    }
    let uncovered: Vec<&family::Unit> = units
        .iter()
        .filter(|u| u.unsupported > 0 || u.form_skips > 0)
        .collect();
    if uncovered.is_empty() {
        return Ok(());
    }
    let unsupported: usize = uncovered.iter().map(|u| u.unsupported).sum();
    let skipped: usize = uncovered.iter().map(|u| u.form_skips).sum();
    let mut classes: std::collections::BTreeMap<&str, usize> = std::collections::BTreeMap::new();
    for u in &uncovered {
        for (k, v) in &u.classes {
            *classes.entry(k.as_str()).or_insert(0) += v;
        }
    }
    let dist = classes
        .iter()
        .map(|(k, v)| format!("{k}={v}"))
        .collect::<Vec<_>>()
        .join(", ");
    let mut samples = String::new();
    for u in uncovered.iter().take(5) {
        let first = u
            .stmts
            .iter()
            .find(|s| s.body.is_none())
            .map(|s| format!("行 {}：{}", s.line, s.raw.trim()))
            .or_else(|| u.stmts.first().map(|s| format!("行 {}：{}", s.line, s.raw.trim())))
            .unwrap_or_default();
        samples.push_str(&format!("\n  - {} ({}): {first}", u.name, u.file));
    }
    Err(ErbccError::Io(format!(
        "fail-closed：语料含 {unsupported} 条未支持语句 / {skipped} 条未测量参数形态，\
         涉及 {} 个 unit，拒绝出包（静默丢语句 = 产物与语义不符的残包）。\n\
         语句类分布：{dist}\
         \n样例：{samples}",
        uncovered.len()
    )))
}

fn precompute_param_names(
    erb_root: &Path, units: &[Unit]) -> Vec<Vec<String>> {
    let mut by_file: HashMap<&str, Vec<usize>> = HashMap::new();
    for (i, u) in units.iter().enumerate() {
        by_file.entry(u.file.as_str()).or_default().push(i);
    }
    // 按文件并行（每个文件独立读 + 切行，结果按下标回填，与文件处理顺序无关）。
    let groups: Vec<(&str, Vec<usize>)> = by_file.into_iter().collect();
    let per_file = crate::pipeline::map_preserving_order(
        &groups,
        crate::pipeline::default_jobs(),
        |_| (),
        |_i, (file, idxs)| -> Result<Vec<(usize, Vec<String>)>, String> {
            let mut local: Vec<(usize, Vec<String>)> = Vec::with_capacity(idxs.len());
            let path = erb_root.join(*file);
            let Ok(bytes) = crate::corpus_cache::read_cow(&path) else {
                return Ok(local);
            };
            let text = if let Ok(s) = std::str::from_utf8(&bytes) {
                s.to_string()
            } else if let Some(s) = crate::ms932::decode(&bytes) {
                s
            } else {
                String::from_utf8_lossy(&bytes).into_owned()
            };
            // PERF-12/13 第 2 轮：只记**行区间**，不把整文件切成 `Vec<String>`。
            // 旧版每文件 `split_lines` 为全量 3.2M 行各分配一个 `String`（193 MB 语料
            // 逐行拷贝），而这里每个文件平均只用 28 行 —— 实测 2.1 s 里几乎全是这次
            // 无用分配。`split_line_spans` 只记 `(start,end)`，取用时零拷贝切片。
            let spans = split_line_spans(&text);
            for &i in idxs {
                let u = &units[i];
                let names = match find_label_line_at(&text, &spans, u) {
                    Some(label) => {
                        let names = parse_label_param_names(label);
                        if names.is_empty() && u.arity > 0 {
                            eprintln!(
                                "param-names: parsed empty for {} line {} in {}: {:?}",
                                u.name, u.line, u.file, label
                            );
                        }
                        names
                    }
                    None => {
                        // 诊断：有参函数才值得占屏（无参函数本就是空表）。
                        if u.arity > 0 {
                            eprintln!(
                                "param-names: label not found for {} line {} in {}",
                                u.name, u.line, u.file
                            );
                        }
                        Vec::new()
                    }
                };
                local.push((i, names));
            }
            Ok(local)
        },
    )
    .unwrap_or_default();
    let mut out: Vec<Vec<String>> = vec![Vec::new(); units.len()];
    for part in per_file {
        for (i, names) in part {
            out[i] = names;
        }
    }
    out
}

/// 逻辑行的字节区间表（零拷贝版 `logical::split_lines`）。
///
/// 换行口径与 [`crate::logical::split_lines`] 逐字节一致：`\r`（可跟一个 `\n`）或 `\n`
/// 断行，尾段无换行时也算一行。只是**不拷字符串**，只记 `(start, end)`。
fn split_line_spans(text: &str) -> Vec<(usize, usize)> {
    let bytes = text.as_bytes();
    let mut spans: Vec<(usize, usize)> = Vec::new();
    let mut start = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        match bytes[i] {
            b'\r' => {
                spans.push((start, i));
                i += if i + 1 < bytes.len() && bytes[i + 1] == b'\n' { 2 } else { 1 };
                start = i;
            }
            b'\n' => {
                spans.push((start, i));
                i += 1;
                start = i;
            }
            _ => i += 1,
        }
    }
    if start < bytes.len() {
        spans.push((start, bytes.len()));
    }
    spans
}

fn find_label_line_at<'a>(text: &'a str, spans: &[(usize, usize)], u: &Unit) -> Option<&'a str> {
    // 与加载器**同一套逻辑行切分**（`logical::split_lines` 复刻 .NET ReadAllLines：
    // 裸 `\r` 也算换行）。`\r\r\n` 行尾的文件里 `u.line` 是逻辑行号，按 `split('\n')`
    // 会错位 —— `M_KOJO_K16_5_身体玩具.ERB` 实证：真实 153 行 / u.line 298。
    let idx = (u.line as usize).saturating_sub(1);
    let matches = |l: &str| -> bool {
        // 首行 BOM（`\u{FEFF}@GET_SUCCESS_RATE(...)`）必须剥掉，否则 `@` 前缀判定失败、
        // 该函数的形参名整段漏写（段 8 首差即此类）。
        let t = l.trim_start_matches('\u{feff}');
        let t = t.trim_start();
        let Some(rest) = t.strip_prefix('@') else {
            return false;
        };
        let name: String = rest.chars().take_while(|c| !is_label_sep(*c)).collect();
        name.eq_ignore_ascii_case(&u.name)
    };
    let line = |j: usize| spans.get(j).map(|&(s, e)| &text[s..e]);
    if let Some(l) = line(idx) {
        if matches(l) {
            return Some(l);
        }
    }
    let lo = idx.saturating_sub(10);
    let hi = (idx + 10).min(spans.len());
    for j in lo..hi {
        if let Some(l) = line(j) {
            if matches(l) {
                return Some(l);
            }
        }
    }
    None
}

fn is_label_sep(c: char) -> bool {
    matches!(c, '(' | ',' | ')' | '=' | '[' | ']' | ' ' | '\t' | '\r' | '\n')
}

pub(crate) fn parse_label_param_names(label: &str) -> Vec<String> {
    let t = label.trim();
    let rest = t.strip_prefix('@').unwrap_or(t);
    // 跳过函数名 token，定位其后的形参正文起点。
    let mut name_len = 0usize;
    for c in rest.chars() {
        if is_label_sep(c) {
            break;
        }
        name_len += c.len_utf8();
    }
    let after = &rest[name_len..];
    let trimmed = after.trim_start();
    let body: Option<String> = if let Some(r) = trimmed.strip_prefix('(') {
        Some(balanced_inner(r, '(', ')'))
    } else if let Some(r) = trimmed.strip_prefix(',') {
        Some(r.to_string())
    } else {
        None
    };
    let Some(body) = body else {
        return Vec::new();
    };
    split_top_level_commas(&body)
        .into_iter()
        .map(|seg| param_name_token(&seg))
        .filter(|s| !s.is_empty())
        .collect()
}

/// 取括号内正文（引号/嵌套括号感知）；无匹配右括号时返回整段（对齐 family `param_body`）。
fn balanced_inner(s: &str, open: char, close: char) -> String {
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    let chars: Vec<char> = s.chars().collect();
    for (i, &c) in chars.iter().enumerate() {
        if let Some(q) = quote {
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => quote = Some(c),
            '(' | '[' | '{' => depth += 1,
            ')' | ']' | '}' => {
                if depth == 0 {
                    return chars[..i].iter().collect();
                }
                depth -= 1;
            }
            _ => {}
        }
        prev = c;
    }
    let _ = open;
    let _ = close;
    s.to_string()
}

/// 顶层逗号切片（跳过引号与括号/中括号/花括号内）。
fn split_top_level_commas(body: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for c in body.chars() {
        if let Some(q) = quote {
            cur.push(c);
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => {
                quote = Some(c);
                cur.push(c);
            }
            '(' | '[' | '{' => {
                depth += 1;
                cur.push(c);
            }
            ')' | ']' | '}' => {
                depth -= 1;
                cur.push(c);
            }
            ',' if depth == 0 => out.push(std::mem::take(&mut cur)),
            _ => cur.push(c),
        }
        prev = c;
    }
    if !cur.trim().is_empty() {
        out.push(cur);
    }
    out
}

/// 形参下标折成**规范十进制**（Kotlin `constSubscripts` 口径：`0x10` → `16`、`(1)`/`+1` → `1`）。
///
/// 只认「装载期能定值」的形态；折不出的（`C_INDEX` 一类 `#DIM CONST` 名、任意表达式）返回
/// `None`，由调用方按原文保留 —— 不发明值（Kotlin 侧对非字面量是 `ArgSubscriptOnlyConst`，
/// 语料 0 例，见 `LineParserParamSubscriptTest.kt` 的拒绝用例）。
fn fold_subscript(raw: &str) -> Option<i64> {
    let t = raw.trim();
    // `(1)` / `+1` / `-1`：括号与一元符号在装载期都能折（`constSubscripts` 折一元 `-`/`+`）。
    let t = t.trim_start_matches('(').trim_end_matches(')').trim();
    let t = t.strip_prefix('+').unwrap_or(t);
    if let Some(rest) = t.strip_prefix("0x").or_else(|| t.strip_prefix("0X")) {
        return i64::from_str_radix(rest, 16).ok();
    }
    t.parse::<i64>().ok()
}
/// 反复剥掉「完整包住本段」的外层成对括号（Kotlin `LineParser.outerParenWrapped` 的循环口径）。
///
/// 判据 = Kotlin `LineParser.extractLabelParamRefs`（`LineParser.kt:895-903`）：参考树把形参项
/// **整体当表达式**归约后再 `Restructure` 判定 `is VariableTerm`（em `ErbLoader.cs:591-618`；
/// 同形 v24 `:533-560` / snake `:664-691` / cs `:714-726`），而表达式层的括号**不产生节点**
/// ⇒ `@F, (ARG:0)` 与 `@F(ARG:0)` 等价、`@F, ((OUT:1))` 也与 `@F(OUT:1)` 等价（Kotlin 侧
/// `LineParserParamSubscriptTest.kt:181` 钉住 `@F, ((OUT:1))` → `paramRefs = [OUT:1]`）。
///
/// 只剥「首 `(` 的配对右括号正好是本段末尾」的形态（不是单一项就原样交回，fail-closed）。
fn strip_outer_parens(mut s: &str) -> &str {
    loop {
        let t = s.trim();
        if !t.starts_with('(') {
            return t;
        }
        let mut depth = 0i32;
        let mut quote: Option<char> = None;
        let mut prev = '\0';
        let mut close_at: Option<usize> = None;
        for (i, c) in t.char_indices() {
            if let Some(q) = quote {
                if c == q && prev != '\\' {
                    quote = None;
                }
                prev = c;
                continue;
            }
            match c {
                '"' | '\'' => quote = Some(c),
                '(' => depth += 1,
                ')' => {
                    depth -= 1;
                    if depth == 0 {
                        close_at = Some(i);
                        break;
                    }
                }
                _ => {}
            }
            prev = c;
        }
        match close_at {
            Some(i) if t[i + 1..].trim().is_empty() => s = &t[1..i],
            _ => return t,
        }
    }
}

/// 单个形参段 → 形参名：取第一个 `=`（默认值）之前的变量项，**保留 `:n` 下标**并折成
/// 规范十进制（Kotlin `LineParser.extractLabelParamRefs` → `FuncLabelStmt.paramRefs`
/// → `FuncSig.paramNames`，段 8 落盘的就是它；`LineParser:793` 的 `paramNames` 才剥下标）。
fn param_name_token(seg: &str) -> String {
    // 逗号式标签里的 **REF 形参**写作 `@F, (ARG:0)`：括号是 REF 标记，名字仍是 `ARG:0`
    // （Kotlin `extractLabelParamRefs` 取 identifier token + `:n` 下标；括号由 `isRef` 位表达）。
    // 判例 eraMaouEx `侵略/GROUP_BATTLE.ERB:4` 的 `@GROUP_BATTLE, (ARG:0)`：此前 `(` 是词法
    // 终止符 ⇒ 名字整段为空 ⇒ 段 8 漏一位形参、`function` 行的 argInt/argStr 也少一。
    let seg = strip_outer_parens(seg);
    // `;` 起行内注释：形参名/下标不可能含它（Kotlin 在词法层就此截断整行）。
    // 判例（eratohoymaem staging 2 个函数）：`@X,ARG,ARG:1;注释` 本侧曾把注释文本并进下标
    // 解析成 `ARG:1;エピソード表示`，Kotlin 是 `ARG:1`（段 8 PARAM_NAMES −31 B）。
    let seg = seg.split_once(';').map(|(a, _)| a).unwrap_or(seg);
    let before_eq = seg.split_once('=').map(|(n, _)| n).unwrap_or(seg);
    let t = before_eq.trim();
    // 形参名 token = 词法器**同一张终止符表**（见 `lexer.rs` 的 `is_identifier_terminator`）。
    // 不能按「字母数字/下划线」截断：`@K23_AUTOSEX(…,Ｖ／Ａ,…)` 的名字含全角斜杠，
    // 按字母数字截会得到 `Ｖ`（段 8 实证 str[1845]）。`$` 是词法终止符（STR 尾标），
    // 保留在名字之外 —— 与 Kotlin `paramRefs`（identifier token 原文 + `:n` 下标）同口径。
    let name_end = t
        .char_indices()
        .find(|(_, c)| crate::lexer::is_identifier_terminator(*c))
        .map(|(i, _)| i)
        .unwrap_or(t.len());
    let name = &t[..name_end];
    if name.is_empty() {
        return String::new();
    }
    let rest = t[name_end..].trim_start();
    let Some(subs) = rest.strip_prefix(':') else {
        return name.to_string();
    };
    let mut out = String::from(name);
    for part in subs.split(':') {
        let p = part.trim();
        match fold_subscript(p) {
            Some(v) => out.push_str(&format!(":{v}")),
            None => {
                out.push(':');
                out.push_str(p);
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::parse_label_param_names;

    /// 逗号式 **REF 括号形参**：@F, (ARG:0) 与 @F(ARG:0) 同解 —— 段 8 收的是剥掉外层括号后的
    /// 变量项原文（含 :n 下标），**不带括号**。
    ///
    /// 判据链：Kotlin LineParser.extractLabelParamRefs（LineParser.kt:895-903，形参项整体
    /// 当表达式归约后 Restructure 判 is VariableTerm，表达式层括号不产生节点）→
    /// FuncLabelStmt.paramRefs → CorpusCompile.compileOne(…, s.paramRefs) →
    /// FuncSig(paramNames = paramRefs) → ErbcWriter 段 8（ErbcWriter.kt:551-556）。
    /// 参考树 em ErbLoader.cs:591-618 / v24 :533-560 / snake :664-691 / cs :714-726。
    ///
    /// 判例 eraMaouEx 侵略/GROUP_BATTLE.ERB:4：漏掉这一段会同时打成三处（function 行
    /// 0 0 vs 0 1、signature SIG1|ret:U vs SIG1|I,-,R,1|ret:U、ref 位丢失）。
    #[test]
    fn label_param_names_comma_ref_paren_is_unwrapped() {
        assert_eq!(parse_label_param_names("@GROUP_BATTLE, (ARG:0)"), vec!["ARG:0"]);
        assert_eq!(parse_label_param_names("@GROUP_BATTLE, (ARG:0)"), parse_label_param_names("@GROUP_BATTLE(ARG:0)"));
    }

    /// 外层括号**可重复剥**（Kotlin outerParenWrapped 的 while 循环，
    /// LineParserParamSubscriptTest.kt:181 钉住 @F, ((OUT:1)) → [OUT:1]）。
    #[test]
    fn label_param_names_strips_repeated_outer_parens() {
        assert_eq!(parse_label_param_names("@F, ((OUT:1))"), vec!["OUT:1"]);
        assert_eq!(parse_label_param_names("@F(((OUT:1)))"), vec!["OUT:1"]);
        // 不是「整段被一对括号包住」就不剥；`(A)+1` 不是单一变量项 ⇒ 本侧**静默丢位**
        // （Kotlin `extractLabelParamRefs` 会在 `head.firstOrNull() as? Token.Identifier`
        // 处抛 `ArgCanOnlyAssignableVar`，整条 @行 判解析失败）。
        // TODO(verify)：语料 0 例；要收口得先定「丢位 vs 判死」哪一侧迁就，属 fail-closed 面，
        // 不在本轮（2026-12-10）的字节对拍范围内。
        assert!(parse_label_param_names("@F, (A)+1").is_empty());
    }

    /// 括号形参常规形态 + 缺省值截断 + 下标折十进制（0x10 → 16）。
    ///
    /// `B$` 的 `$` **不在**名字里：两侧词法器的标识符终止集都含 `$`
    /// （Rust `lexer::is_identifier_terminator` / Kotlin `IDENT_TERMINATORS`，
    /// `LexicalAnalyzer.kt:39-40`、spec `LexicalAnalyzer.cs:28`）⇒ 名字就是 `B`。
    /// Kotlin 测试里出现的 `ARGS$` 是**手搓 `FuncSig`**（`ErbModuleCompilerTest.kt:59`）
    /// 而不是解析产物，不能拿来当段 8 的口径证据。语料四款 0 例 `$` 形参。
    #[test]
    fn label_param_names_classic_forms() {
        assert_eq!(parse_label_param_names("@F(A, B$)"), vec!["A", "B"]);
        assert_eq!(parse_label_param_names("@F(OUT:0x10)"), vec!["OUT:16"]);
        assert_eq!(parse_label_param_names("@PRINTLINE, ARGS, ARGS:1 = '-'"), vec!["ARGS", "ARGS:1"]);
        assert!(parse_label_param_names("@NOARGS").is_empty());
    }
}
