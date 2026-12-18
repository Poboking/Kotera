//! M3c 定向单测：Real 字符串化对齐 C# `double.ToString()`（.NET Core 3.0+/net8 默认 G 最短回环，
//! Invariant 数字规则）；整数输出经 `eratw-vm-text::format_dotnet` 空格式。
//!
//! 真值不手抄：全部来自 C# oracle 产物 `tests/oracle/double_fmt_vectors.tsv`
//! （生成器 `tests/oracle/double_fmt/Program.cs`，逐 culture 调用无参 `double.ToString()`；
//! Rust 侧只取 `inv` 行——端口固定 Invariant 数字规则，en-US/ja-JP/zh-CN 的 `∞` 差异见报告）。
use std::collections::BTreeMap;

use eratw_vm_exec::{
    format_real, ExecConfig, FlatImage, FuncMeta, KernelExec, PrintKind, ProgramBuilder, Site,
    StepOutcome, VarRef, YieldKind, NO_EXPR, OP_CALLFORM, OP_PRINT, OP_PRINTFORM, OP_PRINTV,
    OP_RETURN,
};

const ORACLE: &str = include_str!("oracle/double_fmt_vectors.tsv");
/// Kotlin/JVM 现行为参考（core-vm `FormStringTerm` 走 JVM `Double.toString()`）；本 lane 只读不改 Kotlin。
const JVM_ORACLE: &str = include_str!("oracle/kotlin_jvm_vectors.tsv");

/// 任务书点名的 11 个 Real 打印用例（oracle 名字）。
const REQUIRED_CASES: [&str; 11] = [
    "one", "neg_zero", "pow1e15", "pow1e16", "pow1e-4", "pow1e-5", "nan", "pos_inf", "neg_inf",
    "third", "two_half",
];

#[derive(Clone, Debug)]
struct Vector {
    bits: u64,
    units: Vec<u16>,
}

fn decode_hex(s: &str) -> Vec<u8> {
    assert!(s.len() % 2 == 0, "odd hex length: {s}");
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).expect("hex byte"))
        .collect()
}

fn units_from_hex(s: &str) -> Vec<u16> {
    let bytes = decode_hex(s);
    assert!(bytes.len() % 2 == 0, "odd UTF-16LE byte length: {s}");
    bytes
        .chunks_exact(2)
        .map(|c| u16::from_le_bytes([c[0], c[1]]))
        .collect()
}

/// 解析 oracle 里指定 culture 的向量，按 name 建索引（同名只出现一次）。
fn oracle_vectors_from(text: &str, culture: &str) -> BTreeMap<String, Vector> {
    let mut out = BTreeMap::new();
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let fields: Vec<&str> = line.split('\t').collect();
        assert_eq!(fields.len(), 4, "bad oracle row: {line}");
        if fields[2] != culture {
            continue;
        }
        let bits = u64::from_str_radix(fields[1], 16).expect("bits hex");
        let units = units_from_hex(fields[3]);
        assert!(
            out.insert(fields[0].to_string(), Vector { bits, units })
                .is_none(),
            "duplicate oracle row {} ({culture})",
            fields[0]
        );
    }
    out
}

fn oracle_vectors(culture: &str) -> BTreeMap<String, Vector> {
    oracle_vectors_from(ORACLE, culture)
}

fn meta(name: &str, entry: u32, end: u32) -> FuncMeta {
    FuncMeta {
        name: name.to_string(),
        entry,
        end,
        local_int: 0,
        local_str: 0,
        arg_int: 0,
        arg_str: 0,
        int_required: 0,
        str_required: 0,
        int_defaults: Vec::new(),
        str_defaults: Vec::new(),
    }
}

fn return_int(out: &StepOutcome) -> i64 {
    match out.kind {
        YieldKind::Returned {
            has_value: true,
            int,
            ..
        } => int,
        ref k => panic!("expected Returned, got {k:?}"),
    }
}

fn run_main(img: FlatImage) -> (KernelExec, StepOutcome) {
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).expect("MAIN run");
    (exec, out)
}

fn chunk_rows(exec: &mut KernelExec) -> Vec<(PrintKind, Vec<u16>)> {
    exec.console_delta(0)
        .chunks
        .into_iter()
        .map(|c| (c.kind, c.text.units().to_vec()))
        .collect()
}

fn text_units(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

/// 跑一次 MAIN：PRINT(`p={}!`) / PRINTV(`expr`) / PRINTFORM(`v={}`)，返回控制台片段。
fn run_print_family(bits: u64) -> Vec<(PrintKind, Vec<u16>)> {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let value = b.float_const(f64::from_bits(bits));
    let print_form = b.template_form("p={}!", &[value]);
    let printform_form = b.template_form("v={}", &[value]);
    b.add_func(meta("MAIN", 0, 4));
    b.add_stmt(
        OP_PRINT,
        Site::Print {
            form: print_form,
            newline: true,
        },
    );
    b.add_stmt(
        OP_PRINTV,
        Site::PrintValue {
            expr: value,
            newline: false,
        },
    );
    b.add_stmt(
        OP_PRINTFORM,
        Site::PrintForm {
            form: printform_form,
            newline: true,
        },
    );
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let img = b.finish().expect("valid image");
    let (mut exec, out) = run_main(img);
    assert!(matches!(
        out.kind,
        YieldKind::Returned {
            has_value: false,
            ..
        }
    ));
    chunk_rows(&mut exec)
}

#[test]
fn m3c_real_format_matches_csharp_oracle_vectors() {
    let vectors = oracle_vectors("inv");
    // 2749 个输入（named + pow10 632 + rand 2048）：行数掉到阈值以下说明 oracle 产物损坏。
    assert!(vectors.len() >= 2700, "oracle inv rows = {}", vectors.len());
    let mut mismatches = Vec::new();
    for (name, v) in &vectors {
        let got = format_real(f64::from_bits(v.bits)).expect("empty format never fails");
        if got != v.units {
            mismatches.push(format!(
                "{name} bits={:016X} expected={:?} got={:?}",
                v.bits,
                String::from_utf16_lossy(&v.units),
                String::from_utf16_lossy(&got)
            ));
            if mismatches.len() >= 12 {
                break;
            }
        }
    }
    assert!(
        mismatches.is_empty(),
        "{} oracle mismatches; first: {mismatches:#?}",
        mismatches.len()
    );
}

#[test]
fn m3c_print_printv_printform_real_outputs_match_csharp_oracle() {
    let vectors = oracle_vectors("inv");
    for name in REQUIRED_CASES {
        let v = vectors
            .get(name)
            .unwrap_or_else(|| panic!("oracle is missing required case {name}"));
        let chunks = run_print_family(v.bits);

        let mut expect_print = text_units("p=");
        expect_print.extend_from_slice(&v.units);
        expect_print.extend(text_units("!"));
        let mut expect_printform = text_units("v=");
        expect_printform.extend_from_slice(&v.units);

        let expected = vec![
            (PrintKind::Text, expect_print),
            (PrintKind::Newline, Vec::new()),
            (PrintKind::Text, v.units.clone()),
            (PrintKind::Text, expect_printform),
            (PrintKind::Newline, Vec::new()),
        ];
        assert_eq!(chunks, expected, "case {name}");
    }
}

#[test]
fn m3c_callform_name_uses_net_real_formatting() {
    // CALLFORM 模板 "V{}" 拼 {0.00001}：.NET 是 "1E-05"，故应解析到函数 "V1E-05"。
    // 旧格式（Rust `{}` → "0.00001"）会拼成 "V0.00001" 并 UnknownFunction。
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let value = b.float_const(0.00001);
    let form = b.template_form("V{}", &[value]);
    let seven = b.int_const(7);
    b.add_func(meta("V1E-05", 0, 1));
    b.add_stmt(OP_RETURN, Site::Return { expr: seven });
    let mut m = meta("MAIN", 1, 3);
    m.local_int = 1;
    b.add_func(m);
    b.add_stmt(
        OP_CALLFORM,
        Site::CallForm {
            form,
            arg_start: 0,
            arg_len: 0,
            dst: 0,
        },
    );
    let l0 = b.var_expr(VarRef::LocalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: l0 });
    let img = b.finish().expect("valid image");
    let (mut exec, out) = run_main(img);
    assert_eq!(return_int(&out), 7);
    assert_eq!(exec.stats().callforms, 1);
    assert_eq!(chunk_rows(&mut exec), Vec::new());
}

#[test]
fn m3c_kotlin_jvm_reference_divergence_is_locked() {
    // Kotlin core-vm 的 FormStringTerm.kt 仍走 JVM Double.toString()；本 lane 独占 eratw-vm-exec，
    // 不改 Kotlin。这里锁定两份参考的已知差异，供组长接线 Kotlin 时对照（C# oracle 是目标）。
    let cs = oracle_vectors("inv");
    let jvm = oracle_vectors_from(JVM_ORACLE, "jvm");
    assert_eq!(cs.len(), jvm.len());

    let text = |map: &BTreeMap<String, Vector>, name: &str| -> String {
        let v = map
            .get(name)
            .unwrap_or_else(|| panic!("oracle missing {name}"));
        String::from_utf16_lossy(&v.units)
    };

    // 有限值：JVM 保留 ".0" 或用 "E15"；C# 最短回环是 "1" / 定点 16 位 / "E-05"。
    assert_eq!(text(&cs, "one"), "1");
    assert_eq!(text(&jvm, "one"), "1.0");
    assert_eq!(text(&cs, "pow1e15"), "1000000000000000");
    assert_eq!(text(&jvm, "pow1e15"), "1.0E15");
    assert_eq!(text(&cs, "pow1e-4"), "0.0001");
    assert_eq!(text(&jvm, "pow1e-4"), "1.0E-4");
    assert_eq!(text(&cs, "pow1e-5"), "1E-05");
    assert_eq!(text(&jvm, "pow1e-5"), "1.0E-5");
    assert_eq!(text(&cs, "neg_zero"), "-0");
    assert_eq!(text(&jvm, "neg_zero"), "-0.0");

    // 特殊值：C# Invariant 数字规则与 JVM 一致（.NET CurrentCulture 的 `∞` 见报告 TODO）。
    for name in ["nan", "pos_inf", "neg_inf"] {
        assert_eq!(text(&cs, name), text(&jvm, name), "special value {name}");
    }
}
