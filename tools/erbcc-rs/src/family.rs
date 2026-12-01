//! P2-4d 函数级前端（ERB → 函数 + 语句 AST）、五族的指令预测与**段 3 池写入**。
//!
//! 本模块仍是**族级**（过程判据）——只对可覆盖函数写池，不出四件套；P2-4 的出口仍是
//! Rust 自产四件套 sha 全等于 §6.33 基线。这里给的是「同一族逐函数对拍」的可机读产物：
//!
//! 1. [`collect`]：走 `LogicalLineReader` + `StmtParser`，按 `@标签` 切函数、按语句类填 AST；
//!    认 `PrintStmt` / `AssignStmt` / `ReturnStmt` / `ReturnFStmt`（仅 RETURNF）/ IF 族
//!    （`IfStmt` / `ElseIfStmt` / `ElseStmt` / `EndIfStmt`），其余语句计 `unsupported`
//!    （该函数随即不可覆盖）。
//! 2. [`build_stmt`]：`SBody` → `ir::Stmt` / `ir::Arg`（tag / line / raw / code / 类字段 /
//!    参数记录 / `is_const`+`konst` 全填），经 `CodeBuilder::{seed_stmt_string, intern_stmt_node,
//!    add_statement}` 落到段 3 的**段内局部**串池与节点区，返回语句池下标。
//! 3. [`emit_unit`]：逐条语句先写池、再发 marker（`a` = **局部池下标**，不再是语句序号占位），
//!    末尾补合成 `RESULT = 0`（同样入池）与 `_RET`/`_RETF`；IF 族的相对跳转在 ENDIF/ELSE 处回填。
//!
//! 单函数对不上段 3 的绝对下标：池序是**全局编译序**，本批只构造可覆盖函数，
//! 所以对拍侧一律按「局部下标 → 基线区间内的相对位置」比，别拿局部下标当全局下标。
//! 同理 `_EVAL_*` / `_EVAL_INT_JZ` 的 `a` 是**段 2 表达式池根下标**（本批不写段 2），
//! 那一律留软档，只硬比 `b/c`（槽与相对偏移）。

use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};

use crate::args::{self, AssignInfo, SBuild, SBuilt, SArg};
use crate::expr::{self, CaseExpr, CaseKind, Expr, FormConv, FormPart, LooseTables, OperandType};
use crate::ir::{
  Arg, ArgBody, CodeBuilder, ExprNode, FormConv as IrConv, FormPart as IrPart, Inst, Stmt, StmtBody,
  NONE, NONE_REF,
};
use crate::lexer::OperatorCode;
use crate::lexer::{LexerConfig, LineKind};
use crate::logical::{read_all_lines, LogicalLineReader};
use crate::stmt::{FunctionTables, PrintSpec, StmtParser};
use crate::tables::OpcodeTable;

/// 一条源语句（本批族：PRINT / ASSIGN / RETURN / RETURNF / IF 族 / SELECTCASE 族）。
#[derive(Debug, Clone)]
pub enum SBody {
    Print { spec: PrintSpec, arg: SBuilt },
    Assign { op: String, arg: SBuilt },
    /// `RETURN a, b, …`（整数列表；省略实参按 `0` 补位，`ArgBuilders.kt:419-425`）。
    Return { values: Vec<Option<Expr>>, arg: SBuilt },
    /// `RETURNF expr?`（`#FUNCTION` / `#FUNCTIONS` / `#FUNCTIONF` 的返回通道；语句本体**不入池**）。
    ReturnF { value: Option<Expr> },
    /// `IF` / `SIF`：`single = true` 即 SIF（只跳过紧随的一条语句）。
    If { cond: Expr, single: bool },
    ElseIf { cond: Expr },
    Else,
    EndIf,
    /// `SELECTCASE expr`（目标求值进一个整块占用的临时槽，`ErbProgramCompiler.kt:1517-1520`）。
    Select { target: Expr },
    /// `CASE a, b TO c, IS > d`（分支集合逐值试配，`ErbProgramCompiler.kt:1541-1645`）。
    Case { terms: Vec<CaseExpr> },
    CaseElse,
    EndSelect,
    /// `CALL F, a, b` / `CALLF F, a, b`（**静态名**）：实参逐个求值进临时槽，再按 int/str
    /// 桶归位（`_MOV_INT` / `_MOV_STR`），最后 `_CALL`（`ErbProgramCompiler.kt:2032-2172`）。
    /// 本批只接裸名、无 TRY、无缺省补位；`callf` 仅影响诊断名（指令形状与 CALL 相同）。
    Call { name: String, args: Vec<Expr>, callf: bool },
    /// 普通指令语句（`InstructionStmt` 的 marker 族）：**只发 marker**、类字段为空，语句实例
    /// 原样入池（`compilePlainInstruction` → `marker(s)`，`ErbProgramCompiler.kt:3589-3600`）。
    ///
    /// 本批只收白名单 [`PLAIN_INSTR_CODES`]（颜色 / 计时 / 变量赋值四种）；`DATA` 族
    /// （`DataStmt` / `DataListStmt` / `EndBlockStmt`）的类字段与文本来源不同，留 d-7b。
    Plain { code: String, arg: SBuilt },
    /// 数据节单文本语句（`DataStmt` = `DATA` / `DATAFORM`）：`StmtTag.DATA`=37，类字段是
    /// **语句串池下标**（`ErbcWriter.kt:1146` 的 `str(s.text)`），`text` 取参数 `const_str`
    /// （`LineParser.rawTextOfArg` = `term.constStr()`，非常量表单恒空串）。
    Data { code: String, text: String, arg: SBuilt },
    /// 数据节列表边界（`DataListStmt` = `DATALIST` / `ENDLIST`）：`StmtTag.DATA_LIST`=29，无字段。
    DataList { code: String },
    /// 块结束（`EndBlockStmt` = `ENDDATA`）：`StmtTag.END_BLOCK`=30、无字段；marker op 走别名
    /// （`ENDDATA` → `DO_NOTHING`=168，`OpcodeTable.kt:1276`）。
    EndBlock { code: String },
    /// 数据节表驱动打印（`PrintDataStmt` = `PRINTDATA` 九别名）：`StmtTag.PRINT_DATA`=3、
    /// **无类字段**（`ErbcWriter.kt:1192`）；`code` 保留书写别名原文（`PRINTDATADW` 等），
    /// marker op 由别名表折成 `PRINT_DATA`（`opcodes.tsv` 的 alias 行）。
    PrintData { code: String, arg: SBuilt },
    /// `FOR` / `REPEAT`（结构语句：**只发指令不入池**，`ErbProgramCompiler.kt:1741-1856`）。
    /// 四项由解析期补齐缺省并完成 REPEAT 改写（`args::for_next_terms`）。
    /// 发两条**合成赋值**进池：`[FOR INIT]`（此处）与 `[FOR STEP]`（闭合处/BREAK 处发射）。
    For { cnt: Expr, start: Expr, end: Expr, step: Expr },
    /// `NEXT` / `REND`（`LineParser.kt:305` 两条都归 `NextStmt`；无参数概念，2 条指令：
    /// step marker + `_JUMP` 回边，`compileNext:1858-1871`）。
    Next,
    /// `WHILE cond`（条件在**环头**求值并融合 `_EVAL_INT_JZ`；字面量条件不融合，
    /// `compileWhile:1873-1877`）。
    While { cond: Expr },
    /// `WEND`（1 条 `_JUMP` 回环头重判，`compileWend:1879-1888`）。
    Wend,
    /// `DO`（**零指令**，只记体首 pc；原版 DO = `ENDIF_Instruction` 空转，端口不发，
    /// `ErbProgramCompiler.kt:1294-1296`）。
    Do,
    /// `LOOP [cond]`（判定在尾：`evalTemp` + `_JUMP_IF_TRUE` 回体首（**不吃融合**）；
    /// 无参形态 = 无条件回边。语料 214/214 有参，`compileLoop:1890-1908`）。
    Loop { cond: Option<Expr> },
    /// `BREAK`（环内：`[FOR STEP]` marker + `_JUMP` 出口；WHILE/DO 只 `_JUMP`；
    /// 环外走陈旧锚点或 THROW marker，`compileBreak:1910-1930`）。
    Break,
    /// `CONTINUE`（`_JUMP` 到 cont 锚点：FOR→step marker、WHILE→条件、DO→LOOP 判定区，
    /// `compileContinue:1932-1943`）。
    Continue,
    /// `$标签` 行（`GotoLabelStmt` → `defineLabel:1399-1415`）：零指令零池记录，
    /// 标签 pc = 标签行后第一条语句的 pc（`labels[key] = out.here()`）。重复标签
    /// **首定义生效**（原版 TryAdd 警告不失败，`LabelDictionary.cs:342-350`）。
    GotoLabel { name: String },
    /// `GOTO $X`（`STATIC_LABEL_CODES` 常量支，`compileJumpLike:3189-3215`）：
    /// 单条 `_JUMP` 回填到标签 pc；标签缺失编 **THROW 哨兵**（池 raw = "GOTO"，
    /// `emitStaticTargetNotFound:1986-1988`），语料 0 处、合成语料兜底。
    /// `TRYGOTO` / `TRYCGOTO` / `GOTOFORM` 族归 d-8b-2。
    Goto { label: String },
}

/// 本批纳入的普通指令（`InstructionStmt` → marker 一条）。取值依据 `funcodes.tsv` 的
/// `ArgType`（`SP_COLOR` / `VOID` / `SP_TIMES` / `SP_VAR_SET`），参数构造在 `args::build_ast`。
const PLAIN_INSTR_CODES: &[&str] = &["SETCOLOR", "RESETCOLOR", "TIMES", "VARSET"];

impl SBody {
  /// 语句码名（写侧 `Statement.code.name`）：赋值恒 `SET`，PRINT 族取 `PrintSpec.code`。
  pub fn code_name(&self) -> &str {
    match self {
      SBody::Print { spec, .. } => &spec.code,
      SBody::Assign { .. } => "SET",
      SBody::Return { .. } => "RETURN",
      SBody::ReturnF { .. } => "RETURNF",
      SBody::If { .. } => "IF",
      SBody::ElseIf { .. } => "ELSEIF",
      SBody::Else => "ELSE",
      SBody::EndIf => "ENDIF",
      SBody::Select { .. } => "SELECTCASE",
      SBody::Case { .. } => "CASE",
      SBody::CaseElse => "CASEELSE",
      SBody::EndSelect => "ENDSELECT",
      SBody::Call { callf, .. } => {
        if *callf {
          "CALLF"
        } else {
          "CALL"
        }
      }
      SBody::Plain { code, .. } => code,
      SBody::Data { code, .. }
      | SBody::DataList { code }
      | SBody::EndBlock { code }
      | SBody::PrintData { code, .. } => code,
      // 循环族只发指令不入池（`code_name` 仅服务错误消息）；REPEAT/REND 的书写别名
      // 不在这里区分（产物里没有它们的池记录与 code 串）。
      SBody::For { .. } => "FOR",
      SBody::Next => "NEXT",
      SBody::While { .. } => "WHILE",
      SBody::Wend => "WEND",
      SBody::Do => "DO",
      SBody::Loop { .. } => "LOOP",
      SBody::Break => "BREAK",
      SBody::Continue => "CONTINUE",
      SBody::GotoLabel { .. } => "$LABEL",
      SBody::Goto { .. } => "GOTO",
    }
  }

  /// 是否**入段 3 语句池**（= 发射 marker）：RETURN 入池；RETURNF / IF 族 / SELECTCASE 族只发
  /// 指令、不写池（`ErbProgramCompiler.kt:1324-1394` 的 `marker(s)` 分派面）。
  pub fn pooled(&self) -> bool {
    matches!(
      self,
      SBody::Print { .. }
        | SBody::Assign { .. }
        | SBody::Return { .. }
        | SBody::Plain { .. }
        | SBody::Data { .. }
        | SBody::DataList { .. }
        | SBody::EndBlock { .. }
        | SBody::PrintData { .. }
    )
  }

  /// 块结构语句（SIF 之后不允许出现，`FunctionIdentifier.cs:3049-3052` FuncCanNotAfterSif；
  /// 本侧判据是 `BlockRole != NONE`，SELECTCASE 族四条全为 OPEN/BRANCH/CLOSE）。
  ///
  /// d-8a：循环的六个**块词**（FOR/NEXT/REND/WHILE/WEND/DO/LOOP）也带 0x10（原版
  /// flag=21/23/49/55，`ErbProgramCompiler.kt:1193-1195`），判为块；**BREAK/CONTINUE 不判**
  /// —— BlockTable 四张表都不含它们（`FunctionCode.kt:537-575`，parentOf 只有
  /// REND/NEXT/WEND/LOOP）⇒ `role = NONE` ⇒ `SIF cond / BREAK` 合法（Kotlin
  /// `s.role != BlockRole.NONE` 判据不命中）。
  pub fn is_block(&self) -> bool {
    matches!(
      self,
      SBody::If { .. }
        | SBody::ElseIf { .. }
        | SBody::Else
        | SBody::EndIf
        | SBody::Select { .. }
        | SBody::Case { .. }
        | SBody::CaseElse
        | SBody::EndSelect
        | SBody::For { .. }
        | SBody::Next
        | SBody::While { .. }
        | SBody::Wend
        | SBody::Do
        | SBody::Loop { .. }
        // `$标签` 行：SIF 后是标签行 = 原版 LabelCanNotAfterSif（`FunctionIdentifier.cs:3058-3061`，
        // Kotlin run() 主循环 `s is GotoLabelStmt -> throw`）。GOTO 语句本身 role=NONE
        // （BlockTable 不含）⇒ SIF 后合法，不判。
        | SBody::GotoLabel { .. }
    )
  }
}

#[derive(Debug, Clone)]
pub struct SStmt {
    pub line: i32,
    /// 逻辑行原文（= 段 3 `Stmt.raw` 指向的串；合成收尾 `RESULT = 0` 由后端自己造）。
    pub raw: String,
    pub body: Option<SBody>,
}

/// 一个源函数（标签 → 语句序列）。
#[derive(Debug, Clone)]
pub struct Unit {
    /// 大写键（`Symbols` 的查找口径）。
    pub name: String,
    pub arity: i32,
    /// 形参默认值（**按形参位**，`None` = 该位无默认或默认不是可注入字面量）。
    /// 只用于 `padOmittedArgs`（`ErbProgramCompiler.kt:2123-2140`）的编译期补位。
    pub defaults: Vec<Option<Expr>>,
    pub is_method: bool,
    pub returns_float: bool,
    /// `#FUNCTIONS`（字符串返回的方法）：表达式位降级走 `_CALL` 的 b bit28 + 字符串哨兵。
    pub returns_str: bool,
    pub line: i32,
    pub stmts: Vec<SStmt>,
    /// 非本批族的语句条数（> 0 ⇒ 本函数不可覆盖）。
    pub unsupported: usize,
    /// 参数构造返回 `Skip` 的语句条数（FORM 子词一类「本版不量」的形态，不并入 unsupported）。
    pub form_skips: usize,
    /// 函数级私有 `#DIM` / `#DIMS` 声明的名字 → 类型（只看**紧跟在标签行之后**的 `#` 行，
    /// 与 `ErbLoader` 的挂载口径一致）。只用于 `SELECTCASE` 目标的字符串定向 ——
    /// 表达式侧的符号层仍是 P2-4e。
    pub local_vars: HashMap<String, OperandType>,
    /// 未覆盖语句按「语句类/语句码」计数（`ERATW_STMT_CLASSES=1` 时闸打印分布，供下一棒排期）。
    pub classes: HashMap<String, usize>,
    /// `CASE` 参数解析失败的样本（行号 + 原文，每函数至多 32 条，供排期定位）。
    pub case_fails: Vec<(i32, String)>,
}

/// 语料级（ERH + 各函数私有之外的）`#DIM` 声明表：只用于 `SELECTCASE` 目标定向，
/// 不进表达式解析（避免改变既有表达式通道口径）。
#[derive(Debug, Clone, Default)]
pub struct DeclTypes {
    vars: HashMap<String, OperandType>,
    /// `#DIM[S] CONST NAME = <字面量>` 的**字面量**值（名字大写 → 字面量表达式）。
    /// 只收整数（含 `0x`）与引号串；`(1 << X) - 1` 这类复合表达式记不到，留给 TODO(verify)。
    /// 用途：形参默认值是**常量名**时补位（判例 `K17_ABL_RT_EX(ARG:2 = K17C_ID)`）。
    consts: HashMap<String, Expr>,
}

impl DeclTypes {
    /// 扫语料根下全部 `*.erh` 的 `#DIM` / `#DIMS` 声明（ERH 的作用域是全局）。
    pub fn scan(root: &Path) -> DeclTypes {
        let mut out = DeclTypes::default();
        let mut files: Vec<PathBuf> = Vec::new();
        walk_ext(root, &mut files, "erh");
        files.sort();
        for f in &files {
            let Ok(bytes) = fs::read(f) else {
                continue;
            };
            for line in read_all_lines(&bytes) {
                if let Some((name, ty)) = parse_dim_decl(&line) {
                    // 同名多声明（不同 ERH 重复）以「有 STR 即 STR」为准，与装载期「先声明者胜」
                    // 不冲突：这里只做定向提示，冲突时让字符串分支继续可用。
                    let e = out.vars.entry(name).or_insert(ty);
                    if ty == OperandType::Str {
                        *e = OperandType::Str;
                    }
                }
                if let Some((name, val)) = parse_const_decl(&line) {
                    out.consts.entry(name).or_insert(val);
                }
            }
        }
        out
    }

    pub fn get(&self, name: &str) -> Option<OperandType> {
        self.vars.get(&name.to_uppercase()).copied()
    }

    /// `#DIM CONST` 的**字面量**值（名字大小写不敏感）。
    pub fn konst(&self, name: &str) -> Option<&Expr> {
        self.consts.get(&name.to_uppercase())
    }
}

/// `#DIM[S] CONST NAME = <字面量>` →（名字大写, 字面量）。只认整数 / 引号串 /
/// `0x` 十六进制；`;` 之后的行内注释剥掉（引号内的 `;` 不算注释）。
fn parse_const_decl(line: &str) -> Option<(String, Expr)> {
    let body = line.trim_start();
    let rest = body.strip_prefix('#')?;
    let kw_end = rest.find(|c: char| c == ' ' || c == '\t')?;
    let kw = rest[..kw_end].to_uppercase();
    if !matches!(kw.as_str(), "DIM" | "DIMS" | "DIMF") {
        return None;
    }
    let tail = &rest[kw_end..];
    // `CONST` 必须是修饰词之一（`#DIM CONST A = 3` / `#DIMS CONST A = "x"`）。
    let upper = tail.to_uppercase();
    if !upper.split(|c: char| c == ' ' || c == '\t').any(|t| t == "CONST") {
        return None;
    }
    let eq = find_unquoted(tail, '=')?;
    let (name, val) = {
        let left = tail[..eq].trim();
        // 名字 = 左段最后一个 token（跳过 CONST / CHARADATA 等修饰词）。
        let name = left.rsplit(|c: char| c == ' ' || c == '\t').next()?.to_string();
        let name: String = name
            .chars()
            .take_while(|c| !matches!(c, ',' | '=' | '(' | ')'))
            .collect();
        if name.is_empty() {
            return None;
        }
        let rhs = literal_rhs(&tail[eq + 1..])?;
        (name.to_uppercase(), rhs)
    };
    Some((name, val))
}

/// 引号外的第一个 `ch`。
fn find_unquoted(s: &str, ch: char) -> Option<usize> {
    let mut in_q: Option<char> = None;
    for (i, c) in s.char_indices() {
        match in_q {
            Some(q) => {
                if c == q {
                    in_q = None;
                }
            }
            None => {
                if c == '"' || c == '\'' {
                    in_q = Some(c);
                } else if c == ch {
                    return Some(i);
                }
            }
        }
    }
    None
}

/// 右侧字面量：引号串 → `StrLiteral`（剥行内 `;` 注释与尾部空白）；整数（含 `0x`）→
/// `IntLiteral`；其余（复合表达式 / 未知名）→ `None`。
fn literal_rhs(rhs: &str) -> Option<Expr> {
    let rhs = rhs.trim_start();
    if rhs.starts_with('"') || rhs.starts_with('\'') {
        let q = rhs.chars().next()?;
        let inner = &rhs[1..];
        let end = inner.find(q)?;
        return Some(Expr::StrLiteral(inner[..end].to_string()));
    }
    // 非引号 RHS：`;` 起算注释（整数字面量里不会出现 `;`）。
    let rhs = rhs.split(';').next().unwrap_or(rhs).trim();
    if let Some(hex) = rhs.strip_prefix("0x").or_else(|| rhs.strip_prefix("0X")) {
        return i64::from_str_radix(hex.trim(), 16).ok().map(Expr::IntLiteral);
    }
    if rhs.contains('.') || rhs.contains('e') || rhs.contains('E') {
        return None;
    }
    rhs.parse::<i64>().ok().map(Expr::IntLiteral)
}

/// `#DIM` / `#DIMS` / `#DIMF` 声明行 →（变量名大写, 类型）。
///
/// 语法口径（`ErbLoader.cs` 的 `#DIM` 分支）：关键字后可有 `CONST` / `CHARADATA` /
/// `SAVEDATA` / `REF` / `DYNAMIC` 修饰词，变量名是其后第一个标识符；`#DIMS` = 字符串、
/// `#DIMF` = 浮点、`#DIM` = 整数。语料实测只有这三种关键字（20,550 / 7,315 / 2）。
fn parse_dim_decl(line: &str) -> Option<(String, OperandType)> {
    let body = line.trim_start();
    let rest = body.strip_prefix('#')?;
    let mut it = rest.split(|c: char| c == ' ' || c == '\t');
    let kw = it.next()?.to_uppercase();
    let ty = match kw.as_str() {
        "DIM" => OperandType::Int,
        "DIMS" => OperandType::Str,
        "DIMF" => OperandType::Float,
        _ => return None,
    };
    for tok in it {
        if tok.is_empty() {
            continue;
        }
        let up = tok.to_uppercase();
        if matches!(up.as_str(), "CONST" | "CHARADATA" | "SAVEDATA" | "REF" | "DYNAMIC") {
            continue;
        }
        let name: String = tok
            .chars()
            .take_while(|c| !matches!(c, ',' | '=' | ':' | ';' | '\'' | '('))
            .collect();
        if name.is_empty() {
            return None;
        }
        // 变量名可能是宏展开前的裸标识符；全角字符也照收（语料有日文名）。
        if !name.chars().next().map(|c| c.is_alphanumeric() || c == '_' || c as u32 > 0x2000).unwrap_or(false) {
            return None;
        }
        return Some((name.to_uppercase(), ty));
    }
    None
}

impl Unit {
    /// 本批可覆盖 = 没有本批不支持的语句。
    pub fn covered(&self) -> bool {
        self.unsupported == 0
    }

    /// 本批族语句条数（可执行语句，含只发指令不写池的结构语句）。
    pub fn supported(&self) -> usize {
        self.stmts.iter().filter(|s| s.body.is_some()).count()
    }

    /// 入池语句条数（= marker 条数，不含合成收尾 `RESULT = 0`）。
    pub fn pooled(&self) -> usize {
        self.stmts
            .iter()
            .filter(|s| s.body.as_ref().map(|b| b.pooled()).unwrap_or(false))
            .count()
    }
}

/// `CSV/_Rename.csv` 的改名表（键 `[[原名]]` → 新名）。语义权威 = `RenameDictionary.kt:42-54`：
/// 逐行 `值 , 原名`（逗号分隔**恰好两段**才收），`;` 起头的行跳过，解码走 [`read_all_lines`]
/// 的三档（BOM 五族 / 严格 UTF-8 / CP932 回落），与全量侧 `loadRenameDic` 同源。
/// 找不到文件 → 空表（= 原版「没有改名表」的同一形态，不抛错）。
fn load_rename_dic(root: &Path) -> Vec<(String, String)> {
    let mut cands: Vec<PathBuf> = vec![root.join("CSV").join("_Rename.csv")];
    if let Some(parent) = root.parent() {
        cands.push(parent.join("CSV").join("_Rename.csv"));
    }
    for c in &cands {
        let Ok(bytes) = fs::read(c) else {
            continue;
        };
        let mut out: Vec<(String, String)> = Vec::new();
        for line in read_all_lines(&bytes) {
            let t = line.trim_start_matches('\u{feff}').trim();
            if t.is_empty() || t.starts_with(';') {
                continue;
            }
            let parts: Vec<&str> = t.split(',').collect();
            if parts.len() == 2 {
                let name = parts[1].trim();
                if !name.is_empty() {
                    out.push((format!("[[{name}]]"), parts[0].trim().to_string()));
                }
            }
        }
        // 长键先替换，避免一个键是另一个键的前缀时吃掉边界。
        out.sort_by_key(|(k, _)| std::cmp::Reverse(k.chars().count()));
        return out;
    }
    Vec::new()
}

/// 语料 → 函数清单。`root` 必须指到 `ERB` 子树（指到游戏根会把教程 ERB 一起扫进来）。
pub fn collect(
    root: &Path,
    funcs: &FunctionTables,
    ops: &OpcodeTable,
    cfg: &LexerConfig,
) -> Result<Vec<Unit>, String> {
    let mut files: Vec<PathBuf> = Vec::new();
    walk(root, &mut files);
    files.sort_by(|a, b| rel_of(root, a).cmp(&rel_of(root, b)));
    let loose = LooseTables::from_tables(funcs);
    let parser = StmtParser::new(funcs).with_lexer_config(cfg.clone());
    // 改名表（`CSV/_Rename.csv`）：替换在**读行层**（原版 `EraStreamReader.cs:106-119` 的
    // `useRename`；口径 = `RenameDictionary.kt:42-54`），词法器永远看不到 `[[`。
    let rename = load_rename_dic(root);
    let mut all: Vec<Unit> = Vec::new();
    for f in &files {
        let rel = rel_of(root, f);
        let bytes = fs::read(f).map_err(|e| format!("读 {rel} 失败: {e}"))?;
        let mut lines = read_all_lines(&bytes);
        if !rename.is_empty() {
            for l in lines.iter_mut() {
                if l.contains("[[") {
                    for (k, v) in &rename {
                        if l.contains(k.as_str()) {
                            *l = l.replace(k.as_str(), v);
                        }
                    }
                }
            }
        }
        let mut reader = LogicalLineReader::with_config(lines, &rel, cfg.clone(), Vec::new());
        let mut cur: Option<Unit> = None;
        // `#` 行只归属紧跟在标签行之后的位置（原版 `ErbLoader.cs:415-424`：
        // logicalLine2 必须仍是标签行）；`$` 行与普通代码行都会让它失去作用对象。
        let mut sharp_attach = false;
        loop {
            let line = match reader.read_logical_line() {
                Ok(Some(l)) => l,
                Ok(None) => break,
                Err(e) => return Err(format!("{rel}: {e}")),
            };
            match line.kind {
                LineKind::FunctionLabel => {
                    if let Some(u) = cur.take() {
                        all.push(u);
                    }
                    cur = Some(new_unit(&line.content, line.line_no));
                    sharp_attach = true;
                }
                LineKind::Sharp => {
                    if let Some(u) = cur.as_mut() {
                        if sharp_attach {
                            apply_sharp(u, &line.content);
                        }
                    }
                }
                LineKind::GotoLabel => {
                    sharp_attach = false;
                    // d-8b-1：`$标签` 行进语句流（`GotoLabelStmt` 是 Kotlin statements 的一员，
                    // `defineLabel` 在编译面消费它）；rec 构造恒 Ok（`parse_logical_line`
                    // 对 GotoLabel 直接投影类名，无失败路径）。
                    if let Some(u) = cur.as_mut() {
                        match parser.parse_logical_line(&line.content, line.kind, line.line_no) {
                            Ok(rec) => push_stmt(u, &rec, &line.content, line.line_no, &loose, funcs, ops, cfg),
                            Err(_) => note_unsupported(u, "解析失败", "-"),
                        }
                    }
                }
                LineKind::Code => {
                    sharp_attach = false;
                    let Some(u) = cur.as_mut() else {
                        continue;
                    };
                    match parser.parse_logical_line(&line.content, line.kind, line.line_no) {
                        Ok(rec) => push_stmt(u, &rec, &line.content, line.line_no, &loose, funcs, ops, cfg),
                        Err(_) => note_unsupported(u, "解析失败", "-"),
                    }
                }
            }
        }
        if let Some(u) = cur.take() {
            all.push(u);
        }
    }
    Ok(all)
}

fn walk(dir: &Path, out: &mut Vec<PathBuf>) {
    walk_ext(dir, out, "erb");
}

/// 只收指定扩展名（ignoreCase）的普通文件；目录照样递归。
fn walk_ext(dir: &Path, out: &mut Vec<PathBuf>, want: &str) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(ft) = entry.file_type() else {
            continue;
        };
        if ft.is_dir() {
            walk_ext(&path, out, want);
            continue;
        }
        let hit = path
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.eq_ignore_ascii_case(want))
            .unwrap_or(false);
        if ft.is_file() && hit {
            out.push(path);
        }
    }
}

fn rel_of(root: &Path, p: &Path) -> String {
    p.strip_prefix(root)
        .unwrap_or(p)
        .to_string_lossy()
        .replace('\\', "/")
}

/// `@NAME` / `@NAME(A, B$)` → [`Unit`]（名大写、形参个数按顶层逗号段数）。
fn new_unit(content: &str, line: i32) -> Unit {    let rest = content.trim_start();
    let rest = rest.strip_prefix('@').unwrap_or(rest);
    let mut name_end = 0;
    let bytes: Vec<char> = rest.chars().collect();
    while name_end < bytes.len() && !is_ident_separator(bytes[name_end]) {
        name_end += 1;
    }
    let name = rest.chars().take(name_end).collect::<String>().to_uppercase();
    let after: String = rest.chars().skip(name_end).collect();
    let body = param_body(&after);
    let arity = body
        .as_deref()
        .map(|b| split_top_level_segments(b).iter().filter(|s| !s.trim().is_empty()).count() as i32)
        .unwrap_or(0);
    let defaults = body
        .as_deref()
        .map(|b| split_top_level_segments(b).iter().map(|s| default_of_param(s.trim())).collect())
        .unwrap_or_default();
    Unit {
        name,
        arity,
        defaults,
        is_method: false,
        returns_float: false,
        returns_str: false,
        line,
        stmts: Vec::new(),
        unsupported: 0,
        form_skips: 0,
        local_vars: HashMap::new(),
        classes: HashMap::new(),
        case_fails: Vec::new(),
    }
}

/// 标签行 → 形参表**正文**（不含括号）。两种声明形态都接：
/// `@F(A, B)` 的括号式，与 `@F,A,B` 的**逗号式**（`顔絵表示.ERB:78` 的
/// `@SPTALK,CID,表情="",…` 就没有括号）。
fn param_body(after: &str) -> Option<String> {
    let t = after.trim_start();
    if let Some(rest) = t.strip_prefix('(') {
        let chars: Vec<char> = rest.chars().collect();
        let mut depth = 0i32;
        let mut quote: Option<char> = None;
        let mut prev = '\0';
        for (i, &c) in chars.iter().enumerate() {
            if let Some(q) = quote {
                if c == q && prev != '\\' {
                    quote = None;
                }
                prev = c;
                continue;
            }
            match c {
                '"' | '\'' => quote = Some(c),
                '(' | '[' => depth += 1,
                ')' | ']' => {
                    if depth == 0 {
                        return Some(chars[..i].iter().collect());
                    }
                    depth -= 1;
                }
                _ => {}
            }
            prev = c;
        }
        return Some(rest.to_string());
    }
    t.strip_prefix(',').map(|r| r.to_string())
}

/// 顶层逗号切片（跳过引号内与括号/中括号内）。
fn split_top_level_segments(body: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for c in body.chars() {
        if let Some(q) = quote {
            cur.push(c);
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => {
                quote = Some(c);
                cur.push(c);
            }
            '(' | '[' => {
                depth += 1;
                cur.push(c);
            }
            ')' | ']' => {
                depth -= 1;
                cur.push(c);
            }
            ',' if depth == 0 => {
                out.push(std::mem::take(&mut cur));
            }
            _ => cur.push(c),
        }
        prev = c;
    }
    out.push(cur);
    out
}

/// 形参默认值（`@F(A, B = 0, C$ = "x")`）→ 按形参位的 `Option<Expr>`。
///
/// 只认**可注入字面量**：整数字面量 → `IntLiteral`，引号串 → `StrLiteral`，**常量名**（裸
/// 标识符）→ `VarRef{is_const}`，留到补位时用 `DeclTypes::konst` 折成字面量（判例
/// `K17_ABL_RT_EX(ARG:0 = 0, ARG:1 = 0, ARG:2 = K17C_ID)`：基线补位到 argc=3 并发
/// `_SET_INT a=7 b=<常量池>`）；浮点默认值**刻意不注入**（`ErbProgramCompiler.kt:2117-2121`：
/// 本侧实参元数据只有 int/str 两桶，浮点默认在编译期补位会抛求值异常，留给运行期 `ARGF`
/// 绑定）；其余（复合表达式、无法判定）记 `None`，不参与补位 —— 与 Kotlin 的
/// `injectable(i)` 同口径。
fn default_of_param(seg: &str) -> Option<Expr> {
    // 段内第一个 `=` 之后才是默认值（形参名可有 `:N` 维度、`$` 串尾）。
    let eq = seg.find('=')?;
    let rhs = seg[eq + 1..].trim();
    if rhs.is_empty() {
        return None;
    }
    if (rhs.starts_with('"') && rhs.ends_with('"')) || (rhs.starts_with('\'') && rhs.ends_with('\'')) {
        if rhs.chars().count() < 2 {
            return None;
        }
        // 引号内按 **lexer 的转义表** 解（`ErbLexer::read_string`，`lexer.rs:982-1001`）：
        // `\s`→空格 / `\S`→全角空格 / `\t`→tab / `\n`→换行 / `\`+换行→吞 / `\`+其它→原字符。
        // 之前只剥引号不解转义 ⇒ 默认值 `"\n"` 落池是字面反斜杠+n 两字符，基线是换行符
        // （d-6c 实证 `CALL PRINT_BREAK` 的 `ARGS = "\n"` 补位：strings[598]="\n" vs 预测 "\\n"）。
        let inner: Vec<char> = rhs.chars().skip(1).take(rhs.chars().count() - 2).collect();
        let mut buf = String::with_capacity(inner.len());
        let mut i = 0usize;
        while i < inner.len() {
            let c = inner[i];
            if c == '\\' {
                match inner.get(i + 1) {
                    None => break,
                    Some('s') => buf.push(' '),
                    Some('S') => buf.push('\u{3000}'),
                    Some('t') => buf.push('\t'),
                    Some('n') => buf.push('\n'),
                    Some(&'\n') => {}
                    Some(&e) => buf.push(e),
                }
                i += 2;
                continue;
            }
            buf.push(c);
            i += 1;
        }
        return Some(Expr::StrLiteral(buf));
    }
    // 浮点默认值不补位（见本函数 KDoc）。判据 = **浮点字面量形态**（`2.5` / `1e3` /
    // `2.5E-1`），不是「含 e/E 字符」—— 常量名（`C_YELLOW`/`REQUIRED_LOVE`）里大写 E
    // 很常见，按字符判会把它们整个判成浮点、默认值不注入 ⇒ 补位退化成 0（d-6c 实证
    // `CALL COND_COLORMESSAGE(x, y)` 的 `L_COLOR = C_YELLOW` 位补成 0，基线是 0xFFFF00）。
    // Kotlin 同位判据 = 解析产物 `!is FloatLiteral`（`ErbProgramCompiler.kt:2143`），对齐。
    let looks_float = {
        let core = rhs.strip_prefix('-').or_else(|| rhs.strip_prefix('+')).unwrap_or(rhs);
        let (mantissa, exp) = match core.find(|c| c == 'e' || c == 'E') {
            Some(i) => (&core[..i], Some(&core[i + 1..])),
            None => (core, None),
        };
        let has_dot = mantissa.contains('.');
        let mantissa_ok = !mantissa.is_empty()
            && mantissa.chars().all(|c| c.is_ascii_digit() || c == '.')
            && has_dot;
        let exp_ok = match exp {
            None => true,
            Some(e) => {
                let e = e.strip_prefix('-').or_else(|| e.strip_prefix('+')).unwrap_or(e);
                !e.is_empty() && e.chars().all(|c| c.is_ascii_digit())
            }
        };
        mantissa_ok && exp_ok
    };
    if looks_float {
        return None;
    }
    if let Some(hex) = rhs.strip_prefix("0x").or_else(|| rhs.strip_prefix("0X")) {
        if let Ok(v) = i64::from_str_radix(hex.trim(), 16) {
            return Some(Expr::IntLiteral(v));
        }
    }
    if let Some(n) = rhs.parse::<i64>().ok().map(Expr::IntLiteral) {
        return Some(n);
    }
    // 裸标识符 = 常量名（`ARG:2 = K17C_ID`）：只留名字，补位时再折值。
    let mut chars = rhs.chars();
    let first = chars.next()?;
    if first.is_alphabetic() || first == '_' {
        let all_ident = rhs.chars().all(|c| c.is_alphanumeric() || c == '_' || c as u32 > 0x2000);
        if all_ident {
            return Some(Expr::VarRef {
                name: rhs.to_string(),
                indices: Vec::new(),
                is_no_arg: true,
                ty: OperandType::Int,
                is_const: true,
                sub_key: None,
            });
        }
    }
    None
}

/// 记一条未覆盖语句（按「语句类/语句码」归桶，供排期读数）。
fn note_unsupported(u: &mut Unit, class: &str, code: &str) {
    u.unsupported += 1;
    let key = if code.is_empty() || code == "__NULL__" { class.to_string() } else { format!("{class}/{code}") };
    *u.classes.entry(key).or_insert(0) += 1;
}

/// `Symbols.IDENT_TERMINATORS`（标签名遇到即止）。
fn is_ident_separator(c: char) -> bool {
    matches!(c, ' ' | '\t' | '(' | ')' | '[' | ']' | ',' | ':' | '\'' | '"' | ';' | '$' | '@')
}

/// `#FUNCTION` / `#FUNCTIONS` / `#FUNCTIONF`（`LogicalLineParser.cs:151-213`）。
fn apply_sharp(u: &mut Unit, content: &str) {
    let body = content.trim_start();
    let Some(rest) = body.strip_prefix('#') else {
        return;
    };
    let kw = rest
        .split(|c: char| c == ' ' || c == '\t')
        .next()
        .unwrap_or("")
        .to_uppercase();
    match kw.as_str() {
        "FUNCTION" => u.is_method = true,
        "FUNCTIONS" => {
            u.is_method = true;
            u.returns_str = true;
        }
        "FUNCTIONF" => {
            u.is_method = true;
            u.returns_float = true;
        }
        _ => {}
    }
    // 私有 `#DIM` / `#DIMS` 声明：只记「函数内声明的名字 → 类型」，供 SELECTCASE 目标定向。
    if let Some((name, ty)) = parse_dim_decl(content) {
        u.local_vars.insert(name, ty);
    }
}

/// 一条语句记录 → AST（本批两族；其余计 unsupported）。
fn push_stmt(
    u: &mut Unit,
    rec: &crate::stmt::StmtRecord,
    raw: &str,
    line_no: i32,
    loose: &LooseTables,
    funcs: &FunctionTables,
    ops: &OpcodeTable,
    cfg: &LexerConfig,
) {
    // `SharpStmt` / `FuncLabelStmt` / `GotoLabelStmt` 不产生指令（`ErbProgramCompiler.kt:1276-1277`）。
    if matches!(rec.class.as_str(), "SharpStmt" | "FuncLabelStmt") {
        return;
    }
    if rec.class == "GotoLabelStmt" {
        // `$标签` 行（d-8b-1）：rec 不带名字（extra="-"），名字从逻辑行原文剥——
        // `raw = "$TURN_START"` / `"$ TURN_START"`（`$` 后空白由 lexer 自动跳，R5 样本 6）。
        // Kotlin `defineLabel` 的 key = `s.name.uppercase()`（lexer 已剥 `$`）。
        let name = raw.trim_start().trim_start_matches('$').trim().to_uppercase();
        u.stmts.push(SStmt {
            line: line_no,
            raw: raw.to_string(),
            body: Some(SBody::GotoLabel { name }),
        });
        return;
    }
    if rec.class == "PrintStmt" {
        if let Some(spec) = PrintSpec::parse(&rec.code) {
            // 参数类型必须按「`PRINT` 家族入口」分派，不能把 `spec.arg_type`
            //（`FORM_STR_NULLABLE` / `STR_NULLABLE` / `STR_EXPRESSION`）直接喂给 `build_ast`：
            // 后者只认 `"PRINT"` 与 `"SP_PRINTV"` 两个入口（样式由语句名后缀决定，见
            // `args::print_ast`），其余一律 `SBuild::Fail` —— 会把全语料 128 万条 PRINT
            // 全判成未覆盖（d-5 收口时的 50.0% 语句面就是这么来的）。
            match args::build_ast(&rec.code, "PRINT", &rec.arg_text, None, line_no, loose, cfg) {
                SBuild::Ok(arg) => {
                    u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: Some(SBody::Print { spec, arg }) });
                    return;
                }
                // `Skip` = 本版不量（FORM 子词一类）：单独计数，不当「不支持」。
                SBuild::Skip => {
                    u.form_skips += 1;
                    u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
                    return;
                }
                SBuild::Fail => {}
            }
        }
        note_unsupported(u, &rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
        return;
    }
    if rec.class == "AssignStmt" {
        let op = rec.extra.strip_prefix("op=").unwrap_or(&rec.extra);
        let assign = AssignInfo { dest_text: &rec.dest_text, op };
        // 赋值族的参数类型恒 `SP_SET`（`SET` 是解析器伪码，不按 `funcodes` 查表）。
        if ops.alias("SET").is_none() {
            note_unsupported(u, &rec.class, &rec.code);
            u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
            return;
        }
        match args::build_ast("SET", "SP_SET", &rec.arg_text, Some(&assign), line_no, loose, cfg) {
            SBuild::Ok(arg) => {
                u.stmts.push(SStmt {
                    line: line_no,
                    raw: raw.to_string(),
                    body: Some(SBody::Assign { op: op.to_string(), arg }),
                });
            }
            _ => {
                note_unsupported(u, &rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
            }
        }
        return;
    }
    if matches!(rec.class.as_str(), "IfStmt" | "ElseIfStmt" | "ElseStmt" | "EndIfStmt") {
        // IF 族**只发指令、不入池**（`ErbProgramCompiler.kt:1276-1299` 的 compileIf/…/compileEndIf
        // 没有一个走 `marker(s)`），所以这里只把条件表达式留进 AST。
        let body = match rec.class.as_str() {
            "IfStmt" => args::int_expr_ast(&rec.arg_text, line_no, loose, cfg)
                .map(|cond| SBody::If { cond, single: rec.code.eq_ignore_ascii_case("SIF") }),
            "ElseIfStmt" => {
                args::int_expr_ast(&rec.arg_text, line_no, loose, cfg).map(|cond| SBody::ElseIf { cond })
            }
            "ElseStmt" => Some(SBody::Else),
            _ => Some(SBody::EndIf),
        };
        match body {
            Some(b) => u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: Some(b) }),
            None => {
                note_unsupported(u, &rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
            }
        }
        return;
    }
    if matches!(rec.class.as_str(), "SelectCaseStmt" | "CaseStmt" | "CaseElseStmt" | "EndSelectStmt") {
        // SELECTCASE 族同样**只发指令、不入池**（`ErbProgramCompiler.kt:1517-1695`）。
        let body = match rec.class.as_str() {
            "SelectCaseStmt" => args::expression_ast("SELECTCASE", &rec.arg_text, line_no, loose, cfg)
                .map(|target| SBody::Select { target }),
            "CaseStmt" => match args::parse_case_arg(&rec.arg_text, line_no, loose, cfg) {
                Ok(list) if !list.is_empty() => Some(SBody::Case { terms: list }),
                Ok(_) => None,
                Err(_) => {
                    // 留样本给排期读数（`ERATW_STMT_CLASSES=1` 时打印），不静默吞掉。
                    if u.case_fails.len() < 32 {
                        u.case_fails.push((line_no, rec.arg_text.clone()));
                    }
                    None
                }
            },
            "CaseElseStmt" => Some(SBody::CaseElse),
            _ => Some(SBody::EndSelect),
        };
        match body {
            Some(b) => u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: Some(b) }),
            None => {
                note_unsupported(u, &rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
            }
        }
        return;
    }
    if rec.class == "ReturnStmt" {
        match args::build_ast("RETURN", "INT_ANY", &rec.arg_text, None, line_no, loose, cfg) {
            SBuild::Ok(arg) => {
                let values = match &arg.arg {
                    SArg::ExprArray(v) => v.clone(),
                    _ => {
                        note_unsupported(u, &rec.class, &rec.code);
                        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
                        return;
                    }
                };
                u.stmts.push(SStmt {
                    line: line_no,
                    raw: raw.to_string(),
                    body: Some(SBody::Return { values, arg }),
                });
            }
            _ => {
                note_unsupported(u, &rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
            }
        }
        return;
    }
    if rec.class == "ReturnFStmt" && rec.code.eq_ignore_ascii_case("RETURNF") {
        // RETURNFORM（FORM 串展开）归 PRINT 族，本批不覆盖。
        match args::opt_expr_ast(&rec.arg_text, line_no, loose, cfg) {
            Ok(value) => u.stmts.push(SStmt {
                line: line_no,
                raw: raw.to_string(),
                body: Some(SBody::ReturnF { value }),
            }),
            Err(()) => {
                note_unsupported(u, &rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
            }
        }
        return;
    }
    // 循环族（d-8a，`ErbProgramCompiler.kt:1286-1310` 分派 + `:1741-1943` 七个 compile*）：
    // 全部**只发指令不入池**；FOR/REPEAT 在 `for_next_terms` 完成结构化与 REPEAT 改写。
    // RESTART 等其余 FlowStmt 仍落 unsupported（本棒只接 BREAK/CONTINUE）。
    if rec.class == "ForStmt" {
        match args::for_next_terms(&rec.code, &rec.arg_text, line_no, loose, cfg) {
            Ok(Some((cnt, start, end, step))) => {
                u.stmts.push(SStmt {
                    line: line_no,
                    raw: raw.to_string(),
                    body: Some(SBody::For { cnt, start, end, step }),
                });
                return;
            }
            // FORM 子词一类「本版不量」：单独计数，不当「不支持」。
            Ok(None) => {
                u.form_skips += 1;
                u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
                return;
            }
            Err(()) => {}
        }
        note_unsupported(u, &rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
        return;
    }
    if rec.class == "NextStmt" {
        // NEXT/REND 无参数概念（Kotlin `NextStmt` 丢弃 arg_text；`LineParser.kt:305`）。
        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: Some(SBody::Next) });
        return;
    }
    if rec.class == "WhileStmt" {
        match args::int_expr_ast(&rec.arg_text, line_no, loose, cfg) {
            Some(cond) => u.stmts.push(SStmt {
                line: line_no,
                raw: raw.to_string(),
                body: Some(SBody::While { cond }),
            }),
            None => {
                note_unsupported(u, &rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
            }
        }
        return;
    }
    if rec.class == "WendStmt" {
        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: Some(SBody::Wend) });
        return;
    }
    if rec.class == "DoStmt" {
        // DO 无参（零指令，只记体首 pc，`ErbProgramCompiler.kt:1294-1296`）。
        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: Some(SBody::Do) });
        return;
    }
    if rec.class == "LoopStmt" {
        // LOOP 走 INT_EXPRESSION 构造器（`ArgBuilders.intExpression`，`FunctionCode.kt:207`
        // 空参合法）：**空参补 `IntLiteral(0)`**（非 nullable 的省略补位，`:366-374`）——
        // 合成语料实证基线形态 = `_SET_INT(0)` + `_JUMP_IF_TRUE`（恒假单轮出口），**不是**
        // 无条件回边；`compileLoop` 的 `condition == null` 分支因此不可达（R4 §⑤.10 只说对
        // 「语料不可达」，没说「形态是无条件回边」）。`emit_loop` 保留 None 分支为防御。
        let body = if rec.arg_text.trim().is_empty() {
            Some(SBody::Loop { cond: Some(Expr::IntLiteral(0)) })
        } else {
            args::int_expr_ast(&rec.arg_text, line_no, loose, cfg)
                .map(|cond| SBody::Loop { cond: Some(cond) })
        };
        match body {
            Some(b) => u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: Some(b) }),
            None => {
                note_unsupported(u, &rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
            }
        }
        return;
    }
    if rec.class == "JumpStmt" && rec.code.eq_ignore_ascii_case("GOTO") {
        // 静态 `$标签` 跳转（d-8b-1，`STATIC_LABEL_CODES` 只落 GOTO 一个；TRYGOTO/TRYCGOTO
        // 与 FORM 族归 d-8b-2）。目标名 = 参数原文剥 `$` 与空白大写（语料 3,605 条全部
        // `GOTO $X` 形态；Kotlin `labelKey = label.uppercase().trimStart('$')`）。
        let label = rec.arg_text.trim().trim_start_matches('$').trim().to_uppercase();
        if !label.is_empty() {
            u.stmts.push(SStmt {
                line: line_no,
                raw: raw.to_string(),
                body: Some(SBody::Goto { label }),
            });
            return;
        }
        note_unsupported(u, &rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
        return;
    }
    if rec.class == "FlowStmt" && matches!(rec.code.to_uppercase().as_str(), "BREAK" | "CONTINUE") {
        let body = if rec.code.eq_ignore_ascii_case("BREAK") { SBody::Break } else { SBody::Continue };
        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: Some(body) });
        return;
    }
    if matches!(rec.class.as_str(), "CallStmt" | "CallFStmt") {
        // 本批只接**静态裸名**：`CALL` / `CALLF`。TRY 系、`CALLFORM` 系（动态名）、
        // `CALLSHARP`、`CALLF` 的 FORM 变体一律留给 d-6b / d-8b（契约 §6.42.4）。
        let callf = rec.class == "CallFStmt";
        let plain = if callf {
            rec.code.eq_ignore_ascii_case("CALLF")
        } else {
            rec.code.eq_ignore_ascii_case("CALL")
        };
        if plain {
            match args::call_args_ast(&rec.arg_text, line_no, loose, cfg) {
                // 浮点实参走 `evalTempFloatBits`（`_EVAL_FLOAT`，`ErbProgramCompiler.kt:2050-2056`），
                // 位型落整型桶、再按 `_MOV_INT` 归位（见 `stage_args_into`）。
                Ok((name, argv)) => {
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw: raw.to_string(),
                        body: Some(SBody::Call { name, args: argv, callf }),
                    });
                    return;
                }
                Err(_) => {}
            }
        }
        note_unsupported(u, &rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
        return;
    }
    // 普通指令白名单（`SETCOLOR` / `RESETCOLOR` / `TIMES` / `VARSET`）：`compilePlainInstruction`
    // 落在 `marker(s)`，所以指令形状只有一条 marker，语句记录照常入池。参数按 `funcodes` 的
    // `ArgType` 构造（`SP_COLOR` / `VOID` / `SP_TIMES` / `SP_VAR_SET`）。
    if rec.class == "InstructionStmt" {
        let code = rec.code.to_uppercase();
        if PLAIN_INSTR_CODES.contains(&code.as_str()) {
            if let Some(row) = funcs.code_by_name(&code) {
                match args::build_ast(&code, &row.arg_type, &rec.arg_text, None, line_no, loose, cfg) {
                    SBuild::Ok(arg) => {
                        u.stmts.push(SStmt {
                            line: line_no,
                            raw: raw.to_string(),
                            body: Some(SBody::Plain { code, arg }),
                        });
                        return;
                    }
                    SBuild::Skip => {
                        u.form_skips += 1;
                        u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
                        return;
                    }
                    SBuild::Fail => {}
                }
            }
        }
    }
    // 数据节（d-7b + d-7c）：`DataStmt`（`DATA`/`DATAFORM`/**`STRDATA`**）、
    // `DataListStmt`（`DATALIST`/`ENDLIST`）、`EndBlockStmt`（`ENDDATA`）。三者同样落在
    // `marker(s)`，但语句池记录的 tag / 类字段不同（37 带描文本串下标、29/30 无字段），
    // 参数按 `funcodes` 的 `ArgType` 构建。
    if rec.class == "DataStmt" && matches!(rec.code.as_str(), "DATA" | "DATAFORM" | "STRDATA") {
        let code = rec.code.to_uppercase();
        if let Some(row) = funcs.code_by_name(&code) {
            match args::build_ast(&code, &row.arg_type, &rec.arg_text, None, line_no, loose, cfg) {
                SBuild::Ok(arg) => {
                    // `STRDATA` 是 `DataStmt(FunctionCode.STRDATA, "", StrDataArgument(..))`
                    // （`DualPathParityTest.kt:281`）：类字段文本恒空串，目标在参数记录里。
                    // 空串仍要 intern（它是语句串池的一项），不能写成 `NONE_REF`。
                    let text = if code == "STRDATA" { String::new() } else { arg.const_str.clone() };
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw: raw.to_string(),
                        body: Some(SBody::Data { code, text, arg }),
                    });
                    return;
                }
                SBuild::Skip => {
                    u.form_skips += 1;
                    u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
                    return;
                }
                SBuild::Fail => {}
            }
        }
    }
    if rec.class == "DataListStmt" && matches!(rec.code.as_str(), "DATALIST" | "ENDLIST") {
        u.stmts.push(SStmt {
            line: line_no,
            raw: raw.to_string(),
            body: Some(SBody::DataList { code: rec.code.to_uppercase() }),
        });
        return;
    }
    if rec.class == "EndBlockStmt" && rec.code == "ENDDATA" {
        u.stmts.push(SStmt {
            line: line_no,
            raw: raw.to_string(),
            body: Some(SBody::EndBlock { code: rec.code.to_uppercase() }),
        });
        return;
    }
    // 数据节表驱动打印（d-7c）：`PrintDataStmt` 九别名共用 `VAR_INT` 参数，
    // 语句记录 tag 3 / 无类字段 / `code` 保留书写别名（`ErbcWriter.kt:1192` + `:1271`）。
    if rec.class == "PrintDataStmt" {
        let code = rec.code.to_uppercase();
        if let Some(row) = funcs.code_by_name(&code) {
            match args::build_ast(&code, &row.arg_type, &rec.arg_text, None, line_no, loose, cfg) {
                SBuild::Ok(arg) => {
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw: raw.to_string(),
                        body: Some(SBody::PrintData { code, arg }),
                    });
                    return;
                }
                SBuild::Skip => {
                    u.form_skips += 1;
                    u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
                    return;
                }
                SBuild::Fail => {}
            }
        }
    }
    note_unsupported(u, &rec.class, &rec.code);
    u.stmts.push(SStmt { line: line_no, raw: raw.to_string(), body: None });
}

/// `_CALL` 的 b bit28 = 字符串返回标志（`ErbProgramCompiler.kt:3760` `STR_RET_BIT`）。
pub const STR_RET_BIT: i32 = 0x1000_0000;

/// `PrintSpec` → 段 3 `PRINT` 类字段的后缀位（`ErbcWriter.printSpec:1289-1299`）。
pub fn print_bits(spec: &PrintSpec) -> u16 {
    let mut bits = 0u16;
    if spec.is_line_end {
        bits |= 0x001;
    }
    if spec.is_single {
        bits |= 0x002;
    }
    if spec.is_v {
        bits |= 0x004;
    }
    if spec.is_s {
        bits |= 0x008;
    }
    if spec.is_forms {
        bits |= 0x010;
    }
    if spec.is_c {
        bits |= 0x020;
    }
    if spec.is_lc {
        bits |= 0x040;
    }
    if spec.is_k {
        bits |= 0x080;
    }
    if spec.is_d {
        bits |= 0x100;
    }
    if spec.is_n {
        bits |= 0x200;
    }
    bits
}

/// `OperandType` → 线值（`ErbcWriter.operandTypeWire:647-651` 的 `WireEnum.OPERAND_*`）。
fn wire_operand_type(t: OperandType) -> u8 {
    match t {
        OperandType::Int => 0,
        OperandType::Str => 1,
        OperandType::Float => 2,
    }
}

/// 表达式 AST → 段 3 节点（后序 intern：子节点下标恒小于父节点）。
///
/// 行/列取**语句行 + 列 0**：Rust 的 `Expr` 不带源位置，而 Kotlin 的 `Expr` 带解析期行/列。
/// 这是本批的**已知缺口**（表达式结构整体留软档），池往返自证不受影响；要补需把位置从
/// 解析器一路带下来，属 P2-4e 符号层同一批工作量。
fn lower_node(cb: &mut CodeBuilder, e: &Expr, line: i32) -> Result<u32, String> {
    let node = match e {
        Expr::IntLiteral(v) => ExprNode::IntLiteral { value: *v, line, col: 0 },
        Expr::StrLiteral(s) => ExprNode::StrLiteral { value: s.clone(), line, col: 0 },
        Expr::FloatLiteral(f) => ExprNode::FloatLiteral { bits: f.to_bits() as i64, line, col: 0 },
        Expr::NullTerm(is_int) => ExprNode::NullTerm { is_int: *is_int, line, col: 0 },
        Expr::VarRef { name, indices, is_no_arg, ty, is_const, sub_key } => {
            let mut subs = Vec::with_capacity(indices.len());
            for i in indices {
                subs.push(lower_node(cb, i, line)?);
            }
            ExprNode::VarRef {
                name: name.clone(),
                sub_key: sub_key.clone(),
                operand_type: wire_operand_type(*ty),
                is_no_arg: *is_no_arg,
                is_const: *is_const,
                indices: subs,
                line,
                col: 0,
            }
        }
        Expr::KeywordIndexArg { expr, var_name, dim } => ExprNode::KeywordIndexArg {
            expr: lower_node(cb, expr, line)?,
            var_name: var_name.clone(),
            dim: *dim,
            line,
            col: 0,
        },
        Expr::FuncCall { name, args, ty } => {
            let mut list = Vec::with_capacity(args.len());
            for a in args {
                list.push(match a {
                    Some(x) => lower_node(cb, x, line)?,
                    None => NONE_REF,
                });
            }
            ExprNode::FuncCall {
                name: name.clone(),
                operand_type: wire_operand_type(*ty),
                args: list,
                line,
                col: 0,
            }
        }
        Expr::Unary { op, operand } => ExprNode::Unary {
            op: expr::op_enum_name(*op).to_string(),
            operand: lower_node(cb, operand, line)?,
            line,
            col: 0,
        },
        Expr::UnaryAfter { op, operand } => ExprNode::UnaryAfter {
            op: expr::op_enum_name(*op).to_string(),
            operand: lower_node(cb, operand, line)?,
            line,
            col: 0,
        },
        Expr::Binary { op, left, right, ty } => ExprNode::Binary {
            op: expr::op_enum_name(*op).to_string(),
            left: lower_node(cb, left, line)?,
            right: lower_node(cb, right, line)?,
            operand_type: wire_operand_type(*ty),
            line,
            col: 0,
        },
        Expr::Ternary { cond, if_true, if_false, ty } => ExprNode::Ternary {
            cond: lower_node(cb, cond, line)?,
            if_true: lower_node(cb, if_true, line)?,
            if_false: lower_node(cb, if_false, line)?,
            operand_type: wire_operand_type(*ty),
            line,
            col: 0,
        },
        Expr::Form { parts } => {
            let mut out = Vec::with_capacity(parts.len());
            for p in parts {
                out.push(match p {
                    FormPart::Text(t) => IrPart::Text(t.clone()),
                    FormPart::Embedded { expr, conv } => {
                        let ast = lower_node(cb, expr, line)?;
                        let conv = match conv {
                            FormConv::Curly { width, align_left } => IrConv::Curly {
                                width: match width {
                                    Some(w) => Some(lower_node(cb, w, line)?),
                                    None => None,
                                },
                                align_left: *align_left,
                            },
                            FormConv::Percent { width, align_left } => IrConv::Percent {
                                width: match width {
                                    Some(w) => Some(lower_node(cb, w, line)?),
                                    None => None,
                                },
                                align_left: *align_left,
                            },
                            FormConv::YenAt { if_true, if_false } => IrConv::YenAt {
                                if_true: lower_node(cb, if_true, line)?,
                                if_false: lower_node(cb, if_false, line)?,
                            },
                        };
                        IrPart::Embedded { ast, conv }
                    }
                });
            }
            ExprNode::FormString { parts: out, line, col: 0 }
        }
    };
    Ok(cb.intern_stmt_node(node))
}

/// 参数记录：`ArgTag` 由参数形态定（`ErbcWriter.writeArgument:889-1142` 的 47 分支里本批四支）。
///
/// 常量前导照 `constPreamble:709-722`：`hasPayload = isConst || constStr != "" || constInt != 0`，
/// 有载荷才写 `constStr 下标 + constInt`；`isConst` 必然伴随载荷。
fn build_arg(cb: &mut CodeBuilder, line: i32, b: &SBuilt) -> Result<Arg, String> {
    let konst = if b.is_const || !b.const_str.is_empty() || b.const_int != 0 {
        Some((cb.seed_stmt_string(&b.const_str), b.const_int))
    } else {
        None
    };
    let (tag, body) = match &b.arg {
        // `ExpressionArgument(null)`（`ArgBuilders.expression`）：项位写 `NONE_REF`，`isConst` 置位。
        SArg::Expr(None) => (2u8, ArgBody::One(NONE_REF)),
        SArg::Expr(Some(e)) => (2u8, ArgBody::One(lower_node(cb, e, line)?)),
        SArg::PrintV(terms) => {
            let mut items = Vec::with_capacity(terms.len());
            for t in terms {
                items.push(lower_node(cb, t, line)?);
            }
            (33u8, ArgBody::ExprList(items))
        }
        SArg::Set { dest, term, add_const } => {
            let dest = lower_node(cb, dest, line)?;
            let term = match term {
                Some(t) => lower_node(cb, t, line)?,
                None => NONE_REF,
            };
            (36u8, ArgBody::Set { dest, term, add_const: u8::from(*add_const) })
        }
        SArg::SetArray { dest, terms, ints, strs } => {
            let dest = lower_node(cb, dest, line)?;
            let mut exprs = Vec::with_capacity(terms.len());
            for t in terms {
                exprs.push(match t {
                    Some(x) => lower_node(cb, x, line)?,
                    None => NONE_REF,
                });
            }
            let strs = match strs {
                Some(v) => {
                    let mut out = Vec::with_capacity(v.len());
                    for s in v {
                        out.push(cb.seed_stmt_string(s));
                    }
                    Some(out)
                }
                None => None,
            };
            (37u8, ArgBody::SetArray { dest, exprs, ints: ints.clone(), strs })
        }
        // `ExpressionArrayArgument`（`ArgType.INT_ANY`）：tag 3 + `exprListOptWire`。
        SArg::ExprArray(terms) => {
            let mut items = Vec::with_capacity(terms.len());
            for t in terms {
                items.push(match t {
                    Some(x) => lower_node(cb, x, line)?,
                    None => NONE_REF,
                });
            }
            (3u8, ArgBody::ExprList(items))
        }
        // `VoidArgument`（`ErbcWriter.kt:894`）。
        SArg::Void => (1u8, ArgBody::Void),
        // `SpColorArgument`：写侧次序 `r/g/b/rgb`（`ErbcWriter.kt:989-994`），两组互斥。
        SArg::Color { rgb, r, g, b } => {
            let mut idx = [NONE_REF; 4];
            for (k, e) in [r, g, b, rgb].iter().enumerate() {
                if let Some(x) = e {
                    idx[k] = lower_node(cb, x, line)?;
                }
            }
            (22u8, ArgBody::U32x4(idx))
        }
        // `SpTimesArgument`：目标 `ref` + `f64` 位型（写侧 `it.f64`，Rust 侧按位模式存 i64）。
        SArg::Times { dest, bits } => (43u8, ArgBody::Times { dest: lower_node(cb, dest, line)?, value: *bits as i64 }),
        // `SpVarSetArgument`：目标 `ref` + 项 / 起 / 止三个 `internOpt`。
        SArg::VarSet { dest, term, start, end } => {
            let d = lower_node(cb, dest, line)?;
            let mut idx = [NONE_REF; 3];
            for (k, e) in [term, start, end].iter().enumerate() {
                if let Some(x) = e {
                    idx[k] = lower_node(cb, x, line)?;
                }
            }
            (44u8, ArgBody::U32x4([d, idx[0], idx[1], idx[2]]))
        }
        // `PrintDataArgument`（`ArgTag.PRINT_DATA`=10）：单 `internOpt(dest)`，裸写 ⇒ `NONE_REF`
        // 且**不置 `isConst`**（`ErbcWriter.kt:934` + `ArgBuilders.kt:1176-1182`）。
        SArg::PrintData { dest } => {
            let d = match dest {
                Some(e) => lower_node(cb, e, line)?,
                None => NONE_REF,
            };
            (10u8, ArgBody::One(d))
        }
        // `StrDataArgument`（`ArgTag.STR_DATA`=12）：单 `internOpt(dest)`（`ErbcWriter.kt:942`）。
        SArg::StrData { dest } => (12u8, ArgBody::One(lower_node(cb, dest, line)?)),
    };
    Ok(Arg { tag, is_const: b.is_const, konst, body })
}

/// 空参数记录（`VoidArgument`）：`DATALIST` / `ENDLIST` / `ENDDATA` 的 `VOID` 参数
/// （`ErbcWriter.kt:894` 的 `ArgTag.VOID` 记录）。
fn svoid() -> SBuilt {
    SBuilt { is_const: false, const_str: String::new(), const_int: 0, arg: SArg::Void }
}

/// 一条源语句 → 段 3 池（返回语句下标）。**按身份追加、绝不按结构去重**（`Program.addStatement:818`）。
///
/// 字段序照 `ErbcWriter.stmtHead:1262-1275`：`raw` → `code` → 类字段 → 参数记录；串池因此按
/// 「raw / code / 类字段串 / 参数串」的首次出现序增长，与 Kotlin 写侧同序。
pub fn build_stmt(cb: &mut CodeBuilder, s: &SStmt, body: &SBody) -> Result<u32, String> {
    let raw = cb.seed_stmt_string(&s.raw);
    let code = cb.seed_stmt_string(body.code_name());
    let stmt = match body {
        SBody::Print { spec, arg } => {
            let arg_type = cb.seed_stmt_string(&spec.arg_type);
            Stmt {
                tag: 2,
                line: s.line,
                raw,
                code,
                body: StmtBody::Print { arg_type, bits: print_bits(spec), flag: spec.flag },
                arg: Some(build_arg(cb, s.line, arg)?),
            }
        }
        SBody::Assign { op, arg } => {
            // `AssignStmt` 的类字段先 `ref(dest)` 再 `strings.intern(op.name)`（`ErbcWriter:1193-1196`）。
            let dest = match &arg.arg {
                SArg::Set { dest, .. } | SArg::SetArray { dest, .. } => lower_node(cb, dest, s.line)?,
                _ => return Err(format!("赋值族参数形态不是 SpSet/SpSetArray：{}", s.raw)),
            };
            let op = cb.seed_stmt_string(op);
            Stmt {
                tag: 4,
                line: s.line,
                raw,
                code,
                body: StmtBody::Assign { dest, op },
                arg: Some(build_arg(cb, s.line, arg)?),
            }
        }
        // `ReturnStmt`：`stmtHead(StmtTag.RETURN) + exprListOptWire(s.values)`，随后参数记录
        // （`ErbcWriter.kt:1229` + `:896` 的 tag 3）。**类字段先内部值、参数后**（写侧的实序）。
        SBody::Return { values, arg } => {
            let mut nodes = Vec::with_capacity(values.len());
            for v in values {
                nodes.push(match v {
                    Some(e) => lower_node(cb, e, s.line)?,
                    None => NONE_REF,
                });
            }
            Stmt {
                tag: 32,
                line: s.line,
                raw,
                code,
                body: StmtBody::Returns(nodes),
                arg: Some(build_arg(cb, s.line, arg)?),
            }
        }
        // 普通指令（`StmtTag.INSTRUCTION`，无类字段；参数记录随语句形态，`ErbcWriter.kt:1258`）。
        SBody::Plain { code, arg } => Stmt {
            tag: 1,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, arg)?),
        },
        // 数据节单文本（`StmtTag.DATA`=37）：类字段 = 语句串池下标（`ErbcWriter.kt:1146` 的
        // `str(s.text)`），参数记录即 `ExpressionArgument` 的项。
        SBody::Data { code, text, arg } => Stmt {
            tag: 37,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::One(cb.seed_stmt_string(text)),
            arg: Some(build_arg(cb, s.line, arg)?),
        },
        // 数据节列表边界（`StmtTag.DATA_LIST`=29）与块结束（`StmtTag.END_BLOCK`=30）：无字段、
        // 参数 `VoidArgument`（`VOID`）。
        SBody::DataList { code } => Stmt {
            tag: 29,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, &svoid())?),
        },
        SBody::EndBlock { code } => Stmt {
            tag: 30,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, &svoid())?),
        },
        // 数据节表驱动打印（`StmtTag.PRINT_DATA`=3）：**无类字段**（`ErbcWriter.kt:1192`），
        // 参数记录是 `ArgTag.PRINT_DATA` 的单项目标下标；`code` 串保留书写别名原文。
        SBody::PrintData { code, arg } => Stmt {
            tag: 3,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, arg)?),
        },
        SBody::ReturnF { .. }
        | SBody::If { .. }
        | SBody::ElseIf { .. }
        | SBody::Else
        | SBody::EndIf
        | SBody::Select { .. }
        | SBody::Case { .. }
        | SBody::CaseElse
        | SBody::EndSelect
        | SBody::Call { .. }
        // 循环族（d-8a）：结构语句，只发指令不入池（`ErbProgramCompiler.kt:1741-1943`）。
        | SBody::For { .. }
        | SBody::Next
        | SBody::While { .. }
        | SBody::Wend
        | SBody::Do
        | SBody::Loop { .. }
        | SBody::Break
        | SBody::Continue
        // d-8b-1：GOTO 只发 `_JUMP`、`$标签` 行零指令零池记录（`defineLabel:1399-1415`）。
        | SBody::GotoLabel { .. }
        | SBody::Goto { .. } => {
            return Err(format!("{} 只发指令、不入语句池", body.code_name()));
        }
    };
    Ok(cb.add_statement(stmt))
}

/// 非方法帧的合成收尾 `RESULT = 0`（`ErbProgramCompiler.synthAssign:764` + `resultRef:789`）：
/// 行号 `-1`、`raw = "RESULT = 0"`、`RESULT` 必带一个下标 `0`（一维系统变量）。
///
/// 节点构造与 Kotlin 同序：先 `IntLiteral(0)`（下标与右值共用同一节点，`memo` 命中）、
/// 再 `VarRef(RESULT)`；行/列恒 0（`VarRef`/`IntLiteral` 的缺省位置）。
pub fn build_synth_result_zero(cb: &mut CodeBuilder) -> u32 {
    let zero = cb.intern_stmt_node(ExprNode::IntLiteral { value: 0, line: 0, col: 0 });
    let dest = cb.intern_stmt_node(ExprNode::VarRef {
        name: "RESULT".to_string(),
        sub_key: None,
        operand_type: 0,
        is_no_arg: false,
        is_const: false,
        indices: vec![zero],
        line: 0,
        col: 0,
    });
    let raw = cb.seed_stmt_string("RESULT = 0");
    let code = cb.seed_stmt_string("SET");
    let op = cb.seed_stmt_string("ASSIGNMENT");
    cb.add_statement(Stmt {
        tag: 4,
        line: -1,
        raw,
        code,
        body: StmtBody::Assign { dest, op },
        arg: Some(Arg {
            tag: 36,
            is_const: false,
            konst: None,
            body: ArgBody::Set { dest, term: zero, add_const: 0 },
        }),
    })
}

/// 表达式位用户方法调用分类表（`ExprCallTable` 的两桶子集，A15 任务 3）。
///
/// 只有**用户方法**（`#FUNCTION` / `#FUNCTIONF` / `#FUNCTIONS`）在表达式位会降级成
/// 前导 `_CALL` + 返回值哨兵（`ErbProgramCompiler.kt:2653-2694`）；内建/未知名保持原节点
/// （运行期求值），故不必进表 —— 指令流上两者都**不产生** `_CALL`。
#[derive(Debug, Clone, Default)]
pub struct Calls {
    int_methods: HashSet<String>,
    str_methods: HashSet<String>,
    /// 形参声明个数（`Unit.arity`，同名多定义取**最大**）。
    ///
    /// 只用于「是否需要 `stageArgs` 的缺省补位」判定：`padOmittedArgs`
    /// （`ErbProgramCompiler.kt:2091-`）把实参表补到最后一个有默认值的形参位，
    /// 于是**零实参调用也可能有 `_SET_INT` + `_MOV_*` 前导**（判例 `MAGIC_SuccessRate()`）。
    arity: HashMap<String, usize>,
    /// 形参默认值（同名多定义取**最长**的一版），供 `padOmittedArgs` 补位。
    defaults: HashMap<String, Vec<Option<Expr>>>,
    /// 形状内联表（`tryInlineShape`，`ErbProgramCompiler.kt:2467-2521`）：函数名 → 形状。
    ///
    /// 基线是**开着**内联的（`inlineGetMapIdOn` / `inlineChkDatenowOn` 缺省 true，
    /// `:296-303`），所以 `GET_MAPID(PID)` 在基线里根本不发 `_CALL`、整个被折成
    /// `PID / 100` 的表达式节点。不建这张表，带单参表达式位调用的函数就会成批多出
    /// 「暂存 + `_CALL`」三条。
    inline: HashMap<String, InlineShape>,
}

/// 可内联的两类函数体形状（判定**只看 AST 形状**，函数名只用于查体，`:2457-2462`）。
#[derive(Debug, Clone)]
enum InlineShape {
    /// `RETURNF ARG / <正整数字面量>` ⇒ 折成 `arg / d`（`matchGetMapId`，`:2549-2561`）。
    DivArg(i64),
    /// `IF ARG == <纯表达式> RETURNF 0 ELSE RETURNF 1 ENDIF` ⇒ 折成
    /// `<arg> == 纯表达式 ? 0 # 1`（`matchChkDatenow`，`:2528-2546`）。
    ChkDatenow(Box<Expr>),
}

impl Calls {
    pub fn from_units(units: &[Unit]) -> Calls {
        let mut c = Calls::default();
        for u in units {
            if !u.defaults.is_empty() {
                let e = c.defaults.entry(u.name.clone()).or_default();
                if u.defaults.len() > e.len() {
                    *e = u.defaults.clone();
                }
            }
            if !u.is_method {
                continue;
            }
            if u.returns_str {
                c.str_methods.insert(u.name.clone());
            } else {
                c.int_methods.insert(u.name.clone());
            }
            let n = usize::try_from(u.arity).unwrap_or(0);
            let e = c.arity.entry(u.name.clone()).or_insert(0);
            *e = (*e).max(n);
            if let Some(s) = inline_shape_of(u) {
                c.inline.insert(u.name.clone(), s);
            }
        }
        c
    }

    /// 形状内联（`tryInlineShape`）：命中则返回折出来的表达式树，未命中 = 原节点照旧降级。
    fn inline_shape(&self, name: &str, arg: &Expr) -> Option<Expr> {
        // 公共前置（`:2468-2470`）：单参 int 表达式位、实参无嵌套 `FuncCall`。
        if contains_func_call(arg) {
            return None;
        }
        match self.inline.get(&name.to_uppercase())? {
            // `Binary(DIV, arg, IntLiteral(d))`（`:2510-2517`）。DIV 的求值序是**先右后左**
            // （`lowerBinary` 的 rightFirst，`:2268`），树形状照原版抄，不在这里调整。
            InlineShape::DivArg(d) => Some(Expr::Binary {
                op: OperatorCode::Div,
                left: Box::new(arg.clone()),
                right: Box::new(Expr::IntLiteral(*d)),
                ty: OperandType::Int,
            }),
            // `Ternary(cond.copy(left = arg), 0, 1)`（`:2497-2504`）。
            InlineShape::ChkDatenow(pure) => Some(Expr::Ternary {
                cond: Box::new(Expr::Binary {
                    op: OperatorCode::Equal,
                    left: Box::new(arg.clone()),
                    right: pure.clone(),
                    ty: OperandType::Int,
                }),
                if_true: Box::new(Expr::IntLiteral(0)),
                if_false: Box::new(Expr::IntLiteral(1)),
                ty: OperandType::Int,
            }),
        }
    }

    /// 声明的形参个数（未知 = 0）。
    pub fn arity(&self, name: &str) -> usize {
        self.arity.get(&name.to_uppercase()).copied().unwrap_or(0)
    }

    /// 形参默认值（未知 = `None`）。
    fn defaults_of(&self, name: &str) -> Option<&Vec<Option<Expr>>> {
        self.defaults.get(&name.to_uppercase())
    }

    /// `Some(true)` = `#FUNCTIONS`（字符串通道）；`Some(false)` = int 通道；`None` = 不降级。
    /// 键一律大写（`Config.cs:33` `StrComper = OrdinalIgnoreCase`）。
    fn kind(&self, name: &str) -> Option<bool> {
        let key = name.to_uppercase();
        if self.str_methods.contains(&key) {
            Some(true)
        } else if self.int_methods.contains(&key) {
            Some(false)
        } else {
            None
        }
    }
}

/// 函数体 → 可内联形状（`matchGetMapId` / `matchChkDatenow`，`ErbProgramCompiler.kt:2528-2561`）。
///
/// 三条前置一并落在这里（与 Kotlin 共用一张判据表，不许各写一份）：
/// 1. 体里**实际引用** `LOCAL/LOCALS/LOCALSS/ARGS/ARGSS/RESULT/RESULTS` 就拒（`:2568-2574`）；
/// 2. `ARG` 必须恰好出现 1 次、下标只能是空或 `[0]`（`:2577-2588`）；
/// 3. 参与匹配的表达式里不能有 `FuncCall`（`:2544` / `:2559`）。
fn inline_shape_of(u: &Unit) -> Option<InlineShape> {
    // 体被截断过（有未支持语句）就别猜形状：`stmts` 只是能解析的那部分。
    if u.unsupported > 0 {
        return None;
    }
    let bodies: Vec<&SBody> = u.stmts.iter().filter_map(|s| s.body.as_ref()).collect();
    if bodies.iter().any(|b| body_has_forbidden_ref(b)) {
        return None;
    }
    if count_arg_refs(&bodies) != 1 {
        return None;
    }
    // ---- 形状一：`RETURNF ARG / d`（语句恰好 1 条）----
    if bodies.len() == 1 {
        let SBody::ReturnF { value: Some(v) } = bodies[0] else {
            return None;
        };
        let Expr::Binary { op: OperatorCode::Div, left, right, ty } = v else {
            return None;
        };
        if *ty != OperandType::Int || !is_arg_var(left) || contains_func_call(v) {
            return None;
        }
        let Expr::IntLiteral(d) = right.as_ref() else {
            return None;
        };
        if *d <= 0 {
            return None;
        }
        return Some(InlineShape::DivArg(*d));
    }
    // ---- 形状二：`IF ARG == <pure> RETURNF 0 ELSE RETURNF 1 ENDIF`（语句恰好 5 条）----
    if bodies.len() != 5 {
        return None;
    }
    let SBody::If { cond, single: false } = bodies[0] else {
        return None;
    };
    if !matches!(bodies[1], SBody::ReturnF { value: Some(Expr::IntLiteral(0)) }) {
        return None;
    }
    if !matches!(bodies[2], SBody::Else) {
        return None;
    }
    if !matches!(bodies[3], SBody::ReturnF { value: Some(Expr::IntLiteral(1)) }) {
        return None;
    }
    if !matches!(bodies[4], SBody::EndIf) {
        return None;
    }
    let Expr::Binary { op: OperatorCode::Equal, left, right, ty } = cond else {
        return None;
    };
    if *ty != OperandType::Int || !is_arg_var(left) || contains_func_call(cond) {        return None;
    }
    Some(InlineShape::ChkDatenow(right.clone()))
}

/// `VarRef ARG`（裸 `ARG` 或 `ARG:0`）—— 形状内联的唯一形参引用形态（`:2543` / `:2556`）。
fn is_arg_var(e: &Expr) -> bool {
    let Expr::VarRef { name, indices, .. } = e else {
        return false;
    };
    if !name.eq_ignore_ascii_case("ARG") {
        return false;
    }
    match indices.len() {
        0 => true,
        1 => matches!(indices[0], Expr::IntLiteral(0)),
        _ => false,
    }
}

/// `containsFuncCall`（`:2641-2652`）：`FormStringTerm` 保守算有。
fn contains_func_call(e: &Expr) -> bool {
    match e {
        Expr::FuncCall { .. } | Expr::Form { .. } => true,
        Expr::Binary { left, right, .. } => contains_func_call(left) || contains_func_call(right),
        Expr::Unary { operand, .. } => contains_func_call(operand),
        Expr::UnaryAfter { operand, .. } => contains_func_call(operand),
        Expr::Ternary { cond, if_true, if_false, .. } => {
            contains_func_call(cond) || contains_func_call(if_true) || contains_func_call(if_false)
        }
        Expr::KeywordIndexArg { expr, .. } => contains_func_call(expr),
        Expr::VarRef { indices, .. } => indices.iter().any(contains_func_call),
        _ => false,
    }
}

/// 体里全部表达式的**根**（`bodyExprs`，`:2591-2604` 的等价面）。
fn body_exprs<'a>(b: &'a SBody, out: &mut Vec<&'a Expr>) {
    fn arg<'a>(a: &'a SArg, out: &mut Vec<&'a Expr>) {
        match a {
            SArg::Expr(Some(e)) => out.push(e),
            SArg::Expr(None) => {}
            SArg::PrintV(terms) => out.extend(terms.iter()),
            SArg::Set { dest, term, .. } => {
                out.push(dest);
                out.extend(term.iter());
            }
            SArg::SetArray { dest, terms, .. } => {
                out.push(dest);
                out.extend(terms.iter().flatten());
            }
            SArg::ExprArray(terms) => out.extend(terms.iter().flatten()),
            SArg::Void => {}
            SArg::Color { rgb, r, g, b } => {
                out.extend(rgb.iter());
                out.extend(r.iter());
                out.extend(g.iter());
                out.extend(b.iter());
            }
            SArg::Times { dest, .. } => out.push(dest),
            SArg::VarSet { dest, term, start, end } => {
                out.push(dest);
                out.extend(term.iter());
                out.extend(start.iter());
                out.extend(end.iter());
            }
            SArg::PrintData { dest } => out.extend(dest.iter()),
            SArg::StrData { dest } => out.push(dest),
        }
    }
    match b {
        SBody::Print { arg: a, .. } => arg(&a.arg, out),
        SBody::Assign { arg: a, .. } => arg(&a.arg, out),
        SBody::Plain { arg: a, .. } => arg(&a.arg, out),
        SBody::Data { arg: a, .. } | SBody::PrintData { arg: a, .. } => arg(&a.arg, out),
        SBody::DataList { .. } | SBody::EndBlock { .. } => {}
        SBody::Return { values, arg: a, .. } => {
            out.extend(values.iter().flatten());
            if let SArg::ExprArray(terms) = &a.arg {
                out.extend(terms.iter().flatten());
            }
        }
        SBody::ReturnF { value } => out.extend(value.iter()),
        SBody::If { cond, .. } | SBody::ElseIf { cond } => out.push(cond),
        SBody::Select { target } => out.push(target),
        SBody::Case { terms } => {
            for c in terms {
                out.extend(c.left.iter());
                out.extend(c.right.iter());
            }
        }
        SBody::Call { args, .. } => out.extend(args.iter()),
        // 循环族（d-8a）：FOR 四项 / WHILE 条件 / LOOP 可空条件；闭合词无表达式。
        SBody::For { cnt, start, end, step } => {
            out.push(cnt);
            out.push(start);
            out.push(end);
            out.push(step);
        }
        SBody::While { cond } => out.push(cond),
        SBody::Loop { cond } => out.extend(cond.iter()),
        SBody::Next | SBody::Wend | SBody::Do | SBody::Break | SBody::Continue => {}
        // d-8b-1：GOTO 目标是常量名快照（非表达式）；`$标签` 行无表达式。
        SBody::GotoLabel { .. } | SBody::Goto { .. } => {}
        SBody::Else | SBody::EndIf | SBody::CaseElse | SBody::EndSelect => {}
    }
}

/// 遍历表达式树里的每个 `VarRef`（只给两条共享断言用）。
fn for_each_var_ref<'a>(e: &'a Expr, f: &mut impl FnMut(&'a str, &'a [Expr])) {
    match e {
        Expr::VarRef { name, indices, .. } => {
            f(name, indices);
            for i in indices {
                for_each_var_ref(i, f);
            }
        }
        Expr::FuncCall { args, .. } => {
            for a in args.iter().flatten() {
                for_each_var_ref(a, f);
            }
        }
        Expr::Binary { left, right, .. } => {
            for_each_var_ref(left, f);
            for_each_var_ref(right, f);
        }
        Expr::Unary { operand, .. } => for_each_var_ref(operand, f),
        Expr::UnaryAfter { operand, .. } => for_each_var_ref(operand, f),
        Expr::Ternary { cond, if_true, if_false, .. } => {
            for_each_var_ref(cond, f);
            for_each_var_ref(if_true, f);
            for_each_var_ref(if_false, f);
        }
        Expr::KeywordIndexArg { expr, .. } => for_each_var_ref(expr, f),
        Expr::Form { parts } => {
            for p in parts {
                if let FormPart::Embedded { expr, conv } = p {
                    for_each_var_ref(expr, f);
                    match conv {
                        FormConv::Curly { width, .. } | FormConv::Percent { width, .. } => {
                            if let Some(w) = width {
                                for_each_var_ref(w, f);
                            }
                        }
                        FormConv::YenAt { if_true, if_false } => {
                            for_each_var_ref(if_true, f);
                            for_each_var_ref(if_false, f);
                        }
                    }
                }
            }
        }
        _ => {}
    }
}

/// 共享断言②：`LOCAL/LOCALS/LOCALSS/ARGS/ARGSS/RESULT/RESULTS` 的实际引用（`:2568-2574`）。
/// `#LOCALSIZE` / `#LOCALSSIZE` 是 Sharp 声明行，不在语句表里。
fn body_has_forbidden_ref(b: &SBody) -> bool {
    let mut roots = Vec::new();
    body_exprs(b, &mut roots);
    for e in roots {
        let mut hit = false;
        for_each_var_ref(e, &mut |name, _| {
            if matches!(
                name.to_uppercase().as_str(),
                "LOCAL" | "LOCALS" | "LOCALSS" | "ARGS" | "ARGSS" | "RESULT" | "RESULTS"
            ) {
                hit = true;
            }
        });
        if hit {
            return true;
        }
    }
    false
}

/// 共享断言①：`ARG` 引用计数（`:2577-2588`，下标形态已在 [`is_arg_var`] 校验）。
fn count_arg_refs(bodies: &[&SBody]) -> usize {
    let mut n = 0;
    for b in bodies {
        let mut roots = Vec::new();
        body_exprs(b, &mut roots);
        for e in roots {
            for_each_var_ref(e, &mut |name, _| {
                if name.eq_ignore_ascii_case("ARG") {
                    n += 1;
                }
            });
        }
    }
    n
}

/// 池下标类操作数的**值**提示：`_SET_INT` 的 `b` 是常量池下标、`_SET_STR` 的 `b` 是串池下标，
/// 局部池与基线全局池的下标不可比，故比**值**（`Program.constants` / `Program.strings`）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum OperandHint {
    None,
    Const(i64),
    Str(String),
}

/// 预测产物：一条指令 + 行号 + `_CALL` 的目标名 + 操作数比较提示。
#[derive(Debug, Clone)]
pub struct Pred {
    pub inst: Inst,
    pub line: i32,
    pub target: Option<String>,
    /// `a` 是**表达式池根下标**（`_EVAL_INT` / `_EVAL_STR` / `_EVAL_INT_JZ` / 浮点 `_RETF`）：
    /// 局部池与基线全局池不可比 ⇒ 该位只作软档，不参与硬差异。
    pub soft_a: bool,
    pub hint: OperandHint,
}

/// 指令名 → 编号（`_RET` / `_RETF` 这类收尾指令只在 opcode 段、不在别名段）。
fn opcode_by_name(ops: &OpcodeTable, name: &str) -> Option<i32> {
    ops.opcodes()
        .iter()
        .find(|e| e.name == name)
        .map(|e| e.idx as i32)
}

/// 本批用到的操作码集合（一次解析，缺一条即报错，不拿缺省编号兜底）。
#[derive(Clone, Copy)]
struct Ops {
    set_int: i32,
    set_str: i32,
    jump: i32,
    jump_if_false: i32,
    jump_if_true: i32,
    eval_int: i32,
    eval_str: i32,
    eval_int_jz: i32,
    eval_float: i32,
    eq: i32,
    ne: i32,
    lt: i32,
    le: i32,
    gt: i32,
    ge: i32,
    /// 融合「比较 + 跳假」（d-8a FOR 的排他界判定，`emitCompareJump:1043-1051`）。
    lt_jz: i32,
    gt_jz: i32,
    ret: i32,
    rets: i32,
    retf: i32,
    call: i32,
    mov_int: i32,
    mov_str: i32,
}

fn resolve_ops(ops: &OpcodeTable) -> Result<Ops, String> {
    let need = |name: &str| {
        opcode_by_name(ops, name).ok_or_else(|| format!("指令表缺 {name}"))
    };
    Ok(Ops {
        set_int: need("_SET_INT")?,
        set_str: need("_SET_STR")?,
        jump: need("_JUMP")?,
        jump_if_false: need("_JUMP_IF_FALSE")?,
        jump_if_true: need("_JUMP_IF_TRUE")?,
        eval_int: need("_EVAL_INT")?,
        eval_str: need("_EVAL_STR")?,
        eval_int_jz: need("_EVAL_INT_JZ")?,
        eval_float: need("_EVAL_FLOAT")?,
        eq: need("_EQ")?,
        ne: need("_NE")?,
        lt: need("_LT")?,
        le: need("_LE")?,
        gt: need("_GT")?,
        ge: need("_GE")?,
        lt_jz: need("_LT_JZ")?,
        gt_jz: need("_GT_JZ")?,
        ret: need("_RET")?,
        rets: need("_RETS")?,
        retf: need("_RETF")?,
        call: need("_CALL")?,
        mov_int: need("_MOV_INT")?,
        mov_str: need("_MOV_STR")?,
    })
}

/// 「仍未纳的暂存形态」闸位 —— 本批起**没有任何未纳形态**：`#DIMF` 浮点实参已按
/// `evalTempFloatBits` / `_EVAL_FLOAT`（`ErbProgramCompiler.kt:2050-2056`、`:1112-1128`）
/// 落进整型桶（位型 = `doubleToRawLongBits`），与 int/str 两桶同一套补位与归位。
///
/// 函数保留为**闸位**：`familycmp` 仍按它计「未纳判据」读数（恒 0），下一棒把新形态放进来时
/// 若能命中这里就会先红，而不是静默改读数。
pub fn needs_arg_staging(_u: &Unit, _calls: &Calls, _decls: &DeclTypes) -> bool {
    false
}

/// 待回填的跳转：`pc` + 操作数位（1=`a`、2=`b`、3=`c`，`Fixup(pc, operand)`）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Fixup {
    pc: usize,
    operand: u8,
}

/// IF 族的作用域层（`IfScope`：`pending` = 走到下一分支/ENDIF 时要补跳的条件跳假，
/// `None` = 已在 ELSE 之后，`endif_jumps` = 各分支体尾要跳到 ENDIF 之后的 `_JUMP`）。
#[derive(Debug, Default)]
struct IfScope {
    pending: Option<Vec<Fixup>>,
    endif_jumps: Vec<Fixup>,
}

/// SELECTCASE 的作用域层（`SelectScope`，`ErbProgramCompiler.kt:861-870`）：
/// `target_slot` 是块头一次性占用的目标槽，`is_str` 决定目标求值通道与 CASE 比较形态，
/// 三类跳转表分别是「体尾 → 出口」「本 CASE 末值失配链」「命中 → 体首」。
#[derive(Debug)]
struct SelectScope {
    target_slot: usize,
    is_str: bool,
    exit_jumps: Vec<Fixup>,
    fail_jumps: Vec<Fixup>,
    hit_jumps: Vec<Fixup>,
    body_open: bool,
}

/// 块作用域栈层（`ErbProgramCompiler.kt` 的单栈 `Scope` 子集）。
#[derive(Debug)]
enum Scope {
    If(IfScope),
    Select(SelectScope),
    Loop(LoopScope),
}

impl Scope {
    fn name(&self) -> &'static str {
        match self {
            Scope::If(_) => "IF",
            Scope::Select(_) => "SELECTCASE",
            Scope::Loop(_) => "LOOP",
        }
    }
}

/// `topScope<T>`（`ErbProgramCompiler.kt:3618-3624`）：栈顶必须是目标类，否则编译错误。
fn top_if_mut<'a>(scopes: &'a mut Vec<Scope>, what: &str) -> Result<&'a mut IfScope, String> {
    match scopes.last_mut() {
        Some(Scope::If(s)) => Ok(s),
        other => Err(format!(
            "{what} 与所属块不匹配（栈顶 {}）",
            other.map(|s| s.name()).unwrap_or("空")
        )),
    }
}

fn top_select_mut<'a>(scopes: &'a mut Vec<Scope>, what: &str) -> Result<&'a mut SelectScope, String> {
    match scopes.last_mut() {
        Some(Scope::Select(s)) => Ok(s),
        other => Err(format!(
            "{what} 与所属块不匹配（栈顶 {}）",
            other.map(|s| s.name()).unwrap_or("空")
        )),
    }
}

/// `LoopScope`（`ErbProgramCompiler.kt:832-858`，d-8a）。**不移植** `Kind`（Kotlin 无读取点，
/// `Kind.REPEAT` 是死枚举）与 `cnt`（死字段；BREAK 只用 `stepStmt`）。
///
/// `step_stmt` 是合成步进赋值语句（`[FOR STEP]`）：发射一次 = 新开一条池记录（契约 C2
/// 按身份追加、严禁去重）—— BREAK 与 NEXT 各发一次 = 两条池记录（R4 样本 2：池下标
/// 135732/135733）。`hold_slots` 从环头持有到闭合处才归还（`endT` / 非常量步长的
/// `stepSlot` / `zeroT`，CORE-03）；不持有 ⇒ 循环体内第一个临时槽就会复用它们，
/// 槽号全体平移 + 静默错值。
#[derive(Debug)]
struct LoopScope {
    /// 回边目标：FOR = 环头判定首指令（`cnt` 每轮重读的那条）、WHILE = 条件求值、DO = 体首。
    head_pc: usize,
    /// 条件失败跳出口（DO 恒空：出口在 LOOP 之后自然落下）。
    exit_jumps: Vec<Fixup>,
    break_jumps: Vec<Fixup>,
    cont_jumps: Vec<Fixup>,
    /// FOR/REPEAT：BREAK 跳出前要补的一步 + NEXT 的步进（WHILE/DO 为 null）。
    step_stmt: Option<SStmt>,
    hold_slots: Vec<usize>,
}

/// 函数级「上一条循环锚点」（CMP-33 / ADR-005 复刻官方 bug，`ErbProgramCompiler.kt:884-888` +
/// `:937-947`）。原版 `instructionLine` 声明在扫描 `while(true)` 之外、永不重置
/// （`ErbLoader.cs:1049`）——环外 BREAK/CONTINUE 沿用上一个已闭合循环的锚点静默错跳，
/// 无语料命中的 THROW 分支见 [`emit_deferred_loop_error`]。**循环闭合后不清空**
/// （只在 NEXT/WEND/LOOP 三处刷新）。
#[derive(Debug, Clone)]
struct StaleLoopAnchor {
    break_pc: usize,
    cont_pc: usize,
    step_stmt: Option<SStmt>,
}

/// `popScope<LoopScope>`（`ErbProgramCompiler.kt:3626-3632`）：栈顶必须是循环，
/// 否则编译错误（消息格式同 Kotlin `topScope`）。
fn pop_loop(scopes: &mut Vec<Scope>, what: &str, line: i32) -> Result<LoopScope, String> {
    let popped = scopes.pop();
    let msg = format!(
        "{what} 与所属块不匹配（栈顶 {}）（行 {line}）",
        popped.as_ref().map(|s| s.name()).unwrap_or("空")
    );
    match popped {
        Some(Scope::Loop(s)) => Ok(s),
        other => {
            // 恢复栈，让调用方继续持有原状态（错误路径不破坏现场）。
            if let Some(s) = other {
                scopes.push(s);
            }
            Err(msg)
        }
    }
}

/// 发射期只读上下文：函数私有声明 / 指令名表 / 用户方法表 / 语料级 ERH 声明表。
///
/// 打包成一个结构只为少一层「12 个同源参数」的签字；`Ops` 与 `Calls` 的生命周期都由
/// `emit_unit` 持有。
struct Ctx<'a> {
    u: &'a Unit,
    o: &'a Ops,
    calls: &'a Calls,
    decls: &'a DeclTypes,
}

/// 预测器内部状态：指令流 + 帧内临时槽分配（`alloc`/`free`/`pendingRets`）。
pub struct Emitter {
    out: Vec<Pred>,
    /// 当前语句行号（`_CALL` 与 marker 同用语句行）。
    line: i32,
    /// 帧内临时槽起点（= 函数级 `maxArgc`；带参调用的实参桶占 `R0..maxArgc-1`）。
    next_temp: usize,
    free_temps: VecDeque<usize>,
    pending: Vec<usize>,
    /// 本次发射里 `stageArgs` 见过的最大实参表长度（`ErbProgramCompiler.kt:2094`）。
    /// 探测遍（tempBase = 0）跑完后它就是正式遍的临时槽起点。
    max_argc: usize,
    /// 函数内 `$标签` 表（大写名 → pc，**插入序** = 语句序，CMP-26）。`defineLabel` 首定义
    /// 生效（重复直接 return）。pc 是**局部** pc（0 起），familycmp 换算绝对 pc 后对账。
    labels: Vec<(String, i32)>,
    /// `GOTO` 的函数尾回填表（pc + 大写键，`emitGoto:1054-1059` 的 `Fixup(pc,1,label)`）。
    /// 回填目标 = `labels` 表；`run()` 尾在**块未闭合检查之后**统一回填（`:1260-1271` 次序）。
    label_fixups: Vec<(usize, String)>,
    /// 预扫描「可定义标签」集合（大写）。GOTO 静态判名用（**前向引用**——GOTO 可跳到
    /// 尚未发射的标签）。Rust 侧无 TRY*LIST 消费块（整体不可覆盖），预扫描 = 全部
    /// GotoLabelStmt，与 defineLabel 覆盖集合一致（CMP-28 的 TRY*LIST 剔除分支不可达）。
    label_names: std::collections::HashSet<String>,
}

impl Emitter {
    fn alloc(&mut self) -> usize {
        if let Some(t) = self.free_temps.pop_front() {
            return t;
        }
        let t = self.next_temp;
        self.next_temp += 1;
        t
    }

    fn free(&mut self, t: usize) {
        self.free_temps.push_back(t);
    }

    /// `drainRetTemps`（`ErbProgramCompiler.kt:2202`）：归还本次语句新增的返回槽。
    fn drain_rets(&mut self, mark: usize) {
        while self.pending.len() > mark {
            let t = self.pending.pop().unwrap();
            self.free(t);
        }
    }

    fn here(&self) -> usize {
        self.out.len()
    }

    fn emit(&mut self, op: i32, a: i32, b: i32, c: i32) -> usize {
        self.emit_hint(op, a, b, c, OperandHint::None)
    }

    fn emit_hint(&mut self, op: i32, a: i32, b: i32, c: i32, hint: OperandHint) -> usize {
        let pc = self.out.len();
        self.out.push(Pred {
            inst: Inst::new(op, a, b, c),
            line: self.line,
            target: None,
            soft_a: false,
            hint,
        });
        pc
    }

    /// `a` 是表达式池根下标的指令（软档：局部池下标 ↔ 基线全局池下标不可比）。
    fn emit_expr(&mut self, op: i32, a: i32, b: i32, c: i32) -> usize {
        let pc = self.emit(op, a, b, c);
        self.out[pc].soft_a = true;
        pc
    }

    /// `patch`（`ErbProgramCompiler.kt:1061-1063`）：相对偏移 = `target - (pc + 1)`。
    fn patch(&mut self, fixups: &[Fixup], target: usize) {
        for f in fixups {
            let rel = target as i32 - (f.pc as i32 + 1);
            let inst = &mut self.out[f.pc].inst;
            match f.operand {
                1 => inst.a = rel,
                2 => inst.b = rel,
                3 => inst.c = rel,
                other => unreachable!("Fixup operand 只有 1/2/3，见到 {other}"),
            }
        }
    }
}

/// 预测一个可覆盖函数的整段指令流，并把该函数的语句写进段 3 局部池。
///
/// 指令序 = `compileOne` 的实发射序：**语句的表达式位降级（前导 `_CALL`）先、marker 后**
/// （`ErbProgramCompiler.kt:2708-2780` 的 `lowerStatementForPool` 在 `marker` 之前调用）。
/// marker 的 `a` 是 `add_statement` 返回的**局部池下标**；非方法帧的合成 `RESULT = 0` 同样入池。
///
/// IF 族（`IF` / `SIF` / `ELSEIF` / `ELSE` / `ENDIF`）与 `RETURNF` **只发指令、不写池**
/// （`ErbProgramCompiler.kt:1324-1394` 的 `marker(s)` 分派面）。
pub fn emit_unit(
    u: &Unit,
    ops: &OpcodeTable,
    calls: &Calls,
    decls: &DeclTypes,
    cb: &mut CodeBuilder,
) -> Result<(Vec<Pred>, Vec<(String, i32)>), String> {
    let o = resolve_ops(ops)?;
    let set_op = ops
        .alias("SET")
        .map(|a| a.opcode as i32)
        .ok_or_else(|| "指令表缺 SET 别名".to_string())?;
    let cx = Ctx { u, o: &o, calls, decls };
    // 帧内临时槽起点 = 函数级 `maxArgc`（`ErbProgramCompiler.kt:488-496` 的两遍：probe 遍
    // `tempBase = 0` 只为量出暂存区上限，正式遍拿它当 `tempBase`）。实参桶占 `R0..maxArgc-1`，
    // 其余临时槽从 `maxArgc` 起；否则桶与普通临时槽互踩、槽号全错 → 成批硬差异。
    //
    // 不用另写「前置扫描器」：`maxArgc` 唯一推进点就是 `stageArgs`（`:2094`），所以把同一个
    // 发射器跑一遍即可 —— 表达式位嵌套调用 / 缺省补位后的长度都自动计入，口径与 Kotlin 同源。
    let mut probe = Emitter {
        out: Vec::new(),
        line: 0,
        next_temp: 0,
        free_temps: VecDeque::new(),
        pending: Vec::new(),
        max_argc: 0,
        labels: Vec::new(),
        label_fixups: Vec::new(),
        label_names: label_names_of(u),
    };
    {
        let mut probe_cb = CodeBuilder::new();
        run_unit(&cx, ops, set_op, &mut probe_cb, &mut probe)?;
    }
    let temp_base = probe.max_argc;
    let mut em = Emitter {
        out: Vec::new(),
        line: 0,
        next_temp: temp_base,
        free_temps: VecDeque::new(),
        pending: Vec::new(),
        max_argc: 0,
        labels: Vec::new(),
        label_fixups: Vec::new(),
        label_names: label_names_of(u),
    };
    run_unit(&cx, ops, set_op, cb, &mut em)?;
    Ok((em.out, em.labels.clone()))
}

/// 预扫描「可定义标签」集合（大写；**首定义生效**口径 = 去重）。`GOTO` 静态判名用——
/// 前向引用允许（GOTO 可跳到尚未发射的标签，`run()` 尾统一回填）。Rust 侧 TRY*LIST
/// 整体不可覆盖 ⇒ CMP-28 的「TRY*LIST 子块标签剔除」分支不可达，全量收集即一致。
fn label_names_of(u: &Unit) -> std::collections::HashSet<String> {
    u.stmts
        .iter()
        .filter_map(|s| s.body.as_ref())
        .filter_map(|b| match b {
            SBody::GotoLabel { name } => Some(name.to_uppercase()),
            _ => None,
        })
        .collect()
}

/// [`emit_unit`] 的单遍本体（probe 遍与正式遍共用同一段代码，只有 `tempBase` 与目标池不同）。
fn run_unit(
    cx: &Ctx,
    ops: &OpcodeTable,
    set_op: i32,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
) -> Result<(), String> {
    let u = cx.u;
    let mut sif: Option<Fixup> = None;
    let mut scopes: Vec<Scope> = Vec::new();
    // 函数级「上一条循环锚点」（CMP-33）：只在循环闭合处刷新，循环关闭不清空。
    let mut stale_loop: Option<StaleLoopAnchor> = None;
    for (si, s) in u.stmts.iter().enumerate() {
        let Some(body) = s.body.as_ref() else {
            continue;
        };
        em.line = s.line;
        // SIF 只跳过紧随的一条语句（`ErbProgramCompiler.kt:1186-1241`）。
        let pending_sif = sif.take();
        if pending_sif.is_some() && body.is_block() {
            return Err(format!("SIF 之后不能是块语句（行 {}）：{}", s.line, s.raw));
        }
        emit_one(s, si, body, cx, ops, cb, em, &mut sif, &mut scopes, &mut stale_loop)?;
        if let Some(fix) = pending_sif {
            em.patch(&[fix], em.here());
        }
    }
    if sif.is_some() {
        return Err("SIF 之后没有可执行语句（NothingAfterSif）".to_string());
    }
    if !scopes.is_empty() {
        let top = scopes.last().map(|s| s.name()).unwrap_or("空");
        return Err(format!("块未闭合：剩余 {} 层（栈顶 {top}）", scopes.len()));
    }
    // `GOTO` 回填（`ErbProgramCompiler.kt:1265-1271`）：**先**块未闭合检查**再**回填，
    // 次序不可换（失败不得留下半个函数的跳转）。目标 = `labels` 表（GOTO 判名时已确认
    // `label_names` 含目标，这里必然命中）。
    for (pc, key) in &em.label_fixups {
        let Some((_, target)) = em.labels.iter().find(|(n, _)| n == key) else {
            return Err(format!("GOTO 目标不存在：{key}"));
        };
        let rel = *target as i32 - (*pc as i32 + 1);
        em.out[*pc].inst.a = rel;
    }
    em.line = -1;
    if !u.is_method {
        // 非方法帧：`RESULT = 0` 合成赋值入池 + marker + `_RET`（`ErbProgramCompiler.kt:511-521`）。
        let idx = build_synth_result_zero(cb);
        em.emit(set_op, idx as i32, 0, NONE);
        em.emit(cx.o.ret, NONE, 0, 0);
    } else if u.returns_float {
        em.emit(cx.o.retf, NONE, 0, 0);
    } else {
        em.emit(cx.o.ret, NONE, 0, 0);
    }
    Ok(())
}

/// 发射一条语句（`compileOne` 的单分支）。`si` 是该语句在 `u.stmts` 里的下标
/// （SELECTCASE 的前向判型要扫到配对的 CASE 行）。
#[allow(clippy::too_many_arguments)]
fn emit_one(
    s: &SStmt,
    si: usize,
    body: &SBody,
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
    sif: &mut Option<Fixup>,
    scopes: &mut Vec<Scope>,
    stale: &mut Option<StaleLoopAnchor>,
) -> Result<(), String> {
    match body {
        SBody::Print { spec, arg } => {
            let mark = em.pending.len();
            // 表达式位调用降级在入池**之前**（`ErbProgramCompiler.kt:3609-3614` 的 `marker`：
            // 先 `lowerStatementForPool` 再 `emitStatementMarker`）；降级后的树才是池里的记录，
            // 原始 `FuncCall` 落池会让运行期在 marker 处**再调一次**（伪造副作用）。
            let arg2 = lower_built(arg, cx, em)?;
            let body2 = SBody::Print { spec: spec.clone(), arg: arg2 };
            let op = ops
                .alias(body2.code_name())
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {}", body2.code_name()))?;
            let idx = build_stmt(cb, s, &body2)?;
            em.emit(op, idx as i32, 0, NONE);
            em.drain_rets(mark);
            Ok(())
        }
        SBody::Assign { op, arg } => {
            let mark = em.pending.len();
            let arg2 = lower_built(arg, cx, em)?;
            let body2 = SBody::Assign { op: op.clone(), arg: arg2 };
            let opc = ops
                .alias(body2.code_name())
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {}", body2.code_name()))?;
            let idx = build_stmt(cb, s, &body2)?;
            em.emit(opc, idx as i32, 0, NONE);
            em.drain_rets(mark);
            Ok(())
        }
        SBody::Return { values, arg } => {
            // `marker(s)`（`ErbProgramCompiler.kt:1324`）：先降级 values（`lowerStatementForPool`），
            // 再入池 + marker，最后 drain。
            let mark = em.pending.len();
            let mut vals2 = Vec::with_capacity(values.len());
            for v in values {
                vals2.push(match v {
                    Some(e) => Some(lower_expr(e, cx, em)?),
                    None => None,
                });
            }
            let body2 = SBody::Return { values: vals2, arg: arg.clone() };
            let op = ops
                .alias(body2.code_name())
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {}", body2.code_name()))?;
            let idx = build_stmt(cb, s, &body2)?;
            em.emit(op, idx as i32, 0, NONE);
            em.drain_rets(mark);
            Ok(())
        }
        SBody::Plain { code, arg } => {
            // `marker(s)`：普通指令的**参数里的表达式位调用不降级** —— 那批降级只服务
            // PRINT/ASSIGN/RETURN 一类的求值前移（`lowerStatementForPool` 的形态表，
            // `ErbProgramCompiler.kt:2789-2801` 只对 `PrintDataStmt`/`DataStmt`/`DataListStmt`
            // 留原实例），普通指令的项由语句层在 marker 处自行求值 ⇒ 指令流只有一条 marker。
            // 判据：`SETCOLOR CALC_ALPHA_COLOR(L_COLOR, L_ALPHA)` 基线整函数 11 条指令，
            // 只有 marker 一条（无 `_CALL`/`_EVAL_*` 前导）。
            let body2 = SBody::Plain { code: code.clone(), arg: arg.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2)?;
            em.emit(op, idx as i32, 0, NONE);
            Ok(())
        }
        SBody::Data { code, text, arg } => {
            let body2 = SBody::Data { code: code.clone(), text: text.clone(), arg: arg.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2)?;
            em.emit(op, idx as i32, 0, NONE);
            Ok(())
        }
        SBody::DataList { code } => {
            let body2 = SBody::DataList { code: code.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2)?;
            em.emit(op, idx as i32, 0, NONE);
            Ok(())
        }
        SBody::EndBlock { code } => {
            let body2 = SBody::EndBlock { code: code.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2)?;
            em.emit(op, idx as i32, 0, NONE);
            Ok(())
        }
        SBody::PrintData { code, arg } => {
            // 数据节家族（`PrintDataStmt`）在 `lowerStatementForPool` 里**整条豁免**，
            // 目标表达式**不降级**（`ErbProgramCompiler.kt:2789-2801`）：参数里的表达式位
            // 用户方法调用不发前导 `_CALL`，整函数只有这一条 marker。
            let body2 = SBody::PrintData { code: code.clone(), arg: arg.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2)?;
            em.emit(op, idx as i32, 0, NONE);
            Ok(())
        }
        SBody::ReturnF { value } => {
            // CMP-31：RETURNF 只在 #FUNCTION/#FUNCTIONS/#FUNCTIONF 内合法
            // （spec: FunctionIdentifier.cs:3455-3458 CanNotUseReturnf）。
            if !cx.u.is_method {
                return Err(format!("RETURNF 只能在 #FUNCTION 族内使用（行 {}）", s.line));
            }
            emit_returnf(value.as_ref(), cx, em)
        }
        SBody::If { cond, single } => {
            let fix = eval_jump_if_false(cond, cx, em)?;
            if *single {
                *sif = Some(fix);
            } else {
                scopes.push(Scope::If(IfScope { pending: Some(vec![fix]), endif_jumps: Vec::new() }));
            }
            Ok(())
        }
        SBody::ElseIf { cond } => {
            let sc = top_if_mut(scopes, "ELSEIF")?;
            let pc = em.emit(cx.o.jump, 0, 0, 0);
            sc.endif_jumps.push(Fixup { pc, operand: 1 });
            let pending = sc.pending.take().unwrap_or_default();
            let here = em.here();
            em.patch(&pending, here);
            if sc.pending.is_none() {
                sc.pending = Some(Vec::new());
            }
            let fix = eval_jump_if_false(cond, cx, em)?;
            sc.pending.get_or_insert_with(Vec::new).push(fix);
            Ok(())
        }
        SBody::Else => {
            let sc = top_if_mut(scopes, "ELSE")?;
            let pc = em.emit(cx.o.jump, 0, 0, 0);
            sc.endif_jumps.push(Fixup { pc, operand: 1 });
            let pending = sc.pending.take().unwrap_or_default();
            let here = em.here();
            em.patch(&pending, here);
            sc.pending = None;
            Ok(())
        }
        SBody::EndIf => {
            let sc = match scopes.pop() {
                Some(Scope::If(s)) => s,
                Some(other) => {
                    scopes.push(other);
                    return Err("ENDIF 与 IF 块不匹配（栈顶不是 IF）".to_string());
                }
                None => return Err("ENDIF 与 IF 块不匹配（作用域栈为空）".to_string()),
            };
            if let Some(pending) = &sc.pending {
                let here = em.here();
                em.patch(pending, here);
            }
            let here = em.here();
            em.patch(&sc.endif_jumps, here);
            Ok(())
        }
        SBody::Select { target } => emit_select(s, si, target, cx, em, scopes),
        SBody::Case { terms } => emit_case(s, terms, cx, em, scopes),
        SBody::CaseElse => emit_case_else(s, cx, em, scopes),
        SBody::EndSelect => emit_end_select(s, cx, em, scopes),
        SBody::Call { name, args, .. } => emit_call(s, name, args, cx, em),
        // ---- 循环族（d-8a）-------------------------------------------------
        SBody::For { cnt, start, end, step } => {
            emit_for(s, cnt, start, end, step, cx, ops, cb, em, scopes)
        }
        SBody::Next => {
            let sc = pop_loop(scopes, "NEXT", s.line)?;
            emit_next(s, sc, cx, ops, cb, em, stale)
        }
        SBody::While { cond } => emit_while(cond, cx, em, scopes),
        SBody::Wend => {
            let sc = pop_loop(scopes, "WEND", s.line)?;
            emit_wend(s, sc, cx, em, stale)
        }
        SBody::Do => {
            // `compileDo`（`ErbProgramCompiler.kt:1294-1296`）：零指令，只记体首 pc。
            // 此处 `out.here()` = 紧随 DO 的第一条指令 = 体首（DO 行本身不进池、不发指令）。
            scopes.push(Scope::Loop(LoopScope {
                head_pc: em.here(),
                exit_jumps: Vec::new(),
                break_jumps: Vec::new(),
                cont_jumps: Vec::new(),
                step_stmt: None,
                hold_slots: Vec::new(),
            }));
            Ok(())
        }
        SBody::Loop { cond } => {
            let sc = pop_loop(scopes, "LOOP", s.line)?;
            emit_loop(s, cond.as_ref(), sc, cx, em, stale)
        }
        SBody::Break => emit_break(s, cx, ops, cb, em, scopes, stale),
        SBody::Continue => emit_continue(s, cx, ops, cb, em, scopes, stale),
        // ---- 标签 / GOTO（d-8b-1）-----------------------------------------
        SBody::GotoLabel { name } => {
            // `defineLabel`（`ErbProgramCompiler.kt:1399-1415`）：零指令零池记录，
            // `labels[key] = out.here()` = 标签行后第一条语句的 pc；重复**首定义生效**。
            let key = name.to_uppercase();
            if !em.labels.iter().any(|(n, _)| n == &key) {
                em.labels.push((key, em.here() as i32));
            }
            Ok(())
        }
        SBody::Goto { label } => {
            // 静态 GOTO（`compileJumpLike:3189-3215` 常量支）：目标在 `label_names`（预扫描，
            // 前向引用允许）⇒ `emitGoto` 单条 `_JUMP` + 函数尾回填；缺失 ⇒ THROW 哨兵
            // （`emitStaticTargetNotFound:1986-1988`，池 raw = "GOTO"，语料 0 处）。
            let key = label.trim_start_matches('$').to_uppercase();
            if em.label_names.contains(&key) {
                let pc = em.emit(cx.o.jump, 0, 0, 0);
                em.label_fixups.push((pc, key));
                Ok(())
            } else {
                let msg = format!("当前函数中不存在指定的标签名\"${}\"", label.trim_start_matches('$'));
                let synth = SStmt {
                    line: s.line,
                    raw: "GOTO".to_string(),
                    body: Some(SBody::Plain {
                        code: "THROW".to_string(),
                        arg: SBuilt {
                            is_const: false,
                            const_str: String::new(),
                            const_int: 0,
                            arg: SArg::Expr(Some(Expr::StrLiteral(msg))),
                        },
                    }),
                };
                let Some(SBody::Plain { code, arg }) = synth.body.as_ref() else {
                    unreachable!()
                };
                let body2 = SBody::Plain { code: code.clone(), arg: arg.clone() };
                let op = ops
                    .alias(code.as_str())
                    .map(|a| a.opcode as i32)
                    .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
                let idx = build_stmt(cb, &synth, &body2)?;
                em.emit(op, idx as i32, 0, NONE);
                Ok(())
            }
        }
    }
}

/// 合成赋值语句（FOR 的 `[FOR INIT]` / `[FOR STEP]`）的 marker 发射 = `marker(s)`
/// （`ErbProgramCompiler.kt:3609-3614` + `emitStatementMarker:743-753`）：
/// 降级（`lowerStatementForPool`）→ 入池（`add_statement` 新开条目）→ `emit(SET op, 池下标)`。
///
/// **指令行号 = 合成语句的 line（FOR 行号）**，不是发射点的当前行号 —— Kotlin
/// `out.emit(op, out.statement(s3), 0, SlotAddr.NONE, s3.line)` 用 `s3.line`，于是 BREAK
/// 与 NEXT 处发射的 step marker 在指令流上仍带 **FOR 行**的行号。每次调用新开一条池
/// 记录（BREAK 与 NEXT 各发一次 = 两条池记录，R4 样本 2）。
fn emit_assign_marker(
    stmt: &SStmt,
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
) -> Result<(), String> {
    let mark = em.pending.len();
    let Some(SBody::Assign { op, arg }) = stmt.body.as_ref() else {
        return Err(format!("合成 FOR 步进语句形态异常（行 {}）", stmt.line));
    };
    // 降级序与 `lowerStatementForPool` 的 AssignStmt 分支一致：目标先、右值后
    // （`lower_arg` 的 `Set` 分支）；哨兵 `#EXPR_RET#k` 不是用户方法，降级后原样保留。
    let arg2 = lower_built(arg, cx, em)?;
    let body2 = SBody::Assign { op: op.clone(), arg: arg2 };
    let opc = ops
        .alias(body2.code_name())
        .map(|a| a.opcode as i32)
        .ok_or_else(|| format!("指令表缺语句别名: {}", body2.code_name()))?;
    let idx = build_stmt(cb, stmt, &body2)?;
    let saved = em.line;
    em.line = stmt.line;
    em.emit(opc, idx as i32, 0, NONE);
    em.line = saved;
    em.drain_rets(mark);
    Ok(())
}

/// `backJump`（`ErbProgramCompiler.kt:1990-1993`）：相对偏移回边，`target = pc + 1 + offset`。
fn back_jump(target_pc: usize, em: &mut Emitter, jump_op: i32) {
    let rel = target_pc as i32 - (em.here() as i32 + 1);
    let pc = em.emit(jump_op, rel, 0, 0);
    debug_assert_eq!(pc as i64 + 1 + rel as i64, target_pc as i64);
}

/// `compileFor`（`ErbProgramCompiler.kt:1741-1856`）。
///
/// 分工（契约 C1/C3）：循环结构（判定/出口/回边）发指令；计数器的初始化与每步步进走
/// 语句池（合成 `AssignStmt`）。具名变量一律不进 VM 槽。回边目标是**环头判定**
/// （`cnt` 每轮重读的那条 `_EVAL_INT`），不是体首；`endT` / 非常量步长的 `stepSlot` /
/// `zeroT` 由循环持有到闭合处（`hold_slots`，CORE-03）。
#[allow(clippy::too_many_arguments)]
fn emit_for(
    s: &SStmt,
    cnt: &Expr,
    start: &Expr,
    end: &Expr,
    step: &Expr,
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
    scopes: &mut Vec<Scope>,
) -> Result<(), String> {
    // 初始化 `cnt = start` 入池（`FunctionIdentifier.cs:3003`）；raw = 行原文 + " [FOR INIT]"
    // （REPEAT 的行原文照抄原词，R4 样本 4）。
    let init = SStmt {
        line: s.line,
        raw: format!("{} [FOR INIT]", s.raw),
        body: Some(SBody::Assign {
            op: "ASSIGNMENT".to_string(),
            arg: SBuilt {
                is_const: false,
                const_str: String::new(),
                const_int: 0,
                arg: SArg::Set { dest: cnt.clone(), term: Some(start.clone()), add_const: false },
            },
        }),
    };
    emit_assign_marker(&init, cx, ops, cb, em)?;
    // 终值：帧内匿名临时槽、循环持有（一次求值，`FunctionIdentifier.cs:3004`）。
    let end_t = eval_temp(end, cx, em)?;
    // 步长形态：`IntLiteral` / `Unary(MINUS, IntLiteral)` 折常量（`ErbProgramCompiler.kt:1754-1759`，
    // "FOR A, 2, 0, -1" 的 -1 解析为 Unary(MINUS, 1)）。
    let step_const = match step {
        Expr::IntLiteral(v) => Some(*v),
        Expr::Unary { op: OperatorCode::Minus, operand } => match operand.as_ref() {
            Expr::IntLiteral(v) => Some(-v),
            _ => None,
        },
        _ => None,
    };
    // CORE-03：非常量步长只在 FOR 行求值一次，快照槽由循环持有（`FunctionIdentifier.cs:3005`）。
    let step_slot = if step_const.is_none() { Some(eval_temp(step, cx, em)?) } else { None };
    // 步进语句：常量走 `addConst` 快路径（`ArgumentParser.cs:1073-1090` 形态）；非常量右值
    // = `#EXPR_RET#<slot>` 哨兵经 `reduceBinaryTerm(PLUS, cnt, …)`（`ErbProgramCompiler.kt:1768-1773`）。
    let (step_arg, step_is_const, step_const_int) = match step_const {
        Some(v) => (
            SArg::Set { dest: cnt.clone(), term: None, add_const: true },
            true,
            v,
        ),
        None => {
            let k = step_slot.expect("非常量步长必有快照槽");
            let rhs = Expr::FuncCall {
                name: format!("{EXPR_TEMP_PREFIX}{k}"),
                args: Vec::new(),
                ty: OperandType::Int,
            };
            let term = expr::reduce_binary_term(OperatorCode::Plus, cnt.clone(), rhs)
                .map_err(|e| format!("FOR 步进折算失败（行 {}）：{e:?}", s.line))?;
            (SArg::Set { dest: cnt.clone(), term: Some(term), add_const: false }, false, 0)
        }
    };
    let step_stmt = SStmt {
        line: s.line,
        raw: format!("{} [FOR STEP]", s.raw),
        body: Some(SBody::Assign {
            op: "PLUS".to_string(),
            arg: SBuilt {
                is_const: step_is_const,
                const_str: String::new(),
                const_int: step_const_int,
                arg: step_arg,
            },
        }),
    };
    // 非常量路径的零值判定基准：常量 0 留在持有槽里，循环期内不得被临时分配复用。
    let zero_t = if step_const.is_none() { Some(eval_temp(&Expr::IntLiteral(0), cx, em)?) } else { None };
    let head_pc = em.here();
    let mut exits: Vec<Fixup> = Vec::new();
    match step_const {
        Some(0) => {
            // 零步长：原版无条件出体（`FunctionIdentifier.cs:3006` 两个析取同时为真；
            // 计数器永不前进，任何判定都会死循环 ⇒ 直接发无条件跳转，`:1779-1782`）。
            // 语料 0 处（R4 §⑥），只有合成语料可验。
            let pc = em.emit(cx.o.jump, 0, 0, 0);
            exits.push(Fixup { pc, operand: 1 });
        }
        Some(sc) => {
            // 排他界：正步长 `cnt < end`（_LT）、负步长 `cnt > end`（_GT）
            // （`FunctionIdentifier.cs:3401-3403`；含等号的旧口径会多跑一轮，已废）。
            let cnt_t = eval_temp(cnt, cx, em)?;
            let cmp = if sc < 0 { cx.o.gt_jz } else { cx.o.lt_jz };
            let pc = em.emit(cmp, cnt_t as i32, end_t as i32, 0);
            exits.push(Fixup { pc, operand: 3 });
            em.free(cnt_t);
        }
        None => {
            // 符号/零值运行期分派（读 FOR 行的步长快照槽，CORE-03；`:1800-1848`）。
            let zero = zero_t.expect("非常量步长必有零值槽");
            let step_t = step_slot.expect("非常量步长必有快照槽");
            let c_zero = em.alloc();
            em.emit(cx.o.eq, c_zero as i32, step_t as i32, zero as i32);
            let pc = em.emit(cx.o.jump_if_true, c_zero as i32, 0, 0);
            exits.push(Fixup { pc, operand: 2 });
            em.free(c_zero);
            let c_pos = em.alloc();
            em.emit(cx.o.gt, c_pos as i32, step_t as i32, zero as i32);
            let to_neg = Fixup { pc: em.emit(cx.o.jump_if_false, c_pos as i32, 0, 0), operand: 2 };
            em.free(c_pos);
            // 正步长：cnt < end
            let cnt_pos = eval_temp(cnt, cx, em)?;
            let pc = em.emit(cx.o.lt_jz, cnt_pos as i32, end_t as i32, 0);
            exits.push(Fixup { pc, operand: 3 });
            em.free(cnt_pos);
            let to_done = Fixup { pc: em.emit(cx.o.jump, 0, 0, 0), operand: 1 };
            // 负步长：cnt > end
            em.patch(&[to_neg], em.here());
            let cnt_neg = eval_temp(cnt, cx, em)?;
            let pc = em.emit(cx.o.gt_jz, cnt_neg as i32, end_t as i32, 0);
            exits.push(Fixup { pc, operand: 3 });
            em.free(cnt_neg);
            em.patch(&[to_done], em.here());
            // step_t 不归还：步长快照存活期 = 整个循环，闭合处随 hold_slots 统一释放。
        }
    }
    let mut hold_slots = vec![end_t];
    if let Some(k) = step_slot {
        hold_slots.push(k);
    }
    if let Some(z) = zero_t {
        hold_slots.push(z);
    }
    scopes.push(Scope::Loop(LoopScope {
        head_pc,
        exit_jumps: exits,
        break_jumps: Vec::new(),
        cont_jumps: Vec::new(),
        step_stmt: Some(step_stmt),
        hold_slots,
    }));
    Ok(())
}

/// `compileNext`（`ErbProgramCompiler.kt:1858-1871`）：NEXT/REND 共用。
/// 回边跳 `head_pc`（环头判定，**不是体首**）；出口 = 环尾 `_JUMP` 之后；
/// 闭合处刷新函数级陈旧锚点（CMP-33）。
fn emit_next(
    s: &SStmt,
    sc: LoopScope,
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
    stale: &mut Option<StaleLoopAnchor>,
) -> Result<(), String> {
    let cont_pc = em.here();
    em.patch(&sc.cont_jumps, cont_pc); // CONTINUE → step marker（R4 样本 3：先补步再回边重判）
    if let Some(step) = &sc.step_stmt {
        emit_assign_marker(step, cx, ops, cb, em)?;
    }
    back_jump(sc.head_pc, em, cx.o.jump);
    let exit_pc = em.here();
    em.patch(&sc.break_jumps, exit_pc);
    em.patch(&sc.exit_jumps, exit_pc);
    for h in sc.hold_slots {
        em.free(h);
    }
    *stale = Some(StaleLoopAnchor { break_pc: exit_pc, cont_pc, step_stmt: sc.step_stmt.clone() });
    let _ = s;
    Ok(())
}

/// `compileWhile`（`ErbProgramCompiler.kt:1873-1877`）：条件在环头求值并融合
/// （`evalJumpIfFalse`：字面量不融合走 `_SET_INT` + `_JUMP_IF_FALSE`）。
fn emit_while(cond: &Expr, cx: &Ctx, em: &mut Emitter, scopes: &mut Vec<Scope>) -> Result<(), String> {
    let head_pc = em.here();
    let exit = eval_jump_if_false(cond, cx, em)?;
    scopes.push(Scope::Loop(LoopScope {
        head_pc,
        exit_jumps: vec![exit],
        break_jumps: Vec::new(),
        cont_jumps: Vec::new(),
        step_stmt: None,
        hold_slots: Vec::new(),
    }));
    Ok(())
}

/// `compileWend`（`ErbProgramCompiler.kt:1879-1888`）：CONTINUE 与回边同落环头（重判条件）；
/// WHILE 锚点无步进（原版 BREAK 只对 FOR/REPEAT 加 LoopStep）。
fn emit_wend(
    s: &SStmt,
    sc: LoopScope,
    cx: &Ctx,
    em: &mut Emitter,
    stale: &mut Option<StaleLoopAnchor>,
) -> Result<(), String> {
    em.patch(&sc.cont_jumps, sc.head_pc);
    back_jump(sc.head_pc, em, cx.o.jump);
    let exit_pc = em.here();
    em.patch(&sc.break_jumps, exit_pc);
    em.patch(&sc.exit_jumps, exit_pc);
    *stale = Some(StaleLoopAnchor { break_pc: exit_pc, cont_pc: sc.head_pc, step_stmt: None });
    let _ = s;
    Ok(())
}

/// `compileLoop`（`ErbProgramCompiler.kt:1890-1908`）：判定在尾。有参 = `evalTemp` +
/// `_JUMP_IF_TRUE` 回体首（**不吃 `_EVAL_INT_JZ` 融合**，R4 坑 6）；无参 = 无条件回边。
/// 出口 = 判定之后自然落下；CONTINUE 落判定区。
fn emit_loop(
    s: &SStmt,
    cond: Option<&Expr>,
    sc: LoopScope,
    cx: &Ctx,
    em: &mut Emitter,
    stale: &mut Option<StaleLoopAnchor>,
) -> Result<(), String> {
    let cont_pc = em.here();
    em.patch(&sc.cont_jumps, cont_pc);
    match cond {
        Some(cond) => {
            let c = eval_temp(cond, cx, em)?;
            let pc = em.emit(cx.o.jump_if_true, c as i32, 0, 0);
            em.patch(&[Fixup { pc, operand: 2 }], sc.head_pc);
            em.free(c);
        }
        None => back_jump(sc.head_pc, em, cx.o.jump),
    }
    let exit_pc = em.here();
    em.patch(&sc.break_jumps, exit_pc);
    em.patch(&sc.exit_jumps, exit_pc);
    *stale = Some(StaleLoopAnchor { break_pc: exit_pc, cont_pc, step_stmt: None });
    let _ = s;
    Ok(())
}

/// `compileBreak`（`ErbProgramCompiler.kt:1910-1930`）三档分派：
/// 环内（穿透 IF/SELECT 找最内层循环，`lastOrNull { it is LoopScope }`）→ 补步（仅 FOR）+
/// 跳出口；环外有陈旧锚点 → 沿用旧锚点静默错跳（CMP-33/ADR-005）；环外无锚点 → THROW
/// marker（行级错误时序复刻）。
fn emit_break(
    s: &SStmt,
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
    scopes: &mut Vec<Scope>,
    stale: &mut Option<StaleLoopAnchor>,
) -> Result<(), String> {
    let idx = scopes.iter().rposition(|sc| matches!(sc, Scope::Loop(_)));
    if let Some(i) = idx {
        let step = match &scopes[i] {
            Scope::Loop(l) => l.step_stmt.clone(),
            _ => unreachable!(),
        };
        // 原版怪行为（ADR-005 复刻）：跳出 FOR/REPEAT 前先把循环变量加一步
        // （`FunctionIdentifier.cs:3312-3317`，仅当母块不是 WHILE/DO）。
        if let Some(step) = &step {
            emit_assign_marker(step, cx, ops, cb, em)?;
        }
        let pc = em.emit(cx.o.jump, 0, 0, 0);
        match &mut scopes[i] {
            Scope::Loop(l) => l.break_jumps.push(Fixup { pc, operand: 1 }),
            _ => unreachable!(),
        }
        return Ok(());
    }
    match stale {
        Some(anchor) => {
            if let Some(step) = &anchor.step_stmt {
                emit_assign_marker(step, cx, ops, cb, em)?;
            }
            let pc = em.emit(cx.o.jump, 0, 0, 0);
            em.patch(&[Fixup { pc, operand: 1 }], anchor.break_pc);
            Ok(())
        }
        None => emit_deferred_loop_error("BREAK", s, cx, ops, cb, em),
    }
}

/// `compileContinue`（`ErbProgramCompiler.kt:1932-1943`）：环内 → 跳 cont 锚点
/// （FOR = step marker 处、WHILE = 条件、DO = LOOP 判定区）；环外同 BREAK 的三档。
fn emit_continue(
    s: &SStmt,
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
    scopes: &mut Vec<Scope>,
    stale: &mut Option<StaleLoopAnchor>,
) -> Result<(), String> {
    let idx = scopes.iter().rposition(|sc| matches!(sc, Scope::Loop(_)));
    if let Some(i) = idx {
        let pc = em.emit(cx.o.jump, 0, 0, 0);
        match &mut scopes[i] {
            Scope::Loop(l) => l.cont_jumps.push(Fixup { pc, operand: 1 }),
            _ => unreachable!(),
        }
        return Ok(());
    }
    match stale {
        // CMP-33：沿用旧循环锚点的 CONTINUE 回边目标（原版读的 `func.JumpTo` 就是旧锚点）。
        Some(anchor) => {
            let pc = em.emit(cx.o.jump, 0, 0, 0);
            em.patch(&[Fixup { pc, operand: 1 }], anchor.cont_pc);
            Ok(())
        }
        None => emit_deferred_loop_error("CONTINUE", s, cx, ops, cb, em),
    }
}

/// 循环外的 BREAK/CONTINUE 且函数里**从无循环锚点**时的形态（`emitDeferredLoopError`，
/// `ErbProgramCompiler.kt:1956-1959`）：原版是**行级错误**（装载照常、执行到该行才抛
/// CodeEE，`ErbLoader.cs:1198-1205` 只 Warn(isError) + `Process.cs:1017-1019`），
/// 编译成一条 THROW marker 复刻该时序。**池 raw = what（"BREAK"/"CONTINUE"）**——
/// Kotlin 构造 `InstructionStmt(THROW, arg, line, what)`，第 4 参就是 raw（R4 TODO-3 钉死）。
fn emit_deferred_loop_error(
    what: &str,
    s: &SStmt,
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
) -> Result<(), String> {
    let msg = format!("在REPEAT, FOR, WHILE, DO语法以外使用了\"{what}\"");
    let synth = SStmt {
        line: s.line,
        raw: what.to_string(),
        body: Some(SBody::Plain {
            code: "THROW".to_string(),
            arg: SBuilt {
                is_const: false,
                const_str: String::new(),
                const_int: 0,
                arg: SArg::Expr(Some(Expr::StrLiteral(msg))),
            },
        }),
    };
    // 普通指令路径（`emit_one` 的 Plain 分支同款）：**参数里的表达式不降级**，直接入池 + marker。
    let Some(SBody::Plain { code, arg }) = synth.body.as_ref() else {
        unreachable!()
    };
    let body2 = SBody::Plain { code: code.clone(), arg: arg.clone() };
    let op = ops
        .alias(code.as_str())
        .map(|a| a.opcode as i32)
        .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
    let idx = build_stmt(cb, &synth, &body2)?;
    let _ = cx;
    em.emit(op, idx as i32, 0, NONE);
    Ok(())
}

/// `compileSelect`（`ErbProgramCompiler.kt:1517-1520`）：目标求值进一个整块占用的临时槽，
/// 压 SELECTCASE 作用域。`isStr` = 目标操作数类型是 STR。
///
/// 宽松档拿不到 ERH 的 `#DIMS` 声明，故定向按三段证据（见 [`select_is_str`]）：
/// 目标自身通道 → 目标变量的 `#DIM` 声明（函数私有优先、ERH 全局兜底）→ CASE 值里的字符串证据。
#[allow(clippy::too_many_arguments)]
fn emit_select(
    s: &SStmt,
    si: usize,
    target: &Expr,
    cx: &Ctx,
    em: &mut Emitter,
    scopes: &mut Vec<Scope>,
) -> Result<(), String> {
    let is_str = select_is_str(target, cx.u, si, cx.calls, cx.decls);
    let t = em.alloc();
    // 目标的求值通道 = **声明类型**（`compileSelect` 的 `s.target.operandType`）。宽松档对
    // `#DIMS` 变量只知 Int，故这里直接用定向结论，不回落到 `expr_channel`。
    let ty = if is_str { OperandType::Str } else { OperandType::Int };
    eval_expr_into_channel(target, t, ty, cx, em)?;
    let _ = s;
    scopes.push(Scope::Select(SelectScope {
        target_slot: t,
        is_str,
        exit_jumps: Vec::new(),
        fail_jumps: Vec::new(),
        hit_jumps: Vec::new(),
        body_open: false,
    }));
    Ok(())
}

/// `#EXPR_RETS#`（`ErbProgramCompiler.kt:3867` `EXPR_STR_TEMP_PREFIX`）：字符串 CASE 的目标
/// 读取哨兵名。
const EXPR_STR_TEMP_PREFIX: &str = "#EXPR_RETS#";

/// 表达式的字符串证据（只用于 SELECTCASE 目标定向，不参与表达式通道判定）。
fn expr_str_hint(e: &Expr, u: &Unit, calls: &Calls, decls: &DeclTypes) -> bool {
    if expr_channel(e, calls) == OperandType::Str {
        return true;
    }
    if let Expr::VarRef { name, .. } = e {
        if let Some(ty) = u.local_vars.get(&name.to_uppercase()) {
            return *ty == OperandType::Str;
        }
        if let Some(ty) = decls.get(name) {
            return ty == OperandType::Str;
        }
    }
    false
}

/// SELECTCASE 目标的字符串定向（`compileSelect` 的 `s.target.operandType == STR`）。
///
/// 宽松档没有 ERH 符号表，故按三段证据，优先级从高到低：
/// 1. 目标自身通道（`#FUNCTIONS` 方法 / 内建串变量 / 串字面量）；
/// 2. 目标变量的 `#DIM` 声明 —— **函数私有优先**（`#DIMS O_DATA` 在 `FREE_ACT_*.ERB` 的
///    标签行后），ERH 全局兜底；
/// 3. 本条 SELECTCASE 内（不含嵌套块）任一 CASE 值带字符串证据 —— 装载期保证「值与目标同型」，
///    值里出现串即目标为串（判例 `SELECTCASE O_DATA` + `CASE OBJKEY_名称`）。
fn select_is_str(target: &Expr, u: &Unit, si: usize, calls: &Calls, decls: &DeclTypes) -> bool {
    if expr_str_hint(target, u, calls, decls) {
        return true;
    }
    let mut depth = 0i32;
    for s in u.stmts.iter().skip(si + 1) {
        match s.body.as_ref() {
            Some(SBody::Select { .. }) => depth += 1,
            Some(SBody::EndSelect) => {
                if depth == 0 {
                    break;
                }
                depth -= 1;
            }
            Some(SBody::Case { terms }) if depth == 0 => {
                if terms.iter().any(|c| {
                    c.left.as_ref().map(|e| expr_str_hint(e, u, calls, decls)).unwrap_or(false)
                        || c.right.as_ref().map(|e| expr_str_hint(e, u, calls, decls)).unwrap_or(false)
                }) {
                    return true;
                }
            }
            _ => {}
        }
    }
    false
}

/// `compileCase`（`ErbProgramCompiler.kt:1541-1599`）。
///
/// 失配链分两层：**本 CASE 内**各 caseExp 之间局部回填（落到下一个值的比较起点），只有
/// **最后一个** caseExp 的失配进 `fail_jumps`（跨 CASE 回填）。`CASE 1, 2` 的第二值起
/// 才是活代码 —— 把全部失配塞进 `fail_jumps` 会让它们变死代码（旧实现的坑）。
fn emit_case(
    s: &SStmt,
    terms: &[CaseExpr],
    cx: &Ctx,
    em: &mut Emitter,
    scopes: &mut Vec<Scope>,
) -> Result<(), String> {
    if terms.is_empty() {
        // CMP-31：`CASE` 零条件 = 原版装载期错误行（spec: ErbLoader.cs:1309-1312）。
        return Err(format!("CASE 缺少条件（spec: ErbLoader.cs:1309-1312 MissingArg，行 {}）", s.line));
    }
    let sc = top_select_mut(scopes, "CASE")?;
    if sc.body_open {
        let pc = em.emit(cx.o.jump, 0, 0, 0);
        sc.exit_jumps.push(Fixup { pc, operand: 1 });
    }
    sc.body_open = false;
    let here = em.here();
    em.patch(&sc.fail_jumps, here); // 上一 CASE 失配 → 本 CASE 比较起点
    sc.fail_jumps.clear();
    let last = terms.len() - 1;
    for (i, ce) in terms.iter().enumerate() {
        // 本 caseExp 自己的失配跳转（TO 有下界/上界两处）
        let mut fails: Vec<Fixup> = Vec::new();
        match ce.kind {
            CaseKind::Normal => case_normal(sc, ce, s.line, &mut fails, cx, em)?,
            CaseKind::To => case_to(sc, ce, s.line, &mut fails, cx, em)?,
            CaseKind::Is => case_is(sc, ce, s.line, &mut fails, cx, em)?,
        }
        if i == last {
            sc.fail_jumps.extend(fails); // 全部失配 → 下一 CASE / 出口
        } else {
            let here = em.here();
            em.patch(&fails, here); // 本值失配 → 继续试下一个值
        }
    }
    let here = em.here();
    em.patch(&sc.hit_jumps, here); // 命中 → 体首
    sc.hit_jumps.clear();
    sc.body_open = true;
    Ok(())
}

/// `compileCaseNormal`（`ErbProgramCompiler.kt:1573-1599`）。
fn case_normal(
    sc: &mut SelectScope,
    ce: &CaseExpr,
    _line: i32,
    fails: &mut Vec<Fixup>,
    cx: &Ctx,
    em: &mut Emitter,
) -> Result<(), String> {
    let Some(v) = ce.left.as_ref() else {
        return Ok(());
    };
    if !sc.is_str {
        let vt = eval_temp(v, cx, em)?;
        let c = em.alloc();
        em.emit(cx.o.eq, c as i32, sc.target_slot as i32, vt as i32);
        em.free(vt);
        let pc = em.emit(cx.o.jump_if_true, c as i32, 0, 0);
        sc.hit_jumps.push(Fixup { pc, operand: 2 });
        let pc = em.emit(cx.o.jump_if_false, c as i32, 0, 0);
        fails.push(Fixup { pc, operand: 2 });
        em.free(c);
    } else {
        // 字符串目标只求值一次：比较经表达式池（`Binary(EQUAL, 哨兵, 值)`，结果是 INT）。
        let cmp = Expr::Binary {
            op: OperatorCode::Equal,
            left: Box::new(select_target_read(sc)),
            right: Box::new(v.clone()),
            ty: OperandType::Int,
        };
        let c = eval_temp(&cmp, cx, em)?;
        let pc = em.emit(cx.o.jump_if_true, c as i32, 0, 0);
        sc.hit_jumps.push(Fixup { pc, operand: 2 });
        let pc = em.emit(cx.o.jump_if_false, c as i32, 0, 0);
        fails.push(Fixup { pc, operand: 2 });
        em.free(c);
    }
    Ok(())
}

/// `compileCaseTo`（`ErbProgramCompiler.kt:1601-1637`）。
fn case_to(
    sc: &mut SelectScope,
    ce: &CaseExpr,
    line: i32,
    fails: &mut Vec<Fixup>,
    cx: &Ctx,
    em: &mut Emitter,
) -> Result<(), String> {
    let (Some(l), Some(r)) = (ce.left.as_ref(), ce.right.as_ref()) else {
        return Err(format!("CASE TO 缺少端点（行 {line}）"));
    };
    if !sc.is_str {
        let lt = eval_temp(l, cx, em)?;
        let c1 = em.alloc();
        em.emit(cx.o.ge, c1 as i32, sc.target_slot as i32, lt as i32);
        em.free(lt);
        // 下界失配 → 下一个值（上界不求值：spec `CaseExpression.cs:47-54`）。
        let pc = em.emit(cx.o.jump_if_false, c1 as i32, 0, 0);
        fails.push(Fixup { pc, operand: 2 });
        em.free(c1);
        let rt = eval_temp(r, cx, em)?;
        let c2 = em.alloc();
        em.emit(cx.o.le, c2 as i32, sc.target_slot as i32, rt as i32);
        em.free(rt);
        let pc = em.emit(cx.o.jump_if_true, c2 as i32, 0, 0);
        sc.hit_jumps.push(Fixup { pc, operand: 2 });
        // 上界失配必须显式跳过本 CASE：不发这条就退化成「只判下界」。
        let pc = em.emit(cx.o.jump_if_false, c2 as i32, 0, 0);
        fails.push(Fixup { pc, operand: 2 });
        em.free(c2);
    } else {
        // CORE-01：字符串 TO 不走运算符重载，走 `!(a > b)` 短路区间判定（`strCaseRange`）。
        let range = str_case_range(select_target_read(sc), l, r);
        let c = eval_temp(&range, cx, em)?;
        let pc = em.emit(cx.o.jump_if_true, c as i32, 0, 0);
        sc.hit_jumps.push(Fixup { pc, operand: 2 });
        let pc = em.emit(cx.o.jump_if_false, c as i32, 0, 0);
        fails.push(Fixup { pc, operand: 2 });
        em.free(c);
    }
    Ok(())
}

/// `compileCaseIs`（`ErbProgramCompiler.kt:1639-1662`）。
fn case_is(
    sc: &mut SelectScope,
    ce: &CaseExpr,
    line: i32,
    fails: &mut Vec<Fixup>,
    cx: &Ctx,
    em: &mut Emitter,
) -> Result<(), String> {
    let (Some(v), Some(op)) = (ce.left.as_ref(), ce.op) else {
        return Err(format!("CASE IS 缺少比较值（行 {line}）"));
    };
    if !sc.is_str {
        let cmp = match op {
            OperatorCode::Equal => cx.o.eq,
            OperatorCode::NotEqual => cx.o.ne,
            OperatorCode::Less => cx.o.lt,
            OperatorCode::LessEqual => cx.o.le,
            OperatorCode::Greater => cx.o.gt,
            OperatorCode::GreaterEqual => cx.o.ge,
            other => return Err(format!("CASE IS 不支持运算符 {other:?}（行 {line}）")),
        };
        let vt = eval_temp(v, cx, em)?;
        let c = em.alloc();
        em.emit(cmp, c as i32, sc.target_slot as i32, vt as i32);
        em.free(vt);
        let pc = em.emit(cx.o.jump_if_true, c as i32, 0, 0);
        sc.hit_jumps.push(Fixup { pc, operand: 2 });
        let pc = em.emit(cx.o.jump_if_false, c as i32, 0, 0);
        fails.push(Fixup { pc, operand: 2 });
        em.free(c);
    } else {
        let cmp = Expr::Binary {
            op,
            left: Box::new(select_target_read(sc)),
            right: Box::new(v.clone()),
            ty: OperandType::Int,
        };
        let c = eval_temp(&cmp, cx, em)?;
        let pc = em.emit(cx.o.jump_if_true, c as i32, 0, 0);
        sc.hit_jumps.push(Fixup { pc, operand: 2 });
        let pc = em.emit(cx.o.jump_if_false, c as i32, 0, 0);
        fails.push(Fixup { pc, operand: 2 });
        em.free(c);
    }
    Ok(())
}

/// 字符串 CASE 的目标读取节点：零参哨兵 `#EXPR_RETS#<targetSlot>`（读调用方帧局部槽）。
fn select_target_read(sc: &SelectScope) -> Expr {
    Expr::FuncCall {
        name: format!("{EXPR_STR_TEMP_PREFIX}{}", sc.target_slot),
        args: Vec::new(),
        ty: OperandType::Str,
    }
}

/// `strCaseRange`（`Expr.kt:1042-1058`）：`!(lo > target) && !(target > hi)`（短路保序）。
fn str_case_range(target: Expr, lo: &Expr, hi: &Expr) -> Expr {
    let lower_ok = Expr::Unary {
        op: OperatorCode::Not,
        operand: Box::new(Expr::Binary {
            op: OperatorCode::Greater,
            left: Box::new(lo.clone()),
            right: Box::new(target.clone()),
            ty: OperandType::Int,
        }),
    };
    let upper_ok = Expr::Unary {
        op: OperatorCode::Not,
        operand: Box::new(Expr::Binary {
            op: OperatorCode::Greater,
            left: Box::new(target),
            right: Box::new(hi.clone()),
            ty: OperandType::Int,
        }),
    };
    Expr::Binary {
        op: OperatorCode::And,
        left: Box::new(lower_ok),
        right: Box::new(upper_ok),
        ty: OperandType::Int,
    }
}

/// `compileCaseElse`（`ErbProgramCompiler.kt:1678-1685`）。
fn emit_case_else(
    s: &SStmt,
    cx: &Ctx,
    em: &mut Emitter,
    scopes: &mut Vec<Scope>,
) -> Result<(), String> {
    let sc = top_select_mut(scopes, "CASEELSE")?;
    if sc.body_open {
        let pc = em.emit(cx.o.jump, 0, 0, 0);
        sc.exit_jumps.push(Fixup { pc, operand: 1 });
    }
    sc.body_open = false;
    let here = em.here();
    em.patch(&sc.fail_jumps, here); // 全部未命中 → ELSE 体
    sc.fail_jumps.clear();
    sc.body_open = true;
    let _ = s;
    Ok(())
}

/// `compileEndSelect`（`ErbProgramCompiler.kt:1687-1695`）。
fn emit_end_select(s: &SStmt, cx: &Ctx, em: &mut Emitter, scopes: &mut Vec<Scope>) -> Result<(), String> {
    let mut sc = match scopes.pop() {
        Some(Scope::Select(s)) => s,
        Some(other) => {
            scopes.push(other);
            return Err(format!("ENDSELECT 与 SELECTCASE 块不匹配（行 {}）", s.line));
        }
        None => return Err(format!("ENDSELECT 没有对应的 SELECTCASE（行 {}）", s.line)),
    };
    if sc.body_open {
        let pc = em.emit(cx.o.jump, 0, 0, 0);
        sc.exit_jumps.push(Fixup { pc, operand: 1 });
    }
    let here = em.here();
    em.patch(&sc.fail_jumps, here); // 无 CASEELSE 且全部未命中 → 出口
    em.patch(&sc.exit_jumps, here);
    em.free(sc.target_slot);
    Ok(())
}

/// `stageArgs` + `emitCall`（`ErbProgramCompiler.kt:2032-2096` / `:2148-2172`）：语句位静态
/// `CALL` / `CALLF`。
///
/// 两段式，次序不能换：**先把全部实参按升序求值进临时槽**（`alloc` → `evalExprTo`），
/// 再按 int / str 两个独立桶**从 0 重新归位**（槽号 ≠ 桶号时发 `_MOV_INT` / `_MOV_STR`，
/// `a`=桶号、`b`=临时槽号、`c`=0），然后 `free`，最后一条 `_CALL`（`a` 留 0，闸按目标名比
/// `b`=argc、`c`=NONE）。桶号与临时槽共用同一槽空间，故函数级临时起点必须 ≥ `maxArgc`。
fn emit_call(
    s: &SStmt,
    name: &str,
    args: &[Expr],
    cx: &Ctx,
    em: &mut Emitter,
) -> Result<(), String> {
    let _ = s;
    let given: Vec<Option<Expr>> = args.iter().cloned().map(Some).collect();
    let row = pad_omitted_args(name, &given, cx.calls, cx.decls);
    stage_args_into(&row, cx, em)?;
    let pc = em.emit(cx.o.call, 0, row.len() as i32, NONE);
    em.out[pc].target = Some(name.to_string());
    Ok(())
}

/// `stageArgs` 的发射段（`ErbProgramCompiler.kt:2039-2096`）：**升序求值进临时槽** →
/// 按 int / str 两个独立桶从 0 归位（槽号 ≠ 桶号才发 `_MOV_INT` / `_MOV_STR`）→ `free` →
/// 末尾把 `row.size` 推进函数级 `maxArgc`（`:2094`）。
///
/// 桶号与临时槽共用槽空间，故函数级临时起点必须 ≥ `maxArgc`；该上限由 [`emit_unit`] 的
/// 探测遍量出。
fn stage_args_into(row: &[Option<Expr>], cx: &Ctx, em: &mut Emitter) -> Result<(), String> {
    let mut temps = Vec::with_capacity(row.len());
    for a in row {
        let t = em.alloc();
        match a {
            Some(e) => eval_expr_into(e, t, cx, em)?,
            // 省略位补 0：`out.emit(_SET_INT, local(t), constant(0), 0)`（`:2040-2043`）。
            None => {
                em.emit_hint(cx.o.set_int, t as i32, 0, 0, OperandHint::Const(0));
            }
        }
        temps.push(t);
    }
    let (mut int_bucket, mut str_bucket) = (0i32, 0i32);
    for (i, a) in row.iter().enumerate() {
        let t = temps[i];
        let is_str = a.as_ref().map(|e| call_arg_ty(e, cx) == OperandType::Str).unwrap_or(false);
        let bucket = if is_str {
            let b = str_bucket;
            str_bucket += 1;
            b
        } else {
            let b = int_bucket;
            int_bucket += 1;
            b
        };
        if t as i32 != bucket {
            let op = if is_str { cx.o.mov_str } else { cx.o.mov_int };
            em.emit(op, bucket, t as i32, 0);
        }
        em.free(t);
    }
    if row.len() > em.max_argc {
        em.max_argc = row.len();
    }
    Ok(())
}

/// `padOmittedArgs`（`ErbProgramCompiler.kt:2123-2140`）：把实参表补到**最后一个可注入默认值
/// 形参位**，省略位填默认值、超出部分留 `None`（`present=false` 的运行期语义）。
/// 无默认值表 / 没有可注入默认值 / 表已齐 → 原样返回。
///
/// 「可注入」= 字面量，或 `#DIM CONST` 表里能折成字面量的常量名（[`injectable_default`]）；
/// 折不了的位（复合表达式 / 未知常量）一律 `None`，不参与补位边界。
fn pad_omitted_args(name: &str, given: &[Option<Expr>], calls: &Calls, decls: &DeclTypes) -> Vec<Option<Expr>> {
    let Some(defs) = calls.defaults_of(name) else {
        return given.to_vec();
    };
    let resolved: Vec<Option<Expr>> = defs.iter().map(|d| d.as_ref().and_then(|e| injectable_default(e, decls))).collect();
    let mut last_default = -1i64;
    for (i, d) in resolved.iter().enumerate() {
        if d.is_some() {
            last_default = i as i64;
        }
    }
    if last_default < 0 {
        return given.to_vec();
    }
    let size = std::cmp::max(given.len(), last_default as usize + 1);
    if size == given.len() {
        return given.to_vec();
    }
    let mut out = Vec::with_capacity(size);
    for i in 0..size {
        let g = given.get(i).cloned().unwrap_or(None);
        out.push(g.or_else(|| resolved.get(i).cloned().unwrap_or(None)));
    }
    out
}

/// 默认值 → 可注入的字面量：字面量原样；裸常量名查 `DeclTypes::konst`；其余 `None`。
fn injectable_default(d: &Expr, decls: &DeclTypes) -> Option<Expr> {
    match d {
        Expr::IntLiteral(_) | Expr::StrLiteral(_) => Some(d.clone()),
        Expr::VarRef { name, is_const: true, indices, .. } if indices.is_empty() => decls.konst(name).cloned(),
        _ => None,
    }
}

/// `CALL` 实参的操作数类型：**声明优先**（函数私有 `#DIM` → ERH 全局 `#DIM`），
/// 再退到解析期类型（字面量 / 表达式通道 / `#FUNCTION` 返回型）。
/// 这一项决定 `_MOV_INT` / `_MOV_STR` 与桶号，**不能**只信解析期缺省的 Int。
fn call_arg_ty(e: &Expr, cx: &Ctx) -> OperandType {
    arg_ty(e, cx.u, cx.decls, cx.calls)
}

/// [`call_arg_ty`] 的免 `Ops` 版（`needs_arg_staging` 用：它只判类型，不发射）。
fn arg_ty(e: &Expr, u: &Unit, decls: &DeclTypes, calls: &Calls) -> OperandType {
    match e {
        Expr::VarRef { name, .. } => {
            let up = name.to_uppercase();
            if let Some(ty) = u.local_vars.get(&up).copied().or_else(|| decls.get(&up)) {
                return ty;
            }
            // 方法内**隐式变量**（原版符号表里是内建声明，:`548-586` 的分类面）：
            // 不补这一层，`RETURN_CAP(ARGS, …)` 这类实参就会被折成 INT 桶（判例
            // `PRINT_HASPENIS` 基线 `_MOV_STR a=1` vs 自侧 `_MOV_INT a=0`）。
            if let Some(ty) = implicit_var_ty(&up) {
                return ty;
            }
            expr_channel(e, calls)
        }
        // 三目：解析期 `ty` 是**解析期**两支统一出来的，看不到符号表 —— 表达式位用户方法
        // 调用此时已折成 `#EXPR_RETS#k` 哨兵，但解析期是宽松表，`#FUNCTIONS` 的返回型只有
        // 收口后的 `calls.kind` 知道。两支都是 STR 时按 STR 走（判例 `PRINT_HASPENIS`
        // 基线 `_MOV_STR a=1` vs 自侧 `_MOV_INT a=0`，两支都是 `#SPLIT_SINGLE`）。
        Expr::Ternary {
            if_true,
            if_false,
            ty,
            ..
        } => {
            let t = arg_ty(if_true, u, decls, calls);
            let f = arg_ty(if_false, u, decls, calls);
            if t == OperandType::Str && f == OperandType::Str {
                OperandType::Str
            } else {
                *ty
            }
        }
        _ => expr_channel(e, calls),
    }
}

/// 方法内隐式变量的声明类型（`ARG`/`ARGS`/`RESULT`/`RESULTS`/`LOCAL*`）。
/// 只在 `local_vars`/`decls` 查不到时兜底 —— 显式声明优先。
fn implicit_var_ty(upper: &str) -> Option<OperandType> {
    match upper {
        "ARGS" | "ARGSS" | "LOCALS" | "LOCALSS" | "RESULTS" => Some(OperandType::Str),
        "ARG" | "RESULT" | "LOCAL" => Some(OperandType::Int),
        _ => None,
    }
}


fn emit_returnf(
    value: Option<&Expr>,
    cx: &Ctx,
    em: &mut Emitter,
) -> Result<(), String> {
    if cx.u.returns_float {
        match value {
            Some(e) if e.operand_type() == OperandType::Float => {
                let mark = em.pending.len();
                lower_expr(e, cx, em)?;
                em.emit_expr(cx.o.retf, 0, 0, 0);
                em.drain_rets(mark);
            }
            Some(e) => {
                // 类型不符（整型/串表达式落进浮点方法）：原版静默得 0.0，但表达式**仍要求值**
                // （副作用不丢，`ErbProgramCompiler.kt:1373`）。
                let t = eval_expr_to(e, cx, em)?;
                em.free(t);
                em.emit(cx.o.retf, NONE, 0, 0);
            }
            None => {
                em.emit(cx.o.retf, NONE, 0, 0);
            }
        }
        return Ok(());
    }
    let t = match value {
        Some(e) => Some(eval_expr_to(e, cx, em)?),
        None => None,
    };
    let src = t.map(|x| x as i32).unwrap_or(NONE);
    em.emit(if cx.u.returns_str { cx.o.rets } else { cx.o.ret }, src, 0, 0);
    if let Some(t) = t {
        em.free(t);
    }
    Ok(())
}

/// 表达式**通道**：`_EVAL_INT` / `_EVAL_STR` 的选择依据。
///
/// 根节点是用户方法调用时按**符号表声明**定通道（`ExprCallTable.classify`：
/// `#FUNCTIONS` → STR，`#FUNCTION` → INT）。自侧宽松表对返回类型未知，`ty` 一律折 INT，
/// 直接吃 `operand_type()` 会把 `RETURNF NAME_IRAI_ACT()`（`#FUNCTIONS`、零形参）
/// 判成 `_EVAL_INT` 且不发 `_CALL`（判例 `COM367_DISPLAY` 预测 4 vs 基线 5）。
fn expr_channel(e: &Expr, calls: &Calls) -> OperandType {
    if let Expr::FuncCall { name, .. } = e {
        if let Some(is_str) = calls.kind(name) {
            return if is_str { OperandType::Str } else { OperandType::Int };
        }
    }
    e.operand_type()
}

/// `evalExprTo`（`ErbProgramCompiler.kt:1076-1097`）：表达式 → 临时槽；返回槽号（未释放）。
fn eval_expr_to(e: &Expr, cx: &Ctx, em: &mut Emitter) -> Result<usize, String> {
    let t = em.alloc();
    eval_expr_into(e, t, cx, em)?;
    Ok(t)
}

/// [`eval_expr_to`] 的「写进指定槽」版（`compileSelect` 的目标槽先占用再求值，
/// `ErbProgramCompiler.kt:1518-1519` 的 `t = alloc(); evalExprTo(s.target, local(t), …)`）。
fn eval_expr_into(e: &Expr, t: usize, cx: &Ctx, em: &mut Emitter) -> Result<(), String> {
    // 通道 = 声明优先的类型（`_EVAL_INT` / `_EVAL_STR` 的选择依据是原版表达式节点的
    // `operandType`，即符号表声明类型；`ARGS` 之类隐式变量也在这层定）。
    let ty = arg_ty(e, cx.u, cx.decls, cx.calls);
    eval_expr_into_channel(e, t, ty, cx, em)
}

/// [`eval_expr_into`] 的**显式通道**版：字面量照字面量类型走，其余按给定通道选 `_EVAL_INT` /
/// `_EVAL_STR`（`ExpressionEvaluator` 的分派面）。
///
/// 通道判据按**降级后**的树：`lowerFuncCall` 的产物是零参哨兵（`#EXPR_RET#k` / `#EXPR_RETS#k`），
/// 其 `operandType` 才是原版 `_EVAL_*` 的分派依据（`ErbProgramCompiler.kt:1079-1084`）。
fn eval_expr_into_channel(
    e: &Expr,
    t: usize,
    ty: OperandType,
    cx: &Ctx,
    em: &mut Emitter,
) -> Result<(), String> {
    let mark = em.pending.len();
    let e2 = lower_expr(e, cx, em)?;
    match &e2 {
        Expr::IntLiteral(v) => em.emit_hint(cx.o.set_int, t as i32, 0, 0, OperandHint::Const(*v)),
        Expr::StrLiteral(v) => em.emit_hint(cx.o.set_str, t as i32, 0, 0, OperandHint::Str(v.clone())),
        _ => match ty {
            OperandType::Int => em.emit_expr(cx.o.eval_int, 0, t as i32, 0),
            OperandType::Str => em.emit_expr(cx.o.eval_str, 0, t as i32, 0),
            // `#DIMF` 浮点实参 / `#FUNCTIONF` 浮点值：`evalTempFloatBits`（`:1112-1128`）——
            // 求值结果按 `doubleToRawLongBits` **位型落整型槽**，运行期再按浮点重解释。
            OperandType::Float => em.emit_expr(cx.o.eval_float, 0, t as i32, 0),
        },
    };
    em.drain_rets(mark);
    Ok(())
}

/// `evalTemp`（`ErbProgramCompiler.kt:1099-1103`）：`alloc` → 求值 → 槽号（未释放）。
fn eval_temp(e: &Expr, cx: &Ctx, em: &mut Emitter) -> Result<usize, String> {
    eval_expr_to(e, cx, em)
}

/// `evalJumpIfFalse`（`ErbProgramCompiler.kt:1143-1175`）：条件求值 + 跳假，返回待回填 Fixup。
///
/// 融合口径（`fuseEvalJump` **缺省开**）：条件不是字面量且为 INT 时发一条 `_EVAL_INT_JZ`
/// （a=表达式根、b=目标槽、c=相对偏移）；字面量/字符串走 `_SET_*`/`_EVAL_STR` + `_JUMP_IF_FALSE`。
/// 判定一律按**降级后**的树（`lowered.operandType`，`:1153`）。
fn eval_jump_if_false(e: &Expr, cx: &Ctx, em: &mut Emitter) -> Result<Fixup, String> {
    let t = em.alloc();
    let mark = em.pending.len();
    let e2 = lower_expr(e, cx, em)?;
    let fused = !matches!(e2, Expr::IntLiteral(_) | Expr::StrLiteral(_))
        && arg_ty(&e2, cx.u, cx.decls, cx.calls) == OperandType::Int;
    if fused {
        let pc = em.emit_expr(cx.o.eval_int_jz, 0, t as i32, 0);
        em.drain_rets(mark);
        em.free(t);
        return Ok(Fixup { pc, operand: 3 });
    }
    match &e2 {
        Expr::IntLiteral(v) => em.emit_hint(cx.o.set_int, t as i32, 0, 0, OperandHint::Const(*v)),
        Expr::StrLiteral(v) => em.emit_hint(cx.o.set_str, t as i32, 0, 0, OperandHint::Str(v.clone())),
        _ => match arg_ty(&e2, cx.u, cx.decls, cx.calls) {
            OperandType::Int => return Err("INT 条件应已走融合分支（内部错误）".to_string()),
            OperandType::Str => em.emit_expr(cx.o.eval_str, 0, t as i32, 0),
            OperandType::Float => {
                return Err(format!("浮点表达式不能直接用于整型上下文（需 TOINT 转换）：{:?}", e.describe()))
            }
        },
    };
    em.drain_rets(mark);
    let pc = em.emit(cx.o.jump_if_false, t as i32, 0, 0);
    em.free(t);
    Ok(Fixup { pc, operand: 2 })
}

/// 只预测指令流、不保留池（单测与离线探测用；池写入走 [`emit_unit`]）。
pub fn predict(u: &Unit, ops: &OpcodeTable, calls: &Calls) -> Result<Vec<Pred>, String> {
    predict_with(u, ops, calls, &DeclTypes::default())
}

/// [`predict`] 的带声明表版（`decls` 只影响 SELECTCASE 目标的字符串定向）。
pub fn predict_with(
    u: &Unit,
    ops: &OpcodeTable,
    calls: &Calls,
    decls: &DeclTypes,
) -> Result<Vec<Pred>, String> {
    let mut cb = CodeBuilder::new();
    emit_unit(u, ops, calls, decls, &mut cb).map(|(preds, _)| preds)
}

/// `#EXPR_RET#`（`ErbProgramCompiler.kt:3846` `EXPR_TEMP_PREFIX`）：整数返回哨兵名前缀。
/// 与 [`EXPR_STR_TEMP_PREFIX`] 并列（字符串通道那支是 `#EXPR_RETS#`）。
const EXPR_TEMP_PREFIX: &str = "#EXPR_RET#";

/// [`lower_arg`] 的带常量缓存版（`SBuilt` = 参数记录 + `isConst`/`constStr`/`constInt`）。
/// 三个缓存在解析期就定了，降级不碰它们。
fn lower_built(b: &SBuilt, cx: &Ctx, em: &mut Emitter) -> Result<SBuilt, String> {
    Ok(SBuilt {
        is_const: b.is_const,
        const_str: b.const_str.clone(),
        const_int: b.const_int,
        arg: lower_arg(&b.arg, cx, em)?,
    })
}

/// 语句参数里的表达式位调用降级（`lowerStatementForPool` 的两族分支）。
///
/// 赋值族：**目标先、右值后**（`ErbProgramCompiler.kt:2709-2713`：`lowerVarRef(s.dest)` 在
/// `lowerExpr(term)` 之前）；PRINT 族：词项按出现序（`:2735-2753`）。
///
/// 返回**降级后的参数记录**：池里必须是哨兵树而不是原调用节点（原节点落池会让运行期在
/// marker 处再调一次，伪造副作用）。
fn lower_arg(a: &SArg, cx: &Ctx, em: &mut Emitter) -> Result<SArg, String> {
    match a {
        SArg::Expr(Some(e)) => Ok(SArg::Expr(Some(lower_expr(e, cx, em)?))),
        SArg::Expr(None) => Ok(SArg::Expr(None)),
        SArg::PrintV(terms) => {
            let mut out = Vec::with_capacity(terms.len());
            for e in terms {
                out.push(lower_expr(e, cx, em)?);
            }
            Ok(SArg::PrintV(out))
        }
        SArg::Set { dest, term, add_const } => {
            let d2 = lower_expr(dest, cx, em)?;
            let t2 = match term {
                Some(t) => Some(lower_expr(t, cx, em)?),
                None => None,
            };
            Ok(SArg::Set { dest: d2, term: t2, add_const: *add_const })
        }
        SArg::SetArray { dest, terms, ints, strs } => {
            let d2 = lower_expr(dest, cx, em)?;
            let mut t2 = Vec::with_capacity(terms.len());
            for t in terms {
                t2.push(match t {
                    Some(e) => Some(lower_expr(e, cx, em)?),
                    None => None,
                });
            }
            Ok(SArg::SetArray { dest: d2, terms: t2, ints: ints.clone(), strs: strs.clone() })
        }
        SArg::ExprArray(terms) => {
            let mut out = Vec::with_capacity(terms.len());
            for t in terms {
                out.push(match t {
                    Some(e) => Some(lower_expr(e, cx, em)?),
                    None => None,
                });
            }
            Ok(SArg::ExprArray(out))
        }
        SArg::Void => Ok(SArg::Void),
        SArg::Color { rgb, r, g, b } => {
            let mut out = [None, None, None, None];
            for (k, e) in [rgb, r, g, b].iter().enumerate() {
                if let Some(x) = e {
                    out[k] = Some(lower_expr(x, cx, em)?);
                }
            }
            let [rgb, r, g, b] = out;
            Ok(SArg::Color { rgb, r, g, b })
        }
        SArg::Times { dest, bits } => Ok(SArg::Times { dest: lower_expr(dest, cx, em)?, bits: *bits }),
        SArg::VarSet { dest, term, start, end } => {
            let d = lower_expr(dest, cx, em)?;
            let mut out = [None, None, None];
            for (k, e) in [term, start, end].iter().enumerate() {
                if let Some(x) = e {
                    out[k] = Some(lower_expr(x, cx, em)?);
                }
            }
            let [term, start, end] = out;
            Ok(SArg::VarSet { dest: d, term, start, end })
        }
        // 数据节家族（`PrintDataStmt` / `DataStmt` / `DataListStmt`）在
        // `lowerStatementForPool` 里**整条豁免**，参数里的表达式位调用不降级
        // （`ErbProgramCompiler.kt:2789-2801`）；这两支只为穷尽性存在，恒原样返回。
        SArg::PrintData { .. } | SArg::StrData { .. } => Ok(a.clone()),
    }
}

/// 递归降级表达式树（遍历序 = `Expr` 求值器实际求值序，`ErbProgramCompiler.kt:2221-2279`）。
/// 表达式位用户方法调用降级（`ErbProgramCompiler.kt:2653-2694` 的 `lowerFuncCall`）。
///
/// 通道一律按**符号表**（`Calls::kind`）判，不看自侧 `ty`：Kotlin 的 `fc.operandType`
/// 来自完整符号表，与 `classify` 恒一致；自侧宽松档把未知返回类型折 INT，用 `ty` 过滤
/// 会让 `#FUNCTIONS` 的无参调用悄悄留在节点里（判例 `RETURNF NAME_IRAI_ACT()`）。
fn lower_expr(e: &Expr, cx: &Ctx, em: &mut Emitter) -> Result<Expr, String> {
    match e {
        Expr::FuncCall { name, args, ty } => {
            // 形状内联先行（`tryInlineShape`，`ErbProgramCompiler.kt:2654`）：单参 int
            // 表达式位、实参无嵌套调用、体形状命中 ⇒ 整个调用折成表达式树，**不发射指令**。
            if *ty == OperandType::Int && args.len() == 1 {
                if let Some(Some(arg)) = args.first() {
                    if let Some(shape) = cx.calls.inline_shape(name, arg) {
                        return Ok(shape);
                    }
                }
            }
            // 实参**升序**降级（内层调用前导先发射；`ErbProgramCompiler.kt:2665-2669`）。
            let mut lowered: Vec<Option<Expr>> = Vec::with_capacity(args.len());
            for a in args {
                lowered.push(match a {
                    None => None,
                    Some(x) => Some(lower_expr(x, cx, em)?),
                });
            }
            match cx.calls.kind(name) {
                Some(is_str) => {
                    // 浮点实参走 `evalTempFloatBits`（`_EVAL_FLOAT`，`:2050-2056`），归下一子项；
                    // 本批由 `needs_arg_staging` 整体判未纳，正常路径不该走到这里。
                    if lowered.iter().flatten().any(|x| call_arg_ty(x, cx) == OperandType::Float) {
                        return Err(format!(
                            "#DIMF 浮点实参未实现（_EVAL_FLOAT 归 d-6b 下一子项）：{name}"
                        ));
                    }
                    // `stageArgs` 内含缺省补位（`padOmittedArgs`，`:2123-2140`）。
                    let row = pad_omitted_args(name, &lowered, cx.calls, cx.decls);
                    stage_args_into(&row, cx, em)?;
                    // 调用方帧的匿名返回临时槽（`ret = alloc(); emitCall(..., local(ret))`）。
                    let ret = em.alloc();
                    let b = (row.len() as i32) | if is_str { STR_RET_BIT } else { 0 };
                    let pc = em.emit(cx.o.call, 0, b, ret as i32);
                    em.out[pc].target = Some(name.to_uppercase());
                    em.pending.push(ret);
                    // 降级产物 = 零参哨兵（读调用方帧局部槽）；外层 `_EVAL_*` 挂在它上面。
                    let (sentinel, sty) = if is_str {
                        (format!("{EXPR_STR_TEMP_PREFIX}{ret}"), OperandType::Str)
                    } else {
                        (format!("{EXPR_TEMP_PREFIX}{ret}"), OperandType::Int)
                    };
                    Ok(Expr::FuncCall { name: sentinel, args: Vec::new(), ty: sty })
                }
                None => {
                    // 内建/未知名：节点保持（运行期求值），但**实参里的调用仍要降级**
                    // （内建实参是严格求值位，`:2221-2243` 的 `lowerExpr` 对它们照常递归）。
                    Ok(Expr::FuncCall { name: name.clone(), args: lowered, ty: *ty })
                }
            }
        }
        Expr::Binary { op, left, right, ty } => {
            if matches!(
                op,
                OperatorCode::And | OperatorCode::Or | OperatorCode::Nand | OperatorCode::Nor
            ) {
                // 短路右位不前移（`:2261-2266`）。
                let l = lower_expr(left, cx, em)?;
                return Ok(Expr::Binary { op: *op, left: Box::new(l), right: right.clone(), ty: *ty });
            }
            let right_first = matches!(op, OperatorCode::Div | OperatorCode::Mod)
                || (matches!(op, OperatorCode::Mult)
                    && *ty == OperandType::Str
                    && left.operand_type() == OperandType::Str);
            if right_first {
                let r = lower_expr(right, cx, em)?;
                let l = lower_expr(left, cx, em)?;
                Ok(Expr::Binary { op: *op, left: Box::new(l), right: Box::new(r), ty: *ty })
            } else {
                let l = lower_expr(left, cx, em)?;
                let r = lower_expr(right, cx, em)?;
                Ok(Expr::Binary { op: *op, left: Box::new(l), right: Box::new(r), ty: *ty })
            }
        }
        Expr::Ternary { cond, if_true, if_false, ty } => {
            // 两分支是短路位，不前移（`:2224-2231`）。
            let c = lower_expr(cond, cx, em)?;
            Ok(Expr::Ternary {
                cond: Box::new(c),
                if_true: if_true.clone(),
                if_false: if_false.clone(),
                ty: *ty,
            })
        }
        Expr::Unary { op, operand } => {
            Ok(Expr::Unary { op: *op, operand: Box::new(lower_expr(operand, cx, em)?) })
        }
        Expr::KeywordIndexArg { expr, var_name, dim } => Ok(Expr::KeywordIndexArg {
            expr: Box::new(lower_expr(expr, cx, em)?),
            var_name: var_name.clone(),
            dim: *dim,
        }),
        Expr::VarRef { name, indices, is_no_arg, ty, is_const, sub_key } => {
            let mut idx = Vec::with_capacity(indices.len());
            for i in indices {
                idx.push(lower_expr(i, cx, em)?);
            }
            Ok(Expr::VarRef {
                name: name.clone(),
                indices: idx,
                is_no_arg: *is_no_arg,
                ty: *ty,
                is_const: *is_const,
                sub_key: sub_key.clone(),
            })
        }
        Expr::Form { parts } => {
            let mut out = Vec::with_capacity(parts.len());
            for p in parts {
                out.push(match p {
                    FormPart::Text(t) => FormPart::Text(t.clone()),
                    FormPart::Embedded { expr, conv } => {
                        let x = lower_expr(expr, cx, em)?;
                        let c = match conv {
                            FormConv::Curly { width, align_left } => FormConv::Curly {
                                width: match width {
                                    Some(w) => Some(Box::new(lower_expr(w, cx, em)?)),
                                    None => None,
                                },
                                align_left: *align_left,
                            },
                            FormConv::Percent { width, align_left } => FormConv::Percent {
                                width: match width {
                                    Some(w) => Some(Box::new(lower_expr(w, cx, em)?)),
                                    None => None,
                                },
                                align_left: *align_left,
                            },
                            // `\@cond?真#假\@` 两分支是短路位（`:2252-2258`）。
                            FormConv::YenAt { if_true, if_false } => FormConv::YenAt {
                                if_true: if_true.clone(),
                                if_false: if_false.clone(),
                            },
                        };
                        FormPart::Embedded { expr: Box::new(x), conv: c }
                    }
                });
            }
            Ok(Expr::Form { parts: out })
        }
        // 字面量 / `NullTerm` / `UnaryAfter`（操作数必为 VarRef 自增位）不降级。
        _ => Ok(e.clone()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bare(name: &str) -> Unit {
        Unit {
            name: name.to_string(),
            arity: 0,
            defaults: Vec::new(),
            is_method: false,
            returns_float: false,
            returns_str: false,
            line: 0,
            stmts: Vec::new(),
            unsupported: 0,
            form_skips: 0,
            local_vars: std::collections::HashMap::new(),
            classes: std::collections::HashMap::new(),
            case_fails: Vec::new(),
        }
    }

    fn opcodes() -> OpcodeTable {
        let p = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/opcodes.tsv");
        OpcodeTable::from_tsv(&fs::read_to_string(p).unwrap()).unwrap()
    }

    /// 一条 `TFLAG:192 = f()` 赋值语句（`F` 是 `#FUNCTION`）。
    fn assign_call_stmt(line: i32) -> SStmt {
        SStmt {
            line,
            raw: format!("TFLAG:192 = f() —— 第 {line} 行"),
            body: Some(SBody::Assign {
                op: "ASSIGNMENT".to_string(),
                arg: SBuilt {
                    is_const: false,
                    const_str: String::new(),
                    const_int: 0,
                    arg: SArg::Set {
                        dest: Expr::VarRef {
                            name: "TFLAG".to_string(),
                            indices: vec![Expr::IntLiteral(192)],
                            is_no_arg: true,
                            ty: OperandType::Int,
                            is_const: false,
                            sub_key: None,
                        },
                        term: Some(Expr::FuncCall {
                            name: "f".to_string(),
                            args: Vec::new(),
                            ty: OperandType::Int,
                        }),
                        add_const: false,
                    },
                },
            }),
        }
    }

    /// `add_statement` 按身份追加：同一条语句追加两次必须各占一条（`Program.addStatement:818`）。
    #[test]
    fn stmt_pool_appends_by_identity() {
        let mut cb = CodeBuilder::new();
        let s = assign_call_stmt(9);
        let body = match &s.body {
            Some(b) => b,
            None => unreachable!(),
        };
        let a = build_stmt(&mut cb, &s, body).unwrap();
        let b = build_stmt(&mut cb, &s, body).unwrap();
        assert_eq!((a, b), (0, 1), "两条相同语句必须各占一条池记录");
        assert_eq!(cb.stmt_count(), 2);
        let sa = cb.statement(a).unwrap();
        let sb = cb.statement(b).unwrap();
        assert_eq!(sa, sb, "字段完全相同（身份不同只体现在下标）");
        assert_eq!(sa.tag, 4);
        assert_eq!(sa.line, 9);
        assert_eq!(cb.stmt_string(sa.code), Some("SET"));
        assert_eq!(cb.stmt_string(sa.raw), Some("TFLAG:192 = f() —— 第 9 行"));
        assert_eq!(sa.arg.as_ref().map(|x| x.tag), Some(36));
    }

    /// 局部池「编码 → 解码 → 模型相等」：池只走段 3 自洽，与基线下标无关。
    #[test]
    fn stmt_pool_roundtrips_locally() {
        let mut cb = CodeBuilder::new();
        let s = assign_call_stmt(11);
        build_stmt(&mut cb, &s, s.body.as_ref().unwrap()).unwrap();
        // PRINT 族一条（常量前导 + 单表达式）。
        let print = SStmt {
            line: 12,
            raw: "PRINTL 行".to_string(),
            body: Some(SBody::Print {
                spec: PrintSpec::parse("PRINTL").unwrap(),
                arg: SBuilt {
                    is_const: true,
                    const_str: "行".to_string(),
                    const_int: 0,
                    arg: SArg::Expr(Some(Expr::StrLiteral("行".to_string()))),
                },
            }),
        };
        build_stmt(&mut cb, &print, print.body.as_ref().unwrap()).unwrap();
        build_synth_result_zero(&mut cb);
        let pool = cb.stmt_pool_snapshot();
        let back = crate::ir::stmt_pool_roundtrip(&pool).unwrap();
        assert_eq!(back, pool);
        assert_eq!(back.stmts.len(), 3);
    }

    /// marker 的 `a` 随局部池连续：语句下标 0..n，合成收尾紧跟其后。
    #[test]
    fn marker_a_follows_local_pool_index() {
        let mut m = bare("F");
        m.is_method = true;
        let calls = Calls::from_units(&[m]);
        let mut u = bare("S");
        u.stmts = vec![assign_call_stmt(13), assign_call_stmt(14)];
        let mut cb = CodeBuilder::new();
        let (p, labels) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        assert!(labels.is_empty(), "无标签函数 labels 必空");
        // 两语句（各 1 前导 `_CALL` + 1 marker）+ 合成 `RESULT = 0` marker + `_RET`。
        assert_eq!(p.len(), 6);
        let markers: Vec<i32> = p
            .iter()
            .filter(|x| (29..=197).contains(&x.inst.op))
            .map(|x| x.inst.a)
            .collect();
        assert_eq!(markers, vec![0, 1, 2], "marker 的 a 必须是局部池下标");
        assert_eq!(cb.stmt_count(), 3);
        let synth = cb.statement(2).unwrap();
        assert_eq!(synth.line, -1);
        assert_eq!(cb.stmt_string(synth.raw), Some("RESULT = 0"));
    }

    /// `TFLAG:192 = F()`（`F` 是 `#FUNCTION`）：表达式位降级先发 `_CALL`、marker 在后；
    /// 两条连续语句的返回槽经 drain 后 FIFO 复用（同 `alloc`/`free` 口径）。
    #[test]
    fn expr_method_call_emits_leading_call() {
        let mut m = bare("F");
        m.is_method = true;
        let calls = Calls::from_units(&[m]);
        let mut u = bare("S");
        let stmt = |line: i32| SStmt {
            line,
            raw: format!("TFLAG:192 = f() —— 第 {line} 行"),
            body: Some(SBody::Assign {
                op: "ASSIGNMENT".to_string(),
                arg: SBuilt {
                    is_const: false,
                    const_str: String::new(),
                    const_int: 0,
                    arg: SArg::Set {
                        dest: Expr::VarRef {
                            name: "TFLAG".to_string(),
                            indices: vec![Expr::IntLiteral(192)],
                            is_no_arg: true,
                            ty: OperandType::Int,
                            is_const: false,
                            sub_key: None,
                        },
                        term: Some(Expr::FuncCall {
                            name: "f".to_string(),
                            args: Vec::new(),
                            ty: OperandType::Int,
                        }),
                        add_const: false,
                    },
                },
            }),
        };
        u.stmts = vec![stmt(13), stmt(14)];
        let p = predict(&u, &opcodes(), &calls).unwrap();
        // 每条语句 = 1 条 `_CALL` + 1 条 marker；非方法帧再加合成 `RESULT = 0` + `_RET`。
        assert_eq!(p.len(), 6);
        assert_eq!(p[0].target.as_deref(), Some("F"));
        assert_eq!(p[0].line, 13);
        assert_eq!(p[0].inst.b, 0);
        assert_eq!(p[0].inst.c, 0);
        assert_eq!(p[1].line, 13);
        assert!(p[1].target.is_none());
        assert_eq!(p[2].target.as_deref(), Some("F"));
        assert_eq!(p[2].inst.c, 0, "上一语句 drain 后的返回槽应被 FIFO 复用");
        assert_eq!(p[3].line, 14);
    }

    /// 语句位静态 `CALL F, 10, "s"`：实参先求值进**函数级 `maxArgc` 以上**的临时槽，再按
    /// int/str 两个独立桶归位（`_MOV_INT` / `_MOV_STR` 的 `a`=桶号、`b`=临时槽），最后 `_CALL`
    /// （`b`=argc、`c`=NONE、闸按目标名比 `a`）。
    #[test]
    fn static_call_stages_args_into_buckets() {
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 7,
            raw: "CALL F, 10, \"s\"".to_string(),
            body: Some(SBody::Call {
                name: "F".to_string(),
                args: vec![Expr::IntLiteral(10), Expr::StrLiteral("s".to_string())],
                callf: false,
            }),
        }];
        let calls = Calls::from_units(&[]);
        let ops = resolve_ops(&opcodes()).unwrap();
        let (p, _) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut CodeBuilder::new()).unwrap();
        // 2 条求值 + 2 条 `_MOV` + 1 条 `_CALL` + 合成 marker + `_RET`。
        assert_eq!(p.len(), 7);
        assert_eq!((p[0].inst.op, p[0].inst.a), (ops.set_int, 2), "临时槽从 maxArgc=2 起");
        assert_eq!((p[1].inst.op, p[1].inst.a), (ops.set_str, 3));
        assert_eq!((p[2].inst.op, p[2].inst.a, p[2].inst.b), (ops.mov_int, 0, 2));
        assert_eq!((p[3].inst.op, p[3].inst.a, p[3].inst.b), (ops.mov_str, 0, 3));
        assert_eq!((p[4].inst.op, p[4].inst.b, p[4].inst.c), (ops.call, 2, NONE));
        assert_eq!(p[4].target.as_deref(), Some("F"));
    }

    /// 缺省实参补位：`CALL F, 1` 对 `@F(A, B = 0, C$ = "")` 补到**最后一个可注入默认值形参位**
    /// （3 位），省略位按默认值求值（`ErbProgramCompiler.kt:2123-2140` + `:1996-2010`）。
    #[test]
    fn omitted_args_are_padded_with_defaults() {
        let f = new_unit("F(A, B = 0, C$ = \"\")", 1);
        let calls = Calls::from_units(&[f]);
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 9,
            raw: "CALL F, 1".to_string(),
            body: Some(SBody::Call {
                name: "F".to_string(),
                args: vec![Expr::IntLiteral(1)],
                callf: false,
            }),
        }];
        let ops = resolve_ops(&opcodes()).unwrap();
        let (p, _) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut CodeBuilder::new()).unwrap();
        // 3 条求值（第 1 位实参 + 两位默认值）+ 3 条 `_MOV` + `_CALL` + 合成收尾 2 条。
        assert_eq!(p.len(), 9);
        assert_eq!(p[0].inst.a, 3, "补位后 maxArgc = 3，临时槽从 3 起");
        assert_eq!(p[2].inst.op, ops.set_str, "`C$` 的默认值是空串");
        assert_eq!((p[4].inst.op, p[4].inst.a, p[4].inst.b), (ops.mov_int, 1, 4));
        assert_eq!((p[5].inst.op, p[5].inst.a, p[5].inst.b), (ops.mov_str, 0, 5));
        assert_eq!((p[6].inst.op, p[6].inst.b), (ops.call, 3), "argc 用补位后的长度");
        assert_eq!(p[6].target.as_deref(), Some("F"));
    }

    /// `#FUNCTIONS`（str 方法）：`_CALL` 的 b 置 `STR_RET_BIT`（`ErbProgramCompiler.kt:2675`）。
    #[test]
    fn str_method_call_sets_str_ret_bit() {
        let mut m = bare("FS");
        m.is_method = true;
        m.returns_str = true;
        let calls = Calls::from_units(&[m]);
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 7,
            raw: "RESULTS = fs()".to_string(),
            body: Some(SBody::Assign {
                op: "ASSIGNMENT".to_string(),
                arg: SBuilt {
                    is_const: false,
                    const_str: String::new(),
                    const_int: 0,
                    arg: SArg::Set {
                        dest: Expr::VarRef {
                            name: "RESULTS".to_string(),
                            indices: vec![Expr::IntLiteral(0)],
                            is_no_arg: true,
                            ty: OperandType::Str,
                            is_const: false,
                            sub_key: None,
                        },
                        term: Some(Expr::FuncCall {
                            name: "FS".to_string(),
                            args: Vec::new(),
                            ty: OperandType::Str,
                        }),
                        add_const: false,
                    },
                },
            }),
        }];
        let p = predict(&u, &opcodes(), &calls).unwrap();
        assert_eq!(p[0].target.as_deref(), Some("FS"));
        assert_eq!(p[0].inst.b, STR_RET_BIT);
        assert_eq!(p[0].line, 7);
    }

    /// 标签形参个数（`count_typed_args`）：顶层段数 = 逗号数 + 1，`()` 零形参。
    ///
    /// 这条曾错成「只数逗号」⇒ 单形参函数全被记成 0 个形参，缺省实参补位判定全失效
    /// （判例 `@MAGIC_SuccessRate(ARG = 0)` 的 `arity` 读 0）。
    #[test]
    fn arity_counts_top_level_params() {
        assert_eq!(new_unit("F()", 1).arity, 0);
        assert_eq!(new_unit("F", 1).arity, 0);
        assert_eq!(new_unit("F(ARG = 0)", 1).arity, 1);
        assert_eq!(new_unit("F(A, B$ = \"x\", C)", 1).arity, 3);
        assert_eq!(new_unit("F(A,B)", 1).arity, 2);
    }

    /// 形参默认值按**形参位**落位：首参无默认 → `None`；两种声明形态（括号式 / 逗号式）都接。
    /// 判例取自语料原文 `顔絵表示.ERB:10` 的 `@PRINT_FACE` 与 `:78` 的 `@SPTALK`（后者无括号）。
    #[test]
    fn param_defaults_align_to_positions() {
        let u = new_unit(
            "@PRINT_FACE(CID, 表情=\"\", 服装=\"\", 差分=\"\", エフェクト=\"\", 立绘选择 = -1, EFFECT_OVERRIDE = 0)",
            1,
        );
        assert_eq!(u.arity, 7);
        assert_eq!(u.defaults.len(), 7);
        assert!(u.defaults[0].is_none());
        assert!(matches!(u.defaults[1], Some(Expr::StrLiteral(_))));
        assert!(matches!(u.defaults[6], Some(Expr::IntLiteral(0))));

        let s = new_unit("@SPTALK,CID,表情=\"\",デフォルト=0,MESSAGE,整形=0,CUSTOMFONTCOLOR,エフェクト=\"\",EFFECT_OVERRIDE=0", 1);
        assert_eq!(s.arity, 8);
        assert_eq!(s.defaults.len(), 8);
        assert!(s.defaults[3].is_none());
        assert!(matches!(s.defaults[7], Some(Expr::IntLiteral(0))));

        // 浮点默认值刻意不注入（`ErbProgramCompiler.kt:2117-2121`）。
        let f = new_unit("F(A, B = 2.5)", 1);
        assert!(f.defaults[1].is_none());
    }

    fn sb(x: SArg) -> SBuilt {
        SBuilt { is_const: false, const_str: String::new(), const_int: 0, arg: x }
    }

    /// `RETURN` 的池记录 = 类字段 `Returns`（tag 32）+ 参数记录（`ExpressionArrayArgument`，tag 3），
    /// 两处引用**同一批**节点（`ErbcWriter.kt:1229` + `:896`）；省略位是 `NONE_REF`。
    #[test]
    fn return_pool_record_is_tag32_plus_tag3() {
        let mut cb = CodeBuilder::new();
        let nodes = vec![Expr::IntLiteral(1), Expr::IntLiteral(2)];
        let s = SStmt {
            line: 21,
            raw: "RETURN 1, 2".to_string(),
            body: Some(SBody::Return {
                values: vec![Some(nodes[0].clone()), None],
                arg: sb(SArg::ExprArray(vec![Some(nodes[0].clone()), Some(nodes[1].clone())])),
            }),
        };
        build_stmt(&mut cb, &s, s.body.as_ref().unwrap()).unwrap();
        let rec = cb.statement(0).unwrap();
        assert_eq!(rec.tag, 32, "RETURN 的语句 tag");
        assert_eq!(cb.stmt_string(rec.code), Some("RETURN"));
        match &rec.body {
            crate::ir::StmtBody::Returns(vs) => {
                assert_eq!(vs.len(), 2);
                assert_eq!(vs[1], crate::ir::NONE_REF, "省略实参 = NONE_REF，不是 0");
            }
            other => panic!("RETURN 类字段应为 Returns：{other:?}"),
        }
        let arg = rec.arg.as_ref().unwrap();
        assert_eq!(arg.tag, 3, "RETURN 的参数记录 = ExpressionArrayArgument");
        match &arg.body {
            ArgBody::ExprList(items) => assert_eq!(items.len(), 2, "参数记录是实参表（非类字段）"),
            other => panic!("参数记录应为 ExprList：{other:?}"),
        }
    }

    /// IF/ELSE/ENDIF：`_EVAL_INT_JZ` 的 `c` 与 `ELSE` 处的 `_JUMP` 都按
    /// `targetPc - (pc + 1)` 回填（`ErbProgramCompiler.kt:1027-1063` 的 `patch`）。
    #[test]
    fn if_family_patches_relative_jumps() {
        let ops = opcodes();
        let calls = Calls::default();
        let cond = Expr::VarRef {
            name: "FLAG".to_string(),
            indices: vec![Expr::IntLiteral(1)],
            is_no_arg: true,
            ty: OperandType::Int,
            is_const: false,
            sub_key: None,
        };
        let print = |line: i32| SStmt {
            line,
            raw: "PRINTL x".to_string(),
            body: Some(SBody::Print {
                spec: PrintSpec::parse("PRINTL").unwrap(),
                arg: sb(SArg::Expr(Some(Expr::StrLiteral("x".to_string())))), // `_SET_STR` + marker
            }),
        };
        let mut u = bare("S");
        u.stmts = vec![
            SStmt { line: 1, raw: "IF FLAG:1".into(), body: Some(SBody::If { cond, single: false }) },
            print(2),
            SStmt { line: 3, raw: "ELSE".into(), body: Some(SBody::Else) },
            print(4),
            SStmt { line: 5, raw: "ENDIF".into(), body: Some(SBody::EndIf) },
        ];
        let p = predict(&u, &ops, &calls).unwrap();
        // PRINT 的串常量进池、不发 `_SET_*` ⇒ 每支只有 1 条 marker：
        // 0: `_EVAL_INT_JZ`（跳到 ELSE 处的 `_JUMP`）；1: 首支 marker；2: `_JUMP`（跳到 ENDIF 之后）；
        // 3: 次支 marker；4-5: 非方法帧的合成收尾（`RESULT = 0` marker + `_RET`）。
        let jmp = u32::try_from(opcode_by_name(&ops, "_JUMP").unwrap()).unwrap();
        assert_eq!(p.len(), 6);
        assert_eq!(p[0].inst.op, 246, "INT 非字面量条件走融合 `_EVAL_INT_JZ`");
        assert_eq!(p[0].inst.c, 2, "jz 目标 = ELSE 处 `_JUMP` 之后（pc 3）⇒ 3-(0+1)");
        assert_eq!(p[2].inst.op, jmp as i32, "ELSE 处发无条件 `_JUMP`");
        assert_eq!(p[2].inst.a, 1, "`_JUMP` 目标 = ENDIF 之后（pc 5）⇒ 5-(2+1)");
        assert_eq!(p[2].line, 3);
    }

    /// `RETURNF` 三通道：int → `_RET`、str → `_RETS`、无值 → `_RET` 的 `a` 为 `NONE`。
    #[test]
    fn returnf_channels_pick_ret_op() {
        let nth = |name: &str, str_ret: bool| {
            let mut m = bare(name);
            m.is_method = true;
            m.returns_str = str_ret;
            m
        };
        let calls = Calls::from_units(&[nth("FI", false), nth("FS", true)]);
        let mk = |name: &str, v: Option<Expr>| {
            let mut u = bare(name);
            u.is_method = true;
            u.returns_str = name == "FS";
            u.stmts = vec![SStmt {
                line: 30,
                raw: "RETURNF …".to_string(),
                body: Some(SBody::ReturnF { value: v }),
            }];
            u
        };
        let p_int = predict(&mk("FI", Some(Expr::IntLiteral(7))), &opcodes(), &calls).unwrap();
        assert_eq!(p_int[0].inst.op, 2, "int 值先 `_SET_INT`");
        assert_eq!(p_int[1].inst.op, 23, "int 方法收尾 `_RET`（op 23）");
        let p_none = predict(&mk("FI", None), &opcodes(), &calls).unwrap();
        assert_eq!(p_none[0].inst.op, 23);
        assert_eq!(p_none[0].inst.a, NONE, "无值 ⇒ a = SlotAddr.NONE");
        let p_str = predict(&mk("FS", Some(Expr::StrLiteral("x".into()))), &opcodes(), &calls).unwrap();
        assert_eq!(p_str[0].inst.op, 3, "str 值先 `_SET_STR`");
        assert_eq!(p_str[1].inst.op, 201, "`#FUNCTIONS` 收尾 `_RETS`（op 201）");
    }

    fn int_var(name: &str) -> Expr {
        Expr::VarRef {
            name: name.to_string(),
            indices: Vec::new(),
            is_no_arg: true,
            ty: OperandType::Int,
            is_const: false,
            sub_key: None,
        }
    }

    fn case_term(kind: CaseKind, left: Expr, right: Option<Expr>, op: Option<OperatorCode>) -> CaseExpr {
        CaseExpr { kind, op, left: Some(left), right }
    }

    /// `SELECTCASE LOCAL` + `CASE IS > 50` + `CASE 50 TO 20` + `CASEELSE` + `ENDSELECT`
    /// （目标形态照 `ERB/BATTLE.ERB:11-24`）：逐槽复刻 -- 目标槽整块占用、比较临时槽 `alloc/free`
    /// 复用、`CASE TO` 的下界/上界失配各一条显式跳转、三条体尾 `_JUMP` 各自回填。
    #[test]
    fn select_int_family_matches_kt_slot_plan() {
        let ops = opcodes();
        let calls = Calls::default();
        let mk = |line: i32, body: SBody, raw: &str| SStmt { line, raw: raw.to_string(), body: Some(body) };
        let mut u = bare("S");
        u.stmts = vec![
            mk(17, SBody::Select { target: int_var("LOCAL") }, "SELECTCASE LOCAL"),
            mk(
                18,
                SBody::Case {
                    terms: vec![case_term(CaseKind::Is, Expr::IntLiteral(50), None, Some(OperatorCode::Greater))],
                },
                "CASE IS > 50",
            ),
            mk(
                20,
                SBody::Case {
                    terms: vec![case_term(CaseKind::To, Expr::IntLiteral(50), Some(Expr::IntLiteral(20)), None)],
                },
                "CASE 50 TO 20",
            ),
            mk(22, SBody::CaseElse, "CASEELSE"),
            mk(24, SBody::EndSelect, "ENDSELECT"),
        ];
        let p = predict(&u, &ops, &calls).unwrap();
        let op = |name: &str| opcode_by_name(&ops, name).unwrap();
        // 0: 目标求值进整块槽 0
        assert_eq!(p[0].inst.op, op("_EVAL_INT"));
        assert_eq!(p[0].inst.b, 0, "SELECTCASE 的目标槽 = alloc 的首个槽");
        // 1-4: 值 50 进临时槽 1、`_GT` 结果槽 2、命中/失配
        assert_eq!((p[1].inst.op, p[1].inst.a), (op("_SET_INT"), 1));
        assert_eq!((p[2].inst.op, p[2].inst.a, p[2].inst.b, p[2].inst.c), (op("_GT"), 2, 0, 1));
        assert_eq!(p[3].inst.op, op("_JUMP_IF_TRUE"));
        assert_eq!(p[4].inst.op, op("_JUMP_IF_FALSE"));
        // 5: 第二 CASE 的体尾 `_JUMP`（第一 CASE 的 body_open）；6 起才是下界的值求值
        assert_eq!(p[5].inst.op, op("_JUMP"));
        assert_eq!(p[6].inst.op, op("_SET_INT"), "失配回填到下一个值的比较起点");
        assert_eq!(p[6].inst.a, 1, "临时槽 free 后复用");
        // 7-9: 下界 `_GE`（`b` = 目标槽 0、`c` = 值槽 1）
        assert_eq!((p[7].inst.op, p[7].inst.a, p[7].inst.b, p[7].inst.c), (op("_GE"), 2, 0, 1));
        assert_eq!(p[8].inst.op, op("_JUMP_IF_FALSE"), "下界失配（上界不求值）");
        // 9-12: 上界 `_LE` + 命中 + 独立的失配跳转（漏发即退化成只判下界）
        assert_eq!(p[9].inst.op, op("_SET_INT"));
        assert_eq!((p[10].inst.op, p[10].inst.b, p[10].inst.c), (op("_LE"), 0, 1));
        assert_eq!(p[11].inst.op, op("_JUMP_IF_TRUE"), "上界命中 → 体首");
        assert_eq!(p[12].inst.op, op("_JUMP_IF_FALSE"), "上界失配必须显式跳过本 CASE");
        assert_eq!(p[13].inst.op, op("_JUMP"), "CASEELSE 的体尾 `_JUMP`");
        assert_eq!(p[14].inst.op, op("_JUMP"), "ENDSELECT 的体尾 `_JUMP`");
        assert_eq!(p[14].inst.a, 0, "体尾 `_JUMP` 落点 = 合成收尾首条（pc 15）");
        assert_eq!(p[5].inst.a, 9, "首个 CASE 的体尾 `_JUMP` 同落出口 pc 15 ⇒ 15-(5+1)");
        // 非方法帧收尾：合成 `RESULT = 0` marker + `_RET`
        assert_eq!(p.len(), 17);
    }

    /// `CASE 1, 2`：只有**最后一个**值的失配进跨 CASE 的 `fail_jumps`，前面的失配局部回填到
    /// 下一个值的比较起点（否则第二值起全是死代码）。
    #[test]
    fn case_list_backfills_pending_values() {
        let ops = opcodes();
        let calls = Calls::default();
        let mk = |body: SBody| SStmt { line: 1, raw: String::new(), body: Some(body) };
        let mut u = bare("S");
        u.stmts = vec![
            mk(SBody::Select { target: int_var("FLAG") }),
            mk(SBody::Case {
                terms: vec![
                    case_term(CaseKind::Normal, Expr::IntLiteral(1), None, None),
                    case_term(CaseKind::Normal, Expr::IntLiteral(2), None, None),
                ],
            }),
            mk(SBody::EndSelect),
        ];
        let p = predict(&u, &ops, &calls).unwrap();
        let op = |name: &str| opcode_by_name(&ops, name).unwrap();
        // 0 目标 / 1-3 第一值 / 4 第一个 `_JUMP_IF_FALSE`（落点 = 5，即第二值的求值）
        assert_eq!(p[3].inst.op, op("_JUMP_IF_TRUE"));
        assert_eq!(p[4].inst.op, op("_JUMP_IF_FALSE"));
        assert_eq!(p[4].inst.b, 0, "第一个值失配 ⇒ 紧邻下一条（偏移 0）");
        assert_eq!(p[5].inst.op, op("_SET_INT"), "第二值不是死代码");
        assert_eq!(p[6].inst.op, op("_EQ"));
        // 8 第二个失配 → ENDSELECT 的 `_JUMP` 之后
        assert_eq!(p[8].inst.op, op("_JUMP_IF_FALSE"));
        assert_eq!(p[8].inst.b, 1, "第二个失配 = 唯一进 fail_jumps 的一条");
        assert_eq!(p[9].inst.op, op("_JUMP"), "ENDSELECT 的体尾 `_JUMP`");
    }

    /// `CASE IS >=` 的比较符映射（`_EQ`/`_NE`/`_LT`/`_LE`/`_GT`/`_GE`）。
    #[test]
    fn case_is_maps_all_comparison_operators() {
        let ops = opcodes();
        let calls = Calls::default();
        let want = [
            (OperatorCode::Equal, "_EQ"),
            (OperatorCode::NotEqual, "_NE"),
            (OperatorCode::Less, "_LT"),
            (OperatorCode::LessEqual, "_LE"),
            (OperatorCode::Greater, "_GT"),
            (OperatorCode::GreaterEqual, "_GE"),
        ];
        for (code, name) in want {
            let mut u = bare("S");
            u.stmts = vec![
                SStmt { line: 1, raw: String::new(), body: Some(SBody::Select { target: int_var("FLAG") }) },
                SStmt {
                    line: 2,
                    raw: String::new(),
                    body: Some(SBody::Case {
                        terms: vec![case_term(CaseKind::Is, Expr::IntLiteral(3), None, Some(code))],
                    }),
                },
                SStmt { line: 3, raw: String::new(), body: Some(SBody::EndSelect) },
            ];
            let p = predict(&u, &ops, &calls).unwrap();
            assert_eq!(p[2].inst.op, opcode_by_name(&ops, name).unwrap(), "CASE IS {name}");
        }
    }

    /// 字符串目标：只求值一次（`_EVAL_STR`），比较结果在表达式节点里（`_EVAL_INT` 走软位 `a`），
    /// 顶层只有两条跳转；`is_str` 由函数私有 `#DIMS` 声明定向（ERH 符号层未覆盖的替代证据）。
    #[test]
    fn select_str_target_reads_once_and_compares_in_node() {
        let ops = opcodes();
        let calls = Calls::default();
        let str_var = |name: &str| Expr::VarRef {
            name: name.to_string(),
            indices: Vec::new(),
            is_no_arg: true,
            ty: OperandType::Int, // 宽松档不知道 `#DIMS O_DATA`，故意写成 Int
            is_const: false,
            sub_key: None,
        };
        let mut u = bare("S");
        u.local_vars.insert("O_DATA".to_string(), OperandType::Str);
        u.stmts = vec![
            SStmt { line: 1, raw: String::new(), body: Some(SBody::Select { target: str_var("O_DATA") }) },
            SStmt {
                line: 2,
                raw: String::new(),
                body: Some(SBody::Case {
                    terms: vec![case_term(
                        CaseKind::To,
                        Expr::StrLiteral("a".into()),
                        Some(Expr::StrLiteral("c".into())),
                        None,
                    )],
                }),
            },
            SStmt { line: 3, raw: String::new(), body: Some(SBody::EndSelect) },
        ];
        let p = predict(&u, &ops, &calls).unwrap();
        assert_eq!(p[0].inst.op, opcode_by_name(&ops, "_EVAL_STR").unwrap());
        assert_eq!(p[0].inst.b, 0, "目标槽");
        assert_eq!(p[1].inst.op, opcode_by_name(&ops, "_EVAL_INT").unwrap());
        assert!(p[1].soft_a, "比较是表达式池节点 ⇒ a 走软位");
        assert_eq!(p[1].inst.b, 1, "比较结果槽");
        assert_eq!(p[2].inst.op, opcode_by_name(&ops, "_JUMP_IF_TRUE").unwrap());
        assert_eq!(p[3].inst.op, opcode_by_name(&ops, "_JUMP_IF_FALSE").unwrap());
    }

    /// `strCaseRange` = `!(lo > target) && !(target > hi)`（CORE-01：不接字符串 `>=`/`<=` 重载），
    /// 且短路序 = 先下界后上界。
    #[test]
    fn str_case_range_is_double_negation_in_order() {
        let target = Expr::FuncCall {
            name: format!("{EXPR_STR_TEMP_PREFIX}3"),
            args: Vec::new(),
            ty: OperandType::Str,
        };
        let range = str_case_range(target.clone(), &Expr::StrLiteral("a".into()), &Expr::StrLiteral("c".into()));
        let Expr::Binary { op, left, right, .. } = &range else { panic!("根节点应为 And") };
        assert_eq!(*op, OperatorCode::And);
        for node in [left, right] {
            let Expr::Unary { op, operand } = node.as_ref() else { panic!("分支应为 Not") };
            assert_eq!(*op, OperatorCode::Not);
            let Expr::Binary { op, .. } = operand.as_ref() else { panic!("Not 内应为比较") };
            assert_eq!(*op, OperatorCode::Greater, "只许用 `>`（`!(a>b)` 表 `<=`）");
        }
        // 保序：左支下界 `lo > target`、右支上界 `target > hi`
        let Expr::Unary { operand, .. } = left.as_ref() else { unreachable!() };
        let Expr::Binary { left: l, right: r, .. } = operand.as_ref() else { unreachable!() };
        assert!(matches!(l.as_ref(), Expr::StrLiteral(s) if s == "a"));
        assert!(matches!(r.as_ref(), Expr::FuncCall { .. }));
    }

    /// 作用域错配：`CASE` / `CASEELSE` / `ENDSELECT` 必须在 SELECTCASE 内；`CASE` 零条件即错误。
    #[test]
    fn select_scope_mismatch_and_empty_case_are_errors() {
        let ops = opcodes();
        let calls = Calls::default();
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 3,
            raw: "CASE 1".to_string(),
            body: Some(SBody::Case { terms: vec![case_term(CaseKind::Normal, Expr::IntLiteral(1), None, None)] }),
        }];
        let e = predict(&u, &ops, &calls).unwrap_err();
        assert!(e.contains("与所属块不匹配"), "{e}");

        let mut u2 = bare("S");
        u2.stmts = vec![SStmt { line: 4, raw: "ENDSELECT".to_string(), body: Some(SBody::EndSelect) }];
        let e = predict(&u2, &ops, &calls).unwrap_err();
        assert!(e.contains("没有对应的 SELECTCASE"), "{e}");

        let mut u3 = bare("S");
        u3.stmts = vec![
            SStmt { line: 1, raw: String::new(), body: Some(SBody::Select { target: int_var("FLAG") }) },
            SStmt { line: 2, raw: "CASE".to_string(), body: Some(SBody::Case { terms: Vec::new() }) },
        ];
        let e = predict(&u3, &ops, &calls).unwrap_err();
        assert!(e.contains("CASE 缺少条件"), "{e}");
    }

    /// 嵌套 SELECTCASE：内层目标另占一个槽（外层目标槽仍被占用 ⇒ 内层拿 1），内外失配链互不串。
    #[test]
    fn nested_select_takes_its_own_target_slot() {
        let ops = opcodes();
        let calls = Calls::default();
        let mk = |body: SBody, line: i32| SStmt { line, raw: String::new(), body: Some(body) };
        let mut u = bare("S");
        u.stmts = vec![
            mk(SBody::Select { target: int_var("FLAG") }, 1),
            mk(
                SBody::Case { terms: vec![case_term(CaseKind::Normal, Expr::IntLiteral(1), None, None)] },
                2,
            ),
            mk(SBody::Select { target: int_var("TFLAG") }, 3),
            mk(
                SBody::Case { terms: vec![case_term(CaseKind::Normal, Expr::IntLiteral(9), None, None)] },
                4,
            ),
            mk(SBody::EndSelect, 5),
            mk(SBody::EndSelect, 6),
        ];
        let p = predict(&u, &ops, &calls).unwrap();
        assert_eq!(p[0].inst.b, 0, "外层目标槽");
        // 外层目标槽 0 占着 ⇒ 内层目标槽 1
        let inner = p.iter().position(|x| x.line == 3).unwrap();
        assert_eq!(p[inner].inst.op, opcode_by_name(&ops, "_EVAL_INT").unwrap());
        assert_eq!(p[inner].inst.b, 1, "内层目标槽 = 外层仍占用的下一个");
    }

    /// 表达式位带参调用：`TFLAG:192 = FOO(1, "x")`（`FOO` 是 `#FUNCTION`、arity 2）。
    ///
    /// 槽位计划照 `ErbProgramCompiler.kt:2653-2695`（`lowerFuncCall`）：
    /// 实参升序求值进 `maxArgc` 以上的临时槽 → int/str 两个独立桶 `_MOV_*`（`a`=桶号、
    /// `b`=临时槽）→ `_CALL`（`b`=argc、`c`=调用方返回槽）→ 三层树只留零参哨兵。
    /// 本帧 `maxArgc = 2`（表达式位实参表也计入探测遍）⇒ 临时槽从 2 起。
    #[test]
    fn expr_call_with_args_stages_into_buckets() {
        let mut f = new_unit("FOO(A, B$)", 1);
        f.is_method = true;
        let calls = Calls::from_units(&[f]);
        let ops = resolve_ops(&opcodes()).unwrap();
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 7,
            raw: "TFLAG:192 = FOO(1, \"x\")".to_string(),
            body: Some(SBody::Assign {
                op: "ASSIGNMENT".to_string(),
                arg: sb(SArg::Set {
                    dest: Expr::VarRef {
                        name: "TFLAG".to_string(),
                        indices: vec![Expr::IntLiteral(192)],
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    term: Some(Expr::FuncCall {
                        name: "FOO".to_string(),
                        args: vec![Some(Expr::IntLiteral(1)), Some(Expr::StrLiteral("x".into()))],
                        ty: OperandType::Int,
                    }),
                    add_const: false,
                }),
            }),
        }];
        let (p, _) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut CodeBuilder::new()).unwrap();
        // 实参 2 条求值 + 2 条 `_MOV` + 1 条 `_CALL` + ASSIGNMENT marker + 合成收尾 2 条。
        assert_eq!(p.len(), 8);
        // 实参临时槽**一次占两个**（2、3），桶归位后才逐个 free（`ErbProgramCompiler.kt:2039-2096`）。
        assert_eq!((p[0].inst.op, p[0].inst.a), (ops.set_int, 2), "实参临时槽从 maxArgc=2 起");
        assert!(matches!(p[0].hint, OperandHint::Const(1)));
        assert_eq!((p[1].inst.op, p[1].inst.a), (ops.set_str, 3));
        assert!(matches!(&p[1].hint, OperandHint::Str(s) if s == "x"));
        assert_eq!((p[2].inst.op, p[2].inst.a, p[2].inst.b), (ops.mov_int, 0, 2));
        assert_eq!((p[3].inst.op, p[3].inst.a, p[3].inst.b), (ops.mov_str, 0, 3));
        assert_eq!((p[4].inst.op, p[4].inst.b, p[4].inst.c), (ops.call, 2, 2), "返回槽 = 释放后的首个");
        assert_eq!(p[4].target.as_deref(), Some("FOO"));
        assert_eq!(p[4].line, 7, "`_CALL` 与 marker 同用语句行（原版 `:667-670`）");
    }

    /// 嵌套调用：内层先发射（`RETURNF OUTER(INNER(1))` 的求值序 = 实参优先），
    /// 内层返回槽在外层求值期间**被占着**（`pendingRets` 到外层 `_EVAL_*` 之后才 drain）。
    #[test]
    fn nested_expr_call_stages_inner_first() {
        let mut inner = new_unit("INNER(A)", 1);
        inner.is_method = true;
        let mut outer = new_unit("OUTER(A)", 1);
        outer.is_method = true;
        let calls = Calls::from_units(&[inner, outer]);
        let ops = resolve_ops(&opcodes()).unwrap();
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 9,
            raw: "TFLAG:192 = OUTER(INNER(1))".to_string(),
            body: Some(SBody::Assign {
                op: "ASSIGNMENT".to_string(),
                arg: sb(SArg::Set {
                    dest: Expr::VarRef {
                        name: "TFLAG".to_string(),
                        indices: vec![Expr::IntLiteral(192)],
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    term: Some(Expr::FuncCall {
                        name: "OUTER".to_string(),
                        args: vec![Some(Expr::FuncCall {
                            name: "INNER".to_string(),
                            args: vec![Some(Expr::IntLiteral(1))],
                            ty: OperandType::Int,
                        })],
                        ty: OperandType::Int,
                    }),
                    add_const: false,
                }),
            }),
        }];
        let (p, _) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut CodeBuilder::new()).unwrap();
        // 内层：实参求值 1 + `_MOV` 1 + `_CALL` 1；外层：`_EVAL_INT` 哨兵 + `_MOV` 1 + `_CALL` 1。
        assert_eq!(p[0].inst.op, ops.set_int, "内层调用的实参先求值");
        assert_eq!((p[1].inst.op, p[1].inst.a, p[1].inst.b), (ops.mov_int, 0, 1));
        assert_eq!(p[2].target.as_deref(), Some("INNER"), "内层调用先发射（实参优先）");
        assert_eq!((p[2].inst.b, p[2].inst.c), (1, 1));
        assert_eq!(p[3].inst.op, ops.eval_int, "哨兵求值发生在外层暂存");
        assert_eq!((p[3].inst.b, p[4].inst.a, p[4].inst.b), (2, 0, 2), "内层返回槽 1 仍占 ⇒ 外层实参用 2");
        assert_eq!(p[5].target.as_deref(), Some("OUTER"));
        assert_eq!((p[5].inst.b, p[5].inst.c), (1, 2));
    }

    /// 表达式位的缺省补位：`TFLAG = F()` 对 `@F(ARG = 0)` 补 1 位 ⇒ `_SET_INT 0` + `_MOV_INT`，
    /// `_CALL` 的 `b` 用补位后的长度（`ErbProgramCompiler.kt:2123-2140`）。
    #[test]
    fn expr_call_pads_omitted_args_with_defaults() {
        let mut f = new_unit("F(ARG = 0)", 1);
        f.is_method = true;
        let calls = Calls::from_units(&[f]);
        let ops = resolve_ops(&opcodes()).unwrap();
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 11,
            raw: "TFLAG:192 = F()".to_string(),
            body: Some(SBody::Assign {
                op: "ASSIGNMENT".to_string(),
                arg: sb(SArg::Set {
                    dest: Expr::VarRef {
                        name: "TFLAG".to_string(),
                        indices: vec![Expr::IntLiteral(192)],
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    term: Some(Expr::FuncCall { name: "F".to_string(), args: Vec::new(), ty: OperandType::Int }),
                    add_const: false,
                }),
            }),
        }];
        let (p, _) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut CodeBuilder::new()).unwrap();
        assert_eq!((p[0].inst.op, p[0].inst.a), (ops.set_int, 1));
        assert_eq!((p[1].inst.op, p[1].inst.a, p[1].inst.b), (ops.mov_int, 0, 1));
        assert_eq!(p[2].inst.b, 1, "含缺省补位的 argc");
        // 省略位是常量 0（`out.emit(_SET_INT, local(t), constant(0), 0)`）。
        assert!(matches!(p[0].hint, OperandHint::Const(0)), "省略位是常量 0");
    }

    /// `#DIMF` 浮点实参：`CALL F, 2.5` 走 `evalTempFloatBits`（`_EVAL_FLOAT`，位型
    /// `doubleToRawLongBits` 落**整型槽**，再按 `_MOV_INT` 归桶），与 int/str 两桶同一套补位；
    /// 暂存面从此**没有未纳形态**（`needs_arg_staging` 恒 false，留作闸位）。
    #[test]
    fn float_arg_uses_eval_float_bits() {
        let mut f = bare("F");
        f.is_method = true;
        f.arity = 1;
        let calls = Calls::from_units(&[f]);
        let decls = DeclTypes::default();
        let ops = resolve_ops(&opcodes()).unwrap();
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 2,
            raw: "CALL F, 2.5".to_string(),
            body: Some(SBody::Call {
                name: "F".to_string(),
                args: vec![Expr::FloatLiteral(2.5)],
                callf: false,
            }),
        }];
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &decls, &mut CodeBuilder::new()).unwrap();
        assert_eq!(p[0].inst.op, ops.eval_float, "浮点实参走 `_EVAL_FLOAT`");
        assert_eq!(p[0].inst.b, 1, "临时槽从 maxArgc=1 起（探测遍量出）");
        assert!(p[0].soft_a, "`a` 是表达式池根下标（软档）");
        assert_eq!((p[1].inst.op, p[1].inst.a, p[1].inst.b), (ops.mov_int, 0, 1), "位型按整桶归位");
        assert_eq!((p[2].inst.b, p[2].inst.c), (1, NONE));
        assert_eq!(p[2].target.as_deref(), Some("F"));
        assert!(!needs_arg_staging(&u, &calls, &decls), "浮点实参已纳入，暂存闸恒 false");
    }

    /// 形状内联（`tryInlineShape`）：`GET_MAPID(PID)`（体 = `RETURNF ARG / 100`）在基线里
    /// 折成 `PID / 100` 的同一条表达式节点，**不发 `_CALL`、不占暂存槽**。
    #[test]
    fn inline_shape_folds_single_arg_call_into_expression() {
        let mut get_mapid = bare("GET_MAPID");
        get_mapid.is_method = true;
        get_mapid.arity = 1;
        get_mapid.stmts = vec![SStmt {
            line: 1,
            raw: "RETURNF ARG / 100".to_string(),
            body: Some(SBody::ReturnF {
                value: Some(Expr::Binary {
                    op: OperatorCode::Div,
                    left: Box::new(Expr::VarRef {
                        name: "ARG".to_string(),
                        indices: Vec::new(),
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    }),
                    right: Box::new(Expr::IntLiteral(100)),
                    ty: OperandType::Int,
                }),
            }),
        }];
        let calls = Calls::from_units(&[get_mapid]);
        let ops = resolve_ops(&opcodes()).unwrap();
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 5,
            raw: "TFLAG:192 = GET_MAPID(12345)".to_string(),
            body: Some(SBody::Assign {
                op: "ASSIGNMENT".to_string(),
                arg: sb(SArg::Set {
                    dest: Expr::VarRef {
                        name: "TFLAG".to_string(),
                        indices: vec![Expr::IntLiteral(192)],
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    term: Some(Expr::FuncCall {
                        name: "GET_MAPID".to_string(),
                        args: vec![Some(Expr::IntLiteral(12345))],
                        ty: OperandType::Int,
                    }),
                    add_const: false,
                }),
            }),
        }];
        let (p, _) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut CodeBuilder::new()).unwrap();
        // 内联后没有 `_CALL` / `_SET_INT` / `_MOV_INT`：只剩 marker + 合成收尾 2 条。
        assert_eq!(p.len(), 3, "内联调用不产生任何前导指令：{p:?}");
        assert!(!p.iter().any(|x| x.inst.op == ops.call), "不得再发 `_CALL`");
    }

    /// 方法内隐式变量类型：`CALL F, ARGS` 的字符串桶号从 1 起（`ARGS` 是串数组），
    /// 而不是折成 INT 桶 —— 判例 `PRINT_HASPENIS` 基线 `_MOV_STR a=1`。
    #[test]
    fn implicit_arg_string_uses_str_bucket() {
        let mut f = new_unit("F(A, B$)", 1);
        f.is_method = true;
        let calls = Calls::from_units(&[f]);
        let ops = resolve_ops(&opcodes()).unwrap();
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 3,
            raw: "CALL F, ARGS, 1".to_string(),
            body: Some(SBody::Call {
                name: "F".to_string(),
                args: vec![
                    Expr::VarRef {
                        name: "ARGS".to_string(),
                        indices: Vec::new(),
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    Expr::IntLiteral(1),
                ],
                callf: false,
            }),
        }];
        let (p, _) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut CodeBuilder::new()).unwrap();
        // 0: `ARGS` → `_EVAL_STR`（槽 2）；1: `1` → `_SET_INT`（槽 3）；
        // 2-3: 两个桶归位（串桶 a=1、整桶 a=0）。
        assert_eq!(p[0].inst.op, ops.eval_str, "`ARGS` 走 `_EVAL_STR`");
        assert_eq!((p[2].inst.op, p[2].inst.a, p[2].inst.b), (ops.mov_str, 0, 2), "串桶独立计数，从 0 起");
        assert_eq!((p[3].inst.op, p[3].inst.a, p[3].inst.b), (ops.mov_int, 0, 3));
    }

    /// d-7a：普通指令（`SETCOLOR` / `RESETCOLOR` / `TIMES` / `VARSET`）只发**一条 marker**，
    /// 参数里的表达式位用户方法调用**不降级**（`ErbProgramCompiler.kt:2789-2801` 的形态表不含
    /// `InstructionStmt`）。判例 `SET_CHARA_COLOR`：`SETCOLOR CALC_ALPHA_COLOR(L_COLOR, L_ALPHA)`
    /// 基线整函数 11 条指令，该行只有 marker 一条、无 `_CALL`/`_EVAL_*` 前导。
    #[test]
    fn plain_instruction_emits_only_marker() {
        let mut fn_ = bare("CALC_ALPHA_COLOR");
        fn_.is_method = true;
        fn_.arity = 2;
        let calls = Calls::from_units(&[fn_]);
        let ops = resolve_ops(&opcodes()).unwrap();
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 564,
            raw: "SETCOLOR CALC_ALPHA_COLOR(L_COLOR, L_ALPHA)".to_string(),
            body: Some(SBody::Plain {
                code: "SETCOLOR".to_string(),
                arg: SBuilt {
                    is_const: false,
                    const_str: String::new(),
                    const_int: 0,
                    arg: SArg::Color {
                        rgb: None,
                        r: Some(Expr::FuncCall {
                            name: "CALC_ALPHA_COLOR".to_string(),
                            args: vec![Some(Expr::IntLiteral(1)), Some(Expr::IntLiteral(2))],
                            ty: OperandType::Int,
                        }),
                        g: Some(Expr::IntLiteral(2)),
                        b: Some(Expr::IntLiteral(3)),
                    },
                },
            }),
        }];
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        // 函数尾巴两条件（`RESULT = 0` + `_RET`）由 `emit_unit` 补齐；语句本体只有 marker 一条。
        assert_eq!(
            p.len(),
            3,
            "普通指令只发 marker，实参里的表达式位调用不走暂存前导；实际 {:?}",
            p.iter().map(|x| (x.inst.op, x.inst.a, x.inst.b, x.inst.c)).collect::<Vec<_>>()
        );
        assert_eq!(p[0].inst.op, 90, "`SETCOLOR` marker opcode = 90（`opcodes.tsv`）");
        assert_eq!((p[1].inst.op, p[2].inst.op), (121, 23), "尾巴 = `SET RESULT,0` + `_RET`");
        assert_eq!(p[0].inst.op, 90, "`SETCOLOR` marker opcode = 90（`opcodes.tsv`）");
        assert_eq!(p[0].inst.c, NONE);
    }

    /// d-7b：数据节四族（`DATA` / `DATAFORM` / `DATALIST` / `ENDLIST` / `ENDDATA`）不再判未纳，
    /// marker 走语句别名（`DATAFORM`→`DATA`=166、`ENDLIST`→`DATALIST`=167、`ENDDATA`→`DO_NOTHING`=168）。
    #[test]
    fn data_family_emits_alias_markers() {
        let dir = std::env::temp_dir().join("eratw_rs_data_probe");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("t.ERB"),
            "@PROBE_DATA\nDATA 字面文本\nDATAFORM 纯文本表单\nDATALIST\nENDLIST\nENDDATA\n",
        )
        .unwrap();
        let fts = FunctionTables::from_tsv(
            &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")).unwrap(),
        )
        .unwrap();
        let ops = opcodes();
        let units = collect(&dir, &fts, &ops, &LexerConfig::default()).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
        let u = &units[0];
        assert_eq!(u.unsupported, 0, "数据节四族不得再判未纳");
        assert_eq!(u.stmts.len(), 5);
        match (&u.stmts[0].body, &u.stmts[1].body) {
            (
                Some(SBody::Data { code: c1, text: t1, .. }),
                Some(SBody::Data { code: c2, text: t2, .. }),
            ) => {
                assert_eq!((c1.as_str(), t1.as_str()), ("DATA", "字面文本"));
                assert_eq!((c2.as_str(), t2.as_str()), ("DATAFORM", "纯文本表单"));
            }
            other => panic!("前两条应为 Data，实际 {other:?}"),
        }
        assert!(matches!(&u.stmts[2].body, Some(SBody::DataList { code }) if code == "DATALIST"));
        assert!(matches!(&u.stmts[3].body, Some(SBody::DataList { code }) if code == "ENDLIST"));
        assert!(matches!(&u.stmts[4].body, Some(SBody::EndBlock { code }) if code == "ENDDATA"));

        let calls = Calls::from_units(&units);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(u, &ops, &calls, &DeclTypes::default(), &mut cb).unwrap();
        let want = [166i32, 166, 167, 167, 168];
        for (i, op) in want.iter().enumerate() {
            assert_eq!(p[i].inst.op, *op, "第 {i} 条 marker opcode");
            assert_eq!(p[i].inst.c, NONE);
        }
        assert_eq!(p.len(), want.len() + 2, "尾巴 = `SET RESULT,0` + `_RET`");
    }

    /// d-7c：`PRINTDATA` 九别名 + `STRDATA`。
    ///
    /// 三件事必须同时成立：① 九别名**同 marker op**（75）而 `code` 串保留书写名（`PRINTDATADW`）；
    /// ② `PRINTDATA` 裸写 = tag 3 + `ArgTag 10` 且参数位 `NONE_REF`；③ `STRDATA` 是 `DataStmt`
    /// （tag 37、类字段是**空串**的池下标）配 `ArgTag 12`，缺省目标 `RESULTS`，marker op 169。
    #[test]
    fn print_data_and_str_data_families() {
        let dir = std::env::temp_dir().join("eratw_rs_printdata_probe");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("t.ERB"),
            "@PROBE_PD\nPRINTDATA\nPRINTDATADW CFLAG:0\nSTRDATA\nSTRDATA RESULTS\n",
        )
        .unwrap();
        let fts = FunctionTables::from_tsv(
            &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")).unwrap(),
        )
        .unwrap();
        let ops = opcodes();
        let units = collect(&dir, &fts, &ops, &LexerConfig::default()).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
        let u = &units[0];
        assert_eq!(u.unsupported, 0, "PRINTDATA / STRDATA 不得再判未纳");
        assert_eq!(u.stmts.len(), 4);

        match &u.stmts[0].body {
            Some(SBody::PrintData { code, arg }) => {
                assert_eq!(code, "PRINTDATA");
                assert!(matches!(arg.arg, SArg::PrintData { dest: None }), "裸写应无目标");
            }
            other => panic!("第 1 条应为 PrintData，实际 {other:?}"),
        }
        match &u.stmts[1].body {
            Some(SBody::PrintData { code, .. }) => assert_eq!(code, "PRINTDATADW", "code 串保留书写别名原文"),
            other => panic!("第 2 条应为 PrintData，实际 {other:?}"),
        }
        match &u.stmts[2].body {
            Some(SBody::Data { code, text, arg }) => {
                assert_eq!((code.as_str(), text.as_str()), ("STRDATA", ""));
                assert!(
                    matches!(&arg.arg, SArg::StrData { dest: Expr::VarRef { name, .. } } if name == "RESULTS"),
                    "缺省目标应为 RESULTS，实际 {:?}",
                    arg.arg
                );
            }
            other => panic!("第 3 条应为 Data(STRDATA)，实际 {other:?}"),
        }

        // 段 3 记录形状：tag 3 / 37 + 参数标签 10 / 12（`build_stmt` 由 `emit_unit` 内部走一遍，
        // 这里另建一个 builder 单独核字段，避免 marker 断言掩盖记录形状错误）。
        let mut cb = CodeBuilder::new();
        let r0 = build_stmt(&mut cb, &u.stmts[0], u.stmts[0].body.as_ref().unwrap()).unwrap();
        let r1 = build_stmt(&mut cb, &u.stmts[1], u.stmts[1].body.as_ref().unwrap()).unwrap();
        let r2 = build_stmt(&mut cb, &u.stmts[2], u.stmts[2].body.as_ref().unwrap()).unwrap();
        let t0 = cb.statement(r0).unwrap().clone();
        let t1 = cb.statement(r1).unwrap().clone();
        let t2 = cb.statement(r2).unwrap().clone();
        assert_eq!(t0.tag, 3, "PRINTDATA 记录 tag");
        assert_eq!(t1.tag, 3, "PRINTDATADW 记录 tag");
        assert_eq!(t2.tag, 37, "STRDATA 走 DATA 的 tag 37");
        assert!(matches!(t0.body, StmtBody::NoFields), "PRINTDATA 无类字段");
        assert!(matches!(t2.body, StmtBody::One(_)), "STRDATA 类字段是空串的池下标");
        assert_eq!(t0.arg.as_ref().unwrap().tag, 10, "PRINTDATA 参数 ArgTag 10");
        assert_eq!(t2.arg.as_ref().unwrap().tag, 12, "STRDATA 参数 ArgTag 12");
        assert!(
            matches!(&t0.arg.as_ref().unwrap().body, ArgBody::One(x) if *x == NONE_REF),
            "PRINTDATA 裸写参数位应为 NONE_REF"
        );

        let calls = Calls::from_units(&units);
        let mut cb2 = CodeBuilder::new();
        let (p, _) = emit_unit(u, &ops, &calls, &DeclTypes::default(), &mut cb2).unwrap();
        let want = [75i32, 75, 169, 169];
        for (i, op) in want.iter().enumerate() {
            assert_eq!(p[i].inst.op, *op, "第 {i} 条 marker opcode");
            assert_eq!(p[i].inst.c, NONE);
        }
        assert_eq!(p.len(), want.len() + 2, "尾巴 = `SET RESULT,0` + `_RET`");
    }

    /// 三目实参的类型取自**分支**（降级后子树）而不是解析期 `ty`：解析期宽松表不知道
    /// `#FUNCTIONS` 的返回型，会把两支串调用统一成 INT —— 判例 `PRINT_HASPENIS`
    /// `HAS_PENIS(ARG) ? SPLIT_SINGLE(...) # SPLIT_SINGLE(...)`，基线是 `_MOV_STR a=1`。
    #[test]
    fn ternary_arg_ty_follows_str_branches() {
        let mut strfn = bare("SINGLE");
        strfn.is_method = true;
        strfn.arity = 1;
        strfn.returns_str = true;
        let calls = Calls::from_units(&[strfn]);
        let f = bare("S");
        let sentinel = |k: usize| Expr::FuncCall {
            name: format!("#EXPR_RETS#{k}"),
            args: Vec::new(),
            ty: OperandType::Str,
        };
        let str_ternary = Expr::Ternary {
            cond: Box::new(Expr::IntLiteral(1)),
            if_true: Box::new(sentinel(0)),
            if_false: Box::new(sentinel(1)),
            ty: OperandType::Int,
        };
        assert_eq!(
            arg_ty(&str_ternary, &f, &DeclTypes::default(), &calls),
            OperandType::Str,
            "两支都是串哨兵 ⇒ 串桶"
        );
        // 反例：一支是整型字面量时不改判（保持解析期结论，不发明 STR）。
        let mixed = Expr::Ternary {
            cond: Box::new(Expr::IntLiteral(1)),
            if_true: Box::new(Expr::IntLiteral(0)),
            if_false: Box::new(sentinel(0)),
            ty: OperandType::Int,
        };
        assert_eq!(
            arg_ty(&mixed, &f, &DeclTypes::default(), &calls),
            OperandType::Int
        );
    }

    /// 改名表（`CSV/_Rename.csv`）在**读行层**展开：`[[響子]]` → `88`，raw 里不该再出现 `[[`。
    /// 判例 `ADD_BANQUET_VISIT11`：基线 raw 是 `%CALLNAME:88%`，自侧曾是 `%CALLNAME:[[響子]]%`。
    #[test]
    fn rename_dic_replaces_at_read_layer() {
        let root = std::env::temp_dir().join("eratw_rs_rename_probe");
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("ERB")).unwrap();
        std::fs::create_dir_all(root.join("CSV")).unwrap();
        std::fs::write(root.join("CSV").join("_Rename.csv"), "88 , 響子\n28 , ミスティア\n").unwrap();
        std::fs::write(
            root.join("ERB").join("t.ERB"),
            "@PROBE_RENAME\nPRINTW a[[響子]]b\n",
        )
        .unwrap();
        let fts = FunctionTables::from_tsv(
            &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")).unwrap(),
        )
        .unwrap();
        let ops = opcodes();
        let units = collect(&root.join("ERB"), &fts, &ops, &LexerConfig::default()).unwrap();
        let _ = std::fs::remove_dir_all(&root);
        let u = &units[0];
        assert_eq!(u.stmts[0].raw, "PRINTW a88b", "改名在读行层完成，raw 已展开");
        assert!(!u.stmts[0].raw.contains("[["), "词法器不该看到 `[[`");
    }

    /// `#DIM CONST` 的值表：形参默认值是常量名时补位到该字面量（判例
    /// `K17_ABL_RT_EX(ARG:0 = 0, ARG:1 = 0, ARG:2 = K17C_ID)` 基线 argc=3）。
    #[test]
    fn const_default_folds_from_erh() {
        let root = std::env::temp_dir().join("eratw_rs_const_probe");
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(
            root.join("t.ERH"),
            "#DIM CONST K17C_ID\t\t\t\t= 17\n#DIMS CONST tmpTxt = \"/\"\n#DIM CONST 复合 = (1<<3)-1\n",
        )
        .unwrap();
        let decls = DeclTypes::scan(&root);
        let _ = std::fs::remove_dir_all(&root);
        assert_eq!(decls.konst("K17C_ID"), Some(&Expr::IntLiteral(17)));
        assert_eq!(decls.konst("TMPTXT"), Some(&Expr::StrLiteral("/".to_string())));
        assert_eq!(decls.konst("复合"), None, "复合表达式不进常量表");
        // 默认值段 → 常量名 → 补位时折成字面量。
        let seg = "ARG:2 = K17C_ID";
        let d = default_of_param(seg).expect("常量名默认值要留成 VarRef");
        assert!(matches!(d, Expr::VarRef { is_const: true, .. }));
        let mut unit = bare("CALLER");
        unit.arity = 3;
        let mut callee = bare("RT_EX");
        callee.is_method = true;
        callee.defaults = vec![
            Some(Expr::IntLiteral(0)),
            Some(Expr::IntLiteral(0)),
            default_of_param("ARG:2 = K17C_ID"),
        ];
        let calls = Calls::from_units(&[callee]);
        let given = vec![Some(Expr::IntLiteral(1)), Some(Expr::IntLiteral(2))];
        let row = pad_omitted_args("RT_EX", &given, &calls, &decls);
        assert_eq!(row.len(), 3, "补到最后一个可注入位");
        assert_eq!(row[2], Some(Expr::IntLiteral(17)), "常量名折成 17");
    }

    /// PRINT 家族参数类型必须按语句名后缀分派：把 `PrintSpec.arg_type`（`FORM_STR_NULLABLE`
    /// 等）直接喂给 `build_ast` 会全落 `SBuild::Fail` —— 全语料 128 万条 PRINT 曾被判未覆盖。
    #[test]
    fn print_form_statements_are_parsed_not_unsupported() {
        let dir = std::env::temp_dir().join("eratw_rs_print_form_probe");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("t.ERB"),
            "@PROBE_PRINT_FORM\nPRINTFORML 「纯文本」\nPRINTFORMDL 「另一段」\nPRINTFORM\nPRINTL 末行\n",
        )
        .unwrap();
        let fts = FunctionTables::from_tsv(
            &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")).unwrap(),
        )
        .unwrap();
        let ops = opcodes();
        let units = collect(&dir, &fts, &ops, &LexerConfig::default()).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
        let u = &units[0];
        assert_eq!(u.name, "PROBE_PRINT_FORM");
        assert_eq!(u.unsupported, 0, "PRINT 家族不得再被判未覆盖");
        assert_eq!(u.form_skips, 0, "纯文本 FORM 不是「不量」形态");
        assert_eq!(u.stmts.len(), 4);
        for (i, want) in ["PRINTFORML", "PRINTFORMDL", "PRINTFORM", "PRINTL"].iter().enumerate() {
            match u.stmts[i].body.as_ref() {
                Some(SBody::Print { spec, .. }) => assert_eq!(&spec.code, want),
                other => panic!("第 {i} 条应为 PRINT，实际 {other:?}"),
            }
        }
    }

    // -----------------------------------------------------------------------
    // d-8a：循环族（FOR/REPEAT/NEXT/REND/WHILE/WEND/DO/LOOP/BREAK/CONTINUE）
    // -----------------------------------------------------------------------

    /// 端到端：一段 .ERB 源 → collect → 单函数 Unit。
    /// 目录按测试名隔离（测试并行跑，共享目录会互踩）。
    fn collect_one_named(tag: &str, src: &str) -> Unit {
        let dir = std::env::temp_dir().join(format!("eratw_rs_d8a_{tag}"));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("t.ERB"), src).unwrap();
        let fts = FunctionTables::from_tsv(
            &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")).unwrap(),
        )
        .unwrap();
        let ops = opcodes();
        let units = collect(&dir, &fts, &ops, &LexerConfig::default()).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
        units.into_iter().next().unwrap()
    }


    fn varref(name: &str) -> Expr {
        Expr::VarRef {
            name: name.to_string(),
            indices: vec![Expr::IntLiteral(0)],
            is_no_arg: true,
            ty: OperandType::Int,
            is_const: false,
            sub_key: None,
        }
    }

    fn emit_ok(u: &Unit) -> (Vec<Pred>, CodeBuilder) {
        let calls = Calls::from_units(&[]);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        (p, cb)
    }

    /// `FOR I, 0, 10` + `NEXT`：指令序 / 回边落环头判定 / 合成池记录双条 / 指令行号
    /// 都带 FOR 行号（R4 样本 1 的形态；`ErbProgramCompiler.kt:1741-1871`）。
    #[test]
    fn for_constant_step_shape() {
        let u = collect_one_named("fcs","@F\nFOR I, 0, 10\nNEXT\n");
        assert_eq!(u.unsupported, 0, "FOR/NEXT 不得判未覆盖");
        assert_eq!(u.stmts.len(), 2);
        assert!(matches!(u.stmts[0].body, Some(SBody::For { .. })));
        assert!(matches!(u.stmts[1].body, Some(SBody::Next)));
        let (p, _cb) = emit_ok(&u);
        // 0 init marker / 1 _SET_INT(endT) / 2 _EVAL_INT(cnt) / 3 _LT_JZ / 4 step marker / 5 _JUMP / 6+ 收尾
        assert_eq!(p.len(), 8, "FOR 常量步长 6 指令 + RESULT=0 marker + _RET");
        assert_eq!(p[3].inst.op, 247, "_LT_JZ 融合比较跳（正步长排他界）");
        assert_eq!(p[3].inst.c, 2, "条件假 → 出口（RESULT=0 marker，pc6）");
        assert_eq!(p[5].inst.op, 19, "回边 _JUMP");
        assert_eq!(p[5].inst.a, -4, "回边落环头判定 pc2（不是体首）");
        // 合成池记录双条：init 与 step 同 raw 后缀不同；NEXT 处 step marker 的行号 = FOR 行。
        assert_eq!(p[0].line, 1, "init marker 行号 = FOR 行");
        assert_eq!(p[4].line, 1, "NEXT 处 step marker 行号也 = FOR 行（s3.line）");
        assert_eq!(p[5].line, 2, "回边 _JUMP 行号 = NEXT 行");
    }

    /// REPEAT/REND：解析期改写成 FOR COUNT,0,n,1；raw 照抄原词 + 后缀；`REPEAT 5`
    /// 常量折叠、`REPEAT n-1` 原树（窄口径，`ArgBuilders.kt:155-161`）。
    #[test]
    fn repeat_rewrite_and_raw() {
        let cfg = LexerConfig::default();
        let fts = FunctionTables::from_tsv(
            &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")).unwrap(),
        )
        .unwrap();
        let loose = LooseTables::from_tables(&fts);
        let (cnt, start, end, step) =
            args::for_next_terms("REPEAT", "5", 1, &loose, &cfg).ok().flatten().unwrap();
        assert!(matches!(cnt, Expr::VarRef { ref name, .. } if name == "COUNT"));
        assert_eq!(start, Expr::IntLiteral(0));
        assert_eq!(end, Expr::IntLiteral(5), "常量折叠");
        assert_eq!(step, Expr::IntLiteral(1));
        let (_, _, end2, _) =
            args::for_next_terms("REPEAT", "n-1", 1, &loose, &cfg).ok().flatten().unwrap();
        assert!(
            matches!(end2, Expr::Binary { .. }),
            "非常量沿用原树（本仓 constInt 只认裸 IntLiteral）"
        );
        let u = collect_one_named("rep","@F\nREPEAT n-1\nREND\n");
        assert_eq!(u.unsupported, 0);
        assert_eq!(u.stmts[0].raw, "REPEAT n-1", "raw 保留 REPEAT 原词");
        match u.stmts[0].body.as_ref().unwrap() {
            SBody::For { cnt, start, .. } => {
                assert!(matches!(cnt, Expr::VarRef { ref name, .. } if name == "COUNT"));
                assert_eq!(*start, Expr::IntLiteral(0));
            }
            other => panic!("REPEAT 应归 SBody::For，实际 {other:?}"),
        }
        assert!(matches!(u.stmts[1].body, Some(SBody::Next)), "REND 与 NEXT 同变体");
    }

    /// 零步长：无条件 `_JUMP` 出体（语料 0 处，合成语料兜底；`:1779-1782`）。
    #[test]
    fn zero_step_unconditional_exit() {
        let mut u = bare("F");
        u.stmts = vec![SStmt {
            line: 3,
            raw: "FOR I, 0, 10, 0".to_string(),
            body: Some(SBody::For {
                cnt: varref("I"),
                start: Expr::IntLiteral(0),
                end: Expr::IntLiteral(10),
                step: Expr::IntLiteral(0),
            }),
        }, SStmt { line: 4, raw: "NEXT".to_string(), body: Some(SBody::Next) }];
        let (p, _) = emit_ok(&u);
        // 0 init / 1 _SET_INT(endT) / 2 _JUMP(零步长出体) / 3 step marker / 4 _JUMP 回边 / 5+ 收尾
        assert_eq!(p[2].inst.op, 19);
        assert_eq!(p[2].inst.a, 2, "无条件跳到出口（判定区被跳过）");
    }

    /// 负步长走 `_GT_JZ`；非常量步长走三段符号分派（`step==0` → `_GT` 判正 / `_GT_JZ`）。
    #[test]
    fn negative_and_nonconst_step_shapes() {
        let mut u = bare("F");
        u.stmts = vec![SStmt {
            line: 1,
            raw: "FOR I, 0, 10, -1".to_string(),
            body: Some(SBody::For {
                cnt: varref("I"),
                start: Expr::IntLiteral(0),
                end: Expr::IntLiteral(10),
                step: Expr::Unary { op: OperatorCode::Minus, operand: Box::new(Expr::IntLiteral(1)) },
            }),
        }, SStmt { line: 2, raw: "NEXT".to_string(), body: Some(SBody::Next) }];
        let (p, _) = emit_ok(&u);
        assert_eq!(p[3].inst.op, 248, "负步长 → _GT_JZ");
        let mut u2 = bare("F");
        u2.stmts = vec![SStmt {
            line: 1,
            raw: "FOR I, 0, N, S".to_string(),
            body: Some(SBody::For {
                cnt: varref("I"),
                start: Expr::IntLiteral(0),
                end: varref("N"),
                step: varref("S"),
            }),
        }, SStmt { line: 2, raw: "NEXT".to_string(), body: Some(SBody::Next) }];
        let (p2, _) = emit_ok(&u2);
        // 非常量（end=N、step=S 都是表达式）：init(0) → endT(1) → stepSlot(2) → zeroT(3)
        // → _EQ(4) → _JUMP_IF_TRUE(5) → _GT(6) → _JUMP_IF_FALSE(7) → cntPos(8) → _LT_JZ(9)
        // → _JUMP(10) → cntNeg(11) → _GT_JZ(12) → step marker(13) → 回边(14)…
        assert_eq!(p2[4].inst.op, 12, "_EQ step==0");
        assert_eq!(p2[4].inst.b, 1, "左操作数 = 步长快照槽 1");
        assert_eq!(p2[5].inst.op, 21, "_JUMP_IF_TRUE 零步长出体");
        assert_eq!(p2[6].inst.op, 16, "_GT 判正步长");
        assert_eq!(p2[9].inst.op, 247, "正步长 cnt<end");
        assert_eq!(p2[12].inst.op, 248, "负步长 cnt>end");
    }

    /// WHILE 字面量条件不融合（`_SET_INT`+`_JUMP_IF_FALSE`）；非字面量融合 `_EVAL_INT_JZ`；
    /// LOOP 单独走 `evalTemp`+`_JUMP_IF_TRUE`（不吃融合）；DO 零指令。
    #[test]
    fn while_do_loop_shapes() {
        let u = collect_one_named("wdl","@F\nWHILE 1\nWEND\nDO\nLOOP X\n");
        assert_eq!(u.unsupported, 0);
        assert_eq!(u.stmts.len(), 4);
        let (p, _) = emit_ok(&u);
        // 0 _SET_INT(字面量条件) / 1 _JUMP_IF_FALSE / 2 _JUMP(WEND 回边) / 3 _SET_INT(X)
        // / 4 _JUMP_IF_TRUE(回边 b) / 5+ 收尾 —— DO 在 pc2 与 pc3 之间零指令。
        assert_eq!(p[0].inst.op, 2, "字面量条件不融合");
        assert_eq!(p[1].inst.op, 20);
        assert_eq!(p[1].inst.b, 1, "假 → WEND 之后（exit = LOOP 条件处 pc3）");
        assert_eq!(p[2].inst.op, 19);
        assert_eq!(p[2].inst.a, -3, "WEND 回边 → 环头条件（重判）");
        assert_eq!(p[4].inst.op, 21, "LOOP 走 _JUMP_IF_TRUE（非融合形态）");
        assert_eq!(p[4].inst.b, -2, "真 → 回体首（DO 后第一条 = LOOP 判定 pc3）");
        let mut u2 = bare("F");
        u2.stmts = vec![
            SStmt { line: 1, raw: "WHILE V".to_string(), body: Some(SBody::While { cond: varref("V") }) },
            SStmt { line: 2, raw: "WEND".to_string(), body: Some(SBody::Wend) },
        ];
        let (p2, _) = emit_ok(&u2);
        assert_eq!(p2[0].inst.op, 246, "非字面量条件融合 _EVAL_INT_JZ");
    }

    /// BREAK（2 条：step marker + _JUMP 出口）/ CONTINUE（1 条，落 step marker）/ 环外
    /// 陈旧锚点 / 环外无锚点 → THROW marker（raw = "BREAK"）。
    #[test]
    fn break_continue_stale_and_throw() {
        let u = collect_one_named("brk","@F\nFOR I, 0, 3\nBREAK\nCONTINUE\nNEXT\nBREAK\nCONTINUE\n");
        assert_eq!(u.unsupported, 0);
        let (p, cb) = emit_ok(&u);
        // 0 init / 1 endT / 2 head / 3 _LT_JZ(c=5→exit8) / 4 BREAK step marker / 5 BREAK _JUMP(a=3→8)
        // / 6 CONTINUE _JUMP(a=-2→4) / 7 NEXT step marker / 8 NEXT _JUMP(-7→2)？…
        // 重算：exit=8；NEXT: contPc=7，step marker at 7，backJump at 8→2（rel -7）→ exitPc=9。
        // 9 环外 BREAK → patch 到 9（rel 0）；10 环外 CONTINUE → patch 到 7（rel -4）。
        // 11 RESULT=0 / 12 _RET。检查 BREAK 补步与池双记录：
        let pool = cb.stmt_pool_snapshot();
        let step_raws: Vec<_> = (0..pool.stmts.len())
            .filter_map(|i| cb.stmt_string(pool.stmts[i].raw).map(|s| s.to_string()))
            .collect();
        // 池里 [FOR STEP] = 3 条：体内 BREAK 补步、NEXT 步进、**环外 BREAK 沿用陈旧锚点**
        // 也要补一步（Kotlin `anchor.stepStmt?.let { marker(it) }`，R4 样本 8 的官方 bug 复刻）。
        assert!(
            step_raws.iter().filter(|s| s.ends_with("[FOR STEP]")).count() == 3,
            "体内 BREAK + NEXT + 环外 BREAK（锚点补步）各一条池记录，按身份追加不去重"
        );
        assert_eq!(p[4].inst.op, 121, "BREAK 补步 marker（SET op）");
        assert_eq!(p[5].inst.op, 19, "BREAK = marker + _JUMP");
        assert_eq!(p[6].inst.op, 19, "CONTINUE 只有一条 _JUMP");
        assert_eq!(p[6].inst.a, 0, "CONTINUE 落 step marker（pc7，先补步再回边）");
        assert_eq!(p[9].inst.op, 121, "环外 BREAK 沿用锚点也先补步");
        assert_eq!(p[10].inst.op, 19);
        assert_eq!(p[10].inst.a, -2, "环外 BREAK → 上一循环出口（pc9）");
        assert_eq!(p[11].inst.op, 19, "环外 CONTINUE 无补步，只 _JUMP");
        assert_eq!(p[11].inst.a, -5, "环外 CONTINUE → contPc（pc7）");
        // 环外无锚点 → THROW marker，池 raw = "BREAK"。
        let u2 = collect_one_named("thr","@F\nBREAK\n");
        assert_eq!(u2.unsupported, 0);
        let (p2, cb2) = emit_ok(&u2);
        assert_eq!(p2[0].line, 1);
        let pool2 = cb2.stmt_pool_snapshot();
        assert_eq!(cb2.stmt_string(pool2.stmts[0].raw), Some("BREAK"), "THROW 的池 raw = what");
        assert_eq!(cb2.stmt_string(pool2.stmts[0].code), Some("THROW"));
    }

    /// `SIF cond / BREAK` 合法（BREAK 不在 BlockTable ⇒ role=NONE，不判块）。
    #[test]
    fn sif_then_break_is_legal() {
        let u = collect_one_named("sifbrk","@F\nSIF X\nBREAK\n");
        assert_eq!(u.unsupported, 0);
        let (p, cb) = emit_ok(&u);
        // 0 _EVAL_INT_JZ(SIF) / 1 THROW marker（环外 BREAK 且无锚点 → 行级错误时序复刻）
        // / 2 RESULT=0 / 3 _RET；SIF 补跳回填到 THROW 之后。
        assert_eq!(p[0].inst.op, 246);
        assert_eq!(p[1].inst.op, 196, "THROW marker（emitDeferredLoopError）");
        let pool = cb.stmt_pool_snapshot();
        assert_eq!(cb.stmt_string(pool.stmts[0].raw), Some("BREAK"), "THROW 的池 raw = what");
    }

    /// `holdSlots`：终值槽（槽 0）循环体内不得被临时分配复用；体内第一个可用槽 = cntT 释放后的 1。
    #[test]
    #[test]
    fn hold_slots_keep_end_slot() {
        let u = collect_one_named("hold","@F
FOR I, 0, 10
SIF Z
W = 1
NEXT
");
        assert_eq!(u.unsupported, 0);
        let (p, _) = emit_ok(&u);
        // 0 init / 1 _SET_INT(endT=槽0) / 2 _EVAL_INT(cntT=槽1) / 3 _LT_JZ / 4 SIF _EVAL_INT_JZ(槽)
        // / 5 W=1 marker / 6 step marker / 7 回边 / 8+ 收尾。`X = Y` 右值是 VarRef 不发求值指令，
        // 改用 SIF 的融合跳占临时槽验证 holdSlots：endT(0) 持有，体内首槽 = cntT(1) 复用。
        assert_eq!(p[4].inst.op, 246, "SIF 融合条件跳");
        assert_eq!(p[4].inst.b, 1, "体内第一个可用槽 = cntT(1) 释放后的复用槽（≠ endT 槽 0）");
        assert_eq!(p[1].inst.a, 0, "endT 落槽 0");
    }
    /// `$标签` + 前向 GOTO：标签 pc = 标签行后第一条语句 pc（零指令零池）；
    /// GOTO = 单条 `_JUMP` 回填；标签表随 emit_unit 返回（d-8b-1）。
    #[test]
    fn goto_and_label_shape() {
        let u = collect_one_named("goto1","@F
$TOP
X = 1
GOTO $TOP
");
        assert_eq!(u.unsupported, 0, "GOTO/$标签 不得判未覆盖");
        assert_eq!(u.stmts.len(), 3);
        let mut cb = CodeBuilder::new();
        let calls = Calls::from_units(&[]);
        let (p, labels) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        // pc0 X=1 marker（= 标签 pc）/ pc1 _JUMP a=-2 → 0 / pc2 RESULT=0 / pc3 _RET
        assert_eq!(p.len(), 4);
        assert_eq!(p[1].inst.op, 19);
        assert_eq!(p[1].inst.a, -2, "回边落到标签 pc0");
        assert_eq!(labels, vec![("TOP".to_string(), 0)], "首定义生效 + 插入序");
    }

    /// GOTO 目标缺失 → THROW 哨兵（池 raw = "GOTO"，`emitStaticTargetNotFound`）。
    #[test]
    fn goto_missing_throws_sentinel() {
        let u = collect_one_named("goto2","@F
GOTO $NOWHERE
");
        assert_eq!(u.unsupported, 0);
        let mut cb = CodeBuilder::new();
        let calls = Calls::from_units(&[]);
        let (p, labels) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        assert!(labels.is_empty());
        // pc0 THROW marker / pc1 RESULT=0 / pc2 _RET
        assert_eq!(p.len(), 3);
        assert_eq!(p[0].inst.op, 196, "THROW marker");
        let pool = cb.stmt_pool_snapshot();
        assert_eq!(cb.stmt_string(pool.stmts[0].raw), Some("GOTO"), "哨兵 raw = code.name");
        let raw = cb.stmt_string(pool.stmts[0].raw).unwrap_or_default();
        assert_eq!(raw, "GOTO");
        let _ = raw;
    }

    /// `SIF cond / GOTO` 合法（role=NONE）；`SIF cond / $标签` 报错（LabelCanNotAfterSif）。
    #[test]
    fn sif_goto_and_label_rules() {
        let u = collect_one_named("goto3","@F
SIF X
GOTO $TOP
");
        assert_eq!(u.unsupported, 0);
        assert!(emit_ok(&u).0.len() >= 2, "SIF + GOTO 编译通过");
        let bad = collect_one_named("goto4","@F
SIF X
$TOP
");
        assert!(
            emit_unit(&bad, &opcodes(), &Calls::from_units(&[]), &DeclTypes::default(), &mut CodeBuilder::new()).is_err(),
            "SIF 后标签行必须报错（LabelCanNotAfterSif）"
        );
    }
}