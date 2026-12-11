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

use std::borrow::Cow;
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};

use crate::args::{
    self, ArraySortArg, AssignInfo, ColorArg, DtColumnArg, HtmlSplitArg, SBuild, SBuilt, SArg, SplitArg, SpInputsArg, SpTInputsArg, VarSetArg,
};
use crate::expr::{self, CaseExpr, CaseKind, Expr, FormConv, FormPart, LooseTables, OperandType, Resolver};
use crate::instr_args;
use crate::instr_noarg;
use crate::ir::{
  Arg, ArgBody, CallArg, CodeBuilder, ExprArena, ExprNode, FormConv as IrConv, FormPart as IrPart, Inst,
  Stmt, StmtBody, NONE, NONE_REF,
};
use crate::lexer::OperatorCode;
use crate::lexer::{LexerConfig, LineKind};
use crate::logical::{read_all_lines, LogicalLineReader};
use crate::shard_relocation::{
    relink_pool_slots, LocalConstPool, LocalExprPool, LocalStmtArena, LocalStmtPool, LocalStringPool,
    PoolMaps, StmtMaps, UnitPools,
};
use crate::stmt::{FunctionTables, PrintSpec, StmtParser};
use crate::tables::OpcodeTable;

/// 一条源语句（本批族：PRINT / ASSIGN / RETURN / RETURNF / IF 族 / SELECTCASE 族）。
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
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
    /// `args` 逐位 `Option`：`None` = 调用侧**省略位**（`CALL F, 1, , 3`）。发射层按
  /// `padOmittedArgs` 补默认值、补不到的位发 `_SET_INT 0`（`ErbProgramCompiler.kt:2039-2043`）。
  Call { name: String, args: Vec<Option<Expr>>, callf: bool },
    /// `CALLSHARP 插件方法(实参)`（`CallSharpStmt`，Kotlin 侧是 `InstructionStmt` 子类）。
    ///
    /// 发射 = 单条 marker（op = 135 `CALLSHARP`）+ 语句池 tag **8**（`ErbcWriter.kt:1201`
    /// `stmtHead(out, StmtTag.CALL_SHARP, s) { }`，**无类字段**）；参数记录是
    /// `ArgTag.SP_CALL_SHARP`=21 的 `callTriple`（名 / 下标列 / 实参列，
    /// `ErbcWriter.kt:983-986`、`:1144-1156`）。
    ///
    /// 与 CALL 的差别：CALL 只发调用指令、不入池；CALLSHARP 的实参**不**走 stageArgs，
    /// 由运行期按语句池记录自己取（`Instraction.Child.cs:1247-1289`）。
    CallSharp { arg: SBuilt },
    /// 普通指令语句（`InstructionStmt` 的 marker 族）：**只发 marker**、类字段为空，语句实例
    /// 原样入池（`compilePlainInstruction` → `marker(s)`，`ErbProgramCompiler.kt:3589-3600`）。
    ///
    /// 本批只收白名单 [`PLAIN_INSTR_CODES`]（颜色 / 计时 / 变量赋值四种）；`DATA` 族
    /// （`DataStmt` / `DataListStmt` / `EndBlockStmt`）的类字段与文本来源不同，留 d-7b。
    Plain { code: String, arg: SBuilt },
    /// 作用域私有变量声明（`VarDeclStmt` = `VARI` / `VARS`，`Statement.kt:245-251`）。
    ///
    /// 发射 = 单条 marker（`compilePlainInstruction` → `marker(s)`，
    /// `ErbProgramCompiler.kt:3589-3600`；op 走别名表 `VARI`=130 / `VARS`=131，
    /// `opcodes.tsv:565`）+ 语句池 tag **10** `VAR_DECL`（`ErbcWriter.kt:1243`
    /// `stmtHead(out, StmtTag.VAR_DECL, s) { }`，**无类字段**）；参数记录是
    /// `IntAsignArgument`（ArgTag5）/ `StrAsignArgument`（ArgTag6）。
    ///
    /// 与 [`SBody::Plain`] 的差别只有语句池 tag：VARI/VARS 也是 `InstructionStmt` 子类、
    /// 同样只发一条 marker，但写侧按**具体类**分支（`ErbcWriter.kt:1243` 排在
    /// `is InstructionStmt` 兜底之前），落池 tag 10 而不是 1。
    VarDecl { code: String, arg: SBuilt },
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
    /// `RESTART`（**只发一条回边 `_JUMP`、不入池**）：同帧跳回本函数入口，变量保留、不建新帧
    /// （`ErbProgramCompiler.kt:1306-1308` 的 `backJump(entryPc, s.line)`；C# 锚
    /// `RESTART_Instruction` 的 `state.JumpTo(func.ParentLabelLine)`，
    /// `FunctionIdentifier.cs:3288-3298`）。参数形态恒 `VOID`（`:3292` 的
    /// `GetArgumentBuilder(FunctionArgType.VOID)`，`FunctionCode.kt:396`）⇒ 无标签形态。
    Restart,
    /// `QUIT`（**入池 + 一条 marker**）：`marker(s)` 的 else 支（`ErbProgramCompiler.kt:1306-1309`），
    /// 语句池 tag = `FLOW`(31)（`ErbcWriter.kt:1228` 的 `is FlowStmt`），
    /// marker op = `QUIT`=186（`OpcodeTable.kt:509`）。参数形态恒 `VOID`（`FunctionCode.kt:382`）。
    Quit,
    /// `QUIT_AND_RESTART`（**入池 + 一条 marker**，与 [`SBody::Quit`] 同形，只有池 code 名不同）：
    /// eraOCG2 `99.その他（Commonなど）/SYSTEM.ERB:531` 全语料唯一一处。原版是独立
    /// `FunctionCode.QUIT_AND_RESTART`（`FunctionCode.kt` 的 VOID / 别名
    /// `opcodes.tsv` alias QUIT_AND_RESTART 187 0），marker op = 187；`marker(s)` 的 else 支
    /// 与 QUIT 同一处（`ErbProgramCompiler.kt:1306-1309`），语句池 tag = FLOW(31)。
    QuitAndRestart,
    /// `FORCE_QUIT`（**入池 + 一条 marker**，与 [`SBody::Quit`] 同形，只有池 code 名不同）：
    /// Rorona `EVENT/*.ERB` 等 1 处。别名 `opcodes.tsv` alias FORCE_QUIT 179 0；参数形态恒
    /// `VOID`（`funcodes.tsv` code 75）。`FORCE_QUIT_AND_RESTART` 暂不接（无在册语料命中，
    /// 接入方式与 [`SBody::QuitAndRestart`] 完全相同：池 code 换名 + 别名 opcode）。
    ForceQuit,    /// `$标签` 行（`GotoLabelStmt` → `defineLabel:1399-1415`）：零指令零池记录，
    /// 标签 pc = 标签行后第一条语句的 pc（`labels[key] = out.here()`）。重复标签
    /// **首定义生效**（原版 TryAdd 警告不失败，`LabelDictionary.cs:342-350`）。
    GotoLabel { name: String },
    /// `GOTO` / `TRYGOTO` / `TRYCGOTO` 的**常量** `$标签`（`compileJumpLike:3189-3215`）：
    /// `GOTO` = 单条 `_JUMP` 回填到标签 pc（缺失 → THROW 哨兵，池 raw = 语句码名）；
    /// `TRYGOTO` 缺失 = 整行不发射；`TRYCGOTO` 缺失 = 只开块、不发射（原版常量支
    /// `JumpTo == null → return` 早退**先于** catch 判定，`FunctionIdentifier.cs:3685-3693`）。
    Goto { code: String, label: String },
    /// `GOTOFORM` / `TRYGOTOFORM` / `TRYCGOTOFORM` 的**动态** `$标签`
    /// （`compileJumpLike:3218-3241` 的 `label == null && code in LABEL_CODES` 支）：
    /// 名字表达式求值进临时槽 → `_JUMP_BY_NAME`(199)（`b` bit31 = try 位；命中跳标签、
    /// 未命中 TRY 系 pc++、GOTOFORM 抛 CodeEE）。TRYC 再顺序落一条 `_JUMP → catch 体首`
    /// （missing 跳转，`FunctionIdentifier.cs:3699-3709`），命中已在 `_JUMP_BY_NAME` 内跳走。
    GotoForm { code: String, name: Expr },
    /// `CATCH`（`compileCatch:1496-1505`）：块内唯一一条**跳越 catch 体**的 `_JUMP`
    /// （try 体尾无条件跳 ENDCATCH 之后）；TRYC 的 miss 跳转回填到**本条指令之后**。
    Catch,
    /// `ENDCATCH`（`compileEndCatch:1507-1513`）：零指令零池记录，只回填 try 体尾的跳越表。
    EndCatch,
    /// 函数名调用/跳转（静态名或 FORM 动态名）：`TRYCALL` / `TRYJUMP` / `TRYCCALL` /
    /// `TRYCJUMP` / `TRYCALLF` / `CALLFORM` / `JUMPFORM` / `TRYCALLFORM` / `TRYCCALLFORM` /
    /// `TRYJUMPFORM` / `TRYCJUMPFORM` / `CALLFORMF` / `TRYCALLFORMF` 全走
    /// `compileJumpLike:3138-3367` 的同一入口（TRYC 开块由 [`TrycScope`] 配对）
    JumpCall { code: String, is_jump: bool, name: CallName, args: Vec<Option<Expr>> },
    /// TRY*LIST 消费块的**首命中**目标（`compileTryList:3385-3460`）：
    /// 按 FUNC 目标序取第一个在 `label_names` 的键，只发一条 `_JUMP`；其余静默。
    TryListGoto { targets: Vec<(i32, String)> },
    /// TRY*LIST 消费块的首命中函数目标：按序取第一个 `known` 函数，发
    /// `_CALL` / 跳转（TRY_BIT=1），其余静默。指令外不产生池记录。
    TryListCall { is_jump: bool, targets: Vec<(i32, String, Vec<Option<Expr>>)> },
    /// `TRYCALLSTR` / `TRYCCALLSTR`（`compileJumpLike:3148-3186`，d-8b-3）：整串「函数名(实参)」
    /// 运行期解析，发射 `_CALL_STR`(245) 一条（TRYC 再补两步式）。**不发射实参求值**，
    /// 也不登记 callArgs（运行期由 `onRuntimeCallArgs` 投递）。
    CallStr { code: String, term: Expr },
    /// `METHOD` 语句（行首方法调用，`MethodStmt`；`ErbProgramCompiler.compileMethod:3544-3576`）。
    ///
    /// `name` = 方法名原文（语句池 tag9 类字段，`ErbcWriter.kt:1202` `o.u32(str(s.methodName))`）；
    /// `term` = 方法项 `FuncCall`（ArgTag9，`ErbcWriter.kt:933` `it.u32(internOpt(a.methodTerm))`）；
    /// `builtin` = 内建方法（`BuiltinSymbols.methods`，`compileMethod:3545`）。
    ///
    /// 发射分三支（见 [`emit_one`] 的 `SBody::Method` 臂）：内建方法与用户 **FLOAT** 方法走
    /// 单 marker（op=114 / 语句 tag9 / ArgTag9，FLOAT **不降级**，`:3560`）；用户 INT/STR 方法
    /// 走 `stageArgs` + `_CALL`（c=ret 槽、str 时 b 置 bit28）+ 合成 `RESULT`/`RESULTS` 赋值
    /// marker（`:3561-3575`）。
    Method { name: String, term: Expr, builtin: bool },
}

/// 调用/跳转语句的名字项：静态名（裸标识符或 `TRY*FORM` 折出的常量）或 FORM 动态名。
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub enum CallName {
    /// 静态名（`compileJumpLike:3279-3365`）：大写化后对函数表，`_CALL` 一条。
    Static(String),
    /// FORM 动态名（`compileJumpLike:3244-3276`）：`_EVAL_STR` 求值进槽 + `_CALL_BY_NAME`。
    Form(Expr),
}

// 本批纳入的普通指令（InstructionStmt → marker 一条）码表：RUSTFULL-5H 起带参全族都在
// crate::instr_args::PLAIN_INSTR_ARGS（逐码 ArgType 双列校验）；参数构造在
// instr_args::build → args::build_ast。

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
      SBody::CallSharp { .. } => "CALLSHARP",
      SBody::Plain { code, .. } => code,
      SBody::VarDecl { code, .. } => code,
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
      // RESTART 进不了池（`backJump` 只发指令），这里只服务诊断名；QUIT 的池 code = "QUIT"。
      SBody::Restart => "RESTART",
      SBody::Quit => "QUIT",
      // QUIT_AND_RESTART 与 QUIT 同形，只有池 code 名不同（`FunctionCode.QUIT_AND_RESTART`）。
      SBody::QuitAndRestart => "QUIT_AND_RESTART",
      SBody::ForceQuit => "FORCE_QUIT",
      SBody::GotoLabel { .. } => "$LABEL",
      SBody::Goto { code, .. } => code,
      SBody::GotoForm { code, .. } => code,
      SBody::Catch => "CATCH",
      SBody::EndCatch => "ENDCATCH",
      SBody::JumpCall { code, .. } => code,
      SBody::TryListGoto { .. } => "TRYGOTOLIST",
      SBody::TryListCall { .. } => "TRY*LIST",
      SBody::CallStr { code, .. } => code,
      SBody::Method { .. } => "METHOD",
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
        // VARI/VARS：`compilePlainInstruction` → `marker(s)`（同上），池 tag 10。
        | SBody::VarDecl { .. }
        | SBody::Data { .. }
        | SBody::DataList { .. }
        | SBody::EndBlock { .. }
        | SBody::PrintData { .. }
        // QUIT / QUIT_AND_RESTART：`marker(s)` 的 else 支（`ErbProgramCompiler.kt:1306-1309`）
        // ⇒ 入池一条 FLOW 记录。
        | SBody::Quit
        | SBody::QuitAndRestart
        | SBody::ForceQuit
        // CALLSHARP 恒一条 tag8 marker（`ErbcWriter.kt:1201`）。
        | SBody::CallSharp { .. }
        // METHOD 三分支都恰发一条 marker：内建/FLOAT = 本条 tag9 marker；用户 INT/STR =
        // 合成 RESULT/RESULTS 赋值 tag4 marker（`compileMethod:3569-3574`）。
        | SBody::Method { .. }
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
    // `TRYCGOTOFORM` 与 TRYC 族同 role=OPEN（`FunctionCode.kt` 的 parentOf 配对 CATCH）。
    if let SBody::GotoForm { code, .. } = self {
      return is_tryc(code);
    }
    if let SBody::JumpCall { code, .. } = self {
      // 只有 TRYC 系开块语句是 OPEN；`CALLFORM` / `TRYCCALL` 之外的普通调用 role=NONE。
      return is_tryc(code);
    }
    // `TRYCCALLSTR` 与 TRYC 族同 role=OPEN（`FunctionCode.kt:546` 的 parentOf 配对 CATCH）。
    if let SBody::CallStr { code, .. } = self {
      return is_tryc(code);
    }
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
        // CATCH/ENDCATCH = BRANCH/CLOSE（`FunctionCode.kt` BlockTable，flag=23 的 VOID 支）。
        | SBody::Catch
        | SBody::EndCatch
    )
  }
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct SStmt {
    pub line: i32,
    /// 逻辑行原文（= 段 3 `Stmt.raw` 指向的串；合成收尾 `RESULT = 0` 由后端自己造）。
    pub raw: String,
    pub body: Option<SBody>,
}

/// 一个源函数（标签 → 语句序列）。
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct Unit {
    /// 大写键（`Symbols` 的查找口径）。
    pub name: String,
    /// 定义所在源文件（**相对语料根**、`'/'` 分隔、大小写原样；`rel_of` 的产物）。
    /// 用途：编译期「整文件禁载」面（`core-vm/.../policy/ErbPatchPolicy.kt:139-143` 的
    /// `DisabledErbPatchCatalog`）按**路径前缀**判定，判据只能靠这一列，不能按函数名。
    /// 测试里合成 Unit 留空串（不参与禁载）。
    pub file: String,
    pub arity: i32,
    /// 形参默认值（**按形参位**，`None` = 该位无默认或默认不是可注入字面量）。
    /// 只用于 `padOmittedArgs`（`ErbProgramCompiler.kt:2123-2140`）的编译期补位。
    pub defaults: Vec<Option<Expr>>,
    pub is_method: bool,
    /// `#ONLY`（事件成员派发桶 0；`LogicalLineParser.cs:119-146`，命中时清 PRI/LATER）。
    pub is_only: bool,
    /// `#PRI`（事件成员派发桶 1）。
    pub is_pri: bool,
    /// `#LATER`（事件成员派发桶 3）。
    pub is_later: bool,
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
    /// 函数私有 `#DIM REF` 形参名（大写、插入序）。只供 `patch_ref_arg_evals`
    /// （`ErbProgramCompiler.kt:665-690`）判定被调 REF 位；非 REF 变量不入此表。
    pub local_refs: Vec<String>,
    /// 未覆盖语句按「语句类/语句码」计数（`ERATW_STMT_CLASSES=1` 时闸打印分布，供下一棒排期）。
    pub classes: HashMap<String, usize>,
    /// `CASE` 参数解析失败的样本（行号 + 原文，每函数至多 32 条，供排期定位）。
    pub case_fails: Vec<(i32, String)>,
    /// 本函数内**解析失败**的逻辑行（0 基行号 + 报错正文，至多 32 条）。
    ///
    /// 与 [`Self::classes`]（`unsupported` 计数面）的区别：那条是「本版没实现这条语句」
    /// （可容忍，只是覆盖不到）；这里是「这行**根本解析不了**」——Kotlin `--mode strict`
    /// 下等于失败切片、整包拒落盘。两件事一起记：沿用既有 `unsupported` 计数（覆盖读数面
    /// 口径不变），另把行号 + 正文收进本表，`--engine-profile` 档下由
    /// [`crate::rustcompile::strict_parse_fail_precheck`] 拿它把整包判死并给出
    /// `文件:行号` 的精确面（缺省档不消费本表，只留痕）。
    pub parse_fails: Vec<(i32, String)>,
}

/// 语料级（ERH + 各函数私有之外的）`#DIM` 声明表：只用于 `SELECTCASE` 目标定向，
/// 不进表达式解析（避免改变既有表达式通道口径）。
#[derive(Debug, Clone, Default)]
pub struct DeclTypes {
    vars: HashMap<String, OperandType>,
    /// 同一批声明的**维数**（`VarInfo.dimension` 口径：1..3）。
    ///
    /// 供语句层符号器注入用（[`DeclTypes::decls`]）：缺了维数，全局 `#DIMS X, A, B` 的
    /// 引用 `X:i:j` 会被宽松档折成 1 维、判「变量 X 的下标过多」（CALL 实参里成片出现）。
    dims: HashMap<String, i32>,
    /// 同名声明里出现过 `CHARADATA` 修饰词即为角色数据变量（首下标是角色号，可省略补
    /// `TARGET`）：口径见 `CorpusScan.kt:191/220` 与 `UserDefinedVariableData.cs:437`。
    chars: HashMap<String, bool>,
    /// `#DIM[S] CONST NAME = <字面量>` 的**字面量**值（名字大写 → 字面量表达式）。
    /// 只收整数（含 `0x`）与引号串；`(1 << X) - 1` 这类复合表达式记不到，留给 TODO(verify)。
    /// 用途：形参默认值是**常量名**时补位（判例 `K17_ABL_RT_EX(ARG:2 = K17C_ID)`）。
    consts: HashMap<String, Expr>,
    /// 声明里**显式写出的尺寸段数**（名字之后、`=` 之前的顶层逗号个数 + 1 段的省略口径；
    /// 见 [`const_decl_dims`]）。只给 [`DeclTypes::konst_injectable`] 的字符串档用。
    const_dims: HashMap<String, usize>,
    /// 声明原文的名字（大写键 → 原文），喂 `LooseTables` 时作 `VarInfo.name`：
    /// 基线 `VarRef` 用声明处大小写（`VmainColor`），全大写会让名字大小写类软差异整类出现。
    raws: HashMap<String, String>,
    /// `CONST` 修饰词（`UserDefinedVariableData.IsConst`）→ `VarRef.is_const`。
    konsts: HashMap<String, bool>,
    /// `GLOBAL` 修饰词（`UserDefinedVariableData.Global`，C# `UserDefinedVariableData.cs:171-198`）。
    ///
    /// 只做登记复核：基线 `VarRef` 不编码 global 位，语句发射不需要它；它存在的意义是
    /// 「名字后面紧跟的修饰词不许被当成变量名」这一条能被单测断言到（[`Self::is_global`]）。
    globals: HashMap<String, bool>,
}

/// `DeclTypes::scan` 的进程内记忆表（按语料根键）。
///
/// PERF-12/13 第 2 轮：`collect_impl` 与 `run_rust_only` 各扫一次 `.erh` 全局声明，
/// 两次输入完全相同（同一 `erb_root`、同一批 217 份 ERH），实测每次 1.0–1.6 s。
/// 这里按根路径记忆：只有第一次真扫，后续 `Arc` 克隆。按根分键是为了让单测里
/// 不同夹具根各拿各的结果（不能用「进程里只有一份」的裸 `OnceLock`）。
static DECL_SCAN_CACHE: std::sync::OnceLock<
    std::sync::Mutex<HashMap<PathBuf, std::sync::Arc<DeclTypes>>>,
> = std::sync::OnceLock::new();

/// 记忆版 [`DeclTypes::scan`]：同一 `root` 只真扫一次。
pub fn scan_decl_types_cached(root: &Path) -> std::sync::Arc<DeclTypes> {
    let key = crate::types::absolutize(root);
    let cell = DECL_SCAN_CACHE.get_or_init(|| std::sync::Mutex::new(HashMap::new()));
    if let Ok(g) = cell.lock() {
        if let Some(v) = g.get(&key) {
            return std::sync::Arc::clone(v);
        }
    }
    // 竞态下两个线程可能同时扫同一根：结果相同（纯函数），后者覆盖前者，不影响正确性。
    let v = std::sync::Arc::new(DeclTypes::scan(root));
    if let Ok(mut g) = cell.lock() {
        g.insert(key, std::sync::Arc::clone(&v));
    }
    v
}

/// 最近一次解析用的环境摘要（PERF-13：probe 缓存键的组成部分）。
static LAST_PARSE_DIGEST: std::sync::OnceLock<String> = std::sync::OnceLock::new();

/// 取最近一次 [`collect_impl`] 的解析环境摘要（未跑过解析时为 `None`）。
pub fn last_parse_digest() -> Option<&'static str> {
    LAST_PARSE_DIGEST.get().map(|s| s.as_str())
}

impl DeclTypes {
    /// 声明表的**表面摘要**（PERF-13 probe 缓存用）：名字 → 类型/维数/角色位/常量值/尺寸段数。
    ///
    /// probe 的 temp 峰值受类型影响（INT/STR/FLOAT 的暂存槽与 `_MOV_*` 不同），故摘要要覆盖
    /// 整张表；排序后拼串，迭代顺序不影响结果。
    pub fn surface_digest(&self) -> String {
        use crate::fxhash::OrderedDigest;
        let mut d = OrderedDigest::new("decls-surface-v1");
        for (k, ty) in &self.vars {
            d.add_item(&[k.as_bytes(), ty.tag().to_string().as_bytes()]);
        }
        for (k, n) in &self.dims {
            d.add_item(&[k.as_bytes(), n.to_string().as_bytes()]);
        }
        for (k, c) in &self.chars {
            d.add_item(&[k.as_bytes(), if *c { b"1" } else { b"0" }]);
        }
        for (k, e) in &self.consts {
            d.add_item(&[k.as_bytes(), e.describe().as_bytes()]);
        }
        for (k, n) in &self.const_dims {
            d.add_item(&[k.as_bytes(), n.to_string().as_bytes()]);
        }
        d.finish_hex()
    }

    /// 扫语料根下全部 `*.erh` 的 `#DIM` / `#DIMS` 声明（ERH 的作用域是全局）。
    ///
    /// 收尾多一遍**常量值不动点**（根因 B，见本文件「常量值的数据面」段）：`#DIM CONST` 的
    /// 初值可以是另一个常量名 / 整数表达式 / `#DEFINE` 宏，Kotlin 在装载期折成值
    /// （`com.erbcc.bridge.sizeConsts`），这里必须折出同一批，否则 `pad_omitted_args`
    /// 的常量名默认值补位整族失效。
    pub fn scan(root: &Path) -> DeclTypes {
        let mut out = DeclTypes::default();
        let mut files: Vec<PathBuf> = Vec::new();
        walk_ext(root, &mut files, "erh");
        files.sort();
        // 不动点的两个来源：ERH `#DEFINE` 宏体（先到者胜）与 `#DIM CONST` 整数初值原文。
        let mut macro_bodies: std::collections::BTreeMap<String, String> = std::collections::BTreeMap::new();
        let mut pending_consts: std::collections::BTreeMap<String, String> = std::collections::BTreeMap::new();
        for f in &files {
            let Ok(bytes) = crate::corpus_cache::read_cow(f) else {
                continue;
            };
            // 宏表与常量表读同一份字节：解码一次、切两套行（物理行给 `#DIM` 扫描，
            // 逻辑行给 `#DEFINE`；`{}` 续行块只在逻辑行侧合并）。
            {
                let text = crate::logical::decode_bytes_to_text(&bytes);
                let logical = crate::logical::erh_logical_lines(&text);
                let prior = macro_bodies.clone();
                let mut issues = Vec::new();
                // `stop_at_chain_error = false`：这里只要宏体，链级错误留给装载面报。
                crate::logical::collect_define_macros(&logical, &prior, &mut macro_bodies, &mut issues, false);
            }
            for line in read_all_lines(&bytes) {
                if let Some(d) = parse_dim_decl_ex(&line) {
                    let (name, ty, dim, chara) = (d.name.clone(), d.ty, d.dim, d.char_data);
                    out.raws.entry(name.clone()).or_insert(d.raw);
                    let k = out.konsts.entry(name.clone()).or_insert(false);
                    *k = *k || d.konst;
                    let gl = out.globals.entry(name.clone()).or_insert(false);
                    *gl = *gl || d.global;
                    // 同名多声明（不同 ERH 重复）以「有 STR 即 STR」为准，与装载期「先声明者胜」
                    // 不冲突：这里只做定向提示，冲突时让字符串分支继续可用。维数取**最大**
                    // （同名多声明必然来自重复定义，取宽者不会把合法引用误判成「下标过多」）。
                    let e = out.vars.entry(name.clone()).or_insert(ty);
                    if ty == OperandType::Str {
                        *e = OperandType::Str;
                    }
                    let d = out.dims.entry(name.clone()).or_insert(dim);
                    if dim > *d {
                        *d = dim;
                    }
                    // CHARADATA 取「任一声明带即带」：同一变量重复声明时以宽者为准，
                    // 与维数取最大同口径（原版先声明者胜，此处不引入解析失败）。
                    let c = out.chars.entry(name).or_insert(false);
                    *c = *c || chara;
                }
                if let Some((name, val, dims)) = parse_const_decl(&line) {
                    out.const_dims.entry(name.clone()).or_insert(dims);
                    out.consts.entry(name).or_insert(val);
                }
                if let Some((name, rhs)) = parse_int_const_rhs(&line) {
                    pending_consts.entry(name).or_insert(rhs);
                }
            }
        }
        // ---- 常量值不动点（`sizeConsts` 同口径）----
        //
        // 顺序与 Kotlin 一致：先宏（`pending` 里已按「先到者胜」占位），再 `#DIM CONST`
        // 以 `putIfAbsent` 语义补位 —— 同名时宏胜（`Compile.kt:221-230`）。
        let mut pending: std::collections::BTreeMap<String, String> = std::collections::BTreeMap::new();
        for (k, v) in &macro_bodies {
            if !v.trim().is_empty() {
                pending.insert(k.clone(), v.trim().to_string());
            }
        }
        let mut const_names: Vec<String> = Vec::with_capacity(pending_consts.len());
        for (k, v) in pending_consts {
            if !pending.contains_key(&k) {
                pending.insert(k.clone(), v);
            }
            const_names.push(k);
        }
        let resolved = resolve_const_fixpoint(pending);
        for name in const_names {
            if let Some(&v) = resolved.get(&name) {
                // 字面量档已入表的位不覆盖（`or_insert`）：同一常量名可能既有字面量声明
                // 又有别名声明，先到者胜与 `parse_const_decl` 的既有口径一致。
                out.consts.entry(name).or_insert(Expr::IntLiteral(v, -1, -1));
            }
        }
        out
    }

    pub fn get(&self, name: &str) -> Option<OperandType> {
        self.vars.get(&name.to_uppercase()).copied()
    }

    /// 该名字的声明里是否带 `GLOBAL` 修饰词（大小写不敏感）。
    pub fn is_global(&self, name: &str) -> bool {
        self.globals.get(&name.to_uppercase()).copied().unwrap_or(false)
    }

    /// 全部声明 → `(名字大写, 类型, 维数, CHARADATA)`，供语句层符号器一次性注入
    /// （`LooseTables::with_decls`，与函数私有声明同一条通道）。
    ///
    /// 语料实测 13,029 条 ERH `#DIM/#DIMS/#DIMF`；
    /// Kotlin 侧同源表见 `CorpusScan.kt:188-254`
    /// + `global.declareVariable`（`CorpusScan.kt:119`）。排序只为确定性输出。
    pub fn decls(&self) -> Vec<(String, OperandType, i32, bool, bool)> {
        let mut out: Vec<(String, OperandType, i32, bool, bool)> = self
            .vars
            .iter()
            .map(|(k, ty)| {
                (
                    self.raws.get(k).cloned().unwrap_or_else(|| k.clone()),
                    *ty,
                    self.dims.get(k).copied().unwrap_or(1),
                    self.chars.get(k).copied().unwrap_or(false),
                    self.konsts.get(k).copied().unwrap_or(false),
                )
            })
            .collect();
        out.sort_by(|a, b| a.0.cmp(&b.0));
        out
    }

    /// `#DIM CONST` 的**字面量**值（名字大小写不敏感）。
    pub fn konst(&self, name: &str) -> Option<&Expr> {
        self.consts.get(&name.to_uppercase())
    }

    /// 形参默认值补位用的常量折叠（`ErbProgramCompiler.kt:2123-2140` +
    /// `LineParser.kt:937-942` → `foldErhStringConsts` `CorpusCompile.kt:1861-1868`）。
    ///
    /// 与 [`DeclTypes::konst`] 的差别只在**字符串档**：Kotlin 的 `literalBodyOf`
    /// （`CorpusCompile.kt:1897-1901`）还要求 `spec.dims.size == 1`，而
    /// `Symbols.parseDimSpec`（`core-vm/src/main/kotlin/com/eratw/port/core/frontend/Symbols.kt:1604-1633`）
    /// 在尺寸段省略时给的是**空表**：`#DIMS CONST X = "..."` ⇒ `dims = []`，
    /// 只有显式写尺寸段（`#DIMS CONST X, 1 = "..."`）才 == 1。语料里 240 条
    /// `#DIMS CONST` 标量串全部是「省略尺寸」形态 ⇒ 一律折不进 `ParamConsts.strs`
    /// ⇒ 那些形参默认值**不注入**（基线实测：`@QOL_CraftingDeny(R_ID, nType = nType_Item,
    /// preConvert = 1)` 的 nType 位在 program.erbc 的 call_args 里 `present=false`）。
    ///
    /// 这是 Kotlin 侧与 C# `UserDefinedVariableData.cs:354-355`（尺寸省略 ⇒ 1 维）不一致的
    /// 既有口径；本波的判据是「与基线产物逐字节相等」，故这里照基线口径收敛。
    /// 整数档走 `config.constValues`（`sizeConsts`），没有这道闸，照旧折。
    pub fn konst_injectable(&self, name: &str) -> Option<&Expr> {
        let up = name.to_uppercase();
        let v = self.consts.get(&up)?;
        if matches!(v, Expr::StrLiteral(_, ..)) && self.const_dims.get(&up).copied() != Some(1) {
            return None;
        }
        Some(v)
    }
}

/// `#DIM[S] CONST NAME = <字面量>` →（名字大写, 字面量, 显式尺寸段数）。只认整数 / 引号串 /
/// `0x` 十六进制；`;` 之后的行内注释剥掉（引号内的 `;` 不算注释）。
/// 第三项 = 名字之后、`=` 之前的顶层逗号个数（[`const_decl_dims`]），供
/// [`DeclTypes::konst_injectable`] 复刻 Kotlin 的 `spec.dims.size == 1` 闸。
fn parse_const_decl(line: &str) -> Option<(String, Expr, usize)> {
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
    let (name, val, dims) = {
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
        (name.to_uppercase(), rhs, const_decl_dims(left, &name))
    };
    Some((name, val, dims))
}

// ---------------------------------------------------------------------------
// 常量**值**的数据面（eraFL A/B 收尾 · 根因 B）
// ---------------------------------------------------------------------------
//
// 症状：`@QST_QUEST_16_RECEPTION_PRINTW(S, COLOR = QUEST_16_RECEPTION_MESSAGE_COLOR)`
// 的缺省实参要折出常量值，而 `QUEST_16_RECEPTION_MESSAGE_COLOR = カラー_パ紫`、
// `カラー_パ紫 = 0xC070C0`（`ERB/SYSTEM/COLOR.ERH:22`）——**常量名当常量初值**。
// 旧 `literal_rhs` 只认字面量 ⇒ 整条声明不进 `consts` ⇒ `pad_omitted_args` 折不出值 ⇒
// 每处省略位少 `_SET_INT` + `_MOV_*` 两条（eraFL −106 条，四个 `QST_QUEST_16_*` 函数）。
//
// 判据**不是**「在发射期临时求值」，而是 Kotlin 的**装载期**口径
// `com.erbcc.bridge.sizeConsts`（`tools/erbcc/.../Compile.kt:218-247`）：
// - 待解集合 = `#DEFINE` 宏体（先到者胜）∪ 每条 `#DIM CONST` 的初值**首个顶层逗号段**；
// - 逐轮用 `DimSizeEvaluator` 求值（标识符查已解表、十进制与 `0x`/`0b` 字面量、
//   四则、一元正负、括号、移位），**整轮无进展才停** = 不动点；
// - 产出喂 `ParamConsts.ints`（`CorpusCompile.kt:749-750` 的 `symbolTable.config.constValues`），
//   而形参默认值的常量名折叠走的就是这张表（`LineParser.kt:1000-1005` 的
//   `foldConstDefault` → `dimSizeEvaluator.eval(raw)`）。
// 本文件把同一口径落在 `DeclTypes::scan` 的收尾（装载期一次算完，发射期只查表）。

/// `#DIM CONST 名 = 初值` 的**整数初值原文**（不动点求值用）：只收 `#DIM`（非 `#DIMS`/`#DIMF`）
/// 且带 `CONST` 修饰词的声明，初值取**首个顶层逗号段**。
///
/// 为什么必须与 [`literal_rhs`] 分开：后者只收字面量（字符串档还要剥引号），
/// 而这里要的是「原文」，字符串与 `#DIMS` 一律不收（= `sizeConsts` 的
/// `if (spec.isStr || CONST !in keywords) continue`）。
fn parse_int_const_rhs(line: &str) -> Option<(String, String)> {
    let body = line.trim_start();
    let rest = body.strip_prefix('#')?;
    let kw_end = rest.find(|c: char| c == ' ' || c == '\t')?;
    // 只认 `#DIM`：`#DIMS`/`#DIMF` 不进整数常量表（Kotlin 同判）。
    if !rest[..kw_end].eq_ignore_ascii_case("DIM") {
        return None;
    }
    let tail = &rest[kw_end..];
    if !tail.to_uppercase().split(|c: char| c == ' ' || c == '\t').any(|t| t == "CONST") {
        return None;
    }
    let eq = find_unquoted(tail, '=')?;
    let left = tail[..eq].trim();
    let name: String = left
        .rsplit(|c: char| c == ' ' || c == '\t')
        .next()?
        .chars()
        .take_while(|c| !matches!(c, ',' | '=' | '(' | ')'))
        .collect();
    if name.is_empty() {
        return None;
    }
    let rhs = &tail[eq + 1..];
    let first = first_top_level_segment(rhs).trim();
    if first.is_empty() {
        return None;
    }
    Some((name.to_uppercase(), first.to_string()))
}

/// 常量表达式的不动点求值（口径 = `com.erbcc.bridge.sizeConsts`，`Compile.kt:218-247`）。
///
/// `pending` 里每个名字的表达式逐轮尝试求值；能求出的进 `resolved`，整轮无进展即停
/// （剩余一律「不可解」= Kotlin 的 `break`，绝不猜 0）。
fn resolve_const_fixpoint(
    pending: std::collections::BTreeMap<String, String>,
) -> std::collections::BTreeMap<String, i64> {
    let mut resolved: std::collections::BTreeMap<String, i64> = std::collections::BTreeMap::new();
    let mut queue = pending;
    loop {
        let mut progressed = false;
        let keys: Vec<String> = queue.keys().cloned().collect();
        for k in keys {
            let Some(expr) = queue.get(&k).cloned() else { continue };
            if let Some(v) = eval_dim_expr(&expr, &resolved) {
                resolved.insert(k.clone(), v);
                queue.remove(&k);
                progressed = true;
            }
        }
        if !progressed {
            break;
        }
    }
    resolved
}

/// 整数常量表达式求值（`DimParser.evalDimExpr` 的 Rust 子集：`UserVariables.kt:917-932`）。
///
/// 支持：十进制 / `0x` / `0b` 字面量、标识符（查 `consts`，键已大写）、四则、一元正负、
/// 括号、`<<` `>>`（C# 优先级：移位低于加减）。其余形态（函数调用、下标、字符串、
/// `p`/`e` 指数）一律 `None` —— 与 Kotlin「不可解 ⇒ 不纳入」同向，绝不猜。
fn eval_dim_expr(text: &str, consts: &std::collections::BTreeMap<String, i64>) -> Option<i64> {
    let toks = lex_dim_expr(text)?;
    let mut p = DimExprParser { toks: &toks, i: 0, consts };
    let v = p.shift()?;
    if p.i == toks.len() {
        Some(v)
    } else {
        None
    }
}

/// 整数表达式的记号。
#[derive(Debug, Clone, PartialEq, Eq)]
enum DimExprTok {
    Int(i64),
    Ident(String),
    Op(&'static str),
    LParen,
    RParen,
}

/// 词法：空白分隔的整数/标识符/运算符（`DimParser` 的 `lex` 的整数子集）。
fn lex_dim_expr(text: &str) -> Option<Vec<DimExprTok>> {
    let cs: Vec<char> = text.chars().collect();
    let mut out = Vec::new();
    let mut i = 0usize;
    while i < cs.len() {
        let c = cs[i];
        if c.is_whitespace() {
            i += 1;
            continue;
        }
        if c == '(' {
            out.push(DimExprTok::LParen);
            i += 1;
            continue;
        }
        if c == ')' {
            out.push(DimExprTok::RParen);
            i += 1;
            continue;
        }
        if matches!(c, '+' | '-' | '*' | '/' | '%') {
            let op = match c {
                '+' => "+",
                '-' => "-",
                '*' => "*",
                '/' => "/",
                _ => "%",
            };
            out.push(DimExprTok::Op(op));
            i += 1;
            continue;
        }
        if c == '<' && cs.get(i + 1) == Some(&'<') {
            out.push(DimExprTok::Op("<<"));
            i += 2;
            continue;
        }
        if c == '>' && cs.get(i + 1) == Some(&'>') {
            out.push(DimExprTok::Op(">>"));
            i += 2;
            continue;
        }
        if c.is_ascii_digit() {
            let mut radix = 10u32;
            if c == '0' && matches!(cs.get(i + 1), Some('x') | Some('X')) {
                radix = 16;
                i += 2;
            } else if c == '0' && matches!(cs.get(i + 1), Some('b') | Some('B')) {
                radix = 2;
                i += 2;
            }
            let ds = i;
            while i < cs.len() && cs[i].is_ascii_alphanumeric() {
                // 只吃本进制的数字；遇到别的字母（如指数记号的 `p`）直接判不可解。
                if !cs[i].is_digit(radix) {
                    return None;
                }
                i += 1;
            }
            if i == ds {
                return None;
            }
            let s: String = cs[ds..i].iter().collect();
            out.push(DimExprTok::Int(i64::from_str_radix(&s, radix).ok()?));
            continue;
        }
        // 标识符：字母/下划线/数字，含日文等 > U+2000 的字符（与 `parse_dim_decl_ex` 同口径）。
        if c.is_alphabetic() || c == '_' || (c as u32) > 0x2000 {
            let start = i;
            while i < cs.len() {
                let d = cs[i];
                if d.is_alphanumeric() || d == '_' || (d as u32) > 0x2000 {
                    i += 1;
                } else {
                    break;
                }
            }
            out.push(DimExprTok::Ident(cs[start..i].iter().collect()));
            continue;
        }
        return None;
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

/// 递归下降求值器（`shift := add ((<<|>>) add)*` / `add := mul ((+|-) mul)*` /
/// `mul := unary ((*|/|%) unary)*` / `unary := (+|-) unary | primary`）。
struct DimExprParser<'a> {
    toks: &'a [DimExprTok],
    i: usize,
    consts: &'a std::collections::BTreeMap<String, i64>,
}

impl<'a> DimExprParser<'a> {
    fn peek_op(&self) -> Option<&'static str> {
        match self.toks.get(self.i) {
            Some(DimExprTok::Op(o)) => Some(o),
            _ => None,
        }
    }

    fn shift(&mut self) -> Option<i64> {
        let mut v = self.add()?;
        while let Some(op) = self.peek_op() {
            if op != "<<" && op != ">>" {
                break;
            }
            self.i += 1;
            let r = self.add()?;
            let sh = u32::try_from(r).ok()?;
            v = if op == "<<" { v.wrapping_shl(sh) } else { v.wrapping_shr(sh) };
        }
        Some(v)
    }

    fn add(&mut self) -> Option<i64> {
        let mut v = self.mul()?;
        while let Some(op) = self.peek_op() {
            if op != "+" && op != "-" {
                break;
            }
            self.i += 1;
            let r = self.mul()?;
            v = if op == "+" { v.wrapping_add(r) } else { v.wrapping_sub(r) };
        }
        Some(v)
    }

    fn mul(&mut self) -> Option<i64> {
        let mut v = self.unary()?;
        while let Some(op) = self.peek_op() {
            if op != "*" && op != "/" && op != "%" {
                break;
            }
            self.i += 1;
            let r = self.unary()?;
            v = match op {
                "*" => v.wrapping_mul(r),
                "/" => {
                    if r == 0 {
                        return None;
                    }
                    v.wrapping_div(r)
                }
                _ => {
                    if r == 0 {
                        return None;
                    }
                    v.wrapping_rem(r)
                }
            };
        }
        Some(v)
    }

    fn unary(&mut self) -> Option<i64> {
        if let Some(op) = self.peek_op() {
            if op == "-" {
                self.i += 1;
                return Some(self.unary()?.wrapping_neg());
            }
            if op == "+" {
                self.i += 1;
                return self.unary();
            }
        }
        self.primary()
    }

    fn primary(&mut self) -> Option<i64> {
        match self.toks.get(self.i)? {
            DimExprTok::Int(v) => {
                self.i += 1;
                Some(*v)
            }
            DimExprTok::Ident(name) => {
                self.i += 1;
                self.consts.get(&name.to_uppercase()).copied()
            }
            DimExprTok::LParen => {
                self.i += 1;
                let v = self.shift()?;
                match self.toks.get(self.i) {
                    Some(DimExprTok::RParen) => {
                        self.i += 1;
                        Some(v)
                    }
                    _ => None,
                }
            }
            _ => None,
        }
    }
}

/// 顶层（括号外、引号外）第一个逗号之前的文本（`LabelTable.splitTopLevel(init, ',')`）。
fn first_top_level_segment(s: &str) -> &str {
    let mut depth = 0i32;
    let mut in_q: Option<char> = None;
    for (i, c) in s.char_indices() {
        if let Some(q) = in_q {
            if c == q {
                in_q = None;
            }
            continue;
        }
        match c {
            '"' | '\'' => in_q = Some(c),
            '(' | '[' => depth += 1,
            ')' | ']' => depth -= 1,
            ',' if depth == 0 => return &s[..i],
            _ => {}
        }
    }
    s
}

/// 声明里**显式写出的尺寸段数**：名字之后、`=` 之前、括号外/引号外的逗号个数
/// （`#DIMS CONST A = "x"` ⇒ 0、`#DIMS CONST A, 1 = "x"` ⇒ 1）。
///
/// 口径 = `Symbols.parseDimSpec`（`core-vm/src/main/kotlin/com/eratw/port/core/frontend/Symbols.kt:1604-1633`）
/// 的 `dims`：尺寸段省略 ⇒ 空表（0）；多段 ⇒ 段数 - 1。空段（`A,,3`）与段数 - 1
/// 的差别本语料无命中，TODO(verify)。
fn const_decl_dims(left: &str, name: &str) -> usize {
    let Some(pos) = left.rfind(name) else {
        return 0;
    };
    let rest = &left[pos + name.len()..];
    let mut depth = 0i32;
    let mut in_q: Option<char> = None;
    let mut n = 0usize;
    for c in rest.chars() {
        if let Some(q) = in_q {
            if c == q {
                in_q = None;
            }
            continue;
        }
        match c {
            '"' | '\'' => in_q = Some(c),
            '(' | '[' => depth += 1,
            ')' | ']' => depth -= 1,
            ',' if depth == 0 => n += 1,
            _ => {}
        }
    }
    n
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
        return Some(Expr::StrLiteral(inner[..end].to_string(), -1, -1));
    }
    // 非引号 RHS：`;` 起算注释（整数字面量里不会出现 `;`）。
    let rhs = rhs.split(';').next().unwrap_or(rhs).trim();
    if let Some(hex) = rhs.strip_prefix("0x").or_else(|| rhs.strip_prefix("0X")) {
        return i64::from_str_radix(hex.trim(), 16).ok().map(|v| Expr::IntLiteral(v, -1, -1));
    }
    if rhs.contains('.') || rhs.contains('e') || rhs.contains('E') {
        return None;
    }
    rhs.parse::<i64>().ok().map(|v| Expr::IntLiteral(v, -1, -1))
}

/// 一条 `#DIM` / `#DIMS` / `#DIMF` 声明的元信息（`VarInfo` 口径）。
///
/// `dim` 数的是「名字之后、`=` 之前」的顶层逗号个数并 `clamp(1, 3)`：`#DIMS L_CALL` ⇒ 0→1、
/// `#DIM X, 10` ⇒ 1、`#DIM X, 10, 10, 10` ⇒ 3（语料三种写法都实测存在）。
///
/// `char_data` 是 `CHARADATA` 修饰词，与 `dim` **独立**：C# 的 `Dimension` 只数显式维，
/// CHARADATA 是另一维隐含的 chara 下标（`UserDefinedVariableData.cs:437` 取 `list.Count`、
/// `:442-445` 限制 `Dimension > 2` 即引用最多三个下标）。故 `#DIM CHARADATA X, 101` 是
/// `dim=1, char_data=true`，引用写两个冒号下标（`X:chara:idx`）。
#[derive(Debug, Clone)]
struct DimDecl {
    name: String,
    /// 声明原文的名字（基线 VarRef 用声明处大小写，`MOB_CHOOSE_COLOR.ERB:4 #DIM DYNAMIC mainColor`
    /// 的引用点落 `VmainColor`）。键仍用 `name`（大写）归一。
    raw: String,
    ty: OperandType,
    dim: i32,
    char_data: bool,
    /// `CONST` 修饰词：C# `UserDefinedVariableData.IsConst`，引用点 `VarRef.is_const`。
    konst: bool,
    /// `GLOBAL` 修饰词：C# `UserDefinedVariableData.Global=true`（`UserDefinedVariableData.cs:171-198`）。
    /// 位本身不参与语句发射（基线 VarRef 不编码它），但**必须**当作修饰词消费掉——
    /// 否则 `#DIM GLOBAL SAVEDATA X, 2, 20` 会把 «GLOBAL» 登记成变量名、真名 X 丢失。
    global: bool,
    /// `REF` 修饰词：形参引用声明。`Core.CommonReferences` 的 `patchRefArgEvals`
    /// （`ErbProgramCompiler.kt:665-690`）按它判定哪些调用位回填成 `0` / `""` 常量根。
    ref_: bool,
}

/// `#DIM` / `#DIMS` / `#DIMF` 声明行 → [`DimDecl`]（ERH 全局面与函数私有面共用）。
///
/// 语法口径：关键字后可有 `CONST` / `CHARADATA` / `SAVEDATA` / `REF` / `DYNAMIC` 修饰词，
/// 变量名是其后第一个标识符；`#DIMS` = 字符串、`#DIMF` = 浮点、`#DIM` = 整数。语料实测
/// 只有这三种关键字（20,550 / 7,315 / 2）。
///
/// 修饰词集合必须与 C# `UserDefinedVariableData.cs` 的关键字循环**同集**：
/// `CONST`(:60-87) / `REF`(:89-117) / `DYNAMIC`(:119-143) / `STATIC`(:145-169) /
/// `GLOBAL`(:171-198) / `SAVEDATA`(:200-227) / `CHARADATA`(:229-260)；循环结束后第一个
/// 非关键字 token 才是变量名（:262-263 `Name = text; break;`，Kotlin 同序见
/// `Symbols.kt:1521-1583` 与 `DimKeyword` 枚举 :299）。漏一个修饰词 = 把那个修饰词
/// 当成变量名登记，真名整条丢失（RUSTFULL-12 C 类缺口 137 条的根因：GLOBAL）。
///
/// 声明语义的权威锚（kw 次序与非法组合）另见 `UserDefinedVariableData.cs:54-264`；
/// 本函数只做「名字 + 类型 + 维数 + 三个位」的**宽松**收集，不合法的组合不在此判
/// （原版抛 CodeEE 的档位留给装载期诊断面，D.8 纪律：收集期不报错）。
fn parse_dim_decl_ex(line: &str) -> Option<DimDecl> {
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
    let mut char_data = false;
    let mut konst = false;
    let mut global = false;
    // REF 修饰词单独记：它改变**维数**的计数口径（见下方 dim 计算）。
    let mut ref_decl = false;
    for tok in it {
        if tok.is_empty() {
            continue;
        }
        let up = tok.to_uppercase();
        // 修饰词表 = C# 关键字循环的全集（见本函数文档）；漏一个就会把它当成变量名。
        if matches!(
            up.as_str(),
            "CONST" | "CHARADATA" | "SAVEDATA" | "REF" | "DYNAMIC" | "GLOBAL" | "STATIC"
        ) {
            if up == "CHARADATA" {
                char_data = true;
            }
            if up == "CONST" {
                konst = true;
            }
            if up == "GLOBAL" {
                global = true;
            }
            if up == "REF" {
                ref_decl = true;
            }
            continue;
        }
        // 名字后面可能紧跟 `, 10` / `= 3` / `:` 等，按这些分隔符截名字。
        //
        // **任意空白也是名字终止符**（Kotlin `CorpusScan.kt:225`
        // `head.takeWhile { it != ',' && it != '=' && it != ';' && !it.isWhitespace() }`
        // 与 `Symbols.kt` 的 `scanLabels` 同口径）。本行的切词只按 `' '` / `'\t'` 切，
        // 全角空格 U+3000 会留在词里 ⇒ `#DIMS 対象文字　`（eraFL `_COM_ONOMATOPE.ERB:322`）
        // 的名字会带一个尾随 U+3000，引用点 `対象文字 '= ""` 于是查不到、整族 SET 掉出覆盖。
        // Rust 的 `char::is_whitespace` 按 Unicode White_Space 判（含 U+3000），与 Kotlin
        // `Char.isWhitespace`（`isWhitespace || isSpaceChar`）在这一族上同集。
        let name: String = tok
            .chars()
            .take_while(|c| !matches!(c, ',' | '=' | ':' | ';' | '\'' | '(') && !c.is_whitespace())
            .collect();
        if name.is_empty() {
            return None;
        }
        // 变量名可能是宏展开前的裸标识符；全角字符也照收（语料有日文名）。
        if !name.chars().next().map(|c| c.is_alphanumeric() || c == '_' || c as u32 > 0x2000).unwrap_or(false) {
            return None;
        }
        // 维数口径：`tail`（名字之后到 `=`/`;` 之前）按顶层 `,` 切段，取 `clamp(1, 3)`。
        //
        // 常规声明数**非空段**个数（Kotlin `CorpusScan.kt:237-242`）—— **裸声明**（`#DIMS X`
        // 无逗号）得 0 段，coerce 之后仍是 **1 维**，故引用点会补下标 0（基线
        // `VMYNAME/S0/0/-/L0` 即此口径；早期按 0 维算 ⇒ 4 条软差异）。
        //
        // `REF` 声明口径不同：C# `UserDefinedVariableData.cs:300-322` 在 REF 分支里**每遇一个**
        // 顶层 `,` 就 `list.Add(0)`（尺寸槽恒 0、由调用方实参决定，故**空段合法**），
        // `:437` 用 `list.Count` 当 `Dimension` ⇒ 维数 = 顶层逗号**个数**，与段内是否有字面量无关。
        // 判例：`集合.ERB:87` 的 `#DIM REF 集合, , `（名字后两个逗号）= 2 维，按非空段数会算成
        // 1 维，于是 `集合:人数:0` 被判「变量 集合 的下标过多」，`SYUGOS_GETDATA` 整族 SET/SETBIT
        // 掉出可覆盖；`:451-454` REF 直接 return，不做尺寸乘积校验。
        let segments = body
            .find(name.as_str())
            .map(|pos| {
                let mut s = &body[pos + name.len()..];
                if let Some(e) = s.find('=') {
                    s = &s[..e];
                }
                if let Some(e) = s.find(';') {
                    s = &s[..e];
                }
                // 顶层逗号（括号内的逗号属函数实参，不切段 —— `#DIM SAVEDATA X, VARSIZE("Y", 1)`
                // 是 1 维，朴素 split 会数成 2 维）。
                split_top_level_segments(s)
            })
            .unwrap_or_default();
        // 切 N 段 ⇒ 顶层逗号 N-1 个（无逗号时切出 1 段，逗号数为 0）。
        let commas = segments.len().saturating_sub(1);
        let dim = if ref_decl {
            (commas as i32).clamp(1, 3)
        } else {
            (segments.iter().skip(1).filter(|seg| !seg.trim().is_empty()).count() as i32).clamp(1, 3)
        };
        return Some(DimDecl {
            name: name.to_uppercase(),
            raw: name,
            ty,
            dim,
            char_data,
            konst,
            global,
            ref_: ref_decl,
        });
    }
    None
}

impl Unit {
    /// 本批可覆盖 = 没有本批不支持的语句**且**没有「未测量」语句（`SBuild::Skip`）。
    ///
    /// `Skip` 是「本版不量」的诚实欠账（FORM 子词实参一类，见契约「未纳判据」），但这些语句
    /// 整条**不发射**：函数若仍算可覆盖，基线那 1 条 marker 必然缺席，产物就是**必然**的指令
    /// 条数硬差异（d-8b-3 判例：`HPH_PRINT` 一族 7 条 `PRINTS @"…"` 让 100 vs 107 挂红）。
    /// 这类函数不是「有分歧」，而是「还没量」，故与宏名 / 带参表达式位调用同样口径排除在外，
    /// 由 `form_skips` 单独点名计数 —— 不遮掩、不塞桩。
    pub fn covered(&self) -> bool {
        self.unsupported == 0 && self.form_skips == 0
    }

    /// 本批族语句条数（可执行语句，含只发指令不写池的结构语句）。
    pub fn supported(&self) -> usize {
        self.stmts.iter().filter(|s| s.body.is_some()).count()
    }

    /// 挂上定义所在的相对路径（`rel_of` 的产物）。判定「整文件禁载」的唯一输入。
    pub fn with_file(mut self, rel: &str) -> Unit {
        self.file = rel.to_string();
        self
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
pub(crate) fn load_rename_dic(root: &Path) -> Vec<(String, String)> {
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
/// 语料对拍/编译入口（`cmd/familycmp.rs` 等）：默认**不**启用用户方法语句分类。
///
/// 这与产出基线 `program.erbc` 的 Kotlin CLI 一致：`CorpusScan.kt:178` 只把 `#FUNCTION`
/// 存进 `funcTypes`，**从不** `global.declareMethod`，故 CLI 解析期 `CompileResolver.isUserMethod`
/// 恒 false（`CorpusScan.kt:452` → 空 `SymbolTable.methods`）。真实语料里 `@HTML_TEXT`/`@TEMP_STR`
/// 等用户函数名与赋值左值/变量前缀同名（如 `COMMON_HTML.ERB:51` 的 `HTML_TEXT '= ...`），若在
/// 对拍路径开启 step3b 会把赋值行误判成 METHOD、造成覆盖回退。用户方法支的完整发射（INT/STR/
/// FLOAT 三态）由单测经 [`collect_with_user_methods`] 显式开启验证；待 Kotlin 腿接通
/// `declareMethod` 后再在对拍入口默认打开。
pub fn collect(
    root: &Path,
    funcs: &FunctionTables,
    ops: &OpcodeTable,
    cfg: &LexerConfig,
) -> Result<Vec<Unit>, String> {
    // P2-4d-9：METHOD 族**默认进预测池**。原先默认关的原因是 D 路 `cmd/familycmp.rs` 的
    // `compare_built_stmt` 只有 `base.tag==37`（DATA 串）的 `StmtBody::One` 臂，tag9 METHOD
    // 落 `_` 臂硬红；本波已在该文件补 tag9 臂（方法名串，`ErbcWriter.kt:1202`），故默认开。
    // 环境缝保留为**显式关闭**（`ERATW_METHOD_EMIT=0`），供核对「关掉 METHOD 预测」的对照读数。
    let emit_methods = std::env::var("ERATW_METHOD_EMIT").map(|v| v != "0").unwrap_or(true);
    collect_with_user_methods(root, funcs, ops, cfg, false, emit_methods)
}

/// 同 [`collect`]，但可显式开启用户 `#FUNCTION` 方法语句分类（仅单测/合成 probe 用）。
/// 固定 `jobs = 1`（老代码路径）：既有单测与调用点行为零变化；并行入口见 [`collect_jobs`]。
pub fn collect_with_user_methods(
    root: &Path,
    funcs: &FunctionTables,
    ops: &OpcodeTable,
    cfg: &LexerConfig,
    enable_user_methods: bool,
    emit_methods: bool,
) -> Result<Vec<Unit>, String> {
    collect_impl(root, funcs, ops, cfg, enable_user_methods, emit_methods, 1)
}

/// PERF-08 并行入口（PLAN §8.7）：`jobs = 1` 走 [`collect_with_user_methods`] 的老代码路径
/// （逐字节等价）；`jobs > 1` 时只并行 parse+lower 相位（按文件产出局部结果，主线程按
/// relpath 装载序合并，调度在 [`crate::pipeline`]）——宏表/prescan/setup 前置保持串行
/// （审计死结论：宏表装载序敏感 + relpath 序是语义序 + prescan 先到者胜）。
pub fn collect_jobs(
    root: &Path,
    funcs: &FunctionTables,
    ops: &OpcodeTable,
    cfg: &LexerConfig,
    jobs: usize,
) -> Result<Vec<Unit>, String> {
    let emit_methods = std::env::var("ERATW_METHOD_EMIT").map(|v| v != "0").unwrap_or(true);
    collect_impl(root, funcs, ops, cfg, false, emit_methods, jobs)
}

fn collect_impl(
    root: &Path,
    funcs: &FunctionTables,
    ops: &OpcodeTable,
    cfg: &LexerConfig,
    enable_user_methods: bool,
    emit_methods: bool,
    jobs: usize,
) -> Result<Vec<Unit>, String> {
    // FORM 子词的语料级符号表（ERH 全局 `#DIM` + 用户 `#FUNCTION[S/F]` 返回类型）：
    // 只在 `args::form_str` 的 FORM 子词解析处挂载，其它语句通道口径不动。
    crate::form_brace::init(root);
    // 阶段计时（`ERBCC_TIMING=1` 才开）：纯度量，关闭态每次 lap 只是一次布尔判断，
    // 可以长期留在主干。口径与用途见 `crate::timing` 的模块 KDoc。
    let mut tm = crate::timing::Timing::from_env("collect");
    let mut files: Vec<PathBuf> = Vec::new();
    walk(root, &mut files);
    // R9-E P3：release 的 `walk` 已走 `load_order::walk_erb`（复刻 Kotlin `getFiles` DFS：
    // 同层文件按 JA_JP 排序 → 同层子目录排序 → 前序递归，`#` 目录前置），与
    // `LabelTable.addFile`（Symbols.kt:573-578）的 defIndex 分配面（loadOrder × 文件内行序）
    // 同源。此处**不得**再按 relpath 码元序重排——那会把「同层文件先于子目录」的 DFS 序改成
    // 全路径 Unicode 序（如 `dir/z.erb` 与 `dir/a/b.erb` 次序反转），正是 D1/D2 源 collect 序
    // 与基线 def_index 序在序位 11 起分叉的疑似根因。测试构建的 walk 是朴素 read_dir
    // （合成单文件夹具），保留序数排序以稳；release 严格序由 R9-A fail-closed 冻结键钉死。
    #[cfg(test)]
    files.sort_by(|a, b| rel_of(root, a).cmp(&rel_of(root, b)));
    tm.lap("walk+sort");
    // 用户方法名全集（Kotlin `SymbolTable.methods`，`ParseSupport.kt:157-159/183`）：语句层分派
    // 在 `StmtParser` 构造时就要拿到，而 `@标签` 跨文件前向引用，故先做一次只读预扫。
    // 口径严格对齐 Kotlin 装载期 `CorpusScan`（`CorpusScan.kt:157-186`）：只有 `@标签` 块内出现
    // `#FUNCTION`/`#FUNCTIONS`/`#FUNCTIONF` 声明的名字才进 `methods`；普通用户函数标签（无
    // `#FUNCTION`）绝不能进——否则语句位裸调用会被误判成 METHOD（全量对拍曾因此少覆盖 3,887 条）。
    // 预扫字节**不再另存一份**（PERF-12/13 第 2 轮）：进程级 `corpus_cache` 已持有整棵
    // 语料，预扫与解析都从它零拷贝借用；未命中（缓存关闭/键不匹配）自动回退 `fs::read`。

    let mut user_methods: BTreeSet<String> = BTreeSet::new();
    // 用户函数返回型（Kotlin `CorpusScan.kt:169-186` 的 `funcTypes`）：`#FUNCTIONS` → STR、
    // `#FUNCTIONF` → FLOAT、`#FUNCTION` → INT。语句层符号器靠它判 CALL 实参类型 ——
    // 缺表时 `%USER_STR(...)%` / `USER_STR(A) + "…"` 全被折成 INT 而报类型错（CALL 族主力缺口）。
    // 与 `user_methods` 不同，这张表**恒收集**（不随 `enable_user_methods` 开关走：它只影响
    // 表达式类型判定，不参与「裸名是否 METHOD」的语句分派，口径见 `expr.rs` 的 `with_user_funcs`）。
    let mut user_funcs: BTreeMap<String, OperandType> = BTreeMap::new();
    // 调用点缺省实参补位表（`callDefaults`，`ErbProgramCompiler.kt:2123-2140` 的输入）：
    // 名字大写 → 与形参等长的默认值位，值必须是**可注入字面量**（见 [`injectable_default`]）。
    // 语言侧在 AST 落池前补位（`padRuntimeCalls`，`:2307-2420`），Rust 侧落池漏斗拿不到
    // `Calls`/`DeclTypes`（`lower_node` 只有 `cb/e/line`），故补位前移到解析期，表在装载期
    // 预扫 —— 这是唯一不翻 `lower_node`/`build_stmt` 七十余处签名的落点。
    // 只收**用户函数**（`#FUNCTION[S/F]` 声明，非 FLOAT）：内建函数没有 `defaults` 概念，
    // 浮点默认值编译期注入会抛求值异常（`ErbProgramCompiler.kt:2117-2121`）。
    let mut prescan_defaults: BTreeMap<String, Vec<Option<Expr>>> = BTreeMap::new();
    // 全局 `#DIM/#DIMS/#DIMF` 声明（ERH 作用域）：预扫默认值折叠常量名要它，主循环后面
    // 的 `loose` 也要它，故提到最前面只扫一次。
    let gdecls = scan_decl_types_cached(root);
    tm.lap("decl-scan");
    if jobs <= 1 {
        // 老代码路径：逐文件串行预扫（与并行化前逐字节一致）。
        for f in &files {
            let Ok(bytes) = crate::corpus_cache::read_cow(f) else { continue };
            let local = prescan_one_file(&bytes, enable_user_methods, cfg);
            merge_prescan_local(&mut user_methods, &mut user_funcs, &mut prescan_defaults, &local);
        }
    } else {
        // PERF-08（任务预留路径「prescan 也可并行，必须按序回放」）：worker 只做**单文件**
        // 纯文本扫描（`prescan_one_file` 无任何全局/线程局部依赖——串行版此时也未装 SIGS），
        // 跨文件的同名裁决全部留给下方合并循环按 relpath 装载序**回放**：
        // `user_funcs` 先到者胜 / `prescan_defaults` 长者胜、平局先到（审计死结论④：两处
        // 裁决都吃装载序），合并按序重放 ⇒ 与串行逐字节一致。读失败的文件跳过（= 串行
        // `let Ok(bytes) = … else { continue }`），由 zip 对位保证。
        let per_file: Vec<Option<PrescanLocal>> = crate::pipeline::map_preserving_order(
            &files,
            jobs,
            |_| (),
            |_, f| {
                Ok(crate::corpus_cache::read_cow(f)
                    .ok()
                    .map(|bytes| prescan_one_file(&bytes, enable_user_methods, cfg)))
            },
        )?;
        for item in per_file.into_iter().flatten() {
            let local = item;
            merge_prescan_local(&mut user_methods, &mut user_funcs, &mut prescan_defaults, &local);
        }
    }
    // 默认值折叠：解析期只认可注入字面量（整数/串字面量、折得开的整数常量名），其余位 `None`。
    // 折不开的位不参与补位边界（Kotlin `injectable(i)` 同口径，`ErbProgramCompiler.kt:2128`）。
    for row in prescan_defaults.values_mut() {
        for d in row.iter_mut() {
            *d = d.as_ref().and_then(|e| injectable_default(e, &gdecls));
        }
    }
    prescan_defaults.retain(|_, row| row.iter().any(|d| d.is_some()));
    // 函数名与返回型同名过滤：FLOAT 方法在装载期已被排除，这里再兜一次（表由预扫独立维护）。
    prescan_defaults.retain(|k, _| !matches!(user_funcs.get(k), Some(OperandType::Float)));
    tm.lap("prescan");

    // ---- PERF-13：解析缓存的环境摘要（在任何全局表被 move 进 `loose` 之前算）----
    //
    // 解析是「本文件字节 + 以下全局表」的纯函数（`parse_one_file` 的纯函数纪律）：词法器
    // 配置 / 改名表 / 用户函数返回型 / 缺省实参补位表 / 用户方法表 / 全局 `#DIM` 声明，
    // 加上随仓函数码表与指令表（`include_str!` 编译期嵌入 ⇒ 换了表就等于换了二进制）。
    // 任一项变 ⇒ 摘要变 ⇒ 整张缓存作废、全量重解析；因此不会出现「符号层改了却复用旧解析」。
    let rename = load_rename_dic(root);
    let parse_digest = {
        let mut g = String::with_capacity(1 << 20);
        // v5：语句族补齐（BAR / BARL / CALLTRAIN / ADDSPCHARA / ASSERT / STRLEN /
        // PRINT_PALAM / ONEINPUT(S)）改了 InstructionStmt 的分派面 —— `Unit::stmts[].body`
        // 的形状随本仓代码变，故缓存版本必须跟着前进（本棒实测踩过：只改分派不升版本，
        // 旧缓存会把「已支持」的语句继续当 unsupported 复用）。
        g.push_str("erbcc-parse-v5\0");
        // 更进一步：分派面源码本身进摘要。语句族/参数构造集中在下面这几份文件里，
        // 任何一处改动都必须让整张缓存作废 —— 靠人工升版本号迟早再踩一次。
        //
        // **新增分派面源码必须加进这份哈希**：凡是要改 `Unit::stmts[].body`（语句 → 参数体/发射体）
        // 或 `Unit::defaults` / `arity`、影响 `Expr` 解析结果的模块，都要在这里登记一行
        // `include_str!("xxx.rs")`；漏登记 ⇒ 改了分派而摘要不变 ⇒ 旧缓存继续复用旧解析结果，
        // 表现为「代码明明改了、产物一字节没变」（本轮 BAR / ASSERT / ONEINPUT(S) 连续踩三次）。
        // 已登记：语句层/发射层（family）、参数构造（args/instr_args/instr_noarg）、语句分派表（stmt）。
        for src in [
            include_str!("family.rs"),
            include_str!("args.rs"),
            include_str!("instr_args.rs"),
            include_str!("instr_noarg.rs"),
            include_str!("stmt.rs"),
        ] {
            g.push_str(src);
            g.push('\0');
        }
        g.push_str(&format!(
            "cfg={cfg:?}\0rename={rename:?}\0emit_methods={emit_methods}\0enable_methods={enable_user_methods}\0"
        ));
        for (k, ty) in &user_funcs {
            g.push_str(k);
            g.push('\0');
            g.push(ty.tag());
            g.push('\0');
        }
        for (k, row) in &prescan_defaults {
            g.push_str(k);
            g.push('\0');
            for d in row {
                match d {
                    Some(e) => g.push_str(&e.describe()),
                    None => g.push('-'),
                }
                g.push('|');
            }
            g.push('\0');
        }
        for k in &user_methods {
            g.push_str(k);
            g.push('\0');
        }
        let mut decls = gdecls.decls();
        decls.sort_by(|a, b| a.0.cmp(&b.0));
        for (k, ty, dim, ch_data, konst) in &decls {
            g.push_str(&format!("{k}:{ty:?}:{dim}:{ch_data}:{konst}\0"));
        }
        g.push_str(include_str!("../tests/data/funcodes.tsv"));
        g.push('\0');
        g.push_str(include_str!("../tests/data/opcodes.tsv"));
        crate::types::sha256_hex(g.as_bytes())
    };
    // 供下游内容寻址缓存（probe 的 maxArgc）拼环境键：解析摘要本身不含发射表，另行拼接。
    let _ = LAST_PARSE_DIGEST.set(parse_digest.clone());
    // 全局 `#DIM/#DIMS/#DIMF`（ERH 作用域）注入语句层符号器：宽松档原本只有内建变量表，
    // 未知变量一律折成 1 维 INT（`expr.rs` 的 `resolve_variable` 兜底），于是 `X:i:j` 被判
    // 「变量 X 的下标过多」、`#DIMS` 变量被当 INT 参与算术而报「数值型 + 字符串型」。
    // 声明口径与 Kotlin 预扫描同源（`CorpusScan.kt:188-254` / `UserDefinedVariableData.cs:437`）。
    // 函数私有声明随后用 `with_local_decls` 覆盖同名（原版作用域「私有优先」）。
    // 档位门控的追加放行集：语料内**全部**用户函数名（Kotlin `CorpusCompile.kt:610-613` 的
    // `scan.funcTypes.keys`）。`user_funcs` 在下面 `loose` 里被 `into_iter()` 吃掉，故先留名。
    let user_func_names: BTreeSet<String> = user_funcs.keys().cloned().collect();
    let loose = {
        let g = gdecls.decls();
        let base = if g.is_empty() {
            LooseTables::from_tables(funcs)
        } else {
            LooseTables::from_tables(funcs).with_decls_konst(&g)
        };
        let base = if user_funcs.is_empty() {
            base
        } else {
            let uf: Vec<(String, OperandType)> = user_funcs.into_iter().collect();
            base.with_user_funcs(&uf)
        };
        // 缺省实参补位表：解析期 `function_call` 用它把省略位补成默认值字面量。
        if prescan_defaults.is_empty() {
            base
        } else {
            base.with_call_defaults(&prescan_defaults)
        }
    };
    // 函数头签名表（#FUNCTION* 的返回类型）：%USERFUNC(實參)% 一类 FORM 表达式位的类型闸
    // 要它才能判出「这个用户方法返回 STRING」。语义 = PatchSourceResolver（PatchCompiler.kt:322-364）。
    // 只扫 .erb（语料里 .erh 的 #FUNCTION* 声明数 = 0，form-call 实测），复用上面已读的字节，不二次读盘。
    // PERF-08：表体一次性建成 `Arc<FuncSigs>` —— 主线程装一份，`jobs > 1` 时每个 worker
    // 起手用 `install_shared` 装**同源**一份（thread_local 对新线程不可见，不装则用户函数
    // 返回型整表失效、CALL 族成片折 INT）。
    let sigs_arc = std::sync::Arc::new(crate::form_call::scan_paths(root, &files));
    let _sigs = crate::form_call::install_shared(std::sync::Arc::clone(&sigs_arc));
    // IF 条件族历史上与默认符号器分叉（只带全局声明的另一份表）；统一成一张表后这里只是别名。
    let loose_g = loose.clone();
    let parser = if enable_user_methods {
        StmtParser::new(funcs)
            .with_lexer_config(cfg.clone())
            .with_user_methods(&user_methods)
            .with_head_extras(&user_func_names)
    } else {
        StmtParser::new(funcs)
            .with_lexer_config(cfg.clone())
            .with_head_extras(&user_func_names)
    };
    tm.lap("setup");
    // ---- PERF-13：内容寻址 parse 缓存（命中 = 该文件 sha 与全局摘要都对上）----
    // 缺省**开**（2026-12-08 内存砖之后）：`SArg` / `SStmt` 收窄把 units 常驻从 2.0 GB 压到
    // 1.2 GB 一带，缓存装载 + 32 片写回的额外占用不再顶到系统提交墙；命中档实测
    // 全量墙钟 20.3 s vs 无缓存 23.0 s（同机同负载），峰值工作集两者都在 6.3–7.1 GB
    // （大头是 pack 映射与 400 MB 产物写盘的页缓存，不是 units）。
    // 仍保留 `ERBCC_PARSE_CACHE=0` 逃生门：内存更紧的机器或对拍取证时可显式关掉。
    // 开了 `--engine-report` 的收集（`engine_report::armed()`）时**强制关缓存**：缓存命中
    // 的文件不再进 `parse_one_file`，行首门控的命中就收集不到 —— 报告会静默少报
    // `unknownCommands`（假报告比没有更糟）。代价是命中档那 ~12% 墙钟（20.3 s vs 23.0 s，
    // 见下），只在真写报告时付。
    let cache_on = std::env::var("ERBCC_PARSE_CACHE").map_or(true, |v| v != "0")
        && !crate::engine_report::armed();
    let cache_dir = crate::corpus_cache::cache_dir(root);
    let mut pcache = if cache_on {
        Some(crate::parse_cache::ParseCache::load(&cache_dir, &parse_digest, jobs))
    } else {
        None
    };
    let rels: Vec<String> = files.iter().map(|f| rel_of(root, f)).collect();
    // 文件 sha 直接用语料缓存的读入期结果（未开缓存/未命中才为空 ⇒ 该文件按未命中处理）。
    let shas: Vec<String> = files
        .iter()
        .map(|f| crate::corpus_cache::bytes_and_sha(f).map(|(_, s)| s.to_string()).unwrap_or_default())
        .collect();
    let mut slots: Vec<Option<Vec<Unit>>> = Vec::with_capacity(files.len());
    let mut hits = 0usize;
    for (i, rel) in rels.iter().enumerate() {
        let got = pcache.as_mut().and_then(|c| c.take(rel, &shas[i]));
        if got.is_some() {
            hits += 1;
        }
        slots.push(got);
    }
    tm.lap("parse-cache");
    let miss_idx: Vec<usize> = (0..files.len()).filter(|&i| slots[i].is_none()).collect();
    if !miss_idx.is_empty() {
        let miss_files: Vec<&PathBuf> = miss_idx.iter().map(|&i| &files[i]).collect();
        // 只解析未命中的文件；调度/装载序回放与旧版同源（`pipeline` 按传入下标序）。
        let parsed = crate::pipeline::map_preserving_order(
            &miss_files,
            jobs,
            {
                let sigs = std::sync::Arc::clone(&sigs_arc);
                move |_| crate::form_call::install_shared(std::sync::Arc::clone(&sigs))
            },
            |_, f| {
                let bytes = crate::corpus_cache::read_cow(f)
                    .map_err(|e| format!("读 {} 失败: {e}", rel_of(root, f)))?;
                parse_one_file(root, f, &bytes, &rename, &parser, &loose, &loose_g, funcs, ops, cfg, emit_methods)
            },
        )?;
        for (k, us) in parsed.into_iter().enumerate() {
            slots[miss_idx[k]] = Some(us);
        }
    }
    tm.lap("parse+lower");
    // 落盘：仅在**有未命中**时重写（全命中不产生一次 200 MB 级序列化）；借用式序列化，
    // 不为写缓存深拷贝 3.3 M 条语句。
    if cache_on && !miss_idx.is_empty() {
        let entries: Vec<(&str, &str, &[Unit])> = rels
            .iter()
            .enumerate()
            .filter_map(|(i, rel)| {
                let units = slots[i].as_ref()?;
                if shas[i].is_empty() {
                    return None;
                }
                Some((rel.as_str(), shas[i].as_str(), units.as_slice()))
            })
            .collect();
        // 只重写被改到的分片：单文件改动的缓存写回 ≈ 20 MB，不是 644 MB。
        let mut dirty: Vec<usize> = miss_idx.iter().map(|&i| crate::parse_cache::chunk_of(i)).collect();
        dirty.sort_unstable();
        dirty.dedup();
        crate::parse_cache::store(&cache_dir, &parse_digest, &entries, &dirty);
        tm.lap("parse-cache-store");
        if std::env::var("ERBCC_TIMING").map(|v| v == "1").unwrap_or(false) {
            eprintln!("[erbcc-timing] parse-cache hits={hits}/{} dirty_shards={}", files.len(), dirty.len());
        }
    }
    let mut all: Vec<Unit> = Vec::new();
    all.extend(slots.into_iter().flatten().flatten());
    if tm.is_on() {
        tm.report();
        // 规模读数与耗时同批打，避免「耗时对不上规模」的对账来回。
        let stmts: usize = all.iter().map(|u| u.stmts.len()).sum();
        eprintln!(
            "[erbcc-timing] label=collect-scale files={} units={} stmts={}",
            files.len(),
            all.len(),
            stmts
        );
    }
    // 形参默认值的**位置口径**只有一处来源：`new_unit_at`（见那里的 KDoc）。此处不再改写
    // `u.defaults` —— 同名多处定义时两表的胜者判据不同（`Calls::from_units` = 先到者胜；
    // 预扫 = 长者胜/平局先到），覆盖会换掉 `Calls::defaults` 里的选行：eraTW 红线实测
    // `@COLOR_LINE`（`_Design.erb:226` 的 `指定カラー = C_GRAY` 顶掉
    // `UI_Components_&_Tables.ERB:1707` 的 `L_BASE_C = -1`）与 `@HEART`（2 参退 1 参 ⇒
    // 帧临时基址 2→1、全语料 −102 条指令）都是这么被打破的。
    Ok(all)
}


/// 单文件 prescan 的**局部**产出（PERF-08 并行抽出）。
///
/// 跨文件的同名裁决（`user_funcs` 先到者胜 / `prescan_defaults` 长者胜、平局先到，
/// 审计死结论④）**不**在这里发生——局部表内只做文件内的同谓词折叠，跨文件合并由
/// [`merge_prescan_local`] 按 relpath 装载序回放，与串行逐字节一致。
struct PrescanLocal {
    user_funcs: BTreeMap<String, OperandType>,
    /// 未折叠的形参默认值（折叠 [`injectable_default`] 在合并后统一做——串行版同序）。
    defaults: BTreeMap<String, Vec<Option<Expr>>>,
    methods: BTreeSet<String>,
}

/// 单文件 prescan（`@标签` / `#FUNCTION*` 行扫描，原 family.rs prescan 循环体的抽出）。
///
/// 纯函数纪律：无任何全局/线程局部状态依赖（`default_of_param` 是纯文本处理——串行版
/// 预扫时 SIGS 也尚未安装，行为同源）；worker 可安全并发。
fn prescan_one_file(bytes: &[u8], enable_user_methods: bool, cfg: &LexerConfig) -> PrescanLocal {
    let mut out = PrescanLocal {
        user_funcs: BTreeMap::new(),
        defaults: BTreeMap::new(),
        methods: BTreeSet::new(),
    };
    let mut cur_label: Option<String> = None;
    let mut declared = false;
    // 首行 BOM 先剥（`form_call::strip_bom` 是这条规则的单一出处）：带 BOM 的 .erb
    // 首行 trim 后仍是 U+FEFF + @标签，`strip_prefix('@')` 失配 ⇒ 该标签的 #FUNCTION*
    // 不进 user_funcs / methods，调用点返回型折 INT。
    let prescan = String::from_utf8_lossy(bytes);
    // 当前标签行解析出的形参默认值（随 `@label` 刷新，命中 `#FUNCTION*` 时收下）。
    let mut pending_defaults: Vec<Option<Expr>> = Vec::new();
    for (line_no, line) in crate::form_call::strip_bom(&prescan).lines().enumerate() {
        let t = line.trim();
        if let Some(rest) = t.strip_prefix('@') {
            // 与 CorpusScan.kt:157 同：`@"..."` FORM 串不是函数标签；首字符须字母/下划线。
            let first = rest.chars().next();
            if matches!(first, Some(c) if c.is_alphabetic() || c == '_') {
                let name: String = rest
                    .chars()
                    .take_while(|c| c.is_alphanumeric() || *c == '_')
                    .collect();
                // 形参默认值挂在**标签行**上（`@SPTALK,CID,表情=""` / `@F(A = 1)`），
                // 不在 `#FUNCTION` 行 —— 与 Kotlin `LineParser` 取 `ParamDefault` 同源。
                let after: String = rest.chars().skip(name.chars().count()).collect();
                // 默认值字面量的位置：Kotlin 用整行真实 token 位置（行号 0 基、列 0 基字符
                // 下标，含缩进）。本扫描在去 BOM 的整文件文本上做，故可按字符偏移还原。
                let lead = line.chars().take_while(|c| c.is_whitespace()).count() as i32;
                let after_col = lead + 1 + name.chars().count() as i32;
                let after_trim = after.trim_start();
                let body_start =
                    (after.chars().count() - after_trim.chars().count()) as i32 + 1;
                pending_defaults = param_body(&after)
                    .map(|b| {
                        split_top_level_segments_offsets(&b)
                            .into_iter()
                            // 尾逗号产生的空段不是形参（`arity` 同口径），否则 `u.defaults`
                            // 比形参多一位 `None` ⇒ `param-defaults` 行尾多一个 `-`。
                            .filter(|(seg, _)| !seg.trim().is_empty())
                            .map(|(seg, off)| {
                                let seg_lead = (seg.chars().count()
                                    - seg.trim_start().chars().count())
                                    as i32;
                                default_of_param(
                                    seg.trim(),
                                    line_no as i32,
                                    after_col + body_start + off as i32 + seg_lead,
                                )
                            })
                            .collect()
                    })
                    .unwrap_or_default();
                // 缺省实参表按**标签头**收，不看有没有 `#FUNCTION` 声明：
                // Kotlin `CorpusCompile.kt:1098-1104` 的 `CallDefaultsCollector` 遍历**全部**
                // unit（`callDefaults.add(u.def.key, s.paramDefaults)`），而本侧原先只在
                // `#FUNCTION*` 分支里落表 ⇒ 裸标签（如 eratohoymaem `@acquire_nickname(chara,
                // index, type = nickname_type_normal)`，无 `#FUNCTION`）的缺省位不补，
                // `CALL acquire_nickname(TARGET, 0)` 少垫一位实参（实测 19 个函数共 -126 条指令）。
                if !pending_defaults.is_empty() {
                    // 同一条宏展开规则也要落在**解析期**缺省表上（FORM 子词里的 `has_nickname(TARGET)`
                    // 补位发生在解析期，不只发射期）。
                    expand_default_row(&mut pending_defaults, line_no as i32, cfg);
                    let key = name.to_uppercase();
                    let better = match out.defaults.get(&key) {
                        Some(old) => pending_defaults.len() > old.len(),
                        None => true,
                    };
                    if better {
                        out.defaults.insert(key, pending_defaults.clone());
                    }
                }
                cur_label = if name.len() >= 2 && !name.chars().next().unwrap().is_ascii_digit() {
                    Some(name)
                } else {
                    None
                };
                declared = false;
            } else if first != Some('"') {
                // `@` 行恒开新块（C# `LogicalLineParser.cs:322-329` / :351 `new FunctionLabelLine`）：
                // 标签名拿不出来时也清掉上一个标签，别让后续 `#FUNCTION*` 回挂到前一个函数。
                cur_label = None;
                declared = false;
            }
        } else if t.starts_with('#') {
            let body = t[1..].trim();
            let kw: String = body
                .chars()
                .take_while(|c| !c.is_whitespace())
                .collect::<String>()
                .to_uppercase();
            if matches!(kw.as_str(), "FUNCTION" | "FUNCTIONS" | "FUNCTIONF") {
                if let Some(label) = &cur_label {
                    if !declared {
                        // 4.981 fork `LogicalLineParser.cs:173-180`：三类声明决定方法返回型；
                        // 同一标签重复声明「先到者胜」（`or_insert`，同 C# :151-166 的丢弃）。
                        let ty = match kw.as_str() {
                            "FUNCTIONS" => OperandType::Str,
                            "FUNCTIONF" => OperandType::Float,
                            _ => OperandType::Int,
                        };
                        out.user_funcs.entry(label.to_uppercase()).or_insert(ty);
                        // 默认值表只收非 FLOAT 的用户函数；同名多次定义取**更长**的形参表
                        // （Kotlin 侧 `callDefaults` 按函数名索引，重定义时后到者覆盖，
                        //  这里取更长一版等价于「后到者的完整形参表」）。
                        if ty != OperandType::Float && !pending_defaults.is_empty() {
                            let key = label.to_uppercase();
                            let better = match out.defaults.get(&key) {
                                Some(old) => pending_defaults.len() > old.len(),
                                None => true,
                            };
                            if better {
                                out.defaults.insert(key, pending_defaults.clone());
                            }
                        }
                        if enable_user_methods {
                            out.methods.insert(label.to_uppercase());
                        }
                        declared = true;
                    }
                }
            }
        }
    }
    out
}

/// 局部 prescan 表按**装载序**回放进全局表（先到者胜 / 长者胜平局先到的裁决在此重现，
/// 与串行逐文件处理同序同谓词——审计死结论④的合并面）。
fn merge_prescan_local(
    user_methods: &mut BTreeSet<String>,
    user_funcs: &mut BTreeMap<String, OperandType>,
    prescan_defaults: &mut BTreeMap<String, Vec<Option<Expr>>>,
    local: &PrescanLocal,
) {
    for (k, ty) in &local.user_funcs {
        user_funcs.entry(k.clone()).or_insert(*ty);
    }
    for (k, row) in &local.defaults {
        let better = match prescan_defaults.get(k) {
            Some(old) => row.len() > old.len(),
            None => true,
        };
        if better {
            prescan_defaults.insert(k.clone(), row.clone());
        }
    }
    user_methods.extend(local.methods.iter().cloned());
}

// ---------------------------------------------------------------------------
// 作用域私有变量声明（VARI / VARS）—— 装载相位预扫描 + 单行解析
// ---------------------------------------------------------------------------

/// 取首个**顶层** `=` 切分（引号 / 括号内的 `=` 不算）—— `LineParser.splitTopLevelEquals`
/// （`LineParser.kt:545-567`）的逐字移植。
///
/// 返回「声明头」与「`=` 之后原文」；无顶层 `=`（或先撞上顶层 `;` 注释）时初值为 `None`。
/// 判定顺序与 Kotlin 的 `when` 分支序**同**：`"` 恒先切换引号状态（引号内外的 `"` 都切换），
/// 引号内不数括号；`==` / `<=` / `>=` / `!=` 不当作赋值符；`;` 只在括号外（且必在引号外）
/// 截断。
fn split_top_level_equals(text: &str) -> (String, Option<String>) {
    let chars: Vec<char> = text.chars().collect();
    let mut quote = false;
    let mut paren: i32 = 0;
    let mut i = 0usize;
    while i < chars.len() {
        let c = chars[i];
        if c == '"' {
            quote = !quote;
        } else if quote {
            // 引号内：括号与 `;` 都不生效。
        } else if c == '(' || c == '[' {
            paren += 1;
        } else if c == ')' || c == ']' {
            paren -= 1;
        } else if c == '=' && paren == 0 {
            // 排除 `==` / `<=` / `>=` / `!=`：前一个字符是运算符符号，或后一个字符是 `=`。
            let prev = if i > 0 { chars[i - 1] } else { ' ' };
            let next = if i + 1 < chars.len() { chars[i + 1] } else { ' ' };
            if !matches!(prev, '=' | '<' | '>' | '!') && next != '=' {
                return (chars[..i].iter().collect(), Some(chars[i + 1..].iter().collect()));
            }
        } else if c == ';' && paren == 0 {
            return (chars[..i].iter().collect(), None);
        }
        i += 1;
    }
    (text.to_string(), None)
}

/// 取首尾半角引号之间的正文（`LineParser.extractQuoted`，`LineParser.kt:569-574`）。
///
/// 只做「首个 `"` 到最后一个 `"`」切片，**不**还原转义（原版 `StrAsignArgument.value` 收的
/// 就是这段原文）；没有任何引号、或只有一个引号（`last <= first`）时 `None`。
/// `""`（空串字面量）落到 `Some("")` —— 与原版 `b <= a` 的取反同口径（两个引号下标 0/1，
/// `1 <= 0` 不成立 ⇒ 返回 `substring(1, 1)` = 空串，**不是** null）。
fn extract_quoted(text: &str) -> Option<String> {
    let a = text.find('"')?;
    let b = text.rfind('"')?;
    if b <= a {
        return None;
    }
    Some(text[a + 1..b].to_string())
}

/// `VARI` / `VARS` 一行的解析结果（`LineParser.parseVarDecl`，`LineParser.kt:470-519`）。
///
/// 三个字段分别喂两处消费面：
/// - `name` / `dim` → 私有变量表（`declarePrivateVariable`，:499-505）；
/// - `name` / `lengths` / `init` → 参数记录（`IntAsignArgument` / `StrAsignArgument`，:511-517）。
#[derive(Debug, Clone)]
struct VarDeclParts {
    /// 语句码名（`VARI` / `VARS`，规范大写）。
    code: String,
    /// 变量名原文（只 `trim`，不归一大小写 —— 基线 `VarRef` 用声明处大小写）。
    name: String,
    /// 参数记录里的长度列：**无维时替身 `[1]`**、带维时逐项（:480-491）。
    lengths: Vec<i32>,
    /// 私有变量表的维数 = `lengths.len().coerceIn(1,3)`（:492-505）。
    dim: i32,
    /// 是否写了维度 —— 写了就丢掉 `=` 之后的初值（:506-510 的 `effInit`）。
    has_dims: bool,
    /// `=` 之后的原文（顶层 `=`；没有则 `None`）。
    init: Option<String>,
}

/// `VARI` / `VARS` 记录 → `VarDeclParts`。名字 / 长度不合法（原版 `CodeEE`）时 `None`。
fn parse_var_decl_record(rec: &crate::stmt::StmtRecord) -> Option<VarDeclParts> {
    let code = rec.code.to_uppercase();
    if code != "VARI" && code != "VARS" {
        return None;
    }
    let (head, init) = split_top_level_equals(rec.arg_text.as_str());
    let segs: Vec<&str> = head.split(',').collect();
    let name = segs[0].trim().to_string();
    if name.is_empty() {
        return None;
    }
    let mut lengths: Vec<i32> = Vec::new();
    let has_dims = segs.len() > 1;
    if has_dims {
        for s in &segs[1..] {
            // 原版 `toIntOrNull() ?: throw StmtParseException`：非整数长度整行作废。
            lengths.push(s.trim().parse::<i32>().ok()?);
        }
    } else {
        lengths.push(1);
    }
    let dim = (lengths.len() as i32).clamp(1, 3);
    Some(VarDeclParts { code, name, lengths, dim, has_dims, init })
}

/// 预扫描侧的 `VARI`/`VARS` 收集（`CorpusScan.parseScopedVarDecl`，`CorpusScan.kt:310-330`）。
///
/// **与语句侧不同源**：这里是原版的「字面切分」—— 先 `;` 截断、再 `=` 截断、按 `,` 盲切，
/// 不认引号与括号（`LineParser` 侧的 `splitTopLevelEquals` 才认）。两处必须各自照抄，
/// 否则「预扫描登记了但语句解析失败」或反之会让私有表与语句池各有一套事实。
///
/// 返回 `(名原文, 类型, 维数)`；类型 = `VARS`→STR / `VARI`→INT，维数 = 长度个数 clamp(1,3)。
fn parse_scoped_var_decl(content: &str) -> Option<(String, OperandType, i32)> {
    let ident: String =
        content.chars().take_while(|c| c.is_alphanumeric() || *c == '_').collect();
    let kw = ident.to_uppercase();
    if kw != "VARI" && kw != "VARS" {
        return None;
    }
    let ty = if kw == "VARS" { OperandType::Str } else { OperandType::Int };
    let arg = &content[ident.len()..];
    let head = arg.split(';').next().unwrap_or("").split('=').next().unwrap_or("");
    let segs: Vec<&str> = head.split(',').collect();
    let name = segs[0].trim().to_string();
    if name.is_empty() {
        return None;
    }
    let mut n = 1usize;
    if segs.len() > 1 {
        for s in &segs[1..] {
            // 长度非整数 ⇒ 该行在切片侧必然 StmtParseException，预扫描不替它登记半截结果。
            s.trim().parse::<i32>().ok()?;
            n += 1;
        }
    }
    Some((name, ty, (n as i32).clamp(1, 3)))
}

/// 单文件 `VARI`/`VARS` 装载相位预扫描（`CorpusScan.kt:258-276`）。
///
/// 原版在**装载期**扫到声明行就 `parentLine.AddPrivateVariable`，而函数体行的实参解析被推到
/// 整文件扫描之后（`ErbLoader.cs:514-521`）⇒ 声明对**整个函数体**可见、与书写位置无关。
/// 只登记「本行之后」会把先引用后声明的行判成未定义标识符（eraFL `EQUIP/_FUNCTION_WEAPON.ERB`
/// 的 `VARS STR_GENRE` 之后整片 `STR_GENRE '= …`）。
///
/// 键 = 标签**逻辑行**的物理行号，与 `parse_one_file` 建 `Unit` 时用的 `line.line_no` 同源
/// （读同一个 `LogicalLineReader`、同一份 `lines`），故查表不会错位。同一函数体内**重名先到者胜**
/// （`AddPrivateVariable` 对已存在的键返回 false，`FunctionLabelLine.cs:98-111`；
/// `CorpusScan.kt:273` 的 `getOrPut` 即此口径）。
fn prescan_scoped_vars(
    lines: &[String],
    rel: &str,
    cfg: &LexerConfig,
) -> HashMap<i32, Vec<(String, OperandType, i32)>> {
    let mut out: HashMap<i32, Vec<(String, OperandType, i32)>> = HashMap::new();
    let mut seen: HashMap<i32, HashSet<String>> = HashMap::new();
    // 预扫描必须与解析遍用**同一台读取器**（同一份 cfg / 同一空宏表），否则 `{}` 续行、
    // 预处理区间与行号会各走一套。
    let mut reader = LogicalLineReader::with_config(lines.to_vec(), rel, cfg.clone(), Vec::new());
    let mut cur: Option<i32> = None;
    loop {
        let line = match reader.read_logical_line() {
            Ok(Some(l)) => l,
            Ok(None) => break,
            // 读取错误在原版是装载期失败；预扫描不负责报错（解析遍会原样复现同一条错误）。
            Err(_) => break,
        };
        match line.kind {
            LineKind::FunctionLabel => cur = Some(line.line_no),
            LineKind::Code => {
                let Some(def) = cur else { continue };
                let Some((raw_name, ty, dim)) = parse_scoped_var_decl(&line.content) else {
                    continue;
                };
                if seen.entry(def).or_default().insert(raw_name.to_uppercase()) {
                    out.entry(def).or_default().push((raw_name, ty, dim));
                }
            }
            _ => {}
        }
    }
    out
}

/// 单文件 parse+lower（PERF-08 抽出）：读行 → rename 替换 → 逻辑行 → 语句/表达式 → AST 降级。
///
/// 纯函数纪律（审计 §2-③ 的并行前提）：只依赖「本文件字节 + 只读表」——`bytes`/
/// `rename`/`parser`/`loose`/`loose_g`/`funcs`/`ops`/`cfg` 全部 `&` 只读共享，函数局部状态
/// （`cur`/`local_decls`/`loose_cur` 等）不出本文件，产物 `Vec<Unit>` owned 可跨线程移动。
/// 串行与并行两条路径共用本函数，保证 `--jobs 1` 与 `--jobs N` 语义逐字节一致。
fn parse_one_file(
    root: &Path,
    f: &Path,
    bytes: &[u8],
    rename: &[(String, String)],
    parser: &StmtParser,
    loose: &LooseTables,
    loose_g: &LooseTables,
    funcs: &FunctionTables,
    ops: &OpcodeTable,
    cfg: &LexerConfig,
    emit_methods: bool,
) -> Result<Vec<Unit>, String> {
    let rel = rel_of(root, f);
    // `--engine-report` 的文件维度（线程局部；见 `engine_report::enter_file` 的 KDoc）。
    // 关闭态只是一次 `RefCell` 写入 + 一次恢复，与解析成本相比可忽略。
    let _file_scope = crate::engine_report::enter_file(&rel);
    let mut all: Vec<Unit> = Vec::new();
    let mut lines = read_all_lines(bytes);
    if !rename.is_empty() {
        for l in lines.iter_mut() {
            if l.contains("[[") {
                for (k, v) in rename {
                    if l.contains(k.as_str()) {
                        *l = l.replace(k.as_str(), v);
                    }
                }
            }
        }
    }
    // 装载相位预扫描：本文件所有 `VARI`/`VARS` 声明按**定义行**分组（对齐 Kotlin
    // `CorpusScan` 的 `AddPrivateVariable`），使声明对整个函数体可见。必须在
    // `LogicalLineReader` 吃掉 `lines` 之前跑完（它按行 `mem::take`，读完即空）。
    let scoped_vars = prescan_scoped_vars(&lines, &rel, cfg);
    let mut reader = LogicalLineReader::with_config(lines, &rel, cfg.clone(), Vec::new());
    let mut cur: Option<Unit> = None;
    // `#` 行只归属紧跟在标签行之后的位置（原版 `ErbLoader.cs:415-424`：
    // logicalLine2 必须仍是标签行）；`$` 行与普通代码行都会让它失去作用对象。
    let mut sharp_attach = false;
    // 当前函数的私有 `#DIM` 声明（带维数），注入语句层符号器用；`loose_cur` 是它的惰性
    // 物化结果（声明一改就失效重建 —— 语料每函数至多几十条声明，代价可忽略）。
    let mut local_decls: Vec<(String, OperandType, i32, bool)> = Vec::new();
    let mut loose_cur: Option<LooseTables> = None;
    // 同上的「+全局声明」版（仅 IF 族条件用）。
    let mut loose_cur_g: Option<LooseTables> = None;
    // TRY*LIST：`compileTryList`（ErbProgramCompiler.kt:3385-3460）整体消费
    // `opener + FUNC…ENDFUNC`，opener 与块内各行都不入池、不发 marker；只按 FUNC 目标
    // 顺序在**第一条命中**上发 CALL/JUMP/GOTO（tryBit=1）。这里先收目标，ENDFUNC
    // 时挂 instruction-only 的 SStmt（Goto/JumpCall 都不入池），由 emit 期的
    // `known` / `label_names` 判定自然实现「首命中即停」之外的缺失静默（TRY 语义）。
    let mut try_list: Option<(String, Vec<(i32, String, Vec<Option<Expr>>)>)> = None;
    loop {
        let mut line = match reader.read_logical_line() {
            Ok(Some(l)) => l,
            Ok(None) => break,
            Err(e) => return Err(format!("{rel}: {e}")),
        };
        // TRY*LIST 块先行消费：整块不上 push_stmt 的一般分派。
        // 词法预筛：只有行首词形似 `TRY*`（或已在块内）才真正 parse 一遍 ——
        // parse 是 332 万行的热路径，不能给每条普通代码行多付一次。
        {
            let head = line.content.trim_start();
            let tryish = try_list.is_some()
                || (head.len() >= 3 && head.as_bytes()[..3].eq_ignore_ascii_case(b"TRY"));
            if tryish {
                let rec =
                    parser.parse_logical_line(&line.content, line.kind, line.line_no).ok();
                let code = rec.as_ref().map(|r| r.code.as_str()).unwrap_or("");
                if let Some((opener, targets)) = try_list.take() {
                    if code == "ENDFUNC" {
                        if let Some(u) = cur.as_mut() {
                            let body = if opener == "TRYGOTOLIST" {
                                SBody::TryListGoto {
                                    targets: targets
                                        .into_iter()
                                        .map(|(l, name, _)| (l, name))
                                        .collect(),
                                }
                            } else {
                                SBody::TryListCall {
                                    is_jump: opener == "TRYJUMPLIST",
                                    targets,
                                }
                            };
                            u.stmts.push(SStmt {
                                line: line.line_no,
                                raw: format!("{opener} … ENDFUNC"),
                                body: Some(body),
                            });
                        }
                        continue;
                    }
                    let mut targets = targets;
                    if code == "FUNC" {
                        if let Some(r) = rec.as_ref() {
                            if let Ok((name, argv)) =
                                args::call_args_ast(&r.arg_text, line.line_no, loose, cfg)
                            {
                                targets.push((line.line_no, name, argv));
                            }
                        }
                    } else if matches!(
                        code,
                        "TRYCALLLIST" | "TRYJUMPLIST" | "TRYGOTOLIST"
                    ) {
                        // 嵌套 TRY*LIST：Kotlin `compileTryList:3400-3405` 当场抛
                        // CompileException（TRY*LIST 不能嵌套）。fail-closed 同判，
                        // 绝不静默吞块。
                        return Err(format!(
                            "{rel}:{} TRY*LIST 不能嵌套（{} 块内出现 {}，ErbProgramCompiler.kt:3400）",
                            line.line_no, opener, code
                        ));
                    }
                    try_list = Some((opener, targets));
                    continue;
                }
                if matches!(code, "TRYCALLLIST" | "TRYJUMPLIST" | "TRYGOTOLIST") {
                    try_list = Some((code.to_string(), Vec::new()));
                    continue;
                }
            }
        }
        match line.kind {
            LineKind::FunctionLabel => {
                if let Some(u) = cur.take() {
                    all.push(u);
                }
                let mut nu = new_unit_at(&line.content, line.line_no, line.col).with_file(&rel);
                // `#DEFINE` 默认值在词法层已展开口径下折成字面量（见 `expand_unit_defaults`）。
                expand_unit_defaults(&mut nu, cfg);
                cur = Some(nu);
                sharp_attach = true;
                // 新定义的私有表 = 本行 `VARI`/`VARS` 预扫描结果（先到者胜，与
                // `AddPrivateVariable` 同口径）；`#DIM` 声明在下面逐行继续追加。
                local_decls.clear();
                if let Some(vars) = scoped_vars.get(&line.line_no) {
                    local_decls
                        .extend(vars.iter().map(|(n, t, d)| (n.clone(), *t, *d, false)));
                }
                loose_cur = None;
                loose_cur_g = None;
            }
            LineKind::Sharp => {
                if let Some(u) = cur.as_mut() {
                    if sharp_attach {
                        apply_sharp(u, &line.content);
                        // 私有声明同时注入语句层符号器：漏了它，`#DIMS L_CALL` 的
                        // `L_CALL '= "…"` / `TRYCALLSTR L_CALL` 会被判类型不符（d-8b-3）。
                        if let Some(d) = parse_dim_decl_ex(&line.content) {
                            // 私有声明不可能带 CHARADATA（`UserDefinedVariableData.cs:231-233`
                            // 「CHARADATA 不能用于函数内的变量声明」），故这里只取三元组。
                            local_decls.push((d.raw, d.ty, d.dim, d.konst));
                            loose_cur = None;
                            loose_cur_g = None;
                        }
                    }
                }
            }
            LineKind::GotoLabel => {
                sharp_attach = false;
                // d-8b-1：`$标签` 行进语句流（`GotoLabelStmt` 是 Kotlin statements 的一员，
                // `defineLabel` 在编译面消费它）；rec 构造恒 Ok（`parse_logical_line`
                // 对 GotoLabel 直接投影类名，无失败路径）。
                if let Some(u) = cur.as_mut() {
                    if !local_decls.is_empty() && loose_cur.is_none() {
                        loose_cur = Some(loose.with_local_decls_konst(&local_decls));
                        loose_cur_g = Some(loose_g.with_local_decls_konst(&local_decls));
                    }
                    let lt = loose_cur.as_ref().unwrap_or(loose);
                    let lt_g = loose_cur_g.as_ref().unwrap_or(loose_g);
                    let rec = parser.parse_logical_line(&line.content, line.kind, line.line_no);
                    // 逻辑行原文的所有权直接移交给 push_stmt（SStmt.raw 需要 owned String）；
                    // 原先每行一次 `raw.to_string()` 克隆，3.3M 行白复制一遍。
                    let raw = std::mem::take(&mut line.content);
                    match rec {
                        Ok(rec) => push_stmt(u, &rec, raw, line.line_no, lt, lt_g, funcs, ops, cfg, emit_methods),
                        Err(e) => note_parse_failure(u, &e, line.line_no),
                    }
                }
            }
            LineKind::Code => {
                sharp_attach = false;
                let Some(u) = cur.as_mut() else {
                    continue;
                };
                // 语句层解析是纯结构化（不查变量表），故先解析、再登记本行可能带的私有声明、
                // 最后才物化符号器 —— 顺序对齐 Kotlin `parseVarDecl` 内部
                // （先 `declarePrivateVariable`、再返回语句，:499-518）。
                let rec = parser.parse_logical_line(&line.content, line.kind, line.line_no);
                // `VARI`/`VARS` 的**行内**登记：只影响本行之后的语句
                // （整函数可见性由装载相位预扫描 `prescan_scoped_vars` 保证）。同名后定义覆盖
                // 先定义（Kotlin `CompileResolver.declarePrivateVariable` 走 Map 赋值，
                // `CorpusScan.kt:414-423`）。
                if let Ok(r) = &rec {
                    if r.class == "VarDeclStmt" {
                        if let Some(p) = parse_var_decl_record(r) {
                            let ty = if p.code == "VARS" {
                                OperandType::Str
                            } else {
                                OperandType::Int
                            };
                            local_decls.push((p.name, ty, p.dim, false));
                            loose_cur = None;
                            loose_cur_g = None;
                        }
                    }
                }
                if !local_decls.is_empty() && loose_cur.is_none() {
                    loose_cur = Some(loose.with_local_decls_konst(&local_decls));
                    loose_cur_g = Some(loose_g.with_local_decls_konst(&local_decls));
                }
                let lt = loose_cur.as_ref().unwrap_or(loose);
                let lt_g = loose_cur_g.as_ref().unwrap_or(loose_g);
                let raw = std::mem::take(&mut line.content);
                match rec {
                    Ok(rec) => push_stmt(u, &rec, raw, line.line_no, lt, lt_g, funcs, ops, cfg, emit_methods),
                    Err(e) => note_parse_failure(u, &e, line.line_no),
                }
            }
        }
    }
    if let Some(u) = cur.take() {
        all.push(u);
    }
    Ok(all)
}

// R9-A：装载序尺子（ja-JP 冻结键 + fail-closed）。用 `#[path]` 内联登记，避免改动
// 所有权清单未逐字列出的 src/lib.rs；load_order.rs 同时被 tests/load_order_parity.rs
// 以 `#[path]` 方式作为集成测试模块引用（同一源文件，两处编译）。
#[path = "load_order.rs"]
mod load_order;

fn walk(dir: &Path, out: &mut Vec<PathBuf>) {
    walk_ext(dir, out, "erb");
}

/// 生产/发布路径（release 与集成闸）：ja-JP 冻结键序，对齐 Kotlin `getFiles`
/// （同层文件排序 → 同层子目录排序 → 深度优先递归）。`want=="erb"` 时额外复刻
/// `loadOrder` 的 `#` 目录前置（本语料为空，等价）；`"erh"` 走 `erhOrder`；其余走通用
/// `walk_sorted`。缺冻结排序键 = fail-closed 硬错（panic，进程非零退出），绝不静默退回
/// Unicode/序数序。
fn walk_ext_strict(dir: &Path, out: &mut Vec<PathBuf>, want: &str) {
    let result = if want.eq_ignore_ascii_case("erb") {
        load_order::walk_erb(dir)
    } else if want.eq_ignore_ascii_case("erh") {
        load_order::walk_erh(dir)
    } else {
        load_order::walk_sorted(dir, want)
    };
    match result {
        Ok(mut files) => out.append(&mut files),
        Err(e) => panic!("R9-A 装载序 fail-closed（禁止静默退化 Unicode/序数序）：{e}"),
    }
}

/// 遍历入口。
///
/// - **非测试构建（release / family-cmp / 编译产物）**：走 [`walk_ext_strict`]，
///   裸 `fs::read_dir` 的 NTFS 枚举序被彻底替换为可复现的 ja-JP 冻结键序。
/// - **`cargo test --lib` 测试构建**：family 既有单测用合成临时语料（如 `t.ERB`/`t.ERH`），
///   这些名字不在随仓冻结键表（只覆盖真实 4517 语料）内；测试构建退回朴素递归收集，
///   顺序对单文件合成夹具无影响。**严格口径不受此分支影响**：`load_order` 核心的
///   fail-closed 由其自身单测、`tests/load_order_parity.rs` 集成闸、以及
///   [`r9a_load_order_walk_tests`] 里直调 `walk_ext_strict` 的 `should_panic` 测试共同钉死；
///   release 的 family-cmp 复跑也走严格路径（见 R9-A 回报）。
#[cfg(not(test))]
fn walk_ext(dir: &Path, out: &mut Vec<PathBuf>, want: &str) {
    walk_ext_strict(dir, out, want);
}

#[cfg(test)]
fn walk_ext(dir: &Path, out: &mut Vec<PathBuf>, want: &str) {
    walk_ext_naive_for_tests(dir, out, want);
}

/// 仅测试构建：朴素递归收集（R9-A 之前的旧行为），不查冻结键、不做 ja-JP 排序。
#[cfg(test)]
fn walk_ext_naive_for_tests(dir: &Path, out: &mut Vec<PathBuf>, want: &str) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            walk_ext_naive_for_tests(&path, out, want);
            continue;
        }
        let hit = path
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.eq_ignore_ascii_case(want))
            .unwrap_or(false);
        if path.is_file() && hit {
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

#[cfg(test)]
mod r9a_load_order_walk_tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    /// R9-A fail-closed 硬退出：喂一个冻结键表里没有的文件名，生产严格入口
    /// `walk_ext_strict` 必须 panic（构建期工具 panic = 进程非零退出），绝不静默退回
    /// Unicode/序数序。注意 `cargo test --lib` 下 `walk_ext` 本身分流到测试朴素收集，
    /// 故这里直调生产严格函数以钉死 panic 包装。
    #[test]
    #[should_panic(expected = "fail-closed")]
    fn walk_ext_strict_unknown_name_panics_fail_closed() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let root = std::env::temp_dir().join(format!("r9a-fc-{}-{}", std::process::id(), nanos));
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("ZZZ_UNKNOWN_9f3a2b.ERB"), b"").unwrap();
        let mut out = Vec::new();
        // walk_erb → walk_sorted 查不到键 → LoadOrderError → walk_ext_strict panic。
        walk_ext_strict(&root, &mut out, "erb");
    }
}

/// `@NAME` / `@NAME(A, B$)` → [`Unit`]（名大写、形参个数按顶层逗号段数）。
fn new_unit(content: &str, line: i32) -> Unit {
    new_unit_at(content, line, 0)
}

/// [`new_unit`] 的**带列版**：`col` = 逻辑行首字符在物理行里的 0 基字符列（`LogicalLine.col`，
/// 即被剥掉的行首空白个数）。
///
/// 为什么要它：形参默认值折出的 `IntLiteral`/`StrLiteral` 必须带**真实 token 位置**
/// （Kotlin `LineParser` 的 `ParamDefault` 就是这样；实测 `@HAS_PENIS(ARG:0, 貞操保護 = 0)`
/// 的默认值位是 `line=1531, col=25`）。位置是 `Expr` 相等性的一部分 ⇒ 直接决定表达式池里
/// 补位节点能否与已 intern 的同一节点合并（eraFL 实测：(-1,-1) 会让 `IS_ESTRUS`/
/// `HAS_PENIS`/`HAS_VAGINA` 的补位节点各多出一份，EXPRESSIONS +285 B）。
/// 列号公式与预扫 `prescan_one_file` 逐字同源（`after_col + body_start + 段偏移 + 段内前导`）：
/// 两条路分别服务「解析期的 `Unit::defaults`」与「预扫的 `prescan_defaults`」，口径不许分叉。
fn new_unit_at(content: &str, line: i32, col: i32) -> Unit {
    let rest = content.trim_start();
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
        .map(|b| {
            // 段偏移 = 段首在 `b`（形参表正文，`(`/`,` 已剥掉）里的字符下标；列号公式与预扫
            // `prescan_one_file` 同源。**空段**（尾逗号 `@HAS_CLOTH_TAG(..., TAGS:4 = "",)`）
            // 不是形参 —— `arity` 早已按非空段计数，`defaults` 必须同口径，否则
            // `param-defaults` 行比形参多一位 `-`（eraFL `HAS_CLOTH_TAG` 实测 +2 B）。
            let after_trim_len = after.trim_start().chars().count();
            let body_start = (after.chars().count() - after_trim_len) as i32 + 1;
            let after_col = col.max(0) + 1 + name.chars().count() as i32;
            split_top_level_segments_offsets(b)
                .into_iter()
                .filter(|(seg, _)| !seg.trim().is_empty())
                .map(|(seg, off)| {
                    let seg_lead = (seg.chars().count() - seg.trim_start().chars().count()) as i32;
                    default_of_param(
                        seg.trim(),
                        line,
                        after_col + body_start + off as i32 + seg_lead,
                    )
                })
                .collect()
        })
        .unwrap_or_default();
    Unit {
        name,
        file: String::new(),
        arity,
        defaults,
        is_method: false,
        is_only: false,
        is_pri: false,
        is_later: false,
        returns_float: false,
        returns_str: false,
        line,
        stmts: Vec::new(),
        unsupported: 0,
        form_skips: 0,
        local_vars: HashMap::new(),
        local_refs: Vec::new(),
        classes: HashMap::new(),
        case_fails: Vec::new(),
        parse_fails: Vec::new(),
    }
}

/// 截断行内注释：首个**引号外**的 `;` 之后全部丢弃（`LogicalLineParser` 的注释口径）。
///
/// 只在形参表这一处用：其余语句面的注释由词法层吃，只有这份「原始文本扫描」绕过了词法器。
fn truncate_at_line_comment(s: &str) -> std::borrow::Cow<'_, str> {
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for (i, c) in s.char_indices() {
        if let Some(q) = quote {
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => quote = Some(c),
            ';' => return std::borrow::Cow::Borrowed(&s[..i]),
            _ => {}
        }
        prev = c;
    }
    std::borrow::Cow::Borrowed(s)
}
/// 标签行 → 形参表**正文**（不含括号）。两种声明形态都接：
/// `@F(A, B)` 的括号式，与 `@F,A,B` 的**逗号式**（`顔絵表示.ERB:78` 的
/// `@SPTALK,CID,表情="",…` 就没有括号）。
fn param_body(after: &str) -> Option<String> {
    // `;` 起行内注释（词法层在 `;` 处截断整行）：形参表必须同样先截断，否则逗号式标签
    // `@F,A,B;注释` 会把注释文本当成第 N 个形参。判例（eratohoymaem staging，2 个函数）：
    // Rust 的 `program.meta` 形参名写成 `ARG:1;エピソード表示`，Kotlin 是 `ARG:1`（段 8 PARAM_NAMES
    // −31 B）。截断只看引号外（默认值 `"x;y"` 不受影响）。
    let after = truncate_at_line_comment(after.trim_start());
    let t: &str = after.as_ref();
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

/// 顶层逗号切片（跳过引号内与括号/中括号内），并给出每段在 `body` 里的**字符**起始下标
/// （用于还原默认值字面量在标签行里的真实列号）。
fn split_top_level_segments_offsets(body: &str) -> Vec<(String, usize)> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut cur_start = 0usize;
    let mut idx = 0usize;
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for c in body.chars() {
        idx += 1;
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
                out.push((std::mem::take(&mut cur), cur_start));
                cur_start = idx;
            }
            _ => cur.push(c),
        }
        prev = c;
    }
    out.push((cur, cur_start));
    out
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

/// 缺省实参里的 `#DEFINE` 宏名 → 字面量。
///
/// 语料判例（eratohoymaem `MAIN/nickname.ERB:7`）：
/// `@acquire_nickname(chara, index, type = nickname_type_normal)`，默认值是
/// `nickname.ERH:7` 的 `#DEFINE nickname_type_normal 0`。Kotlin 侧宏在**词法层**就展开了
/// （`LexicalAnalyzer.kt:724-765 expandMacros`），于是 `LineParser.parseLabelDefault`
/// 拿到的 token 正文已是 `0`，`foldConstDefault` 折成 `IntLiteral(0)` ⇒ `padOmittedArgs`
/// 的补位边界落在第 3 位。本侧 `default_of_param` 工作在**原始文本**上，宏名被折成
/// `VarRef{is_const}` 后 `injectable_default` 只认字面量与 `#DIM CONST` ⇒ 该位不参与补位，
/// 调用点 `CALL acquire_nickname(TARGET, 0)` 少垫一位实参（实测 yma staging 19 个函数共 -126 条指令）。
///
/// 只展开**整数字面量**形态：其余（串 / 表达式）留给既有判据自然失败，不在这里放宽。
fn expand_unit_defaults(u: &mut Unit, cfg: &LexerConfig) {
    let line = u.line;
    expand_default_row(&mut u.defaults, line, cfg);
}

/// 行级形态（标签头与预扫两条路共用）：宏默认值折成 `IntLiteral`，位置 = **标签行**（行号 0 基、
/// 列 0）—— Kotlin `foldConstDefault` 折出的字面量不带默认值 token 的位置（实测基线表达式节点
/// `IntLiteral(0)` 记 `line=43, col=0`，43 即 `@has_nickname` 的 0 基行号）。
fn expand_default_row(row: &mut Vec<Option<Expr>>, line: i32, cfg: &LexerConfig) {
    if row.is_empty() || cfg.macros.is_empty() {
        return;
    }
    let lookup = |name: &str| -> Option<String> {
        if let Some(v) = cfg.macros.get(name) {
            return Some(v.clone());
        }
        if cfg.macro_ignore_case {
            if let Some(a) = &cfg.macro_lookup {
                if let Some(v) = a.get(&name.to_uppercase()) {
                    return Some(v.clone());
                }
            }
            if let Some(v) = cfg.macros.get(&name.to_uppercase()) {
                return Some(v.clone());
            }
        }
        None
    };
    let mut repl: Vec<(usize, Expr)> = Vec::new();
    for (i, slot) in row.iter().enumerate() {
        let Some(Expr::VarRef { name, is_const: true, indices, .. }) = slot else {
            continue;
        };
        if !indices.is_empty() {
            continue;
        }
        let Some(body) = lookup(name) else {
            continue;
        };
        let body = body.trim();
        if let Ok(v) = body.parse::<i64>() {
            repl.push((i, Expr::IntLiteral(v, line, 0)));
            continue;
        }
        // 十六进制 / 一元负号等形态交给同一套字面量判据（`= <body>` 拼成默认值段）。
        if let Some(e) = default_of_param(&format!("={body}"), -1, 0) {
            repl.push((i, e));
        }
    }
    for (i, e) in repl {
        row[i] = Some(e);
    }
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
fn default_of_param(seg: &str, line: i32, seg_col: i32) -> Option<Expr> {
    // 段内第一个 `=` 之后才是默认值（形参名可有 `:N` 维度、`$` 串尾）。
    let eq = seg.find('=')?;
    let rhs_raw = &seg[eq + 1..];
    let rhs = rhs_raw.trim();
    if rhs.is_empty() {
        return None;
    }
    // 默认值字面量在标签行里的真实列号（Kotlin 用整行 token 位置）。
    let eq_chars = seg[..eq].chars().count() as i32;
    let rhs_lead = (rhs_raw.chars().count() - rhs_raw.trim_start().chars().count()) as i32;
    let (line, col) = if line < 0 {
        (-1, -1)
    } else {
        (line, seg_col + eq_chars + 1 + rhs_lead)
    };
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
        // Kotlin 的字符串 token 列 = **开引号之后第一个字符**的位置（`LexicalAnalyzer.kt:613-614`
        // 先 `shiftNext()` 再取 `currentPosition`）；此前按开引号列写，默认值 STR 全差 1。
        let sc = if line < 0 { -1 } else { col + 1 };
        return Some(Expr::StrLiteral(buf, line, sc));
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
    // 与 Kotlin `paramDefaultLiteral`（`ParamDefaultFold.kt:41-62`）同口径：
    //   · 普通字面量 / 一元 `+` → **保留解析位置**（PLUS 原样返回操作数）；
    //   · 一元 `-` / `~` → **重建字面量**（`IntLiteral(-v)` / `IntLiteral(inv)`，位置 -1,-1）。
    // 只差在「取负默认值」的池位置：`@F(X = -1)` 基线是 (-1,-1)，曾被写成真实列
    //（erbc8 root[13]/[8223] 实证 `OMANEKIBEYA(MAP_ID = -1)`）。
    let parse_int_literal = |text: &str| -> Option<i64> {
        if let Some(hex) = text.strip_prefix("0x").or_else(|| text.strip_prefix("0X")) {
            i64::from_str_radix(hex.trim(), 16).ok()
        } else {
            text.parse::<i64>().ok()
        }
    };
    let (core, sign) = if let Some(c) = rhs.strip_prefix('-') {
        (c.trim(), '-')
    } else if let Some(c) = rhs.strip_prefix('+') {
        (c.trim(), '+')
    } else if let Some(c) = rhs.strip_prefix('~') {
        (c.trim(), '~')
    } else {
        (rhs, '\0')
    };
    if let Some(v) = parse_int_literal(core) {
        let (v, l, c) = match sign {
            '-' => (-v, -1, -1),
            '~' => (!v, -1, -1),
            '+' if line >= 0 => (v, line, col + 1),
            _ => (v, line, col),
        };
        let (l, c) = if line < 0 { (-1, -1) } else { (l, c) };
        return Some(Expr::IntLiteral(v, l, c));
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

/// 记一条**解析失败**的逻辑行（与 [`note_unsupported`] 分开：那条是「没实现」，这条是「解析不了」）。
///
/// 两件事一起做：沿用既有 `unsupported` 计数（覆盖读数面口径不变 —— 缺省档的失败读数与
/// 接线前逐字节一致），另把行号 + 正文收进 [`Unit::parse_fails`]（至多 32 条：同一个坑
/// 通常成片出现，够定位就行，不拿内存换明细）。
///
/// 为什么需要它：`--engine-profile` 挡下的行首命令落到赋值两段式后会与 Kotlin 同判决地
/// 报解析失败，而旧实现把它灌进 `note_unsupported` 静默吞掉 —— 产物少了几条语句、
/// 退出码却仍是 0（实测 eratohoymaem v24 档下 6 处 `TRYCALLFORMF`/`UPDATECHECK`/`EXISTFUNCTION`
/// 就是这样消失的）；Kotlin 同语料同档位是**拒落盘**。
fn note_parse_failure(u: &mut Unit, err: &crate::stmt::StmtError, line_no: i32) {
    note_unsupported(u, "解析失败", "-");
    if u.parse_fails.len() < 32 {
        u.parse_fails.push((line_no, err.message.clone()));
    }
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
        // 事件派发旗标（`LogicalLineParser.cs:119-146`）：`#ONLY` 命中即清 PRI/LATER。
        "ONLY" => {
            u.is_only = true;
            u.is_pri = false;
            u.is_later = false;
        }
        "PRI" => u.is_pri = true,
        "LATER" => u.is_later = true,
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
    if let Some(d) = parse_dim_decl_ex(content) {
        if d.ref_ {
            u.local_refs.push(d.name.clone());
        }
        u.local_vars.insert(d.name, d.ty);
    }
}

/// 一条语句记录 → AST（本批两族；其余计 unsupported）。
fn push_stmt(
    u: &mut Unit,
    rec: &crate::stmt::StmtRecord,
    raw: String,
    line_no: i32,
    loose: &LooseTables,
    // 全局（ERH）`#DIM` 声明注入版符号器：**只**给 IF 族条件用（类型/维数按真实声明解析）。
    loose_g: &LooseTables,
    funcs: &FunctionTables,
    ops: &OpcodeTable,
    cfg: &LexerConfig,
    emit_methods: bool,
) {
    // `SharpStmt` / `FuncLabelStmt` / `GotoLabelStmt` 不产生指令（`ErbProgramCompiler.kt:1276-1277`）。
    if matches!(rec.class, "SharpStmt" | "FuncLabelStmt") {
        return;
    }
    // TRY*LIST 块体（`FUNC … ENDFUNC`）：Kotlin 由 `compileTryList` 整体消费，块内各行
    // **不产生指令、也不入语句池**（`ErbProgramCompiler.kt:3370-3460`，`:1243` 的
    // `i = compileTryList(i); continue`）。Rust 侧同样跳过，否则会多发 marker 与池记录。
    // `ENDFUNC` 的 `EndBlockStmt` 归类见 `LineParser.kt:693`，`FUNC` 的 `SP_CALLFORM`
    // 参数见 `ArgBuilders.kt:82` 与 `funcodes.tsv`（code 77）。
    if (rec.class == "EndBlockStmt" || rec.class == "InstructionStmt")
        && matches!(rec.code.as_str(), "ENDFUNC" | "FUNC")
    {
        u.stmts.push(SStmt { line: line_no, raw, body: None });
        return;
    }
    if rec.class == "GotoLabelStmt" {
        // `$标签` 行（d-8b-1）：rec 不带名字（extra="-"），名字从逻辑行原文剥——
        // `raw = "$TURN_START"` / `"$ TURN_START"`（`$` 后空白由 lexer 自动跳，R5 样本 6）。
        // Kotlin `defineLabel` 的 key = `s.name.uppercase()`（lexer 已剥 `$`）。
        // 名字在**第一个 `;`**处截断：lexer 在逻辑行阶段就剥了行内注释，故 Kotlin 的
        // `s.name` 永远不含注释；本侧从逻辑行原文剥名字，不截断会把
        // `$Cpt ;クリ、…` 整段当标签名（判例 AUTO_AEGI.ERB:159，基线 `CPT`），
        // 连带该函数 5 条 `GOTO Cpt/Vpt/Apt/Bpt/Mpt` 全部判「标签不存在」。
        // `;` / 空白 / `(` / `[` / `,` 都是终结符，剥 `$`/`@` 后还要再 trim
        //（`$ CANCEL_LOOP` 形态，`COMF410 掃除.ERB:58`）—— 统一收在 `label_name`。
        let name = label_name(&raw);
        u.stmts.push(SStmt {
            line: line_no,
            raw,
            body: Some(SBody::GotoLabel { name }),
        });
        return;
    }
    if rec.class == "PrintStmt" {
        // PRINT 后缀解析结果随 CodeRow 装载期缓存（1.35M 行 × 此前两次现场解析）；
        // 查不到时（合成夹具/非规范码名）退回现场解析，语义不变。
        let spec = funcs
            .code_by_name(&rec.code)
            .and_then(|r| r.print_spec.clone())
            .or_else(|| PrintSpec::parse(&rec.code));
        if let Some(spec) = spec {
            // 参数类型必须按「`PRINT` 家族入口」分派，不能把 `spec.arg_type`
            //（`FORM_STR_NULLABLE` / `STR_NULLABLE` / `STR_EXPRESSION`）直接喂给 `build_ast`：
            // 后者只认 `"PRINT"` 与 `"SP_PRINTV"` 两个入口（样式由语句名后缀决定，见
            // `args::print_ast`），其余一律 `SBuild::Fail` —— 会把全语料 128 万条 PRINT
            // 全判成未覆盖（d-5 收口时的 50.0% 语句面就是这么来的）。
            match args::build_ast(&rec.code, "PRINT", &rec.arg_text, None, line_no, loose, cfg) {
                SBuild::Ok(arg) => {
                    u.stmts.push(SStmt { line: line_no, raw, body: Some(SBody::Print { spec, arg }) });
                    return;
                }
                // `Skip` = 本版不量（FORM 子词一类）：单独计数，不当「不支持」。
                SBuild::Skip => {
                    u.form_skips += 1;
                    u.stmts.push(SStmt { line: line_no, raw, body: None });
                    return;
                }
                SBuild::Fail => {}
            }
        }
        note_unsupported(u, rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw, body: None });
        return;
    }
    if rec.class == "AssignStmt" {
        let op = rec.extra.strip_prefix("op=").unwrap_or(&rec.extra);
        let assign = AssignInfo { dest_text: &rec.dest_text, op };
        // 赋值族的参数类型恒 `SP_SET`（`SET` 是解析器伪码，不按 `funcodes` 查表）。
        if ops.alias("SET").is_none() {
            note_unsupported(u, rec.class, &rec.code);
            u.stmts.push(SStmt { line: line_no, raw, body: None });
            return;
        }
        match args::build_ast("SET", "SP_SET", &rec.arg_text, Some(&assign), line_no, loose, cfg) {
            SBuild::Ok(arg) => {
                u.stmts.push(SStmt {
                    line: line_no,
                    raw,
                    body: Some(SBody::Assign { op: op.to_string(), arg }),
                });
            }
            _ => {
                note_unsupported(u, rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw, body: None });
            }
        }
        return;
    }
    if matches!(rec.class, "IfStmt" | "ElseIfStmt" | "ElseStmt" | "EndIfStmt") {
        // IF 族**只发指令、不入池**（`ErbProgramCompiler.kt:1276-1299` 的 compileIf/…/compileEndIf
        // 没有一个走 `marker(s)`），所以这里只把条件表达式留进 AST。
        let body = match rec.class {
            "IfStmt" => args::int_expr_ast(&rec.arg_text, line_no, loose_g, cfg)
                .map(|cond| SBody::If { cond, single: rec.code.eq_ignore_ascii_case("SIF") }),
            "ElseIfStmt" => {
                args::int_expr_ast(&rec.arg_text, line_no, loose_g, cfg)
                    .map(|cond| SBody::ElseIf { cond })
            }
            "ElseStmt" => Some(SBody::Else),
            _ => Some(SBody::EndIf),
        };
        match body {
            Some(b) => u.stmts.push(SStmt { line: line_no, raw, body: Some(b) }),
            None => {
                note_unsupported(u, rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw, body: None });
            }
        }
        return;
    }
    if matches!(rec.class, "SelectCaseStmt" | "CaseStmt" | "CaseElseStmt" | "EndSelectStmt") {
        // SELECTCASE 族同样**只发指令、不入池**（`ErbProgramCompiler.kt:1517-1695`）。
        // 条件/选择子一律走 `loose_g`（带全局 ERH `#DIM` 的宽松表），与 IF/SIF/ELSEIF（:1479-1484）
        // 同口径：Kotlin 侧只有一个全局符号表，selector 的 VarInfo 与别的语句同源（Parser.kt:484-545），
        // 没有「语句族专属窄表」。语料 `fromEN/ModularCharacterUpdate.ERB` 的
        // `SELECTCASE nCharaUpdate:60:(CFLAG:60:口上セレクタ):N` 依赖 ERH 包级 `#DIM GLOBAL`
        // （`fromEN/ModularCharacterUpdate.ERH:9 #DIM GLOBAL SAVEDATA nCharaUpdate, 300, 5, 20`）。
        let body = match rec.class {
            "SelectCaseStmt" => args::expression_ast("SELECTCASE", &rec.arg_text, line_no, loose_g, cfg)
                .map(|target| SBody::Select { target }),
            "CaseStmt" => match args::parse_case_arg(&rec.arg_text, line_no, loose_g, cfg) {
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
            Some(b) => u.stmts.push(SStmt { line: line_no, raw, body: Some(b) }),
            None => {
                note_unsupported(u, rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw, body: None });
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
                        note_unsupported(u, rec.class, &rec.code);
                        u.stmts.push(SStmt { line: line_no, raw, body: None });
                        return;
                    }
                };
                u.stmts.push(SStmt {
                    line: line_no,
                    raw,
                    body: Some(SBody::Return { values, arg }),
                });
            }
            _ => {
                note_unsupported(u, rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw, body: None });
            }
        }
        return;
    }
    // RETURNFORM：`ReturnFStmt` 的 FORM_STR 形态，Kotlin 走 `marker(s)`（入池 tag33
    // RETURN_F + 单表达式类字段，参数 ExpressionArgument），与 RETURNF 的 `_RET` 通道不同
    // （`ErbProgramCompiler.kt:1393` 的 else 支；`ErbcWriter.kt:1230`）。
    if rec.class == "ReturnFStmt" && rec.code.eq_ignore_ascii_case("RETURNFORM") {
        let code = rec.code.to_uppercase();
        match instr_args::build(&code, "FORM_STR", &rec.arg_text, line_no, loose, cfg) {
            SBuild::Ok(arg) => {
                u.stmts.push(SStmt {
                    line: line_no,
                    raw,
                    body: Some(SBody::Plain { code, arg }),
                });
                return;
            }
            SBuild::Skip => {
                u.form_skips += 1;
                u.stmts.push(SStmt { line: line_no, raw, body: None });
                return;
            }
            SBuild::Fail => {}
        }
        note_unsupported(u, rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw, body: None });
        return;
    }
    if rec.class == "ReturnFStmt" && rec.code.eq_ignore_ascii_case("RETURNF") {
        match args::opt_expr_ast(&rec.arg_text, line_no, loose, cfg) {
            Ok(value) => u.stmts.push(SStmt {
                line: line_no,
                raw,
                body: Some(SBody::ReturnF { value }),
            }),
            Err(()) => {
                note_unsupported(u, rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw, body: None });
            }
        }
        return;
    }
    // 循环族（d-8a，`ErbProgramCompiler.kt:1286-1310` 分派 + `:1741-1943` 七个 compile*）：
    // 全部**只发指令不入池**；FOR/REPEAT 在 `for_next_terms` 完成结构化与 REPEAT 改写。
    // BREAK / CONTINUE / RESTART / QUIT 在下方各自的分支接（RESTART 只发回边、QUIT 入池）；
    // QUIT_AND_RESTART / FORCE_QUIT / FORCE_QUIT_AND_RESTART / STOPCALLTRAIN 仍落 unsupported。
    if rec.class == "ForStmt" {
        match args::for_next_terms(&rec.code, &rec.arg_text, line_no, loose, cfg) {
            Ok(Some((cnt, start, end, step))) => {
                u.stmts.push(SStmt {
                    line: line_no,
                    raw,
                    body: Some(SBody::For { cnt, start, end, step }),
                });
                return;
            }
            // FORM 子词一类「本版不量」：单独计数，不当「不支持」。
            Ok(None) => {
                u.form_skips += 1;
                u.stmts.push(SStmt { line: line_no, raw, body: None });
                return;
            }
            Err(()) => {}
        }
        note_unsupported(u, rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw, body: None });
        return;
    }
    if rec.class == "NextStmt" {
        // NEXT/REND 无参数概念（Kotlin `NextStmt` 丢弃 arg_text；`LineParser.kt:305`）。
        u.stmts.push(SStmt { line: line_no, raw, body: Some(SBody::Next) });
        return;
    }
    if rec.class == "WhileStmt" {
        match args::int_expr_ast(&rec.arg_text, line_no, loose, cfg) {
            Some(cond) => u.stmts.push(SStmt {
                line: line_no,
                raw,
                body: Some(SBody::While { cond }),
            }),
            None => {
                note_unsupported(u, rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw, body: None });
            }
        }
        return;
    }
    if rec.class == "WendStmt" {
        u.stmts.push(SStmt { line: line_no, raw, body: Some(SBody::Wend) });
        return;
    }
    if rec.class == "DoStmt" {
        // DO 无参（零指令，只记体首 pc，`ErbProgramCompiler.kt:1294-1296`）。
        u.stmts.push(SStmt { line: line_no, raw, body: Some(SBody::Do) });
        return;
    }
    if rec.class == "LoopStmt" {
        // LOOP 走 INT_EXPRESSION 构造器（`ArgBuilders.intExpression`，`FunctionCode.kt:207`
        // 空参合法）：**空参补 `IntLiteral(0)`**（非 nullable 的省略补位，`:366-374`）——
        // 合成语料实证基线形态 = `_SET_INT(0)` + `_JUMP_IF_TRUE`（恒假单轮出口），**不是**
        // 无条件回边；`compileLoop` 的 `condition == null` 分支因此不可达（R4 §⑤.10 只说对
        // 「语料不可达」，没说「形态是无条件回边」）。`emit_loop` 保留 None 分支为防御。
        let body = if rec.arg_text.trim().is_empty() {
            Some(SBody::Loop { cond: Some(Expr::IntLiteral(0, -1, -1)) })
        } else {
            args::int_expr_ast(&rec.arg_text, line_no, loose, cfg)
                .map(|cond| SBody::Loop { cond: Some(cond) })
        };
        match body {
            Some(b) => u.stmts.push(SStmt { line: line_no, raw, body: Some(b) }),
            None => {
                note_unsupported(u, rec.class, &rec.code);
                u.stmts.push(SStmt { line: line_no, raw, body: None });
            }
        }
        return;
    }
    if rec.class == "JumpStmt" {
        // d-8b-1/2：`$标签` 跳转（GOTO/TRYGOTO/TRYCGOTO 常量支，`compileJumpLike:3189-3215`）
        // 与函数名跳转（JUMP/TRYJUMP/TRYCJUMP 静态名、*JUMPFORM 动态名，`:3244-3365`）。
        // GOTOFORM 族（`_JUMP_BY_NAME` 199）语料 0 处，归 d-8b 第 6 步（纯合成语料）。
        let code = rec.code.to_uppercase();
        match code.as_str() {
            "GOTO" | "TRYGOTO" | "TRYCGOTO" => {
                // 目标名 = 参数原文剥 `$` 与空白大写（`$ CANCEL_LOOP` 带空格形态语料存在）。
                let label = label_name(&rec.arg_text);
                if !label.is_empty() {
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw,
                        body: Some(SBody::Goto { code, label }),
                    });
                    return;
                }
            }
            "GOTOFORM" | "TRYGOTOFORM" | "TRYCGOTOFORM" => {
                // 动态 `$标签`（`compileJumpLike:3218-3241` 的 `label == null` 支）：名字项与
                // CALLFORM 族同读法（引号名按 FORM 串、不折常量，GOTOFORM 族不在
                // `foldTryConstFormName` 的 TRY*FORM 名单里）。
                if let Ok(fc) = args::form_call_args_ast(&code, &rec.arg_text, line_no, loose, cfg) {
                    if let Some(name) = fc.term {
                        u.stmts.push(SStmt {
                            line: line_no,
                            raw,
                            body: Some(SBody::GotoForm { code, name }),
                        });
                        return;
                    }
                }
            }
            "JUMP" | "TRYJUMP" | "TRYCJUMP" => {
                if let Ok((name, argv)) = args::call_args_ast(&rec.arg_text, line_no, loose, cfg) {
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw,
                        body: Some(SBody::JumpCall {
                            code,
                            is_jump: true,
                            name: CallName::Static(name),
                            args: argv,
                        }),
                    });
                    return;
                }
            }
            "JUMPFORM" | "TRYJUMPFORM" | "TRYCJUMPFORM" => {
                match args::form_call_args_ast(&code, &rec.arg_text, line_no, loose, cfg) {
                    Ok(f) => {
                        let body = match (f.const_name, f.term) {
                            (Some(n), _) => CallName::Static(n),
                            (None, Some(t)) => CallName::Form(t),
                            (None, None) => {
                                note_unsupported(u, rec.class, &rec.code);
                                u.stmts.push(SStmt { line: line_no, raw, body: None });
                                return;
                            }
                        };
                        u.stmts.push(SStmt {
                            line: line_no,
                            raw,
                            body: Some(SBody::JumpCall { code, is_jump: true, name: body, args: f.args }),
                        });
                        return;
                    }
                    Err(_) => {}
                }
            }
            _ => {}
        }
        note_unsupported(u, rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw, body: None });
        return;
    }
    // 无参流程族（`LineParser.kt:1316-1321` 的 FLOW_ONLY_CODES）：BREAK / CONTINUE 发循环跳转，
    // RESTART = 单条回边 `_JUMP`（不入池，`ErbProgramCompiler.kt:1306-1308`），
    // QUIT = 入池 + marker（同处 `:1306-1309` 的 else 支 `marker(s)`）。
    if rec.class == "FlowStmt" {
        let flow = rec.code.to_uppercase();
        let body = match flow.as_str() {
            "BREAK" => Some(SBody::Break),
            "CONTINUE" => Some(SBody::Continue),
            "RESTART" => Some(SBody::Restart),
            "QUIT" => Some(SBody::Quit),
            // QUIT_AND_RESTART：与 QUIT 同一 marker 支，池 code 名不同（eraOCG2 1 处）。
            "QUIT_AND_RESTART" => Some(SBody::QuitAndRestart),
            "FORCE_QUIT" => Some(SBody::ForceQuit),
            // FORCE_QUIT / FORCE_QUIT_AND_RESTART / STOPCALLTRAIN 不在本棒面内。
            _ => None,
        };
        if let Some(body) = body {
            // 参数形态恒 VOID（`FunctionCode.kt:382` / `:396`）：Kotlin 的 VOID ArgBuilder 对
            // 残余实参只发 `ArgIsNotRequired` 警告、仍返回 `VoidArgument`（`ArgBuilders.kt:279-283`，
            // spec: `ArgumentParser.cs:423-435`）⇒ 这里同样不因 `arg_text` 非空而拒发。
            // 语料 373 处 RESTART 全无参（无 `RESTART <label>` 形态）。
            u.stmts.push(SStmt { line: line_no, raw, body: Some(body) });
            return;
        }
    }
    if matches!(rec.class, "CallStmt" | "CallFStmt") {
        // d-8b-2：静态 `CALL`/`CALLF`（既有通道）+ TRY 系静态名（`_CALL` try 位）
        // + FORM 动态名（`_CALL_BY_NAME`，TRYC 两步式）。`TRYCALLSTR`/`TRYCCALLSTR`
        // 走 `_CALL_STR`(245) 通道，归 d-8b 第 4 步；`CALLSHARP` 归 d-6b-3。
        let code = rec.code.to_uppercase();
        match code.as_str() {
            "CALL" | "CALLF" => {
                let callf = code == "CALLF";
                // 实参面走语料级函数签名表（`form_call::resolver`）：`%USERFUNC(...)%` 的返回型
                // 来自 `#FUNCTION*` 声明；缺表时未知名折 INT，`% %` 的 Str 闸会把整条 CALL 拒成空体。
                if let Ok((name, argv)) = args::call_args_ast(&rec.arg_text, line_no, loose, cfg) {
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw,
                        body: Some(SBody::Call { name, args: argv, callf }),
                    });
                    return;
                }
            }
            "TRYCALL" | "TRYCALLF" | "TRYCCALL" => {
                if let Ok((name, argv)) = args::call_args_ast(&rec.arg_text, line_no, loose, cfg) {
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw,
                        body: Some(SBody::JumpCall {
                            code,
                            is_jump: false,
                            name: CallName::Static(name),
                            args: argv,
                        }),
                    });
                    return;
                }
            }
            // d-8b-3：CALLSTR 族——名字是**字符串表达式**（`ArgBuilders.kt:1652-1666`），
            // 运行期整串解析出目标名与实参，故只取 term、不取实参表。
            "TRYCALLSTR" | "TRYCCALLSTR" => {
                if let Some(term) = args::call_str_term(&rec.arg_text, line_no, loose, cfg) {
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw,
                        body: Some(SBody::CallStr { code, term }),
                    });
                    return;
                }
            }
            "CALLFORM" | "CALLFORMF" | "TRYCALLFORM" | "TRYCALLFORMF" | "TRYCCALLFORM" => {
                match args::form_call_args_ast(&code, &rec.arg_text, line_no, loose, cfg) {
                    Ok(f) => {
                        let body = match (f.const_name, f.term) {
                            (Some(n), _) => CallName::Static(n),
                            (None, Some(t)) => CallName::Form(t),
                            (None, None) => {
                                note_unsupported(u, rec.class, &rec.code);
                                u.stmts.push(SStmt { line: line_no, raw, body: None });
                                return;
                            }
                        };
                        u.stmts.push(SStmt {
                            line: line_no,
                            raw,
                            body: Some(SBody::JumpCall { code, is_jump: false, name: body, args: f.args }),
                        });
                        return;
                    }
                    Err(_) => {}
                }
            }
            _ => {}
        }
        note_unsupported(u, rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw, body: None });
        return;
    }
    if rec.class == "CallSharpStmt" {
        // `CALLSHARP`（d-6b-3）：插件方法名 + 实参 → marker(CALLSHARP=135) + 语句池 tag8。
        // 装载期**不拒载**：运行期方法不存在只 `Warn("No native method …")`
        // （`Instraction.Child.cs:1247-1289`）；参数构造失败才是真拒载
        // （`SP_CALLSHARP_ArgumentBuilder` 的 WrongFormat，`ArgumentBuilder.cs:955-1010`）。
        if let Some(b) = args::call_sharp_ast(&rec.arg_text, line_no, loose, cfg) {
            u.stmts.push(SStmt {
                line: line_no,
                raw,
                body: Some(SBody::CallSharp { arg: b }),
            });
            return;
        }
        note_unsupported(u, rec.class, &rec.code);
        u.stmts.push(SStmt { line: line_no, raw, body: None });
        return;
    }
    // TRYC 配对词（d-8b-2）：CATCH 一条跳越 `_JUMP`、ENDCATCH 零指令（`compileCatch:1496-1513`）。
    // 两者都**不入语句池**（`marker(s)` 分派面不含它们），行号仍上屏（指令 `line`）。
    if rec.class == "CatchStmt" {
        u.stmts.push(SStmt { line: line_no, raw, body: Some(SBody::Catch) });
        return;
    }
    if rec.class == "EndCatchStmt" {
        u.stmts.push(SStmt { line: line_no, raw, body: Some(SBody::EndCatch) });
        return;
    }
    // METHOD 族（RUST4 B 路，契约 §2.2 / §6.52.4）：行首方法调用（`MethodStmt`）。
    // 内建方法（`FunctionTables.methods` = Kotlin `BuiltinSymbols.methods`）与用户 FLOAT 方法
    // 都走「单 marker 入池」（语句 tag 9 / ArgTag 9 / op=114）；用户 INT/STR 方法在发射期按
    // `Calls` 三态走 stageArgs + `_CALL` + 合成 RESULT/RESULTS 赋值 marker（见 `emit_one`）。
    // `emit_methods=false`（默认 corpus 对拍闸，见 `collect`）时不消费 MethodStmt，
    // 条件不成立即落到函数尾默认 unsupported 分支（与 RUST4-B 改动前逐字一致）；
    // 仅 opt-in 单测 / `ERATW_METHOD_EMIT=1` 环境缝才进入下方 METHOD 发射。
    if rec.class == "MethodStmt" && emit_methods {
        // 方法名原文（stmt.rs 写在 `extra="label=<首标识符原文>"`；`rec.code` 恒为 "METHOD"）。
        let name = rec
            .extra
            .strip_prefix("label=")
            .unwrap_or(&rec.code)
            .to_string();
        let upper = name.to_uppercase();
        let builtin = funcs.has_method(&upper);
        // 方法项 = `FuncCall(方法名, 实参表, 返回型)`；ArgTag9 写 `internOpt(methodTerm)`。
        // 实参走表达式层的**唯一漏斗** `expr::parse_arg_text_with`（与 `args::pop_terms` 同一
        // 词法/语法）：它吃真 `cfg`（`#DEFINE` 宏表随一级词法一起进来，否则 `DEF_DT_CID` 一类
        // 会回落成未知变量）并在收尾补省略实参（`pad_method_arg_calls`）。
        // 不改 args.rs（B 路独占 family.rs / stmt.rs）。空实参文本 → 空表（无参方法）。
        let args = if rec.arg_text.trim().is_empty() {
            Vec::new()
        } else {
            match expr::parse_arg_text_with(&rec.arg_text, line_no, loose, cfg) {
                Ok(v) => v,
                Err(e) => {
                    // 排期留痕（`ERATW_GAP_SAMPLES=<路径>`）：METHOD 实参解析失败的原文落盘，
                    // 供下一棒按样本收口；不设即静默（缺省行为不变）。
                    if let Ok(out) = std::env::var("ERATW_GAP_SAMPLES") {
                        use std::io::Write as _;
                        if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(&out) {
                            let _ = writeln!(f, "{}\t{}\t{}\t{:?}\t{}", u.name, line_no, rec.class, e, raw);
                        }
                    }
                    note_unsupported(u, rec.class, &rec.code);
                    u.stmts.push(SStmt { line: line_no, raw, body: None });
                    return;
                }
            }
        };
        // 宽松档缺省 INT（`LooseTables::resolve_function` 恒 Some）；内建方法的返回型仅用于
        // 表达式节点编码，ArgTag9 节点比对在 familycmp 为软档，不影响硬判。
        let ty = loose.resolve_function(&upper).unwrap_or(OperandType::Int);
        let term = Expr::FuncCall { name: name.clone(), args, ty  , line: -1, col: -1 };
        u.stmts.push(SStmt {
            line: line_no,
            raw,
            body: Some(SBody::Method { name, term, builtin }),
        });
        return;
    }
    // 作用域私有变量声明（`VarDeclStmt` = `VARI` / `VARS`，`LineParser.parseVarDecl:470-519`）。
    //
    // 三条 Kotlin 事实，逐条照抄：
    // 1. 语句 = 一条 marker（`compilePlainInstruction` → `marker(s)`），池记录 tag
    //    **10**（`StmtTag.VAR_DECL`，`ErbcWriter.kt:1243`，`**无类字段**`）；
    // 2. 参数 = `IntAsignArgument`（ArgTag5）/ `StrAsignArgument`（ArgTag6），字段序
    //    「名 → `i32` 长度列 → 尾项」（`ErbcWriter.kt:954-964`）；
    // 3. 初值**只在不带维时**才吃 —— 带维时 `=` 之后原样丢弃（`LineParser.kt:506-510`）。
    if rec.class == "VarDeclStmt" {
        let Some(p) = parse_var_decl_record(rec) else {
            // 名字为空 / 长度非整数：原版抛 `StmtParseException`（整行作废、变量不登记）。
            note_unsupported(u, rec.class, &rec.code);
            u.stmts.push(SStmt { line: line_no, raw, body: None });
            return;
        };
        let arg = if p.code == "VARS" {
            // `extractQuoted`（:515）：只取首尾引号之间；带维时 `value = null`（`NONE_REF`）。
            let value = if p.has_dims { None } else { p.init.as_deref().and_then(extract_quoted) };
            SBuilt {
                is_const: false,
                // `StrAsignArgument.init { constStr = name }`（`Argument.kt:90-92`）⇒ header
                // bit1 置位、preamble 先写名（与体里的 `str(name)` 同一下标）。
                const_str: p.name.clone(),
                const_int: 0,
                arg: SArg::StrAsign(Box::new(crate::args::StrAsignArg {
                    name: p.name.clone(),
                    lengths: p.lengths.clone(),
                    value,
                })),
            }
        } else {
            let mut exp: Option<Expr> = None;
            if !p.has_dims {
                if let Some(t) = p.init.as_deref() {
                    if !t.trim().is_empty() {
                        match args::int_expr_ast(t, line_no, loose, cfg) {
                            Some(e) => exp = Some(e),
                            None => {
                                // 原版 `reduceIntegerTerm` 要求整型（`LineParser.kt:521-542`），
                                // 非整型（`VARI A = \"x\"`）抛 `StmtParseException` ⇒ 整行作废。
                                note_parse_failure(
                                    u,
                                    &crate::stmt::StmtError {
                                        line: line_no,
                                        col: -1,
                                        name: p.code.clone(),
                                        message: "VARI 初值非法".to_string(),
                                    },
                                    line_no,
                                );
                                u.stmts.push(SStmt { line: line_no, raw, body: None });
                                return;
                            }
                        }
                    }
                }
            }
            SBuilt {
                is_const: false,
                const_str: p.name.clone(),
                const_int: 0,
                arg: SArg::IntAsign(Box::new(crate::args::IntAsignArg {
                    name: p.name.clone(),
                    lengths: p.lengths.clone(),
                    exp,
                })),
            }
        };
        u.stmts.push(SStmt {
            line: line_no,
            raw,
            body: Some(SBody::VarDecl { code: p.code.clone(), arg }),
        });
        return;
    }
    // 普通指令白名单（`SETCOLOR` / `RESETCOLOR` / `TIMES` / `VARSET`）：`compilePlainInstruction`
    // 落在 `marker(s)`，所以指令形状只有一条 marker，语句记录照常入池。参数按 `funcodes` 的
    // `ArgType` 构造（`SP_COLOR` / `VOID` / `SP_TIMES` / `SP_VAR_SET`）。
    if rec.class == "InstructionStmt" {
        let code = rec.code.to_uppercase();
        if let Some(row) = funcs.code_by_name(&code) {
            // 两个 lane 的接线点合并：带参族（instr-args，码 + ArgType 双校验，先判——它比
            // 「任意 VOID」更具体）→ 无参 / 单表达式族（instr-noarg）→ 既有白名单
            // （SP_COLOR / SP_TIMES / SP_VAR_SET）。两者共用同一 Fail 出口，缺参码不互相吞。
            let built = if instr_args::supported(&code, &row.arg_type) {
                instr_args::build(&code, &row.arg_type, &rec.arg_text, line_no, loose, cfg)
            } else if instr_noarg::claims(&code, &row.arg_type) {
                instr_noarg::build(&code, &row.arg_type, &rec.arg_text, line_no, loose, cfg)
            } else {
                // 原 `PLAIN_INSTR_CODES` 白名单（SP_COLOR / SP_TIMES / SP_VAR_SET 四种）已由
                // instr-args 的码表（code + ArgType 双校验）整表接管，这里不再留第二份。
                SBuild::Fail
            };
            match built {
                SBuild::Ok(arg) => {
                    u.stmts.push(SStmt {
                        line: line_no,
                        raw,
                        body: Some(SBody::Plain { code, arg }),
                    });
                    return;
                }
                SBuild::Skip => {
                    u.form_skips += 1;
                    u.stmts.push(SStmt { line: line_no, raw, body: None });
                    return;
                }
                SBuild::Fail => {}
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
                        raw,
                        body: Some(SBody::Data { code, text, arg }),
                    });
                    return;
                }
                SBuild::Skip => {
                    u.form_skips += 1;
                    u.stmts.push(SStmt { line: line_no, raw, body: None });
                    return;
                }
                SBuild::Fail => {}
            }
        }
    }
    if rec.class == "DataListStmt" && matches!(rec.code.as_str(), "DATALIST" | "ENDLIST") {
        u.stmts.push(SStmt {
            line: line_no,
            raw,
            body: Some(SBody::DataList { code: rec.code.to_uppercase() }),
        });
        return;
    }
    if rec.class == "EndBlockStmt" && matches!(rec.code.as_str(), "ENDDATA" | "ENDNOSKIP") {
        u.stmts.push(SStmt {
            line: line_no,
            raw,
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
                        raw,
                        body: Some(SBody::PrintData { code, arg }),
                    });
                    return;
                }
                SBuild::Skip => {
                    u.form_skips += 1;
                    u.stmts.push(SStmt { line: line_no, raw, body: None });
                    return;
                }
                SBuild::Fail => {}
            }
        }
    }
    note_unsupported(u, rec.class, &rec.code);
    u.stmts.push(SStmt { line: line_no, raw, body: None });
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
/// family `Expr` → `ExprNode` 并登记进指定 arena，返回节点下标。
///
/// `seg2=false`（段 3 语句池）走 `cb.intern_stmt_node`（既有行为，逐字节不变）；
/// `seg2=true`（R9-D D7 段 2 表达式根）走 `cb.intern_expr`，随后由调用方
/// `cb.expr_root(node_idx)` 登记根序号。递归子节点用同一 sink，保证子下标记号在同一
/// arena 内自洽。
///
/// 位置口径：段 3 按 Kotlin `ExprCanonicalizer` 规范化 line/col 一律 -1；段 2 每个节点
/// 取**自身** [`Expr::pos`]（合成节点天然 `(-1,-1)`，与 Kotlin 表达式池逐节点位置保真一致）。
fn lower_node_into(cb: &mut CodeBuilder, e: &Expr, line: i32, seg2: bool, use_pos: bool) -> Result<u32, String> {
    // 段 3（语句池）的串表与段 2 同源：Kotlin `writeNode` 在写父节点字段时就 `str(...)`
    // （**先序**），子节点串后到。Rust 的 `intern_stmt_node` 是后序写入 ⇒ 这里必须先序
    // 播种，否则同一批串成对交换（`CHARA:(CNT_CHARA)` 实证 24/25、Form 文本 16/17）。
    if !seg2 {
        seed_stmt_strings(cb, e);
    }
    let (ln, cl) = if use_pos { e.pos() } else { (-1, -1) };
    let node = match e {
        Expr::IntLiteral(v, ..) => ExprNode::IntLiteral { value: *v, line: ln, col: cl },
        Expr::StrLiteral(s, ..) => ExprNode::StrLiteral { value: s.clone(), line: ln, col: cl },
        Expr::FloatLiteral(f, ..) => ExprNode::FloatLiteral { bits: f.to_bits() as i64, line: ln, col: cl },
        Expr::NullTerm(is_int) => ExprNode::NullTerm { is_int: *is_int, line: ln, col: cl },
        Expr::VarRef { name, indices, is_no_arg, ty, is_const, sub_key } => {
            let mut subs = Vec::with_capacity(indices.len());
            for i in indices {
                subs.push(lower_node_into(cb, i, line, seg2, use_pos)?);
            }
            ExprNode::VarRef {
                name: name.clone(),
                sub_key: sub_key.clone(),
                operand_type: wire_operand_type(*ty),
                is_no_arg: *is_no_arg,
                is_const: *is_const,
                indices: subs,
                line: ln,
                col: cl,
            }
        }
        Expr::KeywordIndexArg { expr, var_name, dim } => ExprNode::KeywordIndexArg {
            expr: lower_node_into(cb, expr, line, seg2, use_pos)?,
            var_name: var_name.clone(),
            dim: *dim,
            line: ln,
            col: cl,
        },
        Expr::FuncCall { name, args, ty , ..} => {
            let mut list = Vec::with_capacity(args.len());
            for a in args {
                list.push(match a {
                    Some(x) => lower_node_into(cb, x, line, seg2, use_pos)?,
                    None => NONE_REF,
                });
            }
            ExprNode::FuncCall {
                name: name.clone(),
                operand_type: wire_operand_type(*ty),
                args: list,
                line: ln,
                col: cl,
            }
        }
        Expr::Unary { op, operand , ..} => ExprNode::Unary {
            op: expr::op_enum_name(*op).to_string(),
            operand: lower_node_into(cb, operand, line, seg2, use_pos)?,
            line: ln,
            col: cl,
        },
        Expr::UnaryAfter { op, operand } => ExprNode::UnaryAfter {
            op: expr::op_enum_name(*op).to_string(),
            operand: lower_node_into(cb, operand, line, seg2, use_pos)?,
            line: ln,
            col: cl,
        },
        Expr::Binary { op, left, right, ty , ..} => ExprNode::Binary {
            op: expr::op_enum_name(*op).to_string(),
            left: lower_node_into(cb, left, line, seg2, use_pos)?,
            right: lower_node_into(cb, right, line, seg2, use_pos)?,
            operand_type: wire_operand_type(*ty),
            line: ln,
            col: cl,
        },
        Expr::Ternary { cond, if_true, if_false, ty , ..} => ExprNode::Ternary {
            cond: lower_node_into(cb, cond, line, seg2, use_pos)?,
            if_true: lower_node_into(cb, if_true, line, seg2, use_pos)?,
            if_false: lower_node_into(cb, if_false, line, seg2, use_pos)?,
            operand_type: wire_operand_type(*ty),
            line: ln,
            col: cl,
        },
        Expr::Form { parts , ..} => {
            let mut out = Vec::with_capacity(parts.len());
            for p in parts {
                out.push(match p {
                    FormPart::Text(t) => IrPart::Text(t.clone()),
                    FormPart::Embedded { expr, conv } => {
                        let ast = lower_node_into(cb, expr, line, seg2, use_pos)?;
                        let conv = match conv {
                            FormConv::Curly { width, align_left } => IrConv::Curly {
                                width: match width {
                                    Some(w) => Some(lower_node_into(cb, w, line, seg2, use_pos)?),
                                    None => None,
                                },
                                align_left: *align_left,
                            },
                            FormConv::Percent { width, align_left } => IrConv::Percent {
                                width: match width {
                                    Some(w) => Some(lower_node_into(cb, w, line, seg2, use_pos)?),
                                    None => None,
                                },
                                align_left: *align_left,
                            },
                            FormConv::YenAt { if_true, if_false } => IrConv::YenAt {
                                if_true: lower_node_into(cb, if_true, line, seg2, use_pos)?,
                                if_false: lower_node_into(cb, if_false, line, seg2, use_pos)?,
                            },
                        };
                        IrPart::Embedded { ast, conv }
                    }
                });
            }
            ExprNode::FormString { parts: out, line: ln, col: cl }
        }
    };
    let idx = if seg2 {
        cb.intern_expr(node)
    } else {
        cb.intern_stmt_node(node)
    };
    Ok(idx)
}

/// 语句池节点降级。`use_pos` = 该语句属于数据节家族（`PrintDataStmt` / `DataStmt` /
/// `DataListStmt`）时保留解析位置；其余语句的节点按 `ExprCanonicalizer` 归一为 (-1,-1)。
fn lower_node(cb: &mut CodeBuilder, e: &Expr, line: i32, use_pos: bool) -> Result<u32, String> {
    lower_node_into(cb, e, line, false, use_pos)
}

/// 参数记录：`ArgTag` 由参数形态定（`ErbcWriter.writeArgument:889-1142` 的 47 分支里本批四支）。
///
/// 常量前导照 `constPreamble:709-722`：`hasPayload = isConst || constStr != "" || constInt != 0`，
/// 有载荷才写 `constStr 下标 + constInt`；`isConst` 必然伴随载荷。
fn build_arg(cb: &mut CodeBuilder, line: i32, b: &SBuilt, use_pos: bool) -> Result<Arg, String> {
    let konst = if b.is_const || !b.const_str.is_empty() || b.const_int != 0 {
        Some((cb.seed_stmt_string(&b.const_str), b.const_int))
    } else {
        None
    };
    let (tag, body) = match &b.arg {
        // `ExpressionArgument(null)`（`ArgBuilders.expression`）：项位写 `NONE_REF`，`isConst` 置位。
        SArg::Expr(None) => (2u8, ArgBody::One(NONE_REF)),
        SArg::Expr(Some(e)) => (2u8, ArgBody::One(lower_node(cb, e, line, use_pos)?)),
        SArg::PrintV(terms) => {
            let mut items = Vec::with_capacity(terms.len());
            for t in terms {
                items.push(lower_node(cb, t, line, use_pos)?);
            }
            (33u8, ArgBody::ExprList(items))
        }
        SArg::Set { dest, term, add_const } => {
            let dest = lower_node(cb, dest, line, use_pos)?;
            let term = match term {
                Some(t) => lower_node(cb, t, line, use_pos)?,
                None => NONE_REF,
            };
            (36u8, ArgBody::Set { dest, term, add_const: u8::from(*add_const) })
        }
        SArg::SetArray { dest, terms, ints, strs } => {
            let dest = lower_node(cb, dest, line, use_pos)?;
            let mut exprs = Vec::with_capacity(terms.len());
            for t in terms {
                exprs.push(match t {
                    Some(x) => lower_node(cb, x, line, use_pos)?,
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
                    Some(x) => lower_node(cb, x, line, use_pos)?,
                    None => NONE_REF,
                });
            }
            (3u8, ArgBody::ExprList(items))
        }
        // `VoidArgument`（`ErbcWriter.kt:894`）。
        SArg::Void => (1u8, ArgBody::Void),
        // `IntAsignArgument`（`ArgTag.INT_ASIGN`=5，VARI）：`str(name)` / `intArray(lengths)` /
        // `internOpt(exp)`（`ErbcWriter.kt:954-958`）。写序 = 名 → 长度列 → 初值项；
        // 串池因此按「名（`constPreamble` 的 `constStr`，与体里的名同一下标）→ 初值项自己的串」
        // 增长，与 Kotlin 逐字节同序。
        SArg::IntAsign(v) => {
            let crate::args::IntAsignArg { name, lengths, exp } = &**v;
            let n = cb.seed_stmt_string(name);
            let tail = match exp {
                Some(e) => lower_node(cb, e, line, use_pos)?,
                None => NONE_REF,
            };
            (5u8, ArgBody::VarArray { name: n, array: lengths.clone(), tail })
        }
        // `StrAsignArgument`（`ArgTag.STR_ASIGN`=6，VARS）：`str(name)` / `intArray(lengths)` /
        // `strOpt(value)`（`ErbcWriter.kt:960-964`）。`value == None` ⇒ `NONE_REF`（不占串池）。
        SArg::StrAsign(v) => {
            let crate::args::StrAsignArg { name, lengths, value } = &**v;
            let n = cb.seed_stmt_string(name);
            let tail = match value {
                Some(v) => cb.seed_stmt_string(v),
                None => NONE_REF,
            };
            (6u8, ArgBody::VarArray { name: n, array: lengths.clone(), tail })
        }
        // `SpColorArgument`：写侧次序 `r/g/b/rgb`（`ErbcWriter.kt:989-994`），两组互斥。
        SArg::Color(v) => {
            let ColorArg { rgb, r, g, b } = &**v;
            let mut idx = [NONE_REF; 4];
            for (k, e) in [r, g, b, rgb].iter().enumerate() {
                if let Some(x) = e {
                    idx[k] = lower_node(cb, x, line, use_pos)?;
                }
            }
            (22u8, ArgBody::U32x4(idx))
        }
        // `SpTimesArgument`：目标 `ref` + `f64` 位型（写侧 `it.f64`，Rust 侧按位模式存 i64）。
        SArg::Times { dest, bits } => (43u8, ArgBody::Times { dest: lower_node(cb, dest, line, use_pos)?, value: *bits as i64 }),
        // `SpVarSetArgument`：目标 `ref` + 项 / 起 / 止三个 `internOpt`。
        SArg::VarSet(v) => {
            let VarSetArg { dest, term, start, end } = &**v;
            let d = lower_node(cb, dest, line, use_pos)?;
            let mut idx = [NONE_REF; 3];
            for (k, e) in [term, start, end].iter().enumerate() {
                if let Some(x) = e {
                    idx[k] = lower_node(cb, x, line, use_pos)?;
                }
            }
            (44u8, ArgBody::U32x4([d, idx[0], idx[1], idx[2]]))
        }
        // `PrintDataArgument`（`ArgTag.PRINT_DATA`=10）：单 `internOpt(dest)`，裸写 ⇒ `NONE_REF`
        // 且**不置 `isConst`**（`ErbcWriter.kt:934` + `ArgBuilders.kt:1176-1182`）。
        SArg::PrintData { dest } => {
            let d = match dest {
                Some(e) => lower_node(cb, e, line, use_pos)?,
                None => NONE_REF,
            };
            (10u8, ArgBody::One(d))
        }
        // `StrDataArgument`（`ArgTag.STR_DATA`=12）：单 `internOpt(dest)`（`ErbcWriter.kt:942`）。
        SArg::StrData { dest } => (12u8, ArgBody::One(lower_node(cb, dest, line, use_pos)?)),
        // BitArgument（ArgTag.BIT=7）：目标 ref + 位号 exprListWire（ErbcWriter.kt:899-902）。
        SArg::Bit { dest, bits } => {
            let dest = lower_node(cb, dest, line, use_pos)?;
            let mut exprs = Vec::with_capacity(bits.len());
            for e in bits {
                exprs.push(lower_node(cb, e, line, use_pos)?);
            }
            (7u8, ArgBody::Bit { dest, exprs })
        }
        // `SpSortcharaArgument`（`ArgTag.SP_SORTCHARA`=38）：排序键 `ref` + `u8` 方向
        // （`ErbcWriter.kt:1127-1130`）。
        SArg::SortChara { key, order } => {
            (38u8, ArgBody::SortChara { key: lower_node(cb, key, line, use_pos)?, order: *order })
        }
        // `SpPrintImgArgument`（`ArgTag.SP_PRINT_IMG`=31）：`internOpt ×3` + `NONE_REF | mixedList`
        // （`ErbcWriter.kt:1085-1091`）。
        SArg::PrintImg(v) => {
            let crate::args::PrintImgArg { name, nameb, namem, params } = &**v;
            let n = lower_node(cb, name, line, use_pos)?;
            let nb = match nameb {
                Some(t) => lower_node(cb, t, line, use_pos)?,
                None => NONE_REF,
            };
            let nm = match namem {
                Some(t) => lower_node(cb, t, line, use_pos)?,
                None => NONE_REF,
            };
            let parts = match params {
                None => None,
                Some(v) => {
                    let mut out = Vec::with_capacity(v.len());
                    for (t, px) in v {
                        let x = match t {
                            Some(x) => lower_node(cb, x, line, use_pos)?,
                            None => NONE_REF,
                        };
                        out.push((x, u8::from(*px)));
                    }
                    Some(out)
                }
            };
            (31u8, ArgBody::PrintImg { name: n, nameb: nb, namem: nm, parts })
        }
        // 连续 internOpt 槽：tag 决定槽数与落盘形状（ErbcWriter.kt:889-1142）。
        SArg::Opts { tag, items } => {
            let mut idx = Vec::with_capacity(items.len());
            for it in items {
                idx.push(match it {
                    Some(e) => lower_node(cb, e, line, use_pos)?,
                    None => NONE_REF,
                });
            }
            let body = match (tag, idx.len()) {
                // 16 = `ArgTag.SP_BAR`：value / max / length 三个 internOpt（`ErbcWriter.kt:964-968`）。
                (16, 3) => ArgBody::U32x3([idx[0], idx[1], idx[2]]),
                (13, 3) => ArgBody::U32x3([idx[0], idx[1], idx[2]]),
                // 16 = `ArgTag.SP_BAR`（`ErbcWriter.kt:1003-1007` 三个 `internOpt`）⇒ BAR 三槽。
                (16, 3) => ArgBody::U32x3([idx[0], idx[1], idx[2]]),
                (14, 5) => ArgBody::U32x5([idx[0], idx[1], idx[2], idx[3], idx[4]]),
                // 34 = `ArgTag.SP_SAVE_DATA`（`ErbcWriter.kt:1056-1059` 两个 `internOpt`），
                // 与 17/23/27/40/41 同形（`ir.rs` 的 `ArgBody::U32x2` 注释已列它）。
                (17, 2) | (23, 2) | (27, 2) | (34, 2) | (40, 2) | (41, 2) => {
                    ArgBody::U32x2([idx[0], idx[1]])
                }
                (18, 5) => ArgBody::U32x5([idx[0], idx[1], idx[2], idx[3], idx[4]]),
                (30, 3) => ArgBody::U32x3([idx[0], idx[1], idx[2]]),
                (42, 6) => ArgBody::U32x6([idx[0], idx[1], idx[2], idx[3], idx[4], idx[5]]),
                _ => return Err(format!("instr-args 参数体槽数不匹配：tag={tag} len={}", idx.len())),
            };
            (*tag, body)
        }
        // SpSplitArgument（39）：目标 / 分隔 / 目标名（str，不是 ref）/ 序号（ErbcWriter.kt:1108-1115）。
        SArg::Split(v) => {
            let SplitArg { target, split, dest_name, num } = &**v;
            let t = match target { Some(e) => lower_node(cb, e, line, use_pos)?, None => NONE_REF };
            let sp = match split { Some(e) => lower_node(cb, e, line, use_pos)?, None => NONE_REF };
            let name = cb.seed_stmt_string(dest_name);
            let n = match num { Some(e) => lower_node(cb, e, line, use_pos)?, None => NONE_REF };
            (39u8, ArgBody::U32x4([t, sp, name, n]))
        }
        // SpHtmlSplitArgument（28）：目标 / 目标名 / 序号（ErbcWriter.kt:1098-1102）。
        SArg::HtmlSplit(v) => {
            let HtmlSplitArg { target, dest_name, num } = &**v;
            let t = match target { Some(e) => lower_node(cb, e, line, use_pos)?, None => NONE_REF };
            let name = cb.seed_stmt_string(dest_name);
            let n = match num { Some(e) => lower_node(cb, e, line, use_pos)?, None => NONE_REF };
            (28u8, ArgBody::U32x3([t, name, n]))
        }
        // SpArraySortArgument（15）：目标 / u8 sort / 两个序号（ErbcWriter.kt:912-916）。
        SArg::ArraySort(v) => {
            let ArraySortArg { dest, sort, num1, num2 } = &**v;
            let d = lower_node(cb, dest, line, use_pos)?;
            let a = match num1 { Some(e) => lower_node(cb, e, line, use_pos)?, None => NONE_REF };
            let b = match num2 { Some(e) => lower_node(cb, e, line, use_pos)?, None => NONE_REF };
            (15u8, ArgBody::ArraySort { dest: d, sort: *sort, a, b })
        }
        // SpPrintShapeArgument（32）：mixedList（ErbcWriter.kt:1088-1094）。
        SArg::PrintShape(params) => {
            let mut out = Vec::with_capacity(params.len());
            for (e, px) in params {
                let i = match e { Some(x) => lower_node(cb, x, line, use_pos)?, None => NONE_REF };
                out.push((i, u8::from(*px)));
            }
            (32u8, ArgBody::Shape(out))
        }
        // SpGetIntArgument（26）：单目标 ref（`ErbcWriter.kt:1022`）。
        SArg::GetInt { dest } => (26u8, ArgBody::One(lower_node(cb, dest, line, use_pos)?)),
        // SpSortcharaArgument（38）：`u32(ref(key)) + u8(sort)`（`ErbcWriter.kt:1088-1090`）。
        SArg::SortChara { key, order } => (
            38u8,
            ArgBody::SortChara { key: lower_node(cb, key, line, use_pos)?, order: *order },
        ),
        // SpVarsizeArgument（45）：单变量名串（ErbcWriter.kt:1140）。
        SArg::Varsize(name) => (45u8, ArgBody::One(cb.seed_stmt_string(name))),
        // SpGetIntArgument（26）：单变量引用（`ErbcWriter.kt:1061` 的 `it.u32(ref(a.dest))`）——
        // 与 tag 2/9/10/12 同形（`ir.rs:605` 与 `:2632` 已把 26 归进 One），槽值是变量 ref。
        SArg::GetInt { dest } => (26u8, ArgBody::One(lower_node(cb, dest, line, use_pos)?)),
        // `SpInputsArgument`（`ArgTag.SP_INPUTS`=29）：三个 `internOpt`（`ErbcWriter.kt:1034-1038`）。
        SArg::SpInputs(v) => {
            let SpInputsArg { def, mouse, can_skip } = &**v;
            let mut idx = [NONE_REF; 3];
            for (k, e) in [def, mouse, can_skip].iter().enumerate() {
                if let Some(x) = e {
                    idx[k] = lower_node(cb, x, line, use_pos)?;
                }
            }
            (29u8, ArgBody::U32x3(idx))
        }
        // `SpTInputsArgument`（`ArgTag.SP_TINPUTS`=42）：六个 `internOpt`（`ErbcWriter.kt:1110-1117`）。
        SArg::SpTInputs(v) => {
            let SpTInputsArg { time, def, disp, timeout, mouse, can_skip } = &**v;
            let mut idx = [NONE_REF; 6];
            for (k, e) in [time, def, disp, timeout, mouse, can_skip].iter().enumerate() {
                if let Some(x) = e {
                    idx[k] = lower_node(cb, x, line, use_pos)?;
                }
            }
            (42u8, ArgBody::U32x6(idx))
        }
        // `SpSwapCharaArgument`（`ArgTag.SP_SWAP_CHARA`=40）：两个 `internOpt`
        // （`ErbcWriter.kt:1100-1103`）。
        SArg::SpSwap { x, y } => {
            let mut idx = [NONE_REF; 2];
            for (k, e) in [x, y].iter().enumerate() {
                if let Some(e) = e {
                    idx[k] = lower_node(cb, e, line, use_pos)?;
                }
            }
            (40u8, ArgBody::U32x2(idx))
        }
        // `SpCallSharpArgument`（`ArgTag.SP_CALL_SHARP`=21）：`callTriple`（`ErbcWriter.kt:983-986`、
        // `:1144-1156`）三个 `internOpt`/列表 —— 顺序是 **名 → 下标列 → 实参列**
        // （`out.u32(internOpt(nameTerm)); exprListOptWire(subNames); exprListOptWire(rowArgs)`）。
        // 注：`ArgBody::Call` 的字段名是 `args`/`params`，按**写序**这里 `args` 存下标列、
        // `params` 存实参列（与 `ir.rs:1888-1898` 的写序一致）。
        SArg::CallSharp { name, subs, args } => {
            let name_idx = lower_node(cb, name, line, use_pos)?;
            let mut subs_idx = Vec::with_capacity(subs.len());
            for s in subs {
                subs_idx.push(match s {
                    Some(x) => lower_node(cb, x, line, use_pos)?,
                    None => NONE_REF,
                });
            }
            let mut args_idx = Vec::with_capacity(args.len());
            for a in args {
                args_idx.push(match a {
                    Some(x) => lower_node(cb, x, line, use_pos)?,
                    None => NONE_REF,
                });
            }
            (21u8, ArgBody::Call { name: name_idx, args: subs_idx, params: args_idx })
        }
        // `ExpressionsArgument`（`ArgTag.EXPRESSIONS`=4）：逐项「`u8` 静态声明类型 + 项下标」，
        // 类型表由构造器给定（`SETIMAGELAYERL` 的 `LAYER_L_TYPES`），写侧
        // `ErbcWriter.kt:897-913`（先 `u32 项数`，再每项 `u8 类型 + u32 项`）。
        SArg::Expressions(items) => {
            let mut out = Vec::with_capacity(items.len());
            for (ty, e) in items {
                let i = match e {
                    Some(x) => lower_node(cb, x, line, use_pos)?,
                    None => NONE_REF,
                };
                out.push((*ty, i));
            }
            (4u8, ArgBody::Types(out))
        }
        // `SpDtColumnOptions`（`ArgTag.SP_DT_COLUMN_OPTIONS`=24）：dt / column 两个 `internOpt`、
        // `u32 选项数` + 选项 `u8` 列、值列 `internOpt`（`ErbcWriter.kt:1001-1013`）。
        SArg::DtColumn(v) => {
            let DtColumnArg { dt, column, cols, exprs } = &**v;
            let d = match dt {
                Some(x) => lower_node(cb, x, line, use_pos)?,
                None => NONE_REF,
            };
            let c = match column {
                Some(x) => lower_node(cb, x, line, use_pos)?,
                None => NONE_REF,
            };
            let mut ev = Vec::with_capacity(exprs.len());
            for e in exprs {
                ev.push(match e {
                    Some(x) => lower_node(cb, x, line, use_pos)?,
                    None => NONE_REF,
                });
            }
            (24u8, ArgBody::DtColumn { dt: d, column: c, cols: cols.clone(), exprs: ev })
        }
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
pub fn build_stmt(
    cb: &mut CodeBuilder,
    s: &SStmt,
    body: &SBody,
    em: &mut Emitter,
) -> Result<u32, String> {
    let raw = cb.seed_stmt_string(&s.raw);
    let code = cb.seed_stmt_string(body.code_name());
    // `ExprCanonicalizer.canonicalizeStatement` 对数据节三家族（`PrintDataStmt` /
    // `DataStmt` / `DataListStmt`）恒返回原实例、不做 line/col 归一；其余语句整树归一为
    // (-1,-1)。语句池里保留的位置节点即由此而来（基线段 3 的 FORM/STR/INT/CALL pos 节点）。
    let keep = matches!(
        body,
        SBody::Data { .. } | SBody::DataList { .. } | SBody::PrintData { .. }
    );
    let stmt = match body {
        SBody::Print { spec, arg } => {
            let arg_type = cb.seed_stmt_string(&spec.arg_type);
            Stmt {
                tag: 2,
                line: s.line,
                raw,
                code,
                body: StmtBody::Print { arg_type, bits: print_bits(spec), flag: spec.flag },
                arg: Some(build_arg(cb, s.line, arg, keep)?),
            }
        }
        SBody::Assign { op, arg } => {
            // `AssignStmt` 的类字段先 `ref(dest)` 再 `strings.intern(op.name)`（`ErbcWriter:1193-1196`）。
            let dest = match &arg.arg {
                SArg::Set { dest, .. } | SArg::SetArray { dest, .. } => lower_node(cb, dest, s.line, keep)?,
                _ => return Err(format!("赋值族参数形态不是 SpSet/SpSetArray：{}", s.raw)),
            };
            let op = cb.seed_stmt_string(op);
            Stmt {
                tag: 4,
                line: s.line,
                raw,
                code,
                body: StmtBody::Assign { dest, op },
                arg: Some(build_arg(cb, s.line, arg, keep)?),
            }
        }
        // `ReturnStmt`：`stmtHead(StmtTag.RETURN) + exprListOptWire(s.values)`，随后参数记录
        // （`ErbcWriter.kt:1229` + `:896` 的 tag 3）。**类字段先内部值、参数后**（写侧的实序）。
        SBody::Return { values, arg } => {
            let mut nodes = Vec::with_capacity(values.len());
            for v in values {
                nodes.push(match v {
                    Some(e) => lower_node(cb, e, s.line, keep)?,
                    None => NONE_REF,
                });
            }
            Stmt {
                tag: 32,
                line: s.line,
                raw,
                code,
                body: StmtBody::Returns(nodes),
                arg: Some(build_arg(cb, s.line, arg, keep)?),
            }
        }
        // 作用域私有变量声明（`StmtTag.VAR_DECL`=10，**无类字段**，`ErbcWriter.kt:1243`）：
        // 与 `SBody::Plain` 同形（marker 一条 + 参数记录），只有池 tag 不同。
        SBody::VarDecl { arg, .. } => Stmt {
            tag: 10,
            line: s.line,
            raw,
            code,
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, arg, keep)?),
        },
        // 普通指令（`StmtTag.INSTRUCTION`，无类字段；参数记录随语句形态，`ErbcWriter.kt:1258`）。
        SBody::Plain { code, arg } => {
            // RETURNFORM 虽走 `marker(s)`，但语句池 tag 是 `StmtTag.RETURN_F`=33（不是
            // 通用 INSTRUCTION=1），类字段 = `u32(internOpt(s.value))`（`ErbcWriter.kt:1230`）。
            // `arg` 的 ExpressionArgument 项即 `s.value`，直接取出复用，不另造 SBody 变体。
            if code == "RETURNFORM" {
                let node = match &arg.arg {
                    SArg::Expr(Some(e)) => lower_node(cb, e, s.line, keep)?,
                    _ => NONE_REF,
                };
                Stmt {
                    tag: 33,
                    line: s.line,
                    raw,
                    code: cb.seed_stmt_string(code),
                    body: StmtBody::One(node),
                    arg: Some(build_arg(cb, s.line, arg, keep)?),
                }
            } else {
                Stmt {
                    tag: 1,
                    line: s.line,
                    raw,
                    code: cb.seed_stmt_string(code),
                    body: StmtBody::NoFields,
                    arg: Some(build_arg(cb, s.line, arg, keep)?),
                }
            }
        }
        // `FlowStmt`（`StmtTag.FLOW`=31，**无类字段**；`ErbcWriter.kt:1228` 的 `is FlowStmt`
        // 分支排在 `is InstructionStmt` 兜底之前），参数 = `VoidArgument`（`ArgTag.VOID`=1，
        // `ErbcWriter.kt:894`）。`code` 名走 `code_name()` = "QUIT"。
        SBody::Quit | SBody::QuitAndRestart | SBody::ForceQuit => Stmt {
            tag: 31,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(body.code_name()),
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, &svoid(), keep)?),
        },
        // RESTART 不入池（`pooled()` = false）⇒ 走到这里说明分派表破了，直接报错而不是静默造池记录。
        SBody::Restart => {
            return Err("RESTART 只发回边指令、不入语句池".to_string());
        }
        // 数据节单文本（`StmtTag.DATA`=37）：类字段 = 语句串池下标（`ErbcWriter.kt:1146` 的
        // `str(s.text)`），参数记录即 `ExpressionArgument` 的项。
        SBody::Data { code, text, arg } => Stmt {
            tag: 37,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::One(cb.seed_stmt_string(text)),
            arg: Some(build_arg(cb, s.line, arg, keep)?),
        },
        // METHOD（`StmtTag.METHOD`=9）：类字段 = 方法名语句串池下标（`ErbcWriter.kt:1202`
        // `o.u32(str(s.methodName))`）；参数记录 ArgTag9 = 方法项 `FuncCall` 节点
        // （`ErbcWriter.kt:933` `it.u32(internOpt(a.methodTerm))`）。
        SBody::Method { name, term, .. } => {
            let name_idx = cb.seed_stmt_string(name);
            let term_node = lower_node(cb, term, s.line, keep)?;
            Stmt {
                tag: 9,
                line: s.line,
                raw,
                code,
                body: StmtBody::One(name_idx),
                arg: Some(Arg {
                    tag: 9,
                    is_const: false,
                    konst: None,
                    body: ArgBody::One(term_node),
                }),
            }
        },
        // 数据节列表边界（`StmtTag.DATA_LIST`=29）与块结束（`StmtTag.END_BLOCK`=30）：无字段、
        // 参数 `VoidArgument`（`VOID`）。
        SBody::DataList { code } => Stmt {
            tag: 29,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, &svoid(), keep)?),
        },
        SBody::EndBlock { code } => Stmt {
            tag: 30,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, &svoid(), keep)?),
        },
        // 数据节表驱动打印（`StmtTag.PRINT_DATA`=3）：**无类字段**（`ErbcWriter.kt:1192`），
        // 参数记录是 `ArgTag.PRINT_DATA` 的单项目标下标；`code` 串保留书写别名原文。
        SBody::PrintData { code, arg } => Stmt {
            tag: 3,
            line: s.line,
            raw,
            code: cb.seed_stmt_string(code),
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, arg, keep)?),
        },
        // CALLSHARP（`StmtTag.CALL_SHARP`=8，`ErbcFormat.kt:292`）：**无类字段**
        // （`ErbcWriter.kt:1201` `stmtHead(out, StmtTag.CALL_SHARP, s) { }`），
        // 参数记录 = `ArgTag.SP_CALL_SHARP`=21（`:983-986`）。
        SBody::CallSharp { arg } => Stmt {
            tag: 8,
            line: s.line,
            raw,
            code,
            body: StmtBody::NoFields,
            arg: Some(build_arg(cb, s.line, arg, keep)?),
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
        // d-8b-1/2：GOTO 只发 `_JUMP`、`$标签` 行零指令零池记录（`defineLabel:1399-1415`）；
        // CATCH/ENDCATCH 各零/一条跳转指令（`compileCatch:1496-1513`）；调用/跳转族全指令化。
        | SBody::GotoLabel { .. }
        | SBody::Goto { .. }
        | SBody::GotoForm { .. }
        | SBody::Catch
        | SBody::EndCatch
        | SBody::JumpCall { .. }
        | SBody::TryListGoto { .. }
        | SBody::TryListCall { .. }
        // d-8b-3：CALLSTR 族同样只发 `_CALL_STR`（`a` 不是池下标），不入池。
        | SBody::CallStr { .. } => {
            return Err(format!("{} 只发指令、不入语句池", body.code_name()));
        }
    };
    Ok(em.stmts.push(stmt))
}

/// 非方法帧的合成收尾 `RESULT = 0`（`ErbProgramCompiler.synthAssign:764` + `resultRef:789`）：
/// 行号 `-1`、`raw = "RESULT = 0"`、`RESULT` 必带一个下标 `0`（一维系统变量）。
///
/// 节点构造与 Kotlin 同序：先 `IntLiteral(0)`（下标与右值共用同一节点，`memo` 命中）、
/// 再 `VarRef(RESULT)`；它进语句池，位置按 `ExprCanonicalizer` 规范化为 `(-1,-1)`。
///
/// **串池播种序 = Kotlin 写序**（`stmtHead` 的 raw/code 先于类字段 dest，dest 先于 op）：
/// `intern_stmt_node` 会即时把节点串（`RESULT`）播种进段 3 串池，若先 intern 后 seed raw，
/// 小语料里首次出现时会成对交换（mini2 实证：K=`RESULT = 0`,`RESULT` vs R=`RESULT`,`RESULT = 0`）。
/// 全量语料因 `RESULT`/`RESULT = 0` 早已入池而掩盖了该差。
pub fn build_synth_result_zero(cb: &mut CodeBuilder, em: &mut Emitter) -> u32 {
    let raw = cb.seed_stmt_string("RESULT = 0");
    let code = cb.seed_stmt_string("SET");
    let zero = cb.intern_stmt_node(ExprNode::IntLiteral { value: 0, line: -1, col: -1 });
    let dest = cb.intern_stmt_node(ExprNode::VarRef {
        name: "RESULT".to_string(),
        sub_key: None,
        operand_type: 0,
        is_no_arg: false,
        is_const: false,
        indices: vec![zero],
        line: -1,
        col: -1,
    });
    let op = cb.seed_stmt_string("ASSIGNMENT");
    em.stmts.push(Stmt {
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
    /// 用户 **FLOAT** 方法名（`#FUNCTIONF`，大写）。语句位 METHOD 对它**不降级**：
    /// `compileMethod:3560` 命中 `fc.operandType == FLOAT` 即 `marker(s)` 走运行期重入，
    /// 不发 `_CALL`、不写 RESULT（浮点返回走 `RESULTF`，`FunctionMethodCreator.cs:626`）。
    float_methods: HashSet<String>,
    /// 语料里存在的**全部函数名**（大写）：`compileJumpLike:3319-3364` 的 `known` 判据。
    ///
    /// 静态函数名（`CALL`/`JUMP`/`TRYCALL`/… 与 `TRY*FORM` 折出的常量）要先查这张表：
    /// 非 TRY 查不到 ⇒ THROW 哨兵（`emitStaticTargetNotFound`）；TRY 查不到 ⇒ 整行不发射；
    /// TRYC 查不到 ⇒ 只发 `_JUMP → catch 体首`。空表 = 「调用方没给函数全集」的旧装置特权，
    /// 一律按存在处理（`known.isEmpty()` 分支）。
    known: HashSet<String>,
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
    ///
    /// 两个消费点，缺一即漏：① 求值位（`lower_expr` 的 `FuncCall` 臂，`:2654`）；② **惰性求值位**
    /// （[`fold_lazy`] —— 基线 `padRuntimeCalls` 的第一句就是 `tryInlineShape`，`:2309`）。
    inline: HashMap<String, InlineShape>,
}

/// 可内联的两类函数体形状（判定**只看 AST 形状**，函数名只用于查体，`:2457-2462`）。
#[derive(Debug, Clone)]
enum InlineShape {
    /// `RETURNF ARG / <正整数字面量>` ⇒ 折成 `arg / d`（`matchGetMapId`，`:2549-2561`）。
    DivArg(i64),
    /// `IF ARG == <纯表达式> RETURNF 0 ELSE RETURNF 1 ENDIF` ⇒ 折成
    /// `<arg> == 纯表达式 ? 0 # 1`（`matchChkDatenow`，`:2528-2546`）。
    ///
    /// 存的是**整棵比较 cond**（不是只存右操作数）：Kotlin `tryInlineShape` 用
    /// `cond.copy(left = arg)`，`copy` 保留 cond 自己的 line/col（来自被内联函数体源码）。
    ChkDatenow(Box<Expr>),
}

impl Calls {
    /// 发射环境的**表面摘要**（PERF-13 probe 缓存用）。
    ///
    /// `probe_max_argc` 只读这几张表：`known`（静态调用目标是否存在）、`arity`（要不要
    /// `stageArgs` 补位）、`defaults`（补位值）、`inline`（形状内联是否吃掉整个调用 ⇒ 少几个
    /// 暂存槽）。任何一项变了，同一份 unit 的 temp 峰值都可能变 ⇒ 摘要必须覆盖全部四项。
    /// 集合按名字排序后拼串再 sha，进程内迭代顺序不影响结果。
    pub fn surface_digest(&self) -> String {
        use crate::fxhash::OrderedDigest;
        // 集合内容指纹：不排序（12 万条字符串排序 ~0.1 s），靠顺序无关摘要合成。
        let mut d = OrderedDigest::new("calls-surface-v1");
        for k in &self.known {
            d.add_bytes(k.as_bytes());
        }
        for (k, n) in &self.arity {
            d.add_item(&[k.as_bytes(), n.to_string().as_bytes()]);
        }
        for (k, row) in &self.defaults {
            let mut g = String::new();
            for x in row {
                match x {
                    Some(e) => g.push_str(&e.describe()),
                    None => g.push('-'),
                }
                g.push('|');
            }
            d.add_item(&[k.as_bytes(), g.as_bytes()]);
        }
        for (k, shape) in &self.inline {
            let s = match shape {
                InlineShape::DivArg(n) => format!("div:{n}"),
                InlineShape::ChkDatenow(e) => format!("chk:{}", e.describe()),
            };
            d.add_item(&[k.as_bytes(), s.as_bytes()]);
        }
        d.finish_hex()
    }

    pub fn from_units(units: &[Unit]) -> Calls {
        let mut c = Calls::default();
        for u in units {
            c.known.insert(u.name.to_uppercase());
            if !u.defaults.is_empty() {
                let e = c.defaults.entry(u.name.clone()).or_default();
                if u.defaults.len() > e.len() {
                    *e = u.defaults.clone();
                }
            }
            // 形状内联表：**所有**有体的标签都登记（裸标签也算）。基线的
            // `inlineShapeBodies` 是「所有有切片的函数体」（`CorpusCompile.kt:1186-1192`，
            // 无 `#FUNCTION` 过滤），而 `tryInlineShape` 在 `lowerFuncCall` 的第一句
            // （`:2654`）就查表 —— 形状命中时根本不走到「对 #FUNCTION 以外的标签做了行内
            // 函数形式调用」那条拒载。故这一条必须在 `is_method` 闸**之前**。
            if let Some(s) = inline_shape_of(u) {
                c.inline.insert(u.name.clone(), s);
            }
            if !u.is_method {
                continue;
            }
            if u.returns_str {
                c.str_methods.insert(u.name.clone());
            } else {
                c.int_methods.insert(u.name.clone());
            }
            // FLOAT 方法单独入表（不降级判据）；上面的 int 桶保留旧行为，避免改动表达式位
            // `lower_expr` 的既有 `kind()` 分派（FLOAT 表达式实参降级归 d-6b 另一子项）。
            if u.returns_float {
                c.float_methods.insert(u.name.to_uppercase());
            }
            let n = usize::try_from(u.arity).unwrap_or(0);
            let e = c.arity.entry(u.name.clone()).or_insert(0);
            *e = (*e).max(n);
        }
        c
    }

    /// 静态目标是否「编译期已知」（`known.isEmpty()` ⇒ 旧装置特权：一律按已知处理）。
    fn knows(&self, name: &str) -> bool {
        self.known.is_empty() || self.known.contains(&name.to_uppercase())
    }

    /// 形状内联（`tryInlineShape`）：命中则返回折出来的表达式树，未命中 = 原节点照旧降级。
    ///
    /// `line`/`col` = **调用点** `FuncCall` 的位置（`ErbProgramCompiler.kt:2497-2517` 的
    /// `fc.line, fc.col`）；内联体里的 cond 保留自己的位置，合成字面量为 `(-1,-1)`。
    fn inline_shape(&self, name: &str, arg: &Expr, line: i32, col: i32) -> Option<Expr> {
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
                right: Box::new(Expr::IntLiteral(*d, -1, -1)),
                ty: OperandType::Int,
                line,
                col,
            }),
            // `Ternary(cond.copy(left = arg), 0, 1)`（`:2497-2504`）。
            InlineShape::ChkDatenow(cond) => {
                let Expr::Binary { op, right, ty: cty, line: cl, col: cc, .. } = cond.as_ref() else {
                    return None;
                };
                Some(Expr::Ternary {
                    cond: Box::new(Expr::Binary {
                        op: *op,
                        left: Box::new(arg.clone()),
                        right: right.clone(),
                        ty: *cty,
                        line: *cl,
                        col: *cc,
                    }),
                    if_true: Box::new(Expr::IntLiteral(0, -1, -1)),
                    if_false: Box::new(Expr::IntLiteral(1, -1, -1)),
                    ty: OperandType::Int,
                    line,
                    col,
                })
            }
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

    /// 是否用户 FLOAT 方法（`#FUNCTIONF`）。语句位 METHOD 命中即走 tag9 marker、不降级
    /// （`ErbProgramCompiler.kt:3560`）；键大写。
    pub fn is_float(&self, name: &str) -> bool {
        self.float_methods.contains(&name.to_uppercase())
    }

    /// 形状内联（`tryInlineShape` 的前置，`ErbProgramCompiler.kt:2467-2471`）：单参 int 表达式位
    /// 且实参无嵌套调用才查表。惰性位与求值位共用同一条判据。
    pub fn inline_lazy(
        &self,
        name: &str,
        args: &[Option<Expr>],
        ty: OperandType,
        line: i32,
        col: i32,
    ) -> Option<Expr> {
        if ty != OperandType::Int || args.len() != 1 {
            return None;
        }
        let arg = args.first()?.as_ref()?;
        self.inline_shape(name, arg, line, col)
    }
}

/// 惰性求值位的降级（`padRuntimeCalls`，`ErbProgramCompiler.kt:2308-2420`）—— **形状内联 +
/// 缺省实参补位 + 结构递归**三件事，与基线逐句对齐。
///
/// 三目分支 / `&&`·`||`·`!&`·`!|` 右位 / `\@cond?真#假\@` 两分支在原版里是**惰性求值位**：
/// `lowerExpr` 对这些位置不发射实参求值与 `_CALL`（`:2224-2231` / `:2261-2266` / `:2252-2258`），
/// 只走 `padRuntimeCalls`。而 `padRuntimeCalls` 的**第一句**就是 `tryInlineShape(e)`（`:2309`）——
/// 形状内联是纯 AST 改写、零发射，与「这段会不会被执行」无关，所以在惰性位照样生效。
///
/// 漏这一句的后果（B5 软差异 5 条）：`MAP_ID = GMF_IS_ODEKAKE(-1) ? GMF_HOME_MAP # GET_MAPID(…)`
/// 的分支位留在 `FuncCall` 原节点上，基线却已折成 `CFLAG… / 100`
/// （判例 `GMF_MOVEMENTS.ERB:109` → `GMF_IN_HOME` / `IN_HOME` / `COM626` / `MESSAGE_COM626` /
/// `GMF_METHOD_UPDATE`）。
///
/// 缺省实参补位（`padOmittedArgs`，`:2336`）**必须落在这一层**，不能落解析期：
///
/// * 基线的解析 AST 是**未补位**的（`padRuntimeCalls` 是降级相位的纯 AST 改写，
///   `:2307-2420`），而语句池写的是语句自己的 `args` 字段 —— `lowerStatementForPool`
///   只重建它明确降级的那几个位（`ReturnStmt` 只换 `values`、`args` 原样，`:2757-2763`；
///   `IfStmt`/`WhileStmt`/`SelectCaseStmt` 整条 `else -> s`，`:2779`）。
///   解析期补位会把「惰性位的省略实参」写进语句池，与基线**池内 AST** 不等
///   （eraFL 实测：`STATEMENTS` 段 nodeCount 60462 vs 60453、−198 B，三处 `RETURN`
///   的 `&&` 右位 + 一处 `RETURNF`）。
/// * 降级相位这一层拿得到 `Calls`/`DeclTypes`（`pad_omitted_args` 的两张表），
///   解析期只有宽松 `Resolver`，两边折出的默认值位未必逐位一致。
///
/// 递归顺序照基线：**先递归实参**（`:2311-2317`）**再 `padOmittedArgs`**（`:2336`）。
pub fn fold_lazy(calls: &Calls, decls: &DeclTypes, e: &Expr) -> Expr {
    match e {
        Expr::FuncCall { name, args, ty, line, col } => {
            // `tryInlineShape(fc)?.let { return it }`（`:2309`）：命中即整棵折掉、不留 `FuncCall`。
            if let Some(shape) = calls.inline_lazy(name, args, *ty, *line, *col) {
                return shape;
            }
            let recursed: Vec<Option<Expr>> = args
                .iter()
                .map(|a| a.as_ref().map(|x| fold_lazy(calls, decls, x)))
                .collect();
            // 缺省实参补位（`padOmittedArgs(e.name, args)`，`:2336`）：只补节点上的
            // `FuncCall.args`，内建/未知名在 `defaults_of` 里没有条目 ⇒ 恒等。
            let padded = pad_omitted_args(name, &recursed, calls, decls);
            Expr::FuncCall {
                name: name.clone(),
                args: padded,
                ty: *ty,
                line: *line,
                col: *col,
            }
        }
        Expr::Binary { op, left, right, ty, line, col } => Expr::Binary {
            op: *op,
            left: Box::new(fold_lazy(calls, decls, left)),
            right: Box::new(fold_lazy(calls, decls, right)),
            ty: *ty,
            line: *line,
            col: *col,
        },
        Expr::Ternary { cond, if_true, if_false, ty, line, col } => Expr::Ternary {
            cond: Box::new(fold_lazy(calls, decls, cond)),
            if_true: Box::new(fold_lazy(calls, decls, if_true)),
            if_false: Box::new(fold_lazy(calls, decls, if_false)),
            ty: *ty,
            line: *line,
            col: *col,
        },
        Expr::Unary { op, operand, line, col } => {
            Expr::Unary { op: *op, operand: Box::new(fold_lazy(calls, decls, operand)), line: *line, col: *col }
        }
        Expr::UnaryAfter { op, operand } => {
            Expr::UnaryAfter { op: *op, operand: Box::new(fold_lazy(calls, decls, operand)) }
        }
        Expr::KeywordIndexArg { expr, var_name, dim } => Expr::KeywordIndexArg {
            expr: Box::new(fold_lazy(calls, decls, expr)),
            var_name: var_name.clone(),
            dim: *dim,
        },
        Expr::VarRef { name, indices, is_no_arg, ty, is_const, sub_key } => Expr::VarRef {
            name: name.clone(),
            indices: indices.iter().map(|i| fold_lazy(calls, decls, i)).collect(),
            is_no_arg: *is_no_arg,
            ty: *ty,
            is_const: *is_const,
            sub_key: sub_key.clone(),
        },
        Expr::Form { parts, line, col } => Expr::Form {
            parts: parts
                .iter()
                .map(|p| match p {
                    FormPart::Text(t) => FormPart::Text(t.clone()),
                    FormPart::Embedded { expr, conv } => FormPart::Embedded {
                        expr: Box::new(fold_lazy(calls, decls, expr)),
                        conv: match conv {
                            FormConv::Curly { width, align_left } => FormConv::Curly {
                                width: width.as_ref().map(|w| Box::new(fold_lazy(calls, decls, w))),
                                align_left: *align_left,
                            },
                            FormConv::Percent { width, align_left } => FormConv::Percent {
                                width: width.as_ref().map(|w| Box::new(fold_lazy(calls, decls, w))),
                                align_left: *align_left,
                            },
                            FormConv::YenAt { if_true, if_false } => FormConv::YenAt {
                                if_true: Box::new(fold_lazy(calls, decls, if_true)),
                                if_false: Box::new(fold_lazy(calls, decls, if_false)),
                            },
                        },
                    },
                })
                .collect(),
            line: *line,
            col: *col,
        },
        // 字面量 / `NullTerm`：无内含调用点。
        _ => e.clone(),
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
        let Expr::Binary { op: OperatorCode::Div, left, right, ty , ..} = v else {
            return None;
        };
        if *ty != OperandType::Int || !is_arg_var(left) || contains_func_call(v) {
            return None;
        }
        let Expr::IntLiteral(d, ..) = right.as_ref() else {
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
    if !matches!(bodies[1], SBody::ReturnF { value: Some(Expr::IntLiteral(0, ..)) }) {
        return None;
    }
    if !matches!(bodies[2], SBody::Else) {
        return None;
    }
    if !matches!(bodies[3], SBody::ReturnF { value: Some(Expr::IntLiteral(1, ..)) }) {
        return None;
    }
    if !matches!(bodies[4], SBody::EndIf) {
        return None;
    }
    // 只校验形状；存**整棵 cond**（含其自身 line/col），内联时再 `copy(left = arg)`。
    let Expr::Binary { op: OperatorCode::Equal, left, ty , ..} = cond else {
        return None;
    };
    if *ty != OperandType::Int || !is_arg_var(left) || contains_func_call(cond) {
        return None;
    }
    Some(InlineShape::ChkDatenow(Box::new(cond.clone())))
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
        1 => matches!(indices[0], Expr::IntLiteral(0, ..)),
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
            SArg::Color(v) => {
                let ColorArg { rgb, r, g, b } = &**v;
                out.extend(rgb.iter());
                out.extend(r.iter());
                out.extend(g.iter());
                out.extend(b.iter());
            }
            SArg::Times { dest, .. } => out.push(dest),
            SArg::VarSet(v) => {
                let VarSetArg { dest, term, start, end } = &**v;
                out.push(dest);
                out.extend(term.iter());
                out.extend(start.iter());
                out.extend(end.iter());
            }
            SArg::PrintData { dest } => out.extend(dest.iter()),
            SArg::StrData { dest } => out.push(dest),
            // SpGetIntArgument：目标变量引用是唯一表达式位。
            SArg::GetInt { dest } => out.push(dest),
            SArg::Bit { dest, bits } => {
                out.push(dest);
                out.extend(bits.iter());
            }
            SArg::Opts { items, .. } => out.extend(items.iter().flatten()),
            SArg::SortChara { key, .. } => out.push(key),
            SArg::PrintImg(v) => {
            let crate::args::PrintImgArg { name, nameb, namem, params } = &**v;
                out.push(name);
                out.extend(nameb.iter());
                out.extend(namem.iter());
                if let Some(v) = params {
                    out.extend(v.iter().filter_map(|(t, _)| t.as_ref()));
                }
            }
            SArg::Split(v) => {
                let SplitArg { target, split, num, .. } = &**v;
                out.extend(target.iter());
                out.extend(split.iter());
                out.extend(num.iter());
            }
            SArg::HtmlSplit(v) => {
                let HtmlSplitArg { target, num, .. } = &**v;
                out.extend(target.iter());
                out.extend(num.iter());
            }
            SArg::ArraySort(v) => {
                let ArraySortArg { dest, num1, num2, .. } = &**v;
                out.push(dest);
                out.extend(num1.iter());
                out.extend(num2.iter());
            }
            SArg::PrintShape(params) => out.extend(params.iter().filter_map(|(e, _)| e.as_ref())),
            SArg::GetInt { dest } => out.push(dest),
            SArg::SortChara { key, .. } => out.push(key),
            SArg::Varsize(_) => {}
            SArg::SpInputs(v) => {
                let SpInputsArg { def, mouse, can_skip } = &**v;
                out.extend(def.iter());
                out.extend(mouse.iter());
                out.extend(can_skip.iter());
            }
            SArg::SpTInputs(v) => {
                let SpTInputsArg { time, def, disp, timeout, mouse, can_skip } = &**v;
                out.extend(time.iter());
                out.extend(def.iter());
                out.extend(disp.iter());
                out.extend(timeout.iter());
                out.extend(mouse.iter());
                out.extend(can_skip.iter());
            }
            SArg::SpSwap { x, y } => {
                out.extend(x.iter());
                out.extend(y.iter());
            }
            // `SpCallSharpArgument`：Kotlin 降级只降实参列（`ErbProgramCompiler.kt:3016-3020`），
            // 但表达式**收集**面要把三槽都算上（池内引用完整性）。
            SArg::CallSharp { subs, args, .. } => {
                out.extend(subs.iter().flatten());
                out.extend(args.iter().flatten());
            }
            // `ExpressionsArgument` 的项表进收集面（`ErbProgramCompiler.kt:2599`
            // `is ExpressionsArgument -> a.terms.forEach { add(it) }`）；
            // `SpDtColumnOptions` 落在 `:2602` 的 `else -> {}`，不贡献。
            SArg::Expressions(items) => out.extend(items.iter().filter_map(|(_, e)| e.as_ref())),
            SArg::DtColumn { .. } => {}
            // VARI 的初值项是表达式根（带维时恒 None）；VARS 的初值是串池里的文本，不是表达式。
            SArg::IntAsign(v) => out.extend(v.exp.iter()),
            SArg::StrAsign(_) => {}
        }
    }
    match b {
        SBody::Print { arg: a, .. } => arg(&a.arg, out),
        SBody::Assign { arg: a, .. } => arg(&a.arg, out),
        SBody::Plain { arg: a, .. } => arg(&a.arg, out),
        SBody::VarDecl { arg: a, .. } => arg(&a.arg, out),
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
        SBody::Call { args, .. } => out.extend(args.iter().flatten()),
        SBody::CallSharp { arg: a } => arg(&a.arg, out),
        // d-8b-3：CALLSTR 只有名字表达式一个（实参在串内，运行期才解析）。
        SBody::CallStr { term, .. } => out.push(term),
        // METHOD：方法项 FuncCall 是唯一表达式（ArgTag9 节点）。
        SBody::Method { term, .. } => out.push(term),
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
        // RESTART 的目标是函数入口 pc（常量 0）、QUIT 是 VoidArgument：两者都没有表达式位。
        SBody::Restart | SBody::Quit | SBody::QuitAndRestart | SBody::ForceQuit => {}
        // d-8b-1：GOTO 目标是常量名快照（非表达式）；`$标签` 行无表达式。
        SBody::GotoLabel { .. } | SBody::Goto { .. } => {}
        // 动态 `$标签`：名字项是表达式（其求值进临时槽后交给 `_JUMP_BY_NAME`）。
        SBody::GotoForm { name, .. } => out.push(name),
        // d-8b-2：CATCH/ENDCATCH 无表达式；调用/跳转族的名字（动态时）与实参都是表达式。
        SBody::Catch | SBody::EndCatch => {}
        SBody::JumpCall { name, args, .. } => {
            if let CallName::Form(t) = name {
                out.push(t);
            }
            out.extend(args.iter().flatten());
        }
        SBody::TryListGoto { .. } => {}
        SBody::TryListCall { targets, .. } => {
            for (_, _, args) in targets {
                out.extend(args.iter().flatten());
            }
        }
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
        Expr::Form { parts , ..} => {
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

/// PERF-12 W1-1a：让归并期平移（`shard_relocation::relink_string_slots`）直接作用在
/// 预测指令流上 —— 平移只改 `inst` 的池槽，`line` / `target` / `hint` 一概不碰。
impl crate::shard_relocation::SlideInst for Pred {
    fn op(&self) -> i32 {
        self.inst.op
    }

    fn slot(&self, slot: usize) -> i32 {
        match slot {
            0 => self.inst.a,
            1 => self.inst.b,
            _ => self.inst.c,
        }
    }

    fn set_slot(&mut self, slot: usize, value: i32) {
        match slot {
            0 => self.inst.a = value,
            1 => self.inst.b = value,
            _ => self.inst.c = value,
        }
    }
}

/// `VarArgSite`（`ErbProgramCompiler.kt:2044-2049`）：静态调用点里**变量实参**的值指令位置，
/// 供全部函数编译完后按被调 `#DIM REF` 回填成共享常量（`patch_ref_arg_evals`）。
///
/// 发射期不判 REF（被调可能后编译）：只记站点，收尾统一过滤；非 REF 位保持原求值指令。
#[derive(Debug, Clone)]
pub struct RefArgSite {
    /// 被调函数名（大写，与 `Calls` 的键同口径）。
    pub target: String,
    /// 补位后的实参位序（`stageArgs` 的 `i`）。
    pub position: u32,
    /// 值指令的**绝对** pc（`_EVAL_INT` / `_EVAL_STR` 的 `a` 即表达式根，`:688` 回填该位）。
    pub eval_pc: i32,
    /// 实参表达式类型 STATIC STR（`row[i].operandType == STR`，`:2064`）。
    pub is_str: bool,
}

/// 指令名 → 编号（`_RET` / `_RETF` 这类收尾指令只在 opcode 段、不在别名段）。
fn opcode_by_name(ops: &OpcodeTable, name: &str) -> Option<i32> {
    ops.opcode_index(name)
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
    /// 运行期按名调用（`CALLFORM` 族，`Opcode._CALL_BY_NAME`=198）。
    call_by_name: i32,
    /// 运行期整串调用（`CALLSTR` 族，`Opcode._CALL_STR`=245）。
    call_str: i32,
    /// 运行期按名跳标签（`GOTOFORM` 族，`Opcode._JUMP_BY_NAME`=199）。
    jump_by_name: i32,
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
        call_by_name: need("_CALL_BY_NAME")?,
        call_str: need("_CALL_STR")?,
        jump_by_name: need("_JUMP_BY_NAME")?,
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

/// TRYC 块的作用域层（`TrycScope`，`ErbProgramCompiler.kt:823-830`）：
/// `miss_jumps` = 目标缺失要跳到 **catch 体首** 的跳转（CATCH 行处回填到该指令之后）；
/// `end_jumps` = try 体尾要跳到 **ENDCATCH 之后** 的跳转（ENDCATCH 行处回填）；
/// `in_catch` = 防 CATCH 重复 / ENDCATCH 缺 CATCH。
#[derive(Debug, Default)]
struct TrycScope {
    miss_jumps: Vec<Fixup>,
    end_jumps: Vec<Fixup>,
    in_catch: bool,
}

/// 块作用域栈层（`ErbProgramCompiler.kt` 的单栈 `Scope` 子集）。
#[derive(Debug)]
enum Scope {
    If(IfScope),
    Select(SelectScope),
    Loop(LoopScope),
    Tryc(TrycScope),
}

impl Scope {
    fn name(&self) -> &'static str {
        match self {
            Scope::If(_) => "IF",
            Scope::Select(_) => "SELECTCASE",
            Scope::Loop(_) => "LOOP",
            Scope::Tryc(_) => "TRYC",
        }
    }
}

/// TRY 系（含 TRYC）：目标查不到时「跳过本行 / 转 CATCH」
/// （`FunctionIdentifier.cs:4040-4062` 的 isTry/isTryCatch 注册表，Kotlin `:3676-3684`）。
fn is_try(code: &str) -> bool {
    matches!(
        code,
        "TRYCALL"
            | "TRYJUMP"
            | "TRYGOTO"
            | "TRYCALLFORM"
            | "TRYJUMPFORM"
            | "TRYGOTOFORM"
            | "TRYCCALL"
            | "TRYCJUMP"
            | "TRYCGOTO"
            | "TRYCCALLFORM"
            | "TRYCJUMPFORM"
            | "TRYCGOTOFORM"
            | "TRYCALLF"
            | "TRYCALLFORMF"
            | "TRYCALLSTR"
            | "TRYCCALLSTR"
    )
}

/// TRYC 家族：**语句自身是 try 块头**（`ErbLoader.cs:1169-1178` 一律压栈），
/// 目标缺失 → 配对 CATCH 的体首（Kotlin `:3693-3697`）。
fn is_tryc(code: &str) -> bool {
    matches!(
        code,
        "TRYCCALL"
            | "TRYCJUMP"
            | "TRYCGOTO"
            | "TRYCCALLFORM"
            | "TRYCJUMPFORM"
            | "TRYCGOTOFORM"
            | "TRYCCALLSTR"
    )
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

/// `topScope<TrycScope>`（`ErbProgramCompiler.kt:3618-3624`）：CATCH 必须落在 TRYC 块顶。
fn top_tryc_mut<'a>(scopes: &'a mut Vec<Scope>, what: &str) -> Result<&'a mut TrycScope, String> {
    match scopes.last_mut() {
        Some(Scope::Tryc(s)) => Ok(s),
        other => Err(format!(
            "{what} 与所属块不匹配（栈顶 {}）",
            other.map(|s| s.name()).unwrap_or("空")
        )),
    }
}

/// `bindTrycMiss`（`ErbProgramCompiler.kt:1481-1488`）：TRYC 语句一律开块，目标缺失时登记
/// 「miss → catch 体首」的跳转（常量 `GOTO` 缺失传 `None`：原版直接跳过、不跳 catch）。
fn bind_tryc_miss(
    scopes: &mut Vec<Scope>,
    code: &str,
    line: i32,
    miss: Option<Fixup>,
) -> Result<(), String> {
    if !is_tryc(code) {
        return Err(format!("{code} 不是 TRYC 块语句（行 {line}）"));
    }
    let mut sc = TrycScope::default();
    if let Some(m) = miss {
        sc.miss_jumps.push(m);
    }
    scopes.push(Scope::Tryc(sc));
    Ok(())
}

/// `compileCatch`（`ErbProgramCompiler.kt:1496-1505`）：CATCH 行唯一指令 = 跳越 catch 体；
/// miss 跳转回填到**该指令之后**（= catch 体首，R1 口径，严禁硬编码 `+1` 之外的取法）。
fn emit_catch(em: &mut Emitter, jump_op: i32, scopes: &mut Vec<Scope>, line: i32) -> Result<(), String> {
    let sc = top_tryc_mut(scopes, "CATCH")?;
    if sc.in_catch {
        return Err(format!("CATCH 重复（TRYC 块缺少 ENDCATCH）（行 {line}）"));
    }
    let pc = em.emit(jump_op, 0, 0, 0);
    sc.end_jumps.push(Fixup { pc, operand: 1 });
    let here = em.here();
    em.patch(&sc.miss_jumps, here);
    sc.miss_jumps.clear();
    sc.in_catch = true;
    Ok(())
}

/// `compileEndCatch`（`ErbProgramCompiler.kt:1507-1513`）：零指令，只回填 try 体尾的跳越表
/// 并出栈（ENDCATCH 之后即出口）。
fn emit_end_catch(em: &mut Emitter, scopes: &mut Vec<Scope>, line: i32) -> Result<(), String> {
    let popped = scopes.pop();
    let msg = format!("ENDCATCH 与所属块不匹配（栈顶 {}）（行 {line}）", popped.as_ref().map(|s| s.name()).unwrap_or("空"));
    let sc = match popped {
        Some(Scope::Tryc(s)) => s,
        other => {
            if let Some(s) = other {
                scopes.push(s);
            }
            return Err(msg);
        }
    };
    if !sc.in_catch {
        return Err(format!("ENDCATCH 缺少 CATCH（行 {line}）"));
    }
    let here = em.here();
    em.patch(&sc.end_jumps, here);
    Ok(())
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
    /// R9-D D7：`emit_expr` 槽位的降级表达式旁路表 `(局部 pc, 降级后 Expr)`。
    /// 发射期不持有 `cb`（避免穿透整条求值调用链），`emit_unit` 收尾时统一经
    /// `build_ir_node` + `CodeBuilder::intern_expr/expr_root` 分配段 2 根并回填 `inst.a`。
    /// 探测遍也会记录但不做收尾分配（probe_cb 丢弃）。
    expr_src: Vec<(usize, Expr)>,
    /// R9-E D4：`_CALL` / `_CALL_BY_NAME` 站点的逐位实参元数据旁路表
    /// `(函数内局部 pc, CallArg 列表)`。发射期不持有 `cb`，`emit_unit` 收尾时统一经
    /// `CodeBuilder::declare_call_args` 以**绝对 pc**（`base_pc + 局部 pc`）登记段 7。
    /// 探测遍也会记录但不做收尾（probe_cb 丢弃）。
    call_src: Vec<(usize, Vec<CallArg<'static>>)>,
    /// R9-F：静态调用点变量实参的 `VarArgSite` 旁路表（绝对 pc 在收尾加 `base_pc` 换算）。
    /// 收尾由 [`patch_ref_arg_evals`] 按被调 `#DIM REF` 过滤后回填表达式根。
    ref_sites: Vec<RefArgSite>,
    /// 本 unit 基线函数体的绝对起始 pc（对照侧传 `resolved.start`；family-cmp
    /// 旧闸走 [`emit_unit`] 包装传 0，其 cb 不读 call_args，故无副作用）。
    base_pc: u32,
    /// PERF-12 W1-1b：本 unit 的**局部语句池**。marker 的 `a` 写的是这里的本地下标，
    /// 归并期由 [`crate::shard_relocation::LocalStmtPool::commit`] 身份追加成全局下标。
    /// probe 遍各持一份（丢弃），故两遍互不污染。
    stmts: LocalStmtPool,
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

    /// `a` 是表达式池根下标的指令（R9-D 起：发射期先以占位 `a` 入流并置 `soft_a`，
    /// `emit_unit` 收尾时由 [`allocate_expr_roots`] 经 `CodeBuilder::expr_root` 回填真实根下标）。
    /// `e` 是该槽位对应的**降级后**表达式树（与 Kotlin `out.expr(lowered)` 同源），
    /// 仅用于收尾分配段 2 根；不参与指令流本身。
    fn emit_expr(&mut self, op: i32, a: i32, b: i32, c: i32, e: &Expr) -> usize {
        let pc = self.emit(op, a, b, c);
        self.out[pc].soft_a = true;
        self.expr_src.push((pc, e.clone()));
        pc
    }

    /// R9-E D4：登记一个 `_CALL` / `_CALL_BY_NAME` 站点的逐位实参元数据（非空才记，
    /// 对齐 Kotlin `canonicalCallArgs` 丢弃空表 / `declare_call_args` 空表直接 return）。
    fn record_call(&mut self, pc: usize, args: Vec<CallArg<'static>>) {
        if !args.is_empty() {
            self.call_src.push((pc, args));
        }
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
///
/// PERF-12 W1-1a：**串池改为 per-unit 局部池**。返回的第 5 项是该 unit 的
/// [`LocalStringPool`]（段 0 串池在本 unit 内按值去重后的**局部**下标，0 起），指令流里
/// `_SET_STR.b` 等 STRING 槽写的就是这些局部下标。归并期由调用方按 ADR-006 装载序
/// `commit` 进全局 `CodeBuilder` 并用 [`crate::shard_relocation::relink_string_slots`]
/// 平移 —— 局部池 + 局部下标只活在编译期，容器字节不变。
pub fn emit_unit_at(
    u: &Unit,
    ops: &OpcodeTable,
    calls: &Calls,
    decls: &DeclTypes,
    cb: &mut CodeBuilder,
    base_pc: u32,
) -> Result<(Vec<Pred>, Vec<(String, i32)>, usize, Vec<RefArgSite>, UnitPools), String> {
    let temp_base = probe_max_argc(u, ops, calls, decls)?;
    emit_unit_at_with_temp_base(u, ops, calls, decls, cb, base_pc, temp_base)
}

/// 帧内临时槽起点 = 函数级 `maxArgc`（`ErbProgramCompiler.kt:488-496` 的两遍：probe 遍
/// `tempBase = 0` 只为量出暂存区上限，正式遍拿它当 `tempBase`）。实参桶占 `R0..maxArgc-1`，
/// 其余临时槽从 `maxArgc` 起；否则桶与普通临时槽互踩、槽号全错 → 成批硬差异。
///
/// 不用另写「前置扫描器」：`maxArgc` 唯一推进点就是 `stageArgs`（`:2094`），所以把同一个
/// 发射器跑一遍即可 —— 表达式位嵌套调用 / 缺省补位后的长度都自动计入，口径与 Kotlin 同源。
///
/// **PERF-12/13 第 2 轮：probe 遍独立成纯函数**（2026-12-07）。
///
/// 原实现把 probe 遍写在 `emit_unit_at` 里，因此 122,289 个 unit 的 probe **只能串行**
/// 跟在正式遍前面跑 —— 而 probe 的输出（除 `maxArgc` 外）全部丢弃，它用的又是自己
/// `CodeBuilder::new()` 的**一次性 builder，从不碰调用方的全局池**。抽出成本函数后，
/// 调用方可以先 `map_preserving_order` 并行跑完所有 probe，再串行跑正式遍。
/// 语义零变化：同一段发射器、同一份输入、同一个 `temp_base`，只是换了执行线程。
pub fn probe_max_argc(
    u: &Unit,
    ops: &OpcodeTable,
    calls: &Calls,
    decls: &DeclTypes,
) -> Result<usize, String> {
    let o = resolve_ops(ops)?;
    let set_op = ops
        .alias("SET")
        .map(|a| a.opcode as i32)
        .ok_or_else(|| "指令表缺 SET 别名".to_string())?;
    let cx = Ctx { u, o: &o, calls, decls };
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
        expr_src: Vec::new(),
        call_src: Vec::new(),
        ref_sites: Vec::new(),
        base_pc: 0,
        stmts: LocalStmtPool::new(),
    };
    let mut probe_cb = CodeBuilder::new();
    run_unit(&cx, ops, set_op, &mut probe_cb, &mut probe)?;
    Ok(probe.max_argc)
}

/// 正式遍：`temp_base` 由调用方给定（并行 probe 的产物），其余与 [`emit_unit_at`] 逐字相同。
pub fn emit_unit_at_with_temp_base(
    u: &Unit,
    ops: &OpcodeTable,
    calls: &Calls,
    decls: &DeclTypes,
    cb: &mut CodeBuilder,
    base_pc: u32,
    temp_base: usize,
) -> Result<(Vec<Pred>, Vec<(String, i32)>, usize, Vec<RefArgSite>, UnitPools), String> {
    let o = resolve_ops(ops)?;
    let set_op = ops
        .alias("SET")
        .map(|a| a.opcode as i32)
        .ok_or_else(|| "指令表缺 SET 别名".to_string())?;
    let cx = Ctx { u, o: &o, calls, decls };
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
        expr_src: Vec::new(),
        call_src: Vec::new(),
        ref_sites: Vec::new(),
        base_pc,
        stmts: LocalStmtPool::new(),
    };
    // ---- W1-1c 段 3 分片：发射期改用**本 unit 的局部 arena** ----
    //
    // `build_stmt` 每条语句都 `cb.seed_stmt_string()` + `cb.intern_stmt_node()`，而
    // `Stmt.raw/code` 与 `body/arg` 里存的正是这两个池的下标。全局直写 ⇒ 发射必须严格按
    // 装载序串行（这是 `units-emit` 唯一不能并行的原因）。
    //
    // 段 3 的两张表装在**同一片** `ExprArena` 里，与段 2 的 `expr_arena` 同类型，故照搬
    // `swap_expr_arena` 的既有做法：发射前换成空的一份、收尾换回，`build_stmt` 一行不改
    // 就落在局部 arena 上（局部下标）。归并期由 `LocalStmtArena::commit` 按装载序重放、
    // `LocalStmtPool::commit_relinked` 把记录里的局部下标翻成全局。
    //
    // 错误路径也必须换回：换不回来 = 后续所有 unit 都往一片废弃 arena 里写，产物静默全错。
    let global_stmt_arena = cb.swap_stmt_arena(ExprArena::default());
    let inner: Result<(LocalStringPool, LocalConstPool, LocalExprPool), String> = (|| {
        run_unit(&cx, ops, set_op, cb, &mut em)?;
        // R9-D：正式遍收尾把源侧字面量（段0/1）与降级表达式根（段2）写进共享 cb，并回填 D7 的 a。
        // PERF-12 W1-1a/1b：段 0 串池 / 段 1 常量池 / 段 2 表达式池都先进本 unit 的**局部池**
        // （局部下标），归并期再全局去重 + 平移。
        let mut unit_strings = LocalStringPool::new();
        let mut unit_constants = LocalConstPool::new();
        let unit_expr = allocate_unit_pools(cb, &mut em, &mut unit_strings, &mut unit_constants)?;
        Ok((unit_strings, unit_constants, unit_expr))
    })();
    let unit_stmt_arena = LocalStmtArena::from_arena(cb.swap_stmt_arena(global_stmt_arena));
    let (unit_strings, unit_constants, unit_expr) = inner?;
    // 正式遍结束时的 `next_temp` = 帧槽上限 + 1（`alloc` 只增，`free` 只回收复用），
    // 供装配侧算 `slotCount = max(arity, next_temp)`（`ErbProgramCompiler.kt:523`）。
    Ok((
        em.out,
        em.labels.clone(),
        em.next_temp,
        em.ref_sites.clone(),
        UnitPools {
            strings: unit_strings,
            constants: unit_constants,
            statements: std::mem::take(&mut em.stmts),
            expr: unit_expr,
            stmt_arena: unit_stmt_arena,
        },
    ))
}

/// 旧入口（family-cmp 等既有调用方）：以 `base_pc=0` 发射。旧闸 cb 不读段 7 call_args，
/// 故收尾登记的局部 pc 不会被比对 / 编码，无副作用；全局序对拍用 [`emit_unit_at`]
/// 传基线函数绝对起始 pc。
///
/// PERF-12 W1-1a：返回的指令流里 STRING 槽是**本 unit 的局部下标**（丢弃了局部池）。
/// 按值比对的闸（family-cmp 按 `OperandHint` 取基线 `prog.strings[got.b]` 比值）不受影响；
/// 任何要读 `_SET_STR.b` 绝对下标的消费方必须改走 [`emit_unit_at`] 并用局部池平移。
pub fn emit_unit(
    u: &Unit,
    ops: &OpcodeTable,
    calls: &Calls,
    decls: &DeclTypes,
    cb: &mut CodeBuilder,
) -> Result<(Vec<Pred>, Vec<(String, i32)>), String> {
    // W1-1b：`emit_unit_at` 只产出**局部池**（不写 cb）；单 unit 调用方（family-cmp 旧闸、单测）
    // 拿到的 cb 必须仍是「四池齐全」的老形态，故此处按装载序就地归并：串/常量按值去重、
    // 语句身份追加、表达式按「先串 → 再节点 → 再根」重放，再逐条目改写本 unit 指令里的池下标。
    let (mut preds, labels, _, _, pools) = emit_unit_at(u, ops, calls, decls, cb, 0)?;
    let sc = pools.strings.commit(cb);
    let cc = pools.constants.commit(cb);
    // W1-1c：段 3 的两张表（段内串池 + 节点区）先重放进全局，再把语句记录里的局部下标翻成
    // 全局（语句记录引用它们，顺序不能反）。
    let sa = pools.stmt_arena.commit(cb);
    let smaps = StmtMaps { string: &sa.string, node: &sa.node };
    let tc = pools
        .statements
        .commit_relinked(cb, &smaps)
        .map_err(|e| format!("段 3 归并: {e}"))?;
    let ec = pools.expr.commit(cb);
    let maps = PoolMaps {
        string: &sc.map,
        constant: &cc.map,
        statement: &tc.map,
        // `PoolRef::Expr/ExprNullable` 槽存的是**根序号**，故用根映射；必填，漏传即编译错。
        expr: &ec.root,
    };
    relink_pool_slots(&mut preds, &maps)?;
    Ok((preds, labels))
}

/// 合成事件入口（`ErbProgramCompiler.compileEventEntry:561-586`）：声明裸事件名函数体
/// （arity/slot 均 0），依序 `_CALL idx, 0, NONE` 每个成员，末尾 `_RET NONE, 0, 0`。
/// 返回函数表下标；成员下标由调用方按 `eventCallOrder` 的四桶序排好。
pub fn emit_event_entry(
    cb: &mut CodeBuilder,
    ops: &OpcodeTable,
    name: &str,
    member_fn_indexes: &[u32],
) -> Result<u32, String> {
    let o = resolve_ops(ops)?;
    let entry = cb.here();
    let index = cb.declare_function(name, entry, 0, 0, Vec::new())?;
    for idx in member_fn_indexes {
        cb.emit(o.call, *idx as i32, 0, NONE, -1);
    }
    cb.emit(o.ret, NONE, 0, 0, -1);
    Ok(index)
}

/// R9-D：单函数发射收尾——把预测期旁路记录的源侧字面量（段 0/1）与降级表达式（段 2 根）
/// 真正写进共享 [`CodeBuilder`]，并把段 2 根下标回填到 `Pred.inst.a`。
///
/// 这是**源侧生产者**：值全部来自 family 前端解析出的 `Expr` / [`OperandHint`]，不读基线、
/// 不做容差/白名单/语义等价。跨 unit 的全局分配序由调用方（family-cmp）的 emit
/// 调度决定；本函数只保证单 unit 内按发射序入池。
///
/// PERF-12 W1-1a：段 0 串池写进 `strings`（per-unit **局部池**，局部下标），不再直写
/// 共享 `cb` 的全局串池；局部→全局的按值去重与平移在归并期一次完成
/// （[`LocalStringPool::commit`] + [`crate::shard_relocation::relink_string_slots`]）。
fn allocate_unit_pools(
    cb: &mut CodeBuilder,
    em: &mut Emitter,
    strings: &mut LocalStringPool,
    constants: &mut LocalConstPool,
) -> Result<LocalExprPool, String> {
    // D3：段 0 串池 / 段 1 常量池（从 SET 指令的操作数提示取源侧字面量，按发射序去重入池）。
    // 入池序 = 指令发射序，与 Kotlin `out.emit(..., out.constant(v), ...)` 的求值序同源；
    // 返回的池下标必须**回填**到该指令的 `b` 操作数 —— 发射期 hint 只是值占位（b=0），
    // 不写回会让整条装配链里所有 `_SET_INT`/`_SET_STR` 的 b 恒为 0（=常量池首项）。
    for p in &mut em.out {
        match &p.hint {
            OperandHint::Const(v) => {
                // W1-1b：常量池分片 —— 局部下标（0 起，unit 内按值去重）。
                p.inst.b = constants.intern(*v) as i32;
            }
            OperandHint::Str(s) => {
                // W1-1a：串池先行分片 —— 局部下标（0 起，unit 内按值去重）。
                p.inst.b = strings.intern(s) as i32;
            }
            OperandHint::None => {}
        }
    }
    // D7：段 2 表达式池根（降级 Expr → ir 节点 → intern → 根序号 → 回填 inst.a）。
    // 每个节点按自身 `Expr::pos()` 保真（R9-F：Kotlin 表达式池按整棵含位置的 `Expr` 去重）。
    // 串池顺序：Kotlin `RecordSink.intern` 在 `writeNode` 里**先 intern 本节点串、再递归子树**
    // （`ErbcWriter.kt:632-640` + `:749-873`），故段 2 是**先序**种串；Rust 的节点降级是后序，
    // 必须在每个根降级前按同一先序把本树串种进池（否则节点里的串下标整体错位）。
    //
    // PERF-12 W1-1b 分片：把全局 arena 与根表**换出**，本 unit 的三层（串 / 节点 / 根）全落在
    // 局部池（局部下标，`inst.a` 写局部根序号）；收尾再换回全局、带回局部内容。
    // 这样既有 seg2 路径（seed_expr_strings / lower_node_into / expr_root）一行不改，
    // 归并期由 `LocalExprPool::commit` 按 先串→再节点→再根 重放进全局池。
    let global_arena = cb.swap_expr_arena(ExprArena::default());
    let global_roots = cb.swap_expr_roots((
        Vec::new(),
        crate::fxhash::FxHashMap::default(),
    ));
    for (pc, e) in em.expr_src.drain(..) {
        seed_expr_strings(cb, &e);
        let node_idx = lower_node_into(cb, &e, -1, true, true)?;
        let root = cb.expr_root(node_idx);
        if let Some(pred) = em.out.get_mut(pc) {
            pred.inst.a = root as i32;
        }
    }
    let unit_expr = LocalExprPool::from_parts(
        cb.swap_expr_arena(global_arena),
        cb.swap_expr_roots(global_roots).0,
    );
    // R9-E D4：段 7 调用点实参表。发射期旁路记录的是函数内局部 pc，这里加本 unit 的
    // 基线绝对起始 base_pc 后登记（Kotlin `declareCallArgs` 收的是 `out.emit` 的绝对 pc，
    // `ErbcWriter.kt:492`）。position/bucket/is_str/present/is_float/name 全部由
    // `stage_args_into` 按 Kotlin `stageArgs`（ErbProgramCompiler.kt:2069-2092）同源产出。
    for (local_pc, args) in em.call_src.drain(..) {
        cb.declare_call_args(em.base_pc + local_pc as u32, args);
    }
    Ok(unit_expr)
}

/// `patchRefArgEvals`（`ErbProgramCompiler.kt:665-690`）：全部函数编译完后，把 REF 形参位的
/// 变量实参值指令回填成**共享常量根**（int → `0`、str → `""`）。
///
/// 两处共享根在**首次需要时**才创建（`intConst`/`strConst` 的惰性口径，`:675-686`），
/// 因此它们的池尾位置/顺序由「站点登记序里第一个 INT/STR 命中」决定 —— 与 Kotlin 逐字节
/// 同源。`ref_names` = 布局原版口径（非事件裸键=最后定义者；事件 `KEY#defIndex` 不参与
/// 裸名查询）；`param_names` = 各目标胜者函数的头部形参名（`FuncSig.paramNames`）。
pub fn patch_ref_arg_evals(
    cb: &mut CodeBuilder,
    ref_sites: &[RefArgSite],
    ref_names: &HashMap<String, Vec<String>>,
    param_names: &HashMap<String, Vec<String>>,
) -> Result<usize, String> {
    let mut int_root: Option<u32> = None;
    let mut str_root: Option<u32> = None;
    let mut patched = 0usize;
    for site in ref_sites {
        let Some(refs) = ref_names.get(&site.target) else { continue };
        if refs.is_empty() {
            continue;
        }
        let Some(names) = param_names.get(&site.target) else { continue };
        if names.is_empty() {
            continue;
        }
        let Some(pname) = names.get(site.position as usize) else { continue };
        // `refParamFlags`（`:700-708`）：形参项去 `:n` 下标、去 `$` 后缀、大写后比 REF 名。
        let head = pname.split(':').next().unwrap_or("").trim();
        let norm = head.strip_suffix('$').unwrap_or(head).to_uppercase();
        if !refs.contains(&norm) {
            continue;
        }
        let root = if site.is_str {
            match str_root {
                Some(r) => r,
                None => {
                    let e = Expr::StrLiteral(String::new(), -1, -1);
                    seed_expr_strings(cb, &e);
                    let node = lower_node_into(cb, &e, -1, true, true)?;
                    let r = cb.expr_root(node);
                    str_root = Some(r);
                    r
                }
            }
        } else {
            match int_root {
                Some(r) => r,
                None => {
                    let e = Expr::IntLiteral(0, -1, -1);
                    let node = lower_node_into(cb, &e, -1, true, true)?;
                    let r = cb.expr_root(node);
                    int_root = Some(r);
                    r
                }
            }
        };
        // `_EVAL_INT/_EVAL_STR` 的 a 操作数 = 表达式池下标（emit 的 operand 1，`:687-688`）。
        cb.patch(site.eval_pc, 1, root as i32)?;
        patched += 1;
    }
    Ok(patched)
}

/// 表达式池串表先序播种：镜像 Kotlin `RecordSink.intern` → `writeNode` 的串 intern 顺序
/// （本节点串先于子树；`KeywordIndexArg` 例外：先 `intern(e.expr)` 再 `str(varName)`；
/// `FormString` 的文本段与插值段按 parts 顺序交替）。
fn seed_expr_strings(cb: &mut CodeBuilder, e: &Expr) {
    match e {
        Expr::StrLiteral(s, ..) => {
            cb.seed_expr_string(s);
        }
        Expr::VarRef {
            name,
            indices,
            sub_key,
            ..
        } => {
            cb.seed_expr_string(name);
            if let Some(k) = sub_key {
                cb.seed_expr_string(k);
            }
            for i in indices {
                seed_expr_strings(cb, i);
            }
        }
        Expr::KeywordIndexArg { expr, var_name, .. } => {
            seed_expr_strings(cb, expr);
            cb.seed_expr_string(var_name);
        }        Expr::FuncCall { name, args, .. } => {
            cb.seed_expr_string(name);
            for a in args.iter().flatten() {
                seed_expr_strings(cb, a);
            }
        }
        Expr::Unary { op, operand, .. } | Expr::UnaryAfter { op, operand } => {
            cb.seed_expr_string(expr::op_enum_name(*op));
            seed_expr_strings(cb, operand);
        }
        Expr::Binary {
            op, left, right, ..
        } => {
            cb.seed_expr_string(expr::op_enum_name(*op));
            seed_expr_strings(cb, left);
            seed_expr_strings(cb, right);
        }
        Expr::Ternary {
            cond,
            if_true,
            if_false,
            ..
        } => {
            seed_expr_strings(cb, cond);
            seed_expr_strings(cb, if_true);
            seed_expr_strings(cb, if_false);
        }
        Expr::Form { parts, .. } => {
            for p in parts {
                match p {
                    FormPart::Text(t) => {
                        cb.seed_expr_string(t);
                    }
                    FormPart::Embedded { expr, conv } => {
                        seed_expr_strings(cb, expr);
                        match conv {
                            FormConv::Curly { width, .. } | FormConv::Percent { width, .. } => {
                                if let Some(w) = width {
                                    seed_expr_strings(cb, w);
                                }
                            }
                            FormConv::YenAt { if_true, if_false } => {
                                seed_expr_strings(cb, if_true);
                                seed_expr_strings(cb, if_false);
                            }
                        }
                    }
                }
            }
        }
        _ => {}
    }
}

/// **语句池**串表先序播种（段 3 版）：与 [`seed_expr_strings`] 同序，但落
/// `cb.seed_stmt_string`（段 3 自己的串表）。差别只在 sink —— 顺序必须逐位同
/// `ErbcWriter.writeNode`（`ErbcWriter.kt:745-874`），否则语句池串表成对交换。
fn seed_stmt_strings(cb: &mut CodeBuilder, e: &Expr) {
    match e {
        Expr::StrLiteral(s, ..) => {
            cb.seed_stmt_string(s);
        }
        Expr::VarRef {
            name,
            indices,
            sub_key,
            ..
        } => {
            cb.seed_stmt_string(name);
            if let Some(k) = sub_key {
                cb.seed_stmt_string(k);
            }
            for i in indices {
                seed_stmt_strings(cb, i);
            }
        }
        Expr::KeywordIndexArg { expr, var_name, .. } => {
            seed_stmt_strings(cb, expr);
            cb.seed_stmt_string(var_name);
        }
        Expr::FuncCall { name, args, .. } => {
            cb.seed_stmt_string(name);
            for a in args.iter().flatten() {
                seed_stmt_strings(cb, a);
            }
        }
        Expr::Unary { op, operand, .. } | Expr::UnaryAfter { op, operand } => {
            cb.seed_stmt_string(expr::op_enum_name(*op));
            seed_stmt_strings(cb, operand);
        }
        Expr::Binary {
            op, left, right, ..
        } => {
            cb.seed_stmt_string(expr::op_enum_name(*op));
            seed_stmt_strings(cb, left);
            seed_stmt_strings(cb, right);
        }
        Expr::Ternary {
            cond,
            if_true,
            if_false,
            ..
        } => {
            seed_stmt_strings(cb, cond);
            seed_stmt_strings(cb, if_true);
            seed_stmt_strings(cb, if_false);
        }
        Expr::Form { parts, .. } => {
            for p in parts {
                match p {
                    FormPart::Text(t) => {
                        cb.seed_stmt_string(t);
                    }
                    FormPart::Embedded { expr, conv } => {
                        seed_stmt_strings(cb, expr);
                        match conv {
                            FormConv::Curly { width, .. } | FormConv::Percent { width, .. } => {
                                if let Some(w) = width {
                                    seed_stmt_strings(cb, w);
                                }
                            }
                            FormConv::YenAt { if_true, if_false } => {
                                seed_stmt_strings(cb, if_true);
                                seed_stmt_strings(cb, if_false);
                            }
                        }
                    }
                }
            }
        }
        _ => {}
    }
}

/// R9-D D5：源侧缺省入口函数下标（对齐 Kotlin `ErbProgramCompiler.build(entryFunction=null)`
/// → 函数表下标 0，`ErbProgramCompiler.kt:592-614`）。
///
/// 源侧函数表按 defIndex 装配（R9-E 已实现），这里以 `collect_jobs` 首 unit 作为
/// 「函数表下标 0」的源侧候选；返回 `Some(0)` 表示源侧产出了入口标量。对照侧仍对
/// 基线 entry 值与入口函数名做**逐字节硬比**，本函数不做任何名字巧合放行。
pub fn default_entry_function(units: &[Unit]) -> Option<u32> {
    if units.is_empty() { None } else { Some(0) }
}

/// 标签名（`$标签` 定义行与 `GOTO` 目标共用）：只取**标识符**，`;` 起为行尾注释。
///
/// Kotlin 侧两条路径都按标识符读：定义行取首个 `Token.Identifier`
/// （`core-vm/src/main/kotlin/com/eratw/port/core/lexer/LexicalAnalyzer.kt:910-923`，
/// spec `LogicalLineParser.cs:314-343`，`;` 由词法当注释吞掉）；`GOTO` 目标走
/// `SP_CALL` 的 `ReadString(StrEndWith.LeftParenthesis_Bracket_Comma_Semicolon)`
/// （`reference/emuera-cs/MinorShift.Emuera.GameProc.Function/ArgumentParser.cs:730`）
/// ⇒ 遇到 `;` 即结束。Rust 侧 `arg_text` / `raw` 是「名之后原文」，**保留行尾注释**，
/// 直接 trim 会把 `GOTO POST_MOVE ; 决定` 整串当标签名（语料 3 处该形态）⇒ 必须先截到
/// 标识符边界。名字里不含空白 / `(` / `[` / `,`（同上两条读取路径的终结符集合）。
fn label_name(text: &str) -> String {
    // 剥 `$` / `@` 后**还要再 trim 一次**：语料存在 `$ CANCEL_LOOP`（符号与名字之间留空白，
    // `COMF410 掃除.ERB:58`）的形态，否则首个字符就是空白、截出空名（实测硬差异 6 条）。
    let t = text.trim().trim_start_matches(['$', '@']).trim_start();
    let end = t
        .find(|c: char| c == ';' || c.is_whitespace() || c == '(' || c == '[' || c == ',')
        .unwrap_or(t.len());
    t[..end].to_uppercase()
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
        let idx = build_synth_result_zero(cb, em);
        em.emit(set_op, idx as i32, 0, NONE);
        em.emit(cx.o.ret, NONE, 0, 0);
    } else if u.returns_float {
        em.emit(cx.o.retf, NONE, 0, 0);
    } else {
        em.emit(cx.o.ret, NONE, 0, 0);
    }
    Ok(())
}

/// 语句位内建方法里**声明了 evalRef** 的那一批（`Builtins.kt:982` 的
/// `needsExprArgs(name) = map[name]?.evalRef != null`）。
///
/// 判据用途：`MethodStmt` 走 `compileMethod:3545` → `marker(s)`，而其进入语句池要过
/// `lowerPoolInstruction`（`ErbProgramCompiler.kt:2800-2825`）：
/// - **声明了 evalRef**（本表命中）：`:2817` 只做 `padRuntimeCalls` 缺省补位、**不发射**
///   任何前导指令 —— 实参保持 Expr 形态交给方法体按需求值（短路语义，见 `:2803-2816`）；
/// - **未声明**：`:2823` `lowerArgument` → `lowerExpr`，实参里的用户 FuncCall 降成
///   「前导 `_CALL` + 返回哨兵」**进当前函数体**（GRAPH_DB_BUILD_CROSS_MAP 的
///   `SQL_P_EXECUTE_NONQUERY` 就是这一支，基线 pc 5384113-5384118 的
///   GET_ENTRANCE_FOR_GRAPH 前导 `_CALL`）。
///
/// 名单来源（**表驱动**，不再手抄）：`dump-builtins` 导出的第 8 列 `needsExprArgs`
/// 就是 Kotlin 活注册面的 `needsExprArgs(name) = map[name]?.evalRef != null`
/// （`Builtins.kt:982`，`EngineSurface.kt:120-121` 同一条）。Rust 只读那张表
/// （[`crate::tables::builtin_table`]，与 `funcodes.tsv`/`opcodes.tsv` 同为运行时读盘）。
///
/// 历史：此处曾是手抄的 70 名白名单，漏了 `XML_*`（18 名）与 `ENUM*WITH`（9 名）——
/// 表里 93 名、手抄 70 名，差的 23 名全部落在「实参被过度降级」那一侧，eraFL 因此比
/// 基线多发前导 `_CALL`（`SAVE_XML_PORTRAIT` +12、`CC_TOKEN_SKILL_TRIGGER_INIT` +10 …）。
/// 现在改注册面只需重新 `erbcc dump-builtins`，漏导出由 `tests/table_fixtures.rs` 先红。
fn method_needs_expr_args(name: &str) -> bool {
    crate::tables::builtin_needs_expr_args(name)
}

/// 旧手抄名单（仅作对照留档，**不参与判定**）——见 [method_needs_expr_args]。
#[cfg(test)]
fn method_needs_expr_args_legacy_hand_list(name: &str) -> bool {
    matches!(
        name.to_uppercase().as_str(),
        "ALLSAMES"
        |         "ARRAYMSORT"
        |         "ARRAYMSORTEX"
        |         "CMATCH"
        |         "DT_CELL_GET"
        |         "DT_CELL_GETS"
        |         "DT_CELL_ISNULL"
        |         "DT_CELL_SET"
        |         "DT_CLEAR"
        |         "DT_COLUMN_ADD"
        |         "DT_COLUMN_EXIST"
        |         "DT_COLUMN_LENGTH"
        |         "DT_COLUMN_NAMES"
        |         "DT_COLUMN_REMOVE"
        |         "DT_CREATE"
        |         "DT_EXIST"
        |         "DT_FROMXML"
        |         "DT_NOCASE"
        |         "DT_RELEASE"
        |         "DT_ROW_ADD"
        |         "DT_ROW_LENGTH"
        |         "DT_ROW_REMOVE"
        |         "DT_ROW_SET"
        |         "DT_SELECT"
        |         "DT_TOXML"
        |         "ENUMFILES"
        |         "ERDNAME"
        |         "EXISTVAR"
        |         "FINDCHARA"
        |         "FINDELEMENT"
        |         "FINDLASTCHARA"
        |         "FINDLASTELEMENT"
        |         "GDRAWG"
        |         "GDRAWSPRITE"
        |         "GETMETH"
        |         "GETMETHS"
        |         "GETNUM"
        |         "GETVAR"
        |         "GETVARS"
        |         "INRANGEARRAY"
        |         "INRANGECARRAY"
        |         "MAP_CLEAR"
        |         "MAP_CREATE"
        |         "MAP_EXIST"
        |         "MAP_FINDKEY"
        |         "MAP_FROMXML"
        |         "MAP_GET"
        |         "MAP_GETKEYS"
        |         "MAP_HAS"
        |         "MAP_MERGE"
        |         "MAP_RELEASE"
        |         "MAP_REMOVE"
        |         "MAP_REMOVEIF"
        |         "MAP_SET"
        |         "MAP_SIZE"
        |         "MAP_TOSTRING"
        |         "MAP_TOXML"
        |         "MATCH"
        |         "MAXARRAY"
        |         "MAXCARRAY"
        |         "MINARRAY"
        |         "MINCARRAY"
        |         "REGEXPMATCH"
        |         "REPLACE"
        |         "RESUMETEXTBOX"
        |         "SETVAR"
        |         "STRJOIN"
        |         "SUMARRAY"
        |         "SUMCARRAY"
        |         "VARSETEX"
    )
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
            // SpPrintVArgument（PRINTV 族）不降级：Kotlin 的 PrintStmt 分支只降
            // ExpressionArgument / ExpressionArrayArgument / ExpressionsArgument 三形态，
            // 其余（含 SpPrintVArgument）走 else -> a 原样入池（ErbProgramCompiler.kt:2735-2753；
            // :2988-2992 那条 SpPrintVArgument 臂挂在 lowerArgument 上，PrintStmt 分支不调它 ⇒ 死代码）。
            // PRINTV 的项表是「运行期逐项求值」位，编译期展开成 _CALL 会多调一次。
            let arg2 = match &arg.arg {
                SArg::PrintV(_) => arg.clone(),
                _ => lower_built(arg, cx, em)?,
            };
            let body2 = SBody::Print { spec: spec.clone(), arg: arg2 };
            let op = ops
                .alias(body2.code_name())
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {}", body2.code_name()))?;
            let idx = build_stmt(cb, s, &body2, em)?;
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
            let idx = build_stmt(cb, s, &body2, em)?;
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
            let idx = build_stmt(cb, s, &body2, em)?;
            em.emit(op, idx as i32, 0, NONE);
            em.drain_rets(mark);
            Ok(())
        }
        // VARI / VARS：与 `SBody::Plain` 同一条 `marker(s)` 通道（`compilePlainInstruction`），
        // 只有语句池 tag 不同（10 vs 1）。参数记录 ArgTag5/6 无表达式位可降（Kotlin
        // `lowerArgument` 没有这两族的臂）⇒ 参数原样，只前置 mark / 后置 drain。
        SBody::VarDecl { code, arg } => {
            let mark = em.pending.len();
            let body2 = SBody::VarDecl { code: code.clone(), arg: arg.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2, em)?;
            em.emit(op, idx as i32, 0, NONE);
            em.drain_rets(mark);
            Ok(())
        }
        SBody::Plain { code, arg } => {

            // `marker(s)`（`ErbProgramCompiler.kt:3609-3614`）：先 `lowerStatementForPool`
            // 再 `emitStatementMarker` —— 参数层表达式位调用降成「前导 `_CALL` + 返回哨兵」，
            // 池里存降级后的副本（原始 `FuncCall` 落池会让运行期在 marker 处再调一次）。
            //
            // **各形态是否降级由 `lower_arg` 决定**（照 `ErbProgramCompiler.kt:2841-3024` 的
            // `lowerArgument` 形态表）：颜色 / 计时 / 换变量 / VARSIZE 整支不在表内 ⇒ 不降，
            // 判据 `SETCOLOR CALC_ALPHA_COLOR(L_COLOR, L_ALPHA)` 基线整函数只有 marker 一条。
            // 输入族（`SpInputsArgument` / `SpTInputsArgument`）与 `SpSwapCharaArgument`
            // 在 `lowerArgument` 里**有**降级臂（`:2841-3024` 的对应 `is` 分支），由
            // `lower_arg` 逐槽递归，这里只负责前置 mark / 后置 drain。
            let mark = em.pending.len();
            let arg2 = lower_built(arg, cx, em)?;
            let body2 = SBody::Plain { code: code.clone(), arg: arg2 };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2, em)?;
            em.emit(op, idx as i32, 0, NONE);
            em.drain_rets(mark);
            Ok(())
        }
        SBody::CallSharp { arg } => {
            // `marker(s)`：先 `lowerStatementForPool`（`SpCallSharpArgument` 只降 `rowArgs`，
            // `ErbProgramCompiler.kt:3016-3020`）再 `emitStatementMarker`。marker op 走别名表
            // （`CALLSHARP`→135，`opcodes.tsv:281`）；语句池记录 tag8、无类字段。
            let mark = em.pending.len();
            let arg2 = lower_built(arg, cx, em)?;
            let body2 = SBody::CallSharp { arg: arg2 };
            let op = ops
                .alias(body2.code_name())
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {}", body2.code_name()))?;
            let idx = build_stmt(cb, s, &body2, em)?;
            em.emit(op, idx as i32, 0, NONE);
            em.drain_rets(mark);
            Ok(())
        }
        SBody::Data { code, text, arg } => {
            let body2 = SBody::Data { code: code.clone(), text: text.clone(), arg: arg.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2, em)?;
            em.emit(op, idx as i32, 0, NONE);
            Ok(())
        }
        SBody::DataList { code } => {
            let body2 = SBody::DataList { code: code.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2, em)?;
            em.emit(op, idx as i32, 0, NONE);
            Ok(())
        }
        SBody::EndBlock { code } => {
            let body2 = SBody::EndBlock { code: code.clone() };
            let op = ops
                .alias(code)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {code}"))?;
            let idx = build_stmt(cb, s, &body2, em)?;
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
            let idx = build_stmt(cb, s, &body2, em)?;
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
        // 语句位静态 CALL / CALLF：与 compileJumpLike 同一条静态名路径（Kotlin 的 CallStmt
        // 也走那里），因此**先过 known 闸**：目标不存在 ⇒ THROW 哨兵（emitStaticTargetNotFound）。
        SBody::Call { name, args, callf } => {
            let code = if *callf { "CALLF" } else { "CALL" };
            emit_call(s, code, name, args, cx, ops, cb, em)
        }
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
        // `RESTART`（`ErbProgramCompiler.kt:1306-1308`）：`backJump(entryPc, s.line)`。
        // 本侧 `emit_unit` 的函数指令流是**从 0 起**的局部 pc（Kotlin 的 `entryPc` 是共享
        // CodeBuilder 的绝对 pc，家族对拍按函数窗换算后等价）⇒ 目标恒 0，且入口前没有
        // 任何前置发射（`ErbProgramCompiler.kt:492-500` 的 `entryPc = b.here()` 紧跟
        // `pass.run()`）。不带标签：参数形态恒 VOID，见 `SBody::Restart` 的 KDoc。
        SBody::Restart => {
            back_jump(0, em, cx.o.jump);
            Ok(())
        }
        // `QUIT`：`marker(s)`（`ErbProgramCompiler.kt:1306-1309` 的 else 支）——
        // `lowerStatementForPool` 对 VoidArgument 无表达式位可降 ⇒ 与 `SBody::Plain` 同形，
        // 只是池记录 tag = FLOW(31)。
        // QUIT_AND_RESTART 走同一支：marker op 取各自别名（`opcodes.tsv` 的
        // `alias QUIT_AND_RESTART 187 0 QUIT_AND_RESTART` / `alias QUIT 186 0 QUIT`）。
        SBody::Quit | SBody::QuitAndRestart | SBody::ForceQuit => {
            let name = body.code_name();
            let op = ops
                .alias(name)
                .map(|a| a.opcode as i32)
                .ok_or_else(|| format!("指令表缺语句别名: {name}"))?;
            let body2 = body.clone();
            let idx = build_stmt(cb, s, &body2, em)?;
            em.emit(op, idx as i32, 0, NONE);
            Ok(())
        }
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
        SBody::Goto { code, label } => {
            // 静态 `$标签` 跳转（`compileJumpLike:3189-3215` 常量支）：目标在 `label_names`
            // （预扫描，前向引用允许）⇒ `emitGoto` 单条 `_JUMP` + 函数尾回填；`GOTO` 缺失 ⇒
            // THROW 哨兵（`emitStaticTargetNotFound:1986-1988`，池 raw = 语句码名）；
            // `TRYGOTO` 缺失 = 整行不发射；`TRYCGOTO` 缺失 = 只开块不发射（常量早退先于
            // catch 判定，`FunctionIdentifier.cs:3685-3693`）。
            let key = label.trim_start_matches('$').to_uppercase();
            if em.label_names.contains(&key) {
                let pc = em.emit(cx.o.jump, 0, 0, 0);
                em.label_fixups.push((pc, key));
                if is_tryc(code) {
                    bind_tryc_miss(scopes, code, s.line, None)?;
                }
                Ok(())
            } else if code == "GOTO" {
                let msg = format!("当前函数中不存在指定的标签名\"${}\"", label.trim_start_matches('$'));
                emit_static_target_not_found(s, code, msg, ops, cb, em)
            } else if is_tryc(code) {
                bind_tryc_miss(scopes, code, s.line, None)
            } else {
                Ok(())
            }
        }
        SBody::GotoForm { code, name } => {
            // 动态 `$标签`（`compileJumpLike:3218-3241`）：名字求值进临时槽 → `_JUMP_BY_NAME`
            // （`b` bit31 = try 位；命中在指令内直接跳走）。TRYCGOTOFORM 再顺序落一条
            // `_JUMP` 并登记为 miss 跳转（miss 时 pc++ 落到它，跳到 catch 体首）。
            let name_t = eval_temp(name, cx, em)?;
            let b = if is_try(code) { TRY_BIT } else { 0 };
            em.emit(cx.o.jump_by_name, name_t as i32, b, NONE);
            em.free(name_t);
            if is_tryc(code) {
                let miss = em.emit(cx.o.jump, 0, 0, 0);
                bind_tryc_miss(scopes, code, s.line, Some(Fixup { pc: miss, operand: 1 }))?;
            }
            Ok(())
        }
        SBody::Catch => emit_catch(em, cx.o.jump, scopes, s.line),
        SBody::EndCatch => emit_end_catch(em, scopes, s.line),
        SBody::JumpCall { code, is_jump, name, args } => {
            emit_jump_call(s, code, *is_jump, name, args, cx, ops, cb, em, scopes)
        }
        // TRY*LIST（`compileTryList:3441-3457`）：按 FUNC 目标序取**第一条命中**的标签，
        // 只发一条 `_JUMP`；TRYGOTO 缺失即整行静默。用合成 SStmt 走既有 GOTO 发射，
        // 保证 label_fixup / 行号 / 指令字节与常规 GOTO 同口径。
        SBody::TryListGoto { targets } => {
            let Some((tline, key)) = targets
                .iter()
                .map(|(l, n)| (*l, n.trim_start_matches('$').to_uppercase()))
                .find(|(_, k)| em.label_names.contains(k))
            else {
                return Ok(());
            };
            let synth = SStmt {
                line: tline,
                raw: s.raw.clone(),
                body: Some(SBody::Goto { code: "TRYGOTO".to_string(), label: key }),
            };
            let saved = em.line;
            em.line = tline;
            let r = emit_one(
                &synth, si, synth.body.as_ref().unwrap(), cx, ops, cb, em, sif, scopes, stale,
            );
            em.line = saved;
            r
        }
        // TRY*LIST 函数目标：按序取第一个 `known` 函数（TRY 语义 ⇒ 未知目标整条静默），
        // 合成 TRYJUMP / TRYCALL 走同一 emit_jump_call（TRY_BIT=1、无 TRYC 开块）。
        SBody::TryListCall { is_jump, targets } => {
            for (tline, name, args) in targets {
                let up = name.to_uppercase();
                if !cx.calls.knows(&up) {
                    continue;
                }
                let code = if *is_jump { "TRYJUMP" } else { "TRYCALL" };
                let synth = SStmt {
                    line: *tline,
                    raw: s.raw.clone(),
                    body: Some(SBody::JumpCall {
                        code: code.to_string(),
                        is_jump: *is_jump,
                        name: CallName::Static(up),
                        args: args.clone(),
                    }),
                };
                let saved = em.line;
                em.line = *tline;
                let r = emit_one(
                    &synth, si, synth.body.as_ref().unwrap(), cx, ops, cb, em, sif, scopes, stale,
                );
                em.line = saved;
                return r;
            }
            Ok(())
        }
        SBody::CallStr { code, term } => emit_call_str(s, code, term, cx, em, scopes),
        SBody::Method { name, term, builtin } => {
            // 用户 FLOAT 方法（`#FUNCTIONF`）与内建方法同走单 marker；FLOAT 不降级
            // （`ErbProgramCompiler.kt:3560`：保持原 FuncCall 节点，运行期重入取 floatResult）。
            let is_float_user = !*builtin && cx.calls.is_float(name);
            if *builtin || is_float_user {
                // 内建方法（`compileMethod:3545`）与用户 FLOAT 方法（`:3560`，不降级）都走
                // `marker(s)`。内建支在 marker 前须递归降级 methodTerm 的实参：Kotlin
                // `lowerStatementForPool` → `lowerPoolInstruction` 默认支 `lowerArgument` →
                // `lowerExpr(methodTerm)`（`ErbProgramCompiler.kt:2823` / `:3008-3012`），
                // 实参里的用户 FuncCall 发前导 stage + `_CALL`（如 SQL_P_EXECUTE_NONQUERY
                // 实参中的 GET_ENTRANCE_FOR_GRAPH，基线 pc 5384113-5384118）；外层方法
                // FuncCall 是内建/未知名，逐参降级后外层节点原样保留（对应 `lower_expr`
                // 的 `None` 臂）。漏这步会让整条 METHOD 只剩 op114 marker、少发实参求值
                // 指令（GRAPH_DB_BUILD_CROSS_MAP 预测 47 vs 基线 53）。
                // 用户 FLOAT 支保持原 FuncCall 节点走运行期重入（`:3553-3560`），不降级。
                let mark = em.pending.len();
                // evalRef 内建（[method_needs_expr_args]）走 `ErbProgramCompiler.kt:2817-2822`：
                // 实参保持裸 Expr、只做缺省补位，**不发前导指令**；其余内建走 `:2823` 的
                // `lowerArgument`，实参里的用户 FuncCall 降成前导 `_CALL` + 返回哨兵。
                let term2 = if *builtin && !method_needs_expr_args(name) {
                    let mut args2: Vec<Option<Expr>> = Vec::new();
                    if let Expr::FuncCall { args, .. } = term {
                        for a in args {
                            args2.push(match a {
                                None => None,
                                Some(x) => Some(lower_expr(x, cx, em)?),
                            });
                        }
                    }
                    match term {
                        Expr::FuncCall { name, ty, .. } => Expr::FuncCall {
                            name: name.clone(),
                            args: args2,
                            ty: *ty,
                         line: -1, col: -1 },
                        other => other.clone(),
                    }
                } else {
                    term.clone()
                };
                let body2 = SBody::Method { name: name.clone(), term: term2, builtin: *builtin };
                // METHOD 是规范操作码名（`opcodes.tsv` `opcode 114 METHOD`），走 `opcode_by_name`
                // 而非语句别名表（`ops.alias` 只收语句文本别名，METHOD 不在其中）。
                let op = opcode_by_name(ops, "METHOD")
                    .ok_or_else(|| "指令表缺 METHOD 操作码".to_string())?;
                let idx = build_stmt(cb, s, &body2, em)?;
                em.emit(op, idx as i32, 0, NONE);
                em.drain_rets(mark);
                Ok(())
            } else {
                // 用户 INT/STR 方法（`compileMethod:3561-3575`）：
                // stageArgs（含缺省补位）→ `_CALL`（c=返回槽 ret；str 时 b 置 bit28）→
                // 合成 `RESULT`/`RESULTS = #EXPR_RET#k`/`#EXPR_RETS#k` 赋值 marker → free(ret)。
                let is_str = cx.calls.kind(name).unwrap_or(false);
                let args: Vec<Option<Expr>> = match term {
                    Expr::FuncCall { args, .. } => args.clone(),
                    // 非 FuncCall 项（仅手写 AST 可达）：Kotlin 旧行为 `emitCall(name,0,line)`，
                    // 不写 RESULT（`compileMethod:3547-3550`）。
                    _ => {
                        return emit_call(s, "CALL", name, &[], cx, ops, cb, em);
                    }
                };
                let row = pad_omitted_args(name, &args, cx.calls, cx.decls);
                let call_meta = stage_args_into(&row, Some(name), cx, em)?;
                let ret = em.alloc();
                let b = (row.len() as i32) | if is_str { STR_RET_BIT } else { 0 };
                let pc = em.emit(cx.o.call, 0, b, ret as i32);
                em.out[pc].target = Some(name.to_uppercase());
                em.record_call(pc, call_meta);
                // 合成赋值的右值哨兵与目标系统变量（`resultRef`/`resultsRef`，`:789-798`）。
                let (sentinel, dest_name, dest_ty) = if is_str {
                    (
                        Expr::FuncCall {
                            name: format!("{EXPR_STR_TEMP_PREFIX}{ret}"),
                            args: Vec::new(),
                            ty: OperandType::Str,
                         line: -1, col: -1 },
                        "RESULTS",
                        OperandType::Str,
                    )
                } else {
                    (
                        Expr::FuncCall {
                            name: format!("{EXPR_TEMP_PREFIX}{ret}"),
                            args: Vec::new(),
                            ty: OperandType::Int,
                         line: -1, col: -1 },
                        "RESULT",
                        OperandType::Int,
                    )
                };
                let zero = Expr::IntLiteral(0, -1, -1);
                let dest = Expr::VarRef {
                    name: dest_name.to_string(),
                    indices: vec![zero],
                    is_no_arg: false,
                    ty: dest_ty,
                    is_const: false,
                    sub_key: None,
                };
                let synth = SBuilt {
                    is_const: false,
                    const_str: String::new(),
                    const_int: 0,
                    arg: SArg::Set { dest, term: Some(sentinel), add_const: false },
                };
                let synth_body = SBody::Assign { op: "ASSIGNMENT".to_string(), arg: synth };
                let synth_s = SStmt { line: s.line, raw: s.raw.clone(), body: Some(synth_body.clone()) };
                let idx = build_stmt(cb, &synth_s, &synth_body, em)?;
                let set_op = ops
                    .alias("SET")
                    .map(|a| a.opcode as i32)
                    .ok_or_else(|| "指令表缺 SET 别名".to_string())?;
                em.emit(set_op, idx as i32, 0, NONE);
                em.free(ret);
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
    let idx = build_stmt(cb, stmt, &body2, em)?;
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
        Expr::IntLiteral(v, ..) => Some(*v),
        Expr::Unary { op: OperatorCode::Minus, operand , ..} => match operand.as_ref() {
            Expr::IntLiteral(v, ..) => Some(-v),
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
             line: -1, col: -1 };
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
    let zero_t = if step_const.is_none() { Some(eval_temp(&Expr::IntLiteral(0, -1, -1), cx, em)?) } else { None };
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
                arg: SArg::Expr(Some(Expr::StrLiteral(msg, -1, -1))),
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
    let idx = build_stmt(cb, &synth, &body2, em)?;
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
    line: i32,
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
            left: Box::new(select_target_read(sc, line)),
            right: Box::new(v.clone()),
            ty: OperandType::Int,
            line,
            col: -1,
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
        let range = str_case_range(select_target_read(sc, line), l, r, line);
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
            left: Box::new(select_target_read(sc, line)),
            right: Box::new(v.clone()),
            ty: OperandType::Int,
            line,
            col: -1,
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
///
/// 位置 = CASE 行、col -1（`ErbProgramCompiler.kt:1671-1672` 的 `FuncCall(..., line)`）。
fn select_target_read(sc: &SelectScope, line: i32) -> Expr {
    Expr::FuncCall {
        name: format!("{EXPR_STR_TEMP_PREFIX}{}", sc.target_slot),
        args: Vec::new(),
        ty: OperandType::Str,
        line,
        col: -1,
    }
}

/// `strCaseRange`（`Expr.kt:1042-1058`）：`!(lo > target) && !(target > hi)`（短路保序）。
///
/// 五个合成节点全部带 CASE 行、col -1（`Expr.kt:1046-1056` 只传 `line`）。
fn str_case_range(target: Expr, lo: &Expr, hi: &Expr, line: i32) -> Expr {
    let lower_ok = Expr::Unary {
        op: OperatorCode::Not,
        operand: Box::new(Expr::Binary {
            op: OperatorCode::Greater,
            left: Box::new(lo.clone()),
            right: Box::new(target.clone()),
            ty: OperandType::Int,
            line,
            col: -1,
        }),
        line,
        col: -1,
    };
    let upper_ok = Expr::Unary {
        op: OperatorCode::Not,
        operand: Box::new(Expr::Binary {
            op: OperatorCode::Greater,
            left: Box::new(target),
            right: Box::new(hi.clone()),
            ty: OperandType::Int,
            line,
            col: -1,
        }),
        line,
        col: -1,
    };
    Expr::Binary {
        op: OperatorCode::And,
        left: Box::new(lower_ok),
        right: Box::new(upper_ok),
        ty: OperandType::Int,
        line,
        col: -1,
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

/// `_CALL_BY_NAME` / `_JUMP_BY_NAME` 的 b 操作数位（`ErbProgramCompiler.kt:3744-3753`）：
/// bit31 = try、bit30 = jump（VM 走 `jumpInto` 尾跳）、bit29 = callf（仅诊断）。
const TRY_BIT: i32 = i32::MIN;
const JUMP_BIT: i32 = 0x4000_0000;
const CALLF_BIT: i32 = 0x2000_0000;

/// `emitStaticTargetNotFound`（`ErbProgramCompiler.kt:1986-1988`）：非 TRY 的静态目标缺失
/// （`GOTO $标签` 标签不存在 / 常量 `CALL`·`CALLF` 函数不存在）编一条 THROW marker 哨兵，
/// 复刻原版「装载期行级错误、执行到该行才抛 CodeEE」（`Process.cs:1017-1019`）。
/// `raw` = **触发语句的码名**（`InstructionStmt(..., rawCode.name)`），不是 "THROW "。
fn emit_static_target_not_found(
    s: &SStmt,
    code: &str,
    msg: String,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
) -> Result<(), String> {
    let synth = SStmt {
        line: s.line,
        raw: code.to_string(),
        body: Some(SBody::Plain {
            code: "THROW".to_string(),
            arg: SBuilt {
                is_const: false,
                const_str: String::new(),
                const_int: 0,
                arg: SArg::Expr(Some(Expr::StrLiteral(msg, -1, -1))),
            },
        }),
    };
    let body2 = SBody::Plain {
        code: "THROW".to_string(),
        arg: match synth.body.as_ref() {
            Some(SBody::Plain { arg, .. }) => arg.clone(),
            _ => unreachable!(),
        },
    };
    let op = ops
        .alias("THROW")
        .map(|a| a.opcode as i32)
        .ok_or_else(|| "指令表缺语句别名: THROW".to_string())?;
    let idx = build_stmt(cb, &synth, &body2, em)?;
    em.emit(op, idx as i32, 0, NONE);
    Ok(())
}

/// `compileJumpLike` 的函数名路径（`ErbProgramCompiler.kt:3138-3367`）：静态名 → `_CALL`
/// （TRY 位随产物走；TRYC 开块）；FORM 动态名 → `_EVAL_STR` + `stageArgs` + `_CALL_BY_NAME`，
/// TRYC 再走两步式（hit 标志槽 + `_JUMP_IF_TRUE` + `_JUMP → catch 体首`）。
fn emit_jump_call(
    s: &SStmt,
    code: &str,
    is_jump: bool,
    name: &CallName,
    args: &[Option<Expr>],
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
    scopes: &mut Vec<Scope>,
) -> Result<(), String> {
    let try_ = is_try(code);
    let tryc = is_tryc(code);
    let callf = code.ends_with('F');
    match name {
        CallName::Static(target) => {
            let up = target.to_uppercase();
            if !cx.calls.knows(&up) {
                // `known` 查不到（`compileJumpLike:3319-3364`）：非 TRY ⇒ THROW 哨兵；
                // TRY ⇒ 整行不发射；TRYC ⇒ 一条 `_JUMP → catch 体首`（miss 跳转）。
                if tryc {
                    let pc = em.emit(cx.o.jump, 0, 0, 0);
                    return bind_tryc_miss(scopes, code, s.line, Some(Fixup { pc, operand: 1 }));
                }
                if try_ {
                    return Ok(());
                }
                let msg = format!("没有找到指定的函数\"@{}\"", target);
                return emit_static_target_not_found(s, code, msg, ops, cb, em);
            }
            let row = pad_omitted_args(&up, args, cx.calls, cx.decls);
            let call_meta = stage_args_into(&row, Some(up.as_str()), cx, em)?;
            let mut b = row.len() as i32;
            if is_jump {
                b |= JUMP_BIT;
            }
            // 静态 `_CALL` 侧没有 callf 位（Kotlin `emitCall` 只置 JUMP/STR_RET/TRY 三位，
            // `ErbProgramCompiler.kt:2165-2168`）—— `CALLF` 的 callf 仅影响诊断名。
            if try_ {
                b |= TRY_BIT;
            }
            let pc = em.emit(cx.o.call, 0, b, NONE);
            em.out[pc].target = Some(up);
            em.record_call(pc, call_meta);
            if tryc {
                // 静态 TRYC 命中路径：目标已发射，无 miss 跳转，但块必须开（CATCH 配对）。
                bind_tryc_miss(scopes, code, s.line, None)?;
            }
            Ok(())
        }
        CallName::Form(term) => {
            // **先定名、后暂存实参**（`:3247-3251`）：名字表达式里的用户函数调用会把内层
            // 实参写进同一个 R0.. 桶区，若排在 `stageArgs` 之后就会覆盖外层已暂存的实参。
            let name_t = eval_temp(term, cx, em)?;
            let call_meta = stage_args_into(args, None, cx, em)?;
            let argc = args.len() as i32;
            let mut b = argc;
            if try_ {
                b |= TRY_BIT;
            }
            if is_jump {
                b |= JUMP_BIT;
            }
            if callf {
                b |= CALLF_BIT;
            }
            if !tryc {
                let pc = em.emit(cx.o.call_by_name, name_t as i32, b, NONE);
                em.record_call(pc, call_meta);
                em.free(name_t);
                return Ok(());
            }
            let flag = em.alloc();
            let pc = em.emit(cx.o.call_by_name, name_t as i32, b, flag as i32);
            em.record_call(pc, call_meta);
            em.free(name_t);
            let hit_pc = em.emit(cx.o.jump_if_true, flag as i32, 0, 0);
            em.free(flag);
            // miss 跳转先发，命中跳转回填到**它之后**（`patch(listOf(hit), out.here())` 在
            // `emitJumpAlways` 之后调用，`ErbProgramCompiler.kt:3272-3273`）。次序反了会把
            // 命中路径跳进 miss 跳转自身（死循环）。
            let miss_pc = em.emit(cx.o.jump, 0, 0, 0);
            let here = em.here();
            em.patch(&[Fixup { pc: hit_pc, operand: 2 }], here);
            bind_tryc_miss(scopes, code, s.line, Some(Fixup { pc: miss_pc, operand: 1 }))?;
            Ok(())
        }
    }
}

/// `compileJumpLike` 的 CALLSTR 支（`ErbProgramCompiler.kt:3148-3186`）：整串「函数名(实参)」
/// 运行期解析 ⇒ 名字表达式 `evalTemp` 进槽 + `_CALL_STR`(245) 一条（`a`=名字槽、
/// `b`=bit31 try | bit30 jump、`c`=返回槽 / TRYC 作命中标志槽）。
///
/// 两处容易漏掉的口径：
/// 1. **`maxArgc` 必须先抬到 `RUNTIME_CALL_STAGE_SLOTS`(64)**（`:3156-3158`）—— `_CALL_STR`
///    的 argc 运行期才定，被调帧的实参由 VM 写进调用方 `R0..`，故本帧要留整段暂存区；
///    该值决定 probe 遍量出的 `tempBase`，漏抬会让含 CALLSTR 的函数**全部临时槽号偏低**。
/// 2. **不发射实参求值、不登记 callArgs**（`:3151-3152`）：实参在串内，运行期由
///    `onRuntimeCallArgs` 投递；编译期多发一条 `_EVAL_*` 就是硬差异。
fn emit_call_str(
    s: &SStmt,
    code: &str,
    term: &Expr,
    cx: &Ctx,
    em: &mut Emitter,
    scopes: &mut Vec<Scope>,
) -> Result<(), String> {
    /// `RUNTIME_CALL_STAGE_SLOTS`（`ErbProgramCompiler.kt:3732`）：语料最大形参数 50 之上留余量。
    const RUNTIME_CALL_STAGE_SLOTS: usize = 64;
    if em.max_argc < RUNTIME_CALL_STAGE_SLOTS {
        em.max_argc = RUNTIME_CALL_STAGE_SLOTS;
    }
    let name_t = eval_temp(term, cx, em)?;
    let b = TRY_BIT | if code.contains("JUMP") { JUMP_BIT } else { 0 };
    if !is_tryc(code) {
        em.emit(cx.o.call_str, name_t as i32, b, NONE);
        em.free(name_t);
        return Ok(());
    }
    // TRYCCALLSTR 两步式（`:3167-3185`）：口径与 FORM 系 TRYC 分支逐条同形。
    let flag = em.alloc();
    em.emit(cx.o.call_str, name_t as i32, b, flag as i32);
    em.free(name_t);
    let hit = em.emit(cx.o.jump_if_true, flag as i32, 0, 0);
    em.free(flag);
    let miss = em.emit(cx.o.jump, 0, 0, 0);
    let here = em.here();
    em.patch(&[Fixup { pc: hit, operand: 2 }], here);
    bind_tryc_miss(scopes, code, s.line, Some(Fixup { pc: miss, operand: 1 }))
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
    code: &str,
    name: &str,
    args: &[Option<Expr>],
    cx: &Ctx,
    ops: &OpcodeTable,
    cb: &mut CodeBuilder,
    em: &mut Emitter,
) -> Result<(), String> {
    // 静态目标缺失（compileJumpLike:3319-3364 的 known 判据）：CALL/CALLF 与 JUMP 同源，
    // 非 TRY 一律编 THROW 哨兵复刻原版的**行级错误**时序（装载照常完成、执行到该行才抛）——
    // 原版判据 CALL_Instruction.SetJumpTo（spec: FunctionIdentifier.cs:3532-3535）与
    // CALLF_Instruction.SetJumpTo（:1133-1143）→ line.IsError = true；
    // 文案 = Lang.NotDefinedFunc（lang.emuera-zhs.xml:520）。
    // 语料判例（eraQueenA+）：CALL SET_SLAVE_AFTERWARDS / CALL FREE_MISSION_CHECK /
    // CALL FREE_MISSION_CONFIRM 三处目标在语料里根本不存在（唯一命中是被注释掉的那行）。
    let up = name.to_uppercase();
    if !cx.calls.knows(&up) {
        let msg = format!("没有找到指定的函数\"@{name}\"");
        return emit_static_target_not_found(s, code, msg, ops, cb, em);
    }
    let row = pad_omitted_args(name, args, cx.calls, cx.decls);
    let call_meta = stage_args_into(&row, Some(name), cx, em)?;
    let pc = em.emit(cx.o.call, 0, row.len() as i32, NONE);
    em.out[pc].target = Some(name.to_string());
    em.record_call(pc, call_meta);
    Ok(())
}

/// `stageArgs` 的发射段（`ErbProgramCompiler.kt:2039-2096`）：**升序求值进临时槽** →
/// 按 int / str 两个独立桶从 0 归位（槽号 ≠ 桶号才发 `_MOV_INT` / `_MOV_STR`）→ `free` →
/// 末尾把 `row.size` 推进函数级 `maxArgc`（`:2094`）。
///
/// 桶号与临时槽共用槽空间，故函数级临时起点必须 ≥ `maxArgc`；该上限由 [`emit_unit`] 的
/// 探测遍量出。
fn stage_args_into(
    row: &[Option<Expr>],
    target: Option<&str>,
    cx: &Ctx,
    em: &mut Emitter,
) -> Result<Vec<CallArg<'static>>, String> {
    let mut temps = Vec::with_capacity(row.len());
    let mut eval_pcs = Vec::with_capacity(row.len());
    for a in row {
        let t = em.alloc();
        let mut pc = -1i32;
        match a {
            Some(e) => {
                pc = eval_expr_into(e, t, cx, em)? as i32;
            }
            // 省略位补 0：`out.emit(_SET_INT, local(t), constant(0), 0)`（`:2040-2043`）。
            None => {
                em.emit_hint(cx.o.set_int, t as i32, 0, 0, OperandHint::Const(0));
            }
        }
        temps.push(t);
        eval_pcs.push(pc);
    }
    // `VarArgSite` 登记（`ErbProgramCompiler.kt:2061-2066`）：只记**变量实参**的值指令；
    // 是否 REF 位留到全部函数编译完后按被调 `#DIM REF` 再判（`patch_ref_arg_evals`）。
    if let Some(name) = target {
        let up = name.to_uppercase();
        for (i, a) in row.iter().enumerate() {
            if eval_pcs[i] < 0 {
                continue;
            }
            let Some(e) = a.as_ref() else { continue };
            if !matches!(e, Expr::VarRef { .. }) {
                continue;
            }
            em.ref_sites.push(RefArgSite {
                target: up.clone(),
                position: i as u32,
                eval_pc: em.base_pc as i32 + eval_pcs[i],
                is_str: e.operand_type() == OperandType::Str,
            });
        }
    }
    let (mut int_bucket, mut str_bucket) = (0i32, 0i32);
    // R9-E D4：与 Kotlin `stageArgs`（ErbProgramCompiler.kt:2069-2092）逐位同源的元数据。
    // position = 补位后下标 i；bucket = int/str 各自按出现序的独立桶号（两套桶共用槽号，
    // 故 int 位与 str 位可同为 0，探针 pc=15 已验证）；present = 补位后该位是否非 null；
    // name = 裸 VarRef 实参名（其余 None）；is_float = FLOAT 形参位（位型落 int 桶）。
    let mut meta: Vec<CallArg<'static>> = Vec::with_capacity(row.len());
    for (i, a) in row.iter().enumerate() {
        let t = temps[i];
        let ty = a.as_ref().map(|e| call_arg_ty(e, cx));
        let is_str = ty == Some(OperandType::Str);
        let is_float = ty == Some(OperandType::Float);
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
        let name = match a {
            Some(Expr::VarRef { name, .. }) => Some(Cow::Owned(name.clone())),
            _ => None,
        };
        meta.push(CallArg {
            position: i as u32,
            bucket: bucket as u32,
            is_str,
            present: a.is_some(),
            is_float,
            name,
        });
    }
    if row.len() > em.max_argc {
        em.max_argc = row.len();
    }
    Ok(meta)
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
    // Kotlin 的同位短路还带 `&& rowArgs.none { it == null }`（`ErbProgramCompiler.kt:2133`）：
    // 只按长度判会把**中间省略位**漏掉 —— `RANDLIPS_CN(, x)` 对 `@RANDLIPS_CN(ARG = -1, ARGS)`
    // 长度已齐、但第 0 位是省略位，基线照样补 `Def[0] = -1`（`CalledFunction.cs:165-172`），
    // 漏判就退化成 `_SET_INT 0`（硬差异判例 `M_KOJO_MESSAGE_COM_K11_91_1` pc 1226985）。
    if size == given.len() && given.iter().all(|g| g.is_some()) {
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
///
/// **常量名只认整数常量**（`#DIM CONST NAME = 3`）：Kotlin 侧的常量名折叠走
/// `ParamConsts.ints`（`LineParser.kt:909-917` 的 `foldConstDefault`），表里只有整数——
/// `#DIMS CONST nt = "Item"` 这类**字符串常量名折不进去**，Kotlin 记 `ParamDefault(null)`
/// 后不补位，调用点省略位落 `_SET_INT 0`（原版同位是 `ArgCanOnlyConst` 判错，见
/// `ErbLoader.cs:724-728` 的 `Restructure(exm) as SingleTerm` 只为字面量/整数常量成立）。
/// 判例 CAN_PHARMA → `QOL_CraftingDeny(R_ID)`：基线补第二位 `0`（const 9）、第三位 `1`，
/// 本侧曾把 `nType_Item = "Item"` 补成字符串 ⇒ `_SET_STR` vs 基线 `_SET_INT` 硬差异。
fn injectable_default(d: &Expr, decls: &DeclTypes) -> Option<Expr> {
    match d {
        Expr::IntLiteral(_, ..) | Expr::StrLiteral(_, ..) => Some(d.clone()),
        Expr::VarRef { name, is_const: true, indices, .. } if indices.is_empty() => decls.konst_injectable(name).cloned(),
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
                let e2 = lower_expr(e, cx, em)?;
                em.emit_expr(cx.o.retf, 0, 0, 0, &e2);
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
///
/// 返回**值指令的局部 pc**（`_SET_*`/`_EVAL_*`；REF 实参回填按它定位，`ErbProgramCompiler.kt:1074`）。
fn eval_expr_into(e: &Expr, t: usize, cx: &Ctx, em: &mut Emitter) -> Result<usize, String> {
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
) -> Result<usize, String> {
    let mark = em.pending.len();
    let e2 = lower_expr(e, cx, em)?;
    let pc = match &e2 {
        Expr::IntLiteral(v, ..) => em.emit_hint(cx.o.set_int, t as i32, 0, 0, OperandHint::Const(*v)),
        Expr::StrLiteral(v, ..) => em.emit_hint(cx.o.set_str, t as i32, 0, 0, OperandHint::Str(v.clone())),
        _ => match ty {
            OperandType::Int => em.emit_expr(cx.o.eval_int, 0, t as i32, 0, &e2),
            OperandType::Str => em.emit_expr(cx.o.eval_str, 0, t as i32, 0, &e2),
            // `#DIMF` 浮点实参 / `#FUNCTIONF` 浮点值：`evalTempFloatBits`（`:1112-1128`）——
            // 求值结果按 `doubleToRawLongBits` **位型落整型槽**，运行期再按浮点重解释。
            OperandType::Float => em.emit_expr(cx.o.eval_float, 0, t as i32, 0, &e2),
        },
    };
    em.drain_rets(mark);
    Ok(pc)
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
    let fused = !matches!(e2, Expr::IntLiteral(_, ..) | Expr::StrLiteral(_, ..))
        && arg_ty(&e2, cx.u, cx.decls, cx.calls) == OperandType::Int;
    if fused {
        let pc = em.emit_expr(cx.o.eval_int_jz, 0, t as i32, 0, &e2);
        em.drain_rets(mark);
        em.free(t);
        return Ok(Fixup { pc, operand: 3 });
    }
    match &e2 {
        Expr::IntLiteral(v, ..) => em.emit_hint(cx.o.set_int, t as i32, 0, 0, OperandHint::Const(*v)),
        Expr::StrLiteral(v, ..) => em.emit_hint(cx.o.set_str, t as i32, 0, 0, OperandHint::Str(v.clone())),
        _ => match arg_ty(&e2, cx.u, cx.decls, cx.calls) {
            OperandType::Int => return Err("INT 条件应已走融合分支（内部错误）".to_string()),
            OperandType::Str => em.emit_expr(cx.o.eval_str, 0, t as i32, 0, &e2),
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
        // `SpColorArgument` / `SpTimesArgument` / `SpSwapVarArgument` / `SpVarsizeArgument`：
        // Kotlin `lowerArgument`（`ErbProgramCompiler.kt:2841-3024`）**没有**这些形态的降级臂
        // ⇒ 参数里的表达式位调用不发射前导 `_CALL`（判据：`SETCOLOR CALC_ALPHA_COLOR(...)`
        // 基线整函数只有一条 marker，见 `SBody::Plain` 的发射注释）。故整支原样返回。
        // `SpSortcharaArgument` 在 Kotlin `lowerArgument` 里**没有**降级臂（排序键是 `VarRef`）⇒ 原样。
        SArg::Color(_) | SArg::Times { .. } | SArg::Varsize(_) | SArg::SortChara { .. } => Ok(a.clone()),
        // `IntAsignArgument` / `StrAsignArgument`（VARI / VARS）：Kotlin `lowerArgument`
        // （`ErbProgramCompiler.kt:2841-3024`）**没有**这两族的降级臂 ⇒ 初值项原样落池。
        // （VARI 的初值只在不带维时存在，形态是纯常量/算术式；带用户方法调用的写法在语料里
        // 未出现，真出现也照 Kotlin 原样保留节点，不在这里自造 `_CALL`。）
        SArg::IntAsign(_) | SArg::StrAsign(_) => Ok(a.clone()),
        // SpGetIntArgument（SAVENOS / PRINTCPERLINE）：目标恒是 `VarRef`，Kotlin `lowerArgument`
        // （ErbProgramCompiler.kt:2841-3024）没有该形态的降级臂 ⇒ 原样返回（同上一条口径）。
        SArg::GetInt { .. } => Ok(a.clone()),
        SArg::VarSet(v) => {
            // `SpVarSetArgument` 在 Kotlin `lowerArgument`（`ErbProgramCompiler.kt:2925-2929`）
            // 里**只降 term/start/end，不降 dest**：
            // `SpVarSetArgument(a.dest, t, st, en)` 原样带回 dest。
            // 旧实现在这里也 `lower_expr(dest)`，于是 `VARSET COM_FORBIDDEN:(NAME_TO_CHARA(…)):0, 1`
            // 的下标调用被**多降一次**、多发 `_SET_STR/_MOV_STR/_CALL` 三条
            // （eraFL `QST_QUEST_57_FINISHED` 等 4 个函数实测 +3 条/函数，指令流整体 +62）。
            // 赋值语句的左值降级在 `SBody::Assign` 的 `lower_built` → `SArg::Set` 里做（那支与
            // Kotlin 的 `lowerVarRef(s.dest)` 对应），与 VARSET 无交集。
            let VarSetArg { dest, term, start, end } = &**v;
            let d = dest.clone();
            let mut out = [None, None, None];
            for (k, e) in [term, start, end].iter().enumerate() {
                if let Some(x) = e {
                    out[k] = Some(lower_expr(x, cx, em)?);
                }
            }
            let [term, start, end] = out;
            Ok(SArg::VarSet(Box::new(VarSetArg { dest: d, term, start, end })))
        }
        // 输入族：`SpInputsArgument` / `SpTInputsArgument` 在 `lowerArgument` 里**有降级臂**
        // （`ErbProgramCompiler.kt` 的 `is SpInputsArgument` / `is SpTInputsArgument`，与
        // `SETCOLOR` 的 `SpColorArgument` 相反），逐槽位递归降级。
        SArg::SpInputs(v) => {
            let SpInputsArg { def, mouse, can_skip } = &**v;
            let mut out = [None, None, None];
            for (k, e) in [def, mouse, can_skip].iter().enumerate() {
                if let Some(x) = e {
                    out[k] = Some(lower_expr(x, cx, em)?);
                }
            }
            let [def, mouse, can_skip] = out;
            Ok(SArg::SpInputs(Box::new(SpInputsArg { def, mouse, can_skip })))
        }
        SArg::SpTInputs(v) => {
            let SpTInputsArg { time, def, disp, timeout, mouse, can_skip } = &**v;
            let mut out = [None, None, None, None, None, None];
            for (k, e) in [time, def, disp, timeout, mouse, can_skip].iter().enumerate() {
                if let Some(x) = e {
                    out[k] = Some(lower_expr(x, cx, em)?);
                }
            }
            let [time, def, disp, timeout, mouse, can_skip] = out;
            Ok(SArg::SpTInputs(Box::new(SpTInputsArg { time, def, disp, timeout, mouse, can_skip })))
        }
        // `SpSwapCharaArgument` 同样在 `lowerArgument` 里有降级臂
        // （`ErbProgramCompiler.kt:2971` `is SpSwapCharaArgument ->`），两槽逐项降级。
        SArg::SpSwap { x, y } => {
            let x = match x {
                Some(e) => Some(lower_expr(e, cx, em)?),
                None => None,
            };
            let y = match y {
                Some(e) => Some(lower_expr(e, cx, em)?),
                None => None,
            };
            Ok(SArg::SpSwap { x, y })
        }
        // `SpCallSharpArgument`（`ErbProgramCompiler.kt:3016-3020`）：**只降 `rowArgs`**，
        // `funcNameTerm`（插件方法名）与 `subNames` 原样带回。
        SArg::CallSharp { name, subs, args } => {
            let mut out = Vec::with_capacity(args.len());
            for a in args {
                out.push(match a {
                    Some(x) => Some(lower_expr(x, cx, em)?),
                    None => None,
                });
            }
            Ok(SArg::CallSharp { name: name.clone(), subs: subs.clone(), args: out })
        }
        // 数据节家族（`PrintDataStmt` / `DataStmt` / `DataListStmt`）在
        // `lowerStatementForPool` 里**整条豁免**，参数里的表达式位调用不降级
        // （`ErbProgramCompiler.kt:2789-2801`）；这两支只为穷尽性存在，恒原样返回。
        // `BitArgument`（`:2999-3003`）：目标 `VarRef` **不降**，只降位序号项。
        SArg::Bit { dest, bits } => {
            let mut out = Vec::with_capacity(bits.len());
            for e in bits {
                out.push(lower_expr(e, cx, em)?);
            }
            Ok(SArg::Bit { dest: dest.clone(), bits: out })
        }
        // `internOpt` 槽序列：按 tag 还原到 Kotlin 的具体形态，再照该形态的降级臂走——
        // 目标槽（`SpArrayControlArgument`/`SpArrayShiftArgument`/`SpCVarSetArgument`/
        // `SpPowerArgument` 的 `dest`）与 `SpSwapVarArgument` 的整支**不降**。
        SArg::Opts { tag, items } => {
            let keep_dest = matches!(tag, 13 | 14 | 18 | 30);
            let mut out = Vec::with_capacity(items.len());
            for (i, e) in items.iter().enumerate() {
                let skip = *tag == 41 || (keep_dest && i == 0);
                out.push(match e {
                    Some(x) if !skip => Some(lower_expr(x, cx, em)?),
                    _ => e.clone(),
                });
            }
            Ok(SArg::Opts { tag: *tag, items: out })
        }
        // `SpSplitArgument`（`:2957-2961`）：只降 `targetStr`/`split`；`num` 是 `VarRef` 位，不降。
        SArg::Split(v) => {
            let SplitArg { target, split, dest_name, num } = &**v;
            Ok(SArg::Split(Box::new(SplitArg {
                target: match target { Some(e) => Some(lower_expr(e, cx, em)?), None => None },
                split: match split { Some(e) => Some(lower_expr(e, cx, em)?), None => None },
                dest_name: dest_name.clone(),
                num: num.clone(),
            })))
        }
        // `SpHtmlSplitArgument`（`:2962-2965`）：只降 `targetStr`。
        SArg::HtmlSplit(v) => {
            let HtmlSplitArg { target, dest_name, num } = &**v;
            Ok(SArg::HtmlSplit(Box::new(HtmlSplitArg {
                target: match target { Some(e) => Some(lower_expr(e, cx, em)?), None => None },
                dest_name: dest_name.clone(),
                num: num.clone(),
            })))
        }
        // `SpArraySortArgument`（`:2952-2956`）：目标不降，只降两个序号。
        SArg::ArraySort(v) => {
            let ArraySortArg { dest, sort, num1, num2 } = &**v;
            Ok(SArg::ArraySort(Box::new(ArraySortArg {
                dest: dest.clone(),
                sort: *sort,
                num1: match num1 { Some(e) => Some(lower_expr(e, cx, em)?), None => None },
                num2: match num2 { Some(e) => Some(lower_expr(e, cx, em)?), None => None },
            })))
        }
        // `SpPrintImgArgument`（`ErbProgramCompiler.kt:2976-2984`）：name / nameb / namem /
        // 参数列逐项降级（px 位保真）。
        SArg::PrintImg(v) => {
            let crate::args::PrintImgArg { name, nameb, namem, params } = &**v;
            let n = lower_expr(name, cx, em)?;
            let lower_opt = |e: &Option<Expr>, cx: &Ctx, em: &mut Emitter| -> Result<Option<Expr>, String> {
                match e {
                    Some(x) => Ok(Some(lower_expr(x, cx, em)?)),
                    None => Ok(None),
                }
            };
            let nb = lower_opt(nameb, cx, em)?;
            let nm = lower_opt(namem, cx, em)?;
            let parts = match params {
                None => None,
                Some(v) => {
                    let mut out = Vec::with_capacity(v.len());
                    for (t, px) in v {
                        let x = match t {
                            Some(x) => Some(lower_expr(x, cx, em)?),
                            None => None,
                        };
                        out.push((x, *px));
                    }
                    Some(out)
                }
            };
            Ok(SArg::PrintImg(Box::new(crate::args::PrintImgArg { name: n, nameb: nb, namem: nm, params: parts })))
        }
        // `SpPrintShapeArgument`（`:2984-2987`）：逐槽降（含 px 位保真）。
        SArg::PrintShape(params) => {
            let mut out = Vec::with_capacity(params.len());
            for (e, px) in params {
                let v = match e { Some(x) => Some(lower_expr(x, cx, em)?), None => None };
                out.push((v, *px));
            }
            Ok(SArg::PrintShape(out))
        }
        SArg::PrintData { .. } | SArg::StrData { .. } => Ok(a.clone()),
        // `ExpressionsArgument`（`ErbProgramCompiler.kt:2850-2853`）：逐项降级，`types` 原样。
        SArg::Expressions(items) => {
            let mut out = Vec::with_capacity(items.len());
            for (ty, e) in items {
                let v = match e {
                    Some(x) => Some(lower_expr(x, cx, em)?),
                    None => None,
                };
                out.push((*ty, v));
            }
            Ok(SArg::Expressions(out))
        }
        // `SpDtColumnOptions`（`ErbProgramCompiler.kt:2993-2998`）：降 `dt` / `column` /
        // `values` 三处表达式位，`options`（线值 `DT_DEFAULT`）原样。
        SArg::DtColumn(v) => {
            let DtColumnArg { dt, column, cols, exprs } = &**v;
            let d = match dt {
                Some(e) => Some(lower_expr(e, cx, em)?),
                None => None,
            };
            let c = match column {
                Some(e) => Some(lower_expr(e, cx, em)?),
                None => None,
            };
            let mut ev = Vec::with_capacity(exprs.len());
            for e in exprs {
                ev.push(match e {
                    Some(x) => Some(lower_expr(x, cx, em)?),
                    None => None,
                });
            }
            Ok(SArg::DtColumn(Box::new(DtColumnArg { dt: d, column: c, cols: cols.clone(), exprs: ev })))
        }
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
        Expr::FuncCall { name, args, ty, line, col } => {
            // 形状内联先行（`tryInlineShape`，`ErbProgramCompiler.kt:2654`）：单参 int
            // 表达式位、实参无嵌套调用、体形状命中 ⇒ 整个调用折成表达式树，**不发射指令**。
            if *ty == OperandType::Int && args.len() == 1 {
                if let Some(Some(arg)) = args.first() {
                    if let Some(shape) = cx.calls.inline_shape(name, arg, *line, *col) {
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
                    let call_meta = stage_args_into(&row, Some(name), cx, em)?;
                    // 调用方帧的匿名返回临时槽（`ret = alloc(); emitCall(..., local(ret))`）。
                    let ret = em.alloc();
                    let b = (row.len() as i32) | if is_str { STR_RET_BIT } else { 0 };
                    let pc = em.emit(cx.o.call, 0, b, ret as i32);
                    em.out[pc].target = Some(name.to_uppercase());
                    em.record_call(pc, call_meta);
                    em.pending.push(ret);
                    // 降级产物 = 零参哨兵（读调用方帧局部槽）；外层 `_EVAL_*` 挂在它上面。
                    let (sentinel, sty) = if is_str {
                        (format!("{EXPR_STR_TEMP_PREFIX}{ret}"), OperandType::Str)
                    } else {
                        (format!("{EXPR_TEMP_PREFIX}{ret}"), OperandType::Int)
                    };
                    Ok(Expr::FuncCall { name: sentinel, args: Vec::new(), ty: sty, line: *line, col: *col })
                }
                None => {
                    // 内建/未知名：节点保持（运行期求值），但**实参里的调用仍要降级**
                    // （内建实参是严格求值位，`:2221-2243` 的 `lowerExpr` 对它们照常递归）。
                    Ok(Expr::FuncCall { name: name.clone(), args: lowered, ty: *ty, line: *line, col: *col })
                }
            }
        }
        Expr::Binary { op, left, right, ty, line, col } => {
            if matches!(
                op,
                OperatorCode::And | OperatorCode::Or | OperatorCode::Nand | OperatorCode::Nor
            ) {
                // 短路右位不前移（`:2261-2266`）；形状内联照做（`padRuntimeCalls:2308-2309`）。
                let l = lower_expr(left, cx, em)?;
                let r = fold_lazy(cx.calls, cx.decls, right);
                return Ok(Expr::Binary { op: *op, left: Box::new(l), right: Box::new(r), ty: *ty, line: *line, col: *col });
            }
            let right_first = matches!(op, OperatorCode::Div | OperatorCode::Mod)
                || (matches!(op, OperatorCode::Mult)
                    && *ty == OperandType::Str
                    && left.operand_type() == OperandType::Str);
            if right_first {
                let r = lower_expr(right, cx, em)?;
                let l = lower_expr(left, cx, em)?;
                Ok(Expr::Binary { op: *op, left: Box::new(l), right: Box::new(r), ty: *ty, line: *line, col: *col })
            } else {
                let l = lower_expr(left, cx, em)?;
                let r = lower_expr(right, cx, em)?;
                Ok(Expr::Binary { op: *op, left: Box::new(l), right: Box::new(r), ty: *ty, line: *line, col: *col })
            }
        }
        Expr::Ternary { cond, if_true, if_false, ty, line, col } => {
            // 两分支是短路位，不前移（`:2224-2231`）；形状内联照做（`padRuntimeCalls:2308-2309`）。
            let c = lower_expr(cond, cx, em)?;
            Ok(Expr::Ternary {
                cond: Box::new(c),
                if_true: Box::new(fold_lazy(cx.calls, cx.decls, if_true)),
                if_false: Box::new(fold_lazy(cx.calls, cx.decls, if_false)),
                ty: *ty,
                line: *line,
                col: *col,
            })
        }
        Expr::Unary { op, operand, line, col } => {
            Ok(Expr::Unary { op: *op, operand: Box::new(lower_expr(operand, cx, em)?), line: *line, col: *col })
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
        Expr::Form { parts, line, col } => {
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
                            // `\@cond?真#假\@` 两分支是短路位（`:2252-2258`）；形状内联照做。
                            FormConv::YenAt { if_true, if_false } => FormConv::YenAt {
                                if_true: Box::new(fold_lazy(cx.calls, cx.decls, if_true)),
                                if_false: Box::new(fold_lazy(cx.calls, cx.decls, if_false)),
                            },
                        };
                        FormPart::Embedded { expr: Box::new(x), conv: c }
                    }
                });
            }
            Ok(Expr::Form { parts: out, line: *line, col: *col })
        }
        // 字面量 / `NullTerm` / `UnaryAfter`（操作数必为 VarRef 自增位）不降级。
        _ => Ok(e.clone()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 测试侧空发射器：`build_stmt` 自 W1-1b 起要收 `&mut Emitter`（局部语句池的宿主）。
    /// 本模块是 `family` 的子模块，可直接用私有字段构造。
    fn test_emitter() -> Emitter {
        Emitter {
            out: Vec::new(),
            line: 0,
            next_temp: 0,
            free_temps: VecDeque::new(),
            pending: Vec::new(),
            max_argc: 0,
            labels: Vec::new(),
            label_fixups: Vec::new(),
            label_names: std::collections::HashSet::new(),
            expr_src: Vec::new(),
            call_src: Vec::new(),
            ref_sites: Vec::new(),
            base_pc: 0,
            stmts: LocalStmtPool::new(),
        }
    }

    /// 测试侧便捷入口：单条 `build_stmt` 后立刻把局部语句池归并进 `cb`（`base` = 当前全局条数），
    /// 返回**全局**语句下标 —— 等价于 W1-1b 之前的「`build_stmt` 直写 cb」形态。
    fn build_stmt_into(cb: &mut CodeBuilder, s: &SStmt, body: &SBody) -> u32 {
        let mut em = test_emitter();
        let local = build_stmt(cb, s, body, &mut em).unwrap();
        let c = em.stmts.commit(cb);
        c.map[local as usize]
    }

    /// `CHARADATA` 修饰词要带出 `VarInfo.char_data`：它决定「chara 隐含维 + 显式维」的收下标口径
    /// （`UserDefinedVariableData.cs:437` 的 `Dimension` 只数显式维、`:442-445` 限制引用最多三下标；
    /// `expr.rs` 的 `build_variable_term` 按该标志多收一个 chara 下标）。漏它，`CHILD_SEX:44:1`
    /// 会被判「变量 CHILD_SEX 的下标过多」，语句整条掉出可覆盖。
    #[test]
    fn parse_dim_decl_ex_keeps_charadata_flag() {
        let d = parse_dim_decl_ex("#DIM CHARADATA SAVEDATA CHILD_SEX, 101").expect("带修饰词的一维整型声明");
        assert_eq!(d.name, "CHILD_SEX", "变量名大写，修饰词不算名字");
        assert_eq!(d.ty, OperandType::Int);
        assert_eq!(d.dim, 1, "维度只数显式维");
        assert!(d.char_data, "CHARADATA 标志必须带出");

        let d = parse_dim_decl_ex("#DIMS CHARADATA SAVEDATA CHILDNAME, 101").expect("字符串 chara 变量");
        assert_eq!((d.ty, d.dim, d.char_data), (OperandType::Str, 1, true));

        // `#DIM CHARADATA CV, 10, 10`：显式二维 + chara 维 = 引用三下标（C# 上限）。
        let d = parse_dim_decl_ex("#DIM CHARADATA CV, 10, 10").expect("二维 chara 变量");
        assert_eq!((d.dim, d.char_data), (2, true));

        // 反证：不带 CHARADATA 的声明不得凭修饰词列表就置标志（`CONST`/`DYNAMIC` 与它无关）。
        let d = parse_dim_decl_ex("#DIM CONST X, 10").expect("常量声明");
        assert!(!d.char_data);
        let d = parse_dim_decl_ex("#DIMS DYNAMIC NAME").expect("动态字符串声明");
        assert!(!d.char_data);
        assert_eq!(d.dim, 1, "裸声明按 clamp(1,3) 记 1 维");
    }

    /// `REF` 声明（函数形参）的维数 = 名字后**顶层逗号个数**，与段内是否有字面量无关：
    /// C# `UserDefinedVariableData.cs:300-322` 在 REF 分支里每遇一个 `,` 就 `list.Add(0)`
    /// （尺寸槽恒 0、由调用方实参决定 ⇒ 空段合法），`:437` 取 `list.Count` 当 `Dimension`，
    /// `:451-454` REF 直接 return（不做尺寸乘积校验）。
    ///
    /// 判例（语料 `集合.ERB:87`）：`#DIM REF 集合, , ` 是 **2 维**，其函数 `SYUGOS_GETDATA` 的
    /// `集合:人数:0`（`集合.ERB:99`）与 `SETBIT 集合:人数:1, 0`（`:103`）都写两个下标；
    /// 按「非空段」计数会得 1 维，整族被判「变量 集合 的下标过多」掉出可覆盖。
    #[test]
    fn ref_dim_decl_counts_commas_not_segments() {
        // 语料原文（名字后两个逗号 + 行尾空格/注释）。
        let d = parse_dim_decl_ex("#DIM REF 集合, , ").expect("REF 形参声明");
        assert_eq!((d.name.as_str(), d.dim), ("集合", 2), "REF 每逗号占一个尺寸槽 ⇒ 2 维");
        let d = parse_dim_decl_ex("#DIM REF 集合, , ;集合:X:Y").expect("带行内注释");
        assert_eq!(d.dim, 2, "行内 `;` 注释不参与维数计数");
        // 省略尺寸的 REF（`#DIM REF 人数`）= 1 维（C# 走 `wc.EOL` 分支 `list.Add(1)`）。
        let d = parse_dim_decl_ex("#DIM REF 人数").expect("一维 REF 形参");
        assert_eq!(d.dim, 1);
        // 三个逗号 = 3 维（C# 上限 `:446-449`）。
        let d = parse_dim_decl_ex("#DIM REF X, , ,").expect("三维 REF 形参");
        assert_eq!(d.dim, 3);
        // 反证：非 REF 声明照旧数**非空段**（空段非法），`#DIM 集合, 人物数量上限, 3` = 2 维。
        let d = parse_dim_decl_ex("#DIM 集合, 人物数量上限, 3").expect("私有二维数组");
        assert_eq!(d.dim, 2, "非 REF 声明不因第一个空段被算多");
        let d = parse_dim_decl_ex("#DIM REF_FLAG_NOT_KEYWORD, 10").expect("名字里含 REF 前缀不触发 REF 口径");
        assert_eq!(d.dim, 1, "修饰词按整词判，不做前缀匹配");
    }
    fn bare(name: &str) -> Unit {
        Unit {
            name: name.to_string(),
            file: String::new(),
            arity: 0,
            defaults: Vec::new(),
            is_method: false,
            is_only: false,
            is_pri: false,
            is_later: false,
            returns_float: false,
            returns_str: false,
            line: 0,
            stmts: Vec::new(),
            unsupported: 0,
            form_skips: 0,
            local_vars: std::collections::HashMap::new(),
            local_refs: Vec::new(),
            classes: std::collections::HashMap::new(),
            case_fails: Vec::new(),
            parse_fails: Vec::new(),
        }
    }

    /// `#DIMS CHARADATA SAVEDATA CHILDNAME, 101`：修饰词按**词**判（`CorpusScan.kt:213-222`），
    /// 角色位与维数各自独立 —— 1 维 + 角色位 = 引用点两个下标（`SymbolLinkAudit.kt:344`）。
    #[test]
    fn dim_decl_records_charadata_bit() {
        let d = parse_dim_decl_ex("#DIMS CHARADATA SAVEDATA CHILDNAME, 101").unwrap();
        assert_eq!((d.name.as_str(), d.ty, d.dim, d.char_data), ("CHILDNAME", OperandType::Str, 1, true));
        // 无修饰词的普通声明不得带角色位（否则单下标引用会被补成 TARGET+下标）。
        let d2 = parse_dim_decl_ex("#DIMS L_CALL, 10").unwrap();
        assert_eq!((d2.dim, d2.char_data), (1, false));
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
                            indices: vec![Expr::IntLiteral(192, -1, -1)],
                            is_no_arg: true,
                            ty: OperandType::Int,
                            is_const: false,
                            sub_key: None,
                        },
                        term: Some(Expr::FuncCall {
                            name: "f".to_string(),
                            args: Vec::new(),
                            ty: OperandType::Int,
                         line: -1, col: -1 }),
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
        let a = build_stmt_into(&mut cb, &s, body);
        let b = build_stmt_into(&mut cb, &s, body);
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
        build_stmt_into(&mut cb, &s, s.body.as_ref().unwrap());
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
                    arg: SArg::Expr(Some(Expr::StrLiteral("行".to_string(), -1, -1))),
                },
            }),
        };
        build_stmt_into(&mut cb, &print, print.body.as_ref().unwrap());
        let mut em = test_emitter();
        build_synth_result_zero(&mut cb, &mut em);
        em.stmts.commit(&mut cb);
        let pool = cb.stmt_pool_snapshot();
        let back = crate::ir::stmt_pool_roundtrip(&pool).unwrap();
        assert_eq!(back, pool);
        assert_eq!(back.stmts.len(), 3);
    }

    /// `RESTART`：**不入池**，只发一条回边 `_JUMP`。Kotlin 是 `backJump(entryPc, s.line)`
    /// （`ErbProgramCompiler.kt:1306-1308`）；本侧函数指令流局部 pc 从 0 起（Kotlin 的 `entryPc`
    /// 在入口前零发射，`:492-500`）⇒ 目标恒 0、相对位移 = `0 - (0+1)` = -1。
    /// C# 锚：`RESTART_Instruction` 的 `state.JumpTo(func.ParentLabelLine)`（`FunctionIdentifier.cs:3288-3298`）。
    #[test]
    fn restart_emits_single_back_jump_without_pool_record() {
        let ops = opcodes();
        let calls = Calls::default();
        let mut u = bare("S");
        u.stmts = vec![SStmt { line: 7, raw: "RESTART".into(), body: Some(SBody::Restart) }];
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &ops, &calls, &DeclTypes::default(), &mut cb).unwrap();
        let jmp = opcode_by_name(&ops, "_JUMP").unwrap() as i32;
        assert_eq!(p[0].inst.op, jmp, "RESTART 只发无条件 `_JUMP`");
        assert_eq!(p[0].inst.a, -1, "回边到函数入口 pc 0 ⇒ 0-(0+1)");
        assert_eq!(p[0].line, 7);
        // 池里只有非方法帧的合成收尾 `RESULT = 0` 一条 ⇒ RESTART 自己没贡献任何池记录。
        assert_eq!(cb.stmt_count(), 1);
        assert_eq!(cb.stmt_string(cb.statement(0).unwrap().raw), Some("RESULT = 0"));
    }

    /// 契约 §3.0-7(b) 的端到端判据：**同一 `cb` 连跑两个 unit**。
    ///
    /// 1) 第二个 unit 的语句池槽必须落在**全局高位**（第一条 unit 之后），不是从 0 重新数；
    /// 2) 语句池归并只在第一个 unit 的基线上**追加**（重排会让 marker 的 `a` 落回 0）；
    /// 3) `_RETF.a = NONE_REF(-1)` 穿过 `relink_pool_slots`（`expr` 映射非空）后**原样保留**
    ///    —— `ExprNullable` 哨兵是历史事故面（4.981 的静默返回别人值）。
    #[test]
    fn two_units_share_one_cb_and_retf_sentinel_survives() {
        let ops = opcodes();
        let calls = Calls::default();
        let decls = DeclTypes::default();
        let mut cb = CodeBuilder::new();

        // unit 1：非方法帧 ⇒ 合成收尾 `RESULT = 0` 入语句池（全局 0 号）。
        let mut u1 = bare("U1");
        let (_p1, _) = emit_unit(&u1, &ops, &calls, &decls, &mut cb).unwrap();
        let stmts_after_u1 = cb.stmt_count();
        assert_eq!(stmts_after_u1, 1, "非方法帧恒定一条合成语句");

        // unit 2：浮点方法帧 + QUIT ⇒ 一条 marker（语句池局部 0）+ 结尾 `_RETF a=-1`。
        u1 = bare("U2");
        u1.is_method = true;
        u1.returns_float = true;
        u1.stmts = vec![SStmt { line: 11, raw: "QUIT".into(), body: Some(SBody::Quit) }];
        let (p2, _) = emit_unit(&u1, &ops, &calls, &decls, &mut cb).unwrap();

        let marker = p2
            .iter()
            .find(|x| x.inst.op == ops.alias("QUIT").unwrap().opcode as i32)
            .expect("QUIT marker 必须存在");
        assert_eq!(
            marker.inst.a, stmts_after_u1 as i32,
            "第二个 unit 的语句槽必须是全局高位，而不是局部 0"
        );

        let retf = opcode_by_name(&ops, "_RETF").expect("浮点方法帧以 _RETF 收尾") as i32;
        let ret = p2
            .iter()
            .find(|x| x.inst.op == retf)
            .expect("浮点方法帧必须发 _RETF");
        assert_eq!(ret.inst.a, NONE, "_RETF.a = -1 必须原样穿过归并（哨兵，不是越界）");

        // 第二个 unit 的语句归并只在第一个 unit 的基线之上**追加**，不回填、不重排。
        // （「U2 不得改写 U1 的 preds」在所有权模型下恒真——`p1` 已随返回值转移，无需断言；
        //  真正可退化的点是语句池基线：若 commit 走成重排，marker 的 a 会等于 0。）
        assert_eq!(cb.stmt_count(), stmts_after_u1 + 1, "U2 的语句必须在 U1 基线之上追加");
    }

    /// `QUIT`：走 `marker(s)`（`ErbProgramCompiler.kt:1306-1309` 的 else 支）= 一条 FLOW 池记录 +
    /// 一条 marker；池 tag = `StmtTag.FLOW`=31（`ErbcWriter.kt:1228`）、参数 = `VoidArgument`
    /// （`ArgTag.VOID`=1，`ErbcWriter.kt:894`）、marker op = `QUIT`=186（`OpcodeTable.kt:509`）。
    #[test]
    fn quit_pools_flow_record_and_emits_marker() {
        let ops = opcodes();
        let calls = Calls::default();
        let mut u = bare("S");
        u.stmts = vec![SStmt { line: 9, raw: "QUIT".into(), body: Some(SBody::Quit) }];
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &ops, &calls, &DeclTypes::default(), &mut cb).unwrap();
        let quit = ops.alias("QUIT").unwrap().opcode as i32;
        assert_eq!(p[0].inst.op, quit, "marker op 走语句别名 QUIT");
        assert_eq!(p[0].inst.a, 0, "marker 的 a = 局部池下标");
        assert_eq!(p[0].line, 9);
        let rec = cb.statement(0).unwrap();
        assert_eq!(rec.tag, 31, "FlowStmt ⇒ StmtTag.FLOW");
        assert_eq!(rec.line, 9);
        assert_eq!(cb.stmt_string(rec.code), Some("QUIT"));
        assert_eq!(rec.arg.as_ref().map(|a| a.tag), Some(1), "参数恒 VoidArgument");
    }

    /// R-1（RUSTFULL-12 / l02）：`PRINTV` 实参按 SpForm 口径降 —— 实参里的函数调用**不得**
    /// hoist 成前导 `_CALL`（判据：单函数探针 `TEMP_CHARA_LIST_BY_DT.ERB:327` 的
    /// `PRINTV DT_CELL_SET(...)` 收敛成恰好 1 条 marker）。
    ///
    /// Kotlin 锚 `ErbProgramCompiler.kt:2735-2753`：`PrintStmt` 只降 `ExpressionArgument` /
    /// `ExpressionArrayArgument` / `ExpressionsArgument` 三形态，`SpPrintVArgument` 走
    /// `else -> a` 原样入池；`:2988-2992` 那条 `SpPrintVArgument` 臂挂在 `lowerArgument` 上，
    /// PrintStmt 分支不调它 ⇒ 死代码。PRINTV 的项表是运行期逐项求值位，编译期展开成
    /// `_CALL` 会让 marker 处**再调一次**（伪造副作用）。
    #[test]
    fn printv_arg_is_not_hoisted_into_call() {
        let mut m = bare("F");
        m.is_method = true;
        let calls = Calls::from_units(&[m]);
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 326,
            raw: "PRINTV F()".to_string(),
            body: Some(SBody::Print {
                spec: PrintSpec::parse("PRINTV").unwrap(),
                arg: SBuilt {
                    is_const: false,
                    const_str: String::new(),
                    const_int: 0,
                    arg: SArg::PrintV(vec![Expr::FuncCall {
                        name: "F".to_string(),
                        args: Vec::new(),
                        ty: OperandType::Int,
                     line: -1, col: -1 }]),
                },
            }),
        }];
        let ops = opcodes();
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &ops, &calls, &DeclTypes::default(), &mut cb).unwrap();
        let printv = ops.alias("PRINTV").expect("PRINTV 是 PRINT 族别名").opcode as i32;
        // 1 条 print marker + 合成 `RESULT = 0` marker + `_RET`（基线同形：无 `_CALL`、无哨兵）。
        assert_eq!(
            p.len(),
            3,
            "PRINTV 实参调用不得 hoist 成前导 _CALL: {p:?}"
        );
        assert!(p.iter().all(|x| x.target.is_none()), "不得出现 _CALL: {p:?}");
        assert_eq!((p[0].inst.op, p[0].line), (printv, 326));
        // 池里保留**原** `FuncCall` 节点（运行期在 marker 处求值），不是 `#EXPR_RET#` 哨兵树。
        assert!(
            cb.stmt_nodes().iter().any(|n| matches!(
                n,
                ExprNode::FuncCall { name, .. } if name == "F"
            )),
            "PRINTV 实参的函数调用必须原样入池: {:?}",
            cb.stmt_nodes()
        );
    }

    /// R-1 的边界：`PRINTFORM`（`ExpressionArgument`）里的表达式位函数调用**仍要**降级成前导
    /// `_CALL` —— 只豁免 `SpPrintVArgument`，不许把整个 print 族一起放过。
    #[test]
    fn printform_expr_arg_still_hoists_call() {
        let mut m = bare("F");
        m.is_method = true;
        m.returns_str = true;
        let calls = Calls::from_units(&[m]);
        let mut u = bare("S");
        u.stmts = vec![SStmt {
            line: 40,
            raw: "PRINTFORM %F()%".to_string(),
            body: Some(SBody::Print {
                spec: PrintSpec::parse("PRINTFORM").unwrap(),
                arg: SBuilt {
                    is_const: false,
                    const_str: String::new(),
                    const_int: 0,
                    arg: SArg::Expr(Some(Expr::FuncCall {
                        name: "F".to_string(),
                        args: Vec::new(),
                        ty: OperandType::Str,
                     line: -1, col: -1 })),
                },
            }),
        }];
        let ops = opcodes();
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &ops, &calls, &DeclTypes::default(), &mut cb).unwrap();
        // 前导 `_CALL` + print marker + 合成 marker + `_RET`。
        assert_eq!(p.len(), 4, "PRINTFORM 的表达式位调用必须先发 _CALL: {p:?}");
        assert_eq!(p[0].target.as_deref(), Some("F"));
        // 池里是**零参哨兵** `#EXPR_RETS#<ret>`（读调用方帧返回槽，family.rs:5402-5407），
        // 原调用节点不得留（否则 marker 处会再调一次）。
        assert!(
            cb.stmt_nodes()
                .iter()
                .all(|n| !matches!(n, ExprNode::FuncCall { name, .. } if name == "F")),
            "降级后池里不得留原调用节点: {:?}",
            cb.stmt_nodes()
        );
        assert!(
            cb.stmt_nodes().iter().any(|n| matches!(
                n,
                ExprNode::FuncCall { name, .. } if name.starts_with("#EXPR_RETS#")
            )),
            "降级产物必须是字符串返回哨兵: {:?}",
            cb.stmt_nodes()
        );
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
                            indices: vec![Expr::IntLiteral(192, -1, -1)],
                            is_no_arg: true,
                            ty: OperandType::Int,
                            is_const: false,
                            sub_key: None,
                        },
                        term: Some(Expr::FuncCall {
                            name: "f".to_string(),
                            args: Vec::new(),
                            ty: OperandType::Int,
                         line: -1, col: -1 }),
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
                args: vec![Some(Expr::IntLiteral(10, -1, -1)), Some(Expr::StrLiteral("s".to_string(), -1, -1))],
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
                args: vec![Some(Expr::IntLiteral(1, -1, -1))],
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

    /// 中间省略位也要补默认值：`CALL F, , 2` 对 `@F(ARG = -1, ARG:1)` —— 长度已齐但第 0 位是
    /// 省略位，基线补 `Def[0] = -1`（`ErbProgramCompiler.kt:2133` 的 `rowArgs.none { it == null }`
    /// 条件）。漏这条会退化成 `_SET_INT 0`（硬差异判例 `M_KOJO_MESSAGE_COM_K11_91_1`）。
    #[test]
    fn omitted_middle_arg_gets_default() {
        let f = new_unit("F(ARG = -1, ARG:1)", 1);
        let calls = Calls::from_units(&[f]);
        let decls = DeclTypes::default();
        // `%F(, 2)%`：第 0 位省略、第 1 位给了 ⇒ 长度已齐，仍必须补 `Def[0]`。
        let row = pad_omitted_args("F", &[None, Some(Expr::IntLiteral(2, -1, -1))], &calls, &decls);
        assert_eq!(row.len(), 2);
        assert!(matches!(row[0], Some(Expr::IntLiteral(-1, ..))), "补的是 `Def[0] = -1`，不是 0：{row:?}");
        assert!(matches!(row[1], Some(Expr::IntLiteral(2, ..))), "已给的实参不动");
        // 无默认值的省略位保持 `None`（运行期 `present=false`）。
        let row2 = pad_omitted_args("F", &[Some(Expr::IntLiteral(5, -1, -1)), None], &calls, &decls);
        assert!(row2[1].is_none(), "第 1 位没有默认值：{row2:?}");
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
                            indices: vec![Expr::IntLiteral(0, -1, -1)],
                            is_no_arg: true,
                            ty: OperandType::Str,
                            is_const: false,
                            sub_key: None,
                        },
                        term: Some(Expr::FuncCall {
                            name: "FS".to_string(),
                            args: Vec::new(),
                            ty: OperandType::Str,
                         line: -1, col: -1 }),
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
        assert!(matches!(u.defaults[1], Some(Expr::StrLiteral(_, ..))));
        assert!(matches!(u.defaults[6], Some(Expr::IntLiteral(0, ..))));

        let s = new_unit("@SPTALK,CID,表情=\"\",デフォルト=0,MESSAGE,整形=0,CUSTOMFONTCOLOR,エフェクト=\"\",EFFECT_OVERRIDE=0", 1);
        assert_eq!(s.arity, 8);
        assert_eq!(s.defaults.len(), 8);
        assert!(s.defaults[3].is_none());
        assert!(matches!(s.defaults[7], Some(Expr::IntLiteral(0, ..))));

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
        let nodes = vec![Expr::IntLiteral(1, -1, -1), Expr::IntLiteral(2, -1, -1)];
        let s = SStmt {
            line: 21,
            raw: "RETURN 1, 2".to_string(),
            body: Some(SBody::Return {
                values: vec![Some(nodes[0].clone()), None],
                arg: sb(SArg::ExprArray(vec![Some(nodes[0].clone()), Some(nodes[1].clone())])),
            }),
        };
        build_stmt_into(&mut cb, &s, s.body.as_ref().unwrap());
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
            indices: vec![Expr::IntLiteral(1, -1, -1)],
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
                arg: sb(SArg::Expr(Some(Expr::StrLiteral("x".to_string(), -1, -1)))), // `_SET_STR` + marker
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
        let p_int = predict(&mk("FI", Some(Expr::IntLiteral(7, -1, -1))), &opcodes(), &calls).unwrap();
        assert_eq!(p_int[0].inst.op, 2, "int 值先 `_SET_INT`");
        assert_eq!(p_int[1].inst.op, 23, "int 方法收尾 `_RET`（op 23）");
        let p_none = predict(&mk("FI", None), &opcodes(), &calls).unwrap();
        assert_eq!(p_none[0].inst.op, 23);
        assert_eq!(p_none[0].inst.a, NONE, "无值 ⇒ a = SlotAddr.NONE");
        let p_str = predict(&mk("FS", Some(Expr::StrLiteral("x".into(), -1, -1))), &opcodes(), &calls).unwrap();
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
                    terms: vec![case_term(CaseKind::Is, Expr::IntLiteral(50, -1, -1), None, Some(OperatorCode::Greater))],
                },
                "CASE IS > 50",
            ),
            mk(
                20,
                SBody::Case {
                    terms: vec![case_term(CaseKind::To, Expr::IntLiteral(50, -1, -1), Some(Expr::IntLiteral(20, -1, -1)), None)],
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
                    case_term(CaseKind::Normal, Expr::IntLiteral(1, -1, -1), None, None),
                    case_term(CaseKind::Normal, Expr::IntLiteral(2, -1, -1), None, None),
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
                        terms: vec![case_term(CaseKind::Is, Expr::IntLiteral(3, -1, -1), None, Some(code))],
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
                        Expr::StrLiteral("a".into(), -1, -1),
                        Some(Expr::StrLiteral("c".into(), -1, -1)),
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
         line: -1, col: -1 };
        let range = str_case_range(target.clone(), &Expr::StrLiteral("a".into(), -1, -1), &Expr::StrLiteral("c".into(), -1, -1), 1);
        let Expr::Binary { op, left, right, .. } = &range else { panic!("根节点应为 And") };
        assert_eq!(*op, OperatorCode::And);
        for node in [left, right] {
            let Expr::Unary { op, operand , ..} = node.as_ref() else { panic!("分支应为 Not") };
            assert_eq!(*op, OperatorCode::Not);
            let Expr::Binary { op, .. } = operand.as_ref() else { panic!("Not 内应为比较") };
            assert_eq!(*op, OperatorCode::Greater, "只许用 `>`（`!(a>b)` 表 `<=`）");
        }
        // 保序：左支下界 `lo > target`、右支上界 `target > hi`
        let Expr::Unary { operand, .. } = left.as_ref() else { unreachable!() };
        let Expr::Binary { left: l, right: r, .. } = operand.as_ref() else { unreachable!() };
        assert!(matches!(l.as_ref(), Expr::StrLiteral(s, ..) if s == "a"));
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
            body: Some(SBody::Case { terms: vec![case_term(CaseKind::Normal, Expr::IntLiteral(1, -1, -1), None, None)] }),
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
                SBody::Case { terms: vec![case_term(CaseKind::Normal, Expr::IntLiteral(1, -1, -1), None, None)] },
                2,
            ),
            mk(SBody::Select { target: int_var("TFLAG") }, 3),
            mk(
                SBody::Case { terms: vec![case_term(CaseKind::Normal, Expr::IntLiteral(9, -1, -1), None, None)] },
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
                        indices: vec![Expr::IntLiteral(192, -1, -1)],
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    term: Some(Expr::FuncCall {
                        name: "FOO".to_string(),
                        args: vec![Some(Expr::IntLiteral(1, -1, -1)), Some(Expr::StrLiteral("x".into(), -1, -1))],
                        ty: OperandType::Int,
                     line: -1, col: -1 }),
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
                        indices: vec![Expr::IntLiteral(192, -1, -1)],
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    term: Some(Expr::FuncCall {
                        name: "OUTER".to_string(),
                        args: vec![Some(Expr::FuncCall {
                            name: "INNER".to_string(),
                            args: vec![Some(Expr::IntLiteral(1, -1, -1))],
                            ty: OperandType::Int,
                         line: -1, col: -1 })],
                        ty: OperandType::Int,
                     line: -1, col: -1 }),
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
                        indices: vec![Expr::IntLiteral(192, -1, -1)],
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    term: Some(Expr::FuncCall { name: "F".to_string(), args: Vec::new(), ty: OperandType::Int  , line: -1, col: -1 }),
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
                args: vec![Some(Expr::FloatLiteral(2.5, -1, -1))],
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
                    right: Box::new(Expr::IntLiteral(100, -1, -1)),
                    ty: OperandType::Int,
                 line: -1, col: -1 }),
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
                        indices: vec![Expr::IntLiteral(192, -1, -1)],
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    },
                    term: Some(Expr::FuncCall {
                        name: "GET_MAPID".to_string(),
                        args: vec![Some(Expr::IntLiteral(12345, -1, -1))],
                        ty: OperandType::Int,
                     line: -1, col: -1 }),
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
                    Some(Expr::VarRef {
                        name: "ARGS".to_string(),
                        indices: Vec::new(),
                        is_no_arg: true,
                        ty: OperandType::Int,
                        is_const: false,
                        sub_key: None,
                    }),
                    Some(Expr::IntLiteral(1, -1, -1)),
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
                    arg: SArg::Color(Box::new(ColorArg {
                        rgb: None,
                        r: Some(Expr::FuncCall {
                            name: "CALC_ALPHA_COLOR".to_string(),
                            args: vec![Some(Expr::IntLiteral(1, -1, -1)), Some(Expr::IntLiteral(2, -1, -1))],
                            ty: OperandType::Int,
                         line: -1, col: -1 }),
                        g: Some(Expr::IntLiteral(2, -1, -1)),
                        b: Some(Expr::IntLiteral(3, -1, -1)),
                    })),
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
        let mut em3 = test_emitter();
        let r0 = build_stmt(&mut cb, &u.stmts[0], u.stmts[0].body.as_ref().unwrap(), &mut em3).unwrap();
        let r1 = build_stmt(&mut cb, &u.stmts[1], u.stmts[1].body.as_ref().unwrap(), &mut em3).unwrap();
        let r2 = build_stmt(&mut cb, &u.stmts[2], u.stmts[2].body.as_ref().unwrap(), &mut em3).unwrap();
        em3.stmts.commit(&mut cb);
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
         line: -1, col: -1 };
        let str_ternary = Expr::Ternary {
            cond: Box::new(Expr::IntLiteral(1, -1, -1)),
            if_true: Box::new(sentinel(0)),
            if_false: Box::new(sentinel(1)),
            ty: OperandType::Int,
         line: -1, col: -1 };
        assert_eq!(
            arg_ty(&str_ternary, &f, &DeclTypes::default(), &calls),
            OperandType::Str,
            "两支都是串哨兵 ⇒ 串桶"
        );
        // 反例：一支是整型字面量时不改判（保持解析期结论，不发明 STR）。
        let mixed = Expr::Ternary {
            cond: Box::new(Expr::IntLiteral(1, -1, -1)),
            if_true: Box::new(Expr::IntLiteral(0, -1, -1)),
            if_false: Box::new(sentinel(0)),
            ty: OperandType::Int,
         line: -1, col: -1 };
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
        assert_eq!(decls.konst("K17C_ID"), Some(&Expr::IntLiteral(17, -1, -1)));
        assert_eq!(decls.konst("TMPTXT"), Some(&Expr::StrLiteral("/".to_string(), -1, -1)));
        // 常量**值**的不动点（根因 B）：`(1<<3)-1` 在 Kotlin 侧由 `sizeConsts` 折成 7
        // （`Compile.kt:218-247` 的 `DimSizeEvaluator`），旧实现在此判 `None`（记录为已知缺口）。
        assert_eq!(decls.konst("复合"), Some(&Expr::IntLiteral(7, -1, -1)), "整数表达式走不动点求值");
        // 默认值段 → 常量名 → 补位时折成字面量。
        let seg = "ARG:2 = K17C_ID";
        let d = default_of_param(seg, -1, 0).expect("常量名默认值要留成 VarRef");
        assert!(matches!(d, Expr::VarRef { is_const: true, .. }));
        let mut unit = bare("CALLER");
        unit.arity = 3;
        let mut callee = bare("RT_EX");
        callee.is_method = true;
        callee.defaults = vec![
            Some(Expr::IntLiteral(0, -1, -1)),
            Some(Expr::IntLiteral(0, -1, -1)),
            default_of_param("ARG:2 = K17C_ID", -1, 0),
        ];
        let calls = Calls::from_units(&[callee]);
        let given = vec![Some(Expr::IntLiteral(1, -1, -1)), Some(Expr::IntLiteral(2, -1, -1))];
        let row = pad_omitted_args("RT_EX", &given, &calls, &decls);
        assert_eq!(row.len(), 3, "补到最后一个可注入位");
        assert_eq!(row[2], Some(Expr::IntLiteral(17, -1, -1)), "常量名折成 17");
    }

    /// 常量值不动点（根因 B）：`#DIM CONST` 的初值可以是**另一个常量名**、整数表达式或
    /// `#DEFINE` 宏 —— Kotlin 在装载期折成值（`com.erbcc.bridge.sizeConsts`，`Compile.kt:218-247`），
    /// Rust 侧 `pad_omitted_args` 折不出的后果是每个省略位少 `_SET_INT` + `_MOV_*` 两条。
    ///
    /// 判例 = eraFL `ERB/QUEST/クエストデータ/QUEST_16_アリーナ/QUEST_16.ERH:130`
    /// `#DIM CONST QUEST_16_RECEPTION_MESSAGE_COLOR = カラー_パ紫`（再折
    /// `ERB/SYSTEM/COLOR.ERH:22` 的 `カラー_パ紫 = 0xC070C0`）：不折 ⇒ 四个
    /// `QST_QUEST_16_RECEPTION_MESSAGE_*` 函数共少 106 条指令。
    #[test]
    fn const_value_fixpoint_resolves_alias_and_macro_chain() {
        let root = std::env::temp_dir().join("eratw_rs_const_fixpoint");
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(
            root.join("A.ERH"),
            "#DEFINE 基数 5\n#DIM CONST 色_青 = 0xC070C0\n#DIM CONST 色_紫 = 色_青\n",
        )
        .unwrap();
        std::fs::write(
            root.join("B.ERH"),
            "#DIM CONST 倍 = 基数 * 3\n#DIM CONST 别名 = 色_紫\n#DIM CONST 链 = 别名 + 倍\n",
        )
        .unwrap();
        let decls = DeclTypes::scan(&root);
        let _ = std::fs::remove_dir_all(&root);
        // 常量名 → 常量名（跨文件、声明顺序在后的名字也能折 = 不动点）。
        assert_eq!(decls.konst("色_紫"), Some(&Expr::IntLiteral(0xC070C0, -1, -1)), "常量名当初值");
        // `#DEFINE` 宏参与求值（Kotlin 的 pending 表里宏排在常量名之前）。
        assert_eq!(decls.konst("倍"), Some(&Expr::IntLiteral(15, -1, -1)), "宏 5 × 3");
        assert_eq!(decls.konst("链"), Some(&Expr::IntLiteral(0xC070C0 + 15, -1, -1)), "两级别名链");
        // 缺省实参补位真的用上它（`pad_omitted_args` 的常量名一位）。
        let mut callee = bare("PRINTW");
        callee.defaults = vec![None, default_of_param("C = 别名", -1, 0)];
        let calls = Calls::from_units(&[callee]);
        let given = vec![Some(Expr::StrLiteral("x".to_string(), -1, -1))];
        let row = pad_omitted_args("PRINTW", &given, &calls, &decls);
        assert_eq!(row.len(), 2, "补到最后一位可注入默认值");
        assert_eq!(row[1], Some(Expr::IntLiteral(0xC070C0, -1, -1)), "常量名折成值");
    }

    /// 不可解形态**绝不猜 0**（Kotlin 的 `sizeConsts` 整轮无进展即放弃、不纳入）：
    /// 未定义名 / 函数调用 / 字符串初值 / 除零都不进常量表。
    #[test]
    fn const_value_fixpoint_leaves_unresolvable_unknown() {
        let root = std::env::temp_dir().join("eratw_rs_const_fixpoint_bad");
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(
            root.join("A.ERH"),
            "#DIM CONST 循环A = 循环B\n#DIM CONST 循环B = 循环A\n\
             #DIM CONST 未知名 = 完全没定义的名字\n#DIM CONST 除零 = 1 / 0\n\
             #DIM CONST 调用 = VARSIZE(\"X\")\n#DIMS CONST 串 = \"s\"\n",
        )
        .unwrap();
        let decls = DeclTypes::scan(&root);
        let _ = std::fs::remove_dir_all(&root);
        // `#DIMS CONST 串 = "s"` 走的是**字符串**档（`parse_const_decl` 的字面量支），
        // 不进整数不动点，也不在本断言范围内（它由 `konst_injectable` 的尺寸闸管）。
        for name in ["循环A", "循环B", "未知名", "除零", "调用"] {
            assert_eq!(decls.konst(name), None, "不可解形态不得进常量表：{name}");
        }
    }

    /// 字符串常量名默认值**不**补位：Kotlin 的 `foldErhStringConsts` 只收
    /// `spec.dims.size == 1` 的项（`CorpusCompile.kt:1897-1901` `literalBodyOf`），而尺寸段
    /// 省略的 `#DIMS CONST X = "..."` 在 `Symbols.parseDimSpec`（`Symbols.kt:1604-1633`）
    /// 里 dims 是**空表** ⇒ 语料里标量串常量折不进 `ParamConsts.strs` ⇒ 默认值不注入。
    /// 判例：`@QOL_CraftingDeny(R_ID, nType = nType_Item, preConvert = 1)`
    /// （`魔改内容/qol/qol_PHARMACY.ERB:477`；`qol_PHARMACY.ERH:1` 声明 nType_Item）——
    /// 基线 program.erbc pc 651210 的 call_args 里 nType 位 `present=false`，该位发
    /// `_SET_INT a=5 b=9`（constants[9] = 0）而不是 `_SET_STR`（对照 pc 651205）。
    #[test]
    fn str_const_default_not_injected_without_explicit_dim() {
        let root = std::env::temp_dir().join("eratw_rs_str_const_probe");
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(
            root.join("t.ERH"),
            "#DIMS CONST nType_Item = \"Item\"\n#DIM CONST K17C_ID = 17\n",
        )
        .unwrap();
        let decls = DeclTypes::scan(&root);
        let _ = std::fs::remove_dir_all(&root);
        // 表达式侧常量表不变：`#DIMS CONST` 仍折出串字面量（IF 族以外的通道照旧）。
        assert_eq!(decls.konst("NTYPE_ITEM"), Some(&Expr::StrLiteral("Item".to_string(), -1, -1)));
        // 默认值补位侧：省略尺寸段的串常量不可注入；整数档无此闸。
        assert_eq!(decls.konst_injectable("NTYPE_ITEM"), None, "省略尺寸段 ⇒ Kotlin strs 表不收");
        assert_eq!(decls.konst_injectable("K17C_ID"), Some(&Expr::IntLiteral(17, -1, -1)), "整数档走 constValues");
        // 补位边界不被这一位撑开：只给 1 个实参 ⇒ 原样返回（不补到第 2 位）。
        let mut callee = bare("CRAFT_DENY");
        callee.defaults = vec![None, default_of_param("nType = nType_Item", -1, 0)];
        let calls = Calls::from_units(&[callee]);
        let given = vec![Some(Expr::IntLiteral(3, -1, -1))];
        assert_eq!(pad_omitted_args("CRAFT_DENY", &given, &calls, &decls), given);
        // 显式写了尺寸段（dims == 1）的串常量仍可注入 —— 语料 0 命中，用合成表锁住分支。
        let mut synthetic = DeclTypes::default();
        synthetic.consts.insert("ONE".to_string(), Expr::StrLiteral("v".to_string(), -1, -1));
        synthetic.const_dims.insert("ONE".to_string(), 1);
        assert_eq!(synthetic.konst_injectable("ONE"), Some(&Expr::StrLiteral("v".to_string(), -1, -1)));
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
        // 目录名带进程号 + 单调序号：即使同名用例被登记两次并行跑，也不会互踩。
        static SEQ: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
        let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "eratw_rs_d8a_{tag}_{}_{seq}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("t.ERB"), src).unwrap();
        let fts = FunctionTables::from_tsv(
            &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")).unwrap(),
        )
        .unwrap();
        let ops = opcodes();
        // Windows 上并行跑时，杀软/索引器会短暂独占刚写出的文件（`os error 5`）——
        // 这类瞬态读失败不该判测试红，重试几次；真错照常 panic。
        let mut tries = 0;
        let units = loop {
            match collect_with_user_methods(&dir, &fts, &ops, &LexerConfig::default(), true, true) {
                Ok(u) => break u,
                Err(e) if tries < 5 && e.contains("os error 5") => {
                    tries += 1;
                    std::thread::sleep(std::time::Duration::from_millis(20));
                }
                Err(e) => panic!("collect 失败: {e}"),
            }
        };
        let _ = std::fs::remove_dir_all(&dir);
        units.into_iter().next().unwrap()
    }


    /// R-4a 软差异·右值 + **相位**：调用点缺省实参补位（`padOmittedArgs`）既**位置敏感**又
    /// **相位敏感** —— 基线 `padRuntimeCalls`（`ErbProgramCompiler.kt:2307-2414`）落在**降级相位**，
    /// 解析出来的 AST 保持源码形态（语句池写的就是这一份：`ReturnStmt` 只换 `values`、`args` 原样，
    /// `:2757-2763`；`IfStmt`/`WhileStmt`/`SelectCaseStmt` 整条 `else -> s`，`:2779`）。
    ///
    /// 本测例钉三件事：
    /// ① `collect`（解析相位）在四种位置都**不补**（旧实现把补位放在这里，eraFL 的 `STATEMENTS`
    ///    段因此多出 9 个节点 / −198 B）；
    /// ② 降级相位（[`fold_lazy`]）对**惰性位载荷**照补 —— 三目分支、短路右位、`\@?#\@` 分支；
    /// ③ 无可注入默认值时任何相位都不动实参表。
    #[test]
    fn r4a_call_defaults_padded_only_in_lazy_positions() {
        let units = collect_all_named(
            "calldef",
            "@F_DEF(A = 1, B = 2)\n#FUNCTION\nRETURN 0\n\n@F_NODEF(A, B)\n#FUNCTION\nRETURN 0\n\n@MAIN\nX = F_DEF()\nY = 1 ? F_DEF() # 0\nZ = (0 && F_DEF())\nW = F_NODEF(7)\n",
        );
        let u = units.iter().find(|u| u.name == "MAIN").expect("应有 MAIN");
        let calls = Calls::from_units(&units);
        let decls = DeclTypes::default();
        let set_term = |i: usize| -> Expr {
            match u.stmts[i].body.as_ref().expect("语句应结构化") {
                SBody::Assign { arg, .. } => match &arg.arg {
                    SArg::Set { term: Some(t), .. } => t.clone(),
                    other => panic!("第 {i} 条应为赋值表达式，实际 {other:?}"),
                },
                other => panic!("第 {i} 条应为 Assign，实际 {other:?}"),
            }
        };
        // ① 解析相位：四种位置一律保持源码形态。
        match set_term(0) {
            Expr::FuncCall { args, .. } => assert!(args.is_empty(), "解析期不补位：{args:?}"),
            other => panic!("第 0 条应为 FuncCall，实际 {other:?}"),
        }
        match set_term(1) {
            Expr::Ternary { if_true, .. } => match *if_true {
                Expr::FuncCall { args, .. } => assert!(args.is_empty(), "三目分支解析期不补位：{args:?}"),
                other => panic!("三目真分支应为 FuncCall，实际 {other:?}"),
            },
            other => panic!("第 1 条应为 Ternary，实际 {other:?}"),
        }
        match set_term(2) {
            Expr::Binary { right, .. } => match *right {
                Expr::FuncCall { args, .. } => assert!(args.is_empty(), "短路右位解析期不补位：{args:?}"),
                other => panic!("短路右位应为 FuncCall，实际 {other:?}"),
            },
            other => panic!("第 2 条应为 Binary，实际 {other:?}"),
        }
        // ② 降级相位：惰性位载荷经 [`fold_lazy`] 补到最后一个可注入默认位（形参 B）。
        let padded = |e: &Expr| -> Expr { fold_lazy(&calls, &decls, e) };
        match padded(&set_term(1)) {
            Expr::Ternary { if_true, .. } => match *if_true {
                Expr::FuncCall { args, .. } => {
                    assert_eq!(args.len(), 2, "三目分支补到形参 B：{args:?}");
                    assert!(matches!(args[0], Some(Expr::IntLiteral(1, ..))), "省略位补默认值 1：{args:?}");
                    assert!(matches!(args[1], Some(Expr::IntLiteral(2, ..))), "省略位补默认值 2：{args:?}");
                }
                other => panic!("三目真分支应为 FuncCall，实际 {other:?}"),
            },
            other => panic!("第 1 条应为 Ternary，实际 {other:?}"),
        }
        match padded(&set_term(2)) {
            Expr::Binary { right, .. } => match *right {
                Expr::FuncCall { args, .. } => assert_eq!(args.len(), 2, "短路右位补位：{args:?}"),
                other => panic!("短路右位应为 FuncCall，实际 {other:?}"),
            },
            other => panic!("第 2 条应为 Binary，实际 {other:?}"),
        }
        // ③ 无可注入默认值（`F_NODEF(A, B)`）：补位相位也不动实参表。
        match padded(&set_term(3)) {
            Expr::FuncCall { args, .. } => assert_eq!(args.len(), 1, "无默认值不补位：{args:?}"),
            other => panic!("第 3 条应为 FuncCall，实际 {other:?}"),
        }
    }
    fn varref(name: &str) -> Expr {
        Expr::VarRef {
            name: name.to_string(),
            indices: vec![Expr::IntLiteral(0, -1, -1)],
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

    /// 端到端 collect 全部函数单元（用户方法支需要 callee + caller 同批进 `Calls`）。
    fn collect_all_named(tag: &str, src: &str) -> Vec<Unit> {
        static SEQ: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
        let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "eratw_rs_method_{tag}_{}_{seq}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("t.ERB"), src).unwrap();
        let fts = FunctionTables::from_tsv(
            &std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")).unwrap(),
        )
        .unwrap();
        let ops = opcodes();
        let mut tries = 0;
        let units = loop {
            match collect_with_user_methods(&dir, &fts, &ops, &LexerConfig::default(), true, true) {
                Ok(u) => break u,
                Err(e) if tries < 5 && e.contains("os error 5") => {
                    tries += 1;
                    std::thread::sleep(std::time::Duration::from_millis(20));
                }
                Err(e) => panic!("collect 失败: {e}"),
            }
        };
        let _ = std::fs::remove_dir_all(&dir);
        units
    }

    /// 方法族形态 1「声明」：内建无参方法（`GETMILLISECOND`）= 单条 METHOD marker（op=114），
    /// 语句池 tag9、类字段=方法名串、ArgTag9，且**不发 `_CALL`**（`compileMethod:3545`）。
    #[test]
    fn method_builtin_noarg_marker_tag9() {
        let u = collect_one_named("mdecl", "@M_DECL\nGETMILLISECOND\n");
        assert_eq!(u.unsupported, 0, "内建方法声明不得判未覆盖");
        let (name, builtin) = match &u.stmts[0].body {
            Some(SBody::Method { name, builtin, .. }) => (name.clone(), *builtin),
            other => panic!("应为 Method 语句，实际 {other:?}"),
        };
        assert_eq!(name, "GETMILLISECOND");
        assert!(builtin, "内建方法 builtin=true");
        let (p, cb) = emit_ok(&u);
        let method_op = opcode_by_name(&opcodes(), "METHOD").unwrap();
        let call_op = opcode_by_name(&opcodes(), "_CALL").unwrap();
        let markers: Vec<&Pred> = p.iter().filter(|x| x.inst.op == method_op).collect();
        assert_eq!(markers.len(), 1, "内建无参方法 = 单条 METHOD marker");
        assert!(!p.iter().any(|x| x.inst.op == call_op), "内建方法不得发 _CALL");
        let sa = cb.statement(markers[0].inst.a as u32).unwrap();
        assert_eq!(sa.tag, 9, "METHOD 语句 tag=9");
        let name_idx = match &sa.body {
            StmtBody::One(i) => *i,
            other => panic!("tag9 类字段应为 One(方法名串)，实际 {other:?}"),
        };
        assert_eq!(cb.stmt_string(name_idx), Some("GETMILLISECOND"));
        assert_eq!(sa.arg.as_ref().map(|a| a.tag), Some(9), "ArgTag=9");
        assert!(matches!(&sa.arg.as_ref().unwrap().body, ArgBody::One(_)));
    }

    /// 方法族形态 2「调用」：内建带参方法（`BGMCONTROL 3, 200, 0`）同样单条 tag9 marker，
    /// 实参进 ArgTag9 方法项节点，不发 `_CALL`。
    #[test]
    fn method_builtin_with_args_marker_tag9() {
        let u = collect_one_named("mcall", "@M_CALL\nBGMCONTROL 3, 200, 0\n");
        assert_eq!(u.unsupported, 0, "内建带参方法不得判未覆盖");
        assert!(matches!(
            &u.stmts[0].body,
            Some(SBody::Method { builtin: true, name, .. }) if name == "BGMCONTROL"
        ));
        let (p, cb) = emit_ok(&u);
        let method_op = opcode_by_name(&opcodes(), "METHOD").unwrap();
        let call_op = opcode_by_name(&opcodes(), "_CALL").unwrap();
        let markers: Vec<&Pred> = p.iter().filter(|x| x.inst.op == method_op).collect();
        assert_eq!(markers.len(), 1);
        assert!(!p.iter().any(|x| x.inst.op == call_op));
        let sa = cb.statement(markers[0].inst.a as u32).unwrap();
        assert_eq!(sa.tag, 9);
        assert_eq!(sa.arg.as_ref().map(|a| a.tag), Some(9));
        assert!(matches!(&sa.arg.as_ref().unwrap().body, ArgBody::One(_)));
    }

    /// 表驱动闸（根因 A）：`method_needs_expr_args` 只准读 `builtins.tsv` 第 8 列，
    /// **不准再手抄名单**。这里钉三条关系：
    /// 1. 旧手抄的 70 名必须全部命中（表只可能多，不可能少）—— 少了就是导出面漏列；
    /// 2. 表里 `needsExprArgs=1` 的每个名字都必须在 `funcodes.tsv` 的 `method` 段出现
    ///    （否则那一列在 METHOD 腿上根本不可达 = 导出面与语句层口径分叉）；
    /// 3. 判据来源是活注册面：`builtin_table().get(name).needs_expr_args`。
    ///
    /// 判例读数（2026-12-11）：表 93 名 / 旧手抄 70 名，差集 = 18 个 `XML_*` + 9 个
    /// `ENUM*WITH`；那 23 名原本被判成「实参要降级」，eraFL 因此多发前导 `_CALL`。
    #[test]
    fn method_needs_expr_args_is_table_driven() {
        let t = crate::tables::builtin_table();
        let expr1: Vec<String> = t
            .rows()
            .iter()
            .filter(|r| r.needs_expr_args)
            .map(|r| r.name.to_uppercase())
            .collect();
        assert!(expr1.len() > 70, "注册面 needsExprArgs 名字应多于旧手抄名单，实际 {}", expr1.len());
        for name in &expr1 {
            assert!(method_needs_expr_args(name), "表里 expr=1 的名字必须判真：{name}");
            assert!(
                method_needs_expr_args_legacy_hand_list(name) || !LEGACY_HAND_LIST_TOO_SHORT.contains(&name.as_str()),
                "旧名单里有的名字表里也必须有：{name}"
            );
        }
        // 旧手抄名单 ⊆ 表（方向一：表只能更全）。
        for name in LEGACY_HAND_LIST_TOO_SHORT {
            assert!(method_needs_expr_args(name), "旧手抄名单的名字表里缺席（导出漏列）：{name}");
        }
        // 表里多出来的 23 名必须都是 METHOD 腿可达的内建（方向二：不多出幽灵）。
        let funcodes = std::fs::read_to_string(
            Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv"),
        )
        .expect("读 funcodes.tsv");
        let methods: std::collections::HashSet<String> = funcodes
            .lines()
            .filter_map(|l| l.strip_prefix("method "))
            .map(|s| s.trim().to_uppercase())
            .collect();
        for name in &expr1 {
            assert!(methods.contains(name), "needsExprArgs=1 但不在 funcodes 的 method 段：{name}");
        }
    }

    /// 旧手抄名单的**抽样**（完整 70 名在 `method_needs_expr_args_legacy_hand_list` 里）：
    /// 这里只列「曾经最容易漏」的几族，给上面那条闸做方向一的锚。
    const LEGACY_HAND_LIST_TOO_SHORT: [&str; 10] = [
        "ALLSAMES",
        "DT_ROW_ADD",
        "FINDELEMENT",
        "MAP_GET",
        "REPLACE",
        "SETVAR",
        "STRJOIN",
        "SUMARRAY",
        "VARSETEX",
        "GETMETH",
    ];

    /// 方法族形态 2b「evalRef 判据」：声明了 `evalRef` 的内建方法（`REPLACE`，`Builtins.kt:982`
    /// 的 `needsExprArgs`）**实参不降级** —— 基线只有一条 tag9 marker、没有前导 `_CALL`；
    /// 没声明 `evalRef` 的内建方法（`ENCODETOUNI`）实参照常 `lowerExpr`，用户函数调用降成
    /// 前导 `_CALL` + 返回哨兵（`ErbProgramCompiler.kt:2817-2823`）。
    /// 判据来源：`Builtins.kt:982` `needsExprArgs(name) = map[name]?.evalRef != null`。
    #[test]
    fn method_evalref_keeps_args_unstaged() {
        assert!(method_needs_expr_args("REPLACE"), "REPLACE 声明了 evalRef");
        assert!(method_needs_expr_args("findelement"), "名字比较大小写无关");
        assert!(!method_needs_expr_args("ENCODETOUNI"), "ENCODETOUNI 无 evalRef");
        // 判例（2026-12-02 全量闸）：`DOKU_COMF_CTRL_SYS` 第 167 行
        // `FINDELEMENT TARGET,DOKUDIM_REAL_TARGET(),1,CHARANUM` 的基线只有一条
        // `op=114 line=167 tag 9`，没有前导 `_CALL`；漏这条判据会多发 5 条指令（预测 332 / 基线 327）。
        let src = "@REPLF\n#FUNCTIONS\nRETURNF \"y\"\n@EVALM\nREPLACE RESULTS, \"a\", REPLF()\n";
        let units = collect_all_named("mevalref", src);
        let u = units.iter().find(|x| x.name == "EVALM").expect("EVALM 单元");
        assert_eq!(u.unsupported, 0, "evalRef 方法带用户调用实参不得判未覆盖");
        let calls = Calls::from_units(&units);
        let call_op = opcode_by_name(&opcodes(), "_CALL").unwrap();
        let method_op = opcode_by_name(&opcodes(), "METHOD").unwrap();
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        assert_eq!(p.iter().filter(|x| x.inst.op == method_op).count(), 1, "只有一条 METHOD marker");
        assert_eq!(
            p.iter().filter(|x| x.inst.op == call_op).count(),
            0,
            "evalRef 方法实参不降级 ⇒ 无前导 _CALL"
        );
    }

    /// 方法族形态 3「无返回/用户支」：用户 `#FUNCTION`(INT) 与 `#FUNCTIONS`(STR) 语句位调用
    /// 走 `stageArgs` + `_CALL`（c=ret 槽；STR 时 b 置 bit28）+ 合成 RESULT/RESULTS 赋值
    /// marker（tag4 / ArgTag36），**不发 op=114 的 tag9 marker**（`compileMethod:3561-3575`）。
    #[test]
    fn method_user_int_str_call_synth_result() {
        let src = "@MYINT\n#FUNCTION\nRETURNF 1\n@MYSTR\n#FUNCTIONS\nRETURNF \"x\"\n@CALLER\nMYINT 1, 2\nMYSTR 3\n";
        let units = collect_all_named("muser", src);
        let caller = units.iter().find(|u| u.name == "CALLER").expect("CALLER 单元");
        assert_eq!(caller.unsupported, 0, "用户方法语句位不得判未覆盖");
        assert_eq!(caller.stmts.len(), 2);
        assert!(matches!(&caller.stmts[0].body, Some(SBody::Method { builtin: false, name, .. }) if name == "MYINT"));
        assert!(matches!(&caller.stmts[1].body, Some(SBody::Method { builtin: false, name, .. }) if name == "MYSTR"));
        let calls = Calls::from_units(&units);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(caller, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        let call_op = opcode_by_name(&opcodes(), "_CALL").unwrap();
        let method_op = opcode_by_name(&opcodes(), "METHOD").unwrap();
        let call_preds: Vec<&Pred> = p.iter().filter(|x| x.inst.op == call_op).collect();
        assert_eq!(call_preds.len(), 2, "INT/STR 用户方法各一条 _CALL");
        assert_eq!(call_preds[0].inst.b, 2, "MYINT argc=2，b 不带 STR bit");
        assert_eq!(call_preds[0].target.as_deref(), Some("MYINT"));
        assert_eq!(call_preds[1].inst.b, 1 | STR_RET_BIT, "MYSTR argc=1，b 置 bit28");
        assert_eq!(call_preds[1].target.as_deref(), Some("MYSTR"));
        assert!(!p.iter().any(|x| x.inst.op == method_op), "用户 INT/STR 不发 tag9 METHOD marker");
        // 两条合成赋值 marker（RESULT / RESULTS）+ 非方法帧收尾 RESULT=0 = 3 条 SET marker。
        let set_op = opcodes().alias("SET").unwrap().opcode as i32;
        let set_markers = p.iter().filter(|x| x.inst.op == set_op).count();
        assert_eq!(set_markers, 3, "两条合成 RESULT/RESULTS 赋值 + 收尾 RESULT=0");
        // 前两条池记录是合成赋值（tag4 / ArgTag36），第三条是收尾 RESULT=0。
        for idx in 0..2u32 {
            let sa = cb.statement(idx).unwrap();
            assert_eq!(sa.tag, 4, "合成 RESULT/RESULTS 赋值 tag=4");
            assert_eq!(sa.arg.as_ref().map(|a| a.tag), Some(36), "ArgTag36 SpSet");
        }
    }

    /// 方法族形态 4「FLOAT 返回不降级」：用户 `#FUNCTIONF` 语句位调用命中 FLOAT 支，
    /// 走单条 tag9 METHOD marker（op=114），**不发 `_CALL`、不写 RESULT**
    /// （`ErbProgramCompiler.kt:3560` marker(s)；运行期重入取 floatResult）。
    #[test]
    fn method_user_float_marker_no_downgrade() {
        let src = "@MYF\n#FUNCTIONF\nRETURNF 1.5\n@CALLER\nMYF 1\n";
        let units = collect_all_named("mfloat", src);
        let caller = units.iter().find(|u| u.name == "CALLER").expect("CALLER 单元");
        assert_eq!(caller.unsupported, 0, "FLOAT 用户方法语句位不得判未覆盖");
        assert!(matches!(&caller.stmts[0].body, Some(SBody::Method { builtin: false, .. })));
        let calls = Calls::from_units(&units);
        assert!(calls.is_float("MYF"), "#FUNCTIONF 必须进 float_methods 表");
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(caller, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        let method_op = opcode_by_name(&opcodes(), "METHOD").unwrap();
        let call_op = opcode_by_name(&opcodes(), "_CALL").unwrap();
        let markers: Vec<&Pred> = p.iter().filter(|x| x.inst.op == method_op).collect();
        assert_eq!(markers.len(), 1, "FLOAT 用户方法 = 单条 tag9 marker");
        assert!(!p.iter().any(|x| x.inst.op == call_op), "FLOAT 不得发 _CALL（不降级）");
        let sa = cb.statement(markers[0].inst.a as u32).unwrap();
        assert_eq!(sa.tag, 9);
        assert_eq!(sa.arg.as_ref().map(|a| a.tag), Some(9));
        assert!(matches!(&sa.arg.as_ref().unwrap().body, ArgBody::One(_)));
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
        assert_eq!(start, Expr::IntLiteral(0, -1, -1));
        assert_eq!(end, Expr::IntLiteral(5, -1, -1), "常量折叠");
        assert_eq!(step, Expr::IntLiteral(1, -1, -1));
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
                assert_eq!(*start, Expr::IntLiteral(0, -1, -1));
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
                start: Expr::IntLiteral(0, -1, -1),
                end: Expr::IntLiteral(10, -1, -1),
                step: Expr::IntLiteral(0, -1, -1),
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
                start: Expr::IntLiteral(0, -1, -1),
                end: Expr::IntLiteral(10, -1, -1),
                step: Expr::Unary { op: OperatorCode::Minus, operand: Box::new(Expr::IntLiteral(1, -1, -1))  , line: -1, col: -1 },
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
                start: Expr::IntLiteral(0, -1, -1),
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

    /// 语句族补齐（v5 波）：未定义的**静态** CALL / CALLF 编 THROW 哨兵（`emitStaticTargetNotFound`，
    /// `ErbProgramCompiler.kt:1986-1988`），池 raw = 语句码名、code = "THROW"。
    /// 原版判据：`CALL_Instruction.SetJumpTo`（spec: FunctionIdentifier.cs:3532-3535）→ `line.IsError`，
    /// 执行到该行才抛 CodeEE（`Process.cs:1017-1019`）。语料判例：eraQueenA+ 三处（
    /// `CALL SET_SLAVE_AFTERWARDS` 等目标只出现在注释里）。
    #[test]
    fn undefined_static_call_emits_throw_sentinel() {
        let u = collect_one_named("undefcall", "@F\nCALL NO_SUCH_FUNC\nRETURN\n");
        assert_eq!(u.unsupported, 0, "CALL 不判未覆盖");
        // 不能用 `emit_ok`（它喂 `Calls::from_units(&[])`，空表走「旧装置特权」= 一律按已知），
        // 本判据要的是**非空** known 表：只登记本单元的函数名。
        let calls = Calls::from_units(std::slice::from_ref(&u));
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        assert!(
            p.iter().any(|x| x.inst.op == 196),
            "未定义静态 CALL ⇒ THROW marker（op=196），实际流 {:?}",
            p.iter().map(|x| x.inst.op).collect::<Vec<_>>()
        );
        let pool = cb.stmt_pool_snapshot();
        assert_eq!(cb.stmt_string(pool.stmts[0].raw), Some("CALL"), "池 raw = 触发语句码名");
        assert_eq!(cb.stmt_string(pool.stmts[0].code), Some("THROW"));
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

    /// 行尾注释不得进标签名：`$TOP ; 顶部` 的定义名 = `TOP`，`GOTO TOP ; 回边` 的目标 =
    /// `TOP`（Kotlin 定义行取首个 `Token.Identifier`，`LexicalAnalyzer.kt:910-923`；
    /// GOTO 目标 `ReadString(StrEndWith.LeftParenthesis_Bracket_Comma_Semicolon)`，
    /// `ArgumentParser.cs:730`）。语料实测 3 处该形态（`qol_MAP.ERB:742` 的
    /// `GOTO POST_MOVE ; 决定` 等），旧实现把整串当标签 ⇒ 误走 THROW 哨兵。
    #[test]
    fn goto_with_trailing_comment_resolves_label() {
        let u = collect_one_named("goto5","@F
$TOP ; 顶部
X = 1
GOTO TOP ; 回边
");
        assert_eq!(u.unsupported, 0, "带注释的标签/GOTO 不得判未覆盖");
        let mut cb = CodeBuilder::new();
        let calls = Calls::from_units(&[]);
        let (p, labels) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        // pc0 X=1 marker（= 标签 pc）/ pc1 _JUMP a=-2 → 0 / pc2 RESULT=0 / pc3 _RET
        assert_eq!(p.len(), 4, "不得出现 THROW 哨兵");
        assert_eq!(p[1].inst.op, 19, "_JUMP");
        assert_eq!(p[1].inst.a, -2, "回边落到标签 pc0");
        assert_eq!(labels, vec![("TOP".to_string(), 0)]);
    }

    /// 标签定义行 `$ NAME`（符号与名字之间有空白，`COMF410 掃除.ERB:58`）：剥 `$` 后必须再
    /// trim，否则截出空名 ⇒ GOTO 找不到目标、发 THROW 哨兵（`emitStaticTargetNotFound:1986-1988`）。
    /// 基准 `LexicalAnalyzer.kt:910-923`（定义行取首个 `Token.Identifier`，空白由 lexer 吸收）。
    #[test]
    fn goto_label_with_space_after_dollar_resolves() {
        let u = collect_one_named("goto6", "@F
$ CANCEL_LOOP
X = 1
GOTO CANCEL_LOOP
");
        assert_eq!(u.unsupported, 0, "$ NAME 形态不得判未覆盖");
        let mut cb = CodeBuilder::new();
        let calls = Calls::from_units(&[]);
        let (p, labels) =
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        assert_eq!(p.len(), 4, "不得出现 THROW 哨兵");
        assert_eq!(p[1].inst.op, 19, "_JUMP");
        assert_eq!(p[1].inst.a, -2, "回边落到标签 pc0");
        assert_eq!(labels, vec![("CANCEL_LOOP".to_string(), 0)], "标签名不得被空白截成空串");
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

    // -----------------------------------------------------------------------
    // d-8b-2：TRYC 块（CATCH/ENDCATCH）+ FORM 动态名（`_CALL_BY_NAME`）
    // -----------------------------------------------------------------------

    /// TRYCCALLFORM（TRYC + 动态名）的两步式：`_CALL_BY_NAME(argc|try, c=hitFlag)` →
    /// `_JUMP_IF_TRUE`（命中时跳**越过** miss 跳转）→ `_JUMP`（miss → catch 体首）；
    /// CATCH 行那条 `_JUMP` 跳越整个 catch 体到 ENDCATCH 之后。
    /// 判据同时钉住「miss 跳转先发、命中跳转后回填」的发射序（反了会跳进自己）。
    #[test]
    fn tryccallform_two_step_shape() {
        let u = collect_one_named(
            "tryc1",
            "@F\nTRYCCALLFORM \"A_{LOCAL}\", 1\nCATCH\nPRINTL \"x\"\nENDCATCH\n",
        );
        assert_eq!(u.unsupported, 0, "TRYCCALLFORM/CATCH/ENDCATCH 不得判未覆盖");
        let tgt = collect_one_named("tryc1b", "@TARGET\nRETURN\n");
        let calls = Calls::from_units(&[tgt]);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        let ops: Vec<i32> = p.iter().map(|x| x.inst.op).collect();
        let call = ops
            .iter()
            .position(|&o| o == 198)
            .unwrap_or_else(|| panic!("缺 _CALL_BY_NAME：{ops:?}"));
        assert_eq!(p[call].inst.b & 0x3fff_ffff, 1, "argc=1（低位）");
        assert_eq!(p[call].inst.b & TRY_BIT, TRY_BIT, "bit31 = try");
        assert!(p[call].inst.c >= 0, "c = 命中标志槽");
        assert_eq!(ops[call + 1], 21, "_JUMP_IF_TRUE");
        assert_eq!(p[call + 1].inst.b, 1, "命中跳越过紧随的 miss 跳转（+1，不是 +0）");
        assert_eq!(ops[call + 2], 19, "miss = _JUMP");
        assert_eq!(p[call + 2].inst.a, 1, "miss 落到 catch 体首（跳过 CATCH 那条 _JUMP）");
        assert_eq!(ops[call + 3], 19, "CATCH 行 _JUMP");
        // catch 体 = PRINTL 的 marker 一条，ENDCATCH 紧随其后；合成收尾（RESULT=0 marker + _RET）
        // 落在 ENDCATCH 之后 ⇒ CATCH 的跳越量 = 1。
        assert_eq!(p[call + 3].inst.a, 1, "CATCH 跳越 catch 体");
        assert!((29..=197).contains(&ops[call + 4]), "catch 体的 PRINTL marker");
        assert!((29..=197).contains(&ops[call + 5]), "合成收尾 marker（RESULT = 0）");
        assert_eq!(ops[call + 6], 23, "函数 `_RET`");
    }

    /// 静态 TRYC 目标缺失（`known` 里没有）：只发 `_JUMP → catch 体首`（不 stage 实参、不 `_CALL`），
    /// 复刻原版 `calledFunction == null → JumpTo(JumpToEndCatch)`。
    #[test]
    fn static_tryc_missing_jumps_to_catch() {
        let u = collect_one_named("tryc2", "@F\nTRYCCALL MISSING, 1\nCATCH\nENDCATCH\n");
        let other = collect_one_named("tryc2b", "@OTHER\nRETURN\n");
        let calls = Calls::from_units(&[other]);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        assert_eq!(p[0].inst.op, 19, "首条 = miss `_JUMP`");
        assert_eq!(p[0].inst.a, 1, "miss 落到 catch 体首");
        assert_eq!(p[1].inst.op, 19, "CATCH 行跳越空 catch 体");
        assert!(!p.iter().any(|x| x.inst.op == 22), "缺失目标不得发 `_CALL`");
    }

    /// 静态 TRY（非 TRYC）目标缺失：整行不发射（原版 `isTry → return`）。
    #[test]
    fn static_try_missing_emits_nothing() {
        let u = collect_one_named("try3", "@F\nTRYCALL MISSING, 1\nRETURN\n");
        let other = collect_one_named("try3b", "@OTHER\nRETURN\n");
        let calls = Calls::from_units(&[other]);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        assert!(!p.iter().any(|x| x.inst.op == 22), "TRY 缺失目标不得发 `_CALL`");
        assert!(!p.iter().any(|x| x.inst.op == 19), "TRY 缺失目标不得发 `_JUMP`");
    }

    /// 静态 TRYC 命中（`known` 里有）：`_CALL` 带 bit31 + 开块（CATCH 能配对）。
    #[test]
    fn static_tryc_hit_sets_try_bit() {
        let u = collect_one_named("tryc4", "@F\nTRYCCALL TARGET\nCATCH\nENDCATCH\n");
        let tgt = collect_one_named("tryc4b", "@TARGET\nRETURN\n");
        let calls = Calls::from_units(&[tgt]);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        let call = p.iter().find(|x| x.inst.op == 22).expect("缺 _CALL");
        assert_eq!(call.inst.b & TRY_BIT, TRY_BIT, "TRYC 命中同样置 try 位");
        assert!(p.iter().any(|x| x.inst.op == 19), "CATCH 那条跳越 _JUMP");
    }

    /// TRYC 块未闭合（缺 CATCH/ENDCATCH）：编译期报错，不许静默。
    #[test]
    fn tryc_without_catch_is_error() {
        let u = collect_one_named("tryc5", "@F\nTRYCCALLFORM \"A\"\nRETURN\n");
        let calls = Calls::from_units(&[]);
        let mut cb = CodeBuilder::new();
        assert!(
            emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).is_err(),
            "TRYC 开块后必须有 CATCH+ENDCATCH"
        );
    }

    // -----------------------------------------------------------------------
    // d-8b-3：CALLSTR 族（`TRYCALLSTR` / `TRYCCALLSTR` → `_CALL_STR`(245)）
    // -----------------------------------------------------------------------

    fn op_by_name(name: &str) -> i32 {
        opcodes()
            .opcodes()
            .iter()
            .find(|e| e.name == name)
            .unwrap_or_else(|| panic!("码表缺 {name}"))
            .idx as i32
    }

    /// 纯 TRY 形态：`_CALL_STR` 一条，`b` 只带 bit31（无 bit30、无 CALLF 位），`c` = NONE。
    /// 名字私有用 `#DIMS`（无尺寸 ⇒ Kotlin `CorpusScan.kt:241` 的 coerceIn(1,3) 记 1 维），
    /// 这条同时钉住「函数私有串声明必须注入语句层符号器」，否则整行会判类型不符。
    #[test]
    fn trycallstr_emits_call_str_try_bit() {
        let u = collect_one_named(
            "cs1",
            "@F\n#DIMS NAME\nNAME '= \"TARGET\"\nTRYCALLSTR NAME\nRETURN\n",
        );
        assert_eq!(u.unsupported, 0, "私有 #DIMS + TRYCALLSTR 不得判未覆盖");
        let (p, _) = emit_ok(&u);
        let cs: Vec<usize> = p
            .iter()
            .enumerate()
            .filter(|(_, x)| x.inst.op == 245)
            .map(|(i, _)| i)
            .collect();
        assert_eq!(cs.len(), 1, "每行 TRYCALLSTR 恰一条 _CALL_STR");
        let i = cs[0];
        assert_eq!(p[i].inst.b & TRY_BIT, TRY_BIT, "bit31 = try");
        assert_eq!(p[i].inst.b & JUMP_BIT, 0, "TRYCALLSTR 不带 bit30（那是 JUMPFORM 族）");
        assert_eq!(p[i].inst.c, NONE, "纯 TRY 无命中标志槽");
        assert!(p[i].inst.a >= 0, "a = 名字整串所在临时槽");
    }

    /// TRYC 形态的两步式：`_CALL_STR(c=flag)` → `_JUMP_IF_TRUE`（命中跳越过 miss 跳转）→
    /// `_JUMP`（miss → catch 体首，即跳过 CATCH 那条跳越）。发射序反了会跳进自己。
    #[test]
    fn tryccallstr_two_step_shape() {
        let u = collect_one_named(
            "cs2",
            "@F\n#DIMS NAME\nNAME '= \"GHOST\"\nTRYCCALLSTR NAME\nCATCH\nPRINTL \"x\"\nENDCATCH\n",
        );
        assert_eq!(u.unsupported, 0, "TRYCCALLSTR/CATCH/ENDCATCH 不得判未覆盖");
        let (p, _) = emit_ok(&u);
        let call = p
            .iter()
            .position(|x| x.inst.op == 245)
            .unwrap_or_else(|| panic!("缺 _CALL_STR：{:?}", p.iter().map(|x| x.inst.op).collect::<Vec<_>>()));
        assert_eq!(p[call].inst.b & TRY_BIT, TRY_BIT, "bit31 = try");
        assert!(p[call].inst.c >= 0, "TRYC 的 c = 命中标志槽（不是 NONE）");
        assert_eq!(p[call + 1].inst.op, op_by_name("_JUMP_IF_TRUE"));
        assert_eq!(p[call + 1].inst.b, 1, "命中跳越过紧随的 miss 跳转");
        assert_eq!(p[call + 2].inst.op, op_by_name("_JUMP"), "miss = _JUMP");
        assert_eq!(p[call + 2].inst.a, 1, "miss 落到 catch 体首");
        assert_eq!(p[call + 3].inst.op, op_by_name("_JUMP"), "CATCH 行跳越 catch 体");
    }

    /// `maxArgc` 必须抬到 64（`RUNTIME_CALL_STAGE_SLOTS`）：同函数后面那条静态 `CALL` 的实参
    /// 临时槽得从 64 起，否则运行期 `_CALL_STR` 写进 `R0..` 的实参会踩掉静态调用的暂存槽。
    #[test]
    fn call_str_raises_max_argc_to_64() {
        let u = collect_one_named(
            "cs3",
            "@F\n#DIMS NAME\nNAME '= \"TARGET\"\nTRYCALLSTR NAME\nCALL TARGET, 7\nRETURN\n",
        );
        let tgt = collect_one_named("cs3b", "@TARGET\nRETURN\n");
        let calls = Calls::from_units(&[tgt]);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        let set_int = op_by_name("_SET_INT");
        let stage = p
            .iter()
            .find(|x| x.inst.op == set_int)
            .unwrap_or_else(|| panic!("静态 CALL 的实参常量应有 _SET_INT"));
        assert!(
            stage.inst.a >= 64,
            "实参临时槽 {} 必须 >= 64（maxArgc 抬升漏了）",
            stage.inst.a
        );
    }

    /// 对照：不含 CALLSTR 的函数，临时槽不受 64 抬升影响（`tempBase` 仍 = 探测遍量出的
    /// `maxArgc`，单实参 ⇒ 1）。
    #[test]
    fn plain_call_keeps_small_temp_base() {
        let u = collect_one_named("cs4", "@F\nCALL TARGET, 7\nRETURN\n");
        let tgt = collect_one_named("cs4b", "@TARGET\nRETURN\n");
        let calls = Calls::from_units(&[tgt]);
        let mut cb = CodeBuilder::new();
        let (p, _) = emit_unit(&u, &opcodes(), &calls, &DeclTypes::default(), &mut cb).unwrap();
        let stage = p
            .iter()
            .find(|x| x.inst.op == op_by_name("_SET_INT"))
            .expect("静态 CALL 的实参常量应有 _SET_INT");
        assert_eq!(stage.inst.a, 1, "tempBase = maxArgc = 1（单实参）");
        assert!(stage.inst.a < 64, "不得被 CALLSTR 的 64 抬升波及");
    }

    /// 类型闸：整行必须是**字符串**表达式（`ArgBuilders.kt:1652-1666` 的 `OperandType::Str` 闸）——
    /// 传整数变量不发射、判未覆盖，不许静默当成 0 号串槽。
    #[test]
    fn call_str_rejects_int_operand() {
        let u = collect_one_named("cs5", "@F\n#DIM N\nTRYCALLSTR N\nRETURN\n");
        assert_eq!(u.unsupported, 1, "int 操作数必须判未覆盖");
        let (p, _) = emit_ok(&u);
        assert!(!p.iter().any(|x| x.inst.op == 245), "类型不符不得发 _CALL_STR");
    }

    /// 字符串字面量与 `@"…"` 插值都算串（不特判空串 / 空白名，原版无此分支）。
    #[test]
    fn call_str_accepts_literal_and_form() {
        for src in [
            "@F\nTRYCALLSTR \"TARGET\"\nRETURN\n",
            "@F\nX = 1\nTRYCALLSTR @\"TARGET_{X}\"\nRETURN\n",
        ] {
            let u = collect_one_named("cs6", src);
            assert_eq!(u.unsupported, 0, "字面量/插值名应可编译：{src:?}");
            let (p, _) = emit_ok(&u);
            assert!(p.iter().any(|x| x.inst.op == 245), "应有 _CALL_STR");
        }
    }

    /// FORM 串实参（`@"…"`）自 rawstr 路起**可测**：FORM 词法 token 经 `pop_terms` 与
    /// Kotlin `ParseSupport.kt:210` 同路解析成 `FormStringTerm`（`Parser.kt:355-360`），
    /// 不再走「本版不量」（`SBuild::Skip`）那条退出判红面的路。
    ///
    /// 基线口径（entry 34159）：`RETURNF @"自己的"` = `_EVAL_STR` + `_RETS`，**不折**
    /// `StrLiteral`（`@"…"` 是 FORM 串，运行期展开；C# `LexicalAnalyzer.cs:886-903`）。
    #[test]
    fn form_str_args_are_measured() {
        let ok = collect_one_named("cs7", "@F\nPRINTS \"x\"\nRETURN\n");
        assert_eq!(ok.form_skips, 0, "纯文本实参不是「不量」形态");
        assert!(ok.covered());
        let f = collect_one_named("cs8", "@F\n#FUNCTION\nRETURNF @\"自己的\"\nRETURN\n");
        assert_eq!(f.form_skips, 0, "FORM 子词实参已按表达式解析，不再「不量」");
        assert_eq!(f.unsupported, 0, "FORM 子词可测后不得判不支持");
        assert!(f.covered(), "FORM 子词可测后应进判红面");
        let (p, _) = emit_ok(&f);
        assert!(p.iter().any(|x| x.inst.op == op_by_name("_EVAL_STR")), "FORM 串必须走 _EVAL_STR");
    }
}
