//! 平铺语句源模型（M0）。
//!
//! 蓝图 §3.3 把 VM 布局 crate（eratw-vm-ir，w-k0-ir）划给别的 lane；在它落地前，
//! 本 crate 自带 `FlatStmtSource` + `FlatImage`（POC 的布局，版本化二进制编解码），
//! 供 exec 与 FFI 在本 lane 内自洽跑通 M0。k0-ir 交付后由组长接线适配器
//! （为 ProgramImage 实现 `FlatStmtSource`），exec 的状态机与派发不需要改动。
#![forbid(unsafe_code)]

use std::collections::HashMap;

pub type StmtIdx = u32;
pub type ExprIdx = u32;
pub type FnId = u32;
pub type FormIdx = u32;

pub const NO_EXPR: ExprIdx = u32::MAX;
pub const NO_DST: u32 = u32::MAX;

/// 250 槽派发表长度（蓝图 §2.5 / §4.4：派发槽 250）。
pub const OP_COUNT: usize = 250;

// ---- M0 opcodes ----
pub const OP_NOP: u8 = 0;
pub const OP_ASSIGN: u8 = 1;
pub const OP_ADD_ASSIGN: u8 = 2;
pub const OP_SUB_ASSIGN: u8 = 3;
pub const OP_MUL_ASSIGN: u8 = 4;
pub const OP_DIV_ASSIGN: u8 = 5;
pub const OP_JUMP: u8 = 6;
pub const OP_JUMP_IF_FALSE: u8 = 7;
pub const OP_CALL: u8 = 8;
pub const OP_CALLFORM: u8 = 9;
pub const OP_RETURN: u8 = 10;
pub const OP_PRINT: u8 = 11;
pub const OP_PRINTV: u8 = 12;
pub const OP_PRINTFORM: u8 = 13;
// M3a 控制流 / 等待（opcode 14..=22；250 槽表其余位置仍为 UnsupportedStatement）。
pub const OP_BRANCH: u8 = 14;
pub const OP_WHILE: u8 = 15;
pub const OP_WEND: u8 = 16;
pub const OP_FOR: u8 = 17;
pub const OP_NEXT: u8 = 18;
pub const OP_SWITCH: u8 = 19;
pub const OP_WAIT_INPUT: u8 = 20;
pub const OP_WAIT_TIME: u8 = 21;
// M3a2: BREAK/CONTINUE (target is fixed by the emitter into Site; the executor does not rebuild lexical structure).
pub const OP_BREAK: u8 = 22;
pub const OP_CONTINUE: u8 = 23;
// M3b: DO/LOOP/RESTART/GOTO + DATA/DATALIST/STRDATA/RESETDATA（DO 是 ENDIF 行 36 的别名，无自身 250 行槽位）。
pub const OP_DO: u8 = 24;
pub const OP_LOOP: u8 = 25;
pub const OP_RESTART: u8 = 26;
pub const OP_GOTO: u8 = 27;
pub const OP_DATA: u8 = 28;
pub const OP_DATALIST: u8 = 29;
pub const OP_STRDATA: u8 = 30;
pub const OP_RESETDATA: u8 = 31;

// ---- 表达式 kind ----
pub const EXPR_INT: u8 = 0;
pub const EXPR_STR: u8 = 1;
pub const EXPR_LOCAL_INT: u8 = 2;
pub const EXPR_LOCAL_STR: u8 = 3;
pub const EXPR_ARG_INT: u8 = 4;
pub const EXPR_ARG_STR: u8 = 5;
pub const EXPR_GLOBAL_INT: u8 = 6;
pub const EXPR_GLOBAL_STR: u8 = 7;
pub const EXPR_ADD: u8 = 8;
pub const EXPR_SUB: u8 = 9;
pub const EXPR_MUL: u8 = 10;
pub const EXPR_DIV: u8 = 11;
pub const EXPR_MOD: u8 = 12;
pub const EXPR_EQ: u8 = 13;
pub const EXPR_NE: u8 = 14;
pub const EXPR_LT: u8 = 15;
pub const EXPR_LE: u8 = 16;
pub const EXPR_GT: u8 = 17;
pub const EXPR_GE: u8 = 18;
pub const EXPR_AND: u8 = 19;
pub const EXPR_OR: u8 = 20;
pub const EXPR_NOT: u8 = 21;
pub const EXPR_NEG: u8 = 22;
// M3a 表达式：安全算术、位运算、浮点/字符串拼接、三目。
pub const EXPR_SAFE_ADD: u8 = 23;
pub const EXPR_SAFE_SUB: u8 = 24;
pub const EXPR_SAFE_MUL: u8 = 25;
pub const EXPR_SAFE_DIV: u8 = 26;
pub const EXPR_SAFE_MOD: u8 = 27;
pub const EXPR_SAFE_NEG: u8 = 28;
pub const EXPR_NAND: u8 = 29;
pub const EXPR_NOR: u8 = 30;
pub const EXPR_XOR: u8 = 31;
pub const EXPR_BIT_AND: u8 = 32;
pub const EXPR_BIT_OR: u8 = 33;
pub const EXPR_BIT_XOR: u8 = 34;
pub const EXPR_BIT_NOT: u8 = 35;
pub const EXPR_SHL: u8 = 36;
pub const EXPR_SHR: u8 = 37;
pub const EXPR_FLOAT: u8 = 38;
pub const EXPR_STR_ADD: u8 = 39;
pub const EXPR_STR_MUL: u8 = 40;
pub const EXPR_TERNARY: u8 = 41;
pub const EXPR_SYSTEM_COUNT: u8 = 42;
// M3d：函数调用表达式（`rec.a` = `call_exprs` 下标；实参/调用名在附加表里）。
pub const EXPR_FUNC_CALL: u8 = 43;
pub const EXPR_KIND_COUNT: u8 = 44;

// ---- 复合赋值 op ----
pub const COP_ADD: u8 = 1;
pub const COP_SUB: u8 = 2;
pub const COP_MUL: u8 = 3;
pub const COP_DIV: u8 = 4;

// ---- Site kind ----
pub const SITE_NONE: u8 = 0;
pub const SITE_ASSIGN: u8 = 1;
pub const SITE_COMPOUND: u8 = 2;
pub const SITE_JUMP: u8 = 3;
pub const SITE_JUMP_IF_FALSE: u8 = 4;
pub const SITE_CALL: u8 = 5;
pub const SITE_CALLFORM: u8 = 6;
pub const SITE_RETURN: u8 = 7;
pub const SITE_PRINT: u8 = 8;
pub const SITE_PRINTV: u8 = 9;
pub const SITE_PRINTFORM: u8 = 10;
pub const SITE_BRANCH: u8 = 11;
pub const SITE_WHILE: u8 = 12;
pub const SITE_WEND: u8 = 13;
pub const SITE_FOR: u8 = 14;
pub const SITE_NEXT: u8 = 15;
pub const SITE_SWITCH: u8 = 16;
pub const SITE_WAIT_INPUT: u8 = 17;
pub const SITE_WAIT_TIME: u8 = 18;
pub const SITE_BREAK: u8 = 19;
pub const SITE_CONTINUE: u8 = 20;
// M3b 站点
pub const SITE_DO: u8 = 21;
pub const SITE_LOOP: u8 = 22;
pub const SITE_RESTART: u8 = 23;
pub const SITE_GOTO: u8 = 24;
pub const SITE_DATA: u8 = 25;
pub const SITE_DATAFORM: u8 = 26;
pub const SITE_DATALIST: u8 = 27;
pub const SITE_ENDLIST: u8 = 28;
pub const SITE_STRDATA: u8 = 29;
pub const SITE_RESETDATA: u8 = 30;

// ---- VarRef kind ----
pub const VAR_LOCAL_INT: u8 = 0;
pub const VAR_LOCAL_STR: u8 = 1;
pub const VAR_ARG_INT: u8 = 2;
pub const VAR_ARG_STR: u8 = 3;
pub const VAR_GLOBAL_INT: u8 = 4;
pub const VAR_GLOBAL_STR: u8 = 5;
/// 系统只读 `COUNT`（REPEAT/REND 的循环计数；FOR 用其具名变量）。
pub const VAR_SYSTEM_COUNT: u8 = 6;

/// 变量引用（flat 下标；#DIM / 索引访问在编译期已折叠）。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum VarRef {
    LocalInt(u32),
    LocalStr(u32),
    ArgInt(u32),
    ArgStr(u32),
    GlobalInt(u32),
    GlobalStr(u32),
    /// 系统变量 `COUNT`（当前 REPEAT 计数；index 恒 0）。
    SystemCount,
}

impl VarRef {
    pub fn kind(self) -> u8 {
        match self {
            VarRef::LocalInt(_) => VAR_LOCAL_INT,
            VarRef::LocalStr(_) => VAR_LOCAL_STR,
            VarRef::ArgInt(_) => VAR_ARG_INT,
            VarRef::ArgStr(_) => VAR_ARG_STR,
            VarRef::GlobalInt(_) => VAR_GLOBAL_INT,
            VarRef::GlobalStr(_) => VAR_GLOBAL_STR,
            VarRef::SystemCount => VAR_SYSTEM_COUNT,
        }
    }
    pub fn index(self) -> u32 {
        match self {
            VarRef::LocalInt(i)
            | VarRef::LocalStr(i)
            | VarRef::ArgInt(i)
            | VarRef::ArgStr(i)
            | VarRef::GlobalInt(i)
            | VarRef::GlobalStr(i) => i,
            VarRef::SystemCount => 0,
        }
    }
    pub fn from_parts(kind: u8, index: u32) -> Option<VarRef> {
        match kind {
            VAR_LOCAL_INT => Some(VarRef::LocalInt(index)),
            VAR_LOCAL_STR => Some(VarRef::LocalStr(index)),
            VAR_ARG_INT => Some(VarRef::ArgInt(index)),
            VAR_ARG_STR => Some(VarRef::ArgStr(index)),
            VAR_GLOBAL_INT => Some(VarRef::GlobalInt(index)),
            VAR_GLOBAL_STR => Some(VarRef::GlobalStr(index)),
            VAR_SYSTEM_COUNT => Some(VarRef::SystemCount),
            _ => None,
        }
    }
}

/// 表达式记录（12 字节，刻意对齐）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ExprRec {
    pub kind: u8,
    pub a: u32,
    pub b: u32,
}

/// FOR / REPEAT 描述（M3a 扩展段；旧镜像无此段时 count=0）。
/// - `var=None` 表示 REPEAT（计数值暴露为只读 `COUNT`）；`Some` 为 FOR 的用户变量。
/// - `start/end/step` 为表达式下标，`step==NO_EXPR` 表默认 1。
/// - `body` = FOR 后第一条语句；`next_pc` = 对应 NEXT/REND 语句下标。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ForRec {
    pub var: Option<VarRef>,
    pub start: ExprIdx,
    pub end: ExprIdx,
    pub step: ExprIdx,
    pub body: StmtIdx,
    pub next_pc: StmtIdx,
}

/// SWITCH 单个 CASE 描述。
/// kind：0=EQ_INT（`a` 为整型常量）、1=EQ_STR（`a` 为字符串池下标）、
/// 2=RANGE_INT（`a..=b` 闭区间，TODO(verify) 上界闭包）、3=ELSE。
pub const SWITCH_EQ_INT: u8 = 0;
pub const SWITCH_EQ_STR: u8 = 1;
pub const SWITCH_RANGE_INT: u8 = 2;
pub const SWITCH_ELSE: u8 = 3;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SwitchCase {
    pub kind: u8,
    pub a: i64,
    pub b: i64,
    pub target: StmtIdx,
}

/// 语句的语义站点（与 op 分离存放）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Site {
    None,
    Assign {
        dst: VarRef,
        expr: ExprIdx,
    },
    Compound {
        op: u8,
        dst: VarRef,
        expr: ExprIdx,
    },
    Jump {
        target: StmtIdx,
    },
    JumpIfFalse {
        expr: ExprIdx,
        target: StmtIdx,
    },
    Call {
        callee: FnId,
        arg_start: u16,
        arg_len: u16,
        dst: u32,
    },
    CallForm {
        form: FormIdx,
        arg_start: u16,
        arg_len: u16,
        dst: u32,
    },
    Return {
        expr: ExprIdx,
    },
    Print {
        form: FormIdx,
        newline: bool,
    },
    PrintValue {
        expr: ExprIdx,
        newline: bool,
    },
    PrintForm {
        form: FormIdx,
        newline: bool,
    },
    /// M3a 通用条件分支：条件为假跳 `target`（IF/ELSEIF/SIF 统一用）。
    Branch {
        expr: ExprIdx,
        target: StmtIdx,
    },
    /// WHILE 头：条件真进入 body（Next），假跳 `target`（WEND 之后）。
    WhileCheck {
        expr: ExprIdx,
        target: StmtIdx,
    },
    /// WEND：重新求值条件，真跳回 `body`，假前进到 WEND 之后（与 C# 一致：不重复执行 WHILE 行）。
    WhileEnd {
        expr: ExprIdx,
        body: StmtIdx,
    },
    ForInit {
        rec: u32,
    },
    Next {
        rec: u32,
    },
    Switch {
        expr: ExprIdx,
        case_start: u32,
        case_len: u32,
        /// 无 CASE 命中且无 CASEELSE 时的默认跳转（ENDSELECT 之后）。
        target: StmtIdx,
    },
    WaitInput,
    WaitTime {
        expr: ExprIdx,
    },
    /// M3a2 BREAK: `target` = exit of the innermost loop (the line after Next/WhileEnd).
    /// Pops FOR/REPEAT loop entries and bumps the counter once before exiting
    /// (C# Instraction.Child.cs:3562-3568: BREAK cycles COUNT once; WHILE/DO have no counter).
    Break {
        target: StmtIdx,
    },
    /// M3a2 CONTINUE: `target` = loop increment point (Next line for FOR/REPEAT; WhileCheck or WhileEnd line for WHILE/DO).
    /// The increment and re-test are performed at that line (net effect matches Instraction.Child.cs:3580-3611).
    Continue {
        target: StmtIdx,
    },
    /// M3b DO 循环头标记（opcode 别名 ENDIF=36 variant 2）：运行时无行为；
    /// 对应的 LOOP 站点 `body` 指向本条之后的第一条语句（Kotlin ErbProgramCompiler.kt:1294-1296）。
    Do,
    /// M3b LOOP 条件尾行（40）：`expr` 真（或 `NO_EXPR` = 无条件）跳回 `body`，假落出循环。
    /// 配对 DO 的 `func.JumpTo` 语义（C# Instraction.Child.cs:3682-3683）。
    Loop {
        expr: ExprIdx,
        body: StmtIdx,
    },
    /// M3b RESTART（43）：跳回当前帧函数入口 `FuncMeta.entry`（同帧，局部变量保留）。
    Restart,
    /// M3b GOTO（38）静态 `$标签`：跳到当前函数内的语句目标 `target`（与 `Jump` 的区别是
    /// 运行期校验 `target` 落在当前帧函数 `[entry, end)` 内；前后向均可，无额外回跳限制）。
    Goto {
        target: StmtIdx,
    },
    /// M3b DATA（166）：「数据表」插入一条延迟求值的字符串表达式句柄。
    Data {
        expr: ExprIdx,
    },
    /// M3b DATAFORM（166 的 variant 1）：插入一条延迟求值的模板句柄。
    DataForm {
        form: FormIdx,
    },
    /// M3b DATALIST（167）：开启一个多行数据组（不可嵌套）。
    DataList,
    /// M3b ENDLIST（167 的 variant 1）：闭合当前数据组并压入数据表（空组也保留）。
    EndList,
    /// M3b STRDATA（169）：从数据表随机取一组，按序求值并用 `'\n'` 连接写入字符串变量 `dst`。
    StrData {
        dst: VarRef,
    },
    /// M3b RESETDATA（159）：复位数据表与变量（局部/全局槽/COUNT）。
    ResetData,
}

impl Site {
    pub fn kind(&self) -> u8 {
        match self {
            Site::None => SITE_NONE,
            Site::Assign { .. } => SITE_ASSIGN,
            Site::Compound { .. } => SITE_COMPOUND,
            Site::Jump { .. } => SITE_JUMP,
            Site::JumpIfFalse { .. } => SITE_JUMP_IF_FALSE,
            Site::Call { .. } => SITE_CALL,
            Site::CallForm { .. } => SITE_CALLFORM,
            Site::Return { .. } => SITE_RETURN,
            Site::Print { .. } => SITE_PRINT,
            Site::PrintValue { .. } => SITE_PRINTV,
            Site::PrintForm { .. } => SITE_PRINTFORM,
            Site::Branch { .. } => SITE_BRANCH,
            Site::WhileCheck { .. } => SITE_WHILE,
            Site::WhileEnd { .. } => SITE_WEND,
            Site::ForInit { .. } => SITE_FOR,
            Site::Next { .. } => SITE_NEXT,
            Site::Switch { .. } => SITE_SWITCH,
            Site::WaitInput => SITE_WAIT_INPUT,
            Site::WaitTime { .. } => SITE_WAIT_TIME,
            Site::Break { .. } => SITE_BREAK,
            Site::Continue { .. } => SITE_CONTINUE,
            Site::Do => SITE_DO,
            Site::Loop { .. } => SITE_LOOP,
            Site::Restart => SITE_RESTART,
            Site::Goto { .. } => SITE_GOTO,
            Site::Data { .. } => SITE_DATA,
            Site::DataForm { .. } => SITE_DATAFORM,
            Site::DataList => SITE_DATALIST,
            Site::EndList => SITE_ENDLIST,
            Site::StrData { .. } => SITE_STRDATA,
            Site::ResetData => SITE_RESETDATA,
        }
    }
}

/// 打印模板：`template_str` 为字符串池下标；`pieces` 是模板切出的片段，
/// 每个占位片段对应一条 int 表达式（`FormSite.expr_ids` 里顺序对应）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Form {
    pub template_str: u32,
    pub piece_start: u32,
    pub piece_len: u32,
}

/// 模板片段（unit_start/unit_len 指向 template_str 的 UTF-16 代码元区间）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct FormPiece {
    pub unit_start: u32,
    pub unit_len: u32,
}

/// 函数元数据（@NAME 体）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FuncMeta {
    pub name: String,
    pub entry: StmtIdx,
    pub end: StmtIdx,
    pub local_int: u32,
    pub local_str: u32,
    pub arg_int: u32,
    pub arg_str: u32,
    /// 前 `int_required` 个 int 实参必须显式传入。
    pub int_required: u32,
    pub str_required: u32,
    /// 对应 arg 下标 `int_required..arg_int`。
    pub int_defaults: Vec<i64>,
    pub str_defaults: Vec<u32>,
}

/// M3d：函数调用表达式记录（`ExprRec{kind: EXPR_FUNC_CALL, a: call_idx}` 指向它）。
///
/// `name` 是字符串池下标（UTF-16；解析按注册表大小写不敏感）；`arg_start`/`arg_len`
/// 指向 `call_args` 里的连续实参槽位，`NO_EXPR` 表示省略的实参。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct CallExprRec {
    pub name: u32,
    pub arg_start: u32,
    pub arg_len: u32,
}

/// 平铺语句源 trait：exec 只通过它取码与元数据。
pub trait FlatStmtSource {
    fn stmt_count(&self) -> u32;
    fn function_count(&self) -> u32;
    fn expr_count(&self) -> u32;
    fn form_count(&self) -> u32;
    fn op(&self, pc: StmtIdx) -> u8;
    fn site(&self, pc: StmtIdx) -> Site;
    fn expr(&self, e: ExprIdx) -> ExprRec;
    fn expr_const(&self, idx: u32) -> i64;
    fn expr_const_count(&self) -> u32 {
        0
    }
    fn expr_str(&self, idx: u32) -> u32;
    fn form(&self, f: FormIdx) -> Form;
    fn form_piece(&self, idx: u32) -> FormPiece;
    /// 表达式池（FORM_PLACEHOLDER=0x0001 之后的表达式下标）。
    fn expr_pool(&self, f: FormIdx) -> &[ExprIdx];
    fn form_piece_count(&self, f: FormIdx) -> u32;
    fn string(&self, id: u32) -> &[u16];
    fn string_count(&self) -> u32;
    fn resolve_function(&self, name: &str) -> Option<FnId>;
    fn func(&self, id: FnId) -> &FuncMeta;
    fn global_counts(&self) -> (u32, u32);
    /// 只读观测（R9）。
    fn mapped_bytes(&self) -> u64 {
        0
    }
    fn strings_bytes(&self) -> u64 {
        0
    }
    fn block_window_bytes(&self) -> u64 {
        0
    }
    fn block_blocks(&self) -> u32 {
        0
    }
    /// M3a 扩展段：FOR/REPEAT 记录（默认无扩展，保持 M0 外部适配器源码兼容）。
    fn for_rec_count(&self) -> u32 {
        0
    }
    fn for_rec(&self, _idx: u32) -> ForRec {
        ForRec {
            var: None,
            start: NO_EXPR,
            end: NO_EXPR,
            step: NO_EXPR,
            body: 0,
            next_pc: 0,
        }
    }
    fn switch_case_count(&self) -> u32 {
        0
    }
    fn switch_case(&self, _idx: u32) -> SwitchCase {
        SwitchCase {
            kind: 255,
            a: 0,
            b: 0,
            target: 0,
        }
    }
    /// M3d 扩展：函数调用表达式记录（默认空，保持既有适配器源码兼容）。
    fn call_expr_count(&self) -> u32 {
        0
    }
    fn call_expr(&self, _idx: u32) -> CallExprRec {
        CallExprRec::default()
    }
    fn call_arg_count(&self) -> u32 {
        0
    }
    fn call_arg(&self, _idx: u32) -> ExprIdx {
        NO_EXPR
    }
}

/// 平铺镜像（FlatImage）：所有 M0 表一次载入。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FlatImage {
    ops: Vec<u8>,
    sites: Vec<Site>,
    exprs: Vec<ExprRec>,
    expr_consts: Vec<i64>,
    expr_str_ids: Vec<u32>,
    forms: Vec<Form>,
    pieces: Vec<FormPiece>,
    expr_pool: Vec<Vec<ExprIdx>>,
    strings: Vec<Vec<u16>>,
    funcs: Vec<FuncMeta>,
    name_index: HashMap<String, FnId>,
    globals_int: u32,
    globals_str: u32,
    block_blocks: u32,
    for_recs: Vec<ForRec>,
    switch_cases: Vec<SwitchCase>,
    call_exprs: Vec<CallExprRec>,
    call_args: Vec<ExprIdx>,
}

impl FlatImage {
    pub fn string_count_u(&self) -> u32 {
        self.strings.len() as u32
    }
    pub fn stmt_count_u(&self) -> u32 {
        self.ops.len() as u32
    }
    pub fn function_count_u(&self) -> u32 {
        self.funcs.len() as u32
    }
}

impl FlatStmtSource for FlatImage {
    fn stmt_count(&self) -> u32 {
        self.ops.len() as u32
    }
    fn function_count(&self) -> u32 {
        self.funcs.len() as u32
    }
    fn expr_count(&self) -> u32 {
        self.exprs.len() as u32
    }
    fn form_count(&self) -> u32 {
        self.forms.len() as u32
    }
    fn op(&self, pc: StmtIdx) -> u8 {
        self.ops[pc as usize]
    }
    fn site(&self, pc: StmtIdx) -> Site {
        self.sites[pc as usize]
    }
    fn expr(&self, e: ExprIdx) -> ExprRec {
        self.exprs[e as usize]
    }
    fn expr_const(&self, idx: u32) -> i64 {
        self.expr_consts[idx as usize]
    }
    fn expr_const_count(&self) -> u32 {
        self.expr_consts.len() as u32
    }
    fn expr_str(&self, idx: u32) -> u32 {
        self.expr_str_ids[idx as usize]
    }
    fn form(&self, f: FormIdx) -> Form {
        self.forms[f as usize]
    }
    fn form_piece(&self, idx: u32) -> FormPiece {
        self.pieces[idx as usize]
    }
    fn expr_pool(&self, f: FormIdx) -> &[ExprIdx] {
        &self.expr_pool[f as usize]
    }
    fn form_piece_count(&self, f: FormIdx) -> u32 {
        self.forms[f as usize].piece_len
    }
    fn string(&self, id: u32) -> &[u16] {
        &self.strings[id as usize]
    }
    fn string_count(&self) -> u32 {
        self.strings.len() as u32
    }
    fn resolve_function(&self, name: &str) -> Option<FnId> {
        self.name_index.get(name).copied()
    }
    fn func(&self, id: FnId) -> &FuncMeta {
        &self.funcs[id as usize]
    }
    fn global_counts(&self) -> (u32, u32) {
        (self.globals_int, self.globals_str)
    }
    fn mapped_bytes(&self) -> u64 {
        self.ops.len() as u64 + self.sites.len() as u64 * 16 + self.exprs.len() as u64 * 12
            + self.call_exprs.len() as u64 * 12
            + self.call_args.len() as u64 * 4
    }
    fn strings_bytes(&self) -> u64 {
        self.strings
            .iter()
            .map(|s| eratw_vm_types::align8(12 + s.len() * 2) as u64)
            .sum()
    }
    fn block_window_bytes(&self) -> u64 {
        0
    }
    fn block_blocks(&self) -> u32 {
        self.block_blocks
    }
    fn for_rec_count(&self) -> u32 {
        self.for_recs.len() as u32
    }
    fn for_rec(&self, idx: u32) -> ForRec {
        self.for_recs[idx as usize]
    }
    fn switch_case_count(&self) -> u32 {
        self.switch_cases.len() as u32
    }
    fn switch_case(&self, idx: u32) -> SwitchCase {
        self.switch_cases[idx as usize]
    }
    fn call_expr_count(&self) -> u32 {
        self.call_exprs.len() as u32
    }
    fn call_expr(&self, idx: u32) -> CallExprRec {
        self.call_exprs[idx as usize]
    }
    fn call_arg_count(&self) -> u32 {
        self.call_args.len() as u32
    }
    fn call_arg(&self, idx: u32) -> ExprIdx {
        self.call_args[idx as usize]
    }
}

/// 二进制镜像编解码用魔数 / 版本。
pub const IMAGE_MAGIC: &[u8; 4] = b"ERIM";
pub const IMAGE_VERSION: u16 = 1;
const HEADER_BYTES: usize = 56;
const SITE_REC_BYTES: usize = 16;
const EXPR_REC_BYTES: usize = 12;
const FUNC_REC_BYTES: usize = 40;
const EXT_MAGIC: &[u8; 4] = b"EXM3";
const EXT_FOR_BYTES: usize = 28;
const EXT_CASE_BYTES: usize = 32;
const EXT_CALL_BYTES: usize = 12;

fn err(msg: &str) -> String {
    format!("bad artifact: {msg}")
}

/// 平铺镜像构建器（供测试 / FFI 装载侧 / 适配器使用）。
#[derive(Clone, Debug, Default)]
pub struct ProgramBuilder {
    ops: Vec<u8>,
    sites: Vec<Site>,
    exprs: Vec<ExprRec>,
    expr_consts: Vec<i64>,
    expr_str_ids: Vec<u32>,
    forms: Vec<Form>,
    pieces: Vec<FormPiece>,
    expr_pool: Vec<Vec<ExprIdx>>,
    strings: Vec<Vec<u16>>,
    funcs: Vec<FuncMeta>,
    globals_int: u32,
    globals_str: u32,
    block_blocks: u32,
    for_recs: Vec<ForRec>,
    switch_cases: Vec<SwitchCase>,
    call_exprs: Vec<CallExprRec>,
    call_args: Vec<ExprIdx>,
}

impl ProgramBuilder {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn globals(&mut self, ints: u32, strs: u32) {
        self.globals_int = ints;
        self.globals_str = strs;
    }

    pub fn set_block_blocks(&mut self, n: u32) {
        self.block_blocks = n;
    }

    pub fn stmt_count(&self) -> u32 {
        self.ops.len() as u32
    }

    pub fn push_string(&mut self, s: &str) -> u32 {
        self.strings.push(s.encode_utf16().collect());
        (self.strings.len() - 1) as u32
    }

    pub fn push_string_units(&mut self, u: &[u16]) -> u32 {
        self.strings.push(u.to_vec());
        (self.strings.len() - 1) as u32
    }

    pub fn add_expr(&mut self, kind: u8, a: u32, b: u32) -> ExprIdx {
        self.exprs.push(ExprRec { kind, a, b });
        (self.exprs.len() - 1) as u32
    }

    pub fn int_const(&mut self, v: i64) -> ExprIdx {
        self.expr_consts.push(v);
        let idx = (self.expr_consts.len() - 1) as u32;
        self.add_expr(EXPR_INT, idx, 0)
    }

    pub fn str_const(&mut self, s: &str) -> ExprIdx {
        let sid = self.push_string(s);
        self.expr_str_ids.push(sid);
        let idx = (self.expr_str_ids.len() - 1) as u32;
        self.add_expr(EXPR_STR, idx, 0)
    }

    pub fn var_expr(&mut self, var: VarRef) -> ExprIdx {
        let kind = match var {
            VarRef::LocalInt(_) => EXPR_LOCAL_INT,
            VarRef::LocalStr(_) => EXPR_LOCAL_STR,
            VarRef::ArgInt(_) => EXPR_ARG_INT,
            VarRef::ArgStr(_) => EXPR_ARG_STR,
            VarRef::GlobalInt(_) => EXPR_GLOBAL_INT,
            VarRef::GlobalStr(_) => EXPR_GLOBAL_STR,
            VarRef::SystemCount => EXPR_SYSTEM_COUNT,
        };
        self.add_expr(kind, var.index(), 0)
    }

    /// M3a：f64 常量（拆成两个 i64 常量槽，避免改动 ExprRec/镜像头形状）。
    pub fn float_const(&mut self, v: f64) -> ExprIdx {
        let bits = v.to_bits();
        self.expr_consts.push((bits & 0xFFFF_FFFF) as i64);
        let lo = (self.expr_consts.len() - 1) as u32;
        self.expr_consts.push((bits >> 32) as i64);
        self.add_expr(EXPR_FLOAT, lo, 0)
    }

    /// M3a：三目 `cond ? t : f`（t/f 下标存进两个常量槽）。
    pub fn ternary(&mut self, cond: ExprIdx, t: ExprIdx, f: ExprIdx) -> ExprIdx {
        self.expr_consts.push(t as i64);
        let idx = (self.expr_consts.len() - 1) as u32;
        self.expr_consts.push(f as i64);
        self.add_expr(EXPR_TERNARY, cond, idx)
    }

    /// M3d：函数调用表达式（`EXPR_FUNC_CALL`）。名字按 UTF-16 入串池；
    /// `args` 里的 `NO_EXPR` 表示省略的实参槽位。解析规则由 exec 决定：
    /// 镜像内同名用户函数优先，其次纯内建表（`eratw-vm-builtins`），未命中给
    /// Kotlin 同款 `未定义的函数` CodeEE。
    pub fn add_func_call(&mut self, name: &str, args: &[ExprIdx]) -> ExprIdx {
        let name_sid = self.push_string(name);
        let arg_start = self.call_args.len() as u32;
        self.call_args.extend_from_slice(args);
        self.call_exprs.push(CallExprRec {
            name: name_sid,
            arg_start,
            arg_len: args.len() as u32,
        });
        let call_idx = (self.call_exprs.len() - 1) as u32;
        self.add_expr(EXPR_FUNC_CALL, call_idx, 0)
    }

    pub fn add_for_rec(&mut self, var: Option<VarRef>, start: ExprIdx, end: ExprIdx, step: ExprIdx) -> u32 {
        self.for_recs.push(ForRec {
            var,
            start,
            end,
            step,
            body: 0,
            next_pc: 0,
        });
        (self.for_recs.len() - 1) as u32
    }

    pub fn set_for_bounds(&mut self, rec: u32, body: StmtIdx, next_pc: StmtIdx) -> Result<(), String> {
        let Some(r) = self.for_recs.get_mut(rec as usize) else {
            return Err(err("for rec out of range"));
        };
        r.body = body;
        r.next_pc = next_pc;
        Ok(())
    }

    pub fn add_switch_case(&mut self, kind: u8, a: i64, b: i64, target: StmtIdx) -> u32 {
        self.switch_cases.push(SwitchCase { kind, a, b, target });
        (self.switch_cases.len() - 1) as u32
    }

    /// 回填前向跳转/分支站点（测试与控制流构建器用）。
    pub fn patch_site(&mut self, pc: StmtIdx, site: Site) -> Result<(), String> {
        let Some(slot) = self.sites.get_mut(pc as usize) else {
            return Err(err("patch pc out of range"));
        };
        *slot = site;
        Ok(())
    }

    pub fn binary(&mut self, kind: u8, a: ExprIdx, b: ExprIdx) -> ExprIdx {
        self.add_expr(kind, a, b)
    }

    pub fn unary(&mut self, kind: u8, a: ExprIdx) -> ExprIdx {
        self.add_expr(kind, a, 0)
    }

    /// 字面文本模板（单片段）。
    pub fn literal_form(&mut self, text: &str) -> FormIdx {
        let sid = self.push_string(text);
        let piece = self.pieces.len() as u32;
        let len = self.strings[sid as usize].len() as u32;
        self.pieces.push(FormPiece {
            unit_start: 0,
            unit_len: len,
        });
        self.forms.push(Form {
            template_str: sid,
            piece_start: piece,
            piece_len: 1,
        });
        self.expr_pool.push(Vec::new());
        (self.forms.len() - 1) as u32
    }

    /// 带占位符的模板：`template` 里用 `{...}` 包住占位；调用方按占位顺序依次给表达式。
    /// 占位文本本身（花括号内）被忽略，切片与占位一一对应。
    pub fn template_form(&mut self, template: &str, placeholder_exprs: &[ExprIdx]) -> FormIdx {
        let template_units: Vec<u16> = template.encode_utf16().collect();
        let sid = self.push_string_units(&template_units);
        let piece_start = self.pieces.len() as u32;
        let mut pieces = Vec::new();
        let mut i = 0usize;
        let mut seg_start = 0usize;
        while i < template_units.len() {
            if template_units[i] == b'{' as u16 {
                if i > seg_start {
                    pieces.push(FormPiece {
                        unit_start: seg_start as u32,
                        unit_len: (i - seg_start) as u32,
                    });
                }
                // 跳过占位文本到 '}'
                let mut j = i + 1;
                while j < template_units.len() && template_units[j] != b'}' as u16 {
                    j += 1;
                }
                pieces.push(FormPiece {
                    unit_start: u32::MAX,
                    unit_len: 0,
                });
                i = if j < template_units.len() { j + 1 } else { j };
                seg_start = i;
            } else {
                i += 1;
            }
        }
        if seg_start < template_units.len() {
            pieces.push(FormPiece {
                unit_start: seg_start as u32,
                unit_len: (template_units.len() - seg_start) as u32,
            });
        }
        self.pieces.extend_from_slice(&pieces);
        let form = Form {
            template_str: sid,
            piece_start,
            piece_len: pieces.len() as u32,
        };
        self.forms.push(form);
        self.expr_pool.push(placeholder_exprs.to_vec());
        (self.forms.len() - 1) as u32
    }

    pub fn add_func(&mut self, meta: FuncMeta) -> FnId {
        self.funcs.push(meta);
        (self.funcs.len() - 1) as u32
    }

    pub fn add_stmt(&mut self, op: u8, site: Site) -> StmtIdx {
        self.ops.push(op);
        self.sites.push(site);
        (self.ops.len() - 1) as u32
    }

    pub fn finish(self) -> Result<FlatImage, String> {
        if self.ops.len() != self.sites.len() {
            return Err(err("ops/sites length mismatch"));
        }
        if self.ops.len() > u32::MAX as usize {
            return Err(err("too many statements"));
        }
        let mut name_index = HashMap::with_capacity(self.funcs.len());
        for (i, f) in self.funcs.iter().enumerate() {
            if name_index.insert(f.name.clone(), i as FnId).is_some() {
                return Err(err("duplicate function name"));
            }
            validate_func(f, self.ops.len() as u32)?;
        }
        for (i, site) in self.sites.iter().enumerate() {
            validate_site(
                site,
                &self.exprs,
                &self.forms,
                self.funcs.len() as u32,
                i,
                &self.for_recs,
                &self.switch_cases,
            )?;
        }
        validate_m3a(
            &self.for_recs,
            &self.switch_cases,
            self.exprs.len(),
            self.strings.len(),
            self.ops.len(),
        )?;
        validate_m3b(&self.sites, self.exprs.len(), self.forms.len(), self.ops.len())?;
        validate_forms(&self.forms, &self.pieces, &self.expr_pool, &self.exprs, &self.strings)?;
        validate_calls(&self.call_exprs, &self.call_args, self.exprs.len(), self.strings.len())?;
        for (i, f) in self.forms.iter().enumerate() {
            let start = f.piece_start as usize;
            let len = f.piece_len as usize;
            let ph = self
                .pieces
                .get(start..start + len)
                .map_or(0, |ps| ps.iter().filter(|p| p.unit_start == u32::MAX).count());
            let pool = self.expr_pool.get(i).map(|p| p.as_slice()).unwrap_or(&[]);
            if ph != pool.len() {
                return Err(err("form placeholder/pool mismatch"));
            }
            for e in pool {
                if *e as usize >= self.exprs.len() {
                    return Err(err("pool expr out of range"));
                }
            }
        }
        Ok(FlatImage {
            ops: self.ops,
            sites: self.sites,
            exprs: self.exprs,
            expr_consts: self.expr_consts,
            expr_str_ids: self.expr_str_ids,
            forms: self.forms,
            pieces: self.pieces,
            expr_pool: self.expr_pool,
            strings: self.strings,
            funcs: self.funcs,
            name_index,
            globals_int: self.globals_int,
            globals_str: self.globals_str,
            block_blocks: self.block_blocks,
            for_recs: self.for_recs,
            switch_cases: self.switch_cases,
            call_exprs: self.call_exprs,
            call_args: self.call_args,
        })
    }

    /// 编码为版本化二进制镜像（FFI LoadArtifact 读的就是它）。
    pub fn encode(&self) -> Result<Vec<u8>, String> {
        let mut out = Vec::new();
        out.extend_from_slice(IMAGE_MAGIC);
        out.extend_from_slice(&IMAGE_VERSION.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes()); // flags
        out.extend_from_slice(&(self.ops.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.exprs.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.expr_consts.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.expr_str_ids.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.forms.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.pieces.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.strings.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.funcs.len() as u32).to_le_bytes());
        out.extend_from_slice(&self.globals_int.to_le_bytes());
        out.extend_from_slice(&self.globals_str.to_le_bytes());
        out.extend_from_slice(&self.block_blocks.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes()); // reserved
        debug_assert_eq!(out.len(), HEADER_BYTES);

        out.extend_from_slice(&self.ops);
        for s in &self.sites {
            out.extend_from_slice(&site_to_rec(s));
        }
        for e in &self.exprs {
            out.push(e.kind);
            out.extend_from_slice(&[0u8; 3]);
            out.extend_from_slice(&e.a.to_le_bytes());
            out.extend_from_slice(&e.b.to_le_bytes());
        }
        for c in &self.expr_consts {
            out.extend_from_slice(&c.to_le_bytes());
        }
        for s in &self.expr_str_ids {
            out.extend_from_slice(&s.to_le_bytes());
        }
        for f in &self.forms {
            out.extend_from_slice(&f.template_str.to_le_bytes());
            out.extend_from_slice(&f.piece_start.to_le_bytes());
            out.extend_from_slice(&f.piece_len.to_le_bytes());
        }
        for p in &self.pieces {
            out.extend_from_slice(&p.unit_start.to_le_bytes());
            out.extend_from_slice(&p.unit_len.to_le_bytes());
        }
        for s in &self.strings {
            out.extend_from_slice(&(s.len() as u32).to_le_bytes());
            for u in s {
                out.extend_from_slice(&u.to_le_bytes());
            }
        }
        // 每个 form 的占位表达式池（按 form 顺序）。
        for i in 0..self.forms.len() {
            let pool = &self.expr_pool[i];
            out.extend_from_slice(&(pool.len() as u32).to_le_bytes());
            for e in pool {
                out.extend_from_slice(&e.to_le_bytes());
            }
        }
        // 函数段：每函数 = 40 字节头 + 名称（len + utf16 units） + int 默认值 + str 默认值。
        for f in &self.funcs {
            let h: [u32; 10] = [
                0,
                f.entry,
                f.end,
                ((f.local_int & 0xFFFF) << 16) | (f.local_str & 0xFFFF),
                ((f.arg_int & 0xFFFF) << 16) | (f.arg_str & 0xFFFF),
                ((f.int_required & 0xFFFF) << 16) | (f.str_required & 0xFFFF),
                0,
                0,
                0,
                0,
            ];
            for v in h {
                out.extend_from_slice(&v.to_le_bytes());
            }
            let name_units: Vec<u16> = f.name.encode_utf16().collect();
            out.extend_from_slice(&(name_units.len() as u32).to_le_bytes());
            for u in name_units {
                out.extend_from_slice(&u.to_le_bytes());
            }
            out.extend_from_slice(&(f.int_defaults.len() as u32).to_le_bytes());
            for d in &f.int_defaults {
                out.extend_from_slice(&d.to_le_bytes());
            }
            out.extend_from_slice(&(f.str_defaults.len() as u32).to_le_bytes());
            for d in &f.str_defaults {
                out.extend_from_slice(&d.to_le_bytes());
            }
        }
        // M3a 扩展段：仅在存在 FOR/SWITCH 记录时追加；旧镜像（无扩展）字节形状保持原样。
        // M3d：有函数调用表达式时同样追加扩展段（FOR/SWITCH 计数写 0，尾部追加调用表）。
        if !self.for_recs.is_empty()
            || !self.switch_cases.is_empty()
            || !self.call_exprs.is_empty()
        {
            out.extend_from_slice(EXT_MAGIC);
            out.extend_from_slice(&1u32.to_le_bytes());
            out.extend_from_slice(&(self.for_recs.len() as u32).to_le_bytes());
            for r in &self.for_recs {
                let (vk, vi) = match r.var {
                    Some(v) => (v.kind(), v.index()),
                    None => (u8::MAX, 0),
                };
                out.push(vk);
                out.extend_from_slice(&[0u8; 3]);
                out.extend_from_slice(&vi.to_le_bytes());
                out.extend_from_slice(&r.start.to_le_bytes());
                out.extend_from_slice(&r.end.to_le_bytes());
                out.extend_from_slice(&r.step.to_le_bytes());
                out.extend_from_slice(&r.body.to_le_bytes());
                out.extend_from_slice(&r.next_pc.to_le_bytes());
            }
            out.extend_from_slice(&(self.switch_cases.len() as u32).to_le_bytes());
            for c in &self.switch_cases {
                out.push(c.kind);
                out.extend_from_slice(&[0u8; 3]);
                out.extend_from_slice(&c.a.to_le_bytes());
                out.extend_from_slice(&c.b.to_le_bytes());
                out.extend_from_slice(&c.target.to_le_bytes());
                out.extend_from_slice(&0u32.to_le_bytes());
            }
            // M3d 调用表：每条 12 字节（name/arg_start/arg_len）+ 实参槽位 u32 列表。
            out.extend_from_slice(&(self.call_exprs.len() as u32).to_le_bytes());
            for c in &self.call_exprs {
                out.extend_from_slice(&c.name.to_le_bytes());
                out.extend_from_slice(&c.arg_start.to_le_bytes());
                out.extend_from_slice(&c.arg_len.to_le_bytes());
            }
            out.extend_from_slice(&(self.call_args.len() as u32).to_le_bytes());
            for a in &self.call_args {
                out.extend_from_slice(&a.to_le_bytes());
            }
        }
        Ok(out)
    }

    pub fn decode(bytes: &[u8]) -> Result<FlatImage, String> {
        if bytes.len() < HEADER_BYTES {
            return Err(err("truncated header"));
        }
        if &bytes[0..4] != IMAGE_MAGIC {
            return Err(err("bad magic"));
        }
        let version = u16::from_le_bytes([bytes[4], bytes[5]]);
        if version != IMAGE_VERSION {
            return Err(err("unsupported version"));
        }
        let flags = u16::from_le_bytes([bytes[6], bytes[7]]);
        if flags != 0 {
            return Err(err("bad flags"));
        }
        let rd32 = |off: usize| -> u32 {
            u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]])
        };
        let stmt_count = rd32(8) as usize;
        let expr_count = rd32(12) as usize;
        let const_count = rd32(16) as usize;
        let str_id_count = rd32(20) as usize;
        let form_count = rd32(24) as usize;
        let piece_count = rd32(28) as usize;
        let string_count = rd32(32) as usize;
        let func_count = rd32(36) as usize;
        let globals_int = rd32(40);
        let globals_str = rd32(44);
        let block_blocks = rd32(48);
        let reserved = rd32(52);
        if reserved != 0 {
            return Err(err("bad reserved field"));
        }
        let mut off = HEADER_BYTES;
        let need = |off: usize, n: usize| -> Result<(), String> {
            if off.checked_add(n).map_or(true, |e| e > bytes.len()) {
                Err(err("truncated section"))
            } else {
                Ok(())
            }
        };
        need(off, stmt_count)?;
        let mut ops = Vec::with_capacity(stmt_count);
        ops.extend_from_slice(&bytes[off..off + stmt_count]);
        off += stmt_count;

        need(off, stmt_count.checked_mul(SITE_REC_BYTES).ok_or_else(|| err("size overflow"))?)?;
        let mut sites = Vec::with_capacity(stmt_count);
        for i in 0..stmt_count {
            let b = &bytes[off + i * SITE_REC_BYTES..off + (i + 1) * SITE_REC_BYTES];
            sites.push(site_from_rec(b).ok_or_else(|| err("bad site record"))?);
        }
        off += stmt_count * SITE_REC_BYTES;

        need(off, expr_count.checked_mul(EXPR_REC_BYTES).ok_or_else(|| err("size overflow"))?)?;
        let mut exprs = Vec::with_capacity(expr_count);
        for i in 0..expr_count {
            let b = &bytes[off + i * EXPR_REC_BYTES..off + (i + 1) * EXPR_REC_BYTES];
            let kind = b[0];
            if kind >= EXPR_KIND_COUNT {
                return Err(err("bad expr kind"));
            }
            let a = u32::from_le_bytes([b[4], b[5], b[6], b[7]]);
            let bb = u32::from_le_bytes([b[8], b[9], b[10], b[11]]);
            exprs.push(ExprRec { kind, a, b: bb });
        }
        off += expr_count * EXPR_REC_BYTES;

        need(off, const_count.checked_mul(8).ok_or_else(|| err("size overflow"))?)?;
        let mut expr_consts = Vec::with_capacity(const_count);
        for i in 0..const_count {
            let b = &bytes[off + i * 8..off + (i + 1) * 8];
            expr_consts.push(i64::from_le_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]]));
        }
        off += const_count * 8;

        need(off, str_id_count.checked_mul(4).ok_or_else(|| err("size overflow"))?)?;
        let mut expr_str_ids = Vec::with_capacity(str_id_count);
        for i in 0..str_id_count {
            let b = &bytes[off + i * 4..off + (i + 1) * 4];
            expr_str_ids.push(u32::from_le_bytes([b[0], b[1], b[2], b[3]]));
        }
        off += str_id_count * 4;

        need(off, form_count.checked_mul(12).ok_or_else(|| err("size overflow"))?)?;
        let mut forms = Vec::with_capacity(form_count);
        for i in 0..form_count {
            let b = &bytes[off + i * 12..off + (i + 1) * 12];
            forms.push(Form {
                template_str: u32::from_le_bytes([b[0], b[1], b[2], b[3]]),
                piece_start: u32::from_le_bytes([b[4], b[5], b[6], b[7]]),
                piece_len: u32::from_le_bytes([b[8], b[9], b[10], b[11]]),
            });
        }
        off += form_count * 12;

        need(off, piece_count.checked_mul(8).ok_or_else(|| err("size overflow"))?)?;
        let mut pieces = Vec::with_capacity(piece_count);
        for i in 0..piece_count {
            let b = &bytes[off + i * 8..off + (i + 1) * 8];
            pieces.push(FormPiece {
                unit_start: u32::from_le_bytes([b[0], b[1], b[2], b[3]]),
                unit_len: u32::from_le_bytes([b[4], b[5], b[6], b[7]]),
            });
        }
        off += piece_count * 8;

        let mut strings = Vec::with_capacity(string_count);
        for _ in 0..string_count {
            need(off, 4)?;
            let len = u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]]) as usize;
            off += 4;
            need(off, len.checked_mul(2).ok_or_else(|| err("size overflow"))?)?;
            let mut u = Vec::with_capacity(len);
            for j in 0..len {
                let b = &bytes[off + j * 2..off + j * 2 + 2];
                u.push(u16::from_le_bytes([b[0], b[1]]));
            }
            off += len * 2;
            strings.push(u);
        }

        // 每个 form 的占位表达式池。
        let mut expr_pool: Vec<Vec<ExprIdx>> = Vec::with_capacity(form_count);
        for _ in 0..form_count {
            need(off, 4)?;
            let plen = u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]]) as usize;
            off += 4;
            need(off, plen.checked_mul(4).ok_or_else(|| err("size overflow"))?)?;
            let mut pool = Vec::with_capacity(plen);
            for j in 0..plen {
                let b = &bytes[off + j * 4..off + j * 4 + 4];
                pool.push(u32::from_le_bytes([b[0], b[1], b[2], b[3]]));
            }
            off += plen * 4;
            expr_pool.push(pool);
        }

        // 函数段：每函数 = 40 字节头 + 名称（len + utf16 units） + int 默认值 + str 默认值。
        let mut funcs = Vec::with_capacity(func_count);
        for _ in 0..func_count {
            need(off, FUNC_REC_BYTES)?;
            let b = &bytes[off..off + FUNC_REC_BYTES];
            let mut h = [0u32; 10];
            for (j, slot) in h.iter_mut().enumerate() {
                let o = j * 4;
                *slot = u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]]);
            }
            off += FUNC_REC_BYTES;
            need(off, 4)?;
            let nlen = u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]]) as usize;
            off += 4;
            need(off, nlen.checked_mul(2).ok_or_else(|| err("size overflow"))?)?;
            let mut nu = Vec::with_capacity(nlen);
            for j in 0..nlen {
                let b2 = &bytes[off + j * 2..off + j * 2 + 2];
                nu.push(u16::from_le_bytes([b2[0], b2[1]]));
            }
            off += nlen * 2;
            let name = String::from_utf16_lossy(&nu);
            need(off, 4)?;
            let ilen = u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]]) as usize;
            off += 4;
            need(off, ilen.checked_mul(8).ok_or_else(|| err("size overflow"))?)?;
            let mut int_defaults = Vec::with_capacity(ilen);
            for j in 0..ilen {
                let b2 = &bytes[off + j * 8..off + j * 8 + 8];
                int_defaults.push(i64::from_le_bytes([b2[0], b2[1], b2[2], b2[3], b2[4], b2[5], b2[6], b2[7]]));
            }
            off += ilen * 8;
            need(off, 4)?;
            let slen = u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]]) as usize;
            off += 4;
            need(off, slen.checked_mul(4).ok_or_else(|| err("size overflow"))?)?;
            let mut str_defaults = Vec::with_capacity(slen);
            for j in 0..slen {
                let b2 = &bytes[off + j * 4..off + j * 4 + 4];
                str_defaults.push(u32::from_le_bytes([b2[0], b2[1], b2[2], b2[3]]));
            }
            off += slen * 4;
            let f = FuncMeta {
                name,
                entry: h[1],
                end: h[2],
                local_int: h[3] >> 16,
                local_str: h[3] & 0xFFFF,
                arg_int: h[4] >> 16,
                arg_str: h[4] & 0xFFFF,
                int_required: h[5] >> 16,
                str_required: h[5] & 0xFFFF,
                int_defaults,
                str_defaults,
            };
            validate_func(&f, stmt_count as u32)?;
            funcs.push(f);
        }
        let mut for_recs = Vec::new();
        let mut switch_cases = Vec::new();
        let mut call_exprs: Vec<CallExprRec> = Vec::new();
        let mut call_args: Vec<ExprIdx> = Vec::new();
        if off < bytes.len() {
            need(off, 8)?;
            if &bytes[off..off + 4] != EXT_MAGIC {
                return Err(err("bad extension magic"));
            }
            off += 4;
            let ev = rd32(off);
            off += 4;
            if ev != 1 {
                return Err(err("unsupported extension version"));
            }
            need(off, 4)?;
            let for_count = rd32(off) as usize;
            off += 4;
            need(off, for_count.checked_mul(EXT_FOR_BYTES).ok_or_else(|| err("size overflow"))?)?;
            for _ in 0..for_count {
                let b = &bytes[off..off + EXT_FOR_BYTES];
                off += EXT_FOR_BYTES;
                let vk = b[0];
                let vi = u32::from_le_bytes([b[4], b[5], b[6], b[7]]);
                let var = if vk == u8::MAX {
                    None
                } else {
                    Some(VarRef::from_parts(vk, vi).ok_or_else(|| err("bad for var kind"))?)
                };
                let g32 = |o: usize| u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]]);
                for_recs.push(ForRec {
                    var,
                    start: g32(8),
                    end: g32(12),
                    step: g32(16),
                    body: g32(20),
                    next_pc: g32(24),
                });
            }
            need(off, 4)?;
            let case_count = rd32(off) as usize;
            off += 4;
            need(off, case_count.checked_mul(EXT_CASE_BYTES).ok_or_else(|| err("size overflow"))?)?;
            for _ in 0..case_count {
                let b = &bytes[off..off + EXT_CASE_BYTES];
                off += EXT_CASE_BYTES;
                switch_cases.push(SwitchCase {
                    kind: b[0],
                    a: i64::from_le_bytes([b[4], b[5], b[6], b[7], b[8], b[9], b[10], b[11]]),
                    b: i64::from_le_bytes([b[12], b[13], b[14], b[15], b[16], b[17], b[18], b[19]]),
                    target: u32::from_le_bytes([b[20], b[21], b[22], b[23]]),
                });
            }
            // M3d 调用表：旧 M3a 镜像（无调用表）在 `off == bytes.len()` 时保持可解码。
            if off < bytes.len() {
                need(off, 4)?;
                let call_count = rd32(off) as usize;
                off += 4;
                need(off, call_count.checked_mul(EXT_CALL_BYTES).ok_or_else(|| err("size overflow"))?)?;
                call_exprs.reserve(call_count);
                for _ in 0..call_count {
                    let b = &bytes[off..off + EXT_CALL_BYTES];
                    off += EXT_CALL_BYTES;
                    call_exprs.push(CallExprRec {
                        name: u32::from_le_bytes([b[0], b[1], b[2], b[3]]),
                        arg_start: u32::from_le_bytes([b[4], b[5], b[6], b[7]]),
                        arg_len: u32::from_le_bytes([b[8], b[9], b[10], b[11]]),
                    });
                }
                need(off, 4)?;
                let call_arg_total = rd32(off) as usize;
                off += 4;
                need(off, call_arg_total.checked_mul(4).ok_or_else(|| err("size overflow"))?)?;
                call_args.reserve(call_arg_total);
                for _ in 0..call_arg_total {
                    call_args.push(rd32(off));
                    off += 4;
                }
            }
        }
        if off != bytes.len() {
            return Err(err("trailing bytes"));
        }
        let b = ProgramBuilder {
            ops,
            sites,
            exprs,
            expr_consts,
            expr_str_ids,
            forms,
            pieces,
            expr_pool,
            strings,
            funcs,
            globals_int,
            globals_str,
            block_blocks,
            for_recs,
            switch_cases,
            call_exprs,
            call_args,
        };
        b.finish()
    }
}

fn validate_func(f: &FuncMeta, stmt_count: u32) -> Result<(), String> {
    if f.entry > stmt_count || f.end > stmt_count || f.entry > f.end {
        return Err(err("function range out of bounds"));
    }
    if f.int_required > f.arg_int || f.str_required > f.arg_str {
        return Err(err("required args exceed arg count"));
    }
    if f.int_defaults.len() as u32 != f.arg_int - f.int_required
        || f.str_defaults.len() as u32 != f.arg_str - f.str_required
    {
        return Err(err("defaults length mismatch"));
    }
    Ok(())
}

/// M3d：调用表校验（名字串下标、实参区间、实参表达式下标；`NO_EXPR` 是省略槽位）。
fn validate_calls(
    calls: &[CallExprRec],
    args: &[ExprIdx],
    expr_count: usize,
    string_count: usize,
) -> Result<(), String> {
    for c in calls {
        if c.name as usize >= string_count {
            return Err(err("call name string out of range"));
        }
        let start = c.arg_start as usize;
        let len = c.arg_len as usize;
        let end = start
            .checked_add(len)
            .ok_or_else(|| err("call arg range overflow"))?;
        if end > args.len() {
            return Err(err("call arg range out of range"));
        }
        for e in &args[start..end] {
            if *e != NO_EXPR && *e as usize >= expr_count {
                return Err(err("call arg expr out of range"));
            }
        }
    }
    Ok(())
}

fn validate_site(
    site: &Site,
    exprs: &[ExprRec],
    forms: &[Form],
    func_count: u32,
    _pc: usize,
    for_recs: &[ForRec],
    switch_cases: &[SwitchCase],
) -> Result<(), String> {
    let expr_ok = |e: ExprIdx| -> bool { (e as usize) < exprs.len() || e == NO_EXPR };
    let form_ok = |f: FormIdx| -> bool { (f as usize) < forms.len() };
    match *site {
        Site::None => Ok(()),
        Site::Assign { expr, .. } => {
            if expr_ok(expr) {
                Ok(())
            } else {
                Err(err("assign expr out of range"))
            }
        }
        Site::Compound { expr, .. } => {
            if expr_ok(expr) {
                Ok(())
            } else {
                Err(err("compound expr out of range"))
            }
        }
        Site::Jump { .. } => Ok(()),
        Site::JumpIfFalse { expr, .. } => {
            if expr_ok(expr) {
                Ok(())
            } else {
                Err(err("jump expr out of range"))
            }
        }
        Site::Call { callee, .. } => {
            if callee < func_count {
                Ok(())
            } else {
                Err(err("call target out of range"))
            }
        }
        Site::CallForm { form, .. } => {
            if form_ok(form) {
                Ok(())
            } else {
                Err(err("callform form out of range"))
            }
        }
        Site::Return { .. } => Ok(()),
        Site::Print { form, .. } | Site::PrintForm { form, .. } => {
            if form_ok(form) {
                Ok(())
            } else {
                Err(err("print form out of range"))
            }
        }
        Site::PrintValue { expr, .. } => {
            if expr_ok(expr) {
                Ok(())
            } else {
                Err(err("printv expr out of range"))
            }
        }
        Site::Branch { expr, target } | Site::WhileCheck { expr, target } => {
            if !expr_ok(expr) {
                return Err(err("branch expr out of range"));
            }
            let _ = target;
            Ok(())
        }
        Site::WhileEnd { expr, body } => {
            if !expr_ok(expr) {
                return Err(err("wend expr out of range"));
            }
            let _ = body;
            Ok(())
        }
        Site::ForInit { rec } | Site::Next { rec } => {
            if (rec as usize) < for_recs.len() {
                Ok(())
            } else {
                Err(err("for rec out of range"))
            }
        }
        Site::Switch { expr, case_start, case_len, target } => {
            if !expr_ok(expr) {
                return Err(err("switch expr out of range"));
            }
            if case_len > u16::MAX as u32 {
                return Err(err("switch case range too large"));
            }
            let end = (case_start as usize).checked_add(case_len as usize);
            if end.map_or(true, |e| e > switch_cases.len()) {
                return Err(err("switch case range out of range"));
            }
            let _ = target;
            Ok(())
        }
        Site::WaitInput => Ok(()),
        Site::WaitTime { expr } => {
            if expr_ok(expr) {
                Ok(())
            } else {
                Err(err("wait time expr out of range"))
            }
        }
        Site::Break { .. } | Site::Continue { .. } => Ok(()),
        Site::Do | Site::Restart | Site::DataList | Site::EndList | Site::ResetData => Ok(()),
        Site::Loop { expr, .. } => {
            if expr_ok(expr) {
                Ok(())
            } else {
                Err(err("loop expr out of range"))
            }
        }
        Site::Goto { .. } => Ok(()),
        Site::Data { expr } => {
            if expr_ok(expr) {
                Ok(())
            } else {
                Err(err("data expr out of range"))
            }
        }
        Site::DataForm { form } => {
            if form_ok(form) {
                Ok(())
            } else {
                Err(err("dataform form out of range"))
            }
        }
        Site::StrData { dst } => {
            if matches!(dst, VarRef::LocalStr(_) | VarRef::ArgStr(_) | VarRef::GlobalStr(_)) {
                Ok(())
            } else {
                Err(err("strdata dst must be a string variable"))
            }
        }
    }
}

/// M3b 目标界校验（与 `validate_m3a` 同口径）：GOTO 目标、LOOP body、DATA/DATAFORM 句柄均在界内。
fn validate_m3b(sites: &[Site], expr_len: usize, form_len: usize, stmt_len: usize) -> Result<(), String> {
    for site in sites {
        match *site {
            Site::Goto { target } => {
                if target as usize >= stmt_len {
                    return Err(err("goto target out of range"));
                }
            }
            Site::Loop { expr, body } => {
                if expr != NO_EXPR && expr as usize >= expr_len {
                    return Err(err("loop expr out of range"));
                }
                if body as usize >= stmt_len {
                    return Err(err("loop body out of range"));
                }
            }
            Site::Data { expr } => {
                if expr != NO_EXPR && expr as usize >= expr_len {
                    return Err(err("data expr out of range"));
                }
            }
            Site::DataForm { form } => {
                if form as usize >= form_len {
                    return Err(err("dataform form out of range"));
                }
            }
            _ => {}
        }
    }
    Ok(())
}

/// M3a 扩展表校验：表达式/目标 pc/字符串 case 下标均在界内。
fn validate_m3a(
    for_recs: &[ForRec],
    switch_cases: &[SwitchCase],
    expr_len: usize,
    string_len: usize,
    stmt_len: usize,
) -> Result<(), String> {
    let eok = |e: ExprIdx| -> bool { e == NO_EXPR || (e as usize) < expr_len };
    for r in for_recs {
        if !eok(r.start) || !eok(r.end) || !eok(r.step) || r.start == NO_EXPR || r.end == NO_EXPR {
            return Err(err("for expression out of range"));
        }
        if let Some(v) = r.var {
            if !matches!(v, VarRef::LocalInt(_) | VarRef::ArgInt(_) | VarRef::GlobalInt(_)) {
                return Err(err("for var must be int"));
            }
        }
        if r.body as usize >= stmt_len || r.next_pc as usize >= stmt_len {
            return Err(err("for loop target out of range"));
        }
    }
    for c in switch_cases {
        if c.kind > SWITCH_ELSE {
            return Err(err("bad switch case kind"));
        }
        if c.kind == SWITCH_EQ_STR && (c.a < 0 || c.a as usize >= string_len) {
            return Err(err("switch case string out of range"));
        }
        if c.target as usize >= stmt_len {
            return Err(err("switch case target out of range"));
        }
    }
    Ok(())
}

fn validate_forms(
    forms: &[Form],
    pieces: &[FormPiece],
    _expr_pool: &[Vec<ExprIdx>],
    _exprs: &[ExprRec],
    strings: &[Vec<u16>],
) -> Result<(), String> {
    for f in forms {
        let ts = f.template_str as usize;
        let Some(s) = strings.get(ts) else {
            return Err(err("form template string out of range"));
        };
        let start = f.piece_start as usize;
        let len = f.piece_len as usize;
        let Some(ps) = pieces.get(start..start + len) else {
            return Err(err("form pieces out of range"));
        };
        for p in ps {
            if p.unit_start == u32::MAX {
                continue;
            }
            let end = (p.unit_start as usize).checked_add(p.unit_len as usize);
            if end.map_or(true, |e| e > s.len()) {
                return Err(err("form piece out of range"));
            }
        }
    }
    Ok(())
}

fn site_to_rec(site: &Site) -> [u8; SITE_REC_BYTES] {
    let mut r = [0u8; SITE_REC_BYTES];
    r[0] = site.kind();
    match *site {
        Site::None => {}
        Site::Assign { dst, expr } => {
            r[1] = dst.kind();
            r[8..12].copy_from_slice(&dst.index().to_le_bytes());
            r[12..16].copy_from_slice(&expr.to_le_bytes());
        }
        Site::Compound { op, dst, expr } => {
            r[1] = dst.kind();
            r[2] = op;
            r[8..12].copy_from_slice(&dst.index().to_le_bytes());
            r[12..16].copy_from_slice(&expr.to_le_bytes());
        }
        Site::Jump { target } => {
            r[8..12].copy_from_slice(&target.to_le_bytes());
        }
        Site::JumpIfFalse { expr, target } => {
            r[8..12].copy_from_slice(&expr.to_le_bytes());
            r[12..16].copy_from_slice(&target.to_le_bytes());
        }
        Site::Call {
            callee,
            arg_start,
            arg_len,
            dst,
        } => {
            r[8..12].copy_from_slice(&callee.to_le_bytes());
            r[4..8].copy_from_slice(&((arg_start as u32) | ((arg_len as u32) << 16)).to_le_bytes());
            r[12..16].copy_from_slice(&dst.to_le_bytes());
        }
        Site::CallForm {
            form,
            arg_start,
            arg_len,
            dst,
        } => {
            r[8..12].copy_from_slice(&form.to_le_bytes());
            r[4..8].copy_from_slice(&((arg_start as u32) | ((arg_len as u32) << 16)).to_le_bytes());
            r[12..16].copy_from_slice(&dst.to_le_bytes());
        }
        Site::Return { expr } => {
            r[8..12].copy_from_slice(&expr.to_le_bytes());
        }
        Site::Print { form, newline } => {
            r[1] = newline as u8;
            r[8..12].copy_from_slice(&form.to_le_bytes());
        }
        Site::PrintValue { expr, newline } => {
            r[1] = newline as u8;
            r[8..12].copy_from_slice(&expr.to_le_bytes());
        }
        Site::PrintForm { form, newline } => {
            r[1] = newline as u8;
            r[8..12].copy_from_slice(&form.to_le_bytes());
        }
        Site::Branch { expr, target } => {
            r[8..12].copy_from_slice(&expr.to_le_bytes());
            r[12..16].copy_from_slice(&target.to_le_bytes());
        }
        Site::WhileCheck { expr, target } => {
            r[8..12].copy_from_slice(&expr.to_le_bytes());
            r[12..16].copy_from_slice(&target.to_le_bytes());
        }
        Site::WhileEnd { expr, body } => {
            r[8..12].copy_from_slice(&expr.to_le_bytes());
            r[12..16].copy_from_slice(&body.to_le_bytes());
        }
        Site::ForInit { rec } | Site::Next { rec } => {
            r[8..12].copy_from_slice(&rec.to_le_bytes());
        }
        Site::Switch { expr, case_start, case_len, target } => {
            r[4..8].copy_from_slice(&case_start.to_le_bytes());
            r[8..12].copy_from_slice(&expr.to_le_bytes());
            r[12..16].copy_from_slice(&target.to_le_bytes());
            r[1] = 0;
            // case_len 存到 2..4 两字节旁（u32 太大时校验拒绝）。
            if case_len > u16::MAX as u32 {
                r[2] = 0xFF;
                r[3] = 0xFF;
            } else {
                r[2..4].copy_from_slice(&(case_len as u16).to_le_bytes());
            }
        }
        Site::WaitInput => {}
        Site::WaitTime { expr } => {
            r[8..12].copy_from_slice(&expr.to_le_bytes());
        }
        Site::Break { target } | Site::Continue { target } => {
            r[8..12].copy_from_slice(&target.to_le_bytes());
        }
        Site::Do | Site::Restart | Site::DataList | Site::EndList | Site::ResetData => {}
        Site::Loop { expr, body } => {
            r[8..12].copy_from_slice(&expr.to_le_bytes());
            r[12..16].copy_from_slice(&body.to_le_bytes());
        }
        Site::Goto { target } => {
            r[8..12].copy_from_slice(&target.to_le_bytes());
        }
        Site::Data { expr } | Site::DataForm { form: expr } => {
            r[8..12].copy_from_slice(&expr.to_le_bytes());
        }
        Site::StrData { dst } => {
            r[1] = dst.kind();
            r[8..12].copy_from_slice(&dst.index().to_le_bytes());
        }
    }
    r
}

fn site_from_rec(b: &[u8]) -> Option<Site> {
    let kind = b[0];
    let dst_kind = b[1];
    let op = b[2];
    let w4 = u32::from_le_bytes([b[4], b[5], b[6], b[7]]);
    let a = u32::from_le_bytes([b[8], b[9], b[10], b[11]]);
    let c = u32::from_le_bytes([b[12], b[13], b[14], b[15]]);
    let dst_from = || VarRef::from_parts(dst_kind, a);
    Some(match kind {
        SITE_NONE => Site::None,
        SITE_ASSIGN => Site::Assign {
            dst: dst_from()?,
            expr: c,
        },
        SITE_COMPOUND => Site::Compound {
            op,
            dst: dst_from()?,
            expr: c,
        },
        SITE_JUMP => Site::Jump { target: a },
        SITE_JUMP_IF_FALSE => Site::JumpIfFalse { expr: a, target: c },
        SITE_CALL => Site::Call {
            callee: a,
            arg_start: (w4 & 0xFFFF) as u16,
            arg_len: (w4 >> 16) as u16,
            dst: c,
        },
        SITE_CALLFORM => Site::CallForm {
            form: a,
            arg_start: (w4 & 0xFFFF) as u16,
            arg_len: (w4 >> 16) as u16,
            dst: c,
        },
        SITE_RETURN => Site::Return { expr: a },
        SITE_PRINT => Site::Print {
            form: a,
            newline: dst_kind != 0,
        },
        SITE_PRINTV => Site::PrintValue {
            expr: a,
            newline: dst_kind != 0,
        },
        SITE_PRINTFORM => Site::PrintForm {
            form: a,
            newline: dst_kind != 0,
        },
        SITE_BRANCH => Site::Branch { expr: a, target: c },
        SITE_WHILE => Site::WhileCheck { expr: a, target: c },
        SITE_WEND => Site::WhileEnd { expr: a, body: c },
        SITE_FOR => Site::ForInit { rec: a },
        SITE_NEXT => Site::Next { rec: a },
        SITE_SWITCH => Site::Switch {
            expr: a,
            case_start: w4,
            case_len: u16::from_le_bytes([b[2], b[3]]) as u32,
            target: c,
        },
        SITE_WAIT_INPUT => Site::WaitInput,
        SITE_WAIT_TIME => Site::WaitTime { expr: a },
        SITE_BREAK => Site::Break { target: a },
        SITE_CONTINUE => Site::Continue { target: a },
        SITE_DO => Site::Do,
        SITE_LOOP => Site::Loop { expr: a, body: c },
        SITE_RESTART => Site::Restart,
        SITE_GOTO => Site::Goto { target: a },
        SITE_DATA => Site::Data { expr: a },
        SITE_DATAFORM => Site::DataForm { form: a },
        SITE_DATALIST => Site::DataList,
        SITE_ENDLIST => Site::EndList,
        SITE_STRDATA => Site::StrData { dst: dst_from()? },
        SITE_RESETDATA => Site::ResetData,
        _ => return None,
    })
}
