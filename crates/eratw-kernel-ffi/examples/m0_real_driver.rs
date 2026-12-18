//! `m0_real_driver` — 真实 erbc.v1 经 C ABI 的 M0 驱动（CONTRACT-RUST-KERNEL §4.4）。
//!
//! 用法：
//!   m0_real_driver --fixture <erbc-out 目录> --out <输出目录>
//!                  [--func MAIN] [--max-instr-per-call N]
//!
//! 链路：`eratw_kernel_open` → `OP_LOAD_ARTIFACT`（ProgramImage::open → AdaptedImage::from_image
//! → KernelExec<AdaptedImage>）→ `OP_CALL_FUNCTION` / `OP_STEP`（预算续跑）→ `OP_GET_CONSOLE`
//! → `eratw_kernel_drain` → `OP_STATS` → `eratw_kernel_close`。所有请求/回复都按 wire 信封编码，
//! 经 `extern "C"` 的 C ABI 导出符号调用。
//!
//! 输出：
//!   `<out>/events.jsonl` — 与 golden 同 schema（UTF-16LE hex，逐行）。
//!   `<out>/state.json`   — 四键 `return_int/rng_state_hex/pc/call_depth`，含结尾换行。

#![deny(unsafe_op_in_unsafe_fn)]

#[allow(unused_extern_crates)]
extern crate eratw_kernel_ffi;

use std::env;
use std::ffi::c_char;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::ptr;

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
            ptr: ptr::null_mut(),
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
            self.k = ptr::null_mut();
        }
    }
}

struct Args {
    fixture: PathBuf,
    out: PathBuf,
    func: String,
    budget: u64,
}

fn parse_args() -> Result<Args, String> {
    let mut it = env::args().skip(1);
    let mut fixture = None;
    let mut out = None;
    let mut func = "MAIN".to_string();
    let mut budget = 1_000_000_000u64;
    while let Some(a) = it.next() {
        match a.as_str() {
            "--fixture" => fixture = Some(PathBuf::from(it.next().ok_or("--fixture needs a value")?)),
            "--out" => out = Some(PathBuf::from(it.next().ok_or("--out needs a value")?)),
            "--func" => func = it.next().ok_or("--func needs a value")?,
            "--max-instr-per-call" | "--budget" => {
                let v = it.next().ok_or("budget option needs a value")?;
                budget = v.parse::<u64>().map_err(|e| format!("bad budget {v:?}: {e}"))?;
                if budget == 0 {
                    return Err("budget must be > 0".into());
                }
            }
            "-h" | "--help" => {
                println!(
                    "usage: m0_real_driver --fixture <erbc-out dir> --out <dir> \
                     [--func MAIN] [--max-instr-per-call N]"
                );
                std::process::exit(0);
            }
            other => return Err(format!("unknown argument {other:?}")),
        }
    }
    Ok(Args {
        fixture: fixture.ok_or("missing --fixture <dir>")?,
        out: out.ok_or("missing --out <dir>")?,
        func,
        budget,
    })
}

fn text(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn path_text(p: &Path) -> Result<Vec<u16>, String> {
    p.to_str()
        .map(text)
        .ok_or_else(|| format!("non-UTF-8 path: {}", p.display()))
}

fn read_errbuf(k: *const EratwKernel) -> String {
    let mut buf = [0u8; 512];
    let mut len: u32 = 0;
    let st = unsafe {
        eratw_kernel_last_error(k, buf.as_mut_ptr() as *mut c_char, buf.len() as u32, &mut len)
    };
    if st != w::STATUS_OK {
        return format!("<last_error status={st}>");
    }
    let n = (len as usize).min(buf.len());
    String::from_utf8_lossy(&buf[..n]).into_owned()
}

unsafe fn take_buf(out: &mut EratwByteBuf) -> Vec<u8> {
    let bytes = if out.ptr.is_null() || out.len == 0 {
        Vec::new()
    } else {
        unsafe { std::slice::from_raw_parts(out.ptr, out.len as usize) }.to_vec()
    };
    unsafe { eratw_kernel_buf_free(out) };
    bytes
}

fn open_session() -> Result<Session, String> {
    let abi = unsafe { eratw_kernel_abi_version() };
    if abi != w::ABI_VERSION {
        return Err(format!(
            "ABI version mismatch: kernel {abi:#010x} vs wire {:#010x}",
            w::ABI_VERSION
        ));
    }
    let cfg = w::KernelConfig {
        log_level: 0,
        heap_soft_limit_bytes: 0,
        window_max_blocks: 0,
        flags: w::KERNEL_FLAGS_NONE,
        log_path: None,
    };
    let cfg_bytes = cfg.encode().map_err(|e| format!("encode KernelConfig: {e}"))?;
    let mut k: *mut EratwKernel = ptr::null_mut();
    let st = unsafe {
        eratw_kernel_open(
            cfg_bytes.as_ptr(),
            cfg_bytes.len() as u32,
            &mut k as *mut *mut EratwKernel,
        )
    };
    if st != w::STATUS_OK || k.is_null() {
        return Err(format!("eratw_kernel_open failed: status={st}"));
    }
    Ok(Session { k })
}

fn send_safe(session: &Session, cmd: w::Cmd, what: &str) -> Result<(i32, w::ReplyEnvelope), String> {
    let req = cmd
        .request()
        .and_then(|r| r.encode())
        .map_err(|e| format!("{what}: encode request: {e}"))?;
    let mut out = EratwByteBuf::empty();
    let st = unsafe {
        eratw_kernel_call(
            session.k,
            req.as_ptr(),
            req.len() as u32,
            &mut out as *mut EratwByteBuf,
        )
    };
    let bytes = unsafe { take_buf(&mut out) };
    if bytes.is_empty() {
        return Err(format!(
            "{what}: C ABI returned status={st} without an envelope; last_error={}",
            read_errbuf(session.k)
        ));
    }
    let env = w::ReplyEnvelope::decode(&bytes).map_err(|e| {
        format!(
            "{what}: decode ReplyEnvelope: {e}; last_error={}",
            read_errbuf(session.k)
        )
    })?;
    if st != w::STATUS_OK || env.status != w::STATUS_OK {
        return Err(format!(
            "{what}: status={st} envelope_status={}; last_error={}",
            env.status,
            read_errbuf(session.k)
        ));
    }
    Ok((st, env))
}

fn decode_reply(env: &w::ReplyEnvelope, what: &str) -> Result<w::Reply, String> {
    w::Reply::decode(env.reply_tag, &env.reply).map_err(|e| format!("{what}: decode reply: {e}"))
}

fn hex_utf16le(units: &[u16]) -> String {
    let mut s = String::with_capacity(units.len() * 4);
    for u in units {
        let b = u.to_le_bytes();
        s.push_str(&format!("{:02x}{:02x}", b[0], b[1]));
    }
    s
}

fn run() -> Result<(), String> {
    let args = parse_args()?;
    let erbc = args.fixture.join("program.erbc");
    let meta = args.fixture.join("program.meta");
    let stmt_idx = args.fixture.join("program.stmt.idx");
    if !erbc.is_file() {
        return Err(format!("missing fixture: {}", erbc.display()));
    }
    let session = open_session()?;
    let load = w::LoadArtifact {
        erbc: path_text(&erbc)?,
        meta: path_text(&meta)?,
        stmt_idx: path_text(&stmt_idx)?,
    };
    let (_, env) = send_safe(&session, w::Cmd::LoadArtifact(load), "LoadArtifact")?;
    let w::Reply::Load(load_reply) =
        decode_reply(&env, "LoadArtifact").map_err(|e| format!("{e}; last_error={}", read_errbuf(session.k)))?
    else {
        return Err("LoadArtifact: expected Load reply".into());
    };
    println!(
        "LOAD program_id={} fixture={}",
        load_reply.program_id,
        args.fixture.display()
    );

    let (_, env) = send_safe(&session, w::Cmd::Stats, "Stats(before)")?;
    let w::Reply::Stats(before) = decode_reply(&env, "Stats(before)")? else {
        return Err("Stats(before): expected Stats reply".into());
    };
    println!(
        "STATS mapped_program_bytes={} program_strings_bytes={} block_blocks={} block_window_bytes={} poisoned={}",
        before.mapped_program_bytes,
        before.program_strings_bytes,
        before.block_blocks,
        before.block_window_bytes,
        before.poisoned
    );

    let call = w::CallFunction {
        name: text(&args.func),
        max_instructions: args.budget,
        now_ms: 0,
    };
    let (_, mut cur) = send_safe(&session, w::Cmd::CallFunction(call), "CallFunction")?;
    let mut budget_yields = 0u64;
    let returned;
    let mut executed_total;
    loop {
        let w::Reply::Step(rep) = decode_reply(&cur, "CallFunction/Step")? else {
            return Err("CallFunction/Step: expected Step reply".into());
        };
        executed_total = rep.executed;
        match rep.yield_kind {
            w::YieldKind::Returned => {
                returned = rep;
                break;
            }
            w::YieldKind::Aborted => return Err("execution aborted".into()),
            w::YieldKind::BudgetExhausted => {
                budget_yields += 1;
                if budget_yields > 1_000_000 {
                    return Err("too many BudgetExhausted yields (possible livelock)".into());
                }
                let step = w::Step {
                    max_instructions: args.budget,
                    now_ms: 0,
                };
                let (_, env) = send_safe(&session, w::Cmd::Step(step), "Step")?;
                cur = env;
            }
        }
    }

    let mut chunks = Vec::new();
    let mut since = 0u64;
    loop {
        let (_, env) = send_safe(&session, w::Cmd::GetConsole(w::GetConsole { since_seq: since }), "GetConsole")?;
        let w::Reply::Console(delta) = decode_reply(&env, "GetConsole")? else {
            return Err("GetConsole: expected Console reply".into());
        };
        if delta.chunks.is_empty() {
            break;
        }
        let last = delta.chunks.last().expect("non-empty").seq;
        chunks.extend(delta.chunks);
        if last + 1 <= since {
            break;
        }
        since = last + 1;
    }

    // 拉取 drain：M0 恒为 OK/空事件；证明该导出经过 C ABI 且与 call 不冲突。
    let mut drain_buf = EratwByteBuf::empty();
    let dst = unsafe { eratw_kernel_drain(session.k, &mut drain_buf) };
    let dbytes = unsafe { take_buf(&mut drain_buf) };
    let denv = w::ReplyEnvelope::decode(&dbytes)
        .map_err(|e| format!("drain: decode envelope: {e}"))?;
    if dst != w::STATUS_OK || denv.status != w::STATUS_OK {
        return Err(format!("drain failed: status={dst} env={}", denv.status));
    }
    if denv.reply_tag != 0 || !denv.reply.is_empty() || !denv.events.is_empty() {
        return Err("drain: expected empty M0 event batch".into());
    }

    let (_, env) = send_safe(&session, w::Cmd::Stats, "Stats(after)")?;
    let w::Reply::Stats(after) = decode_reply(&env, "Stats(after)")? else {
        return Err("Stats(after): expected Stats reply".into());
    };

    fs::create_dir_all(&args.out).map_err(|e| format!("create {}: {e}", args.out.display()))?;
    let mut events = String::new();
    for c in &chunks {
        match c.kind {
            w::PrintKind::Text => events.push_str(&format!(
                "{{\"seq\":{},\"kind\":\"print\",\"utf16le_hex\":\"{}\"}}\n",
                c.seq,
                hex_utf16le(&c.text)
            )),
            w::PrintKind::Newline => {
                events.push_str(&format!("{{\"seq\":{},\"kind\":\"newline\"}}\n", c.seq))
            }
        }
    }
    fs::write(args.out.join("events.jsonl"), events.as_bytes())
        .map_err(|e| format!("write events.jsonl: {e}"))?;
    let return_int = if returned.value_kind == w::ValueKind::Int {
        returned.int
    } else {
        0
    };
    let state = format!(
        "{{\"return_int\":{},\"rng_state_hex\":\"\",\"pc\":0,\"call_depth\":0}}\n",
        return_int
    );
    fs::write(args.out.join("state.json"), state.as_bytes())
        .map_err(|e| format!("write state.json: {e}"))?;

    println!(
        "DONE return_int={} events={} executed={} budget_yields={} \
         map_bytes={} strings_bytes={} block_blocks={} heap_used={} heap_peak={}",
        return_int,
        chunks.len(),
        executed_total,
        budget_yields,
        after.mapped_program_bytes,
        after.program_strings_bytes,
        after.block_blocks,
        after.heap_used,
        after.heap_peak
    );
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("m0_real_driver: {e}");
            ExitCode::from(2)
        }
    }
}
