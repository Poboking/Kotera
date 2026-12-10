//! `program.meta` 的**生产侧**：同一批编译期模型 → `BootMetaWriter.text` 同格式文本。
//!
//! 权威口径：`BootMetaWriter.kt:85-112`（头两行 + `BootMetadata.encodeText()` + 可选签名旁路块）、
//! `core-vm/.../BootMetadata.kt:817-934`（`BootMetaCodec.encode` 的段序与字段序）、
//! `:1016-1031`（`quote()` 方言）。本模块只做「模型 → 文本」，不解析 ERB、不改容器：
//! 段顺序 / 键排序（UTF-16 码元序）/ 空段省略规则全部照 Kotlin 写侧，任一处漂移都会在
//! `tests/meta_gen_parity.rs` 的真产物对拍里当场红。
//!
//! 与 `sidecars::rewrite_meta` 的分工：那边是**读侧按词元重建**的往返闸（证明 quote 方言
//! 对真产物成立），这边是**写侧按模型生成**（行由数据结构产生，不是把原文抄回去）。
//! `parse_text` 只用于把编译期模型从已落盘侧车载回（native 装配腿拿同一批模型），
//! 解析时逐段计数字段全校验；未知行/计数不符一律报错，绝不静默丢段。

use std::borrow::Cow;
use std::collections::HashSet;

use crate::utf16_order::cmp_utf16;

/// 侧车文本的一枚词元：引号串（解转义后的值）或裸词元。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Tok {
    Q(String),
    B(String),
}

/// `function` 行（`BootMetadata.kt:850-872`）：尾部裸原子按原文保留（v3 浮点可选原子 +
/// 末尾 `position` 引号串），不把未知位解释掉。
///
/// 02b 收尾：名字类字段用 `Cow<'a, str>` —— 解析路径（[`parse_text`]）借自行文本，
/// 引号内芯无转义时 `Cow::Borrowed`（零拷贝），有转义才 `Cow::Owned`。
/// `tail` 保持 owned 写侧词元（`Tok::Q` 持解转义后的值，`render → quote` 才能逐字节往返）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FuncRow<'a> {
    pub index: i64,
    pub def_index: i64,
    pub key: Cow<'a, str>,
    pub name: Cow<'a, str>,
    pub tail: Vec<Tok>,
    pub position: Cow<'a, str>,
}

/// `BootMetadata` 的可生成形态；字段与 `BootMetadata.kt:143-180` 一一对齐。
///
/// 02b 收尾（meta-parse 零拷贝的最后一公里）：名字类字段全部 `Cow<'a, str>`，
/// `'a` 绑定侧车文本（`parse_bytes` 的输入字节）——解析期除了 `tail` 词元与
/// `tail_after_end` 的 join 外**零堆分配**。生成侧（`generate`/`encode`）只读
/// `&Cow`，对任意 `'a` 成立。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BootMetaModel<'a> {
    pub format_version: i64,
    pub engine: Cow<'a, str>,
    pub program_sha256: Option<Cow<'a, str>>,
    /// 函数键 → (标签名 → pc)，写出按两层键 UTF-16 排序。
    pub labels: Vec<(Cow<'a, str>, Vec<(Cow<'a, str>, i64)>)>,
    pub files: Vec<(Cow<'a, str>, Cow<'a, str>)>,
    /// 数据节：`idx` + `datasec` 行余下的**规范表达式原子**（`("t" "x")` 这类引号紧贴括号，
    /// 不是空格分词；Kotlin `encodeExpr` 自己就是一整个记号，故按原子保序保管）。
    pub data_sections: Vec<(i64, Cow<'a, str>)>,
    pub functions: Vec<FuncRow<'a>>,
    pub global_dims: Vec<(Cow<'a, str>, i64, Cow<'a, str>)>,
    /// 私有变量记录：`private-dim` 之后的规范原子串（位字段/维数/默认值原样保留）。
    pub private_dims: Vec<Cow<'a, str>>,
    pub dim_config: i32,
    pub macros: Vec<(Cow<'a, str>, Cow<'a, str>)>,
    pub constants: Vec<(Cow<'a, str>, i64)>,
    pub str_constants: Vec<(Cow<'a, str>, Cow<'a, str>)>,
    /// `null` = 写出方没有告警通道 ⇒ 整段省略（Kotlin 的同名兼容通道）。
    pub warnings: Option<Vec<(Cow<'a, str>, i64, Cow<'a, str>)>>,
    pub param_defaults: Vec<(Cow<'a, str>, Cow<'a, str>)>,
    pub method_types: Vec<(Cow<'a, str>, Cow<'a, str>)>,
    /// `end` 之后的旁路块（`SignatureExport.encodeSection`）；空 = 不写。
    pub tail_after_end: Cow<'a, str>,
}

impl Default for BootMetaModel<'_> {
    fn default() -> Self {
        Self {
            format_version: 3,
            engine: Cow::Owned(String::new()),
            program_sha256: None,
            labels: Vec::new(),
            files: Vec::new(),
            data_sections: Vec::new(),
            functions: Vec::new(),
            global_dims: Vec::new(),
            private_dims: Vec::new(),
            dim_config: 0,
            macros: Vec::new(),
            constants: Vec::new(),
            str_constants: Vec::new(),
            warnings: Some(Vec::new()),
            param_defaults: Vec::new(),
            method_types: Vec::new(),
            tail_after_end: Cow::Owned(String::new()),
        }
    }
}

/// 生成 `BootMetaWriter.text(metadata, programSha256)` 的字节：UTF-8、无 BOM、LF 结尾。
pub fn generate<'a>(
    model: &BootMetaModel<'a>,
    program_sha256: Option<&str>,
) -> Result<Vec<u8>, String> {
    // PERF-15：不再 `model.clone()` —— 只为塞一个 sha 字段就深拷贝整份模型
    // （12.2 万条 function 行、每条带 tail 串，外加 4 万条 dim 行）实测 1.7 s。
    // sha 作为参数直通写侧，模型保持只读。
    let text = encode_with_sha(model, program_sha256);
    if text.contains('\r') {
        return Err("侧车文本出现裸 CR（`BootMetaWriter.kt:104` 明确拒绝）".to_string());
    }
    if !text.ends_with('\n') {
        return Err("侧车文本不以 LF 结尾（`BootMetaWriter.kt:105`）".to_string());
    }
    Ok(text.into_bytes())
}

/// 模型 → 文本（与 `BootMetaCodec.encode` 逐行同序）；`program-sha256` 取模型自带值。
pub fn encode<'a>(m: &BootMetaModel<'a>) -> String {
    encode_with_sha(m, m.program_sha256.as_deref())
}

/// [`encode`] 的 sha 覆盖版：`sha` 为 `None` 时写 `-`（`BootMetaWriter.kt` 的缺省口径）。
fn encode_with_sha<'a>(m: &BootMetaModel<'a>, sha: Option<&str>) -> String {
    let mut tm = crate::timing::Timing::from_env("meta-enc");
    // PERF-15：容量按最大贡献者估（12.2 万条 function 行 + 4 万条 dim 行 + 固定段），
    // 62.7 MB 的输出从 1 MiB 起长要 ~6 次整段拷贝。
    let mut out = String::with_capacity(1 << 20);

    out.push_str("format-version");
    put_num(&mut out, m.format_version);
    eol(&mut out);

    out.push_str("engine");
    put_quoted(&mut out, &m.engine);
    eol(&mut out);

    out.push_str("program-sha256");
    match sha {
        Some(s) => put_quoted(&mut out, s),
        None => put_bare(&mut out, "-"),
    }
    eol(&mut out);

    tm.lap("meta-head");
    out.push_str("labels");
    put_num(&mut out, m.labels.len());
    eol(&mut out);
    let mut labels: Vec<(&(Cow<'a, str>, Vec<(Cow<'a, str>, i64)>), Vec<u16>)> = m
        .labels
        .iter()
        .map(|e| (e, utf16_key(e.0.as_ref())))
        .collect();
    labels.sort_by(|a, b| a.1.cmp(&b.1));
    for ((key, table), _) in labels {
        let mut names: Vec<&(Cow<'a, str>, i64)> = table.iter().collect();
        names.sort_by(|a, b| cmp_utf16(a.0.as_ref(), b.0.as_ref()));
        out.push_str("labelset");
        put_quoted(&mut out, key);
        put_num(&mut out, table.len());
        eol(&mut out);
        for (name, pc) in names {
            out.push_str("label");
            put_quoted(&mut out, name);
            put_num(&mut out, pc);
            eol(&mut out);
        }
    }

    tm.lap("meta-labels");
    out.push_str("files");
    put_num(&mut out, m.files.len());
    eol(&mut out);
    for (k, v) in sorted_pairs(&m.files) {
        out.push_str("file");
        put_quoted(&mut out, k);
        put_quoted(&mut out, v);
        eol(&mut out);
    }

    tm.lap("meta-files");
    out.push_str("data-sections");
    put_num(&mut out, m.data_sections.len());
    eol(&mut out);
    let mut sections: Vec<&(i64, Cow<'a, str>)> = m.data_sections.iter().collect();
    sections.sort_by_key(|s| s.0);
    for (idx, atom) in sections {
        push_raw_line(&mut out, &format!("datasec {idx}"), atom);
    }

    let mut functions: Vec<&FuncRow<'a>> = m.functions.iter().collect();
    functions.sort_by_key(|f| f.index);
    // 保险（1c-1）：`functions` 段计数即行块总数，排序后 `index` 必须严格
    // `0..N-1` 无重复无缺口。正常路径恒成立（unit 行按 declare 序、事件行接在其后），
    // 一旦分片/归并把 `index` 烘错就当场红，避免静默产出错位侧车。
    // 正常路径不触发；`assert!`（非 `debug_assert!`）以覆盖 release 产物构建。
    assert!(
        functions.iter().enumerate().all(|(i, f)| f.index == i as i64),
        "functions 段 index 非严格 0..N-1（重复或缺口）：N={}",
        functions.len()
    );
    tm.lap("meta-datasec");
    out.push_str("functions");
    put_num(&mut out, functions.len());
    eol(&mut out);
    for f in functions {
        out.push_str("function");
        put_num(&mut out, f.index);
        put_num(&mut out, f.def_index);
        put_quoted(&mut out, &f.key);
        put_quoted(&mut out, &f.name);
        for t in &f.tail {
            match t {
                Tok::B(s) => put_bare(&mut out, s),
                Tok::Q(s) => put_quoted(&mut out, s),
            }
        }
        put_quoted(&mut out, &f.position);
        eol(&mut out);
    }

    tm.lap("meta-functions");
    out.push_str("global-dims");
    put_num(&mut out, m.global_dims.len());
    eol(&mut out);
    for (file, line, raw) in &m.global_dims {
        out.push_str("global-dim");
        put_quoted(&mut out, file);
        put_num(&mut out, line);
        put_quoted(&mut out, raw);
        eol(&mut out);
    }

    tm.lap("meta-globaldims");
    out.push_str("private-dims");
    put_num(&mut out, m.private_dims.len());
    eol(&mut out);
    for atom in &m.private_dims {
        push_raw_line(&mut out, "private-dim", atom);
    }

    tm.lap("meta-privatedims");
    out.push_str("dim-config");
    put_num(&mut out, m.dim_config);
    eol(&mut out);

    tm.lap("meta-dimconfig");
    out.push_str("macros");
    put_num(&mut out, m.macros.len());
    eol(&mut out);
    for (k, v) in sorted_pairs(&m.macros) {
        out.push_str("macro");
        put_quoted(&mut out, k);
        put_quoted(&mut out, v);
        eol(&mut out);
    }

    out.push_str("constants");
    put_num(&mut out, m.constants.len());
    eol(&mut out);
    for (k, v) in sorted_by_key(&m.constants, |p| p.0.as_ref()) {
        out.push_str("const");
        put_quoted(&mut out, k);
        put_num(&mut out, v);
        eol(&mut out);
    }

    tm.lap("meta-macros+consts");
    out.push_str("str-constants");
    put_num(&mut out, m.str_constants.len());
    eol(&mut out);
    for (k, v) in sorted_pairs(&m.str_constants) {
        out.push_str("str-const");
        put_quoted(&mut out, k);
        put_quoted(&mut out, v);
        eol(&mut out);
    }

    tm.lap("meta-strconsts");
    if let Some(warnings) = &m.warnings {
        out.push_str("load-warnings");
        put_num(&mut out, warnings.len());
        eol(&mut out);
        for (file, line, msg) in warnings {
            out.push_str("load-warn");
            put_quoted(&mut out, file);
            put_num(&mut out, line);
            put_quoted(&mut out, msg);
            eol(&mut out);
        }
    }
    if !m.param_defaults.is_empty() {
        out.push_str("param-defaults");
        put_num(&mut out, m.param_defaults.len());
        eol(&mut out);
        for (k, atom) in sorted_by_key(&m.param_defaults, |p| p.0.as_ref()) {
            let mut prefix = String::with_capacity(15 + k.len() + 2);
            prefix.push_str("param-default ");
            quote_into(&mut prefix, k);
            push_raw_line(&mut out, &prefix, atom);
        }
    }
    if !m.method_types.is_empty() {
        out.push_str("method-types");
        put_num(&mut out, m.method_types.len());
        eol(&mut out);
        for (k, v) in sorted_pairs(&m.method_types) {
            out.push_str("method-type");
            put_quoted(&mut out, k);
            put_num(&mut out, v);
            eol(&mut out);
        }
    }
    tm.lap("meta-tail");
    out.push_str("end");
    eol(&mut out);
    out.push_str(&m.tail_after_end);
    tm.lap("tail-after-end");
    tm.report();
    out
}

/// 预展开的 UTF-16 排序键（PERF-13，2026-12-09）。
///
/// `labels` / `files` 两段各 12 万条键、排序约 200 万次比较，原先每次比较都走
/// `cmp_utf16`：解码字符 + 逐码元建临时迭代器（两段合计实测 0.65 s）。改成先把键展开成
/// `Vec<u16>`、随后按 u16 切片比较 —— 比较退化成整数序列比较，语义仍是 Java
/// `String.compareTo`（展开用的就是 [`crate::utf16_order::utf16_units`]）。
fn utf16_key(s: &str) -> Vec<u16> {
    crate::utf16_order::utf16_units(s).collect()
}

fn sorted_pairs<'a, A: AsRef<str> + 'a, B: AsRef<str> + 'a>(
    pairs: &'a [(A, B)],
) -> Vec<&'a (A, B)> {
    sorted_by_key(pairs, |p| p.0.as_ref())
}

fn sorted_by_key<'a, T, F: Fn(&T) -> &str>(items: &'a [T], key: F) -> Vec<&'a T> {
    let mut out: Vec<(&'a T, Vec<u16>)> = items.iter().map(|t| (t, utf16_key(key(t)))).collect();
    out.sort_by(|a, b| a.1.cmp(&b.1));
    out.into_iter().map(|(t, _)| t).collect()
}

/// 表达式规范原子行：前缀（关键字 + 数值/引号键）与原子之间恰一个空格，原子内部
/// `("t" "...")` 这类紧贴括号/引号的形态原样落回（Kotlin `encodeExpr` 的写法）。
fn push_raw_line(out: &mut String, prefix: &str, atom: &str) {
    out.push_str(prefix);
    out.push(' ');
    out.push_str(atom);
    out.push('\n');
}

/// `BootMetadata.kt:1016-1031` 的 `quote()`：JSON 风格转义 + 所有 C0 控制字符 `\uXXXX`。
pub fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    quote_into(&mut out, s);
    out
}

/// [`quote`] 的写缓冲版（PERF-15）：直接落进目标 `String`，不产中间串。
///
/// 全量侧车 62.7 MB 里有 73 万条引号串，旧路径每条要两次 `String` 分配
/// （`Tok::Q` 构造一次、`Tok::render` 再一次），实测占 `meta-generate` 的一半。
fn quote_into(out: &mut String, s: &str) {
    use std::fmt::Write as _;
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

/// 侧车行内词元写入器（PERF-15）：词元直接落进行缓冲，零中间 `String`。
/// 分隔口径与旧 `push_line` 完全一致（单空格分隔、行尾一个 LF）。
fn put_bare(out: &mut String, s: &str) {
    out.push(' ');
    out.push_str(s);
}

fn put_quoted(out: &mut String, s: &str) {
    out.push(' ');
    quote_into(out, s);
}

fn put_num(out: &mut String, v: impl std::fmt::Display) {
    use std::fmt::Write as _;
    out.push(' ');
    let _ = write!(out, "{v}");
}

fn eol(out: &mut String) {
    out.push('\n');
}

// ---------------------------------------------------------------------------
// 读侧：只把同一批模型从既有侧车载回（native 装配腿的输入），不是第二套语义权威。
// ---------------------------------------------------------------------------

/// parse 侧的**零拷贝**词元：`Q` 持引号串的**未解转义内芯**切片（借自行文本），
/// `B` 持裸词元切片。与写侧 [`Tok`]（owned、`Q` 持解转义后的值）刻意分开：
/// parse 的 55 万行 × 2–6 词元在扫描阶段一个堆分配都不做，转义只在消费点
/// （[`PTok::quoted`]）惰性解，落进模型的字段才 `into_owned`。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum PTok<'a> {
    Q(&'a str),
    B(&'a str),
}

impl<'a> PTok<'a> {
    fn bare(self) -> Result<&'a str, String> {
        match self {
            PTok::B(s) => Ok(s),
            PTok::Q(s) => Err(format!("期望裸词元，实为引号串 `{s:?}`")),
        }
    }
    /// 引号串的值：内芯无转义 ⇒ 原样借用（零拷贝）；有转义 ⇒ 解成 owned。
    fn quoted(self) -> Result<Cow<'a, str>, String> {
        match self {
            PTok::B(s) => Err(format!("期望引号串，实为裸词元 `{s}`")),
            PTok::Q(inner) => {
                if !inner.as_bytes().contains(&b'\\') {
                    Ok(Cow::Borrowed(inner))
                } else {
                    unescape(inner).map(Cow::Owned)
                }
            }
        }
    }
}

/// 借用词元 → 写侧 owned 词元（`FuncRow.tail` 要落进 owned 模型时用）。
fn owned_tok(t: PTok<'_>) -> Result<Tok, String> {
    Ok(match t {
        PTok::B(s) => Tok::B(s.to_string()),
        PTok::Q(inner) => Tok::Q(unescape(inner)?),
    })
}

/// 解引号内芯的转义（`BootMetadata.kt:1016` 方言）。内芯已被 [`tokenize_ref`]
/// 扫描期校验过，这里的错误分支只为公共 [`tokenize`] 口径兜底。
fn unescape(inner: &str) -> Result<String, String> {
    let b = inner.as_bytes();
    if !b.contains(&b'\\') {
        return Ok(inner.to_string());
    }
    let mut out = String::with_capacity(inner.len());
    let mut i = 0usize;
    while i < b.len() {
        if b[i] != b'\\' {
            let start = i;
            while i < b.len() && b[i] != b'\\' {
                i += 1;
            }
            out.push_str(&inner[start..i]);
            continue;
        }
        i += 1;
        let e = *b.get(i).ok_or("引号串以反斜杠结尾")?;
        i += 1;
        match e {
            b'"' => out.push('"'),
            b'\\' => out.push('\\'),
            b'n' => out.push('\n'),
            b'r' => out.push('\r'),
            b't' => out.push('\t'),
            b'u' => {
                if i + 4 > b.len() {
                    return Err("\\uXXXX 截尾".to_string());
                }
                let hexs = std::str::from_utf8(&b[i..i + 4])
                    .map_err(|_| "\\uXXXX 不是十六进制".to_string())?;
                let code = u32::from_str_radix(hexs, 16)
                    .map_err(|_| format!("\\u{hexs} 不是十六进制"))?;
                out.push(char::from_u32(code).ok_or_else(|| format!("\\u{hexs} 不是码点"))?);
                i += 4;
            }
            other => return Err(format!("未知转义 \\{}", other as char)),
        }
    }
    Ok(out)
}

/// 侧车文本 → 模型。段计数、行序、词元形状全校验；任何未知行都报错。
///
/// 02b 收尾：`'a` 绑定 `text`——名字类字段直接落 `PTok::quoted()` 的 `Cow`
/// （无转义 = `Cow::Borrowed` 借自行文本切片，零分配），不再 `into_owned`。
pub fn parse_text<'a>(text: &'a str) -> Result<BootMetaModel<'a>, String> {
    if !text.ends_with('\n') {
        return Err("program.meta 不以 LF 结尾".to_string());
    }
    if text.contains('\r') {
        return Err("program.meta 含裸 CR（写侧 `BootMetaWriter.kt:104` 拒绝）".to_string());
    }
    let mut lines: Vec<&'a str> = text[..text.len() - 1].split('\n').collect();
    let mut pos = 0usize;
    let mut m = BootMetaModel::default();

    let t = next_tokens(&lines, &mut pos)?;
    expect_head(&t, "format-version")?;
    if t.len() != 2 {
        return Err("format-version 行不是「format-version <整数>」两词".to_string());
    }
    m.format_version = integer(t.get(1), "format-version")?;
    if m.format_version != 3 {
        return Err(format!("侧车格式版本 {} ≠ 3（BootMetadata.FORMAT_VERSION）", m.format_version));
    }

    let t = next_tokens(&lines, &mut pos)?;
    expect_head(&t, "engine")?;
    m.engine = t.get(1).ok_or("engine 行缺值")?.quoted()?;

    let t = next_tokens(&lines, &mut pos)?;
    expect_head(&t, "program-sha256")?;
    m.program_sha256 = match t.get(1) {
        Some(PTok::B(b)) if *b == "-" => None,
        Some(tok) => Some(tok.quoted()?),
        None => return Err("program-sha256 行缺值".to_string()),
    };

    let n = count_line(&mut lines, &mut pos, "labels")?;
    // 去重表持 Cow：Borrowed 克隆零分配（转义键的 Owned 克隆只在极罕见时发生）。
    let mut seen_labelsets: HashSet<Cow<'a, str>> = HashSet::with_capacity(n);
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "labelset")?;
        let key = t.get(1).ok_or("labelset 缺键")?.quoted()?;
        let cnt = integer(t.get(2), "labelset 计数")? as usize;
        if !seen_labelsets.insert(key.clone()) {
            return Err(format!("labelset 键重复: {key}"));
        }
        let mut table = Vec::with_capacity(cnt);
        for _ in 0..cnt {
            let row = next_tokens(&lines, &mut pos)?;
            expect_head(&row, "label")?;
            let name = row.get(1).ok_or("label 缺名")?.quoted()?;
            let pc = integer(row.get(2), "label pc")?;
            if table.iter().any(|(n, _)| n == &name) {
                return Err(format!("label 重复: {name}"));
            }
            table.push((name, pc));
        }
        m.labels.push((key, table));
    }

    let n = count_line(&mut lines, &mut pos, "files")?;
    // PERF-04 同口径：借用化后键切片散布在 62 MB 文本里，线性 `any` 的 O(files²)
    // 重复检查（≈4.5 千 × 4.5 千）会放大成纯 cache-miss 开销 —— 换 HashSet，
    // 「file 键重复」的报错口径与顺序不变。
    let mut seen_files: HashSet<Cow<'a, str>> = HashSet::with_capacity(n);
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "file")?;
        let k = t.get(1).ok_or("file 缺键")?.quoted()?;
        let v = t.get(2).ok_or("file 缺路径")?.quoted()?;
        if !seen_files.insert(k.clone()) {
            return Err(format!("file 键重复: {k}"));
        }
        m.files.push((k, v));
    }

    let n = count_line(&mut lines, &mut pos, "data-sections")?;
    for _ in 0..n {
        let line = next_raw(&lines, &mut pos)?;
        let (head, atom) = split_head(line, "datasec")?;
        let idx = head.parse::<i64>().map_err(|e| format!("datasec 下标 `{head}` 不是整数: {e}"))?;
        validate_atom(atom)?;
        if m.data_sections.iter().any(|(i, _)| *i == idx) {
            return Err(format!("datasec 下标重复: {idx}"));
        }
        m.data_sections.push((idx, Cow::Borrowed(atom)));
    }

    let n = count_line(&mut lines, &mut pos, "functions")?;
    let mut seen_indexes: HashSet<i64> = HashSet::with_capacity(n);
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "function")?;
        if t.len() < 7 || !matches!(t.last(), Some(PTok::Q(_))) {
            return Err(format!("function 行字段不足或 position 非引号串: {} 枚词元", t.len()));
        }
        let index = integer(t.get(1), "function index")?;
        let def_index = integer(t.get(2), "function defIndex")?;
        let key = t[3].quoted()?;
        let name = t[4].quoted()?;
        let position = t.last().unwrap().quoted()?;
        if !seen_indexes.insert(index) {
            return Err(format!("function index 重复: {index}"));
        }
        m.functions.push(FuncRow {
            index,
            def_index,
            key,
            name,
            // 模型保持 owned（emit_driver 只读），tail 词元在此解转义落成 owned：
            // Q 存解转义后的值，与写侧 Tok 语义一致，render → quote 才能逐字节往返。
            tail: t[5..t.len() - 1]
                .iter()
                .copied()
                .map(owned_tok)
                .collect::<Result<Vec<Tok>, String>>()?,
            position,
        });
    }

    let n = count_line(&mut lines, &mut pos, "global-dims")?;
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "global-dim")?;
        m.global_dims.push((
            t.get(1).ok_or("global-dim 缺 file")?.quoted()?,
            integer(t.get(2), "global-dim line")?,
            t.get(3).ok_or("global-dim 缺 raw")?.quoted()?,
        ));
    }

    let n = count_line(&mut lines, &mut pos, "private-dims")?;
    for _ in 0..n {
        let line = next_raw(&lines, &mut pos)?;
        let rest = line
            .strip_prefix("private-dim ")
            .ok_or_else(|| format!("期望 `private-dim ...` 行，实为 `{line}`"))?;
        validate_atom(rest)?;
        m.private_dims.push(Cow::Borrowed(rest));
    }

    let t = next_tokens(&lines, &mut pos)?;
    expect_head(&t, "dim-config")?;
    m.dim_config = integer(t.get(1), "dim-config")? as i32;

    let n = count_line(&mut lines, &mut pos, "macros")?;
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "macro")?;
        m.macros.push((t.get(1).ok_or("macro 缺键")?.quoted()?,
                       t.get(2).ok_or("macro 缺值")?.quoted()?));
    }
    let n = count_line(&mut lines, &mut pos, "constants")?;
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "const")?;
        m.constants.push((t.get(1).ok_or("const 缺键")?.quoted()?,
                          integer(t.get(2), "const 值")?));
    }
    let n = count_line(&mut lines, &mut pos, "str-constants")?;
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "str-const")?;
        m.str_constants.push((t.get(1).ok_or("str-const 缺键")?.quoted()?,
                              t.get(2).ok_or("str-const 缺值")?.quoted()?));
    }

    // 可选段：出现则必完整；没有则保持 null / 空表（与 Kotlin 的 omit_when_empty 同口径）。
    if peek_head(&lines, pos) == Some("load-warnings") {
        let n = count_line(&mut lines, &mut pos, "load-warnings")?;
        let mut rows = Vec::with_capacity(n);
        for _ in 0..n {
            let t = next_tokens(&lines, &mut pos)?;
            expect_head(&t, "load-warn")?;
            rows.push((t.get(1).ok_or("load-warn 缺 file")?.quoted()?,
                       integer(t.get(2), "load-warn line")?,
                       t.get(3).ok_or("load-warn 缺 message")?.quoted()?));
        }
        m.warnings = Some(rows);
    } else {
        m.warnings = None;
    }
    if peek_head(&lines, pos) == Some("param-defaults") {
        let n = count_line(&mut lines, &mut pos, "param-defaults")?;
        for _ in 0..n {
            let line = next_raw(&lines, &mut pos)?;
            let (head, atom) = split_head(line, "param-default")?;
            let tokens = tokenize_ref(head).map_err(|e| format!("param-default 键: {e}"))?;
            let key = tokens.first().ok_or("param-default 缺键")?.quoted()?;
            validate_atom(atom)?;
            m.param_defaults.push((key, Cow::Borrowed(atom)));
        }
    }
    if peek_head(&lines, pos) == Some("method-types") {
        let n = count_line(&mut lines, &mut pos, "method-types")?;
        for _ in 0..n {
            let t = next_tokens(&lines, &mut pos)?;
            expect_head(&t, "method-type")?;
            m.method_types.push((t.get(1).ok_or("method-type 缺键")?.quoted()?,
                                 Cow::Borrowed(t.get(2).ok_or("method-type 缺类型")?.bare()?)));
        }
    }

    let t = next_tokens(&lines, &mut pos)?;
    expect_head(&t, "end")?;
    if t.len() != 1 {
        return Err("end 行带载荷（`BootMetaCodec` 读侧同样判死）".to_string());
    }
    m.tail_after_end = Cow::Owned(lines[pos..].join("\n"));
    if !m.tail_after_end.is_empty() {
        m.tail_after_end.to_mut().push('\n');
    }
    Ok(m)
}

/// 从既有侧车字节载回模型（native 装配腿的输入）。
///
/// `'a` 绑定输入字节：借用化的字段直接指到 `bytes` 里的文本切片。
pub fn parse_bytes<'a>(bytes: &'a [u8]) -> Result<BootMetaModel<'a>, String> {
    let text = std::str::from_utf8(bytes).map_err(|e| format!("program.meta 不是合法 UTF-8: {e}"))?;
    parse_text(text)
}

fn peek_head<'a>(lines: &[&'a str], pos: usize) -> Option<&'a str> {
    lines.get(pos).and_then(|l| l.split(' ').next())
}

fn count_line(lines: &mut Vec<&str>, pos: &mut usize, name: &str) -> Result<usize, String> {
    let t = next_tokens(lines, pos)?;
    expect_head(&t, name)?;
    Ok(integer(t.get(1), &format!("{name} 计数"))? as usize)
}

fn next_raw<'a>(lines: &[&'a str], pos: &mut usize) -> Result<&'a str, String> {
    let line = lines.get(*pos).ok_or_else(|| format!("侧车在第 {pos} 行提前结束"))?;
    *pos += 1;
    Ok(line)
}

/// 拆出 `keyword <head> <atom...>` 的首个 head（数值或引号键），余下整段作规范原子。
fn split_head<'a>(line: &'a str, keyword: &str) -> Result<(&'a str, &'a str), String> {
    let rest = line
        .strip_prefix(keyword)
        .and_then(|s| s.strip_prefix(' '))
        .ok_or_else(|| format!("期望 `{keyword} ...` 行，实为 `{line}`"))?;
    let (head, atom) = rest.split_once(' ').unwrap_or((rest, ""));
    if head.is_empty() || atom.is_empty() {
        return Err(format!("{keyword} 行缺 head 或原子载荷: `{line}`"));
    }
    Ok((head, atom))
}

fn next_tokens<'a>(lines: &[&'a str], pos: &mut usize) -> Result<Vec<PTok<'a>>, String> {
    let line = lines.get(*pos).ok_or_else(|| format!("侧车在第 {pos} 行提前结束"))?;
    *pos += 1;
    tokenize_ref(line).map_err(|e| format!("第 {} 行: {e}", *pos))
}

fn expect_head(t: &[PTok<'_>], name: &str) -> Result<(), String> {
    match t.first() {
        Some(PTok::B(s)) if *s == name => Ok(()),
        Some(PTok::B(s)) => Err(format!("期望 `{name}` 行，实为 `{s}`")),
        Some(PTok::Q(s)) => Err(format!("期望 `{name}` 行，行首却是引号串 `{s:?}`")),
        None => Err(format!("空行：期望 `{name}` 行")),
    }
}

fn integer(t: Option<&PTok<'_>>, what: &str) -> Result<i64, String> {
    let s = t.ok_or_else(|| format!("{what} 缺值"))?.bare()?;
    s.parse::<i64>().map_err(|e| format!("{what} 不是整数 `{s}`: {e}"))
}

/// 规范原子的形状闸：引号串成对、转义合法、无裸 CR；**不重排也不改写**原子内部字节。
/// 字节游标直查（不 collect `Vec<char>`）：所有判定字节（`"` `\` CR 十六进制位）都是
/// ASCII，UTF-8 多字节序列的字节全部 ≥ 0x80、永不与之相等，故逐字节遍历与按
/// Unicode 标量遍历判定等价，切片也只落在 ASCII 边界上。
fn validate_atom(atom: &str) -> Result<(), String> {
    let b = atom.as_bytes();
    let mut i = 0usize;
    let mut in_quote = false;
    while i < b.len() {
        let c = b[i];
        if c == b'\r' {
            return Err("原子中出现裸 CR".to_string());
        }
        if in_quote {
            if c == b'\\' {
                let e = *b.get(i + 1).ok_or("原子引号串以反斜杠结尾")?;
                if !matches!(e, b'"' | b'\\' | b'n' | b'r' | b't' | b'u') {
                    return Err(format!("原子里未知转义 \\{}", e as char));
                }
                if e == b'u' {
                    let hexs = match b.get(i + 2..i + 6).map(|s| std::str::from_utf8(s)) {
                        Some(Ok(s)) => s,
                        _ => "",
                    };
                    if hexs.len() != 4 || u32::from_str_radix(hexs, 16).is_err() {
                        return Err(format!("原子里 \\u{hexs} 不是四位十六进制"));
                    }
                    i += 6;
                    continue;
                }
                i += 2;
                continue;
            }
            if c == b'"' {
                in_quote = false;
            }
        } else if c == b'"' {
            in_quote = true;
        }
        i += 1;
    }
    if in_quote {
        return Err("原子引号串未闭合".to_string());
    }
    Ok(())
}

/// 按空格切成词元；引号串解转义（`BootMetadata.kt:1016` 的 quote 方言）。
/// 公共口径保持 owned（`Tok::Q` 持解转义后的值），热路径走 [`tokenize_ref`]。
pub fn tokenize(line: &str) -> Result<Vec<Tok>, String> {
    let toks = tokenize_ref(line)?;
    let mut out = Vec::with_capacity(toks.len());
    for t in toks {
        out.push(match t {
            PTok::B(s) => Tok::B(s.to_string()),
            PTok::Q(inner) => Tok::Q(unescape(inner)?),
        });
    }
    Ok(out)
}

/// [`tokenize`] 的零拷贝核：字节游标扫描，词元全部借自行文本，**不做任何堆分配**。
///
/// 必须保证与首版「按 Unicode 标量遍历」判定等价：所有定界/判定字节（空格、`"`、`\`、
/// 十六进制位）都是 ASCII，而 UTF-8 多字节序列的每个字节都 ≥ 0x80、永不与之相等，
/// 所以逐字节扫描不会把中文/emoji 拆成假字符（首版按 byte 切踩过的坑，症状是侧车
/// 比原文长 87 B）；词元切片的起止都落在 ASCII 字节上，必是合法 UTF-8 边界。
/// 转义序列本身全是 ASCII，按字节取 4 位十六进制即可；转义合法性在扫描期校验
/// （错误口径与首版一致），转义值在消费点由 [`unescape`] / [`PTok::quoted`] 惰性解。
fn tokenize_ref(line: &str) -> Result<Vec<PTok<'_>>, String> {
    let b = line.as_bytes();
    let mut out = Vec::new();
    let mut i = 0usize;
    while i < b.len() {
        if b[i] == b' ' {
            i += 1;
            continue;
        }
        if b[i] == b'"' {
            i += 1;
            let start = i;
            let mut closed = false;
            while i < b.len() {
                let c = b[i];
                if c == b'"' {
                    closed = true;
                    break;
                }
                if c == b'\\' {
                    i += 1;
                    let e = *b.get(i).ok_or("引号串以反斜杠结尾")?;
                    match e {
                        b'"' | b'\\' | b'n' | b'r' | b't' => i += 1,
                        b'u' => {
                            i += 1;
                            if i + 4 > b.len() {
                                return Err("\\uXXXX 截尾".to_string());
                            }
                            let hexs = std::str::from_utf8(&b[i..i + 4])
                                .map_err(|_| "\\uXXXX 不是十六进制".to_string())?;
                            let code = u32::from_str_radix(hexs, 16)
                                .map_err(|_| format!("\\u{hexs} 不是十六进制"))?;
                            char::from_u32(code).ok_or_else(|| format!("\\u{hexs} 不是码点"))?;
                            i += 4;
                        }
                        other => return Err(format!("未知转义 \\{}", other as char)),
                    }
                    continue;
                }
                i += 1;
            }
            if !closed {
                return Err("引号串未闭合".to_string());
            }
            out.push(PTok::Q(&line[start..i]));
            i += 1;
        } else {
            let start = i;
            while i < b.len() && b[i] != b' ' {
                if b[i] == b'"' {
                    return Err("裸词元中混入引号".to_string());
                }
                i += 1;
            }
            out.push(PTok::B(&line[start..i]));
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn quote_dialect_matches_kotlin() {
        assert_eq!(quote("a\"b\\c\n\r\t\u{1}"), "\"a\\\"b\\\\c\\n\\r\\t\\u0001\"");
        let back = tokenize(&quote("a\"b\\c\n\r\t\u{1}")).unwrap();
        assert_eq!(back, vec![Tok::Q("a\"b\\c\n\r\t\u{1}".to_string())]);
    }

    #[test]
    fn optional_sections_omitted_when_empty() {
        let m = BootMetaModel::default();
        let text = encode(&m);
        assert!(text.ends_with("load-warnings 0\nend\n"));
        assert!(!text.contains("param-defaults "));
        assert!(!text.contains("method-types "));
    }
}
