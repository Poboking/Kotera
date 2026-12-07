//! 语料字节缓存 —— 一次读盘、全局复用（PERF-12/13 第 2 轮，2026-12-07）。
//!
//! ## 为什么要有这个模块
//!
//! 全量编译的六个相位各自独立地把整棵语料树**重新读一遍**（193 MB / 4,300 文件）：
//!
//! | 相位 | 旧读法 | 实测 |
//! |---|---|---|
//! | `attach_erh_macros` | 217 份 `.erh` | 0.9 s |
//! | `form_brace::init` | 全树串行 + 逐行切 | **14.5 s** |
//! | `collect`（prescan + parse/lower） | 全树 `fs::read` | 12.9 s（含计算） |
//! | `precompute_param_names` | 全树 `fs::read` + `split_lines` | 4.4 s |
//! | `meta_build::scan_corpus` | 全树 `fs::read` | 10.0 s（含计算） |
//! | `manifest::source_entries` | 全树 `fs::read` + sha256 | **13.9 s** |
//!
//! 其中 `form_brace` 与 `manifest` 两段合计 28.4 s **纯粹是重复 I/O**（Windows 上每次
//! `open` 还要过一遍 Defender）。本模块把 `.erb`/`.erh` 一次读进内存（193 MB，本机 64 GB
//! 内存可轻松容纳），并把 sha256 在这一次读里一并算掉，后续六处改成查表。
//!
//! ## 正确性契约
//!
//! - **只缓存字节，不改任何语义**：本模块只提供 `&[u8]` 与它的 sha256，调用的解析器
//!   一行不改。同一份字节 ⇒ 同一份产物。
//! - **查不到就回退读盘**：所有消费点写成 `corpus_cache::read(p).unwrap_or_else(|| fs::read(p))`
//!   的形式。键对不上（路径规范化差异、符号链接、并发新增文件）时行为与未开缓存**逐字节
//!   相同**，最坏情况只是没有加速 —— 不允许出现「查不到就跳过文件」这种静默丢内容的路径。
//! - **`ERBCC_NO_CORPUS_CACHE=1` 可整段关闭**：给排障/对拍留的逃生门，关闭后 `get`
//!   恒 `None`，全链路退回旧读法。
//!
//! ## 键的口径
//!
//! Windows 的 NTFS 不区分大小写，各相位拿到的路径来源不同（`walk_erb` 的 DFS、
//! `read_dir` 栈式遍历、`root.join(rel)`），可能带 `\\` 或 `/`、大小写也可能不同。
//! 故键统一为「正斜杠 + Unicode 小写」的**绝对路径**；`get` 侧对相对路径先拼 root 再规范化。

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use crate::types::sha256_hex;

/// 单份语料文件：原始字节 + 在读入时一次算好的 sha256。
pub struct CorpusEntry {
    /// 相对 root 的路径（正斜杠，保持原始大小写）——给 manifest 之类的「展示用相对路径」。
    pub rel: String,
    pub bytes: Vec<u8>,
    /// 小写十六进制（与 `digest::sha256_file` 同口径）。
    pub sha256: String,
}

struct Cache {
    root_key: String,
    entries: Vec<CorpusEntry>,
    /// 规范化绝对路径 → `entries` 下标。
    by_key: HashMap<String, u32>,
    /// 树内**全部**文件的扩展名直方图（小写、不含点）→ 条数。
    ///
    /// `keywords::load_erd` 为了找 `.erd` 要把整棵 ERB 树遍历一遍（4,500+ 次目录项），
    /// 实测 2.8 s 却扫出 0 个文件。这次 walk 本来就要做，顺手记个直方图，
    /// 让「本树有没有 .erd」变成 O(1) 查询。
    ext_hist: HashMap<String, usize>,
}

static CACHE: OnceLock<Option<Cache>> = OnceLock::new();

/// 规范化：正斜杠 + Unicode 小写（NTFS 大小写不敏感）。
fn norm(p: &Path) -> String {
    let s = p.to_string_lossy().replace('\\', "/");
    // 去掉重复斜杠与尾斜杠（`D:/a//b/` → `d:/a/b`）
    let mut out = String::with_capacity(s.len());
    let mut prev_slash = false;
    for ch in s.chars() {
        if ch == '/' {
            if !prev_slash {
                out.push('/');
            }
            prev_slash = true;
        } else {
            out.push(ch);
            prev_slash = false;
        }
    }
    while out.len() > 1 && out.ends_with('/') {
        out.pop();
    }
    out.to_lowercase()
}

fn is_corpus_name(name: &str) -> bool {
    let lower = name.to_lowercase();
    lower.ends_with(".erb") || lower.ends_with(".erh")
}

/// 装载语料字节缓存（幂等：重复调用只有第一次生效，返回文件数）。
///
/// `root` = ERB 语料根。`jobs` = 并行读盘线程数（与收集期同一口径）。
/// 读失败的文件**不入表**（消费点会回退到自己的读法，行为与旧版一致）。
pub fn init(root: &Path, jobs: usize) -> usize {
    let built = CACHE.get_or_init(|| {
        if std::env::var("ERBCC_NO_CORPUS_CACHE").map(|v| v == "1").unwrap_or(false) {
            return None;
        }
        Some(load(root, jobs))
    });
    built.as_ref().map(|c| c.entries.len()).unwrap_or(0)
}

fn load(root: &Path, jobs: usize) -> Cache {
    let abs_root = crate::types::absolutize(root);
    let mut files: Vec<PathBuf> = Vec::new();
    let mut ext_hist: HashMap<String, usize> = HashMap::new();
    let mut stack: Vec<PathBuf> = vec![abs_root.clone()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let path = entry.path();
            let Ok(ft) = entry.file_type() else { continue };
            if ft.is_dir() {
                stack.push(path);
                continue;
            }
            let name = path
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default();
            if let Some((_, ext)) = name.rsplit_once('.') {
                *ext_hist.entry(ext.to_lowercase()).or_insert(0) += 1;
            }
            if is_corpus_name(&name) {
                files.push(path);
            }
        }
    }
    // 读盘顺序不影响语义（建表后按路径查），但固定成码元序让读数可复现。
    files.sort();

    let read_one = |_: usize, p: &PathBuf| -> Result<Option<CorpusEntry>, String> {
        let Ok(bytes) = std::fs::read(p) else {
            return Ok(None);
        };
        let rel = p
            .strip_prefix(&abs_root)
            .map(|r| r.to_string_lossy().replace('\\', "/"))
            .unwrap_or_else(|_| p.to_string_lossy().replace('\\', "/"));
        let sha256 = sha256_hex(&bytes);
        Ok(Some(CorpusEntry { rel, bytes, sha256 }))
    };
    let per_file = crate::pipeline::map_preserving_order(&files, jobs, |_| (), read_one)
        .unwrap_or_else(|_| Vec::new());

    let mut entries: Vec<CorpusEntry> = Vec::with_capacity(per_file.len());
    let mut by_key: HashMap<String, u32> = HashMap::with_capacity(per_file.len());
    for (p, item) in files.iter().zip(per_file) {
        let Some(e) = item else { continue };
        by_key.insert(norm(p), entries.len() as u32);
        entries.push(e);
    }
    Cache {
        root_key: norm(&abs_root),
        entries,
        by_key,
        ext_hist,
    }
}

fn cache() -> Option<&'static Cache> {
    CACHE.get().and_then(|o| o.as_ref())
}

fn lookup(p: &Path) -> Option<&'static CorpusEntry> {
    let c = cache()?;
    let key = norm(p);
    if let Some(i) = c.by_key.get(&key) {
        return Some(&c.entries[*i as usize]);
    }
    // 相对路径：拼 root 再试一次（collect 的局部声明/预扫会传 `root.join(&u.file)`，
    // 但调用方也可能直接传 `u.file` 原样的相对串）。
    let joined = PathBuf::from(&c.root_key).join(p);
    let key2 = norm(&joined);
    c.by_key.get(&key2).map(|i| &c.entries[*i as usize])
}

/// 取语料字节。未 `init`、或该路径不在缓存里 ⇒ `None`（调用方必须回退读盘，不得跳过）。
pub fn get(p: &Path) -> Option<&'static [u8]> {
    lookup(p).map(|e| e.bytes.as_slice())
}

/// 取语料字节 + 读入期算好的 sha256（manifest 用，免二次读盘）。
pub fn bytes_and_sha(p: &Path) -> Option<(&'static [u8], &'static str)> {
    lookup(p).map(|e| (e.bytes.as_slice(), e.sha256.as_str()))
}

/// 按需读：命中缓存走内存，未命中回退 `fs::read`。**永不因缓存缺失而丢失内容。**
pub fn read(p: &Path) -> std::io::Result<Vec<u8>> {
    match get(p) {
        Some(b) => Ok(b.to_vec()),
        None => std::fs::read(p),
    }
}

/// 借用版按需读：命中返回缓存切片（零拷贝），未命中回退读盘。
///
/// 返回值是 `Cow`，调用方按旧代码 `&bytes` 使用即可。
pub fn read_cow(p: &Path) -> std::io::Result<std::borrow::Cow<'static, [u8]>> {
    match get(p) {
        Some(b) => Ok(std::borrow::Cow::Borrowed(b)),
        None => Ok(std::borrow::Cow::Owned(std::fs::read(p)?)),
    }
}

/// 语料树里有没有该扩展名的文件（小写、不含点）。`None` = 缓存未开（调用方照旧自己 walk）。
///
/// 只在 `root_matches(root)` 为真时才有意义 —— 别的树不能拿这棵树的直方图当判据。
pub fn has_extension(ext: &str) -> Option<bool> {
    cache().map(|c| c.ext_hist.get(&ext.to_lowercase()).copied().unwrap_or(0) > 0)
}

/// `root` 是否就是本缓存装载的那棵语料树（`source_entries` 之类要复用条目表时先问一句）。
pub fn root_matches(root: &Path) -> bool {
    match cache() {
        Some(c) => c.root_key == norm(&crate::types::absolutize(root)),
        None => false,
    }
}

/// 缓存内的全部条目（按建表序 = 绝对路径码元序）。`form_brace` 之类的整树扫描用它
/// 替代自己的 walk（省一遍目录遍历）。
pub fn entries() -> &'static [CorpusEntry] {
    match cache() {
        Some(c) => &c.entries,
        None => &[],
    }
}

/// 供读数/自检：`(条目数, 总字节)`。
pub fn stats() -> (usize, usize) {
    match cache() {
        Some(c) => (c.entries.len(), c.entries.iter().map(|e| e.bytes.len()).sum()),
        None => (0, 0),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn norm_collapses_separators_and_case() {
        assert_eq!(norm(Path::new("D:\\a\\\\b\\C.ERB")), "d:/a/b/c.erb");
        assert_eq!(norm(Path::new("D:/a/b/")), "d:/a/b");
    }

    #[test]
    fn corpus_name_is_ext_case_insensitive() {
        assert!(is_corpus_name("A.ERB"));
        assert!(is_corpus_name("b.Erh"));
        assert!(!is_corpus_name("c.txt"));
        assert!(!is_corpus_name("d.erbc"));
    }
}
