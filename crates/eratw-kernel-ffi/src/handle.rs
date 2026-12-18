//! 句柄 `EratwKernel` 与 wire 命令分发（单线程会话；`last_error` 固定栈缓冲）。
//!
//! 分发语义（契约 §4.3 / 设计 §7.5–7.7）：
//!
//! - Poisoned 后只放行 `OP_STATS`，其余命令（含 `OP_LOAD_ARTIFACT` / `OP_SET_HEAP_LIMIT` /
//!   `OP_CALL_FUNCTION` / `OP_STEP` / `OP_GET_CONSOLE`）与 `drain` 一律返回
//!   `STATUS_POISONED`（9）。`last_error` / `close` 永远可用。
//! - `OP_CALL_FUNCTION` 在运行中（预算让步后）返回 `STATUS_INVALID_ARG`（1），这是 M0 固定口径；
//!   每次新调用把 abort 标志清零（一次性取消语义），并重置该次调用的 `executed` 累计。
//! - `OP_STEP` 的 `executed` 按「本次 call 累计语句数」上报（`call_executed` 累加）。
//! - `LoadArtifact`：重复装载 → `STATUS_INVALID_ARG`；文件不可读 / 解码失败 →
//!   `STATUS_LOAD_ERROR`（6）+ `last_error` 以 `load: ` 开头；坏产物 **不** Poison 会话。
//!   真实 erbc.v1（`ERBC` 魔数）走 `ProgramImage::open` → `AdaptedImage::from_image` 接入；
//!   其余仍按既有 ERIM 测试镜像 `ProgramBuilder::decode` 装载，两条路径共享同一套 C ABI 语义。

use core::fmt;
use core::sync::atomic::{AtomicBool, AtomicPtr, Ordering};
use std::path::Path;
use std::sync::atomic::AtomicBool as CoreAtomicBool;
use std::thread::ThreadId;

use eratw_kernel_wire as w;
use eratw_vm_ir::{LoadOptions, ProgramImage};
use eratw_vm_runtime::AdaptedImage;
use eratw_vm_exec::{
    CallError, ConsoleChunk as ExecConsoleChunk, ConsoleDelta, ExecConfig, ExecStats, FlatImage,
    KernelExec, OomReport, PrintKind, ProgramBuilder, StepOutcome, YieldKind,
};
use eratw_vm_types::{ErbError, ExecErrorKind};

use crate::error::*;

/// 句柄魔数（"ERATWKRN" 的 ASCII 小端读法）。
pub const KERNEL_MAGIC: u64 = 0x4552_4154_574B_524E;
/// `last_error` 固定缓冲字节数（尾随不写 NUL；`last_error` 导出负责 `len=所需`）。
pub const LAST_ERROR_CAP: usize = 512;

/// 已装载执行器（本 lane 仅接线装载层）：
/// - `Erim`: 既有测试/最小 ERIM 扁平镜像（`ProgramBuilder::encode`）；
/// - `Erbc`: 真实 erbc.v1 经 `ProgramImage::open` → `AdaptedImage::from_image` 适配后的镜像。
///
/// 两种镜像共用同一套 C ABI 分发、预算续跑、控制台、统计与错误映射语义；把分支限制在本枚举的
/// 转发方法内，避免 `dispatch`/`step` 等业务逻辑分叉。
pub enum SessionExec {
    Erim(KernelExec<FlatImage>),
    Erbc(KernelExec<AdaptedImage>),
}

impl SessionExec {
    pub fn abort_flag(&self) -> &CoreAtomicBool {
        match self {
            SessionExec::Erim(e) => e.abort_flag(),
            SessionExec::Erbc(e) => e.abort_flag(),
        }
    }
    pub fn is_poisoned(&self) -> bool {
        match self {
            SessionExec::Erim(e) => e.is_poisoned(),
            SessionExec::Erbc(e) => e.is_poisoned(),
        }
    }
    pub fn stats(&self) -> ExecStats {
        match self {
            SessionExec::Erim(e) => e.stats(),
            SessionExec::Erbc(e) => e.stats(),
        }
    }
    pub fn set_heap_limit(&mut self, bytes: u64) {
        match self {
            SessionExec::Erim(e) => e.set_heap_limit(bytes),
            SessionExec::Erbc(e) => e.set_heap_limit(bytes),
        }
    }
    pub fn is_running(&self) -> bool {
        match self {
            SessionExec::Erim(e) => e.is_running(),
            SessionExec::Erbc(e) => e.is_running(),
        }
    }
    pub fn oom_report(&self) -> Option<OomReport> {
        match self {
            SessionExec::Erim(e) => e.oom_report(),
            SessionExec::Erbc(e) => e.oom_report(),
        }
    }
    pub fn console_delta(&mut self, since_seq: u64) -> ConsoleDelta {
        match self {
            SessionExec::Erim(e) => e.console_delta(since_seq),
            SessionExec::Erbc(e) => e.console_delta(since_seq),
        }
    }
    pub fn call_function(
        &mut self,
        name: &str,
        max_instructions: u64,
        now_ms: u64,
    ) -> Result<StepOutcome, CallError> {
        match self {
            SessionExec::Erim(e) => e.call_function(name, max_instructions, now_ms),
            SessionExec::Erbc(e) => e.call_function(name, max_instructions, now_ms),
        }
    }
    pub fn step(&mut self, max_instructions: u64, now_ms: u64) -> Result<StepOutcome, CallError> {
        match self {
            SessionExec::Erim(e) => e.step(max_instructions, now_ms),
            SessionExec::Erbc(e) => e.step(max_instructions, now_ms),
        }
    }
}

/// 已装载程序：执行器 + program_id + 本次 call 的累计执行语句数。
pub struct Loaded {
    pub exec: SessionExec,
    pub program_id: u64,
    /// 当前 call 累计 `StepOutcome.executed`（新 `OP_CALL_FUNCTION` 清零；`OP_STEP` 累加）。
    pub call_executed: u64,
}

/// 内核会话句柄（C ABI 侧 opaque；`#[repr(C)]` + magic 校验）。
#[repr(C)]
pub struct EratwKernel {
    pub magic: u64,
    pub owner: ThreadId,
    pub loaded: Option<Loaded>,
    /// 堆软上限（`open` 的 `KernelConfig.heap_soft_limit_bytes`；`OP_SET_HEAP_LIMIT` 更新）。
    pub heap_limit: u64,
    /// 指向 `loaded.exec.abort_flag()` 的原子指针（arbitrary-thread abort 写这里）。
    pub abort_ptr: AtomicPtr<CoreAtomicBool>,
    /// 同线程重入闸（`eratw_kernel_call` 入口 swap(true)）。
    pub in_call: AtomicBool,
    pub last_error: [u8; LAST_ERROR_CAP],
    pub last_error_len: u32,
    pub next_program_id: u64,
}

/// 命令分发结果：状态码 + 可选回复载荷（Aborted 也带 `StepReport`）。
pub struct DispatchResult {
    pub status: i32,
    pub reply: Option<w::Reply>,
}

impl DispatchResult {
    pub fn ok(reply: w::Reply) -> Self {
        DispatchResult {
            status: STATUS_OK,
            reply: Some(reply),
        }
    }
    pub fn fail(status: i32) -> Self {
        DispatchResult {
            status,
            reply: None,
        }
    }
}

struct FmtBuf {
    buf: [u8; LAST_ERROR_CAP],
    len: usize,
}

impl fmt::Write for FmtBuf {
    fn write_str(&mut self, s: &str) -> fmt::Result {
        let bytes = s.as_bytes();
        let room = LAST_ERROR_CAP - self.len;
        let take = room.min(bytes.len());
        self.buf[self.len..self.len + take].copy_from_slice(&bytes[..take]);
        self.len += take;
        Ok(())
    }
}

impl EratwKernel {
    /// 新建句柄（`open` 成功路径）。`owner` 为当前线程。
    pub fn new(cfg: &w::KernelConfig) -> Self {
        let mut h = EratwKernel {
            magic: KERNEL_MAGIC,
            owner: std::thread::current().id(),
            loaded: None,
            heap_limit: cfg.heap_soft_limit_bytes,
            abort_ptr: AtomicPtr::new(core::ptr::null_mut()),
            in_call: AtomicBool::new(false),
            last_error: [0u8; LAST_ERROR_CAP],
            last_error_len: 0,
            next_program_id: 1,
        };
        h.last_error_len = 0;
        h
    }

    /// 是否已 Poisoned（OOM）；未装载时为 false。
    pub fn is_poisoned(&self) -> bool {
        self.loaded
            .as_ref()
            .map(|l| l.exec.is_poisoned())
            .unwrap_or(false)
    }

    /// `last_error` 当前字节（UTF-8，可能截断于 512 字节边界）。
    pub fn last_error_bytes(&self) -> &[u8] {
        &self.last_error[..self.last_error_len as usize]
    }

    /// 写入 `last_error`（栈上格式化，零分配；超长截断）。
    pub fn set_error_fmt(&mut self, args: fmt::Arguments<'_>) {
        let mut f = FmtBuf {
            buf: [0u8; LAST_ERROR_CAP],
            len: 0,
        };
        let _ = fmt::write(&mut f, args);
        self.last_error[..f.len].copy_from_slice(&f.buf[..f.len]);
        self.last_error_len = f.len as u32;
    }

    /// `KernelStats` 快照（未装载时返回 `abi` + `heap_soft_limit` 的零值快照）。
    pub fn stats(&self) -> w::KernelStats {
        match &self.loaded {
            Some(l) => kernel_stats_from(&l.exec.stats()),
            None => {
                let mut s = w::KernelStats::default();
                s.heap_soft_limit = self.heap_limit;
                s
            }
        }
    }
}

/// `ExecStats` → wire `KernelStats`。
pub fn kernel_stats_from(s: &ExecStats) -> w::KernelStats {
    w::KernelStats {
        abi_major: w::ABI_MAJOR,
        abi_minor: w::ABI_MINOR,
        heap_used: s.heap_used,
        heap_peak: s.heap_peak,
        alloc_count: s.alloc_count,
        heap_soft_limit: s.heap_soft_limit,
        class_committed: s.class_committed,
        mapped_program_bytes: s.mapped_program_bytes,
        program_strings_bytes: s.program_strings_bytes,
        block_window_bytes: s.block_window_bytes,
        block_blocks: s.block_blocks,
        variables_bytes: s.variables_bytes,
        strings_live_bytes: s.strings_live_bytes,
        strings_live_count: s.strings_live_count,
        console_bytes: s.console_bytes,
        module_bytes: s.module_bytes,
        poisoned: if s.poisoned { 1 } else { 0 },
        poison_class: s.poison_class,
    }
}

/// 分发一条已解码的 wire 命令（`call` 的业务主体；`drain` 不走这里）。
pub fn dispatch(h: &mut EratwKernel, cmd: w::Cmd) -> DispatchResult {
    if h.is_poisoned() && !matches!(cmd, w::Cmd::Stats) {
        return DispatchResult::fail(STATUS_POISONED);
    }
    match cmd {
        w::Cmd::Stats => DispatchResult::ok(w::Reply::Stats(h.stats())),
        w::Cmd::SetHeapLimit(l) => {
            h.heap_limit = l.bytes;
            if let Some(loaded) = h.loaded.as_mut() {
                loaded.exec.set_heap_limit(l.bytes);
            }
            DispatchResult::ok(w::Reply::Empty)
        }
        w::Cmd::LoadArtifact(a) => load_artifact(h, &a),
        w::Cmd::CallFunction(c) => call_function(h, &c),
        w::Cmd::Step(s) => step(h, &s),
        w::Cmd::GetConsole(g) => get_console(h, g.since_seq),
    }
}

fn step_report(out: StepOutcome, executed: u64) -> (i32, w::Reply) {
    match out.kind {
        YieldKind::Returned { has_value, int } => (
            STATUS_OK,
            w::Reply::Step(w::StepReport::returned(
                has_value,
                int,
                executed,
                out.console_seq,
            )),
        ),
        YieldKind::BudgetExhausted { .. } => (
            STATUS_OK,
            w::Reply::Step(w::StepReport::budget_exhausted(executed, out.console_seq)),
        ),
        YieldKind::Aborted => (
            STATUS_ABORTED,
            w::Reply::Step(w::StepReport::aborted(executed, out.console_seq)),
        ),
    }
}

fn load_artifact(h: &mut EratwKernel, a: &w::LoadArtifact) -> DispatchResult {
    if h.loaded.is_some() {
        h.set_error_fmt(format_args!("load: program already loaded"));
        return DispatchResult::fail(STATUS_INVALID_ARG);
    }
    let path = String::from_utf16_lossy(&a.erbc);
    if path.is_empty() {
        h.set_error_fmt(format_args!("load: empty erbc path"));
        return DispatchResult::fail(STATUS_INVALID_ARG);
    }
    let bytes = match std::fs::read(&path) {
        Ok(b) => b,
        Err(e) => {
            h.set_error_fmt(format_args!("load: cannot read {}: {}", path, e));
            return DispatchResult::fail(STATUS_LOAD_ERROR);
        }
    };
    // 真实 erbc.v1 与 M0 既有 ERIM 测试镜像分流：只在本装载装配层分支，二者在装载后使用同一
    // 套 C ABI 语义。ERBC 魔数只用于识别真实容器，坏 ERIM 样本仍落既有 errbuf 文案。
    let mut exec = if bytes.starts_with(b"ERBC") {
        let meta_path = String::from_utf16_lossy(&a.meta);
        let stmt_path = String::from_utf16_lossy(&a.stmt_idx);
        if meta_path.is_empty() || stmt_path.is_empty() {
            h.set_error_fmt(format_args!(
                "load: erbc requires program.meta and program.stmt.idx paths"
            ));
            return DispatchResult::fail(STATUS_LOAD_ERROR);
        }
        let image = match ProgramImage::open(
            Path::new(&path),
            Path::new(&meta_path),
            Path::new(&stmt_path),
            &LoadOptions::default(),
        ) {
            Ok(img) => img,
            Err(e) => {
                h.set_error_fmt(format_args!("load: erbc: {}", e));
                return DispatchResult::fail(STATUS_LOAD_ERROR);
            }
        };
        let adapted = match AdaptedImage::from_image(&image) {
            Ok(a) => a,
            Err(e) => {
                h.set_error_fmt(format_args!("load: adapter: {}", e));
                return DispatchResult::fail(STATUS_LOAD_ERROR);
            }
        };
        SessionExec::Erbc(KernelExec::new(adapted, ExecConfig::default()))
    } else {
        let image = match ProgramBuilder::decode(&bytes) {
            Ok(img) => img,
            Err(msg) => {
                h.set_error_fmt(format_args!("load: {}", msg));
                return DispatchResult::fail(STATUS_LOAD_ERROR);
            }
        };
        SessionExec::Erim(KernelExec::new(image, ExecConfig::default()))
    };
    exec.set_heap_limit(h.heap_limit);
    let pid = h.next_program_id.max(1);
    h.next_program_id = pid.wrapping_add(1);
    let loaded = Loaded {
        exec,
        program_id: pid,
        call_executed: 0,
    };
    h.loaded = Some(loaded);
    // 指针必须在 `loaded` 落进 `h.loaded` 之后再取：此前取的是栈上局部值的地址，
    // 移入 `Option<Loaded>` 后即失效（abort 会写进已死栈槽）。
    if let Some(loaded) = h.loaded.as_ref() {
        let abort_ptr =
            loaded.exec.abort_flag() as *const CoreAtomicBool as *mut CoreAtomicBool;
        h.abort_ptr.store(abort_ptr, Ordering::Release);
    }
    DispatchResult::ok(w::Reply::Load(w::LoadReply { program_id: pid }))
}

fn map_call_error(h: &mut EratwKernel, e: CallError) -> DispatchResult {
    match e {
        CallError::Erb(erb) => match &erb {
            ErbError::Aborted => DispatchResult::fail(STATUS_ABORTED),
            ErbError::Exec { kind, .. } if matches!(kind, ExecErrorKind::OutOfMemory) => {
                let rep = h.loaded.as_ref().and_then(|l| l.exec.oom_report());
                match rep {
                    Some(r) => h.set_error_fmt(format_args!(
                        "class={} requested={} committed={} limit={}",
                        r.class, r.requested, r.committed, r.limit
                    )),
                    None => h.set_error_fmt(format_args!("{}", erb.display_text())),
                }
                DispatchResult::fail(STATUS_OOM)
            }
            _ => {
                h.set_error_fmt(format_args!("{}", erb.display_text()));
                DispatchResult::fail(STATUS_SCRIPT_ERROR)
            }
        },
        CallError::NoSuchFunction(name) => {
            h.set_error_fmt(format_args!("script: no such function: {}", name));
            DispatchResult::fail(STATUS_SCRIPT_ERROR)
        }
        CallError::InCall => {
            h.set_error_fmt(format_args!("call: already in call"));
            DispatchResult::fail(STATUS_INVALID_ARG)
        }
        CallError::NotInCall => {
            h.set_error_fmt(format_args!("call: not in call"));
            DispatchResult::fail(STATUS_INVALID_ARG)
        }
    }
}

fn call_function(h: &mut EratwKernel, c: &w::CallFunction) -> DispatchResult {
    if h.loaded.is_none() {
        h.set_error_fmt(format_args!("call: not open (OP_LOAD_ARTIFACT first)"));
        return DispatchResult::fail(STATUS_NOT_OPEN);
    }
    let name = String::from_utf16_lossy(&c.name);
    let name_ref: &str = name.as_str();

    let running = {
        let loaded = h.loaded.as_ref().unwrap();
        loaded.exec.is_running()
    };
    if running {
        h.set_error_fmt(format_args!("call: already running (use OP_STEP)"));
        return DispatchResult::fail(STATUS_INVALID_ARG);
    }

    let outcome = {
        let loaded = h.loaded.as_mut().unwrap();
        // 新调用：一次性取消语义，清掉上一次 abort 标志；累计 executed 归零。
        loaded.exec.abort_flag().store(false, Ordering::Relaxed);
        loaded.call_executed = 0;
        loaded
            .exec
            .call_function(name_ref, c.max_instructions, c.now_ms)
    };

    match outcome {
        Ok(out) => {
            let executed = out.executed;
            let (status, reply) = step_report(out, executed);
            if let Some(loaded) = h.loaded.as_mut() {
                loaded.call_executed = executed;
            }
            DispatchResult {
                status,
                reply: Some(reply),
            }
        }
        Err(e) => map_call_error(h, e),
    }
}

fn step(h: &mut EratwKernel, s: &w::Step) -> DispatchResult {
    if h.loaded.is_none() {
        h.set_error_fmt(format_args!("step: not open (OP_LOAD_ARTIFACT first)"));
        return DispatchResult::fail(STATUS_NOT_OPEN);
    }
    let outcome = {
        let loaded = h.loaded.as_mut().unwrap();
        loaded.exec.step(s.max_instructions, s.now_ms)
    };
    match outcome {
        Ok(out) => {
            let total = {
                let loaded = h.loaded.as_mut().unwrap();
                loaded.call_executed = loaded.call_executed.saturating_add(out.executed);
                loaded.call_executed
            };
            let (status, reply) = step_report(out, total);
            DispatchResult {
                status,
                reply: Some(reply),
            }
        }
        Err(e) => map_call_error(h, e),
    }
}

fn get_console(h: &mut EratwKernel, since_seq: u64) -> DispatchResult {
    let Some(loaded) = h.loaded.as_mut() else {
        h.set_error_fmt(format_args!("console: not open (OP_LOAD_ARTIFACT first)"));
        return DispatchResult::fail(STATUS_NOT_OPEN);
    };
    let delta = loaded.exec.console_delta(since_seq);
    let chunks: Vec<w::ConsoleChunk> = delta
        .chunks
        .iter()
        .map(|c: &ExecConsoleChunk| w::ConsoleChunk {
            seq: c.seq,
            kind: match c.kind {
                PrintKind::Text => w::PrintKind::Text,
                PrintKind::Newline => w::PrintKind::Newline,
            },
            text: c.text.units().to_vec(),
        })
        .collect();
    DispatchResult::ok(w::Reply::Console(w::ConsoleDelta {
        seq_base: delta.seq_base,
        chunks,
    }))
}

/// 测试辅助：直接以 `(status, ReplyEnvelope)` 形式分发（`call`/`drain` 共用组包逻辑）。
pub fn envelope_for(result: DispatchResult) -> w::ReplyEnvelope {
    match result.reply {
        Some(reply) => match (result.status, reply.envelope()) {
            (STATUS_OK, Ok(env)) => env,
            (status, Ok(mut env)) => {
                env.status = status;
                env
            }
            (status, Err(_)) => w::ReplyEnvelope::error(status),
        },
        None => w::ReplyEnvelope::error(result.status),
    }
}
