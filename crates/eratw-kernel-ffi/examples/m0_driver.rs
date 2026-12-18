//! `m0_driver` — 通过 C ABI 导出函数驱动的 M0 对拍/冒烟样例（CONTRACT-RUST-KERNEL §4.4/M0-2..4、M0-8）。
//!
//! 用法：
//!   m0_driver --fixture <erbc-out 目录> --out <输出目录> [--max-instr-per-call N] [--smoke-only]
//!
//! 只通过 `extern "C"` 声明调用 `eratw_kernel_*` 导出符号，不触及内核的 Rust 内部 API；
//! 请求/回复的 payload 编解码用 `eratw-kernel-wire`（那本身就是线上协议，不属于内核内部）。
//!
//! 输出（正常模式）：
//!   - `<out>/events.jsonl`：每行 `{"seq":N,"kind":"print","utf16le_hex":"..."}` 或
//!     `{"seq":N,"kind":"newline"}`；`seq` 连续。
//!   - `<out>/state.json`：`{"return_int":N,"rng_state_hex":"","pc":0,"call_depth":0}`（M0 四键）。
//!
//! 夹具目录缺 `program.erbc` 时在两个模式下都打印 `SKIP: ...` 并以 0 退出（M0-8 条件项）。

#[allow(unused_extern_crates)]
extern crate eratw_kernel_ffi;

use std::env;
use std::fs;
use std::path::PathBuf;
use std::process::ExitCode;

use eratw_kernel_wire as w;

/// C ABI 的 opaque 句柄。
#[repr(C)]
struct EratwKernel {
    _private: [u8; 0],
}

/// C ABI 的字节缓冲（与 include/eratw_kernel.h 的 `EratwByteBuf` 布局一致）。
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
    fn eratw_kernel_buf_free(buf: *mut EratwByteBuf);
}

const DEFAULT_PER_CALL_BUDGET: u64 = 1_000_000_000_000;
const MAX_YIELD_LOOPS: u64 = 1_000_000;

struct Args {
    fixture: PathBuf,
    out: Option<PathBuf>,
    per_call_budget: u64,
    smoke_only: bool,
}

fn parse_args() -> Result<Args, String> {
    let mut it = env::args().skip(1);
    let mut fixture: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;
    let mut per_call_budget = DEFAULT_PER_CALL_BUDGET;
    let mut smoke_only = false;
    while let Some(a) = it.next() {
        match a.as_str() {
            "--fixture" => {
                let v = it.next().ok_or("--fixture needs a value")?;
                fixture = Some(PathBuf::from(v));
            }
            "--out" => {
                let v = it.next().ok_or("--out needs a value")?;
                out = Some(PathBuf::from(v));
            }
            "--max-instr-per-call" | "--budget" => {
                let v = it.next().ok_or("budget option needs a value")?;
                per_call_budget = v.parse::<u64>().map_err(|e| format!("bad budget {v:?}: {e}"))?;
                if per_call_budget == 0 {
                    return Err("budget must be > 0".into());
                }
            }
            "--smoke-only" => smoke_only = true,
            other => return Err(format!("unknown argument {other:?}")),
        }
    }
    let fixture = fixture.ok_or("missing --fixture <dir>")?;
    if !smoke_only && out.is_none() {
        return Err("missing --out <dir> (required unless --smoke-only)".into());
    }
    Ok(Args {
        fixture,
        out,
        per_call_budget,
        smoke_only,
    })
}

fn text(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

/// C ABI 调用的薄封装：发送一个 wire 信封，返回 (status, 解码后的 ReplyEnvelope 原始字节)。
unsafe fn c_call(k: *mut EratwKernel, req: &[u8]) -> Result<(i32, Vec<u8>), String> {
    let mut out = EratwByteBuf::empty();
    let st = unsafe { eratw_kernel_call(k, req.as_ptr(), req.len() as u32, &mut out) };
    let bytes = if out.ptr.is_null() || out.len == 0 {
        Vec::new()
    } else {
        unsafe { std::slice::from_raw_parts(out.ptr, out.len as usize) }.to_vec()
    };
    unsafe { eratw_kernel_buf_free(&mut out) };
    Ok((st, bytes))
}

fn hex_utf16le(units: &[u16]) -> String {
    let mut s = String::with_capacity(units.len() * 4);
    for u in units {
        let b = u.to_le_bytes();
        s.push_str(&format!("{:02x}{:02x}", b[0], b[1]));
    }
    s
}

fn send_cmd(
    k: *mut EratwKernel,
    cmd: w::Cmd,
    what: &str,
) -> Result<(i32, w::ReplyEnvelope), String> {
    let req = cmd
        .request()
        .and_then(|r| r.encode())
        .map_err(|e| format!("{what}: build request: {e}"))?;
    let (st, bytes) = unsafe { c_call(k, &req) }?;
    if bytes.is_empty() {
        return Ok((st, w::ReplyEnvelope::error(st)));
    }
    let env = w::ReplyEnvelope::decode(&bytes)
        .map_err(|e| format!("{what}: decode envelope: {e}"))?;
    Ok((st, env))
}

fn decode_reply(env: &w::ReplyEnvelope, what: &str) -> Result<w::Reply, String> {
    w::Reply::decode(env.reply_tag, &env.reply).map_err(|e| format!("{what}: decode reply: {e}"))
}

fn run() -> Result<ExitCode, String> {
    let args = parse_args()?;
    let erbc = args.fixture.join("program.erbc");
    let meta = args.fixture.join("program.meta");
    let stmt_idx = args.fixture.join("program.stmt.idx");
    if !erbc.is_file() {
        println!("SKIP: fixture not found: {}", erbc.display());
        return Ok(ExitCode::SUCCESS);
    }

    let abi = unsafe { eratw_kernel_abi_version() };
    if abi != w::ABI_VERSION {
        return Err(format!(
            "ABI version mismatch: kernel {:#010x} vs wire {:#010x}",
            abi,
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
    let cfg_bytes = cfg.encode().map_err(|e| format!("encode cfg: {e}"))?;
    let mut k: *mut EratwKernel = std::ptr::null_mut();
    let st = unsafe {
        eratw_kernel_open(
            cfg_bytes.as_ptr(),
            cfg_bytes.len() as u32,
            &mut k as *mut *mut EratwKernel,
        )
    };
    if st != 0 || k.is_null() {
        return Err(format!("eratw_kernel_open failed: status={st}"));
    }

    let result = (|| -> Result<ExitCode, String> {
        // 1) LoadArtifact（三路径，UTF-16）
        let load = w::LoadArtifact {
            erbc: text(&erbc.to_string_lossy()),
            meta: text(&meta.to_string_lossy()),
            stmt_idx: text(&stmt_idx.to_string_lossy()),
        };
        let (st, env) = send_cmd(k, w::Cmd::LoadArtifact(load), "LoadArtifact")?;
        if st != 0 || env.status != 0 {
            return Err(format!(
                "LoadArtifact failed: status={st} envelope={}",
                env.status
            ));
        }

        // 2) Stats 打印（stdout）
        let (st, env) = send_cmd(k, w::Cmd::Stats, "Stats")?;
        if st == 0 && env.status == 0 {
            if let Ok(w::Reply::Stats(s)) = decode_reply(&env, "Stats") {
                println!(
                    "STATS abi={}.{} heap_used={} heap_peak={} heap_soft_limit={} mapped_program_bytes={} program_strings_bytes={} block_window_bytes={} block_blocks={} console_bytes={} variables_bytes={} strings_live_bytes={} class_committed={:?}",
                    s.abi_major,
                    s.abi_minor,
                    s.heap_used,
                    s.heap_peak,
                    s.heap_soft_limit,
                    s.mapped_program_bytes,
                    s.program_strings_bytes,
                    s.block_window_bytes,
                    s.block_blocks,
                    s.console_bytes,
                    s.variables_bytes,
                    s.strings_live_bytes,
                    s.class_committed
                );
            }
        }

        if args.smoke_only {
            println!("SMOKE OK: loaded {}", erbc.display());
            return Ok(ExitCode::SUCCESS);
        }

        // 3) CallFunction("MAIN") + 预算耗尽循环 Step
        let call = w::CallFunction {
            name: text("MAIN"),
            max_instructions: args.per_call_budget,
            now_ms: 0,
        };
        let (st, env) = send_cmd(k, w::Cmd::CallFunction(call), "CallFunction")?;
        let mut executed_total;
        let mut loops = 0u64;
        let returned: Option<w::StepReport>;
        let mut cur = (st, env);
        loop {
            let (cst, cenv) = cur;
            if cst != 0 || cenv.status != 0 {
                return Err(format!(
                    "call/step failed: status={cst} envelope={}",
                    cenv.status
                ));
            }
            let w::Reply::Step(rep) = decode_reply(&cenv, "Step")? else {
                return Err("expected Reply::Step from CallFunction/Step".into());
            };
            executed_total = rep.executed;
            match rep.yield_kind {
                w::YieldKind::Returned => {
                    returned = Some(rep);
                    break;
                }
                w::YieldKind::Aborted => {
                    return Err("execution aborted (YieldKind::Aborted)".into());
                }
                w::YieldKind::BudgetExhausted => {
                    loops += 1;
                    if loops > MAX_YIELD_LOOPS {
                        return Err("too many budget-exhausted yields; aborting driver".into());
                    }
                    let step = w::Step {
                        max_instructions: args.per_call_budget,
                        now_ms: 0,
                    };
                    cur = send_cmd(k, w::Cmd::Step(step), "Step")?;
                }
            }
        }

        // 4) 拉控制台（since 0，循环直到空批）
        let mut chunks: Vec<w::ConsoleChunk> = Vec::new();
        let mut since = 0u64;
        loop {
            let (st, env) = send_cmd(k, w::Cmd::GetConsole(w::GetConsole { since_seq: since }), "GetConsole")?;
            if st != 0 || env.status != 0 {
                return Err(format!("GetConsole failed: status={st} envelope={}", env.status));
            }
            let w::Reply::Console(delta) = decode_reply(&env, "GetConsole")? else {
                return Err("expected Reply::Console".into());
            };
            if delta.chunks.is_empty() {
                break;
            }
            let last = delta.chunks.last().map(|c| c.seq).unwrap_or(since);
            chunks.extend(delta.chunks);
            if last + 1 <= since {
                break;
            }
            since = last + 1;
        }

        // 5) 写 events.jsonl / state.json
        let out_dir = args.out.as_ref().expect("out dir checked");
        fs::create_dir_all(out_dir).map_err(|e| format!("create out dir: {e}"))?;
        let mut ev = String::new();
        for c in &chunks {
            match c.kind {
                w::PrintKind::Text => {
                    ev.push_str(&format!(
                        "{{\"seq\":{},\"kind\":\"print\",\"utf16le_hex\":\"{}\"}}\n",
                        c.seq,
                        hex_utf16le(&c.text)
                    ));
                }
                w::PrintKind::Newline => {
                    ev.push_str(&format!("{{\"seq\":{},\"kind\":\"newline\"}}\n", c.seq));
                }
            }
        }
        fs::write(out_dir.join("events.jsonl"), ev.as_bytes())
            .map_err(|e| format!("write events.jsonl: {e}"))?;

        let rep = returned.expect("returned report present");
        let return_int = if rep.value_kind == w::ValueKind::Int {
            rep.int
        } else {
            0
        };
        let state = format!(
            "{{\"return_int\":{},\"rng_state_hex\":\"\",\"pc\":0,\"call_depth\":0}}",
            return_int
        );
        fs::write(out_dir.join("state.json"), state.as_bytes())
            .map_err(|e| format!("write state.json: {e}"))?;

        // 6) 收尾 Stats（stdout，便于耳朵核对）
        let (st, env) = send_cmd(k, w::Cmd::Stats, "Stats")?;
        if st == 0 && env.status == 0 {
            if let Ok(w::Reply::Stats(s)) = decode_reply(&env, "Stats") {
                println!(
                    "FINAL heap_used={} heap_peak={} alloc_count={} console_bytes={} executed={} chunks={}",
                    s.heap_used, s.heap_peak, s.alloc_count, s.console_bytes, executed_total, chunks.len()
                );
            }
        }
        println!(
            "DONE return_int={} events={} executed={}",
            return_int,
            chunks.len(),
            executed_total
        );
        Ok(ExitCode::SUCCESS)
    })();

    unsafe { eratw_kernel_close(k) };
    result
}

fn main() -> ExitCode {
    match run() {
        Ok(code) => code,
        Err(e) => {
            eprintln!("m0_driver: {e}");
            ExitCode::from(2)
        }
    }
}
