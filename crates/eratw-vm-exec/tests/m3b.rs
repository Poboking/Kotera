//! WAVE-18 lane k0-exec-m3b 定向单测：
//! ① 数据表：DATA / DATAFORM / DATALIST / ENDLIST / STRDATA / RESETDATA；
//! ② 控制流：DO / LOOP / RESTART / GOTO；
//! ③ 新站点 IPC 编解码与校验、250 行台账更新。
//! 语义锚：skia 4.981 `Instraction.Child.cs` / `Process.ScriptProc.cs` / `ErbLoader.cs` /
//! `VariableEvaluator.cs`；Kotlin `ErbProgramCompiler.kt` / `StatementExecutor.kt` / `VariableStore.kt`。
#![forbid(unsafe_code)]

use eratw_vm_exec::{
    ledger, ledger_summary, CallError, Coverage, ExecConfig, FlatImage, FlatStmtSource, FuncMeta,
    KernelExec, PrintKind, ProgramBuilder, Site, StepOutcome, VarRef, YieldKind, EXPR_ADD,
    EXPR_DIV, EXPR_EQ, EXPR_LT, EXPR_MUL, NO_EXPR, OP_ASSIGN, OP_BRANCH, OP_BREAK, OP_CONTINUE,
    OP_DATA, OP_DATALIST, OP_DO, OP_FOR, OP_GOTO, OP_LOOP, OP_NEXT, OP_NOP, OP_PRINT, OP_RESETDATA,
    OP_RESTART, OP_RETURN, OP_STRDATA,
};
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

fn return_int(out: &StepOutcome) -> i64 {
    match out.kind {
        YieldKind::Returned {
            has_value: true,
            int,
            ..
        } => int,
        ref k => panic!("expected Returned int, got {k:?}"),
    }
}

fn err_kind(e: &CallError) -> Option<ExecErrorKind> {
    match e.erb() {
        Some(ErbError::Exec { kind, .. }) => Some(*kind),
        _ => None,
    }
}

/// 读出控制台全部文本（换行片段折成 '\n'）。
fn printed(exec: &mut KernelExec<FlatImage>) -> String {
    printed_since(exec, 0)
}

/// 读出 `seq >= since` 的控制台文本（多次运行之间用 `console_seq` 截断）。
fn printed_since(exec: &mut KernelExec<FlatImage>, since: u64) -> String {
    let d = exec.console_delta(since);
    let mut out = String::new();
    for c in &d.chunks {
        match c.kind {
            PrintKind::Text => out.push_str(&String::from_utf16(c.text.units()).expect("utf16 chunk")),
            PrintKind::Newline => out.push('\n'),
        }
    }
    out
}

/// 追加一条 `PRINT "{v}"`（打印 GlobalStr(0)）供字符串断言用。
fn append_print_global_str0(b: &mut ProgramBuilder) -> u32 {
    let v = b.var_expr(VarRef::GlobalStr(0));
    let form = b.template_form("{v}", &[v]);
    b.add_stmt(OP_PRINT, Site::Print { form, newline: false })
}

// ---------- 1. 台账 ----------

#[test]
fn m3b_ledger_rows_reflect_m3b_coverage() {
    let rows = ledger();
    let by_name = |n: &str| {
        rows.iter()
            .find(|r| r.name == n)
            .unwrap_or_else(|| panic!("missing {n}"))
    };
    assert_eq!(by_name("LOOP").coverage, Coverage::Implemented);
    assert_eq!(by_name("RESTART").coverage, Coverage::Implemented);
    assert_eq!(by_name("DATA").coverage, Coverage::Implemented);
    assert_eq!(by_name("DATALIST").coverage, Coverage::Implemented);
    assert_eq!(by_name("STRDATA").coverage, Coverage::Implemented);
    assert_eq!(by_name("GOTO").coverage, Coverage::Partial, "GOTOFORM/TRY* 别名缺");
    assert_eq!(by_name("RESETDATA").coverage, Coverage::Partial, "样式/EM 池/角色表缺");
    assert!(by_name("ENDIF").carrier.contains("DO"), "DO 站点登记在 ENDIF 行（variant 2）");
    assert!(by_name("CONTINUE").carrier.contains("Loop"));
    let s = ledger_summary();
    assert_eq!(s.total, 250);
    assert_eq!(s.total, s.implemented + s.partial + s.pending + s.compile_only);
    eprintln!(
        "m3b ledger summary: total={} implemented={} partial={} pending={} compile_only={}",
        s.total, s.implemented, s.partial, s.pending, s.compile_only
    );
}

// ---------- 2. DO / LOOP ----------

#[test]
fn m3b_do_loop_repeats_body_until_condition_false() {
    // DO=ENDIF 别名无行为（FunctionIdentifier.cs:258；ErbProgramCompiler.kt:1294-1296），
    // LOOP 条件真回 body、假落出（Instraction.Child.cs:3679-3684）。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let inc = b.binary(EXPR_ADD, g0, one);
    let sum = b.binary(EXPR_ADD, g1, g0);
    let cond = b.binary(EXPR_LT, g0, three);
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(OP_DO, Site::Do); // 0 循环头
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: inc }); // 1 g0 += 1
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: sum }); // 2 g1 += g0
    b.add_stmt(OP_LOOP, Site::Loop { expr: cond, body: 1 }); // 3 g0<3 回 1
    b.add_stmt(OP_RETURN, Site::Return { expr: g1 }); // 4 → 1+2+3=6
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(return_int(&out), 6, "do-while 三轮累加 1+2+3");
}

#[test]
fn m3b_loop_without_expr_is_unconditional_backjump() {
    // 无参 LOOP = 恒真回跳（Kotlin LoopStmt.condition==null → backJump，ErbProgramCompiler.kt:1900-1902）。
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let inc = b.binary(EXPR_ADD, g0, one);
    let cond = b.binary(EXPR_LT, g0, three);
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(OP_DO, Site::Do); // 0
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: inc }); // 1
    b.add_stmt(OP_BRANCH, Site::Branch { expr: cond, target: 4 }); // 2 g0>=3 跳 4
    b.add_stmt(OP_LOOP, Site::Loop { expr: NO_EXPR, body: 1 }); // 3 恒真回 1
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 4 → 3
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(return_int(&out), 3, "无参 LOOP 恒真回跳，由体内 BREAK 语义的 BRANCH 跳出");
}

#[test]
fn m3b_do_loop_continue_rechecks_loop_and_preserves_outer_for() {
    // CONTINUE 落 LOOP 行 → 重估条件（Instraction.Child.cs:3612-3624 的净效果等价）；
    // DO/LOOP 不占 LoopState，外层 FOR 状态必须保留到 NEXT。
    let mut b = ProgramBuilder::new();
    b.globals(3, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let two = b.int_const(2);
    let three = b.int_const(3);
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let g2 = b.var_expr(VarRef::GlobalInt(2));
    let inc1 = b.binary(EXPR_ADD, g1, one);
    let inc2 = b.binary(EXPR_ADD, g2, one);
    let cond = b.binary(EXPR_LT, g1, two);
    let dead = b.int_const(100);
    let rec = b.add_for_rec(Some(VarRef::GlobalInt(0)), zero, three, NO_EXPR);
    b.add_func(meta("MAIN", 0, 10));
    b.add_stmt(OP_FOR, Site::ForInit { rec }); // 0 body=1 next=8
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: zero }); // 1 g1=0
    b.add_stmt(OP_DO, Site::Do); // 2
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: inc1 }); // 3 g1+=1
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(2), expr: inc2 }); // 4 g2+=1
    b.add_stmt(OP_CONTINUE, Site::Continue { target: 7 }); // 5 → LOOP 行
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(2), expr: dead }); // 6 不可达
    b.add_stmt(OP_LOOP, Site::Loop { expr: cond, body: 3 }); // 7 g1<2 回 3
    b.add_stmt(OP_NEXT, Site::Next { rec }); // 8
    b.add_stmt(OP_RETURN, Site::Return { expr: g2 }); // 9 → 3 轮 × 2 = 6
    b.set_for_bounds(rec, 1, 8).unwrap();
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 1000, 0).unwrap();
    assert_eq!(return_int(&out), 6, "3 轮 FOR × 每轮 DO 体 2 次 = 6（CONTINUE 后重估 g1<2）");
}

#[test]
fn m3b_do_loop_break_jumps_past_loop_without_touching_outer_for() {
    // BREAK 对 DO（无计数器）直接跳出（Instraction.Child.cs:3562）；外层 FOR 状态保留。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let inc = b.binary(EXPR_ADD, g1, one);
    let never = b.binary(EXPR_LT, zero, zero);
    let rec = b.add_for_rec(Some(VarRef::GlobalInt(0)), zero, three, NO_EXPR);
    b.add_func(meta("MAIN", 0, 7));
    b.add_stmt(OP_FOR, Site::ForInit { rec }); // 0 body=1 next=5
    b.add_stmt(OP_DO, Site::Do); // 1
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: inc }); // 2 g1+=1
    b.add_stmt(OP_BREAK, Site::Break { target: 5 }); // 3 跳出 DO/LOOP → 5
    b.add_stmt(OP_LOOP, Site::Loop { expr: never, body: 2 }); // 4
    b.add_stmt(OP_NEXT, Site::Next { rec }); // 5
    b.add_stmt(OP_RETURN, Site::Return { expr: g1 }); // 6 → 3
    b.set_for_bounds(rec, 1, 5).unwrap();
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 1000, 0).unwrap();
    assert_eq!(return_int(&out), 3, "每轮 FOR 内 BREAK 出口一次，FOR 跑满 3 轮");
}

// ---------- 3. RESTART ----------

#[test]
fn m3b_restart_jumps_to_function_entry_same_frame_preserving_locals() {
    // RESTART = state.JumpTo(func.ParentLabelLine)（Instraction.Child.cs:3542-3545）；同帧、局部保留。
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let seven = b.int_const(7);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let is_zero = b.binary(EXPR_EQ, g0, zero);
    let l0 = b.var_expr(VarRef::LocalInt(0));
    let total = b.binary(EXPR_ADD, l0, g0);
    let mut m = meta("MAIN", 0, 6);
    m.local_int = 1;
    b.add_func(m);
    b.add_stmt(OP_BRANCH, Site::Branch { expr: is_zero, target: 2 }); // 0 g0!=0 → 跳 2
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::LocalInt(0), expr: seven }); // 1 L0=7（仅首轮）
    b.add_stmt(OP_BRANCH, Site::Branch { expr: is_zero, target: 5 }); // 2 g0==0 落 3；否则跳 5
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: one }); // 3 g0=1
    b.add_stmt(OP_RESTART, Site::Restart); // 4 回入口 0（同帧）
    b.add_stmt(OP_RETURN, Site::Return { expr: total }); // 5 → L0(7)+g0(1)=8
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(return_int(&out), 8, "RESTART 同帧回入口：局部 L0=7 保留 + g0=1");
    assert_eq!(exec.stats().calls, 1, "RESTART 不新建帧/不新计调用");
}

#[test]
fn m3b_restart_truncates_inner_loop_state() {
    // RESTART 离开 FOR 体后本帧循环栈截回 frame.loop_base：随后裸 NEXT 必须报 next without loop。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let is_zero = b.binary(EXPR_EQ, g0, zero);
    let rec = b.add_for_rec(Some(VarRef::GlobalInt(1)), zero, three, NO_EXPR);
    b.add_func(meta("MAIN", 0, 7));
    b.add_stmt(OP_BRANCH, Site::Branch { expr: is_zero, target: 5 }); // 0 首轮落 1；重入后跳 5
    b.add_stmt(OP_FOR, Site::ForInit { rec }); // 1 body=2 next=4
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: one }); // 2
    b.add_stmt(OP_RESTART, Site::Restart); // 3 在 FOR 体内重启
    b.add_stmt(OP_NEXT, Site::Next { rec }); // 4
    b.add_stmt(OP_NEXT, Site::Next { rec }); // 5 重启后无活动循环 → SiteMismatch
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 6
    b.set_for_bounds(rec, 2, 4).unwrap();
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let e = exec.call_function("MAIN", 100, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::SiteMismatch), "循环栈已截断：{e:?}");
}

// ---------- 4. GOTO ----------

#[test]
fn m3b_goto_forward_skips_dead_statements() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let dead = b.int_const(111);
    b.add_func(meta("MAIN", 0, 4));
    b.add_stmt(OP_GOTO, Site::Goto { target: 3 }); // 0
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: dead }); // 1 跳过
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 2
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 3 → 0
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(return_int(&out), 0);
    assert_eq!(exec.stats().statements, 2, "GOTO + RETURN 两条");
}

#[test]
fn m3b_goto_backward_forms_loop() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let inc = b.binary(EXPR_ADD, g0, one);
    let cond = b.binary(EXPR_LT, g0, three);
    b.add_func(meta("MAIN", 0, 4));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: inc }); // 0
    b.add_stmt(OP_BRANCH, Site::Branch { expr: cond, target: 3 }); // 1 假→3
    b.add_stmt(OP_GOTO, Site::Goto { target: 0 }); // 2 回跳
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 3 → 3
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(return_int(&out), 3, "后向 GOTO 合法（无回跳限制；Kotlin emitGoto 同）");
}

#[test]
fn m3b_goto_outside_current_function_is_rejected() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let zero = b.int_const(0);
    b.add_func(meta("MAIN", 0, 3));
    b.add_func(meta("OTHER", 3, 5));
    b.add_stmt(OP_GOTO, Site::Goto { target: 3 }); // 0 目标在 OTHER 内
    b.add_stmt(OP_NOP, Site::None); // 1
    b.add_stmt(OP_RETURN, Site::Return { expr: zero }); // 2
    b.add_stmt(OP_RETURN, Site::Return { expr: zero }); // 3
    b.add_stmt(OP_NOP, Site::None); // 4
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let e = exec.call_function("MAIN", 100, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::InvalidOperand), "跨函数 GOTO 拒绝：{e:?}");
}

// ---------- 5. DATA / DATAFORM / DATALIST / ENDLIST / STRDATA ----------

#[test]
fn m3b_data_and_strdata_select_random_groups() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 1);
    let a = b.str_const("A");
    let c = b.str_const("B");
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(OP_DATA, Site::Data { expr: a }); // 0
    b.add_stmt(OP_DATA, Site::Data { expr: c }); // 1
    b.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 2
    append_print_global_str0(&mut b); // 3
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 4
    let img = b.finish().unwrap();
    let mut exec = KernelExec::new(img.clone(), ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).unwrap();
    assert!(matches!(out.kind, YieldKind::Returned { .. }));
    let s = printed(&mut exec);
    assert!(s == "A" || s == "B", "STRDATA 取组结果必须在表内：{s:?}");

    // 同种子可复现（确定性 SFMT，不用墙钟）。
    exec.reseed_rng(7);
    let seq1 = exec.console_seq();
    let _ = exec.call_function("MAIN", 100, 0).unwrap();
    let s1 = printed_since(&mut exec, seq1);
    exec.reseed_rng(7);
    let seq2 = exec.console_seq();
    let _ = exec.call_function("MAIN", 100, 0).unwrap();
    let s2 = printed_since(&mut exec, seq2);
    assert_eq!(s1, s2, "同种子选组可复现");
}

#[test]
fn m3b_datalist_groups_multiline_and_dataform_expands() {
    // DATALIST..ENDLIST 成一组多行；组内行间 '\n'（Process.ScriptProc.cs:855-857）；
    // DATAFORM 展开模板（FunctionIdentifier.cs:318）。
    let mut b = ProgramBuilder::new();
    b.globals(0, 1);
    let seven = b.int_const(7);
    let line1 = b.str_const("line1");
    let form = b.template_form("F{n}", &[seven]);
    b.add_func(meta("MAIN", 0, 7));
    b.add_stmt(OP_DATALIST, Site::DataList); // 0
    b.add_stmt(OP_DATA, Site::Data { expr: line1 }); // 1
    b.add_stmt(OP_DATA, Site::DataForm { form }); // 2
    b.add_stmt(OP_DATALIST, Site::EndList); // 3
    b.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 4
    append_print_global_str0(&mut b); // 5
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 6
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let _ = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(printed(&mut exec), "line1\nF7");
}

#[test]
fn m3b_data_expr_is_evaluated_at_consume_time_not_insert_time() {
    // C# 在消费循环里才 Term.GetStrValue（Process.ScriptProc.cs:855）：DATA 行登记句柄，
    // 中途改源变量后再 STRDATA，应读到改后的值。
    let mut b = ProgramBuilder::new();
    b.globals(0, 2);
    let first = b.str_const("first");
    let second = b.str_const("second");
    let src = b.var_expr(VarRef::GlobalStr(1));
    b.add_func(meta("MAIN", 0, 6));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(1), expr: first }); // 0
    b.add_stmt(OP_DATA, Site::Data { expr: src }); // 1 登记句柄（不求值）
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(1), expr: second }); // 2
    b.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 3 此刻才求值
    append_print_global_str0(&mut b); // 4
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 5
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let _ = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(printed(&mut exec), "second", "DATA 延迟求值：读消费时刻的源变量");
}

#[test]
fn m3b_strdata_empty_table_leaves_dst_unchanged_and_empty_group_writes_empty() {
    // 空表：不写变量（Process.ScriptProc.cs:840-844 dataList.Count == 0 → 仅跳转）。
    let mut b = ProgramBuilder::new();
    b.globals(0, 1);
    let keep = b.str_const("keep");
    b.add_func(meta("MAIN", 0, 4));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(0), expr: keep }); // 0
    b.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 1 空表 → no-op
    append_print_global_str0(&mut b); // 2
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 3
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let _ = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(printed(&mut exec), "keep");

    // 空组（DATALIST 紧接 ENDLIST）：C# 只告警仍加入空表 → 选中写出空串（ErbLoader.cs:1453-1464）。
    let mut b2 = ProgramBuilder::new();
    b2.globals(0, 1);
    let old = b2.str_const("old");
    b2.add_func(meta("MAIN", 0, 6));
    b2.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(0), expr: old }); // 0
    b2.add_stmt(OP_DATALIST, Site::DataList); // 1
    b2.add_stmt(OP_DATALIST, Site::EndList); // 2
    b2.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 3
    append_print_global_str0(&mut b2); // 4
    b2.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 5
    let mut exec2 = KernelExec::new(b2.finish().unwrap(), ExecConfig::default());
    let _ = exec2.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(printed(&mut exec2), "", "空组写出空串（覆盖旧值）");
}

#[test]
fn m3b_data_type_error_surfaces_only_when_consumed() {
    // DATA 行执行时不做类型校验；STRDATA 求值时非字符串 → InvalidOperand（stats.statements=1 证明 DATA 已执行）。
    let mut b = ProgramBuilder::new();
    b.globals(0, 1);
    let bad = b.int_const(5);
    b.add_func(meta("MAIN", 0, 3));
    b.add_stmt(OP_DATA, Site::Data { expr: bad }); // 0
    b.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 1
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 2
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let e = exec.call_function("MAIN", 100, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::InvalidOperand), "{e:?}");
    assert_eq!(exec.stats().statements, 1, "DATA 已执行成功，错误发生在 STRDATA");
}

#[test]
fn m3b_data_expr_division_by_zero_errors_at_consume_time() {
    // 浮点除零放在 DATA 表达式里：DATA 行不报错，STRDATA 求值时 DivisionByZero。
    let mut b = ProgramBuilder::new();
    b.globals(0, 1);
    let f1 = b.float_const(1.0);
    let f0 = b.float_const(0.0);
    let q = b.binary(EXPR_DIV, f1, f0);
    b.add_func(meta("MAIN", 0, 3));
    b.add_stmt(OP_DATA, Site::Data { expr: q }); // 0
    b.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 1
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 2
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let e = exec.call_function("MAIN", 100, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::DivisionByZero), "{e:?}");
    assert_eq!(exec.stats().statements, 1, "DATA 行本身不求值、不报错");
}

#[test]
fn m3b_datalist_structure_errors() {
    // ENDLIST 无 DATALIST
    let mut b = ProgramBuilder::new();
    b.globals(0, 1);
    let zero = b.int_const(0);
    b.add_func(meta("MAIN", 0, 3));
    b.add_stmt(OP_DATALIST, Site::EndList); // 0
    b.add_stmt(OP_RETURN, Site::Return { expr: zero }); // 1
    b.add_stmt(OP_NOP, Site::None); // 2
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let e = exec.call_function("MAIN", 100, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::SiteMismatch), "endlist without datalist: {e:?}");

    // DATALIST 嵌套（ErbLoader.cs:1086-1090 UnexpectedDatalist）
    let mut b2 = ProgramBuilder::new();
    b2.globals(0, 1);
    b2.add_func(meta("MAIN", 0, 4));
    b2.add_stmt(OP_DATALIST, Site::DataList); // 0
    b2.add_stmt(OP_DATALIST, Site::DataList); // 1 嵌套
    b2.add_stmt(OP_DATALIST, Site::EndList); // 2
    b2.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 3
    let mut exec2 = KernelExec::new(b2.finish().unwrap(), ExecConfig::default());
    let e2 = exec2.call_function("MAIN", 100, 0).unwrap_err();
    assert_eq!(err_kind(&e2), Some(ExecErrorKind::SiteMismatch), "nested datalist: {e2:?}");

    // DATALIST 未闭合就 STRDATA
    let mut b3 = ProgramBuilder::new();
    b3.globals(0, 1);
    b3.add_func(meta("MAIN", 0, 3));
    b3.add_stmt(OP_DATALIST, Site::DataList); // 0
    b3.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 1
    b3.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 2
    let mut exec3 = KernelExec::new(b3.finish().unwrap(), ExecConfig::default());
    let e3 = exec3.call_function("MAIN", 100, 0).unwrap_err();
    assert_eq!(err_kind(&e3), Some(ExecErrorKind::SiteMismatch), "strdata while open: {e3:?}");
}

// ---------- 6. RESETDATA ----------

#[test]
fn m3b_resetdata_clears_table_locals_globals_and_count_but_keeps_args() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 1);
    let nine = b.int_const(9);
    let five = b.int_const(5);
    let gstr = b.str_const("g");
    let lstr = b.str_const("l");
    let data = b.str_const("x");
    let hundred = b.int_const(100);
    let ten = b.int_const(10);
    let arg = b.var_expr(VarRef::ArgInt(0));
    let l0 = b.var_expr(VarRef::LocalInt(0));
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let part0 = b.binary(EXPR_MUL, arg, hundred);
    let part1 = b.binary(EXPR_MUL, l0, ten);
    let sum = b.binary(EXPR_ADD, part0, part1);
    let total = b.binary(EXPR_ADD, sum, g0);
    let mut m = meta("MAIN", 0, 10);
    m.local_int = 1;
    m.local_str = 1;
    m.arg_int = 1;
    m.int_required = 1;
    b.add_func(m);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: nine }); // 0
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(0), expr: gstr }); // 1
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::LocalInt(0), expr: five }); // 2
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::LocalStr(0), expr: lstr }); // 3
    b.add_stmt(OP_DATA, Site::Data { expr: data }); // 4
    b.add_stmt(OP_RESETDATA, Site::ResetData); // 5
    b.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 6 表已清 → 不写
    append_print_global_str0(&mut b); // 7 打印空串
    b.add_stmt(OP_RETURN, Site::Return { expr: total }); // 8 → 42*100 + 0 + 0 = 4200
    b.add_stmt(OP_NOP, Site::None); // 9
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec
        .call_with_args("MAIN", &[Value::Int(42)], 100, 0)
        .expect("resetdata run");
    assert_eq!(return_int(&out), 4200, "ARG 保留 42；local/global 清 0；若未清则 4259");
    assert_eq!(printed(&mut exec), "", "数据表已被 RESETDATA 清空（否则 gs0 会被 STRDATA 写成 x，但全局清空后再被 STRDATA 写成 x 说明表未清）");
}

// ---------- 7. IPC 编解码与校验 ----------

#[test]
fn m3b_new_sites_encode_decode_roundtrip_and_validate() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 2);
    let s = b.str_const("a");
    let i = b.int_const(0);
    let one = b.int_const(1);
    let form = b.literal_form("f");
    let cond = b.binary(EXPR_LT, i, one);
    b.add_func(meta("MAIN", 0, 11));
    b.add_stmt(OP_DO, Site::Do); // 0
    b.add_stmt(OP_LOOP, Site::Loop { expr: cond, body: 0 }); // 1
    b.add_stmt(OP_RESTART, Site::Restart); // 2
    b.add_stmt(OP_GOTO, Site::Goto { target: 4 }); // 3
    b.add_stmt(OP_DATA, Site::Data { expr: s }); // 4
    b.add_stmt(OP_DATA, Site::DataForm { form }); // 5
    b.add_stmt(OP_DATALIST, Site::DataList); // 6
    b.add_stmt(OP_DATALIST, Site::EndList); // 7
    b.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalStr(0) }); // 8
    b.add_stmt(OP_RESETDATA, Site::ResetData); // 9
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 10
    let bytes = b.encode().expect("encode");
    let img = b.finish().unwrap();
    let back = ProgramBuilder::decode(&bytes).expect("decode");
    assert_eq!(back, img, "新站点 16 字节记录编解码往返逐字段相等");
    for pc in 0..img.stmt_count() {
        assert_eq!(back.site(pc), img.site(pc), "site[{pc}]");
        assert_eq!(back.op(pc), img.op(pc), "op[{pc}]");
    }

    // 校验拒绝：目标/句柄越界
    let bad = |build: &dyn Fn(&mut ProgramBuilder), needle: &str| {
        let mut pb = ProgramBuilder::new();
        pb.globals(1, 1);
        build(&mut pb);
        let e = pb.finish().expect_err("must reject");
        assert!(e.contains(needle), "期望错误含 {needle:?}，实得 {e:?}");
    };
    bad(&|pb| {
        pb.add_func(meta("MAIN", 0, 1));
        pb.add_stmt(OP_GOTO, Site::Goto { target: 9 });
    }, "goto target out of range");
    bad(&|pb| {
        pb.add_func(meta("MAIN", 0, 1));
        pb.add_stmt(OP_LOOP, Site::Loop { expr: NO_EXPR, body: 9 });
    }, "loop body out of range");
    bad(&|pb| {
        pb.add_func(meta("MAIN", 0, 1));
        pb.add_stmt(OP_LOOP, Site::Loop { expr: 999, body: 0 });
    }, "loop expr out of range");
    bad(&|pb| {
        pb.add_func(meta("MAIN", 0, 1));
        pb.add_stmt(OP_DATA, Site::Data { expr: 999 });
    }, "data expr out of range");
    bad(&|pb| {
        pb.add_func(meta("MAIN", 0, 1));
        pb.add_stmt(OP_DATA, Site::DataForm { form: 9 });
    }, "dataform form out of range");
    bad(&|pb| {
        pb.add_func(meta("MAIN", 0, 1));
        pb.add_stmt(OP_STRDATA, Site::StrData { dst: VarRef::GlobalInt(0) });
    }, "strdata dst must be a string variable");
}