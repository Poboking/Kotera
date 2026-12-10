//! PERF-13 候选 1：probe 遍（只量 `maxArgc`）的内容寻址缓存。
//!
//! `probe_max_argc` 对每个 unit 完整跑一遍语句编译、只为拿 temp 峰值（`temp_base` 前缀和的
//! 输入），全量 122,288 unit 实测 1.16–1.28 s。它是**纯函数**：结果只取决于该 unit 的 AST
//! 与三张环境表（静态 opcode/user-func 表、`DeclTypes`、`Calls`）。三张表各自的摘要被拼进
//! [`key`]：任一表变动 ⇒ 整份缓存失效（宁可重算，不可给错 `temp_base` —— 错一位就是暂存槽
//! 互相踩踏，产物静默错字节）。
//!
//! 条目按文件存（`rel + sha`）：单文件改动只让**该文件**的条目作废，其余 4,299 份照旧命中。
//! 单 blob ≈0.5 MB（122,288 × 4 B + 串池），解码/编码都在毫秒级，故不做分片。

use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::{Path, PathBuf};

const FORMAT: &str = "probe-v1";

/// 单个 unit 的 probe 结果。`Err` 原样保留跳过文案（缺族的 unit 在旧实现里就是打印这句
/// 后不进正式遍；缓存命中必须复刻同一句，否则读数一致但 stderr 变样）。
#[derive(Serialize, Deserialize, Clone, Debug)]
pub enum ProbeRes {
    Ok(u32),
    Err(String),
}

#[derive(Serialize, Deserialize)]
struct FileEntry {
    rel: String,
    sha: String,
    res: Vec<ProbeRes>,
}

#[derive(Serialize, Deserialize)]
struct Blob {
    format: String,
    entries: Vec<FileEntry>,
}

/// 已装载的缓存：`rel → (sha, 该文件按装载序的全部 probe 结果)`。
pub struct ProbeCache {
    path: PathBuf,
    hit: HashMap<String, (String, Vec<ProbeRes>)>,
}

impl ProbeCache {
    /// 缓存键：解析摘要 + 静态表（已含在解析摘要里）+ `Calls` 表面 + `DeclTypes` 表面。
    pub fn key(parse_digest: Option<&str>, calls: &str, decls: &str) -> String {
        let mut g = String::with_capacity(200);
        g.push_str("probe-key-v1\0");
        g.push_str(parse_digest.unwrap_or("-"));
        g.push('\0');
        g.push_str(calls);
        g.push('\0');
        g.push_str(decls);
        crate::types::sha256_hex(g.as_bytes())
    }

    /// 读 `<cache_dir>/probe/<key>.bin`；文件缺失或格式不符一律当作未命中。
    pub fn load(cache_dir: &Path, key: &str) -> Option<ProbeCache> {
        let path = cache_dir.join("probe").join(format!("{key}.bin"));
        let bytes = std::fs::read(&path).ok()?;
        let blob: Blob = bincode::deserialize(&bytes).ok()?;
        if blob.format != FORMAT {
            return None;
        }
        let mut hit = HashMap::with_capacity(blob.entries.len());
        for e in blob.entries {
            hit.insert(e.rel, (e.sha, e.res));
        }
        Some(ProbeCache { path, hit })
    }

    /// 按「文件 + 当前 sha + 文件内序」取结果；sha 对不上或下标越界即未命中。
    pub fn get(&self, rel: &str, sha: &str, pos: usize) -> Option<&ProbeRes> {
        let (s, res) = self.hit.get(rel)?;
        if s != sha {
            return None;
        }
        res.get(pos)
    }

    /// 整份落盘（本次编译全部文件的当前结果）。临时文件 + rename，半截写不会污染下一次读。
    pub fn store(&self, entries: Vec<(String, String, Vec<ProbeRes>)>) {
        let blob = Blob {
            format: FORMAT.to_string(),
            entries: entries
                .into_iter()
                .map(|(rel, sha, res)| FileEntry { rel, sha, res })
                .collect(),
        };
        let Ok(bytes) = bincode::serialize(&blob) else {
            return;
        };
        if let Some(dir) = self.path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        write_atomic(&self.path, &bytes);
    }
}

/// 未命中时用的空壳（无条目，但带落盘路径）。
pub fn empty(cache_dir: &Path, key: &str) -> ProbeCache {
    ProbeCache {
        path: cache_dir.join("probe").join(format!("{key}.bin")),
        hit: HashMap::new(),
    }
}

fn write_atomic(path: &Path, bytes: &[u8]) {
    let tmp = path.with_extension("bin.tmp");
    if std::fs::write(&tmp, bytes).is_err() {
        return;
    }
    let _ = std::fs::remove_file(path);
    let _ = std::fs::rename(&tmp, path);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmpdir(tag: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("erbcc-probe-{tag}-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&d);
        d
    }

    #[test]
    fn roundtrip_and_sha_guard() {
        let d = tmpdir("rt");
        let c = empty(&d, "k");
        c.store(vec![(
            "A.ERB".to_string(),
            "s1".to_string(),
            vec![ProbeRes::Ok(3), ProbeRes::Err("x".to_string())],
        )]);
        let l = ProbeCache::load(&d, "k").expect("hit");
        assert!(matches!(l.get("A.ERB", "s1", 0), Some(ProbeRes::Ok(3))));
        assert!(matches!(l.get("A.ERB", "s1", 1), Some(ProbeRes::Err(_))));
        assert!(l.get("A.ERB", "s1", 2).is_none());
        // sha 变了 ⇒ 未命中（条目按文件校验，不做跨版本复用）。
        assert!(l.get("A.ERB", "s2", 0).is_none());
        let _ = std::fs::remove_dir_all(&d);
    }

    #[test]
    fn bad_format_is_miss() {
        let d = tmpdir("fmt");
        let c = empty(&d, "bad");
        c.store(vec![]);
        let p = d.join("probe").join("bad.bin");
        // 把 format 段改成别的：整份按未命中处理。
        let mut blob: Blob = bincode::deserialize(&std::fs::read(&p).unwrap()).unwrap();
        blob.format = "probe-v0".to_string();
        std::fs::write(&p, bincode::serialize(&blob).unwrap()).unwrap();
        assert!(ProbeCache::load(&d, "bad").is_none());
        let _ = std::fs::remove_dir_all(&d);
    }
}
