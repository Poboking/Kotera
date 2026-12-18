//! Kotlin `VariableStore` → Rust `eratw-vm-store` 变量/字符串 oracle 回放。
//!
//! 夹具：`eratw-android/fixtures/kernel-vectors/vars/var_vectors.tsv`，由
//! `com.eratw.port.kernel.VarVectorsCapture`（core-vm-testkit）在 JVM 参考实现上生成。
//! 系统变量名在 Kotlin 侧为 `DAY`/`TALENT` 等真实名，Rust 侧合成名为 `INT1_0` 等，
//! 通过同目录 `system_name_map.tsv` 重命名本测试自建的 `system_defs()` 副本；
//! 不改动共享 store 注册表。
//!
//! 3 个原 skip 已解锁（浮点 `WF`/`RF`、CSV 初始空串、ITEMPRICE 写保护）。
//! 夹具 TSV 保持只读：其中 3 行仍带 Kotlin 捕获期写的 `skip-unsupported-*` 标签
//! （Kotlin 侧缺口，非 Rust 缺口）。本测试对且仅对这 3 个已实现 id 忽略 skip 标签并执行，
//! 未知 skip 行仍计入 skipped；精确断言：unlocked == 3 个已知缺口、skipped 集合为空。

use eratw_vm_store::{
    make_def, system_defs, ErbReal, ErbStr, Storage, StoreFault, VarDef, VariableStore,
};
use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;

#[derive(Debug)]
struct Decl {
    name: String,
    storage: String,
    dims: Vec<u32>,
}

fn fixtures_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../fixtures/kernel-vectors/vars")
}

fn parse_hex_units(hex: &str) -> Vec<u16> {
    assert!(hex.len() % 4 == 0, "hex length not divisible by 4: {hex:?}");
    hex.as_bytes()
        .chunks(4)
        .map(|c| {
            let lo = u8::from_str_radix(
                std::str::from_utf8(&c[0..2]).expect("hex ascii"),
                16,
            )
            .expect("hex byte");
            let hi = u8::from_str_radix(
                std::str::from_utf8(&c[2..4]).expect("hex ascii"),
                16,
            )
            .expect("hex byte");
            u16::from_le_bytes([lo, hi])
        })
        .collect()
}

fn units_hex(units: &[u16]) -> String {
    let mut out = String::with_capacity(units.len() * 4);
    for u in units {
        use std::fmt::Write;
        let _ = write!(&mut out, "{:02x}{:02x}", (*u & 0xff) as u8, (*u >> 8) as u8);
    }
    out
}

fn storage_from(s: &str) -> Storage {
    match s {
        "GInt1" => Storage::GInt1,
        "GInt2" => Storage::GInt2,
        "GInt3" => Storage::GInt3,
        "GStr1" => Storage::GStr1,
        "CInt1" => Storage::CInt1,
        "CInt2" => Storage::CInt2,
        "CStr1" => Storage::CStr1,
        "Float1" => Storage::Float1,
        other => panic!("unsupported user storage in decl: {other}"),
    }
}

fn parse_decls(cell: &str) -> Vec<Decl> {
    if cell == "-" || cell.is_empty() {
        return Vec::new();
    }
    cell.split('|')
        .map(|d| {
            let p: Vec<&str> = d.split(':').collect();
            assert_eq!(p.len(), 4, "decl fields: {d}");
            assert_eq!(p[0], "U", "decl prefix: {d}");
            let dims = p[3]
                .split(',')
                .map(|x| x.parse::<u32>().expect("dim"))
                .collect::<Vec<_>>();
            Decl {
                name: p[1].to_string(),
                storage: p[2].to_string(),
                dims,
            }
        })
        .collect()
}

fn next_index(defs: &[VarDef], st: Storage) -> u16 {
    defs.iter()
        .filter(|d| d.storage == st)
        .map(|d| d.index)
        .max()
        .map(|m| m + 1)
        .unwrap_or(0)
}

fn fault_tag(e: &StoreFault) -> &'static str {
    match e {
        StoreFault::CharaOor { .. } => "CharaOor",
        StoreFault::Oor { .. } => "Oor",
        StoreFault::Undefined { .. } => "Undefined",
        StoreFault::Forbid { .. } => "Forbid",
        StoreFault::ArgCount { .. } => "ArgCount",
        StoreFault::NotWritable { .. } => "NotWritable",
        StoreFault::NotInt { .. } => "NotInt",
        StoreFault::NotStr { .. } => "NotStr",
        _ => "Other",
    }
}

enum Outcome {
    Int(i64),
    Str(Vec<u16>),
    Real(u64),
    Done,
}

fn run_case(defs: Vec<VarDef>, steps_cell: &str, case_id: &str) {
    let mut store = VariableStore::from_defs(defs, 2);
    for (n, raw) in steps_cell.split('|').enumerate() {
        let (body, fault) = match raw.split_once('!') {
            Some((b, f)) => {
                let (tag, msg_hex) = f.split_once(':').unwrap_or_else(|| {
                    panic!("{case_id} step#{n}: bad fault encoding {raw:?}")
                });
                (b, Some((tag, parse_hex_units(msg_hex))))
            }
            None => (raw, None),
        };
        let (op, name, idx, rhs) = if body == "RESET" {
            ("RESET", "", Vec::new(), "")
        } else {
            let (lhs, rhs) = body.split_once('=').unwrap_or((body, ""));
            let open = lhs
                .find('(')
                .unwrap_or_else(|| panic!("{case_id} step#{n}: missing '(' in {raw:?}"));
            let close = lhs
                .rfind(')')
                .unwrap_or_else(|| panic!("{case_id} step#{n}: missing ')' in {raw:?}"));
            let op = &lhs[..open];
            let inner = &lhs[open + 1..close];
            let mut parts = inner.split(',');
            let name = parts.next().unwrap_or("");
            let idx = parts
                .map(|x| x.parse::<i64>().expect("step index"))
                .collect::<Vec<_>>();
            (op, name, idx, rhs)
        };
        let outcome: Result<Outcome, StoreFault> = match op {
            "WI" => store
                .write_int(name, &idx, rhs.parse::<i64>().expect("WI rhs"))
                .map(|_| Outcome::Done),
            "RI" => store.read_int(name, &idx).map(Outcome::Int),
            "WS" => {
                let units = parse_hex_units(rhs);
                store
                    .write_str(name, &idx, &ErbStr::from_units(&units))
                    .map(|_| Outcome::Done)
            }
            "RS" => store.read_str(name, &idx).map(|s| Outcome::Str(s.units().to_vec())),
            "WIR" => store
                .write_int_rt(name, &idx, rhs.parse::<i64>().expect("WIR rhs"))
                .map(|_| Outcome::Done),
            "RIR" => store.read_int_rt(name, &idx).map(Outcome::Int),
            "WSR" => {
                let units = parse_hex_units(rhs);
                store
                    .write_str_rt(name, &idx, &ErbStr::from_units(&units))
                    .map(|_| Outcome::Done)
            }
            "RSR" => store.read_str_rt(name, &idx).map(|s| Outcome::Str(s.units().to_vec())),
            "WF" => {
                // `WF(UF1,idx)=bits_hex`（`VarVectorsCapture.kt:325-393`→`st.writeFloat`）。
                let bits = u64::from_str_radix(rhs, 16)
                    .unwrap_or_else(|_| panic!("{case_id} step#{n}: WF rhs hex bits {rhs:?}"));
                store
                    .write_real(name, &idx, ErbReal::from_bits(bits))
                    .map(|_| Outcome::Done)
            }
            "RF" => store.read_real(name, &idx).map(|v| Outcome::Real(v.bits())),
            "AIR" => {
                let delta = rhs.parse::<i64>().expect("AIR delta");
                // 返回值不在 TSV 中单独编码；后续 RIR 步骤核验落盘值。
                store.add_assign_int_rt(name, &idx, delta).map(Outcome::Int)
            }
            "RESET" => {
                store.reset_values();
                Ok(Outcome::Done)
            }
            other => panic!("{case_id} step#{n}: unsupported op {other}"),
        };

        match (outcome, fault) {
            (Err(e), Some((want_tag, want_msg))) => {
                assert_eq!(
                    fault_tag(&e), want_tag,
                    "{case_id} step#{n} {raw}: fault class mismatch (err={e})"
                );
                let got_msg: Vec<u16> = e.to_string().encode_utf16().collect();
                assert_eq!(
                    units_hex(&got_msg), units_hex(&want_msg),
                    "{case_id} step#{n} {raw}: error text mismatch: got={} ({:x?})",
                    e, got_msg
                );
            }
            (Err(e), None) => panic!("{case_id} step#{n} {raw}: unexpected fault {e}"),
            (Ok(_), Some((want_tag, want_msg))) => panic!(
                "{case_id} step#{n} {raw}: expected {want_tag} {:x?}, got success",
                want_msg
            ),
            (Ok(o), None) => match (op, o) {
                ("RI" | "RIR", Outcome::Int(got)) => {
                    let want = rhs.parse::<i64>().expect("read want");
                    assert_eq!(got, want, "{case_id} step#{n} {raw}: read int mismatch");
                }
                ("AIR", Outcome::Int(_)) => {}
                ("RS" | "RSR", Outcome::Str(got)) => {
                    let want = parse_hex_units(rhs);
                    assert_eq!(
                        units_hex(&got), units_hex(&want),
                        "{case_id} step#{n} {raw}: read str mismatch"
                    );
                }
                ("RF", Outcome::Real(got)) => {
                    let want = u64::from_str_radix(rhs, 16).expect("read real bits want");
                    assert_eq!(got, want, "{case_id} step#{n} {raw}: read real bits mismatch");
                }
                ("RESET", Outcome::Done) => {}
                ("WI" | "WS" | "WIR" | "WSR" | "WF", Outcome::Done) => {}
                _ => panic!("{case_id} step#{n} {raw}: outcome shape mismatch"),
            },
        }
    }
}

fn compose_defs(decls: &[Decl]) -> Vec<VarDef> {
    let map_text = fs::read_to_string(fixtures_dir().join("system_name_map.tsv"))
        .expect("read system_name_map.tsv");
    let mut rename: HashMap<String, String> = HashMap::new();
    for line in map_text.lines() {
        if line.starts_with('#') || line.trim().is_empty() {
            continue;
        }
        let (kotlin, rust) = line.split_once('\t').expect("map row has tab");
        rename.insert(rust.to_string(), kotlin.to_string());
    }
    let mut defs = system_defs();
    for d in &mut defs {
        if let Some(k) = rename.get(&d.name) {
            d.name = k.clone();
        }
    }
    for decl in decls {
        let st = storage_from(&decl.storage);
        let idx = next_index(&defs, st);
        defs.push(make_def(decl.name.clone(), st, idx, &decl.dims, true));
    }
    defs
}

#[test]
fn variable_store_kotlin_oracle_replay() {
    const UNLOCKED_GAPS: [&str; 3] = [
        "float_user_dense_skip",
        "csv_read_initial_skip",
        "int1_ITEMPRICE_readonly_skip",
    ];
    let dir = fixtures_dir();
    let tsv = fs::read_to_string(dir.join("var_vectors.tsv")).expect("read var_vectors.tsv");
    let mut total = 0usize;
    let mut executed = 0usize;
    let mut skipped: Vec<String> = Vec::new();
    let mut unlocked: Vec<String> = Vec::new();
    for (ln, line) in tsv.lines().enumerate() {
        if line.starts_with('#') || line.trim().is_empty() || line.starts_with("case_id\t") {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 5, "line {} has {} columns", ln + 1, cols.len());
        let case_id = cols[0];
        let tags = cols[1];
        total += 1;
        if tags
            .split(',')
            .any(|t| t.starts_with("skip-unsupported-") || t == "skip")
        {
            if UNLOCKED_GAPS.contains(&case_id) {
                unlocked.push(case_id.to_string());
            } else {
                skipped.push(case_id.to_string());
                continue;
            }
        }
        let decls = parse_decls(cols[2]);
        let defs = compose_defs(&decls);
        run_case(defs, cols[3], case_id);
        executed += 1;
    }
    println!(
        "VAR ORACLE: total={total} executed={executed} skipped={} ({:?}) unlocked_gaps={} ({:?})",
        skipped.len(),
        skipped,
        unlocked.len(),
        unlocked
    );
    assert!(
        total >= 200,
        "oracle fixture too small: {total} cases (need >=200)"
    );
    assert!(executed > 0, "nothing executed");
    // 三个原 gap 已由 semantics 修复关闭；精确集合必须为空。
    let expected_gaps: Vec<String> = Vec::new();
    let mut got = skipped.clone();
    got.sort();
    assert_eq!(
        got, expected_gaps,
        "skip set must be empty: every fixture case executes"
    );
    let mut got_unlocked = unlocked.clone();
    got_unlocked.sort();
    let mut want_unlocked = UNLOCKED_GAPS.map(str::to_string);
    want_unlocked.sort();
    assert_eq!(
        got_unlocked, want_unlocked,
        "the three legacy Kotlin gap cases must all be executed now"
    );
}
