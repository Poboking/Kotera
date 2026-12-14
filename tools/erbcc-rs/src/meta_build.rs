//! `program.meta` 的源码侧生产者（`erbcc compile --rust` 无 JVM 腿）。
//!
//! 输入全部来自本次编译的内存模型（`Program` / `family::Unit` / ERH 原文扫描），
//! 输出走 [`crate::meta_gen::generate`] 的既有文本编码器；本模块只负责把字段值
//! 按 Kotlin 权威口径填进 [`crate::meta_gen::BootMetaModel`]：
//!
//! - `labels` / `files` / `functions`：`Program.functions` + unit 的 defIndex/位置；
//! - `data-sections`：段 3 语句池的 PRINTDATA 家族（按池下标）；
//! - `global-dims` / `load-warnings`：按 `listCorpusFiles` 的绝对路径序重放 ERB/ERH；
//! - `private-dims`：标签行之后紧跟的 `#DIM/#DIMS/#DIMF` **+ 函数体内的 `VARI/VARS`**；
//! - `macros` / `constants` / `str-constants`：ERH `#DEFINE` + `#DIM CONST` 定点折叠，
//!   叠加 NativePlugin 账本的常量覆盖；
//! - `param-defaults` / `method-types` / 尾部 `signatures`：unit 级编译期模型。
//!
//! 尚未闭合（如实保留差异，不伪造）：
//! 1. 非字面量形参默认值在 `param-defaults`/`signatures` 里只能记 `-`/`NONE`；
//! 2. `#DIM` 初值表达式只支持整数/引号串，复合表达式留空。

use std::borrow::Cow;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::path::{Component, Path, PathBuf};

use crate::expr::Expr;
use crate::family::Unit;
use crate::ir::{ArgBody, ExprNode, FormConv, FormPart, Program, Stmt, StmtBody, StmtPool};
use crate::meta_gen::{BootMetaModel, FuncRow, Tok};
use crate::utf16_order::cmp_utf16;

/// `--rust` 腿的元数据装配输入。
pub struct MetaInputs<'a> {
    pub program: &'a Program<'a>,
    pub units: &'a [Unit],
    pub fn_by_uidx: &'a [Option<u32>],
    /// 与 `units` 对齐的 `sigKey`（发射失败为 `None`）。
    pub sig_keys: &'a [Option<String>],
    /// (函数表下标, 事件键)：合成事件入口。
    pub events: &'a [(u32, String)],
    /// 语句码表（`funcodes.tsv` 单源）：`load-warnings` 的 SP_INPUTS 系「参数过多」
    /// 判定按 `ArgType` 查表，不另设码名白名单。
    pub funcs: &'a crate::stmt::FunctionTables,
    pub macros: &'a BTreeMap<String, String>,
    pub erb_root: &'a Path,
    pub game_root: &'a Path,
    pub repo_root: &'a Path,
    pub program_sha256: &'a str,
}

const EVENT_ENTRY_POSITION: &str = "·event-entry·";

const ERB_FUNCTION_DIM_REASON: &str = "ERB 函数外 #DIM 无效：原版 InvalidSharp（ErbLoader.cs:413-423，warn 1）丢弃，全局用户变量只从 ERH 装载（Process.cs:309/:313）";

/// 顶层逗号数（引号串内 / 括号内的逗号不计，顶层 `;` 起按注释截断）。
/// SP_INPUTS 系「参数过多」判据用：`list.Count > 1` ⇔ 总实参 ≥ 3 ⇔ 顶层逗号 ≥ 2
/// （`ArgumentParser.cs:1154-1158`）。
fn top_level_comma_count(text: &str) -> usize {
    let mut n = 0usize;
    let mut in_str = false;
    let mut depth = 0i32;
    for c in text.chars() {
        if in_str {
            if c == '"' {
                in_str = false;
            }
            continue;
        }
        match c {
            '"' => in_str = true,
            '(' | '[' | '{' => depth += 1,
            ')' | ']' | '}' => depth -= 1,
            ';' if depth <= 0 => break,
            ',' if depth <= 0 => n += 1,
            _ => {}
        }
    }
    n
}

/// 全局上下文（1c-1 结构拆分）：把 `build` 原有的「全局一次算」局部变量原样收拢。
///
/// 本批只做结构搬运，字段暂不瘦身（下一批 1c-2 再按 unit 分片裁剪）。
/// `ledger` 只喂 `fold_str_consts`，用完即弃，故不外带。
struct GlobalCtx<'a> {
    units: &'a [Unit],
    fn_by_uidx: &'a [Option<u32>],
    sig_keys: &'a [Option<String>],
    events: &'a [(u32, String)],
    macros: &'a BTreeMap<String, String>,
    program_sha256: &'a str,
    version: String,
    scan: Scan,
    consts: BTreeMap<String, i64>,
    /// 解析面常量表（`consts` + 折叠面重折的那一份）。
    ///
    /// 与 `consts` 刻意不同：`consts` 是侧车 `constants` 段的口径（**无折叠面**，
    /// 与 Kotlin `sizeConsts(table)` 逐字节同解）；`resolve_consts` 才带 `VARSIZE` /
    /// `STRLENS` 这些装载期可折函数，用来解析 `#DIM` 的尺寸段与初值。
    ///
    /// 分开的原因（2026-12-14 真机事故）：`#DIM CONST SKILL_GENRE_NUM = VARSIZE(...)`、
    /// `#DIM CONST MAX_CHARANAME_LENGTH = STRLENS("…") + 1` 这类 ERH 常量在无折叠面口径下
    /// 折不出 ⇒ 不进表 ⇒ 引用它们的私有 `#DIM` 整条消失（eratk/eraFGOK/eraFL 各 9 条），
    /// 运行期报「未定义的变量」。Kotlin 侧对应 `CorpusCompile` 的 `resolveConsts`。
    resolve_consts: BTreeMap<String, i64>,
    str_consts: BTreeMap<String, String>,
    save_in_binary: bool,
    dim_ctx: DimCtx,
}

/// 单个 unit 的元数据行块（1c-1 结构拆分）。
///
/// 硬约束：**不含 `index` / `def_index`**。二者由 [`assemble`] 期按 `uidx` 现赋：
/// `index = fn_by_uidx[uidx]`（`declare_function` 返回序 = 装载序中此前成功发射的
/// unit 数），`def_index = uidx + 1`（装载序位置）。两者敏感面不同，一旦有 unit
/// 发射失败，装载序与 declare 序会整体错位；烘进 shard 会把错位固化，故一律留在
/// 归并期。
#[derive(Default)]
struct UnitMetaRows {
    function_rows: Vec<FuncRowSeed>,
    private_dim_rows: Vec<PrivateDimSeed>,
    param_default_rows: Vec<(Cow<'static, str>, Cow<'static, str>)>,
    signature_rows: Vec<(String, String)>,
}

/// 逐 unit 收的私有 `#DIM` 种子（**尚未**编码成 `private-dims` 行）。
///
/// 为什么不能就地编码成字符串：同名事件的第 2..N 条定义要按「维数逐维取最大、其余标志取
/// 首定义」折进**首定义**那一行（Kotlin `CorpusCompile.collectPrivateDims/absorbPrivateDim/
/// mergePrivateSpec`，锚 `LabelDictionary.cs:87-119`），折并需要结构化的 spec；
/// 同时要留一条把这次折损写明的 load-warning。行与告警的产出点因此推迟到
/// [`assemble`]（那里才有装载序全景）。
struct PrivateDimSeed {
    /// `LabelDef.key`（family 已大写、不带 `#defIndex` 后缀）—— 合并键的前半。
    key: String,
    /// 变量名大写（合并键的后半；同一函数内 `#DIM`/`VARI` 同名是病态声明，取先登记者）。
    name_upper: String,
    spec: PrivateDim,
    /// 本条定义所在的 `@` 行（告警里「本条定义在 X 的 N 行」）。
    file: String,
    line1: i64,
}

/// 一个 `(函数键, 变量名)` 的私有声明累积器（Kotlin `PrivateDimAcc`）。
struct PrivateDimAcc {
    key: String,
    spec: PrivateDim,
    /// 首条（基准）声明所属定义的位置与装载序下标（`unit` 用于挡「同一条定义内部」的重名）。
    owner_file: String,
    owner_line: i64,
    unit: usize,
}

/// `function` 行的载荷（不含 `index` / `def_index`，见 [`UnitMetaRows`] 的硬约束）。
struct FuncRowSeed {
    key: Cow<'static, str>,
    name: Cow<'static, str>,
    tail: Vec<Tok>,
    position: Cow<'static, str>,
}

/// 生成 `program.meta` 字节（UTF-8 / LF）。
///
/// 三段式（1c-1 结构拆分，产物逐字节不变）：
/// [`build_global_ctx`]（全局一次）→ 逐 unit [`build_unit_rows`]（装载序）→
/// [`assemble`]（装全局段 + 现赋 `index`/`def_index`）。
pub fn build(inp: &MetaInputs<'_>) -> Result<Vec<u8>, String> {
    // PERF-12/13 第 2 轮：三段各自的耗时（`meta` 相位 5.9 s 里谁是大头，不猜）。
    let mut tm = crate::timing::Timing::from_env("meta-build");
    let ctx = build_global_ctx(inp)?;
    tm.lap("global-ctx");
    // PERF-13（2026-12-09）：逐 unit 行块是**纯读** `ctx`、彼此独立 ⇒ 并行后按 uidx 保序回来。
    // 全量 122,288 个 unit 串行实测 0.33–0.53 s，并行（本机 8 核）后 ~0.1 s。
    let idxs: Vec<usize> = (0..ctx.units.len()).collect();
    let unit_rows: Vec<UnitMetaRows> = crate::pipeline::map_preserving_order(
        &idxs,
        crate::pipeline::default_jobs(),
        |_| (),
        |_i, &uidx| Ok(build_unit_rows(uidx, &ctx)),
    )
    .map_err(|e| e)?;
    tm.lap("unit-rows");
    let out = assemble(&ctx, unit_rows, inp.program)?;
    tm.lap("assemble");
    tm.report();
    Ok(out)
}

/// 第一段：全局扫描 + 常量折叠 + `#DIM` 折叠快照（原 `build` 的 `:52-62` 与 `:209`）。
///
/// `#DIM` 快照（`build_dim_ctx`）只依赖 `game_root` / `scan` / `consts`，与 unit
/// 无关，原在 private-dims 段前现算，这里提到全局段供逐 unit 的 private-dim 行复用。
fn build_global_ctx<'a>(inp: &'a MetaInputs<'_>) -> Result<GlobalCtx<'a>, String> {
    let mut tm = crate::timing::Timing::from_env("meta-ctx");
    let version = crate::types::erbcc_version(inp.repo_root)
        .map_err(|e| format!("读引擎版本失败: {e:?}"))?;
    let ledger = crate::native_plugins::load(inp.repo_root)
        .map_err(|e| format!("读 NativePlugin 账本失败: {e:?}"))?;
    tm.lap("head");

    let mut scan = scan_corpus(inp.erb_root, inp.units, inp.sig_keys, inp.game_root, inp.macros, inp.funcs)?;
    // 同名非事件函数重复定义告警（`Symbols.duplicateFunctionWarnings`，Symbols.kt:662-697）：
    // ① 参照**首条定义**（`GetSameNameLabel` 返回 `labelAtDic[name][0]`，第 3 次定义报的
    //    仍是第 1 次的文件行）；② 事件函数不告警（ErbLoader.cs:443 `!IsEvent`）；
    // ③ 文案 = `函数"@{名}"已经被定义过({首定义文件}的{首定义行}行)`，行号 1 基；
    // ④ 按装载序（uidx 升序）输出，排在预扫描告警**之前**（CorpusCompile.kt:577-580，
    //    属「装载第一遍」）。Rust 的 `u.line` 是 0 基 ⇒ 行列写 `u.line + 1`。
    let mut dup_hits: Vec<(usize, (String, i64, String))> = Vec::new();
    {
        let mut first_by_key: HashMap<&str, usize> = HashMap::new();
        for (uidx, u) in inp.units.iter().enumerate() {
            let key = u.name.as_str();
            match first_by_key.get(key) {
                None => {
                    first_by_key.insert(key, uidx);
                }
                Some(&first_uidx) => {
                    if crate::symbols_native::is_event_label_name(&u.name) {
                        continue;
                    }
                    let first = &inp.units[first_uidx];
                    dup_hits.push((
                        uidx,
                        (
                            u.file.clone(),
                            (u.line as i64) + 1,
                            format!(
                                "函数\"@{}\"已经被定义过({}的{}行)",
                                u.name,
                                first.file,
                                first.line + 1
                            ),
                        ),
                    ));
                }
            }
        }
    }
    dup_hits.sort_by_key(|(uidx, _)| *uidx);
    let mut warnings = std::mem::take(&mut scan.warnings);
    warnings.splice(0..0, dup_hits.into_iter().map(|(_, w)| w));
    scan.warnings = warnings;
    tm.lap("scan");

    let consts = size_consts(inp.macros, &scan.dim_decls, None);
    tm.lap("consts");

    let save_in_binary = save_in_binary(inp.game_root);

    let dim_ctx = build_dim_ctx(inp.game_root, &scan, &consts);
    tm.lap("dim-ctx");

    // 字符串常量表与 Kotlin `foldStringConstants` 同口径：挂折叠面，`#DIMS CONST X = UNICODE(65)`
    // / `GETLINESTR("=")` 这类初值要折出来，否则私有 `#DIM` 引用它们时整条丢。
    let str_consts = fold_str_consts(&scan.dim_decls, &consts, &ledger.const_overrides, &dim_ctx);
    tm.lap("str-consts");

    // 解析面常量表：同一张宏表 + 同一份 `#DIM CONST` 声明，但**带折叠面**重折一遍
    // （Kotlin `CorpusCompile.kt` 的 `resolveConsts = consts + resolveSizeConsts(table, dimFolder)`）。
    // 只喂 `#DIM` 的尺寸段/初值解析，不进侧车 `constants` 段。
    let resolve_consts = size_consts(inp.macros, &scan.dim_decls, Some(&dim_ctx));
    tm.lap("resolve-consts");
    tm.report();

    Ok(GlobalCtx {
        units: inp.units,
        fn_by_uidx: inp.fn_by_uidx,
        sig_keys: inp.sig_keys,
        events: inp.events,
        macros: inp.macros,
        program_sha256: inp.program_sha256,
        version,
        scan,
        consts,
        resolve_consts,
        str_consts,
        save_in_binary,
        dim_ctx,
    })
}

/// 第二段：逐 unit 抽出四处「本来就是逐 unit」的行块（原 `build` 的
/// `:97-183` function / `:210-236` private-dim / `:239-262` param-default /
/// `:294-349` signature）。
///
/// 四处过滤条件互不相同，各按原样保留 `continue` 语义：
/// - function / signature：`fn_by_uidx` 有值且 `sig_keys` 有值；
/// - private-dim：`fn_by_uidx` 有值、`sig_keys` 有值，且「是事件 或 `sig_key == u.name`」；
/// - param-default：`fn_by_uidx` 有值、有任一默认值、`sig_keys` 有值，且 `sig_key == u.name`。
///
/// 两处 `sig_key` 过滤吃全局 `sig_keys`（经 `ctx` 传入），**不在 unit 内重算**——
/// 重算 `sigKeyOf` 会改变「被遮蔽重名定义」的判定，进而改变行集。
fn build_unit_rows(uidx: usize, ctx: &GlobalCtx<'_>) -> UnitMetaRows {
    let mut rows = UnitMetaRows::default();
    let u = &ctx.units[uidx];

    // ---- function 行 ----
    if ctx.fn_by_uidx.get(uidx).copied().flatten().is_some()
        && ctx.sig_keys.get(uidx).and_then(|k| k.as_ref()).is_some()
    {
        let lm = ctx.scan.labels.get(&uidx);
        let name = lm
            .map(|l| l.name.clone())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| u.name.clone());
        let params = lm.map(|l| l.params.clone()).unwrap_or_default();
        // `countTypedArgs`（`Symbols.kt:1724-1780`）：标签行有括号时按分段 classify，
        // 无括号退回 `params.size - strParam`（`CorpusCompile.kt:1320-1322`）。
        let (arg_int, arg_str) = lm
            .and_then(|l| count_typed_args(&l.raw))
            .map(|(a, b)| (a as i64, b as i64))
            .unwrap_or_else(|| {
                let s = params
                    .iter()
                    .filter(|p| strip_subscript(p).to_uppercase().starts_with("ARGS"))
                    .count() as i64;
                ((params.len() as i64 - s).max(0), s)
            });

        // TODO(verify): 1c-2 要把下面三处 `.unwrap_or(0)`（常量求值失败静默写 0）
        // 改成「计数 + 报错」，本批（1c-1）只做结构拆分，行为保持不变。
        let local_size = lm
            .and_then(|l| l.local_size.as_deref())
            .map(|e| eval_int(e, &ctx.consts).unwrap_or(0))
            .unwrap_or(0);
        let locals_size = lm
            .and_then(|l| l.locals_size.as_deref())
            .map(|e| eval_int(e, &ctx.consts).unwrap_or(0))
            .unwrap_or(0);
        let float_local_size = lm
            .and_then(|l| l.float_local_size.as_deref())
            .map(|e| eval_int(e, &ctx.consts).unwrap_or(0))
            .unwrap_or(0);

        let mut flags = 0i64;
        if crate::symbols_native::is_event_label_name(&u.name) {
            flags |= 1;
        }
        if u.is_method {
            flags |= 2;
        }
        if u.is_only {
            flags |= 4;
        }
        if u.is_pri {
            flags |= 8;
        }
        if u.is_later {
            flags |= 16;
        }
        if lm.map(|l| l.single).unwrap_or(false) {
            flags |= 32;
        }
        if u.returns_str {
            flags |= 64;
        }

        let mut tail = vec![
            Tok::B(flags.to_string()),
            Tok::B(arg_int.to_string()),
            Tok::B(arg_str.to_string()),
            Tok::B(local_size.to_string()),
            Tok::B(locals_size.to_string()),
        ];
        if u.returns_float {
            tail.push(Tok::B(float_local_size.to_string()));
            tail.push(Tok::B("1".to_string()));
        } else if float_local_size != 0 {
            tail.push(Tok::B(float_local_size.to_string()));
        }

        rows.function_rows.push(FuncRowSeed {
            // `FuncMeta.key` = `LabelDef.key`（`family` 已大写、**不带** sigKey 的 `#defIndex` 后缀）。
            key: Cow::Owned(u.name.clone()),
            name: Cow::Owned(name),
            tail,
            position: Cow::Owned(format!("{}:{}", u.file, u.line + 1)),
        });
    }

    // ---- private-dim 行 ----
    if ctx.fn_by_uidx.get(uidx).copied().flatten().is_some() {
        if let Some(sig_key) = ctx.sig_keys.get(uidx).and_then(|k| k.as_ref()) {
            let is_event = crate::symbols_native::is_event_label_name(&u.name);
            // 被遮蔽的非事件重名定义不注册私有变量（`CorpusCompile.kt:2103-2104`）。
            // 过滤条件吃全局 `sig_key`（不重算）：`is_event || sig_key == u.name` 才登记。
            if is_event || sig_key == &u.name {
                if let Some(lm) = ctx.scan.labels.get(&uidx) {
                    let mut seen: HashSet<String> = HashSet::new();
                    for raw in &lm.dim_lines {
                        // 尺寸段/初值走**解析面**常量表（带折叠面）：`#DIM X, SKILL_GENRE_NUM`
                        // 这类引用 ERH 的 `VARSIZE`/`STRLENS` 常量，用无折叠面的 `ctx.consts`
                        // 会解析失败 ⇒ 整条声明静默消失（eratk/eraFGOK/eraFL 各 9 条）。
                        let Some(spec) = parse_private_dim(
                            raw,
                            &ctx.resolve_consts,
                            &ctx.str_consts,
                            &ctx.dim_ctx,
                        ) else {
                            continue;
                        };
                        if !seen.insert(spec.name.to_uppercase()) {
                            continue;
                        }
                        rows.private_dim_rows.push(PrivateDimSeed {
                            key: u.name.clone(),
                            name_upper: spec.name.to_uppercase(),
                            spec,
                            file: u.file.clone(),
                            line1: u.line as i64 + 1,
                        });
                    }
                    // VARI/VARS 私有声明（`CorpusCompile.kt:2220-2258` 的**第二段**）。
                    //
                    // 原版装载期同样走 `parentLine.AddPrivateVariable`（spec:
                    // `LogicalLineParser.cs:463-471` / `:500-508`），`Static=false` ⇒ 每次进
                    // 函数都由 `ScopeIn` 重新压栈。侧车缺这一整段时，运行期
                    // `ctx.variables.userVar(name)` 查不到 ⇒ `execVarDeclFlat` 退回 Normal、
                    // 初值赋值与后续引用整条落空（eraFL 实测缺 1,437 条 / −109,296 B）。
                    //
                    // 三条口径与基线逐字一致：
                    // ① 长度列 = 语句参数记录里的 `lengths`（**无维时替身 `[1]`**，
                    //    `family::parse_var_decl_record` 与 `LineParser.kt:480-491` 同源），
                    //    不是「维数」（维数另收 1..3 给私有变量表，与侧车无关）；
                    // ② `isStr` 取 `VARS`/`VARI`，其余标志与初值全空（`Static=false`；
                    //    `isPrivate` 由 [`encode_private_dim`] 恒写 1，与 `:2253` 的
                    //    `isPrivate = true` 同值）；
                    // ③ `seen` 与上面 `#DIM` **共用同一个集合** —— 同一条定义内 `#DIM X`
                    //    之后又 `VARI X` 属病态声明，取先出现的类（`:2191-2192` / `:2245`），
                    //    与「跨定义重名折并」是两条不同的通道，不混。
                    for st in &u.stmts {
                        let Some(crate::family::SBody::VarDecl { arg, .. }) = st.body.as_ref()
                        else {
                            continue;
                        };
                        let (name, is_str, lengths) = match &arg.arg {
                            crate::args::SArg::IntAsign(v) => (&v.name, false, &v.lengths),
                            crate::args::SArg::StrAsign(v) => (&v.name, true, &v.lengths),
                            _ => continue,
                        };
                        let name_upper = name.to_uppercase();
                        if !seen.insert(name_upper.clone()) {
                            continue;
                        }
                        rows.private_dim_rows.push(PrivateDimSeed {
                            key: u.name.clone(),
                            name_upper,
                            spec: PrivateDim {
                                name: name.clone(),
                                is_str,
                                is_const: false,
                                is_ref: false,
                                is_global: false,
                                is_savedata: false,
                                is_chara: false,
                                is_static: false,
                                is_float: false,
                                dims: lengths.iter().map(|v| i64::from(*v)).collect(),
                                defaults_int: None,
                                defaults_str: None,
                            },
                            file: u.file.clone(),
                            line1: u.line as i64 + 1,
                        });
                    }
                }
            }
        }
    }

    // ---- param-default 行 ----
    if ctx.fn_by_uidx.get(uidx).copied().flatten().is_some()
        && !u.defaults.is_empty()
        // 清单只收「至少一位折得出值」的行：Kotlin `CallDefaultsCollector` 的 `ParamDefault(expr=null)`
        // （裸常量名/表达式折不出的位）**不入清单**，整行全 null 时该函数整行缺席
        // （yma staging 实测 279 vs 273：`K2008F_CAN_EJAC` 等 6 个函数本侧曾多出 `(-)` 空行）。
        && {
            let lm0 = ctx.scan.labels.get(&uidx);
            (0..u.defaults.len()).any(|i| {
                default_value(u, i, lm0, &ctx.consts, ctx.macros, u.line).is_some()
            })
        }
    {
        if let Some(sig_key) = ctx.sig_keys.get(uidx).and_then(|k| k.as_ref()) {
            if sig_key == &u.name {
                let lm = ctx.scan.labels.get(&uidx);
                let items: Vec<String> = u
                    .defaults
                    .iter()
                    .enumerate()
                    .map(|(i, d)| default_atom(u, i, d, lm, &ctx.consts, ctx.macros, u.line))
                    .collect();
                let atom = format!("({})", items.join(" "));
                rows.param_default_rows
                    .push((Cow::Owned(u.name.to_uppercase()), Cow::Owned(atom)));
            }
        }
    }

    // ---- signature 行 ----
    if ctx.fn_by_uidx.get(uidx).copied().flatten().is_some() {
        if let Some(sig_key) = ctx.sig_keys.get(uidx).and_then(|k| k.as_ref()) {
            let lm = ctx.scan.labels.get(&uidx);
            let params = lm.map(|l| l.params.clone()).unwrap_or_default();
            let mut canon = String::from("SIG1");
            for (i, pref) in params.iter().enumerate() {
                let typ = param_type_code(strip_subscript(pref));
                // 默认值三态（`SignatureExport.defaultOf` `:216-220`）：字面量 `L<b64>`；
                // **裸标识符** = 非字面量 → `N<b64(原文)>`（语料实况
                // `@DT_SEARCH_MAPID(…, ARG_COLUMN = DT_COL_MAPID)`、`@QOL_CRAFTINGDENY(…, Type_Item)`）；
                // 其余表达式 = `-`。
                let def = match default_kotlin(u, i, lm, &ctx.consts, ctx.macros, u.line) {
                    Some(txt) => format!("L{}", b64_url(txt.as_bytes())),
                    None => match lm
                        .and_then(|l| l.default_tokens.get(i))
                        .and_then(|t| t.as_deref())
                        .map(str::trim)
                        .filter(|t| {
                            !t.is_empty()
                                && (t.starts_with(char::is_alphabetic) || t.starts_with('_'))
                                && !t.chars().any(is_ident_break)
                        }) {
                        Some(raw) => format!("N{}", b64_url(raw.as_bytes())),
                        None => "-".to_string(),
                    },
                };
                let is_ref = if pref.contains(':') { 'R' } else { 'r' };
                let dims = pref.chars().filter(|c| *c == ':').count();
                canon.push('|');
                canon.push(typ);
                canon.push(',');
                canon.push_str(&def);
                canon.push(',');
                canon.push(is_ref);
                canon.push(',');
                canon.push_str(&dims.to_string());
            }
            // Kotlin 判据（CorpusCompile.kt:1751）：`returnChannelOf(scan.funcTypes[u.sigKey])`。
            // `funcTypes` 的键是**裸函数名**（CorpusScan.kt:178），带 `#defIndex` 后缀的
            // sigKey 查不到 ⇒ UNKNOWN —— 即被遮蔽的重名方法恒 `ret:U`（判例 G12_FUNC#36）。
            let ret = if sig_key != &u.name {
                'U'
            } else if u.returns_str {
                'S'
            } else if u.returns_float {
                'F'
            } else if u.is_method {
                'I'
            } else {
                'U'
            };
            canon.push_str("|ret:");
            canon.push(ret);
            rows.signature_rows.push((sig_key.to_uppercase(), canon));
        }
    }

    rows
}

/// 第三段：装全局段（labels / files / 事件行 / datasec / method-types / 尾部），
/// 把逐 unit 行块按装载序拼回，并**现赋** `index` / `def_index`。
///
/// 三条硬约束（正文就地注释）：
/// 1. `index` / `def_index` 只在此处按 `uidx` 赋（见 [`UnitMetaRows`]）；
/// 2. `datasec` 只从 `program.stmts` 全局算（`idx = 归并后的全局语句下标`），不从 unit 局部推；
/// 3. `method_types` 保持全局胜者比较（defIndex 最大者胜），不按 unit 独立算。
fn assemble(
    ctx: &GlobalCtx<'_>,
    unit_rows: Vec<UnitMetaRows>,
    program: &Program<'_>,
) -> Result<Vec<u8>, String> {
    let mut tm = crate::timing::Timing::from_env("meta-assemble");
    // ---- labels / files ----
    let mut labels: Vec<(Cow<'static, str>, Vec<(Cow<'static, str>, i64)>)> =
        Vec::with_capacity(program.functions.len());
    for f in &program.functions {
        let table = f
            .labels
            .iter()
            .map(|(n, pc)| (Cow::Owned(n.to_string()), *pc as i64))
            .collect();
        labels.push((Cow::Owned(f.name.to_string()), table));
    }
    tm.lap("labels");

    let mut files: Vec<(Cow<'static, str>, Cow<'static, str>)> = Vec::new();
    let mut seen_file_keys: crate::fxhash::FxHashSet<String> =
        crate::fxhash::FxHashSet::default();
    for (uidx, u) in ctx.units.iter().enumerate() {
        if ctx.fn_by_uidx.get(uidx).copied().flatten().is_none() {
            continue;
        }
        let Some(key) = ctx.sig_keys.get(uidx).and_then(|k| k.as_ref()) else {
            continue;
        };
        let k = key.to_uppercase();
        if seen_file_keys.insert(k.clone()) {
            files.push((Cow::Owned(k), Cow::Owned(u.file.clone())));
        }
    }
    for (_, ev) in ctx.events {
        let k = ev.to_uppercase();
        if seen_file_keys.insert(k.clone()) {
            files.push((Cow::Owned(k), Cow::Owned(EVENT_ENTRY_POSITION.to_string())));
        }
    }
    tm.lap("files");

    // ---- functions：逐 unit 行（现赋 index/def_index）+ 事件入口行 ----
    // 硬约束 1：`index` = `fn_by_uidx[uidx]`（declare 序），`def_index` = `uidx + 1`
    // （装载序位置）。二者只在此处按 uidx 现赋，绝不进 per-unit 行块。
    let mut functions: Vec<FuncRow<'static>> = Vec::with_capacity(ctx.units.len());
    // 私有 #DIM：先按 (函数键, 变量名) 累积（插入序 = 首定义序 = Kotlin LinkedHashMap 口径），
    // 全部 unit 走完才编码成 `private-dims` 行 —— 折并要看得见后面的定义。
    let mut merged_dims: Vec<PrivateDimAcc> = Vec::new();
    let mut pd_index: std::collections::HashMap<String, usize> = std::collections::HashMap::new();
    let mut fold_warnings: Vec<(String, i64, String)> = Vec::new();
    let mut param_defaults: Vec<(Cow<'static, str>, Cow<'static, str>)> = Vec::new();
    let mut signatures: Vec<(String, String)> = Vec::new();
    for (uidx, rows) in unit_rows.into_iter().enumerate() {
        if let Some(fidx) = ctx.fn_by_uidx.get(uidx).copied().flatten() {
            for seed in rows.function_rows {
                functions.push(FuncRow {
                    index: fidx as i64,
                    def_index: uidx as i64 + 1,
                    key: seed.key,
                    name: seed.name,
                    tail: seed.tail,
                    position: seed.position,
                });
            }
        }
        // 私有 `#DIM` 折并（Kotlin `absorbPrivateDim`/`mergePrivateSpec`）：键 =
        // (函数键大写, 变量名大写)，插入序 = 首次出现（= 首定义 = 原版 `list[0]`）；
        // 同名事件的第 2..N 条定义折进基准并留一条 load-warning。
        for seed in rows.private_dim_rows {
            let k = format!("{}\u{0}{}", seed.key.to_uppercase(), seed.name_upper);
            match pd_index.get(&k).copied() {
                None => {
                    pd_index.insert(k, merged_dims.len());
                    merged_dims.push(PrivateDimAcc {
                        key: seed.key,
                        spec: seed.spec,
                        owner_file: seed.file,
                        owner_line: seed.line1,
                        unit: uidx,
                    });
                }
                Some(i) => {
                    // 同一条定义内部的重名已被 `seen` 挡住（两条重名的留痕通道不同，不混）；
                    // 这里只处理跨定义，与 Kotlin `if (base.ownerUnit == unitIndex) return` 同判决。
                    if merged_dims[i].unit == uidx {
                        continue;
                    }
                    let diff = describe_private_spec_diff(&merged_dims[i].spec, &seed.spec);
                    let merged_spec = merge_private_spec(&merged_dims[i].spec, &seed.spec);
                    let (base_key, base_file, base_line) = (
                        merged_dims[i].key.clone(),
                        merged_dims[i].owner_file.clone(),
                        merged_dims[i].owner_line,
                    );
                    merged_dims[i].spec = merged_spec;
                    // 文案逐字照 Kotlin `absorbPrivateDim`（折叠本身是语义折损，必须留痕）。
                    let mut msg = format!(
                        "函数\"@{base_key}\"已经被定义过({base_file}的{base_line}行)，\
                         私有变量\"{}\"的重复声明已折成一条\
                         （同名事件的多条定义共用一份私有变量表：维数逐维取最大、\
                         其余标志取首定义，spec: LabelDictionary.cs:87-119）；\
                         本条定义在 {}的{}行",
                        seed.spec.name, seed.file, seed.line1
                    );
                    if diff.is_empty() {
                        msg.push_str("，声明与首定义相同");
                    } else {
                        msg.push_str("，差异: ");
                        msg.push_str(&diff);
                    }
                    fold_warnings.push((seed.file, seed.line1, msg));
                }
            }
        }
        param_defaults.extend(rows.param_default_rows);
        signatures.extend(rows.signature_rows);
    }
    // 折并完成 → 按插入序编码（行位置 = 首定义出现的 defIndex 位置，与 Kotlin 同序）。
    let private_dims: Vec<Cow<'static, str>> = merged_dims
        .into_iter()
        .map(|a| Cow::Owned(encode_private_dim(&a.key, &a.spec)))
        .collect();
    let max_def = ctx.units.len() as i64;
    tm.lap("functions");
    for (seq, (fidx, ev)) in ctx.events.iter().enumerate() {
        functions.push(FuncRow {
            index: *fidx as i64,
            def_index: max_def + 10_000 + seq as i64,
            key: Cow::Owned(ev.clone()),
            name: Cow::Owned(ev.clone()),
            tail: vec![
                Tok::B("0".to_string()),
                Tok::B("0".to_string()),
                Tok::B("0".to_string()),
                Tok::B("0".to_string()),
                Tok::B("0".to_string()),
            ],
            position: Cow::Owned(EVENT_ENTRY_POSITION.to_string()),
        });
    }

    // ---- data-sections ----
    // 硬约束 2：只能从 `program.stmts` 全局算（`idx` = 归并后的全局语句下标），
    // 不许从 unit 局部推。
    let data_sections = data_sections(program)
        .into_iter()
        .map(|(idx, atom)| (idx, Cow::Owned(atom)))
        .collect();

    // ---- method-types ----
    // 硬约束 3：保持全局胜者比较（defIndex 最大者胜），不许按 unit 独立算——
    // 独立算会产出多条同键行。
    let mut method_types: Vec<(Cow<'static, str>, Cow<'static, str>)> = Vec::new();
    {
        let mut winner: HashMap<String, i64> = HashMap::new();
        for (uidx, u) in ctx.units.iter().enumerate() {
            if !u.is_method {
                continue;
            }
            let key = u.name.to_uppercase();
            let def_index = uidx as i64 + 1;
            if let Some(prev) = winner.get(&key) {
                if *prev > def_index {
                    continue;
                }
            }
            winner.insert(key.clone(), def_index);
            let code = if u.returns_str {
                "S"
            } else if u.returns_float {
                "F"
            } else {
                "I"
            };
            // 同名多次定义只保留生效者（defIndex 最大者）。
            method_types.retain(|(k, _)| k.as_ref() != key.as_str());
            method_types.push((Cow::Owned(key), Cow::Owned(code.to_string())));
        }
    }

    let tail_after_end = signature_section(&signatures);
    tm.lap("signatures");

    let model = BootMetaModel {
        format_version: 3,
        engine: Cow::Owned(format!("erbcc {}", ctx.version)),
        program_sha256: Some(Cow::Owned(ctx.program_sha256.to_string())),
        labels,
        files,
        data_sections,
        functions,
        global_dims: ctx
            .scan
            .global_dims
            .iter()
            .map(|(f, l, r)| (Cow::Owned(f.clone()), *l, Cow::Owned(r.clone())))
            .collect(),
        private_dims,
        dim_config: if ctx.save_in_binary { 1 } else { 0 },
        macros: ctx
            .macros
            .iter()
            .map(|(k, v)| (Cow::Owned(k.clone()), Cow::Owned(v.clone())))
            .collect(),
        constants: ctx
            .consts
            .iter()
            .map(|(k, v)| (Cow::Owned(k.clone()), *v))
            .collect(),
        str_constants: ctx
            .str_consts
            .iter()
            .map(|(k, v)| (Cow::Owned(k.clone()), Cow::Owned(v.clone())))
            .collect(),
        warnings: Some(
            // 私有序 = 语料扫描告警（逐文件 + 重复定义）→ 本次私有 #DIM 折并告警（Kotlin 在
            // `collectPrivateDims` 里 append 到同一个 list 的尾部，同序）。
            ctx.scan
                .warnings
                .iter()
                .map(|(f, l, m)| (Cow::Owned(f.clone()), *l, Cow::Owned(m.clone())))
                .chain(
                    fold_warnings
                        .iter()
                        .map(|(f, l, m)| (Cow::Owned(f.clone()), *l, Cow::Owned(m.clone()))),
                )
                .collect(),
        ),
        param_defaults,
        method_types,
        tail_after_end: Cow::Owned(tail_after_end),
    };
    let out = crate::meta_gen::generate(&model, Some(ctx.program_sha256))?;
    tm.lap("gen");
    tm.report();
    Ok(out)
}
// ---------------------------------------------------------------------------
// 语料扫描（global-dims / load-warnings / 标签行 / ERH 常量声明）
// ---------------------------------------------------------------------------

#[derive(Default, Clone, serde::Serialize, serde::Deserialize, Debug)]
struct LabelMeta {
    name: String,
    /// 标签行原文（逻辑行内容，已剥 BOM/行首空白）。
    raw: String,
    params: Vec<String>,
    /// 与 `params` 对齐：标签行里该位 `= <字面量>` 的 0 基列号。
    default_cols: Vec<Option<i32>>,
    /// 与 `params` 对齐：标签行里该位 `=` 之后的原文 token。
    default_tokens: Vec<Option<String>>,
    dim_lines: Vec<String>,
    local_size: Option<String>,
    locals_size: Option<String>,
    float_local_size: Option<String>,
    single: bool,
}

#[derive(serde::Serialize, serde::Deserialize, Clone, Debug)]
struct DimDecl {
    name: String,
    is_str: bool,
    keywords: Vec<String>,
    /// 维长原文（第一个顶层逗号之后的各段）。
    dims: Vec<String>,
    initializer: Option<String>,
}

struct Scan {
    global_dims: Vec<(String, i64, String)>,
    warnings: Vec<(String, i64, String)>,
    labels: HashMap<usize, LabelMeta>,
    dim_decls: Vec<DimDecl>,
}

struct CorpusFile {
    path: PathBuf,
    rel: String,
    is_erh: bool,
}

/// PERF-13 候选 2（2026-12-09）：`scan_corpus` 的**单文件产物**。
///
/// 这一遍是第四遍全量语料（重解析每个文件的逻辑行，只取 `#DIM` 声明 / 标签元数据 /
/// 警告），全量实测 1.14–1.39 s（负载高时到 4.0 s）。产物完全由「文件字节 + 词法器配置 +
/// 宏表 + 重命名表」决定 ⇒ 按 `rel + sha` 做内容寻址缓存，环境三表进了键，单文件改动只作废
/// 该文件。`labels` 存**文件内 unit 序**（不是全局 uidx），合并期再换算，这样文件之间的
/// 装载序变化（新增/删除别的文件）也不会让本文件的条目失效。
#[derive(serde::Serialize, serde::Deserialize, Default, Clone)]
struct FilePart {
    global_dims: Vec<(String, i64, String)>,
    warnings: Vec<(String, i64, String)>,
    /// `(文件内 unit 序, 标签元数据)`；合并期用 `by_rel[rel][pos]` 换算回 uidx。
    labels: Vec<(usize, LabelMeta)>,
    dim_decls: Vec<DimDecl>,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct ScanBlob {
    format: String,
    entries: Vec<(String, String, FilePart)>,
}

/// 写盘用的借用版（避免为落盘把整份条目克隆一遍）。
#[derive(serde::Serialize)]
struct ScanBlobRef<'a> {
    format: &'a str,
    entries: &'a [(String, String, FilePart)],
}

/// `meta-scan-v2` 缓存：`rel → (sha, FilePart)`。
struct ScanCache {
    path: PathBuf,
    map: HashMap<String, (String, FilePart)>,
}

impl ScanCache {
    fn load(dir: &Path, key: &str) -> Option<ScanCache> {
        let path = dir.join("meta-scan").join(format!("{key}.bin"));
        let bytes = std::fs::read(&path).ok()?;
        let blob: ScanBlob = bincode::deserialize(&bytes).ok()?;
        if blob.format != "meta-scan-v2" {
            return None;
        }
        let mut map = HashMap::with_capacity(blob.entries.len());
        for (rel, sha, part) in blob.entries {
            map.insert(rel, (sha, part));
        }
        Some(ScanCache { path, map })
    }

    fn get(&self, rel: &str, sha: &str) -> Option<&FilePart> {
        let (s, part) = self.map.get(rel)?;
        if s != sha {
            return None;
        }
        Some(part)
    }

    fn store(&self, entries: &[(String, String, FilePart)]) {
        let blob = ScanBlobRef {
            format: "meta-scan-v2",
            entries,
        };
        let Ok(bytes) = bincode::serialize(&blob) else {
            return;
        };
        if let Some(dir) = self.path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let tmp = self.path.with_extension("bin.tmp");
        if std::fs::write(&tmp, &bytes).is_err() {
            return;
        }
        let _ = std::fs::remove_file(&self.path);
        let _ = std::fs::rename(&tmp, &self.path);
    }
}

fn scan_corpus(
    erb_root: &Path,
    units: &[Unit],
    _sig_keys: &[Option<String>],
    game_root: &Path,
    macros: &BTreeMap<String, String>,
    funcs: &crate::stmt::FunctionTables,
) -> Result<Scan, String> {
    let mut tm = crate::timing::Timing::from_env("meta-scan");
    let files = list_corpus_files(erb_root)?;
    let mut by_rel: HashMap<&str, Vec<usize>> = HashMap::new();
    for (uidx, u) in units.iter().enumerate() {
        by_rel.entry(u.file.as_str()).or_default().push(uidx);
    }

    let (flags, _) = crate::config::SystemLexerFlags::from_game_root(game_root);
    let cfg = crate::lexer::LexerConfig::from_system(flags);
    let macro_names: Vec<String> = macros.keys().map(|k| k.to_uppercase()).collect();
    // `[[置換名]]` 在**读行层**替换（`LogicalLineReader.kt:196-212` useRename 分支，
    // 表 = `CSV/_Rename.csv`，键长降序，与 `family.rs::load_rename_dic` 同源）。
    // 语料实况 `#DIM 竹林住人组 = [[鈴仙]], …`：不替换则私有 #DIM 初值整体折不出
    // （基线是替换后再折叠的 `52,61,…`）。
    let rename = crate::family::load_rename_dic(erb_root);

    // PERF-13 候选 2：本遍产物的内容寻址缓存（键 = 词法器配置 + 宏表 + 重命名表，
    // 条目按 `rel + sha`）。键或 sha 对不上就退回原逻辑重扫该文件。
    let scan_cache = {
        let cache_on = std::env::var("ERBCC_META_SCAN_CACHE").map_or(true, |v| v != "0");
        let root = absolutize(erb_root);
        if cache_on && crate::corpus_cache::root_matches(&root) {
            let mut g = String::with_capacity(1 << 16);
            g.push_str("meta-scan-key-v2\0");
            g.push_str(&format!("{cfg:?}\0"));
            for n in &macro_names {
                g.push_str(n);
                g.push('\0');
            }
            for (k, v) in &rename {
                g.push_str(k);
                g.push('=');
                g.push_str(v);
                g.push('\0');
            }
            let key = crate::types::sha256_hex(g.as_bytes());
            let dir = crate::corpus_cache::cache_dir(&root);
            ScanCache::load(&dir, &key).unwrap_or(ScanCache {
                path: dir.join("meta-scan").join(format!("{key}.bin")),
                map: HashMap::new(),
            })
        } else {
            ScanCache {
                path: PathBuf::new(),
                map: HashMap::new(),
            }
        }
    };
    let shas: HashMap<&str, &str> = crate::corpus_cache::entries()
        .iter()
        .map(|e| (e.rel.as_str(), e.sha256.as_str()))
        .collect();
    tm.lap("scan-cache-load");

    // PERF-12/13 极端优化（2026-12-07）：第 4 遍全量扫改为**按文件并行**。
    //
    // 旧实现串行对全部 `.erb`/`.erh` 做 `std::fs::read` + `read_all_lines` +
    // `LogicalLineReader` 逐逻辑行解析，实测 19,675 ms（`meta` 段全量第二大单点）。
    // 每文件产物是四个**只追加**容器（global_dims / warnings / dim_decls 追加，
    // labels 按 uidx 唯一插入）且互不依赖 ⇒ 按 `files` 下标并行、主线程按同序
    // extend 合并，结果与串行逐字节等价（`files` 已按绝对路径 String 序排好）。
    // 未命中计数：全命中时不重写 20 MB blob（写盘 0.3–0.4 s 白白浪费）。
    let scan_misses = std::sync::atomic::AtomicUsize::new(0);
    let per_file = {
        let by_rel = &by_rel;
        let cfg = &cfg;
        let macro_names = &macro_names;
        let rename = &rename;
        let scan_cache = &scan_cache;
        let shas = &shas;
        let misses = &scan_misses;
        let funcs = &funcs;
        crate::pipeline::map_preserving_order(
            &files,
            crate::pipeline::default_jobs(),
            |_| (),
            move |_i, file| -> Result<FilePart, String> {
                if let Some(sha) = shas.get(file.rel.as_str()) {
                    if let Some(part) = scan_cache.get(&file.rel, sha) {
                        return Ok(part.clone());
                    }
                }
                misses.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                let mut part = FilePart::default();
                let Some(bytes) = crate::corpus_cache::read_cow(&file.path).ok() else {
                    return Ok(part);
                };
                let physical = crate::logical::read_all_lines(&bytes);
                let mut reader = crate::logical::LogicalLineReader::with_config(
                    physical,
                    &file.rel,
                    (*cfg).clone(),
                    (*macro_names).clone(),
                );

                let mut first_label = false;
                let mut labels_in_file: Vec<PendingLabel> = Vec::new();
                let mut in_header = false;
        loop {
            let ll = match reader.read_logical_line() {
                Ok(Some(l)) => l,
                Ok(None) => break,
                Err(_) => break,
            };
            let i = ll.line_no as i64;
            let content = apply_rename(ll.content, &rename);
            match ll.kind {
                crate::lexer::LineKind::FunctionLabel => {
                    first_label = true;
                    labels_in_file.push(PendingLabel {
                        line_no: ll.line_no,
                        content,
                        pragmas: Vec::new(),
                    });
                    in_header = true;
                }
                crate::lexer::LineKind::Sharp => {
                    if !first_label {
                        let kw = sharp_keyword(&content);
                        if is_dim_keyword(&kw) {
                            if file.is_erh {
                                part.global_dims
                                    .push((file.rel.clone(), i, content.trim().to_string()));
                            } else {
                                let raw_trim = content.trim();
                                let msg = format!(
                                    "{ERB_FUNCTION_DIM_REASON}：{raw_trim}（{}:{}）",
                                    file.rel,
                                    i + 1
                                );
                                // Kotlin 侧预扫描告警行号统一 +1 折 1 基（CorpusCompile.kt:590）。
                                part.warnings.push((file.rel.clone(), i + 1, msg));
                            }
                        }
                    } else if in_header {
                        if let Some(last) = labels_in_file.last_mut() {
                            last.pragmas.push(content.clone());
                        }
                    }
                    if file.is_erh {
                        if let Some(d) = parse_dim_decl(&content) {
                            part.dim_decls.push(d);
                        }
                    }
                }
                _ => {
                    in_header = false;
                    // SP_INPUTS 系「参数过多」（`ArgumentParser.cs:1131-1172` SP_INPUTS
                    // builder：首串项之后 `list.Count > 1` 即 `TooManyArg` warn level 1；
                    // Kotlin 侧经 `ArgBuilders.tooMany` → `parser.warnings` →
                    // `CorpusCompile.kt:976` 折成 `LoadWarning(rel, stmt.line + 1, …)`，
                    // 文案 = `{码名}命令:参数过多`（`LangText.kt:142` + CMP-60 argPrefix）。
                    // 判据 = 顶层逗号数 ≥ 2（总实参 ≥ 3）；码是否 SP_INPUTS 按
                    // `funcodes.tsv` 的 ArgType 单源查表（code 19/90/103/105）。
                    let first = content.trim_start();
                    let name_len = first
                        .find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
                        .unwrap_or(first.len());
                    if name_len > 0 {
                        let code = &first[..name_len];
                        if let Some(row) = funcs.code_by_name(code) {
                            if row.arg_type == "SP_INPUTS" && top_level_comma_count(first) >= 2 {
                                part.warnings.push((
                                    file.rel.clone(),
                                    i + 1,
                                    format!("{code}命令:参数过多"),
                                ));
                            }
                        }
                    }
                }
            }
        }

        if let Some(uids) = by_rel.get(file.rel.as_str()) {
            for (pos, &uidx) in uids.iter().enumerate() {
                if let Some(lm) = find_label_meta(&labels_in_file, &units[uidx]) {
                    part.labels.push((pos, lm));
                }
            }
        }
                Ok(part)
            },
        )?
    };
    tm.lap("scan-parse");

    let mut scan = Scan {
        global_dims: Vec::new(),
        warnings: Vec::new(),
        labels: HashMap::new(),
        dim_decls: Vec::new(),
    };
    let mut store: Vec<(String, String, FilePart)> = Vec::with_capacity(files.len());
    for (part, file) in per_file.into_iter().zip(files.iter()) {
        let sha = shas
            .get(file.rel.as_str())
            .map(|s| s.to_string())
            .unwrap_or_default();
        store.push((file.rel.clone(), sha, part));
    }
    // 先落盘（`store` 只序列化借用，之后条目仍可消费）；缺 sha 的条目不写（下次也校验不了）。
    if scan_misses.load(std::sync::atomic::Ordering::Relaxed) > 0
        && !scan_cache.path.as_os_str().is_empty()
        && !store.iter().any(|e| e.1.is_empty())
    {
        scan_cache.store(&store);
    }
    tm.lap("scan-store");
    for (rel, _, mut part) in store {
        scan.global_dims.extend(std::mem::take(&mut part.global_dims));
        scan.warnings.extend(std::mem::take(&mut part.warnings));
        scan.dim_decls.extend(std::mem::take(&mut part.dim_decls));
        // `labels` 从文件内序换算回 uidx（`by_rel` 按装载序建表）。
        if let Some(uids) = by_rel.get(rel.as_str()) {
            for (pos, lm) in std::mem::take(&mut part.labels) {
                if let Some(&uidx) = uids.get(pos) {
                    scan.labels.insert(uidx, lm);
                }
            }
        }
    }
    tm.lap("scan-merge");
    tm.report();
    Ok(scan)
}

/// 同名非事件函数重复定义的归因表（`Symbols.kt:714-732` 的 `duplicateFunctionWarnings`）。
///
/// 输入 `rows` = 各 `@标签` 定义 `(装载序, 文件下标, 文件内出现序, 名, 行号 1 基, 事件位)`，
/// `rels` = 文件下标 → 相对路径。返回 `(本条文件, 本条行号, 文案)`，按「被遮蔽定义」的
/// 装载序输出。
///
/// 三条口径（照抄 Kotlin，别改）：
/// 1. **参照首定义** —— `group.drop(1)` 逐条告警，文案援引 `group.first()`；
/// 2. **事件函数不告警** —— 同名事件全进桶按 `_CALL` 序执行，不是覆盖关系；
/// 3. **告警挂在后到的那条定义上** —— 判据是装载序，不是文件路径序（见调用点注释）。
fn duplicate_def_warnings(
    mut rows: Vec<(usize, usize, usize, String, i64, bool)>,
    rels: &[String],
) -> Vec<(String, i64, String)> {
    // 装载序即 `defIndex` 序；同 rank 只在「该文件没有任何 unit」时出现，用路径/文件内序
    // 兜底成确定序（绝不退化为无序，否则告警顺序随 HashMap 抖动）。
    rows.sort_by(|a, b| {
        a.0.cmp(&b.0)
            .then_with(|| rels[a.1].cmp(&rels[b.1]))
            .then_with(|| a.2.cmp(&b.2))
    });
    let mut first_def: HashMap<String, (usize, i64)> = HashMap::new();
    let mut out: Vec<(String, i64, String)> = Vec::new();
    for (_, ridx, _, name, line1, is_event) in rows {
        let key = name.to_uppercase();
        match first_def.get(&key) {
            Some(&(fidx, fline)) => {
                if !is_event {
                    out.push((
                        rels[ridx].clone(),
                        line1,
                        format!("函数\"@{name}\"已经被定义过({}的{fline}行)", rels[fidx]),
                    ));
                }
            }
            None => {
                first_def.insert(key, (ridx, line1));
            }
        }
    }
    out
}

struct PendingLabel {
    line_no: i32,
    content: String,
    pragmas: Vec<String>,
}

fn list_corpus_files(erb_root: &Path) -> Result<Vec<CorpusFile>, String> {
    let root = absolutize(erb_root);
    // PERF-13 第三轮（2026-12-08）：语料缓存已覆盖该根时，条目表就是「整棵树的
    // `.erb`/`.erh` 清单」（建表期走过多一遍目录、按绝对路径码元序排好）；
    // 这里再免掉一遍 `read_dir` + 逐条 `file_type`（本机实测量级 0.2–0.5 s）。
    // 缓存未命中/根不匹配时仍走原遍历，行为不变。
    if crate::corpus_cache::root_matches(&root) {
        let mut out: Vec<CorpusFile> = crate::corpus_cache::entries()
            .iter()
            .map(|e| {
                let lower = e.rel.to_ascii_lowercase();
                CorpusFile {
                    path: root.join(&e.rel),
                    rel: e.rel.clone(),
                    is_erh: lower.ends_with(".erh"),
                }
            })
            .collect();
        out.sort_by(|a, b| a.path.to_string_lossy().cmp(&b.path.to_string_lossy()));
        return Ok(out);
    }
    let mut out: Vec<CorpusFile> = Vec::new();
    let mut stack = vec![root.clone()];
    while let Some(dir) = stack.pop() {
        let entries = std::fs::read_dir(&dir)
            .map_err(|e| format!("读目录 {} 失败: {e}", dir.display()))?;
        for entry in entries {
            let entry = entry.map_err(|e| format!("读目录项失败: {e}"))?;
            let path = entry.path();
            let ft = entry.file_type().map_err(|e| format!("stat 失败: {e}"))?;
            if ft.is_dir() {
                stack.push(path);
            } else if ft.is_file() {
                let name = entry.file_name().to_string_lossy().to_string();
                let lower = name.to_ascii_lowercase();
                if !(lower.ends_with(".erb") || lower.ends_with(".erh")) {
                    continue;
                }
                let rel = rel_of(&root, &path);
                let is_erh = lower.ends_with(".erh");
                out.push(CorpusFile { path, rel, is_erh });
            }
        }
    }
    // Kotlin `sortedBy { it.toString() }`：绝对路径的 String 序。
    out.sort_by(|a, b| a.path.to_string_lossy().cmp(&b.path.to_string_lossy()));
    Ok(out)
}

fn absolutize(p: &Path) -> PathBuf {
    let abs = if p.is_absolute() {
        p.to_path_buf()
    } else {
        std::env::current_dir()
            .map(|c| c.join(p))
            .unwrap_or_else(|_| p.to_path_buf())
    };
    let mut out = PathBuf::new();
    for c in abs.components() {
        match c {
            Component::CurDir => {}
            Component::ParentDir => {
                out.pop();
            }
            other => out.push(other.as_os_str()),
        }
    }
    out
}

fn rel_of(root: &Path, path: &Path) -> String {
    let rel = path.strip_prefix(root).unwrap_or(path);
    rel.components()
        .map(|c| c.as_os_str().to_string_lossy().to_string())
        .collect::<Vec<_>>()
        .join("/")
}

fn sharp_keyword(t: &str) -> String {
    let rest = t.trim_start_matches('#');
    rest.chars()
        .take_while(|c| c.is_ascii_alphanumeric() || *c == '_')
        .collect::<String>()
        .to_uppercase()
}

fn is_dim_keyword(kw: &str) -> bool {
    matches!(kw, "DIM" | "DIMS" | "DIMF")
}

/// `Symbols.IDENT_TERMINATORS`（`core/lexer/LexicalAnalyzer.kt:39-40`）：标签名遇其即止。
///
/// 与 Kotlin 同一张表（含 `;` 注释起符、`.+-*/%=!<>|&^~?#)}],:({[` 等）。
fn is_label_sep(c: char) -> bool {
    matches!(
        c,
        ' ' | '\u{3000}'
            | '.'
            | '+'
            | '-'
            | '*'
            | '/'
            | '%'
            | '='
            | '!'
            | '<'
            | '>'
            | '|'
            | '&'
            | '^'
            | '~'
            | '?'
            | '#'
            | ')'
            | '}'
            | ']'
            | ','
            | ':'
            | '('
            | '{'
            | '['
            | '$'
            | '\\'
            | '\''
            | '"'
            | '@'
            | ';'
            | '\t'
    )
}

fn find_label_meta(labels: &[PendingLabel], u: &Unit) -> Option<LabelMeta> {
    let name_of = |content: &str| -> String {
        let t = content.trim_start_matches('\u{feff}').trim_start();
        let rest = t.strip_prefix('@').unwrap_or(t);
        rest.chars().take_while(|c| !is_label_sep(*c)).collect()
    };
    let matches = |p: &PendingLabel| name_of(&p.content).eq_ignore_ascii_case(&u.name);
    let mut found: Option<&PendingLabel> = labels
        .iter()
        .find(|p| p.line_no == u.line && matches(p));
    if found.is_none() {
        let lo = u.line.saturating_sub(10);
        let hi = u.line.saturating_add(10);
        found = labels
            .iter()
            .find(|p| p.line_no >= lo && p.line_no <= hi && matches(p));
    }
    let p = found?;
    let label = &p.content;
    let name = name_of(label);
    let params = crate::rustcompile::parse_label_param_names(label);
    let default_cols = label_default_cols(label, params.len());
    let default_tokens = label_default_tokens(label, params.len());

    let mut lm = LabelMeta {
        name,
        raw: label.clone(),
        params,
        default_cols,
        default_tokens,
        ..Default::default()
    };
    // 标签行的头部 `#` 行（读取器已按逻辑行合并 `{}` 块）。
    for l in &p.pragmas {
        let tt = l.as_str();
        let kw = sharp_keyword(tt);
        match kw.as_str() {
            "DIM" | "DIMS" | "DIMF" => lm.dim_lines.push(tt.trim().to_string()),
            "LOCALSIZE" => lm.local_size = Some(after_keyword(tt)),
            "LOCALSSIZE" => lm.locals_size = Some(after_keyword(tt)),
            "LOCALFSIZE" => lm.float_local_size = Some(after_keyword(tt)),
            "SINGLE" => lm.single = true,
            _ => {}
        }
    }
    Some(lm)
}

/// 标签行里逐位缺省实参字面量的列号（Kotlin `IntLiteral.col` 口径：0 基字符位）。
fn label_default_cols(label: &str, count: usize) -> Vec<Option<i32>> {
    let mut out = vec![None; count];
    let t = label.trim_start_matches('\u{feff}');
    let Some(rest) = t.trim_start().strip_prefix('@') else {
        return out;
    };
    let name_len = rest
        .char_indices()
        .find(|(_, c)| is_label_sep(*c))
        .map(|(i, _)| i)
        .unwrap_or(rest.len());
    let after = &rest[name_len..];
    let trimmed = after.trim_start();
    let (body, body_off) = if let Some(r) = trimmed.strip_prefix('(') {
        let inner = balanced_inner(r);
        let start = t.len() - after.len() + (after.len() - trimmed.len()) + 1;
        (inner, start)
    } else if let Some(r) = trimmed.strip_prefix(',') {
        let start = t.len() - after.len() + (after.len() - trimmed.len()) + 1;
        (r.to_string(), start)
    } else {
        return out;
    };
    let body_prefix_chars = t[..body_off.min(t.len())].chars().count();
    // 分段序 = 形参位。
    for (i, (seg, seg_char_idx)) in split_segments(&body).into_iter().enumerate() {
        if i >= count {
            break;
        }
        if let Some(rel) = find_top_level_eq(&seg) {
            let after_eq = &seg[rel + 1..];
            let ws = after_eq.len() - after_eq.trim_start().len();
            let literal = after_eq.trim_start();
            // 负文字面量在 Kotlin 里是「一元负号折叠出的 IntLiteral」，位置恒 -1/-1。
            if !literal.is_empty() && !literal.starts_with('-') {
                let mut col = body_prefix_chars
                    + body[..seg_char_idx.min(body.len())].chars().count()
                    + seg[..rel].chars().count()
                    + 1
                    + after_eq[..ws].chars().count();
                // Kotlin `StrLiteral.col` 指向开引号之后的首字符（`IntLiteral` 指首字符）。
                if literal.starts_with('"') {
                    col += 1;
                }
                out[i] = Some(col as i32);
            }
        }
    }
    out
}

/// 顶层逗号分段 + 段起点字节偏移。
fn split_segments(body: &str) -> Vec<(String, usize)> {
    let mut out = Vec::new();
    let mut start = 0usize;
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for (i, c) in body.char_indices() {
        if let Some(q) = quote {
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => quote = Some(c),
            '(' | '[' | '{' => depth += 1,
            ')' | ']' | '}' => depth -= 1,
            ',' if depth == 0 => {
                out.push((body[start..i].to_string(), start));
                start = i + 1;
            }
            _ => {}
        }
        prev = c;
    }
    if !body[start..].trim().is_empty() {
        out.push((body[start..].to_string(), start));
    }
    out
}

fn find_top_level_eq(seg: &str) -> Option<usize> {
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for (i, c) in seg.char_indices() {
        if let Some(q) = quote {
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => quote = Some(c),
            '(' | '[' | '{' => depth += 1,
            ')' | ']' | '}' => depth -= 1,
            '=' if depth == 0 => return Some(i),
            _ => {}
        }
        prev = c;
    }
    None
}

fn balanced_inner(s: &str) -> String {
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for (i, c) in s.char_indices() {
        if let Some(q) = quote {
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => quote = Some(c),
            '(' | '[' | '{' => depth += 1,
            ')' | ']' | '}' => {
                if depth == 0 {
                    return s[..i].to_string();
                }
                depth -= 1;
            }
            _ => {}
        }
        prev = c;
    }
    s.to_string()
}

/// 标签行逐位缺省实参的原文 token（与 `params` 对齐）。
fn label_default_tokens(label: &str, count: usize) -> Vec<Option<String>> {
    let mut out = vec![None; count];
    let body = label_inner_body(label);
    let Some(body) = body else { return out };
    for (i, (seg, _)) in split_segments(&body).into_iter().enumerate() {
        if i >= count {
            break;
        }
        if let Some(rel) = find_top_level_eq(&seg) {
            let lit = seg[rel + 1..].trim();
            if !lit.is_empty() {
                out[i] = Some(lit.to_string());
            }
        }
    }
    out
}

fn label_inner_body(label: &str) -> Option<String> {
    let t = label.trim_start_matches('\u{feff}').trim_start();
    let rest = t.strip_prefix('@').unwrap_or(t);
    let name_len = rest
        .char_indices()
        .find(|(_, c)| is_label_sep(*c))
        .map(|(i, _)| i)
        .unwrap_or(rest.len());
    let after = &rest[name_len..];
    let trimmed = after.trim_start();
    if let Some(r) = trimmed.strip_prefix('(') {
        return Some(balanced_inner(r));
    }
    if let Some(r) = trimmed.strip_prefix(',') {
        return Some(r.to_string());
    }
    None
}

enum DefVal {
    Int(i64, Option<i32>),
    Str(String, Option<i32>),
    Float(f64),
}

/// 裸标识符（`IDENT_TERMINATORS` 之外无任何字符）。
fn is_bare_ident(t: &str) -> bool {
    !t.is_empty()
        && (t.chars().next().map(|c| c.is_alphabetic() || c == '_').unwrap_or(false))
        && t.chars().all(|c| c.is_alphanumeric() || c == '_' || c as u32 > 0x2000)
}

/// 宏表查找（先原文，再大小写不敏感；`#DEFINE` 的键按书写原样存）。
fn lookup_macro(macros: &BTreeMap<String, String>, name: &str) -> Option<String> {
    if let Some(v) = macros.get(name) {
        return Some(v.clone());
    }
    macros
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(name))
        .map(|(_, v)| v.clone())
}
/// 解析一位形参缺省值：字面量/标识符常量（Kotlin `ParamDefault` 的 LITERAL 口径）。
fn default_value(
    u: &Unit,
    i: usize,
    lm: Option<&LabelMeta>,
    consts: &BTreeMap<String, i64>,
    macros: &BTreeMap<String, String>,
    _line: i32,
) -> Option<DefVal> {
    if let Some(lm) = lm {
        if let Some(Some(tok)) = lm.default_tokens.get(i) {
            let t = tok.trim();
            if let Some((text, _)) = quoted_literal(t) {
                return Some(DefVal::Str(text, lm.default_cols.get(i).copied().flatten()));
            }
            // `#DEFINE` 宏名**先于** `consts` 折叠：`size_consts` 把宏也并进了 consts 表
            // （`meta_build.rs:134`），照旧走 `eval_int` 会拿到 `(int v -1 -1)`，而 Kotlin 在
            // 词法层展开成 `Tok.Num`（位置 = 标签行、列 0）⇒ `(int v <line> 0)`。
            if is_bare_ident(t) {
                if let Some(body) = lookup_macro(macros, t) {
                    let b = body.trim();
                    if is_plain_num(b) {
                        if let Some(v) = eval_int(b, &BTreeMap::new()) {
                            return Some(DefVal::Int(v, Some(0)));
                        }
                    }
                    if let Some((text, _)) = quoted_literal(b) {
                        return Some(DefVal::Str(text, Some(0)));
                    }
                }
            }
            // `#DEFINE` 宏之外的常量名 / 表达式：按原判据折。
            if let Some(v) = eval_int(t, consts) {
                if is_plain_num(t) {
                    return Some(DefVal::Int(v, lm.default_cols.get(i).copied().flatten()));
                }
                return Some(DefVal::Int(v, None));
            }

            let key = t.to_uppercase();
            if let Some(v) = consts.get(&key) {
                return Some(DefVal::Int(*v, None));
            }
            // 不可折的表达式 = 非字面量。
            return None;
        }
    }
    // 标签行不可用时退回 `Unit.defaults`（只认字面量三元组）。
    match u.defaults.get(i).and_then(|d| d.as_ref()) {
        Some(Expr::IntLiteral(v, _, c)) => {
            Some(DefVal::Int(*v, if *c >= 0 { Some(*c) } else { None }))
        }
        Some(Expr::StrLiteral(s, _, c)) => {
            Some(DefVal::Str(s.clone(), if *c >= 0 { Some(*c) } else { None }))
        }
        Some(Expr::FloatLiteral(v, _, _)) => Some(DefVal::Float(*v)),
        _ => None,
    }
}

fn default_atom(
    u: &Unit,
    i: usize,
    _d: &Option<Expr>,
    lm: Option<&LabelMeta>,
    consts: &BTreeMap<String, i64>,
    macros: &BTreeMap<String, String>,
    line: i32,
) -> String {
    match default_value(u, i, lm, consts, macros, line) {
        None => "-".to_string(),
        Some(DefVal::Int(v, Some(c))) => format!("(int {v} {line} {c})"),
        Some(DefVal::Int(v, None)) => format!("(int {v} -1 -1)"),
        Some(DefVal::Str(s, Some(c))) => {
            format!("(str {} {line} {c})", crate::meta_gen::quote(&s))
        }
        Some(DefVal::Str(s, None)) => {
            format!("(str {} -1 -1)", crate::meta_gen::quote(&s))
        }
        Some(DefVal::Float(v)) => format!(
            "(float {} -1 -1)",
            crate::java_float::java_double_to_string(v)
        ),
    }
}

fn default_kotlin(
    u: &Unit,
    i: usize,
    lm: Option<&LabelMeta>,
    consts: &BTreeMap<String, i64>,
    macros: &BTreeMap<String, String>,
    line: i32,
) -> Option<String> {
    match default_value(u, i, lm, consts, macros, line)? {
        DefVal::Int(v, Some(c)) => Some(format!("IntLiteral(value={v}, line={line}, col={c})")),
        DefVal::Int(v, None) => Some(format!("IntLiteral(value={v}, line=-1, col=-1)")),
        DefVal::Str(s, Some(c)) => Some(format!("StrLiteral(value={s}, line={line}, col={c})")),
        DefVal::Str(s, None) => Some(format!("StrLiteral(value={s}, line=-1, col=-1)")),
        DefVal::Float(v) => Some(format!(
            "FloatLiteral(value={}, line=-1, col=-1)",
            crate::java_float::java_double_to_string(v)
        )),
    }
}

/// 纯数字字面量（十进制 / `0x` / `0b`，无符号无运算）：Kotlin `Tok.Num` 一支
/// **保留解析位置**（`FREEBAR` 的 `0xFFFFFF` 基线是 `(int 16777215 373 78)`，
/// 曾被按「非十进制」退化成 -1/-1）；一元负号/波浪号折叠出的字面量位置恒 -1/-1。
fn is_plain_num(t: &str) -> bool {
    let b = t.as_bytes();
    if b.is_empty() {
        return false;
    }
    if b.len() >= 3 && (t.starts_with("0x") || t.starts_with("0X")) {
        return t[2..].chars().all(|c| c.is_ascii_hexdigit());
    }
    if b.len() >= 3 && (t.starts_with("0b") || t.starts_with("0B")) {
        return t[2..].chars().all(|c| c == '0' || c == '1');
    }
    t.chars().all(|c| c.is_ascii_digit())
}

fn quoted_literal(t: &str) -> Option<(String, usize)> {
    if !t.starts_with('"') {
        return None;
    }
    let s = parse_str_literal(t)?;
    Some((s, 0))
}

/// `countTypedArgs`（`Symbols.kt:1724-1780`）：仅当标签名后有 `(` 时生效。
fn count_typed_args(label: &str) -> Option<(usize, usize)> {
    let t = label.trim_start_matches('\u{feff}').trim_start();
    let rest = t.strip_prefix('@').unwrap_or(t);
    let name_len = rest
        .char_indices()
        .find(|(_, c)| is_label_sep(*c))
        .map(|(i, _)| i)
        .unwrap_or(rest.len());
    let after = &rest[name_len..];
    let inner = after.trim_start().strip_prefix('(')?;
    let inner = balanced_inner(inner);
    let mut ints = 0usize;
    let mut strs = 0usize;
    for (seg, _) in split_segments(&inner) {
        let mut s = seg.trim();
        // 段首可能是日文形参名（3 字节/字）：不能用 `s[..4]` 直接切字节，
        // 全量语料 `表示形式` 这类段会在第 4 字节中间 panic（char boundary）。
        if let Some(head) = s.get(..4) {
            if head.eq_ignore_ascii_case("REF ") {
                s = s[4..].trim_start();
            }
        }
        let name: String = s
            .chars()
            .take_while(|c| !matches!(c, ' ' | '(' | '=' | ',' | ':'))
            .collect();
        let is_str = if name.ends_with('$') {
            true
        } else if name.eq_ignore_ascii_case("ARGS") {
            true
        } else if name.eq_ignore_ascii_case("ARG") {
            false
        } else if let Some(eq) = find_top_level_eq(&seg) {
            seg[eq + 1..].trim_start().starts_with('"')
        } else {
            false
        };
        if is_str {
            strs += 1;
        } else {
            ints += 1;
        }
    }
    Some((ints, strs))
}

fn after_keyword(t: &str) -> String {
    let rest = t.trim_start_matches('#');
    let mid = rest
        .find(|c: char| c.is_whitespace())
        .map(|i| &rest[i..])
        .unwrap_or("");
    strip_comment(mid).trim().to_string()
}

// ---------------------------------------------------------------------------
// `#DIM` 声明切分
// ---------------------------------------------------------------------------

fn strip_comment(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for c in s.chars() {
        if let Some(q) = quote {
            out.push(c);
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => {
                quote = Some(c);
                out.push(c);
            }
            ';' => break,
            _ => out.push(c),
        }
        prev = c;
    }
    out
}

/// `LogicalLineReader.kt:203-207` 的 useRename 替换：键 = `[[原名]]` 全串。
/// 表已按键长降序（`family.rs::load_rename_dic`），逐键全量替换。
fn apply_rename(mut s: String, dic: &[(String, String)]) -> String {
    if !s.contains("[[") {
        return s;
    }
    for (k, v) in dic {
        if s.contains(k.as_str()) {
            s = s.replace(k.as_str(), v.as_str());
        }
    }
    s
}

fn top_level_commas(body: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for c in body.chars() {
        if let Some(q) = quote {
            cur.push(c);
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => {
                quote = Some(c);
                cur.push(c);
            }
            '(' | '[' | '{' => {
                depth += 1;
                cur.push(c);
            }
            ')' | ']' | '}' => {
                depth -= 1;
                cur.push(c);
            }
            ',' if depth == 0 => out.push(std::mem::take(&mut cur)),
            _ => cur.push(c),
        }
        prev = c;
    }
    if !cur.trim().is_empty() {
        out.push(cur);
    }
    out
}

/// 顶层逗号个数（引号/括号内不算；全角字符不会误判）。
fn count_top_level_commas(body: &str) -> usize {
    let mut n = 0usize;
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for c in body.chars() {
        if let Some(q) = quote {
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => quote = Some(c),
            '(' | '[' | '{' => depth += 1,
            ')' | ']' | '}' => depth -= 1,
            ',' if depth == 0 => n += 1,
            _ => {}
        }
        prev = c;
    }
    n
}

fn split_assignment(body: &str) -> (&str, Option<&str>) {
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for (i, c) in body.char_indices() {
        if let Some(q) = quote {
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => quote = Some(c),
            '(' | '[' | '{' => depth += 1,
            ')' | ']' | '}' => depth -= 1,
            '=' if depth == 0 => {
                return (body[..i].trim(), Some(body[i + 1..].trim()));
            }
            _ => {}
        }
        prev = c;
    }
    (body.trim(), None)
}

fn parse_dim_decl(raw: &str) -> Option<DimDecl> {
    let t = raw.trim_start_matches('\u{feff}').trim_start();
    let t = strip_comment(t);
    let rest = t.trim_start().strip_prefix('#')?.trim_start();
    let mut it = rest.splitn(2, |c: char| c.is_whitespace());
    let kw = it.next()?.to_uppercase();
    if !is_dim_keyword(&kw) {
        return None;
    }
    let body = it.next().unwrap_or("").trim();
    let (left, init) = split_assignment(body);
    let segs = top_level_commas(left);
    let head = segs.first().map(|s| s.as_str()).unwrap_or("");
    let mut words: Vec<String> = head.split_whitespace().map(|w| w.to_string()).collect();
    if words.is_empty() {
        return None;
    }
    let name = words.pop().unwrap();
    let keywords = words.into_iter().map(|w| w.to_uppercase()).collect();
    let dims = segs.iter().skip(1).map(|s| s.trim().to_string()).collect();
    Some(DimDecl {
        name,
        is_str: kw == "DIMS",
        keywords,
        dims,
        initializer: init.map(|s| s.to_string()),
    })
}

#[derive(Clone)]
struct PrivateDim {
    name: String,
    is_str: bool,
    is_const: bool,
    is_ref: bool,
    is_global: bool,
    is_savedata: bool,
    is_chara: bool,
    is_static: bool,
    is_float: bool,
    dims: Vec<i64>,
    defaults_int: Option<Vec<i64>>,
    defaults_str: Option<Vec<String>>,
}

/// `DimFunctionFolders.pureStatic`（`CorpusCompile.kt:1151`）的数据面：
/// 变量尺寸快照（`DimVarSizes.systemSnapshot` + 用户全局 `#DIM` 并入，
/// `mergeGlobalUserDimSizes` `CorpusCompile.kt:1142-1150`）与 CSV/ALS 关键字表。
/// 只喂装载期可折函数（名单见 `specs/foldable-functions.tsv` 的 `supported` 行：
/// int 九支 + str 两支），两侧测试读同一份清单，不再各写一份硬编码。
#[derive(serde::Serialize, serde::Deserialize)]
pub(crate) struct DimCtx {
    var_sizes: BTreeMap<String, Vec<i64>>,
    /// 装载期静态颜色面（`Config.ForeColor`，`GETDEFCOLOR()` 的折叠值）。
    /// `None` = 无配置面（Kotlin `UserVariables.kt:261` 的 null 分支 ⇒ 不折）。
    #[serde(default)]
    def_fore: Option<i64>,
    keywords: BTreeMap<String, BTreeMap<String, i64>>,
    /// `GETDEFBGCOLOR()` 的装载期静态背景色（`Config.BackColor`，缺省 0）。
    #[serde(default)]
    def_back: Option<i64>,
    /// `GETFOCUSCOLOR()` 的装载期静态选中色（`Config.FocusColor`，缺省 0xFFFF00）。
    #[serde(default)]
    focus: Option<i64>,
    /// `GETLINESTR` 的填充格数（erbcc 侧 = `CorpusCompile.FOLD_CONSOLE_WIDTH_CELLS` = 199）。
    #[serde(default = "default_console_width")]
    console_width: i64,
    /// `STRLENS` 折叠面的码页（Kotlin `pureStatic(..., langCodepage)`，
    /// 取值 = `LangCodec.fromConfig(configOverrides).codepage`）。
    ///
    /// 缺省 932 = 原版出厂 `UseLanguage.JAPANESE`（`ConfigData.cs:103`），与运行期
    /// `langCodepageOf(emptyMap())` 同值；宿主读到真配置时必须用真值，否则装载期折出的
    /// `STRLENS` 与运行期读到的会分叉（936 与 932 对汉字/假名同值，对码页外字符不同值）。
    #[serde(default = "default_lang_codepage")]
    lang_codepage: i64,
}

/// `STRLENS` 折叠面的缺省码页（原版出厂 JAPANESE = 932，spec: `ConfigData.cs:103`）。
fn default_lang_codepage() -> i64 {
    932
}

/// erbcc 侧 `GETLINESTR` 的填充格数（`CorpusCompile.FOLD_CONSOLE_WIDTH_CELLS`）。
fn default_console_width() -> i64 {
    199
}

/// `dim-ctx` 缓存的外壳（PERF-13 候选 2b）：键 = CSV/ALS 文件指纹 + 用户全局 `#DIM` 原文 +
/// 宏表，值 = 上面两表。
#[derive(serde::Serialize, serde::Deserialize)]
struct DimCtxBlob {
    format: String,
    key: String,
    var_sizes: BTreeMap<String, Vec<i64>>,
    #[serde(default)]
    def_fore: Option<i64>,
    keywords: BTreeMap<String, BTreeMap<String, i64>>,
    #[serde(default)]
    def_back: Option<i64>,
    #[serde(default)]
    focus: Option<i64>,
    #[serde(default = "default_console_width")]
    console_width: i64,
    #[serde(default = "default_lang_codepage")]
    lang_codepage: i64,
}

/// `CSV` 目录探测（`CSV` 优先，退 `csv`）。
fn dim_csv_dir(game_root: &Path) -> PathBuf {
    [game_root.join("CSV"), game_root.join("csv")]
        .into_iter()
        .find(|d| d.is_dir())
        .unwrap_or_else(|| game_root.join("CSV"))
}

/// 三个装载期静态颜色（`GETDEFCOLOR` / `GETDEFBGCOLOR` / `GETFOCUSCOLOR`）的取值。
///
/// **统一走 `config::chain_value`**（`CSV/_default.config` → `emuera.config` →
/// `CSV/_fixed.config`，后层覆盖前层），与 Kotlin `RootedBuiltinHost.configOverrides`
/// 和本仓 `save_in_binary` 同一份链实现。此前本函数手写只读 `emuera.config` 一层，
/// 语料把颜色写在 CSV 配置里时就会折出出厂值 —— 与 `save_in_binary` 2026-12-10 修掉的
/// 是同一个「两处口径漂移」根因，不再留第二份读盘代码。
///
/// 键标签三条（`ConfigData.cs:425-440` 的 Name / Text / EngText），出厂值取
/// `ConfigSpec.kt:131-133`：文字色 192,192,192 / 背景色 0,0,0 / 選択中文字色 255,255,0。
fn config_rgb(game_root: &Path, keys: &[&str], default: i64) -> i64 {
    let Some(raw) = crate::config::chain_value(game_root, keys) else {
        return default;
    };
    let parts: Vec<&str> = raw.split(',').collect();
    // Kotlin `parseColorTriple` 只要求前三项、忽略多余逗号（ConfigItem.cs:256-272）。
    if parts.len() >= 3 {
        if let (Ok(r), Ok(g), Ok(b)) = (
            parts[0].trim().parse::<i64>(),
            parts[1].trim().parse::<i64>(),
            parts[2].trim().parse::<i64>(),
        ) {
            if (0..=255).contains(&r) && (0..=255).contains(&g) && (0..=255).contains(&b) {
                return (r << 16) | (g << 8) | b;
            }
        }
    }
    default
}

fn def_fore_color(game_root: &Path) -> i64 {
    config_rgb(
        game_root,
        &["ForeColor", "文字色", "Text color", "文本颜色"],
        0x00C0_C0C0,
    )
}

fn def_back_color(game_root: &Path) -> i64 {
    config_rgb(
        game_root,
        &["BackColor", "背景色", "Background color"],
        0x0000_0000,
    )
}

fn focus_color(game_root: &Path) -> i64 {
    config_rgb(
        game_root,
        &["FocusColor", "選択中文字色", "Highlight color"],
        0x00FF_FF00,
    )
}

/// `emuera.config` 的界面语言码页（`LangCodec.fromConfig` 的 Rust 同解）。
///
/// 行形态 = `<标签>:<值>`。命中的键形三条（`ConfigSpec.kt:103` 的行定义 + `AConfigItem.cs:22-23`
/// 的 Text/EngText 大写化）：`USELANGUAGE` / `内部で使用する東アジア言語` / `DEFAULT ANSI ENCODING`。
/// 值的解析与 Kotlin 逐段对齐（`ConfigItem.cs:196-202` 的 `Enum.TryParse(ignoreCase)`）：
/// ① 先按 enum 名（大小写不敏感）：JAPANESE/KOREAN/CHINESE_HANS/CHINESE_HANT；
/// ② 再按 **ASCII 十进制**整数（可带一个前导 `+`/`-`）取 `VALUES` 下标；
/// ③ 都不中 ⇒ 932（「无法识别 ⇒ 保留默认」，与 `ConfigData.cs:579-586` 的 ConfigWarn 同形）。
fn read_config_lang_codepage(game_root: &Path) -> i64 {
    const DEFAULT: i64 = 932;
    const VALUES: [i64; 4] = [932, 949, 936, 950];
    // 与三个颜色一样走同一条配置链，不再手读 emuera.config 单层。
    let Some(raw) = crate::config::chain_value(
        game_root,
        &["UseLanguage", "内部で使用する東アジア言語", "DEFAULT ANSI ENCODING"],
    ) else {
        return DEFAULT;
    };
    let raw = raw.trim();
    if raw.is_empty() {
        return DEFAULT;
    }
    let by_name = match raw.to_uppercase().as_str() {
        "JAPANESE" => Some(932),
        "KOREAN" => Some(949),
        "CHINESE_HANS" => Some(936),
        "CHINESE_HANT" => Some(950),
        _ => None,
    };
    if let Some(cp) = by_name {
        return cp;
    }
    // 整数段只认 ASCII 十进制（.NET 的 Int32 解析不接受全角数字）。
    let body = raw.strip_prefix(['+', '-']).unwrap_or(raw);
    let signed = raw.len() > body.len() && raw.starts_with('-');
    if !body.is_empty() && body.bytes().all(|b| b.is_ascii_digit()) {
        if let Ok(v) = body.parse::<i64>() {
            let idx = if signed { -v } else { v };
            if (0..VALUES.len() as i64).contains(&idx) {
                return VALUES[idx as usize];
            }
        }
    }
    DEFAULT
}

/// PERF-13 候选 2b：`build_dim_ctx`（CSV/ALS 名字表 + 变量尺寸快照）的内容寻址缓存。
///
/// 这一遍要把 `CSV` 目录下全部 `.csv`/`.als` 重读一遍（本机实测 0.45–0.6 s），而它的输出
/// 只取决于「这些文件的 (路径, 大小, mtime) + 用户全局 `#DIM` 原文 + 宏表」。三者拼成键，
/// 命中即直接反序列化两张表（≤20 ms）。mtime 参与键：语料只读，但换机/换包时文件内容
/// 变了 mtime 必变，宁可多失效一次也不给旧尺寸。
fn build_dim_ctx(game_root: &Path, scan: &Scan, consts: &BTreeMap<String, i64>) -> DimCtx {
    let mut tm = crate::timing::Timing::from_env("dim-ctx");
    let cache_on = std::env::var("ERBCC_DIM_CTX_CACHE").map_or(true, |v| v != "0");
    if !cache_on {
        return build_dim_ctx_uncached(game_root, scan, consts);
    }
    let csv_dir = dim_csv_dir(game_root);
    // `STRLENS` 折叠面的码页：参与缓存键（换 `UseLanguage` 必须换掉整张 DimCtx，
    // 否则会拿旧码页折出的私有 dim 尺寸当命中）。
    let lang_codepage = read_config_lang_codepage(game_root);
    let mut keyg = format!("dim-ctx-v4\0{lang_codepage}\0{}\0{}\0",
        def_fore_color(game_root), focus_color(game_root));
    if let Ok(entries) = std::fs::read_dir(&csv_dir) {
        // 用 `DirEntry::metadata()`（Windows 上取的是目录扫描已带回的元数据，不再逐条
        // 开句柄 stat）。2026-12-09 实测：`fs::metadata(&path)` 在本机 69 个文件要 0.36–0.45 s，
        // 换成 `entry.metadata()` 后毫秒级 —— 差别全在每条路径的独立 stat 上。
        let mut v: Vec<(String, u64, u128)> = entries
            .flatten()
            .filter_map(|e| {
                let p = e.path();
                let ext = p.extension()?.to_string_lossy().to_lowercase();
                if ext != "csv" && ext != "als" {
                    return None;
                }
                let md = e.metadata().ok()?;
                let m = md
                    .modified()
                    .ok()?
                    .duration_since(std::time::UNIX_EPOCH)
                    .ok()?
                    .as_nanos();
                Some((p.to_string_lossy().replace('\\', "/"), md.len(), m))
            })
            .collect();
        v.sort();
        for (p, l, m) in v {
            keyg.push_str(&format!("{p}:{l}:{m}\0"));
        }
    }
    for (rel, _, raw) in &scan.global_dims {
        keyg.push_str(rel);
        keyg.push_str(raw);
        keyg.push('\0');
    }
    for (k, v) in consts {
        keyg.push_str(k);
        keyg.push('=');
        keyg.push_str(&v.to_string());
        keyg.push('\0');
    }
    let key = crate::types::sha256_hex(keyg.as_bytes());
    tm.lap("key");
    let path = crate::corpus_cache::cache_dir(&absolutize(game_root)).join("dim-ctx.bin");
    if let Ok(bytes) = std::fs::read(&path) {
        if let Ok(b) = bincode::deserialize::<DimCtxBlob>(&bytes) {
            if b.format == "dim-ctx-v4" && b.key == key {
                tm.lap("hit");
                tm.report();
                return DimCtx {
                    var_sizes: b.var_sizes,
                    def_fore: b.def_fore,
                    keywords: b.keywords,
                    def_back: b.def_back,
                    focus: b.focus,
                    console_width: b.console_width,
                    lang_codepage: b.lang_codepage,
                };
            }
        }
    }
    tm.lap("miss-read");
    let ctx = build_dim_ctx_uncached(game_root, scan, consts);
    let blob = DimCtxBlob {
        format: "dim-ctx-v4".to_string(),
        key,
        var_sizes: ctx.var_sizes.clone(),
        def_fore: ctx.def_fore,
        keywords: ctx.keywords.clone(),
        def_back: ctx.def_back,
        focus: ctx.focus,
        console_width: ctx.console_width,
        lang_codepage: ctx.lang_codepage,
    };
    if let Ok(bytes) = bincode::serialize(&blob) {
        if let Some(dir) = path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let tmp = path.with_extension("bin.tmp");
        if std::fs::write(&tmp, &bytes).is_ok() {
            let _ = std::fs::remove_file(&path);
            let _ = std::fs::rename(&tmp, &path);
        }
    }
    ctx
}

fn build_dim_ctx_uncached(
    game_root: &Path,
    scan: &Scan,
    consts: &BTreeMap<String, i64>,
) -> DimCtx {
    let csv_dir = [game_root.join("CSV"), game_root.join("csv")]
        .into_iter()
        .find(|d| d.is_dir())
        .unwrap_or_else(|| game_root.join("CSV"));
    // 装载期静态颜色面（Fore/Back/Focus）统一在下面构造 DimCtx 时按三层配置链读；
    // 反例：eraFL 的 `SYSTEM/FUNCTION/_FUNCTION_DESIGN.ERB:429` `#DIM 指定カラー = GETDEFCOLOR()`
    // 折不出初值时整条私有声明消失（侧车 −72 B）。
    let mut var_sizes: BTreeMap<String, Vec<i64>> = BTreeMap::new();
    // `VariableSize.csv`：`NAME,尺寸[,尺寸…]`（`;` 注释行跳过）。
    for name in ["VariableSize.csv", "VariableSize.CSV"] {
        let Ok(bytes) = std::fs::read(csv_dir.join(name)) else {
            continue;
        };
        for line in crate::logical::read_all_lines(&bytes) {
            let t = line.trim_start_matches('\u{feff}').trim();
            if t.is_empty() || t.starts_with(';') || t.starts_with('…') {
                continue;
            }
            let cols: Vec<&str> = t.split(',').collect();
            if cols.len() < 2 {
                continue;
            }
            let key = cols[0].trim().to_uppercase();
            let mut sizes = Vec::new();
            for c in &cols[1..] {
                match c.trim().parse::<i64>() {
                    Ok(v) => sizes.push(v),
                    Err(_) => break,
                }
            }
            if !sizes.is_empty() {
                var_sizes.insert(key, sizes);
            }
        }
        break;
    }
    // 用户全局 `#DIM`（ERH 装载面）并入：同名覆盖（原版 ERH 边装边注册）。
    let mut user_ctx: BTreeMap<String, Vec<i64>> = BTreeMap::new();
    std::mem::swap(&mut var_sizes, &mut user_ctx);
    for (_, _, raw) in &scan.global_dims {
        let Some(d) = parse_dim_decl(raw) else {
            continue;
        };
        let mut sizes = Vec::new();
        // 尺寸段要按**已建到这一行的快照**折（原版装载序：`VariableSize.csv` 先、
        // ERH 边装边注册）。`#DIM CHARADATA ABL引き継ぎ, VARSIZE("ABL")` 这类链就靠它：
        // 用不含快照的 `eval_int` 折不出 VARSIZE ⇒ 该名不进快照 ⇒ 下游
        // `#DIM ABL保存, VARSIZE("ABL引き継ぎ")` 整条丢失（eraFL 实测 4 条）。
        let partial = DimCtx {
            var_sizes: user_ctx.clone(),
            def_fore: None,
            keywords: BTreeMap::new(),
            def_back: None,
            focus: None,
            console_width: default_console_width(),
            lang_codepage: read_config_lang_codepage(game_root),
        };
        for seg in &d.dims {
            match eval_int_ctx(seg, consts, Some(&partial)) {
                Some(v) => sizes.push(v),
                None => {
                    sizes.clear();
                    break;
                }
            }
        }
        // 无显式尺寸段但带初值 ⇒ 尺寸 = 初值个数（`DimParser.parse` 的
        // `if (dims.isEmpty()) dims.add(if (isStr) strs.size else ints.size)`，
        // `UserVariables.kt:836-838`）。此前这里直接跳过：`#DIM CONST
        // WPN_EQUIP_SLOT_ID_LIST = 0, 14, 15`（`EQUIP/VARIABLE_CLOTH.ERH:95` 的 `{ }`
        // 续行块）不进快照 ⇒ 12 条 `#DIM X, VARSIZE("WPN_EQUIP_SLOT_ID_LIST")` 私有声明
        // 在 `parse_private_dim` 折不出尺寸、整条丢失（eraFL 实测）。
        if sizes.is_empty() && d.dims.is_empty() {
            if let Some(init) = &d.initializer {
                let n = top_level_commas(init).len();
                if n > 0 {
                    sizes.push(n as i64);
                }
            }
        }
        if !sizes.is_empty() {
            user_ctx.insert(d.name.to_uppercase(), sizes);
        }
    }
    // 名字表与数据表同尺寸（原版 `CsvLoader` 的口径：`CSTR.CSV` 的尺寸来自
    // VariableSize，`CSTRNAME` 跟着 `CSTR` 走）。语料实况 `#DIMS TMP_CSTRNAME,
    // VARSIZE("CSTRNAME")`（`SHOW_INFO_PORTRAIT_EDIT.ERB:840`）：只登记 `CSTR` 时
    // 这条声明折不出尺寸、整条丢失。
    if let Some(sz) = user_ctx.get("CSTR").cloned() {
        user_ctx.entry("CSTRNAME".to_string()).or_insert(sz);
    }
    var_sizes = user_ctx;

    // CSV 名字表 + 同名 .ALS 别名（`CsvLoader.loadNameTable` `:301-359` 的口径：
    // CSV 行按下标升序 putIfAbsent，别名随后 putIfAbsent；同名先到先得）。
    let mut keywords: BTreeMap<String, BTreeMap<String, i64>> = BTreeMap::new();
    if let Ok(entries) = std::fs::read_dir(&csv_dir) {
        let mut files: BTreeMap<String, (Option<PathBuf>, Option<PathBuf>)> = BTreeMap::new();
        for e in entries.flatten() {
            let path = e.path();
            let Some(ext) = path.extension().map(|x| x.to_string_lossy().to_lowercase()) else {
                continue;
            };
            if ext != "csv" && ext != "als" {
                continue;
            }
            let stem = path
                .file_stem()
                .map(|s| s.to_string_lossy().to_uppercase())
                .unwrap_or_default();
            let slot = files.entry(stem).or_default();
            if ext == "csv" {
                slot.0 = Some(path);
            } else {
                slot.1 = Some(path);
            }
        }
        for (stem, (csv, als)) in files {
            if stem == "VARIABLESIZE" {
                continue;
            }
            let mut map: BTreeMap<String, i64> = BTreeMap::new();
            if let Some(p) = &csv {
                load_name_csv(p, &mut map);
            }
            if let Some(p) = &als {
                load_alias_csv(p, &mut map);
            }
            if !map.is_empty() {
                keywords.insert(stem, map);
            }
        }
    }
    DimCtx {
        var_sizes,
        keywords,
        def_fore: Some(def_fore_color(game_root)),
        def_back: Some(def_back_color(game_root)),
        focus: Some(focus_color(game_root)),
        console_width: default_console_width(),
        lang_codepage: read_config_lang_codepage(game_root),
    }
}

/// `CSV` 名字表装载（`CsvLoader.loadNameTable` `:301-359` 的 keyword 面）：
/// 行 = `序号,名[,…]`；重复序号后者覆盖，名字按序号升序 putIfAbsent。
fn load_name_csv(path: &Path, map: &mut BTreeMap<String, i64>) {
    let Ok(bytes) = std::fs::read(path) else {
        return;
    };
    let mut by_index: BTreeMap<i64, String> = BTreeMap::new();
    for line in crate::logical::read_all_lines(&bytes) {
        let t = line.trim_start_matches('\u{feff}').trim();
        if t.is_empty() || t.starts_with(';') || t.starts_with('…') {
            continue;
        }
        let cols: Vec<&str> = t.split(',').collect();
        if cols.len() < 2 {
            continue;
        }
        match cols[0].trim().parse::<i64>() {
            Ok(idx) => {
                by_index.insert(idx, cols[1].to_string());
            }
            Err(_) => continue,
        }
    }
    // BTreeMap 键序即序号升序 ⇒ `or_insert` 天然实现「同名取最小下标」。
    for (idx, name) in &by_index {
        let n = name.trim();
        if !n.is_empty() {
            map.entry(n.to_string()).or_insert(*idx);
        }
    }
}

/// `.ALS` 别名装载（`CsvLoader.loadAliases` `:371-400`）：同文件重复别名保留首次，
/// 与 CSV 名合并时 putIfAbsent（CSV 名优先）。
fn load_alias_csv(path: &Path, map: &mut BTreeMap<String, i64>) {
    let Ok(bytes) = std::fs::read(path) else {
        return;
    };
    let mut seen: HashSet<String> = HashSet::new();
    for line in crate::logical::read_all_lines(&bytes) {
        let t = line.trim_start_matches('\u{feff}').trim();
        if t.is_empty() || t.starts_with(';') || t.starts_with('…') {
            continue;
        }
        let cols: Vec<&str> = t.split(',').collect();
        if cols.len() < 2 {
            continue;
        }
        let Ok(idx) = cols[0].trim().parse::<i64>() else {
            continue;
        };
        let alias = cols[1].trim();
        if alias.is_empty() || !seen.insert(alias.to_string()) {
            continue;
        }
        map.entry(alias.to_string()).or_insert(idx);
    }
}

/// 带装载期函数折叠的整数求值（`POWER` / `VARSIZE` / `GETNUM`）。
fn eval_int_ctx(expr: &str, vars: &BTreeMap<String, i64>, ctx: Option<&DimCtx>) -> Option<i64> {
    let toks = lex_int(expr)?;
    let mut p = IntParser {
        toks: &toks,
        pos: 0,
        vars,
        ctx,
    };
    let v = p.expr(0)?;
    if p.pos == toks.len() {
        Some(v)
    } else {
        None
    }
}

fn parse_private_dim(
    raw: &str,
    consts: &BTreeMap<String, i64>,
    strs: &BTreeMap<String, String>,
    ctx: &DimCtx,
) -> Option<PrivateDim> {
    let t = raw.trim_start_matches('\u{feff}').trim_start();
    let t = strip_comment(t);
    let rest = t.trim_start().strip_prefix('#')?.trim_start();
    let mut it = rest.splitn(2, |c: char| c.is_whitespace());
    let kw = it.next()?.to_uppercase();
    if !is_dim_keyword(&kw) {
        return None;
    }
    let body = it.next().unwrap_or("").trim();
    let (left, init) = split_assignment(body);
    let segs = top_level_commas(left);
    let head = segs.first()?.trim();
    let mut words: Vec<String> = head.split_whitespace().map(|w| w.to_string()).collect();
    if words.is_empty() {
        return None;
    }
    let name = words.pop().unwrap();
    let kws: Vec<String> = words.into_iter().map(|w| w.to_uppercase()).collect();
    let has = |k: &str| kws.iter().any(|w| w == k);

    let is_str = kw == "DIMS";
    let is_const = has("CONST");
    let is_ref = has("REF");
    // Kotlin `REF 变量不能设置初值`（`UserVariables.kt:679/:696`）⇒ 整条声明无效。
    if is_ref && init.is_some() {
        return None;
    }

    // `DimParser.parse` 对坏段就地抛错（CodeEE）⇒ 整条声明丢弃；此前按段静默
    // 回落（`-1`/缺省 1）会产出「条数对、内容错」的多余行。
    let mut dims = Vec::new();
    if is_ref {
        dims = vec![0; count_top_level_commas(left).max(1)];
    } else {
        for seg in segs.iter().skip(1) {
            match eval_int_ctx(seg, consts, Some(ctx)) {
                Some(v) if (1..=1_000_000).contains(&v) => dims.push(v),
                _ => return None,
            }
        }
    }
    // `多维变量不能设置初值`（`UserVariables.kt:680/:697`）。
    if dims.len() >= 2 && init.is_some() {
        return None;
    }

    let mut defaults_int: Option<Vec<i64>> = None;
    let mut defaults_str: Option<Vec<String>> = None;
    if let Some(init) = init {
        let parts = top_level_commas(init);
        if is_str {
            // `reduceStr`：字符串字面量或**已折出的字符串常量名**（语料实况
            // `EQUIPNAME_帽子` / `OPR_其他` / `EFFNAME_SPLIT`）；任一项折不出整条丢弃。
            let mut vals = Vec::new();
            for p in &parts {
                let tt = p.trim();
                if let Some(s) = parse_str_literal(tt) {
                    vals.push(s);
                } else if let Some(s) = tt.strip_prefix('@').and_then(parse_str_literal) {
                    // `@"…"`（FORM 串字面量）：**无替换位**时它就是字面量本身
                    // （语料实况 `#DIMS EVENT_SLOT_NAME = @"潮池"`、
                    // `#DIMS CONST ATR_DIV = @"rect = '5000, …'"`）。带 `%…%` 替换位
                    // 的交给运行期求值，本侧不猜 ⇒ 整条丢弃（与 `reduceStr` 折不出同结局）。
                    if s.contains('%') {
                        return None;
                    }
                    vals.push(s);
                } else if let Some(s) = strs.get(&tt.to_uppercase()) {
                    vals.push(s.clone());
                } else {
                    return None;
                }
            }
            if vals.is_empty() {
                return None;
            }
            defaults_str = Some(vals);
        } else {
            let mut vals = Vec::new();
            for p in &parts {
                match eval_int_ctx(p, consts, Some(ctx)) {
                    Some(v) => vals.push(v),
                    None => return None,
                }
            }
            if vals.is_empty() {
                return None;
            }
            defaults_int = Some(vals);
        }
        let cnt = if is_str {
            defaults_str.as_ref().map(|v| v.len()).unwrap_or(0)
        } else {
            defaults_int.as_ref().map(|v| v.len()).unwrap_or(0)
        };
        // `:731-735`：个数不得超显式维；CONST 必须恰好等于。
        if dims.len() == 1
            && (cnt > dims[0] as usize || (is_const && cnt != dims[0] as usize))
        {
            return None;
        }
    } else if is_const {
        return None;
    }
    // 无显式尺寸段：有初值按个数补一维（`:738-739`），否则 1（`:747`）。
    if dims.is_empty() {
        let cnt = if is_str {
            defaults_str.as_ref().map(|v| v.len())
        } else {
            defaults_int.as_ref().map(|v| v.len())
        };
        dims.push(cnt.unwrap_or(1).max(1) as i64);
    }
    // `:748-750` 维数上限（CONST 一维、CHARADATA 两维、总量三维）。
    if (is_const && dims.len() > 1)
        || (has("CHARADATA") && dims.len() > 2)
        || dims.len() > 3
    {
        return None;
    }
    Some(PrivateDim {
        name,
        is_str,
        is_const,
        is_ref: has("REF"),
        is_global: has("GLOBAL"),
        is_savedata: has("SAVEDATA"),
        is_chara: has("CHARADATA"),
        // `#DIM DYNAMIC`/`#DIM REF` 不是静态；其余函数内 `#DIM` 默认静态（基线 HATAKE=1）。
        is_static: !has("DYNAMIC") && !has("REF"),
        is_float: kw == "DIMF",
        dims,
        defaults_int,
        defaults_str,
    })
}

/// 同组（同名事件的多条定义）两条私有声明的合并：**维数逐维取最大** + 其余标志取 `base`。
///
/// 原版依据 `LabelDictionary.cs:87-119`：同组各定义先把 `LocalLength`/`LocalsLength`
/// 统一放大到组内最大值再分回每条 —— 取小的会把宽定义的量程砍掉，取大的最坏只是多留几格。
/// 初值取元素较多的那份（原版初值只填前缀，多出来的格子仍是 0）。
/// Kotlin 同源实现 = `CorpusCompile.mergePrivateSpec`。
fn merge_private_spec(base: &PrivateDim, other: &PrivateDim) -> PrivateDim {
    let mut dims = if base.dims.len() >= other.dims.len() {
        base.dims.clone()
    } else {
        other.dims.clone()
    };
    for i in 0..base.dims.len().min(other.dims.len()) {
        dims[i] = dims[i].max(other.dims[i]);
    }
    let wider_of_int = |a: &Option<Vec<i64>>, b: &Option<Vec<i64>>| -> Option<Vec<i64>> {
        match (a, b) {
            (None, _) => b.clone(),
            (_, None) => a.clone(),
            (Some(x), Some(y)) if y.len() > x.len() => Some(y.clone()),
            (Some(x), _) => Some(x.clone()),
        }
    };
    let wider_of_str = |a: &Option<Vec<String>>, b: &Option<Vec<String>>| -> Option<Vec<String>> {
        match (a, b) {
            (None, _) => b.clone(),
            (_, None) => a.clone(),
            (Some(x), Some(y)) if y.len() > x.len() => Some(y.clone()),
            (Some(x), _) => Some(x.clone()),
        }
    };
    PrivateDim {
        name: base.name.clone(),
        is_str: base.is_str,
        is_const: base.is_const,
        is_ref: base.is_ref,
        is_global: base.is_global,
        is_savedata: base.is_savedata,
        is_chara: base.is_chara,
        is_static: base.is_static,
        is_float: base.is_float,
        dims,
        defaults_int: wider_of_int(&base.defaults_int, &other.defaults_int),
        defaults_str: wider_of_str(&base.defaults_str, &other.defaults_str),
    }
}

/// 两条私有声明的逐字段差异（只用于合并告警文案；完全一致返回空串）。
///
/// 文案逐字照 Kotlin `CorpusCompile.describePrivateSpecDiff`：字段序、`是/否`、`无`、
/// 列表的 `[a, b]` 形态、分隔符 `、` 全部一致 —— 这条告警是「同一函数名只有一份私有
/// 变量表」这层折损的唯一可见面，措辞分叉就等于两条腿的留痕对不上。
fn describe_private_spec_diff(base: &PrivateDim, other: &PrivateDim) -> String {
    fn bit(b: bool) -> &'static str {
        if b {
            "是"
        } else {
            "否"
        }
    }
    let mut d: Vec<String> = Vec::new();
    if base.is_str != other.is_str {
        d.push(format!("isStr {}≠{}", bit(base.is_str), bit(other.is_str)));
    }
    if base.is_float != other.is_float {
        d.push(format!("isFloat {}≠{}", bit(base.is_float), bit(other.is_float)));
    }
    if base.is_static != other.is_static {
        d.push(format!("isStatic {}≠{}", bit(base.is_static), bit(other.is_static)));
    }
    if base.is_const != other.is_const {
        d.push(format!("isConst {}≠{}", bit(base.is_const), bit(other.is_const)));
    }
    if base.is_ref != other.is_ref {
        d.push(format!("isRef {}≠{}", bit(base.is_ref), bit(other.is_ref)));
    }
    if base.is_global != other.is_global {
        d.push(format!("isGlobal {}≠{}", bit(base.is_global), bit(other.is_global)));
    }
    if base.is_savedata != other.is_savedata {
        d.push(format!("isSavedata {}≠{}", bit(base.is_savedata), bit(other.is_savedata)));
    }
    if base.is_chara != other.is_chara {
        d.push(format!("isCharaData {}≠{}", bit(base.is_chara), bit(other.is_chara)));
    }
    // `isPrivate` 两侧恒真（Rust 侧没有该字段）⇒ Kotlin 那一格永远不进差异。
    if base.defaults_int != other.defaults_int {
        let show = |v: &Option<Vec<i64>>| match v {
            None => "无".to_string(),
            Some(list) => format!("{list:?}"),
        };
        d.push(format!(
            "初值(整数) {}≠{}",
            show(&base.defaults_int),
            show(&other.defaults_int)
        ));
    }
    if base.defaults_str != other.defaults_str {
        let show = |v: &Option<Vec<String>>| match v {
            None => "无".to_string(),
            Some(list) => format!("{list:?}"),
        };
        d.push(format!(
            "初值(字符串) {}≠{}",
            show(&base.defaults_str),
            show(&other.defaults_str)
        ));
    }
    if base.dims != other.dims {
        let join = |v: &Vec<i64>| {
            v.iter().map(|x| x.to_string()).collect::<Vec<_>>().join(",")
        };
        d.push(format!("dims {}≠{}", join(&base.dims), join(&other.dims)));
    }
    d.join("、")
}

fn encode_private_dim(key: &str, s: &PrivateDim) -> String {
    let bit = |b: bool| if b { "1" } else { "0" };
    let dims = if s.dims.is_empty() {
        "-".to_string()
    } else {
        s.dims
            .iter()
            .map(|v| v.to_string())
            .collect::<Vec<_>>()
            .join(",")
    };
    let defaults_int = match &s.defaults_int {
        None => "-".to_string(),
        Some(v) if v.is_empty() => "\"\"".to_string(),
        Some(v) => v
            .iter()
            .map(|x| x.to_string())
            .collect::<Vec<_>>()
            .join(","),
    };
    let defaults_str = match &s.defaults_str {
        None => "-".to_string(),
        Some(v) => format!(
            "({})",
            v.iter()
                .map(|x| crate::meta_gen::quote(x))
                .collect::<Vec<_>>()
                .join(" ")
        ),
    };
    let mut out = format!(
        "{} {} {} {} {} {} {} {} {} {} {} {} {}",
        crate::meta_gen::quote(key),
        crate::meta_gen::quote(&s.name),
        bit(s.is_str),
        bit(s.is_const),
        bit(s.is_ref),
        bit(s.is_global),
        bit(s.is_savedata),
        bit(s.is_chara),
        bit(s.is_static),
        bit(true),
        bit(s.is_float),
        dims,
        defaults_int,
    );
    out.push(' ');
    out.push_str(&defaults_str);
    out
}

// ---------------------------------------------------------------------------
// 常量 / 字符串常量折叠
// ---------------------------------------------------------------------------

/// 常量表：宏表 + ERH 的 `#DIM CONST` 初值，按「能折就折、折不出留待下一轮」迭代到不动点。
///
/// `folder` 决定这份表是哪一种口径（与 Kotlin `SizeConstEvaluator` 的两个入参一一对应）：
/// - `None` ⇒ **侧车 `constants` 段口径**（`sizeConsts(table)`）：不折装载期函数，
///   Rust 腿与 Kotlin 腿在这份表上必须逐字节同解；
/// - `Some(&dim_ctx)` ⇒ **解析面口径**（`resolveSizeConsts(table, folder)`）：折 `VARSIZE` /
///   `STRLENS` / `STRLENSU` / `POWER` / `GETNUM` / `GETDEFCOLOR`，用来解析 `#DIM` 尺寸与初值。
///
/// 两种口径必须**同时存在**：侧车 `constants` 段沿用无折叠面口径（改它会动已登记款的
/// 产物字节），而私有 `#DIM` 的解析必须带折叠面（否则整条声明消失）。
fn size_consts(
    macros: &BTreeMap<String, String>,
    decls: &[DimDecl],
    folder: Option<&DimCtx>,
) -> BTreeMap<String, i64> {
    let mut pending: Vec<(String, String)> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    for (k, v) in macros {
        if v.trim().is_empty() {
            continue;
        }
        let key = k.to_uppercase();
        if seen.insert(key.clone()) {
            pending.push((key, v.clone()));
        }
    }
    for d in decls {
        if d.is_str || !d.keywords.iter().any(|k| k == "CONST") {
            continue;
        }
        let Some(init) = &d.initializer else { continue };
        let first = top_level_commas(init)
            .into_iter()
            .next()
            .unwrap_or_default()
            .trim()
            .to_string();
        if first.is_empty() {
            continue;
        }
        let key = d.name.to_uppercase();
        if seen.insert(key.clone()) {
            pending.push((key, first));
        }
    }

    let mut resolved: BTreeMap<String, i64> = BTreeMap::new();
    loop {
        let mut progressed = false;
        let mut next = Vec::new();
        for (k, expr) in pending {
            match eval_int_ctx(&expr, &resolved, folder) {
                Some(v) => {
                    resolved.insert(k, v);
                    progressed = true;
                }
                None => next.push((k, expr)),
            }
        }
        pending = next;
        if !progressed || pending.is_empty() {
            break;
        }
    }
    resolved
}

fn fold_str_consts(
    decls: &[DimDecl],
    consts: &BTreeMap<String, i64>,
    overrides: &[(String, String)],
    ctx: &DimCtx,
) -> BTreeMap<String, String> {
    let mut seeds: BTreeMap<String, String> = BTreeMap::new();
    for (k, v) in overrides {
        seeds.insert(k.to_uppercase(), v.clone());
    }
    let mut resolved = seeds;
    let mut pending: Vec<(String, String)> = Vec::new();
    for d in decls {
        if !d.is_str || !d.keywords.iter().any(|k| k == "CONST") {
            continue;
        }
        if d.keywords.iter().any(|k| k == "REF") {
            continue;
        }
        // `foldStringConstants` 只收标量（维长缺省或 1），数组常量不折（`CorpusCompile.kt:1530-1552`）。
        let total: Option<i64> = if d.dims.is_empty() {
            Some(1)
        } else {
            let mut prod = 1i64;
            for seg in &d.dims {
                match eval_int(seg, consts) {
                    Some(v) => prod = prod.saturating_mul(v),
                    None => {
                        prod = -1;
                        break;
                    }
                }
            }
            Some(prod)
        };
        if total != Some(1) {
            continue;
        }
        let Some(init) = &d.initializer else { continue };
        let parts = top_level_commas(init);
        // 多个顶层初值（如 `CHIN_PRIZE = "一","二",…`）不是标量常量，Kotlin 不折。
        if parts.len() != 1 {
            continue;
        }
        let first = parts[0].trim().to_string();
        if first.is_empty() {
            continue;
        }
        pending.push((d.name.to_uppercase(), first));
    }

    loop {
        let mut progressed = false;
        let mut next = Vec::new();
        for (k, expr) in pending {
            if resolved.contains_key(&k) {
                continue;
            }
            match eval_str_ctx(&expr, &resolved, consts, Some(ctx)) {
                Some(v) => {
                    resolved.insert(k, v);
                    progressed = true;
                }
                None => next.push((k, expr)),
            }
        }
        pending = next;
        if !progressed || pending.is_empty() {
            break;
        }
    }
    // 覆盖常量兜底写回（含语料里根本不存在的覆盖名，`CorpusCompile.kt:1570-1572`）。
    for (k, v) in overrides {
        resolved.insert(k.to_uppercase(), v.clone());
    }
    resolved
}

fn eval_str(
    expr: &str,
    vars: &BTreeMap<String, String>,
    consts: &BTreeMap<String, i64>,
) -> Option<String> {
    eval_str_ctx(expr, vars, consts, None)
}

/// 字符串常量求值的**带折叠面**版本（`Kotlin foldStringConstants` 用 `foldCfg`，
/// 其中挂了 `functionFolder`；Rust 此前完全没有这一支，`#DIMS CONST X = UNICODE(65)`
/// 之类会在 Rust 腿丢掉而 Kotlin 腿折出 —— 与 STRLENS 同一类静默分叉）。
fn eval_str_ctx(
    expr: &str,
    vars: &BTreeMap<String, String>,
    consts: &BTreeMap<String, i64>,
    ctx: Option<&DimCtx>,
) -> Option<String> {
    let t = expr.trim();
    // `@"...{MACRO}..."` 格式化串：`{名}` 用整数常量或已折字符串替换。
    if let Some(body) = t.strip_prefix('@') {
        if body.starts_with('"') {
            let raw = parse_str_literal(body)?;
            return Some(interpolate(&raw, vars, consts));
        }
        return None;
    }
    // `"a" + "b" + VAR` 顶层拼接（函数实参里的加号在括号内，不会被切开）。
    let parts = split_top_level_plus(t);
    if parts.len() > 1 {
        let mut out = String::new();
        for p in parts {
            out.push_str(&eval_str_ctx(&p, vars, consts, ctx)?);
        }
        return Some(out);
    }
    if t.starts_with('"') {
        return parse_str_literal(t);
    }
    // 可折字符串函数（与 IntParser::string_operand 同一份语义，名单由
    // specs/foldable-functions.tsv 的 str/supported 行钉住）。
    if let Some(open) = t.find('(') {
        // 与 int 侧同一道闸：无折叠面就一个函数都不折（UNICODE 自身不需要配置，
        // 漏闸会在侧车 str-constants 段偷偷生效）。
        let ctx = ctx?;
        if t.ends_with(')') {
            let name = t[..open].trim().to_uppercase();
            let inner = &t[open + 1..t.len() - 1];
            let args = top_level_commas(inner);
            match name.as_str() {
                "UNICODE" if args.len() == 1 => {
                    let code = eval_int_ctx(args[0].trim(), consts, Some(ctx))?;
                    if !(0..=65535).contains(&code) {
                        return None;
                    }
                    if (code < 31 && code != 10 && code != 13) || (127..=159).contains(&code) {
                        return Some(String::new());
                    }
                    return Some(char::from_u32(code as u32)?.to_string());
                }
                "GETLINESTR" if args.len() == 1 => {
                    let s = eval_str_ctx(args[0].trim(), vars, consts, Some(ctx))?;
                    if s.is_empty() {
                        return None;
                    }
                    let width = ctx.console_width;
                    return Some(if width <= 0 { s } else { pad_to_cells(&s, width) });
                }
                _ => {}
            }
        }
    }
    let key = t.to_uppercase();
    if key.chars().all(|c| c.is_alphanumeric() || c == '_') {
        if let Some(v) = vars.get(&key) {
            return Some(v.clone());
        }
        if let Some(v) = consts.get(&key) {
            return Some(v.to_string());
        }
    }
    None
}

fn interpolate(raw: &str, vars: &BTreeMap<String, String>, consts: &BTreeMap<String, i64>) -> String {
    let mut out = String::new();
    let mut rest = raw;
    while let Some(open) = rest.find('{') {
        out.push_str(&rest[..open]);
        let after = &rest[open + 1..];
        let Some(close) = after.find('}') else {
            out.push_str(&rest[open..]);
            return out;
        };
        let key = after[..close].trim();
        let upper = key.to_uppercase();
        if let Some(v) = consts.get(&upper) {
            out.push_str(&v.to_string());
        } else if let Some(v) = vars.get(&upper) {
            out.push_str(v);
        }
        rest = &after[close + 1..];
    }
    out.push_str(rest);
    out
}

fn split_top_level_plus(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut depth = 0i32;
    let mut quote: Option<char> = None;
    let mut prev = '\0';
    for c in s.chars() {
        if let Some(q) = quote {
            cur.push(c);
            if c == q && prev != '\\' {
                quote = None;
            }
            prev = c;
            continue;
        }
        match c {
            '"' | '\'' => {
                quote = Some(c);
                cur.push(c);
            }
            '(' | '[' | '{' => {
                depth += 1;
                cur.push(c);
            }
            ')' | ']' | '}' => {
                depth -= 1;
                cur.push(c);
            }
            '+' if depth == 0 => out.push(std::mem::take(&mut cur)),
            _ => cur.push(c),
        }
        prev = c;
    }
    if !cur.trim().is_empty() || out.is_empty() {
        out.push(cur);
    }
    out
}

fn parse_str_literal(s: &str) -> Option<String> {
    let t = s.trim();
    if !t.starts_with('"') {
        return None;
    }
    let mut out = String::new();
    let mut chars = t.chars();
    chars.next();
    while let Some(c) = chars.next() {
        match c {
            '"' => {
                if chars.next().is_none() {
                    return Some(out);
                }
                return None;
            }
            // 转义表 = `LexicalAnalyzer.kt:473-488`：`\s`→半角空格、`\S`→全角空格、
            // `\`+换行→行接续（不产出）、其余「反斜杠+字符」按该字符本身
            // （`\r` 在 Kotlin 里是字母 r，不是回车 —— BREAKENG 的 `L_MATCH = "\s"` 基线是 `" "`）。
            '\\' => match chars.next()? {
                'n' => out.push('\n'),
                's' => out.push(' '),
                'S' => out.push('\u{3000}'),
                't' => out.push('\t'),
                '\n' => {}
                other => out.push(other),
            },
            _ => out.push(c),
        }
    }
    None
}

/// 整数表达式求值（`DimSizeEvaluator` 的子集：十进制/`0x`/标识符/`+ - * / %`/括号）。
fn eval_int(expr: &str, vars: &BTreeMap<String, i64>) -> Option<i64> {
    eval_int_ctx(expr, vars, None)
}

#[derive(Clone, Debug)]
enum ITok {
    Num(i64),
    Ident(String),
    Str(String),
    Op(char),
}

fn lex_int(s: &str) -> Option<Vec<ITok>> {
    let mut out = Vec::new();
    let chars: Vec<char> = s.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        if c.is_whitespace() {
            i += 1;
            continue;
        }
        if c == '"' {
            // 字符串实参（`VARSIZE("RELATION")` / `GETNUM(TALENT, "人类")`）：
            // 转义与 `parse_str_literal` 同表（`LexicalAnalyzer.kt:473-488`）。
            i += 1;
            let mut cur = String::new();
            loop {
                let e = *chars.get(i)?;
                i += 1;
                match e {
                    '"' => break,
                    '\\' => {
                        let esc = *chars.get(i)?;
                        i += 1;
                        match esc {
                            's' => cur.push(' '),
                            'S' => cur.push('\u{3000}'),
                            't' => cur.push('\t'),
                            'n' => cur.push('\n'),
                            '\n' => {}
                            other => cur.push(other),
                        }
                    }
                    other => cur.push(other),
                }
            }
            out.push(ITok::Str(cur));
            continue;
        }
        if c.is_ascii_digit() {
            let start = i;
            i += 1;
            if c == '0' && i < chars.len() && (chars[i] == 'x' || chars[i] == 'X') {
                i += 1;
                let hs = i;
                while i < chars.len() && chars[i].is_ascii_hexdigit() {
                    i += 1;
                }
                let hex: String = chars[hs..i].iter().collect();
                out.push(ITok::Num(i64::from_str_radix(&hex, 16).ok()?));
            } else if c == '0' && i < chars.len() && (chars[i] == 'b' || chars[i] == 'B') {
                i += 1;
                let hs = i;
                while i < chars.len() && (chars[i] == '0' || chars[i] == '1') {
                    i += 1;
                }
                let bin: String = chars[hs..i].iter().collect();
                out.push(ITok::Num(i64::from_str_radix(&bin, 2).ok()?));
            } else {
                while i < chars.len() && chars[i].is_ascii_digit() {
                    i += 1;
                }
                let dec: String = chars[start..i].iter().collect();
                // 带指数才走 double（`LexicalAnalyzer.cs` `longFromScaledDouble`）；
                // 纯十进制走整数轨，否则 >2^53 的字面量会被 f64 舍入（`DATEPICKER`
                // 的 `9223372036854775` 曾被折成 …776）。
                if i < chars.len() && matches!(chars[i], 'p' | 'P' | 'e' | 'E') {
                    let mantissa: f64 = dec.parse().ok()?;
                    let base = if matches!(chars[i], 'p' | 'P') { 2i32 } else { 10i32 };
                    i += 1;
                    let neg = if i < chars.len() && chars[i] == '-' {
                        i += 1;
                        true
                    } else {
                        false
                    };
                    let es = i;
                    while i < chars.len() && chars[i].is_ascii_digit() {
                        i += 1;
                    }
                    if es == i {
                        return None;
                    }
                    let exp: i32 = chars[es..i].iter().collect::<String>().parse().ok()?;
                    let exp = if neg { -exp } else { exp };
                    let v = mantissa * (base as f64).powi(exp);
                    // `LexicalAnalyzer.kt:126-160` + `longFromScaledDouble`：
                    // `d > 2^63` 或 `d < -2^63` ⇒ 词法错（声明作废）；
                    // 恰好 `d == 2^63`（`1p63`）⇒ Kotlin 走 `Long.MIN_VALUE` 分支
                    // （基线 `場所_入口` 值就是 -9223372036854775808，此前被丢弃）。
                    let lim = 9.223372036854775808e18f64;
                    if v.is_nan() || v < -lim || v > lim {
                        return None;
                    }
                    out.push(ITok::Num(if v >= lim {
                        i64::MIN
                    } else {
                        v.trunc() as i64
                    }));
                } else {
                    out.push(ITok::Num(dec.parse::<i64>().ok()?));
                }
            }
            continue;
        }
        if c.is_alphabetic() || c == '_' {
            let start = i;
            i += 1;
            // 标识符 = 非空白且不遇 `Symbols.IDENT_TERMINATORS` 为止（`·`、CJK
            // 都是普通名字符 —— `P1068纯狐邸·中庭` 曾被 `·` 截断致整条折不出）。
            while i < chars.len() && !is_ident_break(chars[i]) {
                i += 1;
            }
            out.push(ITok::Ident(chars[start..i].iter().collect()));
            continue;
        }
        if c == '<' && i + 1 < chars.len() && chars[i + 1] == '<' {
            out.push(ITok::Op('L'));
            i += 2;
            continue;
        }
        if c == '>' && i + 1 < chars.len() && chars[i + 1] == '>' {
            out.push(ITok::Op('R'));
            i += 2;
            continue;
        }
        if matches!(c, '+' | '-' | '*' | '/' | '%' | '&' | '|' | '^' | '(' | ')' | ',') {
            out.push(ITok::Op(c));
            i += 1;
            continue;
        }
        return None;
    }
    Some(out)
}

/// 标识符截断位：空白 + Kotlin `IDENT_TERMINATORS`（`is_label_sep` 同一张表）。
fn is_ident_break(c: char) -> bool {
    c.is_whitespace() || is_label_sep(c)
}

/// `CellWidth.displayCodePoint` 的 Rust 同解（`core-vm/.../host/CellWidth.kt:105-109, 801-811`）：
/// TAB = 8 格、增补平面 = 4 格、CP932 半角四档 = 1 格、其余 = 2 格。
fn display_cells(s: &str) -> i64 {
    s.chars()
        .map(|c| {
            let cp = c as u32;
            if cp == 9 {
                8
            } else if cp > 0xFFFF {
                4
            } else if (0x20..=0x7E).contains(&cp)
                || (0xFF61..=0xFF9F).contains(&cp)
                || cp <= 0x1F
                || cp == 0x7F
                || cp == 0x80
                || cp == 0x00A5
                || cp == 0x203E
            {
                1
            } else {
                2
            }
        })
        .sum()
}

/// `GETLINESTR(s)`：把 `s` 重复/裁剪到 `consoleWidth` 个显示格（Kotlin `getLineStr`）。
fn pad_to_cells(s: &str, width: i64) -> String {
    let mut cells = display_cells(s);
    if cells <= 0 {
        return s.to_string();
    }
    let mut out = s.to_string();
    while cells < width {
        out.push_str(s);
        cells += display_cells(s);
    }
    while cells > width {
        if out.pop().is_none() {
            break;
        }
        cells = display_cells(&out);
    }
    out
}

struct IntParser<'a> {
    toks: &'a [ITok],
    pos: usize,
    vars: &'a BTreeMap<String, i64>,
    ctx: Option<&'a DimCtx>,
}

impl<'a> IntParser<'a> {
    fn peek(&self) -> Option<&ITok> {
        self.toks.get(self.pos)
    }

    fn expr(&mut self, min_prec: u8) -> Option<i64> {
        let mut lhs = self.unary()?;
        loop {
            let (op, prec) = match self.peek() {
                Some(ITok::Op(c)) => match c {
                    // Kotlin `bitExpr`（`UserVariables.kt:1540-1552`）：`& | ^` 同一优先级、左结合；
                    // `shiftExpr` 的移位优先级更低（操作数是 additive）。
                    '|' | '^' | '&' => (*c, 3),
                    'L' | 'R' => (*c, 4),
                    '+' | '-' => (*c, 5),
                    '*' | '/' | '%' => (*c, 6),
                    _ => break,
                },
                _ => break,
            };
            if prec < min_prec {
                break;
            }
            self.pos += 1;
            let rhs = self.expr(prec + 1)?;
            lhs = match op {
                '*' => lhs.wrapping_mul(rhs),
                '/' => {
                    if rhs == 0 {
                        return None;
                    }
                    lhs / rhs
                }
                '%' => {
                    if rhs == 0 {
                        return None;
                    }
                    lhs % rhs
                }
                '+' => lhs.wrapping_add(rhs),
                '-' => lhs.wrapping_sub(rhs),
                '|' => lhs | rhs,
                '^' => lhs ^ rhs,
                '&' => lhs & rhs,
                'L' => lhs.wrapping_shl((rhs & 63) as u32),
                'R' => lhs.wrapping_shr((rhs & 63) as u32),
                _ => unreachable!(),
            };
        }
        Some(lhs)
    }

    fn unary(&mut self) -> Option<i64> {
        match self.peek() {
            Some(ITok::Op('-')) => {
                self.pos += 1;
                Some(-self.unary()?)
            }
            Some(ITok::Op('+')) => {
                self.pos += 1;
                self.unary()
            }
            Some(ITok::Op('(')) => {
                self.pos += 1;
                let v = self.expr(0)?;
                match self.peek() {
                    Some(ITok::Op(')')) => {
                        self.pos += 1;
                        Some(v)
                    }
                    _ => None,
                }
            }
            Some(ITok::Num(v)) => {
                let v = *v;
                self.pos += 1;
                Some(v)
            }
            Some(ITok::Ident(name)) => {
                let name = name.clone();
                self.pos += 1;
                if matches!(self.peek(), Some(ITok::Op('('))) {
                    self.pos += 1;
                    let v = self.call(&name)?;
                    match self.peek() {
                        Some(ITok::Op(')')) => {
                            self.pos += 1;
                            Some(v)
                        }
                        _ => None,
                    }
                } else {
                    Some(*self.vars.get(&name.to_uppercase())?)
                }
            }
            Some(ITok::Str(_)) => None,
            _ => None,
        }
    }

    /// 装载期可折函数 —— 与 Kotlin `PureStaticDimFunctionFolder.foldInt` **逐支对齐**。
    ///
    /// 名单由 `specs/foldable-functions.tsv` 的 `supported` 行钉住（两侧测试都读它），
    /// 任何一侧多一支/少一支都会红。此前两侧各写一份硬编码名单，正是 STRLENS 事故的根因。
    fn call(&mut self, name: &str) -> Option<i64> {
        // 没有折叠面 = 一个函数都不折（Kotlin `DimParseConfig.functionFolder == null` 的口径）。
        // 必须放在最前面：COLOR_FROMNAME / POWER / STRLENSU / UNICODE 的实现本身不需要
        // 配置数据，若漏了这道闸，它们会在侧车 `constants` 段（folder=None）偷偷生效，
        // 让 Rust 腿偏离「无折叠面」的逐字节口径（2026-12-14 eraTW 红线实测：
        // LIST_COLOR_DEFAULT 多出一条 ⇒ meta +38 B）。
        if self.ctx.is_none() {
            return None;
        }
        match name.to_uppercase().as_str() {
            // `POWER(a,b)`：Kotlin 对 NaN / 无穷 / Int64 越界抛 CodeEE ⇒ 折叠层返回 None。
            // Rust 的 `as i64` 是饱和转换，直接照搬会静默折出 9223372036854775807。
            "POWER" => {
                let a = self.expr(0)?;
                self.comma()?;
                let b = self.expr(0)?;
                let d = (a as f64).powf(b as f64);
                if d.is_nan() || d.is_infinite()
                    || d >= 9.223372036854776E18 || d <= -9.223372036854776E18
                {
                    return None;
                }
                Some(d as i64)
            }
            // `VARSIZE("X"[,dim])`：实参必须是字符串字面量（Kotlin 只接 StrArg）；
            // 下标越界 = 不折叠（Kotlin `dims.getOrNull(n)`），**不得回落第 0 维**。
            "VARSIZE" => {
                let key = match self.peek() {
                    Some(ITok::Str(s)) => s.clone(),
                    _ => return None,
                };
                self.pos += 1;
                let mut dim = 0usize;
                if matches!(self.peek(), Some(ITok::Op(','))) {
                    self.pos += 1;
                    dim = self.expr(0)?.max(0) as usize;
                }
                let sizes = self.ctx?.var_sizes.get(&key.to_uppercase())?;
                sizes.get(dim).copied()
            }
            // 三个装载期取色函数：实参必须**空表**（原版 argumentTypeArray 为空，
            // 多传一个就是 TooManyArguments）；Kotlin 还统一 `and 0xFFFFFF`。
            "GETDEFCOLOR" | "GETDEFBGCOLOR" | "GETFOCUSCOLOR" => {
                if matches!(self.peek(), Some(ITok::Op(','))) {
                    return None;
                }
                let ctx = self.ctx?;
                let v = match name.to_uppercase().as_str() {
                    "GETDEFCOLOR" => ctx.def_fore,
                    "GETDEFBGCOLOR" => ctx.def_back,
                    _ => ctx.focus,
                }?;
                Some(v & 0xFFFFFF)
            }
            // `COLOR_FROMNAME("名")`：色名表与 Kotlin 同源（specs/color-names.tsv）。
            // transparent 装载期抛 CodeEE ⇒ None；未知名返回 -1（原版 :3832）。
            "COLOR_FROMNAME" => {
                let s = match self.peek() {
                    Some(ITok::Str(s)) => s.clone(),
                    _ => return None,
                };
                self.pos += 1;
                if s.eq_ignore_ascii_case(crate::color_names::TRANSPARENT) {
                    return None;
                }
                Some(crate::color_names::rgb_or_unknown(&s))
            }
            // `GETNUM(变量, "名"[,pos])`：第一参必须是裸标识符、第二参必须是字符串字面量
            // （Kotlin 只接 IdentArg + StrArg）。查表序与原版一致：内置表 → `变量@pos` 的
            // ERD 表 → 内置表在册但未命中返回 -1 → 表全缺席不折叠。
            "GETNUM" => {
                let table = match self.peek() {
                    Some(ITok::Ident(s)) => s.clone(),
                    _ => return None,
                };
                self.pos += 1;
                self.comma()?;
                let key = match self.peek() {
                    Some(ITok::Str(s)) => s.clone(),
                    _ => return None,
                };
                self.pos += 1;
                let pos = if matches!(self.peek(), Some(ITok::Op(','))) {
                    self.pos += 1;
                    Some(self.expr(0)?)
                } else {
                    None
                };
                let ctx = self.ctx?;
                let upper = table.to_uppercase();
                let builtin = ctx.keywords.get(&upper);
                if let Some(v) = builtin.and_then(|m| m.get(&key)) {
                    return Some(*v);
                }
                let erd_key = match pos {
                    Some(p) => format!("{upper}@{p}"),
                    None => upper.clone(),
                };
                if let Some(erd) = ctx.keywords.get(&erd_key) {
                    return Some(erd.get(&key).copied().unwrap_or(-1));
                }
                if builtin.is_some() { Some(-1) } else { None }
            }
            // `STRLENS` / `STRLENSU`：实参走**已折字符串段**（字面量拼接、嵌套
            // `GETLINESTR`/`UNICODE`），与 Kotlin `callArgs` 的 `reduceStr` 同口径。
            // 语料实形 `STRLENS(GETLINESTR("="))` 在 eramegaten 两处命中。
            "STRLENS" | "STRLENSU" => {
                let s = self.string_arg()?;
                if name.eq_ignore_ascii_case("STRLENSU") {
                    Some(s.encode_utf16().count() as i64)
                } else {
                    Some(crate::ms932::strlen_lang(&s, self.ctx?.lang_codepage) as i64)
                }
            }
            _ => None,
        }
    }

    /// 字符串实参段：字面量拼接 + 可折字符串函数（`GETLINESTR` / `UNICODE`）。
    fn string_arg(&mut self) -> Option<String> {
        let mut out = self.string_operand()?;
        while matches!(self.peek(), Some(ITok::Op('+'))) {
            self.pos += 1;
            out.push_str(&self.string_operand()?);
        }
        Some(out)
    }

    fn string_operand(&mut self) -> Option<String> {
        let name = match self.peek()? {
            ITok::Str(s) => {
                let s = s.clone();
                self.pos += 1;
                return Some(s);
            }
            ITok::Ident(n) => n.clone(),
            _ => return None,
        };
        self.pos += 1;
        if !matches!(self.peek(), Some(ITok::Op('('))) {
            return None;
        }
        self.pos += 1;
        let out = match name.to_uppercase().as_str() {
            "GETLINESTR" => {
                let s = self.string_arg()?;
                if s.is_empty() {
                    return None; // 原版空串抛 CodeEE
                }
                let width = self.ctx?.console_width;
                if width <= 0 { s } else { pad_to_cells(&s, width) }
            }
            "UNICODE" => {
                let code = self.expr(0)?;
                if !(0..=65535).contains(&code) {
                    return None;
                }
                if (code < 31 && code != 10 && code != 13) || (127..=159).contains(&code) {
                    String::new()
                } else {
                    char::from_u32(code as u32)?.to_string()
                }
            }
            _ => return None,
        };
        if !matches!(self.peek(), Some(ITok::Op(')'))) {
            return None;
        }
        self.pos += 1;
        Some(out)
    }

    fn var_name_arg(&mut self) -> Option<String> {
        let t = match self.peek() {
            Some(ITok::Str(s)) | Some(ITok::Ident(s)) => s.clone(),
            _ => return None,
        };
        self.pos += 1;
        Some(t)
    }

    fn comma(&mut self) -> Option<()> {
        if matches!(self.peek(), Some(ITok::Op(','))) {
            self.pos += 1;
            Some(())
        } else {
            None
        }
    }
}

// ---------------------------------------------------------------------------
// data-sections（段 3 语句池）
// ---------------------------------------------------------------------------

fn data_sections(program: &Program<'_>) -> Vec<(i64, String)> {
    let Some(pool) = &program.stmts else {
        return Vec::new();
    };
    let code_of = |s: &Stmt| -> &str {
        pool.strings
            .get(s.code as usize)
            .map(String::as_str)
            .unwrap_or("")
    };
    let mut out = Vec::new();
    let mut i = 0usize;
    while i < pool.stmts.len() {
        let s = &pool.stmts[i];
        let head_code = code_of(s);
        if !(s.tag == 3
            || (s.tag == 37 && head_code.eq_ignore_ascii_case("STRDATA")))
        {
            i += 1;
            continue;
        }
        let idx = i as i64;
        i += 1;
        let mut groups: Vec<Vec<String>> = Vec::new();
        while i < pool.stmts.len() {
            let t = &pool.stmts[i];
            let code = code_of(t);
            if t.tag == 30 && code.eq_ignore_ascii_case("ENDDATA") {
                i += 1;
                break;
            }
            if t.tag == 29 && code.eq_ignore_ascii_case("DATALIST") {
                i += 1;
                let mut group = Vec::new();
                while i < pool.stmts.len() {
                    let g = &pool.stmts[i];
                    let gc = code_of(g);
                    if g.tag == 29 && gc.eq_ignore_ascii_case("ENDLIST") {
                        i += 1;
                        break;
                    }
                    if g.tag == 37 {
                        group.push(data_item(pool, g));
                    }
                    i += 1;
                }
                groups.push(group);
                continue;
            }
            if t.tag == 37 {
                groups.push(vec![data_item(pool, t)]);
                i += 1;
                continue;
            }
            break;
        }
        let atom = format!(
            "({})",
            groups
                .iter()
                .map(|g| format!("({})", g.join(" ")))
                .collect::<Vec<_>>()
                .join(" ")
        );
        out.push((idx, atom));
    }
    out
}

/// `DATA`/`DATAFORM` 的取值表达式（`CorpusCompile.kt:2280-2284`）：类字段文本优先
/// （`DATA 文本` 的 `const_str`），为空时回落到参数记录的表达式节点（`DATAFORM`）。
fn data_item(pool: &StmtPool, s: &Stmt) -> String {
    let code = pool
        .strings
        .get(s.code as usize)
        .map(String::as_str)
        .unwrap_or("");
    // DATAFORM 的类字段是 `arg.const_str()`（空），真值是语句参数的表达式节点
    // （`CorpusCompile.kt:2282-2285`）；其余 DATA/STRDATA 走段内串表文本，位置恒 -1/-1。
    if code.eq_ignore_ascii_case("DATAFORM") {
        if let Some(arg) = &s.arg {
            if let ArgBody::One(n) = arg.body {
                return encode_node(pool, n);
            }
        }
        return "(str \"\" -1 -1)".to_string();
    }
    if let StmtBody::One(n) = s.body {
        if let Some(text) = pool.strings.get(n as usize) {
            return format!("(str {} -1 -1)", crate::meta_gen::quote(text));
        }
    }
    "(str \"\" -1 -1)".to_string()
}

fn encode_node(pool: &StmtPool, idx: u32) -> String {
    let Some(n) = pool.nodes.get(idx as usize) else {
        return "(null 1 -1 -1)".to_string();
    };
    match n {
        ExprNode::IntLiteral { value, line, col } => {
            format!("(int {value} {line} {col})")
        }
        ExprNode::StrLiteral { value, line, col } => {
            format!("(str {} {line} {col})", crate::meta_gen::quote(value))
        }
        ExprNode::FloatLiteral { bits, line, col } => {
            let v = f64::from_bits(*bits as u64);
            format!(
                "(float {} {line} {col})",
                crate::java_float::java_double_to_string(v)
            )
        }
        ExprNode::NullTerm { is_int, line, col } => {
            format!("(null {} {line} {col})", bit(*is_int))
        }
        ExprNode::VarRef {
            name,
            sub_key,
            operand_type,
            is_no_arg,
            is_const,
            indices,
            line,
            col,
        } => {
            let sub = match sub_key {
                Some(s) => crate::meta_gen::quote(s),
                None => "-".to_string(),
            };
            format!(
                "(var {} {} {} {} {} {line} {col} {})",
                crate::meta_gen::quote(name),
                sub,
                type_of_wire(*operand_type),
                bit(*is_no_arg),
                bit(*is_const),
                encode_list(pool, indices),
            )
        }
        ExprNode::KeywordIndexArg {
            expr,
            var_name,
            dim,
            line,
            col,
        } => format!(
            "(kidx {} {dim} {line} {col} {})",
            crate::meta_gen::quote(var_name),
            encode_node(pool, *expr),
        ),
        ExprNode::FuncCall {
            name,
            operand_type,
            args,
            line,
            col,
        } => format!(
            "(call {} {} {line} {col} {})",
            crate::meta_gen::quote(name),
            type_of_wire(*operand_type),
            encode_opt_list(pool, args),
        ),
        ExprNode::Unary {
            op,
            operand,
            line,
            col,
        } => format!(
            "(unary {op} {line} {col} {})",
            encode_node(pool, *operand)
        ),
        ExprNode::UnaryAfter {
            op,
            operand,
            line,
            col,
        } => format!(
            "(unarya {op} {line} {col} {})",
            encode_node(pool, *operand)
        ),
        ExprNode::Binary {
            op,
            left,
            right,
            operand_type,
            line,
            col,
        } => format!(
            "(binary {op} {} {line} {col} {} {})",
            type_of_wire(*operand_type),
            encode_node(pool, *left),
            encode_node(pool, *right),
        ),
        ExprNode::Ternary {
            cond,
            if_true,
            if_false,
            operand_type,
            line,
            col,
        } => format!(
            "(tern {} {line} {col} {} {} {})",
            type_of_wire(*operand_type),
            encode_node(pool, *cond),
            encode_node(pool, *if_true),
            encode_node(pool, *if_false),
        ),
        ExprNode::FormString { parts, line, col } => format!(
            "(form {line} {col} ({}))",
            parts
                .iter()
                .map(|p| encode_part(pool, p))
                .collect::<Vec<_>>()
                .join(" ")
        ),
    }
}

fn encode_part(pool: &StmtPool, p: &FormPart) -> String {
    match p {
        FormPart::Text(s) => format!("(\"t\" {})", crate::meta_gen::quote(s)),
        FormPart::Embedded { ast, conv } => format!(
            "(\"e\" {} {})",
            encode_node(pool, *ast),
            encode_conv(pool, conv)
        ),
    }
}

fn encode_conv(pool: &StmtPool, c: &FormConv) -> String {
    match c {
        FormConv::Curly { width, align_left } => format!(
            "(curly {} {})",
            width.map(|w| encode_node(pool, w)).unwrap_or_else(|| "-".to_string()),
            bit(*align_left)
        ),
        FormConv::Percent { width, align_left } => format!(
            "(percent {} {})",
            width.map(|w| encode_node(pool, w)).unwrap_or_else(|| "-".to_string()),
            bit(*align_left)
        ),
        FormConv::YenAt { if_true, if_false } => format!(
            "(yenat {} {})",
            encode_node(pool, *if_true),
            encode_node(pool, *if_false)
        ),
    }
}

fn encode_list(pool: &StmtPool, items: &[u32]) -> String {
    format!(
        "({})",
        items
            .iter()
            .map(|i| encode_node(pool, *i))
            .collect::<Vec<_>>()
            .join(" ")
    )
}

fn encode_opt_list(pool: &StmtPool, items: &[u32]) -> String {
    format!(
        "({})",
        items
            .iter()
            .map(|i| {
                if *i == crate::ir::NONE_REF {
                    "-".to_string()
                } else {
                    encode_node(pool, *i)
                }
            })
            .collect::<Vec<_>>()
            .join(" ")
    )
}

fn bit(b: bool) -> &'static str {
    if b {
        "1"
    } else {
        "0"
    }
}

fn type_of_wire(wire: u8) -> &'static str {
    if wire == 0 {
        "0"
    } else {
        "1"
    }
}

// ---------------------------------------------------------------------------
// 默认值 / 签名
// ---------------------------------------------------------------------------

fn encode_expr_at(e: &Expr, line: i32, col: Option<i32>) -> String {
    match e {
        Expr::IntLiteral(v, el, ec) => {
            let (l, c) = pos_of(*el, *ec, line, col);
            format!("(int {v} {l} {c})")
        }
        Expr::StrLiteral(s, el, ec) => {
            let (l, c) = pos_of(*el, *ec, line, col);
            format!("(str {} {l} {c})", crate::meta_gen::quote(s))
        }
        Expr::FloatLiteral(v, el, ec) => {
            let (l, c) = pos_of(*el, *ec, line, col);
            format!(
                "(float {} {l} {c})",
                crate::java_float::java_double_to_string(*v)
            )
        }
        _ => "-".to_string(),
    }
}

fn pos_of(el: i32, ec: i32, line: i32, col: Option<i32>) -> (i32, i32) {
    match col {
        Some(c) if el < 0 => (line, c),
        _ => (el, ec),
    }
}

/// Kotlin data class `Expr.toString()`（`SignatureExport.defaultOf` 的 LITERAL 文本）。
fn default_literal_at(e: &Expr, line: i32, col: Option<i32>) -> String {
    match e {
        Expr::IntLiteral(v, el, ec) => {
            let (l, c) = pos_of(*el, *ec, line, col);
            format!("IntLiteral(value={v}, line={l}, col={c})")
        }
        Expr::StrLiteral(s, el, ec) => {
            let (l, c) = pos_of(*el, *ec, line, col);
            format!("StrLiteral(value={s}, line={l}, col={c})")
        }
        Expr::FloatLiteral(v, el, ec) => {
            let (l, c) = pos_of(*el, *ec, line, col);
            format!(
                "FloatLiteral(value={}, line={l}, col={c})",
                crate::java_float::java_double_to_string(*v)
            )
        }
        other => format!("{other:?}"),
    }
}

fn strip_subscript(param: &str) -> &str {
    param.split_once(':').map(|(n, _)| n).unwrap_or(param)
}

fn param_type_code(name: &str) -> char {
    let u = name.to_uppercase();
    if u.starts_with("ARGS") {
        'S'
    } else if u.starts_with("ARGF") {
        'F'
    } else if u.starts_with("ARG") {
        'I'
    } else {
        'U'
    }
}

fn signature_section(sigs: &[(String, String)]) -> String {
    if sigs.is_empty() {
        return String::new();
    }
    let mut sorted: Vec<(&(String, String), Vec<u16>)> = sigs
        .iter()
        .map(|s| (s, crate::utf16_order::utf16_units(&s.0).collect()))
        .collect();
    sorted.sort_by(|a, b| a.1.cmp(&b.1));
    let mut out = String::new();
    out.push_str("signatures ");
    out.push_str(&sorted.len().to_string());
    out.push('\n');
    for ((k, v), _) in sorted {
        out.push_str("signature ");
        out.push_str(k);
        out.push(' ');
        out.push_str(v);
        out.push('\n');
    }
    out
}

// ---------------------------------------------------------------------------
// emuera.config
// ---------------------------------------------------------------------------

fn save_in_binary(game_root: &Path) -> bool {
    // 原版 `ConfigData.LoadConfig` 的**三层链**（spec: `ConfigData.cs:479-510`，Kotlin 同位
    // `RootedBuiltinHost.configOverrides` / `EmueraConfigParser.loadChainFromDisk`）：
    //   CSV/_default.config（缺则 CSV/default.config）→ ExeDir/emuera.config → CSV/_fixed.config（缺则 fixed.config）
    // 后层覆盖前层。此前只看 `emuera.config` 一层 ⇒ 语料把该值写在 CSV 配置里时全部漏读
    // （实测 eraMaouEx `CSV/_fixed.config` = YES、eratohoymaem staging `_default`/`_fixed` = YES，
    // 而 queen `_default` = NO；meta 的 `dim-config` 位因此三款分别是 1/1/0）。
    //
    // 2026-12-10 收口：层定位与取值折法**统一走** `config::chain_files` / `config::chain_value`
    // （与词法器开关同一份实现）—— 本函数原先把这段链手写第二遍，正是「两处口径漂移」的来源。
    crate::config::chain_value(
        game_root,
        &[
            "USE THE BINARY FORMAT FOR SAVING DATA",
            "セーブデータをバイナリ形式で保存する",
        ],
    )
    .and_then(|v| parse_bool(&v))
    .unwrap_or(false)
}

fn parse_bool(raw: &str) -> Option<bool> {
    if let Ok(n) = raw.parse::<i64>() {
        return Some(n != 0);
    }
    match raw.to_uppercase().as_str() {
        "YES" | "TRUE" | "前" => Some(true),
        "NO" | "FALSE" | "後" => Some(false),
        _ => None,
    }
}

/// 供单测 / 调试：把模型字段拼成可断言的小片段。
#[cfg(test)]
mod tests {
    use super::*;

    /// 与 Kotlin `FoldSpecCoverageTest` 读**同一份** `specs/foldable-functions.tsv`：
    /// supported 行必须由本侧折叠器真折出，spec-gap 行必须折不出。名单漏接/多接必红。
    #[test]
    fn fold_spec_coverage_matches_kotlin() {
        const SPEC: &str = include_str!("../../../specs/foldable-functions.tsv");
        let mut ctx = DimCtx {
            var_sizes: [("CFLAG".to_string(), vec![100i64, 200i64])].into_iter().collect(),
            keywords: [(
                "TALENT".to_string(),
                [("人类".to_string(), 190i64)].into_iter().collect(),
            )].into_iter().collect(),
            def_fore: Some(0xC0C0C0),
            def_back: Some(0),
            focus: Some(0xFFFF00),
            console_width: 199,
            lang_codepage: 932,
        };
        let vars = BTreeMap::new();
        let strs = BTreeMap::new();
        let supported_int = [
            "VARSIZE(\"CFLAG\")", "POWER(2,10)", "COLOR_FROMNAME(\"dimgray\")",
            "GETNUM(TALENT, \"人类\")", "STRLENS(\"abc\")", "STRLENSU(\"abc\")",
            "GETDEFCOLOR()", "GETDEFBGCOLOR()", "GETFOCUSCOLOR()",
        ];
        let supported_str = ["UNICODE(65)", "GETLINESTR(\"=\")"];
        let mut seen = 0usize;
        for line in SPEC.lines() {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') { continue; }
            let cols: Vec<&str> = line.split('\t').collect();
            let (name, ret, status) = (cols[0], cols[1], cols[2]);
            let expr = format!("{name}()");
            let got = if ret == "str" {
                eval_str_ctx(&expr, &strs, &vars, Some(&ctx))
            } else {
                eval_int_ctx(&expr, &vars, Some(&ctx)).map(|v| v.to_string())
            };
            if status == "supported" {
                seen += 1;
                let probe = if ret == "str" {
                    supported_str.iter().find(|p| p.starts_with(name))
                } else {
                    supported_int.iter().find(|p| p.starts_with(name))
                };
                let probed = match probe {
                    Some(p) if ret == "str" => eval_str_ctx(p, &strs, &vars, Some(&ctx)),
                    Some(p) => eval_int_ctx(p, &vars, Some(&ctx)).map(|v| v.to_string()),
                    None => None,
                };
                assert!(probed.is_some(), "{name} 列在 supported 但 Rust 折不出");
            } else {
                assert!(got.is_none(), "{name} 列在 spec-gap 但 Rust 折出了 {got:?}");
            }
        }
        assert_eq!(seen, 11, "supported 必须是 9 支 int + 2 支 str");
        // 顺带钉住嵌套可折实参（eramegaten 的 STRLENS(GETLINESTR("=")) 现场）。
        ctx.console_width = 199;
        let nested = eval_int_ctx("STRLENS(GETLINESTR(\"=\"))", &vars, Some(&ctx));
        assert_eq!(nested, Some(199), "STRLENS(GETLINESTR(...)) 必须折出 199");
    }

    /// 「无折叠面 = 一个函数都不折」的闸。2026-12-14 eraTW 红线漂移就是漏了这道闸：
    /// COLOR_FROMNAME 不需要配置数据，于是在侧车 `constants` 段（folder=None）也折出了
    /// LIST_COLOR_DEFAULT，meta +38 B。Kotlin 的判据是 functionFolder 是否为 null，
    /// Rust 必须在 `call()` 入口统一挡住，不能靠各分支自己记得检查 ctx。
    #[test]
    fn no_folder_never_folds_any_function() {
        let vars = BTreeMap::new();
        let strs = BTreeMap::new();
        for expr in [
            "POWER(2,10)", "COLOR_FROMNAME(\"dimgray\")", "STRLENSU(\"abc\")",
            "STRLENS(\"abc\")", "VARSIZE(\"X\")", "GETNUM(TALENT, \"人类\")",
            "UNICODE(65)", "GETDEFCOLOR()",
        ] {
            assert_eq!(eval_int_ctx(expr, &vars, None), None, "{expr} 在无折叠面时不得折出");
        }
        assert_eq!(eval_str_ctx("UNICODE(65)", &strs, &vars, None), None);
        assert_eq!(eval_str_ctx("GETLINESTR(\"=\")", &strs, &vars, None), None);
    }

    /// 两张常量表必须**并存且口径不同**（2026-12-14 真机事故的 Rust 侧回归钉）：
    /// 侧车 `constants` 段不收 VARSIZE/STRLENS 型 ERH 常量（与 Kotlin `sizeConsts(table)`
    /// 逐字节同解），解析面要折出 `SKILL_GENRE_NUM=6` / `MAX_CHARANAME_LENGTH=17`，
    /// 否则引用它们的 9 条私有 `#DIM`（スキルNO群 …）会整条消失。
    #[test]
    fn size_consts_keeps_sidecar_and_resolved_faces_apart() {
        let macros = BTreeMap::new();
        let decls = vec![
            DimDecl {
                name: "SKILL_GENRE_NUM".into(),
                is_str: false,
                keywords: vec!["CONST".into()],
                dims: vec![],
                initializer: Some("VARSIZE(\"SKILL_GENRE_ENG\")".into()),
            },
            DimDecl {
                name: "MAX_CHARANAME_LENGTH".into(),
                is_str: false,
                keywords: vec!["CONST".into()],
                dims: vec![],
                initializer: Some("STRLENS(\"スターサファイア\") + 1".into()),
            },
        ];
        let ctx = DimCtx {
            var_sizes: [("SKILL_GENRE_ENG".to_string(), vec![6i64])]
                .into_iter()
                .collect(),
            def_fore: None,
            keywords: BTreeMap::new(),
            def_back: None,
            focus: None,
            console_width: 199,
            lang_codepage: 932,
        };

        let sidecar = size_consts(&macros, &decls, None);
        assert!(!sidecar.contains_key("SKILL_GENRE_NUM"), "侧车段不得接折叠面");
        assert!(!sidecar.contains_key("MAX_CHARANAME_LENGTH"), "侧车段不得接折叠面");

        let resolved = size_consts(&macros, &decls, Some(&ctx));
        assert_eq!(resolved.get("SKILL_GENRE_NUM"), Some(&6));
        assert_eq!(resolved.get("MAX_CHARANAME_LENGTH"), Some(&17));
    }

    /// 同名事件多定义的私有声明折并（Kotlin `mergePrivateSpec`，锚 `LabelDictionary.cs:87-119`）：
    /// 维数逐维取最大、其余标志取首定义、初值取元素较多的一份。
    #[test]
    fn merge_private_spec_takes_per_dim_max_and_keeps_base_flags() {
        let base = PrivateDim {
            name: "LCOUNT".into(),
            is_str: false,
            is_const: false,
            is_ref: false,
            is_global: false,
            is_savedata: false,
            is_chara: false,
            is_static: true,
            is_float: false,
            dims: vec![3],
            defaults_int: Some(vec![1, 2]),
            defaults_str: None,
        };
        let other = PrivateDim {
            name: "LCOUNT".into(),
            is_str: false,
            is_const: false,
            is_ref: false,
            is_global: false,
            is_savedata: false,
            is_chara: false,
            is_static: false, // 差异位：合并后应取首定义（true）
            is_float: false,
            dims: vec![5],
            defaults_int: Some(vec![7]),
            defaults_str: Some(vec!["x".into()]),
        };
        let m = merge_private_spec(&base, &other);
        assert_eq!(m.dims, vec![5], "维数逐维取最大");
        assert!(m.is_static, "其余标志取首定义");
        assert_eq!(m.defaults_int, Some(vec![1, 2]), "初值取元素较多的那份（同长取首定义）");
        assert_eq!(m.defaults_str, Some(vec!["x".into()]), "首定义没有的初值取另一份");
        // 差异文案逐字对齐 Kotlin `describePrivateSpecDiff`（字段序 + 、分隔 + 是/否）。
        assert_eq!(
            describe_private_spec_diff(&base, &other),
            "isStatic 是≠否、初值(整数) [1, 2]≠[7]、初值(字符串) 无≠[\"x\"]、dims 3≠5"
        );
        // 完全一致 ⇒ 空串（告警文案走「，声明与首定义相同」那一支）。
        assert!(describe_private_spec_diff(&base, &base).is_empty());
    }

    #[test]
    fn int_eval_handles_arith_and_hex() {
        let vars = BTreeMap::new();
        assert_eq!(eval_int("7", &vars), Some(7));
        assert_eq!(eval_int("0x10 + 2 * 3", &vars), Some(22));
        assert_eq!(eval_int("(1 + 2) * 3", &vars), Some(9));
        assert_eq!(eval_int("8 / 3", &vars), Some(2));
    }

    #[test]
    fn str_literal_roundtrip() {
        assert_eq!(parse_str_literal("\"a\\\"b\""), Some("a\"b".to_string()));
        assert_eq!(parse_str_literal("\"x\" + \"y\""), None);
    }

    #[test]
    fn private_dim_bits_match_fixture() {
        let consts = BTreeMap::new();
        let strs = BTreeMap::new();
        let ctx = DimCtx {
            var_sizes: Default::default(),
            def_fore: None,
            keywords: Default::default(),
            def_back: None,
            focus: None,
            console_width: 199,
            lang_codepage: 932,
        };
        let d = parse_private_dim("#DIM SC_LOCAL, 2", &consts, &strs, &ctx).unwrap();
        let atom = encode_private_dim("SC_ALPHA", &d);
        assert_eq!(atom, "\"SC_ALPHA\" \"SC_LOCAL\" 0 0 0 0 0 0 1 1 0 2 - -");
    }

    #[test]
    fn private_dim_folds_globals_functions_and_str_consts() {
        let consts: BTreeMap<String, i64> =
            [("P1068纯狐邸·中庭".to_string(), 1068i64)].into_iter().collect();
        let strs: BTreeMap<String, String> = [
            ("EFFNAME_SPLIT".to_string(), ",".to_string()),
            ("OPR_其他".to_string(), "其他".to_string()),
        ]
        .into_iter()
        .collect();
        let ctx = DimCtx {
            def_fore: None,
            var_sizes: [("DLC_TOGGLE".to_string(), vec![200i64, 10i64])]
                .into_iter()
                .collect(),
            keywords: [(
                "TALENT".to_string(),
                [("人类".to_string(), 190i64), ("神霊".to_string(), 193i64)]
                    .into_iter()
                    .collect(),
            )]
            .into_iter()
            .collect(),
            def_back: None,
            focus: None,
            console_width: 199,
            lang_codepage: 932,
        };
        // VARSIZE 尺寸段 + POWER/COLOR 函数初值 + `·` 标识符（基线 nLoc / C_G_END 形态）。
        let d = parse_private_dim("#DIM C_List, VARSIZE(\"DLC_Toggle\")", &consts, &strs, &ctx)
            .unwrap();
        assert_eq!(d.dims, vec![200]);
        let d = parse_private_dim(
            "#DIM CONST C_G_END = POWER(2 , 32) - 1",
            &consts,
            &strs,
            &ctx,
        )
        .unwrap();
        assert_eq!(d.defaults_int.as_deref(), Some(&[4294967295i64][..]));
        let d = parse_private_dim(
            "#DIM nLoc = 1068, P1068纯狐邸·中庭",
            &consts,
            &strs,
            &ctx,
        )
        .unwrap();
        assert_eq!(d.defaults_int.as_deref(), Some(&[1068i64, 1068i64][..]));
        // GETNUM 关键字表 + 字符串常量名初值。
        let d = parse_private_dim(
            "#DIM CONST C_REF_TALENT = GETNUM(TALENT, \"神霊\")",
            &consts,
            &strs,
            &ctx,
        )
        .unwrap();
        assert_eq!(d.defaults_int.as_deref(), Some(&[193i64][..]));
        let d = parse_private_dim(
            "#DIMS CONST C_SPLITWORD = EFFNAME_SPLIT",
            &consts,
            &strs,
            &ctx,
        )
        .unwrap();
        assert_eq!(d.defaults_str.as_deref(), Some(&[",".to_string()][..]));
        let d = parse_private_dim(
            "#DIMS METH, 2 = \"a\", OPR_其他",
            &consts,
            &strs,
            &ctx,
        )
        .unwrap();
        assert_eq!(d.defaults_str.as_deref(), Some(&["a".to_string(), "其他".to_string()][..]));
        // 折不出的项 ⇒ 整条丢弃（Kotlin CodeEE 口径），不再静默半折。
        assert!(parse_private_dim("#DIMS X = \"a\", UNRESOLVED", &consts, &strs, &ctx).is_none());
        // CONST 初值个数 ≠ 显式维 ⇒ 丢弃。
        assert!(parse_private_dim("#DIMS CONST Y, 3 = \"a\", \"b\"", &consts, &strs, &ctx).is_none());
        // 多维带初值 ⇒ 丢弃。
        assert!(parse_private_dim("#DIM Z, 2, 3 = 1", &consts, &strs, &ctx).is_none());
    }

    #[test]
    fn plain_number_covers_hex_and_rejects_ops() {
        assert!(is_plain_num("0xFFFFFF"));
        assert!(is_plain_num("9223372036854775"));
        assert!(!is_plain_num("-1"));
        assert!(!is_plain_num("POWER(2,3)"));
        assert!(!is_plain_num(""));
    }

    #[test]
    fn signature_render_matches_fixture() {
        // 例：`I,LSW50...,R,1|ret:I` 的编码口径由 core-vm 实现决定，这里只验 base64。
        assert_eq!(b64_url(b"IntLiteral(value=7, line=0, col=27)"),
            "SW50TGl0ZXJhbCh2YWx1ZT03LCBsaW5lPTAsIGNvbD0yNyk");
    }

    /// eraFL 残差（2026-12-11）：装载序（`getFiles` DFS：**同层文件先于同层子目录**）与
    /// 全路径码元序倒挂时，重复定义告警必须挂在**后到的那条定义**上、援引**首定义**。
    ///
    /// 实况：`QUEST/クエストデータ/QUEST_23_飛竜退治.ERB`（本层文件，装载序 3）先装，
    /// `QUEST/クエストデータ/QUEST_22_…/QUEST_22_….ERB`（子目录内文件，装载序 7）后装。
    /// 两条 `@QST_QUEST_22_ABORT` 定义在 125 / 131 行，两行等长 ⇒ 反向时字节数不变。
    #[test]
    fn duplicate_warning_blames_the_later_definition_not_the_path_order() {
        let p22 = "QUEST/クエストデータ/QUEST_22_ノアレルム辺境の賊徒/QUEST_22_ノアレルム辺境の賊徒.ERB";
        let p23 = "QUEST/クエストデータ/QUEST_23_飛竜退治.ERB";
        let rels = vec![p22.to_string(), p23.to_string()];
        // (rank, 文件下标, 文件内序, 名, 行号, 事件位)：下标 1（23）装载在先。
        let rows = vec![
            (7usize, 0usize, 0usize, "QST_QUEST_22_ABORT".to_string(), 131i64, false),
            (3usize, 1usize, 0usize, "QST_QUEST_22_ABORT".to_string(), 125i64, false),
        ];
        let got = duplicate_def_warnings(rows, &rels);
        assert_eq!(got.len(), 1, "同名非事件函数的两条定义只出 1 条告警");
        assert_eq!(got[0].0, p22, "告警必须挂在**后到的**那条定义上");
        assert_eq!(got[0].1, 131, "行号是后到定义的 1 基行号");
        assert_eq!(
            got[0].2,
            format!("函数\"@QST_QUEST_22_ABORT\"已经被定义过({p23}的125行)"),
            "文案援引首定义"
        );
    }

    /// 三条口径：事件函数不告警（同名事件按桶执行，不是覆盖）；第 3 次定义仍援引**首**定义。
    #[test]
    fn duplicate_warning_skips_event_labels_and_cites_first_definition() {
        let rels = vec!["A.ERB".to_string(), "B.ERB".to_string(), "C.ERB".to_string()];
        let rows = vec![
            (0usize, 0usize, 0usize, "FOO".to_string(), 10i64, false),
            (1usize, 1usize, 0usize, "FOO".to_string(), 20i64, false),
            (2usize, 2usize, 0usize, "FOO".to_string(), 30i64, false),
            (3usize, 0usize, 1usize, "EV_ONLY".to_string(), 40i64, true),
            (4usize, 1usize, 1usize, "EV_ONLY".to_string(), 50i64, true),
        ];
        let got = duplicate_def_warnings(rows, &rels);
        assert_eq!(got.len(), 2, "FOO 的两条被遮蔽定义各一条；事件组零告警");
        assert_eq!(got[0].0, "B.ERB");
        assert_eq!(got[0].2, "函数\"@FOO\"已经被定义过(A.ERB的10行)");
        assert_eq!(got[1].0, "C.ERB", "第 3 次定义仍报首定义");
        assert_eq!(got[1].2, "函数\"@FOO\"已经被定义过(A.ERB的10行)");
    }
}

fn b64_url(bytes: &[u8]) -> String {
    const T: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity((bytes.len() + 2) / 3 * 4);
    let mut i = 0;
    while i + 3 <= bytes.len() {
        let n = ((bytes[i] as u32) << 16) | ((bytes[i + 1] as u32) << 8) | bytes[i + 2] as u32;
        out.push(T[((n >> 18) & 63) as usize] as char);
        out.push(T[((n >> 12) & 63) as usize] as char);
        out.push(T[((n >> 6) & 63) as usize] as char);
        out.push(T[(n & 63) as usize] as char);
        i += 3;
    }
    let rem = bytes.len() - i;
    if rem == 1 {
        let n = (bytes[i] as u32) << 16;
        out.push(T[((n >> 18) & 63) as usize] as char);
        out.push(T[((n >> 12) & 63) as usize] as char);
    } else if rem == 2 {
        let n = ((bytes[i] as u32) << 16) | ((bytes[i + 1] as u32) << 8);
        out.push(T[((n >> 18) & 63) as usize] as char);
        out.push(T[((n >> 12) & 63) as usize] as char);
        out.push(T[((n >> 6) & 63) as usize] as char);
    }
    out
}
