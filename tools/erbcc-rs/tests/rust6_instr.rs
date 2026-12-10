//! R-6（lane l06-instr）：InstructionStmt 四型参数体的结构化构造断言。
//!
//! 覆盖 SAVECHARA / SAVEDATA / SETIMAGELAYERL / DT_COLUMN_OPTIONS 四条语句的
//! args::build_ast 出口形状 —— 断言的是「参数记录种类 + 槽位次序 + 静态类型表」，
//! 即写侧 ErbcWriter.kt 的 ArgTag 逐字段落点：
//!
//! - SP_SAVECHARA ⇒ ExpressionArrayArgument（ArgTag.EXPRESSION_ARRAY = 3，
//!   ErbcWriter.kt:896 + :663-669；构造判据 ArgBuilders.kt:1458-1475）；
//! - SP_SAVEDATA ⇒ SpSaveDataArgument（ArgTag.SP_SAVE_DATA = 34，
//!   ErbcWriter.kt:1056-1059；判据 ArgBuilders.kt:724-729）；
//! - SP_SETIMAGELAYERL ⇒ ExpressionsArgument（ArgTag.EXPRESSIONS = 4，
//!   ErbcWriter.kt:897-913；类型表 = ArgBuilders.kt:486-491 的 LAYER_L_TYPES，
//!   判据 :501-510）；
//! - SP_DT_COLUMN_OPTIONS ⇒ SpDtColumnOptions（ArgTag.SP_DT_COLUMN_OPTIONS = 24，
//!   ErbcWriter.kt:1001-1013；判据 ArgBuilders.kt:1668-1700）。

use erbcc_rs::args::{build_ast, SArg, SBuild};
use erbcc_rs::expr::LooseTables;
use erbcc_rs::lexer::LexerConfig;
use erbcc_rs::stmt::FunctionTables;

fn loose() -> LooseTables {
    let ft: &'static FunctionTables = Box::leak(Box::new(
        FunctionTables::from_tsv(include_str!("data/funcodes.tsv")).unwrap(),
    ));
    LooseTables::from_tables(ft)
}

fn ast(code: &str, arg_type: &str, text: &str) -> SBuild {
    build_ast(code, arg_type, text, None, 1, &loose(), &LexerConfig::default())
}

fn arg_of(b: SBuild) -> SArg {
    match b {
        SBuild::Ok(a) => a.arg,
        SBuild::Skip => panic!("期望结构化参数，实际 Skip"),
        SBuild::Fail => panic!("期望结构化参数，实际 Fail"),
    }
}

// ---------------------------------------------------------------------------
// SAVECHARA：STR, STR, INT…（第 3 参起为角色号，常量须 0..=Int.MAX 且互不重复）
// ---------------------------------------------------------------------------

/// 两串 + 两个角色号：ExpressionArrayArgument 保留**全部**项（不截断）。
#[test]
fn save_chara_keeps_all_terms() {
    let a = arg_of(ast("SAVECHARA", "SP_SAVECHARA", r#""存档名", "层名", 1, 2"#));
    match a {
        SArg::ExprArray(terms) => {
            assert_eq!(terms.len(), 4, "SAVECHARA 项数 = 实参个数（ArgBuilders.kt:1475）");
            assert!(terms.iter().all(|t| t.is_some()), "四项都应是表达式");
        }
        other => panic!("SAVECHARA 应为 ExprArray，实际 {:?}", other),
    }
}

/// 只有两串（缺角色号）⇒ size < 3 分支（ArgBuilders.kt:1466-1470）。
#[test]
fn save_chara_requires_three_args() {
    assert!(matches!(ast("SAVECHARA", "SP_SAVECHARA", r#""a", "b""#), SBuild::Fail));
}

/// 角色号重复必须失败（ArgBuilders.kt:1471-1474 的重复判决）。
#[test]
fn save_chara_rejects_duplicate_ids() {
    assert!(matches!(ast("SAVECHARA", "SP_SAVECHARA", r#""a", "b", 3, 3"#), SBuild::Fail));
}

/// 一元负号不是「常量角色号」：-1 在两边都归约成 Unary 节点而非 IntLiteral
/// （Rust expr.rs:124 的 Expr::Unary；Kotlin constInt() 只认 IntLiteral，见
/// ParseSupport.kt:391），故 ArgBuilders.kt:1467 的「?: continue」直接跳过，
/// 该行**不判错**。本用例锁住这条忠实行为（< 0 判据只对真常量生效）。
#[test]
fn save_chara_skips_non_const_id() {
    match arg_of(ast("SAVECHARA", "SP_SAVECHARA", r#""a", "b", -1"#)) {
        SArg::ExprArray(terms) => assert_eq!(terms.len(), 3),
        other => panic!("SAVECHARA 应为 ExprArray，实际 {:?}", other),
    }
}

// ---------------------------------------------------------------------------
// SAVEDATA：INT, STR（checkTypes 至少 2 项，argAny=false）
// ---------------------------------------------------------------------------

/// SpSaveDataArgument(target=INT, strExpression=STR)：恰两槽、次序 = 目标在前。
#[test]
fn save_data_two_slots_target_first() {
    let a = arg_of(ast("SAVEDATA", "SP_SAVEDATA", r#"12, "存档名""#));
    match a {
        SArg::Opts { tag, items } => {
            // 34 = ArgTag.SP_SAVE_DATA（ErbcFormat.kt:232 表），写侧两个 internOpt
            // （ErbcWriter.kt:1056-1059）。
            assert_eq!(tag, 34);
            assert_eq!(items.len(), 2, "SpSaveDataArgument 恰两槽（Argument.kt:336）");
        }
        other => panic!("SAVEDATA 应为 Opts/tag 34，实际 {:?}", other),
    }
}

/// 只有 1 项 ⇒ size < 2 参数不足（ArgBuilders.kt:724-727）。
#[test]
fn save_data_requires_two_slots() {
    assert!(matches!(ast("SAVEDATA", "SP_SAVEDATA", "12"), SBuild::Fail));
}

// ---------------------------------------------------------------------------
// SETIMAGELAYERL：STR, INT x6, VOID —— 类型表 LAYER_L_TYPES，实参 > 8 静默截断
// ---------------------------------------------------------------------------

/// 4 个实参 ⇒ 类型表取前 4 项 [STR, INT, INT, INT]（线值 2/1/1/1），项数 = 4。
#[test]
fn set_image_layer_l_types_prefix() {
    let a = arg_of(ast("SETIMAGELAYERL", "SP_SETIMAGELAYERL", r#""sprite", 3, 10, 20"#));
    match a {
        SArg::Expressions(items) => {
            let types: Vec<u8> = items.iter().map(|(t, _)| *t).collect();
            // WireEnum.TYPE_STR = 2 / TYPE_INT = 1（ErbcFormat.kt），表头 ArgBuilders.kt:486-491。
            assert_eq!(types, vec![2, 1, 1, 1]);
            assert!(items.iter().all(|(_, e)| e.is_some()));
        }
        other => panic!("SETIMAGELAYERL 应为 Expressions，实际 {:?}", other),
    }
}

/// 9 个实参 ⇒ take(8)（ArgBuilders.kt:509），第 8 槽是 CM_ARRAY 的 VOID（线值 3）。
#[test]
fn set_image_layer_l_truncates_to_eight() {
    let text = r#""s", 1, 2, 3, 4, 5, 6, 7, 8, 9"#;
    let a = arg_of(ast("SETIMAGELAYERL", "SP_SETIMAGELAYERL", text));
    match a {
        SArg::Expressions(items) => {
            let types: Vec<u8> = items.iter().map(|(t, _)| *t).collect();
            assert_eq!(items.len(), 8, "槽数上限 = LAYER_L_TYPES.size = 8");
            assert_eq!(types, vec![2, 1, 1, 1, 1, 1, 1, 3]);
        }
        other => panic!("SETIMAGELAYERL 应为 Expressions，实际 {:?}", other),
    }
}

/// 第 1 槽必须 STR（ArgBuilders.kt:502-504 list[0]?.operandType != STR）。
#[test]
fn set_image_layer_l_rejects_int_first() {
    assert!(matches!(ast("SETIMAGELAYERL", "SP_SETIMAGELAYERL", "1, 2"), SBuild::Fail));
}

/// 第 2 槽「非空且非 STR」（ArgBuilders.kt:505-507）。
#[test]
fn set_image_layer_l_rejects_str_second() {
    assert!(matches!(ast("SETIMAGELAYERL", "SP_SETIMAGELAYERL", r#""s", "t""#), SBuild::Fail));
}

/// 少于 2 项 ⇒ NotEnoughArguments（ArgBuilders.kt:501）。
#[test]
fn set_image_layer_l_requires_two() {
    assert!(matches!(ast("SETIMAGELAYERL", "SP_SETIMAGELAYERL", r#""s""#), SBuild::Fail));
}

// ---------------------------------------------------------------------------
// DT_COLUMN_OPTIONS：DT, COL, 选项名, 值[, …]；选项名只认 default
// ---------------------------------------------------------------------------

/// 一档 default 选项：dt / column / 各一个值，选项列 = DT_DEFAULT(0)。
#[test]
fn dt_column_options_one_default() {
    let a = arg_of(ast("DT_COLUMN_OPTIONS", "SP_DT_COLUMN_OPTIONS", "0, 1, default, 5"));
    match a {
        // PERF-13 内存砖（2026-12-08）：宽载荷变体改存 `Box<DtColumnArg>`（见 `SArg` 的 KDoc）；
        // 判据面不变，只是从结构体模式改成解引用载荷再逐字段断言。
        SArg::DtColumn(b) => {
            assert!(b.dt.is_some(), "dt 槽是表达式位（ArgBuilders.kt:1684）");
            assert!(b.column.is_some(), "column 槽是表达式位（ArgBuilders.kt:1685）");
            // WireEnum.DT_DEFAULT = 0（ErbcFormat.kt），ErbcWriter.kt:1007-1009 逐选项写一字节。
            assert_eq!(b.cols, vec![0u8]);
            assert_eq!(b.exprs.len(), 1);
            assert!(b.exprs[0].is_some(), "default 选项必须带一个值表达式");
        }
        other => panic!("DT_COLUMN_OPTIONS 应为 DtColumn，实际 {:?}", other),
    }
}

/// 两档 default：选项列与值列表一一对应、并行增长（ArgBuilders.kt:1688-1698）。
#[test]
fn dt_column_options_two_defaults() {
    let a = arg_of(ast(
        "DT_COLUMN_OPTIONS",
        "SP_DT_COLUMN_OPTIONS",
        "2, 3, default, 7, default, 8",
    ));
    match a {
        SArg::DtColumn(b) => {
            assert_eq!(b.cols, vec![0u8, 0u8]);
            assert_eq!(b.exprs.len(), 2);
        }
        other => panic!("DT_COLUMN_OPTIONS 应为 DtColumn，实际 {:?}", other),
    }
}

/// 未知选项名 ⇒ 失败（DTOption 目前只有 DEFAULT，见 Argument.kt:256）。
#[test]
fn dt_column_options_rejects_unknown_option() {
    assert!(matches!(
        ast("DT_COLUMN_OPTIONS", "SP_DT_COLUMN_OPTIONS", "0, 1, bold, 5"),
        SBuild::Fail
    ));
}

/// 缺值时失败（选项名后面没有值表达式）。
#[test]
fn dt_column_options_requires_value() {
    assert!(matches!(
        ast("DT_COLUMN_OPTIONS", "SP_DT_COLUMN_OPTIONS", "0, 1, default"),
        SBuild::Fail
    ));
}

// ---------------------------------------------------------------------------
// 表接线：四条语句必须都被 instr_args 认领（否则回落 SBuild::Fail 记缺口）
// ---------------------------------------------------------------------------

/// instr_args::supported 双校验（码 + ArgType）对四型都应返回真。
#[test]
fn four_codes_are_claimed() {
    for (code, ty) in [
        ("SAVECHARA", "SP_SAVECHARA"),
        ("SAVEDATA", "SP_SAVEDATA"),
        ("SETIMAGELAYERL", "SP_SETIMAGELAYERL"),
        ("DT_COLUMN_OPTIONS", "SP_DT_COLUMN_OPTIONS"),
    ] {
        assert!(
            erbcc_rs::instr_args::supported(code, ty),
            "{} / {} 未被 instr_args 认领",
            code,
            ty
        );
    }
}
