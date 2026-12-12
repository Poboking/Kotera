//! `family-cmp` —— P2-4d 的**族级**逐函数对拍闸（过程判据，不是收口）。
//!
//! 三路读数：① 源侧函数切分与语句分族覆盖；② Rust 预测的整段指令流（`op` / 行号 /
//! marker 的**局部池下标**）与基线 `program.erbc` 同一函数区间逐条比；③ 由 `family::build_stmt`
//! 构造出的段 3 语句（`CodeBuilder` 段内局部池）与基线 marker 引到的记录逐条比模型字段，
//! 最后对整份局部池做「编码 → 解码 → 模型相等」的结构往返自证。
//!
//! 判红口径分两档（这是本批的**过程**判据，不是 P2-4 的出口）：
//! - **硬**（红）：指令流（`op`/行号/marker 的局部池下标/条数）、语句记录的 `tag`/`line`/`raw`/
//!   `code`、PRINT 后缀位与 flag、赋值运算符名、参数标签与形状、`addConst`、合成收尾的形状。
//! - **软**（读数，不判红）：表达式结构与常量前导（`isConst`/`constStr`/`constInt`）；
//!   `_EVAL_INT` ↔ `_EVAL_STR` 的**通道**差异（判据见下）。
//!   Rust 侧目前只有**宽松档**（`LooseTables`，未知名一律按 INT 变量收）与**无源位置**的
//!   表达式节点，而基线是带完整符号表（ERH `#DIM CONST` / 宏 / 全局）编出来的 ——
//!   `CFLAG:TARGET:心情不快` 这类「常量名」在宽松档落成 `VarRef`、基线落成 `IntLiteral(322)`，
//!   属**已知**前沿缺口（P2-4e 符号层）。
//!
//!   通道那条单列软档 `表达式通道`：根节点的用户方法调用按**符号表**定通道（`Calls::kind`），
//!   但复合表达式（`C_TAB * n`，`C_TAB` 是 `#DIMS CONST` 串常量）仍吃宽松档的类型推断 ⇒
//!   预测 `_EVAL_INT`、基线 `_EVAL_STR`。这一条归 P2-4e-2（符号层），不判红；
//!   同一通道内的操作数错照旧判红。
//!
//! 覆盖口径：函数体内**全部**语句都属本批已实现族（PRINT / ASSIGN / RETURN / RETURNF /
//! IF 族）的函数才计入比对（`Unit::covered`）。
//! 未纳判据（只计读数，不判红，各自登记下一棒）：
//! - `带参表达式位调用`：表达式位用户方法调用**带实参**、落在别的调用实参位、或**零实参但被调
//!   有默认形参**（`padOmittedArgs` 补位）——都要 `stageArgs`（`_EVAL_*` 实参求值 + `_MOV_*`），
//!   依赖段 2 池，属 P2-4d-6 / P2-4e-3；
//! - `基线降级空体`：Kotlin 编译期把整函数降级成空体（只剩合成收尾），属 P2-4d-9 失败面；
//! - `事件入口无成员体`：事件 key 的合成入口，无对应成员体可比。

use std::collections::BTreeMap;
use std::collections::HashMap;
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};

use erbcc_rs::config;
use erbcc_rs::expr::{op_from_enum_name, Expr, FormConv, FormPart, OperandType};
use erbcc_rs::family::{self, Calls, OperandHint, Unit};
use erbcc_rs::ir::{self, ArgBody, CodeBuilder, ExprNode, Program, Stmt, StmtBody};
use erbcc_rs::stmt::FunctionTables;
use erbcc_rs::tables::OpcodeTable;

/// `ErbcFormat.NONE_REF`（`0xFFFFFFFF`）：段 3 节点/串的「无此操作数」。
const NONE_U32: u32 = u32::MAX;

fn main() -> std::process::ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    std::process::exit(run(&args))
}

pub fn run(args: &[String]) -> i32 {
    let mut corpus: Option<PathBuf> = None;
    let mut baseline: Option<PathBuf> = None;
    let mut funcodes: Option<PathBuf> = None;
    let mut opcodes: Option<PathBuf> = None;
    let mut max_diffs: usize = 8;
    let mut probe: Option<String> = None;
    // PERF-08 并行度（PLAN §8.7）：缺省 `min(可用核数, 8)`；`--jobs 1` 强制走串行老路
    // （逐字节等价的回退开关）。调度在 erbcc_rs::pipeline，本壳层不开线程。
    let mut jobs: usize = erbcc_rs::pipeline::default_jobs();
    // 游戏根：关键字名表（CSV/.als）的来源。`--emuera-config` 取其父目录。
    let mut game_root: Option<PathBuf> = None;
    // 缺口台账落盘路径（D 路）：缺省 = `tools/erbcc-rs/build/reports/gap-ledger.tsv`，
    // 该目录在 gitignore 面，不进库；`--no-ledger` 关掉。
    let mut ledger_out: Option<PathBuf> = Some(
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("build/reports/gap-ledger.tsv"),
    );
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--baseline" => {
                baseline = args.get(i + 1).map(PathBuf::from);
                i += 2;
            }
            "--funcodes" => {
                funcodes = args.get(i + 1).map(PathBuf::from);
                i += 2;
            }
            "--opcodes" => {
                opcodes = args.get(i + 1).map(PathBuf::from);
                i += 2;
            }
            "--max-diffs" => {
                max_diffs = args.get(i + 1).and_then(|v| v.parse().ok()).unwrap_or(max_diffs);
                i += 2;
            }
            "--jobs" => {
                jobs = args.get(i + 1).and_then(|v| v.parse().ok()).unwrap_or(0).max(1);
                i += 2;
            }
            "--probe" => {
                probe = args.get(i + 1).cloned();
                i += 2;
            }
            "--ledger-out" => {
                ledger_out = args.get(i + 1).map(PathBuf::from);
                i += 2;
            }
            "--no-ledger" => {
                ledger_out = None;
                i += 1;
            }
            "--help" | "-h" => {
                println!(
                    "usage: family-cmp <语料根> --baseline <program.erbc> [--funcodes <tsv>] \
                     [--opcodes <tsv>] [--max-diffs N] [--jobs N] [--emuera-config <file> | --game-root <dir>]"
                );
                return 0;
            }
            "--emuera-config" => {
                game_root = args.get(i + 1).map(PathBuf::from).and_then(|f| f.parent().map(|p| p.to_path_buf()));
                i += 2;
            }
            "--game-root" => {
                game_root = args.get(i + 1).map(PathBuf::from);
                i += 2;
            }
            a if a.starts_with("--") => {
                eprintln!("错误: family-cmp 不认识的参数: {a}");
                return 2;
            }
            a => {
                corpus = Some(PathBuf::from(a));
                i += 1;
            }
        }
    }
    let (Some(corpus), Some(baseline)) = (corpus, baseline) else {
        eprintln!("错误: family-cmp 需要 <语料根> 与 --baseline <program.erbc>");
        return 2;
    };
    let data = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/data");
    let funcodes = funcodes.unwrap_or_else(|| data.join("funcodes.tsv"));
    let opcodes = opcodes.unwrap_or_else(|| data.join("opcodes.tsv"));
    let funcs = match read_tables(&funcodes) {
        Ok(t) => t,
        Err(e) => {
            eprintln!("错误: {e}");
            return 2;
        }
    };
    let ops = match fs::read_to_string(&opcodes)
        .map_err(|e| format!("读 {} 失败: {e}", opcodes.display()))
        .and_then(|t| OpcodeTable::from_tsv(&t))
    {
        Ok(t) => t,
        Err(e) => {
            eprintln!("错误: {e}");
            return 2;
        }
    };
    let (mut cfg, note) = config::lexer_config_from_cli(&args);
    println!("lexer-config: {note}");
    // RUST4-C 接线：ERH `#DEFINE` 宏表喂进词法器（`ErbLoader.cs:415-424` /
    // `LexicalAnalyzer.cs:724-765`）—— 基线由 Kotlin 腿带宏表产出，Rust 侧不灌表就会把
    // 宏使用点当普通标识符，函数整族剔出（改前读数：35 个「宏名未展开」）。
    // `token-dump` **不**接线：它和 Kotlin `dump-tokens` 都按空宏表导（`DumpTokens.kt:24`），
    // 词法对拍闸的红线靠这一点成立。
    let macro_table = config::attach_erh_macros(&mut cfg, &corpus);
    println!(
        "erh-macros: {} 个 / ERH {} 份 / 留痕 {} 条",
        macro_table.macros.len(),
        macro_table.files,
        macro_table.issues.len()
    );
    if let Some(n) = macro_table.abort_note() {
        println!("erh-macros: {n}");
    }
    // 关键字名表（`ConstantData` 的 CSV + `.als` 别名 + ERD 用户表）：表达式下标位的常量名
    // 在装载期折成整数（C# VariableStrArgTerm.cs:57-69 / Kotlin Parser.kt:687-695）。
    // 名表来源 = `--game-root` 的 CSV/（Kotlin CorpusCompile.kt:667 gameRoot = 语料父目录），
    // 缺省回落到语料父目录的 CSV/；ERD 表从语料根的 *.erd + 语料父目录 CSV/*.csv 装。
    {
        let csv_dir = game_root
            .as_ref()
            .map(|g| g.join("CSV"))
            .or_else(|| corpus.parent().map(|p| p.join("CSV")))
            .filter(|p| p.is_dir());
        match csv_dir {
            Some(dir) => {
                let mut kt = erbcc_rs::keywords::KeywordTables::load(&dir);
                let erd_csv: Vec<PathBuf> = corpus
                    .parent()
                    .map(|p| p.join("CSV"))
                    .filter(|p| p.is_dir())
                    .into_iter()
                    .collect();
                kt.load_erd(&[corpus.clone()], &erd_csv);
                println!("keyword-tables: 已装载（{}）/ ERD {} 张", dir.display(), kt.erd_len());
                erbcc_rs::expr::set_keyword_tables(kt);
            }
            None => println!("keyword-tables: 空（未找到 CSV/ 目录）"),
        }
    }
    let units = match family::collect_jobs(&corpus, &funcs, &ops, &cfg, jobs) {
        Ok(u) => u,
        Err(e) => {
            eprintln!("错误: 语料前端失败: {e}");
            return 2;
        }
    };
    let bytes = match fs::read(&baseline) {
        Ok(b) => b,
        Err(e) => {
            eprintln!("错误: 读基线 {} 失败: {e}", baseline.display());
            return 2;
        }
    };
    let prog = match ir::decode(&bytes) {
        Ok(p) => p,
        Err(e) => {
            eprintln!("错误: 基线解码失败: {e}");
            return 2;
        }
    };
    let calls = Calls::from_units(&units);
    // ERH 的 `#DIM(S)` 声明表：只用于 SELECTCASE 目标的字符串定向（不进表达式解析）。
    let decls = family::DeclTypes::scan(&corpus);
    // 宏名剔除面（RUST4-C 起）：只剔「源文里用到、但宏表里**没有**」的名字 —— 那才是真·未展开。
    // 宏表已随 `attach_erh_macros` 灌进词法器，表里的宏在 token 层已展开，函数可进判红面。
    let macro_names = unresolved_macro_names(&corpus, &macro_table.macros);
    report(&units, &prog, &ops, &calls, &decls, &macro_names, max_diffs, probe.as_deref(), ledger_out.as_deref(), &baseline)
}

/// 源文里出现、但宏表里没有的 `#DEFINE` 名字（真·未展开面）。
///
/// 改前口径是「源文里出现任一 `#DEFINE` 名字就整族剔出」（那时前端没有宏表）。
/// RUST4-C 之后宏表已进词法器，故剔除面收窄成**差集**：只有「声明了但没装载成功」的名字
/// （链级中止、参数化宏、重名弃后）才会出现；为空即「一个函数都不必因宏剔除」。
fn unresolved_macro_names(root: &Path, loaded: &BTreeMap<String, String>) -> HashSet<String> {
    load_define_names(root)
        .into_iter()
        .filter(|n| !loaded.contains_key(n))
        .collect()
}

fn read_tables(path: &Path) -> Result<FunctionTables, String> {
    let text = fs::read_to_string(path).map_err(|e| format!("读 {} 失败: {e}", path.display()))?;
    FunctionTables::from_tsv(&text)
}

/// 一条差异：`hard` = 判红；`kind` = 分类（读数用）。
pub struct Diff {
    pub hard: bool,
    pub kind: &'static str,
    pub what: String,
}

struct Tally {
    max: usize,
    printed: usize,
    hard: usize,
    soft: usize,
    /// 键 = `分类` 或细分后的 `分类·子类`（D 路：软差异再分一层，便于按族挑活）。
    by_kind: BTreeMap<String, usize>,
}

impl Tally {
    fn note(&mut self, fname: &str, d: Diff) {
        if d.hard {
            self.hard += 1;
        } else {
            self.soft += 1;
        }
        *self.by_kind.entry(refine_kind(d.kind, &d.what)).or_insert(0) += 1;
        // 硬差异一律打印（判红必须可定位）；软差异受 `--max-diffs` 限流（它们动辄上千条）。
        if d.hard || self.printed < self.max {
            self.printed += 1;
            println!(
                "  · [{}] {}：{}",
                if d.hard { "硬" } else { "软" },
                fname,
                d.what
            );
        }
    }

    fn show(&mut self) {
        for (k, v) in &self.by_kind {
            println!("  · 分类 {k}: {v}");
        }
    }
}

/// 软差异再细分一层（D 路，2026-12-01）：把 `左值` / `右值` 这类粗分类按**差异成因**拆开，
/// 让「下一批挑哪一族」有依据。只读 `Diff.what` 里的两侧 `Expr::describe()` 文本
/// （格式 `基线 {描述} vs 构造 {描述}`），不参与判红 —— 判红仍看 `Diff.hard`。
///
/// 判据逐条对应 `expr::Expr::describe()` 的形态：`V`=VarRef、`C`=FuncCall、`S/L/F`=字面量、
/// `B/U/A/T`=运算/一元/三元、`FM`=FORM、`K`=关键字下标。分不出来就原样返回粗分类。
fn refine_kind(kind: &'static str, what: &str) -> String {
    if !matches!(kind, "左值" | "右值") {
        return kind.to_string();
    }
    let Some((left, right)) = what.split_once(" vs 构造 ") else {
        return kind.to_string();
    };
    // 槽/项前缀（`第 2 槽：` / `第 3 项：` / `SP_SET_ARRAY 第 1 项：` / `位序号第 0 项：`）不参与
    // 形态判定：取**最后一个** `基线 ` 之后的部分（前缀里不含 `基线 `，裸 `基线 …` 照旧命中）。
    // 历史缺陷：直接用 `trim_start_matches("基线 ")`，带前缀时首字符是「第」⇒ 257 条软差异
    // 全回落成粗分类 `右值`，FORM/运算/调用结构三条子类因此长期为 0。
    let left = match left.rfind("基线 ") {
        Some(i) => &left[i + "基线 ".len()..],
        None => left,
    };
    let sub = match (node_head(left), node_head(right)) {
        (Some('V'), Some('V')) => {
            let (ln, lt) = var_head(left);
            let (rn, rt) = var_head(right);
            if ln.eq_ignore_ascii_case(&rn) {
                if ln != rn {
                    "名字大小写"
                } else if lt != rt {
                    "变量类型"
                } else if index_count(left) != index_count(right) {
                    "下标数"
                } else {
                    "下标表达式"
                }
            } else {
                "变量名不同"
            }
        }
        (Some('C'), Some('C')) => "函数调用结构",
        (Some('F'), Some('F')) => "FORM 结构",
        (Some(a), Some(b)) if a == b && matches!(a, 'S' | 'L') => "字面量差异",
        (Some(a), Some(b)) if a == b && matches!(a, 'B' | 'U' | 'A' | 'T') => "运算结构",
        _ => return kind.to_string(),
    };
    format!("{kind}·{sub}")
}

/// 未覆盖原因（台账第三列）：只做二分，粒度就是 family 层已记录的口径 ——
/// `解析失败` = 参数构造/语句解析报错（换族也修不了，得先修解析），其余 = 该语句族尚未移植。
/// 不改 `SBuild::Fail` 的签名（`args.rs` 属 A 路），原因码由 `语句类` 反推。
fn gap_reason(class: &str) -> &'static str {
    if class.contains("解析失败") {
        "解析失败"
    } else {
        "未接族"
    }
}

/// `describe()` 文本的首字符（用于判断节点形态）。
fn node_head(desc: &str) -> Option<char> {
    desc.chars().next()
}

/// `V{name}/{ty}/…` → (名字, 类型标签)。形态不符时给空名字，落「变量名不同」一类。
fn var_head(desc: &str) -> (String, char) {
    let body = desc.strip_prefix('V').unwrap_or("");
    match body.split_once('/') {
        Some((name, rest)) => (name.to_string(), rest.chars().next().unwrap_or('?')),
        None => (body.to_string(), '?'),
    }
}

/// `V{name}/{ty}/{const}/{no_arg}/{sub_key}/{idx,idx}` → 下标个数。
fn index_count(desc: &str) -> usize {
    let body = desc.strip_prefix('V').unwrap_or("");
    let mut parts = body.split('/');
    for _ in 0..5 {
        if parts.next().is_none() {
            return 0;
        }
    }
    match parts.next() {
        Some("") | None => 0,
        Some(list) => list.split(',').count(),
    }
}

fn report(
    units: &[Unit],
    prog: &Program,
    ops: &OpcodeTable,
    calls: &Calls,
    decls: &family::DeclTypes,
    macro_names: &HashSet<String>,
    max_diffs: usize,
    probe: Option<&str>,
    ledger_out: Option<&Path>,
    baseline: &Path,
) -> i32 {
    let pool = prog.stmts.as_ref();
    let call_op = ops.opcodes().iter().find(|e| e.name == "_CALL").map(|e| e.idx as i32).unwrap_or(22);
    let ret_op = ops.opcodes().iter().find(|e| e.name == "_RET").map(|e| e.idx as i32).unwrap_or(23);
    let retf_op = ops.opcodes().iter().find(|e| e.name == "_RETF").map(|e| e.idx as i32).unwrap_or(244);
    // `_EVAL_INT` / `_EVAL_STR`：表达式**通道**选择。自侧通道来自 `expr.rs` 的类型推断，
    // 而基线来自完整符号表（ERH `#DIM CONST` / 全局常量 / 宏）——`#DIMS CONST C_TAB = "　　"`
    // 这类串常量本批不认识，`C_TAB * n` 就被折成 INT（判例 `TAB_FUNC`）。
    // 故通道不同只记软档「表达式通道」，属 P2-4e-2 符号层缺口；判红留给同一通道内的错。
    let eval_int_op = ops.opcodes().iter().find(|e| e.name == "_EVAL_INT").map(|e| e.idx as i32);
    let eval_str_op = ops.opcodes().iter().find(|e| e.name == "_EVAL_STR").map(|e| e.idx as i32);
    let mut order: Vec<usize> = (0..prog.functions.len()).collect();
    order.sort_by_key(|&i| prog.functions[i].entry_pc);
    // 函数表里**有同名多条**：事件 key 是「成员 + 合成入口」多条同键记录（`PatchCompiler.kt:116-119`），
    // 所以 index 必须留全部候选，比对时按「非事件入口」筛。
    let mut index: HashMap<&str, Vec<usize>> = HashMap::new();
    for (pos, &i) in order.iter().enumerate() {
        index.entry(prog.functions[i].name.as_ref()).or_default().push(pos);
    }
    // 排障缝（只读）：`ERATW_DUMP_FUNCS=<子串>` 打印基线函数表里名字含该子串的条目。
    // 用途：事件成员体在 Program 里的命名（`<事件名>#<defIndex>`，`CorpusCompile.kt:474`）
    // 只有容器里才看得准，`program.meta` 的 `function` 行存的是另一套字段名。
    if let Ok(sub) = std::env::var("ERATW_DUMP_FUNCS") {
        let sub = sub.to_uppercase();
        for (i, f) in prog.functions.iter().enumerate() {
            if f.name.to_uppercase().contains(&sub) {
                println!("func {i} name {:?} entry {} arity {}", f.name, f.entry_pc, f.arity);
            }
        }
    }
    // 侧车 `files` 段（函数键 → 源文件）：事件成员体的唯一稳定对齐键（见 `load_meta_files`）。
    let meta_files = load_meta_files(baseline);
    let span_of = |pos: usize| -> (usize, usize) { span_of(prog, &order, pos) };
    let (mut covered, mut covered_stmts) = (0usize, 0usize);
    let (mut checked, mut checked_stmts) = (0usize, 0usize);
    let mut missing = 0usize;
    if let (Some(name), Some(pool)) = (probe, pool) {
        let up = name.to_uppercase();
        for u in units.iter().filter(|u| u.name == up) {
            println!(
                "== 源侧 {}（{}）：{} 条语句（unsupported {} / 未测量 {} / 可覆盖 {}）",
                u.name,
                u.file,
                u.stmts.len(),
                u.unsupported,
                u.form_skips,
                u.covered()
            );
            for s in &u.stmts {
                println!(
                    "   src line {} raw {:?} → {}",
                    s.line,
                    s.raw,
                    s.body.as_ref().map(|b| b.code_name().to_string()).unwrap_or("未支持".into())
                );
            }
            // 该函数的未覆盖原因码（D 路）：`语句类/语句码` 逐类计数，与台账同一口径，
            // 便于「看一个函数到底缺哪族」。`解析失败` = 参数构造解析报错，其余 = 该语句族未接。
            if !u.classes.is_empty() {
                let mut cs: Vec<(&String, &usize)> = u.classes.iter().collect();
                cs.sort_by(|a, b| b.1.cmp(a.1).then(a.0.cmp(b.0)));
                let line: Vec<String> = cs.iter().map(|(k, v)| format!("{k}×{v}")).collect();
                println!("   原因码：{}", line.join("，"));
            }
            if std::env::var("ERATW_DEBUG_PRED").is_ok() {
                match family::predict_with(u, ops, calls, decls) {
                    Ok(ps) => {
                        for (k, p) in ps.iter().enumerate() {
                            println!(
                                "   pred +{k} op={} a={} b={} c={} line={} 目标 {:?}",
                                p.inst.op, p.inst.a, p.inst.b, p.inst.c, p.line, p.target
                            );
                        }
                    }
                    Err(e) => println!("   pred 失败: {e}"),
                }
            }
        }
        let cands: Vec<usize> = index
            .get(up.as_str())
            .map(|v| {
                v.iter()
                    .copied()
                    .filter(|&p| !is_event_entry(prog, span_of(p), call_op, ret_op))
                    .collect()
            })
            .unwrap_or_default();
        if cands.len() > 1 {
            println!("   （基线同名单函数 {} 个）", cands.len());
            for &p in &cands {
                let (s, e) = span_of(p);
                println!("      · pos {p} entry {s}..{e}（{} 条指令）", e - s);
            }
        }
        if let Some(&pos) = cands.first() {
            let (start, end) = span_of(pos);
            let fi = &prog.functions[order[pos]];
            println!("== 基线 {}：entry {}..{} arity {}", fi.name, start, end, fi.arity);
            if pos > 0 {
                let p = &prog.functions[order[pos - 1]];
                println!("   ↗ 前一个函数 {} entry {}", p.name, p.entry_pc);
            }
            if let Some(&n) = order.get(pos + 1) {
                println!("   ↘ 后一个函数 {} entry {}", prog.functions[n].name, prog.functions[n].entry_pc);
            }
            for pc in start..end {
                let inst = prog.code[pc];
                let line = prog.lines.as_ref().map(|l| l[pc]).unwrap_or(0);
                if is_marker(inst.op) {
                    let s = &pool.stmts[inst.a as usize];
                    let code = pool.strings.get(s.code as usize).cloned().unwrap_or_default();
                    let raw = pool.strings.get(s.raw as usize).cloned().unwrap_or_default();
                    println!(
                        "   pc {pc} marker op={} line={line} a={} → tag {} code {code} line {} arg {:?} raw {:?}",
                        inst.op,
                        inst.a,
                        s.tag,
                        s.line,
                        s.arg.as_ref().map(|a| a.tag),
                        raw
                    );
                } else if inst.op == call_op {
                    let target = prog
                        .functions
                        .get(inst.a as usize)
                        .map(|f| f.name.clone())
                        .unwrap_or_else(|| std::borrow::Cow::Owned(format!("<坏下标 {}>", inst.a)));
                    println!(
                        "   pc {pc} _CALL a={} → {target} b={} c={} line={line}",
                        inst.a, inst.b, inst.c
                    );
                } else {
                    println!("   pc {pc} op={} a={} b={} c={} line={line}", inst.op, inst.a, inst.b, inst.c);
                }
            }
        } else {
            println!("== 基线没有函数 {}", up);
        }
    }
    let mut t = Tally { max: max_diffs, printed: 0, hard: 0, soft: 0, by_kind: BTreeMap::new() };
    let mut seen: HashMap<&str, usize> = HashMap::new();
    let mut arg_stage = 0usize;
    let mut entry_gap = 0usize;
    let mut degraded = 0usize;
    let mut macro_units = 0usize;
    let mut macro_units_names: Vec<String> = Vec::new();
    // `#DEFINE` 宏名表（ERH 声明面）：宏表已由 `attach_erh_macros` 灌进词法器（见 `main` 侧
    // `erh-macros:` 行），故本计数器只兜**声明了但没装载成功**的名字（链级中止 / 参数化宏 /
    // 重名弃后）——`unresolved_macro_names` 的差集口径。RUST8 C1 起，
    // 二级重词法（语句实参原文 → 表达式）也吃同一份 cfg，METHOD 语句里的宏不再回落成变量。
    let mut degraded_names: Vec<String> = Vec::new();
    let mut arg_stage_names: Vec<String> = Vec::new();
    let mut entry_gap_names: Vec<String> = Vec::new();
    // 段 3 局部池：只收**可覆盖**函数的语句（池序因此与基线全局编译序不同）。
    let mut cb = CodeBuilder::new();
    // 同 `(函数名, 源文件)` 内的**源内序号**（含之后会被 `covered()` 闸挡掉的 unit）：
    // `EVENTCOM` 在 `fromEN/QOL/QoL_Misc.ERB` 有两个标签，基线里就有两个成员位，
    // 只数「可覆盖」的那些会整体错位。禁载/不可覆盖的 unit 同样占位（见 `member_by_file`）。
    let file_ord = file_ordinals(units);
    // 禁载表来自基线 manifest（与产出它的那次编译同尺），不再在本侧硬编码目录前缀。
    let disabled = load_disabled_erb(baseline);
    for (uidx, u) in units.iter().enumerate() {
        // 编译期「整文件禁载」（`ErbPatchPolicy` 等价）：命中的 unit 在 Kotlin 侧**切片阶段**
        // 就被排除，产物只剩合成收尾（见 `patch_excluded` 的 KDoc）。这里刻意**不 continue**：
        // 清空语句后照常预测 + 与基线逐条比，让「预测空体 = 基线空体」这件事由指令比对裁定，
        // 而不是靠本侧的读数计数器自我证明。
        let excluded = patch_excluded(&u.file, &disabled);
        if !excluded {
            if !u.covered() {
                continue;
            }
            // 带参表达式位用户方法调用已纳入本批；这里只剩 `#DIMF` 浮点实参形态（`_EVAL_FLOAT`）
            // 未纳，只计读数不判红。
            if family::needs_arg_staging(u, calls, decls) {
                arg_stage += 1;
                arg_stage_names.push(u.name.clone());
                continue;
            }
            if !macro_names.is_empty() && uses_macro(u, &macro_names) {
                macro_units += 1;
                macro_units_names.push(u.name.clone());
                continue;
            }
        }
        let occ = {
            let e = seen.entry(u.name.as_str()).or_insert(0);
            let v = *e;
            *e += 1;
            v
        };
        let defs: Vec<usize> = match index.get(u.name.as_str()) {
            Some(v) => v
                .iter()
                .copied()
                .filter(|&p| !is_event_entry(prog, span_of(p), call_op, ret_op))
                .collect(),
            None => {
                // 事件成员体在基线函数表里叫 `<KEY>#<defIndex>`（`program.meta:5097-5099` 的
                // `labelset` 行）：源侧只叫 `<KEY>` 时按前缀找回，命中即照常逐条比，
                // 不算「缺函数」（BEFORE_THROW / BEFORE_ERROR 即此形态）。
                let prefix = format!("{}#", u.name);
                let mut cand: Vec<usize> = index
                    .iter()
                    .filter(|(k, _)| k.starts_with(prefix.as_str()))
                    .flat_map(|(_, v)| v.iter().copied())
                    .filter(|&p| !is_event_entry(prog, span_of(p), call_op, ret_op))
                    .collect();
                cand.sort_unstable();
                if cand.is_empty() {
                    missing += 1;
                    t.note(&u.name, Diff { hard: true, kind: "缺函数", what: "源侧有、基线函数表没有".into() });
                    continue;
                }
                cand
            }
        };
        let pos = defs
            .get(occ)
            .copied()
            .or_else(|| defs.last().copied())
            // 事件成员体在基线里叫 `<KEY>#<defIndex>`：**先按源文件**唯一命中
            // （`program.meta` 的 `files` 段，精确），侧车缺位/同文件多成员才退回形态启发式。
            .or_else(|| {
                let (ord, group_len) = file_ord[uidx];
                member_by_file(prog, &index, &order, &meta_files, u, ord, group_len, call_op, ret_op)
            })
            .or_else(|| member_by_shape(prog, &index, &order, u, call_op, ret_op));
        if std::env::var("ERATW_DEBUG_ALIGN").is_ok() {
            println!(
                "align {} file {:?} defs {} occ {} -> {:?}",
                u.name, u.file, defs.len(), occ, pos
            );
        }
        let Some(pos) = pos else {
            // 基线该名只有合成事件入口（成员体以 `<KEY>#<defIndex>` 命名 ⇒ 需命名映射才可对齐）。
            entry_gap += 1;
            entry_gap_names.push(u.name.clone());
            continue;
        };
        let (start, end) = span_of(pos);
        // 基线「编译期降级」空体：函数体被 `CorpusCompile` 的 `catch (CompileException)` 重编成
        // `emptyList()`（`CorpusCompile.kt:564-574`），产物只剩合成收尾 ⇒ 无可比对象。
        // 禁载目录（76 个）已由上面的 `patch_excluded` 分支消化（读数为 0）；这里剩的是**其余**
        // 降级成因（切片毒化 / 补丁策略排除等），仍只计读数不判红（P2-4d-9 的余量）。
        if !excluded && u.supported() > 0 && is_empty_stub(prog, start, end, u.is_method, ret_op, retf_op) {
            degraded += 1;
            degraded_names.push(u.name.clone());
            continue;
        }
        covered += 1;
        if !excluded {
            covered_stmts += u.supported();
        }
        // 禁载 unit 的预测体 = **零语句**（`CorpusCompile.kt:1414-1417` 的
        // `compileOne(u.def, emptyList(), stubParams(u.def))`）⇒ 只剩 `emit_unit` 尾部的合成收尾。
        // 语义与基线一致时逐条相等；形态不一致（如方法帧多发 `RESULT = 0`）会当场判红。
        let empty_unit;
        let u: &family::Unit = if excluded {
            let mut e = u.clone();
            e.stmts.clear();
            e.unsupported = 0;
            e.form_skips = 0;
            e.classes.clear();
            e.case_fails.clear();
            empty_unit = e;
            &empty_unit
        } else {
            u
        };
        // 本函数首条语句在局部池里的下标（池序是全局的，每个函数有各自的起点）。
        let local_base = cb.stmt_count() as i32;
        let predicted = match family::emit_unit(u, ops, calls, decls, &mut cb) {
            Ok((c, labels)) => {
                // `$标签` 表对账（d-8b-1）：构造侧局部 pc + start 换算成绝对 pc 后，
                // 与基线 `functions[pos].labels` **逐条**比（名 + 绝对 pc；插入序 = 语句序，
                // CMP-26）。基线无标签且构造也无 ⇒ 全零成本路径。
                let base_labels: Vec<(String, i32)> = prog
                    .functions
                    .get(pos)
                    .map(|f| {
                        f.labels
                            .iter()
                            .map(|(n, pc)| (n.as_ref().to_string(), *pc))
                            .collect()
                    })
                    .unwrap_or_default();
                let lifted: Vec<(String, i32)> =
                    labels.iter().map(|(n, pc)| (n.clone(), pc + start as i32)).collect();
                if lifted != base_labels {
                    t.note(
                        &u.name,
                        Diff {
                            hard: true,
                            kind: "标签表",
                            what: format!(
                                "构造 {:?}（+{} 起换算） vs 基线 {:?}",
                                lifted, start, base_labels
                            ),
                        },
                    );
                }
                c
            }
            Err(e) => {
                t.note(&u.name, Diff { hard: true, kind: "池写入失败", what: e });
                continue;
            }
        };
        checked += 1;
        checked_stmts += u.supported();
        if predicted.len() != end - start {
            t.note(
                &u.name,
                Diff {
                    hard: true,
                    kind: "指令条数",
                    what: format!("预测 {} vs 基线 {}", predicted.len(), end - start),
                },
            );
            continue;
        }
        // 指令逐条：op / 行号 / marker 的**局部池下标**（基线减首条语句下标后应恰好相等）/
        // `_CALL` 的目标名（基线按函数表把 a 回读成名字）与 b/c 操作数。
        let base_marker_a0 = prog.code[start..end]
            .iter()
            .find(|i| is_marker(i.op))
            .map(|i| i.a);
        for (n, pc) in (start..end).enumerate() {
            let pred = &predicted[n];
            let got = prog.code[pc];
            let lines = prog.lines.as_ref().map(|l| l[pc]).unwrap_or(0);
            let mut ok = got.op == pred.inst.op && lines == pred.line;
            if ok {
                match &pred.target {
                    Some(target) => {
                        let name = prog
                            .functions
                            .get(got.a as usize)
                            .map(|f| f.name.to_uppercase())
                            .unwrap_or_default();
                        ok = name == *target && got.b == pred.inst.b && got.c == pred.inst.c;
                    }
                    None => {
                        if is_marker(got.op) {
                            let a0 = base_marker_a0.unwrap_or(0);
                            ok = got.a - a0 == pred.inst.a - local_base;
                        } else {
                            // 普通指令：`a` 除表达式池根下标（`soft_a`）外硬比；`b/c` 按提示比**值**
                            // （常量池 / 串池下标不能跨池比）。
                            if !pred.soft_a && got.a != pred.inst.a {
                                ok = false;
                            }
                            match &pred.hint {
                                OperandHint::None => {
                                    ok = ok && got.b == pred.inst.b && got.c == pred.inst.c;
                                }
                                OperandHint::Const(v) => {
                                    let base = prog.constants.get(got.b as usize).copied();
                                    ok = ok && base == Some(*v) && got.c == pred.inst.c;
                                }
                                OperandHint::Str(s) => {
                                    let base = prog.strings.get(got.b as usize).cloned();
                                    ok = ok && base.as_deref() == Some(s.as_str()) && got.c == pred.inst.c;
                                }
                            }
                        }
                    }
                }
            }
            if !ok {
                let channel_gap = got.op != pred.inst.op
                    && lines == pred.line
                    && (Some(got.op) == eval_int_op || Some(got.op) == eval_str_op)
                    && (Some(pred.inst.op) == eval_int_op || Some(pred.inst.op) == eval_str_op);
                if channel_gap {
                    t.note(
                        &u.name,
                        Diff {
                            hard: false,
                            kind: "表达式通道",
                            what: format!(
                                "pc {pc}（函数内 +{n}）预测 op={} vs 基线 op={} line={lines}（符号层类型推断，P2-4e-2）",
                                pred.inst.op, got.op
                            ),
                        },
                    );
                    continue;
                }
                t.note(
                    &u.name,
                    Diff {
                        hard: true,
                        kind: "指令",
                        what: format!(
                            "pc {pc}（函数内 +{n}）预测 op={} line={} a={} b={} c={} 目标 {:?} 提示 {:?} vs 基线 op={} a={} b={} c={} line={}",
                            pred.inst.op,
                            pred.line,
                            pred.inst.a,
                            pred.inst.b,
                            pred.inst.c,
                            pred.target,
                            pred.hint,
                            got.op,
                            got.a,
                            got.b,
                            got.c,
                            lines
                        ),
                    },
                );
                break;
            }
        }
        // 语句池：构造侧（段内局部池）↔ 基线 marker 引到的记录，逐条比模型字段。
        let Some(pool) = pool else { continue };
        let mut stmt_k = 0usize;
        for (n, pc) in (start..end).enumerate() {
            let inst = prog.code[pc];
            if !is_marker(inst.op) {
                continue;
            }
            let base = &pool.stmts[inst.a as usize];
            let local = predicted[n].inst.a as u32;
            let Some(built) = cb.statement(local) else {
                t.note(
                    &u.name,
                    Diff {
                        hard: true,
                        kind: "语句池",
                        what: format!(
                            "marker a={local} 在构造池里不存在（当前 {} 条）",
                            cb.stmt_count()
                        ),
                    },
                );
                break;
            };
            if let Some(d) = compare_built_stmt(&cb, pool, built, base) {
                t.note(&u.name, d);
            }
            stmt_k += 1;
        }
        // 期望 = 预测流自身声称的 marker 数（d-8a 起 FOR 的合成 `[FOR INIT]` / `[FOR STEP]`
        // 与 BREAK 的补步 marker 由发射期状态机决定条数，源侧静态数会造出与 emit 平行的
        // 第二份块栈模拟 —— 判据改为「构造流 marker 数 vs 基线段 marker 数」的直接对账）。
        let want = predicted.iter().filter(|p| is_marker(p.inst.op)).count();
        if stmt_k != want {
            t.note(
                &u.name,
                Diff {
                    hard: true,
                    kind: "语句数",
                    what: format!("marker 条数 {stmt_k} vs 期望 {want}（构造流 marker 数）"),
                },
            );
        }
    }
    // 段 3 局部池自证：编码 → 解码 → 模型相等（结构往返，不看基线下标）。
    let snapshot = cb.stmt_pool_snapshot();
    match ir::stmt_pool_roundtrip(&snapshot) {
        Ok(back) if back == snapshot => println!(
            "局部池往返：语句 {} / 节点 {} / 池串 {}；编码→解码后模型相等",
            snapshot.stmts.len(),
            snapshot.nodes.len(),
            snapshot.strings.len()
        ),
        Ok(_) => t.note(
            "局部池",
            Diff { hard: true, kind: "往返", what: "编码→解码后模型不相等".into() },
        ),
        Err(e) => t.note("局部池", Diff { hard: true, kind: "往返", what: e }),
    }
    let total_stmts: usize = units.iter().map(|u| u.stmts.len()).sum();
    let form_skips: usize = units.iter().map(|u| u.form_skips).sum();
    // 含「未测量语句」（`SBuild::Skip`）的函数整族不进比对：这些语句整条不发射，纳入只会
    // 产出必然的指令条数硬差异（见 `Unit::covered` 的 KDoc）。单独点名计数，不混进判红面。
    let form_skip_units: Vec<&str> = units
        .iter()
        .filter(|u| u.form_skips > 0 && u.unsupported == 0)
        .map(|u| u.name.as_str())
        .collect();
    let sup_stmts: usize = units.iter().map(|u| u.supported()).sum();
    // ---------------- 缺口台账（D 路） ----------------
    // 口径：`Unit.classes` 的键就是 `family.rs::note_unsupported` 记下的 `语句类/语句码`，
    // 加一条合成行 `SBuild::Skip`（整条不发射的「本版不量」）。只做读数与排期，不改硬口径。
    let mut gap: BTreeMap<String, (usize, usize)> = BTreeMap::new();
    for u in units {
        for (k, v) in &u.classes {
            let e = gap.entry(k.clone()).or_insert((0, 0));
            e.0 += 1; // 函数数：该键在此函数里至少出现一次（`classes` 是每函数一份的计数）
            e.1 += *v;
        }
    }
    let unsupported_sum: usize = units.iter().map(|u| u.unsupported).sum();
    let body_none: usize = units.iter().map(|u| u.stmts.len() - u.supported()).sum();
    // 自洽：`body None` 的语句必须恰好 = 不支持 + 未测量；对不上说明有语句被静默丢弃（判红）。
    if body_none != unsupported_sum + form_skips {
        t.note(
            "缺口台账",
            Diff {
                hard: true,
                kind: "自洽",
                what: format!(
                    "空体语句 {body_none} ≠ 不支持 {unsupported_sum} + 未测量 {form_skips}（有语句被静默丢弃）"
                ),
            },
        );
    }
    if body_none + sup_stmts != total_stmts {
        t.note(
            "缺口台账",
            Diff {
                hard: true,
                kind: "自洽",
                what: format!("空体 {body_none} + 有体 {sup_stmts} ≠ 分母 {total_stmts}"),
            },
        );
    }
    // 一次性排期探查：把每条空体语句的「函数 / 行号 / 原文」落盘（只读诊断，异步入）。
    if let Ok(p) = std::env::var("ERATW_GAP_SAMPLES") {
        let mut out = String::new();
        for u in units {
            for s in &u.stmts {
                if s.body.is_none() {
                    out.push_str(&format!("{}\t{}\t{}\n", u.name, s.line, s.raw.replace('\t', " ")));
                }
            }
        }
        let _ = fs::write(p, out);
    }
    let mut rows: Vec<(&String, &(usize, usize))> = gap.iter().collect();
    rows.sort_by(|a, b| b.1 .1.cmp(&a.1 .1).then(b.1 .0.cmp(&a.1 .0)).then(a.0.cmp(b.0)));
    if let Some(path) = ledger_out {
        if let Some(dir) = path.parent() {
            let _ = fs::create_dir_all(dir);
        }
        let mut out = String::from("语句类\t语句码\t未覆盖原因\t函数数\t语句数\n");
        for (k, (fn_cnt, stmt_cnt)) in &rows {
            let (class, code) = k.split_once('/').unwrap_or((k.as_str(), ""));
            out.push_str(&format!("{class}\t{code}\t{}\t{fn_cnt}\t{stmt_cnt}\n", gap_reason(class)));
        }
        out.push_str(&format!(
            "SBuild::Skip\t未测量（整条不发射）\t未测量(Skip)\t{}\t{}\n",
            form_skip_units.len(),
            form_skips
        ));
        match fs::write(path, out) {
            Ok(()) => println!("缺口台账：{} 类 → {}", rows.len() + 1, path.display()),
            Err(e) => eprintln!("警告: 缺口台账写 {} 失败: {e}", path.display()),
        }
    }
    println!(
        "缺口台账（前 15 类，按语句数）：不支持 {unsupported_sum} 条 / 未测量 {form_skips} 条 / 合计 {}/{total_stmts}（缺口率 {:.1}%）",
        unsupported_sum + form_skips,
        ((unsupported_sum + form_skips) as f64) * 100.0 / (total_stmts.max(1) as f64)
    );
    for (k, (fn_cnt, stmt_cnt)) in rows.iter().take(15) {
        println!("  · {k}：{stmt_cnt} 条 / {fn_cnt} 个函数");
    }
    if std::env::var("ERATW_STMT_CLASSES").ok().as_deref() == Some("1") {
        let mut agg: std::collections::HashMap<&str, usize> = std::collections::HashMap::new();
        for u in units {
            for (k, v) in &u.classes {
                *agg.entry(k.as_str()).or_insert(0) += v;
            }
        }
        let mut rows: Vec<(&str, usize)> = agg.into_iter().collect();
        rows.sort_by(|a, b| b.1.cmp(&a.1));
        println!("未覆盖语句类分布（前 20）：");
        for (k, v) in rows.iter().take(20) {
            println!("  · {k}: {v}");
        }
        let samples: Vec<&(i32, String)> = units.iter().flat_map(|u| u.case_fails.iter()).take(12).collect();
        if !samples.is_empty() {
            println!("CASE 参数解析失败样本（{} 条采样）：", samples.len());
            for (line, text) in samples {
                println!("  · L{line}: {text:?}");
            }
        }
    }
    println!(
        "族级读数：函数 {} 个（可覆盖 {covered} / 覆盖语句 {covered_stmts}）；语句面 {sup_stmts}/{total_stmts}（{:.1}%）；与基线对上 {checked} 个（{checked_stmts} 条语句）；缺失 {missing}；未纳判据：带参表达式位调用 {arg_stage} / FORM 子词未量 {form_skips}（函数 {} 个）/ 基线降级空体 {degraded} / 事件入口无成员体 {entry_gap} / 宏名未装载 {macro_units}",
        units.len(),
        (sup_stmts as f64) * 100.0 / (total_stmts.max(1) as f64),
        form_skip_units.len()
    );
    t.show();
    if !degraded_names.is_empty() {
        println!("  · 基线降级空体: {}", degraded_names.join(", "));
    }
    if !entry_gap_names.is_empty() {
        println!("  · 事件成员体未对齐: {}", entry_gap_names.join(", "));
    }
    if !arg_stage_names.is_empty() {
        println!("  · 带参表达式位调用未覆盖: {}", arg_stage_names.join(", "));
    }
    if !form_skip_units.is_empty() {
        println!(
            "  · 含未测量语句（FORM 子词实参，归 P2-4e）的函数 {} 个: {}",
            form_skip_units.len(),
            form_skip_units.join(", ")
        );
    }
    if !macro_units_names.is_empty() {
        println!(
            "  · 宏名未装载（#DEFINE 声明了但表里没有，链级中止/参数化/重名弃后）{} 个: {}",
            macro_units_names.len(),
            macro_units_names.join(", ")
        );
    }
    println!("硬差异 {} 条（判红）/ 软差异 {} 条（读数）", t.hard, t.soft);
    if t.hard == 0 {
        println!("族级闸：绿（硬口径 0 差异）");
        0
    } else {
        println!("族级闸：红（硬口径 {} 条差异）", t.hard);
        1
    }
}

fn is_marker(op: i32) -> bool {
    (29..=197).contains(&op)
}

/// 基线空体（编译期降级）判据：非方法帧 = `marker(RESULT = 0)` + `_RET`；方法帧 = 单条
/// `_RET`/`_RETF NONE`。
fn is_empty_stub(
    prog: &Program,
    start: usize,
    end: usize,
    is_method: bool,
    ret_op: i32,
    retf_op: i32,
) -> bool {
    let n = end - start;
    if is_method {
        if n != 1 {
            return false;
        }
        let inst = prog.code[start];
        return (inst.op == ret_op || inst.op == retf_op) && inst.a == -1;
    }
    if n != 2 {
        return false;
    }
    let first = prog.code[start];
    let last = prog.code[start + 1];
    if !is_marker(first.op) || last.op != ret_op || last.a != -1 {
        return false;
    }
    let Some(pool) = prog.stmts.as_ref() else {
        return false;
    };
    let Some(s) = pool.stmts.get(first.a as usize) else {
        return false;
    };
    if s.tag != 4 || s.line != -1 {
        return false;
    }
    pool.strings.get(s.raw as usize).map(|r| r == "RESULT = 0").unwrap_or(false)
}

/// 函数区间：`[entry_pc, 下一个函数的 entry_pc)`。
fn span_of(prog: &Program, order: &[usize], pos: usize) -> (usize, usize) {
    let start = prog.functions[order[pos]].entry_pc as usize;
    let end = order
        .get(pos + 1)
        .map(|&n| prog.functions[n].entry_pc as usize)
        .unwrap_or(prog.code.len());
    (start, end)
}

/// 扫语料根的 `#DEFINE NAME …` 声明（ERH/ERB 两处，声明面全局）——只取宏名。
///
/// 本侧前端还没有宏表（`ErbLoader.cs:415-424` 的 macroDic 装载 +
/// `LexicalAnalyzer.cs:724-765` 的展开），含宏名的函数预测必然少指令；这些函数
/// **整族**剔出本批判红面并单列读数（`宏名未装载`；表里有的宏已在词法层展开），
/// 不拿「少了几条」冒充 d-8b-2 的账。
/// 只做名字扫描、不做预处理器判定 ⇒ 只会**多剔**不会少剔（偏保守）。
fn load_define_names(root: &Path) -> HashSet<String> {
    let mut files: Vec<PathBuf> = Vec::new();
    walk_erb(root, &mut files);
    let mut out: HashSet<String> = HashSet::new();
    for f in &files {
        let bytes = match fs::read(f) {
            Ok(b) => b,
            Err(_) => continue,
        };
        let text = String::from_utf8_lossy(&bytes);
        for line in text.lines() {
            let t = line.trim_start();
            if !t.starts_with('#') {
                continue;
            }
            let up = t.to_uppercase();
            if !up.starts_with("#DEFINE") {
                continue;
            }
            let rest = &t["#DEFINE".len()..];
            let name = rest.trim_start().split(|c: char| !(c.is_alphanumeric() || c == '_')).next().unwrap_or("");
            if !name.is_empty() {
                out.insert(name.to_uppercase());
            }
        }
    }
    out
}

/// 语句原文里是否出现某个 `#DEFINE` 宏名（按标识符切词、大小写不敏感）。
fn uses_macro(u: &Unit, names: &HashSet<String>) -> bool {
    for s in &u.stmts {
        for w in s.raw.split(|c: char| !(c.is_alphanumeric() || c == '_')) {
            if !w.is_empty() && names.contains(&w.to_uppercase()) {
                return true;
            }
        }
    }
    false
}

/// 递归收集 `.erb` / `.erh`（扩展名大小写不敏感）。
fn walk_erb(dir: &Path, out: &mut Vec<PathBuf>) {
    let rd = match fs::read_dir(dir) {
        Ok(r) => r,
        Err(_) => return,
    };
    for e in rd.flatten() {
        let p = e.path();
        if p.is_dir() {
            walk_erb(&p, out);
        } else {
            let ext = p.extension().and_then(|s| s.to_str()).unwrap_or("").to_ascii_lowercase();
            if ext == "erb" || ext == "erh" {
                out.push(p);
            }
        }
    }
}

/// 每个 unit 在同一 `(函数名, 源文件)` 里的**源内序号**（第一次出现记 0）。
///
/// 为什么需要：`EVENTCOM` 在 `fromEN/QOL/QoL_Misc.ERB` 有两个标签，基线里就有两个成员位
/// （`EVENTCOM#3432` / `EVENTCOM#3451`），只数「可覆盖」的 unit 会整体错位 —— 序号必须
/// 把随后被 `covered()` 闸挡掉、以及被禁载的 unit 一起算（它们在基线里照样占位）。
/// 返回 `(源内序号, 该 `(名, 文件)` 组的 unit 总数)`：总数是 `member_by_file` 的
/// **不猜**前提 —— 只有基线成员数与该组源 unit 数相等时才敢按序号取。
fn file_ordinals(units: &[Unit]) -> Vec<(usize, usize)> {
    let mut counter: HashMap<(&str, &str), (usize, usize)> = HashMap::new();
    for u in units {
        counter.entry((u.name.as_str(), u.file.as_str())).or_insert((0, 0)).1 += 1;
    }
    let mut out: Vec<(usize, usize)> = Vec::with_capacity(units.len());
    let mut seen: HashMap<(&str, &str), usize> = HashMap::new();
    for u in units {
        let key = (u.name.as_str(), u.file.as_str());
        let e = seen.entry(key).or_insert(0);
        out.push((*e, counter[&key].1));
        *e += 1;
    }
    out
}

/// 编译期「整文件禁载」面：**路径前缀**表，等价于
/// `core-vm/src/main/kotlin/com/eratw/port/core/policy/ErbPatchPolicy.kt:139-143` 的
/// `DisabledErbPatchCatalog.AI_CHAT`（`erbPathPrefixes = listOf("DLC/AI对话补丁/")`）。
///
/// 语义（`ErbPatchPolicy.kt:27-33` 的 KDoc）：禁载发生在**切片阶段**、组件独立于标签表 ——
/// 标签定义仍保留（函数登记为空体），于是 `CorpusCompile.kt:1414-1417` 走
/// `compileOne(u.def, emptyList(), stubParams(u.def))`，产物只剩 `compileFunction` 的合成收尾
/// （`ErbProgramCompiler.kt:510-522`：非方法一条 `RESULT = 0` marker + `_RET`，方法只 `_RET`/`_RETF`）。
/// 所以本侧要复刻的是「**预测空体**」，不是「跳过比对」——禁载 unit 的 stmts 清空后照常走
/// `family::emit_unit` 与基线逐条比，形态不一致照样判红。
///
/// 只按 `Unit.file` 的**相对路径**判定（不按函数名，不是白名单）：`ErbPatchPolicy`
/// 的排除对象本身就是文件。
///
/// **判据必须读基线自己的 `disabled-erb` 段，不许在本侧硬编码目录。** 旧实现写死
/// `["DLC/AI对话补丁/"]`，那是 ai-chat 插件 `enabled: false` 年代的快照；2026-12-04
/// PLUGIN-ENABLE-1 把 `specs/native-plugins.input.yaml:34-42` 的 `ai-chat` 翻成
/// `enabled: true` 后该目录**不再禁载**（启用插件拥路径受 `ErbPatchPolicy.kt:19-20` 保护），
/// 而基线里这些函数是有正常函数体的。本侧继续按旧前缀把语句清空，就拿「空体预测」去比
/// 「非空体基线」，必然报 89 条 `指令条数：预测 2 vs 基线 40` 的假红（实测全部集中在
/// `DLC/AI对话补丁/`）。改为以基线 manifest 的 `disabled-erb-file <rel>` 为准，与产出该
/// 基线的那次编译同尺；读不到 manifest（或段为空）即零禁载。
fn normalize_erb_rel(rel: &str) -> String {
    let s = rel.replace('\\', "/");
    let s = s.strip_prefix("./").unwrap_or(&s);
    s.trim_start_matches('/').to_ascii_lowercase()
}

/// 基线 `program.erbc` 同目录 `manifest.txt` 里登记的禁载脚本集合。
///
/// 段格式由 `ErbcArtifacts.kt:348-350` 钉死：`disabled-erb N` 后跟 N 行
/// `disabled-erb-file <rel>`；`ErbPatchExclusionTest.kt:265-268` 保证零禁载时**整段不写**。
fn load_disabled_erb(baseline: &Path) -> HashSet<String> {
    let mut out = HashSet::new();
    let manifest = baseline.with_file_name("manifest.txt");
    let Ok(bytes) = fs::read(manifest) else {
        return out;
    };
    let text = String::from_utf8_lossy(&bytes);
    for line in text.lines() {
        if let Some(rel) = line.strip_prefix("disabled-erb-file ") {
            let rel = normalize_erb_rel(rel.trim());
            if !rel.is_empty() {
                out.insert(rel);
            }
        }
    }
    out
}

fn patch_excluded(rel: &str, disabled: &HashSet<String>) -> bool {
    let rel = normalize_erb_rel(rel);
    if rel.is_empty() {
        return false;
    }
    disabled.iter().any(|rule| {
        let rule = rule.trim_end_matches('/');
        // 目录规则（以 / 结尾）走前缀且认目录边界；文件规则走全路径相等。
        if rule.is_empty() {
            false
        } else if rel == rule {
            true
        } else {
            rel.starts_with(&format!("{rule}/"))
        }
    })
}

/// 基线侧车 `program.meta` 的 `files` 段（`BootMetadata.kt:832-834`）：
/// `<Program 函数键> → 源文件相对路径`（'/' 分隔、相对语料根）。
///
/// 为什么必须读它：**事件成员体**在 Program 里只按**编译位序**命名
/// `<事件名>#<defIndex>`（`CorpusCompile.kt:474`，实测 `EVENTTRAIN#1765` 的 defIndex = 函数下标+1），
/// 容器段 4 只存名字、不存源文件，所以「哪个成员对应源侧哪个 unit」只能靠侧车这一列。
/// 读不到侧车（路径不存在 / 解析为空）时调用方回退到 `member_by_shape` 的形态启发式，
/// 行为与旧版逐位相同 —— 本函数只**加**对齐能力，不改任何判红口径。
///
/// 只扫 `file "<key>" "<path>"` 行（`BootMetadata.kt:834`），不解析其它段。
fn load_meta_files(baseline: &Path) -> HashMap<String, String> {
    let mut out: HashMap<String, String> = HashMap::new();
    let meta = baseline.with_file_name("program.meta");
    let Ok(bytes) = fs::read(&meta) else {
        return out;
    };
    let text = String::from_utf8_lossy(&bytes);
    for line in text.lines() {
        let Some(rest) = line.strip_prefix("file \"") else {
            continue;
        };
        // `file "<key>" "<path>"`：两个引号串，路径里不含转义引号（语料实测）。
        let Some((key, tail)) = rest.split_once("\" \"") else {
            continue;
        };
        let Some((path, _)) = tail.rsplit_once('"') else {
            continue;
        };
        out.insert(key.to_uppercase(), path.to_string());
    }
    out
}

/// 按**源文件**对齐事件成员体：`<KEY>#<...>` 里指向本 unit 所属文件的那一条。
///
/// 同文件同名多成员（`EVENTCOM` 在 `fromEN/QOL/QoL_Misc.ERB` 就有两条）时按**源内序**取：
/// `ord` = 该 unit 在同一 `(函数名, 文件)` 里的第几次出现（**含不可覆盖的 unit** —— 它们
/// 同样在基线里占一个成员位，漏计会整体错位）。基线成员按 `entry_pc` 升序 = 编译序 = 源内序。
fn member_by_file(
    prog: &Program,
    index: &HashMap<&str, Vec<usize>>,
    order: &[usize],
    files: &HashMap<String, String>,
    u: &Unit,
    ord: usize,
    group_len: usize,
    call_op: i32,
    ret_op: i32,
) -> Option<usize> {
    if files.is_empty() || u.file.is_empty() {
        return None;
    }
    let prefix = format!("{}#", u.name);
    let mut cand: Vec<usize> = Vec::new();
    for (name, poss) in index {
        if !name.starts_with(&prefix) {
            continue;
        }
        let Some(f) = files.get(&name.to_uppercase()) else {
            continue;
        };
        if f != &u.file {
            continue;
        }
        for &pos in poss {
            if !is_event_entry(prog, span_of(prog, order, pos), call_op, ret_op) {
                cand.push(pos);
            }
        }
    }
    cand.sort_unstable();
    if cand.len() == 1 {
        cand.pop()
    } else if cand.len() == group_len && ord < cand.len() {
        // 同文件多成员：**候选数与源侧 unit 数相等**才按源内序取（不猜）。
        Some(cand[ord])
    } else {
        None
    }
}

/// 事件成员体按 `<KEY>#<defIndex>` 命名（`CorpusCompile.kt:474`）：
/// 以「同前缀 + marker 条数 + 首条 marker 行号」唯一命中；不唯一即放弃对齐（不猜）。
/// 这是**侧车缺位时**的启发式兜底；有 `program.meta` 时先用 `member_by_file`。
fn member_by_shape(
    prog: &Program,
    index: &HashMap<&str, Vec<usize>>,
    order: &[usize],
    u: &Unit,
    call_op: i32,
    ret_op: i32,
) -> Option<usize> {
    let prefix = format!("{}#", u.name);
    let want_markers = u.supported() + usize::from(!u.is_method);
    let first_line = u.stmts.iter().find(|s| s.body.is_some()).map(|s| s.line).unwrap_or(-1);
    let mut hit = None;
    let mut hits = 0usize;
    for (name, poss) in index {
        if !name.starts_with(&prefix) {
            continue;
        }
        for &pos in poss {
            let sp = span_of(prog, order, pos);
            if is_event_entry(prog, sp, call_op, ret_op) {
                continue;
            }
            let (start, end) = sp;
            let mut markers = 0usize;
            let mut first = None;
            for pc in start..end {
                let i = prog.code[pc];
                if is_marker(i.op) {
                    markers += 1;
                    if first.is_none() {
                        first = prog.lines.as_ref().map(|l| l[pc]);
                    }
                }
            }
            if markers == want_markers && first == Some(first_line) {
                hits += 1;
                hit = Some(pos);
                if hits > 1 {
                    return None;
                }
            }
        }
    }
    if hits == 1 {
        hit
    } else {
        None
    }
}

/// 合成事件入口（`compileEventEntry`，`ErbProgramCompiler.kt:561-586`）：首条 `_CALL`、
/// 末条 `_RET`、整段行号全 `-1`（成员体总有真实源码行的语句）。
fn is_event_entry(prog: &Program, (start, end): (usize, usize), call_op: i32, ret_op: i32) -> bool {
    if end <= start {
        return false;
    }
    if prog.code[start].op != call_op || prog.code[end - 1].op != ret_op {
        return false;
    }
    prog.lines
        .as_ref()
        .map(|l| l.get(start..end).map(|s| s.iter().all(|x| *x == -1)).unwrap_or(false))
        .unwrap_or(false)
}

/// 一条**构造出来的**段 3 语句 ↔ 基线同区间记录：容器字段与形态判硬、表达式与前导判软。
///
/// 这是本批的模型级判据：`built` 来自 `family::build_stmt`（`CodeBuilder` 的段内局部池），
/// 下标是**局部**的，所以只比「字段的值/形状」，不比下标本身。
fn compare_built_stmt(
    cb: &CodeBuilder,
    pool: &ir::StmtPool,
    built: &Stmt,
    base: &Stmt,
) -> Option<Diff> {
    if built.tag != base.tag {
        return Some(Diff {
            hard: true,
            kind: "标签",
            what: format!("tag 基线 {} vs 构造 {}", base.tag, built.tag),
        });
    }
    if built.line != base.line {
        return Some(Diff {
            hard: true,
            kind: "行号",
            what: format!("行号 基线 {} vs 构造 {}", base.line, built.line),
        });
    }
    let raw_b = cb.stmt_string(built.raw).unwrap_or("");
    let raw_a = pool.strings.get(base.raw as usize).map(String::as_str).unwrap_or("");
    if raw_b != raw_a {
        return Some(Diff {
            hard: true,
            kind: "raw",
            what: format!("raw 基线 {raw_a:?} vs 构造 {raw_b:?}"),
        });
    }
    let code_b = cb.stmt_string(built.code).unwrap_or("");
    let code_a = pool.strings.get(base.code as usize).map(String::as_str).unwrap_or("");
    if code_b != code_a {
        return Some(Diff {
            hard: true,
            kind: "语句名",
            what: format!("code 基线 {code_a} vs 构造 {code_b}"),
        });
    }
    match (&built.body, &base.body) {
        (
            StmtBody::Print { arg_type, bits, flag },
            StmtBody::Print { arg_type: at, bits: ab, flag: af },
        ) => {
            let at_b = cb.stmt_string(*arg_type).unwrap_or("");
            let at_a = pool.strings.get(*at as usize).map(String::as_str).unwrap_or("");
            if at_b != at_a {
                return Some(Diff {
                    hard: true,
                    kind: "argType",
                    what: format!("argType 基线 {at_a} vs 构造 {at_b}"),
                });
            }
            if bits != ab {
                return Some(Diff {
                    hard: true,
                    kind: "后缀位",
                    what: format!("后缀位 基线 {ab:#05x} vs 构造 {bits:#05x}"),
                });
            }
            if flag != af {
                return Some(Diff {
                    hard: true,
                    kind: "flag",
                    what: format!("flag 基线 {af} vs 构造 {flag}"),
                });
            }
        }
        (
            StmtBody::Assign { dest, op },
            StmtBody::Assign { dest: ad, op: ao },
        ) => {
            let op_b = cb.stmt_string(*op).unwrap_or("");
            let op_a = pool.strings.get(*ao as usize).map(String::as_str).unwrap_or("");
            if op_b != op_a {
                return Some(Diff {
                    hard: true,
                    kind: "运算符名",
                    what: format!("运算符 基线 {op_a} vs 构造 {op_b}"),
                });
            }
            if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *dest, *ad, "左值") {
                return Some(d);
            }
        }
        (StmtBody::Returns(bs), StmtBody::Returns(rs)) => {
            if bs.len() != rs.len() {
                return Some(Diff {
                    hard: true,
                    kind: "返回值项数",
                    what: format!("RETURN 项数 基线 {} vs 构造 {}", rs.len(), bs.len()),
                });
            }
            for (n, (x, y)) in bs.iter().zip(rs.iter()).enumerate() {
                if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "返回值") {
                    return Some(Diff {
                        kind: d.kind,
                        hard: d.hard,
                        what: format!("第 {n} 项：{}", d.what),
                    });
                }
            }
        }
        // 普通指令（`StmtTag.INSTRUCTION`）：类字段为空，形态差异落参数记录（见下）。
        (StmtBody::NoFields, StmtBody::NoFields) => {}
        // `StmtTag.DATA`：类字段是语句串池下标（`ErbcWriter.kt:1146` 的 `str(s.text)`），
        // 按串值比对；参数记录仍走下面的通用分支。
        (StmtBody::One(b), StmtBody::One(a)) if base.tag == 37 => {
            let bs = cb.stmt_string(*b).unwrap_or("");
            let as_ = pool.strings.get(*a as usize).map(|s| s.as_str()).unwrap_or("");
            if bs != as_ {
                return Some(Diff {
                    hard: true,
                    kind: "类字段",
                    what: format!("DATA 文本 基线 {as_:?} vs 构造 {bs:?}"),
                });
            }
        }
        // `StmtTag.METHOD`=9：类字段是**方法名**语句串池下标（`ErbcWriter.kt:1202`
        // `o.u32(str(s.methodName))`），形状同 DATA，按串值比对。不补这条臂则任何 METHOD
        // 语句都落 `_` 硬红「形态」（family.rs:573-579 的 KDoc 就是为此把预测池默认关掉的）。
        (StmtBody::One(b), StmtBody::One(a)) if base.tag == 9 => {
            let bs = cb.stmt_string(*b).unwrap_or("");
            let as_ = pool.strings.get(*a as usize).map(|s| s.as_str()).unwrap_or("");
            if bs != as_ {
                return Some(Diff {
                    hard: true,
                    kind: "类字段",
                    what: format!("METHOD 方法名 基线 {as_:?} vs 构造 {bs:?}"),
                });
            }
        }
        _ => {
            return Some(Diff {
                hard: true,
                kind: "形态",
                what: format!("类字段形态 基线 {:?} vs 构造 {:?}", base.body, built.body),
            })
        }
    }
    compare_built_arg(cb, pool, built.arg.as_ref(), base.arg.as_ref())
}

/// 参数记录：形状与 `addConst` 硬判、表达式与常量前导软判（同 `compare_arg` 的两档归属）。
pub fn compare_built_arg(
    cb: &CodeBuilder,
    pool: &ir::StmtPool,
    built: Option<&ir::Arg>,
    base: Option<&ir::Arg>,
) -> Option<Diff> {
    let (Some(b), Some(a)) = (built, base) else {
        return match (built, base) {
            (None, None) => None,
            _ => Some(Diff {
                hard: true,
                kind: "元数据",
                what: "参数记录有无 基线 vs 构造 不一致".into(),
            }),
        };
    };
    if std::mem::discriminant(&b.body) != std::mem::discriminant(&a.body) {
        return Some(Diff {
            hard: true,
            kind: "元数据",
            what: format!("参数形态 基线 {:?} vs 构造 {:?}", a.body, b.body),
        });
    }
    // 表达式形态的标签允许 1 `VOID` / 2 `EXPRESSION` 互认（Kotlin 的 `ExpressionArgument` 恒写 2，
    // 但历史产物里有 1 的形态）；其余形态标签必须逐位相等。
    //
    // `One(_)` 是不带「单 u32」这一形状约束的所有单槽参数共用的变体（2/10/12/26/45 …），
    // 其中 10 `PRINT_DATA` 与 12 `STR_DATA` 是 d-7c 新纳的族（`ErbcWriter.kt:934` / `:942`）：
    // 这两族**不走** 1/2 互认，必须标签相等，否则会把「基线 10 vs 构造 10」误判成硬差异。
    let tag_ok = match &b.body {
        ArgBody::One(_) => matches!(a.tag, 1 | 2) || a.tag == b.tag,
        _ => a.tag == b.tag,
    };
    if !tag_ok {
        return Some(Diff {
            hard: true,
            kind: "参数标签",
            what: format!("参数标签 基线 {} vs 构造 {}", a.tag, b.tag),
        });
    }
    let b_preamble = (
        b.is_const,
        b.konst.map(|(i, v)| (cb.stmt_string(i).unwrap_or("").to_string(), v)),
    );
    let a_preamble = (
        a.is_const,
        a.konst.map(|(i, v)| (pool.strings.get(i as usize).cloned().unwrap_or_default(), v)),
    );
    if b_preamble != a_preamble {
        return Some(Diff {
            hard: false,
            kind: "常量前导",
            what: format!("常量前导 基线 {a_preamble:?} vs 构造 {b_preamble:?}"),
        });
    }
    match (&b.body, &a.body) {
        (ArgBody::Void, ArgBody::Void) => None,
        // `VARSIZE`（ArgTag 45，`family.rs` 的 `SArg::Varsize` 写 `seed_stmt_string`）：单槽是
        // **变量名**（语句串池下标，`ErbcWriter.kt:1140` `o.u32(str(name))`），不是表达式节点。
        // 按节点池比会把「同一变量名、两个池里下标不同」误判成差异 —— 按**串内容**比。
        (ArgBody::One(x), ArgBody::One(y)) if b.tag == 45 => {
            cmp_stmt_string_slots(cb, pool, &[(*x, *y)], 0)
        }
        (ArgBody::One(x), ArgBody::One(y)) => {
            cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "右值")
        }
        (ArgBody::ExprList(xs), ArgBody::ExprList(ys)) => {
            if xs.len() != ys.len() {
                return Some(Diff {
                    hard: false,
                    kind: "右值",
                    what: format!("项数 基线 {} vs 构造 {}", ys.len(), xs.len()),
                });
            }
            for (n, (x, y)) in xs.iter().zip(ys.iter()).enumerate() {
                if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "右值") {
                    return Some(Diff {
                        kind: d.kind,
                        hard: d.hard,
                        what: format!("第 {n} 项：{}", d.what),
                    });
                }
            }
            None
        }
        (
            ArgBody::Set { dest: bd, term: bt, add_const: bc },
            ArgBody::Set { dest: ad, term: at, add_const: ac },
        ) => {
            if *bc != *ac {
                return Some(Diff {
                    hard: true,
                    kind: "addConst",
                    what: format!("addConst 基线 {ac} vs 构造 {bc}"),
                });
            }
            if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *bd, *ad, "左值") {
                return Some(d);
            }
            match (*bt, *at) {
                (x, y) if x == NONE_U32 && y == NONE_U32 => None,
                (x, y) => cmp_nodes(cb.stmt_nodes(), &pool.nodes, x, y, "右值"),
            }
        }
        (
            ArgBody::SetArray { dest: bd, exprs: be, ints: bi, strs: bs },
            ArgBody::SetArray { dest: ad, exprs: ae, ints: ai, strs: as_ },
        ) => {
            if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *bd, *ad, "左值") {
                return Some(d);
            }
            if be.len() != ae.len() {
                return Some(Diff {
                    hard: false,
                    kind: "右值",
                    what: format!("SP_SET_ARRAY 项数 基线 {} vs 构造 {}", ae.len(), be.len()),
                });
            }
            for (n, (x, y)) in be.iter().zip(ae.iter()).enumerate() {
                if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "右值") {
                    return Some(Diff {
                        kind: d.kind,
                        hard: d.hard,
                        what: format!("SP_SET_ARRAY 第 {n} 项：{}", d.what),
                    });
                }
            }
            if bi != ai {
                return Some(Diff {
                    hard: false,
                    kind: "常量前导",
                    what: format!("SP_SET_ARRAY 整型常量表 基线 {ai:?} vs 构造 {bi:?}"),
                });
            }
            let bs: Option<Vec<String>> = bs.as_ref().map(|v| {
                v.iter().map(|i| cb.stmt_string(*i).unwrap_or("").to_string()).collect()
            });
            let as_strings: Option<Vec<String>> = as_
                .as_ref()
                .map(|v| v.iter().map(|i| pool.strings.get(*i as usize).cloned().unwrap_or_default()).collect());
            if bs != as_strings {
                return Some(Diff {
                    hard: false,
                    kind: "常量前导",
                    what: format!("SP_SET_ARRAY 串常量表 基线 {as_strings:?} vs 构造 {bs:?}"),
                });
            }
            None
        }
        // 裸 u32 槽序列（`SP_COLOR` / `SP_VAR_SET` / `SP_BUTTON` / `SP_ARRAY_*` / `SP_CVAR_SET` /
        // `SP_TINPUTS` …）：槽「有无」是形状（硬），槽内表达式归符号层（软）。
        // `SPLIT`（ArgTag 39，`ErbcWriter.kt:1108-1115`）：目标 / 分隔 / **目标名（语句串池）** / 序号。
        // 目标名是语句串池下标（`family.rs` 的 `SArg::Split` 走 `seed_stmt_string`），按节点池比对
        // 必然假差异（两池量级、序都不同：实测节点 1,814,836 / 串 2,109,069）。
        (ArgBody::U32x4(b4), ArgBody::U32x4(a4)) if b.tag == 39 => {
            cmp_expr_slots_with_string(cb, pool, b4, a4, &[2])
        }
        // `HTMLSPLIT`（ArgTag 28，`ErbcWriter.kt:1098-1102`）：目标 / **目标名（语句串池）** / 序号。
        (ArgBody::U32x3(b3), ArgBody::U32x3(a3)) if b.tag == 28 => {
            cmp_expr_slots_with_string(cb, pool, b3, a3, &[1])
        }
        (ArgBody::U32x2(b), ArgBody::U32x2(a)) => cmp_u32_slots(cb, pool, b, a),
        (ArgBody::U32x3(b), ArgBody::U32x3(a)) => cmp_u32_slots(cb, pool, b, a),
        (ArgBody::U32x4(b), ArgBody::U32x4(a)) => cmp_u32_slots(cb, pool, b, a),
        (ArgBody::U32x5(b), ArgBody::U32x5(a)) => cmp_u32_slots(cb, pool, b, a),
        (ArgBody::U32x6(b), ArgBody::U32x6(a)) => cmp_u32_slots(cb, pool, b, a),
        // `BIT_ARG`：目标（左值）+ 位序号列（右值）；位序号项数属右值（软）。
        (ArgBody::Bit { dest: bd, exprs: be }, ArgBody::Bit { dest: ad, exprs: ae }) => {
            if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *bd, *ad, "左值") {
                return Some(d);
            }
            if be.len() != ae.len() {
                return Some(Diff {
                    hard: false,
                    kind: "右值",
                    what: format!("位序号项数 基线 {} vs 构造 {}", ae.len(), be.len()),
                });
            }
            for (n, (x, y)) in be.iter().zip(ae.iter()).enumerate() {
                if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "右值") {
                    return Some(Diff {
                        kind: d.kind,
                        hard: d.hard,
                        what: format!("位序号第 {n} 项：{}", d.what),
                    });
                }
            }
            None
        }
        // `SP_ARRAY_SORT`：目标（左值）+ `u8 sort`（硬）+ 两个序号槽。
        (
            ArgBody::ArraySort { dest: bd, sort: bs, a: ba, b: bb },
            ArgBody::ArraySort { dest: ad, sort: as_, a: aa, b: ab },
        ) => {
            if bs != as_ {
                return Some(Diff {
                    hard: true,
                    kind: "排序方向",
                    what: format!("SP_ARRAY_SORT sort 基线 {as_} vs 构造 {bs}"),
                });
            }
            if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *bd, *ad, "左值") {
                return Some(d);
            }
            cmp_u32_slots(cb, pool, &[*ba, *bb], &[*aa, *ab])
        }
        // `SP_SORTCHARA`（ArgTag 38）：排序键（左值，软）+ `u8` 方向（构造结果，硬）。
        (
            ArgBody::SortChara { key: bk, order: bo },
            ArgBody::SortChara { key: ak, order: ao },
        ) => {
            if bo != ao {
                return Some(Diff {
                    hard: true,
                    kind: "排序方向",
                    what: format!("SP_SORTCHARA sortOrder 基线 {ao} vs 构造 {bo}"),
                });
            }
            cmp_nodes(cb.stmt_nodes(), &pool.nodes, *bk, *ak, "左值")
        }
        // `SP_PRINT_IMG`（ArgTag 31）：三名槽 + `mixedList`；`NONE_REF` 与 px 位是构造结果（硬），
        // 槽内表达式归符号层（软）。
        (
            ArgBody::PrintImg { name: bn, nameb: bnb, namem: bnm, parts: bp },
            ArgBody::PrintImg { name: an, nameb: anb, namem: anm, parts: ap },
        ) => {
            for (x, y, what) in [(*bn, *an, "名"), (*(bnb), *(anb), "名b"), (*(bnm), *(anm), "名m")] {
                if x == NONE_U32 || y == NONE_U32 {
                    if x != y {
                        return Some(Diff {
                            hard: true,
                            kind: "操作数槽",
                            what: format!("{what} 基线 {} vs 构造 {}", node_desc(&pool.nodes, y), node_desc(cb.stmt_nodes(), x)),
                        });
                    }
                    continue;
                }
                if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, x, y, "右值") {
                    return Some(Diff { kind: d.kind, hard: d.hard, what: format!("{what}：{}", d.what) });
                }
            }
            match (bp, ap) {
                (None, None) => None,
                (Some(bv), Some(av)) => {
                    if bv.len() != av.len() {
                        return Some(Diff {
                            hard: true,
                            kind: "形态",
                            what: format!("SP_PRINT_IMG 槽数 基线 {} vs 构造 {}", av.len(), bv.len()),
                        });
                    }
                    for (n, ((x, px_b), (y, px_a))) in bv.iter().zip(av.iter()).enumerate() {
                        if px_b != px_a {
                            return Some(Diff {
                                hard: true,
                                kind: "px 标记",
                                what: format!("第 {n} 槽 isPx 基线 {px_a} vs 构造 {px_b}"),
                            });
                        }
                        if *x == NONE_U32 || *y == NONE_U32 {
                            if *x != *y {
                                return Some(Diff {
                                    hard: true,
                                    kind: "操作数槽",
                                    what: format!("第 {n} 槽 基线 {} vs 构造 {}", node_desc(&pool.nodes, *y), node_desc(cb.stmt_nodes(), *x)),
                                });
                            }
                            continue;
                        }
                        if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "右值") {
                            return Some(Diff {
                                kind: d.kind,
                                hard: d.hard,
                                what: format!("第 {n} 槽：{}", d.what),
                            });
                        }
                    }
                    None
                }
                _ => Some(Diff {
                    hard: true,
                    kind: "形态",
                    what: "SP_PRINT_IMG 参数列 一侧 None 一侧 Some".to_string(),
                }),
            }
        }
        // `SP_PRINT_SHAPE`：`mixedList`；槽数（1/4）与 `isPx` 是构造结果（硬），槽内表达式归符号层（软）。
        (ArgBody::Shape(b), ArgBody::Shape(a)) => {
            if b.len() != a.len() {
                return Some(Diff {
                    hard: true,
                    kind: "形态",
                    what: format!("SP_PRINT_SHAPE 槽数 基线 {} vs 构造 {}", a.len(), b.len()),
                });
            }
            for (n, ((x, px_b), (y, px_a))) in b.iter().zip(a.iter()).enumerate() {
                if px_b != px_a {
                    return Some(Diff {
                        hard: true,
                        kind: "px 标记",
                        what: format!("第 {n} 槽 isPx 基线 {px_a} vs 构造 {px_b}"),
                    });
                }
                if *x == NONE_U32 || *y == NONE_U32 {
                    if *x != *y {
                        return Some(Diff {
                            hard: true,
                            kind: "操作数槽",
                            what: format!(
                                "第 {n} 槽 基线 {} vs 构造 {}",
                                node_desc(&pool.nodes, *y),
                                node_desc(cb.stmt_nodes(), *x)
                            ),
                        });
                    }
                    continue;
                }
                if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "右值") {
                    return Some(Diff {
                        kind: d.kind,
                        hard: d.hard,
                        what: format!("第 {n} 槽：{}", d.what),
                    });
                }
            }
            None
        }
        // `SP_TIMES`：目标 + `f64` 位型；数值位型是构造结果（硬），目标节点归符号层（软）。
        (ArgBody::Times { dest: bd, value: bv }, ArgBody::Times { dest: ad, value: av }) => {
            if bv != av {
                return Some(Diff {
                    hard: true,
                    kind: "计数",
                    what: format!("SP_TIMES 数值位型 基线 {av:016x} vs 构造 {bv:016x}"),
                });
            }
            cmp_nodes(cb.stmt_nodes(), &pool.nodes, *bd, *ad, "左值")
        }
        // `ExpressionsArgument`（`ArgTag.EXPRESSIONS`，`ErbcWriter.kt:897-913`）与
        // `SpDtColumnOptions`（`ArgTag.SP_DT_COLUMN_OPTIONS`，`ErbcWriter.kt:1001-1013`）：
        // 比较口径各自成文件级函数，CLI 对拍与 `tests/rust6_instr.rs` 共用同一份判据。
        (ArgBody::Types(b), ArgBody::Types(a)) => cmp_types_arg(cb.stmt_nodes(), &pool.nodes, b, a),
        (
            ArgBody::DtColumn { dt: bd, column: bc, cols: bcols, exprs: be },
            ArgBody::DtColumn { dt: ad, column: ac, cols: acols, exprs: ae },
        ) => cmp_dt_column_arg(
            cb.stmt_nodes(),
            &pool.nodes,
            (*bd, *bc, bcols, be),
            (*ad, *ac, acols, ae),
        ),
        // `SP_CALL` / `SP_CALLF` / `SP_CALL_SHARP` 的 `callTriple`（`ErbcWriter.kt:1144-1151`）：
        // 函数名 / 子名列 / 实参列三项全是 `internOpt` 的**表达式节点下标**（不是语句串池）。
        // 项数属形状（硬），节点内容归符号层（软）。旧版没有这条臂，`CHAT_ACTION` 两条带
        // `ArgBody::Call` 的实参会掉到末尾「元数据」兜底 ⇒ 明明两侧 Debug 打印逐字相同却判红。
        (
            ArgBody::Call { name: bn, args: ba, params: bp },
            ArgBody::Call { name: an, args: aa, params: ap },
        ) => {
            if let Some(d) = cmp_u32_slots(
                cb,
                pool,
                std::slice::from_ref(bn),
                std::slice::from_ref(an),
            ) {
                return Some(d);
            }
            for (label, built, base) in [
                ("子名", ba.as_slice(), aa.as_slice()),
                ("实参", bp.as_slice(), ap.as_slice()),
            ] {
                if built.len() != base.len() {
                    return Some(Diff {
                        hard: true,
                        kind: "参数形态",
                        what: format!("{label}项数 基线 {} vs 构造 {}", base.len(), built.len()),
                    });
                }
                if let Some(d) = cmp_u32_slots(cb, pool, built, base) {
                    return Some(Diff {
                        kind: d.kind,
                        hard: d.hard,
                        what: format!("{label}：{}", d.what),
                    });
                }
            }
            None
        }
        // 5 `INT_ASIGN` / 6 `STR_ASIGN`（VARI / VARS，`ErbcWriter.kt:954-964`）：
        // 名是**语句串池**下标（两池量级/序都不同，必须按串内容比）；长度列是裸 `i32`，
        // 逐位硬比；尾项按标签分 —— 5 是表达式节点（走 `cmp_nodes`）、6 是语句串池下标。
        (
            ArgBody::VarArray { name: bn, array: ba, tail: bt },
            ArgBody::VarArray { name: an, array: aa, tail: at },
        ) => {
            if ba != aa {
                return Some(Diff {
                    hard: true,
                    kind: "计数",
                    what: format!("VARI/VARS 长度列 基线 {aa:?} vs 构造 {ba:?}"),
                });
            }
            if let Some(d) = cmp_stmt_string_slots(cb, pool, &[(*bn, *an)], 0) {
                return Some(d);
            }
            match (b.tag, *bt, *at) {
                (6, x, y) => cmp_stmt_string_slots(cb, pool, &[(x, y)], 2),
                (_, x, y) if x == NONE_U32 && y == NONE_U32 => None,
                (_, x, y) if x == NONE_U32 || y == NONE_U32 => Some(Diff {
                    hard: true,
                    kind: "操作数槽",
                    what: format!("VARI 初值槽 基线 {} vs 构造 {}", node_desc(&pool.nodes, y), node_desc(cb.stmt_nodes(), x)),
                }),
                (_, x, y) => cmp_nodes(cb.stmt_nodes(), &pool.nodes, x, y, "右值"),
            }
        }
        (b, a) => Some(Diff {
            hard: true,
            kind: "元数据",
            what: format!("参数形态 基线 {a:?} vs 构造 {b:?}"),
        }),
    }
}

/// `ArgTag 4`（`ExpressionsArgument`，`ErbcWriter.kt:897-913`）：`u32 项数` + 每项
/// 「`u8` 声明类型 + 项下标」。**项数与类型表属形状（硬）**，项内表达式归符号层（软，
/// 走 `cmp_nodes`）；槽「有无」（`NONE_REF`）与 `cmp_u32_slots` 同口径按形状判。
pub fn cmp_types_arg(
    built_nodes: &[ExprNode],
    base_nodes: &[ExprNode],
    b: &[(u8, u32)],
    a: &[(u8, u32)],
) -> Option<Diff> {
    if b.len() != a.len() {
        return Some(Diff {
            hard: true,
            kind: "项数",
            what: format!("Types 项数 基线 {} vs 构造 {}", a.len(), b.len()),
        });
    }
    for (n, ((bt, bx), (at, ay))) in b.iter().zip(a.iter()).enumerate() {
        if bt != at {
            return Some(Diff {
                hard: true,
                kind: "声明类型",
                what: format!("第 {n} 项声明类型 基线 {at} vs 构造 {bt}"),
            });
        }
        if *bx == NONE_U32 || *ay == NONE_U32 {
            if bx != ay {
                return Some(Diff {
                    hard: true,
                    kind: "操作数槽",
                    what: format!(
                        "第 {n} 项 基线 {} vs 构造 {}",
                        node_desc(base_nodes, *ay),
                        node_desc(built_nodes, *bx)
                    ),
                });
            }
            continue;
        }
        if let Some(d) = cmp_nodes(built_nodes, base_nodes, *bx, *ay, "右值") {
            return Some(Diff {
                kind: d.kind,
                hard: d.hard,
                what: format!("第 {n} 项：{}", d.what),
            });
        }
    }
    None
}

/// `ArgTag 24`（`SpDtColumnOptions`，`ErbcWriter.kt:1001-1013`）：dt / column 两个
/// `internOpt`、`u32 选项数` + 每选项 `u8` 线值、值列 `internOpt`。选项个数与选项线值属
/// 形状（硬），dt / column / 各值归符号层（软）。
pub fn cmp_dt_column_arg(
    built_nodes: &[ExprNode],
    base_nodes: &[ExprNode],
    b: (u32, u32, &[u8], &[u32]),
    a: (u32, u32, &[u8], &[u32]),
) -> Option<Diff> {
    let (bd, bc, bcols, be) = b;
    let (ad, ac, acols, ae) = a;
    if bcols != acols {
        return Some(Diff {
            hard: true,
            kind: "选项列",
            what: format!("DT 选项列 基线 {acols:?} vs 构造 {bcols:?}"),
        });
    }
    if be.len() != ae.len() {
        return Some(Diff {
            hard: true,
            kind: "项数",
            what: format!("DT 值列项数 基线 {} vs 构造 {}", ae.len(), be.len()),
        });
    }
    for (n, (x, y)) in [(bd, ad), (bc, ac)].iter().enumerate() {
        if *x == NONE_U32 || *y == NONE_U32 {
            if x != y {
                return Some(Diff {
                    hard: true,
                    kind: "操作数槽",
                    what: format!(
                        "DT 第 {n} 槽 基线 {} vs 构造 {}",
                        node_desc(base_nodes, *y),
                        node_desc(built_nodes, *x)
                    ),
                });
            }
            continue;
        }
        if let Some(d) = cmp_nodes(built_nodes, base_nodes, *x, *y, "右值") {
            return Some(Diff {
                kind: d.kind,
                hard: d.hard,
                what: format!("DT 第 {n} 槽：{}", d.what),
            });
        }
    }
    for (n, (x, y)) in be.iter().zip(ae.iter()).enumerate() {
        if *x == NONE_U32 || *y == NONE_U32 {
            if x != y {
                return Some(Diff {
                    hard: true,
                    kind: "操作数槽",
                    what: format!(
                        "DT 第 {n} 值 基线 {} vs 构造 {}",
                        node_desc(base_nodes, *y),
                        node_desc(built_nodes, *x)
                    ),
                });
            }
            continue;
        }
        if let Some(d) = cmp_nodes(built_nodes, base_nodes, *x, *y, "右值") {
            return Some(Diff {
                kind: d.kind,
                hard: d.hard,
                what: format!("DT 第 {n} 值：{}", d.what),
            });
        }
    }
    None
}

/// 裸 u32 槽序列的逐槽比较：`NONE_REF` 槽「有无」是形状（硬），非空槽内表达式归符号层（软）。
fn cmp_u32_slots(
    cb: &CodeBuilder,
    pool: &ir::StmtPool,
    b: &[u32],
    a: &[u32],
) -> Option<Diff> {
    for (n, (x, y)) in b.iter().zip(a.iter()).enumerate() {
        if *x == NONE_U32 || *y == NONE_U32 {
            if *x != *y {
                return Some(Diff {
                    hard: true,
                    kind: "操作数槽",
                    what: format!(
                        "第 {n} 槽 基线 {} vs 构造 {}",
                        node_desc(&pool.nodes, *y),
                        node_desc(cb.stmt_nodes(), *x)
                    ),
                });
            }
            continue;
        }
        if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "右值") {
            return Some(Diff {
                kind: d.kind,
                hard: d.hard,
                what: format!("第 {n} 槽：{}", d.what),
            });
        }
    }
    None
}

/// **语句串池**槽（`SPLIT`/`HTMLSPLIT` 的目标名、`VARSIZE` 的变量名）逐槽按**串内容**比。
///
/// 为什么不能按节点池比：这些槽的 u32 是 `CodeBuilder::seed_stmt_string` 落的**语句串池下标**
/// （语句池串数与节点池的量级、序都不同），拿 `cmp_nodes` 去解释只会读到别的节点或越界，
/// 表现为「基线 FM(…) vs 构造 L0」这类与源文无关的假差异（实测占软差异 254 条）。
/// 语义等价判据 = 串内容相等（`ErbcWriter.kt:1098-1102/1108-1115/1140` 的写侧口径）。
fn cmp_stmt_string_slots(
    cb: &CodeBuilder,
    pool: &ir::StmtPool,
    pairs: &[(u32, u32)],
    first: usize,
) -> Option<Diff> {
    for (k, (bslot, aslot)) in pairs.iter().enumerate() {
        let built = cb.stmt_string(*bslot).unwrap_or("").to_string();
        let base = pool.strings.get(*aslot as usize).cloned().unwrap_or_default();
        if built != base {
            return Some(Diff {
                hard: false,
                kind: "右值",
                what: format!(
                    "第 {} 槽（语句串）基线 {base:?} vs 构造 {built:?}",
                    first + k
                ),
            });
        }
    }
    None
}

/// 裸 u32 槽序列里**夹着语句串池下标**的族（`SPLIT`=39 / `HTMLSPLIT`=28）。
///
/// 串槽按内容比（见 [`cmp_stmt_string_slots`]），其余槽沿用 `cmp_u32_slots` 的口径：
/// 槽「有无」是形状（硬），槽内表达式归符号层（软）。
fn cmp_expr_slots_with_string(
    cb: &CodeBuilder,
    pool: &ir::StmtPool,
    b: &[u32],
    a: &[u32],
    str_slots: &[usize],
) -> Option<Diff> {
    for (n, (x, y)) in b.iter().zip(a.iter()).enumerate() {
        if str_slots.contains(&n) {
            if let Some(d) = cmp_stmt_string_slots(cb, pool, &[(*x, *y)], n) {
                return Some(d);
            }
            continue;
        }
        if *x == NONE_U32 || *y == NONE_U32 {
            if *x != *y {
                return Some(Diff {
                    hard: true,
                    kind: "操作数槽",
                    what: format!(
                        "第 {n} 槽 基线 {} vs 构造 {}",
                        node_desc(&pool.nodes, *y),
                        node_desc(cb.stmt_nodes(), *x)
                    ),
                });
            }
            continue;
        }
        if let Some(d) = cmp_nodes(cb.stmt_nodes(), &pool.nodes, *x, *y, "右值") {
            return Some(Diff {
                kind: d.kind,
                hard: d.hard,
                what: format!("第 {n} 槽：{}", d.what),
            });
        }
    }
    None
}

/// 两个节点下标 → 结构相等（软档：表达式结构与常量折叠依赖符号表）。双方都是 `NONE_REF` 时相等。
fn cmp_nodes(
    built: &[ExprNode],
    base: &[ExprNode],
    b: u32,
    a: u32,
    kind: &'static str,
) -> Option<Diff> {
    if a == NONE_U32 || b == NONE_U32 {
        return if a == b {
            None
        } else {
            Some(Diff {
                hard: false,
                kind,
                what: format!("基线 {} vs 构造 {}", node_desc(base, a), node_desc(built, b)),
            })
        };
    }
    match (node_to_expr(built, b), node_to_expr(base, a)) {
        (Some(x), Some(y)) if expr_eq(&x, &y) => None,
        _ => Some(Diff {
            hard: false,
            kind,
            what: format!("基线 {} vs 构造 {}", node_desc(base, a), node_desc(built, b)),
        }),
    }
}

fn node_desc(nodes: &[ExprNode], idx: u32) -> String {
    match node_to_expr(nodes, idx) {
        Some(e) => e.describe(),
        None if idx == NONE_U32 => "<无操作数>".into(),
        None => format!("<坏节点 {idx}>"),
    }
}

/// 段 3 节点 → `Expr`。`describe()` 不输出位置，故位置统一填 `(-1,-1)` 即可（不影响比对）。
fn node_to_expr(nodes: &[ExprNode], idx: u32) -> Option<Expr> {
    if idx == NONE_U32 || idx as usize >= nodes.len() {
        return None;
    }
    let n = &nodes[idx as usize];
    Some(match n {
        ExprNode::IntLiteral { value, .. } => Expr::IntLiteral(*value, -1, -1),
        ExprNode::StrLiteral { value, .. } => Expr::StrLiteral(value.clone(), -1, -1),
        ExprNode::FloatLiteral { bits, .. } => Expr::FloatLiteral(f64::from_bits(*bits as u64), -1, -1),
        ExprNode::NullTerm { is_int, .. } => Expr::NullTerm(*is_int),
        ExprNode::VarRef { name, sub_key, operand_type, is_no_arg, is_const, indices, .. } => {
            let mut sub = Vec::new();
            for i in indices {
                sub.push(node_to_expr(nodes, *i)?);
            }
            Expr::VarRef {
                name: name.clone(),
                indices: sub,
                is_no_arg: *is_no_arg,
                ty: wire_operand(*operand_type)?,
                is_const: *is_const,
                sub_key: sub_key.clone(),
            }
        }
        ExprNode::KeywordIndexArg { expr, var_name, dim, .. } => Expr::KeywordIndexArg {
            expr: Box::new(node_to_expr(nodes, *expr)?),
            var_name: var_name.clone(),
            dim: *dim,
        },
        ExprNode::FuncCall { name, operand_type, args, .. } => {
            let mut list = Vec::new();
            for a in args {
                list.push(node_to_expr(nodes, *a));
            }
            Expr::FuncCall { name: name.clone(), args: list, ty: wire_operand(*operand_type)?  , line: -1, col: -1 }
        }
        ExprNode::Unary { op, operand, .. } => Expr::Unary {
            op: op_from_enum_name(op)?,
            operand: Box::new(node_to_expr(nodes, *operand)?),
         line: -1, col: -1 },
        ExprNode::UnaryAfter { op, operand, .. } => Expr::UnaryAfter {
            op: op_from_enum_name(op)?,
            operand: Box::new(node_to_expr(nodes, *operand)?),
        },
        ExprNode::Binary { op, left, right, operand_type, .. } => Expr::Binary {
            op: op_from_enum_name(op)?,
            left: Box::new(node_to_expr(nodes, *left)?),
            right: Box::new(node_to_expr(nodes, *right)?),
            ty: wire_operand(*operand_type)?,
         line: -1, col: -1 },
        ExprNode::Ternary { cond, if_true, if_false, operand_type, .. } => Expr::Ternary {
            cond: Box::new(node_to_expr(nodes, *cond)?),
            if_true: Box::new(node_to_expr(nodes, *if_true)?),
            if_false: Box::new(node_to_expr(nodes, *if_false)?),
            ty: wire_operand(*operand_type)?,
         line: -1, col: -1 },
        ExprNode::FormString { parts, .. } => {
            let mut list = Vec::new();
            for p in parts {
                list.push(match p {
                    ir::FormPart::Text(t) => FormPart::Text(t.clone()),
                    ir::FormPart::Embedded { ast, conv } => FormPart::Embedded {
                        expr: Box::new(node_to_expr(nodes, *ast)?),
                        conv: match conv {
                            ir::FormConv::Curly { width, align_left } => FormConv::Curly {
                                width: match width {
                                    Some(w) => Some(Box::new(node_to_expr(nodes, *w)?)),
                                    None => None,
                                },
                                align_left: *align_left,
                            },
                            ir::FormConv::Percent { width, align_left } => FormConv::Percent {
                                width: match width {
                                    Some(w) => Some(Box::new(node_to_expr(nodes, *w)?)),
                                    None => None,
                                },
                                align_left: *align_left,
                            },
                            ir::FormConv::YenAt { if_true, if_false } => FormConv::YenAt {
                                if_true: Box::new(node_to_expr(nodes, *if_true)?),
                                if_false: Box::new(node_to_expr(nodes, *if_false)?),
                            },
                        },
                    },
                });
            }
            Expr::Form { parts: list  , line: -1, col: -1 }
        }
    })
}

fn wire_operand(v: u8) -> Option<OperandType> {
    match v {
        0 => Some(OperandType::Int),
        1 => Some(OperandType::Str),
        2 => Some(OperandType::Float),
        _ => None,
    }
}

/// 结构相等（`Expr` 的 `PartialEq` 天然忽略位置）。
fn expr_eq(a: &Expr, b: &Expr) -> bool {
    a == b
}

#[cfg(test)]
mod tests {
    use super::*;

    // 软差异细分只读 `Diff.what` 的形态文本（`Expr::describe()`），故这里直接用真形态字符串
    // 钉住口径：`V{名}/{ty}/{c}/{n}/{sub}/{下标…}`（`expr.rs::describe`）。
    #[test]
    fn refine_kind_splits_var_causes() {
        let case = |l: &str, r: &str| {
            refine_kind("左值", &format!("基线 {l} vs 构造 {r}"))
        };
        // 名字只差大小写：语料里 `colorPick` / `COLORPICK` 这类写法差异。
        assert_eq!(case("VA/I/0/0/-/", "Va/I/0/0/-/"), "左值·名字大小写");
        // 名字完全不同：多半是变量被当成常量折走，属符号层缺口。
        assert_eq!(case("VA/I/0/0/-/", "VB/I/0/0/-/"), "左值·变量名不同");
        // 同名同维、类型标签不同（I/S/F 三态）。
        assert_eq!(case("VA/I/0/0/-/", "VA/S/0/0/-/"), "左值·变量类型");
        // 下标个数不同（裸名 vs 一维、一维 vs 二维）。
        assert_eq!(case("VA/I/0/0/-/", "VA/I/0/0/-/L1"), "左值·下标数");
        // 下标个数相同但表达式不同：属表达式层，不归变量形状。
        assert_eq!(case("VA/I/0/0/-/L1", "VA/I/0/0/-/L2"), "左值·下标表达式");
    }

    #[test]
    fn refine_kind_keeps_non_var_kinds() {
        // 非变量形态原样返回粗分类（不臆造子类）。
        assert_eq!(refine_kind("返回值", "基线 L1 vs 构造 L2"), "返回值");
        assert_eq!(refine_kind("表达式通道", "基线 I vs 构造 S"), "表达式通道");
        // 两侧形态不同（变量 vs 字面量）也不细拆。
        assert_eq!(refine_kind("右值", "基线 VA/I/0/0/-/ vs 构造 L1"), "右值");
        // what 里没有 ` vs 构造 ` 分隔符时不得 panic。
        assert_eq!(refine_kind("右值", "无分隔符"), "右值");
    }

    /// 「第 N 槽：」这类**槽/项前缀**必须先剥掉再取形态首字符：历史实现用
    /// `trim_start_matches("基线 ")`，带前缀时首字符是「第」，257 条槽内软差异全回落成粗
    /// `右值`（FORM/运算/调用结构三条子类长期为 0）。这里钉住三条子类都能穿透前缀分出来。
    #[test]
    fn refine_kind_strips_slot_prefix() {
        // FORM 结构（`SP_PRINT_SHAPE` 槽与 `cmp_u32_slots` 都带前缀）。
        assert_eq!(
            refine_kind("右值", "第 2 槽：基线 FM(T\"a\") vs 构造 FM(T\"b\")"),
            "右值·FORM 结构"
        );
        // 运算结构（前缀 + 根节点 `B`）。
        assert_eq!(
            refine_kind("右值", "第 0 槽：基线 BPLUS/I(VA/I0/0/-/L0,L1) vs 构造 BPLUS/I(VA/I0/0/-/L0,L2)"),
            "右值·运算结构"
        );
        // 函数调用结构（前缀 + 根节点 `C`）。
        assert_eq!(
            refine_kind("右值", "SP_SET_ARRAY 第 1 项：基线 CFA/S(L0) vs 构造 CFA/S(L0,L1)"),
            "右值·函数调用结构"
        );
        // 前缀里没有 `基线 ` 时按原样落粗分类（不 panic、不臆造子类）。
        assert_eq!(refine_kind("右值", "第 2 槽：无分隔符"), "右值");
    }

    #[test]
    fn gap_reason_is_two_way() {
        assert_eq!(gap_reason("解析失败"), "解析失败");
        assert_eq!(gap_reason("PrintStmt"), "未接族");
    }

    fn unit_named(name: &str, file: &str) -> Unit {
        Unit {
            name: name.to_string(),
            file: file.to_string(),
            arity: 0,
            defaults: Vec::new(),
            is_method: false,
            is_only: false,
            is_pri: false,
            is_later: false,
            returns_float: false,
            returns_str: false,
            line: 1,
            stmts: Vec::new(),
            unsupported: 0,
            form_skips: 0,
            local_vars: HashMap::new(),
            local_refs: Vec::new(),
            classes: HashMap::new(),
            case_fails: Vec::new(),
            parse_fails: Vec::new(),
        }
    }

    /// 禁载判定只认**基线 manifest 登记的路径**（`ErbcArtifacts.kt:348-350`），与函数名无关。
    /// 判据来自基线自身，不再是本侧的硬编码目录快照。
    #[test]
    fn patch_excluded_follows_baseline_manifest() {
        let disabled: HashSet<String> = [
            "DLC/AI对话补丁/人设.erb",
            "dlc/音乐补丁/", // 目录规则
        ]
        .into_iter()
        .map(normalize_erb_rel)
        .collect();
        assert!(patch_excluded("DLC/AI对话补丁/人设.erb", &disabled));
        // 路径归一大小写不敏感（`ErbPatchPolicy.normalize` + 规则语法大小写不敏感）。
        assert!(patch_excluded("dlc/ai对话补丁/人设.erb", &disabled));
        // 同目录里没登记的另一个文件：不得被整目录误伤。
        assert!(!patch_excluded("DLC/AI对话补丁/对话调用.erb", &disabled));
        // 目录规则认目录边界。
        assert!(patch_excluded("DLC/音乐补丁/a.ERB", &disabled));
        assert!(!patch_excluded("DLC/音乐补丁.x/a.erb", &disabled));
        assert!(!patch_excluded("fromEN/QOL/QoL_Misc.ERB", &disabled));
        assert!(!patch_excluded("", &disabled));
        // ai-chat 启用后旧硬编码前缀不该再误伤这 89 个函数。
        let empty = HashSet::new();
        assert!(!patch_excluded("DLC/AI对话补丁/对话调用.erb", &empty));
    }

    /// 源内序号必须把**不可覆盖/禁载**的同名同文件 unit 一起数：
    /// `EVENTCOM` 在 `fromEN/QOL/QoL_Misc.ERB` 有两个标签（一个 27 条可覆盖、一个 3 条不可覆盖），
    /// 基线里同样两个成员位（`EVENTCOM#3432` / `EVENTCOM#3451`），漏计会整体错位。
    #[test]
    fn file_ordinals_counts_uncoverable_units() {
        let us = vec![
            unit_named("EVENTCOM", "fromEN/QOL/QoL_Misc.ERB"),
            unit_named("EVENTCOMEND", "fromEN/QOL/QoL_Misc.ERB"),
            unit_named("EVENTCOM", "fromEN/QOL/QoL_Misc.ERB"),
            unit_named("EVENTCOM", "魔改内容/DokuToolLib/DOKU_BLACK_TECH.ERB"),
        ];
        // (源内序号, 组内 unit 总数)：EVENTCOM/QoL_Misc 组 = 2，DOKU 组 = 1。
        assert_eq!(file_ordinals(&us), vec![(0, 2), (0, 1), (1, 2), (0, 1)]);
    }

    /// 侧车 `files` 段解析（`BootMetadata.kt:832-834`）：键**大写**归一（与符号表同口径），
    /// 路径原样保留；文件缺失时返回空表（调用方退回形态启发式，行为与旧版逐位相同）。
    #[test]
    fn load_meta_files_parses_files_section() {
        let dir = std::env::temp_dir().join("erbcc-familycmp-meta-test");
        let _ = fs::create_dir_all(&dir);
        let base = dir.join("program.erbc");
        let meta = dir.join("program.meta");
        fs::write(
            &meta,
            "version 1\nfile \"EVENTCOM#3432\" \"fromEN/QOL/QoL_Misc.ERB\"\nfile \"EVENTCOM#3451\" \"fromEN/QOL/QoL_Misc.ERB\"\nfile \"M_KOJO_AI_INFO_KX\" \"DLC/AI对话补丁/人设.erb\"\nlabelset \"X\" 3\n",
        )
        .unwrap();
        let m = load_meta_files(&base);
        assert_eq!(m.get("EVENTCOM#3432").map(String::as_str), Some("fromEN/QOL/QoL_Misc.ERB"));
        assert_eq!(m.get("EVENTCOM#3451").map(String::as_str), Some("fromEN/QOL/QoL_Misc.ERB"));
        assert_eq!(m.get("M_KOJO_AI_INFO_KX").map(String::as_str), Some("DLC/AI对话补丁/人设.erb"));
        assert!(!m.contains_key("labelset \"X\" 3"), "非 file 行不得入表");
        // 侧车不存在：空表（不 panic、不改判红口径）。
        let _ = fs::remove_file(&meta);
        assert!(load_meta_files(&base).is_empty());
    }

    #[test]
    fn index_count_matches_describe_shape() {
        assert_eq!(index_count("VA/I/0/0/-/"), 0);
        assert_eq!(index_count("VA/I/0/0/-/L1"), 1);
        assert_eq!(index_count("VA/I/0/0/-/L1,L2"), 2);
        assert_eq!(index_count("VA/I/0/0/sub/L1,L2,L3"), 3);
    }
}

#[cfg(test)]
mod rust6_cmp_tests {
    //! R-6 判据端补全（ArgTag 4 EXPRESSIONS / 24 SP_DT_COLUMN_OPTIONS）的回归：
    //! 形状（项数 / 声明类型 / 选项列 / 槽有无）= 硬，项内表达式 = 软；未建模形状仍走
    //! catch-all 判硬，防 fail-loud 退化成 fail-silent。

    use super::*;
    use erbcc_rs::ir::{Arg, ArgBody, CodeBuilder, ExprNode};

    fn lit(v: i64) -> ExprNode {
        ExprNode::IntLiteral { value: v, line: 1, col: 1 }
    }

    #[test]
    fn types_value_diff_is_soft() {
        let built = [lit(7), lit(8)];
        let base = [lit(8), lit(9)];
        let d = cmp_types_arg(&built, &base, &[(1, 0), (1, 1)], &[(1, 0), (1, 1)])
            .expect("项内值不同应有差异记录");
        assert!(!d.hard, "项内表达式值不同属符号层，应判软");
        assert_eq!(d.kind, "右值");
    }

    #[test]
    fn types_len_diff_is_hard() {
        let built = [lit(7)];
        let base = [lit(7), lit(8)];
        let d = cmp_types_arg(&built, &base, &[(1, 0)], &[(1, 0), (1, 1)])
            .expect("项数不同应有差异记录");
        assert!(d.hard, "项数是形状");
        assert_eq!(d.kind, "项数");
    }

    #[test]
    fn types_decl_type_diff_is_hard() {
        let built = [lit(7)];
        let base = [lit(7)];
        let d = cmp_types_arg(&built, &base, &[(1, 0)], &[(2, 0)]).expect("声明类型不同应有差异记录");
        assert!(d.hard, "声明类型是形状");
        assert_eq!(d.kind, "声明类型");
    }

    #[test]
    fn types_none_slot_diff_is_hard() {
        let built = [lit(7)];
        let base = [lit(7)];
        let d = cmp_types_arg(&built, &base, &[(1, 0)], &[(1, NONE_U32)])
            .expect("槽有无不同应有差异记录");
        assert!(d.hard, "槽有无是形状（与 cmp_u32_slots 同口径）");
        assert_eq!(d.kind, "操作数槽");
    }

    #[test]
    fn dt_column_options_diff_is_hard() {
        let built = [lit(7)];
        let base = [lit(7)];
        let d = cmp_dt_column_arg(&built, &base, (0, 1, &[0], &[0]), (0, 1, &[0, 0], &[0, 0]))
            .expect("选项列不同应有差异记录");
        assert!(d.hard, "选项列是形状");
        assert_eq!(d.kind, "选项列");
    }

    #[test]
    fn dt_column_value_diff_is_soft() {
        let built = [lit(7)];
        let base = [lit(8)];
        let d = cmp_dt_column_arg(&built, &base, (0, 1, &[0], &[0]), (0, 1, &[0], &[0]))
            .expect("值不同应有差异记录");
        assert!(!d.hard, "值列表达式属符号层，应判软");
        assert_eq!(d.kind, "右值");
    }

    #[test]
    fn unknown_shape_still_hard_through_catch_all() {
        // `HtmlLineEnd`（ArgTag 47）只由解码器产出、构造路径不可达 ⇒ 本文件没有专臂：
        // catch-all 必须继续判硬（fail-loud），否则将来有人给它加了生产点却忘分类，
        // 会静默按「软」放过，等于关掉一条对拍判据。
        // （原用例拿 `SP_PRINT_IMG` 当未建模样本 —— 该形状自 VARI/VARS 定义腿起已有专臂，
        // 故改用仍未建模的解码器专用形状。）
        let cb = CodeBuilder::new();
        let pool = cb.stmt_pool_snapshot();
        let b = Arg {
            tag: 47,
            is_const: false,
            konst: None,
            body: ArgBody::HtmlLineEnd { term: 0, line_end: 1 },
        };
        let d = compare_built_arg(&cb, &pool, Some(&b), Some(&b)).expect("未建模形状应判差异");
        assert!(d.hard, "未建模形状必须走 catch-all 判硬");
        assert_eq!(d.kind, "元数据");
    }
}
