//! 端口层（蓝图 §2.4 / §4.2）。
//!
//! M0 的最小内容：日志口 + 单线程预算账本（`HeapBudget` / `BudgetClass`）。
//! 预算账本落在 ports（而非另建 eratw-vm-mem）：蓝图 §3.3 把 ports 划给 k0-exec，
//! `KernelAlloc` trait 作为 M0 的占位端口先放在这里，供后续全局分配器接线。
//!
//! 计数策略（rust-mem-budget-design）：单线程内核，计数一律 `Cell` 非原子；
//! 释放递减；软上限只做 try_charge 判定，不参与 native 内存回收。
#![forbid(unsafe_code)]

use std::cell::Cell;

use eratw_vm_types::AbiHeader;

/// 预算类别（与 eratw-kernel-wire `stats.rs` 的 BUDGET_CLASS_* 常量同序）。
#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum BudgetClass {
    ProgramResident = 0,
    BlockWindow = 1,
    Variables = 2,
    Strings = 3,
    Console = 4,
    Modules = 5,
    Saves = 6,
    Media = 7,
}

impl BudgetClass {
    pub const COUNT: usize = 8;

    pub const fn index(self) -> usize {
        self as usize
    }

    pub const fn from_u8(v: u8) -> Option<BudgetClass> {
        match v {
            0 => Some(BudgetClass::ProgramResident),
            1 => Some(BudgetClass::BlockWindow),
            2 => Some(BudgetClass::Variables),
            3 => Some(BudgetClass::Strings),
            4 => Some(BudgetClass::Console),
            5 => Some(BudgetClass::Modules),
            6 => Some(BudgetClass::Saves),
            7 => Some(BudgetClass::Media),
            _ => None,
        }
    }
}

/// 一次 try_charge 被软上限拒绝时的观测。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct BudgetError {
    pub class: BudgetClass,
    /// 本次申请字节数。
    pub requested: u64,
    /// 拒绝时该类别的已记字节。
    pub class_live: u64,
    /// 拒绝时总已记字节。
    pub live: u64,
    /// 当时软上限（0 = 未设上限）。
    pub limit: u64,
}

/// 预算快照（OP_STATS / FFI 填充用）。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct BudgetSnapshot {
    pub live: u64,
    pub peak: u64,
    pub alloc_count: u64,
    pub limit: u64,
    pub class_live: [u64; BudgetClass::COUNT],
}

/// 单线程非原子预算账本。
///
/// - `limit() == 0` 表示未设软上限（不拒绝任何申请）。
/// - `try_charge` 成功才记账；失败不改动任何计数。
/// - `release` 饱和递减，不允许把 live 减成负数。
#[derive(Debug, Default)]
pub struct HeapBudget {
    limit: Cell<u64>,
    live: Cell<u64>,
    peak: Cell<u64>,
    alloc_count: Cell<u64>,
    class_live: Cell<[u64; BudgetClass::COUNT]>,
}

impl HeapBudget {
    pub const fn new() -> Self {
        HeapBudget {
            limit: Cell::new(0),
            live: Cell::new(0),
            peak: Cell::new(0),
            alloc_count: Cell::new(0),
            class_live: Cell::new([0; BudgetClass::COUNT]),
        }
    }

    #[inline]
    pub fn limit(&self) -> u64 {
        self.limit.get()
    }

    /// 设置软上限（0 = 不限）。只影响之后的 try_charge 判定，不回退已记字节。
    #[inline]
    pub fn set_limit(&self, bytes: u64) {
        self.limit.set(bytes);
    }

    #[inline]
    pub fn live(&self) -> u64 {
        self.live.get()
    }

    #[inline]
    pub fn peak(&self) -> u64 {
        self.peak.get()
    }

    #[inline]
    pub fn alloc_count(&self) -> u64 {
        self.alloc_count.get()
    }

    #[inline]
    pub fn class_live(&self, class: BudgetClass) -> u64 {
        self.class_live.get()[class.index()]
    }

    /// 预检：本次 `bytes` 是否会被拒绝（不改状态）。
    #[inline]
    pub fn check(&self, class: BudgetClass, bytes: u64) -> Result<(), BudgetError> {
        let limit = self.limit.get();
        let live = self.live.get();
        let class_live = self.class_live.get()[class.index()];
        if limit != 0 && live.saturating_add(bytes) > limit {
            Err(BudgetError {
                class,
                requested: bytes,
                class_live,
                live,
                limit,
            })
        } else {
            Ok(())
        }
    }

    /// 申请并从账本扣减；成功返回，失败不改任何计数。
    pub fn try_charge(&self, class: BudgetClass, bytes: u64) -> Result<(), BudgetError> {
        self.check(class, bytes)?;
        if bytes == 0 {
            return Ok(());
        }
        let new_live = self.live.get().saturating_add(bytes);
        self.live.set(new_live);
        if new_live > self.peak.get() {
            self.peak.set(new_live);
        }
        self.alloc_count.set(self.alloc_count.get().wrapping_add(1));
        let mut c = self.class_live.get();
        c[class.index()] = c[class.index()].saturating_add(bytes);
        self.class_live.set(c);
        Ok(())
    }

    /// 释放已记字节（饱和递减）。
    pub fn release(&self, class: BudgetClass, bytes: u64) {
        if bytes == 0 {
            return;
        }
        // 只按该类实际持有的量释放：避免「释放空类」把总账减穿，破坏 live == Σ class_live。
        let mut c = self.class_live.get();
        let held = c[class.index()];
        let dec = bytes.min(held);
        if dec == 0 {
            return;
        }
        c[class.index()] = held - dec;
        self.class_live.set(c);
        self.live.set(self.live.get().saturating_sub(dec));
    }

    /// 快照。
    pub fn snapshot(&self) -> BudgetSnapshot {
        BudgetSnapshot {
            live: self.live.get(),
            peak: self.peak.get(),
            alloc_count: self.alloc_count.get(),
            limit: self.limit.get(),
            class_live: self.class_live.get(),
        }
    }
}

/// 分配器端口（M0 占位；§R2：内核原生分配统一记账，后续换全局分配器时实现此 trait）。
pub trait KernelAlloc {
    fn try_charge(&self, class: BudgetClass, bytes: u64) -> Result<(), BudgetError>;
    fn release(&self, class: BudgetClass, bytes: u64);
    fn set_limit(&self, bytes: u64);
    fn limit(&self) -> u64;
    fn snapshot(&self) -> BudgetSnapshot;
}

impl KernelAlloc for HeapBudget {
    fn try_charge(&self, class: BudgetClass, bytes: u64) -> Result<(), BudgetError> {
        HeapBudget::try_charge(self, class, bytes)
    }
    fn release(&self, class: BudgetClass, bytes: u64) {
        HeapBudget::release(self, class, bytes)
    }
    fn set_limit(&self, bytes: u64) {
        HeapBudget::set_limit(self, bytes)
    }
    fn limit(&self) -> u64 {
        HeapBudget::limit(self)
    }
    fn snapshot(&self) -> BudgetSnapshot {
        HeapBudget::snapshot(self)
    }
}

/// 日志级别。
#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LogLevel {
    Error = 0,
    Warn = 1,
    Info = 2,
    Debug = 3,
    Trace = 4,
}

/// 日志端口（M0 最小口；端口实现由宿主/壳层提供）。
pub trait LogPort {
    fn log(&mut self, level: LogLevel, message: &str);
}

/// ABI 信封兼容判断（与 types::AbiHeader 一致：size ≥ 12 且主版本 1）。
pub fn abi_header_compatible(h: &AbiHeader) -> bool {
    h.is_compatible()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn budget_unlimited_by_default() {
        let b = HeapBudget::new();
        assert_eq!(b.limit(), 0);
        assert!(b.try_charge(BudgetClass::Strings, u64::MAX / 2).is_ok());
        assert_eq!(b.live(), u64::MAX / 2);
        assert_eq!(b.peak(), u64::MAX / 2);
        assert_eq!(b.class_live(BudgetClass::Strings), u64::MAX / 2);
        assert_eq!(b.class_live(BudgetClass::Variables), 0);
    }

    #[test]
    fn budget_limit_rejects_without_mutation() {
        let b = HeapBudget::new();
        b.set_limit(100);
        assert!(b.try_charge(BudgetClass::Variables, 60).is_ok());
        let err = b.try_charge(BudgetClass::Console, 50).unwrap_err();
        assert_eq!(
            err,
            BudgetError {
                class: BudgetClass::Console,
                requested: 50,
                class_live: 0,
                live: 60,
                limit: 100
            }
        );
        assert_eq!(b.live(), 60);
        assert_eq!(b.class_live(BudgetClass::Console), 0);
        assert!(b.try_charge(BudgetClass::Variables, 40).is_ok());
        assert_eq!(b.peak(), 100);
        b.release(BudgetClass::Variables, 70);
        assert_eq!(b.live(), 30);
        assert_eq!(b.class_live(BudgetClass::Variables), 30);
        assert_eq!(b.peak(), 100);
        assert_eq!(b.alloc_count(), 2);
    }

    #[test]
    fn budget_saturates_and_trait_bridge() {
        let b: &dyn KernelAlloc = &HeapBudget::new();
        b.set_limit(64);
        assert!(b.try_charge(BudgetClass::ProgramResident, 64).is_ok());
        assert!(b.try_charge(BudgetClass::Media, 1).is_err());
        b.release(BudgetClass::Media, 999); // 不会把总量减到负
        assert_eq!(b.snapshot().live, 64);
        assert_eq!(BudgetClass::COUNT, 8);
        assert_eq!(BudgetClass::from_u8(3), Some(BudgetClass::Strings));
        assert_eq!(BudgetClass::from_u8(8), None);
    }

    #[test]
    fn budget_zero_bytes_charge_noops() {
        let b = HeapBudget::new();
        assert!(b.try_charge(BudgetClass::Variables, 0).is_ok());
        assert_eq!(b.alloc_count(), 0);
    }
}
