//! R-3d（lane l05-call）—— CALL/CALLSHARP 实参面回归用例。
//!
//! 覆盖两条在本 lane 修的语义：
//! 1. CALL 实参里的 `%USERFUNC(...)%` 必须按语料级 `#FUNCTION*` 签名判型（此前用裸
//!    `LooseTables`，未知名折 INT，`% %` 的 Str 闸把整条语句拒成空体）；
//! 2. CALLSHARP 走 marker + `SpCallSharpArgument`（ArgTag21）记录。
use erbcc_rs::args;
use erbcc_rs::expr::{LooseTables, OperandType};
use erbcc_rs::form_call::{self, FuncSigs};
use erbcc_rs::lexer::LexerConfig;
use erbcc_rs::stmt::FunctionTables;

fn tables() -> LooseTables {
    let ft: &'static FunctionTables = Box::leak(Box::new(
        FunctionTables::from_tsv(include_str!("data/funcodes.tsv")).unwrap(),
    ));
    LooseTables::from_tables(ft)
}

/// 五条 D 类缺口（RECOVER/RECOVER_BASE/BUFF_BASE）的原文：实参 FORM 串里带用户
/// `#FUNCTIONS` 函数（`BASE_TR`，`ERB\魔改内容\TRANSLATION\CSV.ERB:1-5`）。
const DCLASS: &[(&str, &str)] = &[
    ("RECOVER:611", r#"COLORMESSAGE(@"%BASE_TR(BASENAME:BASE_ID)%＋{回復量} （%CALLNAME:ARG%）%LOCALS%",C_GREEN,1)"#),
    ("RECOVER:613", r#"COLORMESSAGE(@"%BASE_TR(BASENAME:BASE_ID)%－{ABS(回復量)} （%CALLNAME:ARG%）%LOCALS%",C_RED,1)"#),
    ("RECOVER_BASE:680", r#"COLORMESSAGE(@"%BASE_TR(BASENAME:强化能力)%＋{变动值} （%CALLNAME:ARG%）%LOCALS%",C_GREEN,1)"#),
    ("RECOVER_BASE:682", r#"COLORMESSAGE(@"%BASE_TR(BASENAME:强化能力)%－{ABS(变动值)} （%CALLNAME:ARG%）%LOCALS%",C_RED,1)"#),
    ("BUFF_BASE:816", r#"COLORMESSAGE(@"%CALLNAME:ARG%的%BASE_TR(BASENAME:強化能力)%暂时\@ 変動値 > 0? 上升了# 下降了\@{ABS(変動値)}",C_YELLOW,1)"#),
];

/// 装了签名表之后，五条 D 类 CALL 必须解析成「3 实参的 COLORMESSAGE」；
/// 不装签名表时必须仍报「% % 内的表达式不是字符串型」（反向证明：证明本修法确实是
/// 签名表在起作用，而不是把闸拆了）。
#[test]
fn dclass_call_args_need_corpus_func_sigs() {
    let t = tables();
    let cfg = LexerConfig::default();
    // 反向：裸 LooseTables（无签名表）⇒ 报 Str 闸。
    for (tag, text) in DCLASS {
        match args::call_args_ast(text, 1, &t, &cfg) {
            Ok(_) => panic!("{tag}: 无签名表时不应解析成功（闸被拆了？）"),
            Err(e) => assert!(
                e.contains("不是字符串型"),
                "{tag}: 期望 Str 闸错误，实际 {e}"
            ),
        }
    }
    // 正向：装 BASE_TR=Str 签名（= 语料 `#FUNCTIONS` 声明）后全部成功。
    let mut sigs = FuncSigs::default();
    sigs.declare("BASE_TR", OperandType::Str);
    let _guard = form_call::install(sigs);
    for (tag, text) in DCLASS {
        let (name, argv) = args::call_args_ast(text, 1, &t, &cfg)
            .unwrap_or_else(|e| panic!("{tag}: {e}"));
        assert_eq!(name, "COLORMESSAGE", "{tag}: 函数名");
        assert_eq!(argv.len(), 3, "{tag}: 实参数");
    }
}

/// `CALLSHARP ModelSet(模型API, 模型Key, 模型名称)` / `CALLSHARP Chat(AI对话返回信息,返回对话)`
/// （`CHAT_ACTION.ERB:34-35`）：名字 = `StrLiteral`（插件方法名，不收 FORM），实参按顶层逗号。
#[test]
fn callsharp_args_ast_shape() {
    let t = tables();
    let cfg = LexerConfig::default();
    let b = args::call_sharp_ast("ModelSet(模型API, 模型Key, 模型名称)", 34, &t, &cfg)
        .expect("ModelSet 应解析成功");
    assert_eq!(b.const_str, "ModelSet", "constStr = 插件方法名");
    assert!(b.is_const, "funcname 是 StrLiteral ⇒ isConst");
    match b.arg {
        args::SArg::CallSharp { name, subs, args } => {
            assert!(matches!(name, erbcc_rs::expr::Expr::StrLiteral(_, ..)));
            assert!(subs.is_empty(), "无 [下标]");
            assert_eq!(args.len(), 3);
        }
        other => panic!("期望 SArg::CallSharp，实际 {other:?}"),
    }
    let b = args::call_sharp_ast("Chat(AI对话返回信息,返回对话)", 35, &t, &cfg)
        .expect("Chat 应解析成功");
    assert_eq!(b.const_str, "Chat");
}

/// 语料 `ERB\魔改内容\TRANSLATION\CSV.ERB:1-5` 的真实形态是「UTF-8 BOM + `@BASE_TR(ARGS)` +
/// `#FUNCTIONS`」：预扫若不剥行首 BOM，`@标签` 认不出来、`#FUNCTION*` 声明整条丢，返回型回落
/// INT，于是 FORM 里 `%BASE_TR(...)%` 被 Str 闸拒掉 —— RECOVER/RECOVER_BASE/BUFF_BASE 五条
/// CALL 空体的真根因（实测 `CSV.ERB` 头三字节 = EF BB BF）。
#[test]
fn corpus_scan_strips_bom_for_func_head() {
    let bytes = "\u{FEFF}@BASE_TR(ARGS)\n#LOCALSIZE 1\n#FUNCTIONS\n#DIMS DYNAMIC TR_RESULT\n".as_bytes();
    let mut sigs = FuncSigs::default();
    form_call::scan_into(bytes, &mut sigs);
    assert_eq!(
        sigs.get("BASE_TR"),
        Some(OperandType::Str),
        "BOM 后的 @标签 + #FUNCTIONS 必须登记为 STR"
    );
}

