//! 参数构建层（P2-2b / B1 批）：`ArgBuilders` 的单表达式与常量族。
//!
//! 本版只移植 `ArgType` ∈ {VOID, EXPRESSION(_NULLABLE), INT_EXPRESSION(_NULLABLE),
//! STR(_NULLABLE), KEYWORD}（全语料约占 62% 的语句），其余批次（PRINT / CASE / INT_ANY /
//! SP_*）见 CONTRACT-RUSTFULL §6.13 的 B2..B6。
//!
//! 错误面**只比分类、不比文案**：官方的错误文本来自 `LangKey` 资源表，需要单独建表才能逐字可比，
//! 属语义面（方案 1）。夹具因此只落 `F`（该参数构造成立/不成立）而不落错误文本。
use crate::expr::{self, Expr, LooseTables, OperandType, Resolver, VarInfo};
use crate::lexer::{flag, CharStream, ErbLexer, FormEnd, LexEnd, LexerConfig, OperatorCode, StrEnd, TokKind, Token};
use crate::stmt::FunctionTables;

/// 一次参数构造的结果。
pub enum ArgBuild {
    /// 构造成功。
    Ok(BuiltArg),
    /// 构造失败（对应 Kotlin `StmtParseException`）。
    Fail,
    /// 本版不量（参数原文含 FORM_STRING 词法 token）。
    Skip,
}

/// 构造成功的参数（只覆盖 B1 批会产生的两个 `Argument` 子类）。
pub struct BuiltArg {
    /// `VoidArgument` / `ExpressionArgument`（Kotlin 夹具落 `::class.simpleName`）。
    pub class: &'static str,
    /// `Argument.shape`（Kotlin 侧返回的是 `ArgType`：`VOID` 或 `EXPRESSION`）。
    pub shape: &'static str,
    pub is_const: bool,
    /// Kotlin `Argument.constStr` 是非空字段，缺省空串。
    pub const_str: String,
    /// Kotlin `Argument.constInt` 是非空字段，缺省 0。
    pub const_int: i64,
    /// `ExpressionArgument.term`（`None` 对应原版的可空形态，夹具落 `-`）。
    pub term: Option<Expr>,
    /// 多值参数（`SpPrintVArgument` 一类没有单 term 的参数）的夹具正文，优先于 `term`。
    pub multi: Option<String>,
}

enum PopTerms {
    Terms(Vec<Option<Expr>>),
    /// 解析失败（对应 Kotlin `popTerms` 抛异常 → `ArgBuilders.create` 折成 `StmtParseException`）。
    Fail,
}

/// 参数原文 → `popTerms` 结果（`ParseSupport.kt:298` 的 `reduceArguments(EoL)`）。
///
/// FORM 词法 token（`@"…"`）在此与普通表达式同路，**不做预闸**：Kotlin `popTerms` 经
/// `ParseSupport.kt:210` 把 `Token.FormStr` 映射成 `FORM_STRING` 表达式 token，表达式层
/// `Parser.kt:355-360` 恒构 `FormStringTerm`；`@"…"` 内的 `%…%` / `{…}` / `\@…\@` 照样
/// 按 FORM 展开（C# `LexicalAnalyzer.cs:886-903` → `AnalyseFormattedString` `:1073-1229`）。
/// 故 `RETURNF @"…"` / `PRINTS @"…"` / `CALL F(@"…")` 的实参一律解析成 [`Expr::Form`]，
/// 去留交给调用方的类型闸；只有子词解析失败才落 [`PopTerms::Fail`]。
fn pop_terms(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> PopTerms {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => t,
        Err(_) => return PopTerms::Fail,
    };
    let mut p = expr::ExprParser::new(&tokens, loose);
    match p.reduce_arguments(expr::ArgsEnd::Eol) {
        Ok(v) => PopTerms::Terms(v),
        Err(_) => PopTerms::Fail,
    }
}

fn const_int_of(term: &Option<Expr>) -> Option<i64> {
    match term {
        Some(Expr::IntLiteral(v, ..)) => Some(*v),
        _ => None,
    }
}

/// 按 `ArgType` 构造参数。`arg_type` 取 `funcodes.tsv` 的 `code` 段（`FunctionCode.argType`）；
/// `code_name` 只给 PRINT 家族用（它的参数形态编在**语句名后缀**里，不走 `argType` 直分）。
///
/// 赋值（`SP_SET` 族）另有左值面，走 [`build_stmt`]。
pub fn build(code_name: &str, arg_type: &str, arg_text: &str, line: i32, loose: &LooseTables) -> ArgBuild {
    build_with(code_name, arg_type, arg_text, line, loose, &LexerConfig::default())
}

/// 带真配置的入口：`cfg` 决定全角空格与三连记号的判法（`ConfigData.cs:101`/`:116`）。
pub fn build_with(
    code_name: &str,
    arg_type: &str,
    arg_text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> ArgBuild {
    build_stmt_with(code_name, arg_type, arg_text, None, line, loose, cfg)
}

/// 带语句层现场的参数构造：赋值族需要 [`AssignInfo`]（左值词列 + 运算符），其余类型忽略它。
pub fn build_stmt(
    code_name: &str,
    arg_type: &str,
    arg_text: &str,
    assign: Option<&AssignInfo<'_>>,
    line: i32,
    loose: &LooseTables,
) -> ArgBuild {
    build_stmt_with(code_name, arg_type, arg_text, assign, line, loose, &LexerConfig::default())
}

/// 带真配置的 [`build_stmt`]（赋值族走 `set` 族，词法同样吃 `cfg`）。
pub fn build_stmt_with(
    code_name: &str,
    arg_type: &str,
    arg_text: &str,
    assign: Option<&AssignInfo<'_>>,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> ArgBuild {
    // `dispatch` 的赋值族（`ArgBuilders.kt:69`）：SP_SET / SP_SET_ARRAY / SP_SETS / SP_SETS_ARRAY。
    if matches!(arg_type, "SP_SET" | "SP_SET_ARRAY" | "SP_SETS" | "SP_SETS_ARRAY") {
        return match assign {
            Some(a) => set(a, arg_text, line, loose, cfg),
            // 没有左值就是「赋值语句缺少左值」（`ArgBuilders.kt:1772`）。
            None => ArgBuild::Fail,
        };
    }
    build_inner(code_name, arg_type, arg_text, line, loose, cfg)
}

fn build_inner(
    code_name: &str,
    arg_type: &str,
    arg_text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> ArgBuild {
    // PRINT 家族（全语料 128 万条 = 38%）：参数形态由后缀决定（`PrintSpec.kt:44-125`）。
    if arg_type == "PRINT" {
        return match print_kind(code_name) {
            None => ArgBuild::Fail,
            // FORM 串：常量形态折 `StrLiteral`（CMP-51）；带 `%…%`/`{…}`/`\@…\@` 子词的
            // 走 `FormStringTerm`（P2-2c）。空实参按 Kotlin 的 `FORM_STR_NULLABLE` 落空串常量
            // （`ArgBuilders.kt:313-319`）—— nullable 必须随形态给真，否则 `PRINTFORM` / `PRINTFORML`
            // 的空参数会被判失败而让整函数不可覆盖。
            Some(PrintKind::FormStrNullable) => form_str(code_name, arg_text, line, true, loose, cfg),
            Some(PrintKind::PrintV) => print_v(arg_text, line, loose, cfg),
            Some(PrintKind::StrExpr) => str_expr(arg_text, line, loose, false, cfg),
            Some(PrintKind::StrNullable) => ArgBuild::Ok(BuiltArg {
                class: "ExpressionArgument",
                shape: "EXPRESSION",
                is_const: true,
                const_str: arg_text.to_string(),
                const_int: 0,
                term: Some(Expr::StrLiteral(arg_text.to_string(), -1, -1)),
                multi: None,
            }),
        };
    }

    // CASE：分支集合（`ArgBuilders.case`，`ArgBuilders.kt:1706-1764`）。
    if arg_type == "CASE" {
        return case(arg_text, line, loose, cfg);
    }

    // VOID：余空只发告警，永不失败（`ArgBuilders.kt:279-284`）。
    if arg_type == "VOID" {
        return ArgBuild::Ok(BuiltArg {
            class: "VoidArgument",
            shape: "VOID",
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            term: None,
            multi: None,
        });
    }

    // STR / KEYWORD / STR_NULLABLE：原文直取，不裁剪（`ArgBuilders.kt:287-294`）。
    if matches!(arg_type, "STR" | "KEYWORD" | "STR_NULLABLE") {
        if arg_text.is_empty() && arg_type != "STR_NULLABLE" {
            return ArgBuild::Fail;
        }
        return ArgBuild::Ok(BuiltArg {
            class: "ExpressionArgument",
            shape: "EXPRESSION",
            is_const: true,
            const_str: arg_text.to_string(),
            const_int: 0,
            term: Some(Expr::StrLiteral(arg_text.to_string(), -1, -1)),
            multi: None,
        });
    }

    // 非 PRINT 家族但同形态的类型（全语料 12 个码：`LOADCHARA`/`PLAYBGM` 等 STR_EXPRESSION，
    // 以及 `SP_PRINTV` 直给的情况）。与上面的 PRINT 分支共用同一批构造函数。
    if arg_type == "SP_PRINTV" {
        return print_v(arg_text, line, loose, cfg);
    }
    if matches!(arg_type, "STR_EXPRESSION" | "STR_EXPRESSION_NULLABLE") {
        return str_expr(arg_text, line, loose, arg_type == "STR_EXPRESSION_NULLABLE", cfg);
    }
    // FORM 串族（`PRINTFORM` 与 `PUTFORM`/`DATAFORM` 一类）：常量形态本批直接折 `StrLiteral`。
    if matches!(arg_type, "FORM_STR" | "FORM_STR_NULLABLE") {
        return form_str(code_name, arg_text, line, arg_type == "FORM_STR_NULLABLE", loose, cfg);
    }
    // INT_ANY：可变个数的整型实参（`ArgBuilders.kt:415-435`，`ExpressionArrayArgument`）。
    if arg_type == "INT_ANY" {
        return int_any(code_name, arg_text, line, loose, cfg);
    }

    // B7e：词列/切词层五族（约 22 行）。
    match arg_type {
        "SP_VAR" => return var_size(arg_text, line, loose, cfg),
        "SP_SORTARRAY" => return sort_array(arg_text, line, loose, cfg),
        "SP_PRINT_RECT" => return print_shape(4, arg_text, line, loose, cfg),
        "SP_PRINT_SPACE" => return print_shape(1, arg_text, line, loose, cfg),
        "SP_DT_COLUMN_OPTIONS" => return dt_column_options(arg_text, line, loose, cfg),
        _ => {}
    }

    // B7d：TINPUT 族 / 幂 / HTML 切分 / 角色存档 / 存盘 / 图层（约 65 行）。
    match arg_type {
        "SP_TINPUT" => return t_input(false, arg_text, line, loose, cfg),
        "SP_TINPUTS" => return t_input(true, arg_text, line, loose, cfg),
        "SP_POWER" => return power(arg_text, line, loose, cfg),
        "SP_HTMLSPLIT" => return html_split(arg_text, line, loose, cfg),
        "SP_SAVECHARA" => return save_chara(arg_text, line, loose, cfg),
        "SP_SAVEDATA" => return save_data(arg_text, line, loose, cfg),
        "SP_SETIMAGELAYERL" => return set_image_layer_l(arg_text, line, loose, cfg),
        _ => {}
    }

    // B7c：串数据 / 交换 / 切分 / 数组三族 / HTML 打印 / 方法调用（约 2,081 行）。
    match arg_type {
        "VAR_STR" => return var_str(arg_text, line, loose, cfg),
        "SP_SWAP" => return swap(arg_text, line, loose, cfg),
        "SP_SWAPVAR" => return swap_var(arg_text, line, loose, cfg),
        "SP_SPLIT" => return split(arg_text, line, loose, cfg),
        "SP_CONTROL_ARRAY" => return control_array(arg_text, line, loose, cfg),
        "SP_SHIFT_ARRAY" => return shift_array(code_name, arg_text, line, loose, cfg),
        "SP_COPY_ARRAY" => return copy_array(arg_text, line, loose, cfg),
        "SP_HTML_PRINT" => return html_print(arg_text, line, loose, cfg),
        "METHOD" => return method(code_name, arg_text, line, loose, cfg),
        _ => {}
    }

    // B7b：打印数据 / 输入 / 按钮三族（6,393 行）。
    match arg_type {
        "VAR_INT" => return var_int(arg_text, line, loose, cfg),
        "SP_INPUT" => return sp_input(arg_text, line, loose, cfg),
        "SP_BUTTON" => return button(arg_text, line, loose, cfg),
        _ => {}
    }

    // P2-2c：FORM 串族（`SP_CALLFORM` / `SP_CALLFORMF` / `SP_INPUTS`，约 1,881 行）。
    match arg_type {
        "SP_CALLFORM" => return call(arg_text, false, true, code_name, line, loose, cfg),
        "SP_CALLFORMF" => return call(arg_text, true, true, code_name, line, loose, cfg),
        "SP_INPUTS" => return sp_inputs(arg_text, line, loose, cfg),
        _ => {}
    }

    // B7a：位操作 / 变量赋值三族（4,543 行）。
    match arg_type {
        "BIT_ARG" => return bit_arg(arg_text, line, loose, cfg),
        "SP_VAR_SET" => return var_set(arg_text, line, loose, cfg),
        "SP_CVAR_SET" => return c_var_set(arg_text, line, loose, cfg),
        _ => {}
    }

    // B6：颜色 / 循环 / 次数（36,123 行）。
    match arg_type {
        "SP_COLOR" => return color(arg_text, line, loose, cfg),
        "SP_FOR_NEXT" => return for_next(arg_text, line, loose, cfg),
        "SP_TIMES" => return times(arg_text, line, loose, cfg),
        _ => {}
    }

    // B5：CALL 族（`ArgBuilders.kt:82-85` 与 `:110` 的分派）。`CALLFORM` 族要 `FormStringTerm`
    // （P2-2c 整族 1,590 行一次性收），此处只认静态名四型。
    match arg_type {
        "SP_CALL" => return call(arg_text, false, false, code_name, line, loose, cfg),
        "SP_CALLF" => return call(arg_text, true, false, code_name, line, loose, cfg),
        "SP_CALLCSHARP" => return call_sharp(arg_text, line, loose, cfg),
        "SP_CALLSTR" => return call_str(arg_text, line, loose, cfg),
        _ => {}
    }

    let nullable = arg_type.ends_with("_NULLABLE");    let terms = match pop_terms(arg_text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };

    match arg_type {
        "EXPRESSION" | "EXPRESSION_NULLABLE" => {
            // types = [VOID] ⇒ 不做类型检查；非 nullable 时 list.size < 1 即「参数不足」。
            if !nullable && terms.is_empty() {
                return ArgBuild::Fail;
            }
            // 多余参数只发告警（`tooMany`），取第一个。
            let first = terms.into_iter().next();
            // 空槽位（`IF A, , B` 里的第二个）只要槽位类型非 null 就是「无法识别」，
            // `typeof(void)` 也不例外（CMP-47，`ArgBuilders.kt:230-233`）。
            if matches!(first, Some(None)) {
                return ArgBuild::Fail;
            }
            let term = first.flatten();
            if term.is_none() {
                return ArgBuild::Ok(BuiltArg {
                    class: "ExpressionArgument",
                    shape: "EXPRESSION",
                    is_const: true,
                    const_str: String::new(),
                    const_int: 0,
                    term: None,
                    multi: None,
                });
            }
            ArgBuild::Ok(BuiltArg {
                class: "ExpressionArgument",
                shape: "EXPRESSION",
                is_const: false,
                const_str: String::new(),
                const_int: 0,
                term,
                multi: None,
            })
        }
        "INT_EXPRESSION" | "INT_EXPRESSION_NULLABLE" => {
            let first = terms.into_iter().next();
            if matches!(first, Some(None)) {
                return ArgBuild::Fail;
            }
            let term = first.flatten();
            if let Some(t) = &term {
                if t.operand_type() != OperandType::Int {
                    return ArgBuild::Fail;
                }
            }
            // 省略实参 ⇒ 补 `IntLiteral(0)`；非 nullable 只发告警（`ArgBuilders.kt:362-412`）。
            let term = term.unwrap_or(Expr::IntLiteral(0, -1, -1));
            // `REPEAT n` 在 INTEGER 构造器内改写成 FOR 参数 `FOR COUNT, 0, n, 1`
            // （`ArgBuilders.kt:383-397`，spec `ArgumentParser.cs:1213-1229`）：
            // **不减一**（续循环判定为排他上界，n 恰是迭代次数）。常量 n 折成字面量。
            if code_name.eq_ignore_ascii_case("REPEAT") {
                let end = const_int_of(&Some(term.clone()))
                    .map(|v| Expr::IntLiteral(v, -1, -1))
                    .unwrap_or(term);
                return ArgBuild::Ok(BuiltArg {
                    class: "SpForNextArgument",
                    shape: "SP_FOR_NEXT",
                    is_const: false,
                    const_str: String::new(),
                    const_int: 0,
                    term: None,
                    multi: Some(describe_for_next(&end)),
                });
            }
            let ci = const_int_of(&Some(term.clone()));
            ArgBuild::Ok(BuiltArg {
                class: "ExpressionArgument",
                shape: "EXPRESSION",
                is_const: ci.is_some(),
                const_str: String::new(),
                const_int: ci.unwrap_or(0),
                term: Some(term),
                multi: None,
            })
        }
        _ => ArgBuild::Skip,
    }
}

/// PRINT 家族的参数形态（`PrintSpec.kt:44-125` 的后缀解析，只取影响参数构造的部分）。
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum PrintKind {
    /// `PRINTV…`：逐项输出表达式（`ArgType.SP_PRINTV`）。
    PrintV,
    /// `PRINTS…` / `PRINTFORMS…`：字符串表达式（`ArgType.STR_EXPRESSION`）。
    StrExpr,
    /// `PRINTFORM…`：FORM 串（`ArgType.FORM_STR_NULLABLE`，需 `FormStringTerm`）。
    FormStrNullable,
    /// 其余：原文直取（`ArgType.STR_NULLABLE`）。
    StrNullable,
}

/// 解析 PRINT 家族语句名 → 参数形态（等价 `PrintSpec.parse` 的 `argType` 分支）。
///
/// 后缀文法：`PRINT [SINGLE] [V|S|FORMS|FORM] [LC|C] [K] [D] [N] [L|W]`，
/// 未消费完即 `None`（原版 `FunctionIdentifier.cs:167-170` 抛 `ExeEE` ⇒ 构造失败）。
pub fn print_kind(code_name: &str) -> Option<PrintKind> {
    let mut s = code_name.strip_prefix("PRINT")?;
    if let Some(rest) = s.strip_prefix("SINGLE") {
        s = rest;
    }
    let (kind, rest) = if let Some(r) = s.strip_prefix('V') {
        (PrintKind::PrintV, r)
    } else if let Some(r) = s.strip_prefix('S') {
        (PrintKind::StrExpr, r)
    } else if let Some(r) = s.strip_prefix("FORMS") {
        (PrintKind::StrExpr, r)
    } else if let Some(r) = s.strip_prefix("FORM") {
        (PrintKind::FormStrNullable, r)
    } else {
        (PrintKind::StrNullable, s)
    };
    let mut s = rest;
    if let Some(r) = s.strip_prefix("LC") {
        s = r;
    } else if let Some(r) = s.strip_prefix('C') {
        s = r;
    }
    for tag in ["K", "D", "N"] {
        if let Some(r) = s.strip_prefix(tag) {
            s = r;
        }
    }
    if let Some(r) = s.strip_prefix('L') {
        s = r;
    } else if let Some(r) = s.strip_prefix('W') {
        s = r;
    }
    if !s.is_empty() {
        return None;
    }
    Some(kind)
}

/// 数据节（`DataStmt` 族）的语句码。
///
/// 出处 = Kotlin `lowerPoolInstruction` 的**数据节豁免**（`ErbProgramCompiler.kt:2802`：
/// `PrintDataStmt` / `DataStmt` / `DataListStmt` 整条不降级）。本表逐字等于
/// `funcodes.tsv` 里 `kind == DATA` 的全部语句码，`tests/form_subword_args_parity.rs` 有
/// 等价性判据钉住（表换代/new code 落地时那条会红，逼着重看这里）。其中只有 `DATAFORM`
/// 带 FORM 参数；`DATA`/`STRDATA`/`DATALIST`/`ENDLIST`/`ENDDATA` 是 STR/VOID，不进 FORM 解析。
const DATA_SECTION_CODES: &[&str] = &["DATA", "DATAFORM", "DATALIST", "ENDDATA", "ENDLIST", "STRDATA"];

/// 该语句的 FORM 参数要不要做「惰性位缺省实参补位」。
///
/// **不是**行为白名单，而是 Kotlin 的相位差：补位属于**降级相位**（`lowerFormString` 的
/// `\@?#\@` 分支 `padRuntimeCalls`，`ErbProgramCompiler.kt:2441-2442`），数据节在
/// `lowerPoolInstruction`（`:2802`）就被整条豁免 ⇒ 它的 FORM 参数永远保持源码里写的省略形态。
/// Rust 侧补位前移到解析点（见 [`Resolver::call_defaults`] 的 KDoc），故这一档必须在解析入口
/// 关掉，否则 `DATAFORM …\@c?%F(...)%#…\@` 里的调用会被多补尾部默认值
/// （判例 `M_KOJO_K11_FUNC.ERB:2500` 的 `CFSYN_CN(S"anus")` → 构造侧 `(S"anus",_,L-1,L1)`）。
fn form_lazy_pad_enabled(code_name: &str) -> bool {
    !is_data_section_code(code_name)
}

/// 该语句码是否属数据节（`funcodes.tsv` 的 `kind == DATA` 那一族）。
///
/// 对外只给判据/测试用：库内的消费者是 [`form_lazy_pad_enabled`]。
pub fn is_data_section_code(code_name: &str) -> bool {
    DATA_SECTION_CODES.iter().any(|c| c.eq_ignore_ascii_case(code_name))
}

/// 剥掉「调用点缺省实参补位表」的解析器装饰器：除 [`Resolver::call_defaults`] 一律纯委托。
///
/// 只服务 [`form_lazy_pad_enabled`] 判假的那一档（数据节的 FORM 参数）。其余解析行为
/// （函数头签名表、变量/关键字折叠）必须逐字保留 —— 剥错了会让 `%…%` 的类型定向失准、
/// 整条 `DATAFORM` 掉出可覆盖面。
struct NoPad<'a>(&'a dyn Resolver);

impl Resolver for NoPad<'_> {
    fn resolve_variable(&self, name: &str, sub_key: Option<&str>) -> Option<VarInfo> {
        self.0.resolve_variable(name, sub_key)
    }
    fn resolve_function(&self, name: &str) -> Option<OperandType> {
        self.0.resolve_function(name)
    }
    fn can_return_float(&self, name: &str) -> bool {
        self.0.can_return_float(name)
    }
    fn can_be_referenced_bare(&self, name: &str) -> bool {
        self.0.can_be_referenced_bare(name)
    }
    fn declared_func_type(&self, name: &str) -> Option<OperandType> {
        self.0.declared_func_type(name)
    }
    fn is_declared_var(&self, name: &str) -> bool {
        self.0.is_declared_var(name)
    }
    fn fold_keyword(&self, var_name: &str, pos: i32, keyword: &str) -> Option<i64> {
        self.0.fold_keyword(var_name, pos, keyword)
    }
    fn call_defaults(&self, _name: &str) -> Option<&Vec<Option<Expr>>> {
        None
    }
}

/// FORM 串（`ArgBuilders.kt` 的 `formStr`，到行尾语义见 `Forms.kt:30-116`）。
///
/// 纯文本（无 `%…%` / `{…}` / `\@…\@` / 三连记号）⇒ `StrForm.IsConst` 成立，
/// 生产路径折成 `StrLiteral`（CMP-51，`ArgBuilders.kt:296-310` 的 KDoc）；
/// 带子词的仍等 `FormStringTerm`（P2-2c），本批记 `Skip`。
fn form_str(
    code_name: &str,
    text: &str,
    line: i32,
    nullable: bool,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> ArgBuild {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let form = match lexer.analyse_formatted_string(&mut st, FormEnd::EoL, false, line) {
        Ok(f) => f,
        Err(_) => return ArgBuild::Fail,
    };
    if form.subs.is_empty() {
        // spec `ExpressionParser.cs:323-327`：无子词的 StrForm → `SingleStrTerm(GetString())`，
        // 即各文本段直接拼接（`ArgBuilders.kt:324-330`）。
        let s: String = form.strs.concat();
        return ArgBuild::Ok(BuiltArg {
            class: "ExpressionArgument",
            shape: "EXPRESSION",
            is_const: true,
            const_str: s.clone(),
            const_int: 0,
            term: Some(Expr::StrLiteral(s, -1, -1)),
            multi: None,
        });
    }
    let _ = nullable;
    // 解析器带函数头签名表：%USERFUNC(實參)% 的返回类型要按 #FUNCTIONS 声明判（P2-4e-3）。
    // FORM 子词的类型定向：本表（内建变量 + 函数私有声明）优先，缺名才补语料级符号
    // （ERH 全局 `#DIM[S/F]` + 用户 `#FUNCTION[S/F]` 返回类型，见 `crate::form_brace`）。
    // 只在首轮失败时重试补表：成功路径零额外开销（全表灌入单次约 10.8 ms，不能无条件做）。
    //
    // 惰性位补位随宿主语句分档（[`form_lazy_pad_enabled`]）：数据节的 FORM 参数**不补**，
    // 与 Kotlin 「数据节整条不降级 ⇒ 从不进 `lowerFormString`」同口径。这一档只剥
    // `call_defaults`（[`NoPad`]），类型定向/关键字折叠照旧。
    let pad_lazy = form_lazy_pad_enabled(code_name);
    let base = crate::form_call::resolver(loose);
    let mut parsed = if pad_lazy {
        expr::form_string_term(&form, &base, line, 0)
    } else {
        expr::form_string_term(&form, &NoPad(&base), line, 0)
    };
    if parsed.is_err() {
        if let Some(aug) = crate::form_brace::augment_for(loose, text) {
            let augr = crate::form_call::resolver(&aug);
            parsed = if pad_lazy {
                expr::form_string_term(&form, &augr, line, 0)
            } else {
                expr::form_string_term(&form, &NoPad(&augr), line, 0)
            };
        }
    }
    match parsed {
        Ok(term) => ArgBuild::Ok(BuiltArg {
            class: "ExpressionArgument",
            shape: "EXPRESSION",
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            term: Some(term),
            multi: None,
        }),
        Err(_) => ArgBuild::Fail,
    }
}

/// `CASE` 分支集合的**结构化**单源（与 [`case`] 同一词法/语法路径，只把项表留给发射层）。
///
/// 项级切分由 [`expr::reduce_case_expressions`] 兼做：顶层 `TO` 停、逗号切分、括号/中括号的
/// 层级与三目递归都复用 `reduce_term` 的既有窗口语义，本层只负责词法与形态闸。
///
/// 不在此处做「整型 / 字符串」定向：原版 `reduceCaseExpression` 只要求 `TO` 两端同型
/// （`ExpressionParser.cs:340-400`），目标与值的类型一致由装载期保证；目标侧的类型在宽松档
/// 不可全知（`#DIMS` 声明在 ERH，本批符号层未覆盖），故由发射层按目标通道 + 值类型判定。
pub fn parse_case_arg(
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> Result<Vec<expr::CaseExpr>, String> {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = lexer
        .analyse(&mut st, LexEnd::EoL, flag::NONE, line)
        .map_err(|e| format!("CASE 词法失败：{e:?}"))?;
    // FORM 串（CASE 里的 @"…" 形态）不做前置闸：原版 ReduceCaseExpressions（ExpressionParser.cs:331-338）
    // 与 Kotlin case()（ArgBuilders.kt:1707-1720）都只按表达式归约，FORM_STRING 在 reduceTerm 里
    // 直接折成 FormStringTerm（Parser.kt:355-357）。子词里的用户函数返回型缺名时按 FORM 串的既有
    // 两步走：先本表，失败再补语料级符号表重试（同 args::form_str）。
    let mut parsed = expr::reduce_case_tokens(&tokens, loose);
    if parsed.is_err() {
        if let Some(aug) = crate::form_brace::augment_for(loose, text) {
            parsed = expr::reduce_case_tokens(&tokens, &aug);
        }
    }
    parsed.map_err(|e| format!("CASE 参数格式错误：{}", e.message))
}

/// `EXPRESSION`（`SELECTCASE` 的目标位）：单表达式、多余实参只发告警、空位即失败
/// （`ArgBuilders.kt:290-324`）。与 [`build_inner`] 同源，只取 `term`。
pub fn expression_ast(
    code_name: &str,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> Option<Expr> {
    match build_inner(code_name, "EXPRESSION", text, line, loose, cfg) {
        ArgBuild::Ok(b) => b.term,
        _ => None,
    }
}

/// `CALL` / `CALLF` 的行内实参：首段是**函数名**（裸标识符），其余按顶层逗号切表达式
/// （`ArgBuilders.kt` 的 `call`：`funcNameTerm` + `rowArgs`）。
///
/// 名字不做 `$`/宏展开（原版 `SpCallArgument.label` 只认裸 `StrLiteral`）。
/// 逐位实参是 `Option`：`None` = 调用侧省略位（`CALL F, 1, , 3` 的空段），语义见
/// `padOmittedArgs`（`ErbProgramCompiler.kt:2123-2140`）—— 有默认值的位补默认值，
/// 补不到的位由 `stageArgs` 发 `_SET_INT 0` 且 `present=false`（`:2039-2043`、`:2084-2091`）。
pub fn call_args_ast(
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> Result<(String, Vec<Option<Expr>>), String> {
    // `call(ctx, callf=false, form=false)`（`ArgBuilders.kt:911-963`，d-6c 三形态收口）：
    // 名字 = `readString(LeftParenBracketCommaSemicolon)` trim 半角空白（非 form 分支恒
    // `StrLiteral` ⇒ 静态名）；终结符三分支 —— eos = 无实参（`CALL F`，51,460 条）、
    // `(` = 括号实参（`CALL F(a,b)`，35,713 条，reduce 到 `)` + CMP-50② 尾部杂字检查）、
    // `,` = 逗号实参（`CALL F, a, b`，既有路径）。`[` 下标形态（`CALL X[a](b)`）语料
    // 0 处（CMP-50②），本版判失败落 unsupported。
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    lexer.skip_white_space(&mut st);
    let name = lexer
        .read_string(&mut st, crate::lexer::StrEnd::LeftParenBracketCommaSemicolon, line)
        .map_err(|e| format!("CALL 名字读取失败：{e:?}"))?;
    let name = name.trim_matches([' ', '\t']).to_string();
    if name.is_empty() {
        return Err("CALL 缺少函数名".to_string());
    }
    if name.contains(['"', '\'']) {
        return Err(format!("CALL 目标名必须是裸标识符: {name}"));
    }
    lexer.skip_white_space(&mut st);
    let terminator = if st.eos() { '\0' } else { st.current() };
    if terminator == '[' {
        return Err("CALL 下标名形态（X[a](b)）本版不量".to_string());
    }
    // analyse 从当前游标（含终结符）起；首个 token 就是终结符本身，砍掉后交给解析器
    //（= Kotlin `pos = if (tokens.isEmpty()) 0 else 1` 的 ShiftNext）。
    let tokens = lexer
        .analyse(&mut st, LexEnd::EoL, flag::NONE, line)
        .map_err(|e| format!("CALL 实参词法失败：{e:?}"))?;
    let mut args: Vec<Option<Expr>> = Vec::new();
    match terminator {
        '(' | ',' => {
            let rest_tokens: Vec<_> = tokens.into_iter().skip(1).collect();
            let end = if terminator == '(' {
                expr::ArgsEnd::RightParenthesis
            } else {
                expr::ArgsEnd::Eol
            };
            // 解析器带语料级函数签名表：FORM 串里 `%USERFUNC(...)%` 的返回类型要按
            // `#FUNCTION` / `#FUNCTIONS` / `#FUNCTIONF` 声明判（与 PRINT 面同口径，见本文件 `form_str`）。
            // 拿裸 `LooseTables` 的话未知名一律折 INT，CALL 实参里的 FORM 串会被
            // `% %` 的 Str 闸整条拒掉。
            let res = crate::form_call::resolver(loose);
            let mut p = expr::ExprParser::new(&rest_tokens, &res);
            let (list, pos) = p
                .reduce_arguments_cursor(end)
                .map_err(|e| format!("CALL 实参格式错误：{}", e.message))?;
            if terminator == '(' && pos < rest_tokens.len() {
                // CMP-50②：`(` 分支 reduce 后查尾部杂字（`ArgBuilders.kt:960-962`）。
                return Err("CALL 括号实参后有多余字符".to_string());
            }
            args = list;
        }
        _ => {} // eos：`CALL F` 无实参
    }
    Ok((name.to_uppercase(), args))
}
/// `CALLFORM` 族的名字项 + 行内实参（`ArgBuilders.kt:911-1035` 的 `form=true` 分支）。
///
/// 与 [`call_args_ast`] 的唯一差别在名字项：FORM 族的名字是**格式化串**
/// （`FormStringTerm`，`%…%` / `{…}` 插值在名字里求值）。只有 `TRYCALLFORM` /
/// `TRYJUMPFORM` 的**纯文本名**在解析期折成常量（`foldTryConstFormName:1023-1035`，
/// 复刻原版 `ArgumentParser.cs:726` 的 `Restructure` + `:781-789` 的 `IsConst`），
/// 折后 `label` 非空 ⇒ 编译器走**静态名**分支；其余一律动态 `_CALL_BY_NAME`。
pub struct FormCallAst {
    /// 解析期折叠出的常量函数名（仅 `TRY*FORM` 的纯文本名；大写化在发射层做）。
    pub const_name: Option<String>,
    /// 动态名表达式（`Expr::Form`；`const_name` 为 `Some` 时为 `None`）。
    pub term: Option<Expr>,
    /// 行内实参（`None` = 省略位，`stageArgs` 按 `_SET_INT 0` 补，`:2040-2043`）。
    pub args: Vec<Option<Expr>>,
}

/// 读 `CALLFORM` 族：名字项（引号形态走 `readQuotedFormName:982-991`，否则直接按
/// FORM 串读到 `(`/`[`/`,`/`;`）+ 实参三分支（同 [`call_args_ast`] 的 `(` / `,` / eos）。
pub fn form_call_args_ast(
    code: &str,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> Result<FormCallAst, String> {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    lexer.skip_white_space(&mut st);
    let form = if st.current() == '"' {
        // 引号名（`GOTOFORM "TAIL"` / `CALLFORM "名"`）：越过开引号 → 读到闭引号 → 只把
        // 字面内容当 FORM 串解析（外层引号不是文本）。
        st.shift();
        let inner = lexer
            .read_string(&mut st, StrEnd::DoubleQuotation, line)
            .map_err(|e| format!("FORM 名读取失败：{e:?}"))?;
        if st.current() == '"' {
            st.shift();
        }
        let mut inner_st = CharStream::new(&inner);
        lexer
            .analyse_formatted_string(&mut inner_st, FormEnd::LeftParenBracketCommaSemicolon, false, line)
            .map_err(|e| format!("FORM 名词法失败：{e:?}"))?
    } else {
        lexer
            .analyse_formatted_string(&mut st, FormEnd::LeftParenBracketCommaSemicolon, true, line)
            .map_err(|e| format!("FORM 名词法失败：{e:?}"))?
    };
    // 折叠面：只有 TRYCALLFORM / TRYJUMPFORM 的纯文本名折常量（`TRY_FORM_CALL_CODES`）。
    let fold = matches!(code.to_uppercase().as_str(), "TRYCALLFORM" | "TRYJUMPFORM");
    let (const_name, term) = if form.subs.is_empty() {
        let s: String = form.strs.concat();
        if fold && !s.is_empty() {
            (Some(s), None)
        } else {
            // 非折叠面：即使纯文本也保持 `FormStringTerm` 形态（`_EVAL_STR`，不是 `_SET_STR`
            // —— `SpCallArgument.label` 只认 `StrLiteral`，`FormStringTerm` 恒 null）。
            (None, Some(Expr::Form { parts: vec![expr::FormPart::Text(s)], line, col: 0 }))
        }
    } else {
        match expr::form_string_term(&form, &crate::form_call::resolver(loose), line, 0) {
            Ok(t) => (None, Some(t)),
            Err(_) => return Err("FORM 名子词构造失败".to_string()),
        }
    };
    lexer.skip_white_space(&mut st);
    let terminator = if st.eos() { '\0' } else { st.current() };
    if terminator == '[' {
        return Err("CALLFORM 下标名形态（X[a](b)）本版不量".to_string());
    }
    let tokens = lexer
        .analyse(&mut st, LexEnd::EoL, flag::NONE, line)
        .map_err(|e| format!("CALLFORM 实参词法失败：{e:?}"))?;
    let mut args: Vec<Option<Expr>> = Vec::new();
    if terminator == '(' || terminator == ',' {
        let rest_tokens: Vec<_> = tokens.into_iter().skip(1).collect();
        let end = if terminator == '(' {
            expr::ArgsEnd::RightParenthesis
        } else {
            expr::ArgsEnd::Eol
        };
        let res = crate::form_call::resolver(loose);
        let mut p = expr::ExprParser::new(&rest_tokens, &res);
        let (list, pos) = p
            .reduce_arguments_cursor(end)
            .map_err(|e| format!("CALLFORM 实参格式错误：{}", e.message))?;
        if terminator == '(' && pos < rest_tokens.len() {
            // CMP-50②：`(` 分支 reduce 后查尾部杂字（`ArgBuilders.kt:947-949`）。
            return Err("CALLFORM 括号实参后有多余字符".to_string());
        }
        args = list;
    }
    Ok(FormCallAst { const_name, term, args })
}

/// 顶层逗号（跳过引号内与括号/中括号内）切一刀；无逗号返回 `None`。
fn split_first_top_level_comma(text: &str) -> Option<(&str, &str)> {
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for (i, c) in text.char_indices() {
        if let Some(q) = quote {
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => quote = Some(c),
            '(' | '[' | '{' => depth += 1,
            ')' | ']' | '}' => depth -= 1,
            ',' if depth == 0 => {
                let (a, b) = text.split_at(i);
                return Some((a, &b[1..]));
            }
            _ => {}
        }
        prev = c;
    }
    None
}

/// `CASE`：分支集合（`ArgBuilders.kt:1706-1764` / spec `ExpressionParser.cs:331-400`）。
///
/// 项级切分由 [`expr::ExprParser::reduce_case_expressions`] 兼做：顶层 `TO` 停、逗号切分、
/// 括号/中括号的层级与三目递归都复用 `reduce_term` 的既有窗口语义，本层只负责词法与装箱。
fn case(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => t,
        Err(_) => return ArgBuild::Fail,
    };
    if tokens.iter().any(|t| t.kind == TokKind::Form) {
        return ArgBuild::Skip;
    }
    match expr::reduce_case_tokens(&tokens, loose) {
        Ok(list) => ArgBuild::Ok(BuiltArg {
            class: "CaseArgument",
            shape: "CASE",
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            term: None,
            multi: Some(expr::describe_case(&list)),
        }),
        Err(_) => ArgBuild::Fail,
    }
}

/// `INT_ANY`：可变个数整型实参（`ArgBuilders.kt:415-435`）。
///
/// 类型闸走 `checkTypes(types=[INT], minArg=0, argAny=true)`（`ArgBuilders.kt:221-240`）：
/// 每个实参都按 INT 校验（空槽位 = 「无法识别」直接失败），多给不算错。
fn int_any(code_name: &str, text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let mut terms = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    for t in &terms {
        match t {
            None => return ArgBuild::Fail,
            Some(e) if e.operand_type() != OperandType::Int => return ArgBuild::Fail,
            _ => {}
        }
    }
    let mut is_const = false;
    let mut const_int = 0i64;
    if terms.is_empty() {
        // `RETURN` 省略实参 ⇒ 补 `0` 并记常量（`ArgBuilders.kt:419-425`）。
        if code_name.eq_ignore_ascii_case("RETURN") {
            terms.push(Some(Expr::IntLiteral(0, -1, -1)));
            is_const = true;
        } else {
            return ArgBuild::Fail;
        }
    }
    if terms.len() == 1 {
        if let Some(Some(Expr::IntLiteral(v, ..))) = terms.first() {
            is_const = true;
            const_int = *v;
        }
    }
    let body = terms
        .iter()
        .map(|e| match e {
            Some(x) => x.describe(),
            None => "-".to_string(),
        })
        .collect::<Vec<_>>()
        .join("|");
    ArgBuild::Ok(BuiltArg {
        class: "ExpressionArrayArgument",
        shape: "INT_ANY",
        is_const,
        const_str: String::new(),
        const_int,
        term: None,
        multi: Some(format!("AR({body})")),
    })
}

/// `EXPRESSION_NULLABLE`（`RETURNF` 的返回项，`ArgBuilders.kt:60-61`）：0 或 1 段、**任意类型**。
///
/// 返回 `Ok(None)` = 空位（原版 `ReturnF(null)`）；`Ok(Some(e))` = 单项；`Err(())` = 解析失败或
/// 项表形态不合（多段 / 空槽位 / FORM 串）—— 调用方把该函数标成不可覆盖。
pub fn opt_expr_ast(
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> Result<Option<Expr>, ()> {
    match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) if v.is_empty() => Ok(None),
        PopTerms::Terms(v) if v.len() == 1 => match v.into_iter().next().flatten() {
            Some(e) => Ok(Some(e)),
            None => Ok(None),
        },
        _ => Err(()),
    }
}

/// `INT_EXPRESSION`（IF / ELSEIF / WHILE 的条件位，`ArgBuilders.kt:361-435`）：
/// 单个整型表达式；空位 / 多段 / 非 INT 一律 `None`（调用方把该函数标成不可覆盖）。
pub fn int_expr_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> Option<Expr> {
    match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) if v.len() == 1 => match v.into_iter().next().flatten() {
            Some(e) if e.operand_type() == OperandType::Int => Some(e),
            _ => None,
        },
        _ => None,
    }
}

/// `SP_FOR_NEXT` 的结构化构造（d-8a）：`ArgBuilders.forNext:1137-1152` + REPEAT 改写
/// `:378-396`。返回 `(cnt, start, end, step)` 四元组，缺省补 `0` / `1`（`:1147-1149`）。
///
/// `REPEAT <n>` 在本函数改写成 `FOR COUNT, 0, n, 1`（**不减一**，排他上界 n 恰为迭代
/// 次数；spec: ArgumentParser.cs:1213-1229）。常量 n 折成 `IntLiteral`（保持 `_SET_INT`
/// 快路径；Kotlin `constInt()` 同款窄口径 —— 本仓省略 `Restructure`，只认裸 `IntLiteral`，
/// `REPEAT (2+1)` 不折叠，`ArgBuilders.kt:155-161`）。常量 `<= 0` 的 level 0 告警
/// （`REPEAT_COUNT_NONPOSITIVE`）Rust 侧无告警通道，跳过（不影响产物字节）。
/// REPEAT 无参按 INT_EXPRESSION 空参补位 = `IntLiteral(0)`（`ArgBuilders.kt:366-374`，
/// `FOR COUNT,0,0,1` ⇒ 零轮）。
///
/// `Ok(None)` = 空位（`FOR` 无实参 / 全空槽）；`Err(())` =
/// 参数形态失败（调用方记 unsupported）。校验序与 [`for_next`]（loose 版）一致：
/// `checkTypes([INT, null, INT, INT], minArg=3)`（第 2 槽不限型、>4 参截断）、
/// 首参 `changeable`（`VarRef` 且非 const）且非角色数据变量。
pub fn for_next_terms(
    code_name: &str,
    arg_text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> Result<Option<(Expr, Expr, Expr, Expr)>, ()> {
    if code_name.eq_ignore_ascii_case("REPEAT") {
        let list = match pop_terms(arg_text, line, loose, cfg) {
            PopTerms::Terms(v) => v,
            PopTerms::Fail => return Err(()),
        };
        let term = match list.is_empty() {
            // INT_EXPRESSION 空参补 0（非 nullable 只告警，`ArgBuilders.kt:366-374`）。
            true => Expr::IntLiteral(0, -1, -1),
            false => match list.into_iter().flatten().next() {
                Some(e) if e.operand_type() == OperandType::Int => e,
                _ => return Err(()),
            },
        };
        let end = const_int_of(&Some(term.clone())).map(|v| Expr::IntLiteral(v, -1, -1)).unwrap_or(term);
        return Ok(Some((default_var("COUNT", OperandType::Int), Expr::IntLiteral(0, -1, -1), end, Expr::IntLiteral(1, -1, -1))));
    }
    let list = match pop_terms(arg_text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return Err(()),
    };
    if list.len() < 3 {
        return Err(());
    }
    let n = list.len().min(4);
    for i in 0..n {
        // 第 2 槽（下标 1）不限类型（`types[1] == null`，`ArgBuilders.kt:1141`）。
        if i == 1 {
            continue;
        }
        match &list[i] {
            None => return Err(()),
            Some(x) if x.operand_type() != OperandType::Int => return Err(()),
            _ => {}
        }
    }
    // 首参 changeable（`VarRef` 且非 const，`ArgBuilders.kt:242-247` + `:1144`）。
    let cnt = match list[0].clone() {
        Some(Expr::VarRef { name, sub_key, indices, is_no_arg, ty, is_const }) => {
            if is_const {
                return Err(());
            }
            Expr::VarRef { name, sub_key, indices, is_no_arg, ty, is_const: false }
        }
        _ => return Err(()),
    };
    // 首参不能是角色数据变量（`ArgBuilders.kt:1145-1146`）。
    if let Expr::VarRef { name, sub_key, .. } = &cnt {
        if let Some(info) = loose.resolve_variable(name, sub_key.as_deref()) {
            if info.char_data {
                return Err(());
            }
        }
    }
    let start = list[1].clone().unwrap_or(Expr::IntLiteral(0, -1, -1));
    if start.operand_type() != OperandType::Int {
        return Err(());
    }
    let end = list[2].clone().ok_or(())?;
    let step = list.get(3).cloned().flatten().unwrap_or(Expr::IntLiteral(1, -1, -1));
    Ok(Some((cnt, start, end, step)))
}

/// `INT_ANY` 的结构化构造（[`int_any`] 的项表版）：与 dump 侧同一套类型闸与补位规则，
/// 只把 `multi` 描述换成真实项表，供段 3 的 `Returns` 类字段与 tag 3 参数记录共用。
fn int_any_ast(code_name: &str, text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let mut terms = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    for t in &terms {
        match t {
            None => return SBuild::Fail,
            Some(e) if e.operand_type() != OperandType::Int => return SBuild::Fail,
            _ => {}
        }
    }
    let mut is_const = false;
    let mut const_int = 0i64;
    if terms.is_empty() {
        // `RETURN` 省略实参 ⇒ 补 `0` 并记常量（`ArgBuilders.kt:419-425`）。
        if code_name.eq_ignore_ascii_case("RETURN") {
            terms.push(Some(Expr::IntLiteral(0, -1, -1)));
            is_const = true;
        } else {
            return SBuild::Fail;
        }
    }
    if terms.len() == 1 {
        if let Some(Some(Expr::IntLiteral(v, ..))) = terms.first() {
            is_const = true;
            const_int = *v;
        }
    }
    SBuild::Ok(SBuilt {
        is_const,
        const_str: String::new(),
        const_int,
        arg: SArg::ExprArray(terms),
    })
}

/// `PRINTV` 族的项表构造（dump 与 codegen 共用：`SBuild` 侧拿 `Vec<Expr>`，夹具侧再序列化）。
fn print_v_terms(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> Result<Vec<Expr>, ()> {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = lexer
        .analyse(&mut st, LexEnd::EoL, flag::PRINT_V, line)
        .map_err(|_| ())?;
    // `SP_PRINTV` 属 `RAW_TEXT_TYPES`，驱动层不预探 FORM token；FORM 串由表达式层构造。
    let mut p = expr::ExprParser::new(&tokens, loose);
    let list = p.reduce_arguments(expr::ArgsEnd::Eol).map_err(|_| ())?;
    // 任一参数被省略即失败（`ArgBuilders.kt:531-533`）。
    if list.iter().any(|e| e.is_none()) {
        return Err(());
    }
    Ok(list.into_iter().flatten().collect())
}

/// `PRINTV` 族（`ArgBuilders.kt:521-535`，词法私用标志 `AllowSingleQuotationStr`）。
fn print_v(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let terms = match print_v_terms(text, line, loose, cfg) {
        Ok(t) => t,
        Err(()) => return ArgBuild::Fail,
    };
    let body = terms
        .iter()
        .map(|e| e.describe())
        .collect::<Vec<_>>()
        .join("|");
    ArgBuild::Ok(BuiltArg {
        class: "SpPrintVArgument",
        shape: "SP_PRINTV",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("PV({body})")),
    })
}

/// `PRINTS` / `PRINTFORMS` 族：字符串表达式（`ArgBuilders.kt:strExpression`）。
fn str_expr(text: &str, line: i32, loose: &LooseTables, nullable: bool, cfg: &LexerConfig) -> ArgBuild {
    let terms = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    // 零实参：`nullable` 才落空串常量（`ArgBuilders.kt` 的 `strExpression` 空列表分支；
    // 非 nullable 时 `checkTypes(minArg = -1)` 已经先报「参数不足」，到不了那个分支）。
    if terms.is_empty() && !nullable {
        return ArgBuild::Fail;
    }
    if terms.is_empty() {
        return ArgBuild::Ok(BuiltArg {
            class: "ExpressionArgument",
            shape: "EXPRESSION",
            is_const: true,
            const_str: String::new(),
            const_int: 0,
            term: Some(Expr::StrLiteral(String::new(), -1, -1)),
            multi: None,
        });
    }
    if matches!(terms[0], None) {
        return ArgBuild::Fail;
    }
    let term = terms.into_iter().next().flatten();
    match &term {
        Some(t) if t.operand_type() == OperandType::Str => ArgBuild::Ok(BuiltArg {
            class: "ExpressionArgument",
            shape: "EXPRESSION",
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            term,
            multi: None,
        }),
        _ => ArgBuild::Fail,
    }
}

// ---------------------------------------------------------------------------
// B5：CALL 族（`SP_CALL` / `SP_CALLF` / `SP_CALLCSHARP` / `SP_CALLSTR`）
// ---------------------------------------------------------------------------

/// 夹具序列化里的一个可空表达式槽（空位落 `-`）。
fn slot(e: &Option<Expr>) -> String {
    match e {
        Some(x) => x.describe(),
        None => "-".to_string(),
    }
}

/// 可空表达式列表（空列表落 `-`，元素之间 `|`）。
fn slot_list(list: &[Option<Expr>]) -> String {
    if list.is_empty() {
        return "-".to_string();
    }
    list.iter().map(slot).collect::<Vec<_>>().join("|")
}

/// `SpCallArgument` / `SpCallFArgument` / `SpCallSharpArgument` 的夹具壳
/// `CA(<name>:<subs>|<args>)` / `CF(…)` / `CH(…)`（CONTRACT-RUSTFULL §6.22）。
fn call_arg(
    class: &'static str,
    shape: &'static str,
    tag: &str,
    name: &Expr,
    subs: &[Option<Expr>],
    args: &[Option<Expr>],
    is_const: bool,
    const_str: String,
) -> BuiltArg {
    BuiltArg {
        class,
        shape,
        is_const,
        const_str,
        const_int: 0,
        term: None,
        multi: Some(format!(
            "{}({}:{}|{})",
            tag,
            name.describe(),
            slot_list(subs),
            slot_list(args)
        )),
    }
}

/// 整行 FORM 预探（夹具口径，`DumpArgs.kt:259-276`）：参数原文里出现 `@"…"` / `\@…\@` 词法
/// token 即记 `FORM_ARG`，两侧必须先分类再构造，否则 Kotlin 走 skip、Rust 走 build 会分叉。
pub fn has_form_token(text: &str, line: i32, cfg: &LexerConfig) -> Result<bool, ()> {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => Ok(t.iter().any(|x| x.kind == TokKind::Form)),
        Err(_) => Err(()),
    }
}

/// 名字 + 下标名 + 实参的公共骨架解析（`ArgBuilders.kt:911-958` / `:1038-1082`）。
///
/// `skip_after_name` 只 `CALL`/`CALLF` 为真：`SpCall*` 在吃名字后要跳空白再取终结符
/// （`ArgBuilders.kt:918`），而 `CALLSHARP` 不跳（`:1044`，语料 2 行均为 `名字(…)` 无空白，
/// 但两侧必须同口径）。
///
/// `form=true`（`CALLFORM`/`CALLFORMF`，`ArgBuilders.kt:968-991`）：名字是**格式化串**，
/// 走 `AnalyseFormattedString(LeftParenthesis|Bracket|Comma|Semicolon, trim)`；
/// 引号形态（`CALLFORM "TAIL"`）先吃引号、再把字面内容当 FORM 串解析。
fn parse_call_parts(
    text: &str,
    line: i32,
    loose: &LooseTables,
    skip_after_name: bool,
    form: bool,
    code: &str,
    cfg: &LexerConfig,
) -> Result<(Expr, Vec<Option<Expr>>, Vec<Option<Expr>>), ()> {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    lexer.skip_white_space(&mut st);
    // 名字：非 FORM 支是 `ReadString(LeftParenthesis_Bracket_Comma_Semicolon)` + `Trim(' ', '\t')`
    // （`ArgBuilders.kt:969-971`；上游 `ArgumentParser.cs:730`）；FORM 支是格式化串。
    let name = if !form {
        match lexer.read_string(&mut st, StrEnd::LeftParenBracketCommaSemicolon, line) {
            Ok(s) => Expr::StrLiteral(s.trim_matches(|c| c == ' ' || c == '\t').to_string(), -1, -1),
            Err(_) => return Err(()),
        }
    } else if st.current() == '"' {
        // `readQuotedFormName`（`:982-991`）：越过引号后把字面内容当 FORM 串（trim=false）。
        st.shift();
        let inner = match lexer.read_string(&mut st, StrEnd::DoubleQuotation, line) {
            Ok(s) => s,
            Err(_) => return Err(()),
        };
        if st.current() == '"' {
            st.shift();
        }
        let mut inner_st = CharStream::new(&inner);
        match lexer.analyse_formatted_string(
            &mut inner_st,
            FormEnd::LeftParenBracketCommaSemicolon,
            false,
            line,
        ) {
            Ok(f) => match expr::form_string_term(&f, loose, line, 0) {
                Ok(e) => e,
                Err(_) => return Err(()),
            },
            Err(_) => return Err(()),
        }
    } else {
        match lexer.analyse_formatted_string(
            &mut st,
            FormEnd::LeftParenBracketCommaSemicolon,
            true,
            line,
        ) {
            Ok(f) => match expr::form_string_term(&f, loose, line, 0) {
                Ok(e) => e,
                Err(_) => return Err(()),
            },
            Err(_) => return Err(()),
        }
    };
    let name = fold_try_const_form_name(code, name)?;
    if skip_after_name {
        lexer.skip_white_space(&mut st);
    }
    // 越界时 `CharStream::current()` 给 `EOS`（`'\0'`），与 Kotlin `CharStream.END_OF_STRING` 同值。
    let terminator = st.current();
    let tokens = match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => t,
        Err(_) => return Err(()),
    };
    let mut p = expr::ExprParser::new(&tokens, loose);
    // 原版 `ShiftNext` 跳过终结符（`ArgumentParser.cs:734`）：词列非空时从第 2 个 token 起。
    let pos = if tokens.is_empty() { 0 } else { 1 };
    let mut subs: Vec<Option<Expr>> = Vec::new();
    let mut args: Vec<Option<Expr>> = Vec::new();
    if terminator == '[' {
        p.seek(pos);
        let (l, next) = match p.reduce_arguments_cursor(expr::ArgsEnd::RightBracket) {
            Ok(v) => v,
            Err(_) => return Err(()),
        };
        subs = l;
        let mut q = next;
        if q < tokens.len() {
            // 原版 `if (wordCollection.Current.Type != '(') wordCollection.ShiftNext()`
            // （`ArgumentParser.cs:742-745`）：`]` 之后紧跟的不是 `(` 时白跳一个 token。
            if !(tokens[q].kind == TokKind::Sym && tokens[q].text == "(") {
                q += 1;
            }
            p.seek(q);
            let (l2, _next2) = match p.reduce_arguments_cursor(expr::ArgsEnd::RightParenthesis) {
                Ok(v) => v,
                Err(_) => return Err(()),
            };
            args = l2;
        }
    } else if terminator == '(' || terminator == ',' {
        let end = if terminator == '(' {
            expr::ArgsEnd::RightParenthesis
        } else {
            expr::ArgsEnd::Eol
        };
        p.seek(pos);
        let (l, next) = match p.reduce_arguments_cursor(end) {
            Ok(v) => v,
            Err(_) => return Err(()),
        };
        args = l;
        // CMP-50②：尾部杂字只在 `(` 支判失败（`ArgumentParser.cs:749-757`）；
        // `[` 支原版没有这条检查（`CALL X[a](1) 杂字` 静默忽略尾部）。
        if terminator == '(' && next < tokens.len() {
            return Err(());
        }
    }
    Ok((name, subs, args))
}

/// `foldTryConstFormName`（`ArgBuilders.kt:1023-1035`）：`TRYCALLFORM`/`TRYJUMPFORM` 的
/// **纯文本** FORM 名折叠成常量名（`StrLiteral`）。带插值（`{…}`/`%%`）或多段、空名都不折；
/// 空名在原版是解析期 `NotSpecifiedFuncName`（`:1020-1021`），这里同样判失败。
fn fold_try_const_form_name(code: &str, name: Expr) -> Result<Expr, ()> {
    if !matches!(code, "TRYCALLFORM" | "TRYJUMPFORM") {
        return Ok(name);
    }
    let Expr::Form { parts , ..} = &name else {
        return Ok(name);
    };
    if parts.len() != 1 {
        return Ok(name);
    }
    match &parts[0] {
        expr::FormPart::Text(t) => {
            if t.is_empty() {
                return Err(());
            }
            Ok(Expr::StrLiteral(t.clone(), -1, -1))
        }
        _ => Ok(name),
    }
}

/// `CALL` / `CALLF` / `CALLFORM` / `CALLFORMF`（`ArgBuilders.kt:911-958`，spec
/// `ArgumentParser.cs:719-792`）。
///
/// `form=true` 时名字是格式化串（`FormStringTerm` 或 `TRY*FORM` 折叠出的 `StrLiteral`）；
/// 非 FORM 支名字恒 `StrLiteral`：空名判「未指定函数名」（`:952-956` / C# `:781-789`），
/// 非空即 `IsConst = true` + `ConstStr`。
fn call(
    text: &str,
    callf: bool,
    form: bool,
    code: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> ArgBuild {
    match has_form_token(text, line, cfg) {
        Ok(true) => return ArgBuild::Skip,
        Ok(false) => {}
        Err(()) => return ArgBuild::Fail,
    }
    let (name, subs, args) = match parse_call_parts(text, line, loose, true, form, code, cfg) {
        Ok(v) => v,
        Err(()) => return ArgBuild::Fail,
    };
    // `nameTerm.constStr()` 只认 `StrLiteral`（`ParseSupport.kt:394`）：FORM 名恒 null。
    let (is_const, const_str) = match &name {
        Expr::StrLiteral(s, ..) if !s.is_empty() => (true, s.clone()),
        Expr::StrLiteral(_, ..) => return ArgBuild::Fail,
        _ => (false, String::new()),
    };
    let (class, shape, tag) = if callf {
        ("SpCallFArgument", "SP_CALLF", "CF")
    } else {
        ("SpCallArgument", "SP_CALL", "CA")
    };
    ArgBuild::Ok(call_arg(class, shape, tag, &name, &subs, &args, is_const, const_str))
}

/// `CALLSHARP`（`ArgBuilders.kt:1038-1082`，spec `ArgumentParser.cs:795-861`）。
///
/// 与 [`call`] 同构，差别只有：名字恒 `StrLiteral`（没有 FORM 支）、吃名后不跳空白。
fn call_sharp(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    match has_form_token(text, line, cfg) {
        Ok(true) => return ArgBuild::Skip,
        Ok(false) => {}
        Err(()) => return ArgBuild::Fail,
    }
    let (name, subs, args) = match parse_call_parts(text, line, loose, false, false, "CALLSHARP", cfg) {
        Ok(v) => v,
        Err(()) => return ArgBuild::Fail,
    };
    let Expr::StrLiteral(name_text, ..) = &name else {
        return ArgBuild::Fail;
    };
    if name_text.is_empty() {
        return ArgBuild::Fail;
    }
    ArgBuild::Ok(call_arg(
        "SpCallSharpArgument",
        "SP_CALLCSHARP",
        "CH",
        &name,
        &subs,
        &args,
        true,
        name_text.clone(),
    ))
}

/// [`call_sharp`] 的结构化版：CALLSHARP 走 **marker + 参数记录** 发射通道（不落语句池），
/// 参数体必须是 `SArg::CallSharp`。词法/形态闸与夹具路径完全同一套（`has_form_token` +
/// `parse_call_parts`），差别只在返回值形态。
///
/// 名字恒 `StrLiteral`（`SP_CALLSHARP_ArgumentBuilder` 在 `ArgumentBuilder.cs:955-1010`
/// 只读裸标识符，无 FORM 支；`IsConst`/`ConstStr` 取 funcname），空名即失败。
pub fn call_sharp_ast(
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> Option<SBuilt> {
    if !matches!(has_form_token(text, line, cfg), Ok(false)) {
        return None;
    }
    let (name, subs, args) =
        parse_call_parts(text, line, loose, false, false, "CALLSHARP", cfg).ok()?;
    let Expr::StrLiteral(name_text, ..) = &name else {
        return None;
    };
    if name_text.is_empty() {
        return None;
    }
    Some(SBuilt {
        is_const: true,
        const_str: name_text.clone(),
        const_int: 0,
        arg: SArg::CallSharp { name, subs, args },
    })
}

/// `CALLSTR` 族（`TRYCALLSTR` / `TRYCCALLSTR`）的**名字表达式**（`ArgBuilders.kt:1652-1666`）：
/// 整行单表达式 + `OperandType::Str` 闸，口径与 [`call_str`] 同源；差别只有两点 ——
/// ① 这里把 `term` 交出去（family 侧要自己 `eval_temp` 进槽），② **不**在 FORM token 处 Skip
/// （`@"COM_ABLE{X}"` 这类插值串正是要发射的目标形态，Kotlin 侧同样照收）。
pub fn call_str_term(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> Option<Expr> {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line).ok()?;
    let mut p = expr::ExprParser::new(&tokens, loose);
    let term = p.reduce_expression_term().ok().flatten()?;
    if term.operand_type() != OperandType::Str {
        return None;
    }
    Some(term)
}

/// `CALLSTR`（`ArgBuilders.kt:1652-1666`，4.981 上游新增的字符串动态调用）。
///
/// 整行按单个表达式解析（`reduce_expression_term(EoL)`），另加 `OperandType::Str` 闸；
/// 常量名只在非空时落 `isConst`/`constStr`（与 `:1659-1663` 的 `isNotEmpty` 分支一致）。
fn call_str(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    match has_form_token(text, line, cfg) {
        Ok(true) => return ArgBuild::Skip,
        Ok(false) => {}
        Err(()) => return ArgBuild::Fail,
    }
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => t,
        Err(_) => return ArgBuild::Fail,
    };
    let mut p = expr::ExprParser::new(&tokens, loose);
    let term = match p.reduce_expression_term() {
        Ok(Some(t)) => t,
        _ => return ArgBuild::Fail,
    };
    if term.operand_type() != OperandType::Str {
        return ArgBuild::Fail;
    }
    let const_str = match &term {
        Expr::StrLiteral(s, ..) if !s.is_empty() => s.clone(),
        _ => String::new(),
    };
    let is_const = !const_str.is_empty();
    ArgBuild::Ok(call_arg("SpCallArgument", "SP_CALL", "CA", &term, &[], &[], is_const, const_str))
}

// ---------------------------------------------------------------------------
// B6：`SP_COLOR`（SETCOLOR/SETBGCOLOR）/ `SP_FOR_NEXT`（FOR）/ `SP_TIMES`（TIMES）
// ---------------------------------------------------------------------------

/// `SpColorArgument` 的夹具串 `SC(<rgb>:<r>|<g>|<b>)`（`Argument.kt:232-242`）。
/// 四槽位固定：1 参形态首槽有值、3 参形态后三槽有值，缺的那侧落 `-`。
fn ser_color(rgb: &Option<Expr>, r: &Option<Expr>, g: &Option<Expr>, b: &Option<Expr>) -> String {
    format!("SC({}:{}|{}|{})", slot(rgb), slot(r), slot(g), slot(b))
}

/// `SpTimesArgument` 的夹具串 `TM(<dest>:<bits>)`：`bits` 是 `f64` 的 IEEE-754 位型
/// （16 位小写十六进制）。位型相同即数值相同，绕开跨语言十进制格式化（K18）。
fn ser_times(dest: &Expr, bits: u64) -> String {
    format!("TM({}:{:016x})", dest.describe(), bits)
}

/// `BitArgument` 的夹具串 `BT(<dest>|<bit>|…)`（`Argument.kt:96-98`）：目标 + 位序号列表，
/// 位序号是构造结果（截断/个数/常量值），不落盘就只比得出 class/shape。
fn ser_bit(dest: &Expr, bits: &[Expr]) -> String {
    format!(
        "BT({}|{})",
        dest.describe(),
        bits.iter().map(|b| b.describe()).collect::<Vec<_>>().join("|")
    )
}

/// `SpVarSetArgument` 的夹具串 `VS(<dest>:<term>:<start>:<end>)`（`Argument.kt:411-418`）：
/// 缺省 `term`（`StrLiteral("")` / `IntLiteral(0)`）必须真落，否则「省略」与「显式写默认值」不可分。
fn ser_var_set(dest: &Expr, term: &Option<Expr>, start: &Option<Expr>, end: &Option<Expr>) -> String {
    format!("VS({}:{}:{}:{})", dest.describe(), slot(term), slot(start), slot(end))
}

/// `SpCVarSetArgument` 的夹具串 `CV(<dest>:<index>:<term>:<start>:<end>)`（`Argument.kt:188-196`）。
fn ser_cvar_set(
    dest: &Expr,
    index: &Option<Expr>,
    term: &Option<Expr>,
    start: &Option<Expr>,
    end: &Option<Expr>,
) -> String {
    format!(
        "CV({}:{}:{}:{}:{})",
        dest.describe(),
        slot(index),
        slot(term),
        slot(start),
        slot(end)
    )
}

/// `SpForNextArgument` 的四槽位串（`REPEAT` 与 `FOR` 共用；缺省字面量必须真落进串里）。
fn describe_fn(cnt: &Expr, start: &Option<Expr>, end: &Option<Expr>, step: &Option<Expr>) -> String {
    format!("FN({}:{}:{}:{})", cnt.describe(), slot(start), slot(end), slot(step))
}

/// `TIMES` 的分割点：第一个**圆括号深度 0** 的逗号 token（`ArgBuilders.kt:614-626`；
/// 方括号不参与判定，与原版 `LexicalAnalyzer.cs:836-843` 的 `nestBracketS` 同口径）。
fn top_level_comma(tokens: &[crate::lexer::Token]) -> Option<usize> {
    let mut paren = 0i32;
    for (i, t) in tokens.iter().enumerate() {
        if t.kind != TokKind::Sym {
            continue;
        }
        match t.text.as_str() {
            "(" => paren += 1,
            ")" => {
                if paren > 0 {
                    paren -= 1;
                }
            }
            "," => {
                if paren == 0 {
                    return Some(i);
                }
            }
            _ => {}
        }
    }
    None
}

/// `ReadDouble`（`ArgBuilders.kt:587-605`，spec `LexicalAnalyzer.cs:232-266`）：
/// 可选符号 → 数字/`.` → 可选 `e|E` → 可选 `-` → 数字/`.`；扫到哪算到哪，再对子串解析。
/// 空串/畸形返回 `Err`，调用方按原版 catch 补 `0.0`（只告警，不改构造结果）。
fn read_double(st: &mut CharStream) -> Result<f64, ()> {
    let start = st.pointer();
    if st.current() == '-' || st.current() == '+' {
        st.shift();
    }
    while !st.eos() {
        let c = st.current();
        if !c.is_numeric() && c != '.' {
            break;
        }
        st.shift();
    }
    if st.current() == 'e' || st.current() == 'E' {
        st.shift();
        if st.current() == '-' {
            st.shift();
        }
        while !st.eos() {
            let c = st.current();
            if !c.is_numeric() && c != '.' {
                break;
            }
            st.shift();
        }
    }
    let end = st.pointer();
    st.substring(start, end - start).parse::<f64>().map_err(|_| ())
}

/// 把字符流定位到 UTF-16 列 `target`（Kotlin `st.jump(comma.col + 1)` 的等价；
/// Rust 的 `jump` 是码位增量，语料里有代理对时直接加会偏，故按列推进）。
fn seek_col(st: &mut CharStream, target: i32) {
    while !st.eos() && st.col() < target {
        st.shift();
    }
}

/// `SP_COLOR`（`ArgBuilders.kt:1294-1317`，spec `ArgumentParser.cs:1937-1982`）。
///
/// `checkTypes([INT,INT,INT], minArg=1)`：**多于 3 参只告警并截到 3**（`tooMany` 是 warn，
/// 不失败，`ArgBuilders.kt:208/223-226`），恰 2 参才是「参数个数不正确」。
/// 常量三元全有才折 `constInt = (r shl 16) + (g shl 8) + b`。
fn color(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.is_empty() {
        return ArgBuild::Fail;
    }
    let n = list.len().min(3);
    for e in list.iter().take(n) {
        match e {
            None => return ArgBuild::Fail,
            Some(x) if x.operand_type() != OperandType::Int => return ArgBuild::Fail,
            _ => {}
        }
    }
    if list.len() == 2 {
        return ArgBuild::Fail;
    }
    if list.len() < 3 {
        let rgb = list[0].clone();
        let ci = const_int_of(&rgb);
        return ArgBuild::Ok(BuiltArg {
            class: "SpColorArgument",
            shape: "SP_COLOR",
            is_const: ci.is_some(),
            const_str: String::new(),
            const_int: ci.unwrap_or(0),
            term: None,
            multi: Some(ser_color(&rgb, &None, &None, &None)),
        });
    }
    let r = list[0].clone();
    let g = list[1].clone();
    let b = list[2].clone();
    let (is_const, const_int) = match (const_int_of(&r), const_int_of(&g), const_int_of(&b)) {
        (Some(rr), Some(gg), Some(bb)) => (true, (rr << 16) + (gg << 8) + bb),
        _ => (false, 0),
    };
    ArgBuild::Ok(BuiltArg {
        class: "SpColorArgument",
        shape: "SP_COLOR",
        is_const,
        const_str: String::new(),
        const_int,
        term: None,
        multi: Some(ser_color(&None, &r, &g, &b)),
    })
}

/// `SP_FOR_NEXT`（`ArgBuilders.kt:1137-1152`，spec `ArgumentParser.cs:1558-1604`）。
///
/// `checkTypes([INT, null, INT, INT], minArg=3)`：第 2 槽不限类型，**多于 4 参只告警截断**；
/// 首参必须 `changeable`（`VarRef` 且非 const），且不能是角色数据变量
/// （`VarInfo.isCharacterData`，`expr.rs:507` 的表里带这一列）。
fn for_next(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 3 {
        return ArgBuild::Fail;
    }
    let n = list.len().min(4);
    for i in 0..n {
        // 第 2 槽（下标 1）不限类型（`types[1] == null` ⇒ 连 null 实参一起跳过）。
        if i == 1 {
            continue;
        }
        match &list[i] {
            None => return ArgBuild::Fail,
            Some(x) if x.operand_type() != OperandType::Int => return ArgBuild::Fail,
            _ => {}
        }
    }
    let cnt = match &list[0] {
        Some(Expr::VarRef { name, sub_key, indices, is_no_arg, ty, is_const }) => {
            if *is_const {
                return ArgBuild::Fail;
            }
            Expr::VarRef {
                name: name.clone(),
                indices: indices.clone(),
                is_no_arg: *is_no_arg,
                ty: *ty,
                is_const: false,
                sub_key: sub_key.clone(),
            }
        }
        _ => return ArgBuild::Fail,
    };
    if let Expr::VarRef { name, sub_key, .. } = &cnt {
        if let Some(info) = loose.resolve_variable(name, sub_key.as_deref()) {
            if info.char_data {
                return ArgBuild::Fail;
            }
        }
    }
    let start = list[1].clone().unwrap_or(Expr::IntLiteral(0, -1, -1));
    if start.operand_type() != OperandType::Int {
        return ArgBuild::Fail;
    }
    let end = list[2].clone();
    let step = list.get(3).cloned().flatten().unwrap_or(Expr::IntLiteral(1, -1, -1));
    ArgBuild::Ok(BuiltArg {
        class: "SpForNextArgument",
        shape: "SP_FOR_NEXT",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(describe_fn(&cnt, &Some(start), &end, &Some(step))),
    })
}

/// `SP_TIMES`（`ArgBuilders.kt:548-578`，spec `ArgumentParser.cs:345-395`）。
///
/// 首参按**顶层逗号**切出词表后归约成表达式，必须是 INT `VarRef` 且非 const；
/// 逗号之后**走字符流**读实数前缀（不是表达式！），越过逗号即行尾则「参数不足」。
/// 读不出实数告警并补 `0.0`，余字非空只告警 —— 两条告警都不改构造结果。
fn times(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => t,
        Err(_) => return ArgBuild::Fail,
    };
    if tokens.iter().any(|t| t.kind == TokKind::Form) {
        return ArgBuild::Skip;
    }
    let comma = match top_level_comma(&tokens) {
        Some(i) if i + 1 < tokens.len() => i,
        _ => return ArgBuild::Fail,
    };
    let var_expr = {
        let mut p = expr::ExprParser::new(&tokens[..comma], loose);
        match p.reduce_expression_term() {
            Ok(Some(t)) => t,
            _ => return ArgBuild::Fail,
        }
    };
    let dest = match &var_expr {
        Expr::VarRef { name, sub_key, indices, is_no_arg, ty, is_const } => {
            if *ty != OperandType::Int || *is_const {
                return ArgBuild::Fail;
            }
            Expr::VarRef {
                name: name.clone(),
                indices: indices.clone(),
                is_no_arg: *is_no_arg,
                ty: *ty,
                is_const: false,
                sub_key: sub_key.clone(),
            }
        }
        _ => return ArgBuild::Fail,
    };
    // 逗号之后从**新的流**定位到 `comma.col + 1`：`CharStream::jump` 是码位增量，
    // 必须先有 `pointer = 0` 的流，再按 UTF-16 列推进（`seek_col`）。
    let mut body = CharStream::new(text);
    seek_col(&mut body, tokens[comma].col + 1);
    if body.eos() {
        return ArgBuild::Fail;
    }
    lexer.skip_white_space(&mut body);
    let value = read_double(&mut body).unwrap_or(0.0);
    // 数字之后的余字是 level-1 TooManyArg（只告警，值照留）—— 不改构造结果，故此处不判。
    ArgBuild::Ok(BuiltArg {
        class: "SpTimesArgument",
        shape: "SP_TIMES",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(ser_times(&dest, value.to_bits())),
    })
}

// ---------------------------------------------------------------------------
// B7a：`BIT_ARG`（SETBIT/CLEARBIT/INVERTBIT）/ `SP_VAR_SET`（VARSET）/ `SP_CVAR_SET`（CVARSET）
// ---------------------------------------------------------------------------

/// 可变参数位的左值判定（`ArgBuilders.kt:243-248`，spec `ArgumentBuilder.cs:92-105`）：
/// 槽位非空 + 是 `VarRef` + 非 const，三者缺一即失败（夹具只落 `F`）。
fn changeable(list: &[Option<Expr>], index1: usize) -> Result<Expr, ()> {
    match list.get(index1 - 1) {
        Some(Some(e @ Expr::VarRef { is_const: false, .. })) => Ok(e.clone()),
        _ => Err(()),
    }
}

/// `BIT_ARG`（`ArgBuilders.kt:1193-1204`，spec `ArgumentParser.cs:1726-1764`）。
///
/// `checkTypes([INT,INT], minArg=2, argAny=true)`：**`argAny` 时超出 `types` 的下标取末位**
/// （`ArgBuilders.kt:229`，即第 3 参起仍按 `INT` 判），且每个非空实参都要有 INT 型；
/// 位序号是常量时必须落在 `0..=63`。
fn bit_arg(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 2 {
        return ArgBuild::Fail;
    }
    for e in list.iter() {
        match e {
            None => return ArgBuild::Fail,
            Some(x) if x.operand_type() != OperandType::Int => return ArgBuild::Fail,
            _ => {}
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return ArgBuild::Fail,
    };
    let mut bits: Vec<Expr> = Vec::new();
    for e in list[1..].iter() {
        match e {
            Some(x) => {
                if let Some(v) = const_int_of(&Some(x.clone())) {
                    if !(0..=63).contains(&v) {
                        return ArgBuild::Fail;
                    }
                }
                bits.push(x.clone());
            }
            None => return ArgBuild::Fail,
        }
    }
    ArgBuild::Ok(BuiltArg {
        class: "BitArgument",
        shape: "BIT_ARG",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(ser_bit(&dest, &bits)),
    })
}

/// `SP_VAR_SET`（`ArgBuilders.kt:1215-1240`，spec `ArgumentParser.cs:1766-1852`）。
///
/// `checkTypes([VOID,VOID,INT,INT], minArg=1, argAny=false)`：前两槽 `VOID` 即不限类型；
/// `argAny=false` 时多出的实参只告警（`tooMany`），不失败。缺省 `term` 只服务**整参省略**
/// （`VARSET LOCAL`）：目标为 STR 时 `StrLiteral("")`，否则 `IntLiteral(0)`。
/// 第 3 参起而目标不是一维数组只 `warn`（不改构造结果）。
fn var_set(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.is_empty() {
        return ArgBuild::Fail;
    }
    let n = list.len().min(4);
    for i in 0..n {
        // `VOID` 槽≠「可空」：`types[i] == null` 才豁免（`ArgBuilders.kt:228`），
        // 而 `VOID` 是非 null 常量 ⇒ 空槽照样「第N个参数无法识别」（`:232-233`）。
        if list[i].is_none() {
            return ArgBuild::Fail;
        }
        // 第 3/4 槽是 INT，前两槽 VOID（不限类型）。
        if i >= 2 {
            match &list[i] {
                Some(x) if x.operand_type() != OperandType::Int => return ArgBuild::Fail,
                _ => {}
            }
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return ArgBuild::Fail,
    };
    let dest_ty = dest.operand_type();
    let term = list
        .get(1)
        .cloned()
        .flatten()
        .unwrap_or(if dest_ty == OperandType::Str {
            Expr::StrLiteral(String::new(), -1, -1)
        } else {
            Expr::IntLiteral(0, -1, -1)
        });
    if term.operand_type() != dest_ty {
        return ArgBuild::Fail;
    }
    let start = list.get(2).cloned().flatten();
    let end = list.get(3).cloned().flatten();
    ArgBuild::Ok(BuiltArg {
        class: "SpVarSetArgument",
        shape: "SP_VAR_SET",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(ser_var_set(&dest, &Some(term), &start, &end)),
    })
}

/// `SP_CVAR_SET`（`ArgBuilders.kt:1249-1275`，spec `ArgumentParser.cs:1854-1922`）。
///
/// `checkTypes([VOID,VOID,VOID,INT,INT], minArg=1)`：前三槽不限类型，第 4/5 槽 INT。
/// 目标必须是角色数据变量且不能是二维；缺省 `index = IntLiteral(0)`、`term` 按目标类型
/// （`StrLiteral("")` / `IntLiteral(0)`）；第 4 参起而目标不是一维数组只 `warn`。
fn c_var_set(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.is_empty() {
        return ArgBuild::Fail;
    }
    let n = list.len().min(5);
    for i in 0..n {
        // 同 `SP_VAR_SET`：VOID 槽只豁免「类型」，不豁免「空槽」。
        if list[i].is_none() {
            return ArgBuild::Fail;
        }
        if i >= 3 {
            match &list[i] {
                Some(x) if x.operand_type() != OperandType::Int => return ArgBuild::Fail,
                _ => {}
            }
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return ArgBuild::Fail,
    };
    let info = match &dest {
        Expr::VarRef { name, sub_key, .. } => loose.resolve_variable(name, sub_key.as_deref()),
        _ => None,
    };
    if let Some(v) = &info {
        // 「第1个参数不是角色变量」/「第1个参数不能是二维变量」两种 fail 夹具同形。
        if !v.char_data || v.dimension == 2 {
            return ArgBuild::Fail;
        }
    }
    let dest_ty = dest.operand_type();
    let index = list.get(1).cloned().flatten().unwrap_or(Expr::IntLiteral(0, -1, -1));
    let term = list
        .get(2)
        .cloned()
        .flatten()
        .unwrap_or(if dest_ty == OperandType::Str {
            Expr::StrLiteral(String::new(), -1, -1)
        } else {
            Expr::IntLiteral(0, -1, -1)
        });
    if term.operand_type() != dest_ty {
        return ArgBuild::Fail;
    }
    let start = list.get(3).cloned().flatten();
    let end = list.get(4).cloned().flatten();
    ArgBuild::Ok(BuiltArg {
        class: "SpCVarSetArgument",
        shape: "SP_CVAR_SET",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(ser_cvar_set(&dest, &Some(index), &Some(term), &start, &end)),
    })
}


// ---------------------------------------------------------------------------
// B7b：`VAR_INT`（PRINTDATA*）/ `SP_INPUT`（INPUT 族）/ `SP_BUTTON`（PRINTBUTTON*）
// ---------------------------------------------------------------------------

/// `PrintDataArgument` 的夹具串 `PD(<dest>)`（`Argument.kt:124-126`）：目标可空
/// （省参语句不取任何变量，`ArgBuilders.kt:1179`）。
fn ser_print_data(dest: &Option<Expr>) -> String {
    format!("PD({})", slot(dest))
}

/// `SpButtonArgument` 的夹具串 `BN(<printStr>:<word>)`（`Argument.kt:183-185`）。
fn ser_button(print_str: &Option<Expr>, word: &Option<Expr>) -> String {
    format!("BN({}:{})", slot(print_str), slot(word))
}

/// `SpInputsArgument` 的夹具串 `SI(<def>:<mouse>:<canSkip>)`（`Argument.kt:303-305`）。
fn ser_inputs(def: &Option<Expr>, mouse: &Option<Expr>, skip: &Option<Expr>) -> String {
    format!("SI({}:{}:{})", slot(def), slot(mouse), slot(skip))
}

/// `VAR_INT`（`ArgBuilders.kt:1177-1182`，spec `ArgumentParser.cs` 的 PRINTDATA 族）。
///
/// 空参直接给 `PrintDataArgument(null)`（不失败）；否则 `checkTypes([INT], minArg=0, argAny=false)`：
/// 多出的实参只 `tooMany` 告警、不失败，第 1 参必须 INT 且非空，再走 `changeable`。
fn var_int(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.is_empty() {
        return ArgBuild::Ok(BuiltArg {
            class: "PrintDataArgument",
            shape: "VAR_INT",
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            term: None,
            multi: Some(ser_print_data(&None)),
        });
    }
    match &list[0] {
        None => return ArgBuild::Fail,
        Some(x) if x.operand_type() != OperandType::Int => return ArgBuild::Fail,
        _ => {}
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return ArgBuild::Fail,
    };
    ArgBuild::Ok(BuiltArg {
        class: "PrintDataArgument",
        shape: "VAR_INT",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(ser_print_data(&Some(dest))),
    })
}

/// `SP_INPUT` / `SP_INPUTS` 三槽位形态的共用解析结果（`def` / `mouse` / `canSkip`）。
enum Slot3 {
    Got(Option<Expr>, Option<Expr>, Option<Expr>),
    Skip,
    Fail,
}

/// `SP_INPUT`（`ArgBuilders.kt:732-745`，spec `ArgumentParser.cs:2386-2425`）的三槽位。
///
/// 不调 `checkTypes`：**逐项判 INT，省略位（null）不判、超长也告警**（原版只取前 3 项），
/// 空/1/2/3 项分别落 `SpInputsArgument` 的 0/1/2/3 参形态（`shape` 仍是 `SP_INPUTS`）。
fn input_slot3(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> Slot3 {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return Slot3::Fail,
    };
    for e in list.iter() {
        if let Some(x) = e {
            if x.operand_type() != OperandType::Int {
                return Slot3::Fail;
            }
        }
    }
    Slot3::Got(
        list.first().cloned().flatten(),
        list.get(1).cloned().flatten(),
        list.get(2).cloned().flatten(),
    )
}

fn sp_input(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    match input_slot3(text, line, loose, cfg) {
        Slot3::Skip => ArgBuild::Skip,
        Slot3::Fail => ArgBuild::Fail,
        Slot3::Got(def, mouse, can_skip) => ArgBuild::Ok(BuiltArg {
            class: "SpInputsArgument",
            shape: "SP_INPUTS",
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            term: None,
            multi: Some(ser_inputs(&def, &mouse, &can_skip)),
        }),
    }
}

/// `SP_INPUTS`（`ArgBuilders.kt:752-773`，spec `ArgumentParser.cs:1149-1173`）：首参是 FORM 串。
///
/// 与 `SP_INPUT` 的 `pop_terms` 路径完全不同：**不跳任何空白、`trim=false`**
/// （`INPUTS   x` 的默认串保留前导空格），首段用 `AnalyseFormattedString(Comma)` 直接吃原文；
/// 其后才是逗号 + 表达式列表。列表首个非整数项只 `IgnoreArgBecauseNotInt` 告警（不失败）。
fn inputs_slot3(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> Slot3 {
    if text.is_empty() {
        return Slot3::Got(None, None, None);
    }
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let form = match lexer.analyse_formatted_string(&mut st, FormEnd::Comma, false, line) {
        Ok(f) => f,
        Err(_) => return Slot3::Fail,
    };
    let def = match expr::form_string_term(&form, loose, line, 0) {
        Ok(e) => e,
        Err(_) => return Slot3::Fail,
    };
    if st.eos() {
        return Slot3::Got(Some(def), None, None);
    }
    st.shift();
    let tokens = match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => t,
        Err(_) => return Slot3::Fail,
    };
    let mut p = expr::ExprParser::new(&tokens, loose);
    let list = match p.reduce_arguments(expr::ArgsEnd::Eol) {
        Ok(v) => v,
        Err(_) => return Slot3::Fail,
    };
    // `!st.eos || list.size > 1` 在原版只 `tooMany` 告警（不失败），故此处不判。
    match list.first() {
        None | Some(None) => Slot3::Got(Some(def), None, None),
        Some(Some(x)) if x.operand_type() != OperandType::Int => Slot3::Got(Some(def), None, None),
        Some(Some(x)) => Slot3::Got(Some(def), Some(x.clone()), list.get(1).cloned().flatten()),
    }
}

fn sp_inputs(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    match inputs_slot3(text, line, loose, cfg) {
        Slot3::Skip => ArgBuild::Skip,
        Slot3::Fail => ArgBuild::Fail,
        Slot3::Got(def, mouse, can_skip) => ArgBuild::Ok(BuiltArg {
            class: "SpInputsArgument",
            shape: "SP_INPUTS",
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            term: None,
            multi: Some(ser_inputs(&def, &mouse, &can_skip)),
        }),
    }
}

/// `SP_INPUT` / `SP_INPUTS` 的**结构化**构建：与串化路径 `input_slot3` / `inputs_slot3` 同判据，
/// 产出 `SpInputsArgument(def, mouse, canSkip)`
/// （`core-vm/src/main/kotlin/com/eratw/port/core/stmt/Argument.kt:303`；写侧
/// `ErbcWriter.kt:1034-1038` 三个 `internOpt` ⇒ `ArgTag.SP_INPUTS`=29）。
fn inputs_ast(
    arg_type: &str,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    let r = if arg_type == "SP_INPUTS" {
        inputs_slot3(text, line, loose, cfg)
    } else {
        input_slot3(text, line, loose, cfg)
    };
    match r {
        Slot3::Skip => SBuild::Skip,
        Slot3::Fail => SBuild::Fail,
        Slot3::Got(def, mouse, can_skip) => SBuild::Ok(SBuilt {
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::SpInputs(Box::new(SpInputsArg { def, mouse, can_skip })),
        }),
    }
}

/// `SP_TINPUT` / `SP_TINPUTS` 的**结构化**构建：判据与串化路径 `t_input` 逐字一致
/// （`ArgBuilders.kt:775-791`，spec `ArgumentParser.cs:1472-1556`），六槽位落
/// `SpTInputsArgument`（`Argument.kt:394-402`；写侧 `ErbcWriter.kt:1110-1117`
/// 六个 `internOpt` ⇒ `ArgTag.SP_TINPUTS`=42）。
/// 与同文件 `t_inputs_ast`（`SArg::Opts` 路径）的区别：这里按 `ArgBuilders.kt:778-784`
/// 的 `strDef` 两档**分别**取 types（`SP_TINPUTS` 用 str 档、`SP_TINPUT` 用 int 档），
/// 且落结构化 `SpTInputsArgument` 而非通用 `Opts`。收口时两者应统一。
fn t_inputs_ast_spec(
    arg_type: &str,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    let str_def = arg_type == "SP_TINPUTS";
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 {
        return SBuild::Fail;
    }
    let types: [OperandType; 6] = if str_def {
        [
            OperandType::Int,
            OperandType::Str,
            OperandType::Int,
            OperandType::Str,
            OperandType::Int,
            OperandType::Int,
        ]
    } else {
        [
            OperandType::Int,
            OperandType::Int,
            OperandType::Int,
            OperandType::Str,
            OperandType::Int,
            OperandType::Int,
        ]
    };
    for i in 0..list.len().min(types.len()) {
        if !slot_ok(&list, i, types[i]) {
            return SBuild::Fail;
        }
    }
    let g = |i: usize| list.get(i).cloned().flatten();
    SBuild::Ok(SBuilt {
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        arg: SArg::SpTInputs(Box::new(SpTInputsArg {
            time: g(0),
            def: g(1),
            disp: g(2),
            timeout: g(3),
            mouse: g(4),
            can_skip: g(5),
        })),
    })
}

/// `SP_BUTTON`（`ArgBuilders.kt:1284-1291`，spec `ArgumentParser.cs:1924-1935`）。
///
/// `checkTypes([STR,VOID], minArg=-1, argAny=false)`：`minArg<0` 时「实参少于 types 长度」
/// 直接判「参数不足」（`:222`），即**至少要 2 项**；第 1 项必须 STR，第 2 项 VOID 只要求非空。
fn button(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 2 {
        return ArgBuild::Fail;
    }
    match &list[0] {
        None => return ArgBuild::Fail,
        Some(x) if x.operand_type() != OperandType::Str => return ArgBuild::Fail,
        _ => {}
    }
    if list[1].is_none() {
        return ArgBuild::Fail;
    }
    let print_str = list[0].clone();
    let word = list[1].clone();
    ArgBuild::Ok(BuiltArg {
        class: "SpButtonArgument",
        shape: "SP_BUTTON",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(ser_button(&print_str, &word)),
    })
}


// ---------------------------------------------------------------------------
// B7c：`VAR_STR` / `SP_SWAP` / `SP_SWAPVAR` / `SP_SPLIT` / 数组三族 / `SP_HTML_PRINT` / `METHOD`
// ---------------------------------------------------------------------------

/// `defaultVar(name)`（`ArgBuilders.kt:250-251`）：一维 `[0]` 的整型占位变量。
fn default_var(name: &str, ty: OperandType) -> Expr {
    Expr::VarRef {
        name: name.to_string(),
        indices: vec![Expr::IntLiteral(0, -1, -1)],
        is_no_arg: false,
        ty,
        is_const: false,
        sub_key: None,
    }
}

fn const_str_of(term: &Option<Expr>) -> Option<String> {
    match term {
        Some(Expr::StrLiteral(s, ..)) => Some(s.clone()),
        _ => None,
    }
}

/// 槽位「必须存在且类型为 `ty`」的判定（`VOID` 槽只要求存在）。
fn slot_ok(list: &[Option<Expr>], i: usize, ty: OperandType) -> bool {
    match &list[i] {
        None => false,
        Some(x) => x.operand_type() == ty,
    }
}

/// `VAR_STR`（`ArgBuilders.kt:1185-1190`）：空参给 `RESULTS`（`defaultStrVar`），
/// 否则第 1 参必须是 STR 变量且非 const。
fn var_str(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    let dest = if list.is_empty() {
        Some(default_var("RESULTS", OperandType::Str))
    } else {
        if !slot_ok(&list, 0, OperandType::Str) {
            return ArgBuild::Fail;
        }
        match changeable(&list, 1) {
            Ok(d) => Some(d),
            Err(_) => return ArgBuild::Fail,
        }
    };
    ArgBuild::Ok(BuiltArg {
        class: "StrDataArgument",
        shape: "VAR_STR",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("SD({})", slot(&dest))),
    })
}

/// `SP_SWAP`（`ArgBuilders.kt:691-697`，nullable=false）：`checkTypes([INT,INT], minArg=-1)` ⇒
/// 至少 2 项、两项都必须是 INT（多出的只 `tooMany` 告警）。
fn swap(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 2 {
        return ArgBuild::Fail;
    }
    for i in 0..list.len().min(2) {
        if !slot_ok(&list, i, OperandType::Int) {
            return ArgBuild::Fail;
        }
    }
    ArgBuild::Ok(BuiltArg {
        class: "SpSwapCharaArgument",
        shape: "SP_SWAP",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("SW({}:{})", slot(&list[0]), slot(&list[1]))),
    })
}

/// `SP_SWAP` 的**结构化**构建：与串化路径 `swap` 同判据
/// （`ArgBuilders.kt:691-697`，spec `ArgumentParser.cs:1412-1443`），
/// 产出 `SpSwapCharaArgument(x, y)`（`Argument.kt:383-386`）。
///
/// 唯一的 nullable 码是 `COPYCHARA`（`ArgBuilders.kt:73`：`nullable = argType == SP_COPYCHARA`
/// ⇒ `minArg` 1、单参补 `null`，`:694`）；其余（`TWAIT` / `SWAPCHARA` /
/// `TOOLTIP_SETCOLOR` / `TEXT_BGC_ON`）必须两项。
/// 与同文件 4 参的 `swap_ast`（`SArg::Opts` 路径）区别：这里落结构化 `SpSwap` 并按
/// `arg_type`/`code_name` 判 nullable；收口时两者应统一。
fn swap_ast_spec(
    arg_type: &str,
    code_name: &str,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    let _ = arg_type;
    let nullable = code_name.eq_ignore_ascii_case("COPYCHARA");
    let mut list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    let given = list.len();
    if nullable && given == 1 {
        list.push(None);
    }
    if list.len() < 2 || given == 0 {
        return SBuild::Fail;
    }
    // 原样给出的项必须都在、都是 INT（`checkTypes([INT,INT], minArg)`）；补出来的
    // 第二槽是 nullable 的产物，不再过类型判。
    for i in 0..given.min(2) {
        if !slot_ok(&list, i, OperandType::Int) {
            return SBuild::Fail;
        }
    }
    SBuild::Ok(SBuilt {
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        arg: SArg::SpSwap {
            x: list.first().cloned().flatten(),
            y: list.get(1).cloned().flatten(),
        },
    })
}

/// `SP_SWAPVAR`（`ArgBuilders.kt:1164-1174`）：两项都在、都是变量、类型相同。
fn swap_var(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 2 || list[0].is_none() || list[1].is_none() {
        return ArgBuild::Fail;
    }
    let v1 = match changeable(&list, 1) {
        Ok(v) => v,
        Err(_) => return ArgBuild::Fail,
    };
    let v2 = match changeable(&list, 2) {
        Ok(v) => v,
        Err(_) => return ArgBuild::Fail,
    };
    if v1.operand_type() != v2.operand_type() {
        return ArgBuild::Fail;
    }
    ArgBuild::Ok(BuiltArg {
        class: "SpSwapVarArgument",
        shape: "SP_SWAPVAR",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("SV({}:{})", v1.describe(), v2.describe())),
    })
}

/// `SP_SPLIT`（`ArgBuilders.kt:1320-1333`）：`checkTypes([STR,STR,STR,INT], 3)`；第 3 参是
/// **目标数组变量**（`changeable`，且不能是标量），第 4 参可选（缺省 `RESULT`）。
/// 落盘只留目标**名字**（Kotlin `destVarName: String`），下标不进串。
fn split(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 3 {
        return ArgBuild::Fail;
    }
    let n = list.len().min(4);
    for i in 0..n {
        let want = if i < 3 { OperandType::Str } else { OperandType::Int };
        if !slot_ok(&list, i, want) {
            return ArgBuild::Fail;
        }
    }
    let dest = match changeable(&list, 3) {
        Ok(d) => d,
        Err(_) => return ArgBuild::Fail,
    };
    let dest_name = match &dest {
        Expr::VarRef { name, sub_key, .. } => {
            if let Some(info) = loose.resolve_variable(name, sub_key.as_deref()) {
                if info.dimension == 0 {
                    return ArgBuild::Fail;
                }
            }
            name.clone()
        }
        _ => return ArgBuild::Fail,
    };
    let num = if list.len() >= 4 {
        match changeable(&list, 4) {
            Ok(v) => Some(v),
            Err(_) => return ArgBuild::Fail,
        }
    } else {
        Some(default_var("RESULT", OperandType::Int))
    };
    ArgBuild::Ok(BuiltArg {
        class: "SpSplitArgument",
        shape: "SP_SPLIT",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!(
            "SPL({}:{}:{}:{})",
            slot(&list[0]),
            slot(&list[1]),
            dest_name,
            slot(&num)
        )),
    })
}

/// `SP_CONTROL_ARRAY`（`ArgBuilders.kt:1368-1376`）：`checkTypes([VOID,INT,INT], -1)` ⇒ 至少 3 项，
/// 第 1 项存在即可（`changeable` 再判变量），第 2/3 项 INT。
fn control_array(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 3 || list[0].is_none() {
        return ArgBuild::Fail;
    }
    for i in 1..list.len().min(3) {
        if !slot_ok(&list, i, OperandType::Int) {
            return ArgBuild::Fail;
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return ArgBuild::Fail,
    };
    ArgBuild::Ok(BuiltArg {
        class: "SpArrayControlArgument",
        shape: "SP_CONTROL_ARRAY",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!(
            "AC({}:{}:{})",
            dest.describe(),
            slot(&list[1]),
            slot(&list[2])
        )),
    })
}

/// `SP_SHIFT_ARRAY`（`ArgBuilders.kt:1379-1397`）：`checkTypes([VOID,INT,VOID,INT,INT], 3)`；
/// 目标必须是**一维数组**；`ARRAYSHIFT` 还要求第 1 与第 3 参同型；第 4 参缺省 `IntLiteral(0)`。
fn shift_array(
    code_name: &str,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 3 || list[0].is_none() || list[2].is_none() {
        return ArgBuild::Fail;
    }
    let n = list.len().min(5);
    for i in 0..n {
        // 0/2 槽是 VOID（只要存在），1/3/4 槽是 INT。
        let want = match i {
            1 | 3 | 4 => Some(OperandType::Int),
            _ => None,
        };
        if let Some(w) = want {
            if !slot_ok(&list, i, w) {
                return ArgBuild::Fail;
            }
        }
        if list[i].is_none() {
            return ArgBuild::Fail;
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return ArgBuild::Fail,
    };
    if let Expr::VarRef { name, sub_key, .. } = &dest {
        if let Some(info) = loose.resolve_variable(name, sub_key.as_deref()) {
            if info.dimension != 1 {
                return ArgBuild::Fail;
            }
        }
    }
    if code_name == "ARRAYSHIFT" {
        let t0 = list[0].as_ref().map(|e| e.operand_type());
        let t2 = list[2].as_ref().map(|e| e.operand_type());
        if t0 != t2 {
            return ArgBuild::Fail;
        }
    }
    let num1 = list.get(3).cloned().flatten().unwrap_or(Expr::IntLiteral(0, -1, -1));
    let num2 = list.get(4).cloned().flatten();
    ArgBuild::Ok(BuiltArg {
        class: "SpArrayShiftArgument",
        shape: "SP_SHIFT_ARRAY",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!(
            "AS({}:{}:{}:{}:{})",
            dest.describe(),
            slot(&list[1]),
            slot(&list[2]),
            slot(&Some(num1)),
            slot(&num2)
        )),
    })
}

/// `SP_COPY_ARRAY`（`ArgBuilders.kt:1400-1429`）：两个字符串常量名（数组），
/// `checkArrayName` 判「不是数组 / 是角色变量」；两者都可解析时再判维度与类型一致。
fn copy_array(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 2 {
        return ArgBuild::Fail;
    }
    for i in 0..2 {
        if !slot_ok(&list, i, OperandType::Str) {
            return ArgBuild::Fail;
        }
    }
    let n1 = const_str_of(&list[0]);
    let n2 = const_str_of(&list[1]);
    for name in [&n1, &n2].into_iter().flatten() {
        if let Some(info) = loose.resolve_variable(name, None) {
            if info.dimension == 0 || info.char_data {
                return ArgBuild::Fail;
            }
        }
    }
    if let (Some(a), Some(b)) = (&n1, &n2) {
        match (
            loose.resolve_variable(a, None),
            loose.resolve_variable(b, None),
        ) {
            (Some(i1), Some(i2)) => {
                if i1.dimension != i2.dimension || i1.ty != i2.ty {
                    return ArgBuild::Fail;
                }
            }
            _ => {}
        }
    }
    ArgBuild::Ok(BuiltArg {
        class: "SpCopyArrayArgument",
        shape: "SP_COPY_ARRAY",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("CP({}:{})", slot(&list[0]), slot(&list[1]))),
    })
}

/// `SP_HTML_PRINT`（`ArgBuilders.kt:1611-1628`）：`PRINT_V` 词法（`'…'` 视为串）→ 1–2 项，
/// 第 1 项 STR、第 2 项可空但必须 INT；两项都常量时缓存 `constStr`/`constInt`
/// （`Argument.kt:281-288`，A 行的三列要逐字节对上）。
fn html_print(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = if text.is_empty() {
        return ArgBuild::Fail; // 空参 ⇒ list.isEmpty() ⇒「参数不足」
    } else {
        match lexer.analyse(&mut st, LexEnd::EoL, flag::PRINT_V, line) {
            Ok(t) => t,
            Err(_) => return ArgBuild::Fail,
        }
    };
    let list = {
        let mut p = expr::ExprParser::new(&tokens, loose);
        match p.reduce_arguments(expr::ArgsEnd::Eol) {
            Ok(v) => v,
            Err(_) => return ArgBuild::Fail,
        }
    };
    if list.is_empty() || list.len() > 2 {
        return ArgBuild::Fail;
    }
    if !slot_ok(&list, 0, OperandType::Str) {
        return ArgBuild::Fail;
    }
    if list.len() > 1 {
        if !slot_ok(&list, 1, OperandType::Int) {
            return ArgBuild::Fail;
        }
    }
    let str_term = list[0].clone();
    let opt = list.get(1).cloned().flatten();
    let s = const_str_of(&str_term);
    let o = const_int_of(&opt);
    let (is_const, const_str, const_int) = match (&s, &o, &opt) {
        (Some(sv), _, None) => (true, sv.clone(), 0),
        (Some(sv), Some(ov), Some(_)) => (true, sv.clone(), *ov),
        _ => (false, String::new(), 0),
    };
    ArgBuild::Ok(BuiltArg {
        class: "SpHtmlPrint",
        shape: "SP_HTML_PRINT",
        is_const,
        const_str,
        const_int,
        term: None,
        multi: Some(format!("HP({}:{})", slot(&str_term), slot(&opt))),
    })
}

/// `METHOD`（`ArgBuilders.kt:512-518`，spec `ArgumentParser.cs:890-909`）：整行参数装进
/// `FuncCall(语句名, 实参列表, 返回类型)`；返回类型走宽松 resolver（`resolveFunction`），
/// 取不到时 `Int`（与 Kotlin `?: OperandType.INT` 同口径）。
fn method(code_name: &str, text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    let ty = loose.resolve_function(code_name).unwrap_or(OperandType::Int);
    let call = Expr::FuncCall {
        name: code_name.to_string(),
        args: list,
        ty,
     line: -1, col: -1 };
    ArgBuild::Ok(BuiltArg {
        class: "MethodArgument",
        shape: "METHOD",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("MD({})", call.describe())),
    })
}

// ---------------------------------------------------------------------------
// B7d：`SP_TINPUT`/`SP_TINPUTS` / `SP_POWER` / `SP_HTMLSPLIT` / `SP_SAVECHARA` /
//       `SP_SAVEDATA` / `SP_SETIMAGELAYERL`
// ---------------------------------------------------------------------------

/// `SP_TINPUT` / `SP_TINPUTS`（`ArgBuilders.kt:775-791`，spec `ArgumentParser.cs:1472-1556`）。
///
/// `checkTypes` 的 `types` 按 `strDef` 分两档（第 2 槽 STR 还是 INT），`minArg = 2`、
/// `argAny = false` ⇒ 前 2 项必检、其余只检到 `types` 长度为止（多出的只 `tooMany` 告警），
/// 六个槽位全落 `SpTInputsArgument`（`shape` 恒 `SP_TINPUTS`，`Argument.kt:394-402`）。
fn t_input(str_def: bool, text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 2 {
        return ArgBuild::Fail;
    }
    let types: [OperandType; 6] = if str_def {
        [OperandType::Int, OperandType::Str, OperandType::Int, OperandType::Str, OperandType::Int, OperandType::Int]
    } else {
        [OperandType::Int, OperandType::Int, OperandType::Int, OperandType::Str, OperandType::Int, OperandType::Int]
    };
    for i in 0..list.len().min(types.len()) {
        if !slot_ok(&list, i, types[i]) {
            return ArgBuild::Fail;
        }
    }
    let s = |i: usize| slot(&list.get(i).cloned().flatten());
    ArgBuild::Ok(BuiltArg {
        class: "SpTInputsArgument",
        shape: "SP_TINPUTS",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("TI({}:{}:{}:{}:{}:{})", s(0), s(1), s(2), s(3), s(4), s(5))),
    })
}

/// `SP_POWER`（`ArgBuilders.kt:1154-1161`）：`checkTypes([INT,INT,INT], -1)` ⇒ 至少 3 项、
/// 三项全 INT；目标走 `changeable`。
fn power(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 3 {
        return ArgBuild::Fail;
    }
    for i in 0..3 {
        if !slot_ok(&list, i, OperandType::Int) {
            return ArgBuild::Fail;
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return ArgBuild::Fail,
    };
    ArgBuild::Ok(BuiltArg {
        class: "SpPowerArgument",
        shape: "SP_POWER",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("PW({}:{}:{})", dest.describe(), slot(&list[1]), slot(&list[2]))),
    })
}

/// `SP_HTMLSPLIT`（`ArgBuilders.kt:1335-1357`，spec `ArgumentParser.cs:2032-2080`）：
/// `checkTypes([STR,STR,INT], 1)`；第 2 参是非角色一维数组变量（CMP-50③，维度 0/2/3 全不合法），
/// 第 3 参缺省 `RESULT`；目标只落名字。
fn html_split(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.is_empty() {
        return ArgBuild::Fail;
    }
    for i in 0..list.len().min(3) {
        let want = if i < 2 { OperandType::Str } else { OperandType::Int };
        if !slot_ok(&list, i, want) {
            return ArgBuild::Fail;
        }
    }
    let mut dest_name = "RESULTS".to_string();
    if list.len() >= 2 {
        let v = match changeable(&list, 2) {
            Ok(v) => v,
            Err(_) => return ArgBuild::Fail,
        };
        if let Expr::VarRef { name, sub_key, .. } = &v {
            if let Some(info) = loose.resolve_variable(name, sub_key.as_deref()) {
                if info.dimension != 1 || info.char_data {
                    return ArgBuild::Fail;
                }
            }
            dest_name = name.clone();
        } else {
            return ArgBuild::Fail;
        }
    }
    let num = if list.len() >= 3 {
        match changeable(&list, 3) {
            Ok(v) => Some(v),
            Err(_) => return ArgBuild::Fail,
        }
    } else {
        Some(default_var("RESULT", OperandType::Int))
    };
    ArgBuild::Ok(BuiltArg {
        class: "SpHtmlSplitArgument",
        shape: "SP_HTMLSPLIT",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!(
            "HS({}:{}:{})",
            slot(&list[0]),
            dest_name,
            slot(&num)
        )),
    })
}

/// `SP_SAVECHARA`（`ArgBuilders.kt:1458-1475`，spec `ArgumentParser.cs:2287-2333`）：
/// `checkTypes([STR,STR,INT], 3, argAny=true)`；第 3 参起的常量角色号要 `0 ≤ v ≤ Int.MAX` 且互不重复；
/// 构造的是 `ExpressionArrayArgument`（`shape` 恒 `INT_ANY`，`Argument.kt` 同 AR 串口径）。
fn save_chara(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 3 {
        return ArgBuild::Fail;
    }
    for i in 0..list.len() {
        let want = if i < 2 { OperandType::Str } else { OperandType::Int };
        if !slot_ok(&list, i, want) {
            return ArgBuild::Fail;
        }
    }
    let nums: Vec<Option<i64>> = list[2..].iter().map(const_int_of).collect();
    for (k, v) in nums.iter().enumerate() {
        let Some(id) = *v else { continue }; // 非常量（Kotlin `constInt()` 为 null）
        if id < 0 || id > i32::MAX as i64 {
            return ArgBuild::Fail;
        }
        for later in &nums[k + 1..] {
            if *later == *v {
                return ArgBuild::Fail;
            }
        }
    }
    let body = list
        .iter()
        .map(|e| match e {
            Some(t) => t.describe(),
            None => "-".to_string(),
        })
        .collect::<Vec<_>>()
        .join("|");
    ArgBuild::Ok(BuiltArg {
        class: "ExpressionArrayArgument",
        shape: "INT_ANY",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("AR({body})")),
    })
}

/// `SP_SAVEDATA`（`ArgBuilders.kt:724-729`）：`checkTypes([INT,STR], -1)` ⇒ 至少 2 项。
fn save_data(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 2 || !slot_ok(&list, 0, OperandType::Int) || !slot_ok(&list, 1, OperandType::Str) {
        return ArgBuild::Fail;
    }
    ArgBuild::Ok(BuiltArg {
        class: "SpSaveDataArgument",
        shape: "SP_SAVEDATA",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("SDT({}:{})", slot(&list[0]), slot(&list[1]))),
    })
}

/// `SP_SETIMAGELAYERL`（`ArgBuilders.kt:501-510`，spec `ArgumentBuilder.cs:2679-2728`）。
///
/// 不走通用 `checkTypes`：只显式验第 1 槽 STR、第 2 槽「非 STR」，第 3..8 槽不验类型，
/// 超 8 个实参**静默丢弃**（`:2719-2725`）；构造 `ExpressionsArgument`（`shape` = `EXPRESSIONS`）。
fn set_image_layer_l(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return ArgBuild::Fail,
    };
    if list.len() < 2 {
        return ArgBuild::Fail;
    }
    if !slot_ok(&list, 0, OperandType::Str) {
        return ArgBuild::Fail;
    }
    match &list[1] {
        None => return ArgBuild::Fail,
        Some(x) if x.operand_type() == OperandType::Str => return ArgBuild::Fail,
        _ => {}
    }
    let kept: Vec<String> = list
        .iter()
        .take(8)
        .map(|e| match e {
            Some(t) => t.describe(),
            None => "-".to_string(),
        })
        .collect();
    ArgBuild::Ok(BuiltArg {
        class: "ExpressionsArgument",
        shape: "EXPRESSIONS",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("EX({})", kept.join("|"))),
    })
}


// ---------------------------------------------------------------------------
// B7e：词列/切词层 —— `SP_VAR`（VARSIZE）/ `SP_SORTARRAY` / `SP_PRINT_RECT` +
//       `SP_PRINT_SPACE`（PRINT_SHAPE）/ `SP_DT_COLUMN_OPTIONS`
// ---------------------------------------------------------------------------

/// `lexWords`（`ParseSupport.kt:282-283`）：参数原文 → 词法词列（不走表达式归约）。
fn lex_words(text: &str, line: i32, cfg: &LexerConfig) -> Result<Vec<Token>, ()> {
    if text.is_empty() {
        return Ok(Vec::new());
    }
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => Ok(t),
        Err(_) => Err(()),
    }
}

/// `splitTerm`（`ParseSupport.kt:317-395`）：从 `pos` 起扫到 **圆括号/方括号深度 0** 的逗号
/// （或 `px` 词位）为止，切片后再 `reduceExpressionTerm(EoL)`；返回（表达式，下一词位）。
///
/// `px` 三合一判据（spec `ExpressionParser.cs:534-537`）：本层要求 `key_word_px`、
/// 词面 `px`、且下一词是逗号或行尾 —— 缺任一条件时 `px` 只是普通标识符
/// （`10 px + 1` 因此报未定义变量而不是当单位丢掉，CMP-53）。
fn split_term(
    tokens: &[Token],
    pos: usize,
    key_word_px: bool,
    loose: &LooseTables,
) -> Result<(Option<Expr>, usize), ()> {
    let start = pos;
    let mut i = pos;
    let mut paren = 0i32;
    let mut bracket = 0i32;
    while i < tokens.len() {
        let t = &tokens[i];
        match t.kind {
            TokKind::Sym => match t.text.as_str() {
                "(" => paren += 1,
                ")" => {
                    if paren == 0 {
                        break;
                    }
                    paren -= 1;
                }
                "[" => bracket += 1,
                "]" => {
                    if bracket == 0 {
                        break;
                    }
                    bracket -= 1;
                }
                "," => {
                    if paren == 0 && bracket == 0 {
                        break;
                    }
                }
                _ => {}
            },
            TokKind::Ident => {
                if paren == 0 && bracket == 0
                    && key_word_px
                    && t.text.eq_ignore_ascii_case("px")
                    && (i + 1 >= tokens.len() || tokens[i + 1].text == ",")
                {
                    break;
                }
            }
            _ => {}
        }
        i += 1;
    }
    if i == start {
        return Ok((None, i));
    }
    let mut p = expr::ExprParser::new(&tokens[start..i], loose);
    match p.reduce_expression_term() {
        Ok(e) => Ok((e, i)),
        Err(_) => Err(()),
    }
}

/// `findTopLevelComma`（`ArgBuilders.kt:891-902`）：**只按圆括号深度**判顶层逗号
/// （方括号不参与逗号判定，spec `LexicalAnalyzer.cs:836-839`）；找不到时返回 `tokens.len()`。
fn find_top_level_comma(tokens: &[Token], from: usize) -> usize {
    let mut paren = 0i32;
    for (i, t) in tokens.iter().enumerate().skip(from) {
        if t.kind == TokKind::Sym {
            match t.text.as_str() {
                "(" => paren += 1,
                ")" => paren -= 1,
                "," => {
                    if paren == 0 {
                        return i;
                    }
                }
                _ => {}
            }
        }
    }
    tokens.len()
}

/// 把词列 `[from, to)` 归约成单表达式项（`reduceExpressionTerm(EoL)`）；空/失败即 `Err`。
fn reduce_slice(tokens: &[Token], from: usize, to: usize, loose: &LooseTables) -> Result<Expr, ()> {
    if to <= from {
        return Err(());
    }
    let mut p = expr::ExprParser::new(&tokens[from..to], loose);
    match p.reduce_expression_term() {
        Ok(Some(e)) => Ok(e),
        _ => Err(()),
    }
}

/// `VARSIZE`（`ArgBuilders.kt:699-721`，spec `ArgumentParser.cs:516-546`）：
/// 第 1 词必须是标识符；变量必须存在（宽松档恒有）、且 `dimension != 0`、不是 `RAND`；
/// 多余词只 `ExtraCharacterAfterArg` 告警。
fn var_size(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return ArgBuild::Fail,
    };
    let Some(t) = tokens.first() else {
        return ArgBuild::Fail;
    };
    let name = match (t.kind, t.text.as_str()) {
        (TokKind::Ident, n) => n,
        _ => return ArgBuild::Fail,
    };
    if let Some(info) = loose.resolve_variable(name, None) {
        if info.dimension == 0 || name.eq_ignore_ascii_case("RAND") {
            return ArgBuild::Fail;
        }
    } else {
        return ArgBuild::Fail;
    }
    ArgBuild::Ok(BuiltArg {
        class: "SpVarsizeArgument",
        shape: "SP_VAR",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("VSz({name})")),
    })
}

/// `ARRAYSORT`（`ArgBuilders.kt:828-880`，spec `ArgumentParser.cs:697-800`）：
/// 目标必须是**一维数组变量**；方向词只认 `FORWARD`/`BACK`（缺省 ASCENDING），
/// 第 3/4 参是可选整型。只有目标、没有顶层逗号时（`ARRAYSORT X`）照原版直接构造：
/// 保持 `ASCENDING` 与 `num1 = 0`、`num2 = null`（`:846-851`）。
fn sort_array(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return ArgBuild::Fail,
    };
    if tokens.is_empty() {
        return ArgBuild::Fail;
    }
    let first_end = find_top_level_comma(&tokens, 0);
    let dest = match reduce_slice(&tokens, 0, first_end, loose) {
        Ok(e @ Expr::VarRef { is_const: false, .. }) => e,
        _ => return ArgBuild::Fail,
    };
    let dest_desc = dest.describe();
    if let Expr::VarRef { name, sub_key, .. } = &dest {
        if let Some(info) = loose.resolve_variable(name.as_str(), sub_key.as_deref()) {
            if info.dimension != 1 {
                return ArgBuild::Fail;
            }
        }
    }
    let mut order = "F";
    let mut num1: Option<Expr> = Some(Expr::IntLiteral(0, -1, -1));
    let mut num2: Option<Expr> = None;
    if first_end < tokens.len() {
        let mut pos = first_end + 1;
        let forward_back = |t: &Token| {
            t.kind == TokKind::Ident
                && (t.text.eq_ignore_ascii_case("FORWARD") || t.text.eq_ignore_ascii_case("BACK"))
        };
        match tokens.get(pos) {
            Some(t) if forward_back(t) => {
                if t.text.eq_ignore_ascii_case("BACK") {
                    order = "B";
                }
                pos += 1;
                if pos < tokens.len() && tokens[pos].kind == TokKind::Sym && tokens[pos].text == "," {
                    pos += 1;
                }
                if pos < tokens.len() {
                    let e = find_top_level_comma(&tokens, pos);
                    match reduce_slice(&tokens, pos, e, loose) {
                        Ok(t) if t.operand_type() == OperandType::Int => num1 = Some(t),
                        _ => return ArgBuild::Fail,
                    }
                    pos = e;
                    if pos < tokens.len() {
                        pos += 1;
                        let e2 = find_top_level_comma(&tokens, pos);
                        match reduce_slice(&tokens, pos, e2, loose) {
                            Ok(t) if t.operand_type() == OperandType::Int => num2 = Some(t),
                            _ => return ArgBuild::Fail,
                        }
                    }
                }
            }
            // 方向词之外的第 2 词是标识符 ⇒ 原版判「第 2 个参数必须是 FORWARD 或 BACK」。
            Some(t) if t.kind == TokKind::Ident => return ArgBuild::Fail,
            _ => {}
        }
    }
    ArgBuild::Ok(BuiltArg {
        class: "SpArraySortArgument",
        shape: "SP_SORTARRAY",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!(
            "ASort({dest_desc}:{order}:{}:{})",
            slot(&num1),
            slot(&num2)
        )),
    })
}

/// `PRINT_RECT` / `PRINT_SPACE`（`ArgBuilders.kt:1584-1608`，spec `ArgumentParser.cs:102-166`）。
///
/// 槽位**含空槽位**计数（原版每个逗号分隔位都向 list 追加一项）：个数判定按槽位数走
/// （`:144` `list.Count != 1 && list.Count != 4`），`TooManyArg` 只在该槽位非空时告警。
fn print_shape(max_arg: usize, text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return ArgBuild::Fail,
    };
    let mut slots = 0usize;
    let mut pos = 0usize;
    let mut params: Vec<String> = Vec::new();
    while pos < tokens.len() {
        // `splitPxTerm`（`:1525-1544`）：切一个允许 `px` 后缀的尺寸参数。
        let (term, next) = match split_term(&tokens, pos, true, loose) {
            Ok(v) => v,
            Err(_) => return ArgBuild::Fail,
        };
        let mut p = next;
        let is_px =
            p < tokens.len() && tokens[p].kind == TokKind::Ident && tokens[p].text.eq_ignore_ascii_case("px");
        if is_px {
            p += 1;
        }
        if p < tokens.len() && !(tokens[p].kind == TokKind::Sym && tokens[p].text == ",") {
            return ArgBuild::Fail;
        }
        pos = p;
        slots += 1;
        if let Some(t) = term {
            params.push(format!("{}/{}", t.describe(), if is_px { 1 } else { 0 }));
            // 超过 maxArg 只告警（`tooMany`），不改构造结果。
            let _ = slots > max_arg;
        }
        if pos < tokens.len() {
            pos += 1;
        }
    }
    if slots != 1 && slots != 4 {
        return ArgBuild::Fail;
    }
    ArgBuild::Ok(BuiltArg {
        class: "SpPrintShapeArgument",
        shape: "SP_PRINT_RECT",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!("PS({}:{})", params.len(), if params.is_empty() { "-".to_string() } else { params.join("|") })),
    })
}

/// `DT_COLUMN_OPTIONS`（`ArgBuilders.kt:1668-1700`，spec `ArgumentParser.cs:233-324`）：
/// `DT, COL, 选项名, 值[, …]`；当前只认 `default` 一种选项。
fn dt_column_options(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return ArgBuild::Fail,
    };
    if tokens.is_empty() {
        return ArgBuild::Fail;
    }
    let (dt, p1) = match split_term(&tokens, 0, false, loose) {
        Ok((Some(dt), p1)) => (dt, p1),
        _ => return ArgBuild::Fail,
    };
    if p1 >= tokens.len() {
        return ArgBuild::Fail;
    }
    let pos2 = p1 + 1;
    let (col, p2) = match split_term(&tokens, pos2, false, loose) {
        Ok((Some(col), p)) => (col, p),
        _ => return ArgBuild::Fail,
    };
    if p2 >= tokens.len() {
        return ArgBuild::Fail;
    }
    let mut pos = p2 + 1;
    let mut options: Vec<String> = Vec::new();
    let mut values: Vec<String> = Vec::new();
    while pos < tokens.len() {
        let id = tokens[pos].text.to_lowercase();
        pos += 1;
        if pos < tokens.len() && tokens[pos].kind == TokKind::Sym && tokens[pos].text == "," {
            pos += 1;
        }
        if pos >= tokens.len() {
            return ArgBuild::Fail;
        }
        if id != "default" {
            return ArgBuild::Fail;
        }
        options.push("DEFAULT".to_string());
        let e = find_top_level_comma(&tokens, pos);
        match reduce_slice(&tokens, pos, e, loose) {
            Ok(v) => values.push(v.describe()),
            Err(_) => return ArgBuild::Fail,
        }
        pos = e;
        if pos < tokens.len() && tokens[pos].kind == TokKind::Sym && tokens[pos].text == "," {
            pos += 1;
        }
    }
    ArgBuild::Ok(BuiltArg {
        class: "SpDtColumnOptions",
        shape: "SP_DT_COLUMN_OPTIONS",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(format!(
            "DTO({}:{}:{}|{})",
            dt.describe(),
            col.describe(),
            options.join(","),
            values.join("|")
        )),
    })
}

// ---------------------------------------------------------------------------
// B4：赋值（`SET` 与自增减行）
// ---------------------------------------------------------------------------

/// 赋值两段式的左值 + 运算符（生产侧 `LineParser.kt:346-394` 的 `destTokens` / `assignOp`）。
///
/// `dest_text` 是 [`crate::stmt::StmtRecord::dest_text`]（运算符之前的源文本），
/// `op` 是 `extra` 里 `op=` 之后的那一段（Kotlin `OperatorCode` 枚举名）。
pub struct AssignInfo<'a> {
    pub dest_text: &'a str,
    pub op: &'a str,
}

/// 左值词列 → `VarRef`（Kotlin `set()` 的 `destList` 三连判）。
///
/// 判据同 `ArgBuilders.kt:1773-1780`：空列表 / 首位空槽 / 多于一个 / 不是变量 / 是常量，
/// 五类一律失败（夹具只落 `F`，不落文案）。
fn parse_dest(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> Result<Expr, ()> {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => t,
        Err(_) => return Err(()),
    };
    // 左值里的 FORM 词不预挡：`@"…"` 在**下标位**是合法的变量下标（`GLOBALS:@"键"` /
    // `CFLAG:@"%ARGS%取消修正"`，eratohoreverse 8 条），Kotlin `Parser.kt:355-360` 把它
    // 折成变量下标的 `FormStringTerm`，最终仍是 `VarRef`。此处只保留尾判（必须落到一个
    // 非 const 的 `VarRef`），首部 FORM 形态照样在尾判被拒。

    let mut p = expr::ExprParser::new(&tokens, loose);
    let mut list = p.reduce_arguments(expr::ArgsEnd::Eol).map_err(|_| ())?;
    if list.is_empty() || list[0].is_none() || list.len() != 1 {
        return Err(());
    }
    match list.remove(0) {
        Some(e @ Expr::VarRef { is_const: false, .. }) => Ok(e),
        _ => Err(()),
    }
}

/// `SET` 的构造（`ArgBuilders.kt:1770-1968` / spec `ArgumentParser.cs:911-1145`）。
///
/// 分流按**左值类型**：INT / FLOAT / STR 三支的规则完全不同，
/// 所以左值必须先建出来（宽松档左值类型来自变量表，未知名一律 INT）。
fn set(a: &AssignInfo<'_>, text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> ArgBuild {
    // 单源：先落结构化（[`set_ast`]），再由 [`serialize_set`] 序列化成夹具串。
    // dump 与 codegen 因此走同一份判定，不存在「两套分支各自漂移」的窗口。
    match set_ast(a, text, line, loose, cfg) {
        SBuild::Ok(b) => ArgBuild::Ok(serialize_set(&b)),
        SBuild::Skip => ArgBuild::Skip,
        SBuild::Fail => ArgBuild::Fail,
    }
}

/// `SpSetArgument` 的夹具壳（`term` 列由 `multi` 承载，便于一次落 `ST(...)` 全字段）。
fn set_scalar(serial: String) -> BuiltArg {
    BuiltArg {
        class: "SpSetArgument",
        shape: "SP_SET",
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(serial),
    }
}

/// `SpSetArrayArgument` 的夹具壳。
fn set_array(serial: String, is_const: bool) -> BuiltArg {
    BuiltArg {
        class: "SpSetArrayArgument",
        shape: "SP_SET_ARRAY",
        is_const,
        const_str: String::new(),
        const_int: 0,
        term: None,
        multi: Some(serial),
    }
}

/// `ST(<dest>:<term>:<addConst>)` —— 两侧逐字节可比（`addConst` 不在 A 行的四列里，必须进串）。
fn describe_set(dest: &str, term: Option<&Expr>, add_const: bool) -> String {
    format!(
        "ST({}:{}:{})",
        dest,
        term.map(|t| t.describe()).unwrap_or_else(|| "-".to_string()),
        if add_const { 1 } else { 0 }
    )
}

/// `SA(<dest>:<term>|…:<常量表>)`，常量表取 `I(1,2)` / `S("a",…)` / `-`。
fn describe_set_array(dest: &str, terms: &[Option<Expr>], consts: &str) -> String {
    let body = terms
        .iter()
        .map(|t| match t {
            Some(e) => e.describe(),
            None => "-".to_string(),
        })
        .collect::<Vec<_>>()
        .join("|");
    format!("SA({dest}:{body}:{consts})")
}

/// 整数左值（`ArgBuilders.kt:1783-1846`）。
fn set_ast_int(
    op: OperatorCode,
    dest: Expr,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    use OperatorCode as Op;
    // `$=` 对整数左值是解析期错误（`ArgBuilders.kt:1784`）。
    if op == Op::AssignmentStr {
        return SBuild::Fail;
    }
    if op == Op::Increment || op == Op::Decrement {
        // 原版 `SkipWhiteSpace` 遇 `;` 直接吃到行尾（`ArgBuilders.kt:1786-1790`）。
        let rest = text.trim_start_matches([' ', '\t']);
        let rest = if rest.starts_with(';') { "" } else { rest };
        if !rest.is_empty() {
            return SBuild::Fail;
        }
        let delta = if op == Op::Increment { 1 } else { -1 };
        return SBuild::Ok(set_add_const(dest, delta));
    }
    let terms = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if terms.is_empty() || terms[0].is_none() {
        return SBuild::Fail;
    }
    if terms.len() == 1 {
        let term = terms.into_iter().next().and_then(|t| t).unwrap();
        // 只拒字符串右值（`CanNotAssignStrToInt`）；浮点右值由执行层截断（`:1808` / `:1822`）。
        if term.operand_type() == OperandType::Str {
            return SBuild::Fail;
        }
        match op {
            Op::Assignment => {
                let ci = const_int_of(&Some(term.clone()));
                let mut b = sset(dest, Some(term), false);
                if let Some(v) = ci {
                    b.is_const = true;
                    b.const_int = v;
                }
                return SBuild::Ok(b);
            }
            Op::Plus | Op::Minus => {
                if let Some(c) = const_int_of(&Some(term.clone())) {
                    return SBuild::Ok(set_add_const(dest, if op == Op::Plus { c } else { -c }));
                }
            }
            _ => {}
        }
        return match expr::reduce_binary_term(op, dest.clone(), term) {
            Ok(e) => SBuild::Ok(sset(dest, Some(e), false)),
            Err(_) => SBuild::Fail,
        };
    }
    // 多右值：只有 `=` 允许（`ArgBuilders.kt:1799-1817`）。
    if op != Op::Assignment {
        return SBuild::Fail;
    }
    let mut consts: Vec<i64> = Vec::new();
    let mut all_const = true;
    for t in &terms {
        let Some(e) = t else {
            return SBuild::Fail;
        };
        if e.operand_type() == OperandType::Str {
            return SBuild::Fail;
        }
        if all_const {
            match const_int_of(t) {
                Some(c) => consts.push(c),
                None => all_const = false,
            }
        }
    }
    SBuild::Ok(SBuilt {
        is_const: all_const,
        const_str: String::new(),
        const_int: 0,
        arg: SArg::SetArray {
            dest,
            terms,
            ints: if all_const { Some(consts) } else { None },
            strs: None,
        },
    })
}

/// 浮点左值（`ArgBuilders.kt:1867-1905`，4.981 fork 的第三型左值）。
///
/// 与整数支的差别只有两处，都是故意的：右值允许 INT（提升为 double），
/// 且**不做常量折叠**（`SpSetArgument` 只有 int/str 常量槽）。
fn set_ast_float(
    op: OperatorCode,
    dest: Expr,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    use OperatorCode as Op;
    if op == Op::AssignmentStr {
        return SBuild::Fail;
    }
    if op == Op::Increment || op == Op::Decrement {
        let rest = text.trim_start_matches([' ', '\t']);
        let rest = if rest.starts_with(';') { "" } else { rest };
        if !rest.is_empty() {
            return SBuild::Fail;
        }
        // 符号由运算符带，字面量恒 1.0（`:1876-1887`）。
        let plus = op == Op::Increment;
        let one = Expr::FloatLiteral(1.0, -1, -1);
        return match expr::reduce_binary_term(if plus { Op::Plus } else { Op::Minus }, dest.clone(), one) {
            Ok(e) => SBuild::Ok(sset(dest, Some(e), false)),
            Err(_) => SBuild::Fail,
        };
    }
    let terms = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if terms.is_empty() || terms[0].is_none() {
        return SBuild::Fail;
    }
    if terms.len() != 1 {
        if op != Op::Assignment {
            return SBuild::Fail;
        }
        for t in &terms {
            let Some(e) = t else {
                return SBuild::Fail;
            };
            if !is_numeric_operand(e) {
                return SBuild::Fail;
            }
        }
        return SBuild::Ok(SBuilt {
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::SetArray {
                dest,
                terms,
                ints: None,
                strs: None,
            },
        });
    }
    let term = terms.into_iter().next().and_then(|t| t).unwrap();
    if !is_numeric_operand(&term) {
        return SBuild::Fail;
    }
    if op == Op::Assignment {
        return SBuild::Ok(sset(dest, Some(term), false));
    }
    match expr::reduce_binary_term(op, dest.clone(), term) {
        Ok(e) => SBuild::Ok(sset(dest, Some(e), false)),
        Err(_) => SBuild::Fail,
    }
}

/// 浮点左值的右值判据：数值型（INT 或 FLOAT）才收（`ArgBuilders.kt:1984-1985`）。
fn is_numeric_operand(e: &Expr) -> bool {
    matches!(e.operand_type(), OperandType::Int | OperandType::Float)
}

/// 字符串左值（`ArgBuilders.kt:1907-1967`）。
fn set_ast_str(
    op: OperatorCode,
    dest: Expr,
    text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    use OperatorCode as Op;
    if op == Op::Assignment {
        // `=` 走整行 FORM 串（`ArgBuilders.kt:1917-1929`）：`trimStart(' ','\t')` 后按
        // `AnalyseFormToEol(trim = true)` 解析，term 恒是 `FormStringTerm`；
        // 缺子词时原版另置 `isConst = true` + `constStr = strs 拼接`。
        // TODO(verify)：`Config.SystemIgnoreStringSet`（出厂 false、语料 NO）打开时这一支
        // 应直接失败；夹具与生产都用默认配置，本批不覆盖该分叉。
        let rhs = text.trim_start_matches([' ', '\t']);
        let lexer = ErbLexer::new(cfg.clone());
        let mut st = CharStream::new(rhs);
        let form = match lexer.analyse_formatted_string(&mut st, FormEnd::EoL, true, line) {
            Ok(f) => f,
            Err(_) => return SBuild::Fail,
        };
        let term = match expr::form_string_term(&form, loose, line, 0) {
            Ok(t) => t,
            Err(_) => return SBuild::Fail,
        };
        let mut built = sset(dest, Some(term), false);
        if form.subs.is_empty() {
            built.is_const = true;
            built.const_str = form.strs.concat();
        }
        return SBuild::Ok(built);
    }
    if !matches!(op, Op::AssignmentStr | Op::Mult | Op::Plus) {
        return SBuild::Fail;
    }
    // 字符串左值三支（`'=` / `+=` / `*=`）的右值经 `popTerms` 解析，FORM token 在此
    // 落成 `Expr::Form`（`ArgBuilders.kt:1931-1964`）。
    let terms = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if terms.is_empty() || terms[0].is_none() {
        return SBuild::Fail;
    }
    if op == Op::AssignmentStr {
        if terms.len() == 1 {
            let e = terms.into_iter().next().and_then(|t| t).unwrap();
            if e.operand_type() == OperandType::Int {
                return SBuild::Fail;
            }
            let cs = const_str_of(&Some(e.clone()));
            let mut b = sset(dest, Some(e), false);
            if let Some(s) = cs {
                b.is_const = true;
                b.const_str = s;
            }
            return SBuild::Ok(b);
        }
        let mut consts: Vec<String> = Vec::new();
        let mut all_const = true;
        for t in &terms {
            let Some(e) = t else {
                return SBuild::Fail;
            };
            if e.operand_type() == OperandType::Int {
                return SBuild::Fail;
            }
            if all_const {
                match const_str_of(t) {
                    Some(s) => consts.push(s),
                    None => all_const = false,
                }
            }
        }
        return SBuild::Ok(SBuilt {
            is_const: all_const,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::SetArray {
                dest,
                terms,
                ints: None,
                strs: if all_const { Some(consts) } else { None },
            },
        });
    }
    // `*=` / `+=`：只允许单个右值，且类型必须能参与字符串运算（类型不匹配由
    // `reduce_binary_term` 抛错，`ArgBuilders.kt:1963-1964`）。
    if terms.len() != 1 {
        return SBuild::Fail;
    }
    let term = terms.into_iter().next().and_then(|t| t).unwrap();
    match expr::reduce_binary_term(op, dest.clone(), term) {
        Ok(e) => SBuild::Ok(sset(dest, Some(e), false)),
        Err(_) => SBuild::Fail,
    }
}

/// `SpForNextArgument` 的夹具串 `FN(<cnt>:<start>:<end>:<step>)`
/// （`Argument.kt:262-270`；四个槽位都落，否则「常量 n 已折」与「原样带表达式」无法区分）。
fn describe_for_next(end: &Expr) -> String {
    // `defaultVar("COUNT")`（`ArgBuilders.kt:250-251`）：`VarRef(COUNT, [0], INT)`。
    let cnt = Expr::VarRef {
        name: "COUNT".to_string(),
        indices: vec![Expr::IntLiteral(0, -1, -1)],
        is_no_arg: false,
        ty: OperandType::Int,
        is_const: false,
        sub_key: None,
    };
    format!(
        "FN({}:{}:{}:{})",
        cnt.describe(),
        Expr::IntLiteral(0, -1, -1).describe(),
        end.describe(),
        Expr::IntLiteral(1, -1, -1).describe()
    )
}

/// 夹具序列化：`A <行号> <类名> <shape> <isConst> "<constStr>" <constInt> <term>`。
pub fn describe_line(line: i32, arg: &BuiltArg) -> String {
    let term = match (&arg.multi, &arg.term) {
        (Some(m), _) => m.clone(),
        (None, Some(t)) => t.describe(),
        (None, None) => "-".to_string(),
    };
    format!(
        "A {} {} {} {} {} {} {}\n",
        line,
        arg.class,
        arg.shape,
        if arg.is_const { 1 } else { 0 },
        quote(&arg.const_str),
        arg.const_int,
        term
    )
}

fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

/// `ArgType` 名是否在 B1 批（单表达式与常量族）。
pub fn in_b1(arg_type: &str) -> bool {
    matches!(
        arg_type,
        "VOID"
            | "EXPRESSION"
            | "EXPRESSION_NULLABLE"
            | "INT_EXPRESSION"
            | "INT_EXPRESSION_NULLABLE"
            | "STR"
            | "KEYWORD"
            | "STR_NULLABLE"
            | "FORM_STR"
            | "FORM_STR_NULLABLE"
            // B3b：CASE 分支集合（27.5 万条）。
            | "CASE"
            // B4：赋值族（22.6 万条；左值走 `build_stmt` 的 `AssignInfo`）。
            | "SP_SET"
            | "SP_SET_ARRAY"
            | "SP_SETS"
            | "SP_SETS_ARRAY"
            // B5：CALL 族静态名四型（15.45 万条；`CALLFORM` 族留给 P2-2c）。
            | "SP_CALL"
            | "SP_CALLF"
            | "SP_CALLCSHARP"
            | "SP_CALLSTR"
            // B6：颜色 / 循环 / 次数三型（36,123 行）。
            | "SP_COLOR"
            | "SP_FOR_NEXT"
            | "SP_TIMES"
            // B7a：位操作 / 赋值三型（4,543 行）。
            | "BIT_ARG"
            | "SP_VAR_SET"
            | "SP_CVAR_SET"
            // B7b：打印数据 / 输入 / 按钮三型（6,393 行）。
            | "VAR_INT"
            | "SP_INPUT"
            | "SP_BUTTON"
            // B7c：串数据 / 交换 / 切分 / 数组三族 / HTML 打印 / 方法调用九型（约 2,081 行）。
            | "VAR_STR"
            | "SP_SWAP"
            | "SP_SWAPVAR"
            | "SP_SPLIT"
            | "SP_CONTROL_ARRAY"
            | "SP_SHIFT_ARRAY"
            | "SP_COPY_ARRAY"
            | "SP_HTML_PRINT"
            | "METHOD"
            // B7d：TINPUT 族 / 幂 / HTML 切分 / 角色存档 / 存盘 / 图层七型（约 65 行）。
            | "SP_TINPUT"
            | "SP_TINPUTS"
            | "SP_POWER"
            | "SP_HTMLSPLIT"
            | "SP_SAVECHARA"
            | "SP_SAVEDATA"
            | "SP_SETIMAGELAYERL"
            // B7e：词列/切词层五型（约 22 行）。
            | "SP_VAR"
            | "SP_SORTARRAY"
            | "SP_PRINT_RECT"
            | "SP_PRINT_SPACE"
            | "SP_DT_COLUMN_OPTIONS"
            // SpGetIntArgument（SAVENOS / PRINTCPERLINE）。
            | "SP_GETINT"
            // P2-2c：FORM 串族三型（约 1,881 行）。
            | "SP_CALLFORM"
            | "SP_CALLFORMF"
            | "SP_INPUTS"
    )
}

/// FORM 串族（要 `FormStringTerm`，B2b 起逐步消，当前算「类型未移植」而不是「形态未移植」）。
pub fn is_form_type(arg_type: &str) -> bool {
    matches!(arg_type, "FORM_STR_ANY")
}

/// B2 批（`PRINT` 家族）与同形态类型：`argType` 为 `PRINT` 时真正的形态要看语句名后缀；
/// `STR_EXPRESSION` / `SP_PRINTV` 则是直给的（`LOADCHARA`/`PLAYBGM` 等 12 个码）。
pub fn in_b2(arg_type: &str, code_name: &str) -> bool {
    matches!(
        arg_type,
        "STR_EXPRESSION" | "STR_EXPRESSION_NULLABLE" | "SP_PRINTV" | "INT_ANY"
    )
        || (arg_type == "PRINT" && code_name.to_ascii_uppercase().starts_with("PRINT"))
}

/// 便捷入口：当前 `FunctionCode` 的 argType（`funcodes.tsv` 的 `code` 段）。
///
/// 按**规范名**查（`code_by_name`）：赋值行的语句码 `SET` 不在语句文本别名表里
/// （`by_name` 只收录指令名/别名），走别名表会把它判成「未知码」而整类落 `UNPORTED_TYPE`。
pub fn arg_type_of(tables: &FunctionTables, code: &str) -> Option<String> {
    tables.code_by_name(code).map(|r| r.arg_type.clone())
}
// ---------------------------------------------------------------------------
// P2-4d：生产形态（codegen 用）的结构化参数体
// ---------------------------------------------------------------------------

/// 结构化参数体（`SArg`）的宽载荷变体，单独装箱（PERF-13 内存砖）。
///
/// 为什么要装箱：`SArg` 的宽度由最宽变体决定，而 `SArg` 内联在 [`SBuilt`] 里、`SBuilt` 又内联在
/// `family::SBody` 里、`SBody` 再内联在 `SStmt` 里 —— 全量语料 330 万条语句时，枚举宽度每多
/// 80 B 就是 **264 MB**。装箱前实测：`SArg` 480 B（六槽位 `SpTInputs` 顶宽）、`SBuilt`
/// 520 B、最宽的 `SBody::Print` 584 B、`SStmt` 616 B（3.3 M 条 ≈ 2.0 GB）。
/// 把八个宽变体（`Color` / `VarSet` / `Split` / `ArraySort` / `SpTInputs` / `SpInputs` /
/// `DtColumn` / `HtmlSplit`）换成 `Box<载荷>` 后实测：`SArg` 480→168 B、`SBody` 584→320 B、
/// `SStmt` 616→352 B，units 常驻少约 0.9 GB（3.3 M × 264 B）—— parse 缓存因此可以默认打开。
/// 载荷字段序与写侧 `ErbcWriter.kt` 的 `internOpt` 序一致，语义零变化（全量四件套 sha 未变）。
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct SpTInputsArg {
    pub time: Option<Expr>,
    pub def: Option<Expr>,
    pub disp: Option<Expr>,
    pub timeout: Option<Expr>,
    pub mouse: Option<Expr>,
    pub can_skip: Option<Expr>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct VarSetArg {
    pub dest: Expr,
    pub term: Option<Expr>,
    pub start: Option<Expr>,
    pub end: Option<Expr>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct ColorArg {
    pub rgb: Option<Expr>,
    pub r: Option<Expr>,
    pub g: Option<Expr>,
    pub b: Option<Expr>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct SplitArg {
    pub target: Option<Expr>,
    pub split: Option<Expr>,
    pub dest_name: String,
    pub num: Option<Expr>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct ArraySortArg {
    pub dest: Expr,
    pub sort: u8,
    pub num1: Option<Expr>,
    pub num2: Option<Expr>,
}

/// `SpInputsArgument` 的载荷（`def` / `mouse` / `canSkip` 三槽位）。
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct SpInputsArg {
    pub def: Option<Expr>,
    pub mouse: Option<Expr>,
    pub can_skip: Option<Expr>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct DtColumnArg {
    pub dt: Option<Expr>,
    pub column: Option<Expr>,
    pub cols: Vec<u8>,
    pub exprs: Vec<Option<Expr>>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct HtmlSplitArg {
    pub target: Option<Expr>,
    pub dest_name: String,
    pub num: Option<Expr>,
}

/// 结构化参数体 —— codegen 侧的**唯一**用法面（P2-4d 首批只覆盖 PRINT 族与赋值族）。
///
/// dump 侧（夹具串）与 codegen 侧共用同一份判定：先 [`set_ast`] / [`print_ast`] 落到本结构，
/// 再由 `serialize_*` 序列化成夹具串（`ST(...)` / `SA(...)` / `PV(...)`）。此前 dump 分支
/// 自带一套 `ArgBuild` 直出的写法，P2-4d 起两侧同源，避免「codegen 与 dump 各判一次」。
///
/// 宽载荷变体（`Color` / `VarSet` / `Split` / `ArraySort` / `SpTInputs` / `SpInputs` / `DtColumn` /
/// `HtmlSplit`）改存 `Box<载荷>`：宽度账见 [`SpTInputsArg`] 一节（PERF-13 内存砖）。
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub enum SArg {
    /// `ExpressionArgument`：单个可空项（`PRINT` / `PRINTS` / `PRINTFORM` 一族）。
    Expr(Option<Expr>),
    /// `SpPrintVArgument`：非空项表（`PRINTV`，写侧 `exprListWire`）。
    PrintV(Vec<Expr>),
    /// `SpSetArgument`：目标 / 右值（`addConst` 形态可缺省）/ `addConst`。
    Set { dest: Expr, term: Option<Expr>, add_const: bool },
    /// `SpSetArrayArgument`：目标 / 项表 / 常量表（整型或字符串，二选一；全常量才非 `None`）。
    SetArray {
        dest: Expr,
        terms: Vec<Option<Expr>>,
        ints: Option<Vec<i64>>,
        strs: Option<Vec<String>>,
    },
    /// `ExpressionArrayArgument`：可空项表（`ArgType.INT_ANY`，写侧 `exprListOptWire`）。
    /// 当前服务 `RETURN`：段 3 记录同时把它写进类字段（`Returns`）与参数记录（tag 3）。
    ExprArray(Vec<Option<Expr>>),
    /// `VoidArgument`：无字段（`RESETCOLOR` / `DATALIST` / `ENDFUNC` 一类的 `VOID` 参数，
    /// `ErbcWriter.kt:894` 的 `ArgTag.VOID`）。
    Void,
    /// `IntAsignArgument`（`ArgTag.INT_ASIGN`=5，**VARI**）：作用域私有整型变量声明。
    ///
    /// 写侧 `ErbcWriter.kt:954-958`：`str(name)` + `intArray(lengths)` + `internOpt(exp)`，
    /// 即 `ArgBody::VarArray`。三处口径逐条对齐 Kotlin：
    /// - `name` 是**原文名**（`LineParser.kt:478` 只 `trim`，不归一大小写）；
    /// - `lengths` 是**声明里写的全部长度**（无维时替身 `[1]`，`LineParser.kt:480-491`），
    ///   与「维数」不是一回事（维数收进 1..3 给私有变量表用）；
    /// - `exp` 初值**只在不带维时**才存在（`LineParser.kt:510` 的 `effInit`）。
    IntAsign { name: String, lengths: Vec<i32>, exp: Option<Expr> },
    /// `StrAsignArgument`（`ArgTag.STR_ASIGN`=6，**VARS**）：作用域私有字符串变量声明。
    ///
    /// 写侧 `ErbcWriter.kt:960-964`：`str(name)` + `intArray(lengths)` + `strOpt(value)`
    /// （`value == None` ⇒ `NONE_REF`）。`value` 取引号内原文（`LineParser.kt:515`
    /// `extractQuoted`，取首尾引号之间、不做转义还原）。
    StrAsign { name: String, lengths: Vec<i32>, value: Option<String> },
    /// `SpColorArgument`：`r/g/b` 与 `rgb` 两组互斥（三参给分量、单参给整值），写侧
    /// `internOpt` 四个下标（`None` ⇒ `NONE_REF`，`ErbcWriter.kt:989-994`）。
    Color(Box<ColorArg>),
    /// `SpTimesArgument`：目标（`ref`）+ `f64` 位型（`ErbcWriter.kt:1119-1122` `it.f64`）。
    Times { dest: Expr, bits: u64 },
    /// `SpVarSetArgument`：目标（`ref`）/ 项 / 起 / 止四项（`internOpt`，`ErbcWriter.kt:1124-1129`）。
    VarSet(Box<VarSetArg>),
    /// `PrintDataArgument`（`ArgTag.PRINT_DATA`=10）：单可空目标，写侧 `internOpt(dest)`
    /// 落**表达式节点下标**（`ErbcWriter.kt:934`）；`PRINTDATA` 裸写即 `None` ⇒ `NONE_REF`
    /// 且不置 `isConst`（`ArgBuilders.kt:1176-1182`）。
    PrintData { dest: Option<Expr> },
    /// `StrDataArgument`（`ArgTag.STR_DATA`=12）：单目标（`STRDATA`），缺省目标 `RESULTS`
    /// 的一维引用（`ArgBuilders.kt:1184-1190` + `ErbcWriter.kt:942`）。
    StrData { dest: Expr },
    /// `BitArgument`（`ArgTag.BIT`=7）：目标变量（写侧 `ref`）+ 位号表达式列
    /// （`exprListWire`，`ErbcWriter.kt:899-902`）。
    Bit { dest: Expr, bits: Vec<Expr> },
    /// 一串连续 `internOpt` 槽的通用形状（`SP_BUTTON` / `SP_HTML_PRINT` /
    /// `SP_ARRAY_CONTROL` / `SP_ARRAY_SHIFT` / `SP_CVAR_SET` / `SP_COPY_ARRAY` /
    /// `SP_POWER` / `SP_SWAP` / `SP_SWAPVAR` / `SP_TINPUTS`）：`tag` 是 `ArgTag` 值，
    /// `items` 按写侧字段序，`None` ⇒ `NONE_REF`（`ErbcWriter.kt:889-1142`）。
    Opts { tag: u8, items: Vec<Option<Expr>> },
    /// `SpSplitArgument`（`ArgTag.SP_SPLIT`=39）：目标串 / 分隔串 / 目标数组**名** / 序号引用
    /// （`ErbcWriter.kt:1108-1115`：两 `internOpt` + `str(destVarName)` + `internOpt`）。
    Split(Box<SplitArg>),
    /// `SpHtmlSplitArgument`（`ArgTag.SP_HTML_SPLIT`=28）：目标串 / 目标名 / 序号
    /// （`ErbcWriter.kt:1098-1102`）。
    HtmlSplit(Box<HtmlSplitArg>),
    /// `SpArraySortArgument`（`ArgTag.SP_ARRAY_SORT`=15）：目标 / `u8 sort` / 两个序号
    /// （`ErbcWriter.kt:912-916`；`sort` 取值 `ErbcFormat.kt:361-363`）。
    ArraySort(Box<ArraySortArg>),
    /// `SpPrintShapeArgument`（`ArgTag.SP_PRINT_SHAPE`=32）：`mixedList`，每项
    /// 「非空项 + `u8 isPx`」（`ErbcWriter.kt:1088-1094`）。
    PrintShape(Vec<(Option<Expr>, bool)>),
    /// `SpVarsizeArgument`（`ArgTag.SP_VARSIZE`=45）：单变量名串（`ErbcWriter.kt:1140`）。
    Varsize(String),
    /// `SpGetIntArgument`（`ArgTag.SP_GET_INT`=26）：单个可写变量引用（`Argument.kt:272-275`；
    /// 写侧 `ErbcWriter.kt:1061` 的 `it.u32(ref(a.dest))`）。服务 SAVENOS / PRINTCPERLINE。
    GetInt { dest: Expr },
    /// `SpInputsArgument`（`ArgTag.SP_INPUTS`=29）：`INPUT` / `INPUTS` / `BINPUT` 的三槽位
    /// `def` / `mouse` / `canSkip`（`core-vm/src/main/kotlin/com/eratw/port/core/stmt/Argument.kt:303`；
    /// 写侧 `ErbcWriter.kt:1034-1038` 三个 `internOpt`）。
    SpInputs(Box<SpInputsArg>),
    /// `SpTInputsArgument`（`ArgTag.SP_TINPUTS`=42）：`TINPUT` 族六槽位
    /// `time` / `def` / `disp` / `timeout` / `mouse` / `canSkip`（`Argument.kt:394-402`；
    /// 写侧 `ErbcWriter.kt:1110-1117`）。
    SpTInputs(Box<SpTInputsArg>),
    /// `SpSwapCharaArgument`（`ArgTag.SP_SWAP_CHARA`=40）：`TWAIT` / `SWAPCHARA` /
    /// `COPYCHARA` / `TOOLTIP_SETCOLOR` / `TEXT_BGC_ON` 的两个可空项
    /// （`core-vm/src/main/kotlin/com/eratw/port/core/stmt/Argument.kt:383-386`；
    /// 写侧 `ErbcWriter.kt:1100-1103` 两个 `internOpt`）。
    SpSwap { x: Option<Expr>, y: Option<Expr> },
    /// `ExpressionsArgument`（`ArgTag.EXPRESSIONS`=4）：每项「`u8` 静态声明类型 +
    /// 可空表达式」，类型表来自构造器（`SETIMAGELAYERL` 的 `LAYER_L_TYPES`）；
    /// 写侧 `ErbcWriter.kt:897-913`（`types.size == terms.size`，逐项 `u8 TYPE_* + internOpt`）。
    Expressions(Vec<(u8, Option<Expr>)>),
    /// `SpDtColumnOptions`（`ArgTag.SP_DT_COLUMN_OPTIONS`=24）：dt / column 两个可空项、
    /// 选项 `u8` 列、值列（`Argument.kt:250-256`；写侧 `ErbcWriter.kt:1001-1013`）。
    DtColumn(Box<DtColumnArg>),
    /// `SpSortcharaArgument`（`ArgTag.SP_SORTCHARA`=38）：排序键（`ref`，缺省 `NO:0`）+
    /// `u8 sortOrder`（`ErbcWriter.kt:1127-1130`；`ArgBuilders.kt:794-824`）。
    SortChara { key: Expr, order: u8 },
    /// `SpPrintImgArgument`（`ArgTag.SP_PRINT_IMG`=31）：名字 / 名字b / 名字m + `mixedList`
    /// 参数列（`ErbcWriter.kt:1085-1091`；`ArgBuilders.kt:1547-1581`）。
    PrintImg {
        name: Expr,
        nameb: Option<Expr>,
        namem: Option<Expr>,
        params: Option<Vec<(Option<Expr>, bool)>>,
    },
    /// `SpCallSharpArgument`（`ArgTag.SP_CALL_SHARP`=21）：`callTriple` 三槽 ——
    /// 插件方法名（恒 `StrLiteral`）/ `[下标]` 列 / `(` 实参列（`ErbcWriter.kt:983-986`
    /// 与 `callTriple:1144-1156`）。Kotlin 降级只降 `rowArgs`（`ErbProgramCompiler.kt:3016-3020`）。
    CallSharp { name: Expr, subs: Vec<Option<Expr>>, args: Vec<Option<Expr>> },
}

/// 结构化构造成功的结果。三个缓存字段是 `Argument` 基类的 `isConst` / `constStr` / `constInt`
/// （`ErbcWriter.constPreamble:709-722`），与 `body` 分开存：`isConst` 必然伴随载荷。
#[derive(Clone, Debug, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct SBuilt {
    pub is_const: bool,
    pub const_str: String,
    pub const_int: i64,
    pub arg: SArg,
}

/// 一次结构化构造的结果（与 [`ArgBuild`] 同三态：成功 / 失败 / 本批不量）。
#[derive(Debug)]
pub enum SBuild {
    Ok(SBuilt),
    Fail,
    Skip,
}

/// 结构化构造入口：只覆盖 PRINT 族与赋值族，其余 `arg_type` 一律 [`SBuild::Fail`]
/// （调用方据此把函数标成「本族不可覆盖」，不拿失败当已支持）。
pub fn build_ast(
    code_name: &str,
    arg_type: &str,
    arg_text: &str,
    assign: Option<&AssignInfo<'_>>,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    // RUSTFULL-5H（instr-args）：带参 InstructionStmt 全族。表在 instr_args::PLAIN_INSTR_ARGS
    // （码 + ArgType 双列）；只接本族**新增**的参数类型，VOID / SP_COLOR / SP_TIMES / SP_VAR_SET /
    // INT_ANY / SP_PRINTV 由下方既有分支处理（instr_ast 对它们返回 None），非本族语句的既有契约
    // 不变（如 PRINTFORML 的 FORM_STR_NULLABLE 仍记 Fail，见本模块单测）。
    if crate::instr_args::supported_code(code_name) {
        if let Some(r) = instr_ast(code_name, arg_type, arg_text, line, loose, cfg) {
            return r;
        }
    }
    if matches!(arg_type, "SP_SET" | "SP_SET_ARRAY" | "SP_SETS" | "SP_SETS_ARRAY") {
        return match assign {
            Some(a) => set_ast(a, arg_text, line, loose, cfg),
            None => SBuild::Fail,
        };
    }
    if arg_type == "PRINT" || arg_type == "SP_PRINTV" {
        return print_ast(code_name, arg_type, arg_text, line, loose, cfg);
    }
    if arg_type == "INT_ANY" {
        return int_any_ast(code_name, arg_text, line, loose, cfg);
    }
    if arg_type == "INT_EXPRESSION" {
        return match int_expr_ast(arg_text, line, loose, cfg) {
            Some(e) => SBuild::Ok(SBuilt {
                is_const: false,
                const_str: String::new(),
                const_int: 0,
                arg: SArg::Expr(Some(e)),
            }),
            None => SBuild::Fail,
        };
    }
    // 数据节表驱动两族（d-7c）：`VAR_INT`（`PRINTDATA`*）与 `VAR_STR`（`STRDATA`）。
    // 与 B7b/B7c 的串化路径同一组底层 helper（`pop_terms` / `changeable`），这里只把结论
    // 转成结构，`ser_*` 一字不动（`arg-dump` 全量 sha 守着它）。
    if arg_type == "VAR_INT" {
        return print_data_ast(arg_text, line, loose, cfg);
    }
    if arg_type == "VAR_STR" {
        return str_data_ast(arg_text, line, loose, cfg);
    }
    // 普通指令白名单（d-7a）：`VOID` / `SP_COLOR` / `SP_TIMES` / `SP_VAR_SET` 的结构化构建。
    // 串化路径（`build_inner` 的 `ser_*`）**不动**（`arg-dump` 全量 sha 守着它），这里只把
    // 同一批底层 helper（`pop_terms` / `read_double` / `changeable`）的结论转成结构。
    match arg_type {
        "VOID" => {
            return SBuild::Ok(SBuilt {
                is_const: false,
                const_str: String::new(),
                const_int: 0,
                arg: SArg::Void,
            })
        }
        "SP_COLOR" => return color_ast(arg_text, line, loose, cfg),
        "SP_TIMES" => return times_ast(arg_text, line, loose, cfg),
        "SP_VAR_SET" => return var_set_ast(arg_text, line, loose, cfg),
        // 输入族：`INPUT` 族三槽位 / `TINPUT` 族六槽位（`Argument.kt:303` / `:394-402`）。
        "SP_INPUT" | "SP_INPUTS" => return inputs_ast(arg_type, arg_text, line, loose, cfg),
        "SP_TINPUT" | "SP_TINPUTS" => return t_inputs_ast_spec(arg_type, arg_text, line, loose, cfg),
        // `SP_SWAP`：`SpSwapCharaArgument(x, y)` 两槽位（`Argument.kt:383-386`；写侧
        // `ErbcWriter.kt:1100-1103`）；`COPYCHARA` 是唯一 nullable 的码
        // （`ArgBuilders.kt:73` 的 `nullable = argType == SP_COPYCHARA`）。
        "SP_SWAP" => return swap_ast_spec(arg_type, code_name, arg_text, line, loose, cfg),
        // 数据节文本（d-7b）：`DATA` 的 `STR_NULLABLE` 与 `DATAFORM` 的 `FORM_STR_NULLABLE`
        // 都只包一层 `ExpressionArgument(term)`（`ArgBuilders.kt:287-334`），常量身份
        // （`isConst` / `constStr`）随构造走 —— 语句类字段 `DataStmt.text` 取的就是它。
        // 只对这两个语句码开门：PRINT 族的同型参数仍走 `print_ast`（`PRINTFORML` 在这个入口
        // 必须继续失败，见既有用例）。
        "STR_NULLABLE" | "FORM_STR_NULLABLE" if matches!(code_name, "DATA" | "DATAFORM") => {
            return match build_inner(code_name, arg_type, arg_text, line, loose, cfg) {
                ArgBuild::Ok(b) => SBuild::Ok(SBuilt {
                    is_const: b.is_const,
                    const_str: b.const_str,
                    const_int: b.const_int,
                    arg: SArg::Expr(b.term),
                }),
                ArgBuild::Skip => SBuild::Skip,
                ArgBuild::Fail => SBuild::Fail,
            }
        }
        _ => {}
    }
    SBuild::Fail
}

/// `VAR_INT`（`PRINTDATA` 九别名）的**结构化**构建：空参 ⇒ `PrintDataArgument(null)`
/// （落 `NONE_REF`、不置 `isConst`）；否则首参必须是 INT 变量（`changeable`，
/// `ArgBuilders.kt:1176-1182`，spec `ArgumentParser.cs:1668-1693`）。
fn print_data_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.is_empty() {
        return SBuild::Ok(SBuilt {
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::PrintData { dest: None },
        });
    }
    match &list[0] {
        None => return SBuild::Fail,
        Some(x) if x.operand_type() != OperandType::Int => return SBuild::Fail,
        _ => {}
    }
    match changeable(&list, 1) {
        Ok(dest) => SBuild::Ok(SBuilt {
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::PrintData { dest: Some(dest) },
        }),
        Err(_) => SBuild::Fail,
    }
}

/// `VAR_STR`（`STRDATA`）的**结构化**构建：空参 ⇒ 缺省 `RESULTS`（`defaultStrVar`），
/// 否则首参必须是 STR 变量（`ArgBuilders.kt:1184-1190`，spec `ArgumentParser.cs:1695-1724`）。
fn str_data_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.is_empty() {
        return SBuild::Ok(SBuilt {
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::StrData { dest: default_str_var_expr("RESULTS") },
        });
    }
    match &list[0] {
        None => return SBuild::Fail,
        Some(x) if x.operand_type() != OperandType::Str => return SBuild::Fail,
        _ => {}
    }
    match changeable(&list, 1) {
        Ok(dest) => SBuild::Ok(SBuilt {
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::StrData { dest },
        }),
        Err(_) => SBuild::Fail,
    }
}

/// `defaultStrVar(name)`（`ArgBuilders.kt:1187` 的 `RESULTS`）：一维字符串变量引用，
/// 省略下标按「一般 1D → 0」补（`VariableParser.cs:65-190`）。
fn default_str_var_expr(name: &str) -> Expr {
    Expr::VarRef {
        name: name.to_string(),
        indices: vec![Expr::IntLiteral(0, -1, -1)],
        is_no_arg: false,
        ty: OperandType::Str,
        is_const: false,
        sub_key: None,
    }
}

/// `SP_COLOR` 的结构化构建（与 [`color`] 同判据：<3 参按整值 `rgb`，3 参按 `r/g/b`，
/// 2 参恒失败；常量整值 `(r<<16)+(g<<8)+b` 落 `constInt`）。
fn color_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    let n = list.len().min(3);
    for e in list.iter().take(n) {
        match e {
            None => return SBuild::Fail,
            Some(x) if x.operand_type() != OperandType::Int => return SBuild::Fail,
            _ => {}
        }
    }
    if list.len() == 2 {
        return SBuild::Fail;
    }
    if list.len() < 3 {
        let rgb = list[0].clone();
        let ci = const_int_of(&rgb);
        return SBuild::Ok(SBuilt {
            is_const: ci.is_some(),
            const_str: String::new(),
            const_int: ci.unwrap_or(0),
            arg: SArg::Color(Box::new(ColorArg { rgb, r: None, g: None, b: None })),
        });
    }
    let r = list[0].clone();
    let g = list[1].clone();
    let b = list[2].clone();
    let (is_const, const_int) = match (const_int_of(&r), const_int_of(&g), const_int_of(&b)) {
        (Some(rr), Some(gg), Some(bb)) => (true, (rr << 16) + (gg << 8) + bb),
        _ => (false, 0),
    };
    SBuild::Ok(SBuilt {
        is_const,
        const_int,
        const_str: String::new(),
        arg: SArg::Color(Box::new(ColorArg { rgb: None, r, g, b })),
    })
}

/// `SP_TIMES` 的结构化构建（与 [`times`] 同判据：首参必须是 INT `VarRef` 且非 const，
/// 逗号之后按字符流读实数前缀；读不出实数补 `0.0`，余字只告警）。
fn times_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = match lexer.analyse(&mut st, LexEnd::EoL, flag::NONE, line) {
        Ok(t) => t,
        Err(_) => return SBuild::Fail,
    };
    if tokens.iter().any(|t| t.kind == TokKind::Form) {
        return SBuild::Skip;
    }
    let comma = match top_level_comma(&tokens) {
        Some(i) if i + 1 < tokens.len() => i,
        _ => return SBuild::Fail,
    };
    let dest = {
        let mut p = expr::ExprParser::new(&tokens[..comma], loose);
        let term = match p.reduce_expression_term() {
            Ok(Some(t)) => t,
            _ => return SBuild::Fail,
        };
        match &term {
            Expr::VarRef { name, sub_key, indices, is_no_arg, ty, is_const } => {
                if *ty != OperandType::Int || *is_const {
                    return SBuild::Fail;
                }
                Expr::VarRef {
                    name: name.clone(),
                    indices: indices.clone(),
                    is_no_arg: *is_no_arg,
                    ty: *ty,
                    is_const: false,
                    sub_key: sub_key.clone(),
                }
            }
            _ => return SBuild::Fail,
        }
    };
    let mut body = CharStream::new(text);
    seek_col(&mut body, tokens[comma].col + 1);
    if body.eos() {
        return SBuild::Fail;
    }
    lexer.skip_white_space(&mut body);
    let value = read_double(&mut body).unwrap_or(0.0);
    SBuild::Ok(SBuilt {
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        arg: SArg::Times { dest, bits: value.to_bits() },
    })
}

/// `SP_VAR_SET` 的结构化构建（与 [`var_set`] 同判据：首参 `changeable`，`term` 按目标类型
/// 缺省，第 3/4 槽须 INT；多出的实参只告警）。
fn var_set_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.is_empty() {
        return SBuild::Fail;
    }
    let n = list.len().min(4);
    for i in 0..n {
        if list[i].is_none() {
            return SBuild::Fail;
        }
        if i >= 2 {
            match &list[i] {
                Some(x) if x.operand_type() != OperandType::Int => return SBuild::Fail,
                _ => {}
            }
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(()) => return SBuild::Fail,
    };
    let dest_ty = dest.operand_type();
    let term = list
        .get(1)
        .cloned()
        .flatten()
        .unwrap_or(if dest_ty == OperandType::Str {
            Expr::StrLiteral(String::new(), -1, -1)
        } else {
            Expr::IntLiteral(0, -1, -1)
        });
    if term.operand_type() != dest_ty {
        return SBuild::Fail;
    }
    let start = list.get(2).cloned().flatten();
    let end = list.get(3).cloned().flatten();
    SBuild::Ok(SBuilt {
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        arg: SArg::VarSet(Box::new(VarSetArg { dest, term: Some(term), start, end })),
    })
}

/// PRINT 族的结构化构造。`EXPRESSION` 形态（`PRINT`/`PRINTS`/`PRINTFORM*`）的语义判定与
/// dump 侧完全同源（直接复用 [`build_inner`]），只把 `term` 拎进结构；`PRINTV` 的项表
/// 与 [`print_v`] 共用 [`print_v_terms`]。
fn print_ast(
    code_name: &str,
    arg_type: &str,
    arg_text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    let kind = if arg_type == "PRINT" {
        match print_kind(code_name) {
            Some(k) => k,
            None => return SBuild::Fail,
        }
    } else {
        PrintKind::PrintV
    };
    if matches!(kind, PrintKind::PrintV) {
        let terms = match print_v_terms(arg_text, line, loose, cfg) {
            Ok(t) => t,
            Err(()) => return SBuild::Fail,
        };
        return SBuild::Ok(SBuilt {
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::PrintV(terms),
        });
    }
    match build_inner(code_name, arg_type, arg_text, line, loose, cfg) {
        ArgBuild::Ok(b) => SBuild::Ok(SBuilt {
            is_const: b.is_const,
            const_str: b.const_str,
            const_int: b.const_int,
            arg: SArg::Expr(b.term),
        }),
        ArgBuild::Skip => SBuild::Skip,
        ArgBuild::Fail => SBuild::Fail,
    }
}

/// 赋值族的**结构化单源**：左值类型三分流（INT / FLOAT / STR）与 `ArgBuilders.kt:1770-1968` 同序。
fn set_ast(a: &AssignInfo<'_>, text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let dest = match parse_dest(a.dest_text, line, loose, cfg) {
        Ok(d) => d,
        Err(()) => return SBuild::Fail,
    };
    let Some(op) = expr::op_from_enum_name(a.op) else {
        return SBuild::Fail;
    };
    match dest.operand_type() {
        OperandType::Int => set_ast_int(op, dest, text, line, loose, cfg),
        OperandType::Float => set_ast_float(op, dest, text, line, loose, cfg),
        OperandType::Str => set_ast_str(op, dest, text, line, loose, cfg),
    }
}

/// `SpSetArgument` 的零态：`is_const`/`const_str`/`const_int` 由调用点按需补。
fn sset(dest: Expr, term: Option<Expr>, add_const: bool) -> SBuilt {
    SBuilt {
        is_const: false,
        const_str: String::new(),
        const_int: 0,
        arg: SArg::Set { dest, term, add_const },
    }
}

/// `++` / `--` 与 `+= 常量` / `-= 常量`：无右值、`addConst = true`、`constInt = 值`。
fn set_add_const(dest: Expr, value: i64) -> SBuilt {
    let mut b = sset(dest, None, true);
    b.is_const = true;
    b.const_int = value;
    b
}

/// `SpSetArgument` / `SpSetArrayArgument` 的结构 → 夹具串（`ST(...)` / `SA(...)`）。
///
/// 串格式是本文件 `describe_set` / `describe_set_array` 的既有方言，序列化后与
/// P2-4d 之前的直出写法逐字节相同（`arg-dump` 全量 sha 守着这一条）。
fn serialize_set(b: &SBuilt) -> BuiltArg {
    match &b.arg {
        SArg::Set { dest, term, add_const } => {
            let mut r = set_scalar(describe_set(&dest.describe(), term.as_ref(), *add_const));
            r.is_const = b.is_const;
            r.const_str = b.const_str.clone();
            r.const_int = b.const_int;
            r
        }
        SArg::SetArray { dest, terms, ints, strs } => {
            let consts = match (ints, strs) {
                (Some(v), _) => format!(
                    "I({})",
                    v.iter().map(|x| x.to_string()).collect::<Vec<_>>().join(",")
                ),
                (None, Some(v)) => format!(
                    "S({})",
                    v.iter().map(|s| quote(s)).collect::<Vec<_>>().join(",")
                ),
                _ => "-".to_string(),
            };
            let mut r = set_array(describe_set_array(&dest.describe(), terms, &consts), b.is_const);
            r.is_const = b.is_const;
            r.const_str = b.const_str.clone();
            r.const_int = b.const_int;
            r
        }
        _ => unreachable!("serialize_set 只服务 SArg::Set / SArg::SetArray"),
    }
}

// ---------------------------------------------------------------------------
// RUSTFULL-5H（instr-args）：带参 InstructionStmt 全族的结构化参数体
// ---------------------------------------------------------------------------
//
// 串化 builder（bit_arg / button / split / sort_array / print_shape …）同时服务 argdump，
// 其 multi 串被「arg-dump 全量 sha」守着，不能改行为；本段把同一批判据**再落一份**到
// SArg（codegen 侧），逐行照抄对应 builder 的判定，只把落盘结果从「夹具串」换成结构化形状。
//
// 与串化路径唯一的有意差别：本族统一放行 FORM 词法 token（pop_terms_instr）。Kotlin popTerms
// 本就把 Token.FormStr 映射成 FORM_STRING 表达式（ParseSupport.kt:210），@"…" 是
// PRINTBUTTON / HTML_PRINT / THROW 一族实参的常见形态；Rust 侧 Expr::Form 已完整建模
// （expr.rs:111-130，family.rs:1696-1727 落 ExprNode::FormString），familycmp 对表达式节点
// 只做软比，故不再借 FORM 预闸把整族排除。

/// 本族实参词法：放行 FORM（见文件头注释）。
fn pop_terms_instr(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> PopTerms {
    pop_terms(text, line, loose, cfg)
}

/// 非常量的结构化结果（isConst / constStr / constInt 全空）。
fn sarg_ok(arg: SArg) -> SBuild {
    SBuild::Ok(SBuilt { is_const: false, const_str: String::new(), const_int: 0, arg })
}

/// BIT_ARG（SETBIT / CLEARBIT / INVERTBIT）：ArgBuilders.kt:1193-1210，写侧 ErbcWriter.kt:899-902。
fn bit_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 {
        return SBuild::Fail;
    }
    for e in list.iter() {
        match e {
            None => return SBuild::Fail,
            Some(x) if x.operand_type() != OperandType::Int => return SBuild::Fail,
            _ => {}
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return SBuild::Fail,
    };
    let mut bits: Vec<Expr> = Vec::new();
    for e in list[1..].iter() {
        match e {
            Some(x) => {
                if let Some(v) = const_int_of(&Some(x.clone())) {
                    if !(0..=63).contains(&v) {
                        return SBuild::Fail;
                    }
                }
                bits.push(x.clone());
            }
            None => return SBuild::Fail,
        }
    }
    sarg_ok(SArg::Bit { dest, bits })
}

/// SP_BUTTON（PRINTBUTTON 族）：ArgBuilders.kt:1284-1294（第 2 参不限类型）。
fn button_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 {
        return SBuild::Fail;
    }
    match &list[0] {
        None => return SBuild::Fail,
        Some(x) if x.operand_type() != OperandType::Str => return SBuild::Fail,
        _ => {}
    }
    if list[1].is_none() {
        return SBuild::Fail;
    }
    sarg_ok(SArg::Opts { tag: 17, items: vec![list[0].clone(), list[1].clone()] })
}

/// SP_HTML_PRINT（HTML_PRINT 族 / PLAYSOUND）：ArgBuilders.kt:1611-1628，常量身份照
/// SpHtmlPrint.init（Argument.kt:281-290）。
fn html_print_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = if text.is_empty() {
        return SBuild::Fail; // 空参 ⇒ list.isEmpty() ⇒「参数不足」
    } else {
        match lexer.analyse(&mut st, LexEnd::EoL, flag::PRINT_V, line) {
            Ok(t) => t,
            Err(_) => return SBuild::Fail,
        }
    };
    let list = {
        let mut p = expr::ExprParser::new(&tokens, loose);
        match p.reduce_arguments(expr::ArgsEnd::Eol) {
            Ok(v) => v,
            Err(_) => return SBuild::Fail,
        }
    };
    if list.is_empty() || list.len() > 2 {
        return SBuild::Fail;
    }
    if !slot_ok(&list, 0, OperandType::Str) {
        return SBuild::Fail;
    }
    if list.len() > 1 {
        if !slot_ok(&list, 1, OperandType::Int) {
            return SBuild::Fail;
        }
    }
    let str_term = list[0].clone();
    let opt = list.get(1).cloned().flatten();
    let s = const_str_of(&str_term);
    let o = const_int_of(&opt);
    let (is_const, const_str, const_int) = match (&s, &o, &opt) {
        (Some(sv), _, None) => (true, sv.clone(), 0),
        (Some(sv), Some(ov), Some(_)) => (true, sv.clone(), *ov),
        _ => (false, String::new(), 0),
    };
    SBuild::Ok(SBuilt {
        is_const,
        const_str,
        const_int,
        arg: SArg::Opts { tag: 27, items: vec![str_term, opt] },
    })
}

/// SP_SPLIT（SPLIT）：ArgBuilders.kt:1320-1333；写侧 ErbcWriter.kt:1108-1115（名字是 str 而非 ref）。
fn split_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 3 {
        return SBuild::Fail;
    }
    let n = list.len().min(4);
    for i in 0..n {
        let want = if i < 3 { OperandType::Str } else { OperandType::Int };
        if !slot_ok(&list, i, want) {
            return SBuild::Fail;
        }
    }
    let dest = match changeable(&list, 3) {
        Ok(d) => d,
        Err(_) => return SBuild::Fail,
    };
    let dest_name = match &dest {
        Expr::VarRef { name, sub_key, .. } => {
            if let Some(info) = loose.resolve_variable(name, sub_key.as_deref()) {
                if info.dimension == 0 {
                    return SBuild::Fail;
                }
            }
            name.clone()
        }
        _ => return SBuild::Fail,
    };
    let num = if list.len() >= 4 {
        match changeable(&list, 4) {
            Ok(v) => Some(v),
            Err(_) => return SBuild::Fail,
        }
    } else {
        Some(default_var("RESULT", OperandType::Int))
    };
    sarg_ok(SArg::Split(Box::new(SplitArg { target: list[0].clone(), split: list[1].clone(), dest_name, num })))
}

/// SP_HTMLSPLIT（HTML_TAGSPLIT）：ArgBuilders.kt:1335-1357；写侧 ErbcWriter.kt:1098-1102。
fn html_split_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.is_empty() {
        return SBuild::Fail;
    }
    for i in 0..list.len().min(3) {
        let want = if i < 2 { OperandType::Str } else { OperandType::Int };
        if !slot_ok(&list, i, want) {
            return SBuild::Fail;
        }
    }
    let mut dest_name = "RESULTS".to_string();
    if list.len() >= 2 {
        let v = match changeable(&list, 2) {
            Ok(v) => v,
            Err(_) => return SBuild::Fail,
        };
        if let Expr::VarRef { name, sub_key, .. } = &v {
            if let Some(info) = loose.resolve_variable(name, sub_key.as_deref()) {
                if info.dimension != 1 || info.char_data {
                    return SBuild::Fail;
                }
            }
            dest_name = name.clone();
        } else {
            return SBuild::Fail;
        }
    }
    let num = if list.len() >= 3 {
        match changeable(&list, 3) {
            Ok(v) => Some(v),
            Err(_) => return SBuild::Fail,
        }
    } else {
        Some(default_var("RESULT", OperandType::Int))
    };
    sarg_ok(SArg::HtmlSplit(Box::new(HtmlSplitArg { target: list[0].clone(), dest_name, num })))
}

/// SP_CONTROL_ARRAY（ARRAYREMOVE）：ArgBuilders.kt:1368-1376，写侧 ErbcWriter.kt:905-908。
fn control_array_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 3 || list[0].is_none() {
        return SBuild::Fail;
    }
    for i in 1..list.len().min(3) {
        if !slot_ok(&list, i, OperandType::Int) {
            return SBuild::Fail;
        }
    }
    if changeable(&list, 1).is_err() {
        return SBuild::Fail;
    }
    sarg_ok(SArg::Opts {
        tag: 13,
        items: vec![list[0].clone(), list[1].clone(), list[2].clone()],
    })
}

/// SP_SHIFT_ARRAY（ARRAYSHIFT）：ArgBuilders.kt:1379-1397，写侧 ErbcWriter.kt:910-914（目标 + 4 槽）。
fn shift_array_ast(code_name: &str, text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 3 || list[0].is_none() || list[2].is_none() {
        return SBuild::Fail;
    }
    let n = list.len().min(5);
    for i in 0..n {
        let want = match i {
            1 | 3 | 4 => Some(OperandType::Int),
            _ => None,
        };
        if let Some(w) = want {
            if !slot_ok(&list, i, w) {
                return SBuild::Fail;
            }
        }
        if list[i].is_none() {
            return SBuild::Fail;
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return SBuild::Fail,
    };
    if let Expr::VarRef { name, sub_key, .. } = &dest {
        if let Some(info) = loose.resolve_variable(name, sub_key.as_deref()) {
            if info.dimension != 1 {
                return SBuild::Fail;
            }
        }
    }
    if code_name == "ARRAYSHIFT" {
        let t0 = list[0].as_ref().map(|e| e.operand_type());
        let t2 = list[2].as_ref().map(|e| e.operand_type());
        if t0 != t2 {
            return SBuild::Fail;
        }
    }
    let num1 = list.get(3).cloned().flatten().unwrap_or(Expr::IntLiteral(0, -1, -1));
    let num2 = list.get(4).cloned().flatten();
    sarg_ok(SArg::Opts {
        tag: 14,
        items: vec![
            Some(dest),
            list[1].clone(),
            list[2].clone(),
            Some(num1),
            num2,
        ],
    })
}

/// SP_COPY_ARRAY（ARRAYCOPY）：ArgBuilders.kt:1400-1429，写侧 ErbcWriter.kt:917-920。
fn copy_array_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 {
        return SBuild::Fail;
    }
    for i in 0..2 {
        if !slot_ok(&list, i, OperandType::Str) {
            return SBuild::Fail;
        }
    }
    let n1 = const_str_of(&list[0]);
    let n2 = const_str_of(&list[1]);
    for name in [&n1, &n2].into_iter().flatten() {
        if let Some(info) = loose.resolve_variable(name, None) {
            if info.dimension == 0 || info.char_data {
                return SBuild::Fail;
            }
        }
    }
    if let (Some(a), Some(b)) = (&n1, &n2) {
        if let (Some(i1), Some(i2)) = (
            loose.resolve_variable(a, None),
            loose.resolve_variable(b, None),
        ) {
            if i1.dimension != i2.dimension || i1.ty != i2.ty {
                return SBuild::Fail;
            }
        }
    }
    sarg_ok(SArg::Opts { tag: 23, items: vec![list[0].clone(), list[1].clone()] })
}

/// ARRAYSORT（SP_SORTARRAY）：ArgBuilders.kt:828-880，写侧 ErbcWriter.kt:912 一类的
/// [目标, u8 sort, num1, num2]；sort 取值 ErbcFormat.kt:361-363（0 未定 / 1 升 / 2 降）。
fn sort_array_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return SBuild::Fail,
    };
    if tokens.is_empty() {
        return SBuild::Fail;
    }
    let first_end = find_top_level_comma(&tokens, 0);
    let dest = match reduce_slice(&tokens, 0, first_end, loose) {
        Ok(e @ Expr::VarRef { is_const: false, .. }) => e,
        _ => return SBuild::Fail,
    };
    if let Expr::VarRef { name, sub_key, .. } = &dest {
        if let Some(info) = loose.resolve_variable(name.as_str(), sub_key.as_deref()) {
            if info.dimension != 1 {
                return SBuild::Fail;
            }
        }
    }
    let mut sort = 1u8;
    let mut num1: Option<Expr> = Some(Expr::IntLiteral(0, -1, -1));
    let mut num2: Option<Expr> = None;
    if first_end < tokens.len() {
        let mut pos = first_end + 1;
        let forward_back = |t: &Token| {
            t.kind == TokKind::Ident
                && (t.text.eq_ignore_ascii_case("FORWARD") || t.text.eq_ignore_ascii_case("BACK"))
        };
        match tokens.get(pos) {
            Some(t) if forward_back(t) => {
                if t.text.eq_ignore_ascii_case("BACK") {
                    sort = 2;
                }
                pos += 1;
                if pos < tokens.len() && tokens[pos].kind == TokKind::Sym && tokens[pos].text == "," {
                    pos += 1;
                }
                if pos < tokens.len() {
                    let e = find_top_level_comma(&tokens, pos);
                    match reduce_slice(&tokens, pos, e, loose) {
                        Ok(t) if t.operand_type() == OperandType::Int => num1 = Some(t),
                        _ => return SBuild::Fail,
                    }
                    pos = e;
                    if pos < tokens.len() {
                        pos += 1;
                        let e2 = find_top_level_comma(&tokens, pos);
                        match reduce_slice(&tokens, pos, e2, loose) {
                            Ok(t) if t.operand_type() == OperandType::Int => num2 = Some(t),
                            _ => return SBuild::Fail,
                        }
                    }
                }
            }
            Some(t) if t.kind == TokKind::Ident => return SBuild::Fail,
            _ => {}
        }
    }
    sarg_ok(SArg::ArraySort(Box::new(ArraySortArg { dest, sort, num1, num2 })))
}

/// SP_CVAR_SET（CVARSET）：ArgBuilders.kt:1249-1280，写侧 ErbcWriter.kt:922-928（目标 + 4 槽）。
fn c_var_set_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.is_empty() {
        return SBuild::Fail;
    }
    let n = list.len().min(5);
    for i in 0..n {
        if list[i].is_none() {
            return SBuild::Fail;
        }
        if i >= 3 {
            if let Some(x) = &list[i] {
                if x.operand_type() != OperandType::Int {
                    return SBuild::Fail;
                }
            }
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return SBuild::Fail,
    };
    let info = match &dest {
        Expr::VarRef { name, sub_key, .. } => loose.resolve_variable(name, sub_key.as_deref()),
        _ => None,
    };
    if let Some(v) = &info {
        if !v.char_data || v.dimension == 2 {
            return SBuild::Fail;
        }
    }
    let dest_ty = dest.operand_type();
    let index = list.get(1).cloned().flatten().unwrap_or(Expr::IntLiteral(0, -1, -1));
    let term = list.get(2).cloned().flatten().unwrap_or(if dest_ty == OperandType::Str {
        Expr::StrLiteral(String::new(), -1, -1)
    } else {
        Expr::IntLiteral(0, -1, -1)
    });
    if term.operand_type() != dest_ty {
        return SBuild::Fail;
    }
    let start = list.get(3).cloned().flatten();
    let end = list.get(4).cloned().flatten();
    sarg_ok(SArg::Opts {
        tag: 18,
        items: vec![Some(dest), Some(index), Some(term), start, end],
    })
}

/// SP_SWAP（TWAIT / TEXT_BGC_ON / COPYCHARA）：ArgBuilders.kt:691-697，写侧 ErbcWriter.kt:1124 一类两槽。
fn swap_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 {
        return SBuild::Fail;
    }
    for i in 0..list.len().min(2) {
        if !slot_ok(&list, i, OperandType::Int) {
            return SBuild::Fail;
        }
    }
    sarg_ok(SArg::Opts { tag: 40, items: vec![list[0].clone(), list[1].clone()] })
}

/// SP_SWAPVAR（SWAP）：ArgBuilders.kt:1164-1174，写侧 ErbcWriter.kt:1126-1129（两个 ref）。
fn swap_var_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 || list[0].is_none() || list[1].is_none() {
        return SBuild::Fail;
    }
    let v1 = match changeable(&list, 1) {
        Ok(v) => v,
        Err(_) => return SBuild::Fail,
    };
    let v2 = match changeable(&list, 2) {
        Ok(v) => v,
        Err(_) => return SBuild::Fail,
    };
    if v1.operand_type() != v2.operand_type() {
        return SBuild::Fail;
    }
    sarg_ok(SArg::Opts { tag: 41, items: vec![Some(v1), Some(v2)] })
}

/// SP_POWER（POWER）：ArgBuilders.kt:1154-1161，写侧 ErbcWriter.kt:1120 一类三槽。
fn power_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 3 {
        return SBuild::Fail;
    }
    for i in 0..3 {
        if !slot_ok(&list, i, OperandType::Int) {
            return SBuild::Fail;
        }
    }
    let dest = match changeable(&list, 1) {
        Ok(d) => d,
        Err(_) => return SBuild::Fail,
    };
    sarg_ok(SArg::Opts {
        tag: 30,
        items: vec![Some(dest), list[1].clone(), list[2].clone()],
    })
}

/// SP_TINPUTS（TINPUTS 族）：ArgBuilders.kt:776-800，写侧 ErbcWriter.kt:1132-1136（6 槽，缺省 NONE_REF）。
fn t_inputs_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 {
        return SBuild::Fail;
    }
    let types: [OperandType; 6] = [
        OperandType::Int,
        OperandType::Str,
        OperandType::Int,
        OperandType::Str,
        OperandType::Int,
        OperandType::Int,
    ];
    for i in 0..list.len().min(types.len()) {
        if !slot_ok(&list, i, types[i]) {
            return SBuild::Fail;
        }
    }
    let items: Vec<Option<Expr>> = (0..6).map(|i| list.get(i).cloned().flatten()).collect();
    sarg_ok(SArg::Opts { tag: 42, items })
}

/// SP_PRINT_SHAPE（PRINT_RECT / PRINT_SPACE）：ArgBuilders.kt:1584-1608；槽位计数含空槽，
/// 写进 AST 的只非空项（同文件 1587-1593 的不复刻崩溃口径），写侧 ErbcWriter.kt:1088-1094。
fn print_shape_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return SBuild::Fail,
    };
    let mut slots = 0usize;
    let mut pos = 0usize;
    let mut params: Vec<(Option<Expr>, bool)> = Vec::new();
    while pos < tokens.len() {
        let (term, next) = match split_term(&tokens, pos, true, loose) {
            Ok(v) => v,
            Err(_) => return SBuild::Fail,
        };
        let mut p = next;
        let is_px =
            p < tokens.len() && tokens[p].kind == TokKind::Ident && tokens[p].text.eq_ignore_ascii_case("px");
        if is_px {
            p += 1;
        }
        if p < tokens.len() && !(tokens[p].kind == TokKind::Sym && tokens[p].text == ",") {
            return SBuild::Fail;
        }
        pos = p;
        slots += 1;
        if let Some(t) = term {
            params.push((Some(t), is_px));
        }
        if pos < tokens.len() {
            pos += 1;
        }
    }
    if slots != 1 && slots != 4 {
        return SBuild::Fail;
    }
    sarg_ok(SArg::PrintShape(params))
}

/// SP_VAR（VARSIZE）：ArgBuilders.kt:?（varSize），写侧 ErbcWriter.kt:1140（单 str 变量名）。
fn var_size_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return SBuild::Fail,
    };
    let Some(t) = tokens.first() else {
        return SBuild::Fail;
    };
    let name = match (t.kind, t.text.as_str()) {
        (TokKind::Ident, n) => n,
        _ => return SBuild::Fail,
    };
    if let Some(info) = loose.resolve_variable(name, None) {
        if info.dimension == 0 || name.eq_ignore_ascii_case("RAND") {
            return SBuild::Fail;
        }
    } else {
        return SBuild::Fail;
    }
    sarg_ok(SArg::Varsize(name.to_string()))
}

/// SP_GETINT（`ArgBuilders.kt:1359-1365`，spec `ArgumentParser.cs:2082-2110`）：
/// 空实参 ⇒ `defaultVar(RESULT)`（一维 `RESULT[0]`）；否则 `checkTypes([INT], 0, argAny=false)`
/// 后取第 1 参的**可写变量引用**（`changeable(list, 1)`）。形态 = `SpGetIntArgument(dest)`
/// （`Argument.kt:272-275`），写侧 `ErbcWriter.kt:1061` 只有 `it.u32(ref(a.dest))` 一个 ref。
fn get_int_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.is_empty() {
        return sarg_ok(SArg::GetInt { dest: default_var("RESULT", OperandType::Int) });
    }
    // `checkTypes(ctx, list, [INT], 0, argAny = false)`：每个非空实参都必须是 INT。
    for e in list.iter() {
        match e {
            None => return SBuild::Fail,
            Some(x) if x.operand_type() != OperandType::Int => return SBuild::Fail,
            _ => {}
        }
    }
    match changeable(&list, 1) {
        Ok(dest) => sarg_ok(SArg::GetInt { dest }),
        Err(_) => SBuild::Fail,
    }
}

/// SP_SAVECHARA（`ArgBuilders.kt:1458-1475`，spec `ArgumentParser.cs:2287-2333`）：
/// `checkTypes([STR,STR,INT], 3, argAny=true)`，第 3 参起的常量角色号要
/// `0 ≤ v ≤ Int.MAX` 且互不重复；构造的是 `ExpressionArrayArgument`（`ArgTag.EXPRESSION_ARRAY`=3，
/// 写侧 `ErbcWriter.kt:896` `exprListOptWire`，与串化路径 `args.rs` 的 `save_chara` 同判据）。
fn save_chara_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 3 {
        return SBuild::Fail;
    }
    for i in 0..list.len() {
        let want = if i < 2 { OperandType::Str } else { OperandType::Int };
        if !slot_ok(&list, i, want) {
            return SBuild::Fail;
        }
    }
    let nums: Vec<Option<i64>> = list[2..].iter().map(const_int_of).collect();
    for (k, v) in nums.iter().enumerate() {
        let Some(id) = *v else { continue };
        if id < 0 || id > i32::MAX as i64 {
            return SBuild::Fail;
        }
        for later in &nums[k + 1..] {
            if *later == *v {
                return SBuild::Fail;
            }
        }
    }
    sarg_ok(SArg::ExprArray(list))
}

/// SP_SAVEDATA（`ArgBuilders.kt:724-729`，spec `ArgumentParser.cs:1445-1470`）：
/// `checkTypes([INT,STR], -1, argAny=false)` ⇒ 至少 2 项；构造 `SpSaveDataArgument(target, str)`
/// （`Argument.kt:336`；写侧 `ErbcWriter.kt:1056-1059` 两个 `internOpt`）。
fn save_data_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 || !slot_ok(&list, 0, OperandType::Int) || !slot_ok(&list, 1, OperandType::Str) {
        return SBuild::Fail;
    }
    sarg_ok(SArg::Opts { tag: 34, items: vec![list[0].clone(), list[1].clone()] })
}

/// SP_BAR（`ArgBuilders.kt:682-688`，spec `ArgumentParser.cs:1389-1410` 的 SpBarArgument）：
/// 三槽「值 / 最大 / 长度」，`checkTypes([INT,INT,INT], minArg=-1, argAny=false)` ⇒
/// 少于 3 项即「参数不足」失败；多余实参只 level 1 告警并**截断**（写侧只落三槽）。
/// 写侧 `ErbcWriter.kt:1003-1007`：三个 `internOpt` ⇒ `ArgTag.SP_BAR`=16。
fn bar_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 3 {
        return SBuild::Fail;
    }
    for i in 0..3 {
        if !slot_ok(&list, i, OperandType::Int) {
            return SBuild::Fail;
        }
    }
    sarg_ok(SArg::Opts { tag: 16, items: vec![list[0].clone(), list[1].clone(), list[2].clone()] })
}
/// SP_SORTCHARA（`ArgBuilders.kt:794-824`，spec `ArgumentParser.cs:548-620`）：
/// `SORTCHARA [<角色数据变量>][, FORWARD|BACK]`；缺省键 = `NO:0`、缺省方向 = 升序（wire 1）。
/// 写侧 `ErbcWriter.kt:1127-1130`：`u32 ref(sortKey)` + `u8 sortWire(sortOrder)`。
fn sort_chara_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let default_key = || Expr::VarRef {
        name: "NO".to_string(),
        indices: vec![Expr::IntLiteral(0, -1, -1)],
        is_no_arg: false,
        ty: OperandType::Int,
        is_const: false,
        sub_key: None,
    };
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return SBuild::Fail,
    };
    if tokens.is_empty() {
        return sarg_ok(SArg::SortChara { key: default_key(), order: 1 });
    }
    let forward_back = |t: &Token| {
        t.kind == TokKind::Ident
            && (t.text.eq_ignore_ascii_case("FORWARD") || t.text.eq_ignore_ascii_case("BACK"))
    };
    if forward_back(&tokens[0]) {
        let order = if tokens[0].text.eq_ignore_ascii_case("BACK") { 2 } else { 1 };
        return sarg_ok(SArg::SortChara { key: default_key(), order });
    }
    let comma = find_top_level_comma(&tokens, 0);
    let key = match reduce_slice(&tokens, 0, comma, loose) {
        Ok(e @ Expr::VarRef { is_const: false, .. }) => e,
        _ => return SBuild::Fail,
    };
    if let Expr::VarRef { name, sub_key, .. } = &key {
        if let Some(info) = loose.resolve_variable(name.as_str(), sub_key.as_deref()) {
            // spec :588-592：排序键必须是角色数据变量（`IsCharacterData`）。
            if !info.char_data {
                return SBuild::Fail;
            }
        }
    }
    let mut order = 1u8;
    if comma < tokens.len() {
        match tokens.get(comma + 1) {
            Some(t) if forward_back(t) => {
                if t.text.eq_ignore_ascii_case("BACK") {
                    order = 2;
                }
            }
            _ => return SBuild::Fail,
        }
    }
    sarg_ok(SArg::SortChara { key, order })
}

/// SP_PRINT_IMG（`ArgBuilders.kt:1547-1581`，spec `ArgumentParser.cs:19-100`）：
/// `PRINT_IMG <名>[, <名b>][, <名m>][, <参数>...]` —— 第 2/3 槽若是 STR 项则落 nameb/namem，
/// 其余落 `mixedList`（参数列，最多 3 项，`px` 后缀逐项保留）。
/// 写侧 `ErbcWriter.kt:1085-1091`：`internOpt ×3` + `NONE_REF | mixedList`。
fn print_img_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return SBuild::Fail,
    };
    if tokens.is_empty() {
        return SBuild::Fail;
    }
    let (name, next) = match split_term(&tokens, 0, false, loose) {
        Ok(v) => v,
        Err(_) => return SBuild::Fail,
    };
    let Some(name) = name else {
        return SBuild::Fail;
    };
    let mut pos = next;
    if pos < tokens.len() {
        if !(tokens[pos].kind == TokKind::Sym && tokens[pos].text == ",") {
            return SBuild::Fail;
        }
        pos += 1;
    }
    let mut nameb: Option<Expr> = None;
    let mut namem: Option<Expr> = None;
    let mut params: Vec<(Option<Expr>, bool)> = Vec::new();
    let mut arg_no = 2usize;
    while pos < tokens.len() {
        if params.len() == 3 {
            return SBuild::Fail;
        }
        let (term, next2) = match split_term(&tokens, pos, true, loose) {
            Ok(v) => v,
            Err(_) => return SBuild::Fail,
        };
        let mut p = next2;
        let is_px = p < tokens.len()
            && tokens[p].kind == TokKind::Ident
            && tokens[p].text.eq_ignore_ascii_case("px");
        if is_px {
            p += 1;
        }
        if p < tokens.len() && !(tokens[p].kind == TokKind::Sym && tokens[p].text == ",") {
            return SBuild::Fail;
        }
        pos = p;
        let Some(t) = term else {
            return SBuild::Fail;
        };
        if t.operand_type() == OperandType::Str {
            if !params.is_empty() || arg_no > 3 {
                return SBuild::Fail;
            }
            if arg_no == 2 {
                nameb = Some(t);
            } else {
                namem = Some(t);
            }
        } else {
            params.push((Some(t), is_px));
        }
        arg_no += 1;
        if pos < tokens.len() {
            pos += 1;
        }
    }
    sarg_ok(SArg::PrintImg {
        name,
        nameb,
        namem,
        params: if params.is_empty() { None } else { Some(params) },
    })
}

/// EXPRESSIONS（`INPUTMOUSEKEY`）：`ArgBuilders.kt:64` 的 `expressions(listOf(INT), 0)` ——
/// 项表可空（空表合法）、类型表恒 `[INT]`、多于 1 项只告警并截断。
/// 写侧 `ErbcWriter.kt:928` 的 `ExpressionsArgument`：计数口径 = 项表（不是类型表）。
fn input_mouse_key_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    match list.first().cloned().flatten() {
        None => sarg_ok(SArg::Expressions(Vec::new())),
        Some(e) if e.operand_type() != OperandType::Int => SBuild::Fail,
        Some(e) => sarg_ok(SArg::Expressions(vec![(1u8, Some(e))])),
    }
}
/// SP_SETIMAGELAYERL（`ArgBuilders.kt:501-510`，spec `ArgumentBuilder.cs:2679-2728`）：
/// 不走通用 `checkTypes` —— 只验第 1 槽 STR、第 2 槽「非空且非 STR」，第 3..8 槽不验类型，
/// 超 8 个实参**静默丢弃**；类型表取 `LAYER_L_TYPES`（`ArgBuilders.kt:486-491`）的前 n 项，
/// 构造 `ExpressionsArgument`（写侧 `ErbcWriter.kt:897-913`）。
fn set_image_layer_l_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let list = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if list.len() < 2 {
        return SBuild::Fail;
    }
    if !slot_ok(&list, 0, OperandType::Str) {
        return SBuild::Fail;
    }
    match &list[1] {
        None => return SBuild::Fail,
        Some(x) if x.operand_type() == OperandType::Str => return SBuild::Fail,
        _ => {}
    }
    // `LAYER_L_TYPES` = STR, INT×6, VOID（`WireEnum.TYPE_STR=2 / TYPE_INT=1 / TYPE_VOID=3`，
    // `ErbcFormat.kt` 的 `WireEnum`）。
    const LAYER_L_TYPES: [u8; 8] = [2, 1, 1, 1, 1, 1, 1, 3];
    let n = list.len().min(LAYER_L_TYPES.len());
    let items = (0..n).map(|i| (LAYER_L_TYPES[i], list[i].clone())).collect();
    sarg_ok(SArg::Expressions(items))
}

/// DT_COLUMN_OPTIONS（`ArgBuilders.kt:1668-1700`，spec `ArgumentParser.cs:233-324`）：
/// `DT, COL, 选项名, 值[, …]`，选项名只认 `default`（`SpDtColumnOptions.DTOption.DEFAULT`，
/// 线值 `WireEnum.DT_DEFAULT=0`）；dt / column 与每个值都保留表达式项
/// （写侧 `ErbcWriter.kt:1001-1013`：`internOpt` ×2 + `u32 选项数` + `u8` 列 + `exprListOptWire`）。
fn dt_column_options_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let tokens = match lex_words(text, line, cfg) {
        Ok(t) => t,
        Err(_) => return SBuild::Fail,
    };
    if tokens.is_empty() {
        return SBuild::Fail;
    }
    let (dt, p1) = match split_term(&tokens, 0, false, loose) {
        Ok((Some(dt), p1)) => (dt, p1),
        _ => return SBuild::Fail,
    };
    if p1 >= tokens.len() {
        return SBuild::Fail;
    }
    let pos2 = p1 + 1;
    let (col, p2) = match split_term(&tokens, pos2, false, loose) {
        Ok((Some(col), p)) => (col, p),
        _ => return SBuild::Fail,
    };
    if p2 >= tokens.len() {
        return SBuild::Fail;
    }
    let mut pos = p2 + 1;
    let mut cols: Vec<u8> = Vec::new();
    let mut exprs: Vec<Option<Expr>> = Vec::new();
    while pos < tokens.len() {
        let id = tokens[pos].text.to_lowercase();
        pos += 1;
        if pos < tokens.len() && tokens[pos].kind == TokKind::Sym && tokens[pos].text == "," {
            pos += 1;
        }
        if pos >= tokens.len() {
            return SBuild::Fail;
        }
        if id != "default" {
            return SBuild::Fail;
        }
        cols.push(0);
        let e = find_top_level_comma(&tokens, pos);
        match reduce_slice(&tokens, pos, e, loose) {
            Ok(v) => exprs.push(Some(v)),
            Err(_) => return SBuild::Fail,
        }
        pos = e;
        if pos < tokens.len() && tokens[pos].kind == TokKind::Sym && tokens[pos].text == "," {
            pos += 1;
        }
    }
    sarg_ok(SArg::DtColumn(Box::new(DtColumnArg { dt: Some(dt), column: Some(col), cols, exprs })))
}

/// INT_EXPRESSION(_NULLABLE)（SKIPDISP / FONTSTYLE / TOOLTIP_* 等）：与 build_inner:352-391
/// 同口径，只把词法换成放行 FORM 的版本；省略实参补 IntLiteral(0)（ArgBuilders.kt:362-412）。
fn int_instr_ast(text: &str, line: i32, loose: &LooseTables, cfg: &LexerConfig) -> SBuild {
    let terms = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    let first = terms.into_iter().next();
    if matches!(first, Some(None)) {
        return SBuild::Fail;
    }
    let term = first.flatten();
    if let Some(t) = &term {
        if t.operand_type() != OperandType::Int {
            return SBuild::Fail;
        }
    }
    let term = term.unwrap_or(Expr::IntLiteral(0, -1, -1));
    let ci = const_int_of(&Some(term.clone()));
    SBuild::Ok(SBuilt {
        is_const: ci.is_some(),
        const_str: String::new(),
        const_int: ci.unwrap_or(0),
        arg: SArg::Expr(Some(term)),
    })
}

/// STR_EXPRESSION(_NULLABLE)（LOADCHARA / PLAYBGM / SETFONT）：与 str_expr:1004-1042 同口径，
/// 只把词法换成放行 FORM 的版本（ArgBuilders.kt:337-347）。
fn str_instr_ast(text: &str, line: i32, loose: &LooseTables, nullable: bool, cfg: &LexerConfig) -> SBuild {
    let terms = match pop_terms_instr(text, line, loose, cfg) {
        PopTerms::Terms(v) => v,
        PopTerms::Fail => return SBuild::Fail,
    };
    if terms.is_empty() && !nullable {
        return SBuild::Fail;
    }
    if terms.is_empty() {
        return SBuild::Ok(SBuilt {
            is_const: true,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::Expr(Some(Expr::StrLiteral(String::new(), -1, -1))),
        });
    }
    if matches!(terms[0], None) {
        return SBuild::Fail;
    }
    let term = terms.into_iter().next().flatten();
    match &term {
        Some(t) if t.operand_type() == OperandType::Str => SBuild::Ok(SBuilt {
            is_const: false,
            const_str: String::new(),
            const_int: 0,
            arg: SArg::Expr(term),
        }),
        _ => SBuild::Fail,
    }
}

/// STR / STR_NULLABLE / FORM_STR / FORM_STR_NULLABLE：原文直取或表单折常量，判据与
/// build_inner:200-227 完全同源，直接委托（这几条不走 pop_terms，无 FORM 预闸问题）。
fn delegate_instr(
    code_name: &str,
    arg_type: &str,
    arg_text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> SBuild {
    match build_inner(code_name, arg_type, arg_text, line, loose, cfg) {
        ArgBuild::Ok(a) => SBuild::Ok(SBuilt {
            is_const: a.is_const,
            const_str: a.const_str,
            const_int: a.const_int,
            arg: SArg::Expr(a.term),
        }),
        ArgBuild::Fail => SBuild::Fail,
        ArgBuild::Skip => SBuild::Skip,
    }
}

/// 本族 ArgType → 结构化构造器。返回 None 的交给 build_ast 既有分支
/// （VOID / SP_COLOR / SP_TIMES / SP_VAR_SET / INT_ANY / SP_PRINTV 等）。
fn instr_ast(
    code_name: &str,
    arg_type: &str,
    arg_text: &str,
    line: i32,
    loose: &LooseTables,
    cfg: &LexerConfig,
) -> Option<SBuild> {
    Some(match arg_type {
        "BIT_ARG" => bit_ast(arg_text, line, loose, cfg),
        "SP_BUTTON" => button_ast(arg_text, line, loose, cfg),
        "SP_HTML_PRINT" => html_print_ast(arg_text, line, loose, cfg),
        "SP_SPLIT" => split_ast(arg_text, line, loose, cfg),
        "SP_HTMLSPLIT" => html_split_ast(arg_text, line, loose, cfg),
        "SP_CONTROL_ARRAY" => control_array_ast(arg_text, line, loose, cfg),
        "SP_SHIFT_ARRAY" => shift_array_ast(code_name, arg_text, line, loose, cfg),
        "SP_COPY_ARRAY" => copy_array_ast(arg_text, line, loose, cfg),
        "SP_SORTARRAY" => sort_array_ast(arg_text, line, loose, cfg),
        "SP_CVAR_SET" => c_var_set_ast(arg_text, line, loose, cfg),
        "SP_SWAP" => swap_ast(arg_text, line, loose, cfg),
        "SP_SWAPVAR" => swap_var_ast(arg_text, line, loose, cfg),
        "SP_POWER" => power_ast(arg_text, line, loose, cfg),
        "SP_TINPUTS" => t_inputs_ast(arg_text, line, loose, cfg),
        "SP_PRINT_RECT" | "SP_PRINT_SPACE" => print_shape_ast(arg_text, line, loose, cfg),
        "SP_VAR" => var_size_ast(arg_text, line, loose, cfg),
        // R-6（l06-instr）：存档 / 图层 / DT 列选项四型（写侧 ArgTag 3 / 34 / 4 / 24）。
        "SP_SAVECHARA" => save_chara_ast(arg_text, line, loose, cfg),
        "SP_SAVEDATA" => save_data_ast(arg_text, line, loose, cfg),
        // 语句族补齐：SORTCHARA / PRINT_IMG（各自的 Sp*Argument 形态）。
        "SP_SORTCHARA" => sort_chara_ast(arg_text, line, loose, cfg),
        "SP_PRINT_IMG" => print_img_ast(arg_text, line, loose, cfg),
        // 语句族补齐：BAR（三槽 SpBarArgument，写侧 ArgTag.SP_BAR=16）。
        "SP_BAR" => bar_ast(arg_text, line, loose, cfg),
        "SP_SETIMAGELAYERL" => set_image_layer_l_ast(arg_text, line, loose, cfg),
        "SP_DT_COLUMN_OPTIONS" => dt_column_options_ast(arg_text, line, loose, cfg),
        // SP_GETINT（SAVENOS / PRINTCPERLINE）：单可写整型变量引用，1 u32 ref（ArgTag 26）。
        "SP_GETINT" => get_int_ast(arg_text, line, loose, cfg),
        // EXPRESSIONS（INPUTMOUSEKEY）：项表 + 固定 INT 类型表。
        "EXPRESSIONS" => input_mouse_key_ast(arg_text, line, loose, cfg),
        "STR" | "STR_NULLABLE" | "FORM_STR" | "FORM_STR_NULLABLE" => {
            delegate_instr(code_name, arg_type, arg_text, line, loose, cfg)
        }
        "STR_EXPRESSION" => str_instr_ast(arg_text, line, loose, false, cfg),
        "STR_EXPRESSION_NULLABLE" => str_instr_ast(arg_text, line, loose, true, cfg),
        "INT_EXPRESSION" | "INT_EXPRESSION_NULLABLE" => int_instr_ast(arg_text, line, loose, cfg),
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::expr::{CaseKind, FormConv, FormPart, OperandType};
    use crate::stmt::FunctionTables;

    fn tables() -> LooseTables {
        let ft: &'static FunctionTables = Box::leak(Box::new(
            FunctionTables::from_tsv(include_str!("../tests/data/funcodes.tsv")).unwrap(),
        ));
        LooseTables::from_tables(ft)
    }


    /// **已知缺口（v6 侦察后仍保留登记）**：`%未知函数(...)%` 子词的返回型判据。
    ///
    /// 判据来源：`% %` 子词要求 STR（`FormStringTerm.kt:239-244`，spec `StrForm.cs:330-335`），
    /// 而宽松符号层把**未登记**函数名折成 INT（`LooseTables::resolve_function` 的
    /// `known.unwrap_or(OperandType::Int)`）——照原判据会整条语句丢弃（`SET` / `PRINTFORM*`）。
    /// 语料判例：eraAkumaMaid 的 `%TR_NAME(ABL, "奉仕精神")%`（`TR_NAME` 在语料里没有任何 `@`
    /// 定义，只有注释行提及）、eraFGOK 的 `%CSTRNAME:LOCAL%`、裸 eratohoymaem 的 2 条。
    /// **v6 侦察结论（不要再按猜测放宽）**：在本测试这条路径上，`reduce_term` 产出的节点
    /// **不是** `Expr::FuncCall` —— 已试过「`FuncCall` 且 `resolver.is_known_function(name)==false`
    /// ⇒ 改判 STR」的放行，本用例仍判 Err（节点形态不符），故撤回复原。下一轮先 `expr-dump`
    /// 打节点形状（`%F%` / `%F(...)%` / `%F:x%` 三形）再改判据。
    /// 另：eraAkumaMaid / eraFGOK 在**解析期**就拒（`DEBUG_FLAG` 等），A/B 必须先加
    /// `ERBCC_RS_ALLOW_SKIP=1` 才能观察覆盖面，否则改前改后都看不到差异。
    #[test]
    fn form_percent_unknown_func_is_typed_int_gap() {
        let t = tables();
        let cfg = LexerConfig::default();
        let text = "%LOCALS% + %TR_NAME(ABL, \"奉仕精神\")%LV{ABL:奉仕精神}({MIN(ABL:奉仕精神, 10) * 2})";
        let lexer = crate::lexer::ErbLexer::new(cfg.clone());
        let mut st = crate::lexer::CharStream::new(text);
        let form = lexer
            .analyse_formatted_string(&mut st, crate::lexer::FormEnd::EoL, true, 1)
            .expect("词法层应认得 % % 子词（含串字面量实参）");
        match crate::expr::form_string_term(&form, &t, 1, 0) {
            Err(e) => assert_eq!(e.message, "% % 内的表达式不是字符串型"),
            Ok(Expr::Form { parts, .. }) => {
                // 侦察用：把子词的节点形状打出来，供下一轮定判据。
                let shapes: Vec<String> = parts
                    .iter()
                    .map(|p| match p {
                        FormPart::Text(t) => format!("T{t}"),
                        FormPart::Embedded { expr, conv } => format!("{:?}:{conv:?}", expr.operand_type()),
                    })
                    .collect();
                panic!("本缺口已收口或判据已变，节点形状：{shapes:?}");
            }
            Ok(other) => panic!("表单整体应是 Expr::Form，实际 {other:?}"),
        }
    }

    /// d-7b：数据节文本参数 —— `DATA` 走 `STR_NULLABLE`（原文直取、常量身份是真），`DATAFORM`
    /// 走 `FORM_STR_NULLABLE`（纯文本表单折 `StrLiteral`；含子词表单留 `Form` 且常量身份为假）。
    /// 这两个常量身份正是语句类字段 `DataStmt.text` 的取值来源（`LineParser.kt:568-571`）。
    #[test]
    fn data_text_structured_asts() {
        let t = tables();
        let cfg = LexerConfig::default();
        match build_ast("DATA", "STR_NULLABLE", "abc", None, 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(b.is_const);
                assert_eq!(b.const_str, "abc");
                assert!(matches!(b.arg, SArg::Expr(Some(Expr::StrLiteral(ref s, ..))) if s == "abc"));
            }
            other => panic!("DATA abc 应结构化成功，实际 {other:?}"),
        }
        match build_ast("DATAFORM", "FORM_STR_NULLABLE", "纯文本「表单」", None, 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(b.is_const, "无子词的纯文本表单折成 `StrLiteral`（CMP-51）");
                assert_eq!(b.const_str, "纯文本「表单」");
            }
            other => panic!("DATAFORM 纯文本应结构化成功，实际 {other:?}"),
        }
        match build_ast("DATAFORM", "FORM_STR_NULLABLE", "%CSTR:1%", None, 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(!b.is_const, "含子词的表单不是常量 ⇒ 语句类字段为空串");
                assert!(b.const_str.is_empty());
            }
            other => panic!("DATAFORM %CSTR:1% 应结构化成功，实际 {other:?}"),
        }
    }

    /// d-7a：普通指令白名单的结构化构建（`build_ast` 入口）。槽位次序照写侧
    /// `ErbcWriter.kt:989-994`（`SP_COLOR` = `r,g,b,rgb`）、`:1119-1129`（`SP_TIMES` = 目标 + 位型、
    /// `SP_VAR_SET` = 目标/项/起/止）；`VOID` 恒成功。
    #[test]
    fn plain_instr_structured_asts() {
        let t = tables();
        let cfg = LexerConfig::default();
        // 单参 SETCOLOR：整值落 `rgb`（r/g/b 三槽空）。
        match build_ast("SETCOLOR", "SP_COLOR", "7", None, 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(b.is_const);
                assert_eq!(b.const_int, 7);
                match b.arg {
                    SArg::Color(v) => {
                        assert!(v.rgb.is_some() && v.r.is_none() && v.g.is_none() && v.b.is_none());
                    }
                    other => panic!("单参 SETCOLOR 应只填 rgb 槽，实际 {other:?}"),
                }
            }
            other => panic!("SETCOLOR 7 应结构化成功，实际 {other:?}"),
        }
        // 三参：分量槽 + 常量折 `(r<<16)+(g<<8)+b`。
        match build_ast("SETCOLOR", "SP_COLOR", "1, 2, 3", None, 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(b.is_const);
                assert_eq!(b.const_int, (1 << 16) + (2 << 8) + 3);
                match b.arg {
                    SArg::Color(v) => {
                        assert!(v.rgb.is_none() && v.r.is_some() && v.g.is_some() && v.b.is_some());
                    }
                    other => panic!("三参 SETCOLOR 应填 r/g/b，实际 {other:?}"),
                }
            }
            other => panic!("SETCOLOR 1,2,3 应结构化成功，实际 {other:?}"),
        }
        assert!(matches!(build_ast("SETCOLOR", "SP_COLOR", "1, 2", None, 1, &t, &cfg), SBuild::Fail));
        // VOID：余字只告警，不失败。
        match build_ast("RESETCOLOR", "VOID", " ; 注释", None, 1, &t, &cfg) {
            SBuild::Ok(b) => assert!(matches!(b.arg, SArg::Void)),
            other => panic!("RESETCOLOR 应构造成功，实际 {other:?}"),
        }
        // TIMES：首参变量 + 第二参实数（位型落 `1.5f64` 的 IEEE-754）。
        match build_ast("TIMES", "SP_TIMES", "X, 1.5", None, 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::Times { bits, .. } => assert_eq!(bits, 1.5f64.to_bits()),
                other => panic!("TIMES 应落到 Times，实际 {other:?}"),
            },
            other => panic!("TIMES X, 1.5 应结构化成功，实际 {other:?}"),
        }
        // VARSET：目标 + 项（第 2 参缺省按目标类型补 0）。
        match build_ast("VARSET", "SP_VAR_SET", "X", None, 1, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::VarSet(v) => {
                    assert!(matches!(v.term, Some(Expr::IntLiteral(0, ..))));
                    assert!(v.start.is_none() && v.end.is_none());
                }
                other => panic!("VARSET X 应补 IntLiteral(0)，实际 {other:?}"),
            },
            other => panic!("VARSET X 应结构化成功，实际 {other:?}"),
        }
    }

    /// `build_ast` 的 PRINT 入口只认 `"PRINT"`：形态由语句名后缀决定（`print_kind`），
    /// 空参数的 `PRINTFORM` 落空串常量（`FORM_STR_NULLABLE`，`ArgBuilders.kt:313-319`）。
    #[test]
    fn print_ast_dispatch_uses_family_entry() {
        let t = tables();
        let cfg = LexerConfig::default();
        let text = match build_ast("PRINTFORML", "PRINT", "「abc」", None, 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(b.is_const, "纯文本 FORM 折常量");
                assert_eq!(b.const_str, "「abc」");
                b
            }
            _ => panic!("PRINTFORML 纯文本必须构造成功"),
        };
        assert!(matches!(text.arg, SArg::Expr(Some(Expr::StrLiteral(_, ..)))));
        match build_ast("PRINTFORM", "PRINT", "", None, 2, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(b.is_const);
                assert_eq!(b.const_str, "");
            }
            _ => panic!("空实参 PRINTFORM 必须落空串常量"),
        }
        // 旧口径（把 `arg_type` 直喂）必然失败 —— 钉死这条回归。
        assert!(matches!(build_ast("PRINTFORML", "FORM_STR_NULLABLE", "「abc」", None, 1, &t, &cfg), SBuild::Fail));
    }

    /// `CASE` 项表的三种形态：逗号切多值、`TO` 带两端、`IS` 带比较符（`CaseExpression.cs:5-78`）。
    #[test]
    fn case_arg_splits_values_ranges_and_operators() {
        let t = tables();
        let cfg = LexerConfig::default();
        let one = |text: &str| parse_case_arg(text, 1, &t, &cfg).expect(text);
        assert_eq!(one("1, 2").len(), 2, "顶层逗号切多值");
        let to = one("10 TO 20");
        assert_eq!(to.len(), 1);
        assert_eq!(to[0].kind, CaseKind::To);
        assert!(to[0].left.is_some() && to[0].right.is_some());
        let is = one("IS >= 3");
        assert_eq!(is[0].kind, CaseKind::Is);
        assert_eq!(is[0].op, Some(OperatorCode::GreaterEqual), "`IS >=` 取最长匹配");
        let str_to = one(r#""a" TO "c""#);
        assert_eq!(str_to[0].kind, CaseKind::To, "字符串 TO 同样走区间形态");
        assert_eq!(one(r#"1, 10 TO 20, IS >= 3"#).len(), 3, "混合形态同一条 CASE");
        // 零条件：原版装载期 CMP-31 错误（`ErbLoader.cs:1309-1312`）；解析层直接判错
        assert!(parse_case_arg("   ", 1, &t, &cfg).is_err());
        // `TO` 缺端 = 格式错误
        assert!(parse_case_arg("1 TO", 1, &t, &cfg).is_err());
        // `IS` 取值不是表达式（只有运算符）
        assert!(parse_case_arg("IS >", 1, &t, &cfg).is_err());
    }

    /// `print_kind` 复刻 `PrintSpec.parse`（`PrintSpec.kt:44-125`）的 `argType` 分支：
    /// 后缀文法 `PRINT [SINGLE] [V|S|FORMS|FORM] [LC|C] [K] [D] [N] [L|W]`。
    #[test]
    fn print_kind_suffix_table() {
        assert_eq!(print_kind("PRINTV"), Some(PrintKind::PrintV));
        assert_eq!(print_kind("PRINTVDL"), Some(PrintKind::PrintV));
        assert_eq!(print_kind("PRINTS"), Some(PrintKind::StrExpr));
        assert_eq!(print_kind("PRINTFORMS"), Some(PrintKind::StrExpr));
        assert_eq!(print_kind("PRINTFORMSL"), Some(PrintKind::StrExpr));
        assert_eq!(print_kind("PRINTFORM"), Some(PrintKind::FormStrNullable));
        assert_eq!(print_kind("PRINTFORML"), Some(PrintKind::FormStrNullable));
        assert_eq!(print_kind("PRINTL"), Some(PrintKind::StrNullable));
        assert_eq!(print_kind("PRINT"), Some(PrintKind::StrNullable));
        // 未消费完的后缀 = 原版 `FunctionIdentifier.cs:167-170` 抛 `ExeEE` ⇒ None（构造失败）。
        assert_eq!(print_kind("PRINTZZ"), None);
        assert_eq!(print_kind("NOTPRINT"), None);
    }

    /// `PRINTV` 走私用词法标志（`'…'` 即字符串，`ArgBuilders.kt:521-535`）。
    #[test]
    fn printv_accepts_single_quotation_str() {
        let t = tables();
        match build("PRINTV", "PRINT", "'(,1,')", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "SpPrintVArgument");
                assert_eq!(a.shape, "SP_PRINTV");
                let multi = a.multi.expect("PRINTV 应落多值正文");
                assert_eq!(multi, "PV(S\"(\"|L1|S\")\")");
            }
            _ => panic!("PRINTV 应构造成功"),
        }
    }

    /// `PRINTFORM` 走 `FORM_STR_NULLABLE`：P2-2c 起子词形态也能构造（`FormStringTerm`）。
    #[test]
    fn printform_subword_builds_form_term() {
        let t = tables();
        match build("PRINTFORM", "PRINT", "ab%RESULTS:0%", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "ExpressionArgument");
                assert_eq!(a.shape, "EXPRESSION");
                assert!(!a.is_const, "含子词就不是常量形态");
                match &a.term {
                    Some(Expr::Form { .. }) => {}
                    _ => panic!("含子词应落 Form 项"),
                }
            }
            _ => panic!("含子词应构造成功"),
        }
    }


    /// `@"…"` 是 **FORM 串**（不是原样串）：`RETURNF @"自己的"` 经 `pop_terms` 落
    /// `FormStringTerm`（Kotlin `ParseSupport.kt:210` → `Parser.kt:355-360`），
    /// 基线 entry 34159 走 `_EVAL_STR` + `_RETS`，**不折** `StrLiteral`。
    #[test]
    fn returnf_form_string_is_form_term() {
        let t = tables();
        match build("RETURNF", "EXPRESSION_NULLABLE", "@\"自己的\"", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.shape, "EXPRESSION");
                assert_eq!(a.const_str, "", "FORM 串不得折成 StrLiteral 常量");
                match &a.term {
                    Some(Expr::Form { parts , ..}) => assert_eq!(parts.len(), 1, "纯文本 = 单个 Text 段"),
                    _ => panic!("RETURNF @\"…\" 应落 Form 项"),
                }
            }
            _ => panic!("RETURNF @\"…\" 应构造成功"),
        }
    }

    /// `@"…%…%…"` 的子词照样展开（C# `LexicalAnalyzer.cs:886-903` →
    /// `AnalyseFormattedString` `:1073-1229`）：基线 entry 34175 的
    /// `RETURNF @"%CALLNAME:(L_SRC)%的"` = `_EVAL_STR`。
    #[test]
    fn returnf_form_string_expands_subword() {
        let t = tables();
        match build("RETURNF", "EXPRESSION_NULLABLE", "@\"%CALLNAME:(L_SRC)%的\"", 1, &t) {
            ArgBuild::Ok(a) => match &a.term {
                Some(Expr::Form { parts , ..}) => {
                    assert!(parts.len() >= 3, "子词串应切成 Text/子词/Text 段，实际 {parts:?}");
                }
                _ => panic!("应落 Form 项"),
            },
            _ => panic!("应构造成功"),
        }
    }

    /// 表达式位**嵌套** FORM 也放行：`IF SPRITECREATED(@"…{spriteID}")`（INT_EXPRESSION）。
    /// 旧预闸按「出现 FORM token」整条判不量，连累整函数退出可覆盖。
    #[test]
    fn int_expression_accepts_nested_form_arg() {
        let t = tables();
        match build("IF", "INT_EXPRESSION", "SPRITECREATED(@\"bodyGraph_A_wing_{spriteID}\")", 1, &t) {
            ArgBuild::Ok(a) => match &a.term {
                Some(Expr::FuncCall { name, args, .. }) => {
                    assert_eq!(name, "SPRITECREATED");
                    assert!(matches!(args.first().and_then(|a| a.as_ref()), Some(Expr::Form { .. })), "实参应是 Form 项");
                }
                _ => panic!("应落 FuncCall"),
            },
            _ => panic!("应构造成功"),
        }
    }

    /// FORM 纯文本形态折 `StrLiteral`（`ArgBuilders.kt:296-310` / CMP-51）：
    /// `StrForm.IsConst` 成立时 `isConst=true` 且 `constStr` 就是打磨后的文本，前导空格不裁
    /// （`Forms.kt:110-114` 的 `trim=false` 分支）。
    #[test]
    fn form_const_folds_to_str_literal() {
        let t = tables();
        for (code, text, want) in [
            ("PRINTFORM", "◆", "◆"),
            ("PRINTFORML", "  x", "  x"),
            ("PRINTFORMW", "a b", "a b"),
        ] {
            match build(code, "PRINT", text, 1, &t) {
                ArgBuild::Ok(a) => {
                    assert_eq!(a.class, "ExpressionArgument", "{code}");
                    assert_eq!(a.shape, "EXPRESSION", "{code}");
                    assert!(a.is_const, "{code}");
                    assert_eq!(a.const_str, want, "{code}");
                    match &a.term {
                        Some(Expr::StrLiteral(v, ..)) => assert_eq!(v, want, "{code}"),
                        _ => panic!("{code} 应折 StrLiteral"),
                    }
                }
                _ => panic!("{code} 常量形态应构造成功"),
            }
        }
    }

    /// 转义表（`Forms.kt:79-102`）：`\S` 全角空格、`\n` 换行、`\s` 空格、`\t` 制表；
    /// ASCII ≤64 的转义字符原样落下（`\<` 即 `<`，不是 `\<…>` 生串）。
    #[test]
    fn form_escape_table() {
        let t = tables();
        match build("PRINTFORM", "PRINT", "a\\nb\\s\\S\\t\\<z>", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.const_str, "a\nb \u{3000}\t<z>"),
            _ => panic!("转义行应折成常量"),
        }
    }

    /// 子词（`%…%` / `{…}` / 三连记号 / `\@…\@`）⇒ `FormStringTerm`（`Forms.kt:48-78`）。
    #[test]
    fn form_subwords_build_form_terms() {
        let t = tables();
        for text in ["%RESULTS:0%", "{A:1}", "ab%RESULTS:0%cd", "===", "\\@ 1 ? A # B \\@"] {
            match build("PRINTFORM", "PRINT", text, 1, &t) {
                ArgBuild::Ok(a) => {
                    assert!(!a.is_const, "{text} 含子词不是常量形态");
                    match &a.term {
                        Some(Expr::Form { .. }) => {}
                        _ => panic!("{text} 应落 Form 项"),
                    }
                }
                _ => panic!("{text} 应构造成功"),
            }
        }
        // 非三连的两个 `=` 是普通字符，仍属常量形态。
        assert!(matches!(
            build("PRINTFORM", "PRINT", "a==b", 1, &t),
            ArgBuild::Ok(_)
        ));
    }

    /// 缺闭合符是词法错误 ⇒ 计失败（`Forms.kt:54-66`）。
    #[test]
    fn form_unclosed_marker_fails() {
        let t = tables();
        for text in ["%X", "{A:1", "abc%"] {
            assert!(
                matches!(build("PRINTFORM", "PRINT", text, 1, &t), ArgBuild::Fail),
                "{text} 缺闭合符应失败",
            );
        }
    }

    /// 空实参：`FORM_STR_NULLABLE` 落空串常量（`Forms.kt:104-109` + `ArgBuilders.kt:313-319`）。
    #[test]
    fn form_empty_nullable_is_empty_const() {
        let t = tables();
        match build("PRINTFORML", "PRINT", "", 1, &t) {
            ArgBuild::Ok(a) => {
                assert!(a.is_const);
                assert_eq!(a.const_str, "");
            }
            _ => panic!("空 FORM 串应折空串常量"),
        }
    }

    /// `CASE` 三形态（`ArgBuilders.kt:1706-1764` / `ExpressionParser.cs:340-400`）：
    /// 单值 / 顶层逗号多值都走 `NORMAL`，序列化 `CS(N:-:<left>:-|…)`。
    #[test]
    fn case_normal_and_list() {
        let t = tables();
        for (text, want) in [("1", "CS(N:-:L1:-)"), ("1,2", "CS(N:-:L1:-|N:-:L2:-)")] {
            match build("CASE", "CASE", text, 1, &t) {
                ArgBuild::Ok(a) => {
                    assert_eq!(a.class, "CaseArgument", "{text}");
                    assert_eq!(a.shape, "CASE", "{text}");
                    assert_eq!(a.multi.as_deref(), Some(want), "{text}");
                }
                _ => panic!("{text} 应构造成功"),
            }
        }
    }

    /// `TO` 形态带两端且要求同型：`1 TO 3` 成立，`1 TO "a"` 两端类型不匹配 ⇒ 失败。
    #[test]
    fn case_to_range_and_type_mismatch() {
        let t = tables();
        match build("CASE", "CASE", "1 TO 3", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("CS(T:-:L1:L3)")),
            _ => panic!("1 TO 3 应构造成功"),
        }
        assert!(matches!(build("CASE", "CASE", "1 TO \"a\"", 1, &t), ArgBuild::Fail));
        // `TO` 重复出现 ⇒ 失败（原版位在 reduceCaseExpression 的二次 TO 判定）。
        assert!(matches!(build("CASE", "CASE", "1 TO 3 TO 5", 1, &t), ArgBuild::Fail));
    }

    /// `TO` 两端的类型判据用「折叠后的 eraType」而不是声明的 `OperandType`：
    /// `FunctionMethodTerm.GetEraType()`（spec: FunctionMethodTerm.cs:44-56）在
    /// `CanReturnFloat` 方法上，任一实参是浮点就整体返 Float ⇒ `POWER(2,0.5) TO 1` 是
    /// Float 对 Integer，原版报 `DoesNotMatchTo`（spec: ExpressionParser.cs:382-398）。
    /// 曾漏过这一条：`CanReturnFloat` 被判成内建名的 `!func_present` 空守卫挡掉，
    /// `POWER(2,0.5)` 钉成 INT，这两行因此被误判为合法。
    #[test]
    fn case_to_uses_can_return_float_era_type() {
        let t = tables();
        assert!(matches!(build("CASE", "CASE", "POWER(2,0.5) TO 1", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("CASE", "CASE", "1 TO POWER(2,0.5)", 1, &t), ArgBuild::Fail));
        // ROUND 同在 `CanReturnFloat` 名单（BuiltinSymbols.kt:935）。
        assert!(matches!(build("CASE", "CASE", "ROUND(1.5) TO 1", 1, &t), ArgBuild::Fail));
        // 实参全是整型时不晋升：两端仍同型，照旧成立。
        match build("CASE", "CASE", "POWER(2,3) TO 8", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("CS(T:-:CPOWER/I(L2,L3):L8)")),
            _ => panic!("POWER(2,3) TO 8 应构造成功"),
        }
        assert!(matches!(build("CASE", "CASE", "POWER(2,0.5) TO 1.0", 1, &t), ArgBuild::Ok(_)));
    }

    /// `IS` 形态：右必须是二元运算符，序列化带运算符枚举名。
    #[test]
    fn case_is_form() {
        let t = tables();
        match build("CASE", "CASE", "IS >= 5", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("CS(I:GREATER_EQUAL:L5:-)")),
            _ => panic!("IS >= 5 应构造成功"),
        }
        // 一元运算符 / 非运算符 ⇒ 失败。
        for text in ["IS !", "IS", "IS >= "] {
            assert!(matches!(build("CASE", "CASE", text, 1, &t), ArgBuild::Fail), "{text} 应失败");
        }
        assert!(matches!(build("CASE", "CASE", "", 1, &t), ArgBuild::Fail));
        // `IS` 右侧不吃 `TO`（原版 splitTerm 默认口径）。
        assert!(matches!(build("CASE", "CASE", "IS >= 1 TO 3", 1, &t), ArgBuild::Fail));
    }

    /// `INT_ANY`（`ArgBuilders.kt:415-435`）：`RETURN` 省略实参补 `0` 并记常量；其余省略即失败。
    #[test]
    fn int_any_return_default_and_missing_arg() {
        let t = tables();
        match build("RETURN", "INT_ANY", "", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "ExpressionArrayArgument");
                assert_eq!(a.shape, "INT_ANY");
                assert!(a.is_const);
                assert_eq!(a.const_int, 0);
                assert_eq!(a.multi.as_deref(), Some("AR(L0)"));
            }
            _ => panic!("RETURN 省略实参应补 0"),
        }
        assert!(matches!(build("OUTPUT", "INT_ANY", "", 1, &t), ArgBuild::Fail));
    }

    /// `INT_ANY` 的类型闸：多值逐个按 INT 校验，字符串实参直接失败。
    #[test]
    fn int_any_type_gate() {
        let t = tables();
        match build("OUTPUT", "INT_ANY", "1,2", 1, &t) {
            ArgBuild::Ok(a) => {
                assert!(!a.is_const, "多实参不记常量");
                assert_eq!(a.multi.as_deref(), Some("AR(L1|L2)"));
            }
            _ => panic!("1,2 应构造成功"),
        }
        assert!(matches!(build("OUTPUT", "INT_ANY", "1,\"x\"", 1, &t), ArgBuild::Fail));
    }

    /// `strExpression` 的 nullable 差异（`ArgBuilders.kt` 的 `checkTypes(minArg = -1 | 0)`）：
    /// 非 nullable 时空实参先报「参数不足」，只有 `_NULLABLE` 才落空串常量。
    #[test]
    fn str_expression_nullable_differs_on_empty_arg() {
        let t = tables();
        assert!(matches!(build("PLAYBGM", "STR_EXPRESSION", "", 1, &t), ArgBuild::Fail));
        match build("PLAYBGM", "STR_EXPRESSION_NULLABLE", "", 1, &t) {
            ArgBuild::Ok(a) => {
                assert!(a.is_const);
                assert_eq!(a.const_str, "");
                assert_eq!(a.multi, None);
            }
            _ => panic!("_NULLABLE 空实参应落空串常量"),
        }
    }

    // -----------------------------------------------------------------------
    // B4：赋值（`SET` / 自增减）
    // -----------------------------------------------------------------------

    fn set_of<'a>(dest: &'a str, op: &'a str) -> AssignInfo<'a> {
        AssignInfo { dest_text: dest, op }
    }

    /// 语句码 `SET` 只以赋值行出现，不在语句文本别名表里 ⇒ 类型面必须按**规范名**查
    /// （`stmt.rs:113-130` 的 `code_by_name`）。
    /// 判据：`funcodes.tsv` 里 `code 1 SET SP_SET 4 VARIABLE`；走 `code_of` 会拿到 `None`，
    /// 整类 22.6 万行会被误记成「未知码」而不是「类型未移植」。
    #[test]
    fn arg_type_of_set_uses_code_name() {
        let ft = FunctionTables::from_tsv(include_str!("../tests/data/funcodes.tsv")).unwrap();
        assert_eq!(arg_type_of(&ft, "SET").as_deref(), Some("SP_SET"), "SET 的 argType 应按规范名查明");
    }

    /// `x = 常量`：整数左值、单个常量右值 ⇒ `isConst` + `constInt`，`AddConst=false`
    /// （`ArgBuilders.kt:1824-1832`，spec `ArgumentParser.cs:1103-1120`）。
    #[test]
    fn set_int_plain_const_folds() {
        let t = tables();
        let a = set_of("A", "ASSIGNMENT");
        match build_stmt("SET", "SP_SET", "3", Some(&a), 1, &t) {
            ArgBuild::Ok(b) => {
                assert_eq!(b.class, "SpSetArgument");
                assert_eq!(b.shape, "SP_SET");
                assert!(b.is_const);
                assert_eq!(b.const_int, 3);
                assert_eq!(b.multi.as_deref(), Some("ST(VA/I0/0/-/L0:L3:0)"));
            }
            _ => panic!("A = 3 应构造成功"),
        }
    }

    /// `++x` / `--x`：右值必须为空（`;` 之后算空），`constInt = ±1` 且 `AddConst = true`。
    /// 判据 `ArgBuilders.kt:1791-1795`（spec `ArgumentParser.cs:1073-1090`）：
    /// 「`x = 1`」与「`x++`」的 `constInt` 相同，只有 `AddConst` 区分增量语义。
    #[test]
    fn set_increment_is_add_const() {
        let t = tables();
        for (op, text, want) in [
            ("INCREMENT", "", 1i64),
            ("DECREMENT", "", -1),
            ("INCREMENT", " ; 注释", 1),
        ] {
            let a = set_of("A", op);
            match build_stmt("SET", "SP_SET", text, Some(&a), 1, &t) {
                ArgBuild::Ok(b) => {
                    assert_eq!(b.class, "SpSetArgument", "{op} {text}");
                    assert!(b.is_const, "{op} {text}");
                    assert_eq!(b.const_int, want, "{op} {text}");
                    assert_eq!(b.multi.as_deref(), Some("ST(VA/I0/0/-/L0:-:1)"), "{op} {text}");
                }
                _ => panic!("{op} 空右值应构造成功"),
            }
        }
        // 自增减行带右值 ⇒ 失败（`ArgBuilders.kt:1789-1790`）。
        let a = set_of("A", "INCREMENT");
        assert!(matches!(build_stmt("SET", "SP_SET", "1", Some(&a), 1, &t), ArgBuild::Fail));
    }

    /// `#DIM REF` 形参的维数决定下标够不够：2 维声明的 `集合:人数:0` 是合法整型左值，
    /// 1 维声明会把同一行判「变量 集合 的下标过多」整条掉出可覆盖（`expr.rs:1594-1600`）。
    ///
    /// 语料判例（staging 副本 `コマンド関連/集合.ERB`）：`SYUGOS_GETDATA` 的 `#DIM REF 集合, , `
    /// 是 2 维（C# `UserDefinedVariableData.cs:309-322` 每个逗号一个尺寸槽 + `:437` `list.Count`），
    /// 该函数 `:99` `集合:人数:0 = LOCAL` / `:100` `C_ID = 集合:人数:0` 与 `:103` 起 6 条
    /// `SETBIT 集合:人数:1, 0` 全部依赖它。
    #[test]
    fn ref_decl_dimension_gates_set_and_setbit() {
        let cfg = LexerConfig::default();
        let two_dim = tables().with_decls(&[("集合".to_string(), OperandType::Int, 2, false)]);
        let one_dim = tables().with_decls(&[("集合".to_string(), OperandType::Int, 1, false)]);
        // 左值：`集合:人数:0 = LOCAL`（人数 是私有 `#DIM REF 人数`，1 维整型）。
        let a = set_of("集合:人数:0", "ASSIGNMENT");
        match build_stmt("SET", "SP_SET", "LOCAL", Some(&a), 1, &two_dim) {
            ArgBuild::Ok(b) => {
                assert_eq!(b.class, "SpSetArgument");
                assert_eq!(b.shape, "SP_SET");
                assert!(b.multi.as_deref().unwrap_or("").contains("集合"), "左值原样进夹具：{:?}", b.multi);
            }
            _ => panic!("2 维 REF 声明下 `集合:人数:0 = LOCAL` 应构造成功"),
        }
        // 反证：同一行在 1 维声明下必须失败 —— 证明读数确实由声明维数决定，不是被放行。
        assert!(
            matches!(build_stmt("SET", "SP_SET", "LOCAL", Some(&a), 1, &one_dim), ArgBuild::Fail),
            "1 维声明下两个下标必须判「下标过多」"
        );
        // 同一维数口径也守 `SETBIT`（BIT_ARG 的第 1 参同样走变量引用解析）。
        assert!(
            matches!(build_ast("SETBIT", "BIT_ARG", "集合:人数:1, 0", None, 1, &two_dim, &cfg), SBuild::Ok(_)),
            "2 维 REF 声明下 `SETBIT 集合:人数:1, 0` 应构造成功"
        );
        assert!(
            matches!(build_ast("SETBIT", "BIT_ARG", "集合:人数:1, 0", None, 1, &one_dim, &cfg), SBuild::Fail),
            "1 维声明下 SETBIT 必须失败"
        );
    }

    /// `x += 常量` / `x -= 常量`：折成 `AddConst` + `constInt = ±常量`，且右值不留在 `term`
    /// （`ArgBuilders.kt:1833-1841`）。
    #[test]
    fn set_plus_const_folds_to_add_const() {
        let t = tables();
        for (op, text, want) in [("PLUS", "5", 5i64), ("MINUS", "5", -5)] {
            let a = set_of("A", op);
            match build_stmt("SET", "SP_SET", text, Some(&a), 1, &t) {
                ArgBuild::Ok(b) => {
                    assert!(b.is_const, "{op}");
                    assert_eq!(b.const_int, want, "{op}");
                    assert_eq!(b.multi.as_deref(), Some("ST(VA/I0/0/-/L0:-:1)"), "{op}");
                }
                _ => panic!("{op} 常量右值应折成 AddConst"),
            }
        }
    }

    /// `x += B`（非常量）：`reduceBinary` 合成 `dest + term` 且 **不** 记常量
    /// （`ArgBuilders.kt:1843-1846`）。
    #[test]
    fn set_plus_non_const_keeps_binary_term() {
        let t = tables();
        let a = set_of("A", "PLUS");
        match build_stmt("SET", "SP_SET", "B", Some(&a), 1, &t) {
            ArgBuild::Ok(b) => {
                assert!(!b.is_const);
                assert_eq!(
                    b.multi.as_deref(),
                    Some("ST(VA/I0/0/-/L0:BPLUS/I(VA/I0/0/-/L0,VB/I0/0/-/L0):0)")
                );
            }
            _ => panic!("A += B 应构造成功"),
        }
    }

    /// 整数左值的类型闸：字符串右值失败（`CanNotAssignStrToInt`），`$=` 也失败
    /// （`ArgBuilders.kt:1784` / `:1807`）。
    #[test]
    fn set_int_rejects_string_rhs_and_str_op() {
        let t = tables();
        let a = set_of("A", "ASSIGNMENT");
        assert!(matches!(build_stmt("SET", "SP_SET", "\"x\"", Some(&a), 1, &t), ArgBuild::Fail));
        let a = set_of("A", "ASSIGNMENT_STR");
        assert!(matches!(build_stmt("SET", "SP_SET", "\"x\"", Some(&a), 1, &t), ArgBuild::Fail));
    }

    /// 多右值：只有 `=` 允许，全常量时折 `constIntList`（`ArgBuilders.kt:1799-1817`）。
    #[test]
    fn set_array_int_const_list() {
        let t = tables();
        let a = set_of("A", "ASSIGNMENT");
        match build_stmt("SET", "SP_SET", "1,2", Some(&a), 1, &t) {
            ArgBuild::Ok(b) => {
                assert_eq!(b.class, "SpSetArrayArgument");
                assert_eq!(b.shape, "SP_SET_ARRAY");
                assert!(b.is_const);
                assert_eq!(b.multi.as_deref(), Some("SA(VA/I0/0/-/L0:L1|L2:I(1,2))"));
            }
            _ => panic!("A = 1,2 应构造成功"),
        }
        // 有一个非常量 ⇒ `constIntList = null` 且 `isConst = false`。
        match build_stmt("SET", "SP_SET", "1,B", Some(&a), 1, &t) {
            ArgBuild::Ok(b) => {
                assert!(!b.is_const);
                assert_eq!(b.multi.as_deref(), Some("SA(VA/I0/0/-/L0:L1|VB/I0/0/-/L0:-)"));
            }
            _ => panic!("A = 1,B 应构造成功"),
        }
        // 复合赋值不接受多右值（`ArgBuilders.kt:1798`）。
        let a = set_of("A", "PLUS");
        assert!(matches!(build_stmt("SET", "SP_SET", "1,2", Some(&a), 1, &t), ArgBuild::Fail));
    }

    /// 字符串左值：`'=` 落 `StrLiteral` 常量（`ArgBuilders.kt:1948-1955`）；
    /// `=` 走整行 FORM 串，无子词时折常量、有子词时落 `FormStringTerm`（P2-2c）。
    #[test]
    fn set_str_assignment_str_const_and_form() {
        let t = tables();
        let a = set_of("STR:0", "ASSIGNMENT_STR");
        match build_stmt("SET", "SP_SET", "\"abc\"", Some(&a), 1, &t) {
            ArgBuild::Ok(b) => {
                assert!(b.is_const);
                assert_eq!(b.const_str, "abc");
                assert_eq!(b.multi.as_deref(), Some("ST(VSTR/S0/0/-/L0:S\"abc\":0)"));
            }
            _ => panic!("STR:0 '= \"abc\" 应构造成功"),
        }
        // `=` 后的纯文本 FORM 串折常量（`isConst` / `constStr` 落在 Expr 层）。
        let a = set_of("STR:0", "ASSIGNMENT");
        match build_stmt("SET", "SP_SET", "abc", Some(&a), 1, &t) {
            ArgBuild::Ok(b) => {
                assert!(b.is_const);
                assert_eq!(b.const_str, "abc");
            }
            _ => panic!("STR:0 = abc 应构造成功"),
        }
        // 缺闭合 `%` ⇒ 词法错误 ⇒ 失败（不是 skip）。
        let a = set_of("STR:0", "ASSIGNMENT");
        assert!(matches!(build_stmt("SET", "SP_SET", "a%X", Some(&a), 1, &t), ArgBuild::Fail));
    }

    /// SP_GETINT（SAVENOS / PRINTCPERLINE）：空实参 ⇒ `RESULT[0]`；给参数 ⇒ 第 1 参的
    /// 可写整型变量引用（`ArgBuilders.kt:1359-1365`，写侧 `ErbcWriter.kt:1061` ArgTag 26）。
    #[test]
    fn savenos_sp_getint_builds_var_ref() {
        let t = tables();
        let cfg = LexerConfig::default();
        match build_ast("SAVENOS", "SP_GETINT", "", None, 30, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::GetInt { dest: Expr::VarRef { name, .. } } => {
                    assert_eq!(name, "RESULT", "省略实参 = defaultVar(RESULT)");
                }
                other => panic!("SAVENOS 空实参应落 RESULT 引用，实际 {other:?}"),
            },
            other => panic!("SAVENOS 空实参应构造成功，实际 {other:?}"),
        }
        // eraAWT 实样（05_SHOP_04_PCACT_01_システム_02_記録_01_オートセーブ.ERB:30）。
        match build_ast("SAVENOS", "SP_GETINT", "MAX_DATA", None, 30, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::GetInt { dest: Expr::VarRef { name, .. } } => assert_eq!(name, "MAX_DATA"),
                other => panic!("SAVENOS MAX_DATA 应落变量引用，实际 {other:?}"),
            },
            other => panic!("SAVENOS MAX_DATA 应构造成功，实际 {other:?}"),
        }
        // 常量位不是可写变量 ⇒ 失败（`changeable` 判据）。
        assert!(matches!(build_ast("SAVENOS", "SP_GETINT", "1", None, 1, &t, &cfg), SBuild::Fail));
    }

    /// ENCODETOUNI（eratohoreverse `TRAIN/USERCOM.ERB:107` `ENCODETOUNI %RESULTS%`）：
    /// 语句位参数是 `FORM_STR_NULLABLE`（`FunctionCode.kt:61`），与 THROW/PUTFORM 同形态。
    #[test]
    fn encodetouni_form_arg_builds() {
        let t = tables();
        let cfg = LexerConfig::default();
        match build_ast("ENCODETOUNI", "FORM_STR_NULLABLE", "%RESULTS%", None, 107, &t, &cfg) {
            SBuild::Ok(b) => assert!(matches!(b.arg, SArg::Expr(Some(_)))),
            other => panic!("ENCODETOUNI %RESULTS% 应构造成功，实际 {other:?}"),
        }
    }

    /// 赋值左值里的 FORM 下标（`GLOBALS:@"…"` / `CFLAG:@"…"`，eratohoreverse 8 条）：
    /// `@"…"` 在下标位是合法的 FormStringTerm，整体仍须落 `VarRef`（判据不放宽）。
    #[test]
    fn set_dest_accepts_form_string_index() {
        let t = tables();
        let cfg = LexerConfig::default();
        let a = set_of("GLOBALS:@\"自动模式登录{LOCAL}\"", "ASSIGNMENT");
        match build_ast("SET", "SP_SET", "1", Some(&a), 492, &t, &cfg) {
            SBuild::Ok(b) => match b.arg {
                SArg::Set { dest: Expr::VarRef { name, indices, .. }, .. } => {
                    assert_eq!(name, "GLOBALS");
                    assert_eq!(indices.len(), 1, "字符串下标仍是一个下标位");
                }
                other => panic!("GLOBALS:@… 应落 VarRef，实际 {other:?}"),
            },
            other => panic!("GLOBALS:@… = 应构造成功，实际 {other:?}"),
        }
        // 尾判仍生效：首部 FORM 不是变量 ⇒ 失败。
        let bad = set_of("@\"x\"", "ASSIGNMENT");
        assert!(matches!(build_ast("SET", "SP_SET", "1", Some(&bad), 1, &t, &cfg), SBuild::Fail));
    }

    /// A 路（FORM 作字符串 term）：字符串左值 `'=`（`ASSIGNMENT_STR`）右值为 FORM 时，
    /// 经 `popTerms` 表达式通道成 [`Expr::Form`]（`ArgBuilders.kt:1931-1944` +
    /// `Parser.kt:355-360`）。`%R%` 走 Percent 子词（要求串型），`{I}` 走 Curly 子词（数值），
    /// 多子词与内嵌 `+`/`*` 混合都应构造成功。
    #[test]
    fn set_str_assign_form_rhs_builds_form_term() {
        let t = tables().with_local_decls(&[
            ("R".to_string(), crate::expr::OperandType::Str, 0),
            ("I".to_string(), crate::expr::OperandType::Int, 0),
            ("J".to_string(), crate::expr::OperandType::Int, 0),
        ]);
        let cfg = LexerConfig::default();
        for text in [
            r#"@"%R%""#,
            r#"@"X{I}""#,
            r#"@"%R%({I})""#,
            r#"@"%R%({I+1}*{J})""#,
        ] {
            let a = set_of("STR:0", "ASSIGNMENT_STR");
            match build_ast("SET", "SP_SET", text, Some(&a), 1, &t, &cfg) {
                SBuild::Ok(b) => {
                    assert!(!b.is_const, "{text} 含子词不应置常量身份");
                    match b.arg {
                        SArg::Set { term: Some(Expr::Form { .. }), .. } => {}
                        other => panic!("{text} 应落 Expr::Form，实际 {other:?}"),
                    }
                }
                other => panic!("{text} 应构造成功，实际 {other:?}"),
            }
        }
    }

    /// `'=` 与 `=` 的常量口径差异（`ArgBuilders.kt:1922-1928` vs `:1934-1944`）：
    /// `=` 走整行 FORM 解析，无子词时显式置 `isConst/constStr`；`'=` 走 `popTerms`，
    /// FORM 恒为 `FormStringTerm`，而 `constStr()` 只认 `StrLiteral`（`ParseSupport.kt:394`），
    /// 故**纯文本 FORM**（`@"T"`）经 `'=` 也不置 `isConst`，term 仍是 `Expr::Form`。
    #[test]
    fn set_str_assign_plain_form_does_not_fold_const() {
        let t = tables();
        let cfg = LexerConfig::default();
        let a = set_of("STR:0", "ASSIGNMENT_STR");
        match build_ast("SET", "SP_SET", r#"@"T""#, Some(&a), 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(!b.is_const, "'= 纯文本 FORM 经 popTerms 仍是 FormStringTerm，不置常量");
                assert!(matches!(
                    b.arg,
                    SArg::Set { term: Some(Expr::Form { .. }), .. }
                ));
            }
            other => panic!("STR:0 '= @\"T\" 应构造成功，实际 {other:?}"),
        }
    }

    /// 字符串左值复合赋值 `+=` 同样共用 `popTerms`（`ArgBuilders.kt:1931` / `:1963-1964`），
    /// FORM 右值参与字符串拼接，合成 Binary term 且不记常量。
    #[test]
    fn set_str_plus_assign_form_rhs_builds_binary() {
        let t = tables().with_local_decls(&[("R".to_string(), crate::expr::OperandType::Str, 0)]);
        let cfg = LexerConfig::default();
        let a = set_of("STR:0", "PLUS");
        match build_ast("SET", "SP_SET", r#"@"%R%""#, Some(&a), 1, &t, &cfg) {
            SBuild::Ok(b) => {
                assert!(!b.is_const);
                assert!(
                    matches!(b.arg, SArg::Set { term: Some(Expr::Binary { .. }), .. }),
                    "STR:0 += @\"%R%\" 应合成拼接 Binary，实际 {:?}",
                    b.arg
                );
            }
            other => panic!("STR:0 += @\"%R%\" 应构造成功，实际 {other:?}"),
        }
    }

    /// 反向用例：FORM 不得泄漏到非字符串赋值通道。
    /// 1) 字符串左值 `'=` 收到整数右值 ⇒ `e.isInteger()` 失败（`ArgBuilders.kt:1935`）；
    /// 2) 整数左值 `'=` 收到 FORM ⇒ `set_ast_int` 在 `ASSIGNMENT_STR` 入口直接 Fail
    ///    （`ArgBuilders.kt:1784` 的「不能把字符串赋给整数变量」）。
    #[test]
    fn set_str_assign_form_rejects_int_rhs_and_int_dest() {
        let t = tables().with_local_decls(&[("R".to_string(), crate::expr::OperandType::Str, 0)]);
        let cfg = LexerConfig::default();
        let a = set_of("STR:0", "ASSIGNMENT_STR");
        assert!(
            matches!(build_ast("SET", "SP_SET", "5", Some(&a), 1, &t, &cfg), SBuild::Fail),
            "字符串左值 '= 整数右值应 Fail"
        );
        let a = set_of("A", "ASSIGNMENT_STR");
        assert!(
            matches!(
                build_ast("SET", "SP_SET", r#"@"%R%""#, Some(&a), 1, &t, &cfg),
                SBuild::Fail
            ),
            "整数左值 '= FORM 应 Fail"
        );
    }

    /// 没有左值面 ⇒ 失败（`ArgBuilders.kt:1772` 的「赋值语句缺少左值」）。
    #[test]
    fn set_without_assign_info_fails() {
        let t = tables();
        assert!(matches!(build_stmt("SET", "SP_SET", "1", None, 1, &t), ArgBuild::Fail));
    }

    /// `REPEAT n` → `FOR COUNT, 0, n, 1`（`ArgBuilders.kt:383-397`，spec `ArgumentParser.cs:1213-1229`）：
    /// **不减一**，常量 n 折成字面量，非常量原样带（续循环判定 `end > cnt` 为排他上界）。
    #[test]
    fn repeat_rewrites_to_for_next() {
        let t = tables();
        for (text, want) in [
            ("5", "FN(VCOUNT/I0/0/-/L0:L0:L5:L1)"),
            ("N", "FN(VCOUNT/I0/0/-/L0:L0:VN/I0/0/-/L0:L1)"),
        ] {
            match build("REPEAT", "INT_EXPRESSION", text, 1, &t) {
                ArgBuild::Ok(a) => {
                    assert_eq!(a.class, "SpForNextArgument", "{text}");
                    assert_eq!(a.shape, "SP_FOR_NEXT", "{text}");
                    assert!(!a.is_const, "{text}");
                    assert_eq!(a.multi.as_deref(), Some(want), "{text}");
                }
                _ => panic!("REPEAT {text} 应构造成功"),
            }
        }
        // 整数左值类型闸照旧：字符串实参失败。
        assert!(matches!(build("REPEAT", "INT_EXPRESSION", "\"x\"", 1, &t), ArgBuild::Fail));
    }

    /// B5 `CALL`：名字恒 `StrLiteral`、`(` 支按 `)` 收口（`ArgBuilders.kt:911-958`，
    /// spec `ArgumentParser.cs:719-757`）。`A` 行的 `CA` 串三槽位全落：名字 / 下标名 / 行实参。
    #[test]
    fn call_static_name_and_args() {
        let t = tables();
        match build("CALL", "SP_CALL", "FOO(1)", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "SpCallArgument");
                assert_eq!(a.shape, "SP_CALL");
                assert!(a.is_const);
                assert_eq!(a.const_str, "FOO");
                assert_eq!(a.multi.as_deref(), Some("CA(S\"FOO\":-|L1)"));
            }
            _ => panic!("CALL FOO(1) 应构造成功"),
        }
        // `,` 终止 ⇒ 实参吃到行尾（`ArgumentParser.cs:749-751` 的 `current != '('` 支）。
        match build("CALL", "SP_CALL", "FOO, 1, 2", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("CA(S\"FOO\":-|L1|L2)")),
            _ => panic!("CALL FOO, 1, 2 应构造成功"),
        }
        // 行尾无实参：两槽位都空。
        match build("CALL", "SP_CALL", "FOO", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("CA(S\"FOO\":-|-)")),
            _ => panic!("CALL FOO 应构造成功"),
        }
    }

    /// B5 `CALL` 的两种失败：空名「未指定函数名」（`ArgBuilders.kt:952-956` / C# `:781-789`）、
    /// `(` 后仍有杂字「参数格式错误」（CMP-50②，C# `:749-757`）。
    #[test]
    fn call_empty_name_and_trailing_junk_fail() {
        let t = tables();
        assert!(matches!(build("CALL", "SP_CALL", "(1)", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("CALL", "SP_CALL", "FOO(1) junk", 1, &t), ArgBuild::Fail));
        // `[` 支原版没有尾部杂字检查（`ArgumentParser.cs:737-748`），但 `]` 后的 `(` 会作为新
        // term 的括号被 reduceTerm 吃掉、再撞「未闭合」——两侧同结论失败。语料 `[a](b)` 0 覆盖：
        // 用合成语料对拍过（两侧逐字节相同，都是 F），语义追问留在 §6.22 的 TODO(verify)。
        assert!(matches!(build("CALL", "SP_CALL", "FOO[0](1) junk", 1, &t), ArgBuild::Fail));
    }

    /// B5 `CALL` 的 `[` 支：先 `ReduceArguments(RightBracket)` 取下标名，再可选 `(…)` 取行实参
    /// （`ArgBuilders.kt:924-934`，spec `ArgumentParser.cs:737-748`）。
    #[test]
    fn call_bracket_sub_names() {
        let t = tables();
        // 只有下标、没有行实参（`]` 后即行尾 ⇒ `pos == tokens.len()`，不再进第二个 reduce）。
        match build("CALL", "SP_CALL", "FOO[0]", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("CA(S\"FOO\":L0|-)")),
            _ => panic!("CALL FOO[0] 应构造成功"),
        }
        // `[a](b)` 形态两侧都失败（合成语料实测，见上一条用例的注释）。
        assert!(matches!(build("CALL", "SP_CALL", "FOO[0](1)", 1, &t), ArgBuild::Fail));
    }

    /// B5 `CALLF` / `CALLSHARP` 只换类与串标签（`ArgBuilders.kt:1038-1082`，C# `:795-861`）。
    #[test]
    fn callf_and_callsharp_tags() {
        let t = tables();
        match build("CALLF", "SP_CALLF", "FOO(1)", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "SpCallFArgument");
                assert_eq!(a.shape, "SP_CALLF");
                assert_eq!(a.multi.as_deref(), Some("CF(S\"FOO\":-|L1)"));
            }
            _ => panic!("CALLF FOO(1) 应构造成功"),
        }
        match build("CALLSHARP", "SP_CALLCSHARP", "FOO(1)", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "SpCallSharpArgument");
                assert_eq!(a.shape, "SP_CALLCSHARP");
                assert_eq!(a.multi.as_deref(), Some("CH(S\"FOO\":-|L1)"));
            }
            _ => panic!("CALLSHARP FOO(1) 应构造成功"),
        }
    }

    /// B5 `CALLSTR`：整行单表达式 + `OperandType::Str` 闸（`ArgBuilders.kt:1652-1666`）；
    /// 常量名空串不落 `isConst`（`:1659-1663` 的 `isNotEmpty` 分支）。
    #[test]
    fn call_str_requires_string_term() {
        let t = tables();
        match build("TRYCALLSTR", "SP_CALLSTR", "\"FOO\"", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "SpCallArgument");
                assert_eq!(a.shape, "SP_CALL");
                assert!(a.is_const);
                assert_eq!(a.const_str, "FOO");
                assert_eq!(a.multi.as_deref(), Some("CA(S\"FOO\":-|-)"));
            }
            _ => panic!("TRYCALLSTR \"FOO\" 应构造成功"),
        }
        assert!(matches!(build("TRYCALLSTR", "SP_CALLSTR", "1", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("TRYCALLSTR", "SP_CALLSTR", "", 1, &t), ArgBuild::Fail));
    }

    /// FORM 预探（夹具口径，`DumpArgs.kt:345-366`）：`SP_CALL` 不在 `RAW_TEXT_TYPES`，
    /// 参数原文含 `@"…"` 词法 token ⇒ 整行 `FORM_ARG`；`CALLFORM` 族自 P2-2c 起已进 `in_b1`。
    #[test]
    fn call_with_form_arg_is_skipped() {
        let t = tables();
        assert!(matches!(build("CALL", "SP_CALL", "FOO(@\"a%X%\")", 1, &t), ArgBuild::Skip));
        assert!(in_b1("SP_CALLFORM") && in_b1("SP_CALLFORMF") && in_b1("SP_INPUTS"));
        assert!(in_b1("SP_CALL") && in_b1("SP_CALLF") && in_b1("SP_CALLCSHARP") && in_b1("SP_CALLSTR"));
    }

    /// B6 `SP_COLOR`：1 参走 `rgb` 槽、3 参走 `r,g,b` 槽、常量三元折 `(r shl 16)+(g shl 8)+b`
    /// （`ArgBuilders.kt:1294-1317`，spec `ArgumentParser.cs:1937-1982`）；4 参只告警并截到 3
    /// （`tooMany` 是 warn，`:208/223-226`），恰 2 参才失败。
    #[test]
    fn color_slots_and_const_fold() {
        let t = tables();
        match build("SETCOLOR", "SP_COLOR", "1, 2, 3", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "SpColorArgument");
                assert_eq!(a.shape, "SP_COLOR");
                assert!(a.is_const);
                assert_eq!(a.const_int, (1 << 16) + (2 << 8) + 3);
                assert_eq!(a.multi.as_deref(), Some("SC(-:L1|L2|L3)"));
            }
            _ => panic!("SETCOLOR 1, 2, 3 应构造成功"),
        }
        match build("SETBGCOLOR", "SP_COLOR", "7", 1, &t) {
            ArgBuild::Ok(a) => {
                assert!(a.is_const);
                assert_eq!(a.const_int, 7);
                assert_eq!(a.multi.as_deref(), Some("SC(L7:-|-|-)"));
            }
            _ => panic!("SETBGCOLOR 7 应构造成功"),
        }
        assert!(matches!(build("SETCOLOR", "SP_COLOR", "1, 2", 1, &t), ArgBuild::Fail));
        // 4 参：告警截断，用前三个折叠。
        match build("SETCOLOR", "SP_COLOR", "1, 2, 3, 4", 1, &t) {
            ArgBuild::Ok(a) => {
                assert!(a.is_const);
                assert_eq!(a.multi.as_deref(), Some("SC(-:L1|L2|L3)"));
            }
            _ => panic!("SETCOLOR 4 参应告警后成功"),
        }
    }

    /// B6 `SP_FOR_NEXT`：四槽位 + 缺省 0/1（`ArgBuilders.kt:1137-1152`，spec `ArgumentParser.cs:1558-1604`）；
    /// 首参必须是非常量变量，少于 3 参失败。
    #[test]
    fn for_next_slots_and_defaults() {
        let t = tables();
        match build("FOR", "SP_FOR_NEXT", "X, 0, 10", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "SpForNextArgument");
                assert_eq!(a.shape, "SP_FOR_NEXT");
                assert_eq!(
                    a.multi.as_deref(),
                    Some("FN(VX/I0/0/-/L0:L0:L10:L1)")
                );
            }
            _ => panic!("FOR X, 0, 10 应构造成功"),
        }
        // 显式步长要原样落进第 4 槽（不能与缺省 1 混淆）。
        match build("FOR", "SP_FOR_NEXT", "X, 0, 10, 2", 1, &t) {
            ArgBuild::Ok(a) => assert!(a.multi.as_deref().unwrap().ends_with(":L2)")),
            _ => panic!("FOR X, 0, 10, 2 应构造成功"),
        }
        assert!(matches!(build("FOR", "SP_FOR_NEXT", "X, 0", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("FOR", "SP_FOR_NEXT", "1, 0, 10", 1, &t), ArgBuild::Fail));
    }

    /// B6 `SP_TIMES`：顶层逗号切首参 + 逗号后**字符流**读实数前缀（`ArgBuilders.kt:548-578`，
    /// spec `ArgumentParser.cs:345-395`）；实数落 IEEE 位型，`1.5` = `3ff8000000000000`。
    #[test]
    fn times_reads_real_prefix() {
        let t = tables();
        for (text, want) in [
            ("X, 1.5", "TM(VX/I0/0/-/L0:3ff8000000000000)"),
            // 行内注释被 `SkipWhiteSpace` 吞掉，值照留（CMP-46）。
            ("X, 1.5 ; note", "TM(VX/I0/0/-/L0:3ff8000000000000)"),
            // 余字触发 TooManyArg（只告警），值仍是前缀解析出来的那个。
            ("X, 1.5abc", "TM(VX/I0/0/-/L0:3ff8000000000000)"),
        ] {
            match build("TIMES", "SP_TIMES", text, 1, &t) {
                ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{text}"),
                _ => panic!("TIMES {text} 应构造成功"),
            }
        }
        // 首参必须是变量：`F(1,2)` 是函数调用 ⇒ 第 1 参不是变量，失败（`ArgBuilders.kt:556`）。
        // 顶层逗号深度逻辑在语料里 0 覆盖（首参恒为裸变量），留待合成语料复核。
        assert!(matches!(build("TIMES", "SP_TIMES", "F(1,2), 1", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("TIMES", "SP_TIMES", "X,", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("TIMES", "SP_TIMES", "1, 1.5", 1, &t), ArgBuild::Fail));
    }

    /// `BIT_ARG`：目标 + 位序号列表全落串；位序号常量越界（<0 / >63）失败（`ArgBuilders.kt:1199-1202`）。
    #[test]
    fn bit_arg_slots_and_range() {
        let t = tables();
        let ok = |text: &str, want: &str| match build("SETBIT", "BIT_ARG", text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{text}"),
            _ => panic!("SETBIT {text} 应构造成功"),
        };
        ok("X, 3", "BT(VX/I0/0/-/L0|L3)");
        // 多位序号：列表长度本身就是构造结果（`argAny=true` 不多截）。
        ok("X, 0, 63", "BT(VX/I0/0/-/L0|L0|L63)");
        // 目标必须是变量、位序号必须有 INT 类型。
        assert!(matches!(build("SETBIT", "BIT_ARG", "1, 3", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("SETBIT", "BIT_ARG", "X", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("SETBIT", "BIT_ARG", "X, 64", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("SETBIT", "BIT_ARG", "X, \"a\"", 1, &t), ArgBuild::Fail));
    }

    /// `SP_VAR_SET`：缺省 `term` 真落串（`VARSET X` 与 `VARSET X, 0` 只差这个槽），
    /// 类型必须与目标一致，空槽（`VARSET X, , 1`）按 `checkTypes` 失败。
    #[test]
    fn var_set_defaults_and_type_gate() {
        let t = tables();
        let ok = |text: &str, want: &str| match build("VARSET", "SP_VAR_SET", text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{text}"),
            _ => panic!("VARSET {text} 应构造成功"),
        };
        ok("X", "VS(VX/I0/0/-/L0:L0:-:-)");
        ok("X, 5", "VS(VX/I0/0/-/L0:L5:-:-)");
        ok("X, 5, 1, 3", "VS(VX/I0/0/-/L0:L5:L1:L3)");
        // 目标类型是 INT 而实参是字符串 ⇒「两个参数类型不匹配」。
        assert!(matches!(build("VARSET", "SP_VAR_SET", "X, \"a\"", 1, &t), ArgBuild::Fail));
        // `VOID` 槽只豁免类型，不豁免空槽（`ArgBuilders.kt:232-233`）。
        assert!(matches!(build("VARSET", "SP_VAR_SET", "X, , 1", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("VARSET", "SP_VAR_SET", "1, 5", 1, &t), ArgBuild::Fail));
    }

    /// `SP_CVAR_SET`：五槽位全落 —— `index` 缺省 `IntLiteral(0)` 也要进串（`ArgBuilders.kt:1262`）。
    /// 目标必须是**角色数据变量**（`CFLAG` 这类；宽松档未知变量折全局 INT，会被 `:1260` 判失败）。
    #[test]
    fn cvar_set_slots_and_defaults() {
        let t = tables();
        let ok = |text: &str, want: &str| match build("CVARSET", "SP_CVAR_SET", text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{text}"),
            _ => panic!("CVARSET {text} 应构造成功"),
        };
        ok("CFLAG:0", "CV(VCFLAG/I0/0/-/VTARGET/I0/0/-/L0,L0:L0:L0:-:-)");
        ok("CFLAG:0, 1, 5", "CV(VCFLAG/I0/0/-/VTARGET/I0/0/-/L0,L0:L1:L5:-:-)");
        ok("CFLAG:0, 1, 5, 0, 3", "CV(VCFLAG/I0/0/-/VTARGET/I0/0/-/L0,L0:L1:L5:L0:L3)");
        // 非角色数据变量 ⇒「第1个参数不是角色变量」。
        assert!(matches!(build("CVARSET", "SP_CVAR_SET", "X, 1, 5", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("CVARSET", "SP_CVAR_SET", "1, 1, 5", 1, &t), ArgBuild::Fail));
        assert!(matches!(
            build("CVARSET", "SP_CVAR_SET", "CFLAG:0, 1, \"a\"", 1, &t),
            ArgBuild::Fail
        ));
    }

    /// `VAR_INT`：空参给 `PD(-)`（不失败），否则第 1 参必须是变量且 INT；多于 1 参只告警。
    #[test]
    fn var_int_dest_and_empty() {
        let t = tables();
        let ok = |text: &str, want: &str| match build("PRINTDATA", "VAR_INT", text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{text}"),
            _ => panic!("PRINTDATA {text} 应构造成功"),
        };
        ok("", "PD(-)");
        ok("X", "PD(VX/I0/0/-/L0)");
        // `argAny=false` 时多出的实参只 `tooMany` 告警，目标仍取第 1 项（`ArgBuilders.kt:1180-1181`）。
        ok("X, Y", "PD(VX/I0/0/-/L0)");
        // 常量不是变量（`changeable` 判据）。
        assert!(matches!(build("PRINTDATA", "VAR_INT", "1", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("PRINTDATA", "VAR_INT", "\"a\"", 1, &t), ArgBuild::Fail));
    }

    /// `SP_INPUT`：逐项判 INT、省略位（null）不判；1/2/3 参形态落 `SI(…)`，超过 3 项只看前 3。
    #[test]
    fn sp_input_slots_and_nulls() {
        let t = tables();
        let ok = |text: &str, want: &str| match build("INPUT", "SP_INPUT", text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{text}"),
            _ => panic!("INPUT {text} 应构造成功"),
        };
        ok("", "SI(-:-:-)");
        ok("X", "SI(VX/I0/0/-/L0:-:-)");
        // `INPUT ,0` 合法（原版 null 位不判类型，`ArgumentParser.cs:2402-2410`）。
        ok(", 0", "SI(-:L0:-)");
        ok("X, 0, 1", "SI(VX/I0/0/-/L0:L0:L1)");
        ok("X, 0, 1, 2", "SI(VX/I0/0/-/L0:L0:L1)");
        assert!(matches!(build("INPUT", "SP_INPUT", "\"a\", 0", 1, &t), ArgBuild::Fail));
    }

    /// `SP_BUTTON`：至少两项（`minArg=-1` 时「少于 types 长度」即参数不足）、
    /// 第 1 项必须 STR、第 2 项 VOID 只要求非空（`ArgBuilders.kt:1286-1290`）。
    #[test]
    fn button_needs_two_args_first_str() {
        let t = tables();
        match build("PRINTBUTTON", "SP_BUTTON", "\"押\", 0", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("BN(S\"押\":L0)")),
            _ => panic!("PRINTBUTTON 应构造成功"),
        }
        assert!(matches!(build("PRINTBUTTON", "SP_BUTTON", "\"押\"", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("PRINTBUTTON", "SP_BUTTON", "1, 0", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("PRINTBUTTON", "SP_BUTTON", "\"押\", ", 1, &t), ArgBuild::Fail));
    }

    /// `VAR_STR`：空参给 `RESULTS` 占位变量，非空时第 1 参必须是 STR 变量（`ArgBuilders.kt:1185-1190`）。
    #[test]
    fn str_data_default_and_dest() {
        let t = tables();
        let ok = |text: &str, want: &str| match build("STRDATA", "VAR_STR", text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{text}"),
            _ => panic!("STRDATA {text} 应构造成功"),
        };
        ok("", "SD(VRESULTS/S0/0/-/L0)");
        ok("RESULTS", "SD(VRESULTS/S0/0/-/L0)");
        assert!(matches!(build("STRDATA", "VAR_STR", "1", 1, &t), ArgBuild::Fail));
    }

    /// `SP_SWAP`：`checkTypes([INT,INT], -1)` ⇒ 至少 2 项、两项都 INT（`ArgBuilders.kt:691-697`）。
    #[test]
    fn swap_needs_two_int_slots() {
        let t = tables();
        match build("TWAIT", "SP_SWAP", "100, 0", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("SW(L100:L0)")),
            _ => panic!("TWAIT 应构造成功"),
        }
        assert!(matches!(build("TWAIT", "SP_SWAP", "100", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("TWAIT", "SP_SWAP", "\"a\", 0", 1, &t), ArgBuild::Fail));
    }

    /// `SP_SWAPVAR`：两项都必须是变量且类型相同（`ArgBuilders.kt:1164-1174`）。
    #[test]
    fn swap_var_needs_two_vars_same_type() {
        let t = tables();
        match build("SWAP", "SP_SWAPVAR", "X, X", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(
                a.multi.as_deref(),
                Some("SV(VX/I0/0/-/L0:VX/I0/0/-/L0)")
            ),
            _ => panic!("SWAP 应构造成功"),
        }
        assert!(matches!(build("SWAP", "SP_SWAPVAR", "1, 2", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("SWAP", "SP_SWAPVAR", "X", 1, &t), ArgBuild::Fail));
    }

    /// `SP_SPLIT`：第 3 参目标只落**名字**，第 4 参缺省 `RESULT`（`ArgBuilders.kt:1320-1333`）。
    #[test]
    fn split_dest_name_and_default_num() {
        let t = tables();
        let ok = |text: &str, want: &str| match build("SPLIT", "SP_SPLIT", text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{text}"),
            _ => panic!("SPLIT {text} 应构造成功"),
        };
        ok("\"a\", \"b\", RESULTS", "SPL(S\"a\":S\"b\":RESULTS:VRESULT/I0/0/-/L0)");
        ok("\"a\", \"b\", RESULTS, N", "SPL(S\"a\":S\"b\":RESULTS:VN/I0/0/-/L0)");
        assert!(matches!(build("SPLIT", "SP_SPLIT", "\"a\", \"b\"", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("SPLIT", "SP_SPLIT", "1, \"b\", RESULTS", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("SPLIT", "SP_SPLIT", "\"a\", \"b\", 1", 1, &t), ArgBuild::Fail));
    }

    /// 数组三族：`AC` / `AS` / `CP`（`ArgBuilders.kt:1368-1429`）。
    #[test]
    fn array_families_slots() {
        let t = tables();
        match build("ARRAYREMOVE", "SP_CONTROL_ARRAY", "ARR, 0, 1", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(
                a.multi.as_deref(),
                Some("AC(VARR/I0/0/-/L0:L0:L1)")
            ),
            _ => panic!("ARRAYREMOVE 应构造成功"),
        }
        assert!(matches!(
            build("ARRAYREMOVE", "SP_CONTROL_ARRAY", "ARR, 0", 1, &t),
            ArgBuild::Fail
        ));
        match build("ARRAYSHIFT", "SP_SHIFT_ARRAY", "ARR, 0, ARR, 1", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(
                a.multi.as_deref(),
                Some("AS(VARR/I0/0/-/L0:L0:VARR/I0/0/-/L0:L1:-)")
            ),
            _ => panic!("ARRAYSHIFT 应构造成功"),
        }
        // 第 4 参缺省 `IntLiteral(0)`（`ArgBuilders.kt:1391`）。
        match build("ARRAYREMOVE", "SP_SHIFT_ARRAY", "ARR, 0, ARR", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(
                a.multi.as_deref(),
                Some("AS(VARR/I0/0/-/L0:L0:VARR/I0/0/-/L0:L0:-)")
            ),
            _ => panic!("缺省第 4 参应构造成功"),
        }
        match build("ARRAYCOPY", "SP_COPY_ARRAY", "\"ARR\", \"BRR\"", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("CP(S\"ARR\":S\"BRR\")")),
            _ => panic!("ARRAYCOPY 应构造成功"),
        }
        assert!(matches!(
            build("ARRAYCOPY", "SP_COPY_ARRAY", "\"ARR\", 1", 1, &t),
            ArgBuild::Fail
        ));
    }

    /// `SP_HTML_PRINT`：1–2 项、第 1 项 STR、第 2 项 INT；两项都常量时折 `constStr`/`constInt`
    /// （`Argument.kt:281-288`）。
    #[test]
    fn html_print_const_fold() {
        let t = tables();
        match build("HTML_PRINT", "SP_HTML_PRINT", "\"abc\"", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.multi.as_deref(), Some("HP(S\"abc\":-)"));
                assert!(a.is_const);
                assert_eq!(a.const_str, "abc");
                assert_eq!(a.const_int, 0);
            }
            _ => panic!("HTML_PRINT 应构造成功"),
        }
        match build("HTML_PRINT", "SP_HTML_PRINT", "\"abc\", 1", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.multi.as_deref(), Some("HP(S\"abc\":L1)"));
                assert_eq!(a.const_int, 1);
            }
            _ => panic!("HTML_PRINT 应构造成功"),
        }
        // 非常量串不折（`isConst` 留 0），且 STR 变量才过得了第 1 参的类型闸。
        match build("HTML_PRINT", "SP_HTML_PRINT", "RESULTS, 1", 1, &t) {
            ArgBuild::Ok(a) => {
                assert!(!a.is_const);
                assert_eq!(a.multi.as_deref(), Some("HP(VRESULTS/S0/0/-/L0:L1)"));
            }
            _ => panic!("HTML_PRINT 变量串应构造成功"),
        }
        assert!(matches!(
            build("HTML_PRINT", "SP_HTML_PRINT", "X, 1", 1, &t),
            ArgBuild::Fail
        ));
        assert!(matches!(
            build("HTML_PRINT", "SP_HTML_PRINT", "'a', 'b', 'c'", 1, &t),
            ArgBuild::Fail
        ));
    }

    /// `METHOD`：语料名是**源语句名**（不是规范码），返回类型走 `resolveFunction`
    /// （`ArgBuilders.kt:513-518`）。
    #[test]
    fn method_uses_statement_name_and_type() {
        let t = tables();
        match build("GETMILLISECOND", "METHOD", "", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("MD(CGETMILLISECOND/I())")),
            _ => panic!("METHOD 应构造成功"),
        }
        match build("GETMILLISECOND", "METHOD", "1, 2", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.multi.as_deref(), Some("MD(CGETMILLISECOND/I(L1,L2))"))
            }
            _ => panic!("METHOD 带实参应构造成功"),
        }
        // 内建 STR 返回型方法同口径（`TOSTR`）。
        match build("TOSTR", "METHOD", "1", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("MD(CTOSTR/S(L1))")),
            _ => panic!("TOSTR 应构造成功"),
        }
    }

    /// `TINPUT` / `TINPUTS`：`types` 按 `strDef` 分档、`minArg=2`、六槽全落（`ArgBuilders.kt:775-791`）。
    #[test]
    fn t_input_six_slots_and_type_ladder() {
        let t = tables();
        let ok = |code: &str, at: &str, text: &str, want: &str| match build(code, at, text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "{code} {text}"),
            _ => panic!("{code} {text} 应构造成功"),
        };
        ok("TINPUT", "SP_TINPUT", "1, 2", "TI(L1:L2:-:-:-:-)");
        ok("TINPUT", "SP_TINPUT", "1, 2, 3, \"a\", 4, 5", "TI(L1:L2:L3:S\"a\":L4:L5)");
        ok("TINPUTS", "SP_TINPUTS", "1, \"a\"", "TI(L1:S\"a\":-:-:-:-)");
        // `TINPUT` 第 2 槽是 INT（`TINPUTS` 才是 STR）。
        assert!(matches!(build("TINPUT", "SP_TINPUT", "1, \"a\"", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("TINPUT", "SP_TINPUT", "1", 1, &t), ArgBuild::Fail));
    }

    /// `POWER` / `HTML_TAGSPLIT` / `SAVEDATA`：三项全 INT + 目标可写；HTML 切分目标只落名字。
    #[test]
    fn power_html_split_save_data() {
        let t = tables();
        match build("POWER", "SP_POWER", "X, 2, 3", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("PW(VX/I0/0/-/L0:L2:L3)")),
            _ => panic!("POWER 应构造成功"),
        }
        assert!(matches!(build("POWER", "SP_POWER", "X, 2", 1, &t), ArgBuild::Fail));
        match build("HTML_TAGSPLIT", "SP_HTMLSPLIT", "\"a\", RESULTS", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(
                a.multi.as_deref(),
                Some("HS(S\"a\":RESULTS:VRESULT/I0/0/-/L0)")
            ),
            _ => panic!("HTML_TAGSPLIT 应构造成功"),
        }
        assert!(matches!(build("HTML_TAGSPLIT", "SP_HTMLSPLIT", "", 1, &t), ArgBuild::Fail));
        match build("SAVEDATA", "SP_SAVEDATA", "1, \"a\"", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("SDT(L1:S\"a\")")),
            _ => panic!("SAVEDATA 应构造成功"),
        }
        assert!(matches!(build("SAVEDATA", "SP_SAVEDATA", "1", 1, &t), ArgBuild::Fail));
        assert!(matches!(build("SAVEDATA", "SP_SAVEDATA", "\"a\", 1", 1, &t), ArgBuild::Fail));
    }

    /// `SAVECHARA`：两串 + 角色号（`argAny` 全 INT），常量角色号拒负数与重复。
    #[test]
    fn save_chara_role_ids() {
        let t = tables();
        match build("SAVECHARA", "SP_SAVECHARA", "\"a\", \"b\", 1, 2", 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "ExpressionArrayArgument");
                assert_eq!(a.shape, "INT_ANY");
                assert_eq!(a.multi.as_deref(), Some("AR(S\"a\"|S\"b\"|L1|L2)"));
            }
            _ => panic!("SAVECHARA 应构造成功"),
        }
        assert!(matches!(
            build("SAVECHARA", "SP_SAVECHARA", "\"a\", \"b\", 1, 1", 1, &t),
            ArgBuild::Fail
        ));
        // `-1` 不折成常量（表达式层留 `UMINUS`，Kotlin `constInt()` 同判 null）⇒ 合法放行。
        match build("SAVECHARA", "SP_SAVECHARA", "\"a\", \"b\", -1", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(
                a.multi.as_deref(),
                Some("AR(S\"a\"|S\"b\"|UMINUS(L1))")
            ),
            _ => panic!("SAVECHARA -1 应构造成功"),
        }
        assert!(matches!(
            build("SAVECHARA", "SP_SAVECHARA", "\"a\", \"b\"", 1, &t),
            ArgBuild::Fail
        ));
    }

    /// `SETIMAGELAYERL`：只验第 1/2 槽，第 3 起不验类型，超 8 槽静默丢弃（`ArgBuilders.kt:501-510`）。
    #[test]
    fn set_image_layer_truncates_at_eight() {
        let t = tables();
        match build(
            "SETIMAGELAYERL",
            "SP_SETIMAGELAYERL",
            "\"s\", 0, 1, 2, 3, 4, 5, 6, 7, 8",
            1,
            &t,
        ) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "ExpressionsArgument");
                assert_eq!(a.shape, "EXPRESSIONS");
                assert_eq!(
                    a.multi.as_deref(),
                    Some("EX(S\"s\"|L0|L1|L2|L3|L4|L5|L6)")
                );
            }
            _ => panic!("SETIMAGELAYERL 应构造成功"),
        }
        assert!(matches!(
            build("SETIMAGELAYERL", "SP_SETIMAGELAYERL", "\"s\"", 1, &t),
            ArgBuild::Fail
        ));
        assert!(matches!(
            build("SETIMAGELAYERL", "SP_SETIMAGELAYERL", "1, 0", 1, &t),
            ArgBuild::Fail
        ));
        assert!(matches!(
            build("SETIMAGELAYERL", "SP_SETIMAGELAYERL", "\"s\", \"t\"", 1, &t),
            ArgBuild::Fail
        ));
    }

    /// `VARSIZE`：第 1 词必须是**数组**变量名（`dimension != 0`）、且不是 `RAND`
    /// （`ArgBuilders.kt:700-721`）；标量 `NO`（dim 0）与 `RAND` 都拒。
    #[test]
    fn var_size_requires_array_variable() {
        let t = tables();
        match build("VARSIZE", "SP_VAR", "RESULTS", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("VSz(RESULTS)")),
            _ => panic!("VARSIZE RESULTS 应构造成功"),
        }
        for bad in ["NO", "RAND", "1", "", "(X)"] {
            assert!(
                matches!(build("VARSIZE", "SP_VAR", bad, 1, &t), ArgBuild::Fail),
                "VARSIZE {bad} 应失败"
            );
        }
    }

    /// `ARRAYSORT`：`ARRAYSORT X` 只给目标时方向保持 `F`、`num1` 恒 `L0`、`num2` 为空
    /// （`ArgBuilders.kt:846-851` 的「无逗号」分支）；方向词只认 `FORWARD`/`BACK`。
    #[test]
    fn sort_array_order_and_defaults() {
        let t = tables();
        let ok = |text: &str, want: &str| match build("ARRAYSORT", "SP_SORTARRAY", text, 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some(want), "ARRAYSORT {text}"),
            _ => panic!("ARRAYSORT {text} 应构造成功，得到非 Ok"),
        };
        ok("FLAG", "ASort(VFLAG/I0/0/-/L0:F:L0:-)");
        ok("FLAG, BACK", "ASort(VFLAG/I0/0/-/L0:B:L0:-)");
        ok("FLAG, FORWARD, 3", "ASort(VFLAG/I0/0/-/L0:F:L3:-)");
        // 第 2 词不是标识符（如数字）时原版两支都不进、**静默忽略**余下词
        // （`ArgBuilders.kt:876-879` 只对 `Identifier` 报「必须是 FORWARD 或 BACK」）。
        ok("FLAG, 3", "ASort(VFLAG/I0/0/-/L0:F:L0:-)");
        // 第 2 词是 FORWARD/BACK 之外的非空标识符 ⇒ 失败。
        assert!(matches!(
            build("ARRAYSORT", "SP_SORTARRAY", "FLAG, SIDEWAYS", 1, &t),
            ArgBuild::Fail
        ));
        assert!(matches!(build("ARRAYSORT", "SP_SORTARRAY", "", 1, &t), ArgBuild::Fail));
        // 目标是标量（`NO`，dim 0）⇒ 非一维数组，失败。
        assert!(matches!(build("ARRAYSORT", "SP_SORTARRAY", "NO", 1, &t), ArgBuild::Fail));
    }

    /// `PRINT_SPACE`/`PRINT_RECT`：槽位数只能是 1 或 4；`px` 后缀单独落一位（CMP-53），
    /// `300 px + 1` 这种「带 px 但后面还有运算符」的词不是尺寸参数而走普通表达式。
    #[test]
    fn print_shape_slots_and_px() {
        let t = tables();
        let ok = |code: &str, text: &str, want: &str| match build(code, "SP_PRINT_SPACE", text, 1, &t) {
            ArgBuild::Ok(a) => {
                assert_eq!(a.class, "SpPrintShapeArgument");
                assert_eq!(a.shape, "SP_PRINT_RECT");
                assert_eq!(a.multi.as_deref(), Some(want), "{code} {text}");
            }
            _ => panic!("{code} {text} 应构造成功，得到非 Ok"),
        };
        ok("PRINT_SPACE", "300", "PS(1:L300/0)");
        // `px` 必须是**自成一词**的单位标记（CMP-53）：`300 px` 成功、粘连形 `300px` 在词法层
        // 就被 `readInt64` 的指数分支拒掉（`ArgBuilders.kt:1511-1519`）。
        ok("PRINT_SPACE", "300 px", "PS(1:L300/1)");
        assert!(matches!(
            build("PRINT_SPACE", "SP_PRINT_SPACE", "300px", 1, &t),
            ArgBuild::Fail
        ));
        ok("PRINT_RECT", "1, 2, 3, 4", "PS(4:L1/0|L2/0|L3/0|L4/0)");
        // 3 个槽位既不是 1 也不是 4 ⇒ 失败。
        assert!(matches!(
            build("PRINT_RECT", "SP_PRINT_RECT", "1, 2, 3", 1, &t),
            ArgBuild::Fail
        ));
    }

    /// `DT_COLUMN_OPTIONS`：`DT, COL, 选项名, 值[, …]`，选项名只认 `default`。
    #[test]
    fn dt_column_options_default_only() {
        let t = tables();
        match build("DT_COLUMN_OPTIONS", "SP_DT_COLUMN_OPTIONS", "1, 0, default, 5", 1, &t) {
            ArgBuild::Ok(a) => assert_eq!(a.multi.as_deref(), Some("DTO(L1:L0:DEFAULT|L5)")),
            _ => panic!("DT_COLUMN_OPTIONS 应构造成功，得到非 Ok"),
        }
        assert!(matches!(
            build("DT_COLUMN_OPTIONS", "SP_DT_COLUMN_OPTIONS", "1, 0", 1, &t),
            ArgBuild::Fail
        ));
        assert!(matches!(
            build("DT_COLUMN_OPTIONS", "SP_DT_COLUMN_OPTIONS", "1, 0, other, 5", 1, &t),
            ArgBuild::Fail
        ));
    }
}

