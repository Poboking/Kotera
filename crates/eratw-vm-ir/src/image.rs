//! `ProgramImage`：erbc v2 只读程序映像（容器校验 + 串池 UTF-16 arena + 侧车
//! `.stmt.idx` + `BootMeta` + 函数表 + 语句块重建）。
//!
//! 装载语义（契约 §2.4 / §4.3 / F2）：
//! - 磁盘格式只读：`program.erbc`（v1|v2 容器）、`program.meta`（text v3）、
//!   `program.stmt.idx`（ERSTMT01 v1|v2 侧车）。缺侧车回退顺序扫描记录区。
//! - 装载期拒收面 = `container::parse`（magic/版本/段数/偏移）+
//!   段边界（`section_range`）+ 各段解码器 + `.stmt.idx` 头/偏移/`recordBytes`/
//!   CRC32 校验 + `.meta` 严格表解析；失败一律 `LoadError`，无静默跳过。
//! - `ProgramStrings` 一次性把段 0 UTF-8 串池解码成 UTF-16 扁平 arena（常驻）。
//! - 语句池不在开窗时全量物化：保留 erbc 字节 + 记录区偏移表，`build_block`
//!   按全局 32 位 pc 区间逐条解出语句记录并织成 `Block` SoA（`FlatStmt` 副本）。
//! - 表达式/常量/指令段：M0 需要字段照解（constants/code/lines）。表达式节点池与
//!   块内 `Block.nodes` 属 M1（exec 表达式求值）窗口，M0 保持为空；
//!   `FlatStmtSource::body_extra/arg_extra` 返回空切片（逐语句 extra 已进
//!   `Block.payload`，跨语句共享视图待 M1 窗口 API）。
//! - 原始字节/解码视图：`raw_bytes()` 零拷贝借出 open 时读入并常驻的 `raw`；
//!   `param_names` 在装载期从段 8 填充进 `FuncMeta`；`call_args()`/`decoded()` 按需解码，
//!   不新增常驻副本（借用生命周期绑 `&self`）。

use std::collections::HashMap;
use std::fs;
use std::path::Path;

use crate::block::{Block, FlatStmt, FlatStmtSource};
use crate::builder::BlockBuilder;
use crate::container::{self, ContainerHeader};
use crate::error::{LoadError, Lookup};
use crate::meta::{self, BootMeta};
use crate::program::{self, Arg, CallSite, CaseItem, ExprNode, Inst, Program, Stmt, StmtBody};
use crate::stmtidx::StmtIdx;
use crate::strings::ProgramStrings;

/// 默认块粒度（语句/块）。
pub const BLOCK_STMTS: u32 = 4096;
/// 默认块窗容量（块）。
pub const DEFAULT_MAX_BLOCKS: u32 = 8;

/// 装载选项（0 = 默认值）。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub struct LoadOptions {
    /// 0 = 默认 8。
    pub window_max_blocks: u32,
    /// 0 = 默认 4096。
    pub block_stmts: u32,
}

impl LoadOptions {
    pub fn resolved_max_blocks(&self) -> u32 {
        if self.window_max_blocks == 0 {
            DEFAULT_MAX_BLOCKS
        } else {
            self.window_max_blocks
        }
    }
    pub fn resolved_block_stmts(&self) -> u32 {
        if self.block_stmts == 0 {
            BLOCK_STMTS
        } else {
            self.block_stmts
        }
    }
}

/// 函数号（erbc 段 4 函数表下标）。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct FuncId(pub u32);

/// 函数元数据（erbc 段 4 解码后的 owned 形态）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FuncMeta {
    pub index: u32,
    pub name: String,
    pub entry_pc: i32,
    pub arity: i32,
    pub slot_count: i32,
    pub labels: Vec<(String, i32)>,
    pub param_names: Vec<String>,
}

impl FuncMeta {
    /// 声明形参个数（= `arity`，erbc 函数表口径；`param_names` 是 v2 段 8 的名字表，
    /// 无段 8/未带名时为空）。与 decoded `FuncInfo.arity` 同源同值。
    pub fn param_count(&self) -> usize {
        self.arity.max(0) as usize
    }
}

/// 映像常驻统计（给 `KernelStats` 填字段）。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub struct ProgramStats {
    pub mapped_program_bytes: u64,
    pub program_strings_bytes: u64,
    pub program_strings_count: u32,
    pub functions: u32,
    pub stmts: u32,
    pub code_insts: u32,
    pub meta_bytes: u64,
    pub stmt_idx_bytes: u64,
}

/// 句柄：`stmts` 里第 i 条语句的语句池局部 `code` 名（当 `ProgramImage` 可解释时）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct StmtSummary {
    pub pc: u32,
    pub tag: u8,
    pub line: i32,
    pub raw: u32,
    pub code: u32,
}

/// 只读程序映像。
pub struct ProgramImage {
    raw: Vec<u8>,
    header: ContainerHeader,
    strings: ProgramStrings,
    meta: BootMeta,
    stmt_idx: StmtIdx,
    block_stmts: u32,
    max_blocks: u32,
    functions: Vec<FuncMeta>,
    func_index: HashMap<String, Vec<u32>>,
    entry_function: u32,
    global_slots: u32,
    code: Vec<Inst>,
    lines: Vec<i32>,
    constants: Vec<i64>,
    stmt_local_strings: Vec<String>,
    stmt_section_off: usize,
    stmt_records_off: usize,
    stmt_records_len: usize,
    stmt_count: u32,
    stats: ProgramStats,
}

fn read_file(path: &Path) -> Result<Vec<u8>, LoadError> {
    fs::read(path).map_err(|e| LoadError::Io(format!("{}: {e}", path.display())))
}

impl ProgramImage {
    /// 打开四件套中的 `program.erbc` + `program.meta` + `program.stmt.idx`
    /// （`stmt_idx` 不存在时回退顺序扫描记录区）。
    pub fn open(
        erbc: &Path,
        meta_path: &Path,
        stmt_idx_path: &Path,
        opts: &LoadOptions,
    ) -> Result<Self, LoadError> {
        let raw = read_file(erbc)?;
        let header = container::parse(&raw).map_err(|e| LoadError::Format(container::message_of(&e)))?;
        let version = header.version;
        if version != 1 && version != 2 {
            return Err(LoadError::UnsupportedVersion { got: version, expected: "1|2" });
        }
        let scount = header.section_count as usize;
        let expected = if version == 1 {
            container::SECTION_COUNT_V1
        } else {
            container::SECTION_COUNT_V2
        };
        if scount != expected {
            return Err(LoadError::Format(format!(
                "段数 {scount} 与容器版本 v{version} 不一致（期望 {expected}）"
            )));
        }
        let section = |s: usize| -> Result<Option<&[u8]>, LoadError> {
            if !header.is_present(s) {
                return Ok(None);
            }
            let (from, to) = header
                .section_range(s, raw.len())
                .map_err(|e| LoadError::Format(container::message_of(&e)))?;
            Ok(Some(&raw[from..to]))
        };

        // 段 0：UTF-8 串池 → UTF-16 扁平 arena。
        let strings = match section(container::SECTION_STRINGS)? {
            Some(b) => ProgramStrings::decode_section(b)
                .map_err(|e| LoadError::Format(format!("段 0：{e}")))?,
            None => ProgramStrings::default(),
        };

        // 段 1：整数常量。
        let constants = match section(container::SECTION_CONSTANTS)? {
            Some(b) => program::decode_constants_raw(b)
                .map_err(|e| LoadError::Format(format!("段 1：{e}")))?,
            None => Vec::new(),
        };

        // 段 4：函数表（必需）。
        let func_body = section(container::SECTION_FUNCTIONS)?
            .ok_or_else(|| LoadError::Format("容器缺段 4（函数表）".to_string()))?;
        let (raw_funcs, entry_function, global_slots) = program::decode_functions_raw(func_body)
            .map_err(|e| LoadError::Format(format!("段 4：{e}")))?;
        let mut functions = Vec::with_capacity(raw_funcs.len());
        let mut func_index: HashMap<String, Vec<u32>> = HashMap::with_capacity(raw_funcs.len());
        for (i, f) in raw_funcs.iter().enumerate() {
            let name = f.name.to_string();
            // 函数名重复即拒（与 Program::decode 的 validate_functions 同判据）。
            if func_index.contains_key(&name) {
                return Err(LoadError::Format(format!("函数重复声明: {name}")));
            }
            let entry_pc = f.entry_pc;
            if entry_pc < 0 {
                return Err(LoadError::Format(format!("函数 {name} 的 entryPc={entry_pc} 为负")));
            }
            if f.arity < 0 || f.slot_count < 0 {
                return Err(LoadError::Format(format!(
                    "函数 {name} 的 arity/slotCount 为负: {}/{}",
                    f.arity, f.slot_count
                )));
            }
            func_index.insert(name.clone(), vec![i as u32]);
            functions.push(FuncMeta {
                index: i as u32,
                name,
                entry_pc,
                arity: f.arity,
                slot_count: f.slot_count,
                labels: f.labels.iter().map(|(n, pc)| (n.to_string(), *pc)).collect(),
                param_names: f.param_names.iter().map(|n| n.to_string()).collect(),
            });
        }

        // 段 8：形参名表（v2 可选；与 Program::decode 同判据：条数必须等于函数表条数）。
        if let Some(param_body) = section(container::SECTION_PARAM_NAMES)? {
            let names = program::decode_param_names_raw(param_body)
                .map_err(|e| LoadError::Format(format!("段 8：{e}")))?;
            if names.len() != functions.len() {
                return Err(LoadError::Format(format!(
                    "段 8 函数条数({})与段 4 函数表({})不符",
                    names.len(),
                    functions.len()
                )));
            }
            for (f, n) in functions.iter_mut().zip(names) {
                f.param_names = n.into_iter().map(|s| s.into_owned()).collect();
            }
        }

        // 段 5：指令流（必需）。
        let code_body = section(container::SECTION_CODE)?
            .ok_or_else(|| LoadError::Format("容器缺段 5（指令流）".to_string()))?;
        let code = program::decode_code_raw(code_body)
            .map_err(|e| LoadError::Format(format!("段 5：{e}")))?;
        // entryPc 必须落在指令流内（与 Program::decode 一致）。
        let pc_len = code.len();
        if !functions.is_empty() && (entry_function as usize) >= functions.len() {
            return Err(LoadError::Format(format!(
                "entryFunction={entry_function} 越界（函数表 {} 个）",
                functions.len()
            )));
        }
        for f in &functions {
            if f.entry_pc as usize >= pc_len {
                return Err(LoadError::Format(format!(
                    "函数 {} 的 entryPc={} 越界（本段 pc 区间 [0, {pc_len})",
                    f.name, f.entry_pc
                )));
            }
        }

        // 段 6：行号表（可选）。
        let lines = match section(container::SECTION_LINES)? {
            Some(b) => program::decode_lines_raw(b)
                .map_err(|e| LoadError::Format(format!("段 6：{e}")))?,
            None => Vec::new(),
        };

        // 段 7：调用点实参表（v2 可选）。装载期做一次解码 + 与 `Program::decode` 共用判据的
        // 校验（坏段 7 在 open 即拒，不让 `ProgramImage::open` 成功而 `decoded()` 失败）；
        // 解码结果不常驻（原始字节已在 `raw` 里；`call_args()` 按需再解，零常驻副本）。
        if let Some(ca_body) = section(container::SECTION_CALL_ARGS)? {
            let sites = program::decode_call_args_raw(ca_body)
                .map_err(|e| LoadError::Format(format!("段 7：{e}")))?;
            program::validate_call_args_sites(&sites, code.len())
                .map_err(|e| LoadError::Format(format!("段 7：{e}")))?;
        }

        // 段 3：语句池（M0 只保留头部 + 记录区定位；语句按块解）。
        let mut stmt_local_strings = Vec::new();
        let mut stmt_count: u32 = 0;
        let mut stmt_records_off = 0usize;
        let mut stmt_records_len = 0usize;
        let stmt_section_off;
        let stmt_idx_owned;
        match section(container::SECTION_STATEMENTS)? {
            Some(body) => {
                stmt_section_off = (body.as_ptr() as usize) - (raw.as_ptr() as usize);
                let (node_count, declared_count, local_strings, after_strings) =
                    program::stmt_section_head(body)
                        .map_err(|e| LoadError::Format(format!("段 3 头部：{e}")))?;
                stmt_local_strings = local_strings;
                let idx_bytes_read = match fs::read(stmt_idx_path) {
                    Ok(b) => Some(b),
                    Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
                    Err(e) => {
                        return Err(LoadError::Io(format!("{}: {e}", stmt_idx_path.display())));
                    }
                };
                if let Some(idx_bytes) = idx_bytes_read.as_ref() {
                    let idx = StmtIdx::parse(idx_bytes)
                        .map_err(|e| LoadError::StmtIdx(format!("{}: {e}", stmt_idx_path.display())))?;
                    if idx.len() as usize != declared_count {
                        return Err(LoadError::StmtIdx(format!(
                            "侧车语句数 {} 与段 3 声明 {declared_count} 不符",
                            idx.len()
                        )));
                    }
                    let rec_len = idx.record_bytes as usize;
                    if rec_len > body.len() {
                        return Err(LoadError::StmtIdx(format!(
                            "侧车 recordBytes={rec_len} 大于段 3 正文长度 {}",
                            body.len()
                        )));
                    }
                    let rec_off = body.len() - rec_len;
                    // v2 侧车带 CRC32：覆盖记录区，天然也是「记录区起点/长度」的内容级判据。
                    idx.verify_against(&body[rec_off..])
                        .map_err(|e| LoadError::StmtIdx(format!("{}: {e}", stmt_idx_path.display())))?;
                    if idx.version < 2 {
                        // v1 无 CRC：逐节点跳过节点头确认记录区起点。
                        let scanned = program::stmt_skip_nodes_to_records(body)
                            .map_err(|e| LoadError::Format(format!("段 3 节点区：{e}")))?;
                        if scanned != rec_off {
                            return Err(LoadError::StmtIdx(format!(
                                "侧车 recordBytes={rec_len} 推出的记录区起点 {rec_off} 与顺序扫描 {scanned} 不符"
                            )));
                        }
                    } else if rec_off < after_strings && node_count > 0 {
                        return Err(LoadError::StmtIdx(format!(
                            "侧车记录区起点 {rec_off} 落在段 3 头部/串表（{after_strings} B）之内"
                        )));
                    }
                    stmt_records_off = rec_off;
                    stmt_records_len = rec_len;
                    stmt_count = idx.len();
                    stmt_idx_owned = idx;
                } else {
                    // 缺侧车：先定位记录区起点（严格解析节点区），再顺序扫描所有语句。
                    let rec_off = program::stmt_skip_nodes_to_records(body)
                        .map_err(|e| LoadError::Format(format!("段 3 节点区：{e}")))?;
                    let recs = &body[rec_off..];
                    let offsets = program::stmt_scan_offsets(recs, declared_count)
                        .map_err(|e| LoadError::Format(format!("段 3 记录区：{e}")))?;
                    stmt_records_off = rec_off;
                    stmt_records_len = recs.len();
                    stmt_count = declared_count as u32;
                    stmt_idx_owned = StmtIdx::from_scanned_offsets(recs.len() as u32, offsets);
                }
            }
            None => {
                stmt_section_off = 0;
                let idx_bytes = fs::read(stmt_idx_path).map_err(|e| {
                    LoadError::Io(format!("{}: {e}", stmt_idx_path.display()))
                })?;
                let idx = StmtIdx::parse(&idx_bytes)
                    .map_err(|e| LoadError::StmtIdx(format!("{}: {e}", stmt_idx_path.display())))?;
                if idx.len() != 0 {
                    return Err(LoadError::StmtIdx(
                        "容器无段 3（语句池）但侧车语句数非 0".to_string(),
                    ));
                }
                stmt_idx_owned = idx;
            }
        }

        // 元数据侧车（text v3）。
        let meta_text = fs::read_to_string(meta_path)
            .map_err(|e| LoadError::Meta(format!("{}: {e}", meta_path.display())))?;
        let meta = meta::decode(&meta_text)
            .map_err(|e| LoadError::Meta(format!("{}: {e}", meta_path.display())))?;
        let meta_bytes = fs::metadata(meta_path).map(|m| m.len()).unwrap_or(meta_text.len() as u64);
        let stmt_idx_bytes = fs::metadata(stmt_idx_path).map(|m| m.len()).unwrap_or(0);

        let block_stmts = opts.resolved_block_stmts();
        if block_stmts == 0 {
            return Err(LoadError::Format("block_stmts 不能为 0".to_string()));
        }
        let max_blocks = opts.resolved_max_blocks();

        let stats = ProgramStats {
            mapped_program_bytes: raw.len() as u64,
            program_strings_bytes: strings.arena_bytes(),
            program_strings_count: strings.count(),
            functions: functions.len() as u32,
            stmts: stmt_count,
            code_insts: code.len() as u32,
            meta_bytes,
            stmt_idx_bytes,
        };

        Ok(ProgramImage {
            raw,
            header,
            strings,
            meta,
            stmt_idx: stmt_idx_owned,
            block_stmts,
            max_blocks,
            functions,
            func_index,
            entry_function,
            global_slots,
            code,
            lines,
            constants,
            stmt_local_strings,
            stmt_section_off,
            stmt_records_off,
            stmt_records_len,
            stmt_count,
            stats,
        })
    }

    pub fn strings(&self) -> &ProgramStrings {
        &self.strings
    }

    pub fn meta(&self) -> &BootMeta {
        &self.meta
    }

    pub fn header(&self) -> &ContainerHeader {
        &self.header
    }

    pub fn stmt_idx(&self) -> &StmtIdx {
        &self.stmt_idx
    }

    pub fn block_stmts(&self) -> u32 {
        self.block_stmts
    }

    pub fn max_blocks(&self) -> u32 {
        self.max_blocks
    }

    pub fn stats(&self) -> &ProgramStats {
        &self.stats
    }

    pub fn code(&self) -> &[Inst] {
        &self.code
    }

    pub fn lines(&self) -> &[i32] {
        &self.lines
    }

    pub fn constants(&self) -> &[i64] {
        &self.constants
    }

    pub fn functions(&self) -> &[FuncMeta] {
        &self.functions
    }

    /// 原始 `program.erbc` 字节（与 `open` 时读入的磁盘文件逐字节相同）。
    ///
    /// 生命周期绑 `&self`：`ProgramImage` 只读、`raw` 在 `open` 时一次性读入并常驻，
    /// 这里零拷贝借出、零额外常驻内存（不需要 `Arc<[u8]>`/不重复读盘）。调用方拿不到
    /// 可变引用，借用期间字节内容/地址稳定。
    pub fn raw_bytes(&self) -> &[u8] {
        &self.raw
    }

    /// decoded 只读视图：对 [`Self::raw_bytes`] 整份执行 `program::decode`。
    ///
    /// 返回的 `Program<'_>` 借自 `&self.raw`（生命周期 ≤ `&self`，无自引用）；每次调用
    /// 重新解码（零常驻副本，适合单次接线/对拍；高频调用方应自行持有返回值）。
    pub fn decoded(&self) -> Result<Program<'_>, LoadError> {
        program::decode(&self.raw).map_err(LoadError::Format)
    }

    /// 段 7 调用点实参表（`Program::call_args` 的只读视图；v1/无段 7 ⇒ 空表）。
    ///
    /// 按需从 [`Self::raw_bytes`] 的段 7 解码（`CallArg.name` 借自 `&self`，零常驻副本），
    /// 校验判据与 `Program::decode` 共用 `program::validate_call_args_sites`（pc 严格升序、
    /// 落于指令流内、实参非空、站点内 `position` 不重复）。每次调用重新解码。
    pub fn call_args(&self) -> Result<Vec<CallSite<'_>>, LoadError> {
        if !self.header.is_present(container::SECTION_CALL_ARGS) {
            return Ok(Vec::new());
        }
        let (from, to) = self
            .header
            .section_range(container::SECTION_CALL_ARGS, self.raw.len())
            .map_err(|e| LoadError::Format(container::message_of(&e)))?;
        let sites = program::decode_call_args_raw(&self.raw[from..to])
            .map_err(|e| LoadError::Format(format!("段 7：{e}")))?;
        program::validate_call_args_sites(&sites, self.code.len())
            .map_err(|e| LoadError::Format(format!("段 7：{e}")))?;
        Ok(sites)
    }

    /// 形参默认值来源：`program.meta` 的 `param-defaults` 段原样载荷
    /// （`[(函数键, 渲染后的实参 token 文本)]`，见 [`BootMeta::param_defaults`]）。
    ///
    /// 与 [`Self::meta`] 同一份数据，不造第二份表；M0 未把载荷反序列化成
    /// `int_defaults`/`str_defaults`（M1 由 exec 侧/oracle 逐项对齐后再填，见报告 TODO）。
    pub fn param_defaults(&self) -> &[(String, String)] {
        &self.meta.param_defaults
    }

    pub fn entry_function(&self) -> u32 {
        self.entry_function
    }

    pub fn global_slots(&self) -> u32 {
        self.global_slots
    }

    pub fn stmt_count(&self) -> u32 {
        self.stmt_count
    }

    pub fn block_count(&self) -> u32 {
        if self.stmt_count == 0 {
            0
        } else {
            (self.stmt_count - 1) / self.block_stmts + 1
        }
    }

    /// 按名字查函数。`FAKE_` 等大小写规则以 oracle 为准；先精确匹配，再做 ASCII 大写回退
    /// （ERB 内置函数名在 Emuera 忽略大小写；M0 夹具函数名均大写）。
    pub fn function(&self, name: &str) -> Lookup<FuncId> {
        if let Some(ids) = self.func_index.get(name) {
            return match ids.as_slice() {
                [one] => Lookup::Found(FuncId(*one)),
                [] => Lookup::NotFound,
                _ => Lookup::Ambiguous,
            };
        }
        let up = name.to_ascii_uppercase();
        if up != name {
            if let Some(ids) = self.func_index.get(&up) {
                return match ids.as_slice() {
                    [one] => Lookup::Found(FuncId(*one)),
                    [] => Lookup::NotFound,
                    _ => Lookup::Ambiguous,
                };
            }
        }
        Lookup::NotFound
    }

    pub fn function_by_id(&self, id: FuncId) -> Option<&FuncMeta> {
        self.functions.get(id.0 as usize)
    }

    /// 全局 32 位 pc 所属块号。
    pub fn block_for_stmt(&self, s: u32) -> u32 {
        s / self.block_stmts
    }

    /// 记录区字节偏移（相对记录区起点）→ 语句下标（`stmt.idx` 二分）。
    pub fn stmt_of_record_offset(&self, byte_offset: u32) -> Option<u32> {
        let offs = self.stmt_idx.offsets();
        let pos = offs.partition_point(|&o| o <= byte_offset);
        if pos == 0 {
            return None;
        }
        Some(pos as u32 - 1)
    }

    /// 语句记录字节切片（按全局 pc）。
    fn stmt_record_slice(&self, pc: u32) -> Result<&[u8], LoadError> {
        if pc >= self.stmt_count {
            return Err(LoadError::Format(format!(
                "语句下标 {pc} 越界（stmtCount={}）",
                self.stmt_count
            )));
        }
        let (start, end) = self.stmt_idx.record_span(pc).ok_or_else(|| {
            LoadError::StmtIdx(format!("语句 {pc} 在 .stmt.idx 中无记录边界"))
        })?;
        let (start, end) = (start as usize, end as usize);
        if end > self.stmt_records_len || start > end {
            return Err(LoadError::StmtIdx(format!(
                "语句 {pc} 记录区间 [{start}, {end}) 越过记录区（{} B）",
                self.stmt_records_len
            )));
        }
        let base = self.stmt_records_off;
        Ok(&self.raw[self.stmt_section_off + base + start
            ..self.stmt_section_off + base + end])
    }

    /// 解一条语句（owned `Stmt`；全局 pc）。
    pub fn decode_stmt(&self, pc: u32) -> Result<Stmt, LoadError> {
        let slice = self.stmt_record_slice(pc)?;
        program::decode_stmt_slice(slice, pc as usize)
            .map_err(|e| LoadError::Format(format!("语句 {pc}：{e}")))
    }

    /// 语句池局部名（`FlatStmt.code` 指向的表；越界返回 `None`）。
    pub fn stmt_code_name(&self, code: u32) -> Option<&str> {
        self.stmt_local_strings.get(code as usize).map(String::as_str)
    }

    pub fn stmt_local_strings(&self) -> &[String] {
        &self.stmt_local_strings
    }

    /// 语句摘要（全局 pc）。
    pub fn stmt_summary(&self, pc: u32) -> Result<StmtSummary, LoadError> {
        let st = self.decode_stmt(pc)?;
        Ok(StmtSummary { pc, tag: st.tag, line: st.line, raw: st.raw, code: st.code })
    }

    /// 构建一块：`[block_id*block_stmts, min(.., stmt_count))` → `Block` SoA。
    ///
    /// `block_id` 越界（含空程序）→ `LoadError::Format`。`out` 可复用以减少重分配
    /// （调用方传入窗口内驱逐后的槽或临时块）。
    pub fn build_block(&self, block_id: u32, out: &mut Block) -> Result<(), LoadError> {
        let lo = (block_id as u64) * (self.block_stmts as u64);
        if lo >= self.stmt_count as u64 {
            return Err(LoadError::Format(format!(
                "块号 {block_id} 越界（stmtCount={}，blockStmts={}，共 {} 块）",
                self.stmt_count,
                self.block_stmts,
                self.block_count()
            )));
        }
        let lo = lo as u32;
        let hi = self.stmt_count.min(lo.saturating_add(self.block_stmts));
        let mut stmts = Vec::with_capacity((hi - lo) as usize);
        for pc in lo..hi {
            stmts.push(self.decode_stmt(pc)?);
        }
        let blk = BlockBuilder::build(block_id, lo, &stmts);
        *out = blk;
        Ok(())
    }

    /// 直接取一条语句的扁平 `Copy` 记录（不需要落整块；解单条记录）。
    pub fn flat_stmt(&self, pc: u32) -> Result<FlatStmt, LoadError> {
        let st = self.decode_stmt(pc)?;
        let blk = BlockBuilder::build(self.block_for_stmt(pc), pc, std::slice::from_ref(&st));
        blk.stmts
            .first()
            .copied()
            .ok_or_else(|| LoadError::Format("内部错误：单语句块为空".to_string()))
    }
}

/// `FlatStmtSource` 直接由 `ProgramImage` 实现（按块解；跨块访问不缓存）。
impl FlatStmtSource for ProgramImage {
    fn stmt_count(&self) -> u32 {
        self.stmt_count
    }

    fn stmt(&self, pc: u32) -> Option<FlatStmt> {
        self.flat_stmt(pc).ok()
    }

    // TODO(M1): 逐语句 extra 已在 `build_block` 时展平进 `Block.payload`；这里跨语句
    // 共享的借用切片（`body_extra`/`arg_extra`）与 `Block.nodes` 表达式节点池属于 M1
    // 窗口/exec 表达式求值面（M0 不硬填，返回空切片/None）。
    fn body_extra(&self, _pc: u32) -> &[u32] {
        &[]
    }

    fn arg_extra(&self, _pc: u32) -> &[u32] {
        &[]
    }

    fn node(&self, _node_idx: u32) -> Option<&ExprNode> {
        None
    }
}

// 让未用类型在文档/后续接线里可见（避免死导入告警）。
#[allow(dead_code)]
fn _keep_types(_: Option<&Arg>, _: Option<&CaseItem>, _: Option<&StmtBody>) {}
