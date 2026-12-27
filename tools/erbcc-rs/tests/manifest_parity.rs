//! 闸 2：同一输入下 Rust `manifest_text` 与 Kotlin 落盘的 `manifest.txt` **逐字节相等**。
//!
//! 基准 = `erbc.v1/manifest.txt`（真 Kotlin 工具链产出，见 `digest_parity.rs` 头部命令）。
//! Rust 侧的入参**除了 Program 规模读数**都自己重算：
//!
//! | 入参 | Rust 侧怎么拿到 | Kotlin 侧来源 |
//! |---|---|---|
//! | `container_version` | 读磁盘 `program.erbc` 偏移 4 的 u16 小端 | `ErbcFormat.LATEST_VERSION`（`ErbcArtifacts.kt:252/254`）|
//! | `erbcc_version` | `types::erbcc_version` 读 `core-vm/.../Version.kt` | `Version.VERSION`（`ErbcArtifacts.kt:255`）|
//! | `compiler_digest` / `compiler_sources` | `digest::compiler_digest` 重算 | `ErbcCompilerDigest.compute`（`:198`）|
//! | `sources` | 遍历语料根重算相对路径/字节数/SHA-256 | `CorpusCompile.kt:775-785` |
//! | `artifacts` | 遍历产物目录重算（erbc → meta → stmt.idx 固定序） | `ErbcArtifacts.kt:188` 的 `listOfNotNull` |
//! | `corpus_root` | `types::absolutize`（**Windows 口径**，不引 `\\?\`） | `toAbsolutePath().normalize()`（`:265`）|
//! | `stats` 的八个读数 | 从基准清单回读 | 编译器产出（`CompileStats`），Rust 不移译语义 ⇒ 不重算 |
//!
//! `stats` 的八个读数本身归 kernel 路（JVM 编排）产出，本闸钉的是**行序、字段名、
//! 存在性规则与全部可重算字段**；把基准里的数值喂回来正是要把「格式化」与「数值来源」
//! 这两件事分开收口（数值面由 `rust-kernel` 的四件套 sha256 闸负责）。

use std::path::{Path, PathBuf};

use erbcc_rs::digest::{compiler_digest, sha256_file};

#[path = "digest_self_proof.rs"]
mod digest_self_proof;
use erbcc_rs::manifest::{
    container_version_of, extras_from_manifest, list_corpus_files, manifest_text, DegradedSlice,
    ManifestExtras, ProgramStats, MANIFEST_FORMAT,
};
use erbcc_rs::types::{absolutize, current_dir, find_repo_root, erbcc_version, HashEntry, ERBC_DIR_NAME};

fn data_dir() -> PathBuf {
    current_dir().join("tests/data/rust-manifest")
}

fn repo_root() -> PathBuf {
    find_repo_root(&current_dir()).expect("测试必须在仓库内运行（cwd 上溯可见 MARKER_REL）")
}

/// 基准清单里 `program <键> <值>` 八行 + `binary-skipped` + `build-mode` 的回读结果。
struct BaselineFields {
    instructions: u64,
    statements: u64,
    functions: u64,
    strings: u64,
    constants: u64,
    expressions: u64,
    global_slots: u64,
    entry_function: u64,
    binary_skipped: u64,
    build_mode: String,
    file_limit: Option<u64>,
    corpus_root: String,
    container_version: u16,
    erbcc: String,
    compiler_digest: String,
    compiler_sources: usize,
}

fn field(lines: &[&str], name: &str) -> Option<String> {
    lines
        .iter()
        .find_map(|l| l.strip_prefix(name).map(|r| r.trim().to_string()))
}

/// 回读基准清单的标量字段（这些值由编译器/kernel 路产出，本闸只把它们喂回去）。
fn read_baseline(manifest: &Path) -> BaselineFields {
    let text = std::fs::read_to_string(manifest)
        .unwrap_or_else(|e| panic!("读不到基准清单 {manifest:?}: {e}"));
    let lines: Vec<&str> = text.lines().collect();
    let num = |name: &str| -> u64 {
        field(&lines, name)
            .unwrap_or_else(|| panic!("基准清单缺 {name} 行: {manifest:?}"))
            .parse()
            .unwrap_or_else(|_| panic!("基准清单 {name} 不是整数"))
    };
    BaselineFields {
        instructions: num("program instructions "),
        statements: num("program statements "),
        functions: num("program functions "),
        strings: num("program strings "),
        constants: num("program constants "),
        expressions: num("program expressions "),
        global_slots: num("program global-slots "),
        entry_function: num("program entry-function "),
        binary_skipped: num("binary-skipped "),
        build_mode: field(&lines, "build-mode ").expect("基准清单缺 build-mode 行"),
        file_limit: field(&lines, "file-limit ").map(|v| v.parse().expect("file-limit 不是整数")),
        corpus_root: field(&lines, "corpus-root ").expect("基准清单缺 corpus-root 行"),
        container_version: num("container-version ") as u16,
        erbcc: field(&lines, "erbcc ").expect("基准清单缺 erbcc 行"),
        compiler_digest: field(&lines, "compiler-digest ").expect("基准缺 compiler-digest"),
        compiler_sources: field(&lines, "compiler-sources ")
            .expect("基准缺 compiler-sources")
            .parse()
            .expect("compiler-sources 不是整数"),
    }
}

/// 产物条目：`erbc.v1/program.erbc` → `program.meta` → `program.stmt.idx` 固定序
/// （Kotlin `ErbcArtifacts.kt:188` 的 `listOfNotNull(artifact, meta, stmtIdx)`；
/// 侧车在容器之后、清单不在表里 —— `:182-184` 的 CMP-74 口径）。
fn artifact_entries(artifact_dir: &Path) -> Vec<HashEntry> {
    let mut out = Vec::new();
    for name in ["program.erbc", "program.meta", "program.stmt.idx"] {
        let path = artifact_dir.join(name);
        if !path.is_file() {
            continue;
        }
        out.push(HashEntry {
            rel_path: format!("{ERBC_DIR_NAME}/{name}"),
            bytes: std::fs::metadata(&path).expect("产物可读").len(),
            sha256: sha256_file(&path).expect("产物摘要可算"),
        });
    }
    out
}

/// 组装 Rust 侧全部可重算入参，与基准清单逐字节比对。
fn compare_against_baseline(label: &str, out_dir: &Path, corpus_dir: &Path) {
    let manifest_path = out_dir.join(ERBC_DIR_NAME).join("manifest.txt");
    let baseline = std::fs::read(&manifest_path)
        .unwrap_or_else(|e| panic!("读不到基准清单 {manifest_path:?}: {e}"));
    let base = read_baseline(&manifest_path);

    // ---- 重算项 ----
    let container_version = container_version_of(&out_dir.join(ERBC_DIR_NAME).join("program.erbc"))
        .expect("容器版本必须从磁盘容器头读出来");
    assert_eq!(
        container_version, base.container_version,
        "{label}：容器头里的真实版本必须等于清单的 container-version/format-version\
         （规约 §8.7 禁止写死版本号）"
    );
    assert_eq!(
        base.container_version, 2,
        "{label}：本仓容器实测是 v2（ErbcFormat.LATEST_VERSION），清单却不是 —— 说明基准或读法坏了"
    );
    let version = erbcc_version(&repo_root()).expect("引擎版本必须从 Version.kt 读到");
    assert_eq!(version, base.erbcc, "{label}：erbcc 版本串与基准登记不符");
    let digest = compiler_digest(&repo_root()).expect("编译器指纹必须算得出来");
    let pinned = digest_self_proof::PinnedDigest {
        digest: base.compiler_digest.clone(),
        sources: base.compiler_sources,
    };
    digest_self_proof::assert_compiler_digest_matches(&pinned, &manifest_path, label);

    // 语料 source 条目：自己遍历 + 按相对路径排序（ErbcArtifacts.kt:187 的 sortedBy）
    let mut sources: Vec<HashEntry> = Vec::new();
    let corpus_abs = absolutize(corpus_dir);
    for path in list_corpus_files(&corpus_abs) {
        let rel = path
            .strip_prefix(&corpus_abs)
            .map(|r| r.to_string_lossy().replace('\\', "/"))
            .expect("语料文件必在语料根之下");
        sources.push(HashEntry {
            bytes: std::fs::metadata(&path).expect("源文件可读").len(),
            sha256: sha256_file(&path).expect("源文件摘要可算"),
            rel_path: rel,
        });
    }
    sources.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));

    let artifacts = artifact_entries(&out_dir.join(ERBC_DIR_NAME));

    // corpus-root 是唯一会暴露 Windows 路径口径差异的行 —— 先单独钉一次，
    // 再进整文本比对（整文本红了也要一眼看出是不是这一行的事）。
    // corpus-root 的**值**是本机绝对路径（由基准产出机与 worktree 决定），跨树/换盘必然不同，
    // 不能与基准硬比 —— 硬比会让「换个 worktree 跑」直接红，那不是编译器差异。
    // 要钉的是两件事：
    //   ① 两处指向**同一份语料**（判据 = 都以「仓内相对路径」结尾）；
    //   ② Rust `absolutize` 与 Kotlin `toAbsolutePath().normalize()` 同口径 —— Windows 侧
    //      可判据的形态是：绝对路径、反斜杠分隔、无 `\\?\` 前缀、无 `.` / `..` / 重复分隔符。
    // 整文本比对时把基准的这一行换成当前值（见下方 `want` 构造），使基准可跨 tree 复用。
    let local_corpus_root = corpus_abs.to_string_lossy().to_string();
    let rel_win = corpus_abs
        .strip_prefix(&repo_root())
        .expect("小语料必须在仓库内")
        .to_string_lossy()
        .replace('/', "\\");
    assert!(
        base.corpus_root.ends_with(&rel_win),
        "{label}：基准的 `corpus-root` 指向的不是同一份语料。\n\
         期望以（仓内相对路径）结尾: {rel_win}\n基准记录: {}\n\
         基准产出后语料搬过 ⇒ 重跑 compileCorpus 生成新基准\n",
        base.corpus_root
    );
    assert!(
        local_corpus_root.ends_with(&rel_win),
        "{label}：Rust `absolutize` 的结果没落在当前语料上: {local_corpus_root}"
    );
    assert!(
        std::path::Path::new(&local_corpus_root).is_absolute(),
        "{label}：`corpus-root` 必须是绝对路径（Kotlin `toAbsolutePath()`），实际: {local_corpus_root}"
    );
    assert!(
        !local_corpus_root.starts_with("\\\\?\\"),
        "{label}：`corpus-root` 不得带 `\\\\?\\` 扩展前缀（Kotlin `normalize()` 不产生它），实际: {local_corpus_root}"
    );
    assert!(
        !local_corpus_root.contains('/'),
        "{label}：`corpus-root` 必须是反斜杠分隔（Windows 口径），实际: {local_corpus_root}"
    );
    assert!(
        !local_corpus_root.contains("\\\\"),
        "{label}：`corpus-root` 不得含重复分隔符（归一未做），实际: {local_corpus_root}"
    );

    let stats = erbcc_rs::manifest::ProgramStats {
        instructions: base.instructions,
        statements: base.statements,
        functions: base.functions,
        strings: base.strings,
        constants: base.constants,
        expressions: base.expressions,
        global_slots: base.global_slots,
        entry_function: base.entry_function,
        binary_skipped: base.binary_skipped,
        file_limit: base.file_limit,
    };
    let want_raw = String::from_utf8(baseline.clone()).expect("基准清单必须是 UTF-8");
    // `corpus-root` 行的**值**换成当前树的值再整文本比对：它的值机器/树相关（见上方口径断言），
    // 而它在清单里的**存在、位置与行形状**仍参与逐字节比对 —— 替换只改这一行的路径值。
    // 基准里必须恰好有这一行（缺了说明基准形状坏了，不能静默放过）。
    let want = {
        let mut out = String::with_capacity(want_raw.len());
        let mut replaced = 0usize;
        for line in want_raw.split_inclusive('\n') {
            if line.starts_with("corpus-root ") {
                replaced += 1;
                out.push_str("corpus-root ");
                out.push_str(&local_corpus_root);
                if line.ends_with('\n') {
                    out.push('\n');
                }
            } else {
                out.push_str(line);
            }
        }
        assert_eq!(replaced, 1, "{label}：基准清单里 `corpus-root` 行应恰好一条，实际 {replaced} 条");
        out
    };
    // 尾部四段（degraded-slices / disabled-erb / native-plugins / const-overrides，`ErbcArtifacts.kt:336-367`）
    // 从基准清单自己回读：Kotlin 已按固定序写好，回读后再由 `manifest_text` 排一遍是幂等的。
    // 全量基准若带 `disabled-erb` 段（171 B 缺口的正是那四行），本闸就真比到那 N 行。
    let extras = extras_from_manifest(&want)
        .expect("基准清单的尾部四段必须能被解析（形状 = ErbcArtifacts.kt:336-367）");
    let got = manifest_text(
        container_version,
        &version,
        &digest.digest,
        digest.file_count,
        &base.build_mode,
        base.file_limit,
        &local_corpus_root,
        &sources,
        &artifacts,
        Some(&stats),
        &extras,
    )
    .expect("manifest_text 不该失败");
    if got != want {
        let g: Vec<&str> = got.lines().collect();
        let w: Vec<&str> = want.lines().collect();
        let mut report = format!("{label}：Rust manifest_text 与 Kotlin 落盘清单不逐字节相等\n");
        for i in 0..std::cmp::max(g.len(), w.len()) {
            let (a, b) = (g.get(i).copied().unwrap_or("<无此行>"), w.get(i).copied().unwrap_or("<无此行>"));
            if a != b {
                report.push_str(&format!("第 {} 行差\n  期望（Kotlin）: {b}\n  实际（Rust）  : {a}\n", i + 1));
            }
        }
        panic!("{report}");
    }
    // 逐字节相等已经成立，这两条只是把读数写进输出（交付要报字节数/行数）
    eprintln!(
        "{label}：manifest 逐字节相等，{} 字节 / {} 行（source {} 条、artifact {} 条）",
        want.len(),
        want.lines().count(),
        sources.len(),
        artifacts.len()
    );
}

/// 主闸：小语料档（入库基准）逐字节相等。
#[test]
fn rust_manifest_text_is_byte_identical_to_kotlin_small_corpus() {
    let data = data_dir();
    compare_against_baseline("小语料档", &data.clone(), &data.join("corpus"));
}

/// 第二读数：全量语料档（3,971 条 source / 658 KB 清单；基准不入库，缺档时打印跳过）。
#[test]
fn rust_manifest_text_is_byte_identical_to_kotlin_full_corpus() {
    let dir = std::env::var("ERBCC_RS_FULL_BASELINE")
        .map(PathBuf::from)
        .unwrap_or_else(|_| current_dir().join("build/baseline/full"));
    if !dir.join(ERBC_DIR_NAME).join("manifest.txt").is_file() {
        eprintln!(
            "SKIP(第二读数)：没有全量基准 {:?}\n生成：./gradlew --configure-on-demand \
             :tools:erbcc:compileCorpus -Pcorpus=\"$KOTERA_CORPUS\" -Pout=tools/erbcc-rs/build/baseline/full",
            dir.join(ERBC_DIR_NAME).join("manifest.txt")
        );
        return;
    }
    // 全量档的语料根 = 基准清单里登记的 corpus-root（共享盘上的游戏 ERB 目录）
    let manifest = dir.join(ERBC_DIR_NAME).join("manifest.txt");
    let corpus_root = read_baseline(&manifest).corpus_root;
    let corpus = PathBuf::from(&corpus_root);
    if !corpus.is_dir() {
        eprintln!(
            "SKIP(第二读数)：基准登记的语料根不存在：{corpus_root}（换机/换盘时预期）"
        );
        return;
    }
    compare_against_baseline("全量档", &dir, &corpus);
}

// ======================================================================
// 行序与存在性规则（ErbcArtifacts.kt:241-290 的判据，不依赖基准数值）
// ======================================================================

/// 行序：`erbcc` 之后紧跟两行指纹；`build-mode`/`corpus-root`/`source-files` 的位置固定。
#[test]
fn row_order_matches_kotlin_line_by_line() {
    let text = manifest_text(
        2,
        "9.9.9-TEST",
        &"a".repeat(64),
        7,
        "full",
        None,
        "C:/fake/corpus",
        &[HashEntry {
            rel_path: "a.ERB".into(),
            bytes: 3,
            sha256: "b".repeat(64),
        }],
        &[HashEntry {
            rel_path: "erbc.v1/program.erbc".into(),
            bytes: 4,
            sha256: "c".repeat(64),
        }],
        None,
        &Default::default(),
    )
    .unwrap();
    let rows: Vec<&str> = text.lines().collect();
    // 无 stats ⇒ 既没有 binary-skipped 也没有 program 行（build-mode 由调用方给 unknown 才是 Kotlin 口径，
    // 这里只钉「stats 缺失时这两类行必须不出现」）
    assert!(
        !rows.iter().any(|l| l.starts_with("binary-skipped")),
        "stats 缺失不得写 binary-skipped（ErbcArtifacts.kt:269）：{rows:?}"
    );
    assert!(
        !rows.iter().any(|l| l.starts_with("program ")),
        "stats 缺失不得写 program 行（ErbcArtifacts.kt:279-288）：{rows:?}"
    );
    assert!(
        !rows.iter().any(|l| l.starts_with("file-limit")),
        "无 file-limit 不得写该行（ErbcArtifacts.kt:264）：{rows:?}"
    );
    let idx = |p: &str| {
        rows.iter()
            .position(|l| l.starts_with(p))
            .unwrap_or_else(|| panic!("缺 {p} 行：{rows:?}"))
    };
    assert_eq!(idx("# erbc compile manifest "), 0);
    assert_eq!(idx("manifest-format 2"), 1);
    assert_eq!(idx("format-version 2"), 2);
    assert_eq!(idx("container-magic ERBC"), 3);
    assert_eq!(idx("container-version 2"), 4);
    let erbcc_at = idx("erbcc ");
    assert_eq!(idx("compiler-digest "), erbcc_at + 1, "指纹行必须紧跟 erbcc 之后（:258）");
    assert_eq!(idx("compiler-sources "), erbcc_at + 2, "计数行紧跟 digest 之后（:259）");
    assert!(idx("build-mode ") > idx("compiler-sources "), "build-mode 在指纹之后（:263）");
    assert!(idx("corpus-root ") > idx("build-mode "), "corpus-root 在档位之后（:265）");
    assert!(idx("source-files ") > idx("corpus-root "), "source-files 在 corpus-root 之后（:266）");
    assert!(idx("source a.ERB") > idx("source-files "), "逐条 source 在计数之后（:270-273）");
    assert!(idx("artifacts 1") > idx("source a.ERB"), "artifacts 计数在 source 之后（:274）");
    assert!(idx("artifact erbc.v1/program.erbc") > idx("artifacts 1"), "逐条 artifact 在计数之后（:275-278）");
    assert_eq!(MANIFEST_FORMAT, 2, "manifest-format 必须与 Kotlin 的 MANIFEST_FORMAT 同值（:103）");
    assert!(text.ends_with('\n') && !text.contains('\r'), "LF 结尾、不得出现 CR");
    assert_eq!(text.lines().count(), rows.len());
}

/// 受限档：`build-mode limited` + `file-limit N` + `binary-skipped N` + `program` 八行都在。
#[test]
fn limited_mode_rows_are_present_only_when_stats_say_so() {
    let stats = erbcc_rs::manifest::ProgramStats {
        instructions: 1,
        statements: 2,
        functions: 3,
        strings: 4,
        constants: 5,
        expressions: 6,
        global_slots: 7,
        entry_function: 8,
        binary_skipped: 9,
        file_limit: Some(123),
    };
    let text = manifest_text(
        2,
        "9.9.9-TEST",
        &"a".repeat(64),
        7,
        erbcc_rs::manifest::ProgramStats::build_mode_of(Some(&stats), stats.file_limit),
        stats.file_limit,
        "C:/fake/corpus",
        &[],
        &[],
        Some(&stats),
        &Default::default(),
    )
    .unwrap();
    let rows: Vec<&str> = text.lines().collect();
    let pos = |p: &str| rows.iter().position(|l| l.starts_with(p)).unwrap();
    assert_eq!(rows[pos("build-mode ")], "build-mode limited");
    assert_eq!(rows[pos("file-limit ")], "file-limit 123");
    assert_eq!(rows[pos("binary-skipped ")], "binary-skipped 9");
    // 八行的键名与顺序逐字照 Kotlin :280-287
    let program_rows: Vec<&str> = rows.iter().filter(|l| l.starts_with("program ")).copied().collect();
    assert_eq!(
        program_rows,
        vec![
            "program instructions 1",
            "program statements 2",
            "program functions 3",
            "program strings 4",
            "program constants 5",
            "program expressions 6",
            "program global-slots 7",
            "program entry-function 8",
        ],
        "program 段的键名与行序必须与 Kotlin 逐字一致"
    );

    // stats 缺失 ⇒ build-mode 由调用方给 unknown（不谎报 full），且不写 file-limit
    assert_eq!(
        erbcc_rs::manifest::ProgramStats::build_mode_of(None, Some(123)),
        "unknown",
        "stats 缺失一律 unknown（ErbcArtifacts.kt:263）"
    );
    assert_eq!(
        erbcc_rs::manifest::ProgramStats::build_mode_of(Some(&stats), None),
        "limited",
        "档位判据要能在 file_limit 形参缺省时退回 stats.file_limit"
    );
    let full_stats = erbcc_rs::manifest::ProgramStats {
        file_limit: None,
        ..stats
    };
    assert_eq!(
        erbcc_rs::manifest::ProgramStats::build_mode_of(Some(&full_stats), None),
        "full"
    );
    let unknown = manifest_text(
        2,
        "9.9.9-TEST",
        &"a".repeat(64),
        7,
        "unknown",
        None,
        "C:/fake/corpus",
        &[],
        &[],
        None,
        &Default::default(),
    )
    .unwrap();
    assert!(unknown.contains("build-mode unknown\n"), "{unknown}");
    assert!(!unknown.contains("file-limit"), "stats 缺失时不得写 file-limit");
}

/// 原子落盘：内容到位、不留 `.tmp`、已存在文件被整体替换、失败路径不脏化目标
/// （口径 = `AtomicWrite.kt:18-39`；Kotlin 用例 `AtomicWriteTest.kt:28-48`）。
#[test]
fn atomic_write_replaces_and_leaves_no_temp_file() {
    let dir = std::env::temp_dir().join(format!("erbcc-rs-atomic-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    let target = dir.join("nested").join("manifest.txt");

    erbcc_rs::manifest::atomic_write(&target, b"new".as_slice()).expect("首次落盘要成功");
    assert_eq!(std::fs::read(&target).unwrap(), b"new");
    assert!(
        !dir.join("nested").join("manifest.txt.tmp").exists(),
        "成功路径不得留 .tmp（AtomicWriteTest.kt:35）"
    );

    // 覆盖已存在文件
    erbcc_rs::manifest::atomic_write(&target, b"older".as_slice()).expect("覆盖要成功");
    assert_eq!(std::fs::read(&target).unwrap(), b"older");

    // 写失败（临时文件路径被同名目录占住，与 Kotlin 用例 :43 同形）⇒ 目标保持旧内容
    let blocked = dir.join("blocked.erbc");
    std::fs::write(&blocked, b"old").unwrap();
    std::fs::create_dir_all(dir.join("blocked.erbc.tmp")).unwrap();
    let err = match erbcc_rs::manifest::atomic_write(&blocked, b"new".as_slice()) {
        Err(e) => e,
        Ok(()) => panic!("临时文件被目录占住时 atomic_write 必须失败"),
    };
    let _ = err;
    assert_eq!(
        std::fs::read(&blocked).unwrap(),
        b"old",
        "失败不得改写目标产物（AtomicWriteTest.kt:47）"
    );

    let _ = std::fs::remove_dir_all(&dir);
}

// ======================================================================
// 尾部四段（ErbcArtifacts.kt:336-367）
// ======================================================================

fn zero_stats() -> ProgramStats {
    ProgramStats {
        instructions: 0,
        statements: 0,
        functions: 0,
        strings: 0,
        constants: 0,
        expressions: 0,
        global_slots: 0,
        entry_function: 0,
        binary_skipped: 0,
        file_limit: None,
    }
}

/// 段序 / 段内排序 / CR-LF 归一：四段都排在 program 八行之后，段序固定为
/// degraded-slices → disabled-erb → native-plugins → const-overrides（`:336-367`）。
#[test]
fn extras_segments_follow_program_rows_in_kotlin_order() {
    let stats = zero_stats();
    let extras = ManifestExtras {
        degraded: vec![
            DegradedSlice { file: "b.ERB".into(), line: 9, message: "second".into() },
            DegradedSlice { file: "a.ERB".into(), line: 12, message: "x\ry\nz".into() },
        ],
        disabled_erb: vec!["DLC/二.erb".into(), "DLC/一.erb".into()],
        native_plugins: vec!["z.plugin".into(), "a.plugin".into()],
        const_overrides: vec![("B".into(), "2".into()), ("A".into(), "1 1".into())],
        ..Default::default()
    };
    let text = manifest_text(
        2, "9.9.9-TEST", &"a".repeat(64), 7, "full", None, "C:/fake/corpus", &[], &[],
        Some(&stats), &extras,
    )
    .unwrap();
    let rows: Vec<&str> = text.lines().collect();
    let tail_at = rows
        .iter()
        .position(|l| l.starts_with("degraded-slices "))
        .expect("有降级条目就必须写 degraded-slices 段头（:337）");
    assert_eq!(
        &rows[tail_at..],
        [
            "degraded-slices 2",
            "degraded a.ERB:12 x y z",
            "degraded b.ERB:9 second",
            "disabled-erb 2",
            "disabled-erb-file DLC/一.erb",
            "disabled-erb-file DLC/二.erb",
            "native-plugins 2",
            "native-plugin a.plugin",
            "native-plugin z.plugin",
            "const-overrides 2",
            "const-override A 1 1",
            "const-override B 2",
        ],
        "四段的段序/排序/归一必须与 ErbcArtifacts.kt:336-367 逐字一致：{text}"
    );
    let program_end = rows
        .iter()
        .position(|l| l.starts_with("program entry-function "))
        .expect("program 八行（:332）");
    assert!(program_end < tail_at, "四段必须在 program 八行之后（:333 ⇒ :336）");
    assert!(text.ends_with("const-override B 2\n"), "清单以 const-overrides 末行收尾");
}

/// 负例：四段全空 ⇒ 段头一行都不写（干净语料字节不变的就靠这条），`disabled-erb 0` 尤其不许出现。
#[test]
fn extras_empty_segments_are_omitted_entirely() {
    let stats = zero_stats();
    let text = manifest_text(
        2, "9.9.9-TEST", &"a".repeat(64), 7, "full", None, "C:/fake/corpus", &[], &[],
        Some(&stats), &ManifestExtras::default(),
    )
    .unwrap();
    for key in [
        "degraded-slices",
        "degraded ",
        "disabled-erb",
        "native-plugins",
        "native-plugin ",
        "const-overrides",
        "const-override ",
    ] {
        assert!(
            !text.lines().any(|l| l.starts_with(key)),
            "空段必须整段省略（ErbcArtifacts.kt:336/347/355/361 的 isNotEmpty）：出现了 {key} ⇒ {text}"
        );
    }
}

/// 回读：Kotlin 形状的清单文本 → 四段条目，再经 `manifest_text` 出文本应逐字节复现那四段
/// （这同时是「Rust 不重算、只透传」的判据：解析不排序，排序发生在 `manifest_text` 里）。
#[test]
fn extras_from_manifest_roundtrips_kotlin_shaped_segments() {
    let tail = concat!(
        "degraded-slices 2\n",
        "degraded DLC/b.erb:9 second\n",
        "degraded DLC/a.erb:12 first line\n",
        "disabled-erb 2\n",
        "disabled-erb-file DLC/乙.ERB\n",
        "disabled-erb-file DLC/甲.erb\n",
        "native-plugins 1\n",
        "native-plugin p.plugin\n",
        "const-overrides 2\n",
        "const-override B 2\n",
        "const-override A 1 1\n",
    );
    let kernel = format!("manifest-format 2\nsource-files 0\nprogram instructions 0\n{tail}");
    let extras = extras_from_manifest(&kernel).expect("四段形状合法时必须解析成功");
    assert_eq!(extras.degraded.len(), 2);
    assert_eq!(extras.degraded[0].file, "DLC/b.erb");
    assert_eq!(extras.degraded[0].line, 9);
    assert_eq!(extras.degraded[1].message, "first line");
    assert_eq!(extras.disabled_erb, vec!["DLC/乙.ERB".to_string(), "DLC/甲.erb".to_string()]);
    assert_eq!(extras.native_plugins, vec!["p.plugin".to_string()]);
    assert_eq!(
        extras.const_overrides,
        vec![("B".to_string(), "2".to_string()), ("A".to_string(), "1 1".to_string())]
    );
    // 回写：条目序与 Kotlin 的固定序不同（故意反序），`manifest_text` 必须排回来
    let text = manifest_text(
        2, "9.9.9-TEST", &"a".repeat(64), 7, "full", None, "C:/fake/corpus", &[], &[],
        Some(&zero_stats()), &extras,
    )
    .unwrap();
    // Kotlin 的固定序：degraded 按 (file, line, message)、disabled/native 按名字 sorted()、
    // const 按名字序（`:338`/`:349`/`:357`/`:363`）；输入是反序，回写必须排回来。
    let want = concat!(
        "degraded-slices 2\n",
        "degraded DLC/a.erb:12 first line\n",
        "degraded DLC/b.erb:9 second\n",
        "disabled-erb 2\n",
        "disabled-erb-file DLC/乙.ERB\n",
        "disabled-erb-file DLC/甲.erb\n",
        "native-plugins 1\n",
        "native-plugin p.plugin\n",
        "const-overrides 2\n",
        "const-override A 1 1\n",
        "const-override B 2\n",
    );
    assert!(text.ends_with(want), "回写必须与 Kotlin 的段序/行序逐字节一致：\n{text}");
}

/// 负例：块头计数与条目数不符（清单被截断）、表外键（Kotlin 加了段而 Rust 没跟上）都必须报红 ——
/// 「丢段不报错、只让 sha 差一点」正是 171 B 缺口教给我们的失效模式。
#[test]
fn extras_from_manifest_rejects_truncated_or_unknown_segments() {
    let truncated = "disabled-erb 2\ndisabled-erb-file DLC/a.erb\n";
    let e = extras_from_manifest(truncated).expect_err("声明 2 条只读到 1 条必须报红");
    assert!(format!("{e:?}").contains("disabled-erb"), "报红要点名段名：{e:?}");

    let unknown = "brand-new-segment 1\nbrand-new-row x\n";
    let e = extras_from_manifest(unknown).expect_err("表外键必须报红（不静默丢段）");
    assert!(format!("{e:?}").contains("brand-new-segment"), "报红要点名未知键：{e:?}");

    let bad_shape = "degraded-slices 1\ndegraded 没有行号后缀 boom\n";
    assert!(extras_from_manifest(bad_shape).is_err(), "degraded 行形状不符必须报红");
}
