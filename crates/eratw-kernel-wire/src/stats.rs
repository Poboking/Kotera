//! `OP_STATS` → `KernelStats`（合同 §2.6.1；M0 固定 170 字节小端布局，无填充）。
//!
//! ```text
//! 偏移 长度 字段
//! 0    2    abi_major u16
//! 2    2    abi_minor u16
//! 4    8    heap_used u64
//! 12   8    heap_peak u64
//! 20   8    alloc_count u64
//! 28   8    heap_soft_limit u64
//! 36   64   class_committed [u64; 8]   （顺序 = BUDGET_CLASS_* 索引 0..8）
//! 100  8    mapped_program_bytes u64
//! 108  8    program_strings_bytes u64
//! 116  8    block_window_bytes u64
//! 124  4    block_blocks u32
//! 128  8    variables_bytes u64
//! 136  8    strings_live_bytes u64
//! 144  8    strings_live_count u64
//! 152  8    console_bytes u64
//! 160  8    module_bytes u64
//! 168  1    poisoned u8   （0/1）
//! 169  1    poison_class u8 （BudgetClass 序号；未 poisoned 时为 0）
//! ```
//! 合计 170 字节；M0 其余字段填 0（`KernelStats::default()` 的 abi 为当前 1.0）。

use crate::codec::{Reader, WireOut};
use crate::error::WireError;
use crate::{ABI_MAJOR, ABI_MINOR};

/// `BudgetClass::ProgramResident` 的序号。
pub const BUDGET_CLASS_PROGRAM_RESIDENT: usize = 0;
/// `BudgetClass::BlockWindow` 的序号。
pub const BUDGET_CLASS_BLOCK_WINDOW: usize = 1;
/// `BudgetClass::Variables` 的序号。
pub const BUDGET_CLASS_VARIABLES: usize = 2;
/// `BudgetClass::Strings` 的序号。
pub const BUDGET_CLASS_STRINGS: usize = 3;
/// `BudgetClass::Console` 的序号。
pub const BUDGET_CLASS_CONSOLE: usize = 4;
/// `BudgetClass::Modules` 的序号。
pub const BUDGET_CLASS_MODULES: usize = 5;
/// `BudgetClass::Saves` 的序号。
pub const BUDGET_CLASS_SAVES: usize = 6;
/// `BudgetClass::Media` 的序号。
pub const BUDGET_CLASS_MEDIA: usize = 7;
/// `class_committed` 的槽数（`BudgetClass` 固定顺序，扩展只许尾部加）。
pub const BUDGET_CLASS_COUNT: usize = 8;

/// `BudgetClass` 稳定名字表（下标即序号；`class=<n>` 的 `<n>` 即下标）。
pub const BUDGET_CLASS_NAMES: [&str; BUDGET_CLASS_COUNT] = [
    "ProgramResident",
    "BlockWindow",
    "Variables",
    "Strings",
    "Console",
    "Modules",
    "Saves",
    "Media",
];

/// `KernelStats` 的 wire 固定长度（字节）。
pub const STATS_WIRE_LEN: usize = 170;

/// `OP_STATS` 回复载荷：内核统计快照（M0 定长 170 字节）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KernelStats {
    /// 内核 ABI major（[`ABI_MAJOR`]）。
    pub abi_major: u16,
    /// 内核 ABI minor（[`ABI_MINOR`]）。
    pub abi_minor: u16,
    /// 当前内核堆占用（字节）。
    pub heap_used: u64,
    /// 内核堆峰值（字节）。
    pub heap_peak: u64,
    /// 计数分配器累计分配次数。
    pub alloc_count: u64,
    /// 堆软上限（字节；0 = 不限）。
    pub heap_soft_limit: u64,
    /// 按 [`BUDGET_CLASS_NAMES`] 顺序的显式预算占用。
    pub class_committed: [u64; BUDGET_CLASS_COUNT],
    /// mmap 的程序文件字节数（file-backed）。
    pub mapped_program_bytes: u64,
    /// 程序字符串池字节数。
    pub program_strings_bytes: u64,
    /// 块窗占用字节数。
    pub block_window_bytes: u64,
    /// 块窗驻留块数。
    pub block_blocks: u32,
    /// 变量存储占用字节数。
    pub variables_bytes: u64,
    /// 活跃字符串字节数。
    pub strings_live_bytes: u64,
    /// 活跃字符串条数。
    pub strings_live_count: u64,
    /// 控制台模型占用字节数。
    pub console_bytes: u64,
    /// 模块占用字节数。
    pub module_bytes: u64,
    /// 是否已 Poisoned（0/1）。
    pub poisoned: u8,
    /// Poison 来源的 `BudgetClass` 序号（未 poisoned 时 0）。
    pub poison_class: u8,
}

impl Default for KernelStats {
    fn default() -> Self {
        Self {
            abi_major: ABI_MAJOR,
            abi_minor: ABI_MINOR,
            heap_used: 0,
            heap_peak: 0,
            alloc_count: 0,
            heap_soft_limit: 0,
            class_committed: [0; BUDGET_CLASS_COUNT],
            mapped_program_bytes: 0,
            program_strings_bytes: 0,
            block_window_bytes: 0,
            block_blocks: 0,
            variables_bytes: 0,
            strings_live_bytes: 0,
            strings_live_count: 0,
            console_bytes: 0,
            module_bytes: 0,
            poisoned: 0,
            poison_class: 0,
        }
    }
}

impl KernelStats {
    /// 是否已 Poisoned（`poisoned != 0`）。
    pub fn is_poisoned(&self) -> bool {
        self.poisoned != 0
    }

    /// 编码到 `out`（固定 170 字节，无长度前缀）。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) {
        out.put_u16(self.abi_major);
        out.put_u16(self.abi_minor);
        out.put_u64(self.heap_used);
        out.put_u64(self.heap_peak);
        out.put_u64(self.alloc_count);
        out.put_u64(self.heap_soft_limit);
        for committed in self.class_committed {
            out.put_u64(committed);
        }
        out.put_u64(self.mapped_program_bytes);
        out.put_u64(self.program_strings_bytes);
        out.put_u64(self.block_window_bytes);
        out.put_u32(self.block_blocks);
        out.put_u64(self.variables_bytes);
        out.put_u64(self.strings_live_bytes);
        out.put_u64(self.strings_live_count);
        out.put_u64(self.console_bytes);
        out.put_u64(self.module_bytes);
        out.put_u8(self.poisoned);
        out.put_u8(self.poison_class);
    }

    /// 编码成连续字节（恒为 [`STATS_WIRE_LEN`] 字节）。
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(STATS_WIRE_LEN);
        self.encode_into(&mut out);
        out
    }

    /// 解码；长度不足报 [`WireError::Truncated`]，多余报 [`WireError::TrailingBytes`]。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let abi_major = r.read_u16()?;
        let abi_minor = r.read_u16()?;
        let heap_used = r.read_u64()?;
        let heap_peak = r.read_u64()?;
        let alloc_count = r.read_u64()?;
        let heap_soft_limit = r.read_u64()?;
        let mut class_committed = [0u64; BUDGET_CLASS_COUNT];
        for slot in &mut class_committed {
            *slot = r.read_u64()?;
        }
        let mapped_program_bytes = r.read_u64()?;
        let program_strings_bytes = r.read_u64()?;
        let block_window_bytes = r.read_u64()?;
        let block_blocks = r.read_u32()?;
        let variables_bytes = r.read_u64()?;
        let strings_live_bytes = r.read_u64()?;
        let strings_live_count = r.read_u64()?;
        let console_bytes = r.read_u64()?;
        let module_bytes = r.read_u64()?;
        let poisoned = r.read_u8()?;
        let poison_class = r.read_u8()?;
        r.finish()?;
        Ok(Self {
            abi_major,
            abi_minor,
            heap_used,
            heap_peak,
            alloc_count,
            heap_soft_limit,
            class_committed,
            mapped_program_bytes,
            program_strings_bytes,
            block_window_bytes,
            block_blocks,
            variables_bytes,
            strings_live_bytes,
            strings_live_count,
            console_bytes,
            module_bytes,
            poisoned,
            poison_class,
        })
    }
}

/// `BudgetClass` 名字（越界序号给 `None`）。
pub fn budget_class_name(index: usize) -> Option<&'static str> {
    BUDGET_CLASS_NAMES.get(index).copied()
}
