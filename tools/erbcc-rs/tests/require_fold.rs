//! W4：`--require-fold` 的定向闸（Rust 侧 CLI 全链路）。
//!
//! W3 对齐了 Kotlin oracle（`CorpusCompile.kt:666-710`、`VariableRegistry.kt:610-621`）的
//! 空表判定：`is_empty()` 判「一张内置槽位表都没有」，CSV 目录存在但为空时表键齐全 ⇒
//! 通过并折叠 0 条；目录缺失或装载失败时 `fold_missing` 非空 ⇒ `--require-fold` 拒编。
//! 这里用真二进制 + 最小语料钉住三条读数：
//! 1. 缺 CSV 目录 + `--require-fold`：退 1、报 oracle 两句原文（CSV 装载失败 + 内置表为空）、
//!    不落任何产物；无该 flag 时照常编译（闸只由 flag 开启）。
//! 2. CSV 目录存在但为空 + ERD 表存在：`keyword-tables: 已装载`、退 0、三件套齐。
//! 3. 非空 CSV 里真有关键字：产物与空目录不同（关键字被折成常量）；未知关键字与空目录
//!    产物逐字节相同（不折，退回动态解析）。
//!
//! 文件名用 `PARITY_01_BASIC.ERB`：`data/ja-jp-collation-keys.tsv` 的冻结装载序只认既有
//! `PARITY_*` 名（`GOLDEN_*` 为源夹具名，会被收集排除），新名会在 family.rs 触发
//! `[missing-collation-key]` panic（rc=101），与 `--require-fold` 无关。

use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Output};

/// 最小可编译语料：一个函数，引用 `FLAG:测试旗标`（`FLAG` 槽位 0 基 `pos=0`）。
const SCRIPT: &str = "@TEST_RF\n\tFLAG:测试旗标 = 1\n\tPRINTFORML v={FLAG:测试旗标}\n\tRETURN 0\n";

/// ERD 表：`--require-fold` 的空表判定还看 ERD（`use_erd_enabled` 缺省为 true），
/// 没有 `.erd` 表时即使 CSV 非空也会被「ERD 关键字表为空」拦下（W3 接入 ERD 折叠后的
/// 既定行为）。本文件只负责让 ERD 侧非空，不参与关键字折叠。
const ERD: &str = "17,时间因子类型\n14,成功\n";

fn manifest_dir() -> &'static Path {
    Path::new(env!("CARGO_MANIFEST_DIR"))
}

fn tmp(tag: &str) -> PathBuf {
    static SEQ: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
    let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!("kotera_w4_rf_{tag}_{}_{seq}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

/// 在 `dir/game` 下造最小语料：`ERB/PARITY_01_BASIC.ERB` + `ERB/M_TFLAG.erd`；
/// `csv: Some(content)` 时建 `CSV/FLAG.csv`，`None` 表示不建 `CSV/` 目录。
fn game_with(dir: &Path, csv: Option<&str>) -> PathBuf {
    let game = dir.join("game");
    let erb = game.join("ERB");
    fs::create_dir_all(&erb).unwrap();
    fs::write(erb.join("PARITY_01_BASIC.ERB"), SCRIPT).unwrap();
    fs::write(erb.join("M_TFLAG.erd"), ERD).unwrap();
    if let Some(content) = csv {
        let csv_dir = game.join("CSV");
        fs::create_dir_all(&csv_dir).unwrap();
        fs::write(csv_dir.join("FLAG.csv"), content).unwrap();
    }
    game
}

/// 真二进制跑 `compile`。`cwd` 固定 `CARGO_MANIFEST_DIR`（`find_repo_root` 要往上找
/// `core-vm` 标记）；`--out` 放独立目录，产物落在 `<out>/erbc.v1/`。
fn compile(game: &Path, out: &Path, extra: &[&str]) -> Output {
    let erb = game.join("ERB");
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_erbcc"));
    cmd.arg("compile")
        .arg("--corpus")
        .arg(&erb)
        .arg("--out")
        .arg(out)
        .args(extra)
        .current_dir(manifest_dir());
    cmd.output().expect("跑真 erbcc 二进制")
}

fn stdout_stderr(o: &Output) -> String {
    format!(
        "{}{}",
        String::from_utf8_lossy(&o.stdout),
        String::from_utf8_lossy(&o.stderr)
    )
}

#[test]
fn require_fold_rejects_missing_csv_dir_with_oracle_messages() {
    let dir = tmp("missing-csv");
    let game = game_with(&dir, None);
    let out = dir.join("out");
    let o = compile(&game, &out, &["--require-fold"]);
    let text = stdout_stderr(&o);
    assert_eq!(o.status.code(), Some(1), "缺 CSV ⇒ --require-fold 必须拒编退 1；输出：{text}");
    assert!(text.contains("keyword-tables: 空（未找到 CSV/ 目录）"), "装载回读必须是「未找到 CSV/ 目录」：{text}");
    assert!(
        text.contains("编译中止：常量关键字解析期折叠的数据面缺失（CSV 目录装载失败："),
        "必须报出 CSV 目录装载失败：{text}"
    );
    assert!(text.contains("内置关键字名表为空）"), "必须报出内置表为空：{text}");
    assert!(
        !text.contains("ERD 关键字表为空"),
        "ERD 表存在（M_TFLAG.erd），不该再报 ERD 侧缺失：{text}"
    );
    assert!(!out.join("erbc.v1").exists(), "拒编时不得落产物目录");
    assert!(!out.exists(), "拒编时不得创建 --out 目录");

    // 对照：不加 --require-fold 时闸不生效，同一语料照常编译（闸只由 flag 开启）。
    let out_plain = dir.join("out-plain");
    let o_plain = compile(&game, &out_plain, &[]);
    let text_plain = stdout_stderr(&o_plain);
    assert_eq!(o_plain.status.code(), Some(0), "无 --require-fold 应正常编过：{text_plain}");
    for f in ["program.erbc", "program.meta", "program.stmt.idx"] {
        assert!(out_plain.join("erbc.v1").join(f).is_file(), "无 flag 时缺产物 {f}");
    }
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn require_fold_accepts_empty_csv_dir() {
    let dir = tmp("empty-csv");
    let game = game_with(&dir, Some(""));
    let out = dir.join("out");
    let o = compile(&game, &out, &["--require-fold"]);
    let text = stdout_stderr(&o);
    assert_eq!(o.status.code(), Some(0), "空 CSV 目录应通过（oracle：槽位表齐全、折叠 0 条）：{text}");
    assert!(text.contains("keyword-tables: 已装载"), "应回读已装载：{text}");
    assert!(!text.contains("编译中止"), "不得出现中止文案：{text}");
    assert!(!text.contains("ERD 关键字表为空"), "ERD 表存在：{text}");
    for f in ["program.erbc", "program.meta", "program.stmt.idx"] {
        assert!(out.join("erbc.v1").join(f).is_file(), "空 CSV 通过时应落产物 {f}");
    }
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn require_fold_non_empty_csv_folds_keyword_into_constant() {
    // 同一脚本、同一 ERD，只换 CSV：`100,测试旗标`（真关键字） / 空串（无条目） /
    // `100,别的`（名字不匹配 ⇒ 等同未定义）。
    let on_dir = tmp("kw-on");
    let on_game = game_with(&on_dir, Some("100,测试旗标\n"));
    let on_out = on_dir.join("out");
    let on = compile(&on_game, &on_out, &["--require-fold"]);
    let on_text = stdout_stderr(&on);
    assert_eq!(on.status.code(), Some(0), "非空 CSV 应通过：{on_text}");

    let off_dir = tmp("kw-off");
    let off_game = game_with(&off_dir, Some(""));
    let off_out = off_dir.join("out");
    let off = compile(&off_game, &off_out, &["--require-fold"]);
    let off_text = stdout_stderr(&off);
    assert_eq!(off.status.code(), Some(0), "空 CSV 对照组应通过：{off_text}");

    let unknown_dir = tmp("kw-unknown");
    let unknown_game = game_with(&unknown_dir, Some("100,别的\n"));
    let unknown_out = unknown_dir.join("out");
    let unknown = compile(&unknown_game, &unknown_out, &["--require-fold"]);
    let unknown_text = stdout_stderr(&unknown);
    assert_eq!(unknown.status.code(), Some(0), "未知关键字对照组应通过：{unknown_text}");

    let on_bytes = fs::read(on_out.join("erbc.v1/program.erbc")).unwrap();
    let off_bytes = fs::read(off_out.join("erbc.v1/program.erbc")).unwrap();
    let unknown_bytes = fs::read(unknown_out.join("erbc.v1/program.erbc")).unwrap();

    assert_ne!(
        on_bytes, off_bytes,
        "CSV 里有关键字（100,测试旗标）时，FLAG:测试旗标 应被折成常量，产物必须与空表不同"
    );
    assert!(
        on_bytes.len() < off_bytes.len(),
        "折成常量后表达式编码更短（实测 on 705B / off 738B；常量池/串池两侧都是 0 项，属表达式即时编码），实为 on={} / off={}",
        on_bytes.len(),
        off_bytes.len()
    );
    assert_eq!(
        unknown_bytes, off_bytes,
        "关键字名不匹配时不得折叠，产物必须与空表逐字节相同（不能静默变成 0 或常量）"
    );

    let _ = fs::remove_dir_all(&on_dir);
    let _ = fs::remove_dir_all(&off_dir);
    let _ = fs::remove_dir_all(&unknown_dir);
}
