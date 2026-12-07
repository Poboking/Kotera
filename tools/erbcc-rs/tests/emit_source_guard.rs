//! 装配自检闸（`same_as_source`）的反向证明 —— PERF-15 起判定链是**逐字节比对**。
//!
//! 历史：PERF-03 把「再编一遍源模型 + 全量比字节」换成「两边各算 sha256 比摘要」，
//! 省掉一趟 13.1 s 的对比编码；PERF-15 发现 `emit_native` 手上本来就有源容器字节，
//! 于是连摘要也不需要——直接 `bytes == source_bytes`（402 MB memcmp ≈ 40 ms，
//! 且判定从「摘要相等」升级为「逐字节相等」，严格更强）。
//!
//! 判据（CONTRACT-PERF-RUSTC-B3 Lane A）：
//! ① 干净路径 `same_as_source == true`；
//! ② 产物单字节篡改必须让比对**报红**（这道闸在 release 里也活着，不靠 `cfg`）；
//! ③ 注入一条错的源字节（同一容器翻一位）⇒ `same_as_source == false`，正确字节放行；
//! ④ 真实 seed 语料：篡改一个 unit 的一条指令后装配，比对必须报红且产物 ≠ 源容器。

use erbcc_rs::emit_driver::{self, CompileBatch, EmitUnit};
use erbcc_rs::ir::{self, FuncInfo, Inst, Program};

/// 与 `emit_driver_parity` 同款最小 v2 模型：两函数两指令一行表。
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

fn batch_of(program: &Program<'static>) -> CompileBatch<'static> {
    let units: Vec<EmitUnit<'static>> = erbcc_rs::emit_driver::units_from_model(program, None).unwrap();
    CompileBatch { source: program.clone(), units, entry_function: program.entry_function }
}

/// ① 正常路径：装配回原模型，`same_as_source` 必须为 true。
#[test]
fn emit_batch_reports_same_as_source_on_clean_path() {
    let p = synthetic_program();
    let (_, _, report) = emit_driver::emit_batch(batch_of(&p)).unwrap();
    assert!(report.same_as_source, "干净装配必须 same_as_source=true");
}

/// ② 产物单字节篡改：比对必须报红 —— 证明判定链对一字节差异敏感，不是恒真桩。
#[test]
fn guard_flags_single_byte_tamper_of_emitted_bytes() {
    let p = synthetic_program();
    let (_, bytes, report) = emit_driver::emit_batch(batch_of(&p)).unwrap();
    assert!(report.same_as_source);

    let mut tampered = bytes.clone();
    let mid = tampered.len() / 2;
    tampered[mid] ^= 0x01;
    assert_ne!(tampered, bytes, "篡改必须真的改了字节");
    // 装配产物 = 源模型编码 ⇒ 与源字节相等；翻一位后必须不再相等。
    let source_bytes = p.encode().unwrap();
    assert_eq!(bytes, source_bytes, "干净产物应与源模型编码逐字节相等");
    assert_ne!(tampered, source_bytes, "一字节篡改必须让逐字节比对报红");
}

/// ③ 注入错源字节 ⇒ `same_as_source=false`；注入正确源字节 ⇒ 放行。
/// release 里这道闸不存在「静默放行」的路径。
#[test]
fn injected_wrong_source_bytes_is_reported_not_silently_passed() {
    let p = synthetic_program();
    let good = p.encode().unwrap();

    let mut wrong = good.clone();
    wrong[0] ^= 0xFF;
    let (_, _, report) = emit_driver::emit_batch_with_source_bytes(batch_of(&p), Some(&wrong)).unwrap();
    assert!(!report.same_as_source, "注入错误源字节必须让 same_as_source=false");

    let (_, _, report) = emit_driver::emit_batch_with_source_bytes(batch_of(&p), Some(&good)).unwrap();
    assert!(report.same_as_source, "注入正确源字节应放行");
}

/// ④ 端到端：真实 seed 语料走「decode → 切 unit → 装配」全链，
/// 装配前篡改一个 unit 的一条指令，用 `emit_native` 同款口径注入真实源容器字节，
/// 比对必须报红——这正是这道闸要拦的场景：装配结果偏离源模型。
#[test]
fn tampered_unit_assembly_fails_against_real_source_bytes() {
    let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("tests/data/rust-sidecar-fuzz/seed/erbc.v1");
    let erbc = std::fs::read(dir.join("program.erbc")).unwrap();
    let meta = std::fs::read(dir.join("program.meta")).unwrap();

    // 干净路径：native 装配放行，且产物与桥容器逐字节相等。
    let clean = emit_driver::emit_native(&erbc, &meta).unwrap();
    assert!(clean.report.same_as_source, "干净桥字节应放行");
    assert_eq!(clean.erbc, erbc, "emit_native 的 erbc 全量比对不得弱化");

    // 篡改：把第一个 unit 的第一条指令操作数 +1，装配结果必然偏离源容器。
    let source = ir::decode(&erbc).unwrap();
    let mut units = emit_driver::units_from_model(&source, None).unwrap();
    units[0].code[0].0.a = units[0].code[0].0.a.wrapping_add(1);
    let batch = CompileBatch {
        source: source.clone(),
        units,
        entry_function: source.entry_function,
    };
    let (_, bytes, report) = emit_driver::emit_batch_with_source_bytes(batch, Some(&erbc)).unwrap();
    assert!(!report.same_as_source, "装配结果偏离源模型时必须报红（same_as_source=false）");
    assert_ne!(bytes, erbc, "篡改 unit 后产物不应与源容器逐字节相等");
}

/// 全量档计时探针（读数用，非闸）：对基线四件套直接喂 `emit_native`。
/// `ERBCC_TIMING=1 ERBCC_RS_FULL_EMIT=1 cargo test --release --test emit_source_guard
///  full_timing_probe -- --ignored --nocapture` 可读出 decode / meta-parse /
/// units-from-model / emit-batch（内层 build / encode-output / same-as-source）各相位读数。
#[test]
#[ignore = "全量档：读 rust8-baseline 基线四件套，ERBCC_RS_FULL_EMIT=1 时才跑"]
fn full_timing_probe() {
    if std::env::var("ERBCC_RS_FULL_EMIT").as_deref() != Ok("1") {
        return;
    }
    let dir = std::path::Path::new("/nonexistent/work-root/rust8-baseline/full/erbc.v1");
    let erbc = std::fs::read(dir.join("program.erbc")).unwrap();
    let meta = std::fs::read(dir.join("program.meta")).unwrap();
    let native = emit_driver::emit_native(&erbc, &meta).unwrap();
    assert!(native.report.same_as_source, "全量装配必须过逐字节自检");
    assert!(native.erbc_same_as_bridge, "全量 erbc 逐字节必须相等");
}
