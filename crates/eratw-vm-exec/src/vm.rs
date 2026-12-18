//! KernelExec：M0 执行状态机（单线程；每个 KernelExec 归一个线程所有）。
//!
//! 状态：`Idle → Running → Running… → Returned | Failed | Aborted`。
//! - `step(max_instructions, now_ms)`：执行至多 `max_instructions` 条语句（预算单位 = 语句条数）；
//!   预算耗尽时停在**语句边界且该条语句已提交**，返回 `BudgetExhausted`，下次 `step` 确定性续跑。
//! - `max_instructions == 0`：立即返回 `BudgetExhausted{executed: 0}`（不执行、不改状态）。
//! - `abort_flag` 在每条语句边界检查；置位后 `step` 返回 `Aborted` 并停在 `Aborted` 状态。
//! - 预算/派生内存超软上限：进入 `poisoned`（`poison_class` 记录类别），`phase=Failed`，
//!   锁存 `OutOfMemory` 错误；之后任何 `step` 都返回同一错误，必须由宿主重建 KernelExec。
#![forbid(unsafe_code)]

use std::collections::HashSet;
use std::sync::atomic::AtomicBool;

use eratw_vm_ports::{BudgetClass, BudgetError, BudgetSnapshot, HeapBudget};
use eratw_vm_rng::Sfmt19937;
use eratw_vm_types::{ErbError, ErbInt, ErbStr, ExecErrorKind, Value};

use crate::dispatch::DispatchTable;
use crate::error::CallError;
use crate::source::{
    ExprIdx, FlatImage, FlatStmtSource, FnId, FormIdx, StmtIdx, NO_DST, OP_COUNT,
};

/// 调用栈深度上限（M0 常量；ExecConfig 冻结签名里没有此字段）。
pub const MAX_CALL_DEPTH: usize = 256;

/// M3d：表达式内用户函数同步调用的步数护栏（Kotlin 表达式求值直接调用，无独立步上限；
/// 这里给一个足够大但有限的上界，避免表达式里的死循环把宿主挂死）。
pub const MAX_EXPR_CALL_STEPS: u64 = 1_000_000;

/// 执行配置（冻结形状；M0 只读不写）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ExecConfig {
    pub max_expr_depth: u32,
    pub block_stmts: u32,
    pub max_blocks: u32,
}

impl Default for ExecConfig {
    fn default() -> Self {
        ExecConfig {
            max_expr_depth: 256,
            block_stmts: 4096,
            max_blocks: 8,
        }
    }
}

/// `step` 的让出原因（M0 只三种；async/await 变体留给 M5）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum YieldKind {
    /// 顶层函数返回（`has_value=false` 时 `int=0`）。
    Returned { has_value: bool, int: ErbInt },
    /// 本次预算耗尽，可续跑。
    BudgetExhausted { executed: u64 },
    /// 被 abort 标志中止。
    Aborted,
}

/// 一次 `step` 的结果。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StepOutcome {
    pub kind: YieldKind,
    pub executed: u64,
    pub console_seq: u64,
}

/// M3a 等待态（不破坏 `YieldKind` 既有三变体：FFI 的穷尽匹配保持编译）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Awaiting {
    Input,
    Time { until_ms: u64 },
}

/// `step_ext` / `resume` 的扩展结果：旧三态在 `Yield`，等待态单列。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ExtendedYield {
    Yield(StepOutcome),
    AwaitingInput { executed: u64 },
    AwaitingTime { executed: u64, until_ms: u64 },
}

/// 一次 FOR/REPEAT 运行的循环上下文（按调用帧回退；取代 C# 的静态 JumpTo/COUNT）。
#[derive(Clone, Copy, Debug)]
pub(crate) struct LoopState {
    pub rec: u32,
    pub counter: i64,
    pub end: i64,
    pub step: i64,
    pub repeat: bool,
}

/// M3b 数据节条目：DATA 的字符串表达式句柄 / DATAFORM 的模板句柄。
/// 只登记句柄、不立即求值——值在消费（STRDATA 选中该组）时求值，
/// 对齐 C# Process.ScriptProc.cs:849-858（DATA 行的 Term 在消费循环里才 `GetStrValue`）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum DataItem {
    Expr(ExprIdx),
    Form(FormIdx),
}

/// M3b 运行时数据表（`DATA`/`DATAFORM` 插入、`DATALIST`..`ENDLIST` 成组、`STRDATA` 读取、`RESETDATA` 清空）。
///
/// 与 C# 的差异：C# 的 dataList 是装载期挂在消费者语句上的静态结构（ErbLoader.cs:1466-1499），
/// 没有运行时表；FlatImage 还没有消费者侧边表，故本 exec 用运行时表承载「插入/读取/重置」。
/// 每组 = 一个可选条目列表（单行 DATA/DATAFORM 为 len=1 组；DATALIST..ENDLIST 为多行组）。
#[derive(Debug, Default)]
pub(crate) struct DataTable {
    pub groups: Vec<Vec<DataItem>>,
    /// 打开中的 DATALIST 累积器（None = 不在 DATALIST 内）。
    pub open: Option<Vec<DataItem>>,
}

impl DataTable {
    pub fn clear(&mut self) {
        self.groups.clear();
        self.open = None;
    }
}

/// 控制台片段类型。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PrintKind {
    Text,
    Newline,
}

/// 控制台片段（`seq` 全局单调递增，不复用）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ConsoleChunk {
    pub seq: u64,
    pub kind: PrintKind,
    pub text: ErbStr,
}

/// `console_delta` 返回：`seq >= seq_base` 的片段（按输出顺序）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ConsoleDelta {
    pub seq_base: u64,
    pub chunks: Vec<ConsoleChunk>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Phase {
    Idle,
    Running,
    Returned,
    Failed,
    Aborted,
}

/// 调用帧：locals / args 用扁平 arena（基址 + 长度），返回值写入调用者局部槽 `ret_dst`。
#[derive(Clone, Copy, Debug)]
pub(crate) struct Frame {
    #[allow(dead_code)]
    pub fn_id: u32,
    pub pc: StmtIdx,
    pub int_base: u32,
    pub int_len: u32,
    pub str_base: u32,
    pub str_len: u32,
    pub arg_int_base: u32,
    pub arg_int_len: u32,
    pub arg_str_base: u32,
    pub arg_str_len: u32,
    pub ret_dst: u32,
    pub charged_vars: u64,
    /// 进入该帧时的循环栈深度；RETURN 时回退到此处。
    pub loop_base: u32,
}

#[derive(Clone, Debug, Default)]
pub(crate) struct Counters {
    pub calls: u64,
    pub returns: u64,
    pub callforms: u64,
    pub prints: u64,
    pub statements: u64,
    pub errors: u64,
    pub aborts: u64,
    pub max_depth: u32,
    pub extra_args_ignored: u64,
}

/// 统计快照（OP_STATS 填充用；wire 侧字段是它的子集）。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ExecStats {
    pub calls: u64,
    pub returns: u64,
    pub callforms: u64,
    pub prints: u64,
    pub statements: u64,
    pub errors: u64,
    pub aborts: u64,
    pub heap_used: u64,
    pub heap_peak: u64,
    pub alloc_count: u64,
    pub heap_soft_limit: u64,
    pub class_committed: [u64; 8],
    pub mapped_program_bytes: u64,
    pub program_strings_bytes: u64,
    pub block_window_bytes: u64,
    pub block_blocks: u32,
    pub variables_bytes: u64,
    pub strings_live_bytes: u64,
    pub strings_live_count: u64,
    pub console_bytes: u64,
    pub module_bytes: u64,
    pub poisoned: bool,
    pub poison_class: u8,
    pub max_depth: u32,
    pub extra_args_ignored: u64,
}

/// OOM 报告（FFI `last_error` 首行 `class=… requested=… committed=… limit=…` 的来源）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct OomReport {
    pub class: u8,
    pub requested: u64,
    /// 失败时刻全局已记字节（`HeapBudget::live`）。
    pub committed: u64,
    pub limit: u64,
}

/// 单线程内核执行器（默认镜像类型 `FlatImage`；可泛型为其他 `FlatStmtSource`）。
pub struct KernelExec<S: FlatStmtSource = FlatImage> {
    image: S,
    cfg: ExecConfig,
    table: DispatchTable<S>,
    pub(crate) phase: Phase,
    pub(crate) frames: Vec<Frame>,
    pub(crate) locals_int: Vec<ErbInt>,
    pub(crate) locals_str: Vec<ErbStr>,
    pub(crate) args_int: Vec<ErbInt>,
    pub(crate) args_str: Vec<ErbStr>,
    pub(crate) globals_int: Vec<ErbInt>,
    pub(crate) globals_str: Vec<ErbStr>,
    pub(crate) console: Vec<ConsoleChunk>,
    pub(crate) next_seq: u64,
    pub(crate) now_ms: u64,
    pub(crate) latched: Option<ErbError>,
    abort: AtomicBool,
    pub(crate) budget: HeapBudget,
    pub(crate) poisoned: bool,
    pub(crate) poison_class: u8,
    pub(crate) oom: Option<OomReport>,
    pub(crate) counters: Counters,
    pub(crate) strings_charged: u64,
    pub(crate) loops: Vec<LoopState>,
    pub(crate) repeat_count: i64,
    pub(crate) awaiting: Option<Awaiting>,
    pub(crate) overflow_warnings: u64,
    /// M3b：运行时数据表与统计（`data_charged` = 已记到 Variables 类的表字节数）。
    pub(crate) data_table: DataTable,
    pub(crate) data_charged: u64,
    /// M3b：STRDATA 选组用 SFMT（默认种子 0，宿主可 `reseed_rng`；确定性，不用墙钟）。
    pub(crate) rng: Sfmt19937,
}

impl<S: FlatStmtSource> KernelExec<S> {
    /// 创建执行器（不执行；全局变量按镜像声明数分配，从 0 / 空串开始）。
    pub fn new(image: S, cfg: ExecConfig) -> Self {
        let (gi, gs) = image.global_counts();
        let table = DispatchTable::new();
        let mut exec = KernelExec {
            image,
            cfg,
            table,
            phase: Phase::Idle,
            frames: Vec::new(),
            locals_int: Vec::new(),
            locals_str: Vec::new(),
            args_int: Vec::new(),
            args_str: Vec::new(),
            globals_int: vec![0; gi as usize],
            globals_str: vec![ErbStr::empty(); gs as usize],
            console: Vec::new(),
            next_seq: 0,
            now_ms: 0,
            latched: None,
            abort: AtomicBool::new(false),
            budget: HeapBudget::new(),
            poisoned: false,
            poison_class: 0,
            oom: None,
            counters: Counters::default(),
            strings_charged: 0,
            loops: Vec::new(),
            repeat_count: 0,
            awaiting: None,
            overflow_warnings: 0,
            data_table: DataTable::default(),
            data_charged: 0,
            rng: Sfmt19937::new(0),
        };
        let gbytes = exec.globals_int.len() as u64 * 8 + exec.globals_str.len() as u64 * 8;
        if gbytes > 0 {
            if let Err(be) = exec.budget.try_charge(BudgetClass::Variables, gbytes) {
                exec.record_oom(BudgetClass::Variables, &be);
            }
        }
        exec
    }

    pub fn image(&self) -> &S {
        &self.image
    }

    pub fn cfg(&self) -> ExecConfig {
        self.cfg
    }

    /// R10（只增不改）：锁存的脚本错误；进入 Failed 后为 Some，`call_function` 复位后清空。
    pub fn latched_error(&self) -> Option<&ErbError> {
        self.latched.as_ref()
    }

    /// R10（只增不改）：当前活动调用帧数（abort 不清栈，失败才清栈；供宿主判会话状态）。
    pub fn call_depth(&self) -> usize {
        self.frames.len()
    }

    /// 中止标志（宿主可在自己的线程上 `store(true, Relaxed)`）。
    pub fn abort_flag(&self) -> &AtomicBool {
        &self.abort
    }

    /// M3b（只增不改）：重设 STRDATA 选组用的 SFMT 种子（默认 0；宿主/存档接线时注入）。
    pub fn reseed_rng(&mut self, seed: u64) {
        self.rng = Sfmt19937::new(seed);
    }

    pub fn is_poisoned(&self) -> bool {
        self.poisoned
    }

    /// 当前是否停在 WAIT / TWAIT 等待态（宿主用 `resume` 续跑）。
    pub fn awaiting(&self) -> Option<Awaiting> {
        self.awaiting
    }

    /// **不冻结**的 M3a 观测：安全算术饱和/除零告警累计（C# `SafeArithmetic` 的空白告警通道）。
    pub fn arithmetic_warning_count(&self) -> u64 {
        self.overflow_warnings
    }

    /// 当前是否处于运行中（`BudgetExhausted` 让步后为 `true`，`OP_CALL_FUNCTION` 此时应被拒绝）。
    pub fn is_running(&self) -> bool {
        self.phase == Phase::Running
    }

    pub fn poison_class(&self) -> u8 {
        self.poison_class
    }

    /// 最近一次 OOM 的报告（未 OOM 为 `None`）。
    pub fn oom_report(&self) -> Option<OomReport> {
        self.oom
    }

    /// 记录 OOM 现场并进入 poisoned（单线程，直接写字段）。
    pub(crate) fn record_oom(&mut self, class: BudgetClass, be: &BudgetError) {
        self.poisoned = true;
        self.poison_class = class as u8;
        self.oom = Some(OomReport {
            class: class as u8,
            requested: be.requested,
            committed: be.live,
            limit: be.limit,
        });
    }

    pub fn console_seq(&self) -> u64 {
        self.next_seq
    }

    pub fn heap_limit(&self) -> u64 {
        self.budget.limit()
    }

    /// 设置预算软上限（0 = 不限）；`SET_HEAP_LIMIT` 经此生效；只影响之后的内存申请。
    pub fn set_heap_limit(&mut self, bytes: u64) {
        self.budget.set_limit(bytes);
    }

    pub fn heap_snapshot(&self) -> BudgetSnapshot {
        self.budget.snapshot()
    }

    /// 取出 `seq >= since_seq` 的控制台片段（不消费、不清空）。
    pub fn console_delta(&mut self, since_seq: u64) -> ConsoleDelta {
        let chunks = self
            .console
            .iter()
            .filter(|c| c.seq >= since_seq)
            .cloned()
            .collect();
        ConsoleDelta {
            seq_base: since_seq,
            chunks,
        }
    }

    /// 执行一步（至多 `max_instructions` 条语句）；等待态下返回 `BudgetExhausted{executed:0}`，
    /// 需要等待态的调用方用 `step_ext` / `resume`。
    pub fn step(&mut self, max_instructions: u64, now_ms: u64) -> Result<StepOutcome, CallError> {
        match self.step_ext(max_instructions, now_ms)? {
            ExtendedYield::Yield(o) => Ok(o),
            ExtendedYield::AwaitingInput { executed } => Ok(StepOutcome {
                kind: YieldKind::BudgetExhausted { executed },
                executed,
                console_seq: self.next_seq,
            }),
            ExtendedYield::AwaitingTime { executed, .. } => Ok(StepOutcome {
                kind: YieldKind::BudgetExhausted { executed },
                executed,
                console_seq: self.next_seq,
            }),
        }
    }

    /// M3a：带等待态的 step。
    pub fn step_ext(&mut self, max_instructions: u64, now_ms: u64) -> Result<ExtendedYield, CallError> {
        self.now_ms = now_ms;
        if self.poisoned {
            return Err(CallError::Erb(self.poison_error()));
        }
        match self.phase {
            Phase::Idle | Phase::Returned => Err(CallError::NotInCall),
            Phase::Failed => {
                let e = self.latched.clone().unwrap_or_else(|| {
                    self.exec_error(ExecErrorKind::Other, "failed without latched error")
                });
                Err(CallError::Erb(e))
            }
            Phase::Aborted => Ok(ExtendedYield::Yield(StepOutcome {
                kind: YieldKind::Aborted,
                executed: 0,
                console_seq: self.next_seq,
            })),
            Phase::Running => {
                // R10：等待态下 abort 标志必须优先于等待态早退，否则 TWAIT/WAIT 中的中止被吞掉。
                if self.abort.load(std::sync::atomic::Ordering::Relaxed) {
                    self.enter_aborted();
                    return Ok(ExtendedYield::Yield(StepOutcome {
                        kind: YieldKind::Aborted,
                        executed: 0,
                        console_seq: self.next_seq,
                    }));
                }
                if let Some(a) = self.awaiting {
                    return Ok(match a {
                        Awaiting::Input => ExtendedYield::AwaitingInput { executed: 0 },
                        Awaiting::Time { until_ms } => ExtendedYield::AwaitingTime {
                            executed: 0,
                            until_ms,
                        },
                    });
                }
                self.run_ext(max_instructions)
            }
        }
    }

    /// 等待态续跑：TWAIT 未到期时原样返回 `AwaitingTime{executed:0}`；到期/输入事件到达后清等待态继续。
    pub fn resume(&mut self, max_instructions: u64, now_ms: u64) -> Result<ExtendedYield, CallError> {
        if self.poisoned {
            return Err(CallError::Erb(self.poison_error()));
        }
        self.now_ms = now_ms;
        match self.phase {
            Phase::Running => {}
            Phase::Failed => {
                let e = self.latched.clone().unwrap_or_else(|| {
                    self.exec_error(ExecErrorKind::Other, "failed without latched error")
                });
                return Err(CallError::Erb(e));
            }
            Phase::Aborted => {
                return Ok(ExtendedYield::Yield(StepOutcome {
                    kind: YieldKind::Aborted,
                    executed: 0,
                    console_seq: self.next_seq,
                }))
            }
            Phase::Idle | Phase::Returned => return Err(CallError::NotInCall),
        }
        // R10：resume 与 step_ext 同口径——等待态到期检查之前先看 abort。
        if self.abort.load(std::sync::atomic::Ordering::Relaxed) {
            self.enter_aborted();
            return Ok(ExtendedYield::Yield(StepOutcome {
                kind: YieldKind::Aborted,
                executed: 0,
                console_seq: self.next_seq,
            }));
        }
        if let Some(Awaiting::Time { until_ms }) = self.awaiting {
            if now_ms < until_ms {
                return Ok(ExtendedYield::AwaitingTime { executed: 0, until_ms });
            }
        }
        self.awaiting = None;
        self.run_ext(max_instructions)
    }

    pub(crate) fn exec_error(&self, kind: ExecErrorKind, msg: &str) -> ErbError {
        ErbError::Exec {
            kind,
            message: ErbStr::from_str(msg),
            // M0 的 FlatImage 无行号表；真实行号随 eratw-vm-ir 适配器随后续里程碑补。
            line: -1,
        }
    }

    pub(crate) fn poison_error(&self) -> ErbError {
        let m = match self.oom {
            Some(r) => format!(
                "class={} requested={} committed={} limit={}",
                r.class, r.requested, r.committed, r.limit
            ),
            None => format!(
                "class={} requested=0 committed={} limit={}",
                self.poison_class,
                self.budget.live(),
                self.budget.limit()
            ),
        };
        self.exec_error(ExecErrorKind::OutOfMemory, &m)
    }

    pub(crate) fn release_frames(&mut self) {
        let mut total = 0u64;
        for f in &self.frames {
            total += f.charged_vars;
        }
        if total > 0 {
            self.budget.release(BudgetClass::Variables, total);
        }
    }

    /// R10：脚本错误显示文本——浮点除零取导出表 `DivideByZero` 的 zhs 文案
    /// （Kotlin `err/OperatorErrorText.kt` DIVIDE_BY_ZERO_TEXT / `Expr.kt` 浮点除零通道）；
    /// 其余错误在 FlatImage 无行号表前沿用锁存 message（位置后缀 TODO(verify) 交适配器/壳层）。
    fn error_display_text(e: &ErbError) -> ErbStr {
        match e {
            ErbError::Exec {
                kind: ExecErrorKind::DivisionByZero,
                message,
                ..
            } => match eratw_vm_tables::error_text("DivideByZero") {
                Some(row) => ErbStr::from_str(row.zhs),
                None => message.clone(),
            },
            ErbError::Code { message, .. } | ErbError::Exec { message, .. } => message.clone(),
            ErbError::Internal { detail, .. } => ErbStr::from_str(detail),
            ErbError::Aborted => ErbStr::empty(),
            // ErbError 标 #[non_exhaustive]：未来新增的宿主错误种类沿用 message 显示文本（若有）。
            _ => ErbStr::from_str("script error"),
        }
    }

    /// R10：错误行落控制台——Text(错误文本) + Newline 两条片段（对应 Kotlin `ConsoleSink.printError`）。
    /// 错误路径不记 Strings/Console 预算（best-effort，不因记账失败吞错）。
    fn push_error_line(&mut self, text: ErbStr) {
        let seq = self.next_seq;
        self.next_seq += 1;
        self.console.push(ConsoleChunk {
            seq,
            kind: PrintKind::Text,
            text,
        });
        let seq = self.next_seq;
        self.next_seq += 1;
        self.console.push(ConsoleChunk {
            seq,
            kind: PrintKind::Newline,
            text: ErbStr::empty(),
        });
    }

    /// 进入 Failed 状态并锁存错误（保留 console；释放调用栈与 arena）。
    /// R10：首次进入 Failed 时把错误文本落下控制台一条（之后 step/resume 返回同一锁存错误，不再上屏第二条）。
    pub(crate) fn fail<T>(&mut self, e: ErbError) -> Result<T, CallError> {
        if self.phase != Phase::Failed {
            self.phase = Phase::Failed;
            if self.latched.is_none() {
                self.latched = Some(e.clone());
            }
            self.counters.errors += 1;
            let text = Self::error_display_text(&e);
            self.push_error_line(text);
        }
        self.release_frames();
        self.frames.clear();
        self.loops.clear();
        self.clear_data_table();
        self.awaiting = None;
        self.locals_int.clear();
        self.locals_str.clear();
        self.args_int.clear();
        self.args_str.clear();
        Err(CallError::Erb(e))
    }

    /// R10：Abort 终止当前 call 但**保留调用栈/局部/循环态**（契约 §2.4.6「会话不 Poison（调用栈/状态保留）」）；
    /// 只置 phase=Aborted 并清等待态，计数只在首次进入时 +1；壳层可 close，或 Host 重新 call_function 复位。
    pub(crate) fn enter_aborted(&mut self) {
        if self.phase != Phase::Aborted {
            self.counters.aborts += 1;
            self.awaiting = None;
            self.phase = Phase::Aborted;
        }
    }

    /// 字符串记账：`align8(12 + 2·len)` 字节记到 Strings 类（空串不计）。
    /// M0 近似：记账累计到下一次 `call_function` 重置（真实按分配器逐次释放留给 R2/R4 接线）。
    pub(crate) fn charge_string(&mut self, s: &ErbStr) -> Result<(), ErbError> {
        let bytes = s.buf_bytes();
        if bytes == 0 {
            return Ok(());
        }
        match self.budget.try_charge(BudgetClass::Strings, bytes) {
            Ok(()) => {
                self.strings_charged += bytes;
                Ok(())
            }
            Err(be) => {
                self.record_oom(BudgetClass::Strings, &be);
                Err(self.poison_error())
            }
        }
    }

    pub(crate) fn charge_console(&mut self, bytes: u64) -> Result<(), ErbError> {
        match self.budget.try_charge(BudgetClass::Console, bytes) {
            Ok(()) => Ok(()),
            Err(be) => {
                self.record_oom(BudgetClass::Console, &be);
                Err(self.poison_error())
            }
        }
    }

    /// M3d：表达式里的用户函数调用（同步跑完被调函数体，返回其 RETURN 值）。
    ///
    /// 由 `eval_func_call` 在名字命中镜像内用户函数时进入（同名用户函数遮蔽纯内建，
    /// 复刻 Kotlin `ProcessRuntime.callFunctionRef` 的方法优先）。表达式求值发生在处理器
    /// 内部，无法回到顶层 run 循环，故这里用同一张派发表跑一个受限子循环：压帧后逐条
    /// 派发，直到该帧 RETURN（`frames.len()` 回到调用前深度）。不支持 WAIT/TWAIT，
    /// 遇到即 `UnsupportedStatement`；每语句步数受 `MAX_EXPR_CALL_STEPS` 约束。
    pub(crate) fn call_user_in_expr(&mut self, fn_id: FnId, args: Vec<Value>) -> Result<Value, ErbError> {
        let base = self.frames.len();
        if let Err(e) = self.push_callee(fn_id, args, NO_DST) {
            return match e {
                CallError::Erb(inner) => Err(inner),
                other => Err(self.exec_error(ExecErrorKind::Internal, &format!("call failed: {other}"))),
            };
        }
        let mut steps: u64 = 0;
        loop {
            if self.abort.load(std::sync::atomic::Ordering::Relaxed) {
                self.enter_aborted();
                return Err(ErbError::Aborted);
            }
            if steps >= MAX_EXPR_CALL_STEPS {
                return Err(self.exec_error(ExecErrorKind::Other, "expression call step limit exceeded"));
            }
            steps += 1;
            let Some(frame) = self.frames.last().copied() else {
                return Err(self.exec_error(ExecErrorKind::Internal, "expression call lost frame"));
            };
            let pc = frame.pc;
            if pc >= self.image().stmt_count() {
                return Err(self.exec_error(ExecErrorKind::InvalidOpcode, "pc out of range"));
            }
            let op = self.image().op(pc);
            if (op as usize) >= OP_COUNT {
                return Err(self.exec_error(ExecErrorKind::InvalidOpcode, "opcode out of range"));
            }
            let handler = self.table.get(op);
            match handler(self, pc) {
                Ok(crate::dispatch::Action::Next) => {
                    if let Some(f) = self.frames.last_mut() {
                        f.pc = pc + 1;
                    }
                }
                Ok(crate::dispatch::Action::Jump(target)) => {
                    if target >= self.image().stmt_count() {
                        return Err(self.exec_error(ExecErrorKind::InvalidOperand, "jump target out of range"));
                    }
                    if let Some(f) = self.frames.last_mut() {
                        f.pc = target;
                    }
                }
                Ok(crate::dispatch::Action::Call { callee, args, dst }) => {
                    if let Some(f) = self.frames.last_mut() {
                        f.pc = pc + 1;
                    }
                    if let Err(e) = self.push_callee(callee, args, dst) {
                        return match e {
                            CallError::Erb(inner) => Err(inner),
                            other => Err(self.exec_error(
                                ExecErrorKind::Internal,
                                &format!("call failed: {other}"),
                            )),
                        };
                    }
                }
                Ok(crate::dispatch::Action::Return { value }) => {
                    self.counters.statements += 1;
                    if self.frames.len() > base + 1 {
                        // 被调函数体内部的普通 CALL 返回：走既有 do_return，回写其调用者
                        // 的 ret_dst（表达式调用帧之下还有帧）。
                        match self.do_return(value) {
                            Ok(_) => {}
                            Err(CallError::Erb(inner)) => return Err(inner),
                            Err(other) => {
                                return Err(self.exec_error(
                                    ExecErrorKind::Internal,
                                    &format!("return failed: {other}"),
                                ))
                            }
                        }
                        continue;
                    }
                    let v = match self.do_return_capture(value) {
                        Ok(v) => v,
                        Err(CallError::Erb(inner)) => return Err(inner),
                        Err(other) => {
                            return Err(self.exec_error(
                                ExecErrorKind::Internal,
                                &format!("return failed: {other}"),
                            ))
                        }
                    };
                    return Ok(v);
                }
                Ok(crate::dispatch::Action::AwaitInput)
                | Ok(crate::dispatch::Action::AwaitTime { .. }) => {
                    return Err(self.exec_error(
                        ExecErrorKind::UnsupportedStatement,
                        "await inside expression call unsupported",
                    ));
                }
                Err(e) => return Err(e),
            }
            self.counters.statements += 1;
        }
    }

    fn run_ext(&mut self, mut budget: u64) -> Result<ExtendedYield, CallError> {
        let mut executed: u64 = 0;
        loop {
            if self.abort.load(std::sync::atomic::Ordering::Relaxed) {
                self.enter_aborted();
                return Ok(ExtendedYield::Yield(StepOutcome {
                    kind: YieldKind::Aborted,
                    executed,
                    console_seq: self.next_seq,
                }));
            }
            if budget == 0 {
                return Ok(ExtendedYield::Yield(StepOutcome {
                    kind: YieldKind::BudgetExhausted { executed },
                    executed,
                    console_seq: self.next_seq,
                }));
            }
            let Some(frame) = self.frames.last().copied() else {
                let e = self.exec_error(ExecErrorKind::Internal, "running without frame");
                return self.fail(e);
            };
            let pc = frame.pc;
            if pc >= self.image.stmt_count() {
                let e = self.exec_error(ExecErrorKind::InvalidOpcode, "pc out of range");
                return self.fail(e);
            }
            let op = self.image.op(pc);
            if (op as usize) >= OP_COUNT {
                let e = self.exec_error(ExecErrorKind::InvalidOpcode, "opcode out of range");
                return self.fail(e);
            }
            let handler = self.table.get(op);
            match handler(self, pc) {
                Ok(crate::dispatch::Action::Next) => {
                    if let Some(f) = self.frames.last_mut() {
                        f.pc = pc + 1;
                    }
                }
                Ok(crate::dispatch::Action::Jump(target)) => {
                    if target >= self.image.stmt_count() {
                        let e = self.exec_error(ExecErrorKind::InvalidOperand, "jump target out of range");
                        return self.fail(e);
                    }
                    if let Some(f) = self.frames.last_mut() {
                        f.pc = target;
                    }
                }
                Ok(crate::dispatch::Action::Call { callee, args, dst }) => {
                    if let Some(f) = self.frames.last_mut() {
                        f.pc = pc + 1;
                    }
                    self.push_callee(callee, args, dst)?;
                }
                Ok(crate::dispatch::Action::Return { value }) => {
                    executed += 1;
                    budget -= 1;
                    self.counters.statements += 1;
                    match self.do_return(value) {
                        Ok(Some(kind)) => {
                            return Ok(ExtendedYield::Yield(StepOutcome {
                                kind,
                                executed,
                                console_seq: self.next_seq,
                            }))
                        }
                        Ok(None) => continue,
                        Err(e) => return Err(e),
                    }
                }
                Ok(crate::dispatch::Action::AwaitInput) => {
                    executed += 1;
                    self.counters.statements += 1;
                    if let Some(f) = self.frames.last_mut() {
                        f.pc = pc + 1;
                    }
                    self.awaiting = Some(Awaiting::Input);
                    return Ok(ExtendedYield::AwaitingInput { executed });
                }
                Ok(crate::dispatch::Action::AwaitTime { until_ms }) => {
                    executed += 1;
                    self.counters.statements += 1;
                    if let Some(f) = self.frames.last_mut() {
                        f.pc = pc + 1;
                    }
                    self.awaiting = Some(Awaiting::Time { until_ms });
                    return Ok(ExtendedYield::AwaitingTime { executed, until_ms });
                }
                Err(e) => {
                    // M3d：表达式内用户函数调用被 abort 置位时，子循环以 `Aborted` 返回；
                    // 状态已是 Aborted（帧保留），这里不能走 fail 把它改写成 Failed。
                    if matches!(e, ErbError::Aborted) && self.phase == Phase::Aborted {
                        return Ok(ExtendedYield::Yield(StepOutcome {
                            kind: YieldKind::Aborted,
                            executed,
                            console_seq: self.next_seq,
                        }));
                    }
                    return self.fail(e);
                }
            }
            executed += 1;
            budget -= 1;
            self.counters.statements += 1;
        }
    }

    /// 统计快照（OP_STATS / FFI）。
    pub fn stats(&self) -> ExecStats {
        let snap = self.budget.snapshot();
        let mut live_ids: HashSet<usize> = HashSet::new();
        let mut live_bytes: u64 = 0;
        let mut live_count: u64 = 0;
        let mut add = |s: &ErbStr| {
            if s.is_empty() {
                return;
            }
            if live_ids.insert(s.ptr_id()) {
                live_bytes += s.buf_bytes();
                live_count += 1;
            }
        };
        for s in self
            .locals_str
            .iter()
            .chain(self.args_str.iter())
            .chain(self.globals_str.iter())
        {
            add(s);
        }
        let mut console_text_bytes = 0u64;
        for c in &self.console {
            if c.kind == PrintKind::Text {
                add(&c.text);
                console_text_bytes += c.text.buf_bytes();
            }
        }
        let variables_bytes = 8u64
            * (self.globals_int.len()
                + self.globals_str.len()
                + self.locals_int.len()
                + self.locals_str.len()
                + self.args_int.len()
                + self.args_str.len()) as u64;
        let console_bytes =
            self.console.len() as u64 * core::mem::size_of::<ConsoleChunk>() as u64 + console_text_bytes;
        ExecStats {
            calls: self.counters.calls,
            returns: self.counters.returns,
            callforms: self.counters.callforms,
            prints: self.counters.prints,
            statements: self.counters.statements,
            errors: self.counters.errors,
            aborts: self.counters.aborts,
            heap_used: snap.live,
            heap_peak: snap.peak,
            alloc_count: snap.alloc_count,
            heap_soft_limit: snap.limit,
            class_committed: snap.class_live,
            mapped_program_bytes: self.image.mapped_bytes(),
            program_strings_bytes: self.image.strings_bytes(),
            block_window_bytes: self.image.block_window_bytes(),
            block_blocks: self.image.block_blocks(),
            variables_bytes,
            strings_live_bytes: live_bytes,
            strings_live_count: live_count,
            console_bytes,
            module_bytes: 0,
            poisoned: self.poisoned,
            poison_class: self.poison_class,
            max_depth: self.counters.max_depth,
            extra_args_ignored: self.counters.extra_args_ignored,
        }
    }
}

/// 只读观测用：让外部读取当前执行的表达式下标上限（调试/测试辅助）。
#[allow(dead_code)]
pub(crate) fn _expr_bound(e: ExprIdx) -> u32 {
    e
}
