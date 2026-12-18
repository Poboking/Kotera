//! Row-level oracle against Kotlin `SaveFormat.read(bytes, keepKey, emKeepKey)`
//! and `SaveFormat.encodePayload`.
//!
//! Vectors live in `fixtures/kernel-vectors/save-m4b/` and are produced by
//! `core-vm` jvmTest `SaveM4bFilterVectorsTest.kt` (see its header for the rule
//! DSL). Each row checks: decoded kept counts, dropped-key reports, unclaimed
//! raw slices (top-level, character buckets with phase, EM), byte-exact
//! re-encoded payload, and a re-decode round trip of the encoded container.

use std::fs;
use std::path::{Path, PathBuf};

use eratw_vm_save::{
    decode_filtered, encode_filtered, encode_filtered_payload, BinaryBody, CharacterItem,
    CharaBucket, CharaPhase, FilteredSave, Limits, ReadFilters, SaveString, UnclaimedCharaEntry,
};

const COLUMNS: usize = 19;

fn fixture_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../fixtures/kernel-vectors/save-m4b")
        .canonicalize()
        .expect("save-m4b fixture directory missing")
}

struct Row {
    name: String,
    kind: String,
    compressed: bool,
    keep_rule: String,
    em_rule: String,
    input: Vec<u8>,
    expected_payload: Vec<u8>,
    fields: Vec<String>,
}

fn load_rows() -> Vec<Row> {
    let root = fixture_dir();
    let manifest = fs::read_to_string(root.join("manifest.tsv")).expect("manifest.tsv missing");
    let mut rows = Vec::new();
    for line in manifest.lines() {
        if line.trim().is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), COLUMNS, "column count for line: {line}");
        let name = cols[0].to_string();
        let input = fs::read(root.join("inputs").join(format!("{name}.sav")))
            .unwrap_or_else(|e| panic!("input for {name} missing: {e}"));
        let expected_payload = fs::read(root.join("expected").join(format!("{name}.payload.bin")))
            .unwrap_or_else(|e| panic!("expected payload for {name} missing: {e}"));
        assert_eq!(
            cols[5].parse::<usize>().unwrap(),
            input.len(),
            "input_len column for {name}"
        );
        assert_eq!(
            cols[7].parse::<usize>().unwrap(),
            expected_payload.len(),
            "payload_len column for {name}"
        );
        assert_eq!(cols[6].len(), 64, "input_sha256 column for {name}");
        assert_eq!(cols[8].len(), 64, "payload_sha256 column for {name}");
        rows.push(Row {
            name,
            kind: cols[1].to_string(),
            compressed: cols[2].parse::<bool>().unwrap(),
            keep_rule: cols[3].to_string(),
            em_rule: cols[4].to_string(),
            input,
            expected_payload,
            fields: cols[9..].iter().map(|s| s.to_string()).collect(),
        });
    }
    rows
}

fn parse_rule(spec: &str) -> Option<Box<dyn Fn(&str) -> bool>> {
    if spec == "-" {
        return None;
    }
    let mut allows = Vec::new();
    let mut denies = Vec::new();
    for raw in spec.split(';') {
        match raw.strip_prefix('!') {
            Some(deny) => denies.push(deny.to_string()),
            None => allows.push(raw.to_string()),
        }
    }
    assert!(!allows.is_empty(), "rule needs an allow clause: {spec}");
    Some(Box::new(move |key: &str| {
        allows.iter().any(|c| match_clause(c, key)) && !denies.iter().any(|c| match_clause(c, key))
    }))
}

fn match_clause(clause: &str, key: &str) -> bool {
    match clause {
        "all" => return true,
        "none" => return false,
        "even" => return key.encode_utf16().count() % 2 == 0,
        "odd" => return key.encode_utf16().count() % 2 == 1,
        _ => {}
    }
    let (op, rest) = clause
        .split_once(':')
        .unwrap_or_else(|| panic!("bad clause: {clause}"));
    let values: Vec<&str> = rest.split('|').collect();
    match op {
        "exact" => values.iter().any(|v| *v == key),
        "prefix" => values.iter().any(|v| key.starts_with(v)),
        "contains" => values.iter().any(|v| key.contains(v)),
        other => panic!("bad clause op: {other}"),
    }
}

fn with_filters<R>(
    keep: &Option<Box<dyn Fn(&str) -> bool>>,
    em: &Option<Box<dyn Fn(&str) -> bool>>,
    f: impl FnOnce(ReadFilters<'_>) -> R,
) -> R {
    let filters = ReadFilters {
        keep_key: keep.as_ref().map(|p| &**p as &dyn Fn(&str) -> bool),
        em_keep_key: em.as_ref().map(|p| &**p as &dyn Fn(&str) -> bool),
    };
    f(filters)
}

fn to_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0F) as usize] as char);
    }
    out
}

fn join_keys(keys: &[SaveString]) -> String {
    keys.iter()
        .map(|k| k.to_string_lossy())
        .collect::<Vec<_>>()
        .join(",")
}

fn join_slices(entries: &[eratw_vm_save::UnclaimedEntry]) -> String {
    entries
        .iter()
        .map(|e| format!("{}:{}", e.key.to_string_lossy(), to_hex(&e.bytes)))
        .collect::<Vec<_>>()
        .join(";")
}

fn render_buckets(buckets: &[CharaBucket]) -> String {
    buckets
        .iter()
        .map(|bucket| {
            let entries = bucket
                .entries
                .iter()
                .map(|e| {
                    let phase = match e.phase {
                        CharaPhase::System => "S",
                        CharaPhase::User => "U",
                    };
                    format!("{}@{phase}@{}", e.key.to_string_lossy(), to_hex(&e.bytes))
                })
                .collect::<Vec<_>>()
                .join(",");
            format!("{}={entries}", bucket.no)
        })
        .collect::<Vec<_>>()
        .join("|")
}

fn kept_chara_entries(body: &BinaryBody) -> (usize, usize, usize, usize) {
    let count_entries = |characters: &[eratw_vm_save::CharacterBlock]| {
        characters
            .iter()
            .map(|block| {
                block
                    .items
                    .iter()
                    .filter(|item| matches!(item, CharacterItem::Entry(_)))
                    .count()
            })
            .sum::<usize>()
    };
    match body {
        BinaryBody::Normal {
            characters,
            variables,
            em_data,
            ..
        } => (
            variables.len(),
            em_data.len(),
            characters.len(),
            count_entries(characters),
        ),
        BinaryBody::Global {
            variables, em_data, ..
        } => (variables.len(), em_data.len(), 0, 0),
        BinaryBody::Var { variables, .. } => (variables.len(), 0, 0, 0),
        BinaryBody::CharVar { characters, .. } => {
            (0, 0, characters.len(), count_entries(characters))
        }
    }
}

fn state_fields(filtered: &FilteredSave) -> Vec<String> {
    let (kept_vars, kept_em, kept_blocks, kept_entries) = kept_chara_entries(&filtered.save.body);
    vec![
        kept_vars.to_string(),
        kept_em.to_string(),
        kept_blocks.to_string(),
        kept_entries.to_string(),
        join_keys(&filtered.dropped_variables),
        join_keys(&filtered.dropped_character_variables),
        join_slices(&filtered.unclaimed_variables),
        render_buckets(&filtered.unclaimed_character_variables),
        join_keys(&filtered.unclaimed_character_dropped_keys),
        join_slices(&filtered.unclaimed_em_data),
    ]
}

fn decode_row(row: &Row) -> (FilteredSave, Vec<u8>) {
    let keep = parse_rule(&row.keep_rule);
    let em = parse_rule(&row.em_rule);
    with_filters(&keep, &em, |filters| {
        let filtered = decode_filtered(&row.input, Limits::default(), filters)
            .unwrap_or_else(|e| panic!("decode_filtered failed for {}: {e}", row.name));
        assert_eq!(
            filtered.save.compressed, row.compressed,
            "compressed flag for {}",
            row.name
        );
        let expected_kind = match row.kind.as_str() {
            "NORMAL" => 0u8,
            "GLOBAL" => 1,
            "VAR" => 2,
            "CHARVAR" => 3,
            other => panic!("unknown kind {other}"),
        };
        assert_eq!(filtered.save.file_type(), expected_kind, "file_type for {}", row.name);
        let payload = encode_filtered_payload(&filtered);
        (filtered, payload)
    })
}

#[test]
fn kotlin_filter_vectors_match() {
    let rows = load_rows();
    assert!(rows.len() >= 8, "expected at least 8 oracle rows");
    for name in [
        "normal_filter",
        "normal_gzip",
        "global_filter",
        "var_filter",
        "charvar_filter",
        "none_filter",
        "em_only",
        "real_save03_filter",
        "real_save03_full",
    ] {
        assert!(
            rows.iter().any(|r| r.name == name),
            "missing fixture case {name}"
        );
    }
    for row in &rows {
        let (filtered, payload) = decode_row(row);
        assert_eq!(
            payload, row.expected_payload,
            "payload bytes differ from Kotlin encodePayload for {}",
            row.name
        );
        let actual = state_fields(&filtered);
        for (idx, (got, want)) in actual.iter().zip(row.fields.iter()).enumerate() {
            assert_eq!(got, want, "manifest column {} for {} differs", idx + 9, row.name);
        }
        // Re-decode our encoded container (gzip when compressed=true) and check
        // the filtered state and payload survive a Kotlin-style write/read loop.
        let keep = parse_rule(&row.keep_rule);
        let em = parse_rule(&row.em_rule);
        with_filters(&keep, &em, |filters| {
            let encoded = encode_filtered(&filtered);
            if row.compressed {
                assert_eq!(
                    &encoded[..8],
                    &eratw_vm_save::MAGIC_GZIP.to_le_bytes(),
                    "gzip container magic for {}",
                    row.name
                );
                assert_eq!(
                    &encoded[16..26],
                    &[0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0, 0x0a],
                    "gzip member header for {}",
                    row.name
                );
            } else {
                assert_eq!(
                    &encoded[..8],
                    &eratw_vm_save::MAGIC_PLAIN.to_le_bytes(),
                    "plain magic for {}",
                    row.name
                );
            }
            let again = decode_filtered(&encoded, Limits::default(), filters)
                .unwrap_or_else(|e| panic!("re-decode failed for {}: {e}", row.name));
            assert_eq!(
                encode_filtered_payload(&again),
                row.expected_payload,
                "round-trip payload differs for {}",
                row.name
            );
            // 注意：整份 state 不要求跨重写保持不变——被拒块（缺 NO / 重复 NO / 撞车 NO）的
            // 原始切片本来就不进写回（Kotlin `writeCharaBlock` 只写桶映射），重读后其
            // rejected 列表自然为空；payload 幂等才是重写的不变量。
            let _ = &again;
        });
    }
}

#[test]
fn none_filter_keeps_payload_byte_identical() {
    let rows = load_rows();
    let row = rows
        .iter()
        .find(|r| r.name == "none_filter")
        .expect("none_filter case");
    let (filtered, payload) = decode_row(row);
    assert!(filtered.dropped_variables.is_empty());
    assert!(filtered.dropped_character_variables.is_empty());
    assert!(filtered.unclaimed_variables.is_empty());
    assert!(filtered.unclaimed_character_variables.is_empty());
    assert!(filtered.unclaimed_character_dropped_keys.is_empty());
    assert!(filtered.unclaimed_em_data.is_empty());
    // Unfiltered plain container payload starts right after its 16-byte header.
    assert_eq!(payload, row.input[16..]);
}

fn entry_bytes_of(filtered: &FilteredSave, no: i64, key: &str) -> (Vec<u8>, CharaPhase) {
    let bucket = filtered.bucket_for(no).expect("bucket present");
    let entry = bucket
        .iter()
        .find(|e| e.key.to_string_lossy() == key)
        .unwrap_or_else(|| panic!("slice {key} missing in bucket {no}"));
    (entry.bytes.clone(), entry.phase)
}

fn container_from_payload(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(16 + payload.len());
    out.extend_from_slice(&eratw_vm_save::MAGIC_PLAIN.to_le_bytes());
    out.extend_from_slice(&eratw_vm_save::VERSION.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes());
    out.extend_from_slice(payload);
    out
}

fn find_block_index(filtered: &FilteredSave, no: i64) -> usize {
    match &filtered.save.body {
        BinaryBody::Normal { characters, .. } => characters
            .iter()
            .position(|block| {
                let no_key: Vec<_> = block
                    .items
                    .iter()
                    .filter_map(|item| match item {
                        CharacterItem::Entry(e) if e.key.to_string_lossy() == "NO" => Some(e),
                        _ => None,
                    })
                    .collect();
                no_key.len() == 1
                    && no_key[0].tag == 0
                    && no_key[0].value == [no as u8]
            })
            .expect("block with NO present"),
        _ => panic!("expected NORMAL body"),
    }
}

#[test]
fn encode_synthesizes_separator_before_user_slice() {
    let rows = load_rows();
    let row = rows.iter().find(|r| r.name == "normal_filter").unwrap();
    let (mut filtered, _) = decode_row(row);
    let (user_bytes, phase) = entry_bytes_of(&filtered, 10, "OLD_USR");
    assert_eq!(phase, CharaPhase::User);
    assert_eq!(user_bytes[0], 16, "raw slice starts with StrValue tag 16");

    // NO=20 block was written without a separator and carried no rejected
    // entries; attach a USER-phase slice to its bucket. Encoding must add a
    // 0xFD separator before the slice so a later read keeps the user phase.
    let block_index = find_block_index(&filtered, 20);
    let target_no = 20i64;
    filtered.unclaimed_character_variables.push(CharaBucket {
        no: target_no,
        entries: vec![UnclaimedCharaEntry {
            key: SaveString::from_str("OLD_USR"),
            bytes: user_bytes.clone(),
            phase: CharaPhase::User,
        }],
    });

    let payload = encode_filtered_payload(&filtered);
    let decoded = decode_filtered(
        &container_from_payload(&payload),
        Limits::default(),
        ReadFilters::none(),
    )
    .expect("encoded payload decodes");
    let blocks = match &decoded.save.body {
        BinaryBody::Normal { characters, .. } => characters,
        _ => panic!("normal body"),
    };
    let block = &blocks[block_index];
    let keys: Vec<String> = block
        .items
        .iter()
        .map(|item| match item {
            CharacterItem::Separator => "<SEP>".to_string(),
            CharacterItem::Entry(e) => e.key.to_string_lossy(),
        })
        .collect();
    assert_eq!(keys, vec!["NO", "KEEP_ONLY", "<SEP>", "OLD_USR"]);

    // Reverse proof: without adding the slice, the same block has no separator.
    let (plain, _) = decode_row(row);
    let payload0 = encode_filtered_payload(&plain);
    let decoded0 = decode_filtered(
        &container_from_payload(&payload0),
        Limits::default(),
        ReadFilters::none(),
    )
    .unwrap();
    let keys0: Vec<String> = match &decoded0.save.body {
        BinaryBody::Normal { characters, .. } => characters[block_index]
            .items
            .iter()
            .map(|item| match item {
                CharacterItem::Separator => "<SEP>".to_string(),
                CharacterItem::Entry(e) => e.key.to_string_lossy(),
            })
            .collect(),
        _ => panic!("normal body"),
    };
    assert_eq!(keys0, vec!["NO", "KEEP_ONLY"]);
}

#[test]
fn encode_places_system_slice_at_block_tail_without_separator() {
    let rows = load_rows();
    let row = rows.iter().find(|r| r.name == "normal_filter").unwrap();
    let (mut filtered, _) = decode_row(row);
    let (sys_bytes, phase) = entry_bytes_of(&filtered, 10, "OLD_SYS");
    assert_eq!(phase, CharaPhase::System);
    let block_index = find_block_index(&filtered, 20);
    filtered.unclaimed_character_variables.push(CharaBucket {
        no: 20,
        entries: vec![UnclaimedCharaEntry {
            key: SaveString::from_str("OLD_SYS"),
            bytes: sys_bytes,
            phase: CharaPhase::System,
        }],
    });
    let payload = encode_filtered_payload(&filtered);
    let decoded = decode_filtered(
        &container_from_payload(&payload),
        Limits::default(),
        ReadFilters::none(),
    )
    .unwrap();
    let keys: Vec<String> = match &decoded.save.body {
        BinaryBody::Normal { characters, .. } => characters[block_index]
            .items
            .iter()
            .map(|item| match item {
                CharacterItem::Separator => "<SEP>".to_string(),
                CharacterItem::Entry(e) => e.key.to_string_lossy(),
            })
            .collect(),
        _ => panic!("normal body"),
    };
    assert_eq!(keys, vec!["NO", "KEEP_ONLY", "OLD_SYS"]);
}

#[test]
fn reverse_proof_flipped_payload_and_predicate_go_red() {
    let rows = load_rows();
    let row = rows.iter().find(|r| r.name == "normal_filter").unwrap();
    let (filtered, payload) = decode_row(row);
    assert_eq!(payload, row.expected_payload);

    // 1) Flip a payload byte -> exact-byte assertion must fail.
    let mut corrupted = row.expected_payload.clone();
    let mid = corrupted.len() / 2;
    corrupted[mid] ^= 0x01;
    assert_ne!(payload, corrupted, "flipped payload byte must differ");

    // 2) Loosen the predicate to `all` -> kept OLD_* entries come back into the
    //    known sections, dropped reports empty out, and the payload changes.
    let keep_all = parse_rule("all");
    let em_all = parse_rule("all");
    with_filters(&keep_all, &em_all, |filters| {
        let loose = decode_filtered(&row.input, Limits::default(), filters).unwrap();
        assert!(loose.dropped_variables.is_empty());
        assert!(loose.dropped_character_variables.is_empty());
        assert!(loose.unclaimed_variables.is_empty());
        assert!(loose.unclaimed_character_variables.is_empty());
        assert!(loose.unclaimed_em_data.is_empty());
        assert_ne!(state_fields(&loose), row.fields, "state must differ from oracle");
        assert_ne!(
            encode_filtered_payload(&loose),
            row.expected_payload,
            "payload must differ from oracle under loosened predicate"
        );
        // The loose payload retains every original record and decodes cleanly.
        let again = decode_filtered(&encode_filtered(&loose), Limits::default(), filters).unwrap();
        assert_eq!(
            encode_filtered_payload(&again),
            encode_filtered_payload(&loose)
        );
        let _ = filtered.clone();
    });
}
