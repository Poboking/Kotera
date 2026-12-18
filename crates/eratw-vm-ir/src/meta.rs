//! `program.meta`（BootMetadata 文本侧车，format-version 3）只读解码。
//!
//! 格式与 `loader/BootMetadata.kt`（记录一览 KDoc / `encode`）同源：逐行 text，
//! 字符串为 `"..."`（转义 `\" \\ \n \r \t \uXXXX`），整数裸写。段序固定，可选段
//! （`str-constants` / `load-warnings` / `param-defaults` / `method-types`）可缺省；
//! `end` 之后的 `signatures N` + N 行 `signature ...` 为旁路签名块，原样保留。
//!
//! M0 只解码内核/装载需要的字段结构；表达式记号（`data-sections` groups、
//! `param-defaults` 载荷）按原始文本保留，留给后续 oracle 对拍再细分。

#[derive(Debug, Clone, PartialEq, Default)]
pub struct BootMeta {
    pub format_version: u32,
    pub engine: String,
    pub program_sha256: Option<String>,
    pub labels: Vec<LabelSet>,
    pub files: Vec<(String, String)>,
    pub data_sections: Vec<(u32, String)>,
    pub functions: Vec<FunctionMeta>,
    pub global_dims: Vec<GlobalDim>,
    pub private_dims: Vec<PrivateDim>,
    pub dim_parse_config: DimParseConfig,
    pub load_warnings: Option<Vec<LoadWarning>>,
    /// `(FuncKey, 原始载荷文本)`（形参默认值；M0 不做表达式记号解析）。
    pub param_defaults: Vec<(String, String)>,
    /// `(FuncKey, 返回类型 I/S/U)`。
    pub method_types: Vec<(String, u8)>,
    /// `end` 之后的签名旁路块行（原样，含 `signature ...` 行，不含 `signatures N` 段头）。
    pub signatures: Vec<String>,
    /// 未识别但被保留的行（向后兼容用；正常 v3 产出为空）。
    pub unresolved: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct LabelSet {
    pub key: String,
    pub labels: Vec<(String, i32)>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct FunctionMeta {
    pub index: u32,
    pub def_index: u32,
    pub key: String,
    pub name: String,
    pub flags: u32,
    pub arg_int_count: u32,
    pub arg_str_count: u32,
    pub local_size: u32,
    pub locals_size: u32,
    pub float_local_size: Option<u32>,
    pub returns_float: Option<bool>,
    pub position: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct GlobalDim {
    pub file: String,
    pub line: i32,
    pub raw: String,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct PrivateDimSpec {
    pub is_str: bool,
    pub is_const: bool,
    pub is_ref: bool,
    pub is_global: bool,
    pub is_savedata: bool,
    pub is_chara_data: bool,
    pub is_static: bool,
    pub is_private: bool,
    pub is_float: bool,
    /// `None` = 标量（`-`）；`Some(vec![])` = 空维列表（保守保留）。
    pub dims: Option<Vec<i64>>,
    pub defaults_int: Option<Vec<i64>>,
    pub defaults_str: Option<Vec<String>>,
    pub defaults_float: Option<f64>,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct PrivateDim {
    pub function_key: String,
    pub name: String,
    pub spec: PrivateDimSpec,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct DimParseConfig {
    pub system_save_in_binary: bool,
    pub macros: Vec<(String, String)>,
    pub int_constants: Vec<(String, i64)>,
    pub str_constants: Vec<(String, String)>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct LoadWarning {
    pub file: String,
    pub line: i32,
    pub message: String,
}

/// 解码 `.meta` 文本。失败 = 明文错误串（调用方包 `LoadError::Meta`）。
pub fn decode(text: &str) -> Result<BootMeta, String> {
    // 容忍 BOM（产生器不写，但宿主拷贝可能带）。
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    let mut lines = text.lines().enumerate().peekable();
    let mut m = BootMeta::default();

    // ---- 头部三行（强制） ----
    let (ln, line) = lines.next().ok_or("meta 为空")?;
    let kw = must_kw(ln, line, "format-version")?;
    m.format_version = parse_u32(kw, ln)?;
    if m.format_version != 3 {
        return Err(format!("第 {ln} 行：format-version {}（仅支持 3）", m.format_version));
    }
    let (ln, line) = lines.peek().copied().ok_or("meta 缺 engine 行")?;
    let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
    if k != "engine" {
        return Err(format!("第 {ln} 行：期望 engine，实际 {k}"));
    }
    lines.next();
    m.engine = parse_single_quoted(rest, ln)?;
    let (ln, line) = lines.peek().copied().ok_or("meta 缺 program-sha256 行")?;
    let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
    if k != "program-sha256" {
        return Err(format!("第 {ln} 行：期望 program-sha256，实际 {k}"));
    }
    lines.next();
    let sha = rest.trim();
    m.program_sha256 = if sha == "-" {
        None
    } else {
        let toks = tokenize_line(rest, ln)?;
        match toks.as_slice() {
            [Tok::Str(s)] if s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()) => {
                Some(s.clone())
            }
            _ => return Err(format!("第 {ln} 行：program-sha256 不是 64 位十六进制串或 -")),
        }
    };

    // ---- labels ----
    let n = expect_count(&mut lines, "labels")?;
    for _ in 0..n {
        let (ln, line) = next_nonempty(&mut lines)?;
        let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
        if k != "labelset" {
            return Err(format!("第 {ln} 行：期望 labelset，实际 {k}"));
        }
        let toks = tokenize_line(rest, ln)?;
        let (key, l) = match toks.as_slice() {
            [Tok::Str(key), Tok::Bare(num)] => (key.clone(), parse_u32(num, ln)?),
            _ => return Err(format!("第 {ln} 行 labelset 形状非法")),
        };
        let mut set = LabelSet { key, labels: Vec::with_capacity(l.min(1 << 20) as usize) };
        for _ in 0..l {
            let (ln, line) = next_nonempty(&mut lines)?;
            let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
            if k != "label" {
                return Err(format!("第 {ln} 行：期望 label，实际 {k}"));
            }
            let toks = tokenize_line(rest, ln)?;
            match toks.as_slice() {
                [Tok::Str(name), Tok::Bare(pc)] => {
                    set.labels.push((name.clone(), parse_i32(pc, ln)?))
                }
                _ => return Err(format!("第 {ln} 行 label 形状非法")),
            }
        }
        m.labels.push(set);
    }

    // ---- files ----
    let n = expect_count(&mut lines, "files")?;
    for _ in 0..n {
        let (ln, line) = next_nonempty(&mut lines)?;
        let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
        if k != "file" {
            return Err(format!("第 {ln} 行：期望 file，实际 {k}"));
        }
        match tokenize_line(rest, ln)?.as_slice() {
            [Tok::Str(a), Tok::Str(b)] => m.files.push((a.clone(), b.clone())),
            _ => return Err(format!("第 {ln} 行 file 形状非法")),
        }
    }

    // ---- data-sections ----
    let n = expect_count(&mut lines, "data-sections")?;
    for _ in 0..n {
        let (ln, line) = next_nonempty(&mut lines)?;
        let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
        if k != "datasec" {
            return Err(format!("第 {ln} 行：期望 datasec，实际 {k}"));
        }
        let mut toks = tokenize_line(rest, ln)?;
        if toks.is_empty() {
            return Err(format!("第 {ln} 行 datasec 载荷为空"));
        }
        let idx = match &toks[0] {
            Tok::Bare(s) => parse_u32(s, ln)?,
            _ => return Err(format!("第 {ln} 行 datasec 下标非整数")),
        };
        toks.remove(0);
        m.data_sections.push((idx, render_tokens(&toks)));
    }

    // ---- functions ----
    let n = expect_count(&mut lines, "functions")?;
    for _ in 0..n {
        let (ln, line) = next_nonempty(&mut lines)?;
        let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
        if k != "function" {
            return Err(format!("第 {ln} 行：期望 function，实际 {k}"));
        }
        m.functions.push(parse_function(&tokenize_line(rest, ln)?, ln)?);
    }

    // ---- global-dims ----
    let n = expect_count(&mut lines, "global-dims")?;
    for _ in 0..n {
        let (ln, line) = next_nonempty(&mut lines)?;
        let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
        if k != "global-dim" {
            return Err(format!("第 {ln} 行：期望 global-dim，实际 {k}"));
        }
        match tokenize_line(rest, ln)?.as_slice() {
            [Tok::Str(file), Tok::Bare(line_no), Tok::Str(raw)] => m.global_dims.push(GlobalDim {
                file: file.clone(),
                line: parse_i32(line_no, ln)?,
                raw: raw.clone(),
            }),
            _ => return Err(format!("第 {ln} 行 global-dim 形状非法")),
        }
    }

    // ---- private-dims ----
    let n = expect_count(&mut lines, "private-dims")?;
    for _ in 0..n {
        let (ln, line) = next_nonempty(&mut lines)?;
        let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
        if k != "private-dim" {
            return Err(format!("第 {ln} 行：期望 private-dim，实际 {k}"));
        }
        m.private_dims.push(parse_private_dim(&tokenize_line(rest, ln)?, ln)?);
    }

    // ---- dim-config ----
    let (ln, line) = next_nonempty(&mut lines)?;
    let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
    if k != "dim-config" {
        return Err(format!("第 {ln} 行：期望 dim-config，实际 {k}"));
    }
    m.dim_parse_config.system_save_in_binary = parse_bit(rest.trim(), ln)?;

    // ---- macros / constants ----
    let n = expect_count(&mut lines, "macros")?;
    for _ in 0..n {
        let (ln, line) = next_nonempty(&mut lines)?;
        let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
        if k != "macro" {
            return Err(format!("第 {ln} 行：期望 macro，实际 {k}"));
        }
        match tokenize_line(rest, ln)?.as_slice() {
            [Tok::Str(a), Tok::Str(b)] => m.dim_parse_config.macros.push((a.clone(), b.clone())),
            _ => return Err(format!("第 {ln} 行 macro 形状非法")),
        }
    }
    let n = expect_count(&mut lines, "constants")?;
    for _ in 0..n {
        let (ln, line) = next_nonempty(&mut lines)?;
        let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
        if k != "const" {
            return Err(format!("第 {ln} 行：期望 const，实际 {k}"));
        }
        match tokenize_line(rest, ln)?.as_slice() {
            [Tok::Str(name), Tok::Bare(v)] => {
                let v = v.parse::<i64>().map_err(|_| format!("第 {ln} 行 const 值非 i64"))?;
                m.dim_parse_config.int_constants.push((name.clone(), v));
            }
            _ => return Err(format!("第 {ln} 行 const 形状非法")),
        }
    }

    // ---- 可选段：str-constants / load-warnings / param-defaults / method-types ----
    if peek_kw(&mut lines, "str-constants") {
        let n = expect_count(&mut lines, "str-constants")?;
        for _ in 0..n {
            let (ln, line) = next_nonempty(&mut lines)?;
            let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
            if k != "str-const" {
                return Err(format!("第 {ln} 行：期望 str-const，实际 {k}"));
            }
            match tokenize_line(rest, ln)?.as_slice() {
                [Tok::Str(a), Tok::Str(b)] => {
                    m.dim_parse_config.str_constants.push((a.clone(), b.clone()))
                }
                _ => return Err(format!("第 {ln} 行 str-const 形状非法")),
            }
        }
    }
    if peek_kw(&mut lines, "load-warnings") {
        let n = expect_count(&mut lines, "load-warnings")?;
        let mut ws = Vec::with_capacity(n.min(1 << 20) as usize);
        for _ in 0..n {
            let (ln, line) = next_nonempty(&mut lines)?;
            let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
            if k != "load-warn" {
                return Err(format!("第 {ln} 行：期望 load-warn，实际 {k}"));
            }
            match tokenize_line(rest, ln)?.as_slice() {
                [Tok::Str(file), Tok::Bare(line_no), Tok::Str(msg)] => ws.push(LoadWarning {
                    file: file.clone(),
                    line: parse_i32(line_no, ln)?,
                    message: msg.clone(),
                }),
                _ => return Err(format!("第 {ln} 行 load-warn 形状非法")),
            }
        }
        m.load_warnings = Some(ws);
    }
    if peek_kw(&mut lines, "param-defaults") {
        let n = expect_count(&mut lines, "param-defaults")?;
        for _ in 0..n {
            let (ln, line) = next_nonempty(&mut lines)?;
            let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
            if k != "param-default" {
                return Err(format!("第 {ln} 行：期望 param-default，实际 {k}"));
            }
            let toks = tokenize_line(rest, ln)?;
            let key = match toks.first() {
                Some(Tok::Str(s)) => s.clone(),
                _ => return Err(format!("第 {ln} 行 param-default 缺函数键")),
            };
            let payload = render_tokens(&toks[1..]);
            m.param_defaults.push((key, payload));
        }
    }
    if peek_kw(&mut lines, "method-types") {
        let n = expect_count(&mut lines, "method-types")?;
        for _ in 0..n {
            let (ln, line) = next_nonempty(&mut lines)?;
            let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
            if k != "method-type" {
                return Err(format!("第 {ln} 行：期望 method-type，实际 {k}"));
            }
            match tokenize_line(rest, ln)?.as_slice() {
                [Tok::Str(key), Tok::Bare(t)] if t.len() == 1 => {
                    let c = t.as_bytes()[0];
                    if !matches!(c, b'I' | b'S' | b'U') {
                        return Err(format!("第 {ln} 行 method-type 类型 {t} 不是 I/S/U"));
                    }
                    m.method_types.push((key.clone(), c));
                }
                _ => return Err(format!("第 {ln} 行 method-type 形状非法")),
            }
        }
    }

    // ---- end（允许未知的尾部纯文本行仅当以 `end` 结束） ----
    match lines.next() {
        Some((_ln, line)) if line.trim() == "end" => {}
        Some((ln, line)) => {
            return Err(format!("第 {ln} 行：期望 end，实际 {line:?}"));
        }
        None => return Err("meta 缺 end 行".to_string()),
    }

    // ---- 旁路签名块（`signatures N` + N 行 `signature ...`） ----
    if let Some((ln, line)) = lines.peek().copied() {
        if let Some((k, rest)) = split_kw(line) {
            if k == "signatures" {
                lines.next();
                let n = parse_u32(rest.trim(), ln)?;
                for _ in 0..n {
                    match lines.next() {
                        Some((ln, line)) => {
                            if !line.starts_with("signature ") && !line.starts_with("signature\t") {
                                return Err(format!("第 {ln} 行：期望 signature 行"));
                            }
                            m.signatures.push(line.to_string());
                        }
                        None => return Err(format!("签名块声明 {n} 行，实际不足")),
                    }
                }
            }
        }
    }
    for (ln, line) in lines {
        if line.trim().is_empty() {
            continue;
        }
        return Err(format!("第 {ln} 行：end 之后出现未预期内容 {line:?}"));
    }
    Ok(m)
}

// ---------------------------------------------------------------------------

fn must_kw<'a>(ln: usize, line: &'a str, want: &str) -> Result<&'a str, String> {
    let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
    if k != want {
        return Err(format!("第 {ln} 行：期望 {want}，实际 {k}"));
    }
    Ok(rest.trim())
}

fn split_kw(line: &str) -> Option<(&str, &str)> {
    let line = line.trim_start();
    let end = line.find(|c: char| c == ' ' || c == '\t').unwrap_or(line.len());
    if end == 0 {
        return None;
    }
    Some((&line[..end], &line[end..]))
}

fn peek_kw<'a, I: Iterator<Item = (usize, &'a str)>>(
    lines: &mut std::iter::Peekable<I>,
    want: &str,
) -> bool {
    matches!(lines.peek(), Some((_, line)) if split_kw(line).map(|(k, _)| k == want).unwrap_or(false))
}

type Lines<'a> = std::iter::Peekable<std::iter::Enumerate<std::str::Lines<'a>>>;

fn next_nonempty<'a>(lines: &mut Lines<'a>) -> Result<(usize, &'a str), String> {
    for (ln, line) in lines.by_ref() {
        if line.trim().is_empty() {
            continue;
        }
        return Ok((ln, line));
    }
    Err("meta 意外结束".to_string())
}

fn expect_count<'a>(lines: &mut Lines<'a>, kw: &str) -> Result<u32, String> {
    let (ln, line) = next_nonempty(lines)?;
    let (k, rest) = split_kw(line).ok_or_else(|| format!("第 {ln} 行语法错"))?;
    if k != kw {
        return Err(format!("第 {ln} 行：期望 {kw}，实际 {k}"));
    }
    parse_u32(rest.trim(), ln)
}

fn parse_u32(s: &str, ln: usize) -> Result<u32, String> {
    s.parse::<u32>().map_err(|_| format!("第 {ln} 行：{s:?} 不是 u32"))
}

fn parse_i32(s: &str, ln: usize) -> Result<i32, String> {
    s.parse::<i32>().map_err(|_| format!("第 {ln} 行：{s:?} 不是 i32"))
}

fn parse_bit(s: &str, ln: usize) -> Result<bool, String> {
    match s {
        "0" => Ok(false),
        "1" => Ok(true),
        _ => Err(format!("第 {ln} 行：位字段 {s:?} 不是 0/1")),
    }
}

fn parse_single_quoted(rest: &str, ln: usize) -> Result<String, String> {
    match tokenize_line(rest, ln)?.as_slice() {
        [Tok::Str(s)] => Ok(s.clone()),
        _ => Err(format!("第 {ln} 行：期望单个引号串")),
    }
}

fn parse_function(toks: &[Tok], ln: usize) -> Result<FunctionMeta, String> {
    let bad = || format!("第 {ln} 行 function 形状非法");
    fn bare(t: &Tok) -> Option<&str> {
        if let Tok::Bare(s) = t {
            Some(s)
        } else {
            None
        }
    }
    fn str_tok(t: &Tok) -> Option<&str> {
        if let Tok::Str(s) = t {
            Some(s)
        } else {
            None
        }
    }
    // index defIndex "key" "name" flags argInt argStr localSize localsSize
    // [floatLocalSize [returnsFloat]] "position"
    if toks.len() < 10 {
        return Err(bad());
    }
    let pos = str_tok(toks.last().unwrap()).ok_or_else(bad)?.to_string();
    let mid = &toks[..toks.len() - 1];
    let index = parse_u32(bare(&mid[0]).ok_or_else(bad)?, ln)?;
    let def_index = parse_u32(bare(&mid[1]).ok_or_else(bad)?, ln)?;
    let key = str_tok(&mid[2]).ok_or_else(bad)?.to_string();
    let name = str_tok(&mid[3]).ok_or_else(bad)?.to_string();
    let flags = parse_u32(bare(&mid[4]).ok_or_else(bad)?, ln)?;
    let arg_int_count = parse_u32(bare(&mid[5]).ok_or_else(bad)?, ln)?;
    let arg_str_count = parse_u32(bare(&mid[6]).ok_or_else(bad)?, ln)?;
    let local_size = parse_u32(bare(&mid[7]).ok_or_else(bad)?, ln)?;
    let locals_size = parse_u32(bare(&mid[8]).ok_or_else(bad)?, ln)?;
    let extras = &mid[9..];
    let (float_local_size, returns_float) = match extras.len() {
        0 => (None, None),
        1 => (Some(parse_u32(bare(&extras[0]).ok_or_else(bad)?, ln)?), None),
        2 => {
            let fls = parse_u32(bare(&extras[0]).ok_or_else(bad)?, ln)?;
            let rf = parse_bit(bare(&extras[1]).ok_or_else(bad)?, ln)?;
            (Some(fls), Some(rf))
        }
        _ => return Err(bad()),
    };
    Ok(FunctionMeta {
        index,
        def_index,
        key,
        name,
        flags,
        arg_int_count,
        arg_str_count,
        local_size,
        locals_size,
        float_local_size,
        returns_float,
        position: pos,
    })
}

fn parse_private_dim(toks: &[Tok], ln: usize) -> Result<PrivateDim, String> {
    let bad = || format!("第 {ln} 行 private-dim 形状非法");
    // "funcKey" "name" b b b b b b b b b dims defaultsInt defaultsStr [defaultsFloat]
    if toks.len() < 14 {
        return Err(bad());
    }
    let function_key = match &toks[0] {
        Tok::Str(s) => s.clone(),
        _ => return Err(bad()),
    };
    let name = match &toks[1] {
        Tok::Str(s) => s.clone(),
        _ => return Err(bad()),
    };
    let bit_at = |i: usize| -> Result<bool, String> {
        match &toks[i] {
            Tok::Bare(s) => parse_bit(s, ln),
            _ => Err(bad()),
        }
    };
    let is_str = bit_at(2)?;
    let is_const = bit_at(3)?;
    let is_ref = bit_at(4)?;
    let is_global = bit_at(5)?;
    let is_savedata = bit_at(6)?;
    let is_chara_data = bit_at(7)?;
    let is_static = bit_at(8)?;
    let is_private = bit_at(9)?;
    let is_float = bit_at(10)?;
    let dims = match &toks[11] {
        Tok::Bare(s) if s == "-" => None,
        Tok::Bare(csv) => {
            let mut v = Vec::new();
            for p in csv.split(',') {
                v.push(p.trim().parse::<i64>().map_err(|_| bad())?);
            }
            Some(v)
        }
        _ => return Err(bad()),
    };
    let defaults_int = match &toks[12] {
        Tok::Bare(s) if s == "-" => None,
        Tok::Str(s) if s.is_empty() => Some(Vec::new()),
        Tok::Bare(csv) => {
            let mut v = Vec::new();
            for p in csv.split(',') {
                v.push(p.trim().parse::<i64>().map_err(|_| bad())?);
            }
            Some(v)
        }
        _ => return Err(bad()),
    };
    // defaultsStr: `-` | `(...)` 引号串列表。tokenize 会产出 `(` `"a"` ... `)`，聚合。
    let mut i = 13;
    let defaults_str = match &toks[i] {
        Tok::Bare(s) if s == "-" => {
            i += 1;
            None
        }
        Tok::ParenOpen => {
            i += 1;
            let mut v = Vec::new();
            loop {
                match toks.get(i) {
                    Some(Tok::ParenClose) => {
                        i += 1;
                        break;
                    }
                    Some(Tok::Str(s)) => {
                        v.push(s.clone());
                        i += 1;
                    }
                    _ => return Err(bad()),
                }
            }
            Some(v)
        }
        _ => return Err(bad()),
    };
    let defaults_float = match toks.get(i) {
        None => None,
        Some(Tok::Bare(s)) => {
            i += 1;
            Some(s.parse::<f64>().map_err(|_| bad())?)
        }
        _ => return Err(bad()),
    };
    if i != toks.len() {
        return Err(bad());
    }
    Ok(PrivateDim {
        function_key,
        name,
        spec: PrivateDimSpec {
            is_str,
            is_const,
            is_ref,
            is_global,
            is_savedata,
            is_chara_data,
            is_static,
            is_private,
            is_float,
            dims,
            defaults_int,
            defaults_str,
            defaults_float,
        },
    })
}

// ---------------------------------------------------------------------------
// 词法：引号串 / 裸记号 / 括号

#[derive(Debug, Clone, PartialEq, Eq)]
enum Tok {
    Str(String),
    Bare(String),
    ParenOpen,
    ParenClose,
}

fn tokenize_line(s: &str, ln: usize) -> Result<Vec<Tok>, String> {
    let mut out = Vec::new();
    let chars: Vec<char> = s.chars().collect();
    let mut i = 0usize;
    while i < chars.len() {
        let c = chars[i];
        if c == ' ' || c == '\t' || c == '\r' {
            i += 1;
            continue;
        }
        match c {
            '(' => {
                out.push(Tok::ParenOpen);
                i += 1;
            }
            ')' => {
                out.push(Tok::ParenClose);
                i += 1;
            }
            '"' => {
                i += 1;
                let mut buf = String::new();
                loop {
                    if i >= chars.len() {
                        return Err(format!("第 {ln} 行：引号串未闭合"));
                    }
                    let ch = chars[i];
                    if ch == '"' {
                        i += 1;
                        break;
                    }
                    if ch == '\\' {
                        i += 1;
                        let esc = *chars.get(i).ok_or_else(|| format!("第 {ln} 行：转义截断"))?;
                        match esc {
                            '"' => buf.push('"'),
                            '\\' => buf.push('\\'),
                            'n' => buf.push('\n'),
                            'r' => buf.push('\r'),
                            't' => buf.push('\t'),
                            'u' => {
                                if i + 4 >= chars.len() {
                                    return Err(format!("第 {ln} 行：\\u 转义截断"));
                                }
                                let hex: String = chars[i + 1..i + 5].iter().collect();
                                let v = u32::from_str_radix(&hex, 16)
                                    .map_err(|_| format!("第 {ln} 行：\\u{hex} 不是十六进制"))?;
                                let ch2 = char::from_u32(v)
                                    .ok_or_else(|| format!("第 {ln} 行：\\u{hex} 不是合法码点"))?;
                                buf.push(ch2);
                                i += 4;
                            }
                            other => return Err(format!("第 {ln} 行：未知转义 \\{other}")),
                        }
                        i += 1;
                    } else {
                        buf.push(ch);
                        i += 1;
                    }
                }
                out.push(Tok::Str(buf));
            }
            _ => {
                let start = i;
                while i < chars.len()
                    && !matches!(chars[i], ' ' | '\t' | '\r' | '(' | ')')
                {
                    i += 1;
                }
                out.push(Tok::Bare(chars[start..i].iter().collect()));
            }
        }
    }
    Ok(out)
}

fn render_tokens(toks: &[Tok]) -> String {
    let mut s = String::new();
    for (i, t) in toks.iter().enumerate() {
        if i > 0 {
            s.push(' ');
        }
        match t {
            Tok::Str(v) => {
                s.push('"');
                for c in v.chars() {
                    match c {
                        '"' => s.push_str("\\\""),
                        '\\' => s.push_str("\\\\"),
                        '\n' => s.push_str("\\n"),
                        '\r' => s.push_str("\\r"),
                        '\t' => s.push_str("\\t"),
                        c => s.push(c),
                    }
                }
                s.push('"');
            }
            Tok::Bare(v) => s.push_str(v),
            Tok::ParenOpen => s.push('('),
            Tok::ParenClose => s.push(')'),
        }
    }
    s
}
