//! `emuera.config` 的系统词法开关 —— `Config.SystemAllowFullSpace` /
//! `Config.SystemIgnoreTripleSymbol`。
//!
//! ## 为什么需要这一层
//!
//! 原版 `LexicalAnalyzer` 直读静态字段 `Config.SystemAllowFullSpace`
//! （spec: `Config.cs:370`，消费点 `LexicalAnalyzer.cs:748-752`）与
//! `Config.SystemIgnoreTripleSymbol`（spec: `Config.cs:372`，消费点 `LexicalAnalyzer.cs:1138`）。
//! 这两个字段由 `ConfigData.LoadConfig` 从 `emuera.config` 写入（spec: `ConfigData.cs:706-745`），
//! 出厂值只是一个初始状态（spec: `ConfigData.cs:106` / `:116`）。移植侧若永远吃出厂值，
//! 「FORM 里写 `===`」是否展开就跟玩家磁盘上的配置脱钩 —— 这是 CONTRACT-RUSTFULL §6.19
//! 记的那笔欠账。
//!
//! ## 读盘口径（逐条对齐 `ConfigData.loadConfig`，spec: `ConfigData.cs:742-800`）
//!
//! 1. 空行、首字符 `;` 的行跳过（`ConfigData.cs:750-752`）；
//! 2. 按 `:` 切分，取 `tokens[0].Trim()` 当键、`tokens[1]` 当值（`:753-756`）；
//! 3. 键按 `ToUpper` 后与 `Name` / `Text`（日文栏）/ `EngText`（英文栏）三者比较
//!    （`ConfigData.cs:425-440` 的 `GetConfigItem(string)`）；
//! 4. 布尔值解析走 `tryStringToBool`（spec: `ConfigItem.cs:330-354`）：整数取 `!= 0`，
//!    `NO`/`FALSE`/`後` 为假，`YES`/`TRUE`/`前` 为真，其余视为非法规格（原版抛 `CodeEE`）。
//!
//! 本模块只认这两条键 —— 词法阶段只吃它们，整张配置表的权威实现是 Kotlin 侧
//! `ConfigSpecTable`（`core-vm` 的 `ConfigKey` 全表）。P4 切主链时若还要别的键，
//! 应当把那张表导成同源数据再扩大本模块，**不要**在这一层手抄第二张表
//! （TODO(verify)：导表格式未定，见 `CONTRACT-RUSTFULL` §6.19）。

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::str::FromStr;

/// 每条键的三栏标签：`Name`（内部短名，与枚举名同形）、`Text`（日文栏）、`EngText`（英文栏）。
/// spec: `ConfigData.cs:106` / `:116`（Text/EngText 两条字面量）+ `:425-440`（三者都参与查表）。
struct KeySpec {
    name: &'static str,
    jp_text: &'static str,
    en_text: &'static str,
}

/// `Config.SystemAllowFullSpace`：spec: `ConfigData.cs:106`，出厂 `true`。
const ALLOW_FULL_SPACE: KeySpec = KeySpec {
    name: "SYSTEMALLOWFULLSPACE",
    jp_text: "全角スペースをホワイトスペースに含める",
    en_text: "WHITESPACE INCLUDES FULL-WIDTH SPACE",
};

/// `Config.SystemIgnoreTripleSymbol`：spec: `ConfigData.cs:116`，出厂 `false`。
const IGNORE_TRIPLE_SYMBOL: KeySpec = KeySpec {
    name: "SYSTEMIGNORETRIPLESYMBOL",
    jp_text: "FORM中の三連記号を展開しない",
    en_text: "DO NOT PROCESS TRIPLE SYMBOLS INSIDE FORM",
};

/// 词法阶段吃到的两条系统开关。缺省值 = `ConfigData` 的出厂值（spec: `ConfigData.cs:106` / `:116`）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SystemLexerFlags {
    /// `Config.SystemAllowFullSpace`（出厂 `true`：全角空格算空白）。
    pub allow_full_space: bool,
    /// `Config.SystemIgnoreTripleSymbol`（出厂 `false`：FORM 内的三连记号要展开）。
    pub ignore_triple_symbol: bool,
}

impl Default for SystemLexerFlags {
    fn default() -> Self {
        Self { allow_full_space: true, ignore_triple_symbol: false }
    }
}

/// 一条配置项在 `emuera.config` 里的两类行形态：命中 / 未命中但按键名识别（见 [`SystemLexerFlags::apply_line`]）。
#[derive(Debug, PartialEq, Eq)]
enum LineOutcome {
    /// 与本模块关心的两条键无关（别的配置项或注释），静默跳过。
    Ignored,
    /// 命中一条键，值已写好。
    Applied,
    /// 键命中但值非法 —— 原版这里抛 `CodeEE`（spec: `ConfigItem.cs:353`），本模块落成告警文本。
    Invalid { key: String, value: String },
}

impl SystemLexerFlags {
    /// 从整份 `emuera.config` 文本解析。返回（开关, 告警列表）。
    ///
    /// 告警只覆盖「本模块关心的两条键值非法」与「同一键重复出现」两类；
    /// 别的配置项一律静默（与 `ConfigData.loadConfig` 一致：`item == null` 就继续）。
    pub fn from_config_text(text: &str) -> (Self, Vec<String>) {
        let mut flags = Self::default();
        let mut warnings = Vec::new();
        flags.apply_config_text(text, &mut warnings);
        (flags, warnings)
    }

    /// 单层文本 → 就地写入自身（三层链逐层调用；后层覆盖前层）。
    ///
    /// 与 [Self::from_config_text] 的差别只有「不清回出厂值」：链上每一层是**增量**应用
    /// （spec: `ConfigData.cs:491-493` 的三次 `LoadConfig` 落在同一个 `ConfigData` 单例上）。
    fn apply_config_text(&mut self, text: &str, warnings: &mut Vec<String>) {
        let flags = self;
        let mut seen: Vec<&'static str> = Vec::new();
        for (idx, raw) in text.lines().enumerate() {
            match flags.apply_line(raw) {
                LineOutcome::Ignored | LineOutcome::Applied => {
                    if let Some(name) = hit_key_name(raw) {
                        if seen.contains(&name) {
                            warnings.push(format!("第 {} 行：{name} 重复出现，后者覆盖前者", idx + 1));
                        } else {
                            seen.push(name);
                        }
                    }
                }
                LineOutcome::Invalid { key, value } => warnings.push(format!(
                    "第 {} 行：{key} 的取值 {value:?} 不是布尔值（原版 CodeEE，本模块按出厂值处理）",
                    idx + 1
                )),
            }
        }
    }

    /// 读一个 config 文件（缺文件 → `io::Error`，由调用方决定是硬错还是退回出厂值）。
    pub fn from_config_file(path: &Path) -> io::Result<(Self, Vec<String>)> {
        let text = fs::read_to_string(path)?;
        Ok(Self::from_config_text(&text))
    }

    /// 从游戏根目录读**配置链**（原版 `ConfigData.LoadConfig` 的三层口径，
    /// spec: `ConfigData.cs:479-510`；Kotlin 同位 `EmueraConfigParser.loadChainFromDisk`，
    /// 消费点 `CorpusCompile.kt:624-626` → `LexerConfig.fromConfigStore`）。
    ///
    /// 层序与优先级（[chain_files] 给出层文件）：
    /// `CsvDir/_default.config`（缺则 `default.config`）→ `ExeDir/emuera.config` →
    /// `CsvDir/_fixed.config`（缺则 `fixed.config`），后层覆盖前层，缺层**静默跳过**。
    ///
    /// 为什么必须是三层而不是 `<root>/emuera.config` 一层：第三方语料常把词法开关写在
    /// `CSV/_fixed.config` 里。判例 eraMaouEx：根下无 `emuera.config`，而
    /// `CSV/_fixed.config` 有 `FORM中の三連記号を展開しない:YES` ⇒ 只看一层会退回出厂
    /// `ignore_triple_symbol=false`，FORM 串里的 `==============` / `***` 被当三连记号的
    /// 展开点（`lexer.rs` 的 `analyse_formatted_string`），产物段 3 少 124 B、meta 多 8 B。
    pub fn from_game_root(root: &Path) -> (Self, Vec<String>) {
        let mut flags = Self::default();
        let mut warnings = Vec::new();
        for (_, path) in chain_files(root) {
            match fs::read_to_string(&path) {
                Ok(text) => flags.apply_config_text(&text, &mut warnings),
                Err(e) => warnings.push(format!("读 {} 失败（{e}），按上一层处理", path.display())),
            }
        }
        (flags, warnings)
    }

    /// 解析单行并写入自身（供 [`Self::from_config_text`] 与单测复用）。
    fn apply_line(&mut self, raw: &str) -> LineOutcome {
        let Some((key_text, value)) = split_entry(raw) else {
            return LineOutcome::Ignored;
        };
        let key = key_text.to_uppercase();
        if matches_key(&key, &ALLOW_FULL_SPACE) {
            return self.apply_bool(ALLOW_FULL_SPACE.name, value, |s, b| s.allow_full_space = b);
        }
        if matches_key(&key, &IGNORE_TRIPLE_SYMBOL) {
            return self.apply_bool(IGNORE_TRIPLE_SYMBOL.name, value, |s, b| s.ignore_triple_symbol = b);
        }
        LineOutcome::Ignored
    }

    fn apply_bool(
        &mut self,
        key: &str,
        value: &str,
        set: fn(&mut Self, bool),
    ) -> LineOutcome {
        match parse_bool(value) {
            Some(b) => {
                set(self, b);
                LineOutcome::Applied
            }
            None => LineOutcome::Invalid { key: key.to_uppercase(), value: value.to_string() },
        }
    }
}

/// `emuera.config` 的一行 →（键原文, 值原文）。空行 / `;` 注释 / 无 `:` 的行都返回 `None`。
/// spec: `ConfigData.cs:750-756`。
fn split_entry(raw: &str) -> Option<(&str, &str)> {
    if raw.is_empty() || raw.starts_with(';') {
        return None;
    }
    let (key, rest) = raw.split_once(':')?;
    Some((key.trim(), rest.trim_matches('\r').trim()))
}

/// 键命中判定：内部短名 / 日文栏 / 英文栏三者任一相等（键已按 `ToUpper` 归一）。
/// spec: `ConfigData.cs:425-440`。
fn matches_key(key_upper: &str, spec: &KeySpec) -> bool {
    key_upper == spec.name || key_upper == spec.jp_text.to_uppercase() || key_upper == spec.en_text
}

/// 行若命中本模块的键，返回其短名（供重复出现检测）。
fn hit_key_name(raw: &str) -> Option<&'static str> {
    let (key_text, _) = split_entry(raw)?;
    let key = key_text.to_uppercase();
    [&ALLOW_FULL_SPACE, &IGNORE_TRIPLE_SYMBOL]
        .into_iter()
        .find(|s| matches_key(&key, s))
        .map(|s| s.name)
}

/// 布尔值口径 —— 逐条照 `ConfigItem.tryStringToBool`（spec: `ConfigItem.cs:330-354`）：
/// 先试整数（`!= 0`），再认假值 `NO`/`FALSE`/`後`、真值 `YES`/`TRUE`/`前`（大小写不敏感，
/// 后两个是「単位の位置」用的日文值）；其余返回 `None`（原版抛 `CodeEE`）。
fn parse_bool(value: &str) -> Option<bool> {
    let v = value.trim();
    if v.is_empty() {
        return None;
    }
    if let Ok(i) = i64::from_str(v) {
        return Some(i != 0);
    }
    let upper = v.to_uppercase();
    match upper.as_str() {
        "NO" | "FALSE" => Some(false),
        "YES" | "TRUE" => Some(true),
        _ => match v {
            "後" => Some(false),
            "前" => Some(true),
            _ => None,
        },
    }
}

/// 一组 dump 命令共用的「读配置」入口：`--emuera-config <file>` 优先，
/// 否则 `--game-root <dir>` 找 `emuera.config`，两者都没给就退回出厂值。
///
/// 返回值第二项是「人读的来源说明」，dump 命令打到 stderr —— 不进 TSV（对拍文件必须逐字节比）。
pub fn flags_from_cli(
    emuera_config: Option<&Path>,
    game_root: Option<&Path>,
) -> (SystemLexerFlags, Vec<String>, String) {
    if let Some(path) = emuera_config {
        match SystemLexerFlags::from_config_file(path) {
            Ok((f, w)) => return (f, w, format!("emuera.config {}", path.display())),
            Err(e) => {
                return (
                    SystemLexerFlags::default(),
                    vec![format!("读 {} 失败（{e}），按出厂值处理", path.display())],
                    "出厂值（配置文件读失败）".to_string(),
                )
            }
        }
    }
    if let Some(root) = game_root {
        let (f, w) = SystemLexerFlags::from_game_root(root);
        return (f, w, format!("{}/emuera.config", root.display()));
    }
    (SystemLexerFlags::default(), Vec::new(), "出厂值（未给 --emuera-config / --game-root）".to_string())
}

/// 从 dump 命令的命令行里取 `--emuera-config` / `--game-root`，并回一行来源说明。
///
/// 命令自己的参数循环仍然负责跳过这两个开关（这里只读不消费）；告警与说明都打到 stderr，
/// 保证 TSV 主体逐字节不变。
pub fn lexer_config_from_cli(argv: &[String]) -> (crate::lexer::LexerConfig, String) {
    let value_of = |name: &str| {
        argv.iter()
            .position(|a| a == name)
            .and_then(|i| argv.get(i + 1))
            .map(std::path::PathBuf::from)
    };
    let (flags, warnings, source) = flags_from_cli(
        value_of("--emuera-config").as_deref(),
        value_of("--game-root").as_deref(),
    );
    for w in &warnings {
        eprintln!("警告: {w}");
    }
    let desc = describe_flags(flags, &source);
    eprintln!("{desc}");
    (crate::lexer::LexerConfig::from_system(flags), desc)
}

/// 把解析结果与来源拼成一行 stderr 说明（`allow_full_space=… ignore_triple_symbol=…`）。
pub fn describe_flags(flags: SystemLexerFlags, source: &str) -> String {
    format!(
        "lexer-config: allow_full_space={} ignore_triple_symbol={} ({source})",
        flags.allow_full_space, flags.ignore_triple_symbol
    )
}

/// 便捷：`emuera.config` 里 `Program.CsvDir` 的同义路径（游戏根下的 `emuera.config`）。
pub fn config_path_of_game_root(root: &Path) -> PathBuf {
    root.join("emuera.config")
}

/// 配置链里的一层：`(角色, 层文件)`。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChainRole {
    /// `CsvDir/_default.config`（缺则 `CsvDir/default.config`）—— 最低优先级。
    Default,
    /// `ExeDir/emuera.config`（玩家侧）。
    Emuera,
    /// `CsvDir/_fixed.config`（缺则 `CsvDir/fixed.config`）—— 最高优先级。
    Fixed,
}

/// 三层链的层文件（**按读取序**；不存在的层不在返回值里）。
///
/// 逐条对照 `EmueraConfigParser.kt:283-330`（spec: `ConfigData.cs:479-510`）：
/// 1. **下划线形优先**：`_default.config` 存在就用它，**不再看** `default.config`
///    （spec: `:483-486` 是 `if (!File.Exists(text)) text = …`，不是「两个都读」）；
///    `_fixed.config` 同理（`:487-490`）。
/// 2. **缺层静默跳过**（spec: `:514-517` 的 `if (!File.Exists(confPath)) return false`）——
///    不告警、不填默认值，条目停在出厂值。
/// 3. `Program.CsvDir` 的字面量是 `"csv"`（`Program.cs:207`），Windows 大小写不敏感，
///    故 `CSV` 与 `csv` 等价；JVM 侧要 `resolveCsvDir` 做不敏感匹配，这里两种名字都试。
pub fn chain_files(root: &Path) -> Vec<(ChainRole, PathBuf)> {
    let csv = csv_dir(root);
    let pick = |dir: &Path, names: [&str; 2]| -> Option<PathBuf> {
        // 先试下划线形（`names[0]`），再试无下划线形（`names[1]`）。
        for n in names {
            let p = dir.join(n);
            if p.is_file() {
                return Some(p);
            }
        }
        None
    };
    let mut out: Vec<(ChainRole, PathBuf)> = Vec::with_capacity(3);
    if let Some(p) = pick(&csv, ["_default.config", "default.config"]) {
        out.push((ChainRole::Default, p));
    }
    let emuera = root.join("emuera.config");
    if emuera.is_file() {
        out.push((ChainRole::Emuera, emuera));
    }
    if let Some(p) = pick(&csv, ["_fixed.config", "fixed.config"]) {
        out.push((ChainRole::Fixed, p));
    }
    out
}

/// `Program.CsvDir`：游戏根下的 `CSV` 目录（大小写不敏感匹配，缺目录时退回 `root/CSV`）。
fn csv_dir(root: &Path) -> PathBuf {
    let exact = root.join("CSV");
    if exact.is_dir() {
        return exact;
    }
    if let Ok(rd) = fs::read_dir(root) {
        for ent in rd.flatten() {
            if ent.file_type().map(|t| t.is_dir()).unwrap_or(false)
                && ent.file_name().to_string_lossy().eq_ignore_ascii_case("CSV")
            {
                return ent.path();
            }
        }
    }
    exact
}

/// 配置链上某个键的最终取值（`None` = 三层都没命中）。
///
/// `keys` 是同一配置项的全部标签（`ConfigData.cs:425-440` 认 `Name` / `Text` / `EngText`
/// 三者，大写比较）。后层覆盖前层；同层内后写覆盖先写（与 `ConfigItem.set` 一致）。
pub fn chain_value(root: &Path, keys: &[&str]) -> Option<String> {
    let mut value: Option<String> = None;
    for (_, path) in chain_files(root) {
        let Ok(text) = fs::read_to_string(&path) else { continue };
        for line in text.lines() {
            let Some((k, v)) = line.split_once(':') else { continue };
            let key = k.trim().to_uppercase();
            if keys.iter().any(|want| key == want.to_uppercase()) {
                value = Some(v.trim().to_string());
            }
        }
    }
    value
}

// ======================== ERH `#DEFINE` 宏表装载（RUST4-C） ========================

/// 一次宏表预扫的结果。
#[derive(Clone, Debug, Default)]
pub struct ErhMacroTable {
    /// 宏名（已大写归一）→ 展开体原文（顶层注释已剥）。
    pub macros: std::collections::BTreeMap<String, String>,
    /// 留痕：缺名 / 参数化宏 / 重名 / 非 `#` 行等（不改成败，供回读与排期）。
    pub issues: Vec<crate::logical::ErhIssue>,
    /// 实际扫过的 ERH 份数。
    pub files: usize,
    /// 第一条链级错误所在文件（`ErhLoader.cs:57-61` 口径：其后再无 ERH 被装载）。
    pub aborted_at: Option<PathBuf>,
}

impl ErhMacroTable {
    /// 命中链级中止时的说明行（无中止返回 `None`）。
    pub fn abort_note(&self) -> Option<String> {
        let p = self.aborted_at.as_ref()?;
        Some(format!(
            "ERH 宏表在 {} 处遇链级错误：其后 ERH 未装载（ErhLoader.cs:57-61）",
            p.display()
        ))
    }
}

/// 递归列出语料里的 `.erh`（后缀大小写不敏感），按路径排序保证可复现。
fn list_erh_files(root: &Path) -> Vec<PathBuf> {
    // 语料缓存已 walk 过同一棵树：命中即零盘遍历（全量语料 217 份，旧 walk 在本机 ≈2 s，
    // 且与缓存线程抢同一批目录项）。
    if crate::corpus_cache::root_matches(root) {
        if let Some(list) = crate::corpus_cache::paths_with_extension("erh") {
            return list;
        }
    }
    let mut out = Vec::new();
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let Ok(rd) = std::fs::read_dir(&dir) else { continue };
        for ent in rd.flatten() {
            let p = ent.path();
            // 不跟随符号链接成环：`file_type()` 不解析链接目标。
            let Ok(ft) = ent.file_type() else { continue };
            if ft.is_dir() {
                stack.push(p);
            } else if ft.is_file()
                && p.extension()
                    .map(|e| e.eq_ignore_ascii_case("erh"))
                    .unwrap_or(false)
            {
                out.push(p);
            }
        }
    }
    out.sort();
    out
}

/// 语料根 → `#DEFINE` 宏表（`Symbols.kt:1193-1265` + `loadErhSymbols:809-829` 的 Rust 腿）。
///
/// 口径：
/// - 只扫 `.erh`（原版 `#DEFINE` 只在头文件里合法：`ErbLoader.cs:415-424`）。
/// - 逐份 `collect_define_macros`，重名**先到者胜**；遇到链级错误即止（`stop_at_chain_error`）。
/// - 宏名大写归一、`macro_ignore_case = true`（原版 `Config.StrComper` = OrdinalIgnoreCase）。
///
/// TODO(verify)：文件序用「路径排序」，而原版是 `ErhLoader.LoadHeaderFiles` 的
/// `Config.GetFiles` 序（`erhOrder`）。仅当**跨文件重名**时才影响「谁先到」，本语料实测 0 例
/// 重名（`issues` 里可查）；`lazyloadingfiles.dat` 索引序接入后按原版替换。
pub fn load_erh_macros(corpus_root: &Path) -> ErhMacroTable {
    let mut table = ErhMacroTable::default();
    let files = list_erh_files(corpus_root);
    table.files = files.len();
    for path in files {
        let bytes = match crate::corpus_cache::read_cow(&path) {
            Ok(b) => b,
            Err(e) => {
                table.issues.push(crate::logical::ErhIssue {
                    line_no: 0,
                    message: format!("读盘失败 {}: {e}", path.display()),
                });
                table.aborted_at = Some(path);
                break;
            }
        };
        let text = crate::logical::decode_bytes_to_text(&bytes);
        let lines = crate::logical::erh_logical_lines(&text);
        // 先到者胜：把「先前装载的 ERH 已定义的名字」快照给本文件用，避免同时借同一张表。
        let prior = table.macros.clone();
        let aborted = crate::logical::collect_define_macros(
            &lines,
            &prior,
            &mut table.macros,
            &mut table.issues,
            true,
        );
        if aborted {
            table.aborted_at = Some(path);
            break;
        }
    }
    table
}

/// 把宏表灌进 [`crate::lexer::LexerConfig`]（`macro_ignore_case` 恒真，见 `Config.StrComper`）。
pub fn attach_erh_macros(cfg: &mut crate::lexer::LexerConfig, corpus_root: &Path) -> ErhMacroTable {
    let table = load_erh_macros(corpus_root);
    cfg.macro_ignore_case = true;
    cfg.macros = std::sync::Arc::new(table.macros.clone());
    // 预置归一化查找表（键全大写）：`expand_macros` 每次 `analyse` 都重扫重键曾是 macros
    // 相位 ~18s CPU 的主因；此处一次性建好、`Arc` 共享给逐语句克隆的配置副本。
    cfg.macro_lookup = Some(std::sync::Arc::new(
        table.macros.iter().map(|(k, v)| (k.to_uppercase(), v.clone())).collect(),
    ));
    table
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn factory_defaults_match_configdata() {
        // spec: ConfigData.cs:106 allow=true / :116 ignore=false
        let f = SystemLexerFlags::default();
        assert!(f.allow_full_space);
        assert!(!f.ignore_triple_symbol);
    }

    #[test]
    fn english_labels_are_read() {
        // 语料 emuera.config:54 / :63 的真实两行（本作值为 NO / NO）。
        let text = "; 注释行\r\nWHITESPACE INCLUDES FULL-WIDTH SPACE:NO\r\nDO NOT PROCESS TRIPLE SYMBOLS INSIDE FORM:YES\r\n";
        let (f, w) = SystemLexerFlags::from_config_text(text);
        assert!(w.is_empty(), "{w:?}");
        assert!(!f.allow_full_space);
        assert!(f.ignore_triple_symbol);
    }

    #[test]
    fn japanese_labels_and_short_names_are_read() {
        let text = "全角スペースをホワイトスペースに含める:NO\nFORM中の三連記号を展開しない:YES\n";
        let (f, _) = SystemLexerFlags::from_config_text(text);
        assert!(!f.allow_full_space && f.ignore_triple_symbol);
        // 内部短名（枚举名）同样命中，spec: ConfigData.GetConfigItem(string) 的 item.Name 分支。
        let (g, _) = SystemLexerFlags::from_config_text("SystemAllowFullSpace:0\nSystemIgnoreTripleSymbol:1\n");
        assert!(!g.allow_full_space && g.ignore_triple_symbol);
    }

    #[test]
    fn bool_value_shapes_follow_try_string_to_bool() {
        // 整数分流、FALSE/TRUE、日文「前/後」全都要认（spec: ConfigItem.cs:335-352）。
        for (value, want) in [
            ("YES", true), ("yes", true), ("TRUE", true), ("1", true), ("前", true),
            ("NO", false), ("false", false), ("0", false), ("後", false),
        ] {
            let text = format!("WHITESPACE INCLUDES FULL-WIDTH SPACE:{value}\n");
            let (f, w) = SystemLexerFlags::from_config_text(&text);
            assert!(w.is_empty(), "{value} 不应告警: {w:?}");
            assert_eq!(f.allow_full_space, want, "{value}");
        }
    }

    #[test]
    fn unknown_key_and_garbage_value_are_handled() {
        // 别的配置项静默跳过；本模块的键给了非布尔值 ⇒ 告警 + 保持出厂值（原版 CodeEE）。
        let text = "TEXT EDITOR:notepad\nWHITESPACE INCLUDES FULL-WIDTH SPACE:maybe\n";
        let (f, w) = SystemLexerFlags::from_config_text(text);
        assert_eq!(f, SystemLexerFlags::default());
        assert_eq!(w.len(), 1);
        assert!(w[0].contains("SYSTEMALLOWFULLSPACE"), "{w:?}");
    }

    /// 三层全缺 ⇒ 出厂值、**零告警**（spec: `ConfigData.cs:514-517` 的缺层 `return false`
    /// 不告警、不填默认值；Kotlin `EmueraConfigParser.loadChainFromDisk` 同一条 `continue`）。
    #[test]
    fn missing_chain_falls_back_to_defaults_silently() {
        let (f, w) = SystemLexerFlags::from_game_root(Path::new("/definitely/not/here"));
        assert_eq!(f, SystemLexerFlags::default());
        assert!(w.is_empty(), "缺层静默跳过：{w:?}");
    }

    #[test]
    fn last_assignment_wins_and_duplicates_warn() {
        let text = "DO NOT PROCESS TRIPLE SYMBOLS INSIDE FORM:YES\nDO NOT PROCESS TRIPLE SYMBOLS INSIDE FORM:NO\n";
        let (f, w) = SystemLexerFlags::from_config_text(text);
        assert!(!f.ignore_triple_symbol, "后写的那行生效");
        assert_eq!(w.len(), 1);
    }

    #[test]
    fn line_without_colon_is_ignored() {
        let (f, w) = SystemLexerFlags::from_config_text("WHITESPACE INCLUDES FULL-WIDTH SPACE NO\n");
        assert_eq!(f, SystemLexerFlags::default());
        assert!(w.is_empty());
    }

    // ---------------- ERH `#DEFINE` 宏表装载（RUST4-C） ----------------

    /// 造一个临时语料根：`ERB/a.ERH` + `ERB/sub/b.erh` + 一份 `.ERB`（不该被扫）。
    fn temp_corpus(tag: &str) -> PathBuf {
        let root = std::env::temp_dir().join(format!("erbcc-macro-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("ERB/sub")).unwrap();
        std::fs::write(
            root.join("ERB/a.ERH"),
            ";コメント\n#DEFINE A1 7\n#DEFINE A2 1 + 2 ;尾注释\n#DEFINE A3 \"x;y\"\n",
        )
        .unwrap();
        std::fs::write(root.join("ERB/sub/b.erh"), "#DEFINE B1 A1\n#DEFINE a1 9\n").unwrap();
        // 非 ERH 后缀不参与宏表（原版 `#DEFINE` 只在头文件里合法）
        std::fs::write(root.join("ERB/c.ERB"), "#DEFINE C1 1\n").unwrap();
        root
    }

    #[test]
    fn load_erh_macros_reads_all_erh_and_expands_uppercase() {
        let root = temp_corpus("basic");
        let t = load_erh_macros(&root);
        assert_eq!(t.files, 2, "只剩两份 ERH（`.ERB` 不算）");
        assert_eq!(t.macros.get("A1").map(String::as_str), Some("7"));
        assert_eq!(t.macros.get("A2").map(String::as_str), Some("1 + 2"));
        assert_eq!(t.macros.get("A3").map(String::as_str), Some("\"x;y\""));
        // 跨文件重名：先到者胜（路径排序把 `a.ERH` 排在 `sub/b.erh` 之前）
        assert_eq!(t.macros.get("A1").map(String::as_str), Some("7"));
        assert!(t.issues.iter().any(|i| i.message.contains("先到者胜")), "{:?}", t.issues);
        assert!(!t.macros.contains_key("C1"), "非 ERH 文件不贡献宏");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn attach_erh_macros_fills_lexer_config() {
        let root = temp_corpus("attach");
        let mut cfg = crate::lexer::LexerConfig::default();
        let t = attach_erh_macros(&mut cfg, &root);
        assert!(cfg.macro_ignore_case, "原版 Config.StrComper = OrdinalIgnoreCase");
        assert_eq!(cfg.macros.len(), t.macros.len());
        assert_eq!(cfg.macros.get("A1").map(String::as_str), Some("7"));
        // 空语料目录不得 panic 且保留空表
        let empty = std::env::temp_dir().join(format!("erbcc-macro-empty-{}", std::process::id()));
        std::fs::create_dir_all(&empty).unwrap();
        let mut cfg2 = crate::lexer::LexerConfig::default();
        let t2 = attach_erh_macros(&mut cfg2, &empty);
        assert!(t2.macros.is_empty() && cfg2.macros.is_empty());
        assert!(t2.abort_note().is_none());
        let _ = std::fs::remove_dir_all(&root);
        let _ = std::fs::remove_dir_all(&empty);
    }
    // ---------------- 三层配置链（`ConfigData.cs:479-510`） ----------------

    /// 造一个游戏根（含 `CSV/`）：给定各层文本，空串 = 不落该文件。
    fn temp_game(tag: &str, default_cfg: &str, emuera_cfg: &str, fixed_cfg: &str) -> PathBuf {
        let root = std::env::temp_dir().join(format!("erbcc-chain-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("CSV")).unwrap();
        std::fs::create_dir_all(root.join("ERB")).unwrap();
        if !default_cfg.is_empty() {
            std::fs::write(root.join("CSV/_default.config"), default_cfg).unwrap();
        }
        if !emuera_cfg.is_empty() {
            std::fs::write(root.join("emuera.config"), emuera_cfg).unwrap();
        }
        if !fixed_cfg.is_empty() {
            std::fs::write(root.join("CSV/_fixed.config"), fixed_cfg).unwrap();
        }
        root
    }

    /// eraMaouEx 的真实形态：根下**没有** `emuera.config`，开关只在 `CSV/_fixed.config`
    /// （`FORM中の三連記号を展開しない:YES`）。只看一层的旧实现会退回出厂 `false`，
    /// 于是 FORM 串里的 `==============` / `***` 被当三连记号展开点（段 3 差 124 B）。
    #[test]
    fn chain_reads_fixed_layer_when_root_config_absent() {
        let root = temp_game(
            "maou",
            "大文字小文字の違いを無視する:YES\n",
            "",
            "FORM中の三連記号を展開しない:YES\n",
        );
        let (f, w) = SystemLexerFlags::from_game_root(&root);
        assert!(f.ignore_triple_symbol, "CSV/_fixed.config 的日文键必须被读到");
        assert!(w.is_empty(), "缺层静默跳过，不告警：{w:?}");
        let names: Vec<String> = chain_files(&root)
            .iter()
            .map(|(_, p)| p.file_name().unwrap().to_string_lossy().into_owned())
            .collect();
        assert_eq!(names, vec!["_default.config", "_fixed.config"], "缺 emuera 层");
        let _ = std::fs::remove_dir_all(&root);
    }

    /// 顺序即优先级（spec: `ConfigData.cs:491-493`）：default → emuera → fixed，后层覆盖前层。
    #[test]
    fn chain_later_layer_overrides_earlier() {
        let root = temp_game(
            "order",
            "FORM中の三連記号を展開しない:NO\n",
            "FORM中の三連記号を展開しない:NO\n",
            "FORM中の三連記号を展開しない:YES\n",
        );
        let (f, _) = SystemLexerFlags::from_game_root(&root);
        assert!(f.ignore_triple_symbol, "fixed 层压过前两层");
        std::fs::write(root.join("emuera.config"), "FORM中の三連記号を展開しない:YES\n").unwrap();
        let _ = std::fs::remove_file(root.join("CSV/_fixed.config"));
        let (f2, _) = SystemLexerFlags::from_game_root(&root);
        assert!(f2.ignore_triple_symbol, "缺 fixed 层时 emuera 层生效");
        let _ = std::fs::remove_dir_all(&root);
    }

    /// 下划线形优先：`_default.config` 存在就**不再看** `default.config`（spec: `:483-486`）；
    /// `_fixed.config` 同理（`:487-490`）。
    #[test]
    fn chain_prefers_underscore_variant_and_ignores_plain_one() {
        let root = temp_game("underscore", "全角スペースをホワイトスペースに含める:NO\n", "", "");
        // 无下划线形写相反值：若被读了就会翻成 true。
        std::fs::write(
            root.join("CSV/default.config"),
            "全角スペースをホワイトスペースに含める:YES\n",
        )
        .unwrap();
        let (f, _) = SystemLexerFlags::from_game_root(&root);
        assert!(!f.allow_full_space, "只看 `_default.config`");
        let _ = std::fs::remove_dir_all(&root);
    }

    /// `chain_value`：同一条配置项的多栏标签（`Name` / 日文 / 英文）都认，三层链折最终值。
    /// 判例 = meta 的 `dim-config` 位（`セーブデータをバイナリ形式で保存する`）。
    #[test]
    fn chain_value_folds_any_label_over_three_layers() {
        let root = temp_game(
            "value",
            "USE THE BINARY FORMAT FOR SAVING DATA:NO\n",
            "",
            "セーブデータをバイナリ形式で保存する:YES\n",
        );
        let keys = [
            "USE THE BINARY FORMAT FOR SAVING DATA",
            "セーブデータをバイナリ形式で保存する",
        ];
        assert_eq!(chain_value(&root, &keys).as_deref(), Some("YES"));
        let empty = std::env::temp_dir().join(format!("erbcc-chain-empty-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&empty);
        assert_eq!(chain_value(&empty, &keys), None, "三层全缺 = 无命中（不发明默认值）");
        let _ = std::fs::remove_dir_all(&root);
        let _ = std::fs::remove_dir_all(&empty);
    }
}
