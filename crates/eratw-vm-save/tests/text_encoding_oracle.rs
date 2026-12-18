//! Replay of Kotlin-captured `SaveTextFormat` character-encoding vectors
//! (`save-m4d`).
//!
//! Every byte under `fixtures/kernel-vectors/save-m4d` was produced by the
//! production Kotlin `SaveTextFormat.write` / `SaveTextFormat.read` through
//! `JvmTextCodecPort` (UTF-8 / UTF-8 BOM / UTF-16LE/BE / UTF-32LE/BE / CP932)
//! and `DetectedTextDecoder`. This test only replays captured bytes; it never
//! hand-authors an oracle.

use std::fs;
use std::path::{Path, PathBuf};

use eratw_vm_save::{
    read_text, write_text, ErrorKind, TextCharset, TextExtensionSegments, TextFileKind,
    TextReadOptions, TextRegistry, TextSaveData, TextStorage, TextVarDef, TextVarType,
    TextWriteOptions,
};

fn fixture_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../fixtures/kernel-vectors/save-m4d")
        .canonicalize()
        .expect("save-m4d fixture directory")
}

fn read_utf8(path: &Path) -> String {
    fs::read_to_string(path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()))
}

/// Snapshot of the default `VariableRegistry()` (same 161-row snapshot as
/// `save-m4c/registry.tsv`; both generators construct the default registry).
fn load_registry(root: &Path) -> TextRegistry {
    let text = read_utf8(&root.join("registry.tsv"));
    let mut defs = Vec::new();
    for line in text.lines().skip(1) {
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 7, "registry row: {line}");
        let code = i32::from_str_radix(cols[1], 16).expect("hex code");
        let var_type = match cols[2] {
            "INT" => TextVarType::Int,
            "STR" => TextVarType::Str,
            "FLOAT" => TextVarType::Float,
            other => panic!("unknown var type {other}"),
        };
        let storage = match cols[3] {
            "G_INT1" => TextStorage::GInt1,
            "G_STR1" => TextStorage::GStr1,
            "C_STR0" => TextStorage::CStr0,
            "C_INT0" => TextStorage::CInt0,
            "C_INT1" => TextStorage::CInt1,
            _ => TextStorage::Other,
        };
        let index: usize = cols[4].parse().expect("slot index");
        let dims: Vec<usize> = if cols[5].is_empty() {
            Vec::new()
        } else {
            cols[5]
                .split(',')
                .map(|d| d.parse().expect("dimension"))
                .collect()
        };
        defs.push(TextVarDef::new(
            cols[0],
            code,
            var_type,
            storage,
            index,
            dims,
            cols[6] == "1",
        ));
    }
    assert_eq!(defs.len(), 161, "Kotlin registry snapshot row count");
    TextRegistry::new(defs)
}

fn segments(label: &str) -> TextExtensionSegments {
    match label {
        "classic6" => TextExtensionSegments::Classic6,
        "float9" => TextExtensionSegments::Float9,
        other => panic!("unknown segments {other}"),
    }
}

fn kind(label: &str) -> TextFileKind {
    match label {
        "normal" => TextFileKind::Normal,
        "global" => TextFileKind::Global,
        other => panic!("unknown kind {other}"),
    }
}

fn charset(label: &str) -> TextCharset {
    match label {
        "UTF8" => TextCharset::Utf8,
        "UTF8_BOM" => TextCharset::Utf8Bom,
        "UTF16_LE" => TextCharset::Utf16Le,
        "UTF16_BE" => TextCharset::Utf16Be,
        "UTF32_LE" => TextCharset::Utf32Le,
        "UTF32_BE" => TextCharset::Utf32Be,
        "CP932" => TextCharset::Cp932,
        other => panic!("unknown charset {other}"),
    }
}

fn newline(label: &str) -> &'static str {
    match label {
        "LF" => "\n",
        "CRLF" => "\r\n",
        other => panic!("unknown newline {other}"),
    }
}

fn first_diff(got: &[u8], want: &[u8]) -> String {
    let at = got
        .iter()
        .zip(want.iter())
        .position(|(a, b)| a != b)
        .unwrap_or(got.len().min(want.len()));
    let lo_g = at.saturating_sub(12);
    let lo_w = at.saturating_sub(12);
    format!(
        "len got={} want={} first_diff={at}\n  got:  {:02x?}\n  want: {:02x?}",
        got.len(),
        want.len(),
        &got[lo_g..(at + 12).min(got.len())],
        &want[lo_w..(at + 12).min(want.len())],
    )
}

#[test]
fn kotlin_write_encoding_vectors_match_expected_bytes() {
    let root = fixture_root();
    let registry = load_registry(&root);
    let manifest = read_utf8(&root.join("write_manifest.tsv"));
    let mut rows = 0usize;
    let mut saw = std::collections::BTreeSet::new();

    for line in manifest.lines().skip(1) {
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 6, "write manifest row: {line}");
        let (name, kind_label, seg_label, nl_label, cs_label, bom_label) =
            (cols[0], cols[1], cols[2], cols[3], cols[4], cols[5]);
        let file_kind = kind(kind_label);
        let segs = segments(seg_label);
        let cs = charset(cs_label);
        let write_bom = bom_label == "1";
        saw.insert(cs_label.to_string());

        // inputs_utf8 is the structured data written with UTF-8 + BOM. Reading
        // it normalises the classic float tail (RESULTF is not a saved scalar),
        // exactly as the generator's `rebuiltTarget` path does, so the target
        // vector is compared against the reconstructed read→write bytes.
        let input_utf8 = fs::read(root.join("inputs_utf8").join(format!("{name}.sav"))).unwrap();
        let read_opts = TextReadOptions {
            decimal_separator: '.',
            grouping_separator: ',',
            segments: segs,
        };
        let data: TextSaveData = read_text(&input_utf8, &registry, file_kind, &read_opts)
            .unwrap_or_else(|e| panic!("{name}: read inputs_utf8 failed: {e}"));

        let target = fs::read(root.join("expected").join(format!("{name}.sav"))).unwrap();
        let opts = TextWriteOptions {
            newline: newline(nl_label).to_string(),
            decimal_separator: '.',
            write_bom,
            segments: segs,
            charset: cs,
        };
        let got = write_text(&data, &registry, &opts)
            .unwrap_or_else(|e| panic!("{name}: write {cs_label} failed: {e}"));
        assert!(
            got == target,
            "{name}: {cs_label} write mismatch\n{}",
            first_diff(&got, &target)
        );

        // SaveTextFormat.kt:433-435: only the UTF8 charset honours writeBom;
        // UTF8_BOM always prefixes the BOM via JvmTextCodecPort.encode; every
        // other charset is BOM-less regardless of the write_bom flag.
        match cs {
            TextCharset::Utf8 => {
                assert_eq!(
                    target.starts_with(&[0xEF, 0xBB, 0xBF]),
                    write_bom,
                    "{name}: UTF8 BOM presence"
                );
            }
            TextCharset::Utf8Bom => {
                assert!(
                    target.starts_with(&[0xEF, 0xBB, 0xBF]),
                    "{name}: UTF8_BOM always carries the BOM"
                );
            }
            _ => assert!(
                !target.starts_with(&[0xEF, 0xBB, 0xBF])
                    && !target.starts_with(&[0xFF, 0xFE])
                    && !target.starts_with(&[0xFE, 0xFF])
                    && !target.starts_with(&[0x00, 0x00, 0xFE, 0xFF]),
                "{name}: {cs_label} must not emit a BOM"
            ),
        }
        rows += 1;
    }
    assert_eq!(rows, 16, "write vector row count");
    for expected in [
        "UTF8",
        "UTF8_BOM",
        "UTF16_LE",
        "UTF16_BE",
        "UTF32_LE",
        "UTF32_BE",
        "CP932",
    ] {
        assert!(saw.contains(expected), "write vectors missing charset {expected}");
    }
}

#[test]
fn kotlin_read_encoding_vectors_replay() {
    let root = fixture_root();
    let registry = load_registry(&root);
    let manifest = read_utf8(&root.join("read_manifest.tsv"));
    let mut ok_rows = 0usize;
    let mut reject_encoding = 0usize;
    let mut reject_structure = 0usize;

    for line in manifest.lines().skip(1) {
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 5, "read manifest row: {line}");
        let (name, kind_label, seg_label, outcome, _message) =
            (cols[0], cols[1], cols[2], cols[3], cols[4]);
        let file_kind = kind(kind_label);
        let segs = segments(seg_label);
        let bytes = fs::read(root.join("read_inputs").join(format!("{name}.bin"))).unwrap();
        let read_opts = TextReadOptions {
            decimal_separator: '.',
            grouping_separator: ',',
            segments: segs,
        };
        let result = read_text(&bytes, &registry, file_kind, &read_opts);
        match outcome {
            "ok" => {
                let decoded = result.unwrap_or_else(|e| panic!("{name}: expected ok, got {e}"));
                let rewrite = write_text(
                    &decoded,
                    &registry,
                    &TextWriteOptions {
                        newline: "\n".to_string(),
                        decimal_separator: '.',
                        write_bom: true,
                        segments: segs,
                        charset: TextCharset::Utf8,
                    },
                )
                .unwrap_or_else(|e| panic!("{name}: rewrite failed: {e}"));
                let want = fs::read(root.join("read_rewrites").join(format!("{name}.sav")))
                    .unwrap_or_else(|e| panic!("{name}: missing read_rewrites capture: {e}"));
                assert!(
                    rewrite == want,
                    "{name}: read→write UTF-8 mismatch\n{}",
                    first_diff(&rewrite, &want)
                );
                ok_rows += 1;
            }
            "reject_encoding" => {
                let err = result.expect_err(&format!("{name}: expected encoding rejection"));
                assert_eq!(
                    err.kind,
                    ErrorKind::UnsupportedTextEncoding,
                    "{name}: wrong error kind ({err})"
                );
                assert!(
                    !root.join("read_rewrites").join(format!("{name}.sav")).exists(),
                    "{name}: rejected vector must not have a rewrite capture"
                );
                reject_encoding += 1;
            }
            "reject_structure" => {
                let err = result.expect_err(&format!("{name}: expected structure rejection"));
                assert_ne!(
                    err.kind,
                    ErrorKind::UnsupportedTextEncoding,
                    "{name}: decoded fine, must fail in structure parsing ({err})"
                );
                assert!(
                    !root.join("read_rewrites").join(format!("{name}.sav")).exists(),
                    "{name}: rejected vector must not have a rewrite capture"
                );
                reject_structure += 1;
            }
            other => panic!("{name}: unknown outcome {other}"),
        }
    }
    assert_eq!(ok_rows, 19, "ok read vector count");
    assert_eq!(reject_encoding, 6, "encoding-rejected vector count");
    assert_eq!(reject_structure, 5, "structure-rejected vector count");
}

/// The CP932 vector deliberately carries characters outside windows-31j
/// (emoji surrogate pair, `①`, `㈱`, `髙`, full-width `～`/`￥`). Kotlin's
/// `Charset.encode` (REPLACE) maps unmappable chars to one `?` each; this
/// checks the Rust encoder reproduced that without aborting, by reading the
/// captured CP932 file back and looking for the `?` in the text line.
#[test]
fn cp932_vector_replaces_unmappable_with_question_mark() {
    let root = fixture_root();
    let bytes = fs::read(root.join("expected/w_cp932.sav")).unwrap();
    let decoded = eratw_vm_text::cp932::decode_strict(&bytes).expect("CP932 vector is valid CP932");
    let text = String::from_utf16_lossy(&decoded);
    let mut lines = text.split('\n');
    let _unique = lines.next().unwrap();
    let _script = lines.next().unwrap();
    let text_line = lines.next().unwrap();
    // windows-31j maps ①㈱髙～￥ and half-width katakana; 线 (U+7EBF) and the
    // emoji surrogate pair are unmappable and each becomes one `?`.
    assert_eq!(text_line, "主?存档\t\"quoted\"?①㈱髙～￥ｱｲｳﾟテスト");
    assert!(text.contains("①㈱髙～￥ｱｲｳﾟテスト"), "mappable CJK must survive");
}