//! `--engine-report` —— Kotlin `EngineReport` / `EngineReportCompat` 的 Rust 腿。
//!
//! ## 契约（唯一权威 = Kotlin 侧，本模块只复刻形状）
//!
//! 形状来源 = `tools/erbcc/src/main/kotlin/com/eratw/port/erbcc/EngineProfileView.kt`：
//!
//! - [Report::to_json] 逐字节复刻 `EngineReport.writeJson`（字段序、缩进、逗号位置、空表写
//!   `[]`、结尾一个换行，全部一致；见 `engine_report_json_matches_kotlin_writer_bytes`）；
//! - [build] 复刻 `EngineReportCompat.unsupported` / `::nativeFunctions` 的段装配
//!   （命令 → 函数 → 构造 → 能力面四轴，轴内按名字排序；同位置去重、同名字去重）；
//! - 能力面（命令 / 方言 / 变量保留 / 原生函数四轴）来自 `data/engine-capabilities.tsv`，
//!   那份表是 Kotlin 生成物 `EngineProfileData.kt:CAPABILITIES` 的投影，由
//!   `tests/engine_report.rs::capability_table_matches_kotlin_generated_source` 逐条对拍
//!   ⇒ 生成物动了而表没跟上就红，表被手改也一样红（不养第二真源）。
//!
//! ## 数据来源必须是本腿自己的编译面
//!
//! 报告是 pack 的 D11 体检判据（`devtools/pack_release.py:engine_report_problems`），
//! **假报告比没有更糟**。所以这里的每个数字都来自本次 Rust 编译过程：
//!
//! | 字段 | 数据面 |
//! |---|---|
//! | `files` | `manifest::source_entries`（= Kotlin `listCorpusFiles` 同一口径） |
//! | `compiled` | 本次成功发射的 unit 数（`rustcompile` 的 `emitted`） |
//! | `parseFailures` | 本次 unit 的 `parse_fails` 条数 |
//! | `unknownCommands` | 行首门控命中（[note_gated_command]，收点 = `stmt::StmtParser::parse_code_line` 的判决位） |
//! | `unknownFunctions` | 函数面门控命中（[note_gated_function]，收点 = `expr` 的函数解析位） |
//! | `unsupported` | 上面两张表 + 解析失败 + 能力面四轴 |
//! | `nativeFunctions` | 能力面 `native_functions` 的 HOST 条目 + 函数缺口逐个查内建表定性 |
//!
//! 明确不读：Kotlin 的旧 `engine-report.json`、任何基线文件、任何常量表外的名单。
//!
//! ## 已知不闭合面（写进交付的剩余风险）
//!
//! 1. **构造行（`category=construct`）的正文不可能逐字节等于 Kotlin**：那一列是
//!    `CompileFailure.message` 的原文（如 `语句解析错误(行:553,列:0)…`），Rust 腿的解析
//!    错误文案与 Kotlin 本就不同（两套前端）。**绿编译不受影响**（严格档下
//!    `parseFailures=0`、`failures` 空 ⇒ 这一段两侧都是零行），红编译的报告只在
//!    「缺口计数」上可比，正文各是各腿的真话。
//! 2. `unknownFunctions` 的收点比 Kotlin 早一相：Kotlin 在 `checkBuiltinCalls` 扫
//!    **成品 Program** 的 FuncCall 位（其 KDoc 自陈「某些夹具下恒空」），本模块在函数
//!    解析位收 —— 判据（内建表里有、目标档不声明、不是用户函数）相同，行号口径同为 1 基；
//!    `file` 恒空串的口径照抄。

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::path::Path;
use std::sync::{Mutex, OnceLock};

/// 能力面一条（Kotlin `CapabilityEntry`）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CapEntry {
    pub name: &'static str,
    /// Kotlin `CapabilityStatus` 的枚举名（SUPPORTED / MISSING / TODO / RESERVED / FREE / HOST）。
    pub status: &'static str,
    /// 证据锚原文（`reference/<tree>/<file>:<line>`）。
    pub anchor: &'static str,
}

/// 一个引擎的能力面四轴（Kotlin `EngineCapabilities`）。
#[derive(Debug, Default, Clone)]
pub struct Capabilities {
    pub commands: Vec<CapEntry>,
    pub syntax: Vec<CapEntry>,
    pub variables: Vec<CapEntry>,
    pub natives: Vec<CapEntry>,
}

/// 能力面数据表（生成物的投影；见模块 KDoc 的「不许养第二真源」）。
pub const CAPABILITY_TSV: &str =
    include_str!(concat!(env!("CARGO_MANIFEST_DIR"), "/data/engine-capabilities.tsv"));

/// 能力面里算「缺口」的状态（Kotlin `EngineReportCompat.CAPABILITY_MISSING`：
/// MISSING/TODO ⇒ 缺失类；FREE/RESERVED/SUPPORTED/HOST 不是缺口）。
const CAPABILITY_MISSING: [&str; 2] = ["MISSING", "TODO"];

/// 无源位置的口径（Kotlin `EngineReportCompat.NO_SOURCE_LINE`）：能力面行不指向语料某一行。
pub const NO_SOURCE_LINE: i64 = -1;

/// 报告行类别常量（JSON 原样输出，Kotlin `EngineReportCategory`）。
pub const CATEGORY_COMMAND: &str = "command";
pub const CATEGORY_FUNCTION: &str = "function";
pub const CATEGORY_CONSTRUCT: &str = "construct";
pub const CATEGORY_SYNTAX: &str = "syntax";
pub const CATEGORY_VARIABLE: &str = "variable";
pub const CATEGORY_NATIVE: &str = "native";

/// 原生函数状态常量（Kotlin `EngineReportNativeStatus`）。
pub const STATUS_AVAILABLE: &str = "available";
pub const STATUS_HOST: &str = "host";
pub const STATUS_MISSING: &str = "missing";

/// 原生函数判定依据（Kotlin `EngineReportNativeBasis`）。
pub const BASIS_IMPLEMENTED: &str = "registry-implemented";
pub const BASIS_PLACEHOLDER: &str = "registry-placeholder";
pub const BASIS_UNREGISTERED: &str = "registry-unregistered";
pub const BASIS_CAPABILITY_HOST: &str = "capability-host";

/// 报告里一条 unknown 命中（Kotlin `EngineReportRow`）：名字 + 相对路径 + 1 基行号。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Row {
    pub name: String,
    /// 相对路径（写盘时反斜杠 → 正斜杠）；函数缺口恒空串。
    pub file: String,
    pub line: i64,
}

/// `unsupported` 段的一行（Kotlin `EngineReportUnsupported`）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnsupportedRow {
    pub name: String,
    pub file: String,
    pub line: i64,
    pub category: &'static str,
    pub detail: String,
}

/// `nativeFunctions` 段的一行（Kotlin `EngineReportNativeFunction`）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NativeFunctionRow {
    pub name: String,
    pub file: String,
    pub line: i64,
    pub status: &'static str,
    pub basis: &'static str,
    pub anchor: String,
}

/// 构造类失败的入参（本腿自己的解析失败面；Kotlin 侧对应 `CompileFailure`）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FailureRow {
    pub message: String,
    pub file: String,
    /// 1 基展示行号（Kotlin `displayLine` 的口径）。
    pub line: i64,
    /// 行号来源标注（Kotlin `lineSource`）。
    pub line_source: &'static str,
}

/// 一份完整报告（字段序 = Kotlin `EngineReport` 的构造参数序 = JSON 键序）。
#[derive(Debug, Clone)]
pub struct Report {
    pub profile: String,
    pub engine: String,
    pub version: String,
    pub corpus_root: String,
    pub files: usize,
    pub compiled: usize,
    pub parse_failures: usize,
    pub unknown_commands: Vec<Row>,
    pub unknown_functions: Vec<Row>,
    pub unsupported: Vec<UnsupportedRow>,
    pub native_functions: Vec<NativeFunctionRow>,
}
impl Report {
    /// JSON 正文（字节级复刻 Kotlin `EngineReport.writeJson` 的 StringBuilder 序列）。
    pub fn to_json(&self) -> String {
        let mut s = String::new();
        s.push_str("{\n");
        s.push_str("  \"schema\": 1,\n");
        s.push_str("  \"profile\": ");
        s.push_str(&quote(&self.profile));
        s.push_str(",\n");
        s.push_str("  \"engine\": ");
        s.push_str(&quote(&self.engine));
        s.push_str(",\n");
        s.push_str("  \"version\": ");
        s.push_str(&quote(&self.version));
        s.push_str(",\n");
        s.push_str("  \"corpus\": ");
        s.push_str(&quote(&self.corpus_root));
        s.push_str(",\n");
        // 旧五项（files…unknownFunctions）保持原字段名与原顺序；扩展计数只追加在尾。
        s.push_str(&format!(
            "  \"counts\": {{\"files\": {}, \"compiled\": {}, \"parseFailures\": {}, \
             \"unknownCommands\": {}, \"unknownFunctions\": {}, \"unsupported\": {}, \
             \"nativeFunctions\": {}}},\n",
            self.files,
            self.compiled,
            self.parse_failures,
            self.unknown_commands.len(),
            self.unknown_functions.len(),
            self.unsupported.len(),
            self.native_functions.len(),
        ));
        s.push_str("  \"unknownCommands\": [");
        push_rows(&mut s, &self.unknown_commands);
        s.push_str("],\n");
        s.push_str("  \"unknownFunctions\": [");
        push_rows(&mut s, &self.unknown_functions);
        s.push_str("],\n");
        // 扩展段恒存在、空表写 [] —— 消费者不必区分「缺字段」与「零缺口」。
        s.push_str("  \"unsupported\": [");
        push_unsupported(&mut s, &self.unsupported);
        s.push_str("],\n");
        s.push_str("  \"nativeFunctions\": [");
        push_native_functions(&mut s, &self.native_functions);
        s.push_str("]\n");
        s.push_str("}\n");
        s
    }

    /// 落盘（UTF-8；父目录按 Kotlin `Files.createDirectories` 口径先建）。
    pub fn write_json(&self, path: &Path) -> Result<(), String> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)
                    .map_err(|e| format!("建报告目录 {} 失败: {e}", parent.display()))?;
            }
        }
        let text = self.to_json();
        std::fs::write(path, text.as_bytes())
            .map_err(|e| format!("写引擎缺口报告 {} 失败: {e}", path.display()))
    }
}

/// 旧两段（unknownCommands / unknownFunctions）的行形：`{name, file, line}`。
fn push_rows(s: &mut String, rows: &[Row]) {
    for (i, r) in rows.iter().enumerate() {
        if i > 0 {
            s.push(',');
        }
        s.push_str("\n    {\"name\": ");
        s.push_str(&quote(&r.name));
        s.push_str(", \"file\": ");
        s.push_str(&quote(&slashify(&r.file)));
        s.push_str(", \"line\": ");
        s.push_str(&r.line.to_string());
        s.push('}');
    }
    if !rows.is_empty() {
        s.push_str("\n  ");
    }
}

/// `unsupported` 段：name/file/line 与旧行同形，尾部追加 category + detail。
fn push_unsupported(s: &mut String, rows: &[UnsupportedRow]) {
    for (i, r) in rows.iter().enumerate() {
        if i > 0 {
            s.push(',');
        }
        s.push_str("\n    {\"name\": ");
        s.push_str(&quote(&r.name));
        s.push_str(", \"file\": ");
        s.push_str(&quote(&slashify(&r.file)));
        s.push_str(", \"line\": ");
        s.push_str(&r.line.to_string());
        s.push_str(", \"category\": ");
        s.push_str(&quote(r.category));
        s.push_str(", \"detail\": ");
        s.push_str(&quote(&r.detail));
        s.push('}');
    }
    if !rows.is_empty() {
        s.push_str("\n  ");
    }
}

/// `nativeFunctions` 段：name/file/line 与旧行同形，尾部追加 status + basis + anchor。
fn push_native_functions(s: &mut String, rows: &[NativeFunctionRow]) {
    for (i, r) in rows.iter().enumerate() {
        if i > 0 {
            s.push(',');
        }
        s.push_str("\n    {\"name\": ");
        s.push_str(&quote(&r.name));
        s.push_str(", \"file\": ");
        s.push_str(&quote(&slashify(&r.file)));
        s.push_str(", \"line\": ");
        s.push_str(&r.line.to_string());
        s.push_str(", \"status\": ");
        s.push_str(&quote(r.status));
        s.push_str(", \"basis\": ");
        s.push_str(&quote(r.basis));
        s.push_str(", \"anchor\": ");
        s.push_str(&quote(&r.anchor));
        s.push('}');
    }
    if !rows.is_empty() {
        s.push_str("\n  ");
    }
}

/// Kotlin `EngineReport.writeJson` 的 `quote`（引号/反斜杠/控制字符；控制字符走 \uXXXX）。
fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

/// 路径归一：反斜杠 → 正斜杠（Kotlin 三处 appender 同口径）。
fn slashify(file: &str) -> String {
    file.replace('\\', "/")
}

/// 行定位键（正斜杠归一；同位置去重只认这一份，Kotlin `EngineReportCompat.reportLocation`）。
fn report_location(file: &str, line: i64) -> String {
    format!("{}:{}", slashify(file), line)
}

// ---------------------------------------------------------------------------
// 能力面表
// ---------------------------------------------------------------------------

static CAPABILITIES: OnceLock<BTreeMap<String, Capabilities>> = OnceLock::new();
static EMPTY_CAPS: OnceLock<Capabilities> = OnceLock::new();

/// 按 engine 取能力面（v24 / em_ee / snake）；未登记引擎返回空能力（不抛）。
pub fn capabilities(engine: &str) -> &'static Capabilities {
    let map = CAPABILITIES.get_or_init(|| {
        parse_capabilities(CAPABILITY_TSV).expect("data/engine-capabilities.tsv 解析失败")
    });
    map.get(engine).unwrap_or_else(|| EMPTY_CAPS.get_or_init(Capabilities::default))
}

/// TSV → 引擎 → 四轴。公开给单测：生成物投影漂移要能被闸逐字钉住。
pub fn parse_capabilities(text: &'static str) -> Result<BTreeMap<String, Capabilities>, String> {
    let mut out: BTreeMap<String, Capabilities> = BTreeMap::new();
    let mut format_ok = false;
    for (i, raw) in text.lines().enumerate() {
        let line = raw.trim_end_matches('\r');
        if line.is_empty() {
            continue;
        }
        if let Some(rest) = line.strip_prefix("#format ") {
            if rest.trim() != "erbcc-engine-capabilities 1" {
                return Err(format!("engine-capabilities 第 {} 行格式头不认识: {line}", i + 1));
            }
            format_ok = true;
            continue;
        }
        if line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        if cols.len() != 5 {
            return Err(format!(
                "engine-capabilities 第 {} 行列数 {} ≠ 5: {line}",
                i + 1,
                cols.len()
            ));
        }
        let (engine, axis, name, status, anchor) = (cols[0], cols[1], cols[2], cols[3], cols[4]);
        if name.is_empty() || name != name.to_uppercase() {
            return Err(format!(
                "engine-capabilities 第 {} 行名字段只收大写非空名: {line}",
                i + 1
            ));
        }
        let entry = CapEntry {
            name: leak(name),
            status: leak(status),
            anchor: leak(anchor),
        };
        let caps = out.entry(engine.to_string()).or_default();
        match axis {
            "command" => caps.commands.push(entry),
            "syntax" => caps.syntax.push(entry),
            "variable" => caps.variables.push(entry),
            "native" => caps.natives.push(entry),
            other => {
                return Err(format!("engine-capabilities 第 {} 行 axis 不认识: {other}", i + 1))
            }
        }
    }
    if !format_ok {
        return Err("engine-capabilities 缺格式头 ##format erbcc-engine-capabilities 1".into());
    }
    if out.is_empty() {
        return Err("engine-capabilities 没有任何数据行".into());
    }
    for caps in out.values_mut() {
        // 轴内按名字排序（Kotlin `axis.entries.sortedBy { it.key }` 的口径）。
        caps.commands.sort_by(|a, b| a.name.cmp(b.name));
        caps.syntax.sort_by(|a, b| a.name.cmp(b.name));
        caps.variables.sort_by(|a, b| a.name.cmp(b.name));
        caps.natives.sort_by(|a, b| a.name.cmp(b.name));
    }
    Ok(out)
}

/// TSV 文本是 include_str! 的 static 字节，转 &'static str 只需一次泄漏（进程内只解析一次）。
fn leak(s: &str) -> &'static str {
    Box::leak(s.to_string().into_boxed_str())
}
// ---------------------------------------------------------------------------
// 缺口收集点（进程级只读配置的伴生层，形态同 engine_profile::install）
// ---------------------------------------------------------------------------

static ARMED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);
static COMMANDS: OnceLock<Mutex<Vec<Row>>> = OnceLock::new();
static FUNCTIONS: OnceLock<Mutex<Vec<Row>>> = OnceLock::new();

thread_local! {
    /// 当前正在解析的相对路径（`family::parse_one_file` 进出各设一次）。
    ///
    /// 为什么走线程局部而不是给 StmtParser 加字段：同一个 parser 被**全部文件**共用
    /// （`family::collect_impl` 只构造一次），行首门控的判决位又埋在 `parse_code_line`
    /// 深处；线程局部是唯一不动签名又能带上文件维度的口子，且每个 worker 线程同一时刻
    /// 只解析一个文件 ⇒ 不会串味。
    static CURRENT_FILE: std::cell::RefCell<Option<String>> = const { std::cell::RefCell::new(None) };
}

/// 开启收集（只在本轮编译带 --engine-profile **且**要写报告时调一次）。
pub fn arm() {
    COMMANDS.get_or_init(|| Mutex::new(Vec::new()));
    FUNCTIONS.get_or_init(|| Mutex::new(Vec::new()));
    ARMED.store(true, std::sync::atomic::Ordering::Release);
}

/// 是否已开启（热路径只读一次原子变量，关闭态零开销）。
#[inline]
pub fn armed() -> bool {
    ARMED.load(std::sync::atomic::Ordering::Acquire)
}

/// 设置当前文件的 RAII 守卫（Drop 时恢复上一层）。
pub struct FileScope(Option<String>);

impl Drop for FileScope {
    fn drop(&mut self) {
        let prev = self.0.take();
        let _ = CURRENT_FILE.try_with(|c| *c.borrow_mut() = prev);
    }
}

/// 进入一个文件的解析上下文（`family::parse_one_file` 入口）。
pub fn enter_file(rel: &str) -> FileScope {
    let prev = CURRENT_FILE.try_with(|c| c.borrow_mut().replace(rel.to_string()));
    FileScope(prev.ok().flatten())
}

/// 记一条行首门控命中（Kotlin `unknownCommands.add(EngineReportRow(head, rel, line.lineNo + 1))`）。
///
/// `line0` 是 0 基逻辑行号，落表按 Kotlin 口径 +1。
pub fn note_gated_command(name: &str, line0: i32) {
    if !armed() {
        return;
    }
    let file = CURRENT_FILE
        .try_with(|c| c.borrow().clone())
        .ok()
        .flatten()
        .unwrap_or_default();
    let row = Row {
        name: name.to_string(),
        file,
        line: line0 as i64 + 1,
    };
    if let Some(sink) = COMMANDS.get() {
        if let Ok(mut v) = sink.lock() {
            v.push(row);
        }
    }
}

/// 记一条函数面门控命中（Kotlin `unknownFunctions.add(EngineReportRow(key, "", line + 1))`）。
///
/// `file` 恒空串：函数池统一编译，FuncCall 节点没有源文件维度（Kotlin 同口径）。
pub fn note_gated_function(name: &str, line0: i32) {
    if !armed() {
        return;
    }
    let row = Row {
        name: name.to_string(),
        file: String::new(),
        line: line0 as i64 + 1,
    };
    if let Some(sink) = FUNCTIONS.get() {
        if let Ok(mut v) = sink.lock() {
            v.push(row);
        }
    }
}

/// 取走已收集的命令缺口行，并按 `(文件装载序, 行号, 名字)` 排序。
///
/// 排序理由：Rust 的语料解析是并行的（`collect_jobs`），收集序不确定；Kotlin 的收集序
/// = 文件装载序 × 行号升序。`file_rank` = 本次语料文件表的下标（与
/// `manifest::source_entries` 同一份按装载序的文件清单），查不到的文件排尾。
pub fn take_commands(file_rank: &HashMap<String, usize>) -> Vec<Row> {
    let mut rows = COMMANDS
        .get()
        .and_then(|s| s.lock().ok().map(|mut v| std::mem::take(&mut *v)))
        .unwrap_or_default();
    rows.sort_by(|a, b| {
        let ra = file_rank.get(&a.file).copied().unwrap_or(usize::MAX);
        let rb = file_rank.get(&b.file).copied().unwrap_or(usize::MAX);
        ra.cmp(&rb)
            .then(a.line.cmp(&b.line))
            .then(a.name.cmp(&b.name))
    });
    rows
}

/// 丢掉「语料自己定义过」的名字（复刻 Kotlin `CorpusCompile.kt:1268-1270` 的 `userDefKeys`
/// 过滤：`if (key !in userDefKeys) unknownFunctions.add(...)`）。
///
/// 为什么必须过滤：`funcodes` 是全档位的内建总表，目标档没声明的名字在**函数解析位**
/// 看起来就是「被裁的内建」，可语料若自己写了 `@ROUND(...)`（eratohoreverse
/// `FUNCTION/PROCESS/COMMON_PROCESS_CALC.ERB:914` 就是），调用的其实是用户函数 ——
/// 不过滤就报 4 行假缺口（`假报告比没有更糟`，见模块 KDoc）。
/// `user_defs` 的元素必须已是**大写**口径（Kotlin 侧同用 `uppercase(Locale.ROOT)`）。
pub fn drop_user_defined(rows: Vec<Row>, user_defs: &BTreeSet<String>) -> Vec<Row> {
    rows.into_iter().filter(|r| !user_defs.contains(&r.name)).collect()
}

/// 取走已收集的函数缺口行，并按 `(行号, 名字)` 排序（file 恒空，唯一可排的维度）。
pub fn take_functions() -> Vec<Row> {
    let mut rows = FUNCTIONS
        .get()
        .and_then(|s| s.lock().ok().map(|mut v| std::mem::take(&mut *v)))
        .unwrap_or_default();
    rows.sort_by(|a, b| a.line.cmp(&b.line).then(a.name.cmp(&b.name)));
    rows
}

// ---------------------------------------------------------------------------
// 段装配（Kotlin EngineReportCompat）
// ---------------------------------------------------------------------------

/// 报告装配的入参（全部来自本腿本次编译的读数）。
pub struct Inputs<'a> {
    pub profile_id: &'a str,
    pub engine: &'a str,
    pub version: &'a str,
    pub corpus_root: &'a str,
    pub files: usize,
    pub compiled: usize,
    pub parse_failures: usize,
    pub unknown_commands: Vec<Row>,
    pub unknown_functions: Vec<Row>,
    pub failures: Vec<FailureRow>,
}

/// 装配一份报告（能力面按 engine 单点取；内建表只在真要定性函数缺口时才读）。
pub fn build(input: Inputs<'_>) -> Result<Report, String> {
    let caps = capabilities(input.engine);
    let unsupported = unsupported_rows(
        &input.unknown_commands,
        &input.unknown_functions,
        &input.failures,
        caps,
    );
    let native_functions = native_function_rows(&input.unknown_functions, caps)?;
    Ok(Report {
        profile: input.profile_id.to_string(),
        engine: input.engine.to_string(),
        version: input.version.to_string(),
        corpus_root: input.corpus_root.to_string(),
        files: input.files,
        compiled: input.compiled,
        parse_failures: input.parse_failures,
        unknown_commands: input.unknown_commands,
        unknown_functions: input.unknown_functions,
        unsupported,
        native_functions,
    })
}

/// 把既有数据面拍平成 `unsupported` 段（Kotlin `EngineReportCompat.unsupported`）。
///
/// 段序 = 命令（语料）→ 函数（语料）→ 构造（语料）→ 能力面四轴（commands → syntax_extensions
/// → variable_reservations → native_functions，轴内按名字排序），保证报告确定性。
/// 同一 `文件:行` 已有命令缺口行时不再重复出构造行（行首命令被拒会派生一条解析失败）；
/// 同名命令/函数缺口已由语料侧报过时，能力面只作背景事实、不重复出条目。
pub fn unsupported_rows(
    unknown_commands: &[Row],
    unknown_functions: &[Row],
    failures: &[FailureRow],
    caps: &Capabilities,
) -> Vec<UnsupportedRow> {
    let mut rows: Vec<UnsupportedRow> = Vec::with_capacity(
        unknown_commands.len() + unknown_functions.len() + failures.len() + caps.commands.len(),
    );
    let mut command_locations: BTreeSet<String> = BTreeSet::new();
    for row in unknown_commands {
        rows.push(UnsupportedRow {
            name: row.name.clone(),
            file: row.file.clone(),
            line: row.line,
            category: CATEGORY_COMMAND,
            detail: String::new(),
        });
        if !row.file.is_empty() {
            command_locations.insert(report_location(&row.file, row.line));
        }
    }
    let covered_commands: BTreeSet<String> = rows
        .iter()
        .filter(|r| r.category == CATEGORY_COMMAND)
        .map(|r| r.name.to_uppercase())
        .collect();
    for row in unknown_functions {
        rows.push(UnsupportedRow {
            name: row.name.clone(),
            file: row.file.clone(),
            line: row.line,
            category: CATEGORY_FUNCTION,
            detail: String::new(),
        });
    }
    for failure in failures {
        if command_locations.contains(&report_location(&failure.file, failure.line)) {
            continue;
        }
        rows.push(UnsupportedRow {
            name: failure.message.clone(),
            file: failure.file.clone(),
            line: failure.line,
            category: CATEGORY_CONSTRUCT,
            detail: failure.line_source.to_string(),
        });
    }
    let covered_functions: BTreeSet<String> = rows
        .iter()
        .filter(|r| r.category == CATEGORY_FUNCTION)
        .map(|r| r.name.to_uppercase())
        .collect();
    append_capability_rows(&mut rows, &caps.commands, CATEGORY_COMMAND, &covered_commands);
    append_capability_rows(&mut rows, &caps.syntax, CATEGORY_SYNTAX, &BTreeSet::new());
    append_capability_rows(&mut rows, &caps.variables, CATEGORY_VARIABLE, &BTreeSet::new());
    append_capability_rows(&mut rows, &caps.natives, CATEGORY_NATIVE, &covered_functions);
    rows
}

fn append_capability_rows(
    rows: &mut Vec<UnsupportedRow>,
    axis: &[CapEntry],
    category: &'static str,
    covered: &BTreeSet<String>,
) {
    for entry in axis {
        let key = entry.name.to_uppercase();
        if CAPABILITY_MISSING.contains(&entry.status) && !covered.contains(&key) {
            rows.push(UnsupportedRow {
                name: key,
                file: String::new(),
                line: NO_SOURCE_LINE,
                category,
                detail: entry.anchor.to_string(),
            });
        }
    }
}

/// 把函数缺口定性成 `nativeFunctions` 段（Kotlin `EngineReportCompat.nativeFunctions`）。
///
/// 两路来源，能力面优先（它带锚）：能力面 `native_functions` 的 HOST 条目先出（anchor
/// 原文透传），其余函数缺口逐名查内建表（单源 = `tests/data/builtins.tsv`，即 Kotlin
/// `Builtins.registry` 的导出，`placeholder` 列 = `isPlaceholder`）。
/// 判定顺序不能换：先判命中再判占位（占位也是命中），否则「宿主能力待接」会与
/// 「移植根本不认识」混成一档。
pub fn native_function_rows(
    unknown_functions: &[Row],
    caps: &Capabilities,
) -> Result<Vec<NativeFunctionRow>, String> {
    let mut rows: Vec<NativeFunctionRow> =
        Vec::with_capacity(unknown_functions.len() + caps.natives.len());
    let mut covered: BTreeSet<String> = BTreeSet::new();
    for entry in &caps.natives {
        if entry.status != "HOST" {
            continue;
        }
        let key = entry.name.to_uppercase();
        rows.push(NativeFunctionRow {
            name: key.clone(),
            file: String::new(),
            line: NO_SOURCE_LINE,
            status: STATUS_HOST,
            basis: BASIS_CAPABILITY_HOST,
            anchor: entry.anchor.to_string(),
        });
        covered.insert(key);
    }
    if unknown_functions.is_empty() {
        return Ok(rows);
    }
    let table = builtin_table()?;
    for row in unknown_functions {
        let name = row.name.to_uppercase();
        if covered.contains(&name) {
            continue;
        }
        let (status, basis) = match table.get(&name) {
            None => (STATUS_MISSING, BASIS_UNREGISTERED),
            Some(m) if m.placeholder => (STATUS_HOST, BASIS_PLACEHOLDER),
            Some(_) => (STATUS_AVAILABLE, BASIS_IMPLEMENTED),
        };
        rows.push(NativeFunctionRow {
            name,
            file: row.file.clone(),
            line: row.line,
            status,
            basis,
            anchor: String::new(),
        });
    }
    Ok(rows)
}

static BUILTINS: OnceLock<Result<crate::tables::BuiltinTable, String>> = OnceLock::new();

/// 内建函数表（单源 = Kotlin `Builtins.registry` 的 `dump-builtins` 导出）。
///
/// 路径口径与 `rustcompile` 读 `funcodes.tsv` / `opcodes.tsv` 完全一致
/// （`CARGO_MANIFEST_DIR/tests/data`）；读不到就报错，**不猜**定性。
fn builtin_table() -> Result<&'static crate::tables::BuiltinTable, String> {
    let cell = BUILTINS.get_or_init(|| {
        let path =
            std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/data/builtins.tsv");
        let text = std::fs::read_to_string(&path).map_err(|e| {
            format!(
                "读内建函数表 {} 失败: {e}（nativeFunctions 定性无源）",
                path.display()
            )
        })?;
        crate::tables::BuiltinTable::from_tsv(&text)
    });
    match cell {
        Ok(t) => Ok(t),
        Err(e) => Err(e.clone()),
    }
}
