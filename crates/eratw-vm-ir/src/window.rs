//! `BlockWindow`：语句块窗（LRU，可逐出/重建，预算门控）。
//!
//! 语义（契约 §2.3/§2.4）：窗口只缓存 `Block`；逐出 = 丢弃（重进块从
//! `ProgramImage` 重建，纯函数、语义不变）。新块入窗前按 `WindowBudget`
//! （`BudgetClass::BlockWindow`）`try_charge(bytes)`；不足时先逐出最冷且不在
//! `protected`（当前执行/调用栈涉及块）内的块并重试一次（可循环逐出直到装下或
//! 无可逐出块）；仍不足 → `LoadError::Budget`。窗口满 `max_blocks` 时同样逐出
//! 最冷块（protected 块不逐出；若 protected 占满则返回 `LoadError::Format`）。

use crate::block::{Block, WindowBudget};
use crate::error::LoadError;

struct Entry {
    block_id: u32,
    block: Block,
    last_use: u64,
    charged: u64,
}

/// 块窗：按块号取块（缺则重建），LRU 逐出，预算记账。
pub struct BlockWindow {
    max_blocks: u32,
    entries: Vec<Entry>,
    tick: u64,
    budget: Option<Box<dyn WindowBudget>>,
    evictions: u64,
    builds: u64,
    window_bytes: u64,
}

impl std::fmt::Debug for BlockWindow {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("BlockWindow")
            .field("max_blocks", &self.max_blocks)
            .field("blocks", &self.entries.len())
            .field("window_bytes", &self.window_bytes)
            .field("evictions", &self.evictions)
            .field("builds", &self.builds)
            .finish()
    }
}

impl Default for BlockWindow {
    fn default() -> Self {
        Self::new(0)
    }
}

impl BlockWindow {
    /// `max_blocks = 0` → 默认 8（契约 `LoadOptions` 同口径）。
    pub fn new(max_blocks: u32) -> Self {
        BlockWindow {
            max_blocks: if max_blocks == 0 { 8 } else { max_blocks },
            entries: Vec::new(),
            tick: 0,
            budget: None,
            evictions: 0,
            builds: 0,
            window_bytes: 0,
        }
    }

    pub fn with_budget(max_blocks: u32, budget: Box<dyn WindowBudget>) -> Self {
        let mut w = Self::new(max_blocks);
        w.budget = Some(budget);
        w
    }

    pub fn set_budget(&mut self, budget: Option<Box<dyn WindowBudget>>) {
        self.budget = budget;
    }

    pub fn max_blocks(&self) -> u32 {
        self.max_blocks
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    pub fn window_bytes(&self) -> u64 {
        self.window_bytes
    }

    pub fn evictions(&self) -> u64 {
        self.evictions
    }

    pub fn builds(&self) -> u64 {
        self.builds
    }

    pub fn contains(&self, block_id: u32) -> bool {
        self.entries.iter().any(|e| e.block_id == block_id)
    }

    /// 取块缓存（命中则刷新 LRU 时间戳）。
    pub fn get(&mut self, block_id: u32) -> Option<&Block> {
        let tick = self.next_tick();
        if let Some(e) = self.entries.iter_mut().find(|e| e.block_id == block_id) {
            e.last_use = tick;
            return Some(&e.block);
        }
        None
    }

    fn next_tick(&mut self) -> u64 {
        self.tick += 1;
        self.tick
    }

    fn lru_victim(&self, protected: &[u32]) -> Option<usize> {
        self.entries
            .iter()
            .enumerate()
            .filter(|(_, e)| !protected.contains(&e.block_id))
            .min_by_key(|(_, e)| e.last_use)
            .map(|(i, _)| i)
    }

    fn drop_entry(&mut self, idx: usize) {
        let e = self.entries.remove(idx);
        self.window_bytes = self.window_bytes.saturating_sub(e.charged);
        if let Some(b) = self.budget.as_mut() {
            b.release(e.charged);
        }
        self.evictions += 1;
    }

    fn evict_for_capacity(&mut self, protected: &[u32]) -> Result<(), LoadError> {
        while self.entries.len() as u32 >= self.max_blocks {
            let Some(v) = self.lru_victim(protected) else {
                return Err(LoadError::Format(format!(
                    "块窗满载（{} 块）且全部受保护，无法再容纳新块",
                    self.max_blocks
                )));
            };
            self.drop_entry(v);
        }
        Ok(())
    }

    fn try_charge(&mut self, bytes: u64, protected: &[u32]) -> Result<(), LoadError> {
        if self.budget.is_none() {
            return Ok(());
        }
        loop {
            let res = match self.budget.as_mut() {
                Some(b) => b.try_charge(bytes),
                None => return Ok(()),
            };
            match res {
                Ok(()) => return Ok(()),
                Err((committed, limit)) => {
                    // 先逐出最冷块（非 protected）再试；无可逐出 ⇒ 报预算不足。
                    match self.lru_victim(protected) {
                        Some(v) => {
                            self.drop_entry(v);
                            continue;
                        }
                        None => {
                            return Err(LoadError::Budget { requested: bytes, committed, limit });
                        }
                    }
                }
            }
        }
    }

    /// 取块：命中刷新 LRU；未命中用 `build` 重建并入窗。
    ///
    /// `protected`：本轮不可逐出的块号（当前执行块、调用栈涉及块）。
    pub fn acquire<'a, F>(
        &'a mut self,
        block_id: u32,
        protected: &[u32],
        build: F,
    ) -> Result<&'a Block, LoadError>
    where
        F: FnOnce(u32, &mut Block) -> Result<(), LoadError>,
    {
        let tick = self.next_tick();
        if let Some(pos) = self.entries.iter().position(|e| e.block_id == block_id) {
            self.entries[pos].last_use = tick;
            return Ok(&self.entries[pos].block);
        }
        // 先建到临时块，拿到精确字节数后再过预算闸。
        let mut fresh = Block::default();
        build(block_id, &mut fresh)?;
        fresh.refresh_bytes();
        let bytes = fresh.bytes;
        self.evict_for_capacity(protected)?;
        self.try_charge(bytes, protected)?;
        self.builds += 1;
        self.window_bytes += bytes;
        self.entries.push(Entry {
            block_id,
            block: fresh,
            last_use: tick,
            charged: bytes,
        });
        Ok(&self.entries.last().unwrap().block)
    }

    /// 只重建不缓存（一次性块）的辅助入口——仍走预算（charge→立即 release）。
    pub fn load_transient<F>(&mut self, block_id: u32, build: F) -> Result<Block, LoadError>
    where
        F: FnOnce(u32, &mut Block) -> Result<(), LoadError>,
    {
        let mut fresh = Block::default();
        build(block_id, &mut fresh)?;
        fresh.refresh_bytes();
        if self.budget.is_some() {
            self.try_charge(fresh.bytes, &[])?;
            if let Some(b) = self.budget.as_mut() {
                b.release(fresh.bytes);
            }
        }
        Ok(fresh)
    }

    pub fn invalidate(&mut self, block_id: u32) {
        if let Some(i) = self.entries.iter().position(|e| e.block_id == block_id) {
            self.drop_entry(i);
        }
    }

    pub fn clear(&mut self) {
        while let Some(e) = self.entries.pop() {
            if let Some(b) = self.budget.as_mut() {
                b.release(e.charged);
            }
        }
        self.window_bytes = 0;
    }
}

impl Drop for BlockWindow {
    fn drop(&mut self) {
        self.clear();
    }
}
