//! 编译器后端**跨 unit 装配相位**：收集 unit → 按 `defIndex` 排序 → 复用同一 `CodeBuilder`
//! → `Program::encode()` 落盘（`CorpusCompile.kt:572` / `:1039` / `:1410-1429`、
//! `ErbcArtifacts.kt:188-214`、`ErbcWriter.kt:143-170`）。
//!
//! 边界：本模块不解释 ERB 语义，也不碰 `family::emit_unit`（单函数指令语义归那里，
//! AGENTS §11）。输入是一批**已编译的 unit 模型**（当前由 kernel 的编译期模型回载），
//! 唯一职责是把它们按权威顺序装进**同一个** builder 并落容器；`meta_gen` 从同一批模型
//! 派生侧车。任何顺序/键冲突在这里当场报错，不用白名单或桩掩盖。

use std::collections::HashSet;

use crate::ir::{self, CallSite, CodeBuilder, FuncInfo, Inst, Program};
use crate::meta_gen::{self, BootMetaModel};
use crate::types::sha256_hex;

/// 一个可装配的函数级 unit：签名键 + `defIndex` + 函数表项 + 指令区间 + 调用点。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct EmitUnit {
    /// Kotlin `Unit.sigKey`（`CorpusCompile.kt:1000-1033`）：事件成员是 `key#defIndex`，
    /// 同名非事件重名定义也是 `key#defIndex`。
    pub sig_key: String,
    /// `LabelDef.defIndex`（装载序；`CorpusCompile.kt:572/:1039`）。
    pub def_index: i64,
    pub func: FuncInfo,
    /// 本 unit 的指令区间（pc 按 `func.entry_pc` 起的连续段）。
    pub code: Vec<(Inst, i32)>,
    /// 落在本 unit pc 区间内的调用点。
    pub call_args: Vec<CallSite>,
}

/// 一批 unit + 共享池（串池/常量/表达式/语句池全量只装一次）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CompileBatch {
    pub source: Program,
    pub units: Vec<EmitUnit>,
    pub entry_function: u32,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct EmitReport {
    pub unit_count: usize,
    pub def_index_min: i64,
    pub def_index_max: i64,
    /// 事件成员键（`key#defIndex`）。
    pub event_members: usize,
    /// 指令总条数（装配后 == 源模型条数）。
    pub code_count: usize,
    /// 装配出的容器是否与源容器一致：两边 sha256 摘要相等（PERF-03 起从「全量字节逐位
    /// 相等」改为「摘要相等」）。sha256 碰撞在 402 MB 语料上可忽略；本相位自检之外，
    /// `emit_native` 仍保留 `erbc == erbc_bytes` 的全量逐字节比对，等值性不受影响。
    pub same_as_source: bool,
}

/// 权威排序：`units.sortBy { it.def.defIndex }`（`CorpusCompile.kt:1039`），稳定排序。
pub fn sort_units(units: &mut [EmitUnit]) {
    units.sort_by_key(|u| u.def_index);
}

/// unit 键冲突/事件成员检查（`CorpusCompile.kt:1000-1033` 的 `sigKeyOf`）。
///
/// 普通同名键出现两次是装配期错误；事件成员允许 `key#defIndex` 形态，但后缀必须等于
/// 该 unit 自己的 `defIndex`（不许拿别的定义的序号冒充）。
pub fn check_keys(units: &[EmitUnit]) -> Result<usize, String> {
    let mut seen: HashSet<&str> = HashSet::new();
    let mut event_members = 0usize;
    for u in units {
        if let Some((_, suffix)) = u.sig_key.rsplit_once('#') {
            if suffix.parse::<i64>() == Ok(u.def_index) {
                event_members += 1;
            }
        }
        if !seen.insert(&u.sig_key) {
            return Err(format!(
                "unit 签名键重复: {}（defIndex {} 与已收 unit 撞键；事件成员键须写成 key#defIndex）",
                u.sig_key, u.def_index
            ));
        }
    }
    Ok(event_members)
}

/// 全量装配：一个 `CodeBuilder`，按 `defIndex` 序写指令 / 函数表 / 标签 / 调用点。
///
/// 源摘要由本函数对源模型 `encode_digested` 现算（小模型路径，测试夹具用）；
/// 402 MB 级的 native 路径请走 [`emit_batch_with_source_digest`]，直接复用调用方
/// 手上的源容器摘要，免去一趟全量编码。
pub fn emit_batch(batch: &CompileBatch) -> Result<(Program, Vec<u8>, EmitReport), String> {
    emit_batch_with_source_digest(batch, None)
}

/// [`emit_batch`] 的摘要注入版（PERF-03）：`source_digest` 是**源容器**的 sha256。
///
/// `emit_native` 的源模型是从 kernel 桥读回的容器 `decode` 出来的——它的编码就是
/// 读进来的那份字节，摘要直接对原始容器算（402 MB 实测 ≈2 s，见 `sha-source` lap），
/// 从而省掉原来 `src.encode()` 这趟 13.1 s 的对比编码。`source_digest = None` 时退回
/// 对源模型 `encode_digested` 取摘要，自检强度不变。
///
/// `same_as_source` 语义不变：装配结果与源容器 sha256 相等才算 true（release 也保留，
/// 不做 `#[cfg(debug_assertions)]`）。
pub fn emit_batch_with_source_digest(
    batch: &CompileBatch,
    source_digest: Option<&[u8; 32]>,
) -> Result<(Program, Vec<u8>, EmitReport), String> {
    let src = &batch.source;
    if src.version != 2 {
        return Err(format!("容器版本 {} ≠ 2（单段 CodeBuilder 只装配 v2）", src.version));
    }
    let lines = src.lines.as_ref().ok_or_else(|| "源模型不带行表（CodeBuilder 按 pc 发射行号）".to_string())?;
    if lines.len() != src.code.len() {
        return Err(format!("行表 {} 条 ≠ 指令 {} 条", lines.len(), src.code.len()));
    }
    // 阶段计时（`ERBCC_TIMING=1`）：装配相位是 P2 的主战场（两次 402 MB 编码 + 全量 unit 克隆），
    // 不量就只能猜。口径见 `crate::timing`；关闭态零成本。
    let mut tm = crate::timing::Timing::from_env("emit-batch");
    let source_digest: [u8; 32] = match source_digest {
        Some(d) => *d,
        None => {
            let (_, digest) = src.encode_digested()?;
            tm.lap("encode-source");
            digest
        }
    };
    let mut units = batch.units.clone();
    tm.lap("units-clone");
    sort_units(&mut units);
    let event_members = check_keys(&units)?;
    tm.lap("sort+check");
    let def_index_min = units.first().map(|u| u.def_index).unwrap_or(0);
    let def_index_max = units.last().map(|u| u.def_index).unwrap_or(0);

    // 跨 unit 不变量：函数区间按 defIndex 排序后必须首尾相接覆盖整段指令；
    // 不连续说明缺 unit / 区间切错，宁可报错也不产出「少一段」的容器。
    let mut cursor = 0usize;
    for u in &units {
        if u.func.entry_pc != cursor as i32 {
            return Err(format!(
                "unit {} 的 entry_pc {} ≠ 上一 unit 结束处 {cursor}（排序后区间不连续）；\
                 事件成员键请用 key#defIndex，不能用重复键顶替",
                u.sig_key, u.func.entry_pc
            ));
        }
        // code 区间按 entry_pc 连续排放，元素自身不另存 pc（pc = 区间起点 + 序号）。
        cursor += u.code.len();
    }
    if cursor != src.code.len() {
        return Err(format!("unit 覆盖指令 {cursor} 条 ≠ 源模型 {} 条", src.code.len()));
    }

    // PERF-06 两遍法：源模型已给出 code / 函数表 / 调用点的精确条数，预分配一次到位。
    let mut b = CodeBuilder::with_capacity(src.code.len(), units.len(), src.call_args.len());
    // 共享池装一次：串/常量按首次出现序，表达式节点与根按容器下标序（`ir::replay` 同口径）。
    for (i, s) in src.strings.iter().enumerate() {
        if b.string(s) as usize != i {
            return Err(format!("串池第 {i} 项 `{s}` 装配后下标改变（源池有重复项）"));
        }
    }
    for (i, c) in src.constants.iter().enumerate() {
        if b.constant(*c) as usize != i {
            return Err(format!("常量池第 {i} 项 {c} 装配后下标改变（源池有重复项）"));
        }
    }
    if let Some(pool) = &src.exprs {
        for s in &pool.strings {
            b.seed_expr_string(s);
        }
        for (i, node) in pool.nodes.iter().enumerate() {
            if b.intern_expr(node.clone()) as usize != i {
                return Err(format!("表达式节点 {i} 装配后下标改变（arena 去重口径漂移）"));
            }
        }
        for (i, root) in pool.roots.iter().enumerate() {
            if b.expr_root(*root) as usize != i {
                return Err(format!("表达式根 {i} 装配后下标改变（根表去重口径漂移）"));
            }
        }
    }

    for u in &units {
        for (inst, line) in &u.code {
            b.emit(inst.op, inst.a, inst.b, inst.c, *line);
        }
    }
    for (i, u) in units.iter().enumerate() {
        let declared = b.declare_function(
            &u.sig_key,
            u.func.entry_pc,
            u.func.arity,
            u.func.slot_count,
            u.func.param_names.clone(),
        )?;
        if declared as usize != i {
            return Err(format!("函数 {} 声明下标 {declared} ≠ 装配序 {i}", u.sig_key));
        }
        for (name, pc) in &u.func.labels {
            b.declare_label(declared, name, *pc)?;
        }
    }
    tm.lap("declare-units");
    for site in &src.call_args {
        b.declare_call_args(site.pc, site.args.clone());
    }

    let mut out = b.build(batch.entry_function)?;
    tm.lap("build");
    // 段 3 池按编译顺序整块沿用：unit 级池切片不在容器模型里（见 TODO(verify)），
    // 但池本身在跨 unit 装配中始终只有这一份，不做第二套去重。
    out.stmts = src.stmts.clone();
    out.global_slots = src.global_slots;
    tm.lap("stmts-clone");
    // encode 的同时流式喂 sha256（PERF-03），摘要即自检凭据，不再二次编码源模型。
    let (bytes, out_digest) = out.encode_digested()?;
    tm.lap("encode-output");
    let report = EmitReport {
        unit_count: units.len(),
        def_index_min,
        def_index_max,
        event_members,
        code_count: cursor,
        same_as_source: out_digest == source_digest,
    };
    tm.report();
    Ok((out, bytes, report))
}

/// 从「编译期模型」切出 unit 列表：`defIndex` 取 `program.meta` 的函数表（按 `index` 配对，
/// 与 `CorpusCompile.kt:1393-1403` 的 `metas.add` 同序）；没有 meta 的合成模型用函数下标兜底。
pub fn units_from_model(program: &Program, meta: Option<&BootMetaModel>) -> Result<Vec<EmitUnit>, String> {
    let mut def_indexes: Vec<i64> = (0..program.functions.len() as i64).collect();
    if let Some(m) = meta {
        if m.functions.len() != program.functions.len() {
            return Err(format!(
                "meta 函数表 {} 条 ≠ 容器函数表 {} 条（不是同一批编译期模型）",
                m.functions.len(), program.functions.len()
            ));
        }
        let mut rows: Vec<&crate::meta_gen::FuncRow> = m.functions.iter().collect();
        rows.sort_by_key(|f| f.index);
        for (i, row) in rows.iter().enumerate() {
            if row.index != i as i64 {
                return Err(format!("meta 函数 index 第 {i} 行是 {}（应等于行号）", row.index));
            }
            def_indexes[i] = row.def_index;
        }
    }
    let mut units = Vec::with_capacity(program.functions.len());
    for (i, f) in program.functions.iter().enumerate() {
        let begin = f.entry_pc;
        let end = program
            .functions
            .get(i + 1)
            .map(|next| next.entry_pc)
            .unwrap_or(program.code.len() as i32);
        if begin < 0 || end < begin || end as usize > program.code.len() {
            return Err(format!("函数 {} 区间 [{begin}, {end}) 越出指令段 {}", f.name, program.code.len()));
        }
        let lines = program.lines.as_ref().ok_or_else(|| "源模型不带行表".to_string())?;
        let code = (begin..end)
            .map(|pc| (program.code[pc as usize], lines[pc as usize]))
            .collect();
        let call_args = program
            .call_args
            .iter()
            .filter(|s| s.pc >= begin as u32 && s.pc < end as u32)
            .cloned()
            .collect();
        units.push(EmitUnit {
            sig_key: f.name.clone(),
            def_index: def_indexes[i],
            func: f.clone(),
            code,
            call_args,
        });
    }
    // 调用点必须落在唯一 unit 中（重复/漏落都说明区间切错）。
    let covered: usize = units.iter().map(|u| u.call_args.len()).sum();
    if covered != program.call_args.len() {
        return Err(format!(
            "调用点覆盖 {covered} ≠ 容器调用点 {} 条",
            program.call_args.len()
        ));
    }
    Ok(units)
}

/// native 装配腿的一轮产物（不落盘，落盘与对账由 `cmd_compile` 负责）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NativeArtifacts {
    pub program: Program,
    pub erbc: Vec<u8>,
    pub meta: Vec<u8>,
    pub stmt_idx: Vec<u8>,
    pub report: EmitReport,
    pub erbc_same_as_bridge: bool,
    pub meta_same_as_bridge: bool,
}

/// 从同一批模型产出四件套中被 Rust 接管的三件（erbc / meta / stmt.idx）。
///
/// `ERBCC_TIMING=1` 时打两条 `[erbcc-timing]`：本条（解码 / 建 unit / 生成 meta / 侧车）
/// 与 [`emit_batch`] 内部那条（两次 402 MB 编码）。两条拆开才能判断 P2 该先动哪一块。
pub fn emit_native(erbc_bytes: &[u8], meta_bytes: &[u8]) -> Result<NativeArtifacts, String> {
    let mut tm = crate::timing::Timing::from_env("emit-native");
    // PERF-03：源模型的编码就是读进来的这份容器字节——摘要对原始容器一次算成
    // （sha256 对 402 MB 实测 ≈2 s，单列 `sha-source` lap），`emit_batch_with_source_digest`
    // 据此省掉 13.1 s 的对比编码。
    let source_digest: [u8; 32] = {
        use sha2::{Digest, Sha256};
        Sha256::digest(erbc_bytes).into()
    };
    tm.lap("sha-source");
    let source = ir::decode(erbc_bytes)?;
    tm.lap("decode");
    let model = meta_gen::parse_bytes(meta_bytes)?;
    tm.lap("meta-parse");
    let units = units_from_model(&source, Some(&model))?;
    tm.lap("units-from-model");
    let entry_function = source.entry_function;
    let batch = CompileBatch { source, units, entry_function };
    let (program, erbc, report) = emit_batch_with_source_digest(&batch, Some(&source_digest))?;
    tm.lap("emit-batch");
    let meta = meta_gen::generate(&model, Some(&sha256_hex(&erbc)))?;
    tm.lap("meta-generate");
    let stmt_idx = crate::sidecars::stmt_idx_from_program(&program)?;
    tm.lap("stmt-idx");
    tm.report();
    Ok(NativeArtifacts {
        program,
        erbc_same_as_bridge: erbc == erbc_bytes,
        meta_same_as_bridge: meta == meta_bytes,
        erbc,
        meta,
        stmt_idx,
        report,
    })
}

// 入口函数下标只取容器模型（`Program.entry_function`，`ErbcWriter` 写侧字段）；
// `program.meta` 没有这一列，不从侧车猜。
