//! R9-A 装载序尺子（造尺子 + 装载序）。
//!
//! 目标：让 Rust 侧的语料遍历与 Kotlin `core-vm/.../frontend/Symbols.kt` 的
//! `LabelTable.loadOrder`（:725）/ `erhOrder`（:742）**同 cfg 口径**——
//! 同层文件按 ja-JP `Collator`（`Locale.JAPANESE` + `TERTIARY`）排序 → 同层子目录排序 →
//! 深度优先递归（`getFiles` :752-769）。
//!
//! 为什么不直接在运行期起 JVM：R9-A 出口要求 Rust 构建期/运行期**不依赖 JVM**。
//! 因此 ja-JP 排序所需的比较键由 `gen/LoadOrderDump.java` 一次性在 JDK17 下冻结到
//! `data/ja-jp-collation-keys.tsv`（`Collator.getCollationKey(name).toByteArray()` 的 hex），
//! 并已在生成器内**实证**「键字节无符号字典序 == `collator.compare` 全序」（对全部目录层
//! 直接子项 + 去重名字全集逐一相同，见 `data/load-order-manifest.json`）。
//!
//! **fail-closed 红线**：排序只允许查冻结键表；表里没有的文件名/字符一律返回
//! [`LoadOrderError`]（硬错），**严禁**静默退化到 Rust `str::cmp`（UTF-8 码点序）或
//! UTF-16 序数序。语料新增/改名文件后必须重跑 `gen/dump-load-order.ps1` 重新冻结。
//!
//! 参照序（`data/load-order-erb.txt` / `load-order-erh.txt`）来自**真实 Kotlin 实现**，
//! 由 `tests/load_order_parity.rs` 逐路径全等且同序断言；本模块只负责「按冻结键走」，
//! 不自带参照序，避免自证。

use std::cmp::Ordering;
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

/// 冻结的 ja-JP CollationKey 表（`name \t hex(key bytes)`）。
/// 由 `gen/dump-load-order.ps1` 生成；运行期只读、不依赖 JVM。
///
/// 这是**编进二进制的出厂表**（eraTW 语料的冻结结果）。第三方语料（名字集合不同）在
/// `ERBCC_RS_DATA_DIR` 指向的目录里放一份按本语料生成的同名表即可覆盖，无需重编二进制；
/// 缺省仍读出厂表，行为与引入本开关前逐字节相同。
const KEY_TABLE_TSV: &str = include_str!("../data/ja-jp-collation-keys.tsv");

/// 取生效的键表正文：`ERBCC_RS_DATA_DIR/ja-jp-collation-keys.tsv` 存在则用它，否则回退出厂表。
///
/// 为什么需要：第三方语料（EraPorter 的 14 款）文件名集合与 eraTW 不同，出厂表查不到就
/// fail-closed；而 `include_str!` 的表只能重编二进制才能换。出包侧（`pack_release.py` /
/// `build_all.py`）可以按语料生成一次表、用这个环境变量指过去。
fn key_table_text() -> &'static str {
    static OVERRIDE: OnceLock<Option<String>> = OnceLock::new();
    OVERRIDE
        .get_or_init(|| {
            let dir = std::env::var("ERBCC_RS_DATA_DIR").ok()?;
            if dir.trim().is_empty() {
                return None;
            }
            std::fs::read_to_string(Path::new(dir.trim()).join("ja-jp-collation-keys.tsv")).ok()
        })
        .as_deref()
        .unwrap_or(KEY_TABLE_TSV)
}

/// 装载序 fail-closed 错误。调用方应让它硬失败（panic / `?` 上抛），不得吞掉后退回序数序。
#[derive(Debug)]
pub struct LoadOrderError {
    /// 错误类别：`missing-collation-key` / `io`。
    pub kind: &'static str,
    /// 触发错误的文件名（缺键时）或路径（IO 时）。
    pub name: String,
    pub path: PathBuf,
    pub message: String,
}

impl LoadOrderError {
    fn missing_key(name: &str) -> Self {
        Self {
            kind: "missing-collation-key",
            name: name.to_string(),
            path: PathBuf::from(name),
            message: format!(
                "ja-JP 装载序缺冻结排序键：{name:?}。禁止静默退化到 Unicode/序数序；\
                 请重跑 gen/dump-load-order.ps1 重新生成 data/ja-jp-collation-keys.tsv 并复核哈希。"
            ),
        }
    }

    fn io(dir: &Path, source: std::io::Error) -> Self {
        Self {
            kind: "io",
            name: dir.to_string_lossy().into_owned(),
            path: dir.to_path_buf(),
            message: format!("读取目录失败 {}: {source}", dir.display()),
        }
    }
}

impl std::fmt::Display for LoadOrderError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "[{}] {} (name={}, path={})",
            self.kind,
            self.message,
            self.name,
            self.path.display()
        )
    }
}

impl std::error::Error for LoadOrderError {}

fn hex_decode(hex: &str) -> Option<Vec<u8>> {
    let h = hex.as_bytes();
    if h.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(h.len() / 2);
    for i in (0..h.len()).step_by(2) {
        let hi = (h[i] as char).to_digit(16)?;
        let lo = (h[i + 1] as char).to_digit(16)?;
        out.push((hi * 16 + lo) as u8);
    }
    Some(out)
}

/// 解析冻结键表（进程内只解析一次）。
fn key_table() -> &'static HashMap<String, Vec<u8>> {
    static TABLE: OnceLock<HashMap<String, Vec<u8>>> = OnceLock::new();
    TABLE.get_or_init(|| {
        let mut map = HashMap::new();
        for line in key_table_text().lines() {
            let line = line.trim_end_matches('\r');
            let Some((name, hex)) = line.split_once('\t') else {
                continue;
            };
            if let Some(bytes) = hex_decode(hex.trim()) {
                map.insert(name.to_string(), bytes);
            }
        }
        map
    })
}

/// 取某个文件名的冻结 ja-JP 排序键字节。
///
/// 缺键即 [`LoadOrderError`]（fail-closed），不提供任何 Unicode/序数兜底。
pub fn collation_key(name: &str) -> Result<&'static [u8], LoadOrderError> {
    match key_table().get(name) {
        Some(k) => Ok(k.as_slice()),
        None => Err(LoadOrderError::missing_key(name)),
    }
}

/// 按 ja-JP 冻结键比较两个文件名（键字节无符号字典序，等价于 JDK `collator.compare`）。
/// 任一名字缺键即硬错。
///
/// 尺子公开 API：lib 内遍历走 [`walk_sorted`] 的内部排序，本函数主要供集成测试/外部复用，
/// 故在 lib 构建下允许 dead_code 警告。
#[allow(dead_code)]
pub fn ja_jp_cmp(a: &str, b: &str) -> Result<Ordering, LoadOrderError> {
    let ka = collation_key(a)?;
    let kb = collation_key(b)?;
    Ok(ka.cmp(kb))
}

/// 复刻 Kotlin `getFiles(dir, suffix, sort=true, cmp=JA_JP)`（Symbols.kt:752-769）：
///
/// 1. 列 `dir` 直接子项；
/// 2. 普通文件且文件名小写以 `suffix` 结尾 → 按 ja-JP 键排序；
/// 3. 子目录 → 按 ja-JP 键排序；
/// 4. **先追加本层全部文件，再按排序后的目录顺序逐个递归追加**（同层文件 → 同层子目录 → 深度优先）。
///
/// 与 Kotlin 一致：`dir` 不是目录时返回空列表（`Files.isDirectory` 守卫）。
/// 缺排序键（含目录名）→ [`LoadOrderError`] 硬错。
pub fn walk_sorted(root: &Path, suffix: &str) -> Result<Vec<PathBuf>, LoadOrderError> {
    if !root.is_dir() {
        return Ok(Vec::new());
    }

    let mut files: Vec<(Vec<u8>, PathBuf)> = Vec::new();
    let mut dirs: Vec<(Vec<u8>, PathBuf)> = Vec::new();

    let entries = fs::read_dir(root).map_err(|e| LoadOrderError::io(root, e))?;
    for entry in entries {
        let entry = entry.map_err(|e| LoadOrderError::io(root, e))?;
        let path = entry.path();
        let name = entry.file_name().to_string_lossy().into_owned();
        // 用目录枚举已缓存的 `file_type()` 判类型，**不再** `path.is_dir()/is_file()`：
        // 后者每个条目额外一次 stat（Windows 上本项目语料实测单次毫秒级，5085 条目合计数十秒，
        // 是 walk+sort 从 175ms 退化到 ~20s 的根因）。枚举结果里已带类型，零额外 syscall。
        let ft = entry.file_type().map_err(|e| LoadOrderError::io(root, e))?;
        // Windows 目录 junction / 符号链接：`file_type()` 只报「重解析点」，既不是 dir
        // 也不是 file ⇒ 会被整棵跳过（实测：EraPorter 的 staging 用 junction 挂语料子目录，
        // 走查只看到根层 1 个文件）。这里对链接项再做一次跟随 stat 判真实类型；
        // 只在 DSH/EraPorter 这类「链接农场」语料上生效，实体目录路径行为不变。
        let (is_dir, _is_file) = if ft.is_symlink() {
            match fs::metadata(&path) {
                Ok(m) => (m.is_dir(), m.is_file()),
                Err(_) => (false, false),
            }
        } else {
            (ft.is_dir(), ft.is_file())
        };
        if is_dir {
            let key = collation_key(&name)?.to_vec();
            dirs.push((key, path));
        } else if ft.is_file()
            && name
                .get(name.len().saturating_sub(suffix.len())..)
                .map(|tail| tail.eq_ignore_ascii_case(suffix))
                .unwrap_or(false)
        {
            let key = collation_key(&name)?.to_vec();
            files.push((key, path));
        }
    }

    // 键字节序即 ja-JP 全序；稳定排序保留同键时的枚举次序（语料 TERTIARY 下实测无并列）。
    files.sort_by(|a, b| a.0.cmp(&b.0));
    dirs.sort_by(|a, b| a.0.cmp(&b.0));

    let mut out: Vec<PathBuf> = Vec::with_capacity(files.len() + dirs.len());
    for (_, path) in files {
        out.push(path);
    }
    for (_, dir) in dirs {
        out.extend(walk_sorted(&dir, suffix)?);
    }
    Ok(out)
}

/// 递归找名字含 `#` 的子目录（复刻 `loadOrder` 的 hashDirs 扫描，Symbols.kt:729-733）。
fn find_hash_dirs(root: &Path) -> Result<Vec<PathBuf>, LoadOrderError> {
    fn rec(dir: &Path, out: &mut Vec<PathBuf>) -> Result<(), LoadOrderError> {
        let Ok(entries) = fs::read_dir(dir) else {
            return Ok(());
        };
        for entry in entries.flatten() {
            // 同 `walk_sorted`：用枚举缓存类型，避免逐项 stat。
            let Ok(ft) = entry.file_type() else { continue };
            if ft.is_dir() {
                let path = entry.path();
                let name = entry.file_name().to_string_lossy().into_owned();
                if name.contains('#') {
                    out.push(path.clone());
                }
                rec(&path, out)?;
            }
        }
        Ok(())
    }
    let mut out = Vec::new();
    rec(root, &mut out)?;
    Ok(out)
}

/// 复刻 Kotlin `LabelTable.loadOrder(corpus)`（Symbols.kt:725-739）：
/// 先取常规 `.erb` 序；若存在名字含 `#` 的目录，把这些目录内的 `.erb` 前置并去重。
/// 本语料 hashDirs 为空（生成器实测 `hashDirsContainingHash=0`），故等价于 [`walk_sorted`]。
pub fn walk_erb(root: &Path) -> Result<Vec<PathBuf>, LoadOrderError> {
    let erb = walk_sorted(root, ".erb")?;
    let hash_dirs = find_hash_dirs(root)?;
    if hash_dirs.is_empty() {
        return Ok(erb);
    }

    let mut first: Vec<PathBuf> = Vec::new();
    let mut first_set: std::collections::HashSet<PathBuf> = std::collections::HashSet::new();
    for dir in &hash_dirs {
        for file in walk_sorted(dir, ".erb")? {
            let norm = file.canonicalize().unwrap_or_else(|_| file.clone());
            if first_set.insert(norm) {
                first.push(file);
            }
        }
    }
    let mut erb = erb;
    erb.retain(|p| {
        let norm = p.canonicalize().unwrap_or_else(|_| p.clone());
        !first_set.contains(&norm)
    });
    first.extend(erb);
    Ok(first)
}

/// 复刻 Kotlin `LabelTable.erhOrder(corpus)`（Symbols.kt:742-743）：独立扫 `.erh`。
pub fn walk_erh(root: &Path) -> Result<Vec<PathBuf>, LoadOrderError> {
    walk_sorted(root, ".erh")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_root(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let p = std::env::temp_dir().join(format!("r9a-load-order-{tag}-{}-{nanos}", std::process::id()));
        fs::create_dir_all(&p).unwrap();
        p
    }

    #[test]
    fn key_table_parses_and_covers_corpus_names() {
        let t = key_table();
        assert!(t.len() > 4000, "键表应覆盖全语料名字，实际 {}", t.len());
        assert!(t.contains_key("BATTLE.ERB"));
        assert!(t.contains_key("ANOTHER_TALK.ERB"));
        assert!(t.contains_key("DIM.ERH"));
        assert!(collation_key("BATTLE.ERB").unwrap().len() > 0);
    }

    #[test]
    fn known_ja_jp_order_matches_frozen_prefix() {
        // 与 data/load-order-erb.txt 首三条一致：ANOTHER_TALK < BATTLE < CHARA_LIST。
        assert_eq!(ja_jp_cmp("ANOTHER_TALK.ERB", "BATTLE.ERB").unwrap(), Ordering::Less);
        assert_eq!(ja_jp_cmp("BATTLE.ERB", "CHARA_LIST.ERB").unwrap(), Ordering::Less);
        assert_eq!(ja_jp_cmp("BATTLE.ERB", "ANOTHER_TALK.ERB").unwrap(), Ordering::Greater);
    }

    #[test]
    fn missing_name_is_fail_closed_no_unicode_fallback() {
        let err = collation_key("ZZZ_NOT_IN_TABLE_9f3a2b.ERB").expect_err("缺键必须硬错");
        assert_eq!(err.kind, "missing-collation-key");
        assert!(err.message.contains("fail-closed") || err.message.contains("禁止静默退化"));
        // 比较器同样硬错，绝不退回码点/序数序。
        assert!(ja_jp_cmp("ZZZ_NOT_IN_TABLE_9f3a2b.ERB", "BATTLE.ERB").is_err());
    }

    #[test]
    fn walk_sorted_files_first_then_sorted_dirs_recurse() {
        let root = temp_root("recurse");
        // 根层两个文件（键序 ANOTHER_TALK < BATTLE）。
        fs::write(root.join("BATTLE.ERB"), b"").unwrap();
        fs::write(root.join("ANOTHER_TALK.ERB"), b"").unwrap();
        // 子目录用语料内已知名字（键表按名字收录，与类型无关），内含一个 erb。
        let sub = root.join("CHARA_LIST.ERB");
        fs::create_dir_all(&sub).unwrap();
        fs::write(sub.join("SYSTEM.ERB"), b"").unwrap();

        let got = walk_sorted(&root, ".erb").unwrap();
        let rel: Vec<String> = got
            .iter()
            .map(|p| p.strip_prefix(&root).unwrap().to_string_lossy().replace('\\', "/"))
            .collect();
        assert_eq!(
            rel,
            vec![
                "ANOTHER_TALK.ERB".to_string(),
                "BATTLE.ERB".to_string(),
                "CHARA_LIST.ERB/SYSTEM.ERB".to_string(),
            ]
        );
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn walk_unknown_file_hard_errors() {
        let root = temp_root("unknown");
        fs::write(root.join("ZZZ_UNKNOWN_9f3a2b.ERB"), b"").unwrap();
        let err = walk_sorted(&root, ".erb").expect_err("未知文件名必须 fail-closed");
        assert_eq!(err.kind, "missing-collation-key");
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn walk_missing_root_returns_empty_like_kotlin() {
        let root = std::env::temp_dir().join(format!("r9a-does-not-exist-{}", std::process::id()));
        assert!(walk_sorted(&root, ".erb").unwrap().is_empty());
    }
}
