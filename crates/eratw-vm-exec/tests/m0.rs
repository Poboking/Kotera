//! M0 执行器定向单测：状态机 / 预算续跑 / 调用返回 / 默认参数 / 打印控制台 / OOM 锁存 / 中止 / 错误。
#![forbid(unsafe_code)]

use std::sync::atomic::Ordering;

use eratw_vm_exec::{
    CallError, ExecConfig, FlatImage, FuncMeta, KernelExec, PrintKind, ProgramBuilder, Site,
    StepOutcome, VarRef, YieldKind, EXPR_ADD, EXPR_DIV, EXPR_LT, NO_DST, NO_EXPR, OP_ASSIGN,
    OP_CALL, OP_CALLFORM, OP_JUMP, OP_JUMP_IF_FALSE, OP_NOP, OP_PRINT, OP_PRINTFORM, OP_PRINTV,
    OP_RETURN,
};
use eratw_vm_ports::BudgetClass;
use eratw_vm_types::{ErbError, ExecErrorKind, Value};

fn meta(name: &str, entry: u32, end: u32) -> FuncMeta {
    FuncMeta {
        name: name.to_string(),
        entry,
        end,
        local_int: 0,
        local_str: 0,
        arg_int: 0,
        arg_str: 0,
        int_required: 0,
        str_required: 0,
        int_defaults: Vec::new(),
        str_defaults: Vec::new(),
    }
}

fn run(exec: &mut KernelExec, name: &str, budget: u64) -> StepOutcome {
    exec.call_function(name, budget, 0)
        .unwrap_or_else(|e| panic!("call {name} failed: {e}"))
}

fn err_kind(e: &CallError) -> Option<ExecErrorKind> {
    match e.erb() {
        Some(ErbError::Exec { kind, .. }) => Some(*kind),
        _ => None,
    }
}

// ---------- 1. 状态机：Idle 非法步进、未知函数、重复调用 ----------

fn build_simple() -> FlatImage {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let zero = b.int_const(0);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: zero });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    b.finish().expect("valid image")
}

#[test]
fn idle_step_is_not_in_call_and_unknown_function() {
    let img = build_simple();
    let mut exec = KernelExec::new(img, ExecConfig::default());
    assert!(matches!(exec.step(1, 0), Err(CallError::NotInCall)));
    let out = run(&mut exec, "MAIN", 10);
    assert_eq!(out.kind, YieldKind::Returned { has_value: false, int: 0 });
    assert_eq!(out.executed, 2);
    assert_eq!(out.console_seq, 0);
    let e = exec.call_function("NO_SUCH_FN", 10, 0).unwrap_err();
    assert!(matches!(e, CallError::NoSuchFunction(ref n) if n == "NO_SUCH_FN"));
    // 结束后可再次调用，全局变量保留。
    let out2 = run(&mut exec, "MAIN", 10);
    assert_eq!(out2.kind, YieldKind::Returned { has_value: false, int: 0 });
    let st = exec.stats();
    assert_eq!(st.calls, 2);
    assert_eq!(st.returns, 2);
    assert_eq!(st.statements, 4);
    assert_eq!(st.errors, 0);
}

#[test]
fn step_after_return_is_not_in_call() {
    let img = build_simple();
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let _ = run(&mut exec, "MAIN", 10);
    assert!(matches!(exec.step(1, 0), Err(CallError::NotInCall)));
}

// ---------- 2. 预算可续跑：分段 step 与一次性执行等价 ----------

fn build_counter(n: usize) -> FlatImage {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let g = b.var_expr(VarRef::GlobalInt(0));
    let inc = b.binary(EXPR_ADD, g, one);
    b.add_func(meta("MAIN", 0, (2 + n) as u32));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: zero });
    for _ in 0..n {
        b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: inc });
    }
    b.add_stmt(OP_RETURN, Site::Return { expr: g });
    b.finish().expect("valid image")
}

#[test]
fn budget_resume_is_deterministic() {
    let img = build_counter(5);
    let mut exec = KernelExec::new(img.clone(), ExecConfig::default());
    let full = exec.call_function("MAIN", 100, 0).expect("full run");
    assert_eq!(full.kind, YieldKind::Returned { has_value: true, int: 5 });
    assert_eq!(full.executed, 7);

    // 分段续跑：总数必须守恒，返回值必须一致。
    let mut exec2 = KernelExec::new(img.clone(), ExecConfig::default());
    exec2.begin_call("MAIN", &[], 0).expect("begin");
    let a = exec2.step(2, 0).expect("step a");
    assert_eq!(a.kind, YieldKind::BudgetExhausted { executed: 2 });
    let z = exec2.step(0, 0).expect("zero budget");
    assert_eq!(z.kind, YieldKind::BudgetExhausted { executed: 0 });
    let b = exec2.step(3, 1).expect("step b");
    assert_eq!(b.kind, YieldKind::BudgetExhausted { executed: 3 });
    let c = exec2.step(100, 1).expect("step c");
    assert_eq!(c.kind, YieldKind::Returned { has_value: true, int: 5 });
    assert_eq!(c.executed, 2);
    assert_eq!(a.executed + b.executed + c.executed, full.executed);

    // 冻结签名：call_function(_, 0, _) 立即 BudgetExhausted{0}，之后 step 续跑。
    let mut exec3 = KernelExec::new(img, ExecConfig::default());
    let first = exec3.call_function("MAIN", 0, 0).expect("zero budget call");
    assert_eq!(first.kind, YieldKind::BudgetExhausted { executed: 0 });
    let rest = exec3.step(100, 1).expect("resume after zero budget");
    assert_eq!(rest.kind, YieldKind::Returned { has_value: true, int: 5 });
    assert_eq!(rest.executed, 7);
}

// ---------- 3. 控制流：循环 / 跳转 / 比较 ----------

fn build_sum_loop() -> FlatImage {
    let mut b = ProgramBuilder::new();
    b.globals(2, 0); // g0 = i, g1 = sum
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let ten = b.int_const(10);
    let gi = b.var_expr(VarRef::GlobalInt(0));
    let gs = b.var_expr(VarRef::GlobalInt(1));
    let inc_i = b.binary(EXPR_ADD, gi, one);
    let sum_add = b.binary(EXPR_ADD, gs, gi);
    let cond = b.binary(EXPR_LT, gi, ten);
    b.add_func(meta("MAIN", 0, 7));
    // pc0: i = 0, pc1: sum = 0
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: zero });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: zero });
    // pc2: i = i + 1, pc3: sum = sum + i
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: inc_i });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: sum_add });
    // pc4: if !(i < 10) jump to pc6
    b.add_stmt(OP_JUMP_IF_FALSE, Site::JumpIfFalse { expr: cond, target: 6 });
    // pc5: jump back to pc2
    b.add_stmt(OP_JUMP, Site::Jump { target: 2 });
    // pc6: return sum
    b.add_stmt(OP_RETURN, Site::Return { expr: gs });
    b.finish().expect("valid image")
}

#[test]
fn loop_sum_1_to_10() {
    let img = build_sum_loop();
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", 1000, 0).expect("loop run");
    assert_eq!(out.kind, YieldKind::Returned { has_value: true, int: 55 });
    // 10 轮：前 9 轮各（2 条算术 + 条件 + 跳回）=36，第 10 轮（2 条算术 + 条件不跳）=3；
    // 加前导 2 条 + 末尾返回 1 条 = 42（第 10 轮条件为假时直接落到 return，不再计一条跳转）。
    assert_eq!(out.executed, 42);
}

// ---------- 4. 调用/返回/默认参数 ----------

fn call_program_builder() -> ProgramBuilder {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    // 表达式表：0=const 1, 1=ArgInt(0), 2=ADD(1,0), 3=const 10
    let c1 = b.int_const(1);
    let arg0 = b.var_expr(VarRef::ArgInt(0));
    let plus1 = b.binary(EXPR_ADD, arg0, c1);
    let c10 = b.int_const(10);
    let _ = (plus1, c10);
    // SUB: arg_int=1（可选，默认 41）; pc0: RETURN Arg(0)+1
    let sub = FuncMeta {
        name: "SUB".to_string(),
        entry: 0,
        end: 1,
        local_int: 0,
        local_str: 0,
        arg_int: 1,
        arg_str: 0,
        int_required: 0,
        str_required: 0,
        int_defaults: vec![41],
        str_defaults: vec![],
    };
    b.add_func(sub);
    b.add_stmt(OP_RETURN, Site::Return { expr: 2 });
    // MAIN: local_int 1; pc1: CALL SUB(arg expr=3) -> local 0; pc2: RETURN local 0
    let mut m = meta("MAIN", 1, 3);
    m.local_int = 1;
    b.add_func(m);
    b.add_stmt(OP_CALL, Site::Call { callee: 0, arg_start: 3, arg_len: 1, dst: 0 });
    let l0 = b.var_expr(VarRef::LocalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: l0 });
    b
}

fn build_call_program() -> FlatImage {
    call_program_builder().finish().expect("valid image")
}

#[test]
fn call_with_arg_return_value_and_default_arg() {
    let img = build_call_program();
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_with_args("MAIN", &[], 100, 0).expect("call MAIN");
    assert_eq!(out.kind, YieldKind::Returned { has_value: true, int: 11 });
    // 默认参数：不传实参 → default 41 + 1 = 42
    let out2 = exec.call_function("SUB", 100, 0).expect("call SUB default");
    assert_eq!(out2.kind, YieldKind::Returned { has_value: true, int: 42 });
    // 显式实参
    let out3 = exec
        .call_with_args("SUB", &[Value::Int(7)], 100, 0)
        .expect("call SUB explicit");
    assert_eq!(out3.kind, YieldKind::Returned { has_value: true, int: 8 });
    // 过多实参被忽略：int 给 2 个而 arg_int=1 → 第二个忽略
    let out4 = exec
        .call_with_args("SUB", &[Value::Int(1), Value::Int(2)], 100, 0)
        .expect("call SUB extra");
    assert_eq!(out4.kind, YieldKind::Returned { has_value: true, int: 2 });
    let st = exec.stats();
    assert_eq!(st.extra_args_ignored, 1);
    assert_eq!(st.calls, 5); // MAIN + 其内 CALL SUB + 3 次顶层 SUB
    assert_eq!(st.returns, 5);
    assert_eq!(st.max_depth, 2);
    // 调用结束后只有全局变量记账（本程序无全局变量，应为 0）。
    let snap = exec.heap_snapshot();
    assert_eq!(snap.class_live[BudgetClass::Variables as usize], 0);
}

// ---------- 5. 字符串 / 打印 / 控制台增量 ----------

fn build_print_program() -> FlatImage {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let s_hi = b.str_const("hi");
    let v3 = b.int_const(3);
    let form = b.literal_form("hello");
    let mut m = meta("MAIN", 0, 5);
    m.local_str = 1;
    b.add_func(m);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::LocalStr(0), expr: s_hi });
    b.add_stmt(OP_PRINTV, Site::PrintValue { expr: v3, newline: true });
    b.add_stmt(OP_PRINT, Site::Print { form, newline: false });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::LocalStr(0), expr: s_hi });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    b.finish().expect("valid image")
}

fn chunk_text(exec: &mut KernelExec, since: u64) -> Vec<(PrintKind, String)> {
    exec.console_delta(since)
        .chunks
        .into_iter()
        .map(|c| (c.kind, c.text.to_string()))
        .collect()
}

#[test]
fn print_console_chunks_and_seq() {
    let img = build_print_program();
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = run(&mut exec, "MAIN", 100);
    assert_eq!(out.kind, YieldKind::Returned { has_value: false, int: 0 });
    assert_eq!(out.executed, 5);
    assert_eq!(out.console_seq, 3);
    assert_eq!(
        chunk_text(&mut exec, 0),
        vec![
            (PrintKind::Text, "3".to_string()),
            (PrintKind::Newline, String::new()),
            (PrintKind::Text, "hello".to_string()),
        ]
    );
    let seqs: Vec<u64> = exec.console_delta(0).chunks.iter().map(|c| c.seq).collect();
    assert_eq!(seqs, vec![0, 1, 2]);
    // 增量读取：since 2 只看最后一条；console 不被消费
    let tail = exec.console_delta(2);
    assert_eq!(tail.seq_base, 2);
    assert_eq!(tail.chunks.len(), 1);
    assert_eq!(tail.chunks[0].text.to_string(), "hello");
    assert_eq!(exec.console_delta(3).chunks.len(), 0);
    let st = exec.stats();
    assert_eq!(st.prints, 2);
    assert!(st.console_bytes > 0);
}

// ---------- 6. OOM：毒性锁存（单线程非原子计数 + align8 记账验证） ----------

#[test]
fn string_oom_poisons_executor_and_latches() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let s = b.str_const("abcdefghij"); // 10 units → align8(12+20)=32
    let mut m = meta("MAIN", 0, 2);
    m.local_str = 1;
    b.add_func(m);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::LocalStr(0), expr: s });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    exec.set_heap_limit(24); // 变量 8 字节可进；字符串 32 字节超限
    let e = exec.call_function("MAIN", 100, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::OutOfMemory));
    assert!(exec.is_poisoned());
    assert_eq!(exec.poison_class(), BudgetClass::Strings as u8);
    let st = exec.stats();
    assert!(st.poisoned);
    assert_eq!(st.poison_class, BudgetClass::Strings as u8);
    // OOM 现场报告（design §7.5 E1）：class=3 requested=32 committed=8 limit=24。
    let r = exec.oom_report().expect("oom report recorded");
    assert_eq!(r.class, 3);
    assert_eq!(r.requested, 32);
    assert_eq!(r.committed, 8);
    assert_eq!(r.limit, 24);
    // 之后的调用都锁存同一错误（不再执行），首行符合 class/requested/committed/limit 格式。
    let e2 = exec.call_function("MAIN", 100, 0).unwrap_err();
    match &e2 {
        CallError::Erb(ErbError::Exec { kind, message, .. }) => {
            assert_eq!(*kind, ExecErrorKind::OutOfMemory);
            assert_eq!(message.to_string(), "class=3 requested=32 committed=8 limit=24");
        }
        other => panic!("unexpected error: {other:?}"),
    }
    assert!(matches!(exec.step(10, 0), Err(CallError::Erb(_))));
}

#[test]
fn variables_budget_oom_poisons() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let mut m = meta("IDLE", 0, 1);
    m.local_int = 4; // 32 字节
    b.add_func(m);
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    exec.set_heap_limit(16);
    let e = exec.call_with_args("IDLE", &[], 10, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::OutOfMemory));
    assert!(exec.is_poisoned());
    assert_eq!(exec.poison_class(), BudgetClass::Variables as u8);
}

// ---------- 7. 运行期错误锁存 + 中止 ----------

#[test]
fn division_by_zero_latches_failed_and_reset_allows_new_call() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    // 4.981：整数 1/0 已改为“0+告警”；仍以 DivisionByZero 硬错的路径是浮点除零。
    let one_f = b.float_const(1.0);
    let zero_f = b.float_const(0.0);
    let div = b.add_expr(EXPR_DIV, one_f, zero_f);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: div });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let e = exec.call_function("MAIN", 10, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::DivisionByZero));
    // 失败后 step 返回同一错误；再次 call_function 复位重跑（仍失败）。
    let e2 = exec.step(10, 0).unwrap_err();
    assert_eq!(err_kind(&e2), Some(ExecErrorKind::DivisionByZero));
    let e3 = exec.call_function("MAIN", 10, 0).unwrap_err();
    assert_eq!(err_kind(&e3), Some(ExecErrorKind::DivisionByZero));
}

#[test]
fn abort_flag_stops_at_statement_boundary() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    b.add_func(meta("LOOP", 0, 1));
    b.add_stmt(OP_JUMP, Site::Jump { target: 0 });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    exec.abort_flag().store(true, Ordering::Relaxed);
    let out = run(&mut exec, "LOOP", 10);
    assert_eq!(out.kind, YieldKind::Aborted);
    assert_eq!(out.executed, 0);
    // Aborted 状态再次 step 仍返回 Aborted{0}
    let again = exec.step(10, 0).expect("aborted step");
    assert_eq!(again.kind, YieldKind::Aborted);
    assert_eq!(again.executed, 0);
    assert_eq!(exec.stats().aborts, 1);
    // 清标志后可重新开始，运行 3 条后停住，再置 flag → Aborted。
    exec.abort_flag().store(false, Ordering::Relaxed);
    exec.begin_call("LOOP", &[], 0).expect("begin loop");
    let s = exec.step(3, 0).expect("loop step");
    assert_eq!(s.kind, YieldKind::BudgetExhausted { executed: 3 });
    exec.abort_flag().store(true, Ordering::Relaxed);
    let s2 = exec.step(10, 0).expect("abort step");
    assert_eq!(s2.kind, YieldKind::Aborted);
    assert_eq!(s2.executed, 0);
    assert_eq!(exec.stats().aborts, 2);
}

#[test]
fn recursion_depth_overflow() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    b.add_func(meta("REC", 0, 2));
    b.add_stmt(OP_CALL, Site::Call { callee: 0, arg_start: 0, arg_len: 0, dst: NO_DST });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let e = exec.call_function("REC", 10_000, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::StackOverflow));
}

#[test]
fn expression_depth_is_bounded() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let c1 = b.int_const(1);
    let zero = b.int_const(0);
    let mut cur = b.binary(EXPR_ADD, c1, zero);
    for _ in 0..4 {
        cur = b.binary(EXPR_ADD, cur, zero);
    }
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: cur });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let img = b.finish().expect("valid image");
    let cfg = ExecConfig { max_expr_depth: 3, ..ExecConfig::default() };
    let mut exec = KernelExec::new(img, cfg);
    let e = exec.call_function("MAIN", 10, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::ExpressionDepth));
}

// ---------- 8. 模板打印 / CALLFORM ----------

#[test]
fn printform_template_smoke() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let x = b.int_const(7);
    let form = b.template_form("x={}", &[x]);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_PRINTFORM, Site::PrintForm { form, newline: true });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = run(&mut exec, "MAIN", 10);
    assert_eq!(out.kind, YieldKind::Returned { has_value: false, int: 0 });
    assert_eq!(
        chunk_text(&mut exec, 0),
        vec![
            (PrintKind::Text, "x=7".to_string()),
            (PrintKind::Newline, String::new()),
        ]
    );
}

#[test]
fn callform_resolves_target() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let c5 = b.int_const(5);
    let form = b.literal_form("SUB");
    let sub = FuncMeta {
        name: "SUB".to_string(),
        entry: 0,
        end: 1,
        local_int: 0,
        local_str: 0,
        arg_int: 1,
        arg_str: 0,
        int_required: 0,
        str_required: 0,
        int_defaults: vec![0],
        str_defaults: vec![],
    };
    b.add_func(sub);
    // pc0: RETURN Arg(0)+1 —— 表达式：0=const5（实参）, 1=ArgInt(0), 2=const1, 3=ADD(1,2)
    let _ = c5;
    let a0 = b.var_expr(VarRef::ArgInt(0));
    let c1 = b.int_const(1);
    let plus = b.binary(EXPR_ADD, a0, c1);
    b.add_stmt(OP_RETURN, Site::Return { expr: plus });
    let mut m = meta("MAIN", 1, 3);
    m.local_int = 1;
    b.add_func(m);
    b.add_stmt(
        OP_CALLFORM,
        Site::CallForm { form, arg_start: 0, arg_len: 1, dst: 0 },
    );
    let l0 = b.var_expr(VarRef::LocalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: l0 });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = run(&mut exec, "MAIN", 100);
    assert_eq!(out.kind, YieldKind::Returned { has_value: true, int: 6 });
    assert_eq!(exec.stats().callforms, 1);
}

#[test]
fn unsupported_opcode_reports_unsupported_statement() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    b.add_func(meta("MAIN", 0, 1));
    b.add_stmt(200, Site::None); // 250 槽里未挂处理器的槽
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let e = exec.call_function("MAIN", 10, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::UnsupportedStatement));
}

#[test]
fn nop_and_structure_ok() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_NOP, Site::None);
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = run(&mut exec, "MAIN", 10);
    assert_eq!(out.kind, YieldKind::Returned { has_value: false, int: 0 });
    assert_eq!(out.executed, 2);
}

#[test]
fn flat_image_encode_decode_roundtrip_and_run() {
    let img = build_call_program();
    let bytes = call_program_builder().encode().expect("encode");
    let back = ProgramBuilder::decode(&bytes).expect("decode");
    assert_eq!(img, back);
    let mut exec = KernelExec::new(back, ExecConfig::default());
    let out = exec.call_with_args("MAIN", &[], 100, 0).expect("run decoded");
    assert_eq!(out.kind, YieldKind::Returned { has_value: true, int: 11 });
}
