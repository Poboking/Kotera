//! R9-B 源侧符号装载器（纯 Rust，运行期不启动 JVM）。
//!
//! 本模块把 `src/symbols.rs` 那一层从「JVM 报告序列化层」扩展为**源侧真正的符号装载器**：
//! 逐函数等价复刻 Kotlin `core-vm/.../frontend/Symbols.kt`（`LabelTable.build` /
//! `scanLabels` / `collectErhSymbols` / `parseDimSpec` / `countTypedArgs` /
//! `ErbPreprocessor` / `checkUser*Name`），吃 ERB 语料 + R9-A 随仓冻结装载序
//! （`data/load-order-erb.txt` / `load-order-erh.txt`），产出与 Kotlin `symbols --json`
//! **逐字段全等**的 [`symbols::SymbolSummary`，再复用 [`symbols::to_json`] 发射。
//!
//! 复刻要点（与任务书逐条对应）：
//! - `LabelTable` 构建 / `defsOf` 查名 / `resolve` 查定义 / `duplicateGroups`；
//! - `defIndex`（每条标签 +1）与 `fileIndex`（每个 ERB 文件 +1）在 `addFile` 分配，
//!   装载序 = R9-A 冻结的 ja-JP 序（`load-order-erb.txt`，4300 行）；
//! - 7 组重名（任务书旧口径「6 组」是早期语料快照；当前 4517 份语料 Kotlin 实测 7 组，
//!   全部为事件标签）：非事件同名最后装载者胜（`resolve`），事件同名进 4 桶
//!   （ONLY→PRI→NORMAL→LATER）；JSON 的 `defs`
//!   按**装载序**（defIndex 升序）发射，与 Kotlin `duplicateGroups()` 一致；
//! - `dim` 表：ERH `#DIM CONST` 原文收集（`collectErhSymbols`）+ ERB 函数体内私有
//!   `#DIM/#DIMS`（`parseDimSpec` + 同函数先到者胜 `seenDims`）；
//! - ERH 宏序：`#DEFINE` 先到者胜、参数化宏/重名/保留名拒绝、链级错误中止剩余 ERH；
//! - 禁载相位：ERH 链级中止（非 `#` 行 / 空指令 / 缺宏名 / 重名宏 / 参数化宏 /
//!   ERH 内 `#FUNCTION*` / 未知 `#` 指令），ERB 空 `@` 名不登记、无归属 `#` 丢弃、
//!   私有 `#DIM` 语法闸 + 名表闸 + 函数内重名丢弃、事件/系统标签上的 `#FUNCTION` 不置位。
//!
//! 判据（唯一）：`erbcc symbols-native --corpus <真实语料> --json <out>` 的发射文本与
//! Kotlin `symbols --json` 落盘逐字节相同（全量 122,289 定义实测 9,798 B 全等）。
//! 运行期不依赖 JVM。

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use crate::symbols::{self, DimSpec, DuplicateGroup, LabelDef, Stats, SymbolSummary};
use crate::stmt::FunctionTables;
use crate::types::{ErbccError, Outcome};

/// R9-A 冻结的 ERB 装载序（4300 条，相对语料 ERB 根，`/` 分隔）。
const ERB_ORDER_TXT: &str = include_str!("../data/load-order-erb.txt");
/// R9-A 冻结的 ERH 装载序（217 条）。
const ERH_ORDER_TXT: &str = include_str!("../data/load-order-erh.txt");
/// Rust 侧内建名表（Kotlin `BuiltinSymbols` + `FunctionCode.BY_NAME` 的活导出），
/// 供 `nameKind` 禁载查表半使用；运行期只读内嵌 TSV，不依赖 JVM。
const FUNCODES_TSV: &str = include_str!("../tests/data/funcodes.tsv");

// ===========================================================================
// 常量名表（逐字照抄 Symbols.kt:81-143 / LexicalAnalyzer.kt:40）
// ===========================================================================

/// `Symbols.IDENT_TERMINATORS` = `core.lexer.IDENT_TERMINATORS`（`LexicalAnalyzer.kt:39-40`）。
const IDENT_TERMINATORS: &str = " \u{3000}.+-*/%=!<>|&^~?#)}],:({[$\\'\"@;\t";

fn is_ident_term(c: char) -> bool {
    IDENT_TERMINATORS.contains(c)
}

/// `Symbols.EVENT_LABEL_NAMES`（11 名，`Symbols.kt:81-85`）。
const EVENT_LABEL_NAMES: &[&str] = &[
    "EVENTFIRST",
    "EVENTTRAIN",
    "EVENTLOAD",
    "EVENTSHOP",
    "EVENTBUY",
    "EVENTCOM",
    "EVENTEND",
    "EVENTTURNEND",
    "EVENTCOMEND",
    "BEFORE_THROW",
    "BEFORE_ERROR",
];

/// `Symbols.SYSTEM_LABEL_NAMES`（25 名，`Symbols.kt:88-94`）。
const SYSTEM_LABEL_NAMES: &[&str] = &[
    "EVENTFIRST",
    "EVENTTRAIN",
    "EVENTLOAD",
    "EVENTSHOP",
    "SHOW_SHOP",
    "USERABLUP",
    "SHOW_JUEL",
    "EVENTBUY",
    "EVENTCOM",
    "EVENTEND",
    "SAVEINFO",
    "USERSHOP",
    "SOURCE_CHECK",
    "EVENTTURNEND",
    "SYSTEM_TITLE",
    "CALLTRAINEND",
    "SHOW_USERCOM",
    "EVENTCOMEND",
    "SHOW_STATUS",
    "SYSTEM_LOADEND",
    "TITLE_LOADGAME",
    "USERCOM",
    "SHOW_ABLUP_SELECT",
    "SYSTEM_AUTOSAVE",
];

/// `Symbols.RESERVED_NAMES`（15 个，`Symbols.kt:140-143`）。
const RESERVED_NAMES: &[&str] = &[
    "IS", "TO", "INT", "STR", "REFFUNC", "STATIC", "DYNAMIC", "GLOBAL", "PRIVATE", "SAVEDATA",
    "CHARADATA", "REF", "__DEBUG__", "__SKIP__", "_",
];

/// `Symbols.isEventLabelName`（`Symbols.kt:101`）。
pub fn is_event_label_name(name: &str) -> bool {
    let u = name.to_uppercase();
    EVENT_LABEL_NAMES.iter().any(|n| *n == u)
}

/// `Symbols.isSystemLabelName`（`Symbols.kt:103-106`）：集合 + 三条正则
/// `^COM[0-9]+$` / `^COM_ABLE[0-9]+$` / `^ABLUP[0-9]+$`（`Symbols.kt:97-99`）。
pub fn is_system_label_name(name: &str) -> bool {
    let u = name.to_uppercase();
    if SYSTEM_LABEL_NAMES.iter().any(|n| *n == u) {
        return true;
    }
    let digits = |s: &str, prefix: &str| -> bool {
        s.strip_prefix(prefix)
            .map(|rest| !rest.is_empty() && rest.bytes().all(|b| b.is_ascii_digit()))
            .unwrap_or(false)
    };
    digits(&u, "COM") || digits(&u, "COM_ABLE") || digits(&u, "ABLUP")
}

// ===========================================================================
// 解码 / 行切分 / 行首剥离（Symbols.kt:1824-1840 / 1795-1809）
// ===========================================================================

/// `Symbols.decode`（`Symbols.kt:1824-1840`）：剥 UTF-8 BOM → 严格 UTF-8 → 失败回退
/// windows-31j(CP932，非严格替换)。运行期不依赖 JVM，用 `encoding_rs`。
pub fn decode_symbols(bytes: &[u8]) -> String {
    let body = if bytes.len() >= 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF {
        &bytes[3..]
    } else {
        bytes
    };
    match std::str::from_utf8(body) {
        Ok(s) => s.to_string(),
        Err(_) => encoding_rs::SHIFT_JIS.decode(body).0.into_owned(),
    }
}

/// `Symbols.stripWs`（`Symbols.kt:1795-1809`）：只跳 `' '`/`'\t'`；`U+3000` 原样返回；
/// `;!;`/`;^;` 跳过继续；其余 `;` 起整行废弃（返回空串）。
fn strip_ws(line: &str) -> &str {
    let b = line.as_bytes();
    let mut i = 0usize;
    while i < b.len() {
        match b[i] {
            b' ' | b'\t' => i += 1,
            b';' => {
                if line[i..].starts_with(";!;") || line[i..].starts_with(";^;") {
                    i += 3;
                    continue;
                }
                return "";
            }
            // U+3000 = EF 80 80：原样返回其后内容（不跳空白）。
            0xE3 if i + 2 < b.len() && b[i + 1] == 0x80 && b[i + 2] == 0x80 => return &line[i..],
            _ => return &line[i..],
        }
    }
    ""
}

/// `Symbols.erhLogicalLineSequence`（`Symbols.kt:1376-1403`）的惰性核：
/// 边消费边在「独占一行的 `{`」处求值 `disabled()`（ERB 扫描传 `pp.disabled`，
/// ERH 收集传恒 false），非 Disabled 时把 `{ ... }` 块以单空格合并、行号取闭合行。
struct LogicalSeq<'a> {
    raw: Vec<String>,
    i: usize,
    /// 独占 `{` 合并判定用的实时禁用态（scan_labels 里由 `pp.disabled` 同步进 Cell；
    /// ERH 收集传恒 false 的 Cell）。用 Cell 而非闭包，避免迭代器持有 `&pp` 与循环内
    /// `pp.process` 的可变借用冲突；求值时机与 Kotlin 惰性 `disabled()` 一致。
    disabled: &'a std::cell::Cell<bool>,
}

impl<'a> LogicalSeq<'a> {
    fn new(text: &str, disabled: &'a std::cell::Cell<bool>) -> Self {
        Self { raw: crate::logical::split_lines(text), i: 0, disabled }
    }
}

impl Iterator for LogicalSeq<'_> {
    type Item = (i32, String);
    fn next(&mut self) -> Option<Self::Item> {
        while self.i < self.raw.len() {
            let line = strip_ws(&self.raw[self.i]).to_string();
            self.i += 1; // 此后 i == 刚消费那行的 1 基行号
            if line.is_empty() {
                continue;
            }
            // 对齐 Kotlin erhLogicalLineSequence：`line.trim() != "{" || disabled()` 才直接 yield；
            // 否则（独占 `{` 且当前未禁用）合并到独占 `}`。
            if line.trim() != "{" || self.disabled.get() {
                return Some((self.i as i32, line));
            }
            let mut sb = String::new();
            while self.i < self.raw.len() {
                let t = self.raw[self.i].trim().to_string();
                self.i += 1;
                if t == "}" {
                    break;
                }
                if t.is_empty() || t == "{" {
                    continue;
                }
                if !sb.is_empty() {
                    sb.push(' ');
                }
                sb.push_str(&t);
            }
            if !sb.is_empty() {
                return Some((self.i as i32, sb));
            }
        }
        None
    }
}

// ===========================================================================
// ErbPreprocessor（ErbPreprocessor.kt 全量移植；scanLabels 用）
// ===========================================================================

struct ErbPreprocessor {
    disabled: bool,
    skip: bool,
    done: bool,
    pp_match: Vec<String>,
    disabled_stack: Vec<bool>,
    done_stack: Vec<bool>,
    macro_keys: HashSet<String>,
    warnings: Vec<String>,
    file: String,
}

impl ErbPreprocessor {
    fn new(macro_names: &HashSet<String>, file: &str) -> Self {
        Self {
            disabled: false,
            skip: false,
            done: false,
            pp_match: Vec::new(),
            disabled_stack: Vec::new(),
            done_stack: Vec::new(),
            macro_keys: macro_names.clone(),
            warnings: Vec::new(),
            file: file.to_string(),
        }
    }

    /// `ErbPreprocessor.process`（`ErbPreprocessor.kt:92-121`）：返回 true = 该行被消费。
    fn process(&mut self, content: &str, line_no: i32) -> bool {
        if !content.starts_with('[') || content.starts_with("[[") {
            return false;
        }
        let body = content[1..].split_once(']').map(|(b, _)| b).unwrap_or(&content[1..]);
        let kw_raw: String = body.chars().take_while(|c| !is_ident_term(*c)).collect();
        let kw = kw_raw.to_uppercase();
        let rest = &body[kw_raw.len()..];
        let rest = rest.trim_start_matches([' ', '\t']);
        let arg: String = rest.chars().take_while(|c| !is_ident_term(*c)).collect::<String>().to_uppercase();
        self.add_keyword(&kw, &arg, line_no);
        if self.skip {
            self.disabled = true;
        }
        true
    }

    fn warn(&mut self, line_no: i32, message: &str) {
        self.warnings.push(format!("{}:{} {}", self.file, line_no, message));
    }

    /// `ErbPreprocessor.addKeyword`（`ErbPreprocessor.kt:127-224`）。
    fn add_keyword(&mut self, kw: &str, arg: &str, line_no: i32) {
        match kw {
            "SKIPSTART" => {
                if !arg.is_empty() {
                    self.warn(line_no, "[SKIPSTART] 多余参数（原版 HasTooManyArg level 1：忽略该指令，不改变状态）");
                    return;
                }
                if self.skip {
                    self.warn(line_no, "[SKIPSTART] 重复使用（原版 DuplicateSkipstart level 1：忽略，不嵌套）");
                    return;
                }
                self.pp_match.push("SKIPEND".to_string());
                self.disabled_stack.push(self.disabled);
                self.done_stack.push(self.done);
                self.skip = true;
                self.disabled = true;
                self.done = false;
            }
            "SKIPEND" => {
                if !arg.is_empty() {
                    self.warn(line_no, "[SKIPEND] 多余参数（原版 HasTooManyArg level 1：忽略该指令，不改变状态）");
                    return;
                }
                let top = self.pp_match.pop().unwrap_or_default();
                if top != "SKIPEND" {
                    self.warn(line_no, "[SKIPSTART] と対応しない [SKIPEND]（原版 UnexpectedSkipend level 1：忽略）");
                    return;
                }
                self.skip = false;
                self.disabled = self.disabled_stack.pop().unwrap_or(false);
                self.done = self.done_stack.pop().unwrap_or(false);
            }
            "IF" | "IF_DEBUG" | "IF_NDEBUG" => {
                if kw == "IF" && arg.is_empty() {
                    self.warn(line_no, "[IF] 缺参数（原版 MissingArguments level 1：忽略该指令，不改变状态）");
                    return;
                }
                if kw != "IF" && !arg.is_empty() {
                    self.warn(line_no, &format!("[{kw}] 多余参数（原版 HasTooManyArg level 1：忽略该指令，不改变状态）"));
                    return;
                }
                self.pp_match.push("ELSEIF".to_string());
                self.disabled_stack.push(self.disabled);
                self.done_stack.push(self.done);
                self.disabled = match kw {
                    "IF" => !self.macro_keys.contains(arg),
                    "IF_DEBUG" => true, // debugMode 恒 false → !debugMode = true
                    _ => false,         // IF_NDEBUG → debugMode = false
                };
                self.done = !self.disabled;
            }
            "ELSEIF" => {
                if arg.is_empty() {
                    self.warn(line_no, "[ELSEIF] 缺参数（原版 MissingArguments level 1：忽略该指令，不改变状态）");
                    return;
                }
                let top = self.pp_match.pop().unwrap_or_default();
                if top != "ELSEIF" {
                    self.warn(line_no, "[ELSEIF] 无匹配的 [IF]（原版 IsInvalid level 1：忽略，不改变状态）");
                    return;
                }
                self.pp_match.push("ELSEIF".to_string());
                self.disabled = self.done || !self.macro_keys.contains(arg);
                self.done = self.done || !self.disabled;
            }
            "ELSE" => {
                if !arg.is_empty() {
                    self.warn(line_no, "[ELSE] 多余参数（原版 HasTooManyArg level 1：忽略该指令，不改变状态）");
                    return;
                }
                let top = self.pp_match.pop().unwrap_or_default();
                if top != "ELSEIF" {
                    self.warn(line_no, "[ELSE] 无匹配的 [IF]（原版 IsInvalid level 1：忽略，不改变状态）");
                    return;
                }
                self.pp_match.push("ENDIF".to_string());
                self.disabled = self.done;
                self.done = true;
            }
            "ENDIF" => {
                if !arg.is_empty() {
                    self.warn(line_no, "[ENDIF] 多余参数（原版 HasTooManyArg level 1：忽略该指令，不改变状态）");
                    return;
                }
                let top = self.pp_match.pop().unwrap_or_default();
                if top != "ENDIF" && top != "ELSEIF" {
                    self.warn(line_no, "対応する [IF] のない [ENDIF]（原版 UnexpectedMacroEndif level 1：忽略）");
                    return;
                }
                self.disabled = self.disabled_stack.pop().unwrap_or(false);
                self.done = self.done_stack.pop().unwrap_or(false);
            }
            _ => {
                self.warn(line_no, &format!("未知预处理指令 [{kw}]（原版 Warn level 1: UnrecognizedPreprosessor，该行不进正文）"));
            }
        }
    }

    /// `ErbPreprocessor.fileEnd`（`ErbPreprocessor.kt:227-233`）。
    fn file_end(&mut self, line_no: i32) {
        if let Some(mut text) = self.pp_match.pop() {
            if text == "ELSEIF" {
                text = "ENDIF".to_string();
            }
            self.warn(line_no, &format!("预处理区间未闭合：缺少 [{text}]（原版 Warn level 1: ～がありません）"));
        }
    }
}

// ===========================================================================
// 名表禁载相位（Symbols.kt:122-281）
// ===========================================================================

#[derive(Clone, Copy, PartialEq, Eq)]
enum NameKind {
    Reserved,
    SystemMethod,
    SystemVariable,
    SystemInstrument,
}

fn function_tables() -> &'static FunctionTables {
    static T: OnceLock<FunctionTables> = OnceLock::new();
    T.get_or_init(|| FunctionTables::from_tsv(FUNCODES_TSV).expect("内嵌 funcodes.tsv 解析失败"))
}

/// `Symbols.nameKind`（`Symbols.kt:157-164`）：保留字 → 系统方法 → 系统变量 → 系统指令。
fn name_kind(u: &str) -> Option<NameKind> {
    if RESERVED_NAMES.iter().any(|n| *n == u) {
        return Some(NameKind::Reserved);
    }
    let t = function_tables();
    if t.has_method(u) {
        return Some(NameKind::SystemMethod);
    }
    if t.var_of(u).is_some() {
        return Some(NameKind::SystemVariable);
    }
    if t.code_of(u).is_some() {
        return Some(NameKind::SystemInstrument);
    }
    None
}

/// `Symbols.hasBadSymbol`（`Symbols.kt:173-174`）。
fn has_bad_symbol(name: &str) -> bool {
    name.chars().any(|c| {
        let code = c as u32;
        (0x21..=0x7E).contains(&code) && c != '_' && !c.is_ascii_alphanumeric()
    })
}

/// `Symbols.checkUserMacroName`（`Symbols.kt:208-225`）。
fn check_user_macro_name(name: &str, user_macros: &HashSet<String>) -> Option<String> {
    if has_bad_symbol(name) {
        return Some(format!("宏名\"{name}\"包含\"_\"以外的符号"));
    }
    match name_kind(&name.to_uppercase()) {
        Some(NameKind::Reserved) => return Some(format!("宏名\"{name}\"为Emuera的保留字")),
        Some(NameKind::SystemMethod | NameKind::SystemInstrument) => {
            return Some(format!("宏名\"{name}\"为Emuera所使用的变量或者命令名"))
        }
        Some(NameKind::SystemVariable) => return Some(format!("宏名\"{name}\"为Emuera所使用的变量名")),
        None => {}
    }
    let u = name.to_uppercase();
    if user_macros.contains(&u) {
        return Some(format!("宏名\"{name}\"为已定义的宏"));
    }
    None
}

/// `Symbols.checkUserVarName`（`Symbols.kt:183-202`）。
fn check_user_var_name(name: &str, user_macros: &HashSet<String>, user_globals: &HashSet<String>) -> Option<String> {
    if has_bad_symbol(name) {
        return Some(format!("变量名\"{name}\"包含\"_\"以外的符号"));
    }
    match name_kind(&name.to_uppercase()) {
        Some(NameKind::Reserved) => return Some(format!("变量名\"{name}\"为Emuera的保留字")),
        Some(NameKind::SystemMethod | NameKind::SystemInstrument) => {
            return Some(format!("变量名\"{name}\"为Emuera所使用的变量或者命令名"))
        }
        Some(NameKind::SystemVariable) => return Some(format!("变量名\"{name}\"为Emuera所使用的变量名")),
        None => {}
    }
    let u = name.to_uppercase();
    if user_macros.contains(&u) {
        return Some(format!("变量名\"{name}\"为已定义的宏"));
    }
    if user_globals.contains(&u) {
        return Some(format!("变量名\"{name}\"为用户已定义的全局变量名"));
    }
    None
}

/// `Symbols.checkUserPrivateVarName`（`Symbols.kt:257-281`）。
fn check_user_private_var_name(name: &str, user_macros: &HashSet<String>) -> Option<String> {
    if name.is_empty() {
        return Some("没有标签名".to_string());
    }
    if has_bad_symbol(name) {
        return Some(format!("变量名\"{name}\"包含\"_\"以外的符号"));
    }
    if name.chars().next().map(|c| c.is_ascii_digit()).unwrap_or(false) {
        return Some(format!("变量名\"{name}\"以半角数字开头"));
    }
    match name_kind(&name.to_uppercase()) {
        Some(NameKind::Reserved) => return Some(format!("变量名\"{name}\"为Emuera的保留字")),
        Some(NameKind::SystemMethod | NameKind::SystemInstrument) => {
            return Some(format!("变量名\"{name}\"为Emuera所使用的变量或者命令名"))
        }
        Some(NameKind::SystemVariable) => return Some(format!("变量名\"{name}\"为Emuera所使用的变量名")),
        None => {}
    }
    let u = name.to_uppercase();
    if user_macros.contains(&u) {
        return Some(format!("变量名\"{name}\"为已定义的宏"));
    }
    None
}

// ===========================================================================
// #DIM 解析（Symbols.kt:1500-1697）
// ===========================================================================

#[derive(Clone, Copy, PartialEq, Eq)]
enum DimKw {
    Const,
    Ref,
    Dynamic,
    Static,
    Global,
    Savedata,
    Chardata,
}

impl DimKw {
    fn from_upper(word: &str) -> Option<DimKw> {
        Some(match word {
            "CONST" => DimKw::Const,
            "REF" => DimKw::Ref,
            "DYNAMIC" => DimKw::Dynamic,
            "STATIC" => DimKw::Static,
            "GLOBAL" => DimKw::Global,
            "SAVEDATA" => DimKw::Savedata,
            "CHARADATA" => DimKw::Chardata,
            _ => return None,
        })
    }
    fn as_str(self) -> &'static str {
        match self {
            DimKw::Const => "CONST",
            DimKw::Ref => "REF",
            DimKw::Dynamic => "DYNAMIC",
            DimKw::Static => "STATIC",
            DimKw::Global => "GLOBAL",
            DimKw::Savedata => "SAVEDATA",
            DimKw::Chardata => "CHARADATA",
        }
    }
}

/// 内部 `#DIM` 声明（未求值原文）。
#[derive(Debug, Clone)]
struct NDimSpec {
    name: String,
    is_str: bool,
    dims: Vec<String>,
    keywords: Vec<String>,
    initializer: Option<String>,
}

struct DimParse {
    spec: Option<NDimSpec>,
    reject: Option<String>,
}

fn is_dim_blank(c: char) -> bool {
    c == ' ' || c == '\t' || c == '\u{3000}'
}

/// `Symbols.parseDimSpec`（`Symbols.kt:1500-1639`）。
fn parse_dim_spec(keyword: &str, body: &str, is_private: bool) -> DimParse {
    let is_str = keyword.eq_ignore_ascii_case("DIMS");
    let ch: Vec<char> = body.chars().collect();
    let n = ch.len();
    let mut i = 0usize;
    let skip_blanks = |i: &mut usize| {
        while *i < n && is_dim_blank(ch[*i]) {
            *i += 1;
        }
    };

    let mut kws: Vec<DimKw> = Vec::new();
    let mut dynamic_seen = false;
    let mut static_now = true;
    let mut ref_ = false;
    let name: String;

    loop {
        skip_blanks(&mut i);
        if i >= n || ch[i] == ',' || ch[i] == '=' {
            return DimParse { spec: None, reject: None };
        }
        let start = i;
        while i < n
            && !is_dim_blank(ch[i])
            && ch[i] != ','
            && ch[i] != '='
            && ch[i] != ';'
        {
            i += 1;
        }
        let word: String = ch[start..i].iter().collect();
        let kw = match DimKw::from_upper(&word.to_uppercase()) {
            Some(k) => k,
            None => {
                name = word;
                break;
            }
        };
        if kws.contains(&kw) {
            return DimParse { spec: None, reject: None };
        }
        match kw {
            DimKw::Const => {
                if kws.contains(&DimKw::Chardata)
                    || kws.contains(&DimKw::Global)
                    || kws.contains(&DimKw::Savedata)
                    || ref_
                    || !static_now
                {
                    return DimParse { spec: None, reject: None };
                }
                kws.push(kw);
            }
            DimKw::Ref => {
                if (dynamic_seen && static_now)
                    || kws.contains(&DimKw::Chardata)
                    || kws.contains(&DimKw::Global)
                    || kws.contains(&DimKw::Savedata)
                    || kws.contains(&DimKw::Const)
                {
                    return DimParse { spec: None, reject: None };
                }
                kws.push(kw);
                ref_ = true;
                static_now = false;
            }
            DimKw::Dynamic => {
                if !is_private
                    || kws.contains(&DimKw::Chardata)
                    || kws.contains(&DimKw::Const)
                    || dynamic_seen
                {
                    return DimParse { spec: None, reject: None };
                }
                kws.push(kw);
                dynamic_seen = true;
                static_now = false;
            }
            DimKw::Static => {
                if !is_private
                    || kws.contains(&DimKw::Chardata)
                    || dynamic_seen
                    || ref_
                {
                    return DimParse { spec: None, reject: None };
                }
                kws.push(kw);
                dynamic_seen = true;
                static_now = true;
            }
            DimKw::Global => {
                if is_private
                    || kws.contains(&DimKw::Chardata)
                    || ref_
                    || kws.contains(&DimKw::Const)
                    || dynamic_seen
                {
                    return DimParse { spec: None, reject: None };
                }
                kws.push(kw);
            }
            DimKw::Savedata => {
                if is_private || dynamic_seen || ref_ || kws.contains(&DimKw::Const) {
                    return DimParse { spec: None, reject: None };
                }
                kws.push(kw);
            }
            DimKw::Chardata => {
                if is_private
                    || ref_
                    || kws.contains(&DimKw::Const)
                    || dynamic_seen
                    || kws.contains(&DimKw::Global)
                {
                    return DimParse { spec: None, reject: None };
                }
                kws.push(kw);
            }
        }
    }

    let rest = cut_analyse_comment(&ch[i..].iter().collect::<String>());
    if rest.trim().is_empty() {
        if kws.contains(&DimKw::Const) {
            return DimParse { spec: None, reject: None };
        }
        return DimParse {
            spec: Some(NDimSpec {
                name,
                is_str,
                dims: Vec::new(),
                keywords: kws.iter().map(|k| k.as_str().to_string()).collect(),
                initializer: None,
            }),
            reject: None,
        };
    }
    let eq = top_level_index_of(&rest, '=');
    let (dims_part, init) = if let Some(eq) = eq {
        let dp = rest[..eq].to_string();
        let init = rest[eq + 1..].trim().to_string();
        if kws.contains(&DimKw::Ref) {
            return DimParse { spec: None, reject: None };
        }
        (dp, Some(init))
    } else {
        (rest.clone(), None)
    };
    let segs: Vec<String> = split_top_level(&dims_part, ',')
        .into_iter()
        .map(|s| s.trim().to_string())
        .collect();
    let dims: Vec<String> = if kws.contains(&DimKw::Ref) {
        for seg in segs.iter().skip(1) {
            if let Some(v) = literal_size(seg) {
                if v != 0 {
                    return DimParse {
                        spec: None,
                        reject: Some("引用型变量不能指定数组大小(请省略或指定为0)".to_string()),
                    };
                }
            }
        }
        vec!["".to_string(); segs.len().saturating_sub(1)]
    } else {
        let kept: Vec<String> = segs.into_iter().filter(|s| !s.is_empty()).collect();
        for seg in &kept {
            if let Some(v) = literal_size(seg) {
                if v <= 0 || v > 1_000_000 {
                    return DimParse {
                        spec: None,
                        reject: Some("用户定义变量的数组大小须在1至1000000之间".to_string()),
                    };
                }
            }
        }
        kept
    };
    if kws.contains(&DimKw::Const) && dims.len() > 1 {
        return DimParse { spec: None, reject: None };
    }
    if kws.contains(&DimKw::Chardata) && dims.len() > 2 {
        return DimParse { spec: None, reject: None };
    }
    if dims.len() > 3 {
        return DimParse { spec: None, reject: None };
    }
    DimParse {
        spec: Some(NDimSpec {
            name,
            is_str,
            dims,
            keywords: kws.iter().map(|k| k.as_str().to_string()).collect(),
            initializer: init,
        }),
        reject: None,
    }
}

/// `Symbols.literalSize`（`Symbols.kt:1649-1654`）。
fn literal_size(seg: &str) -> Option<i64> {
    let s = seg.trim();
    if s.is_empty() {
        return None;
    }
    if let Some(hex) = s.strip_prefix("0x").or_else(|| s.strip_prefix("0X")) {
        return i64::from_str_radix(hex, 16).ok();
    }
    s.parse::<i64>().ok()
}

/// `Symbols.topLevelIndexOf`（`Symbols.kt:1657-1674`）。
fn top_level_index_of(s: &str, ch: char) -> Option<usize> {
    let mut depth = 0i32;
    let mut in_str = false;
    for (i, c) in s.char_indices() {
        if in_str {
            if c == '"' {
                in_str = false;
            }
        } else {
            match c {
                '"' => in_str = true,
                '(' | '[' => depth += 1,
                ')' | ']' => depth -= 1,
                x if x == ch && depth == 0 => return Some(i),
                _ => {}
            }
        }
    }
    None
}

/// `Symbols.splitTopLevel`（`Symbols.kt:1677-1697`）。
fn split_top_level(s: &str, sep: char) -> Vec<String> {
    let mut out = Vec::new();
    let mut depth = 0i32;
    let mut in_str = false;
    let mut start = 0usize;
    for (i, c) in s.char_indices() {
        if in_str {
            if c == '"' {
                in_str = false;
            }
        } else {
            match c {
                '"' => in_str = true,
                '(' | '[' => depth += 1,
                ')' | ']' => depth -= 1,
                x if x == sep && depth == 0 => {
                    out.push(s[start..i].to_string());
                    start = i + c.len_utf8();
                }
                _ => {}
            }
        }
    }
    out.push(s[start..].to_string());
    out
}

// ===========================================================================
// 注释剥离 / 实参计数 / 整数求值（Symbols.kt:1406-1453 / 1724-1789 / 1469-1476）
// ===========================================================================

/// `Symbols.cutComment`（`Symbols.kt:1406-1427`，`#DEFINE` 展开体）。
fn cut_comment(s: &str) -> String {
    let mut in_str = false;
    let mut i = 0usize;
    let chars: Vec<char> = s.chars().collect();
    while i < chars.len() {
        let c = chars[i];
        if in_str {
            if c == '"' {
                in_str = false;
            }
        } else if c == '"' {
            in_str = true;
        } else if c == ';' {
            if i + 2 < chars.len() && chars[i] == ';' && chars[i + 1] == '!' && chars[i + 2] == ';' {
                i += 3;
                continue;
            }
            return chars[..i].iter().collect::<String>().trim_end().to_string();
        }
        i += 1;
    }
    s.to_string()
}

/// `Symbols.cutAnalyseComment`（`Symbols.kt:1436-1453`，`#DIM`/`#LOCALSIZE` 值段）。
fn cut_analyse_comment(s: &str) -> String {
    let mut in_str = false;
    let mut i = 0usize;
    let chars: Vec<char> = s.chars().collect();
    while i < chars.len() {
        let c = chars[i];
        if in_str {
            if c == '"' {
                in_str = false;
            }
        } else {
            match c {
                '"' => in_str = true,
                ';' => {
                    if i + 2 < chars.len() && chars[i + 1] == '!' && chars[i + 2] == ';' {
                        i += 3;
                        continue;
                    }
                    return chars[..i].iter().collect();
                }
                _ => {}
            }
        }
        i += 1;
    }
    s.to_string()
}

/// `Symbols.countTypedArgs`（`Symbols.kt:1724-1786`）。返回 (总数, 整型, 字符串)。
fn count_typed_args(line: &str, open: usize) -> (i64, i64, i64) {
    let chars: Vec<char> = line.chars().collect();
    let mut depth = 0i32;
    let mut in_str = false;
    let mut total = 0i64;
    let mut int_cnt = 0i64;
    let mut str_cnt = 0i64;
    let mut seg_start = open + 1;
    let mut i = open;

    fn classify(seg: &str) -> i64 {
        let mut s = seg.trim();
        if s.len() >= 4 && s.starts_with("REF ") {
            s = s[4..].trim();
        }
        let mut n = 0usize;
        let sc: Vec<char> = s.chars().collect();
        while n < sc.len() && !matches!(sc[n], ' ' | '=' | '(' | ':' | ')') {
            n += 1;
        }
        let name: String = sc[..n].iter().collect();
        if name.ends_with('$') {
            return 1;
        }
        if name == "ARGS" || name.starts_with("ARGS:") {
            return 1;
        }
        if name == "ARG" || name.starts_with("ARG:") {
            return 0;
        }
        if let Some(eq) = s.find('=') {
            let def = s[eq + 1..].trim();
            if def.starts_with('"') {
                return 1;
            }
            return 0;
        }
        0
    }

    while i < chars.len() {
        let c = chars[i];
        if in_str {
            if c == '"' {
                in_str = false;
            }
        } else {
            match c {
                '"' => in_str = true,
                '(' | '[' => depth += 1,
                ')' | ']' => {
                    depth -= 1;
                    if depth == 0 {
                        let seg: String = chars[seg_start..i].iter().collect();
                        if !seg.trim().is_empty() {
                            total += 1;
                            if classify(&seg) == 1 {
                                str_cnt += 1;
                            } else {
                                int_cnt += 1;
                            }
                        }
                        return (total, int_cnt, str_cnt);
                    }
                }
                ',' if depth == 1 => {
                    let seg: String = chars[seg_start..i].iter().collect();
                    if !seg.trim().is_empty() {
                        total += 1;
                        if classify(&seg) == 1 {
                            str_cnt += 1;
                        } else {
                            int_cnt += 1;
                        }
                    }
                    seg_start = i + 1;
                }
                _ => {}
            }
        }
        i += 1;
    }
    let seg: String = chars[seg_start.min(chars.len())..].iter().collect();
    if !seg.trim().is_empty() {
        total += 1;
        if classify(&seg) == 1 {
            str_cnt += 1;
        } else {
            int_cnt += 1;
        }
    }
    (total, int_cnt, str_cnt)
}

/// `Symbols.evalSharpInt`（`Symbols.kt:1469-1476`）。本侧不接 DimSizeEvaluator 桥，
/// 仅直读十进制整数；标识符形态返回 None（事件函数本就跳过 LOCALSIZE，JSON 面无影响）。
fn eval_sharp_int(arg: &str) -> Option<i64> {
    let body = cut_analyse_comment(arg).trim().to_string();
    if body.is_empty() {
        return None;
    }
    let v = body.parse::<i64>().ok()?;
    if (1..i64::from(i32::MAX)).contains(&v) {
        Some(v)
    } else {
        None
    }
}

// ===========================================================================
// ERH 收集（Symbols.kt:1193-1334）
// ===========================================================================

/// 一条 ERH 收集结果（宏先到者胜 + CONST 原文 + 链中止位）。
/// `macro_keys`/`dim_keys` 为该文件内键集，当前装载主流程用跨文件合并集，保留字段供诊断/对拍。
#[allow(dead_code)]
struct ErhCollect {
    macros: Vec<(String, String)>,
    macro_keys: HashSet<String>,
    dim_consts: Vec<NDimSpec>,
    dim_keys: HashSet<String>,
    chain_aborted: bool,
}

/// `Symbols.collectErhSymbols`（`Symbols.kt:1193-1334`）。
fn collect_erh_symbols(
    text: &str,
    file: &str,
    prior_macros: &HashSet<String>,
    prior_dim: &HashSet<String>,
    stop_at_first_chain_error: bool,
) -> ErhCollect {
    let mut macros: Vec<(String, String)> = Vec::new();
    let mut macro_keys: HashSet<String> = HashSet::new();
    let mut dim_consts: Vec<NDimSpec> = Vec::new();
    let mut dim_keys: HashSet<String> = HashSet::new();
    let chain_aborted = std::cell::Cell::new(false);

    let fatal = |line_no: i32, message: &str| {
        eprintln!("[r9b-erh-diag] {file}:{line_no} {message}");
        chain_aborted.set(true);
    };

    let always_false = std::cell::Cell::new(false);
    for (line_no, logical) in LogicalSeq::new(text, &always_false) {
        if stop_at_first_chain_error && chain_aborted.get() {
            break;
        }
        if !logical.starts_with('#') {
            fatal(line_no, &format!("ERH 非 # 起头行（原版 level 2 报错并中止 ERH 装载）: {}", logical.chars().take(80).collect::<String>()));
            continue;
        }
        let after = logical[1..].trim();
        let (kw, arg) = match after.split_once(char::is_whitespace) {
            Some((k, r)) => (k.to_uppercase(), r.trim().to_string()),
            None => (after.to_uppercase(), String::new()),
        };
        if kw.is_empty() {
            fatal(line_no, "ERH 的 # 后无指令名（原版告警并中止 ERH 装载）");
            continue;
        }
        match kw.as_str() {
            "DEFINE" => {
                if arg.is_empty() {
                    fatal(line_no, "#DEFINE 缺宏名（原版 CodeEE: 置換元がありません）");
                    continue;
                }
                let mut j = 0usize;
                let chars: Vec<char> = arg.chars().collect();
                while j < chars.len() && !is_ident_term(chars[j]) {
                    j += 1;
                }
                let name: String = chars[..j].iter().collect();
                if name.is_empty() {
                    fatal(line_no, "#DEFINE 缺宏名（原版 CodeEE: 置換元がありません）");
                    continue;
                }
                let key = name.to_uppercase();
                let mut combined = macro_keys.clone();
                combined.extend(prior_macros.iter().cloned());
                let dup = macro_keys.contains(&key) || prior_macros.contains(&key);
                if let Some(reject) = check_user_macro_name(&name, &combined) {
                    fatal(line_no, &if dup { format!("{reject}（先到者胜，本条被弃）") } else { reject });
                    continue;
                }
                if j < chars.len() && chars[j] == '(' {
                    fatal(line_no, &format!("#DEFINE {name}(...) 参数化宏（原版 CodeEE: 関数型マクロは宣言できません）"));
                    continue;
                }
                // j 是字符索引；切 &str 必须换算成字节偏移（宏名可能含 CJK，如「点」）。
                let byte_j = arg.char_indices().nth(j).map(|(b, _)| b).unwrap_or(arg.len());
                let body = cut_comment(arg[byte_j..].trim());
                if !macro_keys.contains(&key) {
                    macro_keys.insert(key.clone());
                    macros.push((key, body));
                }
            }
            "FUNCTION" | "FUNCTIONS" => {
                fatal(line_no, &format!("ERH 里的 #{kw}（原版 NotImplCodeEE → level 2 并中止 ERH 装载）"));
            }
            "FUNCTIONF" => {
                fatal(line_no, "ERH 里的 #FUNCTIONF（fork 的 ERH # 分派不认该关键字 → level 2 并中止 ERH 装载）");
            }
            "DIM" | "DIMS" | "DIMF" => {
                let parsed = parse_dim_spec(&kw, &arg, false);
                let Some(spec) = parsed.spec else {
                    if let Some(msg) = parsed.reject {
                        eprintln!("[r9b-erh-diag] {file}:{line_no} {msg}");
                    }
                    continue;
                };
                let mut combined_macros = macro_keys.clone();
                combined_macros.extend(prior_macros.iter().cloned());
                let mut combined_globals = dim_keys.clone();
                combined_globals.extend(prior_dim.iter().cloned());
                if let Some(reject) = check_user_var_name(&spec.name, &combined_macros, &combined_globals) {
                    eprintln!("[r9b-erh-diag] {file}:{line_no} {reject}");
                    continue;
                }
                let is_const = spec.keywords.iter().any(|k| k == "CONST");
                if is_const && spec.initializer.is_none() {
                    eprintln!("[r9b-erh-diag] {file}:{line_no} {kw} CONST {} 缺初值（原版 CodeEE，变量不注册）", spec.name);
                    continue;
                }
                if is_const {
                    let key = spec.name.to_uppercase();
                    if !dim_keys.contains(&key) {
                        dim_keys.insert(key);
                        dim_consts.push(spec);
                    }
                }
            }
            _ => {
                eprintln!("[r9b-erh-diag] {file}:{line_no} ERH 未知指令 #{kw}（原版 CodeEE: unrecognized # 预处理，level 2 并中止装载）: {}", logical.chars().take(80).collect::<String>());
                chain_aborted.set(true);
            }
        }
    }
    ErhCollect { macros, macro_keys, dim_consts, dim_keys, chain_aborted: chain_aborted.get() }
}

// ===========================================================================
// ERB 标签扫描（Symbols.kt:938-1134）
// ===========================================================================

/// 单条 `@标签`（尚未进表，对应 Kotlin `RawLabel`）。
#[derive(Debug, Clone)]
struct RawLabel {
    name: String,
    line_no: i64,
    is_method: bool,
    is_only: bool,
    is_pri: bool,
    is_later: bool,
    is_single: bool,
    arg_count: i64,
    arg_int_count: i64,
    arg_str_count: i64,
    local_size: i64,
    locals_size: i64,
    float_local_size: i64,
    dim_specs: Vec<NDimSpec>,
}

impl RawLabel {
    fn new(name: String, line_no: i64, args: (i64, i64, i64)) -> Self {
        Self {
            name,
            line_no,
            is_method: false,
            is_only: false,
            is_pri: false,
            is_later: false,
            is_single: false,
            arg_count: args.0,
            arg_int_count: args.1,
            arg_str_count: args.2,
            local_size: 0,
            locals_size: 0,
            float_local_size: 0,
            dim_specs: Vec::new(),
        }
    }
}

/// `Symbols.scanLabels`（`Symbols.kt:938-1134`）。
fn scan_labels(text: &str, macro_keys: &HashSet<String>, file: &str) -> Vec<RawLabel> {
    let mut out: Vec<RawLabel> = Vec::new();
    let mut cur_pos: Option<usize> = None;
    let mut pp = ErbPreprocessor::new(macro_keys, file);
    let disabled_cell = std::cell::Cell::new(false);
    let mut seen_dims: HashSet<String> = HashSet::new();
    let mut last_line_no = 0i32;

    for (line_no, rest) in LogicalSeq::new(text, &disabled_cell) {
        last_line_no = line_no;
        if rest.is_empty() {
            continue;
        }
        let consumed = pp.process(&rest, line_no);
        // 同步禁用态供下一行的独占 `{` 合并判定（等价 Kotlin 惰性闭包读 pp.disabled）。
        disabled_cell.set(pp.disabled);
        if consumed {
            continue;
        }
        if pp.disabled {
            continue;
        }
        if rest.starts_with('#') {
            let Some(pos) = cur_pos else {
                continue;
            };
            let after = rest[1..].trim();
            let (kw, arg) = match after.split_once(char::is_whitespace) {
                Some((k, r)) => (k.to_uppercase(), r.trim().to_string()),
                None => (after.to_uppercase(), String::new()),
            };
            let c = &mut out[pos];
            match kw.as_str() {
                "FUNCTION" | "FUNCTIONS" | "FUNCTIONF" => {
                    let digit_start = c.name.chars().next().map(|ch| ch.is_ascii_digit()).unwrap_or(false);
                    if digit_start || is_event_label_name(&c.name) || is_system_label_name(&c.name) {
                        // 拒绝置位（事件/系统标签或数字开头）。
                    } else {
                        c.is_method = true;
                        c.is_pri = false;
                        c.is_later = false;
                        c.is_single = false;
                        c.is_only = false;
                    }
                }
                "ONLY" => {
                    c.is_only = true;
                    c.is_pri = false;
                    c.is_later = false;
                    c.is_single = false;
                }
                "PRI" => c.is_pri = true,
                "LATER" => c.is_later = true,
                "SINGLE" => c.is_single = true,
                "LOCALSIZE" => {
                    if let Some(v) = eval_sharp_int(&arg) {
                        if !is_event_label_name(&c.name) {
                            c.local_size = v;
                        }
                    }
                }
                "LOCALSSIZE" => {
                    if let Some(v) = eval_sharp_int(&arg) {
                        if !is_event_label_name(&c.name) {
                            c.locals_size = v;
                        }
                    }
                }
                "LOCALFSIZE" => {
                    if let Some(v) = eval_sharp_int(&arg) {
                        if !is_event_label_name(&c.name) {
                            c.float_local_size = v;
                        }
                    }
                }
                "DIM" | "DIMS" => {
                    let parsed = parse_dim_spec(&kw, &arg, true);
                    let Some(spec) = parsed.spec else {
                        continue;
                    };
                    if check_user_private_var_name(&spec.name, macro_keys).is_some() {
                        continue;
                    }
                    let key = spec.name.to_uppercase();
                    if !seen_dims.insert(key) {
                        continue;
                    }
                    c.dim_specs.push(spec);
                }
                _ => {}
            }
            continue;
        }
        if rest.starts_with('@') {
            let chars: Vec<char> = rest.chars().collect();
            let mut j = 1usize;
            while j < chars.len() && !is_ident_term(chars[j]) {
                j += 1;
            }
            let name: String = chars[1..j].iter().collect();
            if name.is_empty() {
                cur_pos = None;
            } else {
                let args = if j < chars.len() && chars[j] == '(' {
                    count_typed_args(&rest, j)
                } else {
                    (0, 0, 0)
                };
                out.push(RawLabel::new(name, line_no as i64, args));
                cur_pos = Some(out.len() - 1);
                seen_dims.clear();
            }
            continue;
        }
        // '$' 行与普通行都会让 '# 指令' 失去作用对象。
        cur_pos = None;
    }
    pp.file_end(last_line_no);
    out
}

// ===========================================================================
// LabelTable 构建（Symbols.kt:573-711 / 784-807）
// ===========================================================================

fn frozen_rels(txt: &str) -> Vec<String> {
    txt.lines().map(str::trim).filter(|l| !l.is_empty()).map(str::to_string).collect()
}

/// 源侧装载主入口：吃语料根 + 显式 ERB/ERH 相对序，产出 Kotlin `--json` 同构摘要。
pub fn load_summary_from_rels(
    corpus: &Path,
    erb_rels: &[String],
    erh_rels: &[String],
) -> Outcome<SymbolSummary> {
    // 1) ERH：宏 + CONST 原文（先到者胜；链级错误中止剩余 ERH）。
    let mut all_macros: Vec<(String, String)> = Vec::new();
    let mut all_macro_keys: HashSet<String> = HashSet::new();
    let mut all_dim_consts: Vec<NDimSpec> = Vec::new();
    let mut all_dim_keys: HashSet<String> = HashSet::new();
    for rel in erh_rels {
        let bytes = std::fs::read(corpus.join(rel))
            .map_err(|e| ErbccError::Io(format!("读 ERH 失败 {rel}: {e}")))?;
        let text = decode_symbols(&bytes);
        let got = collect_erh_symbols(&text, rel, &all_macro_keys, &all_dim_keys, true);
        for (k, v) in got.macros {
            if !all_macro_keys.contains(&k) {
                all_macro_keys.insert(k.clone());
                all_macros.push((k, v));
            }
        }
        for spec in got.dim_consts {
            let k = spec.name.to_uppercase();
            if !all_dim_keys.contains(&k) {
                all_dim_keys.insert(k);
                all_dim_consts.push(spec);
            }
        }
        if got.chain_aborted {
            break;
        }
    }

    // 2) ERB：逐文件扫描 + addFile 分配 fileIndex/defIndex/methodDefs，建 byKey。
    let mut key_order: Vec<String> = Vec::new();
    let mut by_key: HashMap<String, Vec<LabelDef>> = HashMap::new();
    let mut def_index: i64 = 0;
    let mut method_defs: i64 = 0;

    for (file_index, rel) in erb_rels.iter().enumerate() {
        let bytes = std::fs::read(corpus.join(rel))
            .map_err(|e| ErbccError::Io(format!("读 ERB 失败 {rel}: {e}")))?;
        let text = decode_symbols(&bytes);
        let labels = scan_labels(&text, &all_macro_keys, rel);
        for raw in labels {
            def_index += 1;
            if raw.is_method {
                method_defs += 1;
            }
            let key = raw.name.to_uppercase();
            if !by_key.contains_key(&key) {
                key_order.push(key.clone());
            }
            let def = LabelDef {
                file: rel.clone(),
                line: raw.line_no,
                file_index: (file_index + 1) as i64,
                arg_count: raw.arg_count,
                arg_int_count: raw.arg_int_count,
                arg_str_count: raw.arg_str_count,
                local_size: raw.local_size,
                locals_size: raw.locals_size,
                dim_specs: raw
                    .dim_specs
                    .iter()
                    .map(|d| DimSpec {
                        name: d.name.clone(),
                        is_str: d.is_str,
                        dims: d.dims.clone(),
                        keywords: d.keywords.clone(),
                        initializer: d.initializer.clone(),
                    })
                    .collect(),
                method: raw.is_method,
                only: raw.is_only,
                pri: raw.is_pri,
                later: raw.is_later,
                single: raw.is_single,
            };
            by_key.entry(key).or_default().push(def);
        }
    }

    // 3) 统计 + 重名组（byKey 插入序 = 首次出现序；组内 defs = 装载序）。
    let mut duplicates: Vec<DuplicateGroup> = Vec::new();
    let mut non_event_duplicates = 0i64;
    let mut event_duplicates = 0i64;
    for key in &key_order {
        let defs = by_key.get(key).expect("key_order 与 by_key 同步");
        if defs.len() > 1 {
            let is_event = is_event_label_name(key);
            if is_event {
                event_duplicates += 1;
            } else {
                non_event_duplicates += 1;
            }
            duplicates.push(DuplicateGroup { key: key.clone(), is_event, defs: defs.clone() });
        }
    }

    let stats = Stats {
        total_defs: def_index,
        unique_names: by_key.len() as i64,
        duplicate_names: duplicates.len() as i64,
        non_event_duplicates,
        event_duplicates,
        shadowed_defs: def_index - by_key.len() as i64,
        method_defs,
        collator: "JA_JP".to_string(),
    };
    Ok(SymbolSummary { stats, duplicates })
}

/// 用 R9-A 随仓冻结装载序（`data/load-order-erb.txt` / `load-order-erh.txt`）装载。
/// 冻结序与运行期 `load_order::walk_*` 的同序性由 `tests/load_order_parity.rs` 钉死。
pub fn load_summary(corpus: &Path) -> Outcome<SymbolSummary> {
    let erb_rels = frozen_rels(ERB_ORDER_TXT);
    let erh_rels = frozen_rels(ERH_ORDER_TXT);
    load_summary_from_rels(corpus, &erb_rels, &erh_rels)
}

// ===========================================================================
// CLI（`erbcc symbols-native`）
// ===========================================================================

fn usage() -> String {
    "用法: erbcc symbols-native --corpus <ERB根目录> [--json <out.json>]\n\
     源侧符号装载器（R9-B）：不启动 JVM，吃 ERB/ERH 语料 + R9-A 冻结装载序，\n\
     产出 Kotlin `symbols --json` 的同一份符号摘要。\n"
        .to_string()
}

/// `erbcc symbols-native` 入口。
pub fn run(args: &[String]) -> Outcome<i32> {
    let mut corpus: Option<PathBuf> = None;
    let mut json_out: Option<PathBuf> = None;
    let mut i = 0usize;
    while i < args.len() {
        match args[i].as_str() {
            "--corpus" => {
                i += 1;
                corpus = Some(PathBuf::from(args.get(i).ok_or_else(|| ErbccError::Usage("--corpus 缺值".into()))?));
            }
            "--json" => {
                i += 1;
                json_out = Some(PathBuf::from(args.get(i).ok_or_else(|| ErbccError::Usage("--json 缺值".into()))?));
            }
            "--help" | "-h" => {
                println!("{}", usage());
                return Ok(0);
            }
            other => return Err(ErbccError::Usage(format!("未知参数: {other}\n{}", usage()))),
        }
        i += 1;
    }
    let corpus = corpus.ok_or_else(|| ErbccError::Usage(format!("缺少 --corpus\n{}", usage())))?;
    if !corpus.is_dir() {
        return Err(ErbccError::Io(format!("--corpus 不是目录: {}", corpus.display())));
    }

    let summary = load_summary(&corpus)?;
    let json_text = symbols::to_json(&summary);

    match &json_out {
        Some(out) => {
            if let Some(parent) = out.parent() {
                std::fs::create_dir_all(parent)
                    .map_err(|e| ErbccError::Io(format!("建目录失败 {}: {e}", parent.display())))?;
            }
            std::fs::write(out, json_text.as_bytes())
                .map_err(|e| ErbccError::Io(format!("写 JSON 失败 {}: {e}", out.display())))?;
            eprintln!("[symbols-native] 已写 {} 字节 → {}", json_text.len(), out.display());
        }
        None => print!("{json_text}"),
    }
    Ok(0)
}
