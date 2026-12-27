//! 无参 / 单表达式参数 `InstructionStmt` 族（RUSTFULL 波 · lane instr-noarg）。
//!
//! # 这一族在线性化里长什么样
//!
//! Kotlin `ErbProgramCompiler.compileOne` 里除 `CALLEVENT`（静态事件名走 `_CALL`，
//! `ErbProgramCompiler.kt:3590-3598`）之外**全部** `InstructionStmt` 都落
//! `compilePlainInstruction` → `marker(s)`：语句实例原样进语句池、参数记录随实例写、
//! 指令流只有一条 marker（`ErbProgramCompiler.kt:3599` + `:3609-3614`）。
//! 所以这一族的编译器工作**只有参数记录构造**：语义在语句层（`StatementExecutor`），
//! 编译器侧不得替它求值或折叠（契约 C3）。
//!
//! 本 lane 的几种参数形态（前三类直接复用参数层已实现、并与 Kotlin 逐字节对拍过的
//! 构造器 `args::build_stmt_with` / `args::build_ast`）：
//!
//! - [`Shape::Void`]：`ArgType.VOID`，写侧 `ArgTag.VOID` 且无载荷
//!   （`ErbcWriter.kt:894`）。语料里 `WAIT` / `DRAWLINE` / `FONTBOLD` 一族。
//! - [`Shape::Expr`]：单 `ExpressionArgument`（`ErbcWriter.kt:895`）。语料里
//!   `CLEARLINE` / `REDRAW` / `DEBUGPRINTFORML` 一族 —— 其中 `INT_EXPRESSION`
//!   与 `FORM_STR_NULLABLE` 的**省略实参**在原版是合法形态（`minArg=0`，
//!   `ArgBuilders.kt:362-374` / `:336-347`），空位补缺省项（`IntLiteral(0)` /
//!   `StrLiteral("")`）而不是 `VoidArgument`，这一点必须与 `VOID` 分开。
//!
//! - [`INPUT_CODES`]：`SP_INPUT(S)` / `SP_TINPUT(S)` 三/六槽位（`SpInputsArgument` /
//!   `SpTInputsArgument`，`Argument.kt:303` / `:394-402`）。这两族的 `SArg` 变体由本 lane
//!   追加（`args.rs` 的 `SpInputs` / `SpTInputs`），写侧 `ArgTag.SP_INPUTS`=29 /
//!   `SP_TINPUTS`=42（`ErbcWriter.kt:1034-1038` / `:1110-1117`）。
//!
//! 不在本 lane 的形态（`SP_BUTTON` / `BIT_ARG` / `SP_SPLIT` / `SP_HTML_PRINT` 等）
//! 需要各自的 `SArg` 变体，归带参族 lane；本模块对它们一律 [`SBuild::Fail`]，
//! 由 `family` 照原样记「未接族」，不静默丢弃。
use crate::args::{self, ArgBuild, ColorArg, SArg, SBuild, SBuilt};
use crate::expr::LooseTables;
use crate::lexer::LexerConfig;

/// 无参（`ArgType.VOID`）指令码：`funcodes.tsv` 里 `ArgType=VOID` 且以
/// `InstructionStmt` 出现的语句名。表只作**形状闸与文档**用 —— 判定仍以
/// `funcodes` 的 `arg_type` 为准（[`claims`] 的第一个条件），这样新增 `VOID` 码
/// 不会因为漏进常量表而静默掉覆盖。
pub const VOID_CODES: &[&str] = &[
    "CLEARTEXTBOX",
    "DEBUGCLEAR",
    "DISABLE_INPUT_MACRO",
    "DRAWLINE",
    "DUMPRAND",
    "ENABLE_INPUT_MACRO",
    "FONTBOLD",
    "FONTITALIC",
    "FONTREGULAR",
    "FORCEWAIT",
    "INITRAND",
    "LOADGLOBAL",
    "NOSKIP",
    "RESETBGCOLOR",
    "RESETDATA",
    "SAVEGLOBAL",
    "STOPBGM",
    "STOPSOUND",
    "TEXT_BGC_OFF",
    "WAIT",
    "WAITANYKEY",
];

/// 单表达式参数（`ExpressionArgument`）指令码：参数形态由 `ArgType` 决定，
/// 构造完全复用参数层；本表只表达「本 lane 接、不进带参族 lane」。
pub const EXPR_CODES: &[&str] = &[
    "ALIGNMENT",
    "AWAIT",
    "CLEARLINE",
    "CUSTOMDRAWLINE",
    "DEBUGPRINT",
    "DEBUGPRINTFORM",
    "DEBUGPRINTFORML",
    "DEBUGPRINTL",
    "DELDATA",
    "DOTRAIN",
    "DRAWLINEFORM",
    "FONTSTYLE",
    "LOADCHARA",
    "LOADDATA",
    "PLAYBGM",
    "PRINTPLAIN",
    "PRINTPLAINFORM",
    "PUTFORM",
    "RANDOMIZE",
    "REDRAW",
    "RESET_STAIN",
    "REUSELASTLINE",
    "SEQUENCEINPUT",
    "SETCOLORBYNAME",
    "SETFONT",
    "SETSOUNDVOLUME",
    "SKIPDISP",
    "STRLENFORM",
    // 语料里 `THROW "文本"` 直接在指令位出现（运行期进 `THROW` 分支），编译期只有
    // 一条 marker（`ErbProgramCompiler.kt:3599`；Kotlin 侧没有 ThrowStmt 子类，
    // 走的就是通用 `InstructionStmt`）。参数 `FORM_STR_NULLABLE` 与
    // `DEBUGPRINTFORML` 同形 ⇒ 同一条构造路径。
    "THROW",
    "TOOLTIP_SETDELAY",
    "TOOLTIP_SETDURATION",
];

/// `SpColorArgument`（`ArgTag.COLOR`）指令码：`SpColorArgument(r,g,b)` 或整值单参
/// （`ErbcWriter.kt:976-1000`）。该形态**不在** `lowerArgument` 的降级臂里
/// （`ErbProgramCompiler.kt:3023` 的 `else -> a`）⇒ 参数里的用户方法调用不降级，
/// 与 `family` 侧 `SArg::Color` 不降的口径一致。
pub const COLOR_CODES: &[&str] = &["SETBGCOLOR"];

/// `ExpressionArrayArgument`（`ArgTag.EXPRESSION_ARRAY`）指令码：`INT_ANY` 的可空项表，
/// 写侧 `exprListOptWire`（与 `RETURN` 的参数记录同一条序列化路径）。
/// 降级臂：`lowerArgument` 的 `ExpressionArrayArgument`（`ErbProgramCompiler.kt:2846-2849`）
/// ⇒ 项里的用户方法调用降级。
pub const EXPR_ARRAY_CODES: &[&str] = &["ADDCHARA", "ADDCOPYCHARA", "DELCHARA", "PICKUPCHARA"];

/// 输入族指令码：`SP_INPUT`（`INPUT` / `BINPUT`）与 `SP_INPUTS`（`INPUTS`）落
/// `SpInputsArgument(def, mouse, canSkip)`；`SP_TINPUT`（`TINPUT` / `TINPUTNF`）与
/// `SP_TINPUTS`（`TINPUTS` / `TINPUTSNF` / `TONEINPUTS`）落
/// `SpTInputsArgument(time, def, disp, timeout, mouse, canSkip)`
/// （`core-vm/src/jvmMain/kotlin/com/kotera/port/core/stmt/Argument.kt:303` / `:394-402`）。
/// 两族的参数类在 `lowerArgument` 里**都有降级臂**，故 `family` 的 Plain 发射臂会
/// 递归降级槽位里的用户方法调用。
pub const INPUT_CODES: &[&str] = &[
    "BINPUT",
    // wave/rustcover：`ONEBINPUT` / `ONEINPUT`（SP_INPUT）与 `BINPUTS` /
    // `ONEBINPUTS` / `ONEINPUTS`（SP_INPUTS）、`TONEINPUT`（SP_TINPUT）与既有
    // INPUT / INPUTS / TINPUT 共用同一组构造器（`ArgBuilders.kt:76-79`，写侧
    // `ErbcWriter.kt:1034-1038` / `:1110-1117`），逐码 ArgType 见 funcodes.tsv。
    "BINPUTS",
    "INPUT",
    "INPUTS",
    "ONEBINPUT",
    "ONEBINPUTS",
    "ONEINPUT",
    "ONEINPUTS",
    "TINPUT",
    "TINPUTNF",
    "TINPUTS",
    "TINPUTSNF",
    "TONEINPUT",
    "TONEINPUTS",
];

/// `SP_SWAP` 指令码：`SpSwapCharaArgument(x, y)` 两槽位
/// （`core-vm/src/jvmMain/kotlin/com/kotera/port/core/stmt/Argument.kt:383-386`；写侧
/// `ErbcWriter.kt:1100-1103` 两个 `internOpt`）。`COPYCHARA` 是唯一 nullable 的码
/// （`ArgBuilders.kt:73`），单参补 `null`。
pub const SWAP_CODES: &[&str] =
    &["COPYCHARA", "SWAPCHARA", "TEXT_BGC_ON", "TOOLTIP_SETCOLOR", "TWAIT"];

/// 参数形态（两者的指令流都是单 marker，区别只在参数记录）。
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Shape {
    /// `VoidArgument`（`ErbcWriter.kt:894`，`ArgTag.VOID`）。
    Void,
    /// 单 `ExpressionArgument`（`ErbcWriter.kt:895`，`ArgTag.EXPRESSION`）。
    Expr,
}

/// 本 lane 的认领判据（`family` 的分派钩子用它一处定去向）。
///
/// `arg_type == "VOID"` 即认领：`VOID` 语句**没有实参位**，不存在「带参的同码形态」，
/// 所以按类型判比按名单判更严密（名单漏一条就等于白丢覆盖）。
/// 其余按 [`EXPR_CODES`] 认领。
pub fn claims(code: &str, arg_type: &str) -> bool {
    if arg_type == "VOID" {
        return true;
    }
    EXPR_CODES.contains(&code)
        || COLOR_CODES.contains(&code)
        || EXPR_ARRAY_CODES.contains(&code)
        || INPUT_CODES.contains(&code)
        || SWAP_CODES.contains(&code)
}

/// `VoidArgument` 的结构化替身（`family::svoid` 同形：无 const 身份、无项）。
fn svoid() -> SBuilt {
    SBuilt { is_const: false, const_str: String::new(), const_int: 0, arg: SArg::Void }
}

/// 一条无参 / 单表达式 `InstructionStmt` 的参数记录。
///
/// 三态与参数层同口径：`Skip` = 参数原文含 FORM 子词且本版不量（调用方记账），
/// `Fail` = 参数形态不成立（调用方记「未接族」，**不拿失败当已支持**）。
pub fn build(
    code: &str,
    arg_type: &str,
    arg_text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    // `VOID`：余空只发告警、永不失败（`ArgBuilders.kt:188-198`），参数记录无载荷。
    if arg_type == "VOID" {
        return SBuild::Ok(svoid());
    }
    // 形状不属于「单可空项」的几条，参数层已有**结构化**构造器（与 dump 侧同源，
    // `args::build_ast`：`SP_COLOR` → `SArg::Color`（`args.rs:3731`）、
    // `SP_TIMES` → `SArg::Times`（`:3732`）、`SP_VAR_SET` → `SArg::VarSet`（`:3733`）、
    // `INT_ANY` → `SArg::ExprArray`（`:3696-3698`））。
    // 输入族另有两条结构化构造器（`args.rs` 的 `inputs_ast` / `t_inputs_ast`），
    // 与串化路径同判据；四个 `ArgType` 一起交给 `build_ast` 分流。
    if matches!(
        arg_type,
        "SP_COLOR"
            | "SP_TIMES"
            | "SP_VAR_SET"
            | "INT_ANY"
            | "SP_INPUT"
            | "SP_INPUTS"
            | "SP_TINPUT"
            | "SP_TINPUTS"
            | "SP_SWAP"
    ) {
        return args::build_ast(code, arg_type, arg_text, None, line, loose, cfg);
    }
    match args::build_stmt_with(code, arg_type, arg_text, None, line, loose, cfg) {
        // `VOID` 之外的两种落法：`ExpressionArgument`（含可空项）与（理论上）
        // `VoidArgument`。其余参数子类（`SpInputArgument` / `BitArgument` /
        // `SpButtonArgument` …）本 lane 没有可写的 `SArg` 变体 ⇒ `Fail`，交带参族。
        ArgBuild::Ok(b) => match b.class {
            "VoidArgument" => SBuild::Ok(svoid()),
            "ExpressionArgument" => SBuild::Ok(SBuilt {
                is_const: b.is_const,
                const_str: b.const_str,
                const_int: b.const_int,
                arg: SArg::Expr(b.term),
            }),
            _ => SBuild::Fail,
        },
        ArgBuild::Skip => SBuild::Skip,
        ArgBuild::Fail => SBuild::Fail,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::expr::{Expr, OperandType};
    use crate::stmt::FunctionTables;
    use crate::tables::OpcodeTable;
    use std::path::{Path, PathBuf};

    fn data(name: &str) -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data").join(name)
    }

    fn funcodes() -> FunctionTables {
        FunctionTables::from_tsv(&std::fs::read_to_string(data("funcodes.tsv")).unwrap()).unwrap()
    }

    fn opcodes() -> OpcodeTable {
        OpcodeTable::from_tsv(&std::fs::read_to_string(data("opcodes.tsv")).unwrap()).unwrap()
    }

    fn loose() -> LooseTables {
        LooseTables::from_tables(&funcodes())
    }

    fn cfg() -> LexerConfig {
        LexerConfig::default()
    }

    /// 基准：`WAIT` / `DRAWLINE` 一类 `VOID` 语句 → `VoidArgument`，无 const 身份。
    ///
    /// 对应基线产物里「语句记录 tag 1 + 参数记录 tag 1（`ArgTag.VOID`）」的那条 marker
    /// （`ErbcWriter.kt:894`），指令 op 取语句别名（`OpcodeTable.kt` 的 `StatementAlias`）。
    #[test]
    fn void_codes_build_void_argument() {
        let ft = funcodes();
        let l = loose();
        for code in VOID_CODES {
            let row = ft.code_by_name(code).unwrap_or_else(|| panic!("{code} 不在 funcodes"));
            assert_eq!(row.arg_type, "VOID", "{code} 的 ArgType 应为 VOID");
            assert!(claims(code, &row.arg_type), "{code} 属本 lane");
            match build(code, &row.arg_type, "", 1, &l, &cfg()) {
                SBuild::Ok(b) => {
                    assert_eq!(b.arg, SArg::Void, "{code} 的参数应为 VoidArgument");
                    assert!(!b.is_const, "{code} 的 VoidArgument 不置 isConst");
                }
                other => panic!("{code} 构造失败: {other:?}"),
            }
        }
    }

    /// 基准：空实参的 `INT_EXPRESSION` **补 `IntLiteral(0)`** 并置常量身份，
    /// 不是 `VoidArgument`（`ArgBuilders.kt:362-374`，`ArgumentParser.cs:1179-1208`）。
    /// `CLEARLINE` 这条正是基线里「参数记录 tag 2 + isConst」的形态。
    #[test]
    fn omitted_int_expression_defaults_to_literal_zero() {
        let l = loose();
        match build("CLEARLINE", "INT_EXPRESSION", "", 7, &l, &cfg()) {
            SBuild::Ok(b) => {
                assert_eq!(b.arg, SArg::Expr(Some(Expr::IntLiteral(0, -1, -1))));
                assert!(b.is_const);
                assert_eq!(b.const_int, 0);
                assert_eq!(b.const_str, "");
            }
            other => panic!("CLEARLINE 空参构造失败: {other:?}"),
        }
        // 字面实参：常量身份随构造（`ArgBuilders.kt:406-410`）；位置取字面量 token（行 7、列 0）。
        match build("CLEARLINE", "INT_EXPRESSION", "3", 7, &l, &cfg()) {
            SBuild::Ok(b) => {
                assert_eq!(b.arg, SArg::Expr(Some(Expr::IntLiteral(3, 7, 0))));
                assert!(b.is_const);
                assert_eq!(b.const_int, 3);
            }
            other => panic!("CLEARLINE 3 构造失败: {other:?}"),
        }
    }

    /// 基准：`FORM_STR_NULLABLE` 的空实参折 `StrLiteral("")` + `isConst`/`constStr`
    /// （`ArgBuilders.kt:336-347`）；`EXPRESSION_NULLABLE` 的空实参是
    /// `ExpressionArgument(null)` + `isConst`（`ArgBuilders.kt:349-359`，写侧 `NONE_REF`）。
    #[test]
    fn nullable_single_expression_shapes() {
        let l = loose();
        match build("REUSELASTLINE", "FORM_STR_NULLABLE", "", 9, &l, &cfg()) {
            SBuild::Ok(b) => {
                assert_eq!(b.arg, SArg::Expr(Some(Expr::StrLiteral(String::new(), -1, -1))));
                assert!(b.is_const);
                assert_eq!(b.const_str, "");
            }
            other => panic!("REUSELASTLINE 空参构造失败: {other:?}"),
        }
        match build("AWAIT", "EXPRESSION_NULLABLE", "", 9, &l, &cfg()) {
            SBuild::Ok(b) => {
                assert_eq!(b.arg, SArg::Expr(None), "空实参 → ExpressionArgument(null)");
                assert!(b.is_const);
            }
            other => panic!("AWAIT 空参构造失败: {other:?}"),
        }
    }

    /// 表单串族：`DEBUGPRINTFORML` 的常量表单折 `StrLiteral`、带子词的留 `FormStringTerm`
    /// （`ArgBuilders.kt:296-334`，写侧 `internOpt(term)`）。
    #[test]
    fn form_string_codes_keep_const_and_form_shapes() {
        let l = loose();
        match build("DEBUGPRINTFORML", "FORM_STR_NULLABLE", "abc", 3, &l, &cfg()) {
            SBuild::Ok(b) => {
                assert_eq!(b.arg, SArg::Expr(Some(Expr::StrLiteral("abc".into(), -1, -1))));
                assert!(b.is_const);
                assert_eq!(b.const_str, "abc");
            }
            other => panic!("DEBUGPRINTFORML 常量表单失败: {other:?}"),
        }
        match build("DEBUGPRINTFORML", "FORM_STR_NULLABLE", "a{X}b", 3, &l, &cfg()) {
            SBuild::Ok(b) => {
                assert!(!b.is_const, "带子词的表单不是常量");
                match b.arg {
                    SArg::Expr(Some(e)) => assert_eq!(e.operand_type(), OperandType::Str),
                    other => panic!("期望 ExpressionArgument(FormStringTerm)，实际 {other:?}"),
                }
            }
            other => panic!("DEBUGPRINTFORML 表单子词失败: {other:?}"),
        }
    }

    /// 颜色形态：`SETBGCOLOR` 的参数是 `SpColorArgument`（`ArgTag.COLOR`），
    /// 三参给分量（`ErbcWriter.kt:976-1000`）；整值单参走 `rgb` 位。
    /// 该形态不得被认成 `ExpressionArgument`（写侧 tag 不同 ⇒ 硬差异）。
    #[test]
    fn color_codes_build_sp_color_argument() {
        let l = loose();
        // 三分量形态：`SETBGCOLOR 1,2,3` → `SpColorArgument(r,g,b)`，整值位为空
        // （`Argument.kt:239` 的三参构造器，写侧四个 `internOpt`）。
        match build("SETBGCOLOR", "SP_COLOR", "1,2,3", 5, &l, &cfg()) {
            SBuild::Ok(b) => match b.arg {
                SArg::Color(v) => {
                    let ColorArg { rgb, r, g, b } = *v;
                    assert!(rgb.is_none(), "分量形态不应占用整值位");
                    assert!(r.is_some() && g.is_some() && b.is_some(), "三分量应各就位");
                }
                other => panic!("SETBGCOLOR 参数应为 SpColorArgument，实际 {other:?}"),
            },
            other => panic!("SETBGCOLOR 构造失败: {other:?}"),
        }
        // 整值形态：`SETBGCOLOR RGB(1,2,3)` —— 单参装 `RGB(...)` 调用节点（`Argument.kt:238`），
        // 运行期由内建 `RGB` 求值；编译期不得替它拆成三分量。
        match build("SETBGCOLOR", "SP_COLOR", "RGB(1,2,3)", 5, &l, &cfg()) {
            SBuild::Ok(b) => match b.arg {
                SArg::Color(v) => {
                    let ColorArg { rgb, r, g, b } = *v;
                    assert!(rgb.is_some(), "整值形态应占整值位");
                    assert!(r.is_none() && g.is_none() && b.is_none(), "整值形态三分量位应为空");
                }
                other => panic!("SETBGCOLOR 整值参数应为 SpColorArgument，实际 {other:?}"),
            },
            other => panic!("SETBGCOLOR RGB(...) 构造失败: {other:?}"),
        }
    }

    /// `INT_ANY`（`ExpressionArrayArgument`）：`DELCHARA` 一项、`ADDCHARA` 多项都落
    /// 可空项表（`ArgBuilders.kt:414-435`），与 `RETURN` 同一条序列化路径。
    #[test]
    fn int_any_codes_build_expr_array() {
        let l = loose();
        match build("DELCHARA", "INT_ANY", "3", 6, &l, &cfg()) {
            SBuild::Ok(b) => match b.arg {
                SArg::ExprArray(v) => assert_eq!(v.len(), 1, "DELCHARA 单参"),
                other => panic!("DELCHARA 参数应为 ExpressionArrayArgument，实际 {other:?}"),
            },
            other => panic!("DELCHARA 构造失败: {other:?}"),
        }
        match build("PICKUPCHARA", "INT_ANY", "", 6, &l, &cfg()) {
            // 空实参：`intAny` 的 minArg=0、`argAny` 但 `code != RETURN` ⇒ 原版判缺参
            // （`ArgBuilders.kt:414-435` 的 `fail(MissingArg)`）⇒ 本侧必须同样失败。
            SBuild::Fail => {}
            other => panic!("PICKUPCHARA 空参应失败，实际 {other:?}"),
        }
    }

    /// `THROW` 走通用指令位（Kotlin 无 ThrowStmt 子类），参数 `FORM_STR_NULLABLE`
    /// 与 `DEBUGPRINTFORML` 同形：常量串折 `StrLiteral`。
    #[test]
    fn throw_uses_form_string_shape() {
        let l = loose();
        match build("THROW", "FORM_STR_NULLABLE", "boom", 8, &l, &cfg()) {
            SBuild::Ok(b) => {
                assert_eq!(b.arg, SArg::Expr(Some(Expr::StrLiteral("boom".into(), -1, -1))));
                assert!(b.is_const);
                assert_eq!(b.const_str, "boom");
            }
            other => panic!("THROW 常量串构造失败: {other:?}"),
        }
    }

    /// 码位闸：本 lane 每个码都必须能查到语句别名，否则发射层 `ops.alias` 返回
    /// `Err("指令表缺语句别名")` 整个函数判失败（`family.rs` 的 Plain 臂）。
    #[test]
    fn lane_codes_all_have_statement_alias() {
        let ops = opcodes();
        for code in VOID_CODES
            .iter()
            .chain(EXPR_CODES.iter())
            .chain(COLOR_CODES.iter())
            .chain(EXPR_ARRAY_CODES.iter())
            .chain(INPUT_CODES.iter())
            .chain(SWAP_CODES.iter())
        {
            let a = ops.alias(code).unwrap_or_else(|| panic!("指令表缺语句别名: {code}"));
            assert!(a.opcode > 0, "{code} 的 opcode 应为正");
        }
    }

    /// `SP_SWAP` 族（`TWAIT` / `SWAPCHARA` / `COPYCHARA` / `TEXT_BGC_ON` /
    /// `TOOLTIP_SETCOLOR`）：参数体是 `ArgTag.SP_SWAP`=40 的两个 `internOpt` 槽
    /// （`ErbcWriter.kt:1100-1103`；基准 `ArgumentParser.cs:1390-1428`）。
    ///
    /// 集成树里这条参数类型由 instr-args 先认领（`args::build_ast` 开头的
    /// `instr_args::supported_code`），本 lane 只负责把码认领进 build 分派并转交。
    #[test]
    fn swap_codes_route_to_sp_swap_argument() {
        let l = loose();
        assert!(
            matches!(build("TWAIT", "SP_SWAP", "100, 0", 3, &l, &cfg()), SBuild::Ok(_)),
            "TWAIT 两参应构造成功（ArgBuilders.kt:691-697）"
        );
        assert!(
            matches!(build("TWAIT", "SP_SWAP", "100", 3, &l, &cfg()), SBuild::Fail),
            "非 nullable 的 TWAIT 单参必须失败（ArgBuilders.kt:694-696）"
        );
        assert!(
            matches!(build("SWAPCHARA", "SP_SWAP", "1, \"a\"", 3, &l, &cfg()), SBuild::Fail),
            "两项都必须 INT（ArgBuilders.kt:693 的 checkTypes）"
        );
    }
    /// 带参族码不得被本 lane 误认领（`BIT_ARG` / `SP_BUTTON` / `SP_SPLIT` 等需要各自的
    /// `SArg` 变体）；输入族（`INPUT_CODES`）与 `SP_SWAP` 族（`SWAP_CODES`）已落盘，不在此列。
    #[test]
    fn arg_bearing_codes_are_not_claimed() {
        let ft = funcodes();
        for code in ["SETBIT", "PRINTBUTTON", "SPLIT", "VARSET", "SWAP"] {
            let row = ft.code_by_name(code).unwrap();
            assert!(!claims(code, &row.arg_type), "{code}（{}）不属本 lane", row.arg_type);
            assert_eq!(
                format!("{:?}", build(code, &row.arg_type, "0", 1, &loose(), &cfg())),
                "Fail",
                "{code} 未认领时不应静默成功"
            );
        }
    }
}
