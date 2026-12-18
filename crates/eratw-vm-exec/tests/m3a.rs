//! M3a 执行器定向单测：IF/WHILE/FOR/REPEAT/SWITCH、WAIT 续跑、安全算术/短路/字符串比较、递归。
//! 锚：reference/emuera-cs 的 ForNext/FunctionIdentifier（各用例注释给出语义依据）。
#![forbid(unsafe_code)]

use eratw_vm_exec::{
    Awaiting, CallError, ExecConfig, ExtendedYield, FlatImage, FuncMeta, KernelExec,
    ProgramBuilder, Site, StepOutcome, VarRef, YieldKind, EXPR_ADD, EXPR_AND, EXPR_DIV, EXPR_EQ,
    EXPR_GT, EXPR_LE, EXPR_LT, EXPR_MOD, EXPR_MUL, EXPR_NAND, EXPR_NEG, EXPR_NOR,
    EXPR_SAFE_DIV, EXPR_STR_ADD, EXPR_STR_MUL, EXPR_SUB, NO_EXPR,
    OP_ASSIGN, OP_BRANCH, OP_CALL, OP_FOR, OP_JUMP, OP_NEXT, OP_RETURN, OP_SWITCH,
    OP_WAIT_INPUT, OP_WAIT_TIME, OP_WEND, OP_WHILE, SWITCH_ELSE, SWITCH_EQ_INT, SWITCH_EQ_STR,
    SWITCH_RANGE_INT,
};
use eratw_vm_types::{ErbError, ExecErrorKind};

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

fn return_int(out: &StepOutcome) -> i64 {
    match out.kind {
        YieldKind::Returned {
            has_value: true,
            int,
            ..
        } => int,
        ref k => panic!("expected Returned, got {k:?}"),
    }
}

#[allow(dead_code)]
fn err_kind(e: &CallError) -> Option<ExecErrorKind> {
    match e.erb() {
        Some(ErbError::Exec { kind, .. }) => Some(*kind),
        _ => None,
    }
}

#[test]
fn m3a_if_else_branch_takes_false_arm() {
    // C# FunctionIdentifier IF/ELSEIF/ELSE：条件为假跳 ELSE 臂，THEN 臂结束跳 ENDIF。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let ten = b.int_const(10);
    let twenty = b.int_const(20);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let cond = b.binary(EXPR_EQ, g0, zero);
    b.add_func(meta("MAIN", 0, 6));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: one });
    b.add_stmt(OP_BRANCH, Site::Branch { expr: cond, target: 4 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: ten });
    b.add_stmt(OP_JUMP, Site::Jump { target: 5 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: twenty });
    let ret = b.var_expr(VarRef::GlobalInt(1));
    b.add_stmt(OP_RETURN, Site::Return { expr: ret });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", 20, 0).expect("run");
    assert_eq!(return_int(&out), 20, "g0=1 时 g0==0 为假应走 ELSE");
}

#[test]
fn m3a_if_elseif_chain_selects_first_true_arm() {
    // IF → ELSEIF → ELSE：三条件顺序判，命中第二臂后跳到 ENDIF。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let two = b.int_const(2);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let ten = b.int_const(10);
    let twenty = b.int_const(20);
    let thirty = b.int_const(30);
    let forty = b.int_const(40);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let c1 = b.binary(EXPR_EQ, g0, one);
    let c2 = b.binary(EXPR_EQ, g0, two);
    let c3 = b.binary(EXPR_EQ, g0, three);
    b.add_func(meta("MAIN", 0, 12));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: two });
    b.add_stmt(OP_BRANCH, Site::Branch { expr: c1, target: 4 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: ten });
    b.add_stmt(OP_JUMP, Site::Jump { target: 11 });
    b.add_stmt(OP_BRANCH, Site::Branch { expr: c2, target: 7 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: twenty });
    b.add_stmt(OP_JUMP, Site::Jump { target: 11 });
    b.add_stmt(OP_BRANCH, Site::Branch { expr: c3, target: 10 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: thirty });
    b.add_stmt(OP_JUMP, Site::Jump { target: 11 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: forty });
    b.add_stmt(OP_RETURN, Site::Return { expr: g1 });
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    assert_eq!(return_int(&exec.call_function("MAIN", 100, 0).unwrap()), 20);
}

#[test]
fn m3a_repeat_zero_skips_body() {
    // REPEAT 0：FOR 头 step=1、end=0 命中 skip，直接落到 REND/结束之后。
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let rec = b.add_for_rec(None, zero, zero, NO_EXPR);
    b.add_func(meta("MAIN", 0, 4));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: zero });
    b.add_stmt(OP_FOR, Site::ForInit { rec });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: one });
    b.add_stmt(OP_NEXT, Site::Next { rec });
    let ret = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: ret });
    b.set_for_bounds(rec, 2, 3).unwrap();
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(return_int(&out), 0);
}

#[test]
fn m3a_while_sum_and_budget_interaction() {
    // WHILE 头假跳 WEND 之后；WEND 重估条件真回 body、假落 WEND 之后。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let five = b.int_const(5);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let cond = b.binary(EXPR_LT, g0, five);
    let inc = b.binary(EXPR_ADD, g0, one);
    b.add_func(meta("MAIN", 0, 7));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: zero });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: zero });
    b.add_stmt(OP_WHILE, Site::WhileCheck { expr: cond, target: 6 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: inc });
    let sum = b.binary(EXPR_ADD, g1, g0);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: sum });
    b.add_stmt(OP_WEND, Site::WhileEnd { expr: cond, body: 3 });
    let ret = b.var_expr(VarRef::GlobalInt(1));
    b.add_stmt(OP_RETURN, Site::Return { expr: ret });
    let img = b.finish().expect("valid image");

    let mut full = KernelExec::new(img.clone(), ExecConfig::default());
    let f = full.call_function("MAIN", 100, 0).expect("full");
    assert_eq!(return_int(&f), 15);

    let mut split = KernelExec::new(img, ExecConfig::default());
    let a = split.call_function("MAIN", 4, 0).expect("part a");
    assert!(matches!(a.kind, YieldKind::BudgetExhausted { .. }));
    let total = a.executed;
    let b_out = split.step(100, 0).expect("part b");
    assert_eq!(return_int(&b_out), 15);
    assert_eq!(total + b_out.executed, f.executed);
}

fn build_for(start: i64, end: i64, step: Option<i64>) -> FlatImage {
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let zero = b.int_const(0);
    let s = b.int_const(start);
    let e = b.int_const(end);
    let st = match step {
        Some(v) => b.int_const(v),
        None => NO_EXPR,
    };
    let rec = b.add_for_rec(Some(VarRef::GlobalInt(0)), s, e, st);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let sum = b.binary(EXPR_ADD, g1, g0);
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: zero });
    b.add_stmt(OP_FOR, Site::ForInit { rec });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: sum });
    b.add_stmt(OP_NEXT, Site::Next { rec });
    let ret = b.var_expr(VarRef::GlobalInt(1));
    b.add_stmt(OP_RETURN, Site::Return { expr: ret });
    b.set_for_bounds(rec, 2, 3).unwrap();
    b.finish().expect("valid image")
}

#[test]
fn m3a_for_positive_negative_default_and_zero_step() {
    let run_for = |img: FlatImage| {
        let mut exec = KernelExec::new(img, ExecConfig::default());
        let out = exec.call_function("MAIN", 100, 0).expect("run for");
        return_int(&out)
    };
    assert_eq!(run_for(build_for(1, 6, None)), 15);
    assert_eq!(run_for(build_for(5, 0, Some(-1))), 15);
    assert_eq!(run_for(build_for(1, 6, Some(0))), 0);
}

#[test]
fn m3a_repeat_count_variable() {
    // REPEAT 3 → COUNT=0,1,2；REND 计数到 3 退出（C# REPEAT/REND 语义）。
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let zero = b.int_const(0);
    let three = b.int_const(3);
    let rec = b.add_for_rec(None, zero, three, NO_EXPR);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let count = b.var_expr(VarRef::SystemCount);
    let sum = b.binary(EXPR_ADD, g0, count);
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: zero });
    b.add_stmt(OP_FOR, Site::ForInit { rec });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: sum });
    b.add_stmt(OP_NEXT, Site::Next { rec });
    let ret = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: ret });
    b.set_for_bounds(rec, 2, 3).unwrap();
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).expect("repeat");
    assert_eq!(return_int(&out), 3);
}

fn build_int_switch(sel: i64) -> FlatImage {
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let s = b.int_const(sel);
    let c100 = b.int_const(100);
    let c200 = b.int_const(200);
    let c300 = b.int_const(300);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    b.add_func(meta("MAIN", 0, 8));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: s });
    b.add_stmt(OP_SWITCH, Site::Switch { expr: g0, case_start: 0, case_len: 3, target: 7 });
    b.add_switch_case(SWITCH_EQ_INT, 1, 0, 2);
    b.add_switch_case(SWITCH_RANGE_INT, 2, 4, 4);
    b.add_switch_case(SWITCH_ELSE, 0, 0, 6);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: c100 });
    b.add_stmt(OP_JUMP, Site::Jump { target: 7 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: c200 });
    b.add_stmt(OP_JUMP, Site::Jump { target: 7 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: c300 });
    let ret = b.var_expr(VarRef::GlobalInt(1));
    b.add_stmt(OP_RETURN, Site::Return { expr: ret });
    b.finish().expect("valid image")
}

#[test]
fn m3a_switch_int_range_str_and_default() {
    let run = |img: FlatImage| {
        let mut exec = KernelExec::new(img, ExecConfig::default());
        return_int(&exec.call_function("MAIN", 100, 0).expect("switch"))
    };
    assert_eq!(run(build_int_switch(1)), 100);
    assert_eq!(run(build_int_switch(3)), 200, "2..=4 范围命中");
    assert_eq!(run(build_int_switch(9)), 300, "CASEELSE 兜底");

    // 无 CASEELSE 时无命中跳默认 target（RETURN g1=0）。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    b.add_func(meta("MAIN", 0, 3));
    b.add_stmt(OP_SWITCH, Site::Switch { expr: g0, case_start: 0, case_len: 1, target: 2 });
    b.add_switch_case(SWITCH_EQ_INT, 1, 0, 1);
    let hundred = b.int_const(100);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: hundred });
    let ret = b.var_expr(VarRef::GlobalInt(1));
    b.add_stmt(OP_RETURN, Site::Return { expr: ret });
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    assert_eq!(return_int(&exec.call_function("MAIN", 100, 0).unwrap()), 0);

    // 字符串 CASE：按 UTF-16 精确相等。
    let mut sb = ProgramBuilder::new();
    sb.globals(1, 1);
    let beta = sb.str_const("beta");
    let s100 = sb.int_const(100);
    let s200 = sb.int_const(200);
    let sid_beta = sb.push_string("beta");
    let sid_alpha = sb.push_string("alpha");
    let gs = sb.var_expr(VarRef::GlobalStr(0));
    sb.add_func(meta("MAIN", 0, 7));
    sb.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(0), expr: beta });
    sb.add_stmt(OP_SWITCH, Site::Switch { expr: gs, case_start: 0, case_len: 2, target: 6 });
    sb.add_switch_case(SWITCH_EQ_STR, sid_alpha as i64, 0, 2);
    sb.add_switch_case(SWITCH_EQ_STR, sid_beta as i64, 0, 4);
    sb.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: s100 });
    sb.add_stmt(OP_JUMP, Site::Jump { target: 6 });
    sb.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: s200 });
    sb.add_stmt(OP_JUMP, Site::Jump { target: 6 });
    let r = sb.var_expr(VarRef::GlobalInt(0));
    sb.add_stmt(OP_RETURN, Site::Return { expr: r });
    let mut exec2 = KernelExec::new(sb.finish().unwrap(), ExecConfig::default());
    assert_eq!(return_int(&exec2.call_function("MAIN", 100, 0).unwrap()), 200);
}

#[test]
fn m3a_safe_arithmetic_saturates_and_warns() {
    let mut b = ProgramBuilder::new();
    b.globals(3, 0);
    let max = b.int_const(i64::MAX);
    let min = b.int_const(i64::MIN);
    let one = b.int_const(1);
    let zero = b.int_const(0);
    // 4.981 里普通 `+ / 一元 -` 本身即 SafeArithmetic；同时覆盖 SAFE_* 别名。
    let s_add = b.binary(EXPR_ADD, max, one);
    let s_div = b.binary(EXPR_DIV, one, zero);
    let s_neg = b.unary(EXPR_NEG, min);
    b.add_func(meta("MAIN", 0, 4));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: s_add });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: s_div });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(2), expr: s_neg });
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let g2 = b.var_expr(VarRef::GlobalInt(2));
    let emax = b.int_const(i64::MAX);
    let ez = b.int_const(0);
    let c0 = b.binary(EXPR_EQ, g0, emax);
    let c1 = b.binary(EXPR_EQ, g1, ez);
    let c2 = b.binary(EXPR_EQ, g2, emax);
    let c01 = b.binary(EXPR_AND, c0, c1);
    let all = b.binary(EXPR_AND, c01, c2);
    b.add_stmt(OP_RETURN, Site::Return { expr: all });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).expect("safe run");
    assert_eq!(return_int(&out), 1);
    assert_eq!(exec.arithmetic_warning_count(), 3);
}

#[test]
fn m3a_arithmetic_saturates_sub_mul_mod_and_float_promotes() {
    let mut b = ProgramBuilder::new();
    b.globals(5, 0);
    let min = b.int_const(i64::MIN);
    let one = b.int_const(1);
    let max = b.int_const(i64::MAX);
    let two = b.int_const(2);
    let zero = b.int_const(0);
    let sub = b.binary(EXPR_SUB, min, one);
    let mul = b.binary(EXPR_MUL, max, two);
    let modulo = b.binary(EXPR_MOD, one, zero);
    let sdiv = b.binary(EXPR_SAFE_DIV, one, zero);
    let f15 = b.float_const(1.5);
    let f_add = b.binary(EXPR_ADD, f15, two);
    let f35 = b.float_const(3.5);
    let f_eq = b.binary(EXPR_EQ, f_add, f35);
    b.add_func(meta("MAIN", 0, 6));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: sub });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: mul });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(2), expr: modulo });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(3), expr: sdiv });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(4), expr: f_eq });
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let g2 = b.var_expr(VarRef::GlobalInt(2));
    let g3 = b.var_expr(VarRef::GlobalInt(3));
    let g4 = b.var_expr(VarRef::GlobalInt(4));
    let emin = b.int_const(i64::MIN);
    let emax = b.int_const(i64::MAX);
    let e0 = b.int_const(0);
    let e1 = b.int_const(1);
    let c0 = b.binary(EXPR_EQ, g0, emin);
    let c1 = b.binary(EXPR_EQ, g1, emax);
    let c2 = b.binary(EXPR_EQ, g2, e0);
    let c3 = b.binary(EXPR_EQ, g3, e0);
    let c4 = b.binary(EXPR_EQ, g4, e1);
    let c01 = b.binary(EXPR_AND, c0, c1);
    let c23 = b.binary(EXPR_AND, c2, c3);
    let c0123 = b.binary(EXPR_AND, c01, c23);
    let all = b.binary(EXPR_AND, c0123, c4);
    b.add_stmt(OP_RETURN, Site::Return { expr: all });
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    assert_eq!(return_int(&exec.call_function("MAIN", 100, 0).unwrap()), 1);
    assert_eq!(exec.arithmetic_warning_count(), 4);

    // Long.MIN / -1：硬错（不是饱和/告警）。
    let mut hb = ProgramBuilder::new();
    hb.globals(1, 0);
    let hmin = hb.int_const(i64::MIN);
    let hm1 = hb.int_const(-1);
    let hdiv = hb.binary(EXPR_DIV, hmin, hm1);
    hb.add_func(meta("MAIN", 0, 2));
    hb.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: hdiv });
    let g0 = hb.var_expr(VarRef::GlobalInt(0));
    hb.add_stmt(OP_RETURN, Site::Return { expr: g0 });
    let mut hexec = KernelExec::new(hb.finish().unwrap(), ExecConfig::default());
    let herr = hexec.call_function("MAIN", 100, 0).unwrap_err().to_string();
    assert!(herr.contains("InvalidOperand") && herr.contains("overflow"), "{herr}");
}

#[test]
fn m3a_float_division_by_zero_is_hard_error() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let f1 = b.float_const(1.0);
    let f0 = b.float_const(0.0);
    let q = b.binary(EXPR_DIV, f1, f0);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: q });
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 });
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let err = exec.call_function("MAIN", 100, 0).unwrap_err().to_string();
    assert!(err.contains("DivisionByZero") && err.contains("floating"), "{err}");
}

#[test]
fn m3a_string_repeat_reverse_boundary_and_errors() {
    // 正向：Int * Str 反向操作数、0 次与空串 -> 空。
    let mut b = ProgramBuilder::new();
    b.globals(0, 2);
    let three = b.int_const(3);
    let xy = b.str_const("xy");
    let rep = b.binary(EXPR_STR_MUL, three, xy);
    let zero = b.int_const(0);
    let empty = b.str_const("");
    let rep0 = b.binary(EXPR_STR_MUL, empty, zero);
    b.add_func(meta("MAIN", 0, 3));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(0), expr: rep });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(1), expr: rep0 });
    let gs0 = b.var_expr(VarRef::GlobalStr(0));
    let gs1 = b.var_expr(VarRef::GlobalStr(1));
    let want_rep = b.str_const("xyxyxy");
    let want_empty = b.str_const("");
    let e1 = b.binary(EXPR_EQ, gs0, want_rep);
    let e2 = b.binary(EXPR_EQ, gs1, want_empty);
    let both = b.binary(EXPR_AND, e1, e2);
    b.add_stmt(OP_RETURN, Site::Return { expr: both });
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    assert_eq!(return_int(&exec.call_function("MAIN", 100, 0).unwrap()), 1);

    // 负值与 >=10000 均在运行期判错。
    for n in [-1i64, 10_000] {
        let mut eb = ProgramBuilder::new();
        eb.globals(0, 1);
        let s = eb.str_const("x");
        let nn = eb.int_const(n);
        let mul = eb.binary(EXPR_STR_MUL, s, nn);
        eb.add_func(meta("MAIN", 0, 2));
        eb.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(0), expr: mul });
        let gs = eb.var_expr(VarRef::GlobalStr(0));
        eb.add_stmt(OP_RETURN, Site::Return { expr: gs });
        let mut e = KernelExec::new(eb.finish().unwrap(), ExecConfig::default());
        let msg = e.call_function("MAIN", 100, 0).unwrap_err().to_string();
        assert!(msg.contains("InvalidOperand"), "{msg}");
    }
}

#[test]
fn m3a_short_circuit_nand_nor_do_not_eval_rhs() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let bad_div = b.binary(EXPR_DIV, one, zero);
    let nand = b.binary(EXPR_NAND, zero, bad_div);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: nand });
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let eq = b.binary(EXPR_EQ, g0, one);
    let bad_div2 = b.binary(EXPR_DIV, one, zero);
    let nor = b.binary(EXPR_NOR, one, bad_div2);
    let nor_eq = b.binary(EXPR_EQ, nor, zero);
    let both = b.binary(EXPR_AND, eq, nor_eq);
    b.add_stmt(OP_RETURN, Site::Return { expr: both });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).expect("short circuit");
    assert_eq!(return_int(&out), 1);
    assert_eq!(exec.arithmetic_warning_count(), 0);
}

#[test]
fn m3a_string_ops_comparison_and_ternary() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 2);
    let ab = b.str_const("ab");
    let cd = b.str_const("cd");
    let cat = b.binary(EXPR_STR_ADD, ab, cd);
    let xy = b.str_const("xy");
    let three = b.int_const(3);
    let rep = b.binary(EXPR_STR_MUL, xy, three);
    b.add_func(meta("MAIN", 0, 3));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(0), expr: cat });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(1), expr: rep });
    let gs0 = b.var_expr(VarRef::GlobalStr(0));
    let gs1 = b.var_expr(VarRef::GlobalStr(1));
    let abcd = b.str_const("abcd");
    let xyxy = b.str_const("xyxyxy");
    let abc = b.str_const("abc");
    let abd = b.str_const("abd");
    let ren = b.str_const("人");
    let bstr = b.str_const("b");
    let zz = b.str_const("Z");
    let aa = b.str_const("a");
    let e1 = b.binary(EXPR_EQ, gs0, abcd);
    let e2 = b.binary(EXPR_EQ, gs1, xyxy);
    let ord1 = b.binary(EXPR_LT, abc, abd);
    let ord2 = b.binary(EXPR_GT, ren, bstr);
    let z_lt_a = b.binary(EXPR_LT, zz, aa);
    let seven = b.int_const(7);
    let nine = b.int_const(9);
    let tern = b.ternary(e1, seven, nine);
    let seven2 = b.int_const(7);
    let t_eq = b.binary(EXPR_EQ, tern, seven2);
    let a1 = b.binary(EXPR_AND, e1, e2);
    let a2 = b.binary(EXPR_AND, ord1, ord2);
    let a3 = b.binary(EXPR_AND, a1, a2);
    let a4 = b.binary(EXPR_AND, z_lt_a, t_eq);
    let all = b.binary(EXPR_AND, a3, a4);
    b.add_stmt(OP_RETURN, Site::Return { expr: all });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).expect("strings");
    assert_eq!(return_int(&out), 1);
}

#[test]
fn m3a_wait_time_and_input_resume() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let ten = b.int_const(10);
    let v42 = b.int_const(42);
    b.add_func(meta("MAIN", 0, 4));
    b.add_stmt(OP_WAIT_TIME, Site::WaitTime { expr: ten });
    b.add_stmt(OP_WAIT_INPUT, Site::WaitInput);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: v42 });
    let ret = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: ret });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let first = exec.call_function("MAIN", 100, 0).expect("start wait");
    assert_eq!(first.kind, YieldKind::BudgetExhausted { executed: 1 });
    assert_eq!(exec.awaiting(), Some(Awaiting::Time { until_ms: 10 }));

    let early = exec.step_ext(100, 5).expect("early");
    assert_eq!(early, ExtendedYield::AwaitingTime { executed: 0, until_ms: 10 });

    let not_yet = exec.resume(100, 9).expect("not elapsed");
    assert_eq!(not_yet, ExtendedYield::AwaitingTime { executed: 0, until_ms: 10 });
    let input = exec.resume(100, 10).expect("time elapsed");
    assert_eq!(input, ExtendedYield::AwaitingInput { executed: 1 });
    assert_eq!(exec.awaiting(), Some(Awaiting::Input));

    let still = exec.step_ext(100, 10).expect("still awaiting input");
    assert_eq!(still, ExtendedYield::AwaitingInput { executed: 0 });

    let done = exec.resume(100, 10).expect("resume");
    match done {
        ExtendedYield::Yield(StepOutcome { kind: YieldKind::Returned { has_value: true, int, .. }, executed, .. }) => {
            assert_eq!(int, 42);
            assert_eq!(executed, 2);
        }
        other => panic!("expected Returned, got {other:?}"),
    }
    assert_eq!(exec.awaiting(), None);
}

#[test]
fn m3a_recursive_factorial_with_call_arg_expr() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let arg0 = b.var_expr(VarRef::ArgInt(0));
    let one = b.int_const(1);
    let le = b.binary(EXPR_LE, arg0, one);
    let sub = b.binary(EXPR_SUB, arg0, one);
    let l0_prod = b.var_expr(VarRef::LocalInt(0));
    let prod = b.binary(EXPR_MUL, arg0, l0_prod);
    let c1_ret = b.int_const(1);
    let five_expr = b.int_const(5);
    let mut fact_meta = meta("FACT", 0, 5);
    fact_meta.local_int = 1;
    fact_meta.arg_int = 1;
    fact_meta.int_defaults = vec![0];
    b.add_func(fact_meta);
    let mut main_meta = meta("MAIN", 5, 7);
    main_meta.local_int = 1;
    b.add_func(main_meta);
    // FACT: pc0 条件真→pc1 返回 1；假→pc2..pc4 递归。
    b.add_stmt(OP_BRANCH, Site::Branch { expr: le, target: 2 });
    b.add_stmt(OP_RETURN, Site::Return { expr: c1_ret });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::LocalInt(0), expr: arg0 });
    b.add_stmt(
        OP_CALL,
        Site::Call { callee: 0, arg_start: sub as u16, arg_len: 1, dst: 0 },
    );
    b.add_stmt(OP_RETURN, Site::Return { expr: prod });
    // MAIN: pc5 CALL FACT(5) → local0；pc6 RETURN local0。
    b.add_stmt(OP_CALL, Site::Call { callee: 0, arg_start: five_expr as u16, arg_len: 1, dst: 0 });
    let l0 = b.var_expr(VarRef::LocalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: l0 });
    let img = b.finish().expect("valid image");
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", 10_000, 0).expect("factorial");
    assert_eq!(return_int(&out), 120);
    assert_eq!(exec.stats().max_depth, 6);
}
