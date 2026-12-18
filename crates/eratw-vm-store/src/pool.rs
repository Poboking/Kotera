//! `StringTable` / `StrId` 池。
//!
//! 语义照 Kotlin `vars/StringTable.kt`：id 0 = 空串；intern 去重；`chars_total` 按
//! UTF-16 代码元计（R1）；`compact(live)` 0→0、未保活→-1、保活按旧 id 升序重排。
//! 与 POC 的差异：键与值都是 UTF-16 单元序列（`ErbStr`），不做 UTF-8 `String` 近似。

use std::collections::HashMap;

use crate::error::StoreFault;
use crate::types::ErbStr;

#[derive(Debug)]
pub struct StringTable {
    ids: HashMap<Vec<u16>, u32>,
    values: Vec<ErbStr>,
    chars: u64,
}

impl Default for StringTable {
    fn default() -> Self {
        Self::new()
    }
}

impl StringTable {
    pub fn new() -> Self {
        StringTable {
            ids: HashMap::new(),
            values: vec![ErbStr::empty()],
            chars: 0,
        }
    }

    /// 按 UTF-16 单元序列驻留。空串恒为 id 0。
    pub fn intern_units(&mut self, units: &[u16]) -> u32 {
        if units.is_empty() {
            return 0;
        }
        if let Some(&id) = self.ids.get(units) {
            return id;
        }
        let id = self.values.len() as u32;
        self.values.push(ErbStr::from_units(units));
        self.chars += units.len() as u64;
        self.ids.insert(units.to_vec(), id);
        id
    }

    /// 便捷入口：按 UTF-8 `&str` 编码为 UTF-16 后驻留。
    pub fn intern(&mut self, s: &str) -> u32 {
        let units: Vec<u16> = s.encode_utf16().collect();
        self.intern_units(&units)
    }

    pub fn lookup(&self, id: u32) -> Result<&ErbStr, StoreFault> {
        self.values
            .get(id as usize)
            .ok_or(StoreFault::PoolOutOfRange { id, size: self.values.len() })
    }

    pub fn len(&self) -> usize {
        self.values.len()
    }

    pub fn is_empty(&self) -> bool {
        self.values.is_empty()
    }

    pub fn chars_total(&self) -> u64 {
        self.chars
    }

    /// 保活压缩：返回旧 id → 新 id 映射（-1 = 死亡）。`live[0]` 恒为 true（空串）。
    pub fn compact(&mut self, live: &[bool]) -> Vec<i32> {
        let old = std::mem::take(&mut self.values);
        let mut remap = vec![-1i32; old.len()];
        if remap.is_empty() {
            self.values.push(ErbStr::empty());
            return remap;
        }
        remap[0] = 0;
        let kept_cap = old.len().min(live.iter().filter(|b| **b).count() + 1);
        let mut kept: Vec<ErbStr> = Vec::with_capacity(kept_cap);
        kept.push(ErbStr::empty());
        let mut kept_chars: u64 = 0;
        for i in 1..old.len() {
            if i < live.len() && live[i] {
                remap[i] = kept.len() as i32;
                kept_chars += old[i].len_units() as u64;
                kept.push(old[i].clone());
            }
        }
        if kept.len() == old.len() {
            // 无死亡条目：只刷新 chars，id 原样，不重建 map（Kotlin 同形）。
            self.chars = kept_chars;
            self.values = kept;
            return remap;
        }
        let mut ids: HashMap<Vec<u16>, u32> = HashMap::with_capacity(kept.len());
        for (idx, s) in kept.iter().enumerate().skip(1) {
            ids.insert(s.units().to_vec(), idx as u32);
        }
        self.ids = ids;
        self.values = kept;
        self.chars = kept_chars;
        remap
    }
}
