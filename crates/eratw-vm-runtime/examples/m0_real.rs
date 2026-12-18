//! m0_real：真实 erbc.v1 夹具驱动（输出口径同 `crates/eratw-kernel-ffi/examples/m0_driver.rs` / k0-oracle）。
//!
//! 用法：
//!   m0_real --erbc-dir <erbc-out 目录> --out-dir <输出目录>
//!           [--func <函数名，默认=按 program.entry_function 索引取入口>]
//!           [--max-instr-per-call <每次 step 的指令预算，默认 1_000_000>]
//!           [--max-steps <累计语句上限，默认 50_000_000>]
//!
//! 预算续跑：`--max-instr-per-call` 取小值（如 1）时，外层循环把 `BudgetExhausted`
//! 当作「按预算截断」继续调用，直到函数返回或累计达到 `--max-steps`；因此结果与
//! 单次大预算一致。
//!
//! 输出：
//!   <out>/events.jsonl  —— 行格式 `{"seq":N,"kind":"print","utf16le_hex":"..."}` / `{"seq":N,"kind":"newline"}`
//!   <out>/state.json    —— `{"return_int":N,"rng_state_hex":"","pc":0,"call_depth":0}`（含结尾换行，与 golden 逐字节一致）
//!
//! 缺 `program.erbc` 时打印 `SKIP: ...` 并以 0 退出（夹具缺失不是失败）。

use std::fs;
use std::path::PathBuf;
use std::process::ExitCode;

use eratw_vm_exec::{ExecConfig, KernelExec};
use eratw_vm_runtime::{console_event_lines, run_entry, run_entry_id, AdaptedImage, AdapterError};

struct Args {
    erbc_dir: Option<PathBuf>,
    out_dir: Option<PathBuf>,
    func: Option<String>,
    max_instr_per_call: u64,
    max_steps: u64,
}

fn parse_args() -> Result<Args, String> {
    let mut args = Args {
        erbc_dir: None,
        out_dir: None,
        func: None,
        max_instr_per_call: 1_000_000,
        max_steps: 50_000_000,
    };
    let mut it = std::env::args().skip(1);
    while let Some(a) = it.next() {
        match a.as_str() {
            "--erbc-dir" => {
                args.erbc_dir = Some(PathBuf::from(it.next().ok_or("--erbc-dir needs a directory")?));
            }
            "--out-dir" => {
                args.out_dir = Some(PathBuf::from(it.next().ok_or("--out-dir needs a directory")?));
            }
            "--func" => args.func = Some(it.next().ok_or("--func needs a name")?),
            "--max-instr-per-call" => {
                let v = it.next().ok_or("--max-instr-per-call needs a value")?;
                args.max_instr_per_call = v.parse::<u64>().map_err(|_| format!("bad --max-instr-per-call `{v}`"))?;
            }
            "--max-steps" => {
                let v = it.next().ok_or("--max-steps needs a value")?;
                args.max_steps = v.parse::<u64>().map_err(|_| format!("bad --max-steps `{v}`"))?;
            }
            "-h" | "--help" => {
                println!(
                    "usage: m0_real --erbc-dir <dir> --out-dir <dir> [--func NAME] \
                     [--max-instr-per-call N] [--max-steps N]"
                );
                std::process::exit(0);
            }
            other => return Err(format!("unknown argument `{other}`")),
        }
    }
    Ok(args)
}

fn run() -> Result<ExitCode, String> {
    let args = parse_args()?;
    let erbc_dir = args.erbc_dir.ok_or("missing --erbc-dir <erbc-out dir>")?;
    let out_dir = args.out_dir.ok_or("missing --out-dir <dir>")?;
    if args.max_instr_per_call == 0 {
        return Err("--max-instr-per-call must be >= 1".into());
    }

    let adapted = match AdaptedImage::open(&erbc_dir) {
        Ok(a) => a,
        Err(AdapterError::Io(m)) if m.contains("program.erbc") => {
            println!("SKIP: fixture has no program.erbc ({m})");
            return Ok(ExitCode::SUCCESS);
        }
        Err(e) => return Err(format!("adapter: {e}")),
    };
    let entry_id = adapted.entry_function_id();
    let explicit_func = args.func;
    let func = explicit_func
        .clone()
        .unwrap_or_else(|| adapted.entry_function_name().to_string());
    let mut kernel = KernelExec::new(adapted, ExecConfig::default());
    let (ret, steps) = match explicit_func {
        Some(_) => run_entry(&mut kernel, &func, args.max_steps, args.max_instr_per_call),
        None => run_entry_id(&mut kernel, entry_id, args.max_steps, args.max_instr_per_call),
    }
    .map_err(|e| format!("run: {e}"))?;
    let events = console_event_lines(&kernel.console_delta(0));

    fs::create_dir_all(&out_dir).map_err(|e| format!("create {}: {e}", out_dir.display()))?;
    let mut body = String::new();
    for line in &events {
        body.push_str(line);
        body.push('\n');
    }
    let events_path = out_dir.join("events.jsonl");
    fs::write(&events_path, body).map_err(|e| format!("write {}: {e}", events_path.display()))?;
    // golden 的 state.json 以换行结尾；保持逐字节一致。
    let state = format!("{{\"return_int\":{ret},\"rng_state_hex\":\"\",\"pc\":0,\"call_depth\":0}}\n");
    let state_path = out_dir.join("state.json");
    fs::write(&state_path, state).map_err(|e| format!("write {}: {e}", state_path.display()))?;

    println!(
        "m0_real erbc_dir={} func={func} return_int={ret} steps={steps} events={}",
        erbc_dir.display(),
        events.len()
    );
    Ok(ExitCode::SUCCESS)
}

fn main() -> ExitCode {
    match run() {
        Ok(code) => code,
        Err(e) => {
            eprintln!("error: {e}");
            ExitCode::from(1)
        }
    }
}
