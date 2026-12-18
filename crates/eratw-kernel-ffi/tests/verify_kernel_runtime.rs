//! w18-verify-kernel 追加运行时验证：C ABI 级 abort / 预算续跑（不改产品代码）。
//!
//! 覆盖：
//! - `eratw_kernel_abort` 在预算让出后被置位 → 下一次 `OP_STEP` 返回
//!   `ERATW_STATUS_ABORTED`(10)，`Stats.poisoned == 0`，`drain` 仍可执行；
//! - 新 `OP_CALL_FUNCTION` 清掉一次性 abort 标志并能完整跑完，控制台输出与 golden 一致；
//! - 每次指令预算 = 1 的极限续跑与单次大预算输出逐字节一致。

#![deny(unsafe_op_in_unsafe_fn)]

#[allow(unused_extern_crates)]
extern crate eratw_kernel_ffi;

use std::path::{Path, PathBuf};

use eratw_kernel_wire as w;

#[repr(C)]
struct EratwKernel {
    _private: [u8; 0],
}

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
    fn eratw_kernel_abort(k: *mut EratwKernel);
    fn eratw_kernel_buf_free(buf: *mut EratwByteBuf);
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

fn path_text(p: &Path) -> Vec<u16> {
    p.to_str().expect("utf-8 path").encode_utf16().collect()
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
    bytes
}

fn send(session: &Session, cmd: w::Cmd) -> (i32, w::ReplyEnvelope) {
    let req = cmd
        .request()
        .and_then(|r| r.encode())
        .expect("encode wire request");
    let mut out = EratwByteBuf::empty();
    let st = unsafe { eratw_kernel_call(session.k, req.as_ptr(), req.len() as u32, &mut out) };
    let bytes = unsafe { take_buf(&mut out) };
    assert!(!bytes.is_empty(), "C ABI must return an envelope even on error");
    let env = w::ReplyEnvelope::decode(&bytes).expect("decode ReplyEnvelope");
    assert_eq!(env.status, st, "C status must mirror envelope.status");
    (st, env)
}

fn decode_reply(env: &w::ReplyEnvelope) -> w::Reply {
    w::Reply::decode(env.reply_tag, &env.reply).expect("decode typed Reply")
}

fn load_fixture(session: &Session, erbc_dir: &Path) {
    let erbc = erbc_dir.join("program.erbc");
    let meta = erbc_dir.join("program.meta");
    let stmt_idx = erbc_dir.join("program.stmt.idx");
    let (st, env) = send(
        session,
        w::Cmd::LoadArtifact(w::LoadArtifact {
            erbc: path_text(&erbc),
            meta: path_text(&meta),
            stmt_idx: path_text(&stmt_idx),
        }),
    );
    assert_eq!(st, w::STATUS_OK, "LoadArtifact failed: env={env:?}");
    assert!(matches!(decode_reply(&env), w::Reply::Load(_)));
}

fn call_main(session: &Session, budget: u64) -> (i32, w::ReplyEnvelope) {
    send(
        session,
        w::Cmd::CallFunction(w::CallFunction {
            name: text("MAIN"),
            max_instructions: budget,
            now_ms: 0,
        }),
    )
}

fn step(session: &Session, budget: u64) -> (i32, w::ReplyEnvelope) {
    send(
        session,
        w::Cmd::Step(w::Step {
            max_instructions: budget,
            now_ms: 0,
        }),
    )
}

fn stats_via_call(session: &Session) -> w::KernelStats {
    let (st, env) = send(session, w::Cmd::Stats);
    assert_eq!(st, w::STATUS_OK);
    match decode_reply(&env) {
        w::Reply::Stats(s) => s,
        other => panic!("expected Stats, got {other:?}"),
    }
}

fn collect_console(session: &Session, since: &mut u64, out: &mut Vec<w::ConsoleChunk>) {
    loop {
        let (st, env) = send(
            session,
            w::Cmd::GetConsole(w::GetConsole { since_seq: *since }),
        );
        assert_eq!(st, w::STATUS_OK);
        let w::Reply::Console(delta) = decode_reply(&env) else {
            panic!("expected Console");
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

fn drain_once(session: &Session) {
    let mut out = EratwByteBuf::empty();
    let st = unsafe { eratw_kernel_drain(session.k, &mut out) };
    let bytes = unsafe { take_buf(&mut out) };
    assert_eq!(st, w::STATUS_OK);
    let env = w::ReplyEnvelope::decode(&bytes).expect("decode drain envelope");
    assert_eq!(env.status, w::STATUS_OK);
    assert!(env.reply.is_empty());
}

fn hex_utf16le(units: &[u16]) -> String {
    let mut s = String::with_capacity(units.len() * 4);
    for u in units {
        let b = u.to_le_bytes();
        s.push_str(&format!("{:02x}{:02x}", b[0], b[1]));
    }
    s
}

fn render_events(chunks: &[w::ConsoleChunk], seq_offset: u64) -> String {
    let mut out = String::new();
    for c in chunks {
        let seq = c.seq - seq_offset;
        match c.kind {
            w::PrintKind::Text => out.push_str(&format!(
                "{{\"seq\":{},\"kind\":\"print\",\"utf16le_hex\":\"{}\"}}\n",
                seq,
                hex_utf16le(&c.text)
            )),
            w::PrintKind::Newline => {
                out.push_str(&format!("{{\"seq\":{},\"kind\":\"newline\"}}\n", seq))
            }
        }
    }
    out
}

fn golden_events() -> String {
    std::fs::read_to_string(fixtures_root().join("kernel-golden/m0/events.jsonl"))
        .expect("read golden events")
}

/// 预算=1 的极限续跑：对照 golden，并记录让出次数。
#[test]
fn budget_one_step_resume_matches_golden() {
    let session = open_session();
    load_fixture(&session, &fixtures_root().join("kernel-m0/erbc-out"));
    let (st, env) = call_main(&session, 1);
    assert_eq!(st, w::STATUS_OK, "call failed: env={env:?}");
    let mut env = env;
    let mut yields = 0u64;
    let rep = loop {
        let w::Reply::Step(rep) = decode_reply(&env) else {
            panic!("expected Step");
        };
        match rep.yield_kind {
            w::YieldKind::Returned => break rep,
            w::YieldKind::BudgetExhausted => {
                yields += 1;
                assert!(yields <= 10_000, "possible livelock");
                let (st, next) = step(&session, 1);
                assert_eq!(st, w::STATUS_OK, "step failed: env={next:?}");
                env = next;
            }
            w::YieldKind::Aborted => panic!("unexpected Aborted"),
        }
    };
    assert_eq!(rep.executed, 64, "total executed must be 64");
    assert_eq!(rep.int, 40, "return_int must be 40");
    assert_eq!(yields, 63, "budget=1 must yield 63 times before return");
    let mut since = 0u64;
    let mut chunks = Vec::new();
    collect_console(&session, &mut since, &mut chunks);
    assert_eq!(render_events(&chunks, 0), golden_events());
    let st = stats_via_call(&session);
    assert_eq!(st.poisoned, 0);
    assert_eq!(st.heap_used, 440);
    assert_eq!(st.heap_peak, 536);
    assert_eq!(st.mapped_program_bytes, 3498);
    assert_eq!(st.block_blocks, 1);
    drain_once(&session);
}

/// abort 一次性语义：让出后置 abort → STEP 返回 10 且不 Poison；新 CALL 复位并跑完。
#[test]
fn abort_after_budget_yield_then_restart_matches_golden() {
    let session = open_session();
    load_fixture(&session, &fixtures_root().join("kernel-m0/erbc-out"));
    let (st, env) = call_main(&session, 7);
    assert_eq!(st, w::STATUS_OK, "call failed: env={env:?}");
    let w::Reply::Step(rep) = decode_reply(&env) else {
        panic!("expected Step");
    };
    assert!(matches!(rep.yield_kind, w::YieldKind::BudgetExhausted));
    assert_eq!(rep.executed, 7);

    unsafe { eratw_kernel_abort(session.k) };

    let (st, env) = step(&session, 1_000_000);
    assert_eq!(st, w::STATUS_ABORTED, "step after abort must be status 10: {env:?}");
    assert_eq!(env.status, w::STATUS_ABORTED);
    let w::Reply::Step(rep) = decode_reply(&env) else {
        panic!("expected Step");
    };
    assert!(matches!(rep.yield_kind, w::YieldKind::Aborted));
    assert_eq!(rep.executed, 7, "aborted step must not execute more statements");

    let s = stats_via_call(&session);
    assert_eq!(s.poisoned, 0, "abort must not poison the session");
    drain_once(&session);

    // 会话控制台日志跨 call 保留：中断前已产生 2 条 chunk（m0-flow + 换行）。
    let mut since = 0u64;
    let mut pre = Vec::new();
    collect_console(&session, &mut since, &mut pre);
    assert_eq!(pre.len(), 2, "aborted call must leave exactly 2 console chunks");
    assert_eq!(since, 2);

    // 新 CALL 清除一次性 abort 标志并完整跑完。
    let (st, env) = call_main(&session, 1_000_000);
    assert_eq!(st, w::STATUS_OK, "restart call failed: env={env:?}");
    let w::Reply::Step(rep) = decode_reply(&env) else {
        panic!("expected Step");
    };
    assert!(matches!(rep.yield_kind, w::YieldKind::Returned));
    assert_eq!(rep.int, 40);
    assert_eq!(rep.executed, 64);
    let mut chunks = Vec::new();
    collect_console(&session, &mut since, &mut chunks);
    assert_eq!(render_events(&chunks, 2), golden_events());
    drain_once(&session);

    // 在 CALL 之前置 abort，必须被新 CALL 的清零语义覆盖（一次性、不粘滞）。
    unsafe { eratw_kernel_abort(session.k) };
    let (st, env) = call_main(&session, 1_000_000);
    assert_eq!(st, w::STATUS_OK, "call after pre-call abort must succeed: env={env:?}");
    let w::Reply::Step(rep) = decode_reply(&env) else {
        panic!("expected Step");
    };
    assert!(matches!(rep.yield_kind, w::YieldKind::Returned));
    assert_eq!(rep.int, 40);
    assert_eq!(rep.executed, 64);
}
