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

impl Tok {
    fn render(&self) -> String {
        match self {
            Tok::Q(s) => quote(s),
            Tok::B(s) => s.clone(),
        }
    }
}

/// `function` 行（`BootMetadata.kt:850-872`）：尾部裸原子按原文保留（v3 浮点可选原子 +
/// 末尾 `position` 引号串），不把未知位解释掉。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FuncRow {
    pub index: i64,
    pub def_index: i64,
    pub key: String,
    pub name: String,
    pub tail: Vec<Tok>,
    pub position: String,
}

/// `BootMetadata` 的可生成形态；字段与 `BootMetadata.kt:143-180` 一一对齐。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BootMetaModel {
    pub format_version: i64,
    pub engine: String,
    pub program_sha256: Option<String>,
    /// 函数键 → (标签名 → pc)，写出按两层键 UTF-16 排序。
    pub labels: Vec<(String, Vec<(String, i64)>)>,
    pub files: Vec<(String, String)>,
    /// 数据节：`idx` + `datasec` 行余下的**规范表达式原子**（`("t" "x")` 这类引号紧贴括号，
    /// 不是空格分词；Kotlin `encodeExpr` 自己就是一整个记号，故按原子保序保管）。
    pub data_sections: Vec<(i64, String)>,
    pub functions: Vec<FuncRow>,
    pub global_dims: Vec<(String, i64, String)>,
    /// 私有变量记录：`private-dim` 之后的规范原子串（位字段/维数/默认值原样保留）。
    pub private_dims: Vec<String>,
    pub dim_config: i32,
    pub macros: Vec<(String, String)>,
    pub constants: Vec<(String, i64)>,
    pub str_constants: Vec<(String, String)>,
    /// `null` = 写出方没有告警通道 ⇒ 整段省略（Kotlin 的同名兼容通道）。
    pub warnings: Option<Vec<(String, i64, String)>>,
    pub param_defaults: Vec<(String, String)>,
    pub method_types: Vec<(String, String)>,
    /// `end` 之后的旁路块（`SignatureExport.encodeSection`）；空 = 不写。
    pub tail_after_end: String,
}

impl Default for BootMetaModel {
    fn default() -> Self {
        Self {
            format_version: 3,
            engine: String::new(),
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
            tail_after_end: String::new(),
        }
    }
}

/// 生成 `BootMetaWriter.text(metadata, programSha256)` 的字节：UTF-8、无 BOM、LF 结尾。
pub fn generate(model: &BootMetaModel, program_sha256: Option<&str>) -> Result<Vec<u8>, String> {
    let mut m = model.clone();
    m.program_sha256 = program_sha256.map(|s| s.to_string());
    let text = encode(&m);
    if text.contains('\r') {
        return Err("侧车文本出现裸 CR（`BootMetaWriter.kt:104` 明确拒绝）".to_string());
    }
    if !text.ends_with('\n') {
        return Err("侧车文本不以 LF 结尾（`BootMetaWriter.kt:105`）".to_string());
    }
    Ok(text.into_bytes())
}

/// 模型 → 文本（与 `BootMetaCodec.encode` 逐行同序）。
pub fn encode(m: &BootMetaModel) -> String {
    let mut out = String::with_capacity(1 << 16);
    push_line(&mut out, &[Tok::B("format-version".into()), Tok::B(m.format_version.to_string())]);
    push_line(&mut out, &[Tok::B("engine".into()), Tok::Q(m.engine.clone())]);
    push_line(
        &mut out,
        &[Tok::B("program-sha256".into()),
          match &m.program_sha256 {
              Some(s) => Tok::Q(s.clone()),
              None => Tok::B("-".into()),
          }],
    );

    push_line(&mut out, &[Tok::B("labels".into()), Tok::B(m.labels.len().to_string())]);
    let mut labels: Vec<&(String, Vec<(String, i64)>)> = m.labels.iter().collect();
    labels.sort_by(|a, b| cmp_utf16(&a.0, &b.0));
    for (key, table) in labels {
        let mut names: Vec<&(String, i64)> = table.iter().collect();
        names.sort_by(|a, b| cmp_utf16(&a.0, &b.0));
        let mut row = vec![Tok::B("labelset".into()), Tok::Q(key.clone()), Tok::B(table.len().to_string())];
        push_line(&mut out, &row);
        row.clear();
        for (name, pc) in names {
            row.extend([Tok::B("label".into()), Tok::Q(name.clone()), Tok::B(pc.to_string())]);
            push_line(&mut out, &row);
            row.clear();
        }
    }

    push_line(&mut out, &[Tok::B("files".into()), Tok::B(m.files.len().to_string())]);
    for (k, v) in sorted_pairs(&m.files) {
        push_line(&mut out, &[Tok::B("file".into()), Tok::Q(k.clone()), Tok::Q(v.clone())]);
    }

    push_line(&mut out, &[Tok::B("data-sections".into()), Tok::B(m.data_sections.len().to_string())]);
    let mut sections: Vec<&(i64, String)> = m.data_sections.iter().collect();
    sections.sort_by_key(|s| s.0);
    for (idx, atom) in sections {
        push_raw_line(&mut out, &format!("datasec {idx}"), atom);
    }

    let mut functions: Vec<&FuncRow> = m.functions.iter().collect();
    functions.sort_by_key(|f| f.index);
    push_line(&mut out, &[Tok::B("functions".into()), Tok::B(functions.len().to_string())]);
    for f in functions {
        let mut row = vec![
            Tok::B("function".into()),
            Tok::B(f.index.to_string()),
            Tok::B(f.def_index.to_string()),
            Tok::Q(f.key.clone()),
            Tok::Q(f.name.clone()),
        ];
        row.extend(f.tail.iter().cloned());
        row.push(Tok::Q(f.position.clone()));
        push_line(&mut out, &row);
    }

    push_line(&mut out, &[Tok::B("global-dims".into()), Tok::B(m.global_dims.len().to_string())]);
    for (file, line, raw) in &m.global_dims {
        push_line(&mut out, &[
            Tok::B("global-dim".into()), Tok::Q(file.clone()), Tok::B(line.to_string()), Tok::Q(raw.clone()),
        ]);
    }

    push_line(&mut out, &[Tok::B("private-dims".into()), Tok::B(m.private_dims.len().to_string())]);
    for atom in &m.private_dims {
        push_raw_line(&mut out, "private-dim", atom);
    }

    push_line(&mut out, &[Tok::B("dim-config".into()), Tok::B(m.dim_config.to_string())]);
    push_line(&mut out, &[Tok::B("macros".into()), Tok::B(m.macros.len().to_string())]);
    for (k, v) in sorted_pairs(&m.macros) {
        push_line(&mut out, &[Tok::B("macro".into()), Tok::Q(k.clone()), Tok::Q(v.clone())]);
    }
    push_line(&mut out, &[Tok::B("constants".into()), Tok::B(m.constants.len().to_string())]);
    for (k, v) in sorted_by_key(&m.constants, |p| &p.0) {
        push_line(&mut out, &[Tok::B("const".into()), Tok::Q(k.clone()), Tok::B(v.to_string())]);
    }
    push_line(&mut out, &[Tok::B("str-constants".into()), Tok::B(m.str_constants.len().to_string())]);
    for (k, v) in sorted_pairs(&m.str_constants) {
        push_line(&mut out, &[Tok::B("str-const".into()), Tok::Q(k.clone()), Tok::Q(v.clone())]);
    }
    if let Some(warnings) = &m.warnings {
        push_line(&mut out, &[Tok::B("load-warnings".into()), Tok::B(warnings.len().to_string())]);
        for (file, line, msg) in warnings {
            push_line(&mut out, &[
                Tok::B("load-warn".into()), Tok::Q(file.clone()), Tok::B(line.to_string()), Tok::Q(msg.clone()),
            ]);
        }
    }
    if !m.param_defaults.is_empty() {
        push_line(&mut out, &[
            Tok::B("param-defaults".into()), Tok::B(m.param_defaults.len().to_string()),
        ]);
        for (k, atom) in sorted_by_key(&m.param_defaults, |p| &p.0) {
            push_raw_line(&mut out, &format!("param-default {}", quote(k)), atom);
        }
    }
    if !m.method_types.is_empty() {
        push_line(&mut out, &[
            Tok::B("method-types".into()), Tok::B(m.method_types.len().to_string()),
        ]);
        for (k, v) in sorted_pairs(&m.method_types) {
            push_line(&mut out, &[Tok::B("method-type".into()), Tok::Q(k.clone()), Tok::B(v.clone())]);
        }
    }
    push_line(&mut out, &[Tok::B("end".into())]);
    out.push_str(&m.tail_after_end);
    out
}

fn sorted_pairs<'a>(pairs: &'a [(String, String)]) -> Vec<&'a (String, String)> {
    sorted_by_key(pairs, |p| &p.0)
}

fn sorted_by_key<'a, T, F: Fn(&T) -> &String>(items: &'a [T], key: F) -> Vec<&'a T> {
    let mut out: Vec<&T> = items.iter().collect();
    out.sort_by(|a, b| cmp_utf16(key(a), key(b)));
    out
}

/// 表达式规范原子行：前缀（关键字 + 数值/引号键）与原子之间恰一个空格，原子内部
/// `("t" "...")` 这类紧贴括号/引号的形态原样落回（Kotlin `encodeExpr` 的写法）。
fn push_raw_line(out: &mut String, prefix: &str, atom: &str) {
    out.push_str(prefix);
    out.push(' ');
    out.push_str(atom);
    out.push('\n');
}

fn push_line(out: &mut String, toks: &[Tok]) {
    for (i, t) in toks.iter().enumerate() {
        if i > 0 {
            out.push(' ');
        }
        out.push_str(&t.render());
    }
    out.push('\n');
}

/// `BootMetadata.kt:1016-1031` 的 `quote()`：JSON 风格转义 + 所有 C0 控制字符 `\uXXXX`。
pub fn quote(s: &str) -> String {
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
pub fn parse_text(text: &str) -> Result<BootMetaModel, String> {
    if !text.ends_with('\n') {
        return Err("program.meta 不以 LF 结尾".to_string());
    }
    if text.contains('\r') {
        return Err("program.meta 含裸 CR（写侧 `BootMetaWriter.kt:104` 拒绝）".to_string());
    }
    let mut lines: Vec<&str> = text[..text.len() - 1].split('\n').collect();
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
    m.engine = t.get(1).ok_or("engine 行缺值")?.quoted()?.into_owned();

    let t = next_tokens(&lines, &mut pos)?;
    expect_head(&t, "program-sha256")?;
    m.program_sha256 = match t.get(1) {
        Some(PTok::B(b)) if *b == "-" => None,
        Some(tok) => Some(tok.quoted()?.into_owned()),
        None => return Err("program-sha256 行缺值".to_string()),
    };

    let n = count_line(&mut lines, &mut pos, "labels")?;
    let mut seen_labelsets: HashSet<String> = HashSet::with_capacity(n);
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "labelset")?;
        let key = t.get(1).ok_or("labelset 缺键")?.quoted()?.into_owned();
        let cnt = integer(t.get(2), "labelset 计数")? as usize;
        if !seen_labelsets.insert(key.clone()) {
            return Err(format!("labelset 键重复: {key}"));
        }
        let mut table = Vec::with_capacity(cnt);
        for _ in 0..cnt {
            let row = next_tokens(&lines, &mut pos)?;
            expect_head(&row, "label")?;
            let name = row.get(1).ok_or("label 缺名")?.quoted()?.into_owned();
            let pc = integer(row.get(2), "label pc")?;
            if table.iter().any(|(n, _)| n == &name) {
                return Err(format!("label 重复: {name}"));
            }
            table.push((name, pc));
        }
        m.labels.push((key, table));
    }

    let n = count_line(&mut lines, &mut pos, "files")?;
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "file")?;
        let k = t.get(1).ok_or("file 缺键")?.quoted()?.into_owned();
        let v = t.get(2).ok_or("file 缺路径")?.quoted()?.into_owned();
        if m.files.iter().any(|(x, _)| x == &k) {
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
        m.data_sections.push((idx, atom.to_string()));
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
        let key = t[3].quoted()?.into_owned();
        let name = t[4].quoted()?.into_owned();
        let position = t.last().unwrap().quoted()?.into_owned();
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
            t.get(1).ok_or("global-dim 缺 file")?.quoted()?.into_owned(),
            integer(t.get(2), "global-dim line")?,
            t.get(3).ok_or("global-dim 缺 raw")?.quoted()?.into_owned(),
        ));
    }

    let n = count_line(&mut lines, &mut pos, "private-dims")?;
    for _ in 0..n {
        let line = next_raw(&lines, &mut pos)?;
        let rest = line
            .strip_prefix("private-dim ")
            .ok_or_else(|| format!("期望 `private-dim ...` 行，实为 `{line}`"))?;
        validate_atom(rest)?;
        m.private_dims.push(rest.to_string());
    }

    let t = next_tokens(&lines, &mut pos)?;
    expect_head(&t, "dim-config")?;
    m.dim_config = integer(t.get(1), "dim-config")? as i32;

    let n = count_line(&mut lines, &mut pos, "macros")?;
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "macro")?;
        m.macros.push((t.get(1).ok_or("macro 缺键")?.quoted()?.into_owned(),
                       t.get(2).ok_or("macro 缺值")?.quoted()?.into_owned()));
    }
    let n = count_line(&mut lines, &mut pos, "constants")?;
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "const")?;
        m.constants.push((t.get(1).ok_or("const 缺键")?.quoted()?.into_owned(),
                          integer(t.get(2), "const 值")?));
    }
    let n = count_line(&mut lines, &mut pos, "str-constants")?;
    for _ in 0..n {
        let t = next_tokens(&lines, &mut pos)?;
        expect_head(&t, "str-const")?;
        m.str_constants.push((t.get(1).ok_or("str-const 缺键")?.quoted()?.into_owned(),
                              t.get(2).ok_or("str-const 缺值")?.quoted()?.into_owned()));
    }

    // 可选段：出现则必完整；没有则保持 null / 空表（与 Kotlin 的 omit_when_empty 同口径）。
    if peek_head(&lines, pos) == Some("load-warnings") {
        let n = count_line(&mut lines, &mut pos, "load-warnings")?;
        let mut rows = Vec::with_capacity(n);
        for _ in 0..n {
            let t = next_tokens(&lines, &mut pos)?;
            expect_head(&t, "load-warn")?;
            rows.push((t.get(1).ok_or("load-warn 缺 file")?.quoted()?.into_owned(),
                       integer(t.get(2), "load-warn line")?,
                       t.get(3).ok_or("load-warn 缺 message")?.quoted()?.into_owned()));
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
            let key = tokens.first().ok_or("param-default 缺键")?.quoted()?.into_owned();
            validate_atom(atom)?;
            m.param_defaults.push((key, atom.to_string()));
        }
    }
    if peek_head(&lines, pos) == Some("method-types") {
        let n = count_line(&mut lines, &mut pos, "method-types")?;
        for _ in 0..n {
            let t = next_tokens(&lines, &mut pos)?;
            expect_head(&t, "method-type")?;
            m.method_types.push((t.get(1).ok_or("method-type 缺键")?.quoted()?.into_owned(),
                                 t.get(2).ok_or("method-type 缺类型")?.bare()?.to_string()));
        }
    }

    let t = next_tokens(&lines, &mut pos)?;
    expect_head(&t, "end")?;
    if t.len() != 1 {
        return Err("end 行带载荷（`BootMetaCodec` 读侧同样判死）".to_string());
    }
    m.tail_after_end = lines[pos..].join("\n");
    if !m.tail_after_end.is_empty() {
        m.tail_after_end.push('\n');
    }
    Ok(m)
}

/// 从既有侧车字节载回模型（native 装配腿的输入）。
pub fn parse_bytes(bytes: &[u8]) -> Result<BootMetaModel, String> {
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
