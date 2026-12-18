//! 250 槽派发表与 M0 子集处理器。
#![forbid(unsafe_code)]

use eratw_vm_types::{ErbError, ExecErrorKind, Value};

use crate::source::*;
use crate::vm::{DataItem, KernelExec, LoopState, PrintKind};

/// 处理器执行一条语句后给 run 循环的动作。
pub(crate) enum Action {
    Next,
    Jump(StmtIdx),
    Call {
        callee: FnId,
        args: Vec<Value>,
        dst: u32,
    },
    Return {
        value: Option<Value>,
    },
    AwaitInput,
    AwaitTime {
        until_ms: u64,
    },
}

pub(crate) type Handler<S> = fn(&mut KernelExec<S>, StmtIdx) -> Result<Action, ErbError>;

/// 250 槽固定派发表（M0 子集挂 14 个槽，其余指向 `UnsupportedStatement`）。
pub(crate) struct DispatchTable<S: FlatStmtSource> {
    slots: Box<[Handler<S>; OP_COUNT]>,
}

impl<S: FlatStmtSource> DispatchTable<S> {
    pub(crate) fn new() -> Self {
        let mut slots: Box<[Handler<S>; OP_COUNT]> = Box::new([h_unsupported::<S> as Handler<S>; OP_COUNT]);
        slots[OP_NOP as usize] = h_nop::<S>;
        slots[OP_ASSIGN as usize] = h_assign::<S>;
        slots[OP_ADD_ASSIGN as usize] = h_compound::<S>;
        slots[OP_SUB_ASSIGN as usize] = h_compound::<S>;
        slots[OP_MUL_ASSIGN as usize] = h_compound::<S>;
        slots[OP_DIV_ASSIGN as usize] = h_compound::<S>;
        slots[OP_JUMP as usize] = h_jump::<S>;
        slots[OP_JUMP_IF_FALSE as usize] = h_jump_if_false::<S>;
        slots[OP_CALL as usize] = h_call::<S>;
        slots[OP_CALLFORM as usize] = h_callform::<S>;
        slots[OP_RETURN as usize] = h_return::<S>;
        slots[OP_PRINT as usize] = h_print::<S>;
        slots[OP_PRINTV as usize] = h_printv::<S>;
        slots[OP_PRINTFORM as usize] = h_printform::<S>;
        slots[OP_BRANCH as usize] = h_branch::<S>;
        slots[OP_WHILE as usize] = h_while::<S>;
        slots[OP_WEND as usize] = h_wend::<S>;
        slots[OP_FOR as usize] = h_for::<S>;
        slots[OP_NEXT as usize] = h_next::<S>;
        slots[OP_SWITCH as usize] = h_switch::<S>;
        slots[OP_WAIT_INPUT as usize] = h_wait_input::<S>;
        slots[OP_WAIT_TIME as usize] = h_wait_time::<S>;
        slots[OP_BREAK as usize] = h_break::<S>;
        slots[OP_CONTINUE as usize] = h_continue::<S>;
        slots[OP_DO as usize] = h_do::<S>;
        slots[OP_LOOP as usize] = h_loop::<S>;
        slots[OP_RESTART as usize] = h_restart::<S>;
        slots[OP_GOTO as usize] = h_goto::<S>;
        slots[OP_DATA as usize] = h_data::<S>;
        slots[OP_DATALIST as usize] = h_datalist::<S>;
        slots[OP_STRDATA as usize] = h_strdata::<S>;
        slots[OP_RESETDATA as usize] = h_resetdata::<S>;
        DispatchTable { slots }
    }

    #[inline]
    pub(crate) fn get(&self, op: u8) -> Handler<S> {
        let i = op as usize;
        if i < OP_COUNT {
            self.slots[i]
        } else {
            h_unsupported::<S>
        }
    }

    /// 槽位总数（测试：250）。
    #[allow(dead_code)]
    #[inline]
    pub(crate) fn len(&self) -> usize {
        self.slots.len()
    }
}

fn h_unsupported<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let op = e.image().op(pc);
    Err(e.exec_error(
        ExecErrorKind::UnsupportedStatement,
        &format!("unsupported opcode {op} at {pc}"),
    ))
}

fn h_nop<S: FlatStmtSource>(_: &mut KernelExec<S>, _pc: StmtIdx) -> Result<Action, ErbError> {
    Ok(Action::Next)
}

fn h_assign<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::Assign { dst, expr } => {
            e.assign(dst, expr)?;
            Ok(Action::Next)
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "assign site mismatch")),
    }
}

fn h_compound<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    let op_code = e.image().op(pc);
    let expected = match op_code {
        OP_ADD_ASSIGN => COP_ADD,
        OP_SUB_ASSIGN => COP_SUB,
        OP_MUL_ASSIGN => COP_MUL,
        OP_DIV_ASSIGN => COP_DIV,
        _ => 0,
    };
    match site {
        Site::Compound { op, dst, expr } => {
            if op != expected {
                return Err(e.exec_error(ExecErrorKind::SiteMismatch, "compound op mismatch"));
            }
            e.compound_assign(op, dst, expr)?;
            Ok(Action::Next)
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "compound site mismatch")),
    }
}

fn h_jump<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::Jump { target } => Ok(Action::Jump(target)),
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "jump site mismatch")),
    }
}

fn h_jump_if_false<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    match site {
        Site::JumpIfFalse { expr, target } => {
            let b = e.eval_bool(expr)?;
            if b {
                Ok(Action::Next)
            } else {
                Ok(Action::Jump(target))
            }
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "jump-if-false site mismatch")),
    }
}

fn h_call<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    match site {
        Site::Call {
            callee,
            arg_start,
            arg_len,
            dst,
        } => {
            let args = e.eval_args(arg_start, arg_len)?;
            Ok(Action::Call { callee, args, dst })
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "call site mismatch")),
    }
}

fn h_callform<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    match site {
        Site::CallForm {
            form,
            arg_start,
            arg_len,
            dst,
        } => {
            let name = e.expand_form(form)?;
            let name_s = String::from_utf16_lossy(name.units());
            let found = e.image().resolve_function(&name_s);
            let callee = match found {
                Some(c) => c,
                None => {
                    return Err(e.exec_error(ExecErrorKind::UnknownFunction, "callform target not found"))
                }
            };
            let args = e.eval_args(arg_start, arg_len)?;
            e.counters.callforms += 1;
            Ok(Action::Call { callee, args, dst })
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "callform site mismatch")),
    }
}

fn h_return<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    match site {
        Site::Return { expr } => {
            if expr == NO_EXPR {
                Ok(Action::Return { value: None })
            } else {
                let v = e.eval_value(expr)?;
                Ok(Action::Return { value: Some(v) })
            }
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "return site mismatch")),
    }
}

fn h_print<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    match site {
        Site::Print { form, newline } => {
            e.emit_form(form, newline)?;
            e.counters.prints += 1;
            Ok(Action::Next)
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "print site mismatch")),
    }
}

fn h_printv<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    match site {
        Site::PrintValue { expr, newline } => {
            let v = e.eval_value(expr)?;
            e.emit_value_text(&v, newline)?;
            e.counters.prints += 1;
            Ok(Action::Next)
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "printv site mismatch")),
    }
}

fn h_printform<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    match site {
        Site::PrintForm { form, newline } => {
            e.emit_form(form, newline)?;
            e.counters.prints += 1;
            Ok(Action::Next)
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "printform site mismatch")),
    }
}

fn h_branch<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::Branch { expr, target } => {
            if e.eval_bool(expr)? {
                Ok(Action::Next)
            } else {
                Ok(Action::Jump(target))
            }
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "branch site mismatch")),
    }
}

fn h_while<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::WhileCheck { expr, target } => {
            if e.eval_bool(expr)? {
                Ok(Action::Next)
            } else {
                Ok(Action::Jump(target))
            }
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "while site mismatch")),
    }
}

fn h_wend<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::WhileEnd { expr, body } => {
            if e.eval_bool(expr)? {
                Ok(Action::Jump(body))
            } else {
                Ok(Action::Next)
            }
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "wend site mismatch")),
    }
}

fn h_for<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    let Site::ForInit { rec } = site else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "for site mismatch"));
    };
    if rec >= e.image().for_rec_count() {
        return Err(e.exec_error(ExecErrorKind::InvalidOperand, "for rec out of range"));
    }
    let r = e.image().for_rec(rec);
    let start = e.eval_int(r.start)?;
    let end = e.eval_int(r.end)?;
    let step = if r.step == NO_EXPR { 1 } else { e.eval_int(r.step)? };
    if let Some(v) = r.var {
        e.write_int_var(v, start)?;
    } else {
        e.repeat_count = start;
    }
    // C# For/REND 条件：step<=0 或 end<=counter 一侧成立 且 step>=0 或 end>=counter 一侧成立则跳过。
    let skip = (step <= 0 || end <= start) && (step >= 0 || end >= start);
    if skip {
        return Ok(Action::Jump(r.next_pc + 1));
    }
    e.loops.push(LoopState {
        rec,
        counter: start,
        end,
        step,
        repeat: r.var.is_none(),
    });
    Ok(Action::Jump(r.body))
}

fn h_next<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    let Site::Next { rec } = site else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "next site mismatch"));
    };
    let Some(st) = e.loops.last().copied() else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "next without loop"));
    };
    if st.rec != rec {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "next loop rec mismatch"));
    }
    let counter = st.counter.wrapping_add(st.step);
    if let Some(slot) = e.loops.last_mut() {
        slot.counter = counter;
    }
    if st.repeat {
        e.repeat_count = counter;
    } else if rec < e.image().for_rec_count() {
        let r = e.image().for_rec(rec);
        if let Some(v) = r.var {
            e.write_int_var(v, counter)?;
        }
    }
    let cont = (st.step <= 0 || st.end > counter) && (st.step >= 0 || st.end < counter);
    if cont {
        let r = if rec < e.image().for_rec_count() {
            e.image().for_rec(rec)
        } else {
            return Err(e.exec_error(ExecErrorKind::InvalidOperand, "for rec out of range"));
        };
        Ok(Action::Jump(r.body))
    } else {
        e.loops.pop();
        Ok(Action::Next)
    }
}

fn h_switch<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let site = e.image().site(pc);
    let Site::Switch { expr, case_start, case_len, target } = site else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "switch site mismatch"));
    };
    let sel = e.eval_value(expr)?;
    let mut chosen: Option<StmtIdx> = None;
    for i in 0..case_len {
        let idx = case_start + i;
        if idx >= e.image().switch_case_count() {
            return Err(e.exec_error(ExecErrorKind::InvalidOperand, "switch case out of range"));
        }
        let c = e.image().switch_case(idx);
        let hit = match (c.kind, &sel) {
            (SWITCH_EQ_INT, Value::Int(v)) => *v == c.a,
            (SWITCH_EQ_STR, Value::Str(s)) => {
                if c.a < 0 || c.a as u32 >= e.image().string_count() {
                    return Err(e.exec_error(ExecErrorKind::InvalidOperand, "switch str case out of range"));
                }
                s.units() == e.image().string(c.a as u32)
            }
            (SWITCH_RANGE_INT, Value::Int(v)) => *v >= c.a && *v <= c.b,
            (SWITCH_ELSE, _) => true,
            _ => false,
        };
        if hit {
            chosen = Some(c.target);
            break;
        }
    }
    Ok(Action::Jump(chosen.unwrap_or(target)))
}

fn h_wait_input<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::WaitInput => Ok(Action::AwaitInput),
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "wait site mismatch")),
    }
}

fn h_wait_time<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::WaitTime { expr } => {
            let ms = e.eval_int(expr)?;
            let until_ms = e.now_ms.saturating_add(ms.max(0) as u64);
            Ok(Action::AwaitTime { until_ms })
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "twait site mismatch")),
    }
}

/// BREAK（skia `Instraction.Child.cs:3548-3571`）：对 FOR/REPEAT 头先 `LoopCounter.ChangeValue(loopStep)` 一次再跳出；
/// WHILE/DO 无 LoopCounter 直接 `JumpTo(尾行之后)`。adapter 约定 `Site::Break{target}` = 退出点（循环尾行之后）。
fn h_break<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let Site::Break { target } = e.image().site(pc) else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "break site mismatch"));
    };
    // 退出点前一条是 Site::Next ⇒ 被跳出的循环是 FOR/REPEAT（需要补一次计数器推进）；WhileEnd ⇒ WHILE 直接跳出。
    if target > 0 {
        if let Site::Next { rec } = e.image().site(target - 1) {
            let Some(st) = e.loops.last().copied() else {
                return Err(e.exec_error(ExecErrorKind::SiteMismatch, "break outside loop"));
            };
            if st.rec != rec {
                return Err(e.exec_error(ExecErrorKind::SiteMismatch, "break loop rec mismatch"));
            }
            let counter = st.counter.wrapping_add(st.step);
            if let Some(slot) = e.loops.last_mut() {
                slot.counter = counter;
            }
            if st.repeat {
                e.repeat_count = counter;
            } else if rec < e.image().for_rec_count() {
                let r = e.image().for_rec(rec);
                if let Some(v) = r.var {
                    e.write_int_var(v, counter)?;
                }
            }
            e.loops.pop();
        }
    }
    Ok(Action::Jump(target))
}

/// CONTINUE（skia `Instraction.Child.cs:3573-3626`）：FOR/REPEAT → 尾行 `Site::Next`（Advance+判续）；
/// WHILE → 头行 `Site::WhileCheck`（重估条件）。adapter 约定 `target` 即上述行 pc。
fn h_continue<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let Site::Continue { target } = e.image().site(pc) else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "continue site mismatch"));
    };
    if target >= e.image().stmt_count() {
        return Err(e.exec_error(ExecErrorKind::InvalidOperand, "continue target out of range"));
    }
    match e.image().site(target) {
        // FOR/REPEAT：尾行 Next（Advance + 判续）；WHILE/DO：头行 WhileCheck、尾行 WhileEnd 或
        // DO/LOOP 的尾行 Loop 均可（都重估条件并决定回体首/落出；C# CONTINUE 的 DO 分支在 CONTINUE 行
        // 当场重估 LOOP 条件，Instraction.Child.cs:3612-3624；跳 LOOP 行重估净效果一致）。
        Site::Next { .. } | Site::WhileCheck { .. } | Site::WhileEnd { .. } | Site::Loop { .. } => {
            Ok(Action::Jump(target))
        }
        _ => Err(e.exec_error(
            ExecErrorKind::SiteMismatch,
            "continue target is neither Next nor WhileCheck/WhileEnd/Loop",
        )),
    }
}

/// M3b DO（ENDIF 行 36 的别名 variant 2）：循环头标记，无运行时行为；LOOP 站点的 `body` 指向其后第一条语句。
fn h_do<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::Do => Ok(Action::Next),
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "do site mismatch")),
    }
}

/// M3b LOOP（40）：条件真跳回 `body`，假前进落出循环（skia `Instraction.Child.cs:3679-3684`：
/// `expArg.Term.GetIntValue(exm) != 0 → state.JumpTo(func.JumpTo)`）。无参 LOOP（`expr == NO_EXPR`）
/// 恒真回跳（Kotlin `LoopStmt.condition == null → backJump(headPc)`，ErbProgramCompiler.kt:1900-1902）。
fn h_loop<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let Site::Loop { expr, body } = e.image().site(pc) else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "loop site mismatch"));
    };
    if body >= e.image().stmt_count() {
        return Err(e.exec_error(ExecErrorKind::InvalidOperand, "loop body out of range"));
    }
    let cond = if expr == NO_EXPR { true } else { e.eval_bool(expr)? };
    if cond {
        Ok(Action::Jump(body))
    } else {
        Ok(Action::Next)
    }
}

/// M3b RESTART（43）：跳回当前帧所属函数的入口（skia `Instraction.Child.cs:3542-3545`
/// `state.JumpTo(func.ParentLabelLine)`；同帧，局部变量与实参保留，Kotlin ErbProgramCompiler.kt:1306-1308）。
/// 本 exec 额外把本帧已入栈的 FOR/REPEAT 循环态截回 `frame.loop_base`（函数重入时循环重新初始化）。
fn h_restart<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::Restart => {
            let Some(frame) = e.frames.last().copied() else {
                return Err(e.exec_error(ExecErrorKind::Internal, "restart without frame"));
            };
            if frame.fn_id >= e.image().function_count() {
                return Err(e.exec_error(ExecErrorKind::InvalidOperand, "restart frame function out of range"));
            }
            let entry = e.image().func(frame.fn_id).entry;
            if entry >= e.image().stmt_count() {
                return Err(e.exec_error(ExecErrorKind::InvalidOperand, "restart entry out of range"));
            }
            let keep = frame.loop_base as usize;
            if e.loops.len() > keep {
                e.loops.truncate(keep);
            }
            Ok(Action::Jump(entry))
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "restart site mismatch")),
    }
}

/// M3b GOTO（38）静态 `$标签`：跳到同一函数内的语句目标（skia `Instraction.Child.cs:3894-3945`：
/// 装载期常量标签在 `func.ParentLabelLine` 的函数标签表里解析、运行期 `state.JumpTo(jumpto)`）。
/// 与 `h_jump`（emitter 内部自由跳转）的区别：运行期要求 `target ∈ [entry, end)`（当前帧函数范围）；
/// 前向/后向均可（Kotlin `emitGoto` 同为函数内绝对跳转，无回跳限制，ErbProgramCompiler.kt:1054-1058）。
fn h_goto<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let Site::Goto { target } = e.image().site(pc) else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "goto site mismatch"));
    };
    if target >= e.image().stmt_count() {
        return Err(e.exec_error(ExecErrorKind::InvalidOperand, "goto target out of range"));
    }
    let Some(frame) = e.frames.last().copied() else {
        return Err(e.exec_error(ExecErrorKind::Internal, "goto without frame"));
    };
    if frame.fn_id >= e.image().function_count() {
        return Err(e.exec_error(ExecErrorKind::InvalidOperand, "goto frame function out of range"));
    }
    let f = e.image().func(frame.fn_id);
    if target < f.entry || target >= f.end {
        return Err(e.exec_error(ExecErrorKind::InvalidOperand, "goto target outside current function"));
    }
    Ok(Action::Jump(target))
}

/// M3b DATA / DATAFORM（166 行，variant 0/1）：向数据表登记一条未求值句柄（见 data.rs）。
fn h_data<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::Data { expr } => {
            e.insert_data_item(DataItem::Expr(expr))?;
            Ok(Action::Next)
        }
        Site::DataForm { form } => {
            e.insert_data_item(DataItem::Form(form))?;
            Ok(Action::Next)
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "data site mismatch")),
    }
}

/// M3b DATALIST / ENDLIST（167 行，variant 0/1）：开/闭多行数据组。
fn h_datalist<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::DataList => {
            e.open_data_list()?;
            Ok(Action::Next)
        }
        Site::EndList => {
            e.close_data_list()?;
            Ok(Action::Next)
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "datalist site mismatch")),
    }
}

/// M3b STRDATA（169）：数据表随机取组 → 延迟求值 → `'\n'` 连接 → 写字符串变量。
fn h_strdata<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    let Site::StrData { dst } = e.image().site(pc) else {
        return Err(e.exec_error(ExecErrorKind::SiteMismatch, "strdata site mismatch"));
    };
    e.strdata_select(dst)?;
    Ok(Action::Next)
}

/// M3b RESETDATA（159）：复位数据表与变量（见 data.rs `exec_reset_data`）。
fn h_resetdata<S: FlatStmtSource>(e: &mut KernelExec<S>, pc: StmtIdx) -> Result<Action, ErbError> {
    match e.image().site(pc) {
        Site::ResetData => {
            e.exec_reset_data();
            Ok(Action::Next)
        }
        _ => Err(e.exec_error(ExecErrorKind::SiteMismatch, "resetdata site mismatch")),
    }
}

#[allow(dead_code)]
fn _print_kind_marker() -> PrintKind {
    PrintKind::Text
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::source::FlatImage;

    #[test]
    fn table_has_250_slots_only_m0_filled() {
        let t: DispatchTable<FlatImage> = DispatchTable::new();
        assert_eq!(t.len(), 250);
        // M0 子集 14 个槽已填，其余为 h_unsupported。
        let unsupported = h_unsupported::<FlatImage> as Handler<FlatImage>;
        assert_eq!(t.get(OP_NOP) as usize != unsupported as usize, true);
        assert_eq!(t.get(OP_PRINTFORM) as usize != unsupported as usize, true);
        // 250..=255 越界槽返回 h_unsupported（run 在此之前已报 InvalidOpcode）。
        assert_eq!(t.get(250) as usize, unsupported as usize);
        assert_eq!(t.get(255) as usize, unsupported as usize);
    }
}
