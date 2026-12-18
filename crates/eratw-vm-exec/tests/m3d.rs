//! M3d 定向单测：表达式位函数调用（`EXPR_FUNC_CALL`）→ 纯内建 `invoke_named` /
//! 镜像内用户函数。语义锚：
//! - 分派优先级：`Builtins.kt:1308-1316`（用户 #FUNCTION > 内建 > 宿主）、
//!   `ProcessRuntime.kt:1393-1402`（callFunctionRef 归一入口）；
//! - 实参求值：`Builtins.kt:1337-1342`（空实参位为 null/None，从左到右求值）、
//!   `Builtins.kt:1370-1389`（checkArity 先于 evalArgs）；
//! - 错误文案：`Builtins.kt:899-914` + `LangText.kt:1109-1122`（CodeEE 个数族）、
//!   `PureMethods.kt:48-49,84-91`（类型/省略位文案）、`Builtins.kt:1387`（未定义函数）。
#![forbid(unsafe_code)]

use eratw_vm_exec::{
    CallError, ExprIdx, ExecConfig, FlatImage, FuncMeta, KernelExec, PrintKind, ProgramBuilder,
    Site, StepOutcome, VarRef, YieldKind, COP_ADD, EXPR_ADD, EXPR_AND, EXPR_DIV, EXPR_EQ,
    NO_EXPR, OP_ADD_ASSIGN, OP_ASSIGN, OP_CALL, OP_PRINTV, OP_RETURN,
};
use eratw_vm_types::{CodeErrorKind, ErbError};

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
        ref k => panic!("expected Returned with int, got {k:?}"),
    }
}

fn run_main(img: FlatImage, budget: u64) -> (KernelExec<FlatImage>, StepOutcome) {
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let out = exec.call_function("MAIN", budget, 0).expect("MAIN run");
    (exec, out)
}

fn eq_global_int(b: &mut ProgramBuilder, idx: u32, want: i64) -> ExprIdx {
    let g = b.var_expr(VarRef::GlobalInt(idx));
    let w = b.int_const(want);
    b.binary(EXPR_EQ, g, w)
}

fn eq_global_str(b: &mut ProgramBuilder, idx: u32, want: &str) -> ExprIdx {
    let g = b.var_expr(VarRef::GlobalStr(idx));
    let w = b.str_const(want);
    b.binary(EXPR_EQ, g, w)
}

fn and_all(b: &mut ProgramBuilder, conds: &[ExprIdx]) -> ExprIdx {
    let mut it = conds.iter().copied();
    let mut acc = it.next().expect("at least one condition");
    for c in it {
        acc = b.binary(EXPR_AND, acc, c);
    }
    acc
}

/// 单表达式赋给 GlobalInt(0) 后 RETURN（2 条语句），供错误路径用例复用。
fn finish_single_assign(mut b: ProgramBuilder, expr: ExprIdx) -> FlatImage {
    b.globals(1, 0);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr });
    let g = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: g });
    b.finish().expect("valid image")
}

fn expect_code_error(img: FlatImage) -> (CodeErrorKind, String) {
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let err = exec.call_function("MAIN", 100, 0).expect_err("must fail");
    match err.erb() {
        Some(ErbError::Code { kind, message, .. }) => (*kind, message.to_string()),
        other => panic!("expected ErbError::Code, got {other:?}"),
    }
}

// ---------- 1. 数学/分组纯内建：int 与 real 返回值 ----------

#[test]
fn m3d_math_builtins_call_expr_returns_values() {
    let mut b = ProgramBuilder::new();
    b.globals(6, 0);

    let max_call = {
        let a = b.int_const(3);
        let c = b.int_const(9);
        let d = b.int_const(5);
        b.add_func_call("MAX", &[a, c, d])
    };
    // 名字解析大小写不敏感（Builtins.kt:918-925 registry 用 CASE_INSENSITIVE_ORDER）。
    let min_call = {
        let a = b.int_const(7);
        let c = b.int_const(2);
        b.add_func_call("min", &[a, c])
    };
    let abs_call = {
        let a = b.int_const(-42);
        b.add_func_call("ABS", &[a])
    };
    let power_int = {
        let a = b.int_const(2);
        let c = b.int_const(10);
        b.add_func_call("POWER", &[a, c])
    };
    let round_int = {
        let a = b.int_const(3);
        b.add_func_call("ROUND", &[a])
    };
    let power_real = {
        let a = b.float_const(2.0);
        let c = b.float_const(3.0);
        b.add_func_call("POWER", &[a, c])
    };
    let toint_power = b.add_func_call("TOINT", &[power_real]);
    // ROUND(FloatV) 返回 FloatV：用 == 3.0 的可观测布尔验证 Real 返回值通道。
    let round_real_eq = {
        let f = b.float_const(2.5);
        let rounded = b.add_func_call("ROUND", &[f]);
        let want = b.float_const(3.0);
        b.binary(EXPR_EQ, rounded, want)
    };
    let platform_eq = {
        // 零参调用：preg 括号调用路径。
        let p = b.add_func_call("GETPLATFORM", &[]);
        let one = b.int_const(1);
        b.binary(EXPR_EQ, p, one)
    };

    b.add_func(meta("MAIN", 0, 7));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: max_call });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: min_call });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(2), expr: abs_call });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(3), expr: power_int });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(4), expr: round_int });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(5), expr: toint_power });

    let conds = [
        eq_global_int(&mut b, 0, 9),
        eq_global_int(&mut b, 1, 2),
        eq_global_int(&mut b, 2, 42),
        eq_global_int(&mut b, 3, 1024),
        eq_global_int(&mut b, 4, 3),
        eq_global_int(&mut b, 5, 8),
        round_real_eq,
        platform_eq,
    ];
    let all = and_all(&mut b, &conds);
    b.add_stmt(OP_RETURN, Site::Return { expr: all });

    let (_exec, out) = run_main(b.finish().expect("valid image"), 100);
    assert_eq!(return_int(&out), 1);
}

// ---------- 2. 转换族：TOINT / TOFLOAT / ISNUMERIC ----------

#[test]
fn m3d_convert_builtins_call_expr() {
    let mut b = ProgramBuilder::new();
    b.globals(9, 0);

    let toint_123 = {
        let s = b.str_const("123");
        b.add_func_call("TOINT", &[s])
    };
    let toint_129 = {
        let s = b.str_const("12.9");
        b.add_func_call("TOINT", &[s])
    };
    let toint_real = {
        let f = b.float_const(2.9);
        b.add_func_call("TOINT", &[f])
    };
    let toint_via_tofloat = {
        let s = b.str_const("2.9");
        let f = b.add_func_call("TOFLOAT", &[s]);
        b.add_func_call("TOINT", &[f])
    };
    let isnum_yes = {
        let s = b.str_const("123");
        b.add_func_call("ISNUMERIC", &[s])
    };
    let isnum_bad = {
        let s = b.str_const("12a");
        b.add_func_call("ISNUMERIC", &[s])
    };
    let isnum_hex = {
        let s = b.str_const("0x1F");
        b.add_func_call("ISNUMERIC", &[s])
    };
    let isnum_empty = {
        let s = b.str_const("");
        b.add_func_call("ISNUMERIC", &[s])
    };
    let toint_abc = {
        let s = b.str_const("abc");
        b.add_func_call("TOINT", &[s])
    };
    let tofloat_eq = {
        let s = b.str_const("2.5");
        let f = b.add_func_call("TOFLOAT", &[s]);
        let want = b.float_const(2.5);
        b.binary(EXPR_EQ, f, want)
    };

    b.add_func(meta("MAIN", 0, 10));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: toint_123 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: toint_129 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(2), expr: toint_real });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(3), expr: toint_via_tofloat });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(4), expr: isnum_yes });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(5), expr: isnum_bad });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(6), expr: isnum_hex });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(7), expr: isnum_empty });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(8), expr: toint_abc });

    let conds = [
        eq_global_int(&mut b, 0, 123),
        eq_global_int(&mut b, 1, 12),
        eq_global_int(&mut b, 2, 2),
        eq_global_int(&mut b, 3, 2),
        eq_global_int(&mut b, 4, 1),
        eq_global_int(&mut b, 5, 0),
        eq_global_int(&mut b, 6, 1),
        eq_global_int(&mut b, 7, 0),
        eq_global_int(&mut b, 8, 0),
        tofloat_eq,
    ];
    let all = and_all(&mut b, &conds);
    b.add_stmt(OP_RETURN, Site::Return { expr: all });

    let (_exec, out) = run_main(b.finish().expect("valid image"), 100);
    assert_eq!(return_int(&out), 1);
}

// ---------- 3. 字符串族：SUBSTRINGU / STRFINDU / TOSTR / UNICODE（含省略槽位） ----------

#[test]
fn m3d_string_builtins_call_expr_and_omitted_slots() {
    let mut b = ProgramBuilder::new();
    b.globals(3, 7);

    let substr_bcd = {
        let s = b.str_const("abcdef");
        let start = b.int_const(1);
        let len = b.int_const(3);
        b.add_func_call("SUBSTRINGU", &[s, start, len])
    };
    // 省略中间槽位（NO_EXPR → None）：start 取默认 0，len=2 → "ab"。
    let substr_ab = {
        let s = b.str_const("abcdef");
        let len = b.int_const(2);
        b.add_func_call("SUBSTRINGU", &[s, NO_EXPR, len])
    };
    let tostr_neg = {
        let v = b.int_const(-42);
        b.add_func_call("TOSTR", &[v])
    };
    let tostr_hex = {
        let v = b.int_const(255);
        let fmt = b.str_const("X");
        b.add_func_call("TOSTR", &[v, fmt])
    };
    let uni_a = {
        let v = b.int_const(65);
        b.add_func_call("UNICODE", &[v])
    };
    // C0 控制字符（code<31 且非 10/13）：返回空串（纯层无宿主 warning，TODO 已登记）。
    let uni_ctrl = {
        let v = b.int_const(1);
        b.add_func_call("UNICODE", &[v])
    };
    let uni_jp = {
        let v = b.int_const(0x3042);
        b.add_func_call("UNICODE", &[v])
    };
    let find_bc = {
        let s = b.str_const("abcabc");
        let needle = b.str_const("bc");
        b.add_func_call("STRFINDU", &[s, needle])
    };
    let find_bc_from2 = {
        let s = b.str_const("abcabc");
        let needle = b.str_const("bc");
        let start = b.int_const(2);
        b.add_func_call("STRFINDU", &[s, needle, start])
    };
    let find_miss_omitted = {
        let s = b.str_const("abc");
        let needle = b.str_const("z");
        b.add_func_call("STRFINDU", &[s, needle, NO_EXPR])
    };

    b.add_func(meta("MAIN", 0, 11));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(0), expr: substr_bcd });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(1), expr: substr_ab });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(2), expr: tostr_neg });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(3), expr: tostr_hex });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(4), expr: uni_a });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(5), expr: uni_ctrl });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalStr(6), expr: uni_jp });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: find_bc });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(1), expr: find_bc_from2 });
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(2), expr: find_miss_omitted });

    let conds = [
        eq_global_str(&mut b, 0, "bcd"),
        eq_global_str(&mut b, 1, "ab"),
        eq_global_str(&mut b, 2, "-42"),
        eq_global_str(&mut b, 3, "FF"),
        eq_global_str(&mut b, 4, "A"),
        eq_global_str(&mut b, 5, ""),
        eq_global_str(&mut b, 6, "あ"),
        eq_global_int(&mut b, 0, 1),
        eq_global_int(&mut b, 1, 4),
        eq_global_int(&mut b, 2, -1),
    ];
    let all = and_all(&mut b, &conds);
    b.add_stmt(OP_RETURN, Site::Return { expr: all });

    let (_exec, out) = run_main(b.finish().expect("valid image"), 100);
    assert_eq!(return_int(&out), 1);
}

// ---------- 4. 参数个数错误：CodeEE、先于实参求值、省略位必填错 ----------

#[test]
fn m3d_arity_errors_are_codeee_and_checked_before_args() {
    // ABS()：定长 1 参传 0 个（ArgsCountNotMatches）。
    let mut b = ProgramBuilder::new();
    let call = b.add_func_call("ABS", &[]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "ABS函数: 需要1个参数，但传入了0个");

    // TOINT("1","2")：传 2 个。
    let mut b = ProgramBuilder::new();
    let s1 = b.str_const("1");
    let s2 = b.str_const("2");
    let call = b.add_func_call("TOINT", &[s1, s2]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "TOINT函数: 需要1个参数，但传入了2个");

    // GETPLATFORM(1)：零参函数传参（ArgsNotNeeded）。
    let mut b = ProgramBuilder::new();
    let one = b.int_const(1);
    let call = b.add_func_call("GETPLATFORM", &[one]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "GETPLATFORM函数: 不需要参数");

    // 先校验个数再求值实参：第二个实参是浮点除零（若被求值会是 Exec DivisionByZero），
    // 实际必须报 CodeEE 个数错（Builtins.kt:1375 checkArity 先于 :1378 evalArgs）。
    let mut b = ProgramBuilder::new();
    let one = b.int_const(1);
    let f1 = b.float_const(1.0);
    let f0 = b.float_const(0.0);
    let bad_div = b.binary(EXPR_DIV, f1, f0);
    let call = b.add_func_call("ABS", &[one, bad_div]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "ABS函数: 需要1个参数，但传入了2个");

    // 省略槽位传给必填参数：ABS(NO_EXPR) → ArgCanNotBeNull 同形文案。
    let mut b = ProgramBuilder::new();
    let call = b.add_func_call("ABS", &[NO_EXPR]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "ABS函数: 第1个参数不能省略");
}

// ---------- 5. 参数类型错误：CodeEE（iv/sv 语义） ----------

#[test]
fn m3d_type_errors_are_codeee() {
    // 字符串传给 int 位（iv：需要数值）。
    let mut b = ProgramBuilder::new();
    let s = b.str_const("x");
    let call = b.add_func_call("ABS", &[s]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "函数参数类型错误：需要数值");

    // FloatV 传给 int 位：Kotlin iv 只收 IntV，FloatV 同报需要数值（PureMethods.kt:48）。
    let mut b = ProgramBuilder::new();
    let f = b.float_const(1.5);
    let call = b.add_func_call("ABS", &[f]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "函数参数类型错误：需要数值");

    // int 传给 str 位（sv：需要字符串）。
    let mut b = ProgramBuilder::new();
    let v = b.int_const(123);
    let call = b.add_func_call("TOUPPER", &[v]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "函数参数类型错误：需要字符串");
}

// ---------- 6. 用户函数优先（同名遮蔽内建，按 Kotlin #FUNCTION 方法语义） ----------

#[test]
fn m3d_user_function_shadows_builtin_in_call_expr() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let a = b.int_const(7);
    let c = b.int_const(9);
    let call_max = b.add_func_call("MAX", &[a, c]);
    b.add_func(meta("MAIN", 0, 2));
    let mut user_max = meta("MAX", 2, 3);
    user_max.arg_int = 2;
    user_max.int_required = 2;
    b.add_func(user_max);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: call_max });
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    b.add_stmt(OP_RETURN, Site::Return { expr: g0 });
    // 用户 MAX 返回 ArgInt(0) + 1000；若走内建 MAX 则得 9。
    let arg0 = b.var_expr(VarRef::ArgInt(0));
    let k = b.int_const(1000);
    let body = b.binary(EXPR_ADD, arg0, k);
    b.add_stmt(OP_RETURN, Site::Return { expr: body });

    let (_exec, out) = run_main(b.finish().expect("valid image"), 100);
    assert_eq!(return_int(&out), 1007);
}

// ---------- 7. 未定义名 / 非纯内建：CodeEE 不吞错，且未定义时不求值实参 ----------

#[test]
fn m3d_unknown_and_non_pure_builtin_errors() {
    // 未定义函数：先分派后求值（Builtins.kt:1370-1389 → :1387），
    // 实参里的浮点除零不得先触发。
    let mut b = ProgramBuilder::new();
    let f1 = b.float_const(1.0);
    let f0 = b.float_const(0.0);
    let bad_div = b.binary(EXPR_DIV, f1, f0);
    let call = b.add_func_call("NOPE", &[bad_div]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "未定义的函数 NOPE");

    // 已注册但非纯/未接宿主的内建：个数先按活表校验，合法个数报规范 Unsupported CodeEE。
    let mut b = ProgramBuilder::new();
    let a = b.int_const(1);
    let c = b.int_const(10);
    let call = b.add_func_call("RAND", &[a, c]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Unsupported);
    assert_eq!(msg, "纯内建未实现：RAND");

    // RAND() 少参：checkArity 仍在实现分派前报个数 CodeEE（Kotlin Builtins.kt:1375）。
    let mut b = ProgramBuilder::new();
    let call = b.add_func_call("RAND", &[]);
    let (kind, msg) = expect_code_error(finish_single_assign(b, call));
    assert_eq!(kind, CodeErrorKind::Other);
    assert_eq!(msg, "RAND函数: 需要1个参数，但传入了0个");
}

// ---------- 8. 嵌套调用 + PRINTV 通道 + 二进制镜像 roundtrip ----------

#[test]
fn m3d_nested_call_printv_and_image_roundtrip() {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let a = b.int_const(12);
    let c = b.int_const(7);
    let mx = b.add_func_call("MAX", &[a, c]);
    let ts = b.add_func_call("TOSTR", &[mx]);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(OP_PRINTV, Site::PrintValue { expr: ts, newline: true });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let bytes = b.encode().expect("encode");
    let img = b.finish().expect("valid image");
    let decoded = ProgramBuilder::decode(&bytes).expect("decode");
    assert_eq!(img, decoded, "encode/decode 应保留调用表");

    for candidate in [img, decoded] {
        let (mut exec, out) = run_main(candidate, 100);
        assert_eq!(out.kind, YieldKind::Returned { has_value: false, int: 0 });
        let chunks: Vec<(PrintKind, String)> = exec
            .console_delta(0)
            .chunks
            .into_iter()
            .map(|c| (c.kind, c.text.to_string()))
            .collect();
        assert_eq!(
            chunks,
            vec![
                (PrintKind::Text, "12".to_string()),
                (PrintKind::Newline, String::new()),
            ]
        );
    }
}

// ---------- 9. 既有 CALL 语句语义保留 + 与表达式内建共存 ----------

#[test]
fn m3d_statement_call_still_works_alongside_expr_builtin() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let neg7 = b.int_const(-7);
    let abs_call = b.add_func_call("ABS", &[neg7]);
    let local = b.var_expr(VarRef::LocalInt(0));
    let sum = b.binary(EXPR_ADD, local, abs_call);
    let twelve = b.int_const(12);
    let check = b.binary(EXPR_EQ, sum, twelve);
    let five = b.int_const(5);
    let mut main = meta("MAIN", 0, 2);
    main.local_int = 1;
    b.add_func(main);
    b.add_func(meta("FOO", 2, 3));
    b.add_stmt(OP_CALL, Site::Call { callee: 1, arg_start: 0, arg_len: 0, dst: 0 });
    b.add_stmt(OP_RETURN, Site::Return { expr: check });
    b.add_stmt(OP_RETURN, Site::Return { expr: five });

    let (exec, out) = run_main(b.finish().expect("valid image"), 100);
    assert_eq!(return_int(&out), 1);
    assert_eq!(exec.stats().calls, 2, "顶层 MAIN + FOO 的 CALL 语句各计一次");
}

// ---------- 10. CodeEE 走 run 循环 fail 路径：锁存 + 上屏控制台 + 可重复读 ----------

#[test]
fn m3d_code_error_latches_and_prints_console() {
    let mut b = ProgramBuilder::new();
    let s = b.str_const("x");
    let call = b.add_func_call("ABS", &[s]);
    let img = finish_single_assign(b, call);
    let mut exec = KernelExec::new(img, ExecConfig::default());
    let e = exec.call_function("MAIN", 100, 0).unwrap_err();
    match e {
        CallError::Erb(ErbError::Code { ref message, .. }) => {
            assert_eq!(message.to_string(), "函数参数类型错误：需要数值");
        }
        other => panic!("expected Code error, got {other:?}"),
    }
    // 失败后再次 step 返回同一锁存错误，不再重复上屏。
    let again = exec.step(10, 0).unwrap_err();
    assert!(matches!(again.erb(), Some(ErbError::Code { .. })));
    let chunks: Vec<(PrintKind, String)> = exec
        .console_delta(0)
        .chunks
        .into_iter()
        .map(|c| (c.kind, c.text.to_string()))
        .collect();
    assert_eq!(
        chunks,
        vec![
            (PrintKind::Text, "函数参数类型错误：需要数值".to_string()),
            (PrintKind::Newline, String::new()),
        ]
    );
    assert_eq!(exec.stats().errors, 1);
}

// ---------- 11. 复合赋值/条件路径也经同一 eval_value 进入 FuncCall ----------

#[test]
fn m3d_builtin_call_inside_compound_assign() {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let neg5 = b.int_const(-5);
    let abs_call = b.add_func_call("ABS", &[neg5]);
    b.add_func(meta("MAIN", 0, 2));
    b.add_stmt(
        OP_ADD_ASSIGN,
        Site::Compound { op: COP_ADD, dst: VarRef::GlobalInt(0), expr: abs_call },
    );
    let g0 = b.var_expr(VarRef::GlobalInt(0));
    let five = b.int_const(5);
    let eq = b.binary(EXPR_EQ, g0, five);
    b.add_stmt(OP_RETURN, Site::Return { expr: eq });
    let (_exec, out) = run_main(b.finish().expect("valid image"), 100);
    assert_eq!(return_int(&out), 1);
}