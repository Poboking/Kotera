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
    /// 字节**借用**自进程级 blobs（pack 的 mmap / 回退读盘的泄漏缓冲），不复制、不重复驻留：
    /// 全量 193 MB 语料若按条目各拷一份，会与 pack 本体构成双份（本机 16 GB 实测把后续
    /// 388 MB 写盘缓冲挤到分配失败）。生命周期 = 进程（`&'static`）。
    pub bytes: &'static [u8],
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
    let root_key = norm(&abs_root);
    let mut ext_hist: HashMap<String, usize> = HashMap::new();
    let scan = scan_tree(&abs_root, &mut ext_hist);
    // ---- 打包读法（PERF-13 第 1 砖）----
    // 未改动文件不逐份 `open`：整棵语料从**一个追加式 pack 文件**一次读入（本机逐份 open
    // 实测 17.2 s / 4,517 份，整份顺序读 ≈0.5–1.5 s）。失效判据 = `(size, mtime)`；
    // 任一命中变化就只读那份、追加到 pack 尾部并重写索引 —— 单文件改动的读盘成本从
    // 「全树」降到「一份」。任何一步失败（锁占用、pack 损坏、切片越界）一律 `None`
    // ⇒ 回退下面的逐份读盘，产物不变。
    if !pack_disabled() {
        let dir = cache_dir_for(&root_key);
        if let Some(entries) = pack_load_or_build(&dir, &scan) {
            return build_cache(root_key, entries, ext_hist);
        }
    }
    // ---- 回退：并行逐份读盘 ----
    let files: Vec<PathBuf> = scan.iter().map(|s| s.path.clone()).collect();
    let read_one = |_: usize, p: &PathBuf| -> Result<Option<CorpusEntry>, String> {
        let Ok(bytes) = std::fs::read(p) else {
            return Ok(None);
        };
        let rel = p
            .strip_prefix(&abs_root)
            .map(|r| r.to_string_lossy().replace('\\', "/"))
            .unwrap_or_else(|_| p.to_string_lossy().replace('\\', "/"));
        let sha256 = sha256_hex(&bytes);
        Ok(Some(CorpusEntry { rel, bytes: Box::leak(bytes.into_boxed_slice()), sha256 }))
    };
    let per_file = crate::pipeline::map_preserving_order(&files, jobs, |_| (), read_one)
        .unwrap_or_else(|_| Vec::new());

    let mut entries: Vec<CorpusEntry> = Vec::with_capacity(per_file.len());
    for item in per_file.into_iter().flatten() {
        entries.push(item);
    }
    build_cache(root_key, entries, ext_hist)
}

fn build_cache(root_key: String, entries: Vec<CorpusEntry>, ext_hist: HashMap<String, usize>) -> Cache {
    let mut by_key: HashMap<String, u32> = HashMap::with_capacity(entries.len());
    for (i, e) in entries.iter().enumerate() {
        by_key.insert(join_key(&root_key, &e.rel), i as u32);
    }
    Cache {
        root_key,
        entries,
        by_key,
        ext_hist,
    }
}

/// 条目键 = 归一后的绝对路径（root + rel，两边都按 `norm` 的口径拼）。
fn join_key(root_key: &str, rel: &str) -> String {
    let joined = format!("{root_key}/{}", rel.replace('\\', "/"));
    norm(Path::new(&joined))
}

// ---------------------------------------------------------------------------
// 语料打包（append-only pack + 索引）
// ---------------------------------------------------------------------------

/// 一次 walk 的产物：相对路径 / 绝对路径 / 失效判据用的 `(size, mtime)`。
struct ScanFile {
    rel: String,
    path: PathBuf,
    size: u64,
    mtime: u64,
}

fn pack_disabled() -> bool {
    std::env::var("ERBCC_NO_CORPUS_PACK").map(|v| v == "1").unwrap_or(false)
}

fn mtime_nanos(md: &std::fs::Metadata) -> u64 {
    md.modified()
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0)
}

/// 递归扫语料树（只收 `.erb` / `.erh`，顺手记全树扩展名直方图），按绝对路径码元序。
fn scan_tree(abs_root: &Path, ext_hist: &mut HashMap<String, usize>) -> Vec<ScanFile> {
    let mut out: Vec<ScanFile> = Vec::new();
    let mut stack: Vec<PathBuf> = vec![abs_root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let path = entry.path();
            let Ok(ft) = entry.file_type() else { continue };
            // Kotera 独有语义（锚 `EraPorter/Kotera` b2d7d79「走查跟随目录链接」，
            // 与 `load_order::walk_*` 的 junction 处理同款）：Windows 目录 junction /
            // 符号链接的 `file_type()` 只报「重解析点」，既不是 dir 也不是 file ⇒
            // 子目录会被整棵跳过。EraPorter 的 staging 用 junction 挂语料子目录，
            // 不跟随时这棵 walk 只剩根层 1 个文件，manifest / form_brace /
            // meta_build 这些吃 `entries()` 的相位就会静默少收语料。
            // 只对链接项补一次跟随 stat，实体目录路径的行为与耗时不变。
            let is_dir = if ft.is_symlink() {
                std::fs::metadata(&path).map(|m| m.is_dir()).unwrap_or(false)
            } else {
                ft.is_dir()
            };
            if is_dir {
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
            if !is_corpus_name(&name) {
                continue;
            }
            // `DirEntry::metadata()` 在 Windows 上走目录项自带的 find data，不额外 syscall。
            let Ok(md) = entry.metadata() else { continue };
            let rel = path
                .strip_prefix(abs_root)
                .map(|r| r.to_string_lossy().replace('\\', "/"))
                .unwrap_or_else(|_| path.to_string_lossy().replace('\\', "/"));
            out.push(ScanFile {
                rel,
                path,
                size: md.len(),
                mtime: mtime_nanos(&md),
            });
        }
    }
    out.sort_by(|a, b| a.rel.cmp(&b.rel));
    out
}

struct IdxEntry {
    rel: String,
    offset: u64,
    len: u64,
    sha: String,
    size: u64,
    mtime: u64,
}

const PACK_MAGIC: &[u8] = b"ERBCCPACK2\n";

fn cache_dir_for(root_key: &str) -> PathBuf {
    if let Ok(d) = std::env::var("ERBCC_CACHE_DIR") {
        if !d.trim().is_empty() {
            return PathBuf::from(d);
        }
    }
    let h = sha256_hex(root_key.as_bytes());
    std::env::temp_dir()
        .join("erbcc-corpus-cache")
        .join(&h[..16])
}

/// 该语料根对应的缓存目录（pack 与 parse 缓存共用）。`ERBCC_CACHE_DIR` 可整段改指。
pub fn cache_dir(root: &Path) -> PathBuf {
    cache_dir_for(&norm(&crate::types::absolutize(root)))
}

fn rd_u32(b: &[u8], o: &mut usize) -> Option<u32> {
    let s = b.get(*o..*o + 4)?;
    *o += 4;
    Some(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

fn rd_u64(b: &[u8], o: &mut usize) -> Option<u64> {
    let s = b.get(*o..*o + 8)?;
    *o += 8;
    let mut a = [0u8; 8];
    a.copy_from_slice(s);
    Some(u64::from_le_bytes(a))
}

fn read_index(p: &Path) -> Option<Vec<IdxEntry>> {
    let b = std::fs::read(p).ok()?;
    if b.len() < 16 || b.get(..PACK_MAGIC.len())? != PACK_MAGIC {
        return None;
    }
    let mut o = PACK_MAGIC.len();
    let n = rd_u32(&b, &mut o)? as usize;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        let rel_len = rd_u32(&b, &mut o)? as usize;
        let rel = String::from_utf8(b.get(o..o + rel_len)?.to_vec()).ok()?;
        o += rel_len;
        let offset = rd_u64(&b, &mut o)?;
        let len = rd_u64(&b, &mut o)?;
        let size = rd_u64(&b, &mut o)?;
        let mtime = rd_u64(&b, &mut o)?;
        let sha = String::from_utf8(b.get(o..o + 64)?.to_vec()).ok()?;
        o += 64;
        out.push(IdxEntry { rel, offset, len, sha, size, mtime });
    }
    Some(out)
}

fn write_index(p: &Path, entries: &[IdxEntry]) -> Option<()> {
    let mut b: Vec<u8> = Vec::with_capacity(16 + entries.len() * 120);
    b.extend_from_slice(PACK_MAGIC);
    b.extend_from_slice(&(entries.len() as u32).to_le_bytes());
    for e in entries {
        b.extend_from_slice(&(e.rel.len() as u32).to_le_bytes());
        b.extend_from_slice(e.rel.as_bytes());
        b.extend_from_slice(&e.offset.to_le_bytes());
        b.extend_from_slice(&e.len.to_le_bytes());
        b.extend_from_slice(&e.size.to_le_bytes());
        b.extend_from_slice(&e.mtime.to_le_bytes());
        debug_assert_eq!(e.sha.len(), 64);
        b.extend_from_slice(e.sha.as_bytes());
    }
    let tmp = p.with_extension("tmp");
    std::fs::write(&tmp, &b).ok()?;
    // Windows 的 `rename` 拒绝覆盖已存在的目标：先删旧索引再改名（持有 pack 锁，无并发写）。
    let _ = std::fs::remove_file(p);
    if std::fs::rename(&tmp, p).is_err() {
        std::fs::write(p, &b).ok()?;
    }
    Some(())
}

/// 占有 pack 锁（进程级互斥：两个 erbcc 同时追加会写坏索引）。等不到就 `None` ⇒ 回退读盘。
///
/// 锁靠 `create_new` 原子建文件；`LockGuard` 的 `Drop` 删锁，进程 panic/被杀留下的
/// 陈旧锁按「mtime 超过 60 s」判死回收（编译器一次追加远小于这个量级）。
fn pack_lock(dir: &Path) -> Option<LockGuard> {
    let lock = dir.join("pack.lock");
    for _ in 0..40 {
        match std::fs::OpenOptions::new().write(true).create_new(true).open(&lock) {
            Ok(f) => {
                drop(f);
                return Some(LockGuard(lock));
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
                if let Ok(md) = std::fs::metadata(&lock) {
                    if let Ok(t) = md.modified() {
                        if t.elapsed().map(|d| d.as_secs() > 60).unwrap_or(false) {
                            let _ = std::fs::remove_file(&lock);
                            continue;
                        }
                    }
                }
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
            Err(_) => return None,
        }
    }
    None
}

struct LockGuard(PathBuf);

impl Drop for LockGuard {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

fn pack_load_or_build(dir: &Path, scan: &[ScanFile]) -> Option<Vec<CorpusEntry>> {
    std::fs::create_dir_all(dir).ok()?;
    let pack = dir.join("corpus.pack");
    let index = dir.join("index.bin");

    let mut idx = read_index(&index).unwrap_or_default();
    let by_rel: HashMap<&str, &IdxEntry> = idx.iter().map(|e| (e.rel.as_str(), e)).collect();

    // 命中判据 = 同 rel 集 + `(size, mtime)` 全等。多一份 / 少一份都算不命中。
    let mut changed: Vec<usize> = Vec::new();
    let mut exact = idx.len() == scan.len();
    for (i, s) in scan.iter().enumerate() {
        match by_rel.get(s.rel.as_str()) {
            Some(e) if e.size == s.size && e.mtime == s.mtime => {}
            _ => {
                exact = false;
                changed.push(i);
            }
        }
    }
    if !exact && changed.is_empty() {
        // rel 集不同但逐条都命中（有文件被删）：只删索引，不重读任何字节。
        idx.retain(|e| scan.iter().any(|s| s.rel == e.rel));
    }

    let final_idx: Vec<IdxEntry> = if !changed.is_empty() {
        let _guard = pack_lock(&dir)?;
        use std::io::Write;
        let mut f = std::fs::OpenOptions::new().create(true).append(true).open(&pack).ok()?;
        let mut off = f.metadata().ok()?.len();
        let old: HashMap<String, IdxEntry> = idx.drain(..).map(|e| (e.rel.clone(), e)).collect();
        let mut idx_new: Vec<IdxEntry> = Vec::with_capacity(scan.len());
        for (i, s) in scan.iter().enumerate() {
            if !changed.contains(&i) {
                if let Some(e) = old.get(&s.rel) {
                    idx_new.push(IdxEntry {
                        rel: s.rel.clone(),
                        offset: e.offset,
                        len: e.len,
                        sha: e.sha.clone(),
                        size: s.size,
                        mtime: s.mtime,
                    });
                    continue;
                }
            }
            let bytes = std::fs::read(&s.path).ok()?;
            f.write_all(&bytes).ok()?;
            let len = bytes.len() as u64;
            let sha = sha256_hex(&bytes);
            idx_new.push(IdxEntry {
                rel: s.rel.clone(),
                offset: off,
                len,
                sha,
                size: s.size,
                mtime: s.mtime,
            });
            off += len;
        }
        if let Err(e) = f.flush() {
            eprintln!("corpus-pack: flush 失败 {e}");
            return None;
        }
        if write_index(&index, &idx_new).is_none() {
            eprintln!("corpus-pack: 写索引失败 {} 条", idx_new.len());
            return None;
        }
        idx_new
    } else if !exact {
        write_index(&index, &idx)?;
        idx
    } else {
        idx
    };
    materialize(final_idx, &pack)
}

/// 索引 → 条目表：pack mmap 一次映射，条目**借用**页缓存（不复制、不双份驻留）。
fn materialize(idx: Vec<IdxEntry>, pack: &Path) -> Option<Vec<CorpusEntry>> {
    let bytes = mmap_static(pack)?;
    let mut out: Vec<CorpusEntry> = Vec::with_capacity(idx.len());
    for e in idx {
        let s = e.offset as usize;
        let l = e.len as usize;
        let slice = bytes.get(s..s.checked_add(l)?)?;
        out.push(CorpusEntry { rel: e.rel, bytes: slice, sha256: e.sha });
    }
    Some(out)
}

/// 把文件映射成 `&'static [u8]`。映射体**故意泄漏**（进程级缓存本就活到进程结束）：
/// 这样条目可以直接持有切片，省掉 193 MB 的逐条目拷贝。
fn mmap_static(path: &Path) -> Option<&'static [u8]> {
    let file = std::fs::File::open(path).ok()?;
    let len = file.metadata().ok()?.len() as usize;
    if len == 0 {
        return Some(&[]);
    }
    // SAFETY：映射体随进程泄漏、永不 `munmap`；调用方只在 pack 文件被整体替换后才会重新
    // `init`（进程级 OnceLock 保证单次装载），不存在「写同一文件的同时读映射」的别名问题。
    let map = unsafe { memmap2::MmapOptions::new().map(&file) }.ok()?;
    let leaked: &'static memmap2::Mmap = Box::leak(Box::new(map));
    Some(leaked.as_ref())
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
    lookup(p).map(|e| e.bytes)
}

/// 取语料字节 + 读入期算好的 sha256（manifest 用，免二次读盘）。
pub fn bytes_and_sha(p: &Path) -> Option<(&'static [u8], &'static str)> {
    lookup(p).map(|e| (e.bytes, e.sha256.as_str()))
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

/// 该扩展名的**绝对路径表**（按 `PathBuf` 自身序升序），给「本来要 walk 一遍才能列出
/// `*.erh` / `*.erd`」的相位复用。`None` = 缓存未开，调用方回退自己的 walk。
///
/// 与 `has_extension` 同一条前提：只在 `root_matches` 的那棵树上用（这里不校验 root，
/// 由调用方先问 `root_matches` —— 返回的路径都带本缓存自己的根前缀）。
pub fn paths_with_extension(ext: &str) -> Option<Vec<PathBuf>> {
    let c = cache()?;
    let want = ext.to_lowercase();
    let mut out: Vec<PathBuf> = c
        .entries
        .iter()
        .filter(|e| {
            Path::new(&e.rel)
                .extension()
                .and_then(|s| s.to_str())
                .map(|s| s.eq_ignore_ascii_case(&want))
                .unwrap_or(false)
        })
        .map(|e| Path::new(&c.root_key).join(&e.rel))
        .collect();
    out.sort();
    Some(out)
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

    /// pack 的四条路径：首建 → 全命中 → 单文件改动只追加 → 删文件只删索引。
    ///
    /// 断言只看「取回的字节 / sha 与磁盘一致」，不看偏移 —— 偏移是缓存内部实现，
    /// 允许随压缩策略变，语义只有一条：**同一份字节 ⇒ 同一份产物**。
    #[test]
    fn pack_build_hit_append_and_remove() {
        let tmp = std::env::temp_dir().join(format!("erbcc-pack-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&tmp);
        let root = tmp.join("ERB");
        std::fs::create_dir_all(root.join("SUB")).unwrap();
        std::fs::write(root.join("A.ERB"), "A0\n").unwrap();
        std::fs::write(root.join("B.ERB"), "B0\n").unwrap();
        std::fs::write(root.join("SUB/C.ERH"), "#DIM X, 1\n").unwrap();
        let dir = tmp.join("cache");

        let mut hist = std::collections::HashMap::new();
        let scan = scan_tree(&root, &mut hist);
        assert_eq!(scan.len(), 3, "只收 .erb/.erh");
        assert_eq!(hist.get("erb"), Some(&2));
        assert_eq!(hist.get("erh"), Some(&1));

        // ① 首建
        let e1 = pack_load_or_build(&dir, &scan).expect("首建");
        assert_eq!(e1.len(), 3);
        let get = |es: &Vec<CorpusEntry>, rel: &str| -> String {
            String::from_utf8(es.iter().find(|e| e.rel == rel).unwrap().bytes.to_vec()).unwrap()
        };
        assert_eq!(get(&e1, "A.ERB"), "A0\n");
        assert_eq!(get(&e1, "SUB/C.ERH"), "#DIM X, 1\n");
        assert!(e1.iter().all(|e| e.sha256.len() == 64));

        // ② 全命中（同 scan 再来一次）
        let e2 = pack_load_or_build(&dir, &scan).expect("全命中");
        assert_eq!(e2.len(), 3);
        assert_eq!(get(&e2, "B.ERB"), "B0\n");

        // ③ 单文件改动：只有 B 变（长度也变），A/C 原样复用旧段
        std::thread::sleep(std::time::Duration::from_millis(20));
        std::fs::write(root.join("B.ERB"), "B0-changed-longer\n").unwrap();
        let scan2 = scan_tree(&root, &mut hist);
        let e3 = pack_load_or_build(&dir, &scan2).expect("追加");
        assert_eq!(get(&e3, "B.ERB"), "B0-changed-longer\n");
        assert_eq!(get(&e3, "A.ERB"), "A0\n", "未改文件内容必须原样");
        assert_eq!(get(&e3, "SUB/C.ERH"), "#DIM X, 1\n");

        // ④ 删文件：索引跟着 scan 走，不多回放已删条目
        std::fs::remove_file(root.join("SUB/C.ERH")).unwrap();
        let scan3 = scan_tree(&root, &mut hist);
        assert_eq!(scan3.len(), 2);
        let e4 = pack_load_or_build(&dir, &scan3).expect("删除");
        assert_eq!(e4.len(), 2);
        assert!(e4.iter().all(|e| e.rel != "SUB/C.ERH"));

        let _ = std::fs::remove_dir_all(&tmp);
    }
}
