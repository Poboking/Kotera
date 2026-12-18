//! FORM 串表达式位的带参用户方法调用（%USERFUNC(實參)%，P2-4e-3）。
//!
//! 缺口样本（gap-samples-start.tsv，PRINTFORML 共 13,540 条）里最大的一类：
//!
//!   PRINTFORML %NAME_FROM_PLACE(TFLAG:宴会場)%因为宴会变得一片狼藉……
//!   PRINTFORML %CALLNAME:(FLAG:地主)%的%STR_NOUMIN(FLAG:地主, "田的种类")%里的
//!
//! 解析侧的形状（reduce_identifier → Expr::FuncCall → FormPart::Embedded）与发射侧的降级
//! （family::lower_expr 的 FuncCall 分支：stageArgs + _CALL + STR_RET_BIT）都已就位，
//! 缺的只有解析期的用户函数返回类型：
//!
//! - %expr% 的类型闸要求操作数返回类型 = STRING（spec StrForm.cs:147-148 的 IsNotStringPer；
//!   Kotlin FormStringTerm.kt:239-243），{expr} 要求 INT/FLOAT（StrForm.cs:140-146 /
//!   FormStringTerm.kt:235）；
//! - 宽松档 LooseTables 只有内建 funcodes，resolve_function 对未知名字一律折 INT
//!   （expr.rs:644-646），于是 %NAME_FROM_PLACE(...)% 被判非字符串型、整条 PRINTFORML
//!   丢弃 → 空体。
//!
//! 权威语义：编译期本来就【知道】用户方法的返回类型 —— 它来自函数头声明
//! （#FUNCTION / #FUNCTIONS / #FUNCTIONF，ErbLoader.cs:415-424 的 logicalLine2 挂接），
//! Kotlin 全量/补丁编译也是两遍：先预扫函数头，再带着签名表解析语句
//! （PatchCompiler.kt:280-364 的 FuncHead/PatchSourceResolver、:690-723 的两遍结构；
//! 非补丁路径 = ParseSupport.kt:136-187 的 SymbolTable.resolveFunction，同样是
//! funcs[name] ?: BuiltinSymbols.function(name)）。
//!
//! 本模块就是那张【函数头签名表】：#FUNCTION* 声明 → 返回类型（键大写，与 Config.cs:33 的
//! StrComper 同口径），交给 [CallResolver] 叠在 LooseTables 之上，由 FORM 串展开点
//! （args::form_str）取用。表的作用域用 thread-local + RAII 守卫（[install] / [SigsGuard]）：
//! 语料解析按语料为作用域，守卫一掉就恢复旧行为，同一进程内先后解析多个语料的测试互不污染。
//! 表体一律持 [`std::sync::Arc`]（PERF-08：`Rc` 不可跨线程——parse+lower 按文件并行后，
//! 每个 worker 线程要用 [`install_shared`] 安装**同源**表；单线程行为与 `Rc` 版一致）。
//!
//! 只登记 #FUNCTION* 声明过的名字（= Kotlin SymbolTable.funcs），普通 @标签（无 #FUNCTION）
//! 不登记：Kotlin 侧它们同样不在 funcs 里，表达式位仍按内建/未知回落（ParseSupport.kt:165-181）。
use std::cell::RefCell;
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::Arc;

use crate::expr::{Expr, LooseTables, OperandType, Resolver, VarInfo};

/// 用户函数的返回类型表（#FUNCTION* 声明；键一律大写）。
///
/// 三态与 FuncHead（PatchCompiler.kt:280-319）一致：
/// #FUNCTION → INT、#FUNCTIONS → STR、#FUNCTIONF → FLOAT。
#[derive(Clone, Debug, Default)]
pub struct FuncSigs {
    map: BTreeMap<String, OperandType>,
}

impl FuncSigs {
    /// 登记一条函数头声明（同名重复以最后一次为准；语料内重复声明本身是装载期错误）。
    pub fn declare(&mut self, label: &str, ty: OperandType) {
        self.map
            .insert(crate::java_unicode_upper::uppercase_str(label), ty);
    }

    /// 查返回类型（大小写不敏感）。
    pub fn get(&self, name: &str) -> Option<OperandType> {
        self.map
            .get(&crate::java_unicode_upper::uppercase_str(name))
            .copied()
    }

    /// 该名字是否声明过返回类型。
    pub fn contains(&self, name: &str) -> bool {
        self.map
            .contains_key(&crate::java_unicode_upper::uppercase_str(name))
    }

    /// 已登记条数（测试与读数用）。
    pub fn len(&self) -> usize {
        self.map.len()
    }

    /// 空表（未装载任何语料时的回落形态）。
    pub fn is_empty(&self) -> bool {
        self.map.is_empty()
    }
}

/// #FUNCTION* 关键字 → 返回类型；其余 # 指令返回 None。
fn sharp_return_type(kw: &str) -> Option<OperandType> {
    match kw {
        "FUNCTION" => Some(OperandType::Int),
        "FUNCTIONS" => Some(OperandType::Str),
        "FUNCTIONF" => Some(OperandType::Float),
        _ => None,
    }
}

/// 扫一个文件的字节，把函数头声明并进 sigs。
///
/// 逐行口径照抄 family::parse_units 的用户方法预扫（family.rs:604-645，其本身对齐
/// CorpusScan.kt:157-186）：@标签 开块，#FUNCTION* 挂到当前标签上；@"..."（FORM 串）不是
/// 标签，标签后没有 #FUNCTION* 的名字不进表。
pub fn scan_into(bytes: &[u8], sigs: &mut FuncSigs) {
    for (label, ty) in scan_labels(bytes) {
        sigs.declare(&label, ty);
    }
}

/// 扫一个文件的字节，按出现顺序给出 `(标签, 返回类型)`。
///
/// 口径 = Kotlin 装载期 `CorpusScan.kt:157-186`：`@标签` 开块，块内**首个**
/// `#FUNCTION`/`#FUNCTIONS`/`#FUNCTIONF` 决定该标签的返回类型，同块内重复声明「先到者胜」
/// （C# `LogicalLineParser.cs:151-180`）。`@"..."`（FORM 串）不是函数标签；标签名须 ≥2 字符
/// 且不以半角数字起头。
///
/// 首行的 BOM 经 [`strip_bom`] 先剥掉：语料实测 648 个 `.erb` 是「BOM + 第 1 行 @标签」，
/// 其中 256 个紧随 `#FUNCTION*` —— 不剥就等于这 256 个函数没有返回类型声明。
pub fn scan_labels(bytes: &[u8]) -> Vec<(String, OperandType)> {
    let mut out: Vec<(String, OperandType)> = Vec::new();
    let mut cur_label: Option<String> = None;
    // 本 @ 块是否已接受过一条 #FUNCTION*：与 Kotlin `pendingDeclared` / C# `label.IsMethod`
    // 同口径，同块内重复声明先到者胜（第二条警告后 return false，不覆盖首条）。
    let mut declared = false;
    // 首行 BOM 必须先剥：String::from_utf8_lossy 会保留 U+FEFF，而 trim / is_whitespace
    // 都不认它（Cf 格式符，非 White_Space），EF BB BF 40 … 的 @标签会静默失配。
    let text = String::from_utf8_lossy(bytes);
    for line in strip_bom(&text).lines() {
        let t = line.trim();
        if let Some(rest) = t.strip_prefix('@') {
            let first = rest.chars().next();
            if matches!(first, Some(c) if c.is_alphabetic() || c == '_') {
                let name: String = rest
                    .chars()
                    .take_while(|c| c.is_alphanumeric() || *c == '_')
                    .collect();
                cur_label = if name.len() >= 2 && !name.chars().next().unwrap().is_ascii_digit() {
                    Some(name)
                } else {
                    None
                };
                declared = false;
            } else if first != Some('"') {
                // `@` 行恒开新块：C# `LogicalLineParser.cs:322-329` 先吃掉 '@' 再取一个**新的**
                // IdentifierWord 作标签名、:351 `new FunctionLabelLine`，属性行只归属这个新块。
                // 拿不出标签名时也必须清掉上一个标签，否则后面的 `#FUNCTION*` 会回挂到前一个函数。
                // `@"…"` 是 FORM 串行不是标签行（`CorpusScan.kt:157`），保持原判。
                cur_label = None;
                declared = false;
            }
        } else if let Some(body) = t.strip_prefix('#') {
            let kw: String = body
                .trim()
                .chars()
                .take_while(|c| !c.is_whitespace())
                .collect::<String>()
                .to_uppercase();
            if !declared {
                if let (Some(label), Some(ty)) = (cur_label.as_deref(), sharp_return_type(&kw)) {
                    out.push((label.to_string(), ty));
                    declared = true;
                }
            }
        }
    }
    out
}

/// 剥掉文本开头的一个 UTF-8 BOM（U+FEFF）。
///
/// 原版装载期**看不到** BOM：`Preload.cs:50-51` 用
/// `StreamReader(..., detectEncodingFromByteOrderMarks: true)` 读源文件，注释明写它「完美剥离
/// 各种 BOM（包括 UTF-8 和 UTF-16）」；Kotlin 侧同一语义落在 `LogicalLineReader.kt:169`
/// （本仓 `src/logical.rs:282-288` 只对**首物理行**剥一个）。
///
/// Rust 的 `str::trim` / `char::is_whitespace` **不认** U+FEFF（它是 Cf 格式符，不在 Unicode
/// White_Space 里），所以带 BOM 的文件首行 trim 之后仍是 U+FEFF + `@标签`：
/// `strip_prefix('@')` 失配 ⇒ 该标签的 `#FUNCTION*` 永远不入签名表 ⇒ 调用点返回类型折成 INT，
/// `%USERFUNC(...)%` 判「非字符串型」⇒ 整条语句丢弃（RUSTFULL-12 B 类缺口根因）。
pub fn strip_bom(s: &str) -> &str {
    s.strip_prefix('\u{feff}').unwrap_or(s)
}

/// 扫一份【路径 → 字节】（family::parse_units 的预扫缓存）建表。
///
/// 只看已缓存的 .erb（= 本编译器实际解析的函数全集）：.erh 里的函数定义不参与语句构建，
/// 登记进来会让解析期接受、发射期却查不到 Calls::kind，反而制造新的不一致。
pub fn scan_corpus(file_bytes: &HashMap<PathBuf, Vec<u8>>) -> FuncSigs {
    let mut paths: Vec<&PathBuf> = file_bytes.keys().collect();
    paths.sort();
    let mut sigs = FuncSigs::default();
    for p in paths {
        if let Some(bytes) = file_bytes.get(p) {
            scan_into(bytes, &mut sigs);
        }
    }
    sigs
}

thread_local! {
    /// 当前线程正在解析的语料签名表（parse_units 安装，解析结束即卸）。
    static SIGS: RefCell<Option<Arc<FuncSigs>>> = const { RefCell::new(None) };
}

/// 签名表的作用域守卫：掉出作用域即恢复安装前的状态。
#[must_use = "守卫掉出作用域就等于立刻卸载签名表"]
pub struct SigsGuard {
    prev: Option<Arc<FuncSigs>>,
}

impl Drop for SigsGuard {
    fn drop(&mut self) {
        SIGS.with(|c| *c.borrow_mut() = self.prev.take());
    }
}

/// 安装签名表（直到守卫被丢弃）。
pub fn install(sigs: FuncSigs) -> SigsGuard {
    let prev = SIGS.with(|c| c.borrow_mut().replace(Arc::new(sigs)));
    SigsGuard { prev }
}

/// 安装**已构建**的共享签名表（PERF-08 worker 起手用：主线程 [`install_from_corpus`] 后
/// 把同一份 `Arc<FuncSigs>` 递给每个 worker，各自在本线程装一次 —— 表内容同源，
/// 与单线程逐字节一致；`SigsGuard` 本身 `Send`，可活过整个 worker 生命周期）。
pub fn install_shared(sigs: Arc<FuncSigs>) -> SigsGuard {
    let prev = SIGS.with(|c| c.borrow_mut().replace(sigs));
    SigsGuard { prev }
}

/// PERF-13（2026-12-09）：`#FUNCTION*` 签名表的**单文件条目**（`rel + sha` 内容寻址）。
///
/// 这一遍要把 4,300 份 `.erb` 的整段字节做 `from_utf8_lossy` + 逐行扫（SJIS 文件每次
/// 都要整份转码），实测占 `collect` 的 `setup` 相位 0.4 s。产物只取决于文件字节 ⇒ 按文件
/// 缓存一份 `(标签, 返回类型)` 列表，命中时按原顺序 `declare` 回去，覆盖语义（同名后者胜）
/// 与全量重扫逐字一致。
///
/// 维护约定：`scan_labels` 的判据（`@标签` / `#FUNCTION*` / 名字字符集）一旦改语义，
/// 必须把 `format` 字面量从 `form-sigs-v1` 升版 —— 否则旧缓存会被静默复用。
#[derive(serde::Serialize, serde::Deserialize)]
struct SigsFileEntry {
    rel: String,
    sha: String,
    labels: Vec<(String, crate::expr::OperandType)>,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct SigsBlob {
    format: String,
    entries: Vec<SigsFileEntry>,
}

fn sigs_cache_path(dir: &std::path::Path) -> PathBuf {
    dir.join("form-sigs.bin")
}

fn load_sigs_cache(dir: &std::path::Path) -> HashMap<String, (String, Vec<(String, crate::expr::OperandType)>)> {
    let Ok(bytes) = std::fs::read(sigs_cache_path(dir)) else {
        return HashMap::new();
    };
    let Ok(blob) = bincode::deserialize::<SigsBlob>(&bytes) else {
        return HashMap::new();
    };
    if blob.format != "form-sigs-v1" {
        return HashMap::new();
    }
    blob.entries
        .into_iter()
        .map(|e| (e.rel, (e.sha, e.labels)))
        .collect()
}

/// 按**路径表**扫签名表（PERF-12/13 第 2 轮）。
///
/// 旧版吃 `file_bytes: &HashMap<PathBuf, Vec<u8>>`，逼着 `collect` 把整棵语料（193 MB）
/// 常驻内存只为供这一次扫描。现在字节统一走进程级 `corpus_cache`（未命中自动回退读盘），
/// 本函数只吃路径。排序口径与原 `keys().collect(); sort()` 一致（先按 PathBuf 码元序），
/// 故 `FuncSigs` 的覆盖结果与旧版逐字节相同。
///
/// PERF-13：按 `rel + sha` 缓存每文件的扫描结果（见 [`SigsFileEntry`]），`root` 用于从
/// 绝对路径反推相对名。
///
/// fail-closed：任一文件读失败累计进 `Err`（路径 + 错误），>0 整轮返回失败点名文件，
/// 不许把「读不到」当「没函数声明」静默跳过（漏文件会让用户方法返回型整表漏收）。
pub fn scan_paths(root: &std::path::Path, files: &[PathBuf]) -> Result<FuncSigs, Vec<(PathBuf, String)>> {
    let mut paths: Vec<&PathBuf> = files.iter().collect();
    paths.sort();
    let mut sigs = FuncSigs::default();
    let mut errs: Vec<(PathBuf, String)> = Vec::new();
    let cache_on = std::env::var("ERBCC_SIGS_CACHE").map_or(true, |v| v != "0");
    if !cache_on || !crate::corpus_cache::root_matches(root) {
        for p in paths {
            let bytes = match crate::corpus_cache::read_cow(p) {
                Ok(b) => b,
                Err(e) => {
                    errs.push((p.clone(), e.to_string()));
                    continue;
                }
            };
            scan_into(&bytes, &mut sigs);
        }
        if !errs.is_empty() {
            return Err(errs);
        }
        return Ok(sigs);
    }
    let cache_dir = crate::corpus_cache::cache_dir(root);
    let cache = load_sigs_cache(&cache_dir);
    let shas: HashMap<&str, &str> = crate::corpus_cache::entries()
        .iter()
        .map(|e| (e.rel.as_str(), e.sha256.as_str()))
        .collect();
    let mut store: Vec<SigsFileEntry> = Vec::with_capacity(paths.len());
    let mut misses = 0usize;
    for p in paths {
        let rel = rel_of(root, p);
        let sha = shas.get(rel.as_str()).map(|s| s.to_string()).unwrap_or_default();
        if !sha.is_empty() {
            if let Some((s, labels)) = cache.get(&rel) {
                if *s == sha {
                    for (label, ty) in labels {
                        sigs.declare(label, *ty);
                    }
                    store.push(SigsFileEntry { rel, sha, labels: labels.clone() });
                    continue;
                }
            }
        }
        misses += 1;
        let labels = match crate::corpus_cache::read_cow(p) {
            Ok(bytes) => {
                let labels = scan_labels(&bytes);
                for (label, ty) in &labels {
                    sigs.declare(label, *ty);
                }
                labels
            }
            Err(e) => {
                errs.push((p.clone(), e.to_string()));
                continue;
            }
        };
        if !sha.is_empty() {
            store.push(SigsFileEntry { rel, sha, labels });
        }
    }
    if !errs.is_empty() {
        return Err(errs);
    }
    if misses > 0 {
        let blob = SigsBlob {
            format: "form-sigs-v1".to_string(),
            entries: store,
        };
        if let Ok(bytes) = bincode::serialize(&blob) {
            if let Some(dir) = sigs_cache_path(&cache_dir).parent() {
                let _ = std::fs::create_dir_all(dir);
            }
            let path = sigs_cache_path(&cache_dir);
            let tmp = path.with_extension("bin.tmp");
            if std::fs::write(&tmp, &bytes).is_ok() {
                let _ = std::fs::remove_file(&path);
                let _ = std::fs::rename(&tmp, &path);
            }
        }
    }
    Ok(sigs)
}

fn rel_of(root: &std::path::Path, p: &std::path::Path) -> String {
    p.strip_prefix(root)
        .unwrap_or(p)
        .to_string_lossy()
        .replace('\\', "/")
}

/// 扫语料字节缓存并安装（parse_units 的单行接线入口）。
pub fn install_from_corpus(file_bytes: &HashMap<PathBuf, Vec<u8>>) -> SigsGuard {
    install(scan_corpus(file_bytes))
}

/// 叠加了用户函数签名表的解析器（PatchSourceResolver，PatchCompiler.kt:322-364）。
///
/// 只有 resolve_function 一族的行为被签名表改写，其余全部委托给 [LooseTables]：
///
/// - resolve_function：签名表优先（= SymbolTable.resolveFunction 的 funcs[name] ?: 顺序，
///   ParseSupport.kt:165-166），查不到再回落宽松档（未知仍折 INT）；
/// - can_return_float：声明过就是 false（ParseSupport.kt:173-174：
///   !funcs.containsKey(name) && BuiltinSymbols.canReturnFloat(name)）；
/// - can_be_referenced_bare：声明过就是 true（ParseSupport.kt:180-181 的
///   funcs.containsKey(name) || !isBuiltinMethod(name)）。
pub struct CallResolver<'a> {
    inner: &'a LooseTables,
    sigs: Arc<FuncSigs>,
}

/// 取当前线程的解析器（未安装签名表时退化成纯 LooseTables，行为与接入前一致）。
pub fn resolver(loose: &LooseTables) -> CallResolver<'_> {
    let sigs = SIGS.with(|c| c.borrow().clone()).unwrap_or_default();
    CallResolver { inner: loose, sigs }
}

impl Resolver for CallResolver<'_> {
    fn resolve_variable(&self, name: &str, sub_key: Option<&str>) -> Option<VarInfo> {
        self.inner.resolve_variable(name, sub_key)
    }

    fn resolve_function(&self, name: &str) -> Option<OperandType> {
        self.sigs.get(name).or_else(|| self.inner.resolve_function(name))
    }

    /// 纯委托（与 [Self::resolve_function] 同构，不含任何判据）：签名表优先，其次内层 `user_funcs`。
    ///
    /// 存在的理由只有一个：`expr::reduce_identifier` 的裸零参函数引用腿要知道「名字**登记过**
    /// 返回型」，而 `resolve_function` 对未知名折 INT 兜底、无法区分。没有这一跳，
    /// `%COND_STR%`（`#FUNCTIONS`）这类 FORM 子词仍会被编成 VarRef(Int) 并被 `%…%` 的
    /// 字符串闸整条拒掉（Kotlin `Parser.kt:514-524` 是 FuncCall）。
    fn declared_func_type(&self, name: &str) -> Option<OperandType> {
        self.sigs.get(name).or_else(|| self.inner.declared_func_type(name))
    }

    fn can_return_float(&self, name: &str) -> bool {
        if self.sigs.contains(name) {
            false
        } else {
            self.inner.can_return_float(name)
        }
    }

    fn can_be_referenced_bare(&self, name: &str) -> bool {
        if self.sigs.contains(name) {
            true
        } else {
            self.inner.can_be_referenced_bare(name)
        }
    }

    /// 纯委托：FORM 子词的表达式解析与语句层共用同一套关键字折叠
    /// （C# VariableStrArgTerm.Restructure 在装载期折，FORM 与普通表达式无分叉）。
    fn is_declared_var(&self, name: &str) -> bool {
        self.inner.is_declared_var(name)
    }

    fn fold_keyword(&self, var_name: &str, pos: i32, keyword: &str) -> Option<i64> {
        self.inner.fold_keyword(var_name, pos, keyword)
    }

    /// 纯委托：FORM 子词的调用点同样要按被调定义补省略实参。
    ///
    /// Kotlin 侧这条补位不是语句层专属 —— padRuntimeCalls 的 FuncCall 分支
    /// （ErbProgramCompiler.kt:2307-2342）既作用在 FORM 串展开的子词上
    /// （:2382 的 padRuntimeCalls(p.ast)、:2820 的 METHOD 项 padRuntimeCalls(term)），
    /// 也作用在三目/短路等惰性位。本类若不转发，FORM 子词会走 trait 缺省的 None
    /// ⇒ 与语句层出现两套补位行为。
    fn call_defaults(&self, name: &str) -> Option<&Vec<Option<Expr>>> {
        self.inner.call_defaults(name)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::args::{build_ast, SArg, SBuild};
    use crate::expr::{Expr, FormPart};
    use crate::lexer::LexerConfig;
    use crate::stmt::FunctionTables;

    /// 函数头声明的**最小切片**，逐行照抄语料原文（NOUMIN.ERB:61-65、
    /// PLACE_拠点別分岐.ERB:261-264），外加整型函数、浮点函数、无声明的普通标签各一个。
    const SRC: &str = concat!(
        "@NAME_FROM_PLACE(ARG, ARG:1) ;custom code\n",
        "#FUNCTIONS\n",
        "#LOCALSIZE 1\n",
        "#DIM DYNAMIC MAPID\n",
        "\n",
        "@STR_NOUMIN(C_ID, TYPE)\n",
        "#FUNCTIONS\n",
        "#DIMS TYPE\n",
        "\n",
        "@INT_ONLY()\n",
        "#FUNCTION\n",
        "\n",
        "@FLOAT_ONLY()\n",
        "#FUNCTIONF\n",
        "\n",
        "@PLAIN_LABEL()\n",
        "RETURN 1\n",
    );

    fn loose() -> LooseTables {
        let ft: &'static FunctionTables = Box::leak(Box::new(
            FunctionTables::from_tsv(include_str!("../tests/data/funcodes.tsv")).unwrap(),
        ));
        LooseTables::from_tables(ft)
    }

    fn cfg() -> LexerConfig {
        LexerConfig::default()
    }

    /// 取第一个 %…% 子词降级出来的内嵌表达式。
    fn embedded(term: &Option<Expr>) -> &Expr {
        let Some(Expr::Form { parts , ..}) = term else {
            panic!("应折出 Form 项，实际 {term:?}");
        };
        parts
            .iter()
            .find_map(|p| match p {
                FormPart::Embedded { expr, .. } => Some(&**expr),
                FormPart::Text(_) => None,
            })
            .expect("应有一个内嵌子词")
    }

    /// 取第一个内嵌的**用户方法调用**子词（跳过 %VAR% 一类非调用子词）。
    fn embedded_call(term: &Option<Expr>) -> &Expr {
        let Some(Expr::Form { parts , ..}) = term else {
            panic!("应折出 Form 项，实际 {term:?}");
        };
        parts
            .iter()
            .find_map(|p| match p {
                FormPart::Embedded { expr, .. } if matches!(**expr, Expr::FuncCall { .. }) => {
                    Some(&**expr)
                }
                _ => None,
            })
            .expect("应有一个内嵌的用户方法调用子词")
    }

    #[test]
    fn scan_marks_only_declared_methods() {
        let mut sigs = FuncSigs::default();
        scan_into(SRC.as_bytes(), &mut sigs);
        assert_eq!(sigs.get("NAME_FROM_PLACE"), Some(OperandType::Str));
        assert_eq!(sigs.get("STR_NOUMIN"), Some(OperandType::Str));
        assert_eq!(sigs.get("int_only"), Some(OperandType::Int));
        assert_eq!(sigs.get("FLOAT_ONLY"), Some(OperandType::Float));
        // 无 #FUNCTION* 的普通标签不进表（= Kotlin SymbolTable.funcs 口径）。
        assert_eq!(sigs.get("PLAIN_LABEL"), None);
        assert_eq!(sigs.len(), 4);
    }

    /// 反证：传入不存在的文件路径，读失败必须上抛 `Err`（点名该路径），不许静默跳过当空表。
    /// 覆盖非缓存分支（测试根不命中语料缓存，走 277-282 循环）；缓存命中/缓存回填分支
    /// 由「`Result` 类型 + 全量语料 217 份 ERH / 4300 份 ERB 0 读失败」双重锁定：
    /// Windows 上无法稳定造一个「目录遍历列出但不可读」的文件（ACL 拒绝读写跨机器不稳），
    /// 故不另造不可读夹具。
    #[test]
    fn scan_paths_read_failure_is_reported_not_skipped() {
        let root = std::env::temp_dir().join("erbcc_sigs_probe_root");
        let missing = root.join("__definitely_missing__.erb");
        let errs = scan_paths(&root, &[missing.clone()])
            .expect_err("读不存在的文件必须返回 Err，不得静默跳过");
        assert!(errs.iter().any(|(p, _)| *p == missing));
    }

    /// 同块重复 `#FUNCTION*` 先到者胜：第二条警告后被拒（Kotlin `pendingDeclared` / C#
    /// `label.IsMethod`），不覆盖首条。真实语料 4517 文件内同块重复命中 0（纯一致性修复）。
    #[test]
    fn duplicate_function_declaration_in_block_first_wins() {
        let src = "@DUP_BLOCK\n#FUNCTION\nRETURN 1\n#FUNCTIONS\nRETURN \"x\"\n";
        let mut sigs = FuncSigs::default();
        scan_into(src.as_bytes(), &mut sigs);
        assert_eq!(
            sigs.get("DUP_BLOCK"),
            Some(OperandType::Int),
            "第二条 #FUNCTIONS 不得覆盖首条 #FUNCTION"
        );
        assert_eq!(sigs.len(), 1);
    }

    #[test]
    fn guard_restores_previous_state() {
        let before = crate::form_call::resolver(&loose()).resolve_function("NAME_FROM_PLACE");
        assert_eq!(before, Some(OperandType::Int), "未装载签名表时未知名折 INT");
        {
            let _g = install(FuncSigs::default());
            let mid = crate::form_call::resolver(&loose()).resolve_function("NAME_FROM_PLACE");
            assert_eq!(mid, Some(OperandType::Int), "空表仍是旧行为");
        }
        let after = crate::form_call::resolver(&loose()).resolve_function("NAME_FROM_PLACE");
        assert_eq!(after, Some(OperandType::Int));
    }

    /// 缺口样本 1（ANOTHER_TALK.ERB:189）：装载签名表后 %NAME_FROM_PLACE(TFLAG:宴会場)% 判 STR、
    /// 整条 PRINTFORML 可建，且实参按 CALL 同套保留。
    #[test]
    fn percent_sub_word_user_str_call_builds() {
        let mut sigs = FuncSigs::default();
        scan_into(SRC.as_bytes(), &mut sigs);
        let _g = install(sigs);
        let text = "%NAME_FROM_PLACE(TFLAG:宴会場)%因为宴会变得一片狼藉……";
        let built = build_ast("PRINTFORML", "PRINT", text, None, 1, &loose(), &cfg());
        let SBuild::Ok(b) = built else {
            panic!("装载签名表后应可建，实际 Fail");
        };
        let SArg::Expr(term) = &b.arg else { panic!("形态应为 SArg::Expr") };
        match embedded(term) {
            Expr::FuncCall { name, ty, args , ..} => {
                assert_eq!(name, "NAME_FROM_PLACE");
                assert_eq!(*ty, OperandType::Str, "签名表判 STR 才能过 %% 的字符串闸");
                assert_eq!(args.len(), 1);
            }
            other => panic!("应降级成 FuncCall，实际 {other:?}"),
        }
    }

    /// 缺口样本 2（ANOTHER_TALK.ERB:400）：三子词、双实参、带字符串字面量实参。
    #[test]
    fn percent_sub_word_two_arg_str_call_builds() {
        let mut sigs = FuncSigs::default();
        scan_into(SRC.as_bytes(), &mut sigs);
        let _g = install(sigs);
        let text = "%CALLNAME:(FLAG:地主)%的%STR_NOUMIN(FLAG:地主, \"田的种类\")%里的";
        let built = build_ast("PRINTFORML", "PRINT", text, None, 1, &loose(), &cfg());
        let SBuild::Ok(b) = built else { panic!("应可建，实际 Fail") };
        let SArg::Expr(term) = &b.arg else { panic!("形态应为 SArg::Expr") };
        match embedded_call(term) {
            Expr::FuncCall { name, ty, args , ..} => {
                assert_eq!(name, "STR_NOUMIN");
                assert_eq!(*ty, OperandType::Str);
                assert_eq!(args.len(), 2, "带参通道：两个实参都要留下");
            }
            other => panic!("应降级成 FuncCall，实际 {other:?}"),
        }
    }

    /// 反证：整型函数在 %…% 里仍须拒（spec StrForm.cs:147-148 的 IsNotStringPer）。
    #[test]
    fn percent_sub_word_int_method_still_rejected() {
        let mut sigs = FuncSigs::default();
        scan_into(SRC.as_bytes(), &mut sigs);
        let _g = install(sigs);
        let built = build_ast("PRINTFORML", "PRINT", "%INT_ONLY()%", None, 1, &loose(), &cfg());
        assert!(matches!(built, SBuild::Fail), "%…% 内的整型返回仍须判失败");
    }

    /// 反证：未装载签名表时（接入前的旧行为）同名调用折 INT，整条失败 —— 缺口就是这么来的。
    #[test]
    fn without_sigs_percent_str_call_fails() {
        let built = build_ast("PRINTFORML", "PRINT", "%NAME_FROM_PLACE(1)%", None, 1, &loose(), &cfg());
        assert!(matches!(built, SBuild::Fail));
    }
}
