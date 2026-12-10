//! 纯代码的快速哈希器（rustc-hash 的 FxHash 同口径，无新 crate）。
//!
//! 用在**只在乎查找/插入速度**的内部索引表上（池去重表、节点去重表）：键是短串或
//! 整数元组，SipHash 的加密强度在这里纯属开销。哈希值只决定桶位，**不进入产物**：
//! 池序由插入顺序（`items` 向量）决定，任何会迭代映射表的代码都不受本模块影响。
//! 常数取 rustc-hash 的同一个乘子，保证与既有生态实现同量级。

use std::collections::{HashMap, HashSet};
use std::hash::{BuildHasherDefault, Hasher};

const SEED: u64 = 0x51_7c_c1_b7_27_22_0a_95;

/// FxHash 64 位状态机。
#[derive(Default, Clone, Copy)]
pub struct FxHasher {
    hash: u64,
}

impl FxHasher {
    #[inline]
    fn add_to_hash(&mut self, i: u64) {
        self.hash = (self.hash.rotate_left(5) ^ i).wrapping_mul(SEED);
    }
}

impl Hasher for FxHasher {
    #[inline]
    fn write(&mut self, mut bytes: &[u8]) {
        while bytes.len() >= 8 {
            let word = u64::from_le_bytes(bytes[..8].try_into().unwrap());
            self.add_to_hash(word);
            bytes = &bytes[8..];
        }
        if bytes.len() >= 4 {
            let word = u32::from_le_bytes(bytes[..4].try_into().unwrap()) as u64;
            self.add_to_hash(word);
            bytes = &bytes[4..];
        }
        for &b in bytes {
            self.add_to_hash(b as u64);
        }
    }

    #[inline]
    fn write_u8(&mut self, i: u8) {
        self.add_to_hash(i as u64);
    }

    #[inline]
    fn write_u16(&mut self, i: u16) {
        self.add_to_hash(i as u64);
    }

    #[inline]
    fn write_u32(&mut self, i: u32) {
        self.add_to_hash(i as u64);
    }

    #[inline]
    fn write_u64(&mut self, i: u64) {
        self.add_to_hash(i);
    }

    #[inline]
    fn write_usize(&mut self, i: usize) {
        self.add_to_hash(i as u64);
    }

    #[inline]
    fn finish(&self) -> u64 {
        self.hash
    }
}

pub type FxBuildHasher = BuildHasherDefault<FxHasher>;
pub type FxHashMap<K, V> = HashMap<K, V, FxBuildHasher>;
pub type FxHashSet<K> = HashSet<K, FxBuildHasher>;

/// 带容量的构造（`HashMap::with_capacity` 在自定义 hasher 下没有捷径）。
pub fn fx_map_with_capacity<K, V>(n: usize) -> FxHashMap<K, V> {
    HashMap::with_capacity_and_hasher(n, FxBuildHasher::default())
}

/// 单次 bytes → u64（顺序无关摘要的构件，见 [`OrderedDigest`]）。
#[inline]
pub fn hash_bytes(data: &[u8]) -> u64 {
    let mut h = FxHasher::default();
    h.write(data);
    h.finish()
}

/// **顺序无关**的内容摘要（用于「集合内容指纹」：函数表、声明表这类按名字可重排的表）。
///
/// 每个条目先取 FxHash，再按「加和 + 旋转异或 + 计数」三条不变量合成 16 字节 —— 同一集合
/// 无论迭代顺序如何都得到同一结果，且两条不变量同时碰撞的概率远低于单条。
/// 不排序 12 万条字符串（省 0.1 s 量级），碰撞面由最后的 sha256 再压一层。
#[derive(Default)]
pub struct OrderedDigest {
    sum: u64,
    xr: u64,
    count: u64,
}

impl OrderedDigest {
    pub fn new(tag: &str) -> Self {
        let mut d = Self::default();
        d.add_bytes(tag.as_bytes());
        d
    }

    #[inline]
    pub fn add_bytes(&mut self, data: &[u8]) {
        let v = hash_bytes(data);
        self.sum = self.sum.wrapping_add(v);
        self.xr ^= v.rotate_left(32);
        self.count = self.count.wrapping_add(1);
    }

    /// 条目 = `key` + 子字段串（子字段由调用方拼好，避免多次哈希）。
    #[inline]
    pub fn add_item(&mut self, parts: &[&[u8]]) {
        let mut h = FxHasher::default();
        for p in parts {
            h.write(p);
            h.write_u8(0);
        }
        let v = h.finish();
        self.sum = self.sum.wrapping_add(v);
        self.xr ^= v.rotate_left(32);
        self.count = self.count.wrapping_add(1);
    }

    /// 收尾成 64 位十六进制（`sha256(sum|xor|count)` 前 16 字节）。
    pub fn finish_hex(&self) -> String {
        let mut buf = [0u8; 24];
        buf[..8].copy_from_slice(&self.sum.to_le_bytes());
        buf[8..16].copy_from_slice(&self.xr.to_le_bytes());
        buf[16..24].copy_from_slice(&self.count.to_le_bytes());
        crate::types::sha256_hex(&buf)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::hash::{Hash, Hasher};

    #[test]
    fn hashes_differ_for_adjacent_strings() {
        let mut a = FxHasher::default();
        let mut b = FxHasher::default();
        "abc".hash(&mut a);
        "abd".hash(&mut b);
        assert_ne!(a.finish(), b.finish());
    }

    #[test]
    fn deterministic_across_instances() {
        let h = |s: &str| {
            let mut x = FxHasher::default();
            s.hash(&mut x);
            x.finish()
        };
        assert_eq!(h("hello"), h("hello"));
        assert_ne!(h("hello"), h("hellp"));
    }
}
