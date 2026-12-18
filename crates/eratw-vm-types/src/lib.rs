//! M0 值原语（冻结面，见 docs/CONTRACT-RUST-KERNEL.md §2.2.1 / §4.3）。
//!
//! 单线程内核：`ErbStr` 用 `Rc`（非原子引用计数）；clone = refcount++，drop 立即释放。
//! 空串 = 线程本地 `Rc` 单例（`ErbStr::empty()` 零分配）；`ErbStr` 8 字节，`Option<ErbStr>`
//! 同为 8 字节（`Rc` 的非空指针 niche，见 rust-mem-budget-design 验收表）。
#![forbid(unsafe_code)]

use std::fmt;
use std::hash::{Hash, Hasher};
use std::rc::Rc;

/// Emuera 整数：C# long / Kotlin Long 的逐位对应。
pub type ErbInt = i64;

/// 浮点（Kotlin Double 的逐位对应）。不规范化 NaN、不做 fast-math。
#[repr(transparent)]
#[derive(Clone, Copy, Default, Debug, PartialEq)]
pub struct ErbReal(pub f64);

impl ErbReal {
    #[inline]
    pub fn bits(self) -> u64 {
        self.0.to_bits()
    }
    #[inline]
    pub fn from_bits(b: u64) -> Self {
        ErbReal(f64::from_bits(b))
    }
}

/// 程序字符串池下标（erbc STRING_POOL 的 ordinal）。无哨兵值、无 0 特殊含义。
#[repr(transparent)]
#[derive(Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, Debug, Default)]
pub struct StrId(pub u32);

struct StrBuf {
    units: Box<[u16]>,
}

/// 运行时字符串值：不可变 UTF-16 代码元序列；允许孤立代理项。
///
/// 内部恒持有一个 `Rc<StrBuf>`（空串即线程本地空单例），因此
/// `size_of::<ErbStr>() == size_of::<Option<ErbStr>>() == 8`。
#[derive(Clone)]
pub struct ErbStr(Rc<StrBuf>);

thread_local! {
    /// 每线程一个空串缓冲单例；`ErbStr::empty()` 只做 `Rc::clone`（无分配）。
    static EMPTY_STR_BUF: Rc<StrBuf> = Rc::new(StrBuf {
        units: Vec::new().into_boxed_slice(),
    });
}

impl ErbStr {
    /// 空串（无分配：线程本地单例的 `Rc::clone`）。
    #[inline]
    pub fn empty() -> Self {
        EMPTY_STR_BUF.with(|e| ErbStr(Rc::clone(e)))
    }

    pub fn from_units(u: &[u16]) -> Self {
        if u.is_empty() {
            Self::empty()
        } else {
            ErbStr(Rc::new(StrBuf {
                units: u.to_vec().into_boxed_slice(),
            }))
        }
    }

    /// 便捷构造（测试 / 诊断文案）：UTF-8 `&str` 转 UTF-16 代码元。
    pub fn from_str(s: &str) -> Self {
        let units: Vec<u16> = s.encode_utf16().collect();
        Self::from_units(&units)
    }

    #[inline]
    pub fn len_units(&self) -> u32 {
        self.0.units.len() as u32
    }

    #[inline]
    pub fn units(&self) -> &[u16] {
        &self.0.units
    }

    #[inline]
    pub fn is_empty(&self) -> bool {
        self.len_units() == 0
    }

    /// 仅身份快检；相等仍按 units 比。
    pub fn ptr_eq(&self, o: &Self) -> bool {
        // 空串单例是线程本地的：跨线程比较空串也按同一身份处理。
        if self.len_units() == 0 && o.len_units() == 0 {
            return true;
        }
        Rc::ptr_eq(&self.0, &o.0)
    }

    /// 逻辑账本字节：`align8(12 + 2·len)`（PORT-BUDGET / rust-mem-budget-design）。
    /// 空串不计账。
    #[inline]
    pub fn buf_bytes(&self) -> u64 {
        if self.len_units() == 0 {
            0
        } else {
            erbstr_buf_bytes(self.len_units())
        }
    }

    /// 内部身份 id（stats 去重用；空串 0）。不是稳定 API 语义，仅用于本进程观测。
    #[inline]
    pub fn ptr_id(&self) -> usize {
        if self.len_units() == 0 {
            0
        } else {
            Rc::as_ptr(&self.0) as usize
        }
    }
}

impl fmt::Debug for ErbStr {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "ErbStr(len={})", self.len_units())
    }
}

impl fmt::Display for ErbStr {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        // 诊断/日志用；孤立代理项按替换字符显示。
        if self.len_units() == 0 {
            Ok(())
        } else {
            write!(f, "{}", String::from_utf16_lossy(self.units()))
        }
    }
}

impl PartialEq for ErbStr {
    fn eq(&self, other: &Self) -> bool {
        if self.ptr_eq(other) {
            return true;
        }
        self.len_units() == other.len_units() && self.units() == other.units()
    }
}
impl Eq for ErbStr {}

impl Hash for ErbStr {
    fn hash<H: Hasher>(&self, state: &mut H) {
        self.units().hash(state);
    }
}

/// 轻量 UTF-16 文本（M0 统一用 ErbStr）。
pub type ErbText = ErbStr;

/// 值边界：函数返回值 / 实参 / 调试快照。热路径按类型通道求值，不走此 enum 装箱。
#[derive(Clone, Debug, PartialEq)]
pub enum Value {
    Int(ErbInt),
    Real(ErbReal),
    Str(ErbStr),
}

impl Value {
    pub fn as_int(&self) -> Option<ErbInt> {
        match self {
            Value::Int(v) => Some(*v),
            _ => None,
        }
    }
    pub fn is_int(&self) -> bool {
        matches!(self, Value::Int(_))
    }
}

/// CodeEE 类（编译期/用户脚本错）；M0 只放 Other + 少量占位项，`#[non_exhaustive]`。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum CodeErrorKind {
    Other,
    Unsupported,
}

/// ExeEE 类（执行期错）；M0 只放 M0 需要的子集，`#[non_exhaustive]`。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum ExecErrorKind {
    Other,
    UnsupportedStatement,
    UnsupportedExpression,
    InvalidOpcode,
    SiteMismatch,
    UnknownFunction,
    ArgumentCount,
    DivisionByZero,
    StackOverflow,
    ExpressionDepth,
    InvalidOperand,
    OutOfMemory,
    Internal,
}

/// Emuera 语义错误。
#[derive(Debug, Clone, PartialEq)]
#[non_exhaustive]
pub enum ErbError {
    Code {
        kind: CodeErrorKind,
        message: ErbText,
        line: i32,
    },
    Exec {
        kind: ExecErrorKind,
        message: ErbText,
        line: i32,
    },
    Internal {
        at: &'static str,
        detail: String,
    },
    Aborted,
}

impl ErbError {
    /// 稳定显示文本（`<kind>: <message>`；M0 不要求与 Kotlin 文案逐字等同）。
    pub fn display_text(&self) -> String {
        match self {
            ErbError::Code { kind, message, .. } => format!("code:{kind:?}: {message}"),
            ErbError::Exec { kind, message, .. } => format!("exec:{kind:?}: {message}"),
            ErbError::Internal { at, detail } => format!("internal:{at}: {detail}"),
            ErbError::Aborted => "aborted".to_string(),
        }
    }
}

/// ABI 信封头（蓝图 §4.3 types：size/abi_major/abi_minor/flags/caller_api）。
/// 规则：`size >= 12` 才读前 12 字节，其余按 size 取（caller_api 需 size ≥ 20）。
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct AbiHeader {
    pub size: u32,
    pub abi_major: u16,
    pub abi_minor: u16,
    pub flags: u32,
    pub caller_api: u64,
}

impl AbiHeader {
    pub const SIZE: u32 = core::mem::size_of::<AbiHeader>() as u32;
    pub const ABI_MAJOR: u16 = 1;
    pub const ABI_MINOR: u16 = 0;
    pub const CURRENT: AbiHeader = AbiHeader {
        size: Self::SIZE,
        abi_major: Self::ABI_MAJOR,
        abi_minor: Self::ABI_MINOR,
        flags: 0,
        caller_api: 0,
    };
    /// 前缀兼容判断：size ≥ 12 且主版本一致。
    pub const fn is_compatible(&self) -> bool {
        self.size >= 12 && self.abi_major == Self::ABI_MAJOR
    }
}

/// 主机能力位（蓝图 §2.4 端口分层的位表）。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct HostCaps(pub u32);

impl HostCaps {
    pub const TEXT_WRITE: u32 = 1 << 0;
    pub const TEXT_INPUT: u32 = 1 << 1;
    pub const TIME: u32 = 1 << 2;
    pub const RNG: u32 = 1 << 3;
    pub const FILE_IO: u32 = 1 << 4;
    pub const LOG: u32 = 1 << 5;
    pub const DIAGNOSTICS: u32 = 1 << 6;
    pub const HOST_BRANCH: u32 = 1 << 7;

    pub const fn contains(self, bits: u32) -> bool {
        (self.0 & bits) == bits
    }
    pub fn insert(&mut self, bits: u32) {
        self.0 |= bits;
    }
}

/// 主机调用（窄信封；M0 只占位，语义层 M5/M6 对齐）。
#[derive(Clone, Debug, PartialEq)]
#[non_exhaustive]
pub enum HostCall {
    TextWrite { text: ErbStr },
    Log { level: u8, message: String },
    Service { name: String, args: Vec<Value> },
}

/// 对齐到 8 字节。
#[inline]
pub const fn align8(n: usize) -> usize {
    (n + 7) & !7
}

/// StrBuf 头逻辑字节（rust-mem-budget-design：`align8(12 + 2·len)` 口径）。
pub const ERBSTR_HEADER_BYTES: usize = 12;

/// `ErbStr` 缓冲逻辑账本字节：`align8(12 + 2·len_units)`。
#[inline]
pub fn erbstr_buf_bytes(len_units: u32) -> u64 {
    align8(ERBSTR_HEADER_BYTES + 2 * len_units as usize) as u64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn erbstr_basics() {
        let e = ErbStr::empty();
        assert!(e.is_empty());
        assert_eq!(e.len_units(), 0);
        assert_eq!(e.units(), &[] as &[u16]);
        assert_eq!(e.buf_bytes(), 0);

        let s = ErbStr::from_units(&[0x3042, 0x3044]);
        assert_eq!(s.len_units(), 2);
        assert_eq!(s.units(), &[0x3042, 0x3044]);
        let c = s.clone();
        assert!(s.ptr_eq(&c));
        assert_eq!(s, c);
        assert_eq!(s.buf_bytes(), align8(12 + 4) as u64);

        let lone = ErbStr::from_units(&[0xD800]);
        assert_eq!(lone.len_units(), 1);
        assert_eq!(lone.units()[0], 0xD800);
    }

    #[test]
    fn erbstr_eq_and_empty_identity() {
        assert!(ErbStr::empty().ptr_eq(&ErbStr::empty()));
        let a = ErbStr::from_units(&[1, 2]);
        let b = ErbStr::from_units(&[1, 2]);
        assert!(!a.ptr_eq(&b));
        assert_eq!(a, b);
    }

    #[test]
    fn erbstr_size_is_8() {
        assert_eq!(core::mem::size_of::<ErbStr>(), 8);
        assert_eq!(core::mem::size_of::<Option<ErbStr>>(), 8);
        assert_eq!(core::mem::size_of::<StrId>(), 4);
        assert_eq!(core::mem::size_of::<ErbReal>(), 8);
    }

    #[test]
    fn real_bits_roundtrip() {
        let r = ErbReal(f64::from_bits(0x7ff8_0000_0000_0001)); // NaN payload
        assert_eq!(ErbReal::from_bits(r.bits()).bits(), 0x7ff8_0000_0000_0001);
        assert_eq!(ErbReal(-0.0).bits(), 0x8000_0000_0000_0000);
    }

    #[test]
    fn abi_and_bytes() {
        assert_eq!(align8(12), 16);
        assert_eq!(align8(13), 16);
        assert_eq!(align8(19), 24);
        assert_eq!(AbiHeader::SIZE, 24);
        assert!(AbiHeader::CURRENT.is_compatible());
        assert_eq!(AbiHeader::CURRENT.abi_major, 1);
        let mut small = AbiHeader::CURRENT;
        small.size = 8;
        assert!(!small.is_compatible());
        let mut caps = HostCaps::default();
        caps.insert(HostCaps::TEXT_WRITE | HostCaps::TIME);
        assert!(caps.contains(HostCaps::TEXT_WRITE | HostCaps::TIME));
        assert!(!caps.contains(HostCaps::RNG));
    }
}
