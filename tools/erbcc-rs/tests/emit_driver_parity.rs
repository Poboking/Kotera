//! Lane A：跨 unit 装配相位定向闸。
//!
//! 三类边界必须过：① `defIndex` 乱序输入仍产出权威顺序的同一份字节；② 重复键当场报红，
//! 不用 `#dupN` 兜底；③ 事件成员 `key#defIndex` 与自身 defIndex 一致才被接受。
//! 真产物对拍复用 `rust-sidecar-fuzz/seed`（小语料）与可选全量档。

use std::path::{Path, PathBuf};

use erbcc_rs::emit_driver::{self, CompileBatch, EmitUnit};
use erbcc_rs::ir::{self, FuncInfo, Inst, Program};

fn fixture(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("tests/data/rust-sidecar-fuzz/seed/erbc.v1")
        .join(name)
}

fn synthetic_program() -> Program<'static> {
    let f = |name: &str, entry_pc: i32| FuncInfo {
        name: name.to_string().into(),
        entry_pc,
        arity: 0,
        slot_count: 1,
        labels: Vec::new(),
        param_names: Vec::new(),
    };
    Program {
        version: 2,
        strings: vec!["shared-str".into()],
        constants: vec![7],
        exprs: None,
        stmts: None,
        functions: vec![f("EVENT#10", 0), f("EVENT#11", 1)],
        entry_function: 0,
        global_slots: 0,
        code: vec![Inst::new(1, 0, 0, 0), Inst::new(2, 0, 0, 0)],
        lines: Some(vec![10, 11]),
        call_args: Vec::new(),
    }
}

fn batch_of(program: &Program<'static>, units: Vec<EmitUnit<'static>>) -> CompileBatch<'static> {
    CompileBatch { source: program.clone(), units, entry_function: program.entry_function }
}

#[test]
fn defindex_out_of_order_input_produces_canonical_bytes() {
    let p = synthetic_program();
    let canonical = p.encode().unwrap();
    let mut units = emit_driver::units_from_model(&p, None).unwrap();
    assert_eq!(units.len(), 2);
    units.reverse();
    let (out, bytes, report) = emit_driver::emit_batch(batch_of(&p, units)).unwrap();
    assert_eq!(bytes, canonical, "乱序输入按 defIndex 排序后必须回到同一份容器");
    assert!(report.same_as_source);
    assert_eq!(report.code_count, 2);
    assert_eq!(report.def_index_min, 0);
    assert_eq!(report.def_index_max, 1);
    // 共享池只装一份：串/常量没有在 unit 级复制。
    assert_eq!(out.strings, p.strings);
    assert_eq!(out.constants, p.constants);
}

#[test]
fn duplicate_sig_key_is_rejected() {
    let p = synthetic_program();
    let mut units = emit_driver::units_from_model(&p, None).unwrap();
    units[1].sig_key = units[0].sig_key.clone();
    let err = emit_driver::emit_batch(batch_of(&p, units)).unwrap_err();
    assert!(err.contains("签名键重复"), "重复键必须报红：{err}");
}

#[test]
fn event_member_keys_require_matching_defindex() {
    let p = synthetic_program();
    let mut units = emit_driver::units_from_model(&p, None).unwrap();
    units[0].def_index = 10;
    units[1].def_index = 11;
    assert_eq!(units[0].sig_key, "EVENT#10");
    let (_, _, report) = emit_driver::emit_batch(batch_of(&p, units.clone())).unwrap();
    assert_eq!(report.event_members, 2, "事件成员键应识别");

    let mut wrong = units;
    wrong[1].sig_key = "EVENT#999".into();
    assert_eq!(emit_driver::check_keys(&wrong).unwrap(), 1, "后缀不是自身 defIndex 不算事件成员");
}

#[test]
fn small_fixture_native_assembly_is_byte_identical() {
    let erbc = std::fs::read(fixture("program.erbc")).unwrap();
    let meta = std::fs::read(fixture("program.meta")).unwrap();
    let native = emit_driver::emit_native(&erbc, &meta).unwrap();
    assert!(native.report.same_as_source, "按 defIndex 重装的容器 != 桥写容器");
    assert!(native.erbc_same_as_bridge, "program.erbc 逐字节应相等");
    assert!(native.meta_same_as_bridge, "program.meta 逐字节应相等");
    assert_eq!(native.report.unit_count, ir::decode(&erbc).unwrap().functions.len());
    assert!(!native.stmt_idx.is_empty(), "同一批模型应能派生 stmt.idx");
}

#[test]
fn compile_args_accept_native_flag_without_changing_kotlin_usage() {
    let corpus = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("tests/data/rust-sidecar-fuzz/corpus/ERB");
    let args = vec![
        "--corpus".to_string(), corpus.to_string_lossy().into_owned(),
        "--out".to_string(), "build/native-test".to_string(),
        "--native".to_string(),
    ];
    let parsed = erbcc_rs::cmd_compile::parse_args(&args).unwrap();
    assert!(parsed.native);
    assert_eq!(parsed.limit, None);
    let plain = erbcc_rs::cmd_compile::parse_args(&args[..4]).unwrap();
    assert!(!plain.native, "缺省仍走 JVM 桥写产物（对照腿）");
}

#[test]
fn cross_unit_gap_is_rejected_not_silently_padded() {
    let p = synthetic_program();
    let mut units = emit_driver::units_from_model(&p, None).unwrap();
    units[1].func.entry_pc = 5;
    let err = emit_driver::emit_batch(batch_of(&p, units)).unwrap_err();
    assert!(err.contains("区间不连续"), "缺 unit 不许补空档：{err}");
}

#[test]
#[ignore = "全量档：ERBCC_RS_FULL_EMIT=1 且共享根产物在位时才跑"]
fn full_artifact_native_assembly_when_enabled() {
    if std::env::var("ERBCC_RS_FULL_EMIT").as_deref() != Ok("1") {
        return;
    }
    let dir = Path::new("/nonexistent/work-root/eratw-android/tools/erbcc/build/erbc-out/erbc.v1");
    let erbc = std::fs::read(dir.join("program.erbc")).unwrap();
    let meta = std::fs::read(dir.join("program.meta")).unwrap();
    let native = emit_driver::emit_native(&erbc, &meta).unwrap();
    assert!(native.report.same_as_source);
    assert!(native.erbc_same_as_bridge);
    assert!(native.meta_same_as_bridge);
}
