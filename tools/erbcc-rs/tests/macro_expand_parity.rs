//! `#DEFINE` 宏展开的定向闸（RUST8-CLOSE Lane C1 / A 簇）。
//!
//! 现象（改前基线）：`family-cmp` 软差异 22 条里 6 条集中在 `SHOW_CHARA_LIST_DT`，
//! 形态是「基线 `S"COLUMN_CID"` vs 构造 `VDEF_DT_CID/I0/0/-/L0`」。
//!
//! 根因层 = **第二级重词法丢宏表**（不是 ERH 表装载、也不是词法器展开本身）：
//! - 宏表装载 OK：`config::attach_erh_macros` 装到 23 个宏，含 `DEF_DT_CID → "COLUMN_CID"`；
//! - 一级词法 OK：`ErbLexer` 拿到带宏表的 cfg 时 `DEF_DT_CID` 已展开成 Str token；
//! - 但语句实参被切成**原文**再重词法一次，`expr::parse_arg_text` 内部硬编
//!   `LexerConfig::default()`（宏表为空）⇒ METHOD 语句里的宏回落成未知变量。
//!   权威口径：`LexicalAnalyzer.cs:941-975 expandMacro` 在**词法器**里做，同一行的
//!   所有 token（含方法实参）吃同一张宏表；Kotlin 腿 `LexicalAnalyzer.kt:724-765` 同形。
//!
//! 判据：`DEF_DT_*` 出现在 METHOD 语句实参位时，前端必须给字符串字面量而非变量引用。

use erbcc_rs::expr::{Expr, LooseTables};
use erbcc_rs::family::{collect, SBody};
use erbcc_rs::lexer::{flag, CharStream, ErbLexer, LexEnd, LexerConfig};
use erbcc_rs::stmt::FunctionTables;
use std::path::{Path, PathBuf};

fn funcs() -> FunctionTables {
    let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv");
    FunctionTables::from_tsv(&std::fs::read_to_string(path).unwrap()).unwrap()
}

fn loose() -> LooseTables {
    LooseTables::from_tables(&funcs())
}

fn corpus_root() -> Option<PathBuf> {
    let p = PathBuf::from("../eraTW4.981-261116-EAGLOV3/ERB");
    p.is_dir().then_some(p)
}

/// 一级词法：宏表在，`DEF_DT_CID` 必须已展开成字符串 token。
#[test]
fn erh_macro_is_expanded_at_lex_level() {
    let Some(root) = corpus_root() else {
        eprintln!("语料缺席，跳过");
        return;
    };
    let mut cfg = LexerConfig::default();
    let table = erbcc_rs::config::attach_erh_macros(&mut cfg, &root).expect("ERH 宏表装载应成功");
    assert_eq!(
        table.macros.get("DEF_DT_CID").map(String::as_str),
        Some("\"COLUMN_CID\""),
        "ERH 宏表必须装到 DEF_DT_CID（TEMP_CHARA_LIST_BY_DT.ERH:71-77）"
    );
    let lexer = ErbLexer::new(cfg);
    let mut st = CharStream::new("L_DTNAME , DEF_DT_CID , \"int64\"");
    let toks = lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, 260).unwrap();
    let texts: Vec<&str> = toks.iter().map(|t| t.text.as_str()).collect();
    assert_eq!(texts, vec!["L_DTNAME", ",", "\"COLUMN_CID\"", ",", "\"int64\""]);
}

/// 第二级重词法（语句实参原文 → 表达式）：必须与一级词法同口径吃宏表。
///
/// 改前 `expr::parse_arg_text` 恒用出厂 `LexerConfig`，第 2 项落 `VDEF_DT_CID`（未知变量）。
#[test]
fn macro_survives_second_stage_arg_relex() {
    let Some(root) = corpus_root() else {
        eprintln!("语料缺席，跳过");
        return;
    };
    let mut cfg = LexerConfig::default();
    erbcc_rs::config::attach_erh_macros(&mut cfg, &root).expect("ERH 宏表装载应成功");
    let l = loose();
    let text = "L_DTNAME , DEF_DT_CID , \"int64\"";
    let with_cfg = erbcc_rs::expr::parse_arg_text_with(text, 260, &l, &cfg).unwrap();
    let descs: Vec<String> = with_cfg
        .iter()
        .map(|e| e.as_ref().map(|x| x.describe()).unwrap_or_default())
        .collect();
    assert_eq!(descs[1], "S\"COLUMN_CID\"", "宏在第二级重词法里丢了：{descs:?}");
    assert!(
        !descs.iter().any(|d| d.contains("DEF_DT_CID")),
        "不得残留未展开宏名：{descs:?}"
    );
}

/// 端到端（前端 `family::collect`）：METHOD 语句实参位的宏必须落成字符串字面量。
///
/// 用合成小语料（不依赖全量语料，秒级）：METHOD 族走的正是改前丢宏表的那条腿。
#[test]
fn method_statement_args_expand_macros_end_to_end() {
    let dir = std::env::temp_dir().join("kotera_rs_macro_method_probe");
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("ANON.ERH"), "#DEFINE DEF_COL \"COLUMN_X\"\n").unwrap();
    std::fs::write(
        dir.join("ANOTHER_TALK.ERB"),
        "@PROBE\nDT_COLUMN_ADD L_DTNAME , DEF_COL , \"int64\"\n",
    )
    .unwrap();

    let mut cfg = LexerConfig::default();
    let table = erbcc_rs::config::attach_erh_macros(&mut cfg, &dir).expect("ERH 宏表装载应成功");
    assert_eq!(table.macros.get("DEF_COL").map(String::as_str), Some("\"COLUMN_X\""));

    let ops = {
        let text = std::fs::read_to_string(
            Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/opcodes.tsv"),
        )
        .unwrap();
        erbcc_rs::tables::OpcodeTable::from_tsv(&text).unwrap()
    };
    let units = collect(&dir, &funcs(), &ops, &cfg).unwrap();
    let _ = std::fs::remove_dir_all(&dir);

    let body = units
        .iter()
        .flat_map(|u| u.stmts.iter())
        .find_map(|s| match &s.body {
            Some(SBody::Method { term, .. }) => Some(term.describe()),
            _ => None,
        })
        .expect("METHOD 语句应入池");
    assert!(body.contains("S\"COLUMN_X\""), "宏未展开：{body}");
    assert!(!body.contains("DEF_COL"), "宏名残留：{body}");
}

/// `parse_arg_text` 的出厂行为不得被本改动带跑（token-dump / 既有单测的宏表恒空口径）。
#[test]
fn default_parse_arg_text_keeps_empty_macro_table() {
    let l = loose();
    let list = erbcc_rs::expr::parse_arg_text("DEF_COL , \"int64\"", 1, &l).unwrap();
    match list.first().and_then(|e| e.as_ref()) {
        Some(Expr::VarRef { .. }) => {}
        other => panic!("出厂口径应把未知标识符当变量：{other:?}"),
    }
}

