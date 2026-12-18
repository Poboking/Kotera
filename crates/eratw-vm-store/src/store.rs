//! `VariableStore`：稠密向量列 + 稀疏覆盖层 + 字符变量二维表 + StringTable 池 +
//! REF 位置描述符 + 预算记账接入点。
//!
//! 语义锚：`poc/poc-varstore.md`（116 向量）、`recon/core-vars-entity.md`：
//! · `VariableStore.kt:4040-4168` checkFlat 顺序：IsForbid → 参数个数 → 角色行 → 逐维。
//! · `VariableStore.kt:1256-1380` 运行期只对 1D 内建/角色 int/str 越界走稀疏层（缺省 0/""）。
//! · `VariableData.cs:81-100` 下标按行主序线性化，错误用原始脚本值。
//! · `VariableStore.kt:1205-1254` `+=` 饱和加（SafeArithmetic）。
//! · `VariableStore.kt:1494-1548` 只读变量拒写。
//! · `SparseArray.cs:25-40` 稀疏容量 65536，缺省值写删键。
//! · 稀疏键带 family（Rust 修正）：legacy 模式 family=0 复刻 Kotlin 碰撞缺陷，
//!   固定模式 family=storage.tag() 防跨族碰撞（`poc/poc-varstore.md` V9）。

use std::collections::HashMap;

use crate::budget::BudgetSink;
use crate::error::{BudgetClass, StoreFault};
use crate::layout::{make_def, system_defs, Storage, VarDef, VarType, SPARSE_LIMIT};
use crate::pool::StringTable;
use crate::types::{ErbReal, ErbStr};

/// 稀疏键：带存储族标签，防全局/角色同列号同线性下标碰撞。
#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub struct SKey {
    /// legacy 模式恒 0；固定模式 = `storage.tag()`。
    pub family: u16,
    pub array: u16,
    pub pos: i64,
    pub elem: i64,
}

/// 变量定位子（蓝图 §2.2.3 冻结）：def + bank 基址 + 线性化参数（每次索引经 store 解析）。
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct VarLoc {
    pub def: u32,
    pub base: u32,
    pub dims: [u32; 3],
    pub rank: u8,
}

/// REF 槽值：NONE 或描述符（不是借用、不是指针）。
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum RefVal {
    None,
    Target(VarLoc),
}

/// 变量定义唯一号（蓝图 §2.2.3 `VarCode` 占位：index into defs）。
#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
#[repr(transparent)]
pub struct VarCode(pub u32);

#[derive(Debug)]
struct CharaTable {
    count: usize,
    int1: Vec<Vec<i64>>,
    int2: Vec<Vec<i64>>,
    str1: Vec<Vec<u32>>,
    float1: Vec<Vec<f64>>,
    float2: Vec<Vec<f64>>,
    float3: Vec<Vec<f64>>,
}

#[derive(Clone, Copy)]
struct Slot {
    pos: usize,
    elem: usize,
}

/// 内部零分配错误族；转 `StoreFault` 时补变量名。
#[derive(Clone, Copy)]
enum F {
    OutOfMemory { class: BudgetClass, bytes: u64, committed: u64, limit: u64 },
    Forbid,
    ArgCount { expected: usize, got: usize },
    CharaOor { arg_no: i64, val: i64 },
    Oor { arg_no: i64, val: i64 },
    NotInt { actual: VarType, user: bool },
    NotStr { actual: VarType, user: bool },
    NotIntWrite { actual: VarType, user: bool },
    NotStrWrite { actual: VarType, user: bool },
    NotFloat,
    NotWritable,
    ZeroDArg,
    LocalOutsideFrame,
    DynamicOutsideScope,
    Internal(&'static str),
}

fn fault(name: &str, f: F) -> StoreFault {
    match f {
        F::Forbid => StoreFault::Forbid { name: name.to_string() },
        F::ArgCount { expected, got } => StoreFault::ArgCount {
            name: name.to_string(),
            expected,
            got,
        },
        F::CharaOor { arg_no, val } => StoreFault::CharaOor {
            name: name.to_string(),
            arg_no,
            val,
        },
        F::Oor { arg_no, val } => StoreFault::Oor { name: name.to_string(), arg_no, val },
        F::NotInt { actual, user } => StoreFault::NotInt { name: name.to_string(), actual, user },
        F::NotStr { actual, user } => StoreFault::NotStr { name: name.to_string(), actual, user },
        F::NotIntWrite { actual, user } => StoreFault::NotIntWrite { name: name.to_string(), actual, user },
        F::NotStrWrite { actual, user } => StoreFault::NotStrWrite { name: name.to_string(), actual, user },
        F::NotFloat => StoreFault::NotFloat { name: name.to_string() },
        F::NotWritable => StoreFault::NotWritable { name: name.to_string() },
        F::ZeroDArg => StoreFault::ZeroDArg { name: name.to_string() },
        F::LocalOutsideFrame => StoreFault::FloatLocalOutsideFrame { name: name.to_string() },
        F::DynamicOutsideScope => StoreFault::DynamicOutsideScope { name: name.to_string() },
        F::Internal(s) => StoreFault::Internal(s),
        F::OutOfMemory { class, bytes, committed, limit } => StoreFault::OutOfMemory(crate::error::OutOfMem {
            class,
            requested: bytes,
            committed,
            limit,
        }),
    }
}

/// 变量仓储。单线程模型（R2：非原子计数、!Send/!Sync 由 ErbStr 的 Rc 保证）。
pub struct VariableStore {
    defs: Vec<VarDef>,
    by_name: HashMap<String, u32>,
    g_int1: Vec<Vec<i64>>,
    g_int2: Vec<Vec<i64>>,
    g_int3: Vec<Vec<i64>>,
    g_str1: Vec<Vec<u32>>,
    g_float0: Vec<Vec<f64>>,
    g_float1: Vec<Vec<f64>>,
    g_float2: Vec<Vec<f64>>,
    g_float3: Vec<Vec<f64>>,
    local_floats: HashMap<(String, String), Vec<f64>>,
    local_float_sizes: HashMap<(String, String), usize>,
    func_stack: Vec<String>,
    dynamic_float_data: HashMap<u32, Vec<f64>>,
    dynamic_float_stack: HashMap<u32, Vec<Vec<f64>>>,
    float_defaults: Vec<f64>,
    chars: CharaTable,
    csv: Vec<Vec<u32>>,
    pool: StringTable,
    sparse_ints: HashMap<SKey, i64>,
    sparse_strs: HashMap<SKey, u32>,
    legacy_sparse_key: bool,
    refs: Vec<RefVal>,
    budget: Option<Box<dyn BudgetSink>>,
    usage_vars: u64,
    usage_strings: u64,
}

const SPARSE_INT_ENTRY: u64 = 32; // SKey(24) + i64(8)
const SPARSE_STR_ENTRY: u64 = 32; // SKey(24) + StrId(4) 对齐

impl VariableStore {
    /// 空仓储（用户变量由 `define` 追加；测试核心语义用 `new_system`）。
    pub fn empty(chara_count: usize) -> VariableStore {
        Self::from_defs(Vec::new(), chara_count)
    }

    /// 4.981 系统布局（chara_count 个角色槽，默认 128）。
    pub fn new_system(chara_count: usize) -> VariableStore {
        Self::from_defs(system_defs(), chara_count)
    }

    pub fn from_defs(defs: Vec<VarDef>, chara_count: usize) -> VariableStore {
        fn ncols(defs: &[VarDef], want: Storage) -> usize {
            defs.iter()
                .filter(|d| d.storage == want)
                .map(|d| d.index as usize + 1)
                .max()
                .unwrap_or(0)
        }
        let mut g_int1 = vec![Vec::new(); ncols(&defs, Storage::GInt1)];
        let mut g_int2 = vec![Vec::new(); ncols(&defs, Storage::GInt2)];
        let mut g_int3 = vec![Vec::new(); ncols(&defs, Storage::GInt3)];
        let mut g_str1 = vec![Vec::new(); ncols(&defs, Storage::GStr1)];
        let mut g_float0 = vec![Vec::new(); ncols(&defs, Storage::Float0)];
        let mut g_float1 = vec![Vec::new(); ncols(&defs, Storage::Float1)];
        let mut g_float2 = vec![Vec::new(); ncols(&defs, Storage::Float2)];
        let mut g_float3 = vec![Vec::new(); ncols(&defs, Storage::Float3)];
        let mut chars = CharaTable {
            count: chara_count,
            int1: vec![Vec::new(); ncols(&defs, Storage::CInt1)],
            int2: vec![Vec::new(); ncols(&defs, Storage::CInt2)],
            str1: vec![Vec::new(); ncols(&defs, Storage::CStr1)],
            float1: vec![Vec::new(); ncols(&defs, Storage::CFloat1)],
            float2: vec![Vec::new(); ncols(&defs, Storage::CFloat2)],
            float3: vec![Vec::new(); ncols(&defs, Storage::CFloat3)],
        };
        let mut csv = vec![Vec::new(); ncols(&defs, Storage::Csv)];
        let pool = StringTable::new();
        let mut usage_vars: u64 = 0;

        for d in &defs {
            let idx = d.index as usize;
            let row = d.row_len as usize;
            match d.storage {
                Storage::GInt1 => {
                    g_int1[idx] = vec![0i64; row];
                    usage_vars += (row * 8) as u64;
                }
                Storage::GInt2 => {
                    g_int2[idx] = vec![0i64; row];
                    usage_vars += (row * 8) as u64;
                }
                Storage::GInt3 => {
                    g_int3[idx] = vec![0i64; row];
                    usage_vars += (row * 8) as u64;
                }
                Storage::GStr1 => {
                    g_str1[idx] = vec![0u32; row];
                    usage_vars += (row * 4) as u64;
                }
                Storage::Float1 => {
                    g_float1[idx] = vec![0.0f64; row];
                    usage_vars += (row * 8) as u64;
                }
                Storage::Float0 => {
                    g_float0[idx] = vec![0.0f64; row];
                    usage_vars += (row * 8) as u64;
                }
                Storage::Float2 => {
                    g_float2[idx] = vec![0.0f64; row];
                    usage_vars += (row * 8) as u64;
                }
                Storage::Float3 => {
                    g_float3[idx] = vec![0.0f64; row];
                    usage_vars += (row * 8) as u64;
                }
                Storage::CFloat1 => {
                    chars.float1[idx] = vec![0.0f64; chara_count.saturating_mul(row)];
                    usage_vars += (chara_count.saturating_mul(row) * 8) as u64;
                }
                Storage::CFloat2 => {
                    chars.float2[idx] = vec![0.0f64; chara_count.saturating_mul(row)];
                    usage_vars += (chara_count.saturating_mul(row) * 8) as u64;
                }
                Storage::CFloat3 => {
                    chars.float3[idx] = vec![0.0f64; chara_count.saturating_mul(row)];
                    usage_vars += (chara_count.saturating_mul(row) * 8) as u64;
                }
                Storage::CInt1 => {
                    chars.int1[idx] = vec![0i64; chara_count.saturating_mul(row)];
                    usage_vars += (chara_count.saturating_mul(row) * 8) as u64;
                }
                Storage::CInt2 => {
                    chars.int2[idx] = vec![0i64; chara_count.saturating_mul(row)];
                    usage_vars += (chara_count.saturating_mul(row) * 8) as u64;
                }
                Storage::CStr1 => {
                    chars.str1[idx] = vec![0u32; chara_count.saturating_mul(row)];
                    usage_vars += (chara_count.saturating_mul(row) * 4) as u64;
                }
                Storage::Csv => {
                    // 初值口径：官方 `names[slot] = new string[MaxDataList[slot]]`，元素为 null，
                    // 取值前由 loadDataTo 填充；未装载 CSV 时读出空串（StringTable id 0）。
                    // 锚：reference/emuera-cs/ConstantData.cs:676-680（names[i] = new string[MaxDataList[i]]、
                    //     ItemPrice = new long[MaxDataList[6]]）、:682-710 loadDataTo；
                    //     reference/emuera-skia-4.981/Emuera/.../ConstantData.cs:70,128-130（count=29, names[count+1]）、
                    //     :769,788（README/DATA.CSV 装载后才有值）。
                    csv[idx] = vec![0u32; row];
                    usage_vars += (row * 4) as u64;
                }
                // 局部/动态浮点惰性分配；REF/FORBID 无数据列。
                Storage::LocalFloat | Storage::DynamicFloat | Storage::Ref | Storage::Forbid => {}
            }
        }
        let by_name = defs
            .iter()
            .enumerate()
            .map(|(i, d)| (d.name.clone(), i as u32))
            .collect();
        let float_defaults = vec![0.0; defs.len()];
        VariableStore {
            defs,
            by_name,
            g_int1,
            g_int2,
            g_int3,
            g_str1,
            g_float0,
            g_float1,
            g_float2,
            g_float3,
            local_floats: HashMap::new(),
            local_float_sizes: HashMap::new(),
            func_stack: Vec::new(),
            dynamic_float_data: HashMap::new(),
            dynamic_float_stack: HashMap::new(),
            float_defaults,
            chars,
            csv,
            pool,
            sparse_ints: HashMap::new(),
            sparse_strs: HashMap::new(),
            legacy_sparse_key: true,
            refs: Vec::new(),
            budget: None,
            usage_vars,
            usage_strings: 0,
        }
    }

    // ---------------- 定义面 ----------------

    pub fn define(&mut self, def: VarDef) -> u32 {
        let id = self.defs.len() as u32;
        let idx = def.index as usize;
        let row = def.row_len as usize;
        let chars = self.chars.count.saturating_mul(row);
        match def.storage {
            Storage::Float0 | Storage::Float1 | Storage::Float2 | Storage::Float3 => {
                let (bank, n) = match def.storage {
                    Storage::Float0 => (&mut self.g_float0, row),
                    Storage::Float1 => (&mut self.g_float1, row),
                    Storage::Float2 => (&mut self.g_float2, row),
                    _ => (&mut self.g_float3, row),
                };
                if bank.len() <= idx {
                    bank.resize_with(idx + 1, Vec::new);
                    bank[idx] = vec![0.0; n];
                    self.usage_vars += (n * 8) as u64;
                }
            }
            Storage::CFloat1 | Storage::CFloat2 | Storage::CFloat3 => {
                let bank = match def.storage {
                    Storage::CFloat1 => &mut self.chars.float1,
                    Storage::CFloat2 => &mut self.chars.float2,
                    _ => &mut self.chars.float3,
                };
                if bank.len() <= idx {
                    bank.resize_with(idx + 1, Vec::new);
                    bank[idx] = vec![0.0; chars];
                    self.usage_vars += (chars * 8) as u64;
                }
            }
            _ => {}
        }
        self.by_name.insert(def.name.clone(), id);
        self.defs.push(def);
        self.float_defaults.push(0.0);
        id
    }

    /// 追加一个 REF 槽列（长度 len），返回定义号；binds 在 refs bank 内按 base 索引。
    pub fn define_ref_var(&mut self, name: impl Into<String>, len: u32) -> u32 {
        let bytes = (len as usize * std::mem::size_of::<RefVal>()) as u64;
        let _ = self.charge(BudgetClass::Variables, bytes);
        let def = make_def(name, Storage::Ref, 0, &[len], true);
        let need = len as usize;
        if self.refs.len() < need {
            self.refs.resize(need, RefVal::None);
        }
        self.define(def)
    }

    pub fn def_count(&self) -> usize {
        self.defs.len()
    }

    pub fn defs(&self) -> &[VarDef] {
        &self.defs
    }

    pub fn def_by_id(&self, id: u32) -> Option<&VarDef> {
        self.defs.get(id as usize)
    }

    /// 名字解析：先精确，再 ASCII 大写回退（Kotlin 注册表统一大写，`VariableRegistry.kt:477-531`）。
    pub fn def_id(&self, name: &str) -> Option<u32> {
        if let Some(&id) = self.by_name.get(name) {
            return Some(id);
        }
        let up = name.to_ascii_uppercase();
        self.by_name.get(&up).copied()
    }

    pub fn resolve(&self, name: &str) -> Result<u32, StoreFault> {
        self.def_id(name).ok_or_else(|| StoreFault::Undefined { name: name.to_string() })
    }

    pub fn chara_count(&self) -> usize {
        self.chars.count
    }

    pub fn pool(&self) -> &StringTable {
        &self.pool
    }

    /// 持久化/布局 dump 的规范顺序（按 def id 升序），供 oracle 对拍与快照排序用（§2.2.4）。
    pub fn layout_dump(&self) -> Vec<(u32, String, u16, u16, [u32; 3], u8, bool)> {
        self.defs
            .iter()
            .enumerate()
            .map(|(i, d)| {
                (i as u32, d.name.clone(), d.storage.tag(), d.index, d.dims, d.rank, d.writable)
            })
            .collect()
    }

    // ---------------- 预算记账 ----------------

    /// 装入预算 sink；先把当前常驻占用补记进账（失败即拒绝装入）。
    pub fn install_budget(&mut self, mut sink: Box<dyn BudgetSink>) -> Result<(), StoreFault> {
        if self.usage_vars > 0 {
            sink.try_charge(BudgetClass::Variables, self.usage_vars)
                .map_err(StoreFault::OutOfMemory)?;
        }
        if self.usage_strings > 0 {
            sink.try_charge(BudgetClass::Strings, self.usage_strings)
                .map_err(StoreFault::OutOfMemory)?;
        }
        self.budget = Some(sink);
        Ok(())
    }

    pub fn take_budget(&mut self) -> Option<Box<dyn BudgetSink>> {
        self.budget.take()
    }

    pub fn usage(&self, class: BudgetClass) -> u64 {
        match class {
            BudgetClass::Variables => self.usage_vars,
            BudgetClass::Strings => self.usage_strings,
        }
    }

    fn charge(&mut self, class: BudgetClass, bytes: u64) -> Result<(), StoreFault> {
        if bytes == 0 {
            return Ok(());
        }
        if let Some(b) = self.budget.as_mut() {
            b.try_charge(class, bytes).map_err(StoreFault::OutOfMemory)?;
        }
        match class {
            BudgetClass::Variables => self.usage_vars = self.usage_vars.saturating_add(bytes),
            BudgetClass::Strings => self.usage_strings = self.usage_strings.saturating_add(bytes),
        }
        Ok(())
    }

    /// 记账失败把 OutOfMem 的四元组带进内部 F，供外层 `fault` 原样还原。
    fn charge_core(&mut self, class: BudgetClass, bytes: u64) -> Result<(), F> {
        self.charge(class, bytes).map_err(|e| match e {
            StoreFault::OutOfMemory(o) => F::OutOfMemory {
                class: o.class,
                bytes: o.requested,
                committed: o.committed,
                limit: o.limit,
            },
            _ => F::Internal("charge"),
        })
    }

    fn release(&mut self, class: BudgetClass, bytes: u64) {
        if bytes == 0 {
            return;
        }
        if let Some(b) = self.budget.as_mut() {
            b.uncharge(class, bytes);
        }
        match class {
            BudgetClass::Variables => self.usage_vars = self.usage_vars.saturating_sub(bytes),
            BudgetClass::Strings => self.usage_strings = self.usage_strings.saturating_sub(bytes),
        }
    }

    // ---------------- 核心校验（零分配） ----------------

    fn check_flat_inner(&self, id: u32, indices: &[i64]) -> Result<Slot, F> {
        let def = self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?;
        if def.is_forbid {
            return Err(F::Forbid);
        }
        let argc = def.arg_count();
        if indices.len() != argc {
            return Err(F::ArgCount { expected: argc, got: indices.len() });
        }
        let rank = def.rank as usize;
        if def.is_chara() {
            let pos = indices[0];
            if pos < 0 || pos >= self.chars.count as i64 {
                return Err(F::CharaOor { arg_no: 1, val: pos });
            }
            if rank == 0 {
                return Ok(Slot { pos: pos as usize, elem: 0 });
            }
            if rank == 1 {
                let v = indices[1];
                let n = def.dims[0] as i64;
                if v < 0 || v >= n {
                    return Err(F::CharaOor { arg_no: 2, val: v });
                }
                return Ok(Slot { pos: pos as usize, elem: v as usize });
            }
            let mut elem: i64 = 0;
            for d in 0..rank {
                let v = indices[d + 1];
                let n = def.dims[d] as i64;
                if v < 0 || v >= n {
                    return Err(F::CharaOor { arg_no: (d + 2) as i64, val: v });
                }
                elem = elem
                    .checked_mul(n)
                    .and_then(|x| x.checked_add(v))
                    .ok_or(F::Internal("flat index overflow"))?;
            }
            return Ok(Slot { pos: pos as usize, elem: elem as usize });
        }
        if rank == 0 {
            return Ok(Slot { pos: 0, elem: 0 });
        }
        if rank == 1 {
            let v = indices[0];
            let n = def.dims[0] as i64;
            if v < 0 || v >= n {
                return Err(F::Oor { arg_no: 1, val: v });
            }
            return Ok(Slot { pos: 0, elem: v as usize });
        }
        let mut elem: i64 = 0;
        for d in 0..rank {
            let v = indices[d];
            let n = def.dims[d] as i64;
            if v < 0 || v >= n {
                return Err(F::Oor { arg_no: (d + 1) as i64, val: v });
            }
            elem = elem
                .checked_mul(n)
                .and_then(|x| x.checked_add(v))
                .ok_or(F::Internal("flat index overflow"))?;
        }
        Ok(Slot { pos: 0, elem: elem as usize })
    }

    /// 蓝图 §2.2.3 `check_element`：维度/参数/IsForbid 校验，报变量名。
    pub fn check_element(&self, id: u32, indices: &[i64]) -> Result<(), StoreFault> {
        let name = self.def_name(id);
        self.check_flat_inner(id, indices).map(|_| ()).map_err(|f| fault(name, f))
    }

    fn def_name(&self, id: u32) -> &str {
        self.defs.get(id as usize).map(|d| d.name.as_str()).unwrap_or("<bad id>")
    }

    fn cell(storage: Storage, slot: Slot, row_len: usize) -> usize {
        if storage.is_chara() {
            slot.pos * row_len + slot.elem
        } else {
            slot.elem
        }
    }

    // ---------------- 稠密读写（内部，按 id） ----------------

    fn read_int_core(&self, id: u32, indices: &[i64]) -> Result<i64, F> {
        let def = self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?;
        if def.typ != VarType::Int {
            return Err(F::NotInt { actual: def.typ, user: def.is_user });
        }
        let slot = self.check_flat_inner(id, indices)?;
        let (storage, idx, row_len) = (def.storage, def.index as usize, def.row_len as usize);
        let ci = Self::cell(storage, slot, row_len);
        match storage {
            Storage::GInt1 => self.g_int1.get(idx).and_then(|v| v.get(ci)).copied().ok_or(F::Internal("int bank out of range")),
            Storage::GInt2 => self.g_int2.get(idx).and_then(|v| v.get(ci)).copied().ok_or(F::Internal("int bank out of range")),
            Storage::GInt3 => self.g_int3.get(idx).and_then(|v| v.get(ci)).copied().ok_or(F::Internal("int bank out of range")),
            Storage::CInt1 => self.chars.int1.get(idx).and_then(|v| v.get(ci)).copied().ok_or(F::Internal("int bank out of range")),
            Storage::CInt2 => self.chars.int2.get(idx).and_then(|v| v.get(ci)).copied().ok_or(F::Internal("int bank out of range")),
            _ => Err(F::Internal("not an int array")),
        }
    }

    fn write_int_core(&mut self, id: u32, indices: &[i64], value: i64) -> Result<(), F> {
        let def = self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?;
        if def.typ != VarType::Int {
            return Err(F::NotIntWrite { actual: def.typ, user: def.is_user });
        }
        if !def.writable {
            return Err(F::NotWritable);
        }
        let slot = self.check_flat_inner(id, indices)?;
        let (storage, idx, row_len) = (def.storage, def.index as usize, def.row_len as usize);
        let ci = Self::cell(storage, slot, row_len);
        match storage {
            Storage::GInt1 => *self.g_int1.get_mut(idx).and_then(|v| v.get_mut(ci)).ok_or(F::Internal("int bank out of range"))? = value,
            Storage::GInt2 => *self.g_int2.get_mut(idx).and_then(|v| v.get_mut(ci)).ok_or(F::Internal("int bank out of range"))? = value,
            Storage::GInt3 => *self.g_int3.get_mut(idx).and_then(|v| v.get_mut(ci)).ok_or(F::Internal("int bank out of range"))? = value,
            Storage::CInt1 => *self.chars.int1.get_mut(idx).and_then(|v| v.get_mut(ci)).ok_or(F::Internal("int bank out of range"))? = value,
            Storage::CInt2 => *self.chars.int2.get_mut(idx).and_then(|v| v.get_mut(ci)).ok_or(F::Internal("int bank out of range"))? = value,
            _ => return Err(F::Internal("not an int array")),
        }
        Ok(())
    }

    fn read_str_core(&self, id: u32, indices: &[i64]) -> Result<&ErbStr, F> {
        let def = self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?;
        if def.typ != VarType::Str {
            return Err(F::NotStr { actual: def.typ, user: def.is_user });
        }
        let slot = self.check_flat_inner(id, indices)?;
        let (storage, idx, row_len) = (def.storage, def.index as usize, def.row_len as usize);
        let ci = Self::cell(storage, slot, row_len);
        let sid = match storage {
            Storage::GStr1 => self.g_str1.get(idx).and_then(|v| v.get(ci)).copied().ok_or(F::Internal("str bank out of range"))?,
            Storage::CStr1 => self.chars.str1.get(idx).and_then(|v| v.get(ci)).copied().ok_or(F::Internal("str bank out of range"))?,
            Storage::Csv => self.csv.get(idx).and_then(|v| v.get(ci)).copied().ok_or(F::Internal("str bank out of range"))?,
            _ => return Err(F::Internal("not a str array")),
        };
        self.pool.lookup(sid).map_err(|_| F::Internal("string pool index out of range"))
    }

    fn write_str_core(&mut self, id: u32, indices: &[i64], value: &ErbStr) -> Result<(), F> {
        let def = self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?;
        if def.typ != VarType::Str {
            return Err(F::NotStrWrite { actual: def.typ, user: def.is_user });
        }
        if !def.writable {
            return Err(F::NotWritable);
        }
        let slot = self.check_flat_inner(id, indices)?;
        let (storage, idx, row_len) = (def.storage, def.index as usize, def.row_len as usize);
        if !matches!(storage, Storage::GStr1 | Storage::CStr1) {
            return Err(F::Internal("not a writable str array"));
        }
        let ci = Self::cell(storage, slot, row_len);
        let sid = self.intern_value(value)?;
        match storage {
            Storage::GStr1 => *self.g_str1.get_mut(idx).and_then(|v| v.get_mut(ci)).ok_or(F::Internal("str bank out of range"))? = sid,
            Storage::CStr1 => *self.chars.str1.get_mut(idx).and_then(|v| v.get_mut(ci)).ok_or(F::Internal("str bank out of range"))? = sid,
            _ => return Err(F::Internal("not a writable str array")),
        }
        Ok(())
    }

    fn intern_value(&mut self, value: &ErbStr) -> Result<u32, F> {
        let before = self.pool.chars_total();
        let sid = self.pool.intern_units(value.units());
        let added = self.pool.chars_total() - before;
        if added > 0 {
            self.charge_core(BudgetClass::Strings, added * 2)?;
        }
        Ok(sid)
    }

    // ---------------- 实型（标量 / 静态 1-3D / 角色 1-3D / LOCALF / 动态） ----------------

    fn float_default(&self, id: u32) -> f64 {
        self.float_defaults.get(id as usize).copied().unwrap_or(0.0)
    }

    fn local_key(&self, def: &VarDef) -> Result<(String, String), F> {
        let fk = self.func_stack.last().cloned().ok_or(F::LocalOutsideFrame)?;
        Ok((fk, def.name.clone()))
    }

    fn local_float_size(&self, key: &(String, String), def: &VarDef) -> usize {
        self.local_float_sizes
            .get(key)
            .copied()
            .unwrap_or(def.row_len as usize)
    }

    fn read_local_float(&self, def: &VarDef, indices: &[i64]) -> Result<f64, F> {
        let key = self.local_key(def)?;
        if indices.len() != 1 {
            return Err(F::ArgCount { expected: 1, got: indices.len() });
        }
        let x = indices[0];
        let size = self.local_float_size(&key, def) as i64;
        if x < 0 || x >= size {
            return Err(F::Oor { arg_no: 1, val: x });
        }
        Ok(self
            .local_floats
            .get(&key)
            .and_then(|a| a.get(x as usize))
            .copied()
            .unwrap_or(0.0))
    }

    fn write_local_float(&mut self, def: &VarDef, indices: &[i64], value: f64) -> Result<(), F> {
        let key = self.local_key(def)?;
        if indices.len() != 1 {
            return Err(F::ArgCount { expected: 1, got: indices.len() });
        }
        let x = indices[0];
        let size = self.local_float_size(&key, def);
        if x < 0 || x >= size as i64 {
            return Err(F::Oor { arg_no: 1, val: x });
        }
        if !self.local_floats.contains_key(&key) {
            self.charge_core(BudgetClass::Variables, (size * 8) as u64)?;
            // `LOCALF`/`ARGF` 是内建局部数组，没有声明初值，首次写分配恒零填充
            // （Kotlin `VariableStore.kt:931` `DoubleArray(e.size)`）。
            self.local_floats.insert(key.clone(), vec![0.0; size]);
        }
        self.local_floats
            .get_mut(&key)
            .and_then(|a| a.get_mut(x as usize))
            .map(|slot| *slot = value)
            .ok_or(F::Internal("local float size changed"))
    }

    fn read_real_core(&self, id: u32, indices: &[i64]) -> Result<f64, F> {
        let def = self.defs.get(id as usize).cloned().ok_or(F::Internal("bad var id"))?;
        if def.typ != VarType::Float {
            // 4.981 `VariableToken.GetFloatValue` 在非浮点变量上抛
            // `CallNonFloatAsFloat`（`VariableToken.cs:101-128`）；Kotlin 为
            // `resolveFloatEntry` 的 `"变量 $name 不是浮点变量"`（`VariableStore.kt:818-825`）。
            return Err(F::NotFloat);
        }
        match def.storage {
            Storage::Float0 => {
                if !indices.is_empty() {
                    return Err(F::ZeroDArg);
                }
                return self
                    .g_float0
                    .get(def.index as usize)
                    .and_then(|v| v.first())
                    .copied()
                    .ok_or(F::Internal("float scalar bank out of range"));
            }
            Storage::LocalFloat => return self.read_local_float(&def, indices),
            Storage::DynamicFloat => {
                let slot = self.check_flat_inner(id, indices)?;
                let ci = Self::cell(def.storage, slot, def.row_len as usize);
                let data = self
                    .dynamic_float_data
                    .get(&id)
                    .ok_or(F::DynamicOutsideScope)?;
                return data.get(ci).copied().ok_or(F::Internal("dynamic float out of range"));
            }
            _ => {}
        }
        let slot = self.check_flat_inner(id, indices)?;
        let (storage, idx, row_len) = (def.storage, def.index as usize, def.row_len as usize);
        let ci = Self::cell(storage, slot, row_len);
        let bank = match storage {
            Storage::Float1 => self.g_float1.get(idx),
            Storage::Float2 => self.g_float2.get(idx),
            Storage::Float3 => self.g_float3.get(idx),
            Storage::CFloat1 => self.chars.float1.get(idx),
            Storage::CFloat2 => self.chars.float2.get(idx),
            Storage::CFloat3 => self.chars.float3.get(idx),
            _ => return Err(F::Internal("not a float array")),
        };
        bank.and_then(|v| v.get(ci))
            .copied()
            .ok_or(F::Internal("float bank out of range"))
    }

    fn write_real_core(&mut self, id: u32, indices: &[i64], value: f64) -> Result<(), F> {
        let def = self.defs.get(id as usize).cloned().ok_or(F::Internal("bad var id"))?;
        if def.typ != VarType::Float {
            return Err(F::NotFloat);
        }
        if !def.writable {
            return Err(F::NotWritable);
        }
        match def.storage {
            Storage::Float0 => {
                if !indices.is_empty() {
                    return Err(F::ZeroDArg);
                }
                let slot = self
                    .g_float0
                    .get_mut(def.index as usize)
                    .and_then(|v| v.first_mut())
                    .ok_or(F::Internal("float scalar bank out of range"))?;
                *slot = value;
                return Ok(());
            }
            Storage::LocalFloat => return self.write_local_float(&def, indices, value),
            Storage::DynamicFloat => {
                let slot = self.check_flat_inner(id, indices)?;
                let ci = Self::cell(def.storage, slot, def.row_len as usize);
                let data = self
                    .dynamic_float_data
                    .get_mut(&id)
                    .ok_or(F::DynamicOutsideScope)?;
                *data.get_mut(ci).ok_or(F::Internal("dynamic float out of range"))? = value;
                return Ok(());
            }
            _ => {}
        }
        let slot = self.check_flat_inner(id, indices)?;
        let (storage, idx, row_len) = (def.storage, def.index as usize, def.row_len as usize);
        let ci = Self::cell(storage, slot, row_len);
        let bank = match storage {
            Storage::Float1 => self.g_float1.get_mut(idx),
            Storage::Float2 => self.g_float2.get_mut(idx),
            Storage::Float3 => self.g_float3.get_mut(idx),
            Storage::CFloat1 => self.chars.float1.get_mut(idx),
            Storage::CFloat2 => self.chars.float2.get_mut(idx),
            Storage::CFloat3 => self.chars.float3.get_mut(idx),
            _ => return Err(F::Internal("not a float array")),
        };
        *bank
            .and_then(|v| v.get_mut(ci))
            .ok_or(F::Internal("float bank out of range"))? = value;
        Ok(())
    }

    // ---------------- 稀疏 1 维覆盖层 ----------------

    fn sparse_dim_len(def: &VarDef) -> Option<usize> {
        if def.rank == 1
            && matches!(
                def.storage,
                Storage::GInt1 | Storage::GStr1 | Storage::CInt1 | Storage::CStr1
            )
        {
            Some(def.row_len as usize)
        } else {
            None
        }
    }

    fn sparse_precheck(&self, id: u32, indices: &[i64]) -> Result<(), F> {
        let def = self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?;
        if def.is_forbid {
            return Err(F::Forbid);
        }
        if indices.len() != def.arg_count() {
            return Err(F::ArgCount { expected: def.arg_count(), got: indices.len() });
        }
        if def.is_chara() {
            let pos = indices[0];
            if pos < 0 || pos >= self.chars.count as i64 {
                return Err(F::CharaOor { arg_no: 1, val: pos });
            }
        }
        Ok(())
    }

    fn sparse_key(&self, id: u32, indices: &[i64]) -> Result<SKey, F> {
        self.sparse_precheck(id, indices)?;
        let def = &self.defs[id as usize];
        let family = if self.legacy_sparse_key { 0 } else { def.storage.tag() };
        if def.is_chara() {
            Ok(SKey { family, array: def.index, pos: indices[0], elem: indices[1] })
        } else {
            Ok(SKey { family, array: def.index, pos: 0, elem: indices[0] })
        }
    }

    fn read_int_rt_inner(&self, id: u32, indices: &[i64]) -> Result<i64, F> {
        match self.read_int_core(id, indices) {
            Ok(v) => Ok(v),
            Err(e @ (F::Oor { .. } | F::CharaOor { .. })) => {
                if Self::sparse_dim_len(self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?).is_none() {
                    return Err(e);
                }
                let key = self.sparse_key(id, indices)?;
                Ok(self.sparse_ints.get(&key).copied().unwrap_or(0))
            }
            Err(e) => Err(e),
        }
    }

    fn write_int_rt_inner(&mut self, id: u32, indices: &[i64], value: i64) -> Result<(), F> {
        match self.write_int_core(id, indices, value) {
            Ok(()) => Ok(()),
            Err(e @ (F::Oor { .. } | F::CharaOor { .. })) => {
                if Self::sparse_dim_len(self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?).is_none() {
                    return Err(e);
                }
                let key = self.sparse_key(id, indices)?;
                if value == 0 {
                    if self.sparse_ints.remove(&key).is_some() {
                        self.release(BudgetClass::Variables, SPARSE_INT_ENTRY);
                    }
                } else if !self.sparse_ints.contains_key(&key) {
                    if self.sparse_ints.len() >= SPARSE_LIMIT {
                        return Ok(());
                    }
                    self.charge_core(BudgetClass::Variables, SPARSE_INT_ENTRY)?;
                    self.sparse_ints.insert(key, value);
                } else {
                    self.sparse_ints.insert(key, value);
                }
                Ok(())
            }
            Err(e) => Err(e),
        }
    }

    fn read_str_rt_inner(&self, id: u32, indices: &[i64]) -> Result<&ErbStr, F> {
        match self.read_str_core(id, indices) {
            Ok(s) => Ok(s),
            Err(e @ (F::Oor { .. } | F::CharaOor { .. })) => {
                if Self::sparse_dim_len(self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?).is_none() {
                    return Err(e);
                }
                let key = self.sparse_key(id, indices)?;
                match self.sparse_strs.get(&key) {
                    Some(&sid) => self.pool.lookup(sid).map_err(|_| F::Internal("string pool index out of range")),
                    None => Ok(self.pool.lookup(0).map_err(|_| F::Internal("empty string missing"))?),
                }
            }
            Err(e) => Err(e),
        }
    }

    fn write_str_rt_inner(&mut self, id: u32, indices: &[i64], value: &ErbStr) -> Result<(), F> {
        match self.write_str_core(id, indices, value) {
            Ok(()) => Ok(()),
            Err(e @ (F::Oor { .. } | F::CharaOor { .. })) => {
                if Self::sparse_dim_len(self.defs.get(id as usize).ok_or(F::Internal("bad var id"))?).is_none() {
                    return Err(e);
                }
                let key = self.sparse_key(id, indices)?;
                if value.is_empty() {
                    if self.sparse_strs.remove(&key).is_some() {
                        self.release(BudgetClass::Variables, SPARSE_STR_ENTRY);
                    }
                } else if !self.sparse_strs.contains_key(&key) {
                    if self.sparse_strs.len() >= SPARSE_LIMIT {
                        return Ok(());
                    }
                    let sid = self.intern_value(value)?;
                    self.charge_core(BudgetClass::Variables, SPARSE_STR_ENTRY)?;
                    self.sparse_strs.insert(key, sid);
                } else {
                    let sid = self.intern_value(value)?;
                    self.sparse_strs.insert(key, sid);
                }
                Ok(())
            }
            Err(e) => Err(e),
        }
    }

    // ---------------- 按 id 公共 API ----------------

    pub fn read_int_def(&self, id: u32, indices: &[i64]) -> Result<i64, StoreFault> {
        self.read_int_core(id, indices).map_err(|f| fault(self.def_name(id), f))
    }

    pub fn write_int_def(&mut self, id: u32, indices: &[i64], value: i64) -> Result<(), StoreFault> {
        self.write_int_core(id, indices, value).map_err(|f| fault(self.def_name(id), f))
    }

    pub fn read_str_def(&self, id: u32, indices: &[i64]) -> Result<&ErbStr, StoreFault> {
        self.read_str_core(id, indices).map_err(|f| fault(self.def_name(id), f))
    }

    pub fn write_str_def(&mut self, id: u32, indices: &[i64], value: &ErbStr) -> Result<(), StoreFault> {
        self.write_str_core(id, indices, value).map_err(|f| fault(self.def_name(id), f))
    }

    /// 浮点读（按 id）：4.981 `#DIMF` 一维数组（`VariableData` 的 `dataFloatArray` /
    /// `StaticFloat1DVariableToken.GetFloatValue`，`VariableToken.cs:2672-2760`）。
    pub fn read_real_def(&self, id: u32, indices: &[i64]) -> Result<ErbReal, StoreFault> {
        self.read_real_core(id, indices)
            .map(|v| ErbReal::from_bits(v.to_bits()))
            .map_err(|f| fault(self.def_name(id), f))
    }

    /// 浮点写（按 id）：按 IEEE-754 位模式原样写入（不做整数截断/转换）。
    pub fn write_real_def(&mut self, id: u32, indices: &[i64], value: ErbReal) -> Result<(), StoreFault> {
        self.write_real_core(id, indices, value.0)
            .map_err(|f| fault(self.def_name(id), f))
    }

    /// 声明期浮点初值（`UserDefinedVariable.cs:317-338` 的 default 广播）。须在写入前调用；
    /// 已分配的静态/角色列由全列填充，局部/动态列在首次分配时按此值广播。
    pub fn set_float_default(&mut self, id: u32, value: f64) -> Result<(), StoreFault> {
        let def = self.defs.get(id as usize).cloned().ok_or(StoreFault::Internal("bad var id"))?;
        if def.typ != VarType::Float {
            return Err(StoreFault::NotFloat { name: def.name });
        }
        // `LOCALF`/`ARGF` 是内建局部数组而非 `#DIMF` 用户变量，没有声明初值：未分配读
        // 0.0（`VariableStore.kt:906`）、首次写分配零填充（`:931`）。本 API 对它们是 no-op。
        if def.storage == Storage::LocalFloat {
            return Ok(());
        }
        if let Some(slot) = self.float_defaults.get_mut(id as usize) {
            *slot = value;
        }
        let idx = def.index as usize;
        match def.storage {
            Storage::Float0 | Storage::Float1 | Storage::Float2 | Storage::Float3 => {
                let bank = match def.storage {
                    Storage::Float0 => self.g_float0.get_mut(idx),
                    Storage::Float1 => self.g_float1.get_mut(idx),
                    Storage::Float2 => self.g_float2.get_mut(idx),
                    _ => self.g_float3.get_mut(idx),
                };
                if let Some(col) = bank {
                    col.fill(value);
                }
            }
            Storage::CFloat1 | Storage::CFloat2 | Storage::CFloat3 => {
                let bank = match def.storage {
                    Storage::CFloat1 => self.chars.float1.get_mut(idx),
                    Storage::CFloat2 => self.chars.float2.get_mut(idx),
                    _ => self.chars.float3.get_mut(idx),
                };
                if let Some(col) = bank {
                    col.fill(value);
                }
            }
            _ => {}
        }
        Ok(())
    }

    /// 函数帧压栈（`enterFunction` 的 store 子集）。
    ///
    /// 除压入函数键（局部浮点 `LOCALF`/`ARGF` 的实例归属）外，还对本函数的私有动态浮点
    /// 变量逐个 `scopeIn()`——Kotlin `enterFunction` 对 `privateVars[key]` 全量 `scopeIn()`
    /// （`VariableStore.kt:3339-3344`），所以动态变量的分配随进帧自动发生，不靠调用方记得做。
    /// `scopeIn` 失败（预算不足）时回滚已压栈的作用域并弹帧（同 Kotlin `:3345-3356`）。
    pub fn enter_function(&mut self, func_key: &str) -> Result<(), StoreFault> {
        let key = func_key.to_ascii_uppercase();
        self.func_stack.push(key.clone());
        let ids: Vec<u32> = self
            .defs
            .iter()
            .enumerate()
            .filter(|(_, d)| {
                d.storage == Storage::DynamicFloat
                    && d.private_of.as_deref().is_some_and(|f| f.eq_ignore_ascii_case(&key))
            })
            .map(|(i, _)| i as u32)
            .collect();
        let mut entered: Vec<u32> = Vec::new();
        for id in ids {
            match self.float_scope_in(id) {
                Ok(()) => entered.push(id),
                Err(e) => {
                    for id in entered.into_iter().rev() {
                        let _ = self.float_scope_out(id);
                    }
                    self.func_stack.pop();
                    return Err(e);
                }
            }
        }
        Ok(())
    }

    /// 函数帧出栈：对本函数私有动态浮点变量逐个 `scopeOut()`（Kotlin `leaveFunction`
    /// 对帧上私有表 `scopeOut()`，`VariableStore.kt:3379`；遍历实时表——含函数体内才声明的，
    /// 见 `:3366-3373` 的 TODO(verify)）。无帧时 no-op（配对由调用方保证）。
    pub fn leave_function(&mut self) {
        let Some(key) = self.func_stack.pop() else { return };
        let ids: Vec<u32> = self
            .defs
            .iter()
            .enumerate()
            .filter(|(_, d)| {
                d.storage == Storage::DynamicFloat
                    && d.private_of.as_deref().is_some_and(|f| f.eq_ignore_ascii_case(&key))
            })
            .map(|(i, _)| i as u32)
            .collect();
        for id in ids {
            let _ = self.float_scope_out(id);
        }
    }

    /// `ARGF`/`#LOCALFSIZE` 的尺寸覆盖；尺寸变更使旧数组失效并在下次写时按新尺寸分配。
    pub fn set_local_float_size(&mut self, func_key: &str, name: &str, size: usize) -> Result<(), StoreFault> {
        let key = (func_key.to_ascii_uppercase(), name.to_string());
        let Some(id) = self.def_id(name) else {
            return Err(StoreFault::Undefined { name: name.to_string() });
        };
        let def = self.defs.get(id as usize).ok_or(StoreFault::Internal("bad var id"))?.clone();
        if def.storage != Storage::LocalFloat {
            return Err(StoreFault::NotFloat { name: name.to_string() });
        }
        if let Some(old) = self.local_floats.remove(&key) {
            self.release(BudgetClass::Variables, (old.len() * 8) as u64);
        }
        self.local_float_sizes.insert(key, size);
        Ok(())
    }

    /// 局部浮点数组清零并释放（`ClearLocalValue` 的浮点子集）；尺寸与函数键保留。
    pub fn clear_local_float_values(&mut self) {
        let bytes: u64 = self.local_floats.values().map(|v| (v.len() * 8) as u64).sum();
        self.local_floats.clear();
        self.release(BudgetClass::Variables, bytes);
    }

    /// 进入动态浮点作用域：保存当前列并压入按 default 新分配的列（`DynamicFloatUserVar.scopeIn`）。
    pub fn float_scope_in(&mut self, id: u32) -> Result<(), StoreFault> {
        let def = self.defs.get(id as usize).cloned().ok_or(StoreFault::Internal("bad var id"))?;
        if def.storage != Storage::DynamicFloat {
            return Err(StoreFault::NotFloat { name: def.name });
        }
        let size = def.row_len as usize;
        self.charge(BudgetClass::Variables, (size * 8) as u64)?;
        if let Some(old) = self.dynamic_float_data.remove(&id) {
            self.dynamic_float_stack.entry(id).or_default().push(old);
        }
        self.dynamic_float_data.insert(id, vec![self.float_default(id); size]);
        Ok(())
    }

    /// 退出动态浮点作用域（`DynamicFloatUserVar.scopeOut`）；栈空时当前作用域失效。
    pub fn float_scope_out(&mut self, id: u32) -> Result<(), StoreFault> {
        let def = self.defs.get(id as usize).cloned().ok_or(StoreFault::Internal("bad var id"))?;
        if def.storage != Storage::DynamicFloat {
            return Err(StoreFault::NotFloat { name: def.name });
        }
        if let Some(cur) = self.dynamic_float_data.remove(&id) {
            self.release(BudgetClass::Variables, (cur.len() * 8) as u64);
        }
        if let Some(prev) = self.dynamic_float_stack.get_mut(&id).and_then(|s| s.pop()) {
            self.dynamic_float_data.insert(id, prev);
        }
        Ok(())
    }

    /// 浮点 `+=`（Kotlin `plusFloatEntry`，`VariableStore.kt:939-944`：读 → IEEE 加 → 写，
    /// 返回新值；非原子，不做 fast-math）。
    pub fn add_assign_real_def(&mut self, id: u32, indices: &[i64], delta: ErbReal) -> Result<ErbReal, StoreFault> {
        let cur = self.read_real_def(id, indices)?;
        let next = ErbReal::from_bits((cur.0 + delta.0).to_bits());
        self.write_real_def(id, indices, next)?;
        Ok(next)
    }

    pub fn add_assign_real(&mut self, name: &str, indices: &[i64], delta: ErbReal) -> Result<ErbReal, StoreFault> {
        let id = self.name_resolve(name)?;
        self.add_assign_real_def(id, indices, delta)
    }

    pub fn read_int_rt_def(&self, id: u32, indices: &[i64]) -> Result<i64, StoreFault> {
        self.read_int_rt_inner(id, indices).map_err(|f| fault(self.def_name(id), f))
    }

    pub fn write_int_rt_def(&mut self, id: u32, indices: &[i64], value: i64) -> Result<(), StoreFault> {
        self.write_int_rt_inner(id, indices, value).map_err(|f| fault(self.def_name(id), f))
    }

    pub fn read_str_rt_def(&self, id: u32, indices: &[i64]) -> Result<&ErbStr, StoreFault> {
        self.read_str_rt_inner(id, indices).map_err(|f| fault(self.def_name(id), f))
    }

    pub fn write_str_rt_def(&mut self, id: u32, indices: &[i64], value: &ErbStr) -> Result<(), StoreFault> {
        self.write_str_rt_inner(id, indices, value).map_err(|f| fault(self.def_name(id), f))
    }

    /// `+=`（运行期口径）：饱和加，i64::MAX/MIN 不溢出回绕（SafeArithmetic）。
    pub fn add_assign_int_rt_def(&mut self, id: u32, indices: &[i64], delta: i64) -> Result<i64, StoreFault> {
        let cur = self.read_int_rt_def(id, indices)?;
        let nv = cur.saturating_add(delta);
        self.write_int_rt_def(id, indices, nv)?;
        Ok(nv)
    }

    // ---------------- 按名公共 API（resolve → id API；未定义沿用输入名） ----------------

    fn name_resolve(&self, name: &str) -> Result<u32, StoreFault> {
        self.resolve(name)
    }

    pub fn read_int(&self, name: &str, indices: &[i64]) -> Result<i64, StoreFault> {
        let id = self.name_resolve(name)?;
        self.read_int_def(id, indices)
    }

    pub fn write_int(&mut self, name: &str, indices: &[i64], value: i64) -> Result<(), StoreFault> {
        let id = self.name_resolve(name)?;
        self.write_int_def(id, indices, value)
    }

    pub fn read_str(&self, name: &str, indices: &[i64]) -> Result<&ErbStr, StoreFault> {
        let id = self.name_resolve(name)?;
        self.read_str_def(id, indices)
    }

    pub fn write_str(&mut self, name: &str, indices: &[i64], value: &ErbStr) -> Result<(), StoreFault> {
        let id = self.name_resolve(name)?;
        self.write_str_def(id, indices, value)
    }

    /// 浮点读（按名）：未定义带输入名报 `未定义的变量 {name}`；非浮点报 `变量 {name} 不是浮点变量`。
    pub fn read_real(&self, name: &str, indices: &[i64]) -> Result<ErbReal, StoreFault> {
        let id = self.name_resolve(name)?;
        self.read_real_def(id, indices)
    }

    /// 浮点写（按名）：`WF` 语义 = `writeFloat(name, indices, value)`（`VarVectorsCapture.kt:325-393`）。
    pub fn write_real(&mut self, name: &str, indices: &[i64], value: ErbReal) -> Result<(), StoreFault> {
        let id = self.name_resolve(name)?;
        self.write_real_def(id, indices, value)
    }

    pub fn read_int_rt(&self, name: &str, indices: &[i64]) -> Result<i64, StoreFault> {
        let id = self.name_resolve(name)?;
        self.read_int_rt_def(id, indices)
    }

    pub fn write_int_rt(&mut self, name: &str, indices: &[i64], value: i64) -> Result<(), StoreFault> {
        let id = self.name_resolve(name)?;
        self.write_int_rt_def(id, indices, value)
    }

    pub fn read_str_rt(&self, name: &str, indices: &[i64]) -> Result<&ErbStr, StoreFault> {
        let id = self.name_resolve(name)?;
        self.read_str_rt_def(id, indices)
    }

    pub fn write_str_rt(&mut self, name: &str, indices: &[i64], value: &ErbStr) -> Result<(), StoreFault> {
        let id = self.name_resolve(name)?;
        self.write_str_rt_def(id, indices, value)
    }

    pub fn add_assign_int_rt(&mut self, name: &str, indices: &[i64], delta: i64) -> Result<i64, StoreFault> {
        let id = self.name_resolve(name)?;
        self.add_assign_int_rt_def(id, indices, delta)
    }

    // ---------------- 稀疏层观测 ----------------

    pub fn sparse_int_len(&self) -> usize {
        self.sparse_ints.len()
    }

    pub fn sparse_str_len(&self) -> usize {
        self.sparse_strs.len()
    }

    pub fn legacy_sparse_key(&self) -> bool {
        self.legacy_sparse_key
    }

    /// true = legacy（family=0，复刻 Kotlin 碰撞缺陷）；false = 固定族标签（修正口径）。
    pub fn set_legacy_sparse_key(&mut self, legacy: bool) {
        self.legacy_sparse_key = legacy;
    }

    // ---------------- 蓝图 §2.2.3 位置描述符 API ----------------

    /// 计算定义 `id` 在存储族内的线性偏移（`base` = 角色行起点 × 行宽）。
    pub fn linearize(&self, id: u32, indices: &[i64]) -> Result<VarLoc, StoreFault> {
        let def = self.defs.get(id as usize).ok_or(StoreFault::Internal("bad var id"))?;
        let slot = self.check_flat_inner(id, indices).map_err(|f| fault(&def.name, f))?;
        let base = Self::cell(def.storage, slot, def.row_len as usize);
        Ok(VarLoc {
            def: id,
            base: base as u32,
            dims: def.dims,
            rank: def.rank,
        })
    }

    fn lin_len(def: &VarDef) -> u64 {
        def.elem_count()
    }

    /// lin 是相对于该定义行内的线性偏移（叠加 loc.base 后落到 bank）。
    pub fn loc_read_int(&self, loc: VarLoc, lin: u64) -> Result<i64, StoreFault> {
        let def = self.defs.get(loc.def as usize).ok_or(StoreFault::Internal("bad var id"))?;
        if def.typ != VarType::Int {
            return Err(StoreFault::NotInt { name: def.name.clone(), actual: def.typ, user: def.is_user });
        }
        if lin >= Self::lin_len(def) {
            return Err(StoreFault::Oor { name: def.name.clone(), arg_no: 1, val: lin as i64 });
        }
        let idx = loc.base as u64 + lin;
        let (storage, col) = (def.storage, def.index as usize);
        let v = match storage {
            Storage::GInt1 => self.g_int1.get(col).and_then(|v| v.get(idx as usize)),
            Storage::GInt2 => self.g_int2.get(col).and_then(|v| v.get(idx as usize)),
            Storage::GInt3 => self.g_int3.get(col).and_then(|v| v.get(idx as usize)),
            Storage::CInt1 => self.chars.int1.get(col).and_then(|v| v.get(idx as usize)),
            Storage::CInt2 => self.chars.int2.get(col).and_then(|v| v.get(idx as usize)),
            _ => None,
        };
        v.copied().ok_or(StoreFault::BadRef)
    }

    pub fn loc_write_int(&mut self, loc: VarLoc, lin: u64, value: i64) -> Result<(), StoreFault> {
        let (name, typ, writable, storage, col, len, is_user) = {
            let def = self.defs.get(loc.def as usize).ok_or(StoreFault::Internal("bad var id"))?;
            (def.name.clone(), def.typ, def.writable, def.storage, def.index as usize, Self::lin_len(def), def.is_user)
        };
        if typ != VarType::Int {
            return Err(StoreFault::NotIntWrite { name, actual: typ, user: is_user });
        }
        if !writable {
            return Err(StoreFault::NotWritable { name });
        }
        if lin >= len {
            return Err(StoreFault::Oor { name, arg_no: 1, val: lin as i64 });
        }
        let idx = (loc.base as u64 + lin) as usize;
        let slot = match storage {
            Storage::GInt1 => self.g_int1.get_mut(col).and_then(|v| v.get_mut(idx)),
            Storage::GInt2 => self.g_int2.get_mut(col).and_then(|v| v.get_mut(idx)),
            Storage::GInt3 => self.g_int3.get_mut(col).and_then(|v| v.get_mut(idx)),
            Storage::CInt1 => self.chars.int1.get_mut(col).and_then(|v| v.get_mut(idx)),
            Storage::CInt2 => self.chars.int2.get_mut(col).and_then(|v| v.get_mut(idx)),
            _ => None,
        };
        *slot.ok_or(StoreFault::BadRef)? = value;
        Ok(())
    }

    pub fn loc_read_str(&self, loc: VarLoc, lin: u64) -> Result<&ErbStr, StoreFault> {
        let def = self.defs.get(loc.def as usize).ok_or(StoreFault::Internal("bad var id"))?;
        if def.typ != VarType::Str {
            return Err(StoreFault::NotStr { name: def.name.clone(), actual: def.typ, user: def.is_user });
        }
        if lin >= Self::lin_len(def) {
            return Err(StoreFault::Oor { name: def.name.clone(), arg_no: 1, val: lin as i64 });
        }
        let idx = (loc.base as u64 + lin) as usize;
        let (storage, col) = (def.storage, def.index as usize);
        let sid = match storage {
            Storage::GStr1 => self.g_str1.get(col).and_then(|v| v.get(idx)),
            Storage::CStr1 => self.chars.str1.get(col).and_then(|v| v.get(idx)),
            Storage::Csv => self.csv.get(col).and_then(|v| v.get(idx)),
            _ => None,
        };
        let sid = *sid.ok_or(StoreFault::BadRef)?;
        self.pool.lookup(sid).map_err(|_| StoreFault::Internal("string pool index out of range"))
    }

    /// REF 槽读：槽位位于 `loc.base + lin`（refs bank）。越界/非 REF 返回 None。
    pub fn loc_read_ref(&self, loc: VarLoc, lin: u64) -> RefVal {
        match self.defs.get(loc.def as usize) {
            Some(d) if d.storage == Storage::Ref => self
                .refs
                .get((loc.base as u64 + lin) as usize)
                .copied()
                .unwrap_or(RefVal::None),
            _ => RefVal::None,
        }
    }

    /// 把 REF 槽绑定到目标数组位置：只存描述符，目标写时由目标 loc 自身下标解析。
    /// 绑定 `REF`（标量）时 lin 恒 0；`REFARRAY`（数组别名）时 lin 同样恒 0，读写走 loc_read_*。
    pub fn loc_bind_ref(&mut self, ref_loc: VarLoc, target: VarLoc) -> Result<(), StoreFault> {
        let ref_is_ok = self
            .defs
            .get(ref_loc.def as usize)
            .map(|d| d.storage == Storage::Ref)
            .unwrap_or(false);
        if !ref_is_ok || (ref_loc.base as usize) >= self.refs.len() {
            return Err(StoreFault::BadRef);
        }
        let tdef = self.defs.get(target.def as usize).ok_or(StoreFault::BadRef)?;
        if matches!(tdef.storage, Storage::Forbid | Storage::Ref) {
            return Err(StoreFault::BadRef);
        }
        // 目标 base 必须落在该列 bank 的合法范围（行起点 + 行宽）。
        let bank_len = match tdef.storage {
            Storage::GInt1 => self.g_int1.get(tdef.index as usize).map(|v| v.len()),
            Storage::GInt2 => self.g_int2.get(tdef.index as usize).map(|v| v.len()),
            Storage::GInt3 => self.g_int3.get(tdef.index as usize).map(|v| v.len()),
            Storage::GStr1 => self.g_str1.get(tdef.index as usize).map(|v| v.len()),
            Storage::CInt1 => self.chars.int1.get(tdef.index as usize).map(|v| v.len()),
            Storage::CInt2 => self.chars.int2.get(tdef.index as usize).map(|v| v.len()),
            Storage::CStr1 => self.chars.str1.get(tdef.index as usize).map(|v| v.len()),
            Storage::Csv => self.csv.get(tdef.index as usize).map(|v| v.len()),
            Storage::Float1 => self.g_float1.get(tdef.index as usize).map(|v| v.len()),
            _ => None,
        };
        let need = target.base as u64 + tdef.row_len;
        match bank_len {
            Some(n) if need <= n as u64 => {}
            _ => return Err(StoreFault::BadRef),
        }
        self.refs[ref_loc.base as usize] = RefVal::Target(target);
        Ok(())
    }

    // ---------------- 重置 ----------------

    /// 清空全部 int/str 变量与稀疏层（`VariableStore.kt:4301-4366` 的 resetValues：
    /// 清 int/str/float 与稀疏覆盖；GLOBAL/GLOBALS 跳过——本 crate 未建模全局持久域，
    /// 由 runtime 在调用前摘出/恢复，记 TODO(verify)）。
    pub fn reset_values(&mut self) {
        for col in self.g_int1.iter_mut().chain(self.g_int2.iter_mut()).chain(self.g_int3.iter_mut()) {
            col.iter_mut().for_each(|v| *v = 0);
        }
        for col in self.chars.int1.iter_mut().chain(self.chars.int2.iter_mut()) {
            col.iter_mut().for_each(|v| *v = 0);
        }
        for col in self.g_str1.iter_mut().chain(self.chars.str1.iter_mut()) {
            col.iter_mut().for_each(|v| *v = 0);
        }
        // `resetValues()` 只清标量浮点（`VariableData.cs:668-669`）；用户静态/局部浮点
        // 归 `resetLocalValues()`（`VariableData.cs` 的 user-vars 清零路径）。
        for col in self.g_float0.iter_mut() {
            col.iter_mut().for_each(|v| *v = 0.0);
        }
        let ints = self.sparse_ints.len() as u64;
        let strs = self.sparse_strs.len() as u64;
        self.sparse_ints.clear();
        self.sparse_strs.clear();
        self.release(BudgetClass::Variables, ints * SPARSE_INT_ENTRY + strs * SPARSE_STR_ENTRY);
    }

    /// `resetLocalValues` 的浮点子集：清局部浮点数组，并把静态用户/角色浮点复位到声明初值。
    /// 标量（`L_FLOAT`/`G_FLOAT0`）与动态作用域数组不由本方法处理。
    pub fn reset_local_values(&mut self) {
        // 浮点局部与 LOCAL/ARG 同族：RESETDATA 清零已分配数组但保留尺寸与已计
        // 预算（Kotlin `resetLocalValues` 对 `floatLocalsByFunc` 逐数组 fill(0.0)，
        // 不丢实例）；只有 `clearLocalValues` 才释放（对应 `clear_local_float_values`）。
        for bank in self.local_floats.values_mut() {
            bank.fill(0.0);
        }
        // `resetLocalValues` 复位函数局部 + 非 GLOBAL、非 CONST 的静态用户变量
        // （Kotlin `VariableStore.kt:4428-4456`：`v.spec.isStatic && !isConst &&
        // !isGlobal && !def.isCharacterData`；私有静态表同闸）。CHARADATA 列不由
        // 本方法复位，故这里不碰 CFloat1/2/3；动态作用域列也不动。
        for id in 0..self.defs.len() {
            let def = self.defs[id].clone();
            if !def.writable || def.is_global {
                continue;
            }
            let d = self.float_defaults.get(id).copied().unwrap_or(0.0);
            let idx = def.index as usize;
            match def.storage {
                Storage::Float1 => {
                    if let Some(col) = self.g_float1.get_mut(idx) {
                        col.fill(d);
                    }
                }
                Storage::Float2 => {
                    if let Some(col) = self.g_float2.get_mut(idx) {
                        col.fill(d);
                    }
                }
                Storage::Float3 => {
                    if let Some(col) = self.g_float3.get_mut(idx) {
                        col.fill(d);
                    }
                }
                _ => {}
            }
        }
    }

    /// 全局用户浮点复位（`resetGlobalValues` 的浮点子集；Kotlin
    /// `VariableStore.kt:4398-4410` 遍历 `globalUserVars` 调 `setDefault`）。
    /// 只动 `is_global` 的 1D/2D/3D 用户列，不动 CHARADATA、局部列与动态列。
    pub fn reset_global_float_values(&mut self) {
        for id in 0..self.defs.len() {
            let def = self.defs[id].clone();
            if !def.is_global || def.is_chara() {
                continue;
            }
            let d = self.float_defaults.get(id).copied().unwrap_or(0.0);
            let idx = def.index as usize;
            match def.storage {
                Storage::Float1 => {
                    if let Some(col) = self.g_float1.get_mut(idx) {
                        col.fill(d);
                    }
                }
                Storage::Float2 => {
                    if let Some(col) = self.g_float2.get_mut(idx) {
                        col.fill(d);
                    }
                }
                Storage::Float3 => {
                    if let Some(col) = self.g_float3.get_mut(idx) {
                        col.fill(d);
                    }
                }
                _ => {}
            }
        }
    }

}

/// 浮点局部有效长度（Kotlin `VariableStore.kt:881-888` `resolveFloatLocalSize`）：
/// - `ARGF`：`max(档位 base, 形参声明长 float_arg)`（不进 `#LOCALFSIZE`）；
/// - `LOCALF`：`#LOCALFSIZE` 声明 `float_local > 0` 用声明（不抬档位下限），否则 `base`。
///
/// `base` = 注册表 `dims[0]`（`VariableSizes.float1D` 出厂 10，`VariableSizes.kt:136,469`）。
/// `is_argf` 对应 `def.code == VariableCode.ARGF`。结果供调用方喂 `set_local_float_size`。
pub fn resolve_local_float_size(is_argf: bool, base: usize, float_local: usize, float_arg: usize) -> usize {
    if is_argf {
        base.max(float_arg)
    } else if float_local > 0 {
        float_local
    } else {
        base
    }
}
