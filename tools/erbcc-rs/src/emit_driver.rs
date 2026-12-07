//! 编译器后端**跨 unit 装配相位**：收集 unit → 按 `defIndex` 排序 → 复用同一 `CodeBuilder`
//! → `Program::encode()` 落盘（`CorpusCompile.kt:572` / `:1039` / `:1410-1429`、
//! `ErbcArtifacts.kt:188-214`、`ErbcWriter.kt:143-170`）。
//!
//! 边界：本模块不解释 ERB 语义，也不碰 `family::emit_unit`（单函数指令语义归那里，
//! AGENTS §11）。输入是一批**已编译的 unit 模型**（当前由 kernel 的编译期模型回载），
//! 唯一职责是把它们按权威顺序装进**同一个** builder 并落容器；`meta_gen` 从同一批模型
//! 派生侧车。任何顺序/键冲突在这里当场报错，不用白名单或桩掩盖。

use std::borrow::Cow;
use std::collections::HashSet;

use crate::ir::{self, CallSite, CodeBuilder, FuncInfo, Inst, Program};
use crate::meta_gen::{self, BootMetaModel};
use crate::types::sha256_hex;

/// 一个可装配的函数级 unit：签名键 + `defIndex` + 函数表项 + 指令区间 + 调用点。
///
/// PERF-04 借用化：`sig_key` 用 `Cow<'a, str>` —— `decode` 路径持 `Cow::Borrowed`
/// （指向容器字节的段 4 数据区，12 万 unit × 数串**零堆分配**），构建器路径持
/// `Cow::Owned`。生命周期 `'a` 绑定输入字节（`emit_native` 的 `erbc_bytes`），
/// 活到 `emit_batch` 结束 —— 绑在 [`CompileBatch<'a>`] 上，不塞 `'static`。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct EmitUnit<'a> {
    /// Kotlin `Unit.sigKey`（`CorpusCompile.kt:1000-1033`）：事件成员是 `key#defIndex`，
    /// 同名非事件重名定义也是 `key#defIndex`。
    pub sig_key: Cow<'a, str>,
    /// `LabelDef.defIndex`（装载序；`CorpusCompile.kt:572/:1039`）。
    pub def_index: i64,
    pub func: FuncInfo<'a>,
    /// 本 unit 的指令区间（pc 按 `func.entry_pc` 起的连续段）。
    pub code: Vec<(Inst, i32)>,
    /// 落在本 unit pc 区间内的调用点。
    pub call_args: Vec<CallSite<'a>>,
}

/// 一批 unit + 共享池（串池/常量/表达式/语句池全量只装一次）。
///
/// `'a` = 源模型名字的借用期：`decode` 路径下 `units[*].sig_key` 借自 `source` 的
/// 输入容器字节，`emit_batch` 全程只用引用，不延长也不持有 owned 副本。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CompileBatch<'a> {
    pub source: Program<'a>,
    pub units: Vec<EmitUnit<'a>>,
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
pub fn check_keys(units: &[EmitUnit<'_>]) -> Result<usize, String> {
    let mut seen: HashSet<&str> = HashSet::new();
    let mut event_members = 0usize;
    for u in units {
        if let Some((_, suffix)) = u.sig_key.rsplit_once('#') {
            if suffix.parse::<i64>() == Ok(u.def_index) {
                event_members += 1;
            }
        }
        if !seen.insert(u.sig_key.as_ref()) {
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
/// 源字节由本函数对源模型现编（小模型路径，测试夹具用）；
/// 402 MB 级的 native 路径请走 [`emit_batch_with_source_bytes`]，直接复用调用方
/// 手上的源容器字节，免去一趟全量编码。
pub fn emit_batch(batch: CompileBatch<'_>) -> Result<(Program<'static>, Vec<u8>, EmitReport), String> {
    emit_batch_with_source_bytes(batch, None)
}

/// [`emit_batch`] 的源字节注入版（PERF-03 起、PERF-15 收敛为**直接比字节**）。
///
/// `emit_native` 的源模型是从 kernel 桥读回的容器 `decode` 出来的——它的编码就是
/// 读进来的那份字节，所以自检不需要再编一遍源模型，更不需要给两边各算一次 sha256：
/// 把源容器字节传进来，装配产物与它 `==` 即可（402 MB memcmp ≈ 40 ms）。
///
/// **强度**：`same_as_source` 由「sha256 摘要相等」升级为「逐字节相等」——摘要相等只是
/// 字节相等的必要非充分条件（碰撞概率 2^-256 虽可忽略，但这里能白拿严格更强的判定）。
/// `source_bytes = None` 时退回对源模型 `encode()` 现编再比，判定口径完全相同。
///
/// release 也保留这道自检（不做 `#[cfg(debug_assertions)]`）。
pub fn emit_batch_with_source_bytes(
    mut batch: CompileBatch<'_>,
    source_bytes: Option<&[u8]>,
) -> Result<(Program<'static>, Vec<u8>, EmitReport), String> {
    // PERF-15：按值收下 —— `units` 直接移动（旧版 `clone()` 12 万 unit 花 0.16 s），
    // `source` 的段 2/3 池在末尾整池搬进产物（见 `pools-move`）。
    let mut units = batch.units;
    let src = &mut batch.source;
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
    // `source_bytes = None`（小模型/测试路径）：自检要拿源模型现编一份，必须在末尾
    // 搬走段 2/3 池**之前**完成，否则编出来的是缺段的容器。
    let baseline: Option<Vec<u8>> = if source_bytes.is_some() { None } else { Some(src.encode()?) };
    tm.lap("units-take");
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
    tm.lap("pools");
    for u in &units {
        for (inst, line) in &u.code {
            b.emit(inst.op, inst.a, inst.b, inst.c, *line);
        }
    }
    tm.lap("emit-code");
    for (i, u) in units.iter().enumerate() {
        // 构建器内部保持 owned（'static）：借用态的形参名在此落成 String。
        // 分配只发生在这一步（decode/units_from_model 阶段已全程零拷贝）。
        let param_names: Vec<String> = u
            .func
            .param_names
            .iter()
            .map(|n| n.as_ref().to_string())
            .collect();
        let declared = b.declare_function(
            &u.sig_key,
            u.func.entry_pc,
            u.func.arity,
            u.func.slot_count,
            param_names,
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
        b.declare_call_args(site.pc, site.to_owned_deep().args);
    }

    let mut out = b.build(batch.entry_function)?;
    tm.lap("build");
    // 段 2/3 池按编译顺序整块沿用：unit 级池切片不在容器模型里，池本身在跨 unit
    // 装配中始终只有这一份。
    //
    // PERF-15：**整池搬走**而不是「重推一遍」。旧版把段 2 逐节点 `intern_expr` 重建
    // （1,028,717 个 `ExprNode` 深拷贝 + 哈希，实测 1.59 s）、段 3 `clone()`（2.05M 语句
    // + 2.13M 池串，实测 0.83 s）；而装配腿本来就要求「池原样带过去」，重推只会引入
    // 「推出来的下标会不会漂」这个本不存在的问题。搬走之后下标按构造相同，不需要
    // 逐节点比对；`encode` 侧的 `pool.validate()` 仍在，越界/悬空引用照样当场报错。
    out.exprs = src.exprs.take();
    out.stmts = src.stmts.take();
    out.global_slots = src.global_slots;
    tm.lap("pools-move");
    // PERF-15：编码不再顺带喂 sha256（402 MB ≈2.3 s）；自检直接用字节相等，
    // 比摘要相等严格更强，代价只有一趟 memcmp。
    let bytes = out.encode()?;
    tm.lap("encode-output");
    let same_as_source = match (source_bytes, &baseline) {
        (Some(sb), _) => bytes == sb,
        (None, Some(base)) => &bytes == base,
        (None, None) => unreachable!("baseline 与 source_bytes 互斥"),
    };
    tm.lap("same-as-source");
    let report = EmitReport {
        unit_count: units.len(),
        def_index_min,
        def_index_max,
        event_members,
        code_count: cursor,
        same_as_source,
    };
    tm.report();
    Ok((out, bytes, report))
}

/// 从「编译期模型」切出 unit 列表：`defIndex` 取 `program.meta` 的函数表（按 `index` 配对，
/// 与 `CorpusCompile.kt:1393-1403` 的 `metas.add` 同序）；没有 meta 的合成模型用函数下标兜底。
///
/// PERF-04：`sig_key` 直接复制 `FuncInfo.name` 的 `Cow` —— `decode` 路径下是
/// `Cow::Borrowed`（零分配借用容器字节），生命周期随 `Program<'a>` 传出去。
pub fn units_from_model<'a>(
    program: &Program<'a>,
    meta: Option<&BootMetaModel<'_>>,
) -> Result<Vec<EmitUnit<'a>>, String> {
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
    let mut site_cursor = 0usize;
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
        // 调用点表 pc 严格升序（decode 校验闸保证），unit 区间随 entry_pc 推进且连续覆盖
        // （emit_batch 的首尾相接闸兜底）—— 双指针一次线性分桶，不再每 unit 全表扫
        // （旧实现 O(units × sites) ≈ 12 万 × 15.6 万，是 units-from-model 相位的真凶）。
        // 孤儿站点（pc 落在入口 pc 之前的区间缝隙）不收，与旧 filter 同口径，covered 闸报红。
        let mut call_args = Vec::new();
        while site_cursor < program.call_args.len() {
            let pc = program.call_args[site_cursor].pc as i64;
            if pc < begin as i64 {
                site_cursor += 1;
                continue;
            }
            if pc >= end as i64 {
                break;
            }
            call_args.push(program.call_args[site_cursor].clone());
            site_cursor += 1;
        }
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
///
/// `'a` 绑定 `emit_native` 的 `erbc_bytes` 输入借用——产出的 `Program` 里所有名字类
/// 字段都借自那份字节，调用方在字节存续期内消费即可（`cmd_compile` 的落盘路径满足）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NativeArtifacts<'a> {
    pub program: Program<'a>,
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
///
/// PERF-04/05 借用化：`'a` = `erbc_bytes` 的借用期。decode 的借用名字 → `sig_key` →
/// `CompileBatch` → `emit_batch` 全程零堆分配复制引用；输入字节活到本函数返回，调用方
/// （`cmd_compile::native_assembly`）在本地持有 `erbc: Vec<u8>`，借用成立。
pub fn emit_native<'a>(erbc_bytes: &'a [u8], meta_bytes: &[u8]) -> Result<NativeArtifacts<'a>, String> {
    let mut tm = crate::timing::Timing::from_env("emit-native");
    // PERF-03/15：源模型的编码就是读进来的这份容器字节——自检直接把它交给
    // `emit_batch_with_source_bytes` 做逐字节比对，既不重编源模型（旧 13.1 s），
    // 也不给两边各算一次 sha256（旧 2×2.3 s）。
    let source = ir::decode(erbc_bytes)?;
    tm.lap("decode");
    let model = meta_gen::parse_bytes(meta_bytes)?;
    tm.lap("meta-parse");
    let units = units_from_model(&source, Some(&model))?;
    tm.lap("units-from-model");
    let entry_function = source.entry_function;
    let batch = CompileBatch { source, units, entry_function };
    let (program, erbc, report) = emit_batch_with_source_bytes(batch, Some(erbc_bytes))?;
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
