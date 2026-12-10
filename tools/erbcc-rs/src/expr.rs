//! 表达式层（P2-2b/c 前置）：`expr/Parser.kt` + `Expr.kt` 的 Rust 移植。
//!
//! 口径与 Kotlin 侧**逐行对齐**（CONTRACT-RUSTFULL §6.12）：
//! - `reduce_term` 的 TermStack 状态机（前置/后置一元、二元优先级归约、三目 `? #`）；
//! - `reduce_identifier` 的回落顺序（变量 → `@` 私钥 → 下标关键字 → 零参函数引用）；
//! - `build_variable_term` 的下标省略补全（角色变量补 TARGET、一般 1 维补 0、RAND 两条拒绝）；
//! - 归约工厂的类型闸与报错文案（`Parser.kt:858-968`）。
//!
//! 未移植（本版明确跳过，夹具落 `K` 行不计入判据）：
//! - FORM_STRING（`FormStringTerm.kt` 34 KB，属 P2-2c 后续版）；
//! - `resolveIndexKeyword` 的三态（宽松档一律按「无关键字表」放行 → `StrLiteral`）。
//!
//! 解析期常量下标折叠（`constantKeywordLookup`）已接线：名表由 [`crate::keywords::KeywordTables`]
//! 供给（CSV + `.als` + ERD），`family-cmp` 在收集前 `set_keyword_tables` 注入。
use crate::lexer::{flag, CharStream, ErbLexer, LexEnd, LexerConfig, OperatorCode, StrForm, SubWord, TokKind, Token};

use std::sync::{Arc, OnceLock};

use crate::keywords::KeywordTables;
use crate::stmt::FunctionTables;

/// 关键字名表（CSV/`.als`/ERD）。未注入时为 `None`，宽松档行为与接线前一致。
static KEYWORD_TABLES: OnceLock<Arc<KeywordTables>> = OnceLock::new();

/// 装配关键字名表（进程级一次；重复调用只保留首次）。
pub fn set_keyword_tables(t: KeywordTables) {
    let _ = KEYWORD_TABLES.set(Arc::new(t));
}

pub fn keyword_tables() -> Option<&'static Arc<KeywordTables>> {
    KEYWORD_TABLES.get()
}

// ---------------------------------------------------------------------------
// 类型 / 节点
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Eq, Debug, serde::Serialize, serde::Deserialize)]
pub enum OperandType {
    Int,
    Str,
    Float,
}

impl OperandType {
    pub fn from_name(s: &str) -> OperandType {
        match s {
            "STR" => OperandType::Str,
            "FLOAT" => OperandType::Float,
            _ => OperandType::Int,
        }
    }

    pub fn tag(self) -> char {
        match self {
            OperandType::Int => 'I',
            OperandType::Str => 'S',
            OperandType::Float => 'F',
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct VarInfo {
    pub name: String,
    pub ty: OperandType,
    pub dimension: i32,
    pub char_data: bool,
    pub konst: bool,
}

/// 解析期标识符解析（`IdentifierResolver`，宽松档见 [`LooseTables`]）。
pub trait Resolver {
    fn resolve_variable(&self, name: &str, sub_key: Option<&str>) -> Option<VarInfo>;
    fn resolve_function(&self, name: &str) -> Option<OperandType>;
    /// 该名字是否**真的**登记过（区别于 [`Self::resolve_function`] 的「未知名折 INT」兜底）。
    ///
    /// 唯一消费点：`% %` 子词的返回型判定（`brace_or_percent`）—— 未登记名字按 STR 兜底，
    /// 见那里的注释。默认实现退回 `resolve_function` 的 Some 判定（手搭 resolver 的兼容路径）。
    fn is_known_function(&self, name: &str) -> bool {
        self.resolve_function(name).is_some()
    }
    fn can_return_float(&self, _name: &str) -> bool {
        false
    }
    fn can_be_referenced_bare(&self, _name: &str) -> bool {
        true
    }
    /// **登记过**返回型的用户函数（`#FUNCTION` / `#FUNCTIONS` / `#FUNCTIONF`）；未登记返 None。
    ///
    /// 与 [Self::resolve_function] 的分工：后者对未知名**折 INT 兜底**（宽松档语义，
    /// `expr.rs` 的 `LooseTables::resolve_function`），拿它无法区分「名字真的登记过」
    /// 与「兜底值」；裸标识符的解析顺序恰恰需要这个区分 ——Kotlin `Parser.kt:484-524`
    /// 先 `resolveVariable`（未知返 null）再 `resolveFunction`，宽松档
    /// `resolve_variable` 对未知名无条件兜底成 1 维 INT，不在入口先问「登记过没有」，
    /// `%F%`（`#FUNCTIONS` 声明的零参引用）就会被编成 VarRef(Int)：
    /// `%F%` 判非字符串型整条 PRINTFORM* 丢弃、`{F}` 位发射成 VarRef 而非 `_CALL`。
    fn declared_func_type(&self, _name: &str) -> Option<OperandType> {
        None
    }
    /// 名字是否在变量表里（内建 / ERH 全局 / 函数私有）。
    ///
    /// 只服务下标位关键字回落：C# 的回落序是「变量 → 零参函数 → ConstantData.isDefined
    /// → 用户变量 → 报错」（ExpressionParser.cs:395-445），而宽松档 resolve_variable
    /// 对未知名**无条件**兜底成 1 维 INT，不在入口区分「真变量 / 关键字名」就永远走不到
    /// ConstantData.isDefined 那一跳。默认 true = 不做回落（严格档语义）。
    fn is_declared_var(&self, _name: &str) -> bool {
        true
    }
    /// 这个名字**本来是内建**、但目标档的函数面不声明它（`--engine-profile` 门控命中）。
    ///
    /// 唯一消费点 = `--engine-report` 的 `unknownFunctions` 收点（Kotlin 侧同一判据在
    /// `ArgSignatureCheck.checkBuiltinCalls` 的 `builtinUnknownSink`）。默认 false = 不做门控。
    fn profile_blocked(&self, _name: &str) -> bool {
        false
    }
    /// 下标位常量名的折叠（ConstantKeywordResolver.resolve：系统 CSV 表 / ERD 表）。
    ///
    /// pos = 该下标在变量引用里的 0 基位置（CDFLAG 用它选 CDFLAG1/CDFLAG2）。
    /// 返回 None = 折不进（保留 KeywordIndexArg 运行期查表）。
    fn fold_keyword(&self, _var_name: &str, _pos: i32, _keyword: &str) -> Option<i64> {
        None
    }
    /// 调用点缺省实参补位表（`callDefaults`，`ErbProgramCompiler.kt:2126`）。
    ///
    /// 键大写、与形参等长；`None` = 该位没有**可注入**默认值（浮点 / 复合表达式 / 折不开的
    /// 常量名一律记 `None`，口径 = family.rs 的 `default_of_param` + `injectable_default`）。
    /// 返回 `None` = 这个名字不在补位面（非用户方法），调用点保持原样的省略实参。
    ///
    /// 补在**解析期**的理由：Kotlin 的 `padRuntimeCalls`（`:2307-2420`）在 AST 落池前把省略位
    /// 换成默认值；Rust 侧 AST 落池的唯一漏斗是 family.rs 的 `lower_node`，那里只有
    /// `cb/e/line`、拿不到 `Calls`/`DeclTypes`，补齐只能前移到解析点。
    fn call_defaults(&self, _name: &str) -> Option<&Vec<Option<Expr>>> {
        None
    }
}

/// 位置字段语义与 Kotlin `Expr` 一致（`Expr.kt:66-70`）：解析产生的节点带源位置，
/// 合成节点一律 `(-1,-1)`。位置参与 `PartialEq`，因此影响表达式池的去重结果。
#[derive(Clone, Debug, PartialEq, serde::Serialize, serde::Deserialize)]
pub enum Expr {
    IntLiteral(i64, i32, i32),
    StrLiteral(String, i32, i32),
    FloatLiteral(f64, i32, i32),
    NullTerm(bool),
    VarRef {
        name: String,
        indices: Vec<Expr>,
        is_no_arg: bool,
        ty: OperandType,
        is_const: bool,
        sub_key: Option<String>,
    },
    KeywordIndexArg {
        expr: Box<Expr>,
        var_name: String,
        dim: i32,
    },
    FuncCall {
        name: String,
        args: Vec<Option<Expr>>,
        ty: OperandType,
        line: i32,
        col: i32,
    },
    Unary {
        op: OperatorCode,
        operand: Box<Expr>,
        line: i32,
        col: i32,
    },
    UnaryAfter {
        op: OperatorCode,
        operand: Box<Expr>,
    },
    Binary {
        op: OperatorCode,
        left: Box<Expr>,
        right: Box<Expr>,
        ty: OperandType,
        line: i32,
        col: i32,
    },
    Ternary {
        cond: Box<Expr>,
        if_true: Box<Expr>,
        if_false: Box<Expr>,
        ty: OperandType,
        line: i32,
        col: i32,
    },
    /// `FormStringTerm`（`FormStringTerm.kt:66-73`）：文本段与插值段的交替序列。
    Form {
        parts: Vec<FormPart>,
        line: i32,
        col: i32,
    },
}

/// `FormPart`（`FormStringTerm.kt:17-25`）：文本段，或带转换形态的插值段。
#[derive(Clone, Debug, PartialEq, serde::Serialize, serde::Deserialize)]
pub enum FormPart {
    Text(String),
    Embedded { expr: Box<Expr>, conv: FormConv },
}

/// `FormConversion`（`FormStringTerm.kt:30-53`）：`{}` / `%%` / `?…#…` 三种。
#[derive(Clone, Debug, PartialEq, serde::Serialize, serde::Deserialize)]
pub enum FormConv {
    Curly { width: Option<Box<Expr>>, align_left: bool },
    Percent { width: Option<Box<Expr>>, align_left: bool },
    YenAt { if_true: Box<Expr>, if_false: Box<Expr> },
}

impl Expr {
    /// 节点自身源位置；不带位置语义的变体（`VarRef`/`KeywordIndexArg`/`UnaryAfter`/`NullTerm`）
    /// 恒返回 `(-1,-1)`（Kotlin 侧这些构造不传位置）。
    pub fn pos(&self) -> (i32, i32) {
        match self {
            Expr::IntLiteral(_, l, c)
            | Expr::StrLiteral(_, l, c)
            | Expr::FloatLiteral(_, l, c) => (*l, *c),
            Expr::FuncCall { line, col, .. }
            | Expr::Unary { line, col, .. }
            | Expr::Binary { line, col, .. }
            | Expr::Ternary { line, col, .. }
            | Expr::Form { line, col, .. } => (*line, *col),
            _ => (-1, -1),
        }
    }

    pub fn operand_type(&self) -> OperandType {
        match self {
            Expr::IntLiteral(..) => OperandType::Int,
            Expr::StrLiteral(..) => OperandType::Str,
            Expr::FloatLiteral(..) => OperandType::Float,
            Expr::NullTerm(is_int) => {
                if *is_int {
                    OperandType::Int
                } else {
                    OperandType::Str
                }
            }
            Expr::VarRef { ty, .. } => *ty,
            Expr::KeywordIndexArg { .. } => OperandType::Int,
            Expr::FuncCall { ty, .. } => *ty,
            Expr::Unary { operand, .. } => operand.operand_type(),
            Expr::UnaryAfter { .. } => OperandType::Int,
            Expr::Binary { ty, .. } => *ty,
            Expr::Ternary { ty, .. } => *ty,
            Expr::Form { .. } => OperandType::Str,
        }
    }

    /// 规范序列化 —— 与 Kotlin `DumpExpr.describe` 是函数对偶，任一侧改动必须同步。
    pub fn describe(&self) -> String {
        match self {
            Expr::IntLiteral(v, ..) => format!("L{v}"),
            Expr::StrLiteral(s, ..) => format!("S{}", quote(s)),
            Expr::FloatLiteral(v, ..) => format!("F{:x}", v.to_bits()),
            Expr::NullTerm(true) => "NI".to_string(),
            Expr::NullTerm(false) => "NS".to_string(),
            Expr::VarRef { name, indices, is_no_arg, ty, is_const, sub_key } => {
                let idx: Vec<String> = indices.iter().map(|e| e.describe()).collect();
                format!(
                    "V{name}/{}{}/{}/{}/{}",
                    ty.tag(),
                    if *is_const { '1' } else { '0' },
                    if *is_no_arg { '1' } else { '0' },
                    sub_key.as_deref().unwrap_or("-"),
                    idx.join(",")
                )
            }
            Expr::KeywordIndexArg { expr, var_name, dim } => {
                format!("K{var_name}#{dim}:{}", expr.describe())
            }
            Expr::FuncCall { name, args, ty, .. } => {
                let a: Vec<String> = args
                    .iter()
                    .map(|e| match e {
                        Some(e) => e.describe(),
                        None => "_".to_string(),
                    })
                    .collect();
                format!("C{name}/{}({})", ty.tag(), a.join(","))
            }
            Expr::Unary { op, operand, .. } => format!("U{}({})", op_enum_name(*op), operand.describe()),
            Expr::UnaryAfter { op, operand } => format!("A{}({})", op_enum_name(*op), operand.describe()),
            Expr::Binary { op, left, right, ty, .. } => format!(
                "B{}/{}({},{})",
                op_enum_name(*op),
                ty.tag(),
                left.describe(),
                right.describe()
            ),
            Expr::Ternary { cond, if_true, if_false, ty, .. } => format!(
                "T{}({},{},{})",
                ty.tag(),
                cond.describe(),
                if_true.describe(),
                if_false.describe()
            ),
            // `FM(<part>|<part>…)`：`T"文本"` / `C(表达式,宽度,L|R)` / `P(…)` / `Y(条件,真,假)`。
            Expr::Form { parts, .. } => {
                let p: Vec<String> = parts.iter().map(describe_form_part).collect();
                format!("FM({})", if p.is_empty() { "-".to_string() } else { p.join("|") })
            }
        }
    }
}

fn describe_form_part(p: &FormPart) -> String {
    match p {
        FormPart::Text(s) => format!("T{}", quote(s)),
        FormPart::Embedded { expr, conv } => match conv {
            FormConv::Curly { width, align_left } => format!(
                "C({},{},{})",
                expr.describe(),
                width.as_deref().map_or("-".to_string(), |w| w.describe()),
                align_flag(*align_left)
            ),
            FormConv::Percent { width, align_left } => format!(
                "P({},{},{})",
                expr.describe(),
                width.as_deref().map_or("-".to_string(), |w| w.describe()),
                align_flag(*align_left)
            ),
            FormConv::YenAt { if_true, if_false } => format!(
                "Y({},{},{})",
                expr.describe(),
                if_true.describe(),
                if_false.describe()
            ),
        },
    }
}

fn align_flag(align_left: bool) -> char {
    if align_left {
        'L'
    } else {
        'R'
    }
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

// ---------------------------------------------------------------------------
// 错误
// ---------------------------------------------------------------------------

/// 解析期错误。`line`/`col` 为 -1 表示「归约工厂抛错」（Kotlin `ExprEvalException` 无位置）。
#[derive(Clone, Debug)]
pub struct ExprError {
    pub line: i32,
    pub col: i32,
    pub message: String,
}

impl ExprError {
    fn parse(line: i32, col: i32, message: impl Into<String>) -> Self {
        ExprError { line, col, message: message.into() }
    }

    fn eval(message: impl Into<String>) -> Self {
        ExprError { line: -1, col: -1, message: message.into() }
    }
}

// ---------------------------------------------------------------------------
// 运算符属性（`Operator.kt:15-55` 的位编码）
// ---------------------------------------------------------------------------

fn op_value(op: OperatorCode) -> u32 {
    match op {
        OperatorCode::Null => 0x00000,
        OperatorCode::Plus => 0x30180,
        OperatorCode::Minus => 0x30280,
        OperatorCode::Mult => 0x20390,
        OperatorCode::Div => 0x20490,
        OperatorCode::Mod => 0x20590,
        OperatorCode::Equal => 0x20660,
        OperatorCode::Greater => 0x20765,
        OperatorCode::Less => 0x20865,
        OperatorCode::GreaterEqual => 0x20965,
        OperatorCode::LessEqual => 0x20A65,
        OperatorCode::NotEqual => 0x20B60,
        OperatorCode::Increment => 0x92000,
        OperatorCode::Decrement => 0x92100,
        OperatorCode::And => 0x20C40,
        OperatorCode::Or => 0x20D40,
        OperatorCode::Xor => 0x21540,
        OperatorCode::Nand => 0x21640,
        OperatorCode::Nor => 0x21740,
        OperatorCode::BitAnd => 0x20E50,
        OperatorCode::BitOr => 0x20F50,
        OperatorCode::BitXor => 0x21050,
        OperatorCode::Not => 0x11100,
        OperatorCode::BitNot => 0x11200,
        OperatorCode::RightShift => 0x21370,
        OperatorCode::LeftShift => 0x21470,
        OperatorCode::TernaryA => 0x41805,
        OperatorCode::TernaryB => 0x41910,
        OperatorCode::Assignment => 0x1FE,
        OperatorCode::AssignmentStr => 0x2FE,
    }
}

pub fn op_is_unary(op: OperatorCode) -> bool {
    op_value(op) & 0x10000 == 0x10000
}
pub fn op_is_unary_after(op: OperatorCode) -> bool {
    op_value(op) & 0x80000 == 0x80000
}
pub fn op_is_binary(op: OperatorCode) -> bool {
    op_value(op) & 0x20000 == 0x20000
}
pub fn op_is_ternary(op: OperatorCode) -> bool {
    op_value(op) & 0x40000 == 0x40000
}
pub fn op_priority(op: OperatorCode) -> i32 {
    (op_value(op) & 0xFF) as i32
}

fn op_from_name(name: &str) -> Option<OperatorCode> {
    Some(match name {
        "NULL" => OperatorCode::Null,
        "Plus" => OperatorCode::Plus,
        "Minus" => OperatorCode::Minus,
        "Mult" => OperatorCode::Mult,
        "Div" => OperatorCode::Div,
        "Mod" => OperatorCode::Mod,
        "Equal" => OperatorCode::Equal,
        "Greater" => OperatorCode::Greater,
        "Less" => OperatorCode::Less,
        "GreaterEqual" => OperatorCode::GreaterEqual,
        "LessEqual" => OperatorCode::LessEqual,
        "NotEqual" => OperatorCode::NotEqual,
        "Increment" => OperatorCode::Increment,
        "Decrement" => OperatorCode::Decrement,
        "And" => OperatorCode::And,
        "Or" => OperatorCode::Or,
        "Xor" => OperatorCode::Xor,
        "Nand" => OperatorCode::Nand,
        "Nor" => OperatorCode::Nor,
        "BitAnd" => OperatorCode::BitAnd,
        "BitOr" => OperatorCode::BitOr,
        "BitXor" => OperatorCode::BitXor,
        "Not" => OperatorCode::Not,
        "BitNot" => OperatorCode::BitNot,
        "RightShift" => OperatorCode::RightShift,
        "LeftShift" => OperatorCode::LeftShift,
        "Ternary_a" => OperatorCode::TernaryA,
        "Ternary_b" => OperatorCode::TernaryB,
        "Assignment" => OperatorCode::Assignment,
        "AssignmentStr" => OperatorCode::AssignmentStr,
        _ => return None,
    })
}

/// Kotlin `OperatorCode` 的枚举名（`LESS_EQUAL` / `NOT_EQUAL` / `TERNARY_A` …）。
///
/// 串行化必须用这个名字：Kotlin 夹具落的是 `e.op.name`，而本仓 `OperatorCode::name()`
/// 给的是 C# 驼峰名（`LessEqual`）。两者混用会让每一行带比较/位运算的表达式都差一个串。
pub fn op_enum_name(op: OperatorCode) -> &'static str {
    match op {
        OperatorCode::Null => "NULL",
        OperatorCode::Plus => "PLUS",
        OperatorCode::Minus => "MINUS",
        OperatorCode::Mult => "MULT",
        OperatorCode::Div => "DIV",
        OperatorCode::Mod => "MOD",
        OperatorCode::Equal => "EQUAL",
        OperatorCode::Greater => "GREATER",
        OperatorCode::Less => "LESS",
        OperatorCode::GreaterEqual => "GREATER_EQUAL",
        OperatorCode::LessEqual => "LESS_EQUAL",
        OperatorCode::NotEqual => "NOT_EQUAL",
        OperatorCode::Increment => "INCREMENT",
        OperatorCode::Decrement => "DECREMENT",
        OperatorCode::And => "AND",
        OperatorCode::Or => "OR",
        OperatorCode::Xor => "XOR",
        OperatorCode::Nand => "NAND",
        OperatorCode::Nor => "NOR",
        OperatorCode::BitAnd => "BIT_AND",
        OperatorCode::BitOr => "BIT_OR",
        OperatorCode::BitXor => "BIT_XOR",
        OperatorCode::Not => "NOT",
        OperatorCode::BitNot => "BIT_NOT",
        OperatorCode::RightShift => "RIGHT_SHIFT",
        OperatorCode::LeftShift => "LEFT_SHIFT",
        OperatorCode::TernaryA => "TERNARY_A",
        OperatorCode::TernaryB => "TERNARY_B",
        OperatorCode::Assignment => "ASSIGNMENT",
        OperatorCode::AssignmentStr => "ASSIGNMENT_STR",
    }
}

/// [`op_enum_name`] 的逆映射：Kotlin `OperatorCode` 枚举名 → 运算符。
///
/// 赋值两段式里运算符是**以枚举名**穿过夹具边界的（`StmtRecord.extra` 的 `op=…`，
/// `stmt::expr_operator_name` 正向写的也是这个名字），参数构建层再把它换回枚举，
/// 否则 `reduce_binary_term` 拿不到可比的运算符。
pub fn op_from_enum_name(name: &str) -> Option<OperatorCode> {
    Some(match name {
        "NULL" => OperatorCode::Null,
        "PLUS" => OperatorCode::Plus,
        "MINUS" => OperatorCode::Minus,
        "MULT" => OperatorCode::Mult,
        "DIV" => OperatorCode::Div,
        "MOD" => OperatorCode::Mod,
        "EQUAL" => OperatorCode::Equal,
        "GREATER" => OperatorCode::Greater,
        "LESS" => OperatorCode::Less,
        "GREATER_EQUAL" => OperatorCode::GreaterEqual,
        "LESS_EQUAL" => OperatorCode::LessEqual,
        "NOT_EQUAL" => OperatorCode::NotEqual,
        "INCREMENT" => OperatorCode::Increment,
        "DECREMENT" => OperatorCode::Decrement,
        "AND" => OperatorCode::And,
        "OR" => OperatorCode::Or,
        "XOR" => OperatorCode::Xor,
        "NAND" => OperatorCode::Nand,
        "NOR" => OperatorCode::Nor,
        "BIT_AND" => OperatorCode::BitAnd,
        "BIT_OR" => OperatorCode::BitOr,
        "BIT_XOR" => OperatorCode::BitXor,
        "NOT" => OperatorCode::Not,
        "BIT_NOT" => OperatorCode::BitNot,
        "RIGHT_SHIFT" => OperatorCode::RightShift,
        "LEFT_SHIFT" => OperatorCode::LeftShift,
        "TERNARY_A" => OperatorCode::TernaryA,
        "TERNARY_B" => OperatorCode::TernaryB,
        "ASSIGNMENT" => OperatorCode::Assignment,
        "ASSIGNMENT_STR" => OperatorCode::AssignmentStr,
        _ => return None,
    })
}

/// 源码符号文本（`OperatorCode.toOperatorString`），报错文案里用。
pub fn op_text(op: OperatorCode) -> &'static str {
    match op {
        OperatorCode::Plus => "+",
        OperatorCode::Minus => "-",
        OperatorCode::Mult => "*",
        OperatorCode::Div => "/",
        OperatorCode::Mod => "%",
        OperatorCode::Equal => "==",
        OperatorCode::Greater => ">",
        OperatorCode::Less => "<",
        OperatorCode::GreaterEqual => ">=",
        OperatorCode::LessEqual => "<=",
        OperatorCode::NotEqual => "!=",
        OperatorCode::And => "&&",
        OperatorCode::Or => "||",
        OperatorCode::Xor => "^^",
        OperatorCode::Nand => "!&",
        OperatorCode::Nor => "!|",
        OperatorCode::BitAnd => "&",
        OperatorCode::BitOr => "|",
        OperatorCode::BitXor => "^",
        OperatorCode::Not => "!",
        OperatorCode::BitNot => "~",
        OperatorCode::RightShift => ">>",
        OperatorCode::LeftShift => "<<",
        OperatorCode::TernaryA => "?",
        OperatorCode::TernaryB => "#",
        OperatorCode::Increment => "++",
        OperatorCode::Decrement => "--",
        OperatorCode::Assignment => "=",
        OperatorCode::AssignmentStr => "'=",
        OperatorCode::Null => "",
    }
}

// ---------------------------------------------------------------------------
// 词法 Token → 表达式 Token
// ---------------------------------------------------------------------------

#[derive(Clone, Debug)]
enum ETok {
    Int(i64, i32, i32),
    Float(f64, i32, i32),
    Str(String, i32, i32),
    Form(Box<StrForm>, i32, i32),
    Ident(String, i32, i32),
    Op(OperatorCode, i32, i32),
    Sym(char, i32, i32),
    Eol,
}

fn is_ident_char(c: char) -> bool {
    c == '_' || c.is_alphanumeric() || !c.is_ascii()
}

fn to_expr_tokens(tokens: &[Token]) -> Vec<ETok> {
    let mut out = Vec::with_capacity(tokens.len() + 1);
    for t in tokens {
        let (line, col) = (t.line, t.col);
        out.push(match t.kind {
            TokKind::Ident => ETok::Ident(t.text.clone(), line, col),
            TokKind::Int => ETok::Int(t.text.parse::<i64>().unwrap_or(0), line, col),
            TokKind::Float => ETok::Float(t.text.parse::<f64>().unwrap_or(0.0), line, col),
            // `Token::string` 的 text 是「引号 + 内容 + 引号」（内容已解转义），去掉首尾即 value。
            TokKind::Str => {
                let raw = t.text.as_str();
                let inner = raw
                    .strip_prefix('"')
                    .and_then(|s| s.strip_suffix('"'))
                    .unwrap_or(raw);
                ETok::Str(inner.to_string(), line, col)
            }
            TokKind::Form => match &t.form {
                Some(f) => ETok::Form(Box::new(f.clone()), line, col),
                None => ETok::Form(Box::new(StrForm { strs: vec![String::new()], subs: Vec::new() }), line, col),
            },
            TokKind::Op => match op_from_name(&t.text) {
                Some(op) => ETok::Op(op, line, col),
                None => ETok::Sym('\0', line, col),
            },
            TokKind::Sym => {
                let c = t.text.chars().next().unwrap_or('\0');
                if is_ident_char(c) && !matches!(c, '(' | ')' | '[' | ']' | ',' | ':' | '@' | '.') {
                    ETok::Sym(c, line, col)
                } else {
                    ETok::Sym(c, line, col)
                }
            }
        });
    }
    out.push(ETok::Eol);
    out
}

// ---------------------------------------------------------------------------
// 宽松档符号器（`DumpStmt.kt` / `LooseResolver.kt` 的对偶）
// ---------------------------------------------------------------------------

#[derive(Clone)]
pub struct LooseTables {
    vars: std::sync::Arc<std::collections::BTreeMap<String, (String, OperandType, i32, bool, bool)>>,
    funcs: std::sync::Arc<std::collections::BTreeMap<String, (OperandType, bool)>>,
    /// 用户 `#FUNCTION` / `#FUNCTIONS` / `#FUNCTIONF` 声明的**返回型**（名字大写 → 类型）。
    ///
    /// 与 `funcs`（内建表）分开存：`funcs` 同时参与 `can_be_referenced_bare` 的
    /// 「内建方法必须带括号」判据，用户函数不该改变那条判据（Kotlin 侧 `SymbolTable.methods`
    /// 与 `funcTypes` 也是两张表，见 `CorpusScan.kt:52` / `CorpusScan.kt:169-186`）。
    user_funcs: std::sync::Arc<std::collections::BTreeMap<String, OperandType>>,
    methods: std::sync::Arc<std::collections::BTreeSet<String>>,
    /// 调用点缺省实参补位表（`callDefaults`）：名字大写 → 与形参等长的默认值位。
    ///
    /// 值**已折成可注入字面量**（`IntLiteral`/`StrLiteral`），折不了的位是 `None`；
    /// 只有用户方法（`#FUNCTION`/`#FUNCTIONS`，非 FLOAT）会进表 —— 口径见
    /// [`Resolver::call_defaults`] 与 family.rs 的 `prescan_defaults`。
    call_defaults: std::sync::Arc<std::collections::BTreeMap<String, Vec<Option<Expr>>>>,
    /// 函数私有声明**覆盖层**（`with_local_decls_konst`）：查表先本层后 `vars` 基表。
    ///
    /// PERF 热修：私有声明原先走「克隆整张内建变量表再插入」，语料 9,630 个带 `#DIM`
    /// 的函数各重建一次（且 `loose` / `loose_g` 各一份），单线程实测 51.9s。改成
    /// Arc 共享基表 + 小覆盖层后，重建只剩私有声明条目的分配。
    local_vars: std::sync::Arc<std::collections::BTreeMap<String, (String, OperandType, i32, bool, bool)>>,
}

impl LooseTables {
    pub fn from_tables(t: &FunctionTables) -> Self {
        let mut vars = std::collections::BTreeMap::new();
        for (k, v) in t.var_rows().iter() {
            vars.insert(
                k.clone(),
                (v.name.clone(), OperandType::from_name(&v.ty), v.dimension, v.char_data, v.konst),
            );
        }
        let mut funcs = std::collections::BTreeMap::new();
        for (k, (ty, cref)) in t.func_rows().iter() {
            funcs.insert(k.clone(), (OperandType::from_name(ty), *cref));
        }
        LooseTables {
            vars: std::sync::Arc::new(vars),
            funcs: std::sync::Arc::new(funcs),
            user_funcs: std::sync::Arc::new(std::collections::BTreeMap::new()),
            methods: std::sync::Arc::new(t.method_names().clone()),
            call_defaults: std::sync::Arc::new(std::collections::BTreeMap::new()),
            local_vars: std::sync::Arc::new(std::collections::BTreeMap::new()),
        }
    }

    fn norm(name: &str) -> String {
        name.to_uppercase()
    }

    /// `norm` 的零分配快路径：全 ASCII 且无小写时原串已等于其大写，返回 `None` 让调用方
    /// 直接用原 `name` 查表（绝大多数变量/内建函数名即此形态）；否则返回大写副本。
    #[inline]
    fn norm_key(name: &str) -> Option<String> {
        if name.is_ascii() && !name.bytes().any(|b| b.is_ascii_lowercase()) {
            None
        } else {
            Some(name.to_uppercase())
        }
    }

    /// 按归一化键查 `BTreeMap`：名字已是规范大写时直接借用查表，避免每次分配。
    #[inline]
    fn map_get<'a, V>(map: &'a std::collections::BTreeMap<String, V>, name: &str) -> Option<&'a V> {
        match Self::norm_key(name) {
            Some(k) => map.get(&k),
            None => map.get(name),
        }
    }

    /// 按归一化键判 `BTreeSet` 是否含该键。
    #[inline]
    fn set_contains(set: &std::collections::BTreeSet<String>, name: &str) -> bool {
        match Self::norm_key(name) {
            Some(k) => set.contains(&k),
            None => set.contains(name),
        }
    }

    /// 这个名字**本来是内建**（内建函数表或语句位方法表里有），但目标档没声明它。
    ///
    /// ## 为什么目前**不**在表达式层硬拒（2026-12-09 实测结论）
    ///
    /// Kotlin 侧的档位函数面（`EngineSurface`）把被裁名从内建表里摘掉，随后落到「未定义的
    /// 函数」——但那条路**不是硬失败**：`CorpusCompile.kt:1468-1480` 会给静态 `_CALL`
    /// 目标补 0 参空体桩、带实参的未知调用也照旧发射。实测证据（eratohoymaem，v24 档）：
    /// 语料里有 3 处 `EXISTFUNCTION(...)`（v24 不声明该内建），Kotlin **没有**在它们身上失败，
    /// 只在 `TRYCALLFORMF` / `UPDATECHECK` 三处**行首命令**上报解析失败。
    ///
    /// 所以 Rust 腿若在 `resolve_function` 里对被裁名返 `None`，就会比 Kotlin 多挡掉切片
    /// （实测 6 个 unit vs Kotlin 的 3 行），失败集合对不上。目前的做法：
    /// **行首命令面硬门控**（[`crate::stmt::StmtParser::parse_code_line`]），
    /// **函数面先不硬拒**（保持宽松档既有兜底，等 0 参空体桩那条腿补齐后再按档位收口）。
    /// 判据自 2026-12-10 起有两个消费点：桩腿接线（仍未做）与 `--engine-report` 的
    /// `unknownFunctions` 收点（`Resolver::profile_blocked` → `engine_report::note_gated_function`）。
    #[inline]
    fn blocked_by_profile(&self, name: &str) -> bool {
        let Some(profile) = crate::engine_profile::active() else {
            return false;
        };
        if profile.function_visible(name) {
            return false;
        }
        // 只挡「全量表认得出」的名字：真·未知名走既有兜底/报错路径，不在这里替它背锅。
        Self::map_get(&self.funcs, name).is_some() || Self::set_contains(&self.methods, name)
    }

    /// 追加**函数私有** `#DIM` / `#DIMS` / `#DIMF` 声明（宽松档原本只有内建变量表）。
    ///
    /// 只在语句层用：`#DIMS L_CALL` 这类私有串变量若不进表，`L_CALL '= "…"` 会被判
    /// 「不能把字符串赋给整数变量」、`TRYCALLSTR L_CALL` 会被判「参数不是字符串型」——
    /// 整族函数因此掉出判红面（d-8b-3 实测 4/9 探针函数被误判）。私有声明**覆盖**同名内建
    /// （原版作用域同样是「函数私有优先」）。`dim` 口径同 `VarInfo.dimension`：0=标量、1..3=维数。
    pub fn with_local_decls(&self, decls: &[(String, OperandType, i32)]) -> LooseTables {
        let full: Vec<(String, OperandType, i32, bool)> =
            decls.iter().map(|(n, t, d)| (n.clone(), *t, *d, false)).collect();
        self.with_decls(&full)
    }

    /// 同 [`Self::with_local_decls`]，但每条声明另带 **`char_data`**（`VarInfo.char_data`）。
    ///
    /// 只有**全局** `#DIM CHARADATA` 声明走这一支：私有声明带 CHARADATA 是装载期错误
    /// （C# `UserDefinedVariableData.cs:231-233`「CHARADATA 不能用于函数内的变量声明」）。
    /// 该标志决定收几个冒号下标 —— CHARADATA 变量在显式维之外多一维 chara 下标
    /// （C# `:437` 的 `Dimension` 只数显式维、`:442-445` 限制 `Dimension > 2`），
    /// 见 [`Self::build_variable_term`] 的 `info.char_data` 分支。
    pub fn with_var_decls(&self, decls: &[(String, OperandType, i32, bool)]) -> LooseTables {
        self.with_decls(decls)
    }

    pub fn with_decls(&self, decls: &[(String, OperandType, i32, bool)]) -> LooseTables {
        let mut t = LooseTables {
            vars: std::sync::Arc::clone(&self.vars),
            funcs: std::sync::Arc::clone(&self.funcs),
            user_funcs: std::sync::Arc::clone(&self.user_funcs),
            methods: std::sync::Arc::clone(&self.methods),
            call_defaults: std::sync::Arc::clone(&self.call_defaults),
            local_vars: std::sync::Arc::clone(&self.local_vars),
        };
        let vars = std::sync::Arc::make_mut(&mut t.vars);
        for (name, ty, dim, char_data) in decls {
            vars.insert(Self::norm(name), (name.clone(), *ty, *dim, *char_data, false));
        }
        t
    }

    /// 同 with_decls，但每条声明另带 **is_const**（`#DIM CONST`）。
    ///
    /// C# 的 CONST 修饰词落在 UserDefinedVariableData.IsConst（ErbLoader.cs 的 #DIM 分支），
    /// 引用点 VarRef.is_const 由它决定；字面量折叠另走 DeclTypes::konst。
    pub fn with_decls_konst(&self, decls: &[(String, OperandType, i32, bool, bool)]) -> LooseTables {
        let mut t = LooseTables {
            vars: std::sync::Arc::clone(&self.vars),
            funcs: std::sync::Arc::clone(&self.funcs),
            user_funcs: std::sync::Arc::clone(&self.user_funcs),
            methods: std::sync::Arc::clone(&self.methods),
            call_defaults: std::sync::Arc::clone(&self.call_defaults),
            local_vars: std::sync::Arc::clone(&self.local_vars),
        };
        let vars = std::sync::Arc::make_mut(&mut t.vars);
        for (name, ty, dim, char_data, konst) in decls {
            vars.insert(Self::norm(name), (name.clone(), *ty, *dim, *char_data, *konst));
        }
        t
    }

    /// 函数私有声明（带 is_const）：私有声明恒覆盖同名内建声明。
    ///
    /// 走 [`Self::local_vars`] 覆盖层，不克隆基表（见字段注释的实测读数）。
    pub fn with_local_decls_konst(&self, decls: &[(String, OperandType, i32, bool)]) -> LooseTables {
        let mut local = (*self.local_vars).clone();
        for (name, ty, dim, konst) in decls {
            local.insert(Self::norm(name), (name.clone(), *ty, *dim, false, *konst));
        }
        LooseTables {
            vars: std::sync::Arc::clone(&self.vars),
            funcs: std::sync::Arc::clone(&self.funcs),
            user_funcs: std::sync::Arc::clone(&self.user_funcs),
            methods: std::sync::Arc::clone(&self.methods),
            call_defaults: std::sync::Arc::clone(&self.call_defaults),
            local_vars: std::sync::Arc::new(local),
        }
    }

    /// 注入**调用点缺省实参补位表**（`callDefaults`）：名字大写 → 与形参等长的默认值位。
    ///
    /// 值必须已折成可注入字面量（`IntLiteral` / `StrLiteral`），折不开的位填 `None`。
    /// 折叠在装载期做（family.rs 的 `prescan_defaults` 复用 `default_of_param` 与
    /// `injectable_default` 的同一套判据），解析期只负责「补位」这一件事。
    pub fn with_call_defaults(
        &self,
        defaults: &std::collections::BTreeMap<String, Vec<Option<Expr>>>,
    ) -> LooseTables {
        let mut t = LooseTables {
            vars: std::sync::Arc::clone(&self.vars),
            funcs: std::sync::Arc::clone(&self.funcs),
            user_funcs: std::sync::Arc::clone(&self.user_funcs),
            methods: std::sync::Arc::clone(&self.methods),
            call_defaults: std::sync::Arc::clone(&self.call_defaults),
            local_vars: std::sync::Arc::clone(&self.local_vars),
        };
        let mut m = (*t.call_defaults).clone();
        for (k, v) in defaults {
            m.insert(Self::norm(k), v.clone());
        }
        t.call_defaults = std::sync::Arc::new(m);
        t
    }
    /// 追加**语料级**符号（ERH 全局 `#DIM/#DIMS/#DIMF` + 用户 `#FUNCTION[S/F]` 返回类型）。
    ///
    /// 只在**原本查不到**的名字上生效：内建变量表与函数私有 `#DIM`（[`Self::with_local_decls`]）
    /// 恒优先，故本方法不会改写既有语句通道的解析结果，只补宽松档的空位。
    /// 用途 = FORM 子词的类型定向（`{}` 要数值型、`%…%` 要 STR），见 `crate::form_brace`。
    pub fn with_global_symbols(
        &self,
        vars: &[(String, OperandType, i32, bool, bool)],
        funcs: &[(String, OperandType, bool)],
    ) -> LooseTables {
        let mut t = LooseTables {
            vars: std::sync::Arc::clone(&self.vars),
            funcs: std::sync::Arc::clone(&self.funcs),
            user_funcs: std::sync::Arc::clone(&self.user_funcs),
            methods: std::sync::Arc::clone(&self.methods),
            call_defaults: std::sync::Arc::clone(&self.call_defaults),
            local_vars: std::sync::Arc::clone(&self.local_vars),
        };
        let tvars = std::sync::Arc::make_mut(&mut t.vars);
        for (name, ty, dim, chara, konst) in vars {
            tvars
                .entry(Self::norm(name))
                .or_insert((name.clone(), *ty, *dim, *chara, *konst));
        }
        let tfuncs = std::sync::Arc::make_mut(&mut t.funcs);
        for (name, ty, can_float) in funcs {
            tfuncs.entry(Self::norm(name)).or_insert((*ty, *can_float));
        }
        t
    }

    /// 追加用户 `#FUNCTION` / `#FUNCTIONS` / `#FUNCTIONF` 声明的返回型（宽松档原本只有内建表）。
    ///
    /// 原版的方法返回型来自装载期标签声明（4.981 fork `LogicalLineParser.cs:173-180`：
    /// `#FUNCTION` → EraType.Integer、`#FUNCTIONS` → EraType.String、`#FUNCTIONF` →
    /// EraType.Float），Kotlin 预扫描把同一张表收在 `CorpusScan.kt:178-183` 的 `funcTypes`。
    /// 宽松档缺这张表时 `resolve_function` 把**所有**未知函数折成 INT，于是
    /// `CALL F(@"%USER_STR(...)%")` 被判「% % 内的表达式不是字符串型」、
    /// `USER_STR(A) + "…"` 被判「数值型 + 字符串型」——整族 CALL 掉出判红面。
    /// 同批收 2,096 条 `#FUNCTIONS`（语料实测），是 CALL 实参类型判定的唯一来源。
    pub fn with_user_funcs(&self, decls: &[(String, OperandType)]) -> LooseTables {
        let mut t = LooseTables {
            vars: std::sync::Arc::clone(&self.vars),
            funcs: std::sync::Arc::clone(&self.funcs),
            user_funcs: std::sync::Arc::clone(&self.user_funcs),
            methods: std::sync::Arc::clone(&self.methods),
            call_defaults: std::sync::Arc::clone(&self.call_defaults),
            local_vars: std::sync::Arc::clone(&self.local_vars),
        };
        let uf = std::sync::Arc::make_mut(&mut t.user_funcs);
        for (name, ty) in decls {
            uf.entry(Self::norm(name)).or_insert(*ty);
        }
        t
    }

    /// 内建变量名 → 元信息（`BuiltinSymbols.variable` 的等价：按大写键查）。
    fn builtin_var(&self, name: &str) -> Option<VarInfo> {
        // VarInfo 的 name 是 &'static str，宽松档只需要「元信息」，名字由调用方保留原文；
        // 这里返回 dimension/type 等，name 用泄露字符串缓存（表是进程级只读，量级 ~1000）。
        // 查表序：函数私有覆盖层 → 内建基表（私有声明覆盖同名内建，与原版作用域一致）。
        Self::map_get(&self.local_vars, name)
            .or_else(|| Self::map_get(&self.vars, name))
            .map(|(canon, ty, dim, ch, k)| VarInfo {
                name: canon.clone(),
                ty: *ty,
                dimension: *dim,
                char_data: *ch,
                konst: *k,
            })
    }

    fn builtin_func(&self, name: &str) -> Option<OperandType> {
        Self::map_get(&self.funcs, name).map(|(ty, _)| *ty)
    }

    // 注：只服务 `can_be_referenced_bare` 的「内建方法必须带括号」判据。
    fn func_present(&self, name: &str) -> bool {
        Self::map_get(&self.funcs, name).is_some()
    }

    fn func_can_return_float(&self, name: &str) -> bool {
        Self::map_get(&self.funcs, name).map(|(_, c)| *c).unwrap_or(false)
    }
}

/// 诊断开关：「裸零参用户函数引用」优先序（关掉 = 接入前行为）。
///
/// 默认开。A/B 对拍用：`ERATW_NO_DECL_FUNC_BARE=1` 时退回「未知名一律按 1 维 INT 变量」
/// 的老口径，用来隔离本跳对族级读数的贡献（软差异/缺口各自掉多少）。
fn decl_func_bare_enabled() -> bool {
    static FLAG: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *FLAG.get_or_init(|| std::env::var_os("ERATW_NO_DECL_FUNC_BARE").is_none())
}

/// 诊断开关：**严格符号口径**（默认关）——未知名不再兜底，按 Kotlin `Parser.kt:484-544`
/// 的顺序（变量未知返 null → 零参函数未知返 null → 报错）。
///
/// 只用于量「宽松兜底是承重墙还是真兜底」：打开后 `resolve_variable` / `resolve_function`
/// 对未登记名字返 None，凡是靠兜底才建得起来的语句都会掉进缺口。`ERATW_STRICT_UNKNOWN_SYMBOLS=1`。
fn strict_unknown_symbols() -> bool {
    static FLAG: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *FLAG.get_or_init(|| std::env::var_os("ERATW_STRICT_UNKNOWN_SYMBOLS").is_some())
}
/// `padOmittedArgs`（`ErbProgramCompiler.kt:2123-2140`）的实参表版：把实参补到**最后一个可注入
/// 默认值形参位**，省略位填默认值、超出部分留 `None`（运行期 `present=false` 语义）。
/// 无默认值表 / 没有可注入默认值 / 表已齐（长度够且无空位）→ 原样返回。
///
/// 与 Kotlin 逐字对齐的两处细节：
/// 1. 空位判据是「长度已够 **且** 没有任何 `null`」（`:2133`），只按长度判会漏掉中间省略位
///    （`F(, x)` 长度已齐但仍要补第 0 位）；
/// 2. 浮点默认值在表里已是 `None`（装载期就折成不可注入），这里不再判 —— 与 `:2128` 同效。
fn pad_call_args(defaults: &[Option<Expr>], given: Vec<Option<Expr>>) -> Vec<Option<Expr>> {
    let mut last_default = -1i64;
    for (i, d) in defaults.iter().enumerate() {
        if d.is_some() {
            last_default = i as i64;
        }
    }
    if last_default < 0 {
        return given;
    }
    let size = std::cmp::max(given.len(), last_default as usize + 1);
    if size == given.len() && given.iter().all(|g| g.is_some()) {
        return given;
    }
    let mut out = Vec::with_capacity(size);
    for i in 0..size {
        let g = given.get(i).cloned().unwrap_or(None);
        out.push(g.or_else(|| defaults.get(i).cloned().unwrap_or(None)));
    }
    out
}
/// 短路二元算子（`&&`/`||`/`!&`/`!|`）：右侧可能一次不执行（`OperatorMethodManager.cs:383-409` /
/// `:439-446` / `:457-464`；`ErbProgramCompiler.kt:2264` 只对这些算子走惰性补位）。
fn is_short_circuit(op: OperatorCode) -> bool {
    matches!(
        op,
        OperatorCode::And | OperatorCode::Or | OperatorCode::Nand | OperatorCode::Nor
    )
}

/// `padRuntimeCalls`（`ErbProgramCompiler.kt:2307-2414`）：**惰性求值位**上的缺省实参补位。
///
/// Kotlin 的补位不是全局的，而是一遍**位置敏感**的 AST 走查：只有惰性位（三目分支
/// `:2227-2228`、短路右位 `:2264`、`\@?#\@` 两分支 `:2441-2442`、保持节点的用户方法
/// `FuncCall` `:2655/:2687`）作为根进入本函数；进入后对**子树里遇到的每个** `FuncCall`
/// 先递归实参（`:2311-2317`）再 `padOmittedArgs`（`:2336`）。普通实参位不经过这里，
/// 保持源码里写的省略形态（实测：`%TINKO%` 裸名 0 位不补，`Y(…)%TINKO(T)%` 里补到 4 位）。
///
/// 分类闸（`:2318-2331`）：只有被 `ExprCallTable.classify` 判成用户方法（METHOD_INT /
/// METHOD_STR / METHOD_UNKNOWN）的名字才补；Rust 侧 [`Resolver::call_defaults`] 的表里
/// 只装用户方法（装载期预扫 `#FUNCTION*`，非 FLOAT），故表命中即等价于该闸。
pub fn pad_runtime_calls(e: &Expr, r: &dyn Resolver) -> Expr {
    match e {
        Expr::FuncCall { name, args, ty, line, col } => {
            let new_args: Vec<Option<Expr>> = args
                .iter()
                .map(|a| a.as_ref().map(|x| pad_runtime_calls(x, r)))
                .collect();
            let padded = match r.call_defaults(name) {
                Some(d) => pad_call_args(d.as_slice(), new_args),
                None => new_args,
            };
            Expr::FuncCall { name: name.clone(), args: padded, ty: *ty, line: *line, col: *col }
        }
        Expr::Binary { op, left, right, ty, line, col } => Expr::Binary {
            op: *op,
            left: Box::new(pad_runtime_calls(left, r)),
            right: Box::new(pad_runtime_calls(right, r)),
            ty: *ty,
            line: *line,
            col: *col,
        },
        Expr::Ternary { cond, if_true, if_false, ty, line, col } => Expr::Ternary {
            cond: Box::new(pad_runtime_calls(cond, r)),
            if_true: Box::new(pad_runtime_calls(if_true, r)),
            if_false: Box::new(pad_runtime_calls(if_false, r)),
            ty: *ty,
            line: *line,
            col: *col,
        },
        Expr::Unary { op, operand, line, col } => Expr::Unary {
            op: *op,
            operand: Box::new(pad_runtime_calls(operand, r)),
            line: *line,
            col: *col,
        },
        Expr::UnaryAfter { op, operand } => Expr::UnaryAfter {
            op: *op,
            operand: Box::new(pad_runtime_calls(operand, r)),
        },
        Expr::KeywordIndexArg { expr, var_name, dim } => Expr::KeywordIndexArg {
            expr: Box::new(pad_runtime_calls(expr, r)),
            var_name: var_name.clone(),
            dim: *dim,
        },
        Expr::VarRef { name, indices, is_no_arg, ty, is_const, sub_key } => Expr::VarRef {
            name: name.clone(),
            indices: indices.iter().map(|i| pad_runtime_calls(i, r)).collect(),
            is_no_arg: *is_no_arg,
            ty: *ty,
            is_const: *is_const,
            sub_key: sub_key.clone(),
        },
        Expr::Form { parts, line, col } => Expr::Form {
            parts: parts
                .iter()
                .map(|p| match p {
                    FormPart::Text(s) => FormPart::Text(s.clone()),
                    FormPart::Embedded { expr, conv } => FormPart::Embedded {
                        expr: Box::new(pad_runtime_calls(expr, r)),
                        conv: match conv {
                            FormConv::Curly { width, align_left } => FormConv::Curly {
                                width: width.as_ref().map(|w| Box::new(pad_runtime_calls(w, r))),
                                align_left: *align_left,
                            },
                            FormConv::Percent { width, align_left } => FormConv::Percent {
                                width: width.as_ref().map(|w| Box::new(pad_runtime_calls(w, r))),
                                align_left: *align_left,
                            },
                            FormConv::YenAt { if_true, if_false } => FormConv::YenAt {
                                if_true: Box::new(pad_runtime_calls(if_true, r)),
                                if_false: Box::new(pad_runtime_calls(if_false, r)),
                            },
                        },
                    },
                })
                .collect(),
            line: *line,
            col: *col,
        },
        other => other.clone(),
    }
}

impl Resolver for LooseTables {
    fn resolve_variable(&self, name: &str, _sub_key: Option<&str>) -> Option<VarInfo> {
        if let Some(v) = self.builtin_var(name) {
            return Some(v);
        }
        // 严格档（诊断）：未登记的名字按 Kotlin `Parser.kt:484-490` 返 None，交给零参函数腿/报错。
        if strict_unknown_symbols() {
            return None;
        }
        // 未知变量折 1 维 INT（方案 2）。
        Some(VarInfo {
            name: name.to_string(),
            ty: OperandType::Int,
            dimension: 1,
            char_data: false,
            konst: false,
        })
    }

    fn is_known_function(&self, name: &str) -> bool {
        Self::map_get(&self.user_funcs, name).is_some() || self.builtin_func(name).is_some()
    }

    fn profile_blocked(&self, name: &str) -> bool {
        self.blocked_by_profile(name)
    }

    fn resolve_function(&self, name: &str) -> Option<OperandType> {
        // 用户 `#FUNCTION[S|F]` 声明的返回型优先于「未知 → INT」兜底（Kotlin `CorpusScan.kt:445`：
        // `scan.funcTypes[name] ?: scan.global.resolveFunction(name)`，顺序正好相反 —— 内建符号表
        // 只在 funcTypes 缺席时兜底）。
        let user = Self::map_get(&self.user_funcs, name).copied();
        let known = user.or_else(|| self.builtin_func(name));
        if known.is_none() && strict_unknown_symbols() {
            // 严格档（诊断）：未登记名字返 None（Kotlin `Parser.kt:515-544` 随后报「未定义的标识符」）。
            return None;
        }
        Some(known.unwrap_or(OperandType::Int))
    }

    fn can_return_float(&self, name: &str) -> bool {
        // `FunctionMethodTerm.GetEraType()`（spec: FunctionMethodTerm.cs:44-56）只问方法自己的
        // `CanReturnFloat` 位，与「是不是内建」无关：宽松档此前多写的 `!func_present(name)` 会让
        // POWER/ROUND 这两个**内建**方法永不晋升，`POWER(2,0.5)` 被钉成 INT，`CASE … TO` 判型
        // 也随之走偏。用户 `#FUNCTION` 同名遮蔽不在这里表达 —— 宽松档不预扫声明
        // （生产档 SymbolTable 用 `funcs` 表挡，见 ParseSupport.kt 的 `canReturnFloat`）。
        if matches!(Self::map_get(&self.user_funcs, name), Some(OperandType::Float)) {
            return true;
        }
        self.func_can_return_float(name)
    }

    fn declared_func_type(&self, name: &str) -> Option<OperandType> {
        // 只认 `with_user_funcs` 灌进来的用户 `#FUNCTION*` 声明（= Kotlin `CorpusScan.funcTypes`，
        // `CorpusScan.kt:169-186`）。**不**回落内建方法表：内建方法的裸引用由
        // `can_be_referenced_bare` 判（`IdentifierDictionary.cs:538-547` 的 refmethodDic 语义），
        // 与「用户函数声明」是两条通道，混在一起会让 `RAND` 之类内建在该报错处被当成合法零参引用。
        Self::map_get(&self.user_funcs, name).copied()
    }

    fn is_declared_var(&self, name: &str) -> bool {
        Self::map_get(&self.local_vars, name).is_some() || Self::map_get(&self.vars, name).is_some()
    }

    fn fold_keyword(&self, var_name: &str, pos: i32, keyword: &str) -> Option<i64> {
        keyword_tables().and_then(|t| t.fold(var_name, pos, keyword))
    }

    fn can_be_referenced_bare(&self, name: &str) -> bool {
        self.func_present(name) || !Self::set_contains(&self.methods, name)
    }

    fn call_defaults(&self, name: &str) -> Option<&Vec<Option<Expr>>> {
        Self::map_get(&self.call_defaults, name)
    }
}

// ---------------------------------------------------------------------------
// 解析器
// ---------------------------------------------------------------------------

pub const TERM_EOL: i32 = 1;
pub const TERM_COMMA: i32 = 2;
pub const TERM_RPAREN: i32 = 4;
/// 中括号终止位（`TermEndWith.RightBracket = 8`，`Token.kt:76`）。
pub const TERM_RBRACKET: i32 = 8;
pub const TERM_ASSIGNMENT: i32 = 16;
pub const TERM_KEYWORD_PX: i32 = 32;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum ArgsEnd {
    Eol,
    RightParenthesis,
    /// `ArgsEndWith.RightBracket`（`Enums.kt` / `Token.kt:97`）：`CALL X[a](b)` 的下标位。
    RightBracket,
}

enum Item {
    Term(Expr),
    Op(OperatorCode),
}

struct TermStack<'a> {
    /// 惰性位缺省实参补位要用（[pad_runtime_calls]）：三目分支 / 短路右位在**归约时**
    /// 才知道自己是惰性位，而补位表挂解析器的 [Resolver] 上。
    resolver: &'a dyn Resolver,
    /// 最近一次 `add_*` / `reduce_all` 调用时的游标位置（Kotlin `parseErr(cur.line, cur.col)`）。
    pos: (i32, i32),
    state: u8,
    has_before: bool,
    has_after: bool,
    wait_after: bool,
    stack: Vec<Item>,
}

impl<'a> TermStack<'a> {
    fn new(resolver: &'a dyn Resolver) -> Self {
        TermStack {
            resolver,
            pos: (-1, -1),
            state: 0,
            has_before: false,
            has_after: false,
            wait_after: false,
            stack: Vec::new(),
        }
    }

    fn last_priority(&self) -> i32 {
        if self.stack.len() < 3 {
            return -1;
        }
        match self.stack.get(self.stack.len() - 2) {
            Some(Item::Op(op)) => op_priority(*op),
            _ => -1,
        }
    }

    fn bad(&self, message: impl Into<String>) -> ExprError {
        ExprError::parse(self.pos.0, self.pos.1, message)
    }

    fn pop_term(&mut self) -> Result<Expr, ExprError> {
        match self.stack.pop() {
            Some(Item::Term(e)) => Ok(e),
            _ => Err(self.bad("无法识别的语法")),
        }
    }

    fn pop_op(&mut self) -> Result<OperatorCode, ExprError> {
        match self.stack.pop() {
            Some(Item::Op(o)) => Ok(o),
            _ => Err(self.bad("无法识别的语法")),
        }
    }

    fn reduce_unary(&mut self) -> Result<(), ExprError> {
        let o = self.pop_term()?;
        let op = self.pop_op()?;
        let e = reduce_unary_term(op, o)?;
        self.stack.push(Item::Term(e));
        Ok(())
    }

    fn reduce_unary_after(&mut self) -> Result<(), ExprError> {
        let op = self.pop_op()?;
        let o = self.pop_term()?;
        let e = reduce_unary_after_term(op, o)?;
        self.stack.push(Item::Term(e));
        Ok(())
    }

    fn reduce_last_three(&mut self) -> Result<(), ExprError> {
        let right = self.pop_term()?;
        let op = self.pop_op()?;
        let left = self.pop_term()?;
        if op_is_ternary(op) {
            if self.stack.len() <= 1 {
                return Err(self.bad("表达式不足"));
            }
            self.stack.pop(); // 丢弃 '#'
            let cond = self.pop_term()?;
            // 两分支是短路位：不降级，但缺省实参补位要落到节点上（`padRuntimeCalls`，
            // `ErbProgramCompiler.kt:2227-2228`）。
            let left = pad_runtime_calls(&left, self.resolver);
            let right = pad_runtime_calls(&right, self.resolver);
            let e = reduce_ternary_term(cond, left, right)?;
            self.stack.push(Item::Term(e));
        } else {
            // `&&`/`||`/`!&`/`!|` 右侧同样是短路位（`:2264`）。
            let right = if is_short_circuit(op) {
                pad_runtime_calls(&right, self.resolver)
            } else {
                right
            };
            let e = reduce_binary_term(op, left, right)?;
            self.stack.push(Item::Term(e));
        }
        Ok(())
    }

    fn add_op(&mut self, op: OperatorCode) -> Result<(), ExprError> {
        if self.state == 2 || self.state == 3 {
            return Err(self.bad("无法识别的语法"));
        }
        if self.state == 0 {
            if !op_is_unary(op) {
                return Err(self.bad("无法识别的语法"));
            }
            self.stack.push(Item::Op(op));
            self.state = if matches!(op, OperatorCode::Plus | OperatorCode::Minus | OperatorCode::BitNot)
            {
                2
            } else {
                3
            };
            return Ok(());
        }
        if op_is_unary_after(op) {
            if self.has_after {
                return Err(self.bad("连续出现多个后置一元运算符"));
            }
            if self.has_before {
                return Err(self.bad("不能同时使用前置与后置 ++/--"));
            }
            self.stack.push(Item::Op(op));
            self.reduce_unary_after()?;
            if self.wait_after {
                self.reduce_unary()?;
            }
            self.has_before = false;
            self.has_after = true;
            self.wait_after = false;
        } else {
            if !op_is_binary(op) && !op_is_ternary(op) {
                return Err(self.bad("无法识别的语法"));
            }
            if self.wait_after {
                self.reduce_unary()?;
            }
            let priority = op_priority(op);
            while self.last_priority() >= priority {
                self.reduce_last_three()?;
            }
            self.stack.push(Item::Op(op));
            self.state = 0;
            self.wait_after = false;
            self.has_before = false;
            self.has_after = false;
        }
        Ok(())
    }

    fn add_term(&mut self, e: Expr) -> Result<(), ExprError> {
        self.stack.push(Item::Term(e));
        if self.state == 1 {
            return Err(self.bad("无法识别的语法"));
        }
        if self.state == 2 {
            self.wait_after = true;
        }
        if self.state == 3 {
            self.reduce_unary()?;
            self.has_before = true;
        }
        self.state = 1;
        Ok(())
    }

    fn reduce_all(&mut self) -> Result<Option<Expr>, ExprError> {
        if self.stack.is_empty() {
            return Ok(None);
        }
        if self.state != 1 {
            return Err(self.bad("无法识别的语法"));
        }
        if self.wait_after {
            self.reduce_unary()?;
        }
        self.wait_after = false;
        self.has_before = false;
        self.has_after = false;
        while self.stack.len() > 1 {
            self.reduce_last_three()?;
        }
        match self.stack.pop() {
            Some(Item::Term(e)) => Ok(Some(e)),
            _ => Err(self.bad("无法识别的语法")),
        }
    }
}

/// `CaseExpression.CaseType`（`CaseExpressionType.cs:5-9`）：`NORMAL` / `TO` / `IS`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub enum CaseKind {
    Normal,
    To,
    Is,
}

/// 单个 CASE 分支（`CaseExpression.cs:5-78`）：`IS` 带运算符、`TO` 带两端、`NORMAL` 只带左端。
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct CaseExpr {
    pub kind: CaseKind,
    pub op: Option<OperatorCode>,
    pub left: Option<Expr>,
    pub right: Option<Expr>,
}

pub struct ExprParser<'a> {
    toks: Vec<ETok>,
    pos: usize,
    resolver: &'a dyn Resolver,
    /// `ParserConfig.systemNoTarget` / `compatiRAND`（宽松档两者皆 false）。
    system_no_target: bool,
    compati_rand: bool,
}

impl<'a> ExprParser<'a> {
    pub fn new(tokens: &[Token], resolver: &'a dyn Resolver) -> Self {
        ExprParser {
            toks: to_expr_tokens(tokens),
            pos: 0,
            resolver,
            system_no_target: false,
            compati_rand: false,
        }
    }

    /// 游标定位（Kotlin `ExprParser(tokens, …, pos = n)` 的等价入口）。CALL 族从名字后的
    /// 第 2 个 token 起解析（`ArgBuilders.kt:921` 的 `pos = 1` 跳过终结符）。
    pub fn seek(&mut self, pos: usize) {
        self.pos = pos.min(self.toks.len() - 1);
    }

    /// 当前游标（`ETok` 下标；`to_expr_tokens` 是 1:1 映射 + 末尾 `Eol`，
    /// 故该值可直接与 `tokens.len()`（词法 token 数）比较 —— `pos == tokens.len()` 即已到行尾）。
    pub fn position(&self) -> usize {
        self.pos
    }

    fn cur(&self) -> &ETok {
        &self.toks[self.pos.min(self.toks.len() - 1)]
    }

    fn peek(&self, off: usize) -> &ETok {
        &self.toks[(self.pos + off).min(self.toks.len() - 1)]
    }

    fn cur_pos(&self) -> (i32, i32) {
        match self.cur() {
            ETok::Int(_, l, c)
            | ETok::Float(_, l, c)
            | ETok::Str(_, l, c)
            | ETok::Form(_, l, c)
            | ETok::Ident(_, l, c)
            | ETok::Op(_, l, c)
            | ETok::Sym(_, l, c) => (*l, *c),
            ETok::Eol => (-1, -1),
        }
    }

    fn shift_next(&mut self) {
        if !matches!(self.cur(), ETok::Eol) {
            self.pos += 1;
        }
    }

    fn err(&self, msg: impl Into<String>) -> ExprError {
        let (l, c) = self.cur_pos();
        ExprError::parse(l, c, msg)
    }

    /// 终止归约（`Parser.end(stack, num)`）：报错位置取**当前终止符**（Kotlin `parseErr` 用的
    /// `cur`），而不是最近入栈项的位置 —— 两条腿的 `E <行> <列>` 只靠这一点对齐。
    /// `EoL` 的 `cur_pos()` 是 `(-1,-1)`，正是 Kotlin `ExprToken.EOL` 的缺省行列。
    fn end_at(&self, stack: TermStack, ternary: i32) -> Result<Option<Expr>, ExprError> {
        end(stack, ternary, self.cur_pos())
    }

    /// `reduceArguments`（`Parser.kt:262-318` 的非 define 分支）。
    ///
    /// 只回列表、不回游标 —— CALL 族要游标，走 [`Self::reduce_arguments_cursor`]。
    pub fn reduce_arguments(&mut self, end_with: ArgsEnd) -> Result<Vec<Option<Expr>>, ExprError> {
        self.reduce_arguments_cursor(end_with).map(|(list, _)| list)
    }

    /// 游标版 `ReduceArguments`（`ArgBuilders.kt:1085-1130` 的私有 `reduceArgs`，返回 `(列表, 新位置)`）。
    ///
    /// **终止位表取 `ArgBuilders.kt:1093-1097`，不取 `Parser.kt:262-270`**：后者把
    /// `ArgsEndWith.RightBracket` 映射成 `TermEndWith.EoL`（1），而 `reduceTerm` 里 `]` 只在
    /// `TermEndWith.RightBracket` 位上放行（`Parser.kt:426`）⇒ 用 Parser 的表 `]` 永远吃不到。
    /// CALL 族走的是 ArgBuilders 这份游标实现（`RightBracket_Comma = 10`），本函数跟它对齐。
    pub fn reduce_arguments_cursor(
        &mut self,
        end_with: ArgsEnd,
    ) -> Result<(Vec<Option<Expr>>, usize), ExprError> {
        let term_end_with = match end_with {
            ArgsEnd::Eol => TERM_COMMA,
            ArgsEnd::RightParenthesis => TERM_RPAREN | TERM_COMMA,
            ArgsEnd::RightBracket => TERM_RBRACKET | TERM_COMMA,
        };
        let mut terms: Vec<Option<Expr>> = Vec::new();
        loop {
            match self.cur().clone() {
                ETok::Eol => {
                    if end_with == ArgsEnd::RightBracket {
                        return Err(self.err("未闭合的中括号"));
                    }
                    if end_with == ArgsEnd::RightParenthesis {
                        return Err(self.err("未闭合的小括号"));
                    }
                    return Ok((terms, self.pos));
                }
                ETok::Sym(')', _, _) => {
                    if end_with == ArgsEnd::RightParenthesis {
                        self.shift_next();
                        return Ok((terms, self.pos));
                    }
                    return Err(self.err("不该出现的小括号"));
                }
                ETok::Sym(']', _, _) => {
                    if end_with == ArgsEnd::RightBracket {
                        self.shift_next();
                        return Ok((terms, self.pos));
                    }
                    return Err(self.err("不该出现的中括号"));
                }
                _ => {
                    terms.push(self.reduce_term(false, term_end_with, false, None)?);
                    if matches!(self.cur(), ETok::Sym(',', _, _)) {
                        self.shift_next();
                    }
                }
            }
        }
    }

    pub fn reduce_expression_term(&mut self) -> Result<Option<Expr>, ExprError> {
        self.reduce_term(false, TERM_EOL, false, None)
    }

    /// `reduceIntegerTerm`（`Parser.kt:233-238`）：归约后要求结果类型为 INT。
    pub fn reduce_integer_term(&mut self, end_with: i32) -> Result<Expr, ExprError> {
        let e = match self.reduce_term(false, end_with, false, None)? {
            Some(e) => e,
            None => return Err(self.err("无法解释为表达式")),
        };
        if e.operand_type() != OperandType::Int {
            return Err(self.err("表达式结果不是数值"));
        }
        Ok(e)
    }

    /// 游标是否已到行尾（`cur.kind == ExprTokenKind.EOL` 的等价判定）。
    pub fn at_eol(&self) -> bool {
        matches!(self.cur(), ETok::Eol)
    }

    /// `ShiftNext`：未到行尾时前进一格（FORM 串的 `{…}` 内要逐位消费）。
    pub fn bump(&mut self) {
        self.shift_next();
    }

    /// `ReduceCaseExpressions`（`ExpressionParser.cs:331-338` / `ArgBuilders.kt:1707-1720`）：
    /// 顶层按逗号切分支，每支交给 [`Self::reduce_case_expression`]。
    pub fn reduce_case_expressions(&mut self) -> Result<Vec<CaseExpr>, ExprError> {
        let mut list: Vec<CaseExpr> = Vec::new();
        loop {
            if matches!(self.cur(), ETok::Eol) {
                break;
            }
            list.push(self.reduce_case_expression()?);
            if matches!(self.cur(), ETok::Sym(',', _, _)) {
                self.shift_next();
            } else if !matches!(self.cur(), ETok::Eol) {
                return Err(self.err("CASE 参数格式错误"));
            }
        }
        if list.is_empty() {
            return Err(self.err("CASE 参数格式错误"));
        }
        Ok(list)
    }

    /// `reduceCaseExpression`（`ExpressionParser.cs:340-400`）。
    fn reduce_case_expression(&mut self) -> Result<CaseExpr, ExprError> {
        if let ETok::Ident(code, _, _) = self.cur().clone() {
            if eq_ic(&code, "IS") {
                self.shift_next();
                let op = match self.cur().clone() {
                    ETok::Op(op, _, _) => op,
                    _ => return Err(self.err("'IS' 之后没有运算符")),
                };
                if !op_is_binary(op) {
                    return Err(self.err("'IS' 之后的运算符不是二元运算符"));
                }
                self.shift_next();
                // `IS` 右侧不吃 `TO`（`TO` 出现即「不合法的 TO」），与 Kotlin 的 splitTerm 默认同口径。
                let left = self.reduce_term(false, TERM_COMMA, false, None)?;
                let Some(left) = left else {
                    return Err(self.err("'IS' 之后没有表达式"));
                };
                return Ok(CaseExpr { kind: CaseKind::Is, op: Some(op), left: Some(left), right: None });
            }
        }
        let left = self.reduce_term(true, TERM_COMMA, false, None)?;
        let Some(left) = left else {
            return Err(self.err("CASE 参数不能省略"));
        };
        if let ETok::Ident(code, _, _) = self.cur().clone() {
            if eq_ic(&code, "TO") {
                self.shift_next();
                let right = self.reduce_term(true, TERM_COMMA, false, None)?;
                let Some(right) = right else {
                    return Err(self.err("'TO' 之后没有表达式"));
                };
                if let ETok::Ident(code2, _, _) = self.cur().clone() {
                    if eq_ic(&code2, "TO") {
                        return Err(self.err("TO 重复出现"));
                    }
                }
                if left.operand_type() != right.operand_type() {
                    return Err(self.err("TO 两端类型不匹配"));
                }
                return Ok(CaseExpr {
                    kind: CaseKind::To,
                    op: None,
                    left: Some(left),
                    right: Some(right),
                });
            }
        }
        Ok(CaseExpr { kind: CaseKind::Normal, op: None, left: Some(left), right: None })
    }

    /// `reduceTerm`（`Parser.kt:339-438`）。
    pub fn reduce_term(
        &mut self,
        allow_keyword_to: bool,
        end_with: i32,
        single_pass: bool,
        index_owner: Option<&VarInfo>,
    ) -> Result<Option<Expr>, ExprError> {
        let _ = index_owner;
        let resolver = self.resolver;
        let mut stack = TermStack::new(resolver);
        let mut num = 0i32;
        let mut last_op = OperatorCode::Null;
        loop {
            let t = self.cur().clone();
            match t {
                ETok::Eol => {
                    stack.pos = (-1, -1);
                    return self.end_at(stack, num);
                }
                ETok::Str(s, l, c) => {
                    stack.pos = self.cur_pos();
                    stack.add_term(Expr::StrLiteral(s, l, c))?
                }
                ETok::Int(v, l, c) => {
                    stack.pos = self.cur_pos();
                    stack.add_term(Expr::IntLiteral(v, l, c))?
                }
                ETok::Float(v, l, c) => {
                    stack.pos = self.cur_pos();
                    stack.add_term(Expr::FloatLiteral(v, l, c))?
                }
                // `ExprTokenKind.FORM_STRING`（`Parser.kt:355-357`）：直接由词法器的 `StrForm`
                // 构造 `FormStringTerm`，转换形态在 `form_string_term` 里递归展开。
                ETok::Form(f, l, c) => {
                    stack.pos = self.cur_pos();
                    let resolver = self.resolver;
                    let term = form_string_term(&f, resolver, l, c)?;
                    stack.add_term(term)?
                }
                ETok::Ident(code, _, _) => {
                    if eq_ic(&code, "TO") {
                        if allow_keyword_to {
                            return self.end_at(stack, num);
                        }
                        return Err(self.err("不合法的 TO"));
                    }
                    if eq_ic(&code, "IS") {
                        return Err(self.err("不合法的 IS"));
                    }
                    if (end_with & TERM_KEYWORD_PX) != 0
                        && eq_ic(&code, "px")
                        && matches!(self.peek(1), ETok::Sym(',', _, _) | ETok::Eol)
                    {
                        return self.end_at(stack, num);
                    }
                    let node = self.reduce_identifier(&code, single_pass, index_owner)?;
                    stack.pos = self.cur_pos();
                    stack.add_term(node)?;
                    if single_pass {
                        return self.end_at(stack, num);
                    }
                    // 与 Kotlin 一致：identifier 分支自己越过标识符/下标链后直接 continue，
                    // 不再走循环底部的 shiftNext（多跳一次会吞掉下一个运算符）。
                    continue;
                }
                ETok::Op(op, _, _) => {
                    if single_pass {
                        return Err(self.err("变量参数中不该出现运算符"));
                    }
                    if op == OperatorCode::Assignment {
                        if (end_with & TERM_ASSIGNMENT) != 0 {
                            return self.end_at(stack, num);
                        }
                        return Err(self.err("表达式中不允许 '='"));
                    }
                    if is_comparison(last_op) && is_comparison(op) {
                        // Kotlin 侧只记 warning（夹具不导出告警），此处同样不落判据。
                    }
                    stack.pos = self.cur_pos();
                    stack.add_op(op)?;
                    last_op = op;
                    match op {
                        OperatorCode::TernaryA => num += 1,
                        OperatorCode::TernaryB => {
                            if num > 0 {
                                num -= 1;
                            } else {
                                return Err(self.err("'#' 之前缺少 '?'"));
                            }
                        }
                        _ => {}
                    }
                }
                ETok::Sym('(', _, _) => {
                    self.shift_next();
                    let inner = self.reduce_term(false, TERM_RPAREN, false, None)?;
                    let inner = match inner {
                        Some(e) => e,
                        None => return Err(self.err("括号内缺少表达式")),
                    };
                    stack.pos = self.cur_pos();
                    stack.add_term(inner)?;
                    if !matches!(self.cur(), ETok::Sym(')', _, _)) {
                        return Err(self.err("未闭合的小括号"));
                    }
                    self.shift_next();
                    if single_pass {
                        return self.end_at(stack, num);
                    }
                    continue;
                }
                ETok::Sym(')', _, _) => {
                    if (end_with & TERM_RPAREN) != 0 {
                        return self.end_at(stack, num);
                    }
                    return Err(self.err("不该出现的符号 ')'"));
                }
                ETok::Sym(']', _, _) => {
                    if (end_with & TERM_RBRACKET) != 0 {
                        return self.end_at(stack, num);
                    }
                    return Err(self.err("不该出现的符号 ']'"));
                }
                ETok::Sym(',', _, _) => {
                    if (end_with & TERM_COMMA) != 0 {
                        return self.end_at(stack, num);
                    }
                    return Err(self.err("不该出现的符号 ','"));
                }
                _ => return Err(self.err("不该出现的符号")),
            }
            self.shift_next();
            if single_pass {
                return self.end_at(stack, num);
            }
        }
    }

    fn reduce_identifier(
        &mut self,
        id_str: &str,
        in_variable_arg: bool,
        // 本标识符处在变量 index_owner 的 `:` 下标位置时非空。宽松档没有关键字三态
        // 查询（`resolveIndexKeyword` 一律按「无表」放行），此处只保留形参以便 P2-2c 严格档接线。
        _index_owner: Option<&VarInfo>,
    ) -> Result<Expr, ExprError> {
        let ident = self.cur_pos();
        self.shift_next();
        match self.cur().clone() {
            ETok::Sym('.', _, _) => return Err(self.err("成员访问 '.' 未实现")),
            ETok::Sym('(', _, _) => {
                self.shift_next();
                let args = self.reduce_arguments(ArgsEnd::RightParenthesis)?;
                return self.function_call(id_str, args, ident.0, ident.1);
            }
            ETok::Sym('[', _, _) => return Err(self.err("不支持中括号形式的函数调用")),
            _ => {}
        }
        let mut sub_key: Option<String> = None;
        let mut at_pos = (-1, -1);
        if matches!(self.cur(), ETok::Sym('@', _, _)) {
            at_pos = self.cur_pos();
            self.shift_next();
            match self.cur().clone() {
                ETok::Ident(s, _, _) => {
                    sub_key = Some(s);
                    self.shift_next();
                }
                _ => return Err(self.err("'@' 后缺少标识符")),
            }
        }
        // 下标位关键字回落（C# ExpressionParser.cs:409-412 的 ConstantData.isDefined 分支）：
        // 未声明的标识符在下标位先折 StrLiteral，再由 build_variable_term 折常量 / 包
        // KeywordIndexArg。宽松档 resolve_variable 对未知名无条件兜底 1 维 INT，
        // 不在入口截住就永远走不到关键字分支。
        if in_variable_arg && !self.resolver.is_declared_var(id_str) {
            if sub_key.is_some() {
                return Err(ExprError::parse(at_pos.0, at_pos.1, "@符号的非法用法"));
            }
            return Ok(Expr::StrLiteral(id_str.to_string(), -1, -1));
        }
        // 裸零参用户函数引用（Kotlin `Parser.kt:514-524`：resolveVariable 未知 → resolveFunction
        // → `FuncCall(name, 空实参, 声明返回型)`）。宽松档 [LooseTables::resolve_variable] 对
        // **未知名无条件兜底 1 维 INT**，不在这里先问「登记过没有」，`#FUNCTIONS` 声明的裸引用
        // 会被编成 VarRef(Int)：`%F%` 判「% % 内的表达式不是字符串型」⇒ 整条 PRINTFORM* 丢弃；
        // `{F}` 位则发射成 VarRef 而非 `_CALL`（= 基线「函数调用 vs 变量」软差异同源）。
        //
        // 只在「变量表里没有 **且** 函数表里登记过」时改道：未知名仍按变量兜底（保持既有
        // 缺口口径不动），真变量（含与函数同名的 EQUIP:ARG:COSPLAY 一类）仍走变量腿。
        if in_variable_arg {
            // 下标位按键字回落处理（下方 :1428 起的早退分支），不吃零参函数腿。
        } else if sub_key.is_none()
            && decl_func_bare_enabled()
            && !self.resolver.is_declared_var(id_str)
        {
            if let Some(ty) = self.resolver.declared_func_type(id_str) {
                if !self.resolver.can_be_referenced_bare(id_str) {
                    return Err(self.err(format!("用变量的方式使用函数名\"{id_str}\"")));
                }
                return Ok(Expr::FuncCall { name: id_str.to_string(), args: Vec::new(), ty, line: ident.0, col: ident.1 });
            }
        }
        if let Some(info) = self.resolver.resolve_variable(id_str, sub_key.as_deref()) {
            if in_variable_arg {
                return self.build_variable_term(&info, None, None, None, sub_key);
            }
            return self.reduce_variable(&info, sub_key);
        }
        if sub_key.is_some() {
            return Err(ExprError::parse(at_pos.0, at_pos.1, "@符号的非法用法"));
        }
        // 宽松档 `resolveIndexKeyword` 三态一律按 null 处理 → 关键字串回落后统一 StrLiteral。
        if in_variable_arg {
            return Ok(Expr::StrLiteral(id_str.to_string(), -1, -1));
        }
        if let Some(ty) = self.resolver.resolve_function(id_str) {
            if !self.resolver.can_be_referenced_bare(id_str) {
                return Err(self.err(format!("用变量的方式使用函数名\"{id_str}\"")));
            }
            // 裸名调用 = 0 实参调用，**不在这里补位**：Kotlin 的补位是位置敏感的
            // （只在惰性求值位做，见 [pad_runtime_calls]），普通实参位一律保持源码形态。
            // 零参裸引用同样是 FuncCall ⇒ 与 [Self::function_call] 同一报告收点。
            if self.resolver.profile_blocked(id_str) {
                crate::engine_report::note_gated_function(id_str, ident.0);
            }
            return Ok(Expr::FuncCall { name: id_str.to_string(), args: Vec::new(), ty, line: ident.0, col: ident.1 });
        }
        Err(self.err(format!("未定义的标识符 '{id_str}'")))
    }

    fn function_call(
        &mut self,
        name: &str,
        args: Vec<Option<Expr>>,
        line: i32,
        col: i32,
    ) -> Result<Expr, ExprError> {
        let ty = match self.resolver.resolve_function(name) {
            Some(t) => t,
            None => {
                if self.resolver.resolve_variable(name, None).is_some() {
                    return Err(ExprError::parse(
                        line,
                        col,
                        format!("用函数的方式使用变量名\"{name}\""),
                    ));
                }
                return Err(ExprError::parse(line, col, format!("未定义的标识符 '{name}'")));
            }
        };
        // `--engine-report` 的 unknownFunctions 收点：目标档裁掉的内建名（纯副作用，
        // 不改类型判定、不新增文案；关闭态零开销）。
        if self.resolver.profile_blocked(name) {
            crate::engine_report::note_gated_function(name, line);
        }
        let ty = if ty == OperandType::Int
            && self.resolver.can_return_float(name)
            && args.iter().any(|a| a.as_ref().map(|e| e.operand_type()) == Some(OperandType::Float))
        {
            OperandType::Float
        } else {
            ty
        };
        Ok(Expr::FuncCall { name: name.to_string(), args, ty, line, col })
    }

    fn reduce_variable(&mut self, info: &VarInfo, sub_key: Option<String>) -> Result<Expr, ExprError> {
        let mut p1: Option<Expr> = None;
        let mut p2: Option<Expr> = None;
        let mut p3: Option<Expr> = None;
        let mut num = 0;
        while matches!(self.cur(), ETok::Sym(':', _, _)) {
            if num >= 3 {
                return Err(self.err(format!("变量 {} 的下标过多", info.name)));
            }
            self.shift_next();
            let e = self.reduce_variable_argument(info)?;
            match num {
                0 => p1 = Some(e),
                1 => p2 = Some(e),
                _ => p3 = Some(e),
            }
            num += 1;
        }
        self.build_variable_term(info, p1, p2, p3, sub_key)
    }

    fn reduce_variable_argument(&mut self, owner: &VarInfo) -> Result<Expr, ExprError> {
        self.reduce_term(false, TERM_EOL, true, Some(owner))?
            .ok_or_else(|| self.err("缺少 ':' 后的参数"))
    }

    fn target_ref(&self) -> Expr {
        Expr::VarRef {
            name: "TARGET".to_string(),
            indices: vec![Expr::IntLiteral(0, -1, -1)],
            is_no_arg: false,
            ty: OperandType::Int,
            is_const: false,
            sub_key: None,
        }
    }

    fn build_variable_term(
        &self,
        info: &VarInfo,
        p1: Option<Expr>,
        p2: Option<Expr>,
        p3: Option<Expr>,
        sub_key: Option<String>,
    ) -> Result<Expr, ExprError> {
        let name = info.name.to_string();
        let mut array: Vec<Expr> = Vec::new();
        let mut no_arg = false;
        if info.char_data {
            if info.dimension == 2 {
                if p1.is_none() && p2.is_none() && p3.is_none() {
                    no_arg = true;
                } else if p1.is_none() || p2.is_none() || p3.is_none() {
                    return Err(self.err(format!("变量 {name} 的下标不能省略")));
                } else {
                    array.push(p1.unwrap());
                    array.push(p2.unwrap());
                    array.push(p3.unwrap());
                }
            } else if info.dimension == 1 {
                if p3.is_some() {
                    return Err(self.err(format!("变量 {name} 的下标过多")));
                }
                if p1.is_none() && p2.is_none() && self.system_no_target {
                    no_arg = true;
                } else {
                    let mut a1 = p1;
                    let mut a2 = p2;
                    if a2.is_none() {
                        if self.system_no_target {
                            return Err(self.err(format!("变量 {name} 的下标不能省略")));
                        }
                        a2 = Some(a1.unwrap_or(Expr::IntLiteral(0, -1, -1)));
                        a1 = Some(self.target_ref());
                    }
                    array.push(a1.unwrap());
                    array.push(a2.unwrap());
                }
            } else {
                if p2.is_some() {
                    return Err(self.err(format!("变量 {name} 的下标过多")));
                }
                if p1.is_none() && p2.is_none() && p3.is_none() && self.system_no_target {
                    no_arg = true;
                } else {
                    let a1 = match p1 {
                        Some(e) => e,
                        None => {
                            if self.system_no_target {
                                return Err(self.err(format!("变量 {name} 的下标不能省略")));
                            }
                            self.target_ref()
                        }
                    };
                    array.push(a1);
                }
            }
        } else if info.dimension == 3 {
            if p1.is_none() && p2.is_none() && p3.is_none() {
                no_arg = true;
            } else if p1.is_none() || p2.is_none() || p3.is_none() {
                return Err(self.err(format!("变量 {name} 的下标不能省略")));
            } else {
                array.push(p1.unwrap());
                array.push(p2.unwrap());
                array.push(p3.unwrap());
            }
        } else if info.dimension == 2 {
            if p1.is_none() && p2.is_none() && p3.is_none() {
                no_arg = true;
            } else if p1.is_none() || p2.is_none() {
                return Err(self.err(format!("变量 {name} 的下标不能省略")));
            } else if p3.is_some() {
                return Err(self.err(format!("变量 {name} 的下标过多")));
            } else {
                array.push(p1.unwrap());
                array.push(p2.unwrap());
            }
        } else if info.dimension == 1 {
            if p2.is_some() {
                return Err(self.err(format!("变量 {name} 的下标过多")));
            }
            let a1 = match p1 {
                Some(e) => e,
                None => {
                    if !self.compati_rand && info.name == "RAND" {
                        return Err(self.err("RAND省略了一个参数"));
                    }
                    Expr::IntLiteral(0, -1, -1)
                }
            };
            if !self.compati_rand && info.name == "RAND" {
                if let Expr::IntLiteral(0, ..) = a1 {
                    return Err(self.err("RAND有一个参数为0"));
                }
            }
            array.push(a1);
        } else {
            if p1.is_some() {
                return Err(self.err(format!("变量 {name} 不带下标")));
            }
        }
        if no_arg {
            return Ok(Expr::VarRef {
                name,
                indices: Vec::new(),
                is_no_arg: true,
                ty: info.ty,
                is_const: info.konst,
                sub_key,
            });
        }
        // 字符串下标包装：常量名先按名表折叠（Parser.kt:687-695），折不进才落 KeywordIndexArg。
        // 折叠口径 = C# VariableStrArgTerm.Restructure（:57-69）：装载期折 SingleLongTerm，
        // 运行期不再查表；折不进（无表 / 空关键字 / RELATION / dim 不符）保留运行期查表语义。
        let wrapped: Vec<Expr> = array
            .into_iter()
            .enumerate()
            .map(|(i, e)| {
                if e.operand_type() != OperandType::Str {
                    e
                } else {
                    if let Expr::StrLiteral(kw, kl, kc) = &e {
                        if let Some(v) = self.resolver.fold_keyword(&name, i as i32, kw) {
                            // Kotlin `Parser.kt:693`：`IntLiteral(v, e.line, e.col)` 沿用被折叠串的位置。
                            return Expr::IntLiteral(v, *kl, *kc);
                        }
                    }
                    Expr::KeywordIndexArg {
                        expr: Box::new(e),
                        var_name: name.clone(),
                        dim: i as i32,
                    }
                }
            })
            .collect();
        Ok(Expr::VarRef {
            name,
            indices: wrapped,
            is_no_arg: false,
            ty: info.ty,
            is_const: info.konst,
            sub_key,
        })
    }
}

/// Kotlin `Parser.end(stack, num)` 的等价：报错位置一律取**终止符**（`parseErr` 用的是 `cur`），
/// 而不是最近一次入栈项的位置 —— 两条腿的 `E <行> <列>` 只靠这一点对齐。
fn end(stack: TermStack, ternary: i32, pos: (i32, i32)) -> Result<Option<Expr>, ExprError> {
    let mut stack = stack;
    stack.pos = pos;
    if ternary > 0 {
        return Err(ExprError::parse(pos.0, pos.1, "'?' 缺少对应的 '#'"));
    }
    stack.reduce_all()
}

fn eq_ic(a: &str, b: &str) -> bool {
    a.eq_ignore_ascii_case(b)
}

fn is_comparison(op: OperatorCode) -> bool {
    matches!(
        op,
        OperatorCode::Equal
            | OperatorCode::Greater
            | OperatorCode::Less
            | OperatorCode::GreaterEqual
            | OperatorCode::LessEqual
            | OperatorCode::NotEqual
    )
}

fn type_name(t: OperandType) -> &'static str {
    match t {
        OperandType::Int => "数值型",
        OperandType::Str => "字符串型",
        OperandType::Float => "浮点型",
    }
}

fn can_not_applied_unary(type_name: &str, op: OperatorCode) -> String {
    format!("无法对{type_name}使用单相运算符\"{}\"", op_text(op))
}

fn can_not_applied_binary(l: OperandType, r: OperandType, op: OperatorCode) -> String {
    format!(
        "无法对{}和{}使用二相运算符\"{}\"进行运算",
        type_name(l),
        type_name(r),
        op_text(op)
    )
}

/// `reduceUnaryTerm`（`Parser.kt:858-877`）。
pub fn reduce_unary_term(op: OperatorCode, o1: Expr) -> Result<Expr, ExprError> {
    if matches!(op, OperatorCode::Increment | OperatorCode::Decrement) {
        match &o1 {
            Expr::VarRef { name, is_const, .. } => {
                if *is_const {
                    return Err(ExprError::eval(format!("不能对常量 {name} 使用 ++/--")));
                }
            }
            _ => return Err(ExprError::eval("++/-- 只能作用于变量")),
        }
    }
    let t = o1.operand_type();
    if t == OperandType::Int || t == OperandType::Float {
        if t == OperandType::Float && !matches!(op, OperatorCode::Minus | OperatorCode::Plus) {
            return Err(ExprError::eval(can_not_applied_unary(type_name(t), op)));
        }
        if op == OperatorCode::Plus {
            return Ok(o1);
        }
        return Ok(Expr::Unary { op, operand: Box::new(o1)  , line: -1, col: -1 });
    }
    Err(ExprError::eval(format!(
        "一元运算符 {} 不能作用于{}",
        op_text(op),
        type_name(t)
    )))
}

/// `reduceUnaryAfterTerm`（`Parser.kt:880-900`）。
pub fn reduce_unary_after_term(op: OperatorCode, o1: Expr) -> Result<Expr, ExprError> {
    if matches!(op, OperatorCode::Increment | OperatorCode::Decrement) {
        match &o1 {
            Expr::VarRef { name, is_const, .. } => {
                if *is_const {
                    return Err(ExprError::eval(format!("不能对常量 {name} 使用 ++/--")));
                }
            }
            _ => return Err(ExprError::eval("++/-- 只能作用于变量")),
        }
    }
    let t = o1.operand_type();
    if t == OperandType::Int && matches!(op, OperatorCode::Increment | OperatorCode::Decrement) {
        return Ok(Expr::UnaryAfter { op, operand: Box::new(o1) });
    }
    if t == OperandType::Float {
        return Err(ExprError::eval(can_not_applied_unary("未知类型", op)));
    }
    Err(ExprError::eval(format!(
        "运算符 {} 不能作用于{}",
        op_text(op),
        type_name(t)
    )))
}

/// `reduceBinaryTerm`（`Parser.kt:903-950`）。
pub fn reduce_binary_term(op: OperatorCode, left: Expr, right: Expr) -> Result<Expr, ExprError> {
    let lt = left.operand_type();
    let rt = right.operand_type();
    if lt == OperandType::Float || rt == OperandType::Float {
        if lt == OperandType::Str || rt == OperandType::Str {
            return Err(ExprError::eval(format!(
                "{} {} {}：不合法的组合",
                type_name(lt),
                op_text(op),
                type_name(rt)
            )));
        }
        let ty = match op {
            OperatorCode::Plus
            | OperatorCode::Minus
            | OperatorCode::Mult
            | OperatorCode::Div => OperandType::Float,
            OperatorCode::Equal
            | OperatorCode::NotEqual
            | OperatorCode::Greater
            | OperatorCode::Less
            | OperatorCode::GreaterEqual
            | OperatorCode::LessEqual => OperandType::Int,
            _ => return Err(ExprError::eval(can_not_applied_binary(lt, rt, op))),
        };
        return Ok(Expr::Binary {
            op,
            left: Box::new(left),
            right: Box::new(right),
            ty,
         line: -1, col: -1 });
    }
    let li = lt == OperandType::Int;
    let ri = rt == OperandType::Int;
    if li && ri {
        return Ok(Expr::Binary { op, left: Box::new(left), right: Box::new(right), ty: OperandType::Int  , line: -1, col: -1 });
    }
    if !li && !ri {
        match op {
            OperatorCode::Plus => {
                return Ok(Expr::Binary {
                    op,
                    left: Box::new(left),
                    right: Box::new(right),
                    ty: OperandType::Str,
                 line: -1, col: -1 })
            }
            OperatorCode::Equal
            | OperatorCode::NotEqual
            | OperatorCode::Greater
            | OperatorCode::Less
            | OperatorCode::GreaterEqual
            | OperatorCode::LessEqual => {
                return Ok(Expr::Binary {
                    op,
                    left: Box::new(left),
                    right: Box::new(right),
                    ty: OperandType::Int,
                 line: -1, col: -1 })
            }
            _ => {
                return Err(ExprError::eval(format!(
                    "字符串型 {} 字符串型：不合法的组合",
                    op_text(op)
                )))
            }
        }
    }
    if op == OperatorCode::Mult {
        return Ok(Expr::Binary { op, left: Box::new(left), right: Box::new(right), ty: OperandType::Str  , line: -1, col: -1 });
    }
    Err(ExprError::eval(format!(
        "{} {} {}：不合法的组合",
        type_name(lt),
        op_text(op),
        type_name(rt)
    )))
}

/// `reduceTernaryTerm`（`Parser.kt:953-968`）。
pub fn reduce_ternary_term(cond: Expr, if_true: Expr, if_false: Expr) -> Result<Expr, ExprError> {
    let ty = if cond.operand_type() == OperandType::Int
        && if_true.operand_type() == OperandType::Int
        && if_false.operand_type() == OperandType::Int
    {
        OperandType::Int
    } else if cond.operand_type() == OperandType::Int
        && if_true.operand_type() == OperandType::Str
        && if_false.operand_type() == OperandType::Str
    {
        OperandType::Str
    } else if cond.operand_type() == OperandType::Int
        && if_true.operand_type() != OperandType::Str
        && if_false.operand_type() != OperandType::Str
        && (if_true.operand_type() == OperandType::Float
            || if_false.operand_type() == OperandType::Float)
    {
        OperandType::Float
    } else {
        return Err(ExprError::eval("三目运算符的操作数类型不合法"));
    };
    Ok(Expr::Ternary {
        cond: Box::new(cond),
        if_true: Box::new(if_true),
        if_false: Box::new(if_false),
        ty,
     line: -1, col: -1 })
}

/// 便捷入口：参数原文 → 表达式列表（宽松档，`ArgsEndWith::EoL`，出厂词法配置）。
///
/// **纯委派**：[`parse_arg_text_with`] 是唯一漏斗，省略实参补位（[`pad_method_arg_calls`]）
/// 与词法配置都挂在那一侧 —— 本函数不得再补一遍（双补位虽然幂等，但会让「幂等」这条
/// 测试退化成自证），也不得绕过漏斗自己建词法器（那样会漏补位 = D 簇静默回归）。
pub fn parse_arg_text(text: &str, line_no: i32, resolver: &dyn Resolver) -> Result<Vec<Option<Expr>>, ExprError> {
    parse_arg_text_with(text, line_no, resolver, &LexerConfig::default())
}

/// 同上，但吃**真词法配置**（含 `#DEFINE` 宏表）—— 第二级重词法必须与一级词法同口径。
///
/// 为什么需要它：`#DEFINE` 展开发生在词法器（`LexicalAnalyzer.cs:941-975` 的 `expandMacro`），
/// 而本前端把语句实参切成**原文**再重词法一次。重词法若退到出厂配置，宏表就丢了，
/// `DEF_DT_CID` 会被解析成 1 维 INT 变量（基线是 `S"COLUMN_CID"`）。
///
/// ## 为什么在解析期补省略实参（D 簇，2026-12-03）
///
/// Kotlin 的缺省实参补位（`padRuntimeCalls`）落在**降级相位**的两处：
/// ① 惰性位（三目分支 `ErbProgramCompiler.kt:2227-2228`、短路右位 `:2264`、
/// `\@…\#…\@` 分支 `:2441-2442`）——本文件在归约时用 [`pad_runtime_calls`] 复刻；
/// ② **语句位内建方法的整棵 `methodTerm`**（`lowerPoolInstruction`，`:2817-2821`）：
/// ```text
/// if (s is MethodStmt && builtinView.needsExprArgs(s.methodName)) ...
///     val kept = padRuntimeCalls(term)          // 只补位，不发射指令
/// ```
/// ②这一支声明了 `evalRef` 的内建方法（如 `FINDELEMENT` / `REPLACE`，`tests/data/builtins.tsv`
/// 第 8 列 = 1）实参**不降级**：调用节点原样进池，运行期由方法体按需求值 ⇒ 省略位只能靠
/// 这遍 `padRuntimeCalls` 补，否则被调形参的默认值整条丢失（全量对拍判例：
/// `魔改内容/DokuToolLib/DOKU_DCCS.ERB:168` 的 `FINDELEMENT TARGET,DOKUDIM_REAL_TARGET(),1,CHARANUM`，
/// 基线 `CDOKUDIM_REAL_TARGET/I(L0,L0)` vs 构造 `I()` —— 被调
/// `@DOKUDIM_REAL_TARGET(ARG=0,ARG:1=0)` 两个默认值全丢）。
///
/// Rust 侧 MethodStmt 的整棵 `methodTerm` 就是**本函数**造出来的：`family.rs` 的
/// `MethodStmt` 分支直接调 `expr::parse_arg_text_with(&rec.arg_text, line_no, loose, cfg)`
/// 拿实参表、再包成 `Expr::FuncCall { name, args, ty }`（另一入口 [`parse_arg_text`] 是
/// 本函数的薄委派）。所以补位落在本函数 = 落在 `methodTerm` 的实参表上，与 Kotlin 同名同义。
///
/// **为什么选这里而不是降级相位**：Kotlin 那一侧的宿主是 `family.rs` 的 evalRef 内建支
/// （`:4108-4132`，现只 `term.clone()`），但那里拿不到 `Resolver`（`Ctx` 不带补位表），
/// 要落进去得先给 `Ctx` 通整条 `Resolver` 链 —— 那是重构，不是一行。语句实参的构造面
/// 是本文件，把补位放在这个唯一的漏斗尾部是同一语义下的最小落点。
///
/// **补位口径**沿用 [`Resolver::call_defaults`]：表里的值**已折成可注入字面量**
/// （`LooseTables::with_call_defaults` 的 KDoc：折不开的位是 `None`，`None` 不补）。
/// 这与 `family.rs` 的 `pad_omitted_args`（staged 实参行的同一份表）逐位一致，故对
/// CALL/CALLF 这类**走 `stageArgs` 的调用点**是幂等的：解析期先补成 `Some(字面量)`，
/// 降级期 `pad_omitted_args` 见「长度已齐且无省略位」直接原样返回，发射的
/// `_EVAL_*` / `_MOV_*` 条数与补位前完全相同（全量对拍：硬差异 0，见
/// `tests/expr_arg_loss_parity.rs`）。
///
/// **边界**：本条修的是「影子前端（`family::collect` + 本漏斗）与基线逐条一致的忠实度」，
/// 产品面编译走 JVM kernel，玩家可见行为不变。
pub fn parse_arg_text_with(
    text: &str,
    line_no: i32,
    resolver: &dyn Resolver,
    cfg: &LexerConfig,
) -> Result<Vec<Option<Expr>>, ExprError> {
    let lexer = ErbLexer::new(cfg.clone());
    let mut st = CharStream::new(text);
    let tokens = lexer
        .analyse(&mut st, LexEnd::EoL, flag::NONE, line_no)
        .map_err(|e| ExprError::parse(line_no, e.column, e.message))?;
    let mut p = ExprParser::new(&tokens, resolver);
    let args = p.reduce_arguments(ArgsEnd::Eol)?;
    Ok(pad_method_arg_calls(args, resolver))
}

/// MethodStmt 实参表的省略实参补位（Kotlin `ErbProgramCompiler.kt:2817-2821`）。
///
/// 逐实参递归 [`pad_runtime_calls`]：只补**节点上**的 `FuncCall.args`，不发射任何指令、
/// 不改任何非调用结点（`VarRef` / 字面量 / FORM 文本段），因此对「实参本身不是调用」的行
/// 是恒等变换。补位表缺席（`Resolver::call_defaults` → `None`）或默认值位不可注入
/// （`None`）时逐位原样返回 —— 不猜、不填零。
///
/// 调用点只有一个：[`parse_arg_text_with`] 的收尾（D 簇的唯一漏斗）。
pub fn pad_method_arg_calls(
    args: Vec<Option<Expr>>,
    resolver: &dyn Resolver,
) -> Vec<Option<Expr>> {
    args.into_iter()
        .map(|a| a.map(|e| pad_runtime_calls(&e, resolver)))
        .collect()
}

/// 便捷入口：已切好的 token 流 → CASE 分支列表（`ArgBuilders.case` 的 token 面）。
pub fn reduce_case_tokens(tokens: &[Token], resolver: &dyn Resolver) -> Result<Vec<CaseExpr>, ExprError> {
    let mut p = ExprParser::new(tokens, resolver);
    p.reduce_case_expressions()
}

// ---------------------------------------------------------------------------
// FORM 串（`FormStringTerm.fromLexerStrForm`，`FormStringTerm.kt:147-264`）
// ---------------------------------------------------------------------------

/// `StrForm` → `FormStringTerm`（`FormStringTerm.kt:147-162`，spec `StrForm.cs:206-353`）。
///
/// 部件顺序 = `strs[i]`、`subs[i]`、`strs[i+1]`…（`StrFormWord.cs`：`strs.size == subs.size + 1`）；
/// 空文本段原样保留（原版直接赋 `strs`，`IsConst`/`GetAExpression` 都依赖原始形态）。
pub fn form_string_term(
    form: &StrForm,
    resolver: &dyn Resolver,
    line: i32,
    col: i32,
) -> Result<Expr, ExprError> {
    let mut parts: Vec<FormPart> = Vec::with_capacity(form.strs.len() * 2);
    for (i, s) in form.strs.iter().enumerate() {
        parts.push(FormPart::Text(s.clone()));
        if let Some(sub) = form.subs.get(i) {
            parts.push(form_sub_word(sub, resolver, line, col)?);
        }
    }
    Ok(Expr::Form { parts, line, col })
}

/// `subWordToPart`（`FormStringTerm.kt:165-189`，spec `StrForm.cs:213-349`）。
fn form_sub_word(
    sw: &SubWord,
    resolver: &dyn Resolver,
    line: i32,
    col: i32,
) -> Result<FormPart, ExprError> {
    match sw {
        SubWord::TripleSymbol(c) => Ok(FormPart::Embedded {
            expr: Box::new(triple_symbol_term(*c)?),
            conv: FormConv::Percent { width: None, align_left: false },
        }),
        SubWord::YenAt(cond_tokens, left, right) => {
            // spec `StrForm.cs:241-254`：条件是整数表达式、消费到行尾。
            let cond = reduce_integer_term(cond_tokens, resolver, TERM_EOL)?;
            // spec `:255-256`：左右分支是嵌套 StrFormTerm；缺 `#` 分支时为 `""`。
            // 两分支是条件位（不降级），但缺省实参补位要落到节点上
            // （`lowerFormString` 的 YenAt 分支，`ErbProgramCompiler.kt:2441-2442`）。
            let if_true = pad_runtime_calls(&form_string_term(left, resolver, line, col)?, resolver);
            let if_false = match right {
                Some(r) => pad_runtime_calls(&form_string_term(r, resolver, line, col)?, resolver),
                None => Expr::StrLiteral(String::new(), -1, -1),
            };
            Ok(FormPart::Embedded {
                expr: Box::new(cond),
                conv: FormConv::YenAt {
                    if_true: Box::new(if_true),
                    if_false: Box::new(if_false),
                },
            })
        }
        SubWord::CurlyBrace(words) => brace_or_percent(words, true, resolver, line, col),
        SubWord::Percent(words) => brace_or_percent(words, false, resolver, line, col),
    }
}

/// `{expr[,width[,LEFT|RIGHT]]}` 与 `%expr[,width[,LEFT|RIGHT]]%`（`FormStringTerm.kt:195-245`，
/// spec `StrForm.cs:272-349`）。
fn brace_or_percent(
    words: &[Token],
    is_curly: bool,
    resolver: &dyn Resolver,
    line: i32,
    col: i32,
) -> Result<FormPart, ExprError> {
    let mut p = ExprParser::new(words, resolver);
    let missing = if is_curly { "{ } 内缺少表达式" } else { "% % 内缺少表达式" };
    let main = match p.reduce_term(false, TERM_COMMA, false, None)? {
        Some(e) => e,
        None => return Err(ExprError::parse(line, col, missing)),
    };
    let mut width: Option<Box<Expr>> = None;
    let mut align_left = false;
    p.bump();
    if !p.at_eol() {
        width = Some(Box::new(p.reduce_integer_term(TERM_COMMA)?));
        p.bump();
        if !p.at_eol() {
            // 第三个参数只能是标识符 LEFT/RIGHT（`LEFT` → 左对齐 PadRight）。
            let code = match p.cur().clone() {
                ETok::Ident(code, _, _) => code,
                _ => {
                    let (l, c) = p.cur_pos();
                    return Err(ExprError::parse(l, c, "缺少 LEFT 或 RIGHT"));
                }
            };
            if eq_ic(&code, "LEFT") {
                align_left = true;
            } else if !eq_ic(&code, "RIGHT") {
                let (l, c) = p.cur_pos();
                return Err(ExprError::parse(l, c, "只能指定 LEFT 或 RIGHT"));
            }
            p.bump();
            if !p.at_eol() {
                let (l, c) = p.cur_pos();
                return Err(ExprError::parse(l, c, "LEFT/RIGHT 之后有多余字符"));
            }
        }
    }
    if is_curly {
        // spec `StrForm.cs:310-315`（fork 口径）：既不是 INT 也不是 FLOAT 才拒。
        if main.operand_type() != OperandType::Int && main.operand_type() != OperandType::Float {
            return Err(ExprError::parse(line, col, "{ } 内的表达式不是数值型"));
        }
        Ok(FormPart::Embedded {
            expr: Box::new(main),
            conv: FormConv::Curly { width, align_left },
        })
    } else {
        // `% %` 要求 STR（`FormStringTerm.kt:239-244`，spec `StrForm.cs:330-335`）。
        //
        // **未收口（v6 侦察结论，见 `args::tests::form_percent_unknown_func_is_typed_int_gap`）**：
        // 语料判例 `%TR_NAME(ABL,"奉仕精神")%` 在本位到达类型判据时**不是** `Expr::FuncCall`
        // （手工放行 `FuncCall + !is_known_function ⇒ STR` 的改写对本例不生效，测试实证仍判 Err），
        // 说明 `reduce_term(TERM_COMMA)` 在该位产出的是别的节点形态 —— 下一轮先用 `expr-dump`
        // 打节点形状再改判据，避免按猜测放宽（会静默改变已对齐语料的字节）。
        if main.operand_type() != OperandType::Str {
            return Err(ExprError::parse(line, col, "% % 内的表达式不是字符串型"));
        }
        Ok(FormPart::Embedded {
            expr: Box::new(main),
            conv: FormConv::Percent { width, align_left },
        })
    }
}

/// 三连记号 → `NAME`/`CALLNAME` 系统变量（`FormStringTerm.kt:253-264`，spec `StrForm.cs:129-237`）：
/// `***`→`NAME:TARGET`、`+++`→`CALLNAME:MASTER`、`===`→`CALLNAME:PLAYER`、
/// `///`→`NAME:ASSI`、`$$$`→`CALLNAME:TARGET`。
fn triple_symbol_term(code: char) -> Result<Expr, ExprError> {
    let (role, name) = match code {
        '*' => ("TARGET", "NAME"),
        '+' => ("MASTER", "CALLNAME"),
        '=' => ("PLAYER", "CALLNAME"),
        '/' => ("ASSI", "NAME"),
        '$' => ("TARGET", "CALLNAME"),
        _ => return Err(ExprError::eval(format!("不正な三連記号 '{code}'"))),
    };
    let role_idx = Expr::VarRef {
        name: role.to_string(),
        indices: vec![Expr::IntLiteral(0, -1, -1)],
        is_no_arg: false,
        ty: OperandType::Int,
        is_const: false,
        sub_key: None,
    };
    Ok(Expr::VarRef {
        name: name.to_string(),
        indices: vec![role_idx],
        is_no_arg: false,
        ty: OperandType::Str,
        is_const: false,
        sub_key: None,
    })
}

/// 独立的「词列 → 整数表达式」入口（`Parser.kt:233-238` 的 `reduceIntegerTerm`）。
fn reduce_integer_term(
    tokens: &[Token],
    resolver: &dyn Resolver,
    end_with: i32,
) -> Result<Expr, ExprError> {
    let mut p = ExprParser::new(tokens, resolver);
    p.reduce_integer_term(end_with)
}

/// CASE 分支的夹具序列化：`CS(<kind>:<op>:<left>:<right>|…)`，两侧逐字节可比。
pub fn describe_case(list: &[CaseExpr]) -> String {
    let mut out = String::from("CS(");
    for (i, ce) in list.iter().enumerate() {
        if i > 0 {
            out.push('|');
        }
        out.push_str(match ce.kind {
            CaseKind::Normal => "N",
            CaseKind::To => "T",
            CaseKind::Is => "I",
        });
        out.push(':');
        out.push_str(ce.op.map(op_enum_name).unwrap_or("-"));
        out.push(':');
        out.push_str(&ce.left.as_ref().map(|e| e.describe()).unwrap_or_else(|| "-".into()));
        out.push(':');
        out.push_str(&ce.right.as_ref().map(|e| e.describe()).unwrap_or_else(|| "-".into()));
    }
    out.push(')');
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tables() -> LooseTables {
        let ft: &'static FunctionTables = Box::leak(Box::new(
            FunctionTables::from_tsv(include_str!("../tests/data/funcodes.tsv")).unwrap(),
        ));
        LooseTables::from_tables(ft)
    }


    /// `#DIM CHARADATA X, 101` 的隐式 chara 下标：同一写法缺 `char_data` 时按「下标过多」判红，
    /// 带上后收「chara + 元素」两下标（`UserDefinedVariableData.cs:437` `Dimension` 只数显式维、
    /// `:442-445` chara 变量引用最多三下标）。这是 form-if 波实测的最大缺口根因：语料 106 条
    /// `CHARADATA` 声明全在 ERH，之前 `LooseTables` 只认内建表，`CHILD_SEX:44:1` 一族整条掉覆盖。
    #[test]
    fn charadata_decl_adds_implicit_chara_subscript() {
        let t = tables();
        let err = parse_arg_text("CHILD_SEX:44:1", 1, &t).expect_err("未登记 CHARADATA 时下标过多");
        assert_eq!(err.message, "变量 CHILD_SEX 的下标过多");

        let t2 = t.with_decls(&[("CHILD_SEX".to_string(), OperandType::Int, 1, true)]);
        let list = parse_arg_text("CHILD_SEX:44:1", 1, &t2).expect("带 chara 标志后两下标合法");
        assert_eq!(
            list[0].as_ref().unwrap().describe(),
            "VCHILD_SEX/I0/0/-/L44,L1",
            "chara 下标在前、元素下标在后"
        );

        // 一维字符串 chara 变量：`CHILDNAME:CHARA:CHILDNUM` 同口径（`#DIMS CHARADATA`）。
        let t3 = t.with_decls(&[("CHILDNAME".to_string(), OperandType::Str, 1, true)]);
        let list = parse_arg_text("CHILDNAME:44:7", 1, &t3).expect("字符串 chara 两下标");
        assert_eq!(list[0].as_ref().unwrap().describe(), "VCHILDNAME/S0/0/-/L44,L7");
    }

    #[test]
    fn binary_precedence() {
        let t = tables();
        let list = parse_arg_text("1+2*3", 1, &t).unwrap();
        assert_eq!(list[0].as_ref().unwrap().describe(), "BPLUS/I(L1,BMULT/I(L2,L3))");
    }

    #[test]
    fn comparison_chain() {
        let t = tables();
        let list = parse_arg_text("CHARANUM > 人物数量上限", 1, &t).unwrap();
        assert_eq!(list.len(), 1);
    }

    #[test]
    fn function_call_simple() {
        let t = tables();
        let list = parse_arg_text("MOB_COLOR_INIT(PALETTE)", 1, &t).unwrap();
        assert_eq!(list.len(), 1);
    }

    /// 角色数据变量的下标个数 = 元素维数 + 1（`SymbolLinkAudit.kt:344` 的
    /// `dimension + if (isCharacterData) 1 else 0`；C# 侧 `UserDefinedVariableData.cs:437`）。
    /// 同一行 `CHILDNAME:113:(1)` 带角色位时两下标都收（`build_variable_term` 的
    /// `char_data && dimension == 1` 分支），缺这一位则落 1 维非角色分支判「下标过多」。
    #[test]
    fn charadata_accepts_leading_character_index() {
        let t = tables().with_var_decls(&[("CHILDNAME".to_string(), OperandType::Str, 1, true)]);
        let list = parse_arg_text("CHILDNAME:113:(1)", 1, &t).unwrap();
        assert_eq!(list[0].as_ref().unwrap().describe(), "VCHILDNAME/S0/0/-/L113,L1");
        let plain = tables().with_local_decls(&[("CHILDNAME".to_string(), OperandType::Str, 1)]);
        let err = parse_arg_text("CHILDNAME:113:(1)", 1, &plain).unwrap_err();
        assert_eq!(err.message, "变量 CHILDNAME 的下标过多");
    }

    /// 全角引号 + `%` 行（语料里 4 处）：两侧同判「无法识别的语法」，且列号都落在
    /// **终止符**（这里是与运算符 `%` 相邻的 `,`）上 —— 报错位置由 [`ExprParser::end_at`]
    /// 取 `cur`，与 Kotlin `parseErr` 同源。
    #[test]
    fn wide_quote_percent_line_errors_at_terminator() {
        let t = tables();
        let err = parse_arg_text("『%petname%,我可以摸摸你吗？』", 1, &t).unwrap_err();
        assert_eq!(err.message, "无法识别的语法");
        assert_eq!(err.col, 10);
    }
    // #FUNCTIONS 声明的裸零参引用 = 函数调用（Kotlin Parser.kt:514-524：resolveVariable 未知
    // 返 null -> resolveFunction 命中 -> FuncCall(name, 空实参, 声明返回型)）。宽松档
    // [LooseTables::resolve_variable] 对未知名无条件兜底 1 维 INT，两腿顺序若仍是变量优先，
    // 这里会得到 VCOND_STR/I0/0/-/-，FORM 的 %COND_STR% 于是被字符串闸拒掉（见下面的 form 用例）。
    #[test]
    fn declared_func_bare_is_func_call_not_variable() {
        let t = tables().with_user_funcs(&[("COND_STR".to_string(), OperandType::Str)]);
        assert_eq!(
            parse_arg_text("COND_STR", 1, &t).unwrap()[0].as_ref().unwrap().describe(),
            "CCOND_STR/S()"
        );
        // 对照：未登记时仍走宽松兜底（不引入硬失败，保持既有缺口口径）。
        let fb = parse_arg_text("COND_STR", 1, &tables()).unwrap();
        assert!(fb[0].as_ref().unwrap().describe().starts_with("VCOND_STR/I"), "{}", fb[0].as_ref().unwrap().describe());
    }

    // 声明过变量的名字优先走变量腿 —— Kotlin Parser.kt:484-490 的变量检查在函数检查之前，
    // 同名函数声明不得把真变量顶掉。
    #[test]
    fn declared_variable_wins_over_same_name_function() {
        let t = tables()
            .with_local_decls(&[("RANDLIPS_CN".to_string(), OperandType::Int, 1)])
            .with_user_funcs(&[("RANDLIPS_CN".to_string(), OperandType::Int)]);
        let list = parse_arg_text("RANDLIPS_CN", 1, &t).unwrap();
        assert!(list[0].as_ref().unwrap().describe().starts_with("VRANDLIPS_CN/"));
    }

    // 未登记名字照旧兜底成 INT 变量（宽松档不动）：本改动只认「登记过返回型」的名字。
    #[test]
    fn unknown_bare_name_still_falls_back_to_variable() {
        let list = parse_arg_text("NOT_A_DECLARED_THING", 1, &tables()).unwrap();
        let d = list[0].as_ref().unwrap().describe();
        assert!(d.starts_with("VNOT_A_DECLARED_THING/I"), "{d}");
    }

    // FORM 子词 %F%：F 是 #FUNCTIONS 时整条 FORM 才建得起来（FormStringTerm.kt:240-243）。
    #[test]
    fn form_percent_declared_str_func_parses() {
        let lexer = crate::lexer::ErbLexer::new(crate::lexer::LexerConfig::default());
        let mut st = crate::lexer::CharStream::new("「%COND_STR%」");
        let form = lexer
            .analyse_formatted_string(&mut st, crate::lexer::FormEnd::EoL, false, 1)
            .expect("FORM 词法");
        let err = form_string_term(&form, &tables(), 1, 0).unwrap_err();
        assert_eq!(err.message, "% % 内的表达式不是字符串型");
        let t = tables().with_user_funcs(&[("COND_STR".to_string(), OperandType::Str)]);
        let e = form_string_term(&form, &t, 1, 0).expect("登记后应建得起");
        assert!(e.describe().contains("CCOND_STR/S()"), "{}", e.describe());
    }

}
