//! B5 形状内联（`tryInlineShape`）的定向对拍：基线口径见 `ErbProgramCompiler.kt:2455-2561`
//! 与 `:2308-2309`（`padRuntimeCalls` 的第一句就是形状内联）。
//!
//! 三条断言面：
//! 1. **裸标签**（无 `#FUNCTION`）的体也进形状表（基线 `inlineShapeBodies` 收「所有有切片的函数体」，
//!    `CorpusCompile.kt:1186-1192` 无方法过滤），`GET_MAPID(PID)` 折成 `PID / 100`；
//! 2. 同名但体不是形状的函数**不许**被折（形状判定只看 AST，不看名字）；
//! 3. 惰性求值位（三目分支 / `&&` 右位 / `\@?#@` 分支）**不发射 `_CALL`，但仍要折形状** ——
//!    这条是软差异 5 条（`GMF_IN_HOME` / `IN_HOME` / `COM626` / `MESSAGE_COM626` /
//!    `GMF_METHOD_UPDATE`）的根因。

use std::collections::HashMap;

use erbcc_rs::expr::{Expr, OperandType};
use erbcc_rs::lexer::OperatorCode;
use erbcc_rs::family::{fold_lazy, Calls, DeclTypes, SBody, SStmt, Unit};

/// `fold_lazy` 自 2026-12-11 起增加 `decls: &DeclTypes` 形参（惰性位补缺省实参要看声明表）。
/// 本文件的用例只验 GET_MAPID / CHK_DATENOW 一类折叠，不依赖任何声明 —— 这里给一份**空**声明表：
/// 指向一个新建的空目录（`DeclTypes::scan` 只扫 `*.erh`，空目录即空表，走的是生产同一个构造函数，
/// 不另造捷径）。注意不能直接用 `std::env::temp_dir()`：那里有别的目录名，扫目录时会撞
/// R9-A 的 ja-JP 排序键 fail-closed（`family.rs:2216`）。
fn decls() -> DeclTypes {
    let dir = std::env::temp_dir().join(format!("erbcc-decls-empty-{}", std::process::id()));
    std::fs::create_dir_all(&dir).expect("建空语料目录");
    DeclTypes::scan(&dir)
}


/// 合成一个只有 `stmts` 的 Unit（其余字段取「无声明、无缺口」的中性值）。
fn unit(name: &str, is_method: bool, stmts: Vec<SBody>) -> Unit {
    Unit {
        name: name.to_uppercase(),
        file: String::new(),
        arity: 1,
        defaults: vec![None],
        is_method,
        is_only: false,
        is_pri: false,
        is_later: false,
        returns_float: false,
        returns_str: false,
        line: 1,
        stmts: stmts
            .into_iter()
            .enumerate()
            .map(|(i, body)| SStmt { line: i as i32 + 1, raw: String::new(), body: Some(body) })
            .collect(),
        unsupported: 0,
        form_skips: 0,
        local_vars: HashMap::new(),
        local_refs: Vec::new(),
        classes: HashMap::new(),
        case_fails: Vec::new(),
        parse_fails: Vec::new(),
    }
}

fn var(name: &str) -> Expr {
    Expr::VarRef {
        name: name.to_string(),
        indices: Vec::new(),
        is_no_arg: true,
        ty: OperandType::Int,
        is_const: false,
        sub_key: None,
    }
}

fn arg_ref() -> Expr {
    var("ARG")
}

fn int_div(l: Expr, r: i64) -> Expr {
    Expr::Binary {
        op: OperatorCode::Div,
        left: Box::new(l),
        right: Box::new(Expr::IntLiteral(r, -1, -1)),
        ty: OperandType::Int,
     line: -1, col: -1 }
}

fn call(name: &str, args: Vec<Option<Expr>>) -> Expr {
    Expr::FuncCall { name: name.to_string(), args, ty: OperandType::Int  , line: -1, col: -1 }
}

/// 体 = `RETURNF ARG / 100`（语料 `COMMON2.ERB:22` 的 GET_MAPID 原形）。
fn get_mapid_body() -> Vec<SBody> {
    vec![SBody::ReturnF { value: Some(int_div(arg_ref(), 100)) }]
}

/// 体 = `IF ARG == 5 / RETURNF 0 / ELSE / RETURNF 1 / ENDIF`（`matchChkDatenow` 的形状）。
fn chk_datenow_body() -> Vec<SBody> {
    vec![
        SBody::If {
            cond: Expr::Binary {
                op: OperatorCode::Equal,
                left: Box::new(arg_ref()),
                right: Box::new(Expr::IntLiteral(5, -1, -1)),
                ty: OperandType::Int,
             line: -1, col: -1 },
            single: false,
        },
        SBody::ReturnF { value: Some(Expr::IntLiteral(0, -1, -1)) },
        SBody::Else,
        SBody::ReturnF { value: Some(Expr::IntLiteral(1, -1, -1)) },
        SBody::EndIf,
    ]
}

#[test]
fn bare_unit_get_mapid_folds_to_div_by_100() {
    // **裸标签**（无 `#FUNCTION`）：形状表照样要登记（判据 = 体形状，不是标签种类）。
    let calls = Calls::from_units(&[unit("GET_MAPID", false, get_mapid_body())]);
    let pid = var("PID");
    let out = fold_lazy(&calls, &decls(), &call("GET_MAPID", vec![Some(pid.clone())]));
    assert_eq!(
        out,
        int_div(pid, 100),
        "`GET_MAPID(PID)` 必须折成 `PID / 100`，不得留下 `_CALL` 形态的 FuncCall"
    );
    assert!(!matches!(out, Expr::FuncCall { .. }), "折叠后不得残留调用节点");
}

#[test]
fn method_get_mapid_folds_the_same_way() {
    // 语料里 GET_MAPID 实际带 `#FUNCTION`；两条通道必须同形。
    let calls = Calls::from_units(&[unit("GET_MAPID", true, get_mapid_body())]);
    let pid = var("PID");
    assert_eq!(fold_lazy(&calls, &decls(), &call("GET_MAPID", vec![Some(pid.clone())])), int_div(pid, 100));
}

#[test]
fn same_named_function_with_other_body_is_not_folded() {
    // 形状判定只看 AST：体是 `RETURNF ARG`（没有 `/ d`）就不许折。
    let calls = Calls::from_units(&[unit(
        "GET_MAPID",
        true,
        vec![SBody::ReturnF { value: Some(arg_ref()) }],
    )]);
    let pid = var("PID");
    let out = fold_lazy(&calls, &decls(), &call("GET_MAPID", vec![Some(pid.clone())]));
    assert_eq!(
        out,
        call("GET_MAPID", vec![Some(pid)]),
        "体不是 `RETURNF ARG / d` 的同名函数不得被形状内联"
    );
}

#[test]
fn chk_datenow_shape_still_folds_to_ternary() {
    // 形状二（`matchChkDatenow`）不受本次改动影响：`ARG == <pure> ? 0 # 1`。
    let calls = Calls::from_units(&[unit("CHK_DATENOW", true, chk_datenow_body())]);
    let pid = var("PID");
    assert_eq!(
        fold_lazy(&calls, &decls(), &call("CHK_DATENOW", vec![Some(pid.clone())])),
        Expr::Ternary {
            cond: Box::new(Expr::Binary {
                op: OperatorCode::Equal,
                left: Box::new(pid),
                right: Box::new(Expr::IntLiteral(5, -1, -1)),
                ty: OperandType::Int,
             line: -1, col: -1 }),
            if_true: Box::new(Expr::IntLiteral(0, -1, -1)),
            if_false: Box::new(Expr::IntLiteral(1, -1, -1)),
            ty: OperandType::Int,
         line: -1, col: -1 }
    );
}

#[test]
fn lazy_positions_fold_without_emitting() {
    let calls = Calls::from_units(&[unit("GET_MAPID", true, get_mapid_body())]);
    let pid = var("PID");
    let folded = int_div(pid.clone(), 100);

    // 三目假分支（`GMF_MOVEMENTS.ERB:109` 原形：`cond ? GMF_HOME_MAP # GET_MAPID(…)`）。
    let ternary = Expr::Ternary {
        cond: Box::new(var("COND")),
        if_true: Box::new(var("HOME_MAP")),
        if_false: Box::new(call("GET_MAPID", vec![Some(pid.clone())])),
        ty: OperandType::Int,
     line: -1, col: -1 };
    let out = fold_lazy(&calls, &decls(), &ternary);
    let Expr::Ternary { if_false, .. } = out else { panic!("三目节点不得被改写") };
    assert_eq!(*if_false, folded, "三目分支位必须折形状（`padRuntimeCalls:2309`）");

    // `&&` 右位（短路位，同样只折不发）。
    let and = Expr::Binary {
        op: OperatorCode::And,
        left: Box::new(var("A")),
        right: Box::new(call("GET_MAPID", vec![Some(pid.clone())])),
        ty: OperandType::Int,
     line: -1, col: -1 };
    let out = fold_lazy(&calls, &decls(), &and);
    let Expr::Binary { right, .. } = out else { panic!("二元节点不得被改写") };
    assert_eq!(*right, folded, "`&&` 右位必须折形状");

    // `\@cond?真#假\@` 的假分支。
    let form = Expr::Form {
        parts: vec![erbcc_rs::expr::FormPart::Embedded {
            expr: Box::new(var("X")),
            conv: erbcc_rs::expr::FormConv::YenAt {
                if_true: Box::new(Expr::StrLiteral("a".to_string(), -1, -1)),
                if_false: Box::new(call("GET_MAPID", vec![Some(pid.clone())])),
            },
        }],
     line: -1, col: -1 };
    let out = fold_lazy(&calls, &decls(), &form);
    let Expr::Form { parts , ..} = out else { panic!("FORM 节点不得被改写") };
    let erbcc_rs::expr::FormPart::Embedded { conv, .. } = &parts[0] else { panic!("插值段") };
    let erbcc_rs::expr::FormConv::YenAt { if_false, .. } = conv else { panic!("YenAt") };
    assert_eq!(**if_false, folded, "`\\@?#@` 假分支必须折形状");
}

#[test]
fn non_shape_calls_stay_untouched_in_lazy_positions() {
    let calls = Calls::from_units(&[unit("GET_MAPID", true, get_mapid_body())]);

    // 实参含嵌套调用：原版 `tryInlineShape` 的公共前置拒（避免重复求值 / 副作用）。
    let nested = call("GET_MAPID", vec![Some(call("OTHER", Vec::new()))]);
    let ternary = Expr::Ternary {
        cond: Box::new(var("COND")),
        if_true: Box::new(Expr::IntLiteral(0, -1, -1)),
        if_false: Box::new(nested.clone()),
        ty: OperandType::Int,
     line: -1, col: -1 };
    let out = fold_lazy(&calls, &decls(), &ternary);
    let Expr::Ternary { if_false, .. } = out else { panic!("三目节点不得被改写") };
    assert_eq!(*if_false, nested, "实参带嵌套调用时不得内联");

    // 非单参：形状前置要求 `args.size == 1`。
    let two_args = call("GET_MAPID", vec![Some(var("PID")), Some(var("PID"))]);
    assert_eq!(
        fold_lazy(&calls, &decls(), &two_args),
        two_args,
        "多实参调用不得内联（会丢掉实参求值）"
    );
}