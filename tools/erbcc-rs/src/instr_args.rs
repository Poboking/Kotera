//! 带参 InstructionStmt 全族接线（RUSTFULL-5H / lane instr-args）。
//!
//! 本模块只有三件东西：①「语句码 → funcodes.tsv 的 ArgType」表 [PLAIN_INSTR_ARGS]，
//! ②码/类型双校验（[supported_code] / [supported]），③把 family 层的参数构造转给
//! [crate::args]。
//!
//! 边界（波次契约划分）：输入族 INPUT / INPUTS / TINPUT* / BINPUT / TONEINPUTS /
//! SEQUENCEINPUT、无参族 WAIT / WAITANYKEY / DRAWLINE / CLEARLINE / REDRAW / FORCEWAIT /
//! REUSELASTLINE / AWAIT / DEBUGPRINT* / NOSKIP / DEBUGCLEAR 归 instr-noarg 路；R-6
//! （l06-instr）起存档 / 图层 / DT 列选项四型（SAVECHARA / SAVEDATA / SETIMAGELAYERL /
//! DT_COLUMN_OPTIONS）已按 `ArgBuilders.kt` 与 `ErbcWriter.kt` 的 `ArgTag` 表逐字段接入本表。
//!
//! 语义权威：
//! - Kotlin core-vm/src/main/kotlin/com/eratw/port/core/stmt/ArgBuilders.kt（构造判据）与
//!   core-vm/src/main/kotlin/com/eratw/port/core/code/ErbcWriter.kt:889-1142（参数记录字段序）；
//! - C# reference/emuera-cs/MinorShift.Emuera.GameProc.Function/ArgumentParser.cs 的
//!   *_ArgumentBuilder（逐族锚见 args.rs 各 *_ast 的 KDoc）。

use crate::args::{self, ArraySortArg, SArg, SBuild, SplitArg};
use crate::expr::LooseTables;
use crate::lexer::LexerConfig;

/// 本路接线的语句码与 funcodes.tsv 的 ArgType（双列：上游改表后码与类型不符即不接，
/// 不会静默落进错误分支）。
pub(crate) const PLAIN_INSTR_ARGS: &[(&str, &str)] = &[
    ("ADDCHARA", "INT_ANY"),
    ("ADDCOPYCHARA", "INT_ANY"),
    // ADDSPCHARA：与 ADDCHARA 同一个 ExpressionArrayArgument（ArgBuilders.kt:415-435，
    // FunctionCode.kt:175 的 INT_ANY）；语句池里的 code 串保留 ADDSPCHARA 原文，
    // 运行期据此还原 FunctionCode.ADDSPCHARA（OpcodeTable.kt:1195 的别名只折行情号 101）。
    ("ADDSPCHARA", "INT_ANY"),
    ("ALIGNMENT", "STR"),
    // ASSERT: 单整型表达式（FunctionCode.kt:182 的 INT_EXPRESSION）。
    ("ASSERT", "INT_EXPRESSION"),
    ("ARRAYCOPY", "SP_COPY_ARRAY"),
    ("ARRAYREMOVE", "SP_CONTROL_ARRAY"),
    ("ARRAYSHIFT", "SP_SHIFT_ARRAY"),
    ("ARRAYSORT", "SP_SORTARRAY"),
    // BAR：ArgBuilders.kt:682-688 三槽（值 / 最大 / 长度），写侧 ErbcWriter.kt:1003-1007
    // 三个 internOpt ⇒ ArgTag.SP_BAR=16。
    ("BAR", "SP_BAR"),
    // BARL 与 BAR 同参数形态（FunctionCode.kt:184-185；别名表 alias BARL 55 1 BAR 只折行情号）。
    ("BARL", "SP_BAR"),
    ("BEGIN", "STR"),
    // CALLTRAIN：单整型表达式（FunctionCode.kt:196 的 INT_EXPRESSION，
    // ArgBuilders.kt:361-412；写侧 ErbcWriter.kt:895 的 ArgTag.EXPRESSION）。
    ("CALLTRAIN", "INT_EXPRESSION"),
    ("CLEARBIT", "BIT_ARG"),
    ("CLEARTEXTBOX", "VOID"),
    ("COPYCHARA", "SP_SWAP"),
    ("CUSTOMDRAWLINE", "STR"),
    ("CVARSET", "SP_CVAR_SET"),
    ("DELCHARA", "INT_ANY"),
    ("DELDATA", "INT_EXPRESSION"),
    ("DISABLE_INPUT_MACRO", "VOID"),
    ("DOTRAIN", "INT_EXPRESSION"),
    ("DRAWLINEFORM", "FORM_STR"),
    // R-6（l06-instr）：`DT, COL, 选项名, 值[, …]`（`ArgBuilders.kt:1668-1700`）。
    ("DT_COLUMN_OPTIONS", "SP_DT_COLUMN_OPTIONS"),
    ("DUMPRAND", "VOID"),
    ("ENABLE_INPUT_MACRO", "VOID"),
    // ENCODETOUNI：单 FORM 串（`FunctionCode.kt:59` 的 FORM_STR_NULLABLE，与 THROW/PUTFORM 同形态），
    // 同时是内建函数（`BuiltinSymbols.kt:980` 的 SpGetInt 家族成员），语句位是 VARIABLE 类。
    ("ENCODETOUNI", "FORM_STR_NULLABLE"),
    ("FONTBOLD", "VOID"),
    ("FONTITALIC", "VOID"),
    ("FONTREGULAR", "VOID"),
    ("FONTSTYLE", "INT_EXPRESSION_NULLABLE"),
    ("HTML_PRINT", "SP_HTML_PRINT"),
    ("HTML_PRINTC", "SP_HTML_PRINT"),
    ("HTML_PRINTLC", "SP_HTML_PRINT"),
    ("HTML_TAGSPLIT", "SP_HTMLSPLIT"),
    ("INITRAND", "VOID"),
    // INPUTMOUSEKEY: EXPRESSIONS 项表（FunctionCode.kt:? 的 EXPRESSIONS；ArgBuilders.kt:64）。
    ("INPUTMOUSEKEY", "EXPRESSIONS"),
    ("INVERTBIT", "BIT_ARG"),
    ("LOADCHARA", "STR_EXPRESSION"),
    ("LOADDATA", "INT_EXPRESSION"),
    ("LOADGLOBAL", "VOID"),
    ("PICKUPCHARA", "INT_ANY"),
    ("PLAYBGM", "STR_EXPRESSION"),
    ("PLAYSOUND", "SP_HTML_PRINT"),
    ("POWER", "SP_POWER"),
    // PRINT_IMG: 三名槽 + 参数列（FunctionCode.kt:373 的 SP_PRINT_IMG）。
    ("PRINT_IMG", "SP_PRINT_IMG"),
    // PRINT_PALAM: 单整型表达式（FunctionCode.kt:376 的 INT_EXPRESSION）。
    ("PRINT_PALAM", "INT_EXPRESSION"),
    ("PRINTBUTTON", "SP_BUTTON"),
    ("PRINTBUTTONC", "SP_BUTTON"),
    ("PRINTBUTTONLC", "SP_BUTTON"),
    ("PRINTPLAIN", "STR_NULLABLE"),
    ("PRINTPLAINFORM", "FORM_STR_NULLABLE"),
    ("PRINT_RECT", "SP_PRINT_RECT"),
    ("PRINT_SPACE", "SP_PRINT_SPACE"),
    ("PUTFORM", "FORM_STR_NULLABLE"),
    ("RANDOMIZE", "INT_EXPRESSION_NULLABLE"),
    ("RESETBGCOLOR", "VOID"),
    ("RESETCOLOR", "VOID"),
    ("RESETDATA", "VOID"),
    ("RESET_STAIN", "INT_EXPRESSION"),
    // R-6（l06-instr）：两串 + 角色号（`ExpressionArrayArgument`）与 `int, str` 存档项。
    ("SAVECHARA", "SP_SAVECHARA"),
    ("SAVEDATA", "SP_SAVEDATA"),
    ("SAVEGLOBAL", "VOID"),
    // SAVENOS：结果写目标的存档槽数（`FunctionCode.kt:405` 的 SP_GETINT；`SpGetIntArgument`，
    // 写侧 `ErbcWriter.kt:1061` ArgTag 26）。
    ("SAVENOS", "SP_GETINT"),
    ("SETBGCOLOR", "SP_COLOR"),
    // SETBGMVOLUME（Rorona 16 处）：`FunctionCode.kt` 的 INT_EXPRESSION，与 SETSOUNDVOLUME 同形
    // （`opcodes.tsv` alias SETBGMVOLUME 189 0）。
    ("SETBGMVOLUME", "INT_EXPRESSION"),
    ("SETBIT", "BIT_ARG"),
    ("SETCOLOR", "SP_COLOR"),
    ("SETCOLORBYNAME", "STR"),
    ("SETFONT", "STR_EXPRESSION_NULLABLE"),
    // R-6（l06-instr）：8 槽 `ExpressionsArgument`（`ArgBuilders.kt:486-510`）。
    ("SETIMAGELAYERL", "SP_SETIMAGELAYERL"),
    ("SETSOUNDVOLUME", "INT_EXPRESSION"),
    // SORTCHARA: 排序键 + 方向（FunctionCode.kt:420 的 SP_SORTCHARA）。
    ("SORTCHARA", "SP_SORTCHARA"),
    ("SKIPDISP", "INT_EXPRESSION"),
    // SKIPLOG（eraOCG2 6 处）：`FunctionCode.kt:480` 的 INT_EXPRESSION；opcode 表 alias
    // SKIPLOG → 192 SKIPLOG（`tests/data/opcodes.tsv`），与 SKIPDISP 同一形态。
    ("SKIPLOG", "INT_EXPRESSION"),
    // PRINT_MARK（eraOCG2 1 处）：opcode 表把它当别名折到 PRINT_ABL（74，arity 2），
    // ArgType 仍是 INT_EXPRESSION（`FunctionCode.kt` 同形）⇒ 走同一构造器即可。
    ("PRINT_MARK", "INT_EXPRESSION"),
    ("SPLIT", "SP_SPLIT"),
    ("STOPBGM", "VOID"),
    ("STOPSOUND", "VOID"),
    // STRLEN: 单串表达式（FunctionCode.kt:426 的 STR_NULLABLE）。
    ("STRLEN", "STR_NULLABLE"),
    ("STRLENFORM", "FORM_STR_NULLABLE"),
    // STRLENFORMU（eraFL 9 处）：`funcodes.tsv:261` 的 ArgType 与 STRLENFORM 同为
    // `FORM_STR_NULLABLE`（`FunctionCode.kt` 同一构造器 ⇒ `ExpressionArgument(FormStringTerm)`
    // ⇒ ArgTag 2）。裸写 `STRLENFORMU %文字列%` 的 `%…%` 是 FORM 串，与 STRLENFORM 同路。
    ("STRLENFORMU", "FORM_STR_NULLABLE"),
    ("SWAP", "SP_SWAPVAR"),
    ("TEXT_BGC_OFF", "VOID"),
    ("TEXT_BGC_ON", "SP_SWAP"),
    ("THROW", "FORM_STR_NULLABLE"),
    ("TIMES", "SP_TIMES"),
    ("TOOLTIP_SETDELAY", "INT_EXPRESSION"),
    ("TOOLTIP_SETDURATION", "INT_EXPRESSION"),
    // TOOLTIP 字型/排列四型（eraFL `FL_INIT_TOOLCHIP` 各 1 处）：`funcodes.tsv:271-278`
    // 的 ArgType = INT_EXPRESSION / STR_EXPRESSION（与 SETFONT / SKIPDISP 同构造器，
    // `ArgBuilders` 的 INT_EXPRESSION / STR_EXPRESSION 两支 ⇒ 单 `ExpressionArgument`）。
    ("TOOLTIP_CUSTOM", "INT_EXPRESSION"),
    ("TOOLTIP_FORMAT", "INT_EXPRESSION"),
    ("TOOLTIP_SETFONT", "STR_EXPRESSION"),
    ("TOOLTIP_SETFONTSIZE", "INT_EXPRESSION"),
    ("TWAIT", "SP_SWAP"),
    ("VARSET", "SP_VAR_SET"),
    ("VARSIZE", "SP_VAR"),
];

/// 是否本路接线的语句码。
///
/// 按码判定、不按 ArgType：PRINTFORML 一类 FORM_STR_NULLABLE 的普通语句不在表里，若按类型
/// 放行会把 FORM 支持泛化到别的族，破坏 args::build_ast 对非本族语句的既有契约。
pub fn supported_code(code: &str) -> bool {
    PLAIN_INSTR_ARGS.iter().any(|(c, _)| *c == code)
}

/// 码 + 类型双校验：表内码的 ArgType 与 funcodes.tsv 不符即不接。
pub fn supported(code: &str, arg_type: &str) -> bool {
    PLAIN_INSTR_ARGS.iter().any(|(c, t)| *c == code && *t == arg_type)
}

/// 参数构造：全权委托 [args::build_ast]（instr_ast 门在其中，交由 args.rs 统一判据）。
pub fn build(
    code: &str,
    arg_type: &str,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    args::build_ast(code, arg_type, text, None, line, loose, cfg)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::args::{build_ast, SArg, SBuilt};
    use crate::expr::Expr;
    use crate::stmt::FunctionTables;

    fn tables() -> LooseTables {
        let ft: &'static FunctionTables = Box::leak(Box::new(
            FunctionTables::from_tsv(include_str!("../tests/data/funcodes.tsv")).unwrap(),
        ));
        LooseTables::from_tables(ft)
    }

    /// 表只收本路码：白名单里的码能过双列校验，非本族码（PRINTFORML / INPUT）一律不接。
    #[test]
    fn table_is_lane_scoped() {
        assert!(supported_code("SETBIT"));
        assert!(supported("SETBIT", "BIT_ARG"));
        assert!(supported("PRINTBUTTON", "SP_BUTTON"));
        assert!(!supported("PRINTBUTTON", "STR"));
        assert!(!supported_code("PRINTFORML"));
        assert!(!supported_code("INPUT"));
        // 计数随表扩张：72 是 SETBIT 一族的初值；l06 补入 SAVECHARA / SAVEDATA /
        // SETIMAGELAYERL / DT_COLUMN_OPTIONS 四码后为 76（每码一行，自校验用）。
        // 语句族补齐（BAR / CALLTRAIN / ADDSPCHARA）后为 79。
        // 2026-12-10 parity-3：补 SAVENOS（SP_GETINT）与 ENCODETOUNI（FORM_STR_NULLABLE）两码
        // ⇒ 86 + 2 = 88。
        // parity-3 第二波：再补 SKIPLOG / PRINT_MARK 两码 ⇒ 88 + 2 = 90。
        // parity-3 第三波：再补 SETBGMVOLUME ⇒ 90 + 1 = 91。
        // parity-4（VARI/VARS 定义腿收口）：补 STRLENFORMU（FORM_STR_NULLABLE）与
        // TOOLTIP_CUSTOM / TOOLTIP_FORMAT / TOOLTIP_SETFONT / TOOLTIP_SETFONTSIZE 四码
        // ⇒ 91 + 5 = 96。
        assert_eq!(PLAIN_INSTR_ARGS.len(), 96);
    }


    /// 语句族补齐（v5 波）：BAR / BARL / SORTCHARA / PRINT_IMG / ASSERT / STRLEN /
    /// PRINT_PALAM / INPUTMOUSEKEY 逐码认领，且四支结构化构造器落对 `SArg` 形状。
    /// 语义锚：`ArgBuilders.kt:682-688`（BAR）/ `:794-824`（SORTCHARA）/ `:1547-1581`（PRINT_IMG）/
    /// `:361-412`（INT_EXPRESSION）；写侧 `ErbcWriter.kt:1003-1007` / `:1127-1130` / `:1085-1091`。
    #[test]
    fn supplemented_statement_families_build() {
        let t = tables();
        let cfg = LexerConfig::default();
        for (code, ty) in [
            ("BAR", "SP_BAR"),
            ("BARL", "SP_BAR"),
            ("SORTCHARA", "SP_SORTCHARA"),
            ("PRINT_IMG", "SP_PRINT_IMG"),
            ("ASSERT", "INT_EXPRESSION"),
            ("STRLEN", "STR_NULLABLE"),
            ("PRINT_PALAM", "INT_EXPRESSION"),
            ("INPUTMOUSEKEY", "EXPRESSIONS"),
            ("CALLTRAIN", "INT_EXPRESSION"),
            ("ADDSPCHARA", "INT_ANY"),
        ] {
            assert!(supported_code(code), "{code} 应在带参族表里");
            assert!(supported(code, ty), "{code}/{ty} 类型双校验应命中");
        }
        // BAR：三槽，ArgTag 16。
        match build("BAR", "SP_BAR", "A, MAXBASE:1, 32", 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::Opts { tag: 16, ref items } => assert_eq!(items.len(), 3),
                other => panic!("BAR 应落 Opts{{16}}，实际 {other:?}"),
            },
            other => panic!("BAR 应构造成功，实际 {other:?}"),
        }
        assert!(matches!(build("BAR", "SP_BAR", "A, 1", 1, &t, &cfg), SBuild::Fail), "BAR 少于三槽失败");
        // BARL 与 BAR 同形。
        assert!(matches!(
            build("BARL", "SP_BAR", "A, 1, 32", 1, &t, &cfg),
            SBuild::Ok(SBuilt { arg: SArg::Opts { tag: 16, .. }, .. })
        ));
        // SORTCHARA：缺省键 NO:0 + 升序 1；BACK 2。
        match build("SORTCHARA", "SP_SORTCHARA", "", 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::SortChara { order, .. } => assert_eq!(order, 1),
                other => panic!("SORTCHARA 应落 SortChara，实际 {other:?}"),
            },
            other => panic!("SORTCHARA 裸写应成功，实际 {other:?}"),
        }
        match build("SORTCHARA", "SP_SORTCHARA", "BASE, BACK", 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::SortChara { order, .. } => assert_eq!(order, 2, "BACK = 降序 2"),
                other => panic!("SORTCHARA 应落 SortChara，实际 {other:?}"),
            },
            other => panic!("SORTCHARA BASE, BACK 应成功，实际 {other:?}"),
        }
        // PRINT_IMG：名 + 参数列（STR 位上 nameb）。
        match build("PRINT_IMG", "SP_PRINT_IMG", "\"chip\"", 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::PrintImg { params, nameb, .. } => {
                    assert!(params.is_none(), "单名无参数列 ⇒ NONE_REF");
                    assert!(nameb.is_none());
                }
                other => panic!("PRINT_IMG 应落 PrintImg，实际 {other:?}"),
            },
            other => panic!("PRINT_IMG 单名应成功，实际 {other:?}"),
        }
        match build("PRINT_IMG", "SP_PRINT_IMG", "\"a\", \"b\", 10, 20", 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::PrintImg { nameb, params, .. } => {
                    assert!(nameb.is_some(), "第 2 槽 STR ⇒ nameb");
                    assert_eq!(params.map(|v| v.len()), Some(2), "10/20 落参数列");
                }
                other => panic!("PRINT_IMG 应落 PrintImg，实际 {other:?}"),
            },
            other => panic!("PRINT_IMG 多名+参数应成功，实际 {other:?}"),
        }
        // CALLTRAIN：单表达式；ADDSPCHARA：项表。
        assert!(matches!(
            build("CALLTRAIN", "INT_EXPRESSION", "FLAG:1550", 1, &t, &cfg),
            SBuild::Ok(SBuilt { arg: SArg::Expr(Some(_)), .. })
        ));
        assert!(matches!(
            build("ADDSPCHARA", "INT_ANY", "NO:RESULT", 1, &t, &cfg),
            SBuild::Ok(SBuilt { arg: SArg::ExprArray(ref v), .. }) if v.len() == 1
        ));
        // INPUTMOUSEKEY：裸写 = 空项表（types=[INT] 不进盘）。
        assert!(matches!(
            build("INPUTMOUSEKEY", "EXPRESSIONS", "", 1, &t, &cfg),
            SBuild::Ok(SBuilt { arg: SArg::Expressions(ref v), .. }) if v.is_empty()
        ));
    }

    /// SETBIT：双实参 → 目标 + 位号列（ArgTag.BIT=7，ErbcWriter.kt:899-902）。
    #[test]
    fn setbit_builds_bit_argument() {
        let t = tables();
        let cfg = LexerConfig::default();
        match build_ast("SETBIT", "BIT_ARG", "FLAG, 1, 2", None, 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::Bit { ref bits, .. } => assert_eq!(bits.len(), 2),
                other => panic!("SETBIT 应落 Bit 参数体，实际 {other:?}"),
            },
            other => panic!("SETBIT 应构造成功，实际 {other:?}"),
        }
        assert!(matches!(
            build_ast("SETBIT", "BIT_ARG", "FLAG", None, 1, &t, &cfg),
            SBuild::Fail
        ));
    }

    /// PRINTBUTTON：串 + 串（含 @"" 表单形态）→ 两个 internOpt 槽（ArgTag.SP_BUTTON=17）。
    #[test]
    fn printbutton_builds_two_slots() {
        let t = tables();
        let cfg = LexerConfig::default();
        for text in ["\"[↑] \", \"w\"", "\"a\", @\"b\""] {
            match build_ast("PRINTBUTTON", "SP_BUTTON", text, None, 1, &t, &cfg) {
                SBuild::Ok(b) => match b.arg {
                    SArg::Opts { tag: 17, ref items } => assert_eq!(items.len(), 2),
                    other => panic!("PRINTBUTTON 应落 Opts{{17}} 参数体，实际 {other:?}"),
                },
                other => panic!("PRINTBUTTON {text} 应构造成功，实际 {other:?}"),
            }
        }
    }

    /// HTML_PRINT：空文本 = 参数不足；串 + 整常量落常量身份（Argument.kt:281-288）。
    #[test]
    fn html_print_const_identity() {
        let t = tables();
        let cfg = LexerConfig::default();
        assert!(matches!(
            build_ast("HTML_PRINT", "SP_HTML_PRINT", "", None, 1, &t, &cfg),
            SBuild::Fail
        ));
        match build_ast("HTML_PRINT", "SP_HTML_PRINT", "\"abc\", 1", None, 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(b.is_const);
                assert_eq!(b.const_str, "abc");
                assert_eq!(b.const_int, 1);
                assert!(matches!(b.arg, SArg::Opts { tag: 27, .. }));
            }
            other => panic!("HTML_PRINT 常量应构造成功，实际 {other:?}"),
        }
    }

    /// SPLIT / HTML_TAGSPLIT：目标数组只落名字，序号缺省 RESULT[0]
    /// （ErbcWriter.kt:1108-1115 / :1098-1102）。
    #[test]
    fn split_keeps_dest_name() {
        let t = tables();
        let cfg = LexerConfig::default();
        match build_ast("SPLIT", "SP_SPLIT", "\"a,b\", \",\", RESULTS", None, 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::Split(v) => {
                    let SplitArg { dest_name, num, .. } = *v;
                    assert_eq!(dest_name, "RESULTS");
                    assert!(matches!(num, Some(Expr::VarRef { name, .. }) if name == "RESULT"));
                }
                other => panic!("SPLIT 应落 Split 参数体，实际 {other:?}"),
            },
            other => panic!("SPLIT 应构造成功，实际 {other:?}"),
        }
        match build_ast("HTML_TAGSPLIT", "SP_HTMLSPLIT", "\"<a>\", RESULTS", None, 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::HtmlSplit(v) => assert_eq!(v.dest_name, "RESULTS"),
                other => panic!("HTML_TAGSPLIT 应落 HtmlSplit 参数体，实际 {other:?}"),
            },
            other => panic!("HTML_TAGSPLIT 应构造成功，实际 {other:?}"),
        }
    }

    /// ARRAYSORT：只有目标（无顶层逗号）⇒ ASCENDING + num1=0 + num2=null
    /// （ArgBuilders.kt:828-880，spec ArgumentParser.cs:697-800）。
    #[test]
    fn arraysort_single_target() {
        let t = tables();
        let cfg = LexerConfig::default();
        match build_ast("ARRAYSORT", "SP_SORTARRAY", "ARR", None, 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::ArraySort(v) => {
                    let ArraySortArg { sort, num1, num2, .. } = *v;
                    assert_eq!(sort, 1);
                    assert!(matches!(num1, Some(Expr::IntLiteral(0, ..))));
                    assert!(num2.is_none());
                }
                other => panic!("ARRAYSORT 应落 ArraySort 参数体，实际 {other:?}"),
            },
            other => panic!("ARRAYSORT 应构造成功，实际 {other:?}"),
        }
    }

    /// PRINT_RECT：4 槽 + px 后缀 ⇒ mixedList（ErbcWriter.kt:1088-1094）。
    #[test]
    fn print_rect_four_slots() {
        let t = tables();
        let cfg = LexerConfig::default();
        match build_ast("PRINT_RECT", "SP_PRINT_RECT", "1, 2, 3, 4 px", None, 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::PrintShape(ref params) => {
                    assert_eq!(params.len(), 4);
                    assert_eq!(params[3].1, true);
                    assert_eq!(params[0].1, false);
                }
                other => panic!("PRINT_RECT 应落 PrintShape 参数体，实际 {other:?}"),
            },
            other => panic!("PRINT_RECT 应构造成功，实际 {other:?}"),
        }
    }

    /// FORM 串子词里的**未知**标识符：宽松档把未知名字一律按 INT 变量 / INT 返回型收，
    /// 而 `%…%` 内要求串型（`StrForm.cs:272-349` / `FormStringTerm.kt:195-245`）⇒ 该语句
    /// 构造失败，与 Kotlin 腿的差异全部来自「缺 ERH `#DIM(S)` 声明表 + 用户 `#FUNCTION`
    /// 返回型」这一前端符号层缺口，不是参数构建器的语义错。已声明的串变量（`CSTR`）正常。
    #[test]
    fn form_sub_unknown_str_is_type_limited() {
        let t = tables();
        let cfg = LexerConfig::default();
        assert!(matches!(
            build_ast("THROW", "FORM_STR_NULLABLE", "%WEDDING_TYPE%", None, 1, &t, &cfg),
            SBuild::Fail
        ));
        assert!(matches!(
            build_ast("THROW", "FORM_STR_NULLABLE", "%CSTR:1%", None, 1, &t, &cfg),
            SBuild::Ok(_)
        ));
    }
}
