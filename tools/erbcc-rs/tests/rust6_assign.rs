//! RUST6 lane l03：赋值族（`AssignStmt/SET`）符号/声明面回归。
//!
//! 覆盖两处真根因（都在装载期的符号层，不在语句层打补丁）：
//! 1. `#DIM REF 名, , ` —— REF 维数按「名字后的顶层逗号数」算（C# 每个逗号恒补一个尺寸槽），
//!    不是「非空尺寸段数」；算错时 `集合:人数:0` 被判下标过多，同函数 SET / SETBIT 整族失败。
//! 2. 文件首 BOM —— C# 装载期吃掉 BOM（`Preload.cs:29-31`），Rust 侧 `#FUNCTION` 预扫若把
//!    U+FEFF 留在首行，`@标签` 认不出、返回型整份丢失，字符串赋值被折成「整数不能赋给字符串」。

use std::path::PathBuf;

use erbcc_rs::family;
use erbcc_rs::lexer::LexerConfig;
use erbcc_rs::tables::OpcodeTable;
use erbcc_rs::stmt::FunctionTables;

fn tables() -> (FunctionTables, OpcodeTable) {
    let funcs = FunctionTables::from_tsv(include_str!("data/funcodes.tsv")).expect("funcodes");
    let ops = OpcodeTable::from_tsv(include_str!("data/opcodes.tsv")).expect("opcodes");
    (funcs, ops)
}

/// 合成语料：只有一份 `.erb`，首行带 UTF-8 BOM 的 `@F()` + `#FUNCTIONS`，
/// 另一个函数里做 `LOCALS '= F()`（字符串左值 + 用户字符串函数右值）。
#[test]
fn bom_at_file_start_keeps_user_function_return_type() {
    let dir: PathBuf = std::env::temp_dir().join(format!("erbcc_rust6_bom_{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("mkdir");
    let mut bytes: Vec<u8> = vec![0xEF, 0xBB, 0xBF];
    bytes.extend_from_slice(b"@FX()\r\n#FUNCTIONS\r\nRETURNF \"x\"\r\n\r\n@MAIN\r\nLOCALS '= FX()\r\n");
    std::fs::write(dir.join("ANOTHER_TALK.ERB"), &bytes).expect("write");
    let (funcs, ops) = tables();
    let units = family::collect(&dir, &funcs, &ops, &LexerConfig::default()).expect("collect");
    let _ = std::fs::remove_dir_all(&dir);
    let unit = units.iter().find(|u| u.name == "MAIN").expect("MAIN 单元");
    // 基线口径：`LOCALS '= F()` 必须构造成 SBody::Assign；BOM 没剥时 F 折成 INT，
    // 该行落 body=None 并进 `AssignStmt/SET` 缺口。
    let line = unit.stmts.iter().find(|s| s.raw.trim() == "LOCALS '= FX()").expect("赋值行");
    assert!(line.body.is_some(), "BOM 未剥 ⇒ 用户函数返回型丢失，字符串赋值被判失败：{:?}", line.body);
    assert!(
        !unit.classes.contains_key("AssignStmt/SET"),
        "不应再有 SET 缺口：{:?}",
        unit.classes
    );
}
/// 诊断（不 constante 进验收）：查语料级 `#FUNCTION[S/F]` 预扫是否收到几个实测缺失的名字。
/// 跑法：`$env:KOTERA_CORPUS=<corpus>\ERB; cargo test --test rust6_assign -- --ignored diag_user_funcs`。
#[test]
#[ignore]
fn diag_user_funcs_in_corpus() {
    let Ok(root) = std::env::var("KOTERA_CORPUS") else { return };
    let s = erbcc_rs::form_brace::scan(std::path::Path::new(&root)).expect("语料扫描应成功");
    for name in ["SLUR", "PRINT_CLIT", "BASE_TR", "CLOTHES_TR", "WEATHERDLC_EV15"] {
        println!("{name} -> {:?}", s.funcs.get(name));
    }
    println!("funcs={} vars={}", s.funcs.len(), s.vars.len());
}
/// 复现：`LOCALS = %BASE_TR(...)%` —— `% %` 内的用户字符串函数必须判 STR。
#[test]
fn percent_form_sees_user_string_function() {
    use erbcc_rs::args::{self, AssignInfo, SBuild};
    use erbcc_rs::expr::{LooseTables, OperandType};
    let (funcs, _ops) = tables();
    let loose = LooseTables::from_tables(&funcs).with_user_funcs(&[("BASE_TR".to_string(), OperandType::Str)]);
    let a = AssignInfo { dest_text: "LOCALS", op: "ASSIGNMENT" };
    let r = args::build_ast("SET", "SP_SET", "　%BASE_TR(NAME_BASE)%(%CALLNAME:C_ID%)", Some(&a), 1, &loose, &LexerConfig::default());
    assert!(matches!(r, SBuild::Ok(_)), "应可构造：{r:?}");
}