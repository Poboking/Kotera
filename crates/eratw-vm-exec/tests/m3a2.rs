//! WAVE-18 lane k0-exec-m3a2 定向单测：
//! ① 250 opcode 覆盖台账（表驱动，不手抄）；
//! ② R10 脚本错误 / 中断（Abort）/ 预算让出 状态机对拍（Kotlin 锚见各用例注释）；
//! ③ 控制流 BREAK / CONTINUE（skia `Instraction.Child.cs:3548-3626` 锚）。
#![forbid(unsafe_code)]

use std::sync::atomic::Ordering;

use eratw_vm_exec::{
    ledger, ledger_summary, ledger_tsv, CallError, Coverage, ExecConfig, ExtendedYield,
    FlatImage, FuncMeta, KernelExec, PrintKind, ProgramBuilder, Site, StepOutcome, VarRef,
    YieldKind, EXPR_ADD, EXPR_DIV, EXPR_LT, EXPR_MUL, NO_EXPR, OP_ASSIGN, OP_BREAK, OP_CONTINUE,
    OP_FOR, OP_NEXT, OP_NOP, OP_RETURN, OP_WAIT_TIME, OP_WHILE, OP_WEND,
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

fn err_kind(e: &CallError) -> Option<ExecErrorKind> {
    match e.erb() {
        Some(ErbError::Exec { kind, .. }) => Some(*kind),
        _ => None,
    }
}

fn chunk_text(c: &eratw_vm_exec::ConsoleChunk) -> String {
    String::from_utf16(c.text.units()).expect("utf16 chunk")
}

// ---------- 1. 250 opcode 覆盖台账 ----------

#[test]
fn m3a2_ledger_is_table_driven_and_sums_to_250() {
    let rows = ledger();
    assert_eq!(rows.len(), 250, "台账必须逐行覆盖 OPCODES 250 槽");
    for (i, r) in rows.iter().enumerate() {
        let t = eratw_vm_tables::opcode(i as u16).expect("table row");
        assert_eq!(r.id, t.id, "row {i} id 必须来自表");
        assert_eq!(r.name, t.name, "row {i} name 必须来自表，不手抄");
        assert_eq!(r.class, t.class, "row {i} class 必须来自表");
    }
    let s = ledger_summary();
    assert_eq!(s.total, 250);
    assert_eq!(
        s.total,
        s.implemented + s.partial + s.pending + s.compile_only,
        "四档计数和必须等于总行数"
    );
    let by_name = |n: &str| {
        rows.iter()
            .find(|r| r.name == n)
            .unwrap_or_else(|| panic!("missing {n}"))
    };
    assert_eq!(by_name("BREAK").coverage, Coverage::Implemented);
    assert_eq!(by_name("CONTINUE").coverage, Coverage::Implemented);
    assert_eq!(by_name("PRINT").coverage, Coverage::Partial);
    assert_eq!(by_name("CALLSHARP").coverage, Coverage::Pending);
    // 非语句槽（Internal/Stack/Extension）是 compile_only，不计入语句缺口
    assert_eq!(by_name("_NOP").coverage, Coverage::CompileOnly);
    let tsv = ledger_tsv();
    assert_eq!(tsv.lines().count(), 251, "表头 + 250 行");
    assert!(tsv.starts_with("id\tname\tclass\tcoverage\tcarrier\n"));
    eprintln!(
        "ledger summary: total={} implemented={} partial={} pending={} compile_only={}",
        s.total, s.implemented, s.partial, s.pending, s.compile_only
    );
}

// ---------- 2. BREAK / CONTINUE ----------

#[test]
fn m3a2_break_in_for_pops_loop_and_advances_counter_once() {
    // skia Instraction.Child.cs:3548-3571：BREAK 对 FOR 的 LoopCounter 先 ChangeValue(loopStep) 一次再跳出口。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let rec = b.add_for_rec(Some(VarRef::GlobalInt(0)), zero, three, NO_EXPR);
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(OP_FOR, Site::ForInit { rec }); // 0
    b.add_stmt(OP_BREAK, Site::Break { target: 4 }); // 1
    b.add_stmt(
        OP_ASSIGN,
        Site::Assign {
            dst: VarRef::GlobalInt(1),
            expr: one,
        },
    ); // 2 被 BREAK 跳过
    b.add_stmt(OP_NEXT, Site::Next { rec }); // 3 尾行（出口 = 4）
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 4
    b.set_for_bounds(rec, 1, 3).unwrap();
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(
        return_int(&out),
        1,
        "BREAK 出门前 FOR 计数器推进一步：start(0)+step(1)=1"
    );
    // 循环已弹出、状态无残留：新调用再跑一遍结果一致
    let again = exec.call_function("MAIN", 100, 0).unwrap();
    assert_eq!(return_int(&again), 1);
}

#[test]
fn m3a2_break_in_while_does_not_pop_outer_for_loop() {
    // WHILE 内 BREAK：无 LoopCounter，只跳 WHILE 出口；外层 FOR 的 LoopState 必须保留并继续迭代。
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let rec = b.add_for_rec(Some(VarRef::GlobalInt(0)), zero, three, NO_EXPR);
    b.add_func(meta("MAIN", 0, 6));
    b.add_stmt(OP_FOR, Site::ForInit { rec }); // 0
    b.add_stmt(
        OP_WHILE,
        Site::WhileCheck {
            expr: one,
            target: 4,
        },
    ); // 1
    b.add_stmt(OP_BREAK, Site::Break { target: 4 }); // 2 退出 WHILE
    b.add_stmt(OP_WEND, Site::WhileEnd { expr: one, body: 2 }); // 3
    b.add_stmt(OP_NEXT, Site::Next { rec }); // 4
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 5
    b.set_for_bounds(rec, 1, 4).unwrap();
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 1000, 0).unwrap();
    assert_eq!(
        return_int(&out),
        3,
        "三层 FOR 循环每轮 WHILE 内 BREAK 只退出 WHILE；FOR 跑完 start+3*step=3"
    );
}

#[test]
fn m3a2_continue_in_for_runs_tail_advance_every_iteration() {
    // skia Instraction.Child.cs:3590-3605：CONTINUE(FOR/REPEAT) 等价于尾行 Advance + 判续。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let rec = b.add_for_rec(Some(VarRef::GlobalInt(0)), zero, three, NO_EXPR);
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(OP_FOR, Site::ForInit { rec }); // 0
    b.add_stmt(OP_CONTINUE, Site::Continue { target: 3 }); // 1 → 尾行
    b.add_stmt(
        OP_ASSIGN,
        Site::Assign {
            dst: VarRef::GlobalInt(1),
            expr: one,
        },
    ); // 2 每轮跳过
    b.add_stmt(OP_NEXT, Site::Next { rec }); // 3
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 4
    b.set_for_bounds(rec, 1, 3).unwrap();
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 1000, 0).unwrap();
    assert_eq!(
        return_int(&out),
        3,
        "CONTINUE 3 轮后循环变量=0+3*1=3（若 target 落错则死循环或次数不对）"
    );
}

#[test]
fn m3a2_continue_in_while_rechecks_condition_and_skips_body_tail() {
    // CONTINUE(WHILE) → WhileCheck 头行重估：g1<2 为真进体，为假跳出口；体尾赋值永不执行。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let one = b.int_const(1);
    let two = b.int_const(2);
    let ten = b.int_const(10);
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let cond = b.binary(EXPR_LT, g1, two);
    let inc = b.binary(EXPR_ADD, g1, one);
    let scaled = b.binary(EXPR_MUL, g1, ten);
    let total = b.binary(EXPR_ADD, scaled, g0);
    b.add_func(meta("MAIN", 0, 6));
    b.add_stmt(
        OP_WHILE,
        Site::WhileCheck {
            expr: cond,
            target: 5,
        },
    ); // 0
    b.add_stmt(
        OP_ASSIGN,
        Site::Assign {
            dst: VarRef::GlobalInt(1),
            expr: inc,
        },
    ); // 1 g1 += 1
    b.add_stmt(OP_CONTINUE, Site::Continue { target: 0 }); // 2 → 重估条件
    b.add_stmt(
        OP_ASSIGN,
        Site::Assign {
            dst: VarRef::GlobalInt(0),
            expr: one,
        },
    ); // 3 跳过
    b.add_stmt(OP_WEND, Site::WhileEnd { expr: cond, body: 1 }); // 4
    b.add_stmt(OP_RETURN, Site::Return { expr: total }); // 5 → g1*10+g0 = 20
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 1000, 0).unwrap();
    assert_eq!(
        return_int(&out),
        20,
        "两轮循环 g1=2；g0 被 CONTINUE 跳过保持 0 ⇒ 2*10+0=20（若 21 则体尾被执行）"
    );
}

#[test]
fn m3a2_continue_into_while_end_target_is_equivalent() {
    // adapter 允许把 WHILE 的 CONTINUE.target 指到 WhileEnd 行：两者净效果一致。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let one = b.int_const(1);
    let two = b.int_const(2);
    let g1 = b.var_expr(VarRef::GlobalInt(1));
    let cond = b.binary(EXPR_LT, g1, two);
    let inc = b.binary(EXPR_ADD, g1, one);
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(
        OP_WHILE,
        Site::WhileCheck {
            expr: cond,
            target: 4,
        },
    ); // 0
    b.add_stmt(
        OP_ASSIGN,
        Site::Assign {
            dst: VarRef::GlobalInt(1),
            expr: inc,
        },
    ); // 1
    b.add_stmt(OP_CONTINUE, Site::Continue { target: 3 }); // 2 → WhileEnd
    b.add_stmt(OP_WEND, Site::WhileEnd { expr: cond, body: 1 }); // 3
    b.add_stmt(OP_RETURN, Site::Return { expr: g1 }); // 4
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());
    let out = exec.call_function("MAIN", 1000, 0).unwrap();
    assert_eq!(return_int(&out), 2);
}

// ---------- 3. R10：错误 / 中断 / 预算 状态机 ----------

#[test]
fn m3a2_r10_script_error_prints_table_text_once_and_latches_failed() {
    // R10 锚：Kotlin code/Errors.kt CodeEE + UiFault.kt isRecoverableScriptError + GameHost.kt scriptErrorTerminal
    // 错误文本来自导出表 error_texts（err/OperatorErrorText.kt DIVIDE_BY_ZERO_TEXT）。
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let f1 = b.float_const(1.0);
    let f0 = b.float_const(0.0);
    let q = b.binary(EXPR_DIV, f1, f0);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(
        OP_ASSIGN,
        Site::Assign {
            dst: VarRef::GlobalInt(0),
            expr: q,
        },
    );
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let mut exec = KernelExec::new(b.finish().unwrap(), ExecConfig::default());

    let e = exec.call_function("MAIN", 10, 0).unwrap_err();
    assert_eq!(err_kind(&e), Some(ExecErrorKind::DivisionByZero));
    assert!(!exec.is_poisoned(), "脚本错误不是 OOM poison，会话保留");

    // 错误文本取自导出表（zhs），并作为控制台一条 Text + Newline 落下
    let zhs = eratw_vm_tables::error_text("DivideByZero")
        .expect("table row")
        .zhs;
    let d = exec.console_delta(0);
    assert_eq!(d.chunks.len(), 2, "错误行 = Text + Newline 两条片段：{:?}", d.chunks);
    assert_eq!(d.chunks[0].kind, PrintKind::Text);
    assert_eq!(chunk_text(&d.chunks[0]), zhs, "错误文本必须来自导出表");
    assert_eq!(d.chunks[1].kind, PrintKind::Newline);
    assert_eq!(d.chunks[0].seq + 1, d.chunks[1].seq);
    let seq_after_error = exec.console_seq();

    // 锁存：后续 step 返回同一错误（kind 一致）、不再写第二条、errors 只计一次；失败后清栈
    assert!(exec.latched_error().is_some());
    assert_eq!(exec.call_depth(), 0, "脚本错误沿调用栈展开：帧清空");
    let e2 = exec.step(10, 0).unwrap_err();
    assert_eq!(err_kind(&e2), Some(ExecErrorKind::DivisionByZero));
    let e3 = exec.step(10, 0).unwrap_err();
    assert_eq!(err_kind(&e3), Some(ExecErrorKind::DivisionByZero));
    assert_eq!(exec.console_seq(), seq_after_error, "锁存错误不重复上屏");
    assert_eq!(exec.console_delta(0).chunks.len(), 2);
    assert_eq!(exec.stats().errors, 1, "errors 只在首次进入 Failed 时 +1");

    // 会话可复用：新 call_function 复位锁存并重跑（同一脚本仍失败）
    let e4 = exec.call_function("MAIN", 10, 0).unwrap_err();
    assert_eq!(err_kind(&e4), Some(ExecErrorKind::DivisionByZero));
    assert_eq!(exec.stats().errors, 2);
    assert_eq!(
        exec.console_delta(0).chunks.len(),
        4,
        "重跑一次再落一条错误行（Text+Newline）"
    );
}

#[test]
fn m3a2_r10_abort_interrupts_time_wait_and_preserves_stack() {
    // R10 锚：契约 §2.4.6「中断：step 返回 Aborted/YieldKind::Aborted；会话不 Poison（调用栈/状态保留）」。
    // 修复点：等待态（TWAIT/WAIT）下 abort 标志必须优先于 AwaitingTime/AwaitingInput 早退。
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let ms = b.int_const(1000);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_WAIT_TIME, Site::WaitTime { expr: ms }); // 0
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR }); // 1
    let img: FlatImage = b.clone().finish().unwrap();
    let mut exec = KernelExec::new(img, ExecConfig::default());
    exec.begin_call("MAIN", &[], 100).unwrap();
    match exec.step_ext(10, 100).unwrap() {
        ExtendedYield::AwaitingTime {
            executed,
            until_ms,
        } => {
            assert_eq!(executed, 1);
            assert_eq!(until_ms, 1100);
        }
        other => panic!("expected AwaitingTime, got {other:?}"),
    }
    assert_eq!(exec.call_depth(), 1);

    exec.abort_flag().store(true, Ordering::Relaxed);
    let out = exec.step_ext(10, 200).unwrap();
    match out {
        ExtendedYield::Yield(o) => {
            assert_eq!(o.kind, YieldKind::Aborted, "等待中的 abort 必须立刻生效");
            assert_eq!(o.executed, 0);
        }
        other => panic!("abort during TWAIT must yield Aborted, got {other:?}"),
    }
    assert_eq!(exec.call_depth(), 1, "abort 保留调用栈（会话不 Poison）");
    assert_eq!(exec.stats().aborts, 1);
    assert!(!exec.is_poisoned());

    // 幂等：Aborted 终态再次 step/resume 返回 Aborted{0}、aborts 不再累加
    let again = exec.step_ext(10, 300).unwrap();
    match again {
        ExtendedYield::Yield(o) => {
            assert_eq!(o.kind, YieldKind::Aborted);
            assert_eq!(o.executed, 0);
        }
        other => panic!("expected Aborted, got {other:?}"),
    }
    let resumed = exec.resume(10, 1200).unwrap();
    match resumed {
        ExtendedYield::Yield(o) => assert_eq!(o.kind, YieldKind::Aborted),
        other => panic!("expected Aborted, got {other:?}"),
    }
    assert_eq!(exec.stats().aborts, 1);
    assert_eq!(exec.call_depth(), 1, "终态不释放栈");

    // resume 路径同口径：等待未到期 + abort 置位 → Aborted（不被 AwaitingTime 吞）
    let img2 = b.clone().finish().unwrap();
    let mut exec2 = KernelExec::new(img2, ExecConfig::default());
    exec2.begin_call("MAIN", &[], 100).unwrap();
    assert!(matches!(
        exec2.step_ext(10, 100).unwrap(),
        ExtendedYield::AwaitingTime { .. }
    ));
    exec2.abort_flag().store(true, Ordering::Relaxed);
    match exec2.resume(10, 150).unwrap() {
        ExtendedYield::Yield(o) => {
            assert_eq!(o.kind, YieldKind::Aborted);
            assert_eq!(o.executed, 0);
        }
        other => panic!("abort during TWAIT resume must yield Aborted, got {other:?}"),
    }
    assert_eq!(exec2.call_depth(), 1);
    assert_eq!(exec2.stats().aborts, 1);
}

#[test]
fn m3a2_r10_abort_preserves_loops_and_budget_continue_unaffected() {
    // 预算让出（BudgetExhausted）续跑不受 abort 检查影响；abort 在 FOR 循环体内保留 loops 与循环变量。
    let mut b = ProgramBuilder::new();
    b.globals(2, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let three = b.int_const(3);
    let rec = b.add_for_rec(Some(VarRef::GlobalInt(0)), zero, three, NO_EXPR);
    b.add_func(meta("MAIN", 0, 5));
    b.add_stmt(OP_FOR, Site::ForInit { rec }); // 0
    b.add_stmt(
        OP_ASSIGN,
        Site::Assign {
            dst: VarRef::GlobalInt(1),
            expr: one,
        },
    ); // 1
    b.add_stmt(OP_NEXT, Site::Next { rec }); // 2
    b.add_stmt(OP_NOP, Site::None); // 3
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 }); // 4
    b.set_for_bounds(rec, 1, 2).unwrap();
    let img = b.clone().finish().unwrap();

    // 预算：每次 1 条，轮次间执行多条 BudgetExhausted 后正常 Returned 3
    let mut exec = KernelExec::new(img, ExecConfig::default());
    exec.begin_call("MAIN", &[], 0).unwrap();
    let mut yields = 0u64;
    let out = loop {
        match exec.step(1, 0).unwrap() {
            o @ StepOutcome {
                kind: YieldKind::BudgetExhausted { .. },
                ..
            } => {
                yields += 1;
                if yields > 100 {
                    panic!("budget loop runaway: {o:?}");
                }
            }
            o => break o,
        }
    };
    assert_eq!(return_int(&out), 3);
    assert!(yields > 1, "应经历多次 BudgetExhausted 续跑");
    assert!(!exec.is_poisoned());

    // abort 中段：run 到 tx 条后置位 → Aborted 且循环栈保留；随后可 begin_call 复位重跑
    let img2 = b.clone().finish().unwrap();
    let mut exec2 = KernelExec::new(img2, ExecConfig::default());
    exec2.begin_call("MAIN", &[], 0).unwrap();
    let out1 = exec2.step(2, 0).unwrap();
    assert!(matches!(out1.kind, YieldKind::BudgetExhausted { .. }));
    assert_eq!(exec2.call_depth(), 1);
    exec2.abort_flag().store(true, Ordering::Relaxed);
    let out2 = exec2.step(10, 0).unwrap();
    assert_eq!(out2.kind, YieldKind::Aborted);
    assert_eq!(out2.executed, 0);
    assert_eq!(exec2.call_depth(), 1);
    assert_eq!(exec2.stats().aborts, 1);
    // 复位重跑（abort 标志清掉）应得到完整结果 3
    exec2.abort_flag().store(false, Ordering::Relaxed);
    exec2.begin_call("MAIN", &[], 0).unwrap();
    let fin = exec2.step(100, 0).unwrap();
    assert_eq!(return_int(&fin), 3);
}
