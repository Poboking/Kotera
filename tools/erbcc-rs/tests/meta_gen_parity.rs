//! Lane A：`program.meta` 生产侧定向闸。
//!
//! 真产物对拍：把 `BootMetaWriter` 写出的侧车载回模型，再由 [meta_gen::generate] 写出，
//! 要求**逐字节相同**；换 `program-sha256` 只允许那一行变。全量档用环境变量显式开，
//! 默认不跑（62 MB 文本，定向闸不碰全量）。

use std::path::{Path, PathBuf};

use erbcc_rs::meta_gen::{self, BootMetaModel, Tok};
use erbcc_rs::types::sha256_hex;

fn strip_sha(s: &str) -> Vec<&str> {
    s.lines().filter(|l| !l.starts_with("program-sha256 ")).collect()
}

fn fixture(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("tests/data/rust-sidecar-fuzz/seed/erbc.v1")
        .join(name)
}

#[test]
fn small_fixture_meta_roundtrip_is_byte_identical() {
    let bytes = std::fs::read(fixture("program.meta")).expect("真侧车 fixture");
    let model = meta_gen::parse_bytes(&bytes).expect("解析真侧车");
    assert_eq!(model.format_version, 3);
    assert_eq!(model.functions.len(), 3);
    assert_eq!(model.labels.len(), 3);
    assert_eq!(model.warnings.as_ref().map(|v| v.len()), Some(1));
    let original_sha = model.program_sha256.clone().expect("生产侧车带配对凭证");
    let out = meta_gen::generate(&model, Some(&original_sha)).expect("生成侧车");
    assert_eq!(out, bytes, "模型 → 文本与 BootMetaWriter 真产物不等");
}

#[test]
fn generate_recomputes_only_program_sha256_line() {
    let bytes = std::fs::read(fixture("program.meta")).unwrap();
    let model = meta_gen::parse_bytes(&bytes).unwrap();
    let erbc = std::fs::read(fixture("program.erbc")).unwrap();
    let out = meta_gen::generate(&model, Some(&sha256_hex(&erbc))).unwrap();
    let text = String::from_utf8(out).unwrap();
    let old = String::from_utf8(bytes).unwrap();
    let sha_line = format!("program-sha256 \"{}\"", sha256_hex(&erbc));
    assert!(text.lines().any(|l| l == sha_line), "配对凭证未换成容器摘要");
    assert_eq!(strip_sha(&text), strip_sha(&old), "换摘要不应改动其它任何行");
}

#[test]
fn model_sort_uses_utf16_code_units_like_kotlin() {
    let mut m = BootMetaModel::default();
    m.engine = "erbcc test".to_string();
    m.files.push(("\u{FF21}".to_string(), "b.ERB".to_string()));
    m.files.push(("\u{1F600}".to_string(), "a.ERB".to_string()));
    m.macros.push(("\u{FF21}".to_string(), "2".to_string()));
    m.macros.push(("\u{1F600}".to_string(), "1".to_string()));
    let text = meta_gen::encode(&m);
    let emoji_line = text.lines().position(|l| l.contains("a.ERB")).unwrap();
    let fullwidth_line = text.lines().position(|l| l.contains("b.ERB")).unwrap();
    assert!(emoji_line < fullwidth_line, "Java compareTo 里 emoji 首码元 D83D < FF21");
}

#[test]
fn parser_rejects_broken_counts_and_unknown_sections() {
    let bytes = std::fs::read(fixture("program.meta")).unwrap();
    let text = String::from_utf8(bytes).unwrap();
    let broken = text.replacen("functions 3", "functions 4", 1);
    assert!(meta_gen::parse_text(&broken).is_err(), "段计数撒谎必须当场报红");
    let unknown = text.replacen("end\n", "bogus 1\nend\n", 1);
    assert!(meta_gen::parse_text(&unknown).is_err(), "未知行必须报红，不静默跳过");
}

#[test]
fn quote_dialect_roundtrips_all_escapes() {
    let raw = "a\"b\\c\n\r\t\u{1}\u{1f}中文";
    let tokens = meta_gen::tokenize(&meta_gen::quote(raw)).unwrap();
    assert_eq!(tokens, vec![Tok::Q(raw.to_string())]);
}

/// 全量档（显式开启）：本机共享根的 261116 产物，62 MB 侧车逐字节回写。
#[test]
#[ignore = "全量档：ERBCC_RS_FULL_META=1 且共享根产物在位时才跑"]
fn full_artifact_meta_roundtrip_when_enabled() {
    if std::env::var("ERBCC_RS_FULL_META").as_deref() != Ok("1") {
        return;
    }
    let root = Path::new("D:/DSH/eratw-安卓移植计划/eratw-android/tools/erbcc/build/erbc-out/erbc.v1");
    let path = root.join("program.meta");
    if !path.is_file() {
        eprintln!("TODO(verify): 全量侧车不在位：{}", path.display());
        return;
    }
    let bytes = std::fs::read(&path).unwrap();
    let model = meta_gen::parse_bytes(&bytes).unwrap();
    let out = meta_gen::generate(&model, model.program_sha256.as_deref()).unwrap();
    assert_eq!(out, bytes, "全量侧车模型 → 文本与 BootMetaWriter 不等");
}
