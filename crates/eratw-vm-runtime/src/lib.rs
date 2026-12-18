//! eratw-vm-runtime：真实 erbc.v1 装载面（`eratw-vm-ir::ProgramImage`）到
//! `eratw-vm-exec::KernelExec` 的 `FlatStmtSource` 适配层（M0）。
//!
//! 实现要点（均为「翻译」，不静默近似；未支持面显式 [`AdapterError::Unsupported`]）：
//! - erbc 指令序列 → exec 平铺语句；原 pc → exec 起始下标 = `base[pc]`（跳转目标同映射）。
//! - `LOCAL/LOCALS:i` → `LocalInt/LocalStr(i)`；erbc 匿名槽 `a` → `LocalInt/LocalStr(temp_base + a)`
//!   （`temp_base = max(LOCAL 下标)+1`，帧局部量 = `temp_base + slot_count`）。
//! - `ARG/ARGS:i` → `ArgInt/ArgStr(i)`；调用实参 = 调用点 `call_args` 指示的调用方温度槽表达式。
//! - `RESULT:i` → `GlobalInt(i)`（保留 `result_slots` 槽）；`COUNT:i` → `GlobalInt(count_base + i)`。
//! - 语句 marker（指令 op 29..=197，`a` = 语句池下标）→ 语句池记录降为 exec 语句：
//!   `SET`（赋值/复合赋值）、`PRINT*`（PRINTL/PRINTVL/PRINTFORML）、`RETURN`。
//! - 显式 `RETURN` 对齐 Kotlin `StatementExecutor.execReturnFlat`：先依返回值列表写全局
//!   `RESULT[0..]`，再 `OP_RETURN` 返回 `RESULT[0]`；`_RET a=NONE` 返回 0。
//! - 装载入口 [`AdaptedImage::open`] 只经 `ProgramImage::open` 读一次盘；原始字节、
//!   解码模型、调用点元数据与逐函数形参名都取自 `ProgramImage` 的 `raw_bytes()` /
//!   `decoded()` / `call_args()` / `functions()` 访问器，不再重读 `program.erbc`。
//!   [`AdaptedImage::from_image`] 可直接适配已装载映像，[`AdaptedImage::from_image_and_bytes`]
//!   仅保留为兼容入口（先核对调用方字节与 `raw_bytes()` 一致）。

#![forbid(unsafe_code)]

use std::collections::HashMap;
use std::fmt;
use std::path::{Path, PathBuf};

use eratw_vm_exec::{
    ConsoleDelta, ExprIdx, FlatImage, FlatStmtSource, FnId, Form, FormIdx, FormPiece, FuncMeta,
    KernelExec, PrintKind, ProgramBuilder, Site, StmtIdx, VarRef, NO_DST, NO_EXPR, EXPR_ADD,
    EXPR_AND, EXPR_DIV, EXPR_EQ, EXPR_GE, EXPR_GT, EXPR_LE, EXPR_LT, EXPR_MOD, EXPR_MUL, EXPR_NE,
    EXPR_NEG, EXPR_NOT, EXPR_OR, EXPR_SUB, OP_ASSIGN, OP_CALL, OP_JUMP, OP_JUMP_IF_FALSE,
    OP_NOP, OP_PRINT, OP_PRINTV, OP_RETURN,
};
use eratw_vm_ir::program::{self, ArgBody, ExprNode, FormConv, FormPart, Program, StmtBody};
use eratw_vm_ir::{BootMeta, LoadError, LoadOptions, ProgramImage};

/// 静态变量下标上限（防构造巨型时钟/全局表；超限显式报错）。
const MAX_STATIC_INDEX: u32 = 65_535;

/// 适配失败。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AdapterError {
    /// 读取 erbc 文件失败。
    Io(String),
    /// `ProgramImage::open` 失败（meta / stmt.idx / 容器）。
    Load(String),
    /// `program::decode` 或 `Program::validate` 失败。
    Decode(String),
    /// `Program` 与 `ProgramImage` 对不上（同字节路径的防御性交叉校验）。
    ImageMismatch(String),
    /// erbc 合法但 M0 适配面不支持（显式，不近似）。
    Unsupported { pc: u32, what: String },
    /// erbc 不合法 / 自相矛盾（跳转出界、元数据缺失等）。
    Invalid { pc: u32, what: String },
    /// `ProgramBuilder::finish` 校验失败。
    Finish(String),
}

impl fmt::Display for AdapterError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            AdapterError::Io(m) => write!(f, "io: {m}"),
            AdapterError::Load(m) => write!(f, "load: {m}"),
            AdapterError::Decode(m) => write!(f, "decode: {m}"),
            AdapterError::ImageMismatch(m) => write!(f, "image mismatch: {m}"),
            AdapterError::Unsupported { pc, what } => write!(f, "unsupported at pc {pc}: {what}"),
            AdapterError::Invalid { pc, what } => write!(f, "invalid at pc {pc}: {what}"),
            AdapterError::Finish(m) => write!(f, "finish: {m}"),
        }
    }
}

impl std::error::Error for AdapterError {}

/// 单函数形参表的交叉校验记录（`ProgramImage::functions()` 对 `Program::decoded()`）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ParamNameCheck {
    /// 函数名（与 `functions()[i].name` 一致）。
    pub function: String,
    /// `FuncMeta::param_count()`（取声明 arity）。
    pub image_param_count: usize,
    /// `Program::decoded()` 侧按 arity 归一化的声明形参数。
    pub decoded_param_count: usize,
    /// 两侧一致的形参名（顺序保留）。
    pub param_names: Vec<String>,
}

/// 从 `ProgramImage` 适配时实际取用并交叉核对过的访问器摘要。
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct ImageCheckReport {
    /// `image.raw_bytes().len()`（打开路径实际取用的原始字节长度）。
    pub raw_bytes_len: usize,
    /// 逐函数形参名与声明形参数对拍结果（长度等于函数数）。
    pub functions: Vec<ParamNameCheck>,
    /// `image.call_args()` 与 `decoded().call_args` 一致的调用点条数。
    pub call_args_sites: usize,
    /// 上述调用点的实参总数。
    pub call_args_args: usize,
}

/// 适配后的可执行映像：`FlatImage` + 真实映像的观测统计。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AdaptedImage {
    inner: FlatImage,
    entry_id: FnId,
    entry_name: String,
    mapped_bytes: u64,
    strings_bytes: u64,
    block_window_bytes: u64,
    block_blocks: u32,
    checks: ImageCheckReport,
}

impl AdaptedImage {
    /// 从 erbc-out 目录（`program.erbc` / `program.meta` / `program.stmt.idx`）载入并适配。
    pub fn open(dir: &Path) -> Result<Self, AdapterError> {
        Self::open_with(dir, LoadOptions::default())
    }

    /// 同 [`AdaptedImage::open`]，可传 [`LoadOptions`]（>1 块窗口）。
    pub fn open_with(dir: &Path, options: LoadOptions) -> Result<Self, AdapterError> {
        let erbc_path = dir.join("program.erbc");
        let meta_path = dir.join("program.meta");
        let idx_path = dir.join("program.stmt.idx");
        let image = ProgramImage::open(&erbc_path, &meta_path, &idx_path, &options).map_err(
            |e| match e {
                LoadError::Io(m) => AdapterError::Io(m),
                other => AdapterError::Load(other.to_string()),
            },
        )?;
        Self::from_image(&image)
    }

    /// 从已装载的 `ProgramImage` 适配为 `KernelExec` 可执行映像。
    ///
    /// 只使用映像访问器（`decoded()` / `raw_bytes()` / `call_args()` / `functions()`），
    /// 不触碰磁盘；同一映像可反复适配且结果确定。
    pub fn from_image(image: &ProgramImage) -> Result<Self, AdapterError> {
        let prog = image
            .decoded()
            .map_err(|e| AdapterError::Decode(e.to_string()))?;
        let call_args = image
            .call_args()
            .map_err(|e| AdapterError::Decode(e.to_string()))?;
        let checks = verify_against_image(&prog, image, &call_args)?;
        let inner = lower_program(
            &prog,
            &call_args,
            Some(image.functions()),
            Some(image.meta()),
        )?;
        let entry_id = prog.entry_function;
        let entry_name = prog
            .functions
            .get(entry_id as usize)
            .map(|f| f.name.to_string())
            .ok_or_else(|| AdapterError::Invalid {
                pc: 0,
                what: format!("entry_function {} out of range", prog.entry_function),
            })?;
        if entry_id >= inner.function_count() {
            return Err(AdapterError::Invalid {
                pc: 0,
                what: format!("entry_function {entry_id} missing from adapted function table"),
            });
        }
        let st = image.stats();
        let block_blocks = image.block_count().max(1);
        Ok(AdaptedImage {
            inner,
            entry_id,
            entry_name,
            mapped_bytes: st.mapped_program_bytes,
            strings_bytes: st.program_strings_bytes,
            block_window_bytes: 0,
            block_blocks,
            checks,
        })
    }

    /// 兼容入口：把调用方持有的 `program.erbc` 字节与已装载 `ProgramImage` 适配。
    ///
    /// 先核对 `bytes == image.raw_bytes()`（同一字节源），再走 [`AdaptedImage::from_image`]；
    /// `raw_bytes()` 为映像自有内存，无需也不应求调用方另行读盘。
    pub fn from_image_and_bytes(image: &ProgramImage, bytes: &[u8]) -> Result<Self, AdapterError> {
        let raw = image.raw_bytes();
        if bytes != raw {
            return Err(AdapterError::ImageMismatch(format!(
                "caller bytes len={} differ from image.raw_bytes len={}",
                bytes.len(),
                raw.len()
            )));
        }
        Self::from_image(image)
    }

    /// 仅凭 `program.erbc` 字节降级（不持有 `ProgramImage` 的装载统计与形参表校验）。
    pub fn from_bytes(bytes: &[u8]) -> Result<Self, AdapterError> {
        let prog = program::decode(bytes).map_err(AdapterError::Decode)?;
        let inner = lower_program(&prog, &prog.call_args, None, None)?;
        let entry_id = prog.entry_function;
        let entry_name = prog
            .functions
            .get(entry_id as usize)
            .map(|f| f.name.to_string())
            .ok_or_else(|| AdapterError::Invalid {
                pc: 0,
                what: format!("entry_function {} out of range", prog.entry_function),
            })?;
        if entry_id >= inner.function_count() {
            return Err(AdapterError::Invalid {
                pc: 0,
                what: format!("entry_function {entry_id} missing from adapted function table"),
            });
        }
        Ok(AdaptedImage {
            inner,
            entry_id,
            entry_name,
            mapped_bytes: bytes.len() as u64,
            strings_bytes: 0,
            block_window_bytes: 0,
            block_blocks: 1,
            checks: ImageCheckReport::default(),
        })
    }

    /// erbc 入口函数名（`functions[entry_function].name`）。
    pub fn entry_function_name(&self) -> &str {
        &self.entry_name
    }

    /// erbc 入口函数索引（直接取 `program.entry_function`，不按名字 `MAIN` 猜）。
    pub fn entry_function_id(&self) -> FnId {
        self.entry_id
    }

    /// 适配后的 `FlatImage`（测试/调试观察用）。
    pub fn flat(&self) -> &FlatImage {
        &self.inner
    }

    /// 从 `ProgramImage` 适配时实际取用的访问器校验摘要。
    pub fn image_checks(&self) -> &ImageCheckReport {
        &self.checks
    }
}

impl FlatStmtSource for AdaptedImage {
    fn stmt_count(&self) -> u32 {
        FlatStmtSource::stmt_count(&self.inner)
    }
    fn function_count(&self) -> u32 {
        self.inner.function_count()
    }
    fn expr_count(&self) -> u32 {
        self.inner.expr_count()
    }
    fn form_count(&self) -> u32 {
        self.inner.form_count()
    }
    fn op(&self, pc: StmtIdx) -> u8 {
        self.inner.op(pc)
    }
    fn site(&self, pc: StmtIdx) -> Site {
        self.inner.site(pc)
    }
    fn expr(&self, e: ExprIdx) -> eratw_vm_exec::ExprRec {
        self.inner.expr(e)
    }
    fn expr_const(&self, idx: u32) -> i64 {
        self.inner.expr_const(idx)
    }
    fn expr_str(&self, idx: u32) -> u32 {
        self.inner.expr_str(idx)
    }
    fn form(&self, f: FormIdx) -> Form {
        self.inner.form(f)
    }
    fn form_piece(&self, idx: u32) -> FormPiece {
        self.inner.form_piece(idx)
    }
    fn expr_pool(&self, f: FormIdx) -> &[ExprIdx] {
        self.inner.expr_pool(f)
    }
    fn form_piece_count(&self, f: FormIdx) -> u32 {
        self.inner.form_piece_count(f)
    }
    fn string(&self, id: u32) -> &[u16] {
        self.inner.string(id)
    }
    fn string_count(&self) -> u32 {
        self.inner.string_count()
    }
    fn resolve_function(&self, name: &str) -> Option<FnId> {
        self.inner.resolve_function(name)
    }
    fn func(&self, id: FnId) -> &FuncMeta {
        self.inner.func(id)
    }
    fn global_counts(&self) -> (u32, u32) {
        self.inner.global_counts()
    }
    fn mapped_bytes(&self) -> u64 {
        self.mapped_bytes
    }
    fn strings_bytes(&self) -> u64 {
        self.strings_bytes
    }
    fn block_window_bytes(&self) -> u64 {
        self.block_window_bytes
    }
    fn block_blocks(&self) -> u32 {
        self.block_blocks
    }
}

/// 把控制台增量转成金标准 `events.jsonl` 行（`seq` 取 exec 控制台序号；空文本块不落事件）。
pub fn console_event_lines(delta: &ConsoleDelta) -> Vec<String> {
    let mut out = Vec::new();
    for chunk in &delta.chunks {
        match chunk.kind {
            PrintKind::Newline => {
                out.push(format!("{{\"seq\":{},\"kind\":\"newline\"}}", chunk.seq));
            }
            PrintKind::Text => {
                if chunk.text.is_empty() {
                    continue;
                }
                let mut hex = String::with_capacity(chunk.text.units().len() * 4);
                for u in chunk.text.units() {
                    let lo = (u & 0x00FF) as u8;
                    let hi = (u >> 8) as u8;
                    hex.push_str(&format!("{lo:02x}{hi:02x}"));
                }
                out.push(format!(
                    "{{\"seq\":{},\"kind\":\"print\",\"utf16le_hex\":\"{hex}\"}}",
                    chunk.seq
                ));
            }
        }
    }
    out
}

/// 跑一个已适配映像的入口函数直到 `Returned`（分片调用 `step`）；返回 `(返回值, 总执行步数)`。
pub fn run_entry(
    kernel: &mut KernelExec<AdaptedImage>,
    name: &str,
    max_steps: u64,
    slice: u64,
) -> Result<(i64, u64), String> {
    let slice = slice.max(1);
    let mut out = kernel
        .call_function(name, slice.min(max_steps.max(1)), 0)
        .map_err(|e| format!("call_function: {e}"))?;
    let mut used = 0u64;
    loop {
        match &out.kind {
            eratw_vm_exec::YieldKind::Returned { has_value, int } => {
                let value = if *has_value { *int } else { 0 };
                return Ok((value, used.saturating_add(out.executed)));
            }
            eratw_vm_exec::YieldKind::Aborted => return Err(format!("aborted after {used} steps")),
            eratw_vm_exec::YieldKind::BudgetExhausted { executed } => {
                used = used.saturating_add(*executed);
                if used >= max_steps {
                    return Err(format!("step budget {max_steps} exhausted"));
                }
                let left = (max_steps - used).min(slice);
                out = kernel
                    .step(left, 0)
                    .map_err(|e| format!("step: {e}"))?;
            }
        }
    }
}

/// 按函数表下标启动入口（例如 [`AdaptedImage::entry_function_id`]）。
///
/// 下标先经已适配函数表校验，再取该下标的函数名交给 `KernelExec::call_function`。
/// `KernelExec` 目前只公开按名字调用，因此名字查找仍留在 exec 内；这里不再由调用方
/// 假定入口名是 `MAIN`。待 exec 提供按 [`FnId`] 调用的入口后，可删去这层名字桥。
pub fn run_entry_id(
    kernel: &mut KernelExec<AdaptedImage>,
    entry: FnId,
    max_steps: u64,
    slice: u64,
) -> Result<(i64, u64), String> {
    let name = {
        let image = kernel.image();
        let count = image.flat().function_count();
        if entry >= count {
            return Err(format!("entry function id {entry} out of range 0..{count}"));
        }
        image.flat().func(entry).name.clone()
    };
    run_entry(kernel, &name, max_steps, slice)
}

// ============================== 交叉校验 ==============================

fn verify_against_image<'a>(
    prog: &Program<'a>,
    image: &ProgramImage,
    img_call_args: &[program::CallSite<'a>],
) -> Result<ImageCheckReport, AdapterError> {
    let img_code = image.code();
    if img_code.len() != prog.code.len() {
        return Err(AdapterError::ImageMismatch(format!(
            "code len image={} program={}",
            img_code.len(),
            prog.code.len()
        )));
    }
    for (i, (a, b)) in img_code.iter().zip(prog.code.iter()).enumerate() {
        if a.op != b.op || a.a != b.a || a.b != b.b || a.c != b.c {
            return Err(AdapterError::ImageMismatch(format!(
                "code[{i}] image=({},{},{},{}) program=({},{},{},{})",
                a.op, a.a, a.b, a.c, b.op, b.a, b.b, b.c
            )));
        }
    }
    if image.constants() != prog.constants.as_slice() {
        return Err(AdapterError::ImageMismatch(format!(
            "constants image={} program={}",
            image.constants().len(),
            prog.constants.len()
        )));
    }
    if image.entry_function() != prog.entry_function {
        return Err(AdapterError::ImageMismatch(format!(
            "entry_function image={} program={}",
            image.entry_function(),
            prog.entry_function
        )));
    }
    if image.global_slots() != prog.global_slots {
        return Err(AdapterError::ImageMismatch(format!(
            "global_slots image={} program={}",
            image.global_slots(),
            prog.global_slots
        )));
    }
    if image.functions().len() != prog.functions.len() {
        return Err(AdapterError::ImageMismatch(format!(
            "functions image={} program={}",
            image.functions().len(),
            prog.functions.len()
        )));
    }
    let mut checks = ImageCheckReport {
        raw_bytes_len: image.raw_bytes().len(),
        functions: Vec::with_capacity(prog.functions.len()),
        call_args_sites: img_call_args.len(),
        call_args_args: img_call_args.iter().map(|s| s.args.len()).sum(),
    };
    for (i, (im, pf)) in image.functions().iter().zip(prog.functions.iter()).enumerate() {
        if im.name != pf.name.as_ref()
            || im.entry_pc != pf.entry_pc
            || im.arity != pf.arity
            || im.slot_count != pf.slot_count
        {
            return Err(AdapterError::ImageMismatch(format!(
                "function[{i}] image=({},{},{},{}) program=({},{},{},{})",
                im.name, im.entry_pc, im.arity, im.slot_count,
                pf.name, pf.entry_pc, pf.arity, pf.slot_count
            )));
        }
        if im.param_names != pf.param_names {
            return Err(AdapterError::ImageMismatch(format!(
                "function[{i}] param_names image={:?} program={:?}",
                im.param_names, pf.param_names
            )));
        }
        let image_param_count = im.param_count();
        let decoded_param_count = pf.arity.max(0) as usize;
        if image_param_count != decoded_param_count {
            return Err(AdapterError::ImageMismatch(format!(
                "function[{i}] param_count image={} program={}",
                image_param_count, decoded_param_count
            )));
        }
        checks.functions.push(ParamNameCheck {
            function: pf.name.to_string(),
            image_param_count,
            decoded_param_count,
            param_names: im.param_names.clone(),
        });
    }
    if img_call_args != prog.call_args.as_slice() {
        let first_diff = img_call_args
            .iter()
            .zip(prog.call_args.iter())
            .position(|(a, b)| a != b);
        return Err(AdapterError::ImageMismatch(format!(
            "call_args image sites={} args={} program sites={} args={} first_diff_site={first_diff:?}",
            img_call_args.len(),
            checks.call_args_args,
            prog.call_args.len(),
            prog.call_args.iter().map(|s| s.args.len()).sum::<usize>()
        )));
    }
    Ok(checks)
}

// ============================== 预扫描 ==============================

#[derive(Default)]
struct Scan {
    max_local: u32,
    any_local: bool,
    max_result: u32,
    max_count: u32,
    any_count: bool,
    max_return: u32,
}

fn static_index(nodes: &[ExprNode], indices: &[u32]) -> Result<u32, String> {
    match indices.len() {
        0 => Ok(0),
        1 => match nodes.get(indices[0] as usize) {
            Some(ExprNode::IntLiteral { value, .. }) if *value >= 0 && *value <= MAX_STATIC_INDEX as i64 => {
                Ok(*value as u32)
            }
            Some(ExprNode::IntLiteral { .. }) => Err(format!("variable index out of supported range 0..={MAX_STATIC_INDEX}")),
            _ => Err("variable index is not an integer literal".into()),
        },
        n => Err(format!("multi-dimensional variable index (rank {n}) not supported in M0")),
    }
}

fn scan_nodes(nodes: &[ExprNode], scan: &mut Scan) {
    for node in nodes {
        if let ExprNode::VarRef { name, indices, .. } = node {
            let ok = static_index(nodes, indices);
            let Ok(idx) = ok else { continue };
            match name.as_str() {
                "LOCAL" | "LOCALS" => {
                    scan.any_local = true;
                    scan.max_local = scan.max_local.max(idx);
                }
                "RESULT" => scan.max_result = scan.max_result.max(idx),
                "COUNT" => {
                    scan.any_count = true;
                    scan.max_count = scan.max_count.max(idx);
                }
                _ => {}
            }
        }
    }
}

// ============================== 降级 ==============================

#[derive(Clone, Copy)]
enum Arena {
    Expr,
    Stmt,
}

#[derive(Clone, Debug)]
enum PendingSite {
    None,
    Assign { dst: VarRef, expr: ExprIdx },
    Jump { target: u32 },
    JumpIfFalse { expr: ExprIdx, target: u32 },
    Call { callee: FnId, arg_start: u16, arg_len: u16, dst: u32 },
    Return { expr: ExprIdx },
    Print { form: FormIdx, newline: bool },
    PrintValue { expr: ExprIdx, newline: bool },
}

#[derive(Clone, Debug)]
struct PendingStmt {
    op: u8,
    site: PendingSite,
}

/// 私有变量的落点。动态私有量按函数帧分配，静态私有量按全局槽分配。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum PrivateSlot {
    LocalInt,
    LocalStr,
    GlobalInt,
    GlobalStr,
}

#[derive(Clone, Debug)]
struct PrivateBinding {
    slot: Option<PrivateSlot>,
    base: u32,
    len: u32,
    unsupported: Option<String>,
}

/// 由 `program.meta` 的 `private-dims` 生成的私有变量布局。
///
/// C# 依据：`VariableData.cs:3311-3344` 按 `Static` 分派到 `Private*VariableToken` 或
/// `Static*VariableToken`；动态私有数组由 `PrivateInt1DVariableToken.ScopeIn/ScopeOut`
/// （`VariableData.cs:1820-1901`）和字符串版（`VariableData.cs:2131-2154`）在调用边界
/// 压栈/弹栈。适配层把动态量落到该函数帧的局部槽，把静态量落到进程级全局槽。
#[derive(Clone, Debug, Default)]
struct PrivatePlan {
    by_func: Vec<HashMap<String, PrivateBinding>>,
    dyn_int: Vec<u32>,
    dyn_str: Vec<u32>,
    static_int: u32,
    static_str: u32,
}

fn build_private_plan(
    prog: &Program<'_>,
    meta: &BootMeta,
    tbase: u32,
    global_int_base: u32,
    global_str_base: u32,
) -> Result<PrivatePlan, AdapterError> {
    let mut plan = PrivatePlan {
        by_func: vec![HashMap::new(); prog.functions.len()],
        dyn_int: vec![0; prog.functions.len()],
        dyn_str: vec![0; prog.functions.len()],
        static_int: 0,
        static_str: 0,
    };

    for dim in &meta.private_dims {
        let fi = meta
            .functions
            .iter()
            .find_map(|m| {
                if m.key != dim.function_key && m.name != dim.function_key {
                    return None;
                }
                let idx = m.index as usize;
                if idx < prog.functions.len()
                    && (prog.functions[idx].name == m.name || prog.functions[idx].name == m.key)
                {
                    Some(idx)
                } else {
                    prog.functions
                        .iter()
                        .position(|f| f.name == m.name || f.name == m.key)
                }
            })
            .or_else(|| {
                prog.functions
                    .iter()
                    .position(|f| f.name == dim.function_key)
            });
        let Some(fi) = fi else {
            // 元数据里有不属于本程序函数的声明时不污染当前程序；若真有引用，
            // 名字不会出现在该函数的私有表里，仍会在引用处显式报不支持。
            continue;
        };
        let spec = &dim.spec;
        let mut reasons: Vec<String> = Vec::new();
        if !spec.is_private {
            reasons.push("declaration is not private".into());
        }
        if spec.is_const {
            reasons.push("CONST private variable needs read-only enforcement".into());
        }
        if spec.is_ref {
            reasons.push("REF private variable needs reference binding".into());
        }
        if spec.is_global {
            reasons.push("GLOBAL private variable needs global namespace semantics".into());
        }
        if spec.is_savedata {
            reasons.push("SAVEDATA private variable needs save serialization".into());
        }
        if spec.is_chara_data {
            reasons.push("CHARA_DATA private variable needs character namespace".into());
        }
        if spec.is_float {
            reasons.push("FLOAT private variable has no exec storage".into());
        }

        let len = match &spec.dims {
            None => 1u32,
            Some(dims) if dims.len() == 1 && dims[0] >= 1 && dims[0] <= (MAX_STATIC_INDEX as i64 + 1) => {
                dims[0] as u32
            }
            Some(dims) => {
                reasons.push(format!(
                    "dimensions {dims:?} (only one dimension of 1..={} is mapped)",
                    MAX_STATIC_INDEX + 1
                ));
                0
            }
        };
        if spec
            .defaults_int
            .as_ref()
            .is_some_and(|v| v.iter().any(|x| *x != 0))
        {
            reasons.push("non-zero INT initializer needs call/load initialization".into());
        }
        if spec
            .defaults_str
            .as_ref()
            .is_some_and(|v| v.iter().any(|x| !x.is_empty()))
        {
            reasons.push("non-empty STR initializer needs call/load initialization".into());
        }

        let (slot, base) = if reasons.is_empty() {
            let slot = match (spec.is_str, spec.is_static) {
                (false, false) => PrivateSlot::LocalInt,
                (true, false) => PrivateSlot::LocalStr,
                (false, true) => PrivateSlot::GlobalInt,
                (true, true) => PrivateSlot::GlobalStr,
            };
            let base = match slot {
                PrivateSlot::LocalInt => {
                    let f = &prog.functions[fi];
                    if f.slot_count < 0 {
                        return invalid(0, format!("function `{}` negative slot_count {}", f.name, f.slot_count));
                    }
                    let b = tbase
                        .checked_add(f.slot_count as u32)
                        .and_then(|x| x.checked_add(plan.dyn_int[fi]))
                        .ok_or_else(|| AdapterError::Invalid {
                            pc: 0,
                            what: format!("private variable `{}` local INT base overflow", dim.name),
                        })?;
                    plan.dyn_int[fi] = plan.dyn_int[fi].checked_add(len).ok_or_else(|| AdapterError::Invalid {
                        pc: 0,
                        what: format!("private variable `{}` local INT size overflow", dim.name),
                    })?;
                    b
                }
                PrivateSlot::LocalStr => {
                    let f = &prog.functions[fi];
                    if f.slot_count < 0 {
                        return invalid(0, format!("function `{}` negative slot_count {}", f.name, f.slot_count));
                    }
                    let b = tbase
                        .checked_add(f.slot_count as u32)
                        .and_then(|x| x.checked_add(plan.dyn_str[fi]))
                        .ok_or_else(|| AdapterError::Invalid {
                            pc: 0,
                            what: format!("private variable `{}` local STR base overflow", dim.name),
                        })?;
                    plan.dyn_str[fi] = plan.dyn_str[fi].checked_add(len).ok_or_else(|| AdapterError::Invalid {
                        pc: 0,
                        what: format!("private variable `{}` local STR size overflow", dim.name),
                    })?;
                    b
                }
                PrivateSlot::GlobalInt => {
                    let b = global_int_base.checked_add(plan.static_int).ok_or_else(|| AdapterError::Invalid {
                        pc: 0,
                        what: format!("private variable `{}` static INT base overflow", dim.name),
                    })?;
                    plan.static_int = plan.static_int.checked_add(len).ok_or_else(|| AdapterError::Invalid {
                        pc: 0,
                        what: format!("private variable `{}` static INT size overflow", dim.name),
                    })?;
                    b
                }
                PrivateSlot::GlobalStr => {
                    let b = global_str_base.checked_add(plan.static_str).ok_or_else(|| AdapterError::Invalid {
                        pc: 0,
                        what: format!("private variable `{}` static STR base overflow", dim.name),
                    })?;
                    plan.static_str = plan.static_str.checked_add(len).ok_or_else(|| AdapterError::Invalid {
                        pc: 0,
                        what: format!("private variable `{}` static STR size overflow", dim.name),
                    })?;
                    b
                }
            };
            (Some(slot), base)
        } else {
            (None, 0)
        };
        let binding = PrivateBinding {
            slot,
            base,
            len,
            unsupported: if reasons.is_empty() { None } else { Some(reasons.join("; ")) },
        };
        let table = &mut plan.by_func[fi];
        if table.contains_key(&dim.name) {
            table.insert(
                dim.name.clone(),
                PrivateBinding {
                    slot: None,
                    base: 0,
                    len: 0,
                    unsupported: Some(format!("duplicate private variable `{}` in function `{}`", dim.name, prog.functions[fi].name)),
                },
            );
        } else {
            table.insert(dim.name.clone(), binding);
        }
    }
    Ok(plan)
}

struct Lower<'a> {
    prog: &'a Program<'a>,
    call_args: &'a [program::CallSite<'a>],
    b: ProgramBuilder,
    epool: &'a [ExprNode],
    sarena: &'a [ExprNode],
    sstr: &'a [String],
    tbase: u32,
    result_slots: u32,
    count_base: u32,
    code_len: u32,
    private: &'a PrivatePlan,
    pc_owner: &'a [u32],
}

fn invalid<T>(pc: u32, what: impl Into<String>) -> Result<T, AdapterError> {
    Err(AdapterError::Invalid { pc, what: what.into() })
}

fn unsupported<T>(pc: u32, what: impl Into<String>) -> Result<T, AdapterError> {
    Err(AdapterError::Unsupported { pc, what: what.into() })
}

fn binary_kind(op: &str) -> Option<u8> {
    Some(match op {
        "PLUS" => EXPR_ADD,
        "MINUS" => EXPR_SUB,
        "MULT" => EXPR_MUL,
        "DIV" => EXPR_DIV,
        "MOD" => EXPR_MOD,
        "EQUAL" => EXPR_EQ,
        "NOT_EQUAL" => EXPR_NE,
        "LESS" => EXPR_LT,
        "LESS_EQUAL" => EXPR_LE,
        "GREATER" => EXPR_GT,
        "GREATER_EQUAL" => EXPR_GE,
        "AND" => EXPR_AND,
        "OR" => EXPR_OR,
        _ => return None,
    })
}

fn expr_node_kind_name(node: &ExprNode) -> &'static str {
    match node {
        ExprNode::IntLiteral { .. } => "IntLiteral",
        ExprNode::StrLiteral { .. } => "StrLiteral",
        ExprNode::FloatLiteral { .. } => "FloatLiteral",
        ExprNode::NullTerm { .. } => "NullTerm",
        ExprNode::VarRef { .. } => "VarRef",
        ExprNode::KeywordIndexArg { .. } => "KeywordIndexArg",
        ExprNode::FuncCall { .. } => "FuncCall",
        ExprNode::Unary { .. } => "Unary",
        ExprNode::UnaryAfter { .. } => "UnaryAfter",
        ExprNode::Binary { .. } => "Binary",
        ExprNode::Ternary { .. } => "Ternary",
        ExprNode::FormString { .. } => "FormString",
    }
}

impl<'a> Lower<'a> {
    fn temp(&self, slot: i32, is_str: bool, pc: u32) -> Result<VarRef, AdapterError> {
        if slot < 0 {
            return invalid(pc, format!("negative temporary slot {slot}"));
        }
        let idx = self
            .tbase
            .checked_add(slot as u32)
            .ok_or_else(|| AdapterError::Invalid { pc, what: format!("temporary slot overflow {slot}") })?;
        Ok(if is_str { VarRef::LocalStr(idx) } else { VarRef::LocalInt(idx) })
    }

    fn temp_int(&self, slot: i32, pc: u32) -> Result<VarRef, AdapterError> {
        self.temp(slot, false, pc)
    }

    fn temp_str(&self, slot: i32, pc: u32) -> Result<VarRef, AdapterError> {
        self.temp(slot, true, pc)
    }

    /// 查找当前 pc 所属函数的 `private-dims` 绑定。
    ///
    /// 动态私有量写入该函数帧 `[tbase + slot_count, ...)`；静态私有量写入全局槽。
    /// 不稳定语义（非零初值、多维、REF/CONST/GLOBAL/FLOAT 等）在**实际引用处**报
    /// `Unsupported`，不因未被引用的元数据阻塞整份程序。
    fn private_var(&self, name: &str, idx: u32, pc: u32) -> Result<Option<VarRef>, AdapterError> {
        let Some(&owner) = self.pc_owner.get(pc as usize) else {
            return Ok(None);
        };
        if owner == u32::MAX {
            return Ok(None);
        }
        let Some(binding) = self.private.by_func.get(owner as usize).and_then(|m| m.get(name)) else {
            return Ok(None);
        };
        if let Some(reason) = &binding.unsupported {
            return unsupported(pc, format!("private variable `{name}` in function `{}`: {reason}", self.prog.functions[owner as usize].name));
        }
        if idx >= binding.len {
            return invalid(
                pc,
                format!(
                    "private variable `{name}` index {idx} out of bounds (len {})",
                    binding.len
                ),
            );
        }
        let flat = binding.base.checked_add(idx).ok_or_else(|| AdapterError::Invalid {
            pc,
            what: format!("private variable `{name}` flat slot overflow"),
        })?;
        let slot = binding.slot.ok_or_else(|| AdapterError::Invalid {
            pc,
            what: format!("private variable `{name}` has no allocated slot"),
        })?;
        Ok(Some(match slot {
            PrivateSlot::LocalInt => VarRef::LocalInt(flat),
            PrivateSlot::LocalStr => VarRef::LocalStr(flat),
            PrivateSlot::GlobalInt => VarRef::GlobalInt(flat),
            PrivateSlot::GlobalStr => VarRef::GlobalStr(flat),
        }))
    }

    fn var_ref(&self, arena: Arena, node: u32, pc: u32) -> Result<VarRef, AdapterError> {
        let nodes: &'a [ExprNode] = match arena {
            Arena::Expr => self.epool,
            Arena::Stmt => self.sarena,
        };
        let Some(ExprNode::VarRef { name, sub_key, indices, .. }) = nodes.get(node as usize) else {
            return unsupported(pc, format!("node {node} is not a variable reference"));
        };
        if let Some(sk) = sub_key {
            return unsupported(pc, format!("variable `{name}` sub-key `{sk}` not mapped in M0 runtime"));
        }
        let idx = static_index(nodes, indices).map_err(|m| AdapterError::Invalid { pc, what: m })?;
        match name.as_str() {
            "LOCAL" => Ok(VarRef::LocalInt(idx)),
            "LOCALS" => Ok(VarRef::LocalStr(idx)),
            "ARG" => Ok(VarRef::ArgInt(idx)),
            "ARGS" => Ok(VarRef::ArgStr(idx)),
            "RESULT" => {
                if idx >= self.result_slots {
                    return invalid(pc, format!("RESULT:{idx} outside reserved result slots {}", self.result_slots));
                }
                Ok(VarRef::GlobalInt(idx))
            }
            "COUNT" => {
                let g = self
                    .count_base
                    .checked_add(idx)
                    .ok_or_else(|| AdapterError::Invalid { pc, what: "COUNT global index overflow".into() })?;
                Ok(VarRef::GlobalInt(g))
            }
            other => match self.private_var(other, idx, pc)? {
                Some(v) => Ok(v),
                None => unsupported(
                    pc,
                    format!(
                        "variable `{other}` cannot be resolved at pc {pc} (not a mapped system variable and no private-dim in the owning function)"
                    ),
                ),
            },
        }
    }

    fn lower_expr(&mut self, arena: Arena, node: u32, pc: u32) -> Result<ExprIdx, AdapterError> {
        let nodes: &'a [ExprNode] = match arena {
            Arena::Expr => self.epool,
            Arena::Stmt => self.sarena,
        };
        let Some(n) = nodes.get(node as usize) else {
            return invalid(pc, format!("expression node {node} out of range (arena len {})", nodes.len()));
        };
        match n {
            ExprNode::IntLiteral { value, .. } => Ok(self.b.int_const(*value)),
            ExprNode::StrLiteral { value, .. } => Ok(self.b.str_const(value)),
            ExprNode::VarRef { .. } => {
                let v = self.var_ref(arena, node, pc)?;
                Ok(self.b.var_expr(v))
            }
            ExprNode::Binary { op, left, right, .. } => {
                let Some(kind) = binary_kind(op) else {
                    return unsupported(pc, format!("binary operator `{op}` not mapped in M0 runtime"));
                };
                let l = self.lower_expr(arena, *left, pc)?;
                let r = self.lower_expr(arena, *right, pc)?;
                Ok(self.b.binary(kind, l, r))
            }
            ExprNode::Unary { op, operand, .. } => match op.as_str() {
                "PLUS" => self.lower_expr(arena, *operand, pc),
                "MINUS" => {
                    let e = self.lower_expr(arena, *operand, pc)?;
                    Ok(self.b.unary(EXPR_NEG, e))
                }
                "NOT" => {
                    let e = self.lower_expr(arena, *operand, pc)?;
                    Ok(self.b.unary(EXPR_NOT, e))
                }
                other => unsupported(pc, format!("unary operator `{other}` not mapped in M0 runtime")),
            },
            other => unsupported(
                pc,
                format!("expression node {} not mapped in M0 runtime", expr_node_kind_name(other)),
            ),
        }
    }

    fn lower_expr_root(&mut self, root: u32, pc: u32) -> Result<ExprIdx, AdapterError> {
        let prog = self.prog;
        let Some(exprs) = prog.exprs.as_ref() else {
            return invalid(pc, "_EVAL requires the expression pool segment (absent in erbc container)");
        };
        let Some(node) = exprs.roots.get(root as usize).copied() else {
            return invalid(pc, format!("expression root {root} out of range ({} roots)", exprs.roots.len()));
        };
        self.lower_expr(Arena::Expr, node, pc)
    }

    /// 语句池表达式节点 → `FormString` 模板（`{}` = 占位）。
    fn lower_form(&mut self, arena: Arena, node: u32, pc: u32) -> Result<FormIdx, AdapterError> {
        let nodes: &'a [ExprNode] = match arena {
            Arena::Expr => self.epool,
            Arena::Stmt => self.sarena,
        };
        let Some(ExprNode::FormString { parts, .. }) = nodes.get(node as usize) else {
            return unsupported(pc, format!("node {node} is not a format string (FormString)"));
        };
        let mut template = String::new();
        let mut pool: Vec<ExprIdx> = Vec::new();
        for part in parts {
            match part {
                FormPart::Text(t) => {
                    if t.contains('{') || t.contains('}') {
                        return unsupported(
                            pc,
                            "literal brace in format text (exec template_form placeholder syntax cannot carry it)",
                        );
                    }
                    template.push_str(t);
                }
                FormPart::Embedded { ast, conv } => match conv {
                    FormConv::Curly { width: None, align_left: false }
                    | FormConv::Percent { width: None, align_left: false } => {
                        template.push_str("{}");
                        let e = self.lower_expr(arena, *ast, pc)?;
                        pool.push(e);
                    }
                    _ => {
                        return unsupported(pc, format!("format conversion {conv:?} not mapped in M0 runtime"));
                    }
                },
            }
        }
        Ok(self.b.template_form(&template, &pool))
    }

    fn single_node(&self, body: &ArgBody, pc: u32) -> Result<u32, AdapterError> {
        match body {
            ArgBody::One(n) => Ok(*n),
            ArgBody::ExprList(v) if v.len() == 1 => Ok(v[0]),
            _ => unsupported(pc, "unsupported argument shape for print"),
        }
    }

    fn lower_stmt(&mut self, stmt_idx: u32, pc: u32) -> Result<Vec<PendingStmt>, AdapterError> {
        let prog = self.prog;
        let Some(spool) = prog.stmts.as_ref() else {
            return invalid(pc, "statement marker requires the statement pool segment (absent)");
        };
        let Some(st) = spool.stmts.get(stmt_idx as usize) else {
            return invalid(pc, format!("statement index {stmt_idx} out of range ({})", spool.stmts.len()));
        };
        let sstr: &'a [String] = self.sstr;
        let mut out: Vec<PendingStmt> = Vec::new();

        match &st.body {
            StmtBody::Assign { dest, op } => {
                let dest = *dest;
                let op_name = sstr
                    .get(*op as usize)
                    .map(String::as_str)
                    .ok_or_else(|| AdapterError::Invalid { pc, what: format!("operator string index {op} out of range") })?;
                let Some(arg) = st.arg.as_ref() else {
                    return invalid(pc, "ASSIGN statement without argument record");
                };
                let ArgBody::Set { dest: arg_dest, term, add_const } = &arg.body else {
                    return unsupported(pc, format!("ASSIGN argument shape not supported: {:?}", arg.tag));
                };
                if *arg_dest != dest {
                    return invalid(pc, format!("ASSIGN dest mismatch body={dest} arg={arg_dest}"));
                }
                let dst = self.var_ref(Arena::Stmt, dest, pc)?;
                let is_str_dst = matches!(dst, VarRef::LocalStr(_) | VarRef::ArgStr(_) | VarRef::GlobalStr(_));
                let value: ExprIdx = if arg.is_const {
                    let Some((ks, ki)) = arg.konst else {
                        return invalid(pc, "const argument lacks konst payload");
                    };
                    if is_str_dst {
                        let s = sstr
                            .get(ks as usize)
                            .ok_or_else(|| AdapterError::Invalid { pc, what: format!("konst string index {ks} out of range") })?;
                        self.b.str_const(s)
                    } else {
                        self.b.int_const(ki)
                    }
                } else {
                    match *term {
                        u32::MAX => {
                            if is_str_dst {
                                self.b.str_const("")
                            } else {
                                self.b.int_const(0)
                            }
                        }
                        t => self.lower_expr(Arena::Stmt, t, pc)?,
                    }
                };
                let compound = match op_name {
                    "ASSIGNMENT" => None,
                    "PLUS" => Some(EXPR_ADD),
                    "MINUS" => Some(EXPR_SUB),
                    "MULT" => Some(EXPR_MUL),
                    "DIV" => Some(EXPR_DIV),
                    "MOD" => Some(EXPR_MOD),
                    other => {
                        return unsupported(pc, format!("assignment operator `{other}` not mapped in M0 runtime"));
                    }
                };
                let _ = compound;
                if *add_const != 0 {
                    if is_str_dst {
                        return invalid(pc, "add_const applied to string destination");
                    }
                    let dst_expr = self.b.var_expr(dst.clone());
                    let sum = self.b.binary(EXPR_ADD, dst_expr, value);
                    out.push(PendingStmt {
                        op: OP_ASSIGN,
                        site: PendingSite::Assign { dst, expr: sum },
                    });
                } else {
                    let expr = match compound {
                        None => value,
                        Some(kind) => {
                            if is_str_dst {
                                return invalid(pc, "compound assignment applied to string destination");
                            }
                            let dst_expr = self.b.var_expr(dst.clone());
                            self.b.binary(kind, dst_expr, value)
                        }
                    };
                    out.push(PendingStmt {
                        op: OP_ASSIGN,
                        site: PendingSite::Assign { dst, expr },
                    });
                }
            }
            StmtBody::Print { arg_type, bits, .. } => {
                let newline = (*bits & 0x001) != 0;
                let type_name = sstr
                    .get(*arg_type as usize)
                    .map(String::as_str)
                    .ok_or_else(|| AdapterError::Invalid { pc, what: format!("print arg_type index {arg_type} out of range") })?;
                let Some(arg) = st.arg.as_ref() else {
                    return invalid(pc, "PRINT statement without argument record");
                };
                match type_name {
                    "STR_NULLABLE" => {
                        if arg.is_const {
                            let Some((ks, _)) = arg.konst else {
                                return invalid(pc, "PRINT const argument lacks konst payload");
                            };
                            let s = sstr
                                .get(ks as usize)
                                .ok_or_else(|| AdapterError::Invalid { pc, what: format!("konst string index {ks} out of range") })?;
                            let form = self.b.literal_form(s);
                            out.push(PendingStmt {
                                op: OP_PRINT,
                                site: PendingSite::Print { form, newline },
                            });
                        } else {
                            let n = self.single_node(&arg.body, pc)?;
                            let e = self.lower_expr(Arena::Stmt, n, pc)?;
                            out.push(PendingStmt {
                                op: OP_PRINTV,
                                site: PendingSite::PrintValue { expr: e, newline },
                            });
                        }
                    }
                    "SP_PRINTV" => {
                        let nodes: Vec<u32> = match &arg.body {
                            ArgBody::ExprList(v) => v.clone(),
                            ArgBody::One(n) => vec![*n],
                            _ => return unsupported(pc, "SP_PRINTV argument shape not supported"),
                        };
                        let mut template = String::new();
                        for _ in 0..nodes.len() {
                            template.push_str("{}");
                        }
                        let mut pool = Vec::with_capacity(nodes.len());
                        for n in nodes {
                            pool.push(self.lower_expr(Arena::Stmt, n, pc)?);
                        }
                        let form = self.b.template_form(&template, &pool);
                        out.push(PendingStmt {
                            op: OP_PRINT,
                            site: PendingSite::Print { form, newline },
                        });
                    }
                    "FORM_STR_NULLABLE" => {
                        let form = if arg.is_const {
                            let Some((ks, _)) = arg.konst else {
                                return invalid(pc, "PRINT form const argument lacks konst payload");
                            };
                            let s = sstr
                                .get(ks as usize)
                                .ok_or_else(|| AdapterError::Invalid { pc, what: format!("konst string index {ks} out of range") })?;
                            self.b.literal_form(s)
                        } else {
                            let n = self.single_node(&arg.body, pc)?;
                            self.lower_form(Arena::Stmt, n, pc)?
                        };
                        out.push(PendingStmt {
                            op: OP_PRINT,
                            site: PendingSite::Print { form, newline },
                        });
                    }
                    other => {
                        return unsupported(pc, format!("print argument type `{other}` not mapped in M0 runtime"));
                    }
                }
            }
            StmtBody::Returns(list) => {
                let mut values: Vec<ExprIdx> = Vec::with_capacity(list.len().max(1));
                if list.is_empty() {
                    values.push(self.b.int_const(0));
                } else {
                    for &id in list {
                        if id == u32::MAX {
                            values.push(self.b.int_const(0));
                        } else {
                            let e = self.lower_expr(Arena::Stmt, id, pc)?;
                            values.push(e);
                        }
                    }
                }
                for (i, e) in values.iter().enumerate() {
                    let di = u32::try_from(i).map_err(|_| AdapterError::Invalid { pc, what: "RETURN arity overflow".into() })?;
                    if di >= self.result_slots {
                        return invalid(
                            pc,
                            format!("RETURN arity {} exceeds reserved result slots {}", values.len(), self.result_slots),
                        );
                    }
                    out.push(PendingStmt {
                        op: OP_ASSIGN,
                        site: PendingSite::Assign { dst: VarRef::GlobalInt(di), expr: *e },
                    });
                }
                let r0 = self.b.var_expr(VarRef::GlobalInt(0));
                out.push(PendingStmt {
                    op: OP_RETURN,
                    site: PendingSite::Return { expr: r0 },
                });
            }
            other => {
                return unsupported(
                    pc,
                    format!("statement `{}` (tag {}) not mapped in M0 runtime: {other:?}", st.code, st.tag),
                );
            }
        }
        Ok(out)
    }

    fn lower_pc(&mut self, pc: usize) -> Result<Vec<PendingStmt>, AdapterError> {
        let prog = self.prog;
        let pcu = pc as u32;
        let code_len = self.code_len;
        let inst = &prog.code[pc];
        let (op, a, b, c) = (inst.op, inst.a, inst.b, inst.c);
        let mut out: Vec<PendingStmt> = Vec::new();

        let rel_target = |rel: i64| -> Result<u32, AdapterError> {
            let t = pc as i64 + 1 + rel;
            if t < 0 || t > code_len as i64 {
                return invalid(pcu, format!("branch target {t} out of range 0..={code_len}"));
            }
            Ok(t as u32)
        };

        match op {
            0 => {
                out.push(PendingStmt { op: OP_NOP, site: PendingSite::None });
            }
            2 | 3 => {
                // _SET_INT a=slot b=constant pool index ; _SET_STR a=slot b=string pool index
                let is_str = op == 3;
                let dst = if is_str { self.temp_str(a, pcu)? } else { self.temp_int(a, pcu)? };
                let value = if is_str {
                    let s = prog
                        .strings
                        .get(b as usize)
                        .ok_or_else(|| AdapterError::Invalid { pc: pcu, what: format!("string pool index {b} out of range") })?;
                    self.b.str_const(s.as_ref())
                } else {
                    let v = *prog
                        .constants
                        .get(b as usize)
                        .ok_or_else(|| AdapterError::Invalid { pc: pcu, what: format!("constant pool index {b} out of range") })?;
                    self.b.int_const(v)
                };
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr: value },
                });
            }
            4 | 5 => {
                let is_str = op == 5;
                let dst = if is_str { self.temp_str(a, pcu)? } else { self.temp_int(a, pcu)? };
                let src = if is_str { self.temp_str(b, pcu)? } else { self.temp_int(b, pcu)? };
                let expr = self.b.var_expr(src);
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr },
                });
            }
            6..=10 => {
                let kind = match op {
                    6 => EXPR_ADD,
                    7 => EXPR_SUB,
                    8 => EXPR_MUL,
                    9 => EXPR_DIV,
                    _ => EXPR_MOD,
                };
                let dst = self.temp_int(a, pcu)?;
                let le = self.b.var_expr(self.temp_int(b, pcu)?);
                let re = self.b.var_expr(self.temp_int(c, pcu)?);
                let expr = self.b.binary(kind, le, re);
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr },
                });
            }
            11 => {
                let dst = self.temp_int(a, pcu)?;
                let inner = self.b.var_expr(self.temp_int(b, pcu)?);
                let expr = self.b.unary(EXPR_NEG, inner);
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr },
                });
            }
            12..=17 => {
                let kind = match op {
                    12 => EXPR_EQ,
                    13 => EXPR_NE,
                    14 => EXPR_LT,
                    15 => EXPR_LE,
                    16 => EXPR_GT,
                    _ => EXPR_GE,
                };
                let dst = self.temp_int(a, pcu)?;
                let le = self.b.var_expr(self.temp_int(b, pcu)?);
                let re = self.b.var_expr(self.temp_int(c, pcu)?);
                let expr = self.b.binary(kind, le, re);
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr },
                });
            }
            18 => {
                let dst = self.temp_int(a, pcu)?;
                let inner = self.b.var_expr(self.temp_int(b, pcu)?);
                let expr = self.b.unary(EXPR_NOT, inner);
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr },
                });
            }
            19 => {
                // _JUMP a: pc = pc + 1 + a
                let t = rel_target(a as i64)?;
                out.push(PendingStmt {
                    op: OP_JUMP,
                    site: PendingSite::Jump { target: t },
                });
            }
            20 => {
                // _JUMP_IF_FALSE a,b: if getInt(a) == 0 pc = pc + 1 + b
                let expr = self.b.var_expr(self.temp_int(a, pcu)?);
                let t = rel_target(b as i64)?;
                out.push(PendingStmt {
                    op: OP_JUMP_IF_FALSE,
                    site: PendingSite::JumpIfFalse { expr, target: t },
                });
            }
            21 => {
                // _JUMP_IF_TRUE a,b: if getInt(a) != 0 pc = pc + 1 + b
                let v = self.b.var_expr(self.temp_int(a, pcu)?);
                let not = self.b.unary(EXPR_NOT, v);
                let t = rel_target(b as i64)?;
                out.push(PendingStmt {
                    op: OP_JUMP_IF_FALSE,
                    site: PendingSite::JumpIfFalse { expr: not, target: t },
                });
                out.push(PendingStmt {
                    op: OP_JUMP,
                    site: PendingSite::Jump { target: pcu + 1 },
                });
            }
            22 => {
                // _CALL a=fn index, b=argc|flags, c=ret dst slot (-1 = NONE)
                if a < 0 || a as usize >= prog.functions.len() {
                    return invalid(pcu, format!("_CALL callee index {a} out of range ({})", prog.functions.len()));
                }
                let argc_raw = (b as i64) & 0x07FF_FFFF;
                let flags = (b as i64) & !0x07FF_FFFF;
                if flags != 0 {
                    return unsupported(pcu, format!("_CALL flags 0x{:x} (TRY/JUMP/STR_RET/CALLF/DIRECT) not mapped in M0 runtime", flags));
                }
                if argc_raw < 0 || argc_raw > u16::MAX as i64 {
                    return unsupported(pcu, format!("_CALL argument count {argc_raw} out of range"));
                }
                let argc = argc_raw as u32;
                let dst = if c == -1 {
                    NO_DST
                } else {
                    let v = self.temp_int(c, pcu)?;
                    match v {
                        VarRef::LocalInt(i) => i,
                        _ => unreachable!(),
                    }
                };
                // 实参表达式：按 position 顺序，取 call_args 元数据给出的调用方槽（bucket）。
                let mut specs: Vec<Option<&program::CallArg<'a>>> = vec![None; argc as usize];
                let sites = self.call_args;
                let mut meta_found: Option<&program::CallSite<'a>> = None;
                for site in sites {
                    if site.pc == pcu {
                        meta_found = Some(site);
                        break;
                    }
                }
                if let Some(site) = meta_found {
                    for ca in &site.args {
                        if ca.position < argc {
                            if specs[ca.position as usize].is_some() {
                                return invalid(pcu, format!("duplicate call arg position {}", ca.position));
                            }
                            specs[ca.position as usize] = Some(ca);
                        }
                    }
                }
                let mut first: Option<ExprIdx> = None;
                for (pos, spec) in specs.iter().enumerate() {
                    let var = match spec {
                        Some(ca) => {
                            if !ca.present {
                                return unsupported(pcu, format!("_CALL omitted/default arg at position {pos}"));
                            }
                            if ca.is_float || ca.name.is_some() {
                                return unsupported(pcu, format!("_CALL float/named arg at position {pos}"));
                            }
                            if ca.bucket > i32::MAX as u32 {
                                return invalid(pcu, format!("_CALL bucket {} too large", ca.bucket));
                            }
                            if ca.is_str {
                                self.temp_str(ca.bucket as i32, pcu)?
                            } else {
                                self.temp_int(ca.bucket as i32, pcu)?
                            }
                        }
                        None => {
                            if meta_found.is_some() {
                                return unsupported(pcu, format!("_CALL metadata missing arg position {pos} of {argc}"));
                            }
                            // M0 fallback (no call_args segment): positional int temps.
                            self.temp_int(pos as i32, pcu)?
                        }
                    };
                    let e = self.b.var_expr(var);
                    match first {
                        None => first = Some(e),
                        Some(f) => {
                            if e != f + (pos as u32) {
                                return invalid(pcu, "_CALL argument expressions are not contiguous");
                            }
                        }
                    }
                }
                let arg_start = match first {
                    Some(f) => {
                        if f > u16::MAX as u32 {
                            return unsupported(pcu, format!("expression pool index {f} exceeds u16 arg_start range"));
                        }
                        f as u16
                    }
                    None => 0,
                };
                out.push(PendingStmt {
                    op: OP_CALL,
                    site: PendingSite::Call {
                        callee: a as u32,
                        arg_start,
                        arg_len: argc as u16,
                        dst,
                    },
                });
            }
            23 => {
                // _RET a: a == NONE -> 0 else getInt(a)
                let expr = if a == -1 {
                    self.b.int_const(0)
                } else {
                    self.b.var_expr(self.temp_int(a, pcu)?)
                };
                out.push(PendingStmt {
                    op: OP_RETURN,
                    site: PendingSite::Return { expr },
                });
            }
            24 => {
                let e = self.b.var_expr(self.temp_int(a, pcu)?);
                out.push(PendingStmt {
                    op: OP_PRINTV,
                    site: PendingSite::PrintValue { expr: e, newline: (b & 1) != 0 },
                });
            }
            25 => {
                let e = self.b.var_expr(self.temp_str(a, pcu)?);
                out.push(PendingStmt {
                    op: OP_PRINTV,
                    site: PendingSite::PrintValue { expr: e, newline: (b & 1) != 0 },
                });
            }
            26 => {
                let s = prog
                    .strings
                    .get(a as usize)
                    .ok_or_else(|| AdapterError::Invalid { pc: pcu, what: format!("string pool index {a} out of range") })?;
                let form = self.b.literal_form(s.as_ref());
                out.push(PendingStmt {
                    op: OP_PRINT,
                    site: PendingSite::Print { form, newline: (b & 1) != 0 },
                });
            }
            27 => {
                let expr = self.lower_expr_root(a as u32, pcu)?;
                let dst = self.temp_int(b, pcu)?;
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr },
                });
            }
            28 => {
                let expr = self.lower_expr_root(a as u32, pcu)?;
                let dst = self.temp_str(b, pcu)?;
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr },
                });
            }
            246 => {
                // _EVAL_INT_JZ a=expr root, b=slot, c=rel
                let expr = self.lower_expr_root(a as u32, pcu)?;
                let dst = self.temp_int(b, pcu)?;
                out.push(PendingStmt {
                    op: OP_ASSIGN,
                    site: PendingSite::Assign { dst, expr },
                });
                let cond = self.b.var_expr(dst);
                let t = rel_target(c as i64)?;
                out.push(PendingStmt {
                    op: OP_JUMP_IF_FALSE,
                    site: PendingSite::JumpIfFalse { expr: cond, target: t },
                });
            }
            247 => {
                // _LT_JZ a,b,c: if getInt(a) < getInt(b) fallthrough else jump
                let le = self.b.var_expr(self.temp_int(a, pcu)?);
                let re = self.b.var_expr(self.temp_int(b, pcu)?);
                let cmp = self.b.binary(EXPR_LT, le, re);
                let t = rel_target(c as i64)?;
                // exec `JumpIfFalse` 在表达式为假时跳转；Kotlin `_LT_JZ` 在 a<b 时落下一 pc，
                // 否则跳 pc+1+c —— 所以直接传 `a<b`，不能取反。
                out.push(PendingStmt {
                    op: OP_JUMP_IF_FALSE,
                    site: PendingSite::JumpIfFalse { expr: cmp, target: t },
                });
            }
            248 => {
                // _GT_JZ a,b,c: if getInt(a) > getInt(b) fallthrough else jump
                let le = self.b.var_expr(self.temp_int(a, pcu)?);
                let re = self.b.var_expr(self.temp_int(b, pcu)?);
                let cmp = self.b.binary(EXPR_GT, le, re);
                let t = rel_target(c as i64)?;
                out.push(PendingStmt {
                    op: OP_JUMP_IF_FALSE,
                    site: PendingSite::JumpIfFalse { expr: cmp, target: t },
                });
            }
            29..=197 => {
                let stmts = self.lower_stmt(a as u32, pcu)?;
                out.extend(stmts);
            }
            other => {
                return unsupported(pcu, format!("instruction opcode {other} at pc {pc} not mapped in M0 runtime"));
            }
        }
        Ok(out)
    }
}

fn lower_program<'a>(
    prog: &'a Program<'a>,
    call_args: &'a [program::CallSite<'a>],
    image_funcs: Option<&'a [eratw_vm_ir::FuncMeta]>,
    meta: Option<&'a BootMeta>,
) -> Result<FlatImage, AdapterError> {
    let code_len_usize = prog.code.len();
    if code_len_usize > u32::MAX as usize {
        return invalid(0, "code length exceeds u32");
    }
    let code_len = code_len_usize as u32;

    // 预扫描：局部量 / RESULT / COUNT 静态下标与 RETURN 元数。
    let mut scan = Scan::default();
    let epool: &[ExprNode] = match prog.exprs.as_ref() {
        Some(ep) => {
            scan_nodes(&ep.nodes, &mut scan);
            ep.nodes.as_slice()
        }
        None => &[],
    };
    let (sarena, sstr): (&[ExprNode], &[String]) = match prog.stmts.as_ref() {
        Some(sp) => {
            scan_nodes(&sp.nodes, &mut scan);
            for st in &sp.stmts {
                if let StmtBody::Returns(v) = &st.body {
                    scan.max_return = scan.max_return.max(v.len() as u32);
                }
            }
            (sp.nodes.as_slice(), sp.strings.as_slice())
        }
        None => (&[], &[]),
    };

    let tbase = if scan.any_local {
        scan.max_local.checked_add(1).ok_or_else(|| AdapterError::Invalid { pc: 0, what: "local index overflow".into() })?
    } else {
        0
    };
    let mut entries: Vec<u32> = Vec::with_capacity(prog.functions.len());
    for f in &prog.functions {
        if f.entry_pc < 0 || f.entry_pc as usize > code_len_usize {
            return invalid(
                0,
                format!(
                    "function `{}` entry_pc {} out of range 0..={code_len}",
                    f.name, f.entry_pc
                ),
            );
        }
        entries.push(f.entry_pc as u32);
    }
    let ends: Vec<u32> = entries
        .iter()
        .map(|&ep| {
            entries
                .iter()
                .copied()
                .filter(|&e| e > ep)
                .min()
                .unwrap_or(code_len)
        })
        .collect();
    let mut pc_owner = vec![u32::MAX; code_len_usize];
    for (fi, (&ep, &end)) in entries.iter().zip(ends.iter()).enumerate() {
        for owner in &mut pc_owner[ep as usize..end as usize] {
            if *owner != u32::MAX {
                return invalid(
                    ep,
                    format!("function `{}` overlaps function[{}] entry pc {ep}", prog.functions[fi].name, *owner),
                );
            }
            *owner = fi as u32;
        }
    }
    let empty_plan = PrivatePlan {
        by_func: vec![HashMap::new(); prog.functions.len()],
        dyn_int: vec![0; prog.functions.len()],
        dyn_str: vec![0; prog.functions.len()],
        static_int: 0,
        static_str: 0,
    };
    let result_slots = scan.max_result.saturating_add(1).max(scan.max_return).max(1);
    let count_base = result_slots;
    let count_slots = if scan.any_count { scan.max_count.saturating_add(1) } else { 0 };
    let base_global_int = count_base
        .checked_add(count_slots)
        .ok_or_else(|| AdapterError::Invalid { pc: 0, what: "global slot count overflow".into() })?;
    let private_owned;
    let private: &PrivatePlan = match meta {
        Some(m) => {
            private_owned = build_private_plan(prog, m, tbase, base_global_int, 0)?;
            &private_owned
        }
        None => &empty_plan,
    };
    let global_int = base_global_int
        .checked_add(private.static_int)
        .ok_or_else(|| AdapterError::Invalid { pc: 0, what: "static private global slot count overflow".into() })?;

    let mut lower = Lower {
        prog,
        call_args,
        b: ProgramBuilder::new(),
        epool,
        sarena,
        sstr,
        tbase,
        result_slots,
        count_base,
        code_len,
        private,
        pc_owner: &pc_owner,
    };

    // 先降级每条 erbc 指令，再按 base 映射物化跳转。
    let mut pending: Vec<Vec<PendingStmt>> = Vec::with_capacity(code_len_usize);
    for pc in 0..code_len_usize {
        pending.push(lower.lower_pc(pc)?);
    }
    let mut base: Vec<u32> = vec![0; code_len_usize + 1];
    let mut total: u64 = 0;
    for pc in 0..code_len_usize {
        base[pc] = u32::try_from(total).map_err(|_| AdapterError::Invalid { pc: pc as u32, what: "exec statement count overflow".into() })?;
        total += pending[pc].len() as u64;
    }
    base[code_len_usize] = u32::try_from(total).map_err(|_| AdapterError::Invalid { pc: code_len, what: "exec statement count overflow".into() })?;

    let resolve_target = |target: u32, pc: u32| -> Result<StmtIdx, AdapterError> {
        base.get(target as usize)
            .copied()
            .ok_or_else(|| AdapterError::Invalid { pc, what: format!("jump target pc {target} out of range 0..={code_len}") })
    };

    let mut emitted: u32 = 0;
    for pc in 0..code_len_usize {
        let pcu = pc as u32;
        for ps in &pending[pc] {
            let site = match &ps.site {
                PendingSite::None => Site::None,
                PendingSite::Assign { dst, expr } => Site::Assign { dst: dst.clone(), expr: *expr },
                PendingSite::Jump { target } => Site::Jump { target: resolve_target(*target, pcu)? },
                PendingSite::JumpIfFalse { expr, target } => Site::JumpIfFalse { expr: *expr, target: resolve_target(*target, pcu)? },
                PendingSite::Call { callee, arg_start, arg_len, dst } => Site::Call {
                    callee: *callee,
                    arg_start: *arg_start,
                    arg_len: *arg_len,
                    dst: *dst,
                },
                PendingSite::Return { expr } => Site::Return { expr: *expr },
                PendingSite::Print { form, newline } => Site::Print { form: *form, newline: *newline },
                PendingSite::PrintValue { expr, newline } => Site::PrintValue { expr: *expr, newline: *newline },
            };
            let idx = lower.b.add_stmt(ps.op, site);
            if idx != emitted {
                return invalid(pcu, format!("exec statement index drift: got {idx}, expected {emitted}"));
            }
            emitted += 1;
        }
    }
    // 兜底哨兵：任何跳转/落到 code_len 的路径返回 0（exec 要求跳转目标 < stmt_count）。
    let sentinel = lower.b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    if sentinel != emitted {
        return invalid(code_len, format!("sentinel index drift: got {sentinel}, expected {emitted}"));
    }

    // 函数表。
    for (fi, f) in prog.functions.iter().enumerate() {
        let ep = entries[fi];
        let end_pc = ends[fi];
        let mut arg_int = 0u32;
        let mut arg_str = 0u32;
        let (param_names, declared_count): (Vec<&str>, usize) = match image_funcs {
            Some(funcs) => {
                let im = funcs.get(fi).ok_or_else(|| AdapterError::ImageMismatch(format!(
                    "function[{fi}] missing from image functions (len {})",
                    funcs.len()
                )))?;
                (
                    im.param_names.iter().map(String::as_str).collect(),
                    im.param_count(),
                )
            }
            None => (
                f.param_names.iter().map(|p| p.as_ref()).collect(),
                f.arity.max(0) as usize,
            ),
        };
        for p in &param_names {
            if *p == "ARG" || p.starts_with("ARG:") {
                arg_int += 1;
            } else if *p == "ARGS" || p.starts_with("ARGS:") {
                arg_str += 1;
            } else {
                return unsupported(
                    ep,
                    format!("parameter `{p}` of function `{}` cannot be bound in M0 (only positional ARG/ARGS)", f.name),
                );
            }
        }
        if declared_count != (arg_int + arg_str) as usize {
            return invalid(
                ep,
                format!(
                    "function `{}` declared param_count {declared_count} disagrees with params int={arg_int} str={arg_str}",
                    f.name
                ),
            );
        }
        if f.arity < 0 {
            return unsupported(ep, format!("function `{}` negative arity {} (varargs) not mapped in M0", f.name, f.arity));
        }
        if f.slot_count < 0 {
            return invalid(ep, format!("function `{}` negative slot_count {}", f.name, f.slot_count));
        }
        let temp_slots = tbase
            .checked_add(f.slot_count as u32)
            .ok_or_else(|| AdapterError::Invalid { pc: ep, what: format!("function `{}` local slot count overflow", f.name) })?;
        let local_int = temp_slots
            .checked_add(private.dyn_int[fi])
            .ok_or_else(|| AdapterError::Invalid { pc: ep, what: format!("function `{}` private INT slot count overflow", f.name) })?;
        let local_str = temp_slots
            .checked_add(private.dyn_str[fi])
            .ok_or_else(|| AdapterError::Invalid { pc: ep, what: format!("function `{}` private STR slot count overflow", f.name) })?;
        lower.b.add_func(FuncMeta {
            name: f.name.to_string(),
            entry: base[ep as usize],
            end: base[end_pc as usize],
            local_int,
            local_str,
            arg_int,
            arg_str,
            int_required: arg_int,
            str_required: arg_str,
            int_defaults: Vec::new(),
            str_defaults: Vec::new(),
        });
    }

    lower.b.globals(global_int, private.static_str);
    lower.b.set_block_blocks(1);
    lower.b.finish().map_err(AdapterError::Finish)
}

/// 便捷函数：直接创建一个 `KernelExec<AdaptedImage>`。
pub fn kernel_from_dir(dir: &Path) -> Result<KernelExec<AdaptedImage>, AdapterError> {
    let image = AdaptedImage::open(dir)?;
    Ok(KernelExec::new(image, eratw_vm_exec::ExecConfig::default()))
}

/// 返回默认 fixture 根（`eratw-android/fixtures`）：`CARGO_MANIFEST_DIR/../../fixtures`。
pub fn default_fixtures_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../fixtures")
}

#[cfg(test)]
mod tests {
    use std::borrow::Cow;

    use eratw_vm_exec::Site;
    use eratw_vm_ir::program::{Arg, ArgBody, FuncInfo, Inst, Stmt, StmtPool};
    use eratw_vm_ir::{PrivateDim, PrivateDimSpec};

    use super::*;

    fn program_with_private_ref(name: &str, index: i64) -> Program<'static> {
        let nodes = vec![
            ExprNode::IntLiteral { value: index, line: -1, col: -1 },
            ExprNode::VarRef {
                name: name.into(),
                sub_key: None,
                operand_type: 0,
                is_no_arg: false,
                is_const: false,
                indices: vec![0],
                line: -1,
                col: -1,
            },
            ExprNode::IntLiteral { value: 7, line: -1, col: -1 },
        ];
        let stmt = Stmt {
            tag: 4,
            line: 0,
            raw: 0,
            code: 0,
            body: StmtBody::Assign { dest: 1, op: 0 },
            arg: Some(Arg {
                tag: 36,
                is_const: false,
                konst: None,
                body: ArgBody::Set { dest: 1, term: 2, add_const: 0 },
            }),
        };
        Program {
            version: 1,
            strings: Vec::new(),
            constants: Vec::new(),
            exprs: None,
            stmts: Some(StmtPool {
                strings: vec!["ASSIGNMENT".into()],
                nodes,
                stmts: vec![stmt],
            }),
            functions: vec![FuncInfo {
                name: Cow::Borrowed("PRIVATE_FN"),
                entry_pc: 0,
                arity: 0,
                slot_count: 2,
                labels: Vec::new(),
                param_names: Vec::new(),
            }],
            entry_function: 0,
            global_slots: 0,
            code: vec![Inst::new(29, 0, 0, -1)],
            lines: None,
            call_args: Vec::new(),
        }
    }

    fn private_dim(name: &str, spec: PrivateDimSpec) -> PrivateDim {
        PrivateDim {
            function_key: "PRIVATE_FN".into(),
            name: name.into(),
            spec,
        }
    }

    fn int_spec() -> PrivateDimSpec {
        PrivateDimSpec {
            is_private: true,
            dims: Some(vec![1]),
            ..PrivateDimSpec::default()
        }
    }

    #[test]
    fn dynamic_private_array_maps_to_function_frame_slot() {
        let prog = program_with_private_ref("LOCAL_MAP", 0);
        let meta = BootMeta {
            private_dims: vec![private_dim("LOCAL_MAP", int_spec())],
            ..BootMeta::default()
        };
        let flat = lower_program(&prog, &[], None, Some(&meta)).expect("lower private dynamic");
        let func = flat.func(0);
        assert_eq!(func.local_int, 3, "tbase 0 + slot_count 2 + LOCAL_MAP len 1");
        assert_eq!(func.local_str, 2, "dynamic INT private does not grow STR locals");
        assert_eq!(flat.global_counts(), (1, 0), "only RESULT[0] is global");
        match flat.site(0) {
            Site::Assign { dst, .. } => assert_eq!(dst, VarRef::LocalInt(2)),
            other => panic!("unexpected site {other:?}"),
        }
    }

    #[test]
    fn static_private_array_allocates_after_result_and_count_globals() {
        let prog = program_with_private_ref("TALKER", 1);
        let meta = BootMeta {
            private_dims: vec![private_dim(
                "TALKER",
                PrivateDimSpec {
                    is_private: true,
                    is_static: true,
                    dims: Some(vec![2]),
                    ..PrivateDimSpec::default()
                },
            )],
            ..BootMeta::default()
        };
        let flat = lower_program(&prog, &[], None, Some(&meta)).expect("lower private static");
        let func = flat.func(0);
        assert_eq!(func.local_int, 2, "static private does not grow function locals");
        assert_eq!(flat.global_counts(), (3, 0), "RESULT[0] + TALKER[0..2]");
        match flat.site(0) {
            Site::Assign { dst, .. } => assert_eq!(dst, VarRef::GlobalInt(2)),
            other => panic!("unexpected site {other:?}"),
        }
    }

    #[test]
    fn unsupported_private_metadata_fails_only_when_referenced() {
        let prog = program_with_private_ref("LOCAL_MAP", 0);
        let unused_ref = private_dim(
            "UNUSED_REF",
            PrivateDimSpec {
                is_private: true,
                is_ref: true,
                dims: Some(vec![1]),
                ..PrivateDimSpec::default()
            },
        );
        let meta = BootMeta {
            private_dims: vec![private_dim("LOCAL_MAP", int_spec()), unused_ref],
            ..BootMeta::default()
        };
        lower_program(&prog, &[], None, Some(&meta)).expect("unreferenced REF metadata must not block");

        let prog_ref = program_with_private_ref("UNUSED_REF", 0);
        match lower_program(&prog_ref, &[], None, Some(&meta)) {
            Err(AdapterError::Unsupported { pc, what }) => {
                assert_eq!(pc, 0);
                assert!(what.contains("UNUSED_REF") && what.contains("REF private variable"), "{what}");
            }
            other => panic!("expected Unsupported, got {other:?}"),
        }

        let meta_init = BootMeta {
            private_dims: vec![private_dim(
                "LOCAL_MAP",
                PrivateDimSpec {
                    defaults_int: Some(vec![5]),
                    ..int_spec()
                },
            )],
            ..BootMeta::default()
        };
        let prog_init = program_with_private_ref("LOCAL_MAP", 0);
        match lower_program(&prog_init, &[], None, Some(&meta_init)) {
            Err(AdapterError::Unsupported { pc, what }) => {
                assert_eq!(pc, 0);
                assert!(what.contains("non-zero INT initializer"), "{what}");
            }
            other => panic!("expected Unsupported for non-zero default, got {other:?}"),
        }
    }
}
