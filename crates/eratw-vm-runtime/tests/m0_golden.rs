//! M0 golden 对拍：真实 erbc.v1（`fixtures/kernel-m0/erbc-out*`）→ 适配 → `KernelExec`，
//! 事件流逐行对齐 `fixtures/kernel-golden/m0*`（events.jsonl 与 state.json）。

use std::fs;
use std::path::{Path, PathBuf};

use eratw_vm_exec::{ExecConfig, FlatStmtSource, KernelExec, YieldKind};
use eratw_vm_runtime::{console_event_lines, run_entry, AdaptedImage};

fn fixtures_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../fixtures")
}

fn run_with_chunk(erbc_name: &str, chunk: u64) -> (Vec<String>, i64, u64) {
    let root = fixtures_root();
    let adapted = AdaptedImage::open(&root.join("kernel-m0").join(erbc_name)).expect("open fixture");
    let entry = adapted.entry_function_name().to_string();
    let mut kernel = KernelExec::new(adapted, ExecConfig::default());
    let (ret, steps) = run_entry(&mut kernel, &entry, 50_000_000, chunk).expect("run fixture");
    let events = console_event_lines(&kernel.console_delta(0));
    (events, ret, steps)
}

fn golden_lines(path: &Path) -> Vec<String> {
    let text = fs::read_to_string(path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()));
    text.lines()
        .filter(|l| !l.trim().is_empty())
        .map(|s| s.to_string())
        .collect()
}

fn golden_return_int(path: &Path) -> i64 {
    let text = fs::read_to_string(path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()));
    let key = "\"return_int\":";
    let at = text.find(key).unwrap_or_else(|| panic!("{}: no return_int", path.display())) + key.len();
    text[at..]
        .split(|c: char| !(c.is_ascii_digit() || c == '-'))
        .next()
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or_else(|| panic!("{}: unparsable return_int", path.display()))
}

fn run_fixture(erbc_name: &str, golden_name: &str) -> (AdaptedImage, i64, u64) {
    let root = fixtures_root();
    let erbc_dir = root.join("kernel-m0").join(erbc_name);
    assert!(
        erbc_dir.join("program.erbc").is_file(),
        "fixture missing: {} (expected under eratw-android/fixtures/kernel-m0)",
        erbc_dir.display()
    );
    let adapted = AdaptedImage::open(&erbc_dir).unwrap_or_else(|e| panic!("adapter open {}: {e}", erbc_dir.display()));
    let flat = adapted.clone();
    let entry = adapted.entry_function_name().to_string();
    assert_eq!(entry, "MAIN", "fixture entry function");

    let mut kernel = KernelExec::new(adapted, ExecConfig::default());
    let (ret, steps) = run_entry(&mut kernel, &entry, 50_000_000, 1_000_000).unwrap_or_else(|e| panic!("run {golden_name}: {e}"));
    let events = console_event_lines(&kernel.console_delta(0));

    let golden_dir = root.join("kernel-golden").join(golden_name);
    let want_events = golden_lines(&golden_dir.join("events.jsonl"));
    let want_ret = golden_return_int(&golden_dir.join("state.json"));
    assert_eq!(events.len(), want_events.len(), "{golden_name}: event count (got {events:#?}, want {want_events:#?})");
    for (i, (got, want)) in events.iter().zip(want_events.iter()).enumerate() {
        assert_eq!(got, want, "{golden_name}: event #{i} diverges");
    }
    assert_eq!(ret, want_ret, "{golden_name}: return_int diverges");
    assert!(steps > 0, "{golden_name}: expected executed statements > 0");
    (flat, ret, steps)
}

#[test]
fn m0_flow_events_and_state_match_golden() {
    let (flat, ret, steps) = run_fixture("erbc-out", "m0");
    assert_eq!(ret, 40);
    assert_eq!(flat.entry_function_name(), "MAIN");
    // 10 条事件：5 组 print + newline。
    let delta = flat.stmt_count();
    assert!(steps > 0 && delta > 0);
}

#[test]
fn m0_big_events_and_state_match_golden() {
    let (_flat, ret, steps) = run_fixture("erbc-out-big", "m0-big");
    assert_eq!(ret, 285);
    assert!(steps > 0);
}

#[test]
fn golden_comparison_is_not_vacuous() {
    // 反向证明：小夹具（10 条事件）的事件流不能通过 m0-big golden（2 条事件），
    // 也不能通过 m0 golden 的篡改副本。对拍断言本身必须能红。
    let root = fixtures_root();
    let adapted = AdaptedImage::open(&root.join("kernel-m0/erbc-out")).expect("open small");
    let entry = adapted.entry_function_name().to_string();
    let mut kernel = KernelExec::new(adapted, ExecConfig::default());
    run_entry(&mut kernel, &entry, 50_000_000, 1_000_000).expect("run small");
    let events = console_event_lines(&kernel.console_delta(0));
    let big_golden = golden_lines(&root.join("kernel-golden/m0-big/events.jsonl"));
    assert_ne!(events, big_golden, "small fixture events must not match m0-big golden");
    let mut tampered = golden_lines(&root.join("kernel-golden/m0/events.jsonl"));
    let first = tampered[0].clone();
    tampered[0] = first.replace("\\u006d", "\\u006e"); // 等长替换，仍应不同
    if tampered[0] == first {
        tampered[0] = format!("{first} ");
    }
    assert_ne!(events, tampered, "tampered golden must be rejected");
}

#[test]
fn budget_resume_matches_single_shot() {
    // 预算续跑：同一夹具在 `step` 预算 = 1/2/7/13 下反复 BudgetExhausted→续跑，
    // 事件流、返回值与累计语句数必须和单次大预算 / golden 完全一致。
    let root = fixtures_root();
    for (fixture, golden) in [("erbc-out", "m0"), ("erbc-out-big", "m0-big")] {
        let golden_dir = root.join("kernel-golden").join(golden);
        let want_events = golden_lines(&golden_dir.join("events.jsonl"));
        let want_ret = golden_return_int(&golden_dir.join("state.json"));
        let (full_events, full_ret, full_steps) = run_with_chunk(fixture, 1_000_000);
        assert_eq!(full_events, want_events, "{fixture}: single-shot events vs golden");
        assert_eq!(full_ret, want_ret, "{fixture}: single-shot return_int vs golden");
        for chunk in [1u64, 2, 7, 13] {
            let (ev, ret, steps) = run_with_chunk(fixture, chunk);
            assert_eq!(ev, full_events, "{fixture}: chunk={chunk} events");
            assert_eq!(ret, full_ret, "{fixture}: chunk={chunk} return_int");
            assert_eq!(steps, full_steps, "{fixture}: chunk={chunk} executed statements");
        }
    }

    // 直接驱动 KernelExec::step：首调预算=1 必须 BudgetExhausted，续跑多次后以 Returned(40) 结束。
    let adapted = AdaptedImage::open(&root.join("kernel-m0/erbc-out")).expect("open small");
    let entry = adapted.entry_function_name().to_string();
    let mut kernel = KernelExec::new(adapted, ExecConfig::default());
    let first = kernel.call_function(&entry, 1, 0).expect("first step");
    assert!(
        matches!(first.kind, YieldKind::BudgetExhausted { executed: 1 }),
        "1-instruction budget must exhaust after one statement, got {:?}",
        first.kind
    );
    let mut resumed = 0usize;
    let value = loop {
        let out = kernel.step(1, 0).expect("resume step");
        match out.kind {
            YieldKind::BudgetExhausted { executed } => {
                assert_eq!(executed, 1);
                resumed += 1;
            }
            YieldKind::Returned { int, .. } => break int,
            YieldKind::Aborted => panic!("unexpected abort"),
        }
    };
    assert_eq!(value, 40);
    assert!(resumed > 0, "expected more budget boundaries after the first step");
    let events = console_event_lines(&kernel.console_delta(0));
    assert_eq!(events, golden_lines(&root.join("kernel-golden/m0/events.jsonl")));
}

#[test]
fn adapter_is_deterministic() {
    let root = fixtures_root();
    let a = AdaptedImage::open(&root.join("kernel-m0/erbc-out")).expect("open small");
    let b = AdaptedImage::open(&root.join("kernel-m0/erbc-out")).expect("open small again");
    assert_eq!(a, b, "adapter output must be deterministic");
    let abig = AdaptedImage::open(&root.join("kernel-m0/erbc-out-big")).expect("open big");
    let bbig = AdaptedImage::open(&root.join("kernel-m0/erbc-out-big")).expect("open big again");
    assert_eq!(abig, bbig, "big adapter output must be deterministic");
}
