//! D 簇判例：**语句位内建方法**（声明了 `evalRef` = `needsExprArgs`）实参表里的省略实参补位。
//!
//! 判据出处（全量对拍，22 条软差异里的 D 簇那 1 条）：
//! `魔改内容/DokuToolLib/DOKU_DCCS.ERB:168`
//! `FINDELEMENT TARGET,DOKUDIM_REAL_TARGET(),1,CHARANUM`，被调
//! `@DOKUDIM_REAL_TARGET(ARG=0,ARG:1=0)`（`DOKU_DOKUSYSDIM.ERB:53`）两个形参都有默认值。
//!
//! - 基线（Kotlin 腿）：`CFINDELEMENT/I(VTARGET/I0/0/-/L0,CDOKUDIM_REAL_TARGET/I(L0,L0),L1,VCHARANUM/I1/0/-/)`
//! - 构造（修前）：`…,CDOKUDIM_REAL_TARGET/I(),…` —— 两个默认值全丢。
//!
//! 为什么是「实参表上的补位」而不是「发射期补指令」：`FINDELEMENT` 是 `evalRef` 内建
//! （`tests/data/builtins.tsv` 第 8 列 = 1），其实参**不降级**，调用节点原样进语句池，
//! 运行期由方法体按序按需求值 ⇒ 省略位只能在节点上补（Kotlin
//! `ErbProgramCompiler.kt:2817-2821` 的 `padRuntimeCalls(term)`；Rust 落点
//! `expr::parse_arg_text_with` —— MethodStmt 整棵 `methodTerm` 的**唯一漏斗**，
//! `parse_arg_text` 是它的薄委派）。
//!
//! 本文件只锁四件事：① D 判例补到位；② **不**发明默认值（表里没有的名字 / `None` 位不补）；
//! ③ 补位幂等（同一实参表补两遍与补一遍同形 —— 这是「解析期补位不会与降级期的
//! `pad_omitted_args` 叠加出多余实参」的可测代理）；④ **漏斗可达性**（补位必须经真入口
//! `parse_arg_text_with` 出去 —— 否则谁再拆一次委派，D 簇会静默回归而测试还是绿的）。

use std::collections::BTreeMap;

use erbcc_rs::expr::{pad_method_arg_calls, parse_arg_text, parse_arg_text_with, Expr, LooseTables};
use erbcc_rs::lexer::LexerConfig;
use erbcc_rs::stmt::FunctionTables;

fn tables() -> &'static FunctionTables {
    Box::leak(Box::new(
        FunctionTables::from_tsv(include_str!("data/funcodes.tsv")).expect("funcodes.tsv 可解析"),
    ))
}

fn loose() -> LooseTables {
    LooseTables::from_tables(tables())
}

fn with_defaults(defs: &[(&str, Vec<Option<Expr>>)]) -> LooseTables {
    let mut map: BTreeMap<String, Vec<Option<Expr>>> = BTreeMap::new();
    for (name, row) in defs {
        map.insert(name.to_string(), row.clone());
    }
    loose().with_call_defaults(&map)
}

fn describe_all(args: &[Option<Expr>]) -> Vec<String> {
    args.iter()
        .map(|a| match a {
            Some(e) => e.describe(),
            None => "_".to_string(),
        })
        .collect()
}

/// D 判例：`FINDELEMENT TARGET,DOKUDIM_REAL_TARGET(),1,CHARANUM` 的第二个实参补成 `(L0,L0)`。
#[test]
fn findelement_arg_pads_omitted_defaults() {
    // `@DOKUDIM_REAL_TARGET(ARG=0,ARG:1=0)`：两位默认值都是可注入字面量 0
    // （`LooseTables::with_call_defaults` 的 KDoc：折不开的位是 `None`）。
    let t = with_defaults(&[(
        "DOKUDIM_REAL_TARGET",
        vec![Some(Expr::IntLiteral(0, -1, -1)), Some(Expr::IntLiteral(0, -1, -1))],
    )]);
    let args = parse_arg_text("TARGET,DOKUDIM_REAL_TARGET(),1,CHARANUM", 168, &t)
        .expect("FINDELEMENT 实参原文应可解析");
    assert_eq!(
        describe_all(&args),
        vec![
            "VTARGET/I0/0/-/L0".to_string(),
            "CDOKUDIM_REAL_TARGET/I(L0,L0)".to_string(),
            "L1".to_string(),
            "VCHARANUM/I1/0/-/".to_string(),
        ],
        "基线 pc 侧是 CDOKUDIM_REAL_TARGET/I(L0,L0)：省略位必须补成被调的两个默认值"
    );
}

/// **漏斗可达性**：补位必须从真入口 `parse_arg_text_with` 出去。
///
/// 这条钉的是「委派链」而不是「补位算法」：2026-12-03 的真实事故形状是——
/// 语句实参的重词法改成走新入口 `parse_arg_text_with`，而补位还挂在旧入口
/// `parse_arg_text` 的尾部 ⇒ 生产路径（`family.rs` 的 `MethodStmt` 分支只调新入口）
/// 一次都不补，D 簇静默回归，而当时所有单测仍全绿（它们直接调旧入口）。
/// 所以这里显式经新入口调一次，并用 `LexerConfig::default()`（宏表与本簇无关）。
#[test]
fn padding_is_reachable_through_the_real_entry() {
    let t = with_defaults(&[(
        "DOKUDIM_REAL_TARGET",
        vec![Some(Expr::IntLiteral(0, -1, -1)), Some(Expr::IntLiteral(0, -1, -1))],
    )]);
    let cfg = LexerConfig::default();
    let args = parse_arg_text_with("TARGET,DOKUDIM_REAL_TARGET(),1,CHARANUM", 168, &t, &cfg)
        .expect("FINDELEMENT 实参原文应可解析");
    assert_eq!(
        describe_all(&args),
        vec![
            "VTARGET/I0/0/-/L0".to_string(),
            "CDOKUDIM_REAL_TARGET/I(L0,L0)".to_string(),
            "L1".to_string(),
            "VCHARANUM/I1/0/-/".to_string(),
        ],
        "真入口 parse_arg_text_with 必须自己补位（不能只靠 parse_arg_text 的委派）"
    );
    // 两个入口同形：旧入口是薄委派，不得旁路漏斗去补第二遍。
    let via_old = parse_arg_text("TARGET,DOKUDIM_REAL_TARGET(),1,CHARANUM", 168, &t).unwrap();
    assert_eq!(describe_all(&via_old), describe_all(&args), "两条入口必须同形");
}

/// 补位表里没有的名字（内建 / 未声明 / FLOAT 方法）一律不补 —— 不发明默认值。
#[test]
fn unknown_or_builtin_call_is_untouched() {
    let t = with_defaults(&[(
        "DOKUDIM_REAL_TARGET",
        vec![Some(Expr::IntLiteral(0, -1, -1)), Some(Expr::IntLiteral(0, -1, -1))],
    )]);
    let args = parse_arg_text("OTHER_FN()", 1, &t).expect("原文应可解析");
    assert_eq!(
        describe_all(&args),
        vec!["COTHER_FN/I()".to_string()],
        "表里没有的名字不得补位（Kotlin 的分类闸只认 METHOD_*，内建/未知名不补）"
    );
}

/// `None` 位（不可注入的默认值：变量名 / 字符串常量名 …）不补，也不填零。
#[test]
fn non_injectable_default_position_is_not_filled() {
    let t = with_defaults(&[(
        "MIXED_FN",
        vec![Some(Expr::IntLiteral(-1, -1, -1)), None, Some(Expr::IntLiteral(1, -1, -1))],
    )]);
    // 省略全部实参：只有「最后一个可注入位」之前的空位会被补，`None` 位留空。
    let args = parse_arg_text("MIXED_FN()", 1, &t).expect("原文应可解析");
    assert_eq!(
        describe_all(&args),
        vec!["CMIXED_FN/I(L-1,_,L1)".to_string()],
        "`None` 位（不可注入）与可注入位要各自保形：不猜、不填零"
    );
}

/// 幂等：补过的实参表再补一遍同形（`pad_omitted_args` 的「长度已齐且无省略位 ⇒ 原样返回」同口径）。
#[test]
fn padding_is_idempotent() {
    let t = with_defaults(&[(
        "DOKUDIM_REAL_TARGET",
        vec![Some(Expr::IntLiteral(0, -1, -1)), Some(Expr::IntLiteral(0, -1, -1))],
    )]);
    let once = parse_arg_text("TARGET,DOKUDIM_REAL_TARGET(),1,CHARANUM", 168, &t).unwrap();
    let twice = pad_method_arg_calls(once.clone(), &t);
    assert_eq!(describe_all(&once), describe_all(&twice));
}

/// 实参本身就是调用（会走 `stageArgs` 的调用点）：补位只改调用节点，实参表达式原样保留，
/// 语句/表达式层不会因而多发射指令（`CALLF DOKUDIM_COMF_RESULT(DOKUDIM_REAL_TARGET(),1,RESULT)`
/// 这类行的基线形态是 `_CALL` 前导 + `_RET`，实参个数由 `pad_omitted_args` 在降级期定）。
#[test]
fn nested_call_keeps_shape_and_only_pads_args() {
    let t = with_defaults(&[(
        "DOKUDIM_REAL_TARGET",
        vec![Some(Expr::IntLiteral(0, -1, -1)), Some(Expr::IntLiteral(0, -1, -1))],
    )]);
    let args = parse_arg_text("DOKUDIM_REAL_TARGET(7),1,RESULT", 1, &t).expect("原文应可解析");
    assert_eq!(
        describe_all(&args),
        vec![
            "CDOKUDIM_REAL_TARGET/I(L7,L0)".to_string(),
            "L1".to_string(),
            "VRESULT/I0/0/-/L0".to_string(),
        ],
        "已给的实参不动，只把尾部省略位补到最后一个默认位"
    );
}
