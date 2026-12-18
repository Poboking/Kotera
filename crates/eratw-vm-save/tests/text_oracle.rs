//! Replay of Kotlin-captured `SaveTextFormat` oracle vectors.
//!
//! Every expected file under `fixtures/kernel-vectors/save-m4c` was produced
//! by the production Kotlin writer in the JVM port; this test only reads the
//! captured bytes, never hand-authors an oracle.

use std::fs;
use std::path::{Path, PathBuf};

use eratw_vm_save::{
    format_double_g, read_text, write_text, ErrorKind, TextEntry, TextExtensionSegments,
    TextCharset, TextFileKind, TextReadOptions, TextRegistry, TextSaveData, TextStorage, TextVarDef,
    TextVarType, TextWriteOptions,
};

fn fixture_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../fixtures/kernel-vectors/save-m4c")
        .canonicalize()
        .expect("save-m4c fixture directory")
}

fn read_text_file(path: &Path) -> String {
    fs::read_to_string(path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()))
}

fn load_registry(root: &Path) -> TextRegistry {
    let text = read_text_file(&root.join("registry.tsv"));
    let mut defs = Vec::new();
    for line in text.lines().skip(1) {
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 7, "registry row: {line}");
        let code = u32::from_str_radix(cols[1], 16).expect("hex code") as i32;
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

fn newline(label: &str) -> String {
    match label {
        "LF" => "\n".to_string(),
        "CRLF" => "\r\n".to_string(),
        other => panic!("unknown newline {other}"),
    }
}

#[test]
fn kotlin_text_vectors_rewrite_exact_bytes() {
    let root = fixture_root();
    let registry = load_registry(&root);
    let manifest = read_text_file(&root.join("manifest.tsv"));
    let mut cases = 0usize;

    for line in manifest.lines().skip(1) {
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 5, "manifest row: {line}");
        let (name, kind_label, seg_label, nl_label, bom_label) =
            (cols[0], cols[1], cols[2], cols[3], cols[4]);
        let kind = match kind_label {
            "normal" => TextFileKind::Normal,
            "global" => TextFileKind::Global,
            other => panic!("unknown kind {other}"),
        };
        let segments = segments(seg_label);
        let input = fs::read(root.join("inputs").join(format!("{name}.bin"))).unwrap();
        let expected = fs::read(root.join("expected").join(format!("{name}.sav"))).unwrap();
        let rewrite_expected =
            fs::read(root.join("rewrites").join(format!("{name}.sav"))).unwrap();
        assert_eq!(input, expected, "{name}: inputs/ and expected/ must be identical");
        if name == "float_tail_rich" {
            // Kotlin's text reader consumes the classic float tail without
            // restoring RESULTF (SaveTextFormat.kt readClassicFloatTail), so a
            // write-after-read loses `123.5` (5 bytes -> `0`, 4 bytes shorter).
            assert_ne!(rewrite_expected, expected, "{name}: Kotlin loses the float tail");
            assert_eq!(expected.len() - rewrite_expected.len(), 4);
        } else {
            assert_eq!(
                rewrite_expected, expected,
                "{name}: Kotlin read+write must be byte-identical"
            );
        }
        assert_eq!(
            input.starts_with(&[0xEF, 0xBB, 0xBF]),
            bom_label == "1",
            "{name}: BOM presence"
        );

        let read_options = TextReadOptions {
            decimal_separator: '.',
            grouping_separator: ',',
            segments,
        };
        let decoded: TextSaveData = read_text(&input, &registry, kind, &read_options)
            .unwrap_or_else(|e| panic!("{name}: read_text failed: {e}"));
        assert_eq!(decoded.file_type, kind, "{name}: file type");
        match kind {
            TextFileKind::Normal => {
                let want = if name == "normal_zero" || name == "float_tail_rich" {
                    0
                } else {
                    2
                };
                assert_eq!(decoded.characters.len(), want, "{name}: characters");
            }
            TextFileKind::Global => assert!(decoded.characters.is_empty(), "{name}: characters"),
        }

        let write_options = TextWriteOptions {
            newline: newline(nl_label),
            decimal_separator: '.',
            write_bom: bom_label == "1",
            segments,
            charset: TextCharset::Utf8,
        };
        let rewritten = write_text(&decoded, &registry, &write_options)
            .unwrap_or_else(|e| panic!("{name}: write_text failed: {e}"));
        assert_eq!(
            rewritten.len(),
            rewrite_expected.len(),
            "{name}: rewritten byte length"
        );
        if rewritten != rewrite_expected {
            let at = rewritten
                .iter()
                .zip(rewrite_expected.iter())
                .position(|(a, b)| a != b)
                .unwrap_or(rewritten.len().min(rewrite_expected.len()));
            panic!(
                "{name}: first byte mismatch at {at}, got {:02x?}, expected {:02x?}",
                &rewritten[at.saturating_sub(16)..(at + 16).min(rewritten.len())],
                &rewrite_expected[at.saturating_sub(16)..(at + 16).min(rewrite_expected.len())],
            );
        }
        cases += 1;
    }
    assert_eq!(cases, 8);
}

#[test]
fn kotlin_zero_vector_bytes_are_exact() {
    let root = fixture_root();
    let registry = load_registry(&root);
    let expected = fs::read(root.join("expected/normal_zero.sav")).unwrap();
    // Header, 60 classic int1 slots, one str1 slot, the 2+7 float tail, then
    // the extended markers. Reading zero-filled classic slots materializes the
    // registered zero values, exactly like Kotlin `SaveTextFormat.read`.
    assert!(expected.starts_with(&[0xEF, 0xBB, 0xBF]));
    let decoded = read_text(
        &expected,
        &registry,
        TextFileKind::Normal,
        &TextReadOptions::default(),
    )
    .unwrap();
    assert_eq!(decoded.unique_code, 1005);
    assert_eq!(decoded.script_version, 46);
    assert!(decoded.characters.is_empty());
    let classic_slots = registry
        .all()
        .iter()
        .filter(|def| def.storage == TextStorage::GInt1 && def.index < 60)
        .count();
    assert_eq!(classic_slots, 52);
    // 52 classic int1 slots plus the single SAVESTR string array.
    assert_eq!(decoded.variables.len(), classic_slots + 1);
    for entry in &decoded.variables {
        match entry {
            TextEntry::IntArray1 { values, .. } => assert!(values.iter().all(|v| *v == 0)),
            TextEntry::StrArray1 { values, .. } => {
                assert!(values.iter().all(|v| v.as_deref().unwrap_or("").is_empty()))
            }
            other => panic!("unexpected zero-vector entry: {other:?}"),
        }
    }
    let rewritten = write_text(&decoded, &registry, &TextWriteOptions::default()).unwrap();
    assert_eq!(rewritten, expected);
    assert_eq!(expected.len(), 1040);
}

#[test]
fn kotlin_crlf_vector_has_crlf_only() {
    let root = fixture_root();
    let bytes = fs::read(root.join("expected/normal_crlf.sav")).unwrap();
    let text = String::from_utf8(bytes).unwrap();
    assert!(!text[3..].replace("\r\n", "").contains('\n'));
    assert!(text[3..].contains("\r\n"));
    let registry = load_registry(&root);
    let decoded = read_text(
        text.as_bytes(),
        &registry,
        TextFileKind::Normal,
        &TextReadOptions::default(),
    )
    .unwrap();
    let rewritten = write_text(
        &decoded,
        &registry,
        &TextWriteOptions {
            newline: "\r\n".to_string(),
            ..TextWriteOptions::default()
        },
    )
    .unwrap();
    assert_eq!(rewritten, text.into_bytes());
}

#[test]
fn kotlin_float_formatter_table_matches_rust() {
    let root = fixture_root();
    let table = read_text_file(&root.join("floats.tsv"));
    let mut rows = 0usize;
    for line in table.lines().skip(1) {
        let (bits_hex, expected) = line.split_once('\t').expect("float row");
        let bits = u64::from_str_radix(bits_hex, 16).expect("hex bits");
        let value = f64::from_bits(bits);
        assert_eq!(format_double_g(value, '.'), expected, "bits {bits_hex}");
        rows += 1;
    }
    assert_eq!(rows, 12);
}

#[test]
fn text_rejects_non_utf8_without_lossy_fallback() {
    let registry = TextRegistry::default();
    let mut bytes = b"1\n2\n".to_vec();
    bytes.extend_from_slice(&[0xB4, 0xEB, 0xFA, 0xCE, 0xFA]);
    let err = read_text(
        &bytes,
        &registry,
        TextFileKind::Normal,
        &TextReadOptions::default(),
    )
    .expect_err("CP932 must not be lossily decoded");
    assert_eq!(err.kind, ErrorKind::UnsupportedTextEncoding);

    // A UTF-8 BOM commits the decoder to strict UTF-8: CP932 bytes after the
    // BOM must be rejected rather than falling through to the CP932 branch
    // (DetectedTextDecoder.kt:44-45).
    let mut bom_then_cp932 = vec![0xEF, 0xBB, 0xBF];
    bom_then_cp932.extend_from_slice(&[0xB4, 0xEB, 0xFA, 0xCE, 0xFA]);
    let err = read_text(
        &bom_then_cp932,
        &registry,
        TextFileKind::Normal,
        &TextReadOptions::default(),
    )
    .expect_err("UTF-8 BOM must not fall through to CP932");
    assert_eq!(err.kind, ErrorKind::UnsupportedTextEncoding);
}

#[test]
fn unregistered_float_user_extensions_roundtrip() {
    let registry = TextRegistry::default();
    let vars = vec![
        TextEntry::FloatValue {
            key: "UF0".to_string(),
            value: -0.0,
        },
        TextEntry::FloatArray1 {
            key: "UF1".to_string(),
            values: vec![0.0, 1.5, -2.25],
        },
        TextEntry::FloatArray2 {
            key: "UF2".to_string(),
            dim0: 2,
            dim1: 2,
            values: vec![1.0, 0.0, 0.0, 4.5],
        },
        TextEntry::FloatArray3 {
            key: "UF3".to_string(),
            dim0: 2,
            dim1: 1,
            dim2: 2,
            values: vec![0.0, 2.5, 3.5, 0.0],
        },
    ];
    let data = TextSaveData {
        file_type: TextFileKind::Normal,
        unique_code: 77,
        script_version: 88,
        text: String::new(),
        characters: Vec::new(),
        variables: vars,
    };
    let opts = TextWriteOptions {
        segments: TextExtensionSegments::Float9,
        ..TextWriteOptions::default()
    };
    let bytes = write_text(&data, &registry, &opts).unwrap();
    let read_opts = TextReadOptions {
        segments: TextExtensionSegments::Float9,
        ..TextReadOptions::default()
    };
    let decoded = read_text(&bytes, &registry, TextFileKind::Normal, &read_opts)
        .expect("read Float9 user tail");
    let rewritten = write_text(&decoded, &registry, &opts).unwrap();
    assert_eq!(rewritten, bytes);
}
