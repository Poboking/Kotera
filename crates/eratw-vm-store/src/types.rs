//! 蓝图 §2.2 冻结原语占位实现。
//!
//! `eratw-vm-types` 尚未落盘（w-k0-exec 独占该 crate）。本文件按蓝图 §2.2.1 的
//! 外部可见签名提供最小实现，store 内部只通过这里引用这些类型；接线时把本模块
//! 换成 `pub use eratw_vm_types::{ErbInt, ErbReal, ErbStr, StrId};` 即可。

use std::rc::Rc;

/// 蓝图 §2.2.1：`ErbInt = i64`。
pub type ErbInt = i64;

/// 蓝图 §2.2.1：`ErbReal(pub f64)`，按 `bits()/from_bits` 比等（§2.2.4）。
#[derive(Clone, Copy, Debug, Default)]
pub struct ErbReal(pub f64);

impl ErbReal {
    #[inline]
    pub fn bits(self) -> u64 {
        self.0.to_bits()
    }
    #[inline]
    pub fn from_bits(bits: u64) -> Self {
        ErbReal(f64::from_bits(bits))
    }
}

impl PartialEq for ErbReal {
    fn eq(&self, other: &Self) -> bool {
        self.bits() == other.bits()
    }
}
impl Eq for ErbReal {}
impl std::hash::Hash for ErbReal {
    fn hash<H: std::hash::Hasher>(&self, state: &mut H) {
        self.bits().hash(state);
    }
}

/// 蓝图 §2.2.1：编译器字符串池 id。
#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug, Default)]
#[repr(transparent)]
pub struct StrId(pub u32);

/// 蓝图 §2.2.1：运行时字符串值（UTF-16 代码元载体，R1 默认口径）。
///
/// 占位实现用 `Rc<[u16]>` 共享；正式 types crate 交付后可原样替换而不改 store API。
#[derive(Clone)]
pub struct ErbStr {
    units: Rc<[u16]>,
}

impl ErbStr {
    #[inline]
    pub fn empty() -> Self {
        ErbStr { units: Rc::from([] as [u16; 0]) }
    }

    #[inline]
    pub fn from_units(units: &[u16]) -> Self {
        ErbStr { units: Rc::from(units) }
    }

    #[inline]
    pub fn from_str(s: &str) -> Self {
        let v: Vec<u16> = s.encode_utf16().collect();
        ErbStr { units: Rc::from(v.into_boxed_slice()) }
    }

    #[inline]
    pub fn len_units(&self) -> usize {
        self.units.len()
    }

    #[inline]
    pub fn units(&self) -> &[u16] {
        &self.units
    }

    #[inline]
    pub fn is_empty(&self) -> bool {
        self.units.is_empty()
    }

    #[inline]
    pub fn ptr_eq(&self, other: &ErbStr) -> bool {
        Rc::ptr_eq(&self.units, &other.units)
    }
}

impl PartialEq for ErbStr {
    fn eq(&self, other: &Self) -> bool {
        self.ptr_eq(other) || self.units == other.units
    }
}
impl Eq for ErbStr {}

impl std::hash::Hash for ErbStr {
    fn hash<H: std::hash::Hasher>(&self, state: &mut H) {
        self.units.hash(state);
    }
}

impl std::fmt::Debug for ErbStr {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{:?}", String::from_utf16_lossy(&self.units))
    }
}

impl std::fmt::Display for ErbStr {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&String::from_utf16_lossy(&self.units))
    }
}

impl From<&str> for ErbStr {
    fn from(s: &str) -> Self {
        ErbStr::from_str(s)
    }
}
