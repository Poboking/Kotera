//! Replay evidence for the generated tables.
//!
//! Two independent checks:
//! 1. `generator_replay_check_is_clean` runs `tools/kernel-tables/gen_tables.py --check`
//!    (regenerates every module in memory and compares byte-for-byte with the
//!    committed Rust under `src/generated`).
//! 2. `tables_match_tsv_fixtures` re-parses the four live registry TSVs in plain
//!    Rust (no Python) and compares every field of every generated row.

use eratw_vm_tables::*;
use std::path::PathBuf;
use std::process::Command;

fn repo_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("..")
        .canonicalize()
        .expect("canonicalize eratw-android root")
}

fn fixture(name: &str) -> String {
    let path = repo_root()
        .join("tools")
        .join("erbcc-rs")
        .join("tests")
        .join("data")
        .join(name);
    std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()))
}

fn data_lines(text: &str) -> Vec<&str> {
    text.lines()
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .collect()
}

#[test]
fn source_manifest_lists_existing_inputs() {
    assert_eq!(SOURCE_MANIFEST.len(), 10);
    let root = repo_root();
    for (rel, sha) in SOURCE_MANIFEST {
        assert!(
            root.join(rel).is_file(),
            "manifest input missing on disk: {rel}"
        );
        assert_eq!(sha.len(), 64, "sha256 hex length for {rel}");
        assert!(sha.bytes().all(|b| b.is_ascii_hexdigit()));
    }
}

#[test]
fn generator_replay_check_is_clean() {
    let root = repo_root();
    let script = root.join("tools").join("kernel-tables").join("gen_tables.py");
    assert!(script.is_file(), "generator missing: {}", script.display());

    let mut candidates: Vec<(String, Vec<String>)> = Vec::new();
    if let Ok(py) = std::env::var("ERATW_PYTHON") {
        candidates.push((py, Vec::new()));
    }
    candidates.push(("python".into(), Vec::new()));
    candidates.push(("python3".into(), Vec::new()));
    candidates.push(("py".into(), vec!["-3".into()]));

    let (program, mut args) = candidates
        .into_iter()
        .find(|(p, a)| {
            Command::new(p)
                .args(a)
                .arg("--version")
                .output()
                .map(|o| o.status.success())
                .unwrap_or(false)
        })
        .expect("no Python 3 interpreter found (set ERATW_PYTHON)");

    args.push("-X".into());
    args.push("utf8".into());
    args.push(script.to_string_lossy().into_owned());
    args.push("--check".into());
    let out = Command::new(&program)
        .args(&args)
        .current_dir(&root)
        .output()
        .expect("spawn gen_tables.py");
    let stdout = String::from_utf8_lossy(&out.stdout);
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(
        out.status.success(),
        "gen_tables.py --check failed (status {:?})\nstdout: {stdout}\nstderr: {stderr}",
        out.status
    );
    assert!(
        stdout.contains("--check OK"),
        "unexpected generator output: {stdout}"
    );
}

#[test]
fn tables_match_tsv_fixtures() {
    // ---- opcodes.tsv ----
    let text = fixture("opcodes.tsv");
    let mut ops: Vec<(u16, String, String)> = Vec::new();
    let mut aliases: Vec<(String, u16, u16, String)> = Vec::new();
    let mut kinds: Vec<(String, u16, u16)> = Vec::new();
    for line in data_lines(&text) {
        let c: Vec<&str> = line.split('\t').collect();
        match c[0] {
            "opcode" => ops.push((
                c[1].parse().unwrap(),
                c[2].to_string(),
                c[3].to_string(),
            )),
            "alias" => aliases.push((
                c[1].to_string(),
                c[2].parse().unwrap(),
                c[3].parse().unwrap(),
                c[4].to_string(),
            )),
            "kind" => kinds.push((c[1].to_string(), c[2].parse().unwrap(), c[3].parse().unwrap())),
            other => panic!("unexpected opcodes.tsv tag {other}"),
        }
    }
    assert_eq!(ops.len(), OPCODES.len());
    for (i, (id, name, class)) in ops.iter().enumerate() {
        let row = &OPCODES[i];
        assert_eq!(row.id, *id);
        assert_eq!(row.name, name);
        assert_eq!(row.class.name(), class);
    }
    assert_eq!(aliases.len(), STATEMENT_ALIASES.len());
    for (i, (name, opcode, variant, canonical)) in aliases.iter().enumerate() {
        let row = &STATEMENT_ALIASES[i];
        assert_eq!(row.name, name);
        assert_eq!(row.opcode, *opcode);
        assert_eq!(row.variant, *variant);
        assert_eq!(row.canonical, canonical);
    }
    assert_eq!(kinds.len(), OPCODE_KIND_RANGES.len());
    for (i, (kind, lo, hi)) in kinds.iter().enumerate() {
        let row = &OPCODE_KIND_RANGES[i];
        assert_eq!(row.kind.name(), kind);
        assert_eq!((row.lo, row.hi), (*lo, *hi));
    }

    // ---- funcodes.tsv (whitespace-separated) ----
    let text = fixture("funcodes.tsv");
    let mut codes: Vec<(u16, String, String, u32, String)> = Vec::new();
    let mut byname: Vec<(String, String)> = Vec::new();
    let mut methods: Vec<String> = Vec::new();
    let mut vars: Vec<(String, String, String, u32, bool, bool)> = Vec::new();
    let mut funcs: Vec<(String, String, bool)> = Vec::new();
    for line in data_lines(&text) {
        let c: Vec<&str> = line.split_whitespace().collect();
        match c[0] {
            "code" => codes.push((
                c[1].parse().unwrap(),
                c[2].into(),
                c[3].into(),
                c[4].parse().unwrap(),
                c[5].into(),
            )),
            "byname" => byname.push((c[1].into(), c[2].into())),
            "method" => methods.push(c[1].into()),
            "var" => vars.push((
                c[1].into(),
                c[2].into(),
                c[3].into(),
                c[4].parse().unwrap(),
                c[5] == "1",
                c[6] == "1",
            )),
            "func" => funcs.push((c[1].into(), c[2].into(), c[3] == "1")),
            other => panic!("unexpected funcodes.tsv tag {other}"),
        }
    }
    assert_eq!(codes.len(), FUNCTION_CODES.len());
    for (i, (ordinal, name, arg_type, flag, kind)) in codes.iter().enumerate() {
        let row = &FUNCTION_CODES[i];
        assert_eq!(row.code.ordinal(), *ordinal);
        assert_eq!(row.code as usize, i);
        assert_eq!(row.name, name);
        assert_eq!(row.code.name(), name);
        assert_eq!(row.arg_type.name(), arg_type);
        assert_eq!(row.flag, *flag);
        assert_eq!(row.kind.name(), kind);
    }
    assert_eq!(byname.len(), FUNC_BY_NAME.len());
    for (i, (key, name)) in byname.iter().enumerate() {
        assert_eq!(FUNC_BY_NAME[i].key, key);
        assert_eq!(FUNC_BY_NAME[i].code.name(), name);
    }
    assert_eq!(methods.len(), METHOD_NAMES.len());
    for (i, m) in methods.iter().enumerate() {
        assert_eq!(METHOD_NAMES[i], m);
    }
    assert_eq!(vars.len(), BUILTIN_VARS.len());
    for (i, (key, name, ty, dim, is_chara, is_const)) in vars.iter().enumerate() {
        let row = &BUILTIN_VARS[i];
        assert_eq!(row.key, key);
        assert_eq!(row.name, name);
        assert_eq!(row.ty.name(), ty);
        assert_eq!(row.dimension, *dim);
        assert_eq!(row.is_character_data, *is_chara);
        assert_eq!(row.is_const, *is_const);
    }
    assert_eq!(funcs.len(), BUILTIN_FUNCS.len());
    for (i, (key, ty, can_float)) in funcs.iter().enumerate() {
        let row = &BUILTIN_FUNCS[i];
        assert_eq!(row.key, key);
        assert_eq!(row.ty.name(), ty);
        assert_eq!(row.can_return_float, *can_float);
    }

    // ---- builtins.tsv ----
    let text = fixture("builtins.tsv");
    let rows = data_lines(&text);
    assert_eq!(rows.len(), BUILTINS.len());
    for (i, line) in rows.iter().enumerate() {
        let c: Vec<&str> = line.split('\t').collect();
        assert_eq!(c.len(), 8, "builtins.tsv row width: {line}");
        let row = &BUILTINS[i];
        assert_eq!(row.name, c[0]);
        assert_eq!(row.ret_type.name(), c[1]);
        assert_eq!(row.min_args, c[2].parse::<i32>().unwrap());
        assert_eq!(row.max_args, c[3].parse::<i32>().unwrap());
        assert_eq!(row.omit_start, c[4].parse::<i32>().unwrap());
        match row.variadic {
            None => assert_eq!(c[5], "-"),
            Some(v) => {
                let p: Vec<i32> = c[5].split('/').map(|x| x.parse().unwrap()).collect();
                assert_eq!(p, vec![v.fixed_prefix, v.group_size, v.exact_form_args, v.min_group_args]);
            }
        }
        assert_eq!(row.placeholder, c[6] == "1");
        assert_eq!(row.needs_expr_args, c[7] == "1");
    }

    // ---- fold.tsv ----
    let text = fixture("fold.tsv");
    let rows = data_lines(&text);
    assert_eq!(rows.len(), FOLD_PROBES.len());
    for (i, line) in rows.iter().enumerate() {
        let c: Vec<&str> = line.split('\t').collect();
        assert_eq!(c.len(), 4, "fold.tsv row width: {line}");
        let row = &FOLD_PROBES[i];
        assert_eq!(row.fn_name, c[0]);
        assert_eq!(
            row.entry,
            match c[1] {
                "int" => FoldEntry::Int,
                "str" => FoldEntry::Str,
                other => panic!("bad fold entry {other}"),
            }
        );
        assert_eq!(row.args, c[2]);
        match row.result {
            FoldResult::Folded(v) => assert_eq!(c[3], format!("folded:{v}")),
            FoldResult::Null => assert_eq!(c[3], "null"),
            FoldResult::Throw(v) => assert_eq!(c[3], format!("throw:{v}")),
        }
    }
}
