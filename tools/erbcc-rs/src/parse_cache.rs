//! PERF-13 W3（2026-12-08）：**内容寻址的 parse 缓存（分片版）**。
//!
//! 命中判据是两段拼接：
//! 1. **全局解析环境摘要** `digest` —— 由 `family::collect_impl` 从「词法器配置 / 改名表 /
//!    预扫出的用户函数表 + 缺省实参补位表 + 用户方法表 / 全局 `#DIM` 声明 / 随仓码表」算出
//!    的 sha；语料里**任何**一份文件的符号层变了，摘要就变 ⇒ 整张缓存作废（全量重解析）。
//! 2. **单文件字节 sha** —— 由 `corpus_cache` 的读入期 sha 直接给出（不二次读）。
//!
//! 也就是说：文件本体改动只让**那一份**重解析；符号层改动让全部重解析。两种情形产物都与
//! 全量重解析逐字节相同 —— 缓存里只放 `family::Unit`（解析 + 降级的纯结果），发射、池、
//! 布局一概不在缓存里。
//!
//! ## 为什么分片（而不是一个 blob）
//!
//! 全量 4,300 文件 / 3.3 M 条语句序列化后实测 **644 MB**：单 blob 解码 3.2 s（≈ 全量并行
//! 重解析的 2.9 s，等于白做），且任何一份文件改动都要重写 644 MB（4.2 s）。按文件下标
//! `% 32` 切成 32 片后：
//! - **解码并行**（32 片 → 32 线程，每片 ≈ 20 MB）；
//! - **写回只碰改到的那 1 片**（≈ 20 MB），单文件改动的缓存代价从 4.2 s 降到几十毫秒；
//! - 片缺失/解码失败只让**那一片**的文件未命中，其余照常复用（不是全有或全无）。

use std::collections::HashMap;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::family::Unit;

/// 缓存格式标记：改了 `Unit` 的字段布局/语义就改这里（旧缓存自动作废）。
const FORMAT: &str = "parse-v4";
/// 分片数：与 8–16 线程的机器对齐（每片 100–150 个文件 / ≈20 MB）。
pub const CHUNKS: usize = 32;

#[derive(Serialize, Deserialize)]
struct Entry {
    rel: String,
    sha: String,
    units: Vec<Unit>,
}

#[derive(Serialize, Deserialize)]
struct Shard {
    format: String,
    digest: String,
    chunk: u32,
    entries: Vec<Entry>,
}

#[derive(Serialize)]
struct EntryRef<'a> {
    rel: &'a str,
    sha: &'a str,
    units: &'a [Unit],
}

#[derive(Serialize)]
struct ShardRef<'a> {
    format: &'a str,
    digest: &'a str,
    chunk: u32,
    entries: Vec<EntryRef<'a>>,
}

pub struct ParseCache {
    by_rel: HashMap<String, (String, Vec<Unit>)>,
}

pub fn chunk_of(file_index: usize) -> usize {
    file_index % CHUNKS
}

fn shard_path(dir: &Path, digest: &str, chunk: usize) -> PathBuf {
    dir.join("parse").join(digest).join(format!("c{chunk:02}.bin"))
}

impl ParseCache {
    /// 读回全部分片（并行）。**逐片**解码：坏片只丢该片，绝不整体作废。
    pub fn load(dir: &Path, digest: &str, jobs: usize) -> ParseCache {
        let paths: Vec<PathBuf> = (0..CHUNKS).map(|c| shard_path(dir, digest, c)).collect();
        let decoded: Vec<Option<Shard>> = crate::pipeline::map_preserving_order(
            &paths,
            jobs.max(1),
            |_| (),
            |c, p| {
                let Ok(bytes) = std::fs::read(p) else { return Ok(None) };
                let Ok(shard) = bincode::deserialize::<Shard>(&bytes) else { return Ok(None) };
                if shard.format != FORMAT || shard.digest != digest || shard.chunk as usize != c {
                    return Ok(None);
                }
                Ok(Some(shard))
            },
        )
        .unwrap_or_default();
        let mut by_rel: HashMap<String, (String, Vec<Unit>)> = HashMap::new();
        for shard in decoded.into_iter().flatten() {
            for e in shard.entries {
                by_rel.insert(e.rel, (e.sha, e.units));
            }
        }
        ParseCache { by_rel }
    }

    /// 取出该文件的缓存 unit（`sha` 非空且相等才命中）。**取走**而不是借用：调用方随后把
    /// unit 移进 `all`，不需要深拷贝。
    pub fn take(&mut self, rel: &str, sha: &str) -> Option<Vec<Unit>> {
        if sha.is_empty() {
            return None;
        }
        let key = rel.to_string();
        match self.by_rel.get(&key) {
            Some((s, _)) if s != sha => None,
            _ => self.by_rel.remove(&key).map(|(_, units)| units),
        }
    }
}

/// 落盘**指定分片**（只写脏片；原子换名；写失败只是下次慢一点，绝不影响本次产物）。
///
/// `files` 按全局文件序给出 `(rel, sha, units)`；`dirty` 是本次需要重写的分片下标集合。
/// 分片内条目顺序 = 全局文件序，与装载序回放一致。
pub fn store(dir: &Path, digest: &str, files: &[(&str, &str, &[Unit])], dirty: &[usize]) {
    let shard_dir = dir.join("parse").join(digest);
    if std::fs::create_dir_all(&shard_dir).is_err() {
        return;
    }
    for &chunk in dirty {
        let entries: Vec<EntryRef> = files
            .iter()
            .enumerate()
            .filter(|(i, _)| chunk_of(*i) == chunk)
            .filter(|(_, (_, sha, _))| !sha.is_empty())
            .map(|(_, (rel, sha, units))| EntryRef { rel, sha, units })
            .collect();
        let shard = ShardRef { format: FORMAT, digest, chunk: chunk as u32, entries };
        let Ok(bytes) = bincode::serialize(&shard) else { continue };
        let path = shard_path(dir, digest, chunk);
        let tmp = path.with_extension("tmp");
        if std::fs::write(&tmp, &bytes).is_err() {
            continue;
        }
        let _ = std::fs::remove_file(&path);
        let _ = std::fs::rename(&tmp, &path);
    }
}
