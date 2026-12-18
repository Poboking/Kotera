//! FORM 子词（`{expr[,width[,LEFT|RIGHT]]}` 与残余 `%expr…%`）的**符号定向**。
//!
//! 根因（为什么需要本模块）：FORM 转换闸的类型判据在**解析期**就要求知道操作数类型 ——
//! `{}` 要求数值型（Kotlin `FormStringTerm.kt:230-238`，spec `StrForm.cs:310-315`）、
//! `%…%` 要求 STR（`FormStringTerm.kt:240-243`，spec `StrForm.cs:330-335`）。而
//! `Expr::VarRef` 的 `ty`/维数在解析期由宽松档符号器定死：`expr.rs` 的
//! `resolve_variable` 对表里查不到的名字一律折「1 维 INT」。宽松档的表只有内建变量
//! （`tests/data/funcodes.tsv` 的 var 段），**语料 ERH 的全局 `#DIM/#DIMS/#DIMF` 与
//! 用户 `#FUNCTION[S/F]` 的返回类型都不在表内** ⇒ `%ENEMY_NAME%` 被判「% % 内的表达式
//! 不是字符串型」，整条 PRINTFORM* 落「未接族」。实测开工缺口里 `PRINTFORM*` 的失败
//! 主体（32,872 条「不是字符串型」+ 4,846 条「下标过多」）全是这一根因，不是 `{}` 语法。
//!
//! 口径 = Kotlin `CorpusScan.scan`（`tools/erbcc/.../compile/CorpusScan.kt:88-300`）：
//! - **全局变量**：ERH 顶层的 `#DIM`(INT) / `#DIMS`(STR) / `#DIMF`(FLOAT)，名字后可带
//!   `CONST`/`CHARADATA`/`SAVEDATA`/`REF`/`DYNAMIC` 修饰词；维数 = 名字之后顶层逗号的
//!   非空段数再 `coerceIn(1, 3)`（`CorpusScan.kt:237-242`；裸声明 `#DIMS X` 记 1 维，
//!   引用点自动补下标 0，与基线 `VMYNAME/S0/0/-/L0` 同形）。同名先到者胜
//!   （`ErhLoader` 对重复声明只告警）。
//! - **函数返回类型**：任一文件里 `@标签` 块内紧跟的 `#FUNCTION`(INT) / `#FUNCTIONS`(STR) /
//!   `#FUNCTIONF`(FLOAT)；同一标签行先到者胜（`LogicalLineParser.cs:161-183`、
//!   `CorpusScan.kt:157-186`）。`#FUNCTIONF` 同时置 `can_return_float`。
//!
//! 边界（不越界）：本模块只**补表**（`LooseTables::with_global_symbols` 用 `or_insert`，
//! 内建表与函数私有 `#DIM` 恒优先），只在 FORM 子词解析入口（`args::form_str`）挂载；
//! 其它语句通道的符号口径不动（那是 expr-soft / P2-4e 的面）。
//!
//! 证据锚：`FormStringTerm.kt:230-243`（类型闸）、`StrForm.cs:310-315/330-335`（spec 原版）、
//! `CorpusScan.kt:157-186/237-242`（预扫口径）、`LogicalLineParser.cs:161-183`（函数类型声明）。
//!
//! TODO(verify)：预处理器 `[IF …]` 区间内的 `#FUNCTION` 声明本模块照收（Kotlin 预扫按区间
//! 展开只收生效分支），语料实测未出现 `[IF]` 包 `#FUNCTION` 的写法（4,517 文件里 `#FUNCTION*`
//! 只出现在 3 个文件、均无预处理包裹），故未实现区间展开。

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use crate::expr::{LooseTables, OperandType};
use crate::logical::read_all_lines;

/// 全局变量声明：名字（大写）/ 类型 / 维数（`VarInfo.dimension` 口径：1..3）/ 是否
/// `CHARADATA` / 是否 `CONST`。
///
/// `CHARADATA` 位必须带出去：角色变量的**引用下标数 = 声明维数 + 1**（首个下标是角色位，
/// spec `VariableParser.cs:65-190`；Kotlin `expr/Parser.kt:609-647` 的
/// `info.isCharacterData` 分支），`VarDef.kt:171` 同样写 `argCount = dims.size + if
/// (isCharacterData) 1 else 0`。丢了这一位，`%CHILDNAME:ARG:LOCAL%`（声明
/// `#DIMS CHARADATA SAVEDATA CHILDNAME, 101` = 1 维 + 角色位 = 2 下标）会被判
/// 「变量 CHILDNAME 的下标过多」，实测占开工 PRINTFORM* 缺口 4,846 条。
pub type VarSym = (String, OperandType, i32, bool, bool);
/// 用户函数声明：名字（大写）/ 返回类型 / 是否可返回浮点（`#FUNCTIONF`）。
pub type FuncSym = (String, OperandType, bool);

/// 语料级符号表（FORM 子词定向用）。同名先到者胜，故扫描期用 `entry`/去重集合。
#[derive(Debug, Clone, Default)]
pub struct FormSymbols {
    /// 名字（大写）→ (类型, 维数 1..3, 是否 `CHARADATA`, 是否 `CONST`)。
    pub vars: std::collections::HashMap<String, (OperandType, i32, bool, bool)>,
    /// 用户 `#FUNCTION[S/F]` 返回类型。**本 lane 不消费**（`%FUNC(…)%` 归 form-call 路），
    /// 保留扫描结果仅为后续 lane 复用，避免二次读盘。
    pub funcs: std::collections::HashMap<String, (OperandType, bool)>,
}

impl FormSymbols {
    pub fn is_empty(&self) -> bool {
        self.vars.is_empty() && self.funcs.is_empty()
    }
}

static SYMBOLS: OnceLock<FormSymbols> = OnceLock::new();

/// 注册语料根（由 `family::collect_with_user_methods` 在收集入口调一次；重复调只保留首次）。
///
/// 为什么不在这里懒加载：本模块只在 `args::form_str` 里被调，那里拿不到语料根；
/// 由收集入口显式注入是唯一的单点接线（一行调用），也避免表单解析路径各自读盘。
pub fn init(root: &Path) -> Result<(), String> {
    let symbols = scan(root).map_err(|errs| {
        errs.iter()
            .map(|(p, e)| format!("读 {} 失败: {e}", p.display()))
            .collect::<Vec<_>>()
            .join("; ")
    })?;
    let _ = SYMBOLS.set(symbols);
    Ok(())
}

/// 已注册的符号表（未注册 `init` 时为 `None`，调用方保持原行为）。
pub fn symbols() -> Option<&'static FormSymbols> {
    SYMBOLS.get()
}

/// FORM 子词解析用的增广表：内建表 + 函数私有声明（已在 `loose` 里）**优先**，缺名才补语料级符号。
///
/// `text` = 该条 FORM 的原始实参文本，用来把候选压到**本条真的引用到**的少数几个名字：
/// 全表 13,003 变量 + 5,123 函数整份灌进 `BTreeMap` 单次约 10.8 ms，若每条 PRINTFORM
/// 都灌，全量闸会被拖垮（实测 30 min 未收敛）；按文本取候选后单次 ≈ 克隆 + 个位数插入。
///
/// 未注册语料根、或本条没有引用任何语料级符号 ⇒ 返 `None`，调用方原样用 `loose`。
pub fn augment_for(loose: &LooseTables, text: &str) -> Option<LooseTables> {
    augment_with(symbols()?, loose, text)
}

/// [`augment_for`] 的显式符号表版本（单测直接注入，绕开进程级 `OnceLock`）。
pub fn augment_with(s: &FormSymbols, loose: &LooseTables, text: &str) -> Option<LooseTables> {
    if s.is_empty() {
        return None;
    }
    let mut vars: Vec<VarSym> = Vec::new();
    for name in identifiers(text) {
        if let Some((ty, dim, chara, konst)) = s.vars.get(&name) {
            vars.push((name, *ty, *dim, *chara, *konst));
        }
    }
    if vars.is_empty() {
        return None;
    }
    // 只补**变量**：`%FUNC(…)%` 的函数返回类型归 form-call 路（`s.funcs` 本 lane 不消费，
    // 见字段说明）。实测若把函数类型也灌进来，`%RANDLIPS_CN(,"kiss")%` 这类会从「未接族」
    // 转成可覆盖，但其 FORM 发射与基线差 20 处（op=2 Const(0) vs op=3 b=2900），属 form-call 面。
    Some(loose.with_global_symbols(&vars, &[]))
}

/// 从 FORM 原始文本里抽标识符候选（大写）：`[A-Za-z0-9_]` 与 U+0080 以上（汉字/假名名字），
/// 首个非数字字符起算。表达式里的变量名、函数名都只能字面出现，故无需真词法定界。
fn identifiers(text: &str) -> std::collections::HashSet<String> {
    let mut out = std::collections::HashSet::new();
    let mut cur = String::new();
    for c in text.chars() {
        let is_ident = c.is_ascii_alphanumeric() || c == '_' || (c as u32) >= 0x80;
        if is_ident {
            cur.push(c);
            continue;
        }
        flush_ident(&mut cur, &mut out);
    }
    flush_ident(&mut cur, &mut out);
    out
}

fn flush_ident(cur: &mut String, out: &mut std::collections::HashSet<String>) {
    if !cur.is_empty() {
        let first = cur.chars().next().unwrap();
        if !first.is_ascii_digit() {
            out.insert(crate::java_unicode_upper::uppercase_str(cur));
        }
        cur.clear();
    }
}

/// 扫描语料根下全部 `.erb`/`.erh`（大小写不敏感），产出全局变量表与函数返回类型表。
///
/// PERF-12/13 第 2 轮（2026-12-07）：**并行 + 零读盘**。
///
/// 本函数原是全量墙钟的隐形黑洞 —— 它在 `collect_impl` 第一行、`Timing` 建立**之前**跑，
/// 串行 `fs::read` + `read_all_lines` 整棵语料树，实测 14.5 s 且不出现在任何打点里
/// （100.6 s 墙钟只有 70.7 s 有归属）。现在：字节取自进程级 `corpus_cache`（启动时一次
/// 读入并算好 sha256），单文件扫描按 `map_preserving_order` 动态分发到 8 worker，
/// 跨文件裁决仍由主线程按 `files` 序回放。
///
/// 顺序安全性：`funcs` 是「先到者胜」（`contains_key` 才插）、`vars` 是 `or_insert`
/// 先到者胜，两处都只依赖**装载序**，故「每文件独立扫 + 按序首胜合并」与串行逐字等价。
/// 单文件内部的 `declared` 去重语义不变。
pub fn scan(root: &Path) -> Result<FormSymbols, Vec<(PathBuf, String)>> {
    let mut files: Vec<PathBuf> = Vec::new();
    // PERF-13 第三轮（2026-12-08）：目录遍历也免掉。语料缓存建表时已经走过整棵树，
    // 条目序 = 绝对路径码元序；本函数随后还要 `files.sort()`，故复用条目与自带 walk
    // 得到的是**同一个序列**（不依赖 read_dir 的返回顺序）。
    if crate::corpus_cache::root_matches(root) {
        let base = crate::types::absolutize(root);
        files.extend(crate::corpus_cache::entries().iter().map(|e| base.join(&e.rel)));
    } else {
        walk(root, &mut files);
    }
    files.sort();
    let errs = std::sync::Mutex::new(Vec::<(PathBuf, String)>::new());
    let per_file = crate::pipeline::map_preserving_order(
        &files,
        crate::pipeline::default_jobs(),
        |_| (),
        |_i, f| match scan_one_file(f) {
            Ok(part) => Ok(part),
            Err(e) => {
                errs.lock().unwrap().push((f.clone(), e));
                Err("扫描语料文件失败".to_string())
            }
        },
    );
    let per_file = match per_file {
        Ok(v) => v,
        Err(_) => return Err(errs.lock().unwrap().clone()),
    };
    if !errs.lock().unwrap().is_empty() {
        return Err(errs.lock().unwrap().clone());
    }
    let mut out = FormSymbols::default();
    for part in per_file.into_iter().flatten() {
        // 首胜合并：与前缀文件已登记的名字冲突时保留前缀（= 串行的 `contains_key`/`or_insert`）。
        for (k, v) in part.funcs {
            out.funcs.entry(k).or_insert(v);
        }
        for (k, v) in part.vars {
            out.vars.entry(k).or_insert(v);
        }
    }
    Ok(out)
}

/// 单文件扫描：纯函数，只依赖本文件字节（可在线程池里任意并行）。
///
/// 读失败上抛（不再静默返 `None` 跳过），由 [`scan`] 聚合点名。
fn scan_one_file(f: &Path) -> Result<Option<FormSymbols>, String> {
    let is_erh = f
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.eq_ignore_ascii_case("erh"))
        .unwrap_or(false);
    // 命中语料缓存则零拷贝借用；未命中（缓存关闭/键不匹配）自动回退读盘。
    let bytes = crate::corpus_cache::read_cow(f)
        .map_err(|e| format!("读 {} 失败: {e}", f.display()))?;
    let mut out = FormSymbols::default();
    // `@标签` 块内 `#FUNCTION` 声明的作用对象：紧跟标签行之后（与 family 预扫同口径）。
    let mut cur_label: Option<String> = None;
    let mut declared = false;
    for line in read_all_lines(&bytes) {
        let t = line.trim_start();
        if let Some(rest) = t.strip_prefix('@') {
            let first = rest.chars().next();
            if matches!(first, Some(c) if c.is_alphabetic() || c == '_') {
                let name: String = rest
                    .chars()
                    .take_while(|c| c.is_alphanumeric() || *c == '_')
                    .collect();
                cur_label = if name.len() >= 2 && !name.starts_with(|c: char| c.is_ascii_digit()) {
                    Some(crate::java_unicode_upper::uppercase_str(&name))
                } else {
                    None
                };
                declared = false;
            }
            continue;
        }
        let Some(rest) = t.strip_prefix('#') else { continue };
        let kw = crate::java_unicode_upper::uppercase_str(
            &rest
                .chars()
                .take_while(|c| !c.is_whitespace())
                .collect::<String>(),
        );
        match kw.as_str() {
            "FUNCTION" | "FUNCTIONS" | "FUNCTIONF" => {
                if declared {
                    continue;
                }
                let Some(label) = cur_label.clone() else { continue };
                if out.funcs.contains_key(&label) {
                    declared = true;
                    continue;
                }
                let (ty, can_float) = match kw.as_str() {
                    "FUNCTIONS" => (OperandType::Str, false),
                    "FUNCTIONF" => (OperandType::Float, true),
                    _ => (OperandType::Int, false),
                };
                out.funcs.insert(label, (ty, can_float));
                declared = true;
            }
            "DIM" | "DIMS" | "DIMF" if is_erh => {
                // `.erb` 里的 `#DIM` 是函数私有声明（family 的 local_decls 已覆盖），
                // 只有 ERH 才是装载期的全局表（spec `ErhLoader`）。
                if let Some((name, ty, dim, chara, konst)) = parse_dim_line(&line) {
                    out.vars.entry(name).or_insert((ty, dim, chara, konst));
                }
            }
            _ => {}
        }
    }
    Ok(Some(out))
}

/// 递归收集 `.erb` / `.erh` 普通文件（扩展名大小写不敏感）。
fn walk(dir: &Path, out: &mut Vec<PathBuf>) {
    let Ok(entries) = fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(ft) = entry.file_type() else { continue };
        if ft.is_dir() {
            walk(&path, out);
            continue;
        }
        let hit = path
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.eq_ignore_ascii_case("erb") || e.eq_ignore_ascii_case("erh"))
            .unwrap_or(false);
        if hit {
            out.push(path);
        }
    }
}

/// `#DIM` / `#DIMS` / `#DIMF` 行 → 名字（大写）/ 类型 / 维数 / 是否 `CHARADATA` / 是否 `CONST`。
///
/// 口径抄 `family::parse_dim_decl_ex`（同一份语料口径，勿各写一份）：跳过修饰词后第一个
/// token 是名字（截到 `,` / `=` / `:` / `;` / `'` / `(` 为止），维数 = 名字之后、
/// `=`/`;` 之前的**顶层**逗号段数 `coerceIn(1, 3)`。
fn parse_dim_line(line: &str) -> Option<VarSym> {
    let body = line.trim_start();
    let rest = body.strip_prefix('#')?;
    let mut it = rest.split(|c: char| c == ' ' || c == '\t');
    let kw = it.next()?.to_uppercase();
    let ty = match kw.as_str() {
        "DIM" => OperandType::Int,
        "DIMS" => OperandType::Str,
        "DIMF" => OperandType::Float,
        _ => return None,
    };
    let mut konst = false;
    let mut chara = false;
    for tok in it {
        if tok.is_empty() {
            continue;
        }
        let up = tok.to_uppercase();
        if up == "CONST" {
            konst = true;
            continue;
        }
        if up == "CHARADATA" {
            chara = true;
            continue;
        }
        if matches!(up.as_str(), "SAVEDATA" | "REF" | "DYNAMIC" | "STATIC" | "GLOBAL") {
            continue;
        }
        let name: String = tok
            .chars()
            .take_while(|c| !matches!(c, ',' | '=' | ':' | ';' | '\'' | '('))
            .collect();
        if name.is_empty() {
            return None;
        }
        if !name
            .chars()
            .next()
            .map(|c| c.is_alphanumeric() || c == '_' || (c as u32) > 0x2000)
            .unwrap_or(false)
        {
            return None;
        }
        let pos = body.find(name.as_str())?;
        let mut tail = &body[pos + name.len()..];
        if let Some(e) = tail.find('=') {
            tail = &tail[..e];
        }
        if let Some(e) = tail.find(';') {
            tail = &tail[..e];
        }
        let dim = (split_top_level(tail).iter().skip(1).filter(|s| !s.trim().is_empty()).count()
            as i32)
            .clamp(1, 3);
        // `#DIMF CHARADATA` 的 fork quirk：CreateUserDefCharaVariable 只有 STR / 整数两支，
        // 浮点声明掉进整数分支 —— 口径同 `CorpusScan.kt:243-252`
        // （`kw == "DIMF" && !isChara -> FLOAT else INT`）与 `VariableData.cs:410-429`。
        let ty = if ty == OperandType::Float && chara { OperandType::Int } else { ty };
        return Some((crate::java_unicode_upper::uppercase_str(&name), ty, dim, chara, konst));
    }
    None
}

/// 按**顶层**逗号切段（括号内的逗号属函数实参，不切 —— `#DIM SAVEDATA X, VARSIZE("Y", 1)`
/// 是 1 维，朴素 `split` 会数成 2 维）。与 `family::split_top_level_segments` 同口径。
fn split_top_level(s: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut cur = String::new();
    let mut depth = 0i32;
    let mut in_q: Option<char> = None;
    for c in s.chars() {
        match in_q {
            Some(q) => {
                cur.push(c);
                if c == q {
                    in_q = None;
                }
                continue;
            }
            None => {}
        }
        match c {
            '"' | '\'' => {
                in_q = Some(c);
                cur.push(c);
            }
            '(' | '[' => {
                depth += 1;
                cur.push(c);
            }
            ')' | ']' => {
                depth -= 1;
                cur.push(c);
            }
            ',' if depth == 0 => {
                out.push(std::mem::take(&mut cur));
            }
            _ => cur.push(c),
        }
    }
    out.push(cur);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::args::{self, SBuild};
    use crate::expr::LooseTables;
    use crate::stmt::FunctionTables;
    use crate::lexer::LexerConfig;

    fn base_tables() -> LooseTables {
        let ft = FunctionTables::from_tsv(include_str!("../tests/data/funcodes.tsv")).unwrap();
        LooseTables::from_tables(&ft)
    }

    fn build(loose: &LooseTables, code: &str, text: &str) -> SBuild {
        args::build_ast(code, "PRINT", text, None, 1, loose, &LexerConfig::default())
    }

    /// 合成语料根：一个 `.ERH`（全局 `#DIM/#DIMS/#DIMF`）+ 一个 `.ERB`（`#FUNCTION*` 声明）。
    fn sample_root(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "erbcc_form_brace_{}_{}",
            std::process::id(),
            tag
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        fs::write(
            dir.join("DIM.ERH"),
            "; 全局变量声明（口径同 eraTW DIM.ERH）\n\
             #DIM INT_VAR\n\
             #DIMS STR_VAR\n\
             #DIMF FLOAT_VAR\n\
             #DIM SAVEDATA MULTI, 3\n\
             #DIM SAVEDATA VARSIZE_X, VARSIZE(\"Y\", 1)\n\
             #DIM CONST CONST_VAR = 5\n\
             #DIMS CHARADATA SAVEDATA CHILDNAME, 101\n\
             #DIMS CHARADATA SAVEDATA ENEMY_NAME\n\
             #DIM CHARADATA SAVEDATA SEMEN_MATRIX, キャラクタ数上限, 4\n",
        )
        .unwrap();
        fs::write(
            dir.join("FUNC.ERB"),
            "@INT_FUNC\n#FUNCTION\nRETURN 1\n@STR_FUNC\n#FUNCTIONS\nRETURN \"x\"\n\
             @FLT_FUNC\n#FUNCTIONF\nRETURN 1.5\n",
        )
        .unwrap();
        dir
    }

    #[test]
    fn scan_collects_erh_globals_and_erb_function_types() {
        let dir = sample_root("scan");
        let s = scan(&dir).expect("语料扫描应成功");
        assert_eq!(s.vars.get("INT_VAR"), Some(&(OperandType::Int, 1, false, false)));
        assert_eq!(s.vars.get("STR_VAR"), Some(&(OperandType::Str, 1, false, false)));
        assert_eq!(s.vars.get("FLOAT_VAR"), Some(&(OperandType::Float, 1, false, false)));
        // `#DIM SAVEDATA MULTI, 3` = 1 维 3 个（Modifiers 在名字之前，不影响维数）。
        assert_eq!(s.vars.get("MULTI"), Some(&(OperandType::Int, 1, false, false)));
        // `VARSIZE("Y", 1)` 里的逗号是实参逗号，不数进维数（顶层逗号口径）。
        assert_eq!(s.vars.get("VARSIZE_X"), Some(&(OperandType::Int, 1, false, false)));
        assert_eq!(s.vars.get("CONST_VAR"), Some(&(OperandType::Int, 1, false, true)));
        // 裸声明 `#DIMS CHARADATA SAVEDATA ENEMY_NAME` = 1 维 + 角色位
        //（基线 VMYNAME/S0/0/-/L0 口径；角色位来自 `VariableParser.cs:65-190`）。
        assert_eq!(s.vars.get("ENEMY_NAME"), Some(&(OperandType::Str, 1, true, false)));
        // `#DIMS CHARADATA SAVEDATA CHILDNAME, 101` = 1 维 + 角色位（2 下标可用）。
        assert_eq!(s.vars.get("CHILDNAME"), Some(&(OperandType::Str, 1, true, false)));
        assert_eq!(s.funcs.get("INT_FUNC"), Some(&(OperandType::Int, false)));
        assert_eq!(s.funcs.get("STR_FUNC"), Some(&(OperandType::Str, false)));
        assert_eq!(s.funcs.get("FLT_FUNC"), Some(&(OperandType::Float, true)));
        // `.ERB` 里的 `#DIM` 是函数私有声明（family 的 local_decls 面），不进全局表。
        assert_eq!(s.vars.get("LOCAL_ONLY"), None);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn scan_dimension_counts_top_level_commas() {
        assert_eq!(
            parse_dim_line("#DIM X"),
            Some(("X".to_string(), OperandType::Int, 1, false, false))
        );
        assert_eq!(
            parse_dim_line("#DIMS X, 3"),
            Some(("X".to_string(), OperandType::Str, 1, false, false))
        );
        assert_eq!(
            parse_dim_line("#DIMF SAVEDATA X, 3, 4"),
            Some(("X".to_string(), OperandType::Float, 2, false, false))
        );
        // `GLOBAL` 修饰词：C# `UserDefinedVariable.cs:178-191` 把它算修饰词（Global=true,
        // Static=true），名字在它之后；语料 27 条 `#DIM[S] GLOBAL ...` 全在 ERH。
        // 注意 `family::parse_dim_decl_ex`（family.rs:596）的修饰词表**没有** GLOBAL/STATIC/OUT，
        // 会把名字吃成 "GLOBAL"（锚点已报组长接线），本文件的表才是对的。
        assert_eq!(
            parse_dim_line("#DIM GLOBAL SAVEDATA nCharaUpdate, 300, 5, 20"),
            Some(("NCHARAUPDATE".to_string(), OperandType::Int, 3, false, false))
        );
        assert_eq!(
            parse_dim_line("#DIMS GLOBAL SAVEDATA NAMES, 6"),
            Some(("NAMES".to_string(), OperandType::Str, 1, false, false))
        );
        // 维数上界 3（`VarInfo.dimension` clamp）。
        assert_eq!(
            parse_dim_line("#DIM X, 1, 2, 3, 4"),
            Some(("X".to_string(), OperandType::Int, 3, false, false))
        );
        // 角色位：`#DIM CHARADATA X, 100`（eraTW EI_BASE / CFLAG / SEMEN_MATRIX 同形）。
        assert_eq!(
            parse_dim_line("#DIM CHARADATA SAVEDATA EI_BASE,100"),
            Some(("EI_BASE".to_string(), OperandType::Int, 1, true, false))
        );
        // `#DIMF CHARADATA` 是 fork quirk：浮点声明掉进整数分支（`CorpusScan.kt:243-252`）。
        assert_eq!(
            parse_dim_line("#DIMF CHARADATA X, 3"),
            Some(("X".to_string(), OperandType::Int, 1, true, false))
        );
        assert_eq!(parse_dim_line("; #DIM X"), None);
        assert_eq!(parse_dim_line("#DIMS"), None);
    }

    #[test]
    fn identifiers_are_uppercase_and_skip_numeric_heads() {
        let ids = identifiers("对%ENEMY_NAME%造成了{基础攻撃力 * 200}的伤害！%CALLNAME:MASTER% 42AB");
        assert!(ids.contains("ENEMY_NAME"));
        assert!(ids.contains("基础攻撃力"));
        assert!(ids.contains("CALLNAME"));
        assert!(ids.contains("MASTER"));
        // 数字开头不是标识符（`42AB` 被当字面量）。
        assert!(!ids.contains("42AB"));
    }

    /// 核心断言：`%ENEMY_NAME%`（STR 全局）在基础表里被折成 1 维 INT ⇒ 整条 PRINTFORMW 拒收；
    /// 补上 ERH 全局符号后必须转 Ok。这就是本 lane 的族级缺口主体（开工 32,872 条「不是字符串型」）。
    #[test]
    fn percent_subword_with_erh_global_turns_ok() {
        let dir = sample_root("percent");
        let s = scan(&dir).expect("语料扫描应成功");
        let loose = base_tables();
        let text = "对%ENEMY_NAME%造成了{DAMAGE / 5}的伤害！";
        assert!(matches!(build(&loose, "PRINTFORMW", text), SBuild::Fail));
        let aug = augment_with(&s, &loose, text).expect("应命中 ENEMY_NAME");
        assert!(matches!(build(&aug, "PRINTFORMW", text), SBuild::Ok(_)));
        let _ = fs::remove_dir_all(&dir);
    }

    /// `{}` 子词本身的数值/宽度文法不因本模块改变：无全局符号时也必须是 Ok。
    #[test]
    fn curly_subword_parses_without_symbols() {
        let loose = base_tables();
        assert!(matches!(build(&loose, "PRINTFORMW", "剩余{ANSWER:1}"), SBuild::Ok(_)));
        assert!(matches!(build(&loose, "PRINTFORMW", "{1 + 2, 8, LEFT}"), SBuild::Ok(_)));
    }

    /// 优先级：内建变量（`DAY` = INT）与函数私有声明恒优先于语料级符号，
    /// 否则表单里的类型判据会改写既有语句通道的解析结果（硬差异来源）。
    #[test]
    fn builtin_symbols_take_priority() {
        let loose = base_tables();
        let s = FormSymbols {
            vars: std::collections::HashMap::from([(
                "DAY".to_string(),
                (OperandType::Str, 1, false, false),
            )]),
            funcs: std::collections::HashMap::new(),
        };
        let aug = augment_with(&s, &loose, "{DAY + 1} %DAY%").expect("DAY 应命中候选");
        // `%DAY%` 仍是 INT ⇒ 字符串型判据仍失败（未被语料表改成 STR）。
        assert!(matches!(build(&aug, "PRINTFORMW", "%DAY%"), SBuild::Fail));
        // `{DAY + 1}` 仍按 INT 解析。
        assert!(matches!(build(&aug, "PRINTFORMW", "{DAY + 1}"), SBuild::Ok(_)));
    }

    /// 角色位回归：`%CHILDNAME:ARG:LOCAL%`（1 维 + 角色位 ⇒ 2 下标）在基础表里因未知变量
    /// 折 1 维非角色而被判「下标过多」；补上 `CHARADATA` 位后必须转 Ok。
    /// 2 维 + 角色位（`SEMEN_MATRIX` 形）同理允许 3 下标。
    #[test]
    fn chara_data_dimension_allows_extra_subscript() {
        let dir = sample_root("chara");
        let s = scan(&dir).expect("语料扫描应成功");
        let loose = base_tables();
        let text = "%CHILDNAME:ARG:LOCAL%";
        assert!(matches!(build(&loose, "PRINTFORMW", text), SBuild::Fail));
        let aug = augment_with(&s, &loose, text).expect("应命中 CHILDNAME");
        assert!(matches!(build(&aug, "PRINTFORMW", text), SBuild::Ok(_)));
        let text2 = "{SEMEN_MATRIX:TARGET:LOCAL:射精量}";
        let aug2 = augment_with(&s, &loose, text2).expect("应命中 SEMEN_MATRIX");
        assert!(matches!(build(&aug2, "PRINTFORMW", text2), SBuild::Ok(_)));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn augment_none_when_no_symbol_referenced() {
        let loose = base_tables();
        let s = FormSymbols::default();
        assert!(augment_with(&s, &loose, "{1 + 2, 8}").is_none());
        let dir = sample_root("none");
        let s2 = scan(&dir).expect("语料扫描应成功");
        assert!(augment_with(&s2, &loose, "纯文本，没有 { 表达式 }").is_none());
        let _ = fs::remove_dir_all(&dir);
    }
}
