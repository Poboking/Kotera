//! R9-A 装载序对拍闸：Rust `load_order` 遍历序必须与**真实 Kotlin 实现**冻结出的参照序
//! （`data/load-order-erb.txt` / `load-order-erh.txt`，由 `gen/LoadOrderDump.java` 调
//! `LabelTable.Companion.loadOrder/erhOrder` 生成）**逐条相对路径全等且同序**。
//!
//! 参照序不是 Rust 自排的：它来自 JVM 侧 `Symbols.kt:725/742` 的真实现，生成脚本与
//! 输入哈希见 `data/load-order-manifest.json`。本测试运行期不依赖 JVM（只读冻结数据）。
//!
//! 语料根解析：
//!   - `ERATW_R9_CORPUS` 显式指定（设置但目录不存在 → 判红，避免静默假绿）；
//!   - 否则用闸脚本 `devtools/rust6_gates.ps1` 实际吃的 staging 副本默认根；
//!   - 默认根也不存在（如无语料的 CI）→ 大声打印 skip 并返回（不当作绿）。
//!
//! 出口判据：erb 4300 条 + erh 217 条 = 4517 条，两侧顺序与全序 SHA256 完全相等。

// 复用 src/load_order.rs（不改动 src/lib.rs：所有权清单未逐字列出 lib.rs，用 #[path] 内联）。
#[path = "../src/load_order.rs"]
mod load_order;

use std::path::{Path, PathBuf};

use sha2::{Digest, Sha256};

const ERB_REF: &str = include_str!("../data/load-order-erb.txt");
const ERH_REF: &str = include_str!("../data/load-order-erh.txt");

/// 闸脚本（rust6_gates.ps1:42/237）实际使用的 staging 语料根（ERB 子目录）。
const DEFAULT_CORPUS: &str =
    r"/nonexistent/work-root/eratw-android\tools\erbcc\build\corpus-staging\42ae9e79a9b1340e\ERB";

fn corpus_root() -> Option<PathBuf> {
    if let Ok(v) = std::env::var("ERATW_R9_CORPUS") {
        if !v.is_empty() {
            let p = PathBuf::from(&v);
            if !p.is_dir() {
                panic!("ERATW_R9_CORPUS 已设置但不是目录：{}", p.display());
            }
            return Some(p);
        }
    }
    let p = PathBuf::from(DEFAULT_CORPUS);
    if p.is_dir() {
        Some(p)
    } else {
        None
    }
}

fn rel_str(root: &Path, p: &Path) -> String {
    p.strip_prefix(root)
        .unwrap_or(p)
        .to_string_lossy()
        .replace('\\', "/")
}

fn sha256_hex(s: &str) -> String {
    let mut h = Sha256::new();
    h.update(s.as_bytes());
    h.finalize().iter().map(|b| format!("{b:02x}")).collect()
}

/// 把 Rust 遍历结果与冻结参照逐行比对；返回 (rust 行数, 参照行数, 全序 sha)。
fn assert_order_parity(label: &str, rust_paths: &[PathBuf], root: &Path, reference: &str) -> (usize, usize, String) {
    let rust_rel: Vec<String> = rust_paths.iter().map(|p| rel_str(root, p)).collect();
    let ref_lines: Vec<&str> = reference.lines().collect();

    assert_eq!(
        rust_rel.len(),
        ref_lines.len(),
        "{label} 条数不一致：Rust={} Kotlin参照={}",
        rust_rel.len(),
        ref_lines.len()
    );

    for (i, (got, want)) in rust_rel.iter().zip(ref_lines.iter()).enumerate() {
        if got != want {
            let lo = i.saturating_sub(2);
            let hi = (i + 3).min(ref_lines.len());
            panic!(
                "{label} 第 {i} 条顺序/路径不一致：\n  Rust  : {got}\n  Kotlin: {want}\n\
                 附近 Rust  : {:?}\n  附近 Kotlin: {:?}",
                &rust_rel[lo..hi],
                &ref_lines[lo..hi]
            );
        }
    }

    // 全序哈希：Rust 侧按与冻结文件相同的 LF 结尾拼接，再与参照原文哈希比对。
    let rust_joined = if rust_rel.is_empty() {
        String::new()
    } else {
        format!("{}\n", rust_rel.join("\n"))
    };
    let rust_sha = sha256_hex(&rust_joined);
    let ref_sha = sha256_hex(reference);
    assert_eq!(rust_sha, ref_sha, "{label} 全序 SHA256 不一致");

    println!("[{label}] 条数={} 全序SHA256={rust_sha}", rust_rel.len());
    println!("[{label}] Kotlin 首3: {:?}", &ref_lines[..3.min(ref_lines.len())]);
    println!("[{label}] Rust   首3: {:?}", &rust_rel[..3.min(rust_rel.len())]);
    let n = ref_lines.len();
    println!("[{label}] Kotlin 末3: {:?}", &ref_lines[n - 3..]);
    println!("[{label}] Rust   末3: {:?}", &rust_rel[n - 3..]);

    (rust_rel.len(), ref_lines.len(), rust_sha)
}

#[test]
fn load_order_matches_real_kotlin_reference_4517() {
    let Some(root) = corpus_root() else {
        eprintln!(
            "SKIP: 未找到语料根（默认 {DEFAULT_CORPUS} 不存在，且未设 ERATW_R9_CORPUS）；\
             本闸在有全量语料的机器上实跑，缺语料时大声跳过而非假绿。"
        );
        return;
    };
    let root = root.canonicalize().unwrap_or(root);
    println!("corpus_root={}", root.display());

    // 真实 Kotlin loadOrder（.erb，含 # 目录前置；本语料 hashDirs 为空）。
    let erb = load_order::walk_erb(&root).expect("walk_erb fail-closed 硬错（缺冻结键？）");
    // 真实 Kotlin erhOrder（.erh 独立扫描）。
    let erh = load_order::walk_erh(&root).expect("walk_erh fail-closed 硬错（缺冻结键？）");

    let (erb_n, erb_ref_n, erb_sha) = assert_order_parity("loadOrder(.erb)", &erb, &root, ERB_REF);
    let (erh_n, erh_ref_n, erh_sha) = assert_order_parity("erhOrder(.erh)", &erh, &root, ERH_REF);

    // 任务书口径：4517 = 4300 .erb + 217 .erh（Kotlin loadOrder 本身只收 .erb=4300）。
    assert_eq!(erb_n, 4300, "loadOrder 应得 4300 条 .erb");
    assert_eq!(erh_n, 217, "erhOrder 应得 217 条 .erh");
    assert_eq!(erb_n + erh_n, 4517, "erb+erh 合计应为 4517");
    assert_eq!(erb_ref_n, 4300);
    assert_eq!(erh_ref_n, 217);

    println!("TOTAL erb+erh = {} 条；erb_sha={erb_sha} erh_sha={erh_sha}", erb_n + erh_n);
}

#[test]
fn frozen_reference_assets_are_self_consistent() {
    // 冻结参照文件自身的行数口径（不依赖语料根，CI 无语料也能校验数据资产完整）。
    assert_eq!(ERB_REF.lines().count(), 4300);
    assert_eq!(ERH_REF.lines().count(), 217);
    assert!(ERB_REF.starts_with("ANOTHER_TALK.ERB\n"));
    assert!(ERH_REF.starts_with("DIM_als.ERH\n"));
}
