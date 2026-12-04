//! PERF-03 反向证明闸：`same_as_source` 的 sha256 自检必须**真的会叫**。
//!
//! 判据（CONTRACT-PERF-RUSTC-B1 Lane C ①）：
//! ① 小模型走 `emit_batch`，把装配产物**故意篡改一字节**再喂 sha 比对，摘要必须报红——
//!    证明这道自检在 release 里也活着（不靠 `#[cfg(debug_assertions)]`），且真的能拦住；
//! ② 正常路径 `same_as_source == true`；
//! ③ `emit_native` 注入源摘要路径（`emit_batch_with_source_digest`）同样双态可验。

use erbcc_rs::emit_driver::{self, CompileBatch, EmitUnit};
use erbcc_rs::ir::{self, FuncInfo, Inst, Program};
use sha2::{Digest, Sha256};

/// 与 `emit_driver_parity` 同款最小 v2 模型：两函数两指令一行表。
fn synthetic_program() -> Program {
    let f = |name: &str, entry_pc: i32| FuncInfo {
        name: name.to_string(),
        entry_pc,
        arity: 0,
        slot_count: 1,
        labels: Vec::new(),
        param_names: Vec::new(),
    };
    Program {
        version: 2,
        strings: vec!["shared-str".to_string()],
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

fn batch_of(program: &Program) -> CompileBatch {
    let units: Vec<EmitUnit> = erbcc_rs::emit_driver::units_from_model(program, None).unwrap();
    CompileBatch { source: program.clone(), units, entry_function: program.entry_function }
}

/// 正常路径：装配回原模型，`same_as_source` 必须为 true，且摘要与源模型编码摘要相等。
#[test]
fn emit_batch_reports_same_as_source_on_clean_path() {
    let p = synthetic_program();
    let (_, _, report) = emit_driver::emit_batch(&batch_of(&p)).unwrap();
    assert!(report.same_as_source, "干净装配必须 same_as_source=true");
}

/// 反向证明 ①：对装配产物篡改一字节后，sha256 摘要比对必须**报红**（same_as_source=false）。
/// 这里绕过 emit_batch 内部的比对、独立复算两边摘要，证明「摘要相等 ⟺ 字节相等」
/// 这条判定链真的对一字节差异敏感——而不是一个恒真的桩。
#[test]
fn sha_guard_flags_single_byte_tamper_of_emitted_bytes() {
    let p = synthetic_program();
    let (out, bytes, report) = emit_driver::emit_batch(&batch_of(&p)).unwrap();
    assert!(report.same_as_source);

    let mut tampered = bytes.clone();
    // 篡改指令流段里的一字节（段 5 正文中部），任何位翻转都必须被摘要拦下。
    let mid = tampered.len() / 2;
    tampered[mid] ^= 0x01;
    assert_ne!(tampered, bytes, "篡改必须真的改了字节");

    let (_, source_digest) = p.encode_digested().unwrap();
    let tampered_digest: [u8; 32] = Sha256::digest(&tampered).into();
    assert_ne!(
        tampered_digest, source_digest,
        "一字节篡改必须被 sha256 比对报红（same_as_source 判定链的灵敏度）"
    );

    // 端到端：把摘要判定链原样接到 emit_batch 的口径上再验一次。
    let (_, out_digest) = out.encode_digested().unwrap();
    assert_eq!(out_digest, source_digest, "干净产物摘要应与源模型摘要一致");
}

/// 反向证明 ②：走 `emit_batch_with_source_digest` 注入一条**错的**源摘要，
/// `same_as_source` 必须变 false——release 里这道闸不存在「静默放行」的路径。
#[test]
fn injected_wrong_source_digest_is_reported_not_silently_passed() {
    let p = synthetic_program();
    let mut wrong_digest: [u8; 32] = p.encode_digested().unwrap().1;
    wrong_digest[0] ^= 0xFF;
    let (_, _, report) =
        emit_driver::emit_batch_with_source_digest(&batch_of(&p), Some(&wrong_digest)).unwrap();
    assert!(
        !report.same_as_source,
        "注入错误源摘要必须让 same_as_source=false（sha 闸真的会叫）"
    );

    let right_digest = p.encode_digested().unwrap().1;
    let (_, _, report) =
        emit_driver::emit_batch_with_source_digest(&batch_of(&p), Some(&right_digest)).unwrap();
    assert!(report.same_as_source, "注入正确源摘要应放行");
}

/// 反向证明 ③（端到端）：真实 seed 语料走「decode → 切 unit → 装配」全链，
/// 装配前**篡改一个 unit 的一条指令**，用 emit_native 同款口径注入真实源容器摘要，
/// sha 比对必须报红——这正是 sha 闸要拦的场景：装配结果偏离源模型。
#[test]
fn tampered_unit_assembly_fails_sha_against_real_source_digest() {
    let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("tests/data/rust-sidecar-fuzz/seed/erbc.v1");
    let erbc = std::fs::read(dir.join("program.erbc")).unwrap();
    let meta = std::fs::read(dir.join("program.meta")).unwrap();

    // 干净路径：native 装配放行，且产物与桥容器逐字节相等（全量比对依旧在位）。
    let clean = emit_driver::emit_native(&erbc, &meta).unwrap();
    assert!(clean.report.same_as_source, "干净桥字节应放行");
    assert_eq!(clean.erbc, erbc, "emit_native 的 erbc 全量比对不得弱化");

    // 篡改：把第一个 unit 的第一条指令操作数 +1，装配结果必然偏离源容器。
    let source = ir::decode(&erbc).unwrap();
    let mut units = emit_driver::units_from_model(&source, None).unwrap();
    units[0].code[0].0.a = units[0].code[0].0.a.wrapping_add(1);
    let source_digest: [u8; 32] = Sha256::digest(&erbc).into();
    let batch = CompileBatch {
        source: source.clone(),
        units,
        entry_function: source.entry_function,
    };
    let (_, bytes, report) =
        emit_driver::emit_batch_with_source_digest(&batch, Some(&source_digest)).unwrap();
    assert!(
        !report.same_as_source,
        "装配结果偏离源模型时 sha 闸必须报红（same_as_source=false）"
    );
    assert_ne!(bytes, erbc, "篡改 unit 后产物不应与源容器逐字节相等");
}

/// 全量档计时探针（Lane C 读数用，非闸）：对基线四件套直接喂 `emit_native`，
/// `ERBCC_TIMING=1 cargo test --release --test emit_sha_guard full_timing_probe
///  -- --ignored --nocapture` 可读出 sha-source / decode / meta-parse /
/// units-from-model / emit-batch（内层含 build / encode-output）各相位读数。
/// 跳过 JVM 桥腿（无 installDist 依赖），装配相位口径与 `compile --native` 相同。
#[test]
#[ignore = "全量档：读 D:/DSH/rust8-baseline 基线四件套，ERBCC_RS_FULL_EMIT=1 时才跑"]
fn full_timing_probe() {
    if std::env::var("ERBCC_RS_FULL_EMIT").as_deref() != Ok("1") {
        return;
    }
    let dir = std::path::Path::new("D:/DSH/rust8-baseline/full/erbc.v1");
    let erbc = std::fs::read(dir.join("program.erbc")).unwrap();
    let meta = std::fs::read(dir.join("program.meta")).unwrap();
    let native = emit_driver::emit_native(&erbc, &meta).unwrap();
    assert!(native.report.same_as_source, "全量装配必须过 sha 闸");
    assert!(native.erbc_same_as_bridge, "全量 erbc 逐字节必须相等");
}
