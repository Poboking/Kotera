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
            "--probe" => {
                probe = args.get(i + 1).cloned();
                i += 2;
            }
            "--help" | "-h" => {
                println!(
                    "usage: family-cmp <语料根> --baseline <program.erbc> [--funcodes <tsv>] \
                     [--opcodes <tsv>] [--max-diffs N] [--emuera-config <file> | --game-root <dir>]"
                );
                return 0;
            }
            "--emuera-config" | "--game-root" => {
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
    let (cfg, note) = config::lexer_config_from_cli(&args);
    println!("lexer-config: {note}");
    let units = match family::collect(&corpus, &funcs, &ops, &cfg) {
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
    report(&units, &prog, &ops, &calls, &decls, max_diffs, probe.as_deref())
}

fn read_tables(path: &Path) -> Result<FunctionTables, String> {
    let text = fs::read_to_string(path).map_err(|e| format!("读 {} 失败: {e}", path.display()))?;
    FunctionTables::from_tsv(&text)
}

/// 一条差异：`hard` = 判红；`kind` = 分类（读数用）。
struct Diff {
    hard: bool,
    kind: &'static str,
    what: String,
}

struct Tally {
    max: usize,
    printed: usize,
    hard: usize,
    soft: usize,
    by_kind: BTreeMap<&'static str, usize>,
}

impl Tally {
    fn note(&mut self, fname: &str, d: Diff) {
        if d.hard {
            self.hard += 1;
        } else {
            self.soft += 1;
        }
        *self.by_kind.entry(d.kind).or_insert(0) += 1;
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

fn report(
    units: &[Unit],
    prog: &Program,
    ops: &OpcodeTable,
    calls: &Calls,
    decls: &family::DeclTypes,
    max_diffs: usize,
    probe: Option<&str>,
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
        index.entry(prog.functions[i].name.as_str()).or_default().push(pos);
    }
    let span_of = |pos: usize| -> (usize, usize) { span_of(prog, &order, pos) };
    let (mut covered, mut covered_stmts) = (0usize, 0usize);
    let (mut checked, mut checked_stmts) = (0usize, 0usize);
    let mut missing = 0usize;
    if let (Some(name), Some(pool)) = (probe, pool) {
        let up = name.to_uppercase();
        for u in units.iter().filter(|u| u.name == up) {
            println!("== 源侧 {}：{} 条语句（unsupported {}）", u.name, u.stmts.len(), u.unsupported);
            for s in &u.stmts {
                println!(
                    "   src line {} raw {:?} → {}",
                    s.line,
                    s.raw,
                    s.body.as_ref().map(|b| b.code_name().to_string()).unwrap_or("未支持".into())
                );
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
                        .unwrap_or_else(|| format!("<坏下标 {}>", inst.a));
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
    let mut degraded_names: Vec<String> = Vec::new();
    let mut arg_stage_names: Vec<String> = Vec::new();
    let mut entry_gap_names: Vec<String> = Vec::new();
    // 段 3 局部池：只收**可覆盖**函数的语句（池序因此与基线全局编译序不同）。
    let mut cb = CodeBuilder::new();
    for u in units {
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
                missing += 1;
                t.note(&u.name, Diff { hard: true, kind: "缺函数", what: "源侧有、基线函数表没有".into() });
                continue;
            }
        };
        let pos = defs.get(occ).copied().or_else(|| defs.last().copied()).or_else(|| {
            // 事件成员体在基线里叫 `<KEY>#<defIndex>`（`program.meta` 的 `labelset` 行）：
            // 用「同前缀 + marker 条数 + 首条 marker 行号」唯一命中，命中即照常逐条比。
            member_by_shape(prog, &index, &order, u, call_op, ret_op)
        });
        let Some(pos) = pos else {
            // 基线该名只有合成事件入口（成员体以 `<KEY>#<defIndex>` 命名 ⇒ 需命名映射才可对齐）。
            entry_gap += 1;
            entry_gap_names.push(u.name.clone());
            continue;
        };
        let (start, end) = span_of(pos);
        // 基线「编译期降级」空体：函数体被 `CorpusCompile` 的 `catch (CompileException)` 重编成
        // `emptyList()`（`CorpusCompile.kt:564-574`），产物只剩合成收尾 ⇒ 无可比对象。
        // 本批不判红，只计读数（失败面清零属 P2-4d-9）。
        if u.supported() > 0 && is_empty_stub(prog, start, end, u.is_method, ret_op, retf_op) {
            degraded += 1;
            degraded_names.push(u.name.clone());
            continue;
        }
        covered += 1;
        covered_stmts += u.supported();
        // 本函数首条语句在局部池里的下标（池序是全局的，每个函数有各自的起点）。
        let local_base = cb.stmt_count() as i32;
        let predicted = match family::emit_unit(u, ops, calls, decls, &mut cb) {
            Ok((c, labels)) => {
                // `$标签` 表对账（d-8b-1）：构造侧局部 pc + start 换算成绝对 pc 后，
                // 与基线 `functions[pos].labels` **逐条**比（名 + 绝对 pc；插入序 = 语句序，
                // CMP-26）。基线无标签且构造也无 ⇒ 全零成本路径。
                let base_labels: &[(String, i32)] = prog
                    .functions
                    .get(pos)
                    .map(|f| f.labels.as_slice())
                    .unwrap_or(&[]);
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
    let sup_stmts: usize = units.iter().map(|u| u.supported()).sum();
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
        "族级读数：函数 {} 个（可覆盖 {covered} / 覆盖语句 {covered_stmts}）；语句面 {sup_stmts}/{total_stmts}（{:.1}%）；与基线对上 {checked} 个（{checked_stmts} 条语句）；缺失 {missing}；未纳判据：带参表达式位调用 {arg_stage} / FORM 子词未量 {form_skips} / 基线降级空体 {degraded} / 事件入口无成员体 {entry_gap}",
        units.len(),
        (sup_stmts as f64) * 100.0 / (total_stmts.max(1) as f64)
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

/// 事件成员体按 `<KEY>#<defIndex>` 命名（`program.meta:5097-5099` 的 `labelset` 行）：
/// 以「同前缀 + marker 条数 + 首条 marker 行号」唯一命中；不唯一即放弃对齐（不猜）。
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
fn compare_built_arg(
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
        // `SP_COLOR` / `SP_VAR_SET`：四个裸 u32 槽。槽「有无」是形状（硬），槽内表达式归符号层（软）。
        (ArgBody::U32x4(b), ArgBody::U32x4(a)) => {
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
        (b, a) => Some(Diff {
            hard: true,
            kind: "元数据",
            what: format!("参数形态 基线 {a:?} vs 构造 {b:?}"),
        }),
    }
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

/// 段 3 节点 → `Expr`（位置字段不参与：构造侧的行/列是本批已知缺口）。
fn node_to_expr(nodes: &[ExprNode], idx: u32) -> Option<Expr> {
    if idx == NONE_U32 || idx as usize >= nodes.len() {
        return None;
    }
    let n = &nodes[idx as usize];
    Some(match n {
        ExprNode::IntLiteral { value, .. } => Expr::IntLiteral(*value),
        ExprNode::StrLiteral { value, .. } => Expr::StrLiteral(value.clone()),
        ExprNode::FloatLiteral { bits, .. } => Expr::FloatLiteral(f64::from_bits(*bits as u64)),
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
            Expr::FuncCall { name: name.clone(), args: list, ty: wire_operand(*operand_type)? }
        }
        ExprNode::Unary { op, operand, .. } => Expr::Unary {
            op: op_from_enum_name(op)?,
            operand: Box::new(node_to_expr(nodes, *operand)?),
        },
        ExprNode::UnaryAfter { op, operand, .. } => Expr::UnaryAfter {
            op: op_from_enum_name(op)?,
            operand: Box::new(node_to_expr(nodes, *operand)?),
        },
        ExprNode::Binary { op, left, right, operand_type, .. } => Expr::Binary {
            op: op_from_enum_name(op)?,
            left: Box::new(node_to_expr(nodes, *left)?),
            right: Box::new(node_to_expr(nodes, *right)?),
            ty: wire_operand(*operand_type)?,
        },
        ExprNode::Ternary { cond, if_true, if_false, operand_type, .. } => Expr::Ternary {
            cond: Box::new(node_to_expr(nodes, *cond)?),
            if_true: Box::new(node_to_expr(nodes, *if_true)?),
            if_false: Box::new(node_to_expr(nodes, *if_false)?),
            ty: wire_operand(*operand_type)?,
        },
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
            Expr::Form { parts: list }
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
