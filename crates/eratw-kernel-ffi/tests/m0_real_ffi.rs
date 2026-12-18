//! `tests/m0_real_ffi.rs` — 真实 erbc.v1 夹具经 C ABI 的端到端对拍（CONTRACT-RUST-KERNEL §4.3/§4.6）。
//!
//! 本文件只通过 `extern "C"` 声明调用 `eratw_kernel_*` 导出符号（open / call / drain / close /
//! last_error / buf_free）；`OP_STATS` 经 `call` 发送 wire `Cmd::Stats`。请求/回复的 wire
//! 编解码使用 `eratw-kernel-wire`（线上协议，不是内核内部 Rust API）。
//!
//! 覆盖：erbc-out / erbc-out-big 的 events.jsonl 与 state.json 对 golden 逐字节一致；
//! 预算续跑（小预算 + OP_STEP 直至 Returned）与单次大预算结果一致；脚本错误与 last_error
//! errbuf（含短缓冲截断语义）；坏装载路径仍返回 LOAD_ERROR 且会话不 Poison。

#![deny(unsafe_op_in_unsafe_fn)]

#[allow(unused_extern_crates)]
extern crate eratw_kernel_ffi;

use std::ffi::c_char;
use std::path::{Path, PathBuf};

use eratw_kernel_wire as w;

/// C ABI 的 opaque 句柄。
#[repr(C)]
struct EratwKernel {
    _private: [u8; 0],
}

/// C ABI 的字节缓冲（与 `include/eratw_kernel.h` 的 `EratwByteBuf` 布局一致）。
#[repr(C)]
struct EratwByteBuf {
    ptr: *mut u8,
    len: u32,
    cap: u32,
}

impl EratwByteBuf {
    fn empty() -> Self {
        Self {
            ptr: std::ptr::null_mut(),
            len: 0,
            cap: 0,
        }
    }
}

extern "C" {
    fn eratw_kernel_abi_version() -> u32;
    fn eratw_kernel_open(cfg: *const u8, cfg_len: u32, out: *mut *mut EratwKernel) -> i32;
    fn eratw_kernel_close(k: *mut EratwKernel);
    fn eratw_kernel_call(
        k: *mut EratwKernel,
        input: *const u8,
        in_len: u32,
        out: *mut EratwByteBuf,
    ) -> i32;
    fn eratw_kernel_drain(k: *mut EratwKernel, out: *mut EratwByteBuf) -> i32;
    fn eratw_kernel_buf_free(buf: *mut EratwByteBuf);
    fn eratw_kernel_last_error(
        k: *const EratwKernel,
        out: *mut c_char,
        cap: u32,
        len: *mut u32,
    ) -> i32;
}

struct Session {
    k: *mut EratwKernel,
}

impl Drop for Session {
    fn drop(&mut self) {
        if !self.k.is_null() {
            unsafe { eratw_kernel_close(self.k) };
            self.k = std::ptr::null_mut();
        }
    }
}

fn text(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn path_text(p: &Path) -> Result<Vec<u16>, String> {
    p.to_str()
        .map(text)
        .ok_or_else(|| format!("non-UTF-8 path: {}", p.display()))
}

fn fixtures_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../fixtures")
}

fn open_session() -> Session {
    let abi = unsafe { eratw_kernel_abi_version() };
    assert_eq!(abi, w::ABI_VERSION, "kernel ABI version mismatch");
    let cfg = w::KernelConfig {
        log_level: 0,
        heap_soft_limit_bytes: 0,
        window_max_blocks: 0,
        flags: w::KERNEL_FLAGS_NONE,
        log_path: None,
    };
    let cfg_bytes = cfg.encode().expect("encode KernelConfig");
    let mut k: *mut EratwKernel = std::ptr::null_mut();
    let st = unsafe {
        eratw_kernel_open(
            cfg_bytes.as_ptr(),
            cfg_bytes.len() as u32,
            &mut k as *mut *mut EratwKernel,
        )
    };
    assert_eq!(st, w::STATUS_OK, "eratw_kernel_open must succeed");
    assert!(!k.is_null(), "open must return a non-null handle");
    Session { k }
}

unsafe fn take_buf(out: &mut EratwByteBuf) -> Vec<u8> {
    let bytes = if out.ptr.is_null() || out.len == 0 {
        assert_eq!(out.len, 0, "null ptr with non-zero len");
        Vec::new()
    } else {
        unsafe { std::slice::from_raw_parts(out.ptr, out.len as usize) }.to_vec()
    };
    unsafe { eratw_kernel_buf_free(out) };
    assert!(out.ptr.is_null(), "buf_free must null ptr");
    assert_eq!(out.len, 0, "buf_free must zero len");
    assert_eq!(out.cap, 0, "buf_free must zero cap");
    bytes
}

unsafe fn call_raw(k: *mut EratwKernel, req: &[u8]) -> (i32, Vec<u8>) {
    let mut out = EratwByteBuf::empty();
    let st = unsafe { eratw_kernel_call(k, req.as_ptr(), req.len() as u32, &mut out) };
    let bytes = unsafe { take_buf(&mut out) };
    (st, bytes)
}

fn send(session: &Session, cmd: w::Cmd) -> (i32, w::ReplyEnvelope) {
    let req = cmd
        .request()
        .and_then(|r| r.encode())
        .expect("encode wire request");
    let (st, bytes) = unsafe { call_raw(session.k, &req) };
    assert!(!bytes.is_empty(), "C ABI must return an envelope even on error");
    let env = w::ReplyEnvelope::decode(&bytes).expect("decode ReplyEnvelope");
    assert_eq!(env.status, st, "C status must mirror envelope.status");
    (st, env)
}

fn decode_reply(env: &w::ReplyEnvelope) -> w::Reply {
    w::Reply::decode(env.reply_tag, &env.reply).expect("decode typed Reply")
}

fn drain_once(session: &Session) {
    let mut out = EratwByteBuf::empty();
    let st = unsafe { eratw_kernel_drain(session.k, &mut out) };
    let bytes = unsafe { take_buf(&mut out) };
    assert_eq!(st, w::STATUS_OK, "drain must succeed");
    assert!(!bytes.is_empty(), "drain must return an envelope");
    let env = w::ReplyEnvelope::decode(&bytes).expect("decode drain envelope");
    assert_eq!(env.status, w::STATUS_OK);
    assert_eq!(env.reply_tag, 0, "drain reply tag is 0");
    assert!(env.reply.is_empty(), "drain reply payload is empty");
    assert!(env.events.is_empty(), "M0 drain event batch is empty");
}

fn load_fixture(session: &Session, erbc_dir: &Path) -> u64 {
    let erbc = erbc_dir.join("program.erbc");
    let meta = erbc_dir.join("program.meta");
    let stmt_idx = erbc_dir.join("program.stmt.idx");
    let (st, env) = send(
        session,
        w::Cmd::LoadArtifact(w::LoadArtifact {
            erbc: path_text(&erbc).expect("erbc path"),
            meta: path_text(&meta).expect("meta path"),
            stmt_idx: path_text(&stmt_idx).expect("stmt idx path"),
        }),
    );
    assert_eq!(st, w::STATUS_OK, "LoadArtifact failed: env={env:?}");
    assert_eq!(env.status, w::STATUS_OK);
    match decode_reply(&env) {
        w::Reply::Load(r) => {
            assert!(r.program_id >= 1, "program_id must be non-zero");
            r.program_id
        }
        other => panic!("expected Load reply, got {other:?}"),
    }
}

fn stats_via_call(session: &Session) -> w::KernelStats {
    let (st, env) = send(session, w::Cmd::Stats);
    assert_eq!(st, w::STATUS_OK, "Stats failed: env={env:?}");
    assert_eq!(env.status, w::STATUS_OK);
    match decode_reply(&env) {
        w::Reply::Stats(s) => s,
        other => panic!("expected Stats reply, got {other:?}"),
    }
}

fn collect_console(session: &Session, since: &mut u64, out: &mut Vec<w::ConsoleChunk>) {
    loop {
        let (st, env) = send(
            session,
            w::Cmd::GetConsole(w::GetConsole { since_seq: *since }),
        );
        assert_eq!(st, w::STATUS_OK, "GetConsole failed: env={env:?}");
        assert_eq!(env.status, w::STATUS_OK);
        let w::Reply::Console(delta) = decode_reply(&env) else {
            panic!("expected Console reply");
        };
        if delta.chunks.is_empty() {
            return;
        }
        let last = delta.chunks.last().expect("non-empty chunks").seq;
        out.extend(delta.chunks);
        if last + 1 <= *since {
            return;
        }
        *since = last + 1;
    }
}

fn run_until_returned(session: &Session, name: &str, budget: u64) -> (w::StepReport, u64) {
    let (st, env) = send(
        session,
        w::Cmd::CallFunction(w::CallFunction {
            name: text(name),
            max_instructions: budget,
            now_ms: 0,
        }),
    );
    assert_eq!(st, w::STATUS_OK, "CallFunction failed: env={env:?}");
    assert_eq!(env.status, w::STATUS_OK);
    let mut cur = env;
    let mut budget_yields = 0u64;
    loop {
        let w::Reply::Step(rep) = decode_reply(&cur) else {
            panic!("expected Step reply");
        };
        match rep.yield_kind {
            w::YieldKind::Returned => return (rep, budget_yields),
            w::YieldKind::Aborted => panic!("unexpected Aborted"),
            w::YieldKind::BudgetExhausted => {
                budget_yields += 1;
                assert!(
                    budget_yields <= 1_000_000,
                    "too many BudgetExhausted yields (possible livelock)"
                );
                let (st, env) = send(
                    session,
                    w::Cmd::Step(w::Step {
                        max_instructions: budget,
                        now_ms: 0,
                    }),
                );
                assert_eq!(st, w::STATUS_OK, "Step failed: env={env:?}");
                assert_eq!(env.status, w::STATUS_OK);
                cur = env;
            }
        }
    }
}

fn hex_utf16le(units: &[u16]) -> String {
    let mut s = String::with_capacity(units.len() * 4);
    for u in units {
        let b = u.to_le_bytes();
        s.push_str(&format!("{:02x}{:02x}", b[0], b[1]));
    }
    s
}

fn render_events(chunks: &[w::ConsoleChunk]) -> String {
    let mut out = String::new();
    for c in chunks {
        match c.kind {
            w::PrintKind::Text => out.push_str(&format!(
                "{{\"seq\":{},\"kind\":\"print\",\"utf16le_hex\":\"{}\"}}\n",
                c.seq,
                hex_utf16le(&c.text)
            )),
            w::PrintKind::Newline => {
                out.push_str(&format!("{{\"seq\":{},\"kind\":\"newline\"}}\n", c.seq))
            }
        }
    }
    out
}

fn state_text(return_int: i64) -> String {
    format!(
        "{{\"return_int\":{},\"rng_state_hex\":\"\",\"pc\":0,\"call_depth\":0}}\n",
        return_int
    )
}

struct RunResult {
    program_id: u64,
    return_int: i64,
    events: String,
    state: String,
    stats_after: w::KernelStats,
    budget_yields: u64,
    total_executed: u64,
}

fn run_fixture(erbc_dir: &Path, func: &str, budget: u64) -> RunResult {
    assert!(budget > 0);
    let session = open_session();
    let program_id = load_fixture(&session, erbc_dir);
    let stats_before = stats_via_call(&session);
    assert_eq!(stats_before.abi_major, w::ABI_MAJOR);
    assert_eq!(stats_before.abi_minor, w::ABI_MINOR);
    assert_eq!(stats_before.poisoned, 0);
    assert!(
        stats_before.mapped_program_bytes > 0,
        "real erbc must report mapped_program_bytes > 0: {stats_before:?}"
    );
    assert!(
        stats_before.block_blocks >= 1,
        "real erbc must report at least one block: {stats_before:?}"
    );

    let (rep, budget_yields) = run_until_returned(&session, func, budget);
    let return_int = if rep.value_kind == w::ValueKind::Int {
        rep.int
    } else {
        0
    };
    let mut chunks = Vec::new();
    let mut since = 0u64;
    collect_console(&session, &mut since, &mut chunks);
    drain_once(&session);
    let stats_after = stats_via_call(&session);
    assert_eq!(stats_after.poisoned, 0);
    assert_eq!(stats_after.mapped_program_bytes, stats_before.mapped_program_bytes);
    assert!(stats_after.block_blocks >= 1);

    RunResult {
        program_id,
        return_int,
        events: render_events(&chunks),
        state: state_text(return_int),
        stats_after,
        budget_yields,
        total_executed: rep.executed,
    }
}

fn assert_matches_golden(
    name: &str,
    golden_dir: &Path,
    expected_return: i64,
    run: &RunResult,
) {
    assert_eq!(run.return_int, expected_return, "{name}: return_int");
    let golden_events = std::fs::read(golden_dir.join("events.jsonl")).expect("read golden events");
    let golden_state = std::fs::read(golden_dir.join("state.json")).expect("read golden state");
    assert_eq!(
        run.events.as_bytes(),
        golden_events.as_slice(),
        "{name}: events.jsonl must match golden byte-for-byte\nactual:\n{}\nexpected:\n{}",
        run.events,
        String::from_utf8_lossy(&golden_events)
    );
    assert_eq!(
        run.state.as_bytes(),
        golden_state.as_slice(),
        "{name}: state.json must match golden byte-for-byte\nactual: {:?}\nexpected: {:?}",
        run.state,
        String::from_utf8_lossy(&golden_state)
    );
}

#[test]
fn real_erbc_m0_events_and_state_match_golden_via_c_abi() {
    let root = fixtures_root();
    let run = run_fixture(&root.join("kernel-m0/erbc-out"), "MAIN", 1_000_000_000);
    assert_eq!(run.program_id, 1, "first load must allocate program_id=1");
    assert_matches_golden("m0", &root.join("kernel-golden/m0"), 40, &run);
}

#[test]
fn real_erbc_big_events_and_state_match_golden_via_c_abi() {
    let root = fixtures_root();
    let run = run_fixture(
        &root.join("kernel-m0/erbc-out-big"),
        "MAIN",
        1_000_000_000,
    );
    assert_matches_golden("m0-big", &root.join("kernel-golden/m0-big"), 285, &run);
}

#[test]
fn real_erbc_budget_resume_matches_single_shot_and_golden() {
    let root = fixtures_root();
    for (fixture, golden, expected_return) in [
        ("erbc-out", "m0", 40),
        ("erbc-out-big", "m0-big", 285),
    ] {
        let fixture_dir = root.join("kernel-m0").join(fixture);
        let golden_dir = root.join("kernel-golden").join(golden);
        let one_shot = run_fixture(&fixture_dir, "MAIN", 1_000_000_000);
        assert_eq!(one_shot.budget_yields, 0, "{golden}: large budget should not yield");
        assert_matches_golden(golden, &golden_dir, expected_return, &one_shot);

        let resumed = run_fixture(&fixture_dir, "MAIN", 7);
        assert!(
            resumed.budget_yields > 0,
            "{golden}: budget=7 must hit BudgetExhausted at least once"
        );
        assert_matches_golden(golden, &golden_dir, expected_return, &resumed);
        assert_eq!(resumed.events, one_shot.events, "{golden}: resumed events");
        assert_eq!(resumed.state, one_shot.state, "{golden}: resumed state");
        assert_eq!(
            resumed.total_executed, one_shot.total_executed,
            "{golden}: cumulative executed must equal single shot"
        );
        assert_eq!(
            resumed.stats_after.heap_used, one_shot.stats_after.heap_used,
            "{golden}: heap_used after resume"
        );
    }
}

fn last_error_raw(k: *const EratwKernel, cap: usize) -> (i32, usize, String) {
    let mut buf = vec![0u8; cap];
    let mut len: u32 = 0;
    let out = if cap == 0 {
        std::ptr::null_mut()
    } else {
        buf.as_mut_ptr() as *mut c_char
    };
    let st = unsafe { eratw_kernel_last_error(k, out, cap as u32, &mut len) };
    let n = (len as usize).min(cap);
    (st, len as usize, String::from_utf8_lossy(&buf[..n]).into_owned())
}

#[test]
fn real_erbc_script_error_sets_errbuf_and_session_stays_usable() {
    let root = fixtures_root();
    let session = open_session();
    let _pid = load_fixture(&session, &root.join("kernel-m0/erbc-out"));

    let (st, env) = send(
        &session,
        w::Cmd::CallFunction(w::CallFunction {
            name: text("NO_SUCH_FUNCTION_FOR_M0"),
            max_instructions: 10,
            now_ms: 0,
        }),
    );
    assert_eq!(st, w::STATUS_SCRIPT_ERROR, "unknown function maps to SCRIPT_ERROR");
    assert_eq!(env.status, w::STATUS_SCRIPT_ERROR);
    assert_eq!(env.reply_tag, 0);
    assert!(env.reply.is_empty());

    let (st_full, needed, full) = last_error_raw(session.k, 512);
    assert_eq!(st_full, w::STATUS_OK, "last_error must return OK");
    assert!(!full.is_empty(), "errbuf must be non-empty after script error");
    assert!(
        full.starts_with("script: no such function: NO_SUCH_FUNCTION_FOR_M0"),
        "unexpected errbuf: {full:?}"
    );
    assert_eq!(needed, full.len());

    let (st_cap, needed_cap, capped) = last_error_raw(session.k, 8);
    assert_eq!(st_cap, w::STATUS_OK);
    assert_eq!(needed_cap, needed, "required length must survive truncation");
    assert_eq!(capped, &full[..8], "short cap copies the prefix only");

    // Script errors do not poison the session: Stats still works, a valid call still returns golden.
    let stats = stats_via_call(&session);
    assert_eq!(stats.poisoned, 0);
    let (rep, _) = run_until_returned(&session, "MAIN", 1_000_000_000);
    assert_eq!(rep.value_kind, w::ValueKind::Int);
    assert_eq!(rep.int, 40);
    let mut chunks = Vec::new();
    let mut since = 0u64;
    collect_console(&session, &mut since, &mut chunks);
    let golden_events =
        std::fs::read(root.join("kernel-golden/m0/events.jsonl")).expect("read golden events");
    assert_eq!(
        render_events(&chunks).as_bytes(),
        golden_events.as_slice(),
        "session must remain usable after script error"
    );
    drain_once(&session);
}

#[test]
fn bad_erbc_load_sets_errbuf_and_does_not_poison() {
    let root = fixtures_root();
    let session = open_session();
    let missing = root.join("kernel-m0/does-not-exist/program.erbc");
    let (st, env) = send(
        &session,
        w::Cmd::LoadArtifact(w::LoadArtifact {
            erbc: path_text(&missing).expect("missing erbc path"),
            meta: Vec::new(),
            stmt_idx: Vec::new(),
        }),
    );
    assert_eq!(st, w::STATUS_LOAD_ERROR);
    assert_eq!(env.status, w::STATUS_LOAD_ERROR);
    assert_eq!(env.reply_tag, 0);
    let (lst, _needed, msg) = last_error_raw(session.k, 512);
    assert_eq!(lst, w::STATUS_OK);
    assert!(msg.starts_with("load: cannot read "), "unexpected errbuf: {msg:?}");
    assert!(msg.contains("program.erbc"), "errbuf should mention path: {msg:?}");

    let stats = stats_via_call(&session);
    assert_eq!(stats.poisoned, 0);
    assert_eq!(stats.mapped_program_bytes, 0);
    drain_once(&session);
    // Still loadable after a bad artifact.
    let _pid = load_fixture(&session, &root.join("kernel-m0/erbc-out"));
    let (rep, _) = run_until_returned(&session, "MAIN", 1_000_000_000);
    assert_eq!(rep.int, 40);
}
