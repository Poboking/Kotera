//! 调用栈：顶层入口、CALL 压栈、RETURN 弹栈与返回值回写。
#![forbid(unsafe_code)]

use eratw_vm_ports::BudgetClass;
use eratw_vm_types::{ErbError, ErbInt, ErbStr, ExecErrorKind, Value};

use crate::error::CallError;
use crate::source::{FlatStmtSource, FnId, FuncMeta, NO_DST};
use crate::vm::{Frame, KernelExec, Phase, StepOutcome, YieldKind, MAX_CALL_DEPTH};

impl<S: FlatStmtSource> KernelExec<S> {
    /// 顶层调用（冻结签名，§4.3）：不处于运行中时按名发起一次用户函数调用并执行至多
    /// `max_instructions` 条语句。`max_instructions == 0` 立即返回 `BudgetExhausted{executed:0}`。
    pub fn call_function(
        &mut self,
        name: &str,
        max_instructions: u64,
        now_ms: u64,
    ) -> Result<StepOutcome, CallError> {
        if self.poisoned {
            return Err(CallError::Erb(self.poison_error()));
        }
        if self.phase == Phase::Running {
            return Err(CallError::InCall);
        }
        self.reset_call_state();
        self.now_ms = now_ms;
        let Some(fid) = self.image().resolve_function(name) else {
            return Err(CallError::NoSuchFunction(name.to_string()));
        };
        self.push_callee(fid, Vec::new(), NO_DST)?;
        self.phase = Phase::Running;
        self.step(max_instructions, now_ms)
    }

    /// 带实参的顶层调用（M0 扩展面，供调试/测试；不改变冻结签名）。
    pub fn call_with_args(
        &mut self,
        name: &str,
        args: &[Value],
        max_instructions: u64,
        now_ms: u64,
    ) -> Result<StepOutcome, CallError> {
        if self.poisoned {
            return Err(CallError::Erb(self.poison_error()));
        }
        if self.phase == Phase::Running {
            return Err(CallError::InCall);
        }
        self.reset_call_state();
        self.now_ms = now_ms;
        self.begin_call_inner(name, args)?;
        self.step(max_instructions, now_ms)
    }

    /// 开始调用但不步进（"开始调用"面）：压好顶层帧并置 `Running`，随后用 `step` 执行。
    pub fn begin_call(&mut self, name: &str, args: &[Value], now_ms: u64) -> Result<(), CallError> {
        if self.poisoned {
            return Err(CallError::Erb(self.poison_error()));
        }
        if self.phase == Phase::Running {
            return Err(CallError::InCall);
        }
        self.reset_call_state();
        self.now_ms = now_ms;
        self.begin_call_inner(name, args)
    }

    /// 核心：解析名字 → 准备实参/缺省值 → 压帧。
    fn begin_call_inner(&mut self, name: &str, args: &[Value]) -> Result<(), CallError> {
        let Some(fid) = self.image().resolve_function(name) else {
            return Err(CallError::NoSuchFunction(name.to_string()));
        };
        self.push_callee(fid, args.to_vec(), NO_DST)?;
        self.phase = Phase::Running;
        Ok(())
    }

    /// 内部 CALL：`callee` 已解析，`args` 为按位置求值好的 Value 序列。
    /// 返回 `StepOutcome` 之外的错误时，调用方（run）负责走 `fail`。
    pub(crate) fn push_callee(
        &mut self,
        fn_id: FnId,
        args: Vec<Value>,
        dst: u32,
    ) -> Result<(), CallError> {
        if fn_id >= self.image().function_count() {
            let e = self.exec_error(ExecErrorKind::UnknownFunction, "callee function id out of range");
            return self.fail(e);
        }
        if self.frames.len() >= MAX_CALL_DEPTH {
            let e = self.exec_error(ExecErrorKind::StackOverflow, "call stack overflow");
            return self.fail(e);
        }
        let meta = self.image().func(fn_id).clone();
        if meta.entry >= self.image().stmt_count() {
            let e = self.exec_error(ExecErrorKind::InvalidOperand, "function entry out of range");
            return self.fail(e);
        }
        let (ints, strs, ignored) = match self.prepare_args(&meta, &args) {
            Ok(v) => v,
            Err(e) => return self.fail(e),
        };
        self.counters.extra_args_ignored += ignored;
        let base_int = self.locals_int.len() as u32;
        let base_str = self.locals_str.len() as u32;
        let arg_int_base = self.args_int.len() as u32;
        let arg_str_base = self.args_str.len() as u32;
        let charged: u64 = 8 * (meta.local_int as u64
            + meta.local_str as u64
            + meta.arg_int as u64
            + meta.arg_str as u64);
        if charged > 0 {
            if let Err(be) = self.budget.try_charge(BudgetClass::Variables, charged) {
                self.record_oom(BudgetClass::Variables, &be);
                let e = self.poison_error();
                return self.fail(e);
            }
        }
        self.locals_int
            .resize(base_int as usize + meta.local_int as usize, 0);
        self.locals_str
            .resize(base_str as usize + meta.local_str as usize, ErbStr::empty());
        self.args_int.extend_from_slice(&ints);
        self.args_str.extend(strs);
        self.frames.push(Frame {
            fn_id,
            pc: meta.entry,
            int_base: base_int,
            int_len: meta.local_int,
            str_base: base_str,
            str_len: meta.local_str,
            arg_int_base,
            arg_int_len: meta.arg_int,
            arg_str_base,
            arg_str_len: meta.arg_str,
            ret_dst: dst,
            charged_vars: charged,
            loop_base: self.loops.len() as u32,
        });
        self.counters.calls += 1;
        let depth = self.frames.len() as u32;
        if depth > self.counters.max_depth {
            self.counters.max_depth = depth;
        }
        Ok(())
    }

    /// 位置实参 → 分型 arena（int 进 ARG，str 进 ARGS），补缺省值，统计多余实参。
    fn prepare_args(
        &mut self,
        meta: &FuncMeta,
        args: &[Value],
    ) -> Result<(Vec<ErbInt>, Vec<ErbStr>, u64), ErbError> {
        let mut ints: Vec<ErbInt> = Vec::new();
        let mut strs: Vec<ErbStr> = Vec::new();
        let mut ignored = 0u64;
        for a in args {
            match a {
                Value::Int(v) => {
                    if (ints.len() as u32) < meta.arg_int {
                        ints.push(*v);
                    } else {
                        ignored += 1;
                    }
                }
                Value::Str(s) => {
                    if (strs.len() as u32) < meta.arg_str {
                        strs.push(s.clone());
                    } else {
                        ignored += 1;
                    }
                }
                Value::Real(_) => {
                    return Err(self.exec_error(ExecErrorKind::InvalidOperand, "real args unsupported in M0"))
                }
            }
        }
        if (ints.len() as u32) < meta.int_required || (strs.len() as u32) < meta.str_required {
            return Err(self.exec_error(ExecErrorKind::ArgumentCount, "too few arguments"));
        }
        let have_int = ints.len() as u32;
        for i in have_int..meta.arg_int {
            let d = if i >= meta.int_required {
                meta.int_defaults
                    .get((i - meta.int_required) as usize)
                    .copied()
                    .unwrap_or(0)
            } else {
                0
            };
            ints.push(d);
        }
        let have_str = strs.len() as u32;
        for i in have_str..meta.arg_str {
            let sid = if i >= meta.str_required {
                meta.str_defaults
                    .get((i - meta.str_required) as usize)
                    .copied()
                    .unwrap_or(0)
            } else {
                0
            };
            let s = if sid < self.image().string_count() {
                let units = self.image().string(sid).to_vec();
                ErbStr::from_units(&units)
            } else {
                ErbStr::empty()
            };
            self.charge_string(&s)?;
            strs.push(s);
        }
        Ok((ints, strs, ignored))
    }

    /// RETURN：弹帧、释放变量记账、回写调用者 ret_dst。
    /// 返回 `Some(yield_kind)` 表示顶层返回（run 据此产出 StepOutcome）。
    pub(crate) fn do_return(&mut self, value: Option<Value>) -> Result<Option<YieldKind>, CallError> {
        let Some(frame) = self.frames.pop() else {
            let e = self.exec_error(ExecErrorKind::Internal, "return without frame");
            return self.fail::<Option<YieldKind>>(e);
        };
        if frame.charged_vars > 0 {
            self.budget.release(BudgetClass::Variables, frame.charged_vars);
        }
        self.locals_int.truncate(frame.int_base as usize);
        self.locals_str.truncate(frame.str_base as usize);
        self.args_int.truncate(frame.arg_int_base as usize);
        self.args_str.truncate(frame.arg_str_base as usize);
        self.loops.truncate(frame.loop_base as usize);
        self.counters.returns += 1;

        if let Some(caller) = self.frames.last().copied() {
            if frame.ret_dst != NO_DST {
                match value {
                    Some(Value::Int(v)) => {
                        if frame.ret_dst >= caller.int_len {
                            let e = self.exec_error(ExecErrorKind::InvalidOperand, "return dst out of range");
                            return self.fail::<Option<YieldKind>>(e);
                        }
                        let idx = (caller.int_base + frame.ret_dst) as usize;
                        if let Some(slot) = self.locals_int.get_mut(idx) {
                            *slot = v;
                        } else {
                            let e = self.exec_error(ExecErrorKind::InvalidOperand, "return dst out of range");
                            return self.fail::<Option<YieldKind>>(e);
                        }
                    }
                    Some(Value::Str(s)) => {
                        if frame.ret_dst >= caller.str_len {
                            let e = self.exec_error(ExecErrorKind::InvalidOperand, "return dst out of range");
                            return self.fail::<Option<YieldKind>>(e);
                        }
                        let idx = (caller.str_base + frame.ret_dst) as usize;
                        if let Some(slot) = self.locals_str.get_mut(idx) {
                            *slot = s;
                        } else {
                            let e = self.exec_error(ExecErrorKind::InvalidOperand, "return dst out of range");
                            return self.fail::<Option<YieldKind>>(e);
                        }
                    }
                    Some(Value::Real(_)) => {
                        let e = self.exec_error(ExecErrorKind::InvalidOperand, "real return unsupported in M0");
                        return self.fail::<Option<YieldKind>>(e);
                    }
                    None => {}
                }
            }
            return Ok(None);
        }

        // 顶层返回。
        self.phase = Phase::Returned;
        let (has_value, int) = match value {
            Some(Value::Int(v)) => (true, v),
            Some(_) => (true, 0),
            None => (false, 0),
        };
        Ok(Some(YieldKind::Returned { has_value, int }))
    }

    /// M3d：表达式内用户函数调用的同步返回——弹帧、释放变量记账、截断 arena 并计数，
    /// 把返回值原样交回调用表达式（帧的 `ret_dst` 为 `NO_DST`，不回写调用者局部槽）。
    /// 无值 RETURN 按 Emuera 语义给 `Int(0)`；Real 返回值在表达式通道里原样保留。
    pub(crate) fn do_return_capture(&mut self, value: Option<Value>) -> Result<Value, CallError> {
        let Some(frame) = self.frames.pop() else {
            let e = self.exec_error(ExecErrorKind::Internal, "return without frame");
            return self.fail::<Value>(e);
        };
        if frame.charged_vars > 0 {
            self.budget.release(BudgetClass::Variables, frame.charged_vars);
        }
        self.locals_int.truncate(frame.int_base as usize);
        self.locals_str.truncate(frame.str_base as usize);
        self.args_int.truncate(frame.arg_int_base as usize);
        self.args_str.truncate(frame.arg_str_base as usize);
        self.loops.truncate(frame.loop_base as usize);
        self.counters.returns += 1;
        Ok(value.unwrap_or(Value::Int(0)))
    }

    /// 复位调用级状态（清帧/arena，释放变量与字符串记账；保留控制台与全局变量与统计）。
    pub(crate) fn reset_call_state(&mut self) {
        self.release_frames();
        self.frames.clear();
        self.locals_int.clear();
        self.locals_str.clear();
        self.args_int.clear();
        self.args_str.clear();
        self.loops.clear();
        self.clear_data_table();
        self.repeat_count = 0;
        self.awaiting = None;
        if self.strings_charged > 0 {
            self.budget.release(BudgetClass::Strings, self.strings_charged);
            self.strings_charged = 0;
        }
        self.latched = None;
        self.phase = Phase::Idle;
    }
}
