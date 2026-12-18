//! `program.meta` 侧车（BootMetadata 文本模型）的原生解析内核（热点 H10）。
//!
//! 语义真源仍是 Kotlin `core-vm/.../loader/BootMetadata.kt` 的 `BootMetaCodec`：
//! 本模块只负责把同一份 UTF-8 文本解析成「字符串池 + 扁平整型表」，由 Kotlin 侧装配成
//! 同值的 `BootMetadata` 对象图。任何与真源可能分叉的形态（`.meta` 非严格 UTF-8、版本号
//! 非 v3、任何字段非法、未知/多余记号和内容、重复键、计数不符、尾部旁路块不合规等）一律
//! 返回 `Err`，由调用方回退 Kotlin 原路径以保留逐字相同的错误文案与校验口径。
//!
//! 表达式节点（含 form 的 part / conversion）在这里统一成一张只增节点表：子节点先分配，
//! 父节点后分配，`child_off/child_cnt` 指向全局 `children` 区间（`-1` = 空位，仅 call 实参）。
//! Kotlin 侧按节点表下标升序装配即可，不需要递归。

use std::borrow::Cow;
use std::collections::{HashMap, HashSet};

/// 表达式节点标签（与 Kotlin `NativeBootMetaBridge` 的常量逐位一致）。
pub const NODE_INT: i32 = 0;
pub const NODE_FLOAT: i32 = 1;
pub const NODE_STR: i32 = 2;
pub const NODE_NULL: i32 = 3;
pub const NODE_VAR: i32 = 4;
pub const NODE_KIDX: i32 = 5;
pub const NODE_CALL: i32 = 6;
pub const NODE_UNARY: i32 = 7;
pub const NODE_UNARYA: i32 = 8;
pub const NODE_BINARY: i32 = 9;
pub const NODE_TERN: i32 = 10;
pub const NODE_FORM: i32 = 11;
pub const NODE_PART_TEXT: i32 = 12;
pub const NODE_PART_EMB: i32 = 13;
pub const NODE_CONV_CURLY: i32 = 14;
pub const NODE_CONV_PERCENT: i32 = 15;
pub const NODE_CONV_YENAT: i32 = 16;

/// 表达式/列表嵌套深度上限（只作为防炸栈闸；比 Kotlin 更严格时走回退，结果仍一致）。
const MAX_DEPTH: usize = 200;

/// 原生解析产物：`strings` 是去重后的全部字符串，其余各表只存下标。
pub struct MetaResult {
    pub strings: Vec<Box<str>>,
    /// [engineTagId, shaId(-1=null), systemSaveInBinary(0/1), loadWarningsPresent(0/1)]
    pub header: Vec<i32>,
    pub label_set_keys: Vec<i32>,
    pub label_set_off: Vec<i32>,
    pub label_names: Vec<i32>,
    pub label_pcs: Vec<i32>,
    pub file_keys: Vec<i32>,
    pub file_values: Vec<i32>,
    pub datasec_idx: Vec<i32>,
    pub datasec_group_off: Vec<i32>,
    pub group_expr_off: Vec<i32>,
    pub group_expr_ids: Vec<i32>,
    pub node_tag: Vec<i32>,
    pub node_line: Vec<i32>,
    pub node_col: Vec<i32>,
    pub node_ival: Vec<i64>,
    pub node_str1: Vec<i32>,
    pub node_str2: Vec<i32>,
    pub node_aux: Vec<i32>,
    pub node_child_off: Vec<i32>,
    pub node_child_cnt: Vec<i32>,
    pub children: Vec<i32>,
    /// 每条 12 个 i32：index, defIndex, keyId, nameId, flags, argInt, argStr,
    /// localSize, localsSize, floatLocalSize, returnsFloat(0/1), positionId。
    pub functions: Vec<i32>,
    /// 每条 3 个 i32：fileId, line, rawId。
    pub global_dims: Vec<i32>,
    /// 每条 12 个 i32：funcKeyId, nameId, flags, dimsOff, dimsLen, defIntKind, defIntOff,
    /// defIntLen, defStrKind, defStrOff, defStrLen, defFloatKind。
    pub private_dims: Vec<i32>,
    pub private_dims_dims: Vec<i32>,
    pub private_def_ints: Vec<i64>,
    pub private_def_str_ids: Vec<i32>,
    pub private_def_float_bits: Vec<i64>,
    pub macro_keys: Vec<i32>,
    pub macro_values: Vec<i32>,
    pub const_keys: Vec<i32>,
    pub const_values: Vec<i64>,
    pub str_const_keys: Vec<i32>,
    pub str_const_values: Vec<i32>,
    pub load_warn_file: Vec<i32>,
    pub load_warn_line: Vec<i32>,
    pub load_warn_msg: Vec<i32>,
    pub param_keys: Vec<i32>,
    pub param_arg_off: Vec<i32>,
    pub param_arg_nodes: Vec<i32>,
    pub method_keys: Vec<i32>,
    pub method_codes: Vec<i32>,
}

impl MetaResult {
    fn new() -> Self {
        Self {
            strings: Vec::new(),
            header: Vec::with_capacity(4),
            label_set_keys: Vec::new(),
            label_set_off: Vec::new(),
            label_names: Vec::new(),
            label_pcs: Vec::new(),
            file_keys: Vec::new(),
            file_values: Vec::new(),
            datasec_idx: Vec::new(),
            datasec_group_off: Vec::new(),
            group_expr_off: Vec::new(),
            group_expr_ids: Vec::new(),
            node_tag: Vec::new(),
            node_line: Vec::new(),
            node_col: Vec::new(),
            node_ival: Vec::new(),
            node_str1: Vec::new(),
            node_str2: Vec::new(),
            node_aux: Vec::new(),
            node_child_off: Vec::new(),
            node_child_cnt: Vec::new(),
            children: Vec::new(),
            functions: Vec::new(),
            global_dims: Vec::new(),
            private_dims: Vec::new(),
            private_dims_dims: Vec::new(),
            private_def_ints: Vec::new(),
            private_def_str_ids: Vec::new(),
            private_def_float_bits: Vec::new(),
            macro_keys: Vec::new(),
            macro_values: Vec::new(),
            const_keys: Vec::new(),
            const_values: Vec::new(),
            str_const_keys: Vec::new(),
            str_const_values: Vec::new(),
            load_warn_file: Vec::new(),
            load_warn_line: Vec::new(),
            load_warn_msg: Vec::new(),
            param_keys: Vec::new(),
            param_arg_off: Vec::new(),
            param_arg_nodes: Vec::new(),
            method_keys: Vec::new(),
            method_codes: Vec::new(),
        }
    }
}

/// 字符串驻留池：内容相同的串共用一个下标，保证 Java 侧同内容只建一个 `String` 实例
/// （与 Kotlin 读侧 keyPool/pathPool 的实例共享口径一致，且覆盖 labels/files/functions 三段）。
struct Pool {
    strings: Vec<Box<str>>,
    index: HashMap<u128, u32>,
}

fn hash_str(s: &str) -> u128 {
    let mut h1: u64 = 0xcbf2_9ce4_8422_2325;
    let mut h2: u64 = 0x9e37_79b9_7f4a_7c15;
    for &b in s.as_bytes() {
        h1 ^= b as u64;
        h1 = h1.wrapping_mul(0x0000_0100_0000_01b3);
        h2 = h2.wrapping_mul(0x0000_0100_0000_01b3) ^ (b as u64).wrapping_add(0x517c_c1b7_2722_0a95);
    }
    h1 ^= s.len() as u64;
    h2 = h2.rotate_left(31) ^ h1;
    ((h1 as u128) << 64) | (h2 as u128)
}

impl Pool {
    fn new() -> Self {
        Self { strings: Vec::new(), index: HashMap::with_capacity(1 << 17) }
    }

    fn intern(&mut self, s: &str) -> Result<i32, String> {
        if self.strings.len() >= i32::MAX as usize {
            return Err("字符串池条目数越界".to_string());
        }
        let h = hash_str(s);
        if let Some(&id) = self.index.get(&h) {
            if self.strings[id as usize].as_ref() == s {
                return Ok(id as i32);
            }
            // 128 位内容哈希碰撞：宁可整体回退 Kotlin，也不冒把两个不同串并成一个的风险。
            return Err("字符串池哈希碰撞".to_string());
        }
        let id = self.strings.len() as u32;
        self.strings.push(s.into());
        self.index.insert(h, id);
        Ok(id as i32)
    }
}

/// Kotlin `Char.isWhitespace()`（= Java isWhitespace || isSpaceChar）的等价字符集。
fn is_kws(c: char) -> bool {
    matches!(
        c,
        '\u{9}'..='\u{D}'
            | '\u{1C}'..='\u{1F}'
            | ' '
            | '\u{A0}'
            | '\u{1680}'
            | '\u{2000}'..='\u{200A}'
            | '\u{2028}'
            | '\u{2029}'
            | '\u{202F}'
            | '\u{205F}'
            | '\u{3000}'
    )
}

fn line_blank(s: &str) -> bool {
    s.chars().all(is_kws)
}

fn trim_kws(s: &str) -> &str {
    let mut start = s.len();
    let mut end = 0usize;
    for (i, c) in s.char_indices() {
        if !is_kws(c) {
            if start == s.len() {
                start = i;
            }
            end = i + c.len_utf8();
        }
    }
    if start == s.len() {
        ""
    } else {
        &s[start..end]
    }
}

/// 按 LF 切行的游标；空行跳过但计入行号（与 Kotlin `ReaderCursor` / `countRecords` 同口径）。
#[derive(Clone, Copy)]
struct LineCursor<'a> {
    text: &'a str,
    pos: usize,
    line_no: usize,
}

impl<'a> LineCursor<'a> {
    fn new(text: &'a str) -> Self {
        Self { text, pos: 0, line_no: 0 }
    }

    fn next_raw(&mut self) -> Option<(usize, &'a str)> {
        if self.pos >= self.text.len() {
            return None;
        }
        let rest = &self.text[self.pos..];
        let (content, adv) = match rest.find('\n') {
            Some(nl) => (&rest[..nl], nl + 1),
            None => (rest, rest.len()),
        };
        self.pos += adv;
        self.line_no += 1;
        Some((self.line_no, content))
    }

    fn next_record(&mut self) -> Option<(usize, &'a str)> {
        while let Some((ln, content)) = self.next_raw() {
            if !line_blank(content) {
                let raw = content.strip_suffix('\r').unwrap_or(content);
                return Some((ln, raw));
            }
        }
        None
    }
}

/// 一条记录的 `keyword 载荷` 拆分（复刻 Kotlin `bind`：只按第一个空格切；无空格整行 trim）。
struct Record<'a> {
    ln: usize,
    keyword: &'a str,
    payload: &'a str,
}

fn split_record<'a>(ln: usize, raw: &'a str) -> Record<'a> {
    match raw.find(' ') {
        Some(sp) => Record { ln, keyword: &raw[..sp], payload: &raw[sp + 1..] },
        None => Record { ln, keyword: trim_kws(raw), payload: "" },
    }
}

fn parse_i32(t: &str) -> Result<i32, String> {
    let b = t.as_bytes();
    if b.is_empty() {
        return Err("空整数".to_string());
    }
    let neg = b[0] == b'-';
    let mut i = if neg { 1 } else { 0 };
    if i >= b.len() {
        return Err(format!("不是整数: {t}"));
    }
    let mut v: i64 = 0;
    while i < b.len() {
        let c = b[i];
        if !(b'0'..=b'9').contains(&c) {
            return Err(format!("不是整数: {t}"));
        }
        v = v * 10 + (c - b'0') as i64;
        if v > 4_294_967_295 {
            return Err(format!("整数溢出: {t}"));
        }
        i += 1;
    }
    if neg {
        v = -v;
    }
    if v < i32::MIN as i64 || v > i32::MAX as i64 {
        return Err(format!("整数溢出: {t}"));
    }
    Ok(v as i32)
}

fn parse_i64(t: &str) -> Result<i64, String> {
    let b = t.as_bytes();
    if b.is_empty() {
        return Err("空整数".to_string());
    }
    let neg = b[0] == b'-';
    let mut i = if neg { 1 } else { 0 };
    if i >= b.len() {
        return Err(format!("不是整数: {t}"));
    }
    let mut v: u64 = 0;
    while i < b.len() {
        let c = b[i];
        if !(b'0'..=b'9').contains(&c) {
            return Err(format!("不是整数: {t}"));
        }
        v = v.checked_mul(10).and_then(|x| x.checked_add((c - b'0') as u64)).ok_or_else(|| format!("整数溢出: {t}"))?;
        i += 1;
    }
    if neg {
        if v > (i64::MAX as u64) + 1 {
            return Err(format!("整数溢出: {t}"));
        }
        if v == (i64::MAX as u64) + 1 {
            return Ok(i64::MIN);
        }
        Ok(-(v as i64))
    } else {
        if v > i64::MAX as u64 {
            return Err(format!("整数溢出: {t}"));
        }
        Ok(v as i64)
    }
}

fn parse_f64(t: &str) -> Result<f64, String> {
    let b = t.as_bytes();
    if b.is_empty() {
        return Err("空浮点".to_string());
    }
    let mut i = 0usize;
    if b[0] == b'-' {
        i = 1;
    }
    let d0 = i;
    while i < b.len() && b[i].is_ascii_digit() {
        i += 1;
    }
    if i == d0 {
        return Err(format!("不是浮点数: {t}"));
    }
    if i < b.len() && b[i] == b'.' {
        i += 1;
        let f0 = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        if i == f0 {
            return Err(format!("不是浮点数: {t}"));
        }
    }
    if i < b.len() && (b[i] == b'e' || b[i] == b'E') {
        i += 1;
        if i < b.len() && (b[i] == b'+' || b[i] == b'-') {
            i += 1;
        }
        let e0 = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        if i == e0 {
            return Err(format!("不是浮点数: {t}"));
        }
    }
    if i != b.len() {
        return Err(format!("不是浮点数: {t}"));
    }
    let v = t.parse::<f64>().map_err(|_| format!("不是浮点数: {t}"))?;
    if !v.is_finite() {
        return Err(format!("不是有限数: {t}"));
    }
    Ok(v)
}

fn parse_bool(t: &str) -> Result<bool, String> {
    let v = parse_i32(t)?;
    match v {
        0 => Ok(false),
        1 => Ok(true),
        _ => Err(format!("应为 0/1，实为 {v}")),
    }
}

/// 记录载荷扫描器（Kotlin `BootMetaCodec.Scanner` 的严格子集：只收规范记号形态）。
struct Sc<'a> {
    s: &'a str,
    i: usize,
    end: usize,
    pdepth: i32,
}

impl<'a> Sc<'a> {
    fn new(s: &'a str) -> Self {
        Self { s, i: 0, end: s.len(), pdepth: 0 }
    }

    fn skip_ws(&mut self) {
        let b = self.s.as_bytes();
        while self.i < self.end && (b[self.i] == b' ' || b[self.i] == b'\t') {
            self.i += 1;
        }
    }

    fn at_end(&mut self) -> bool {
        self.skip_ws();
        self.i >= self.end
    }

    fn peek(&mut self) -> Result<u8, String> {
        self.skip_ws();
        self.s.as_bytes().get(self.i).copied().ok_or_else(|| "载荷意外结束".to_string())
    }

    fn expect_byte(&mut self, c: u8) -> Result<(), String> {
        if self.peek()? != c {
            return Err(format!("期望字符 {}", c as char));
        }
        self.i += 1;
        Ok(())
    }

    fn take_bare(&mut self) -> Result<&'a str, String> {
        self.skip_ws();
        let b = self.s.as_bytes();
        let start = self.i;
        while self.i < self.end {
            let c = b[self.i];
            if c == b' ' || c == b'\t' || c == b'(' || c == b')' || c == b'"' {
                break;
            }
            self.i += 1;
        }
        if self.i == start {
            return Err("期望裸记号".to_string());
        }
        Ok(&self.s[start..self.i])
    }

    fn open(&mut self) -> Result<(), String> {
        self.expect_byte(b'(')?;
        self.pdepth += 1;
        if self.pdepth > 256 {
            return Err("括号嵌套超过 256 层".to_string());
        }
        Ok(())
    }

    fn close(&mut self) -> Result<(), String> {
        self.expect_byte(b')')?;
        self.pdepth -= 1;
        Ok(())
    }

    fn take_quoted(&mut self) -> Result<Cow<'a, str>, String> {
        self.skip_ws();
        let b = self.s.as_bytes();
        if b.get(self.i) != Some(&b'"') {
            return Err("期望引号串".to_string());
        }
        self.i += 1;
        let start = self.i;
        let mut j = self.i;
        while j < self.end {
            match b[j] {
                b'"' => {
                    if !self.s.as_bytes()[start..j].contains(&b'\\') {
                        let out = &self.s[start..j];
                        self.i = j + 1;
                        return Ok(Cow::Borrowed(out));
                    }
                    return self.decode_escaped(start, j);
                }
                b'\\' => {
                    j += 2;
                    if j > self.end {
                        return Err("引号串未闭合".to_string());
                    }
                }
                _ => j += 1,
            }
        }
        Err("引号串未闭合".to_string())
    }

    fn decode_escaped(&mut self, start: usize, close: usize) -> Result<Cow<'a, str>, String> {
        let mut out = String::new();
        let mut i = start;
        let b = self.s.as_bytes();
        while i < close {
            let c = b[i];
            if c != b'\\' {
                let ch = self.s[i..].chars().next().ok_or_else(|| "非法字符".to_string())?;
                out.push(ch);
                i += ch.len_utf8();
                continue;
            }
            i += 1;
            if i >= close {
                return Err("转义符后意外结束".to_string());
            }
            match b[i] {
                b'"' => out.push('"'),
                b'\\' => out.push('\\'),
                b'n' => out.push('\n'),
                b'r' => out.push('\r'),
                b't' => out.push('\t'),
                b'u' => {
                    if i + 5 > close {
                        return Err("\\u 转义需要 4 位十六进制".to_string());
                    }
                    let hex = &b[i + 1..i + 5];
                    if !hex.iter().all(|x| x.is_ascii_hexdigit()) {
                        return Err("\\u 转义不是十六进制".to_string());
                    }
                    let v = u32::from_str_radix(&self.s[i + 1..i + 5], 16)
                        .map_err(|_| "\\u 转义不是十六进制".to_string())?;
                    let ch = char::from_u32(v).ok_or_else(|| "\\u 转义不是合法字符".to_string())?;
                    out.push(ch);
                    i += 4;
                }
                _ => return Err("未知转义".to_string()),
            }
            i += 1;
        }
        self.i = close + 1;
        Ok(Cow::Owned(out))
    }

    fn take_i32(&mut self) -> Result<i32, String> {
        let t = self.take_bare()?;
        parse_i32(t)
    }

    fn take_i64(&mut self) -> Result<i64, String> {
        let t = self.take_bare()?;
        parse_i64(t)
    }

    fn take_bool(&mut self) -> Result<bool, String> {
        let t = self.take_bare()?;
        parse_bool(t)
    }

    fn take_f64(&mut self) -> Result<f64, String> {
        let t = self.take_bare()?;
        parse_f64(t)
    }

    fn expect_end(&mut self) -> Result<(), String> {
        if self.at_end() {
            Ok(())
        } else {
            Err("记录有多余内容".to_string())
        }
    }
}

/// 解析状态：游标 + 字符串池 + 输出表。
struct Mp<'a> {
    cur: LineCursor<'a>,
    op_ord: &'a HashMap<&'a str, i32>,
    pool: Pool,
    out: MetaResult,
}

impl<'a> Mp<'a> {
    fn new(text: &'a str, op_ord: &'a HashMap<&'a str, i32>) -> Self {
        Self { cur: LineCursor::new(text), op_ord, pool: Pool::new(), out: MetaResult::new() }
    }

    fn next_rec(&mut self) -> Result<Record<'a>, String> {
        match self.cur.next_record() {
            Some((ln, raw)) => Ok(split_record(ln, raw)),
            None => Err("侧车提前结束".to_string()),
        }
    }

    fn expect(&mut self, kw: &str) -> Result<Record<'a>, String> {
        let r = self.next_rec()?;
        if r.keyword != kw {
            return Err(format!("第 {} 行：期望 {kw}，实际 {}", r.ln, r.keyword));
        }
        Ok(r)
    }

    fn next_kw_is(&self, kw: &str) -> bool {
        let mut c = self.cur;
        match c.next_record() {
            Some((_, raw)) => split_record(0, raw).keyword == kw,
            None => false,
        }
    }

    fn intern_cow(&mut self, s: Cow<'a, str>) -> Result<i32, String> {
        self.pool.intern(s.as_ref())
    }

    /// 整条记录单字段：引号串（`engine`）。
    fn expect_quoted_only(&mut self, kw: &str) -> Result<i32, String> {
        let r = self.expect(kw)?;
        let mut sc = Sc::new(r.payload);
        let s = sc.take_quoted()?;
        sc.expect_end()?;
        self.intern_cow(s)
    }

    /// 整条记录单字段：整数（各段计数）。
    fn expect_int_only(&mut self, kw: &str) -> Result<i32, String> {
        let r = self.expect(kw)?;
        let mut sc = Sc::new(r.payload);
        let v = sc.take_i32()?;
        sc.expect_end()?;
        Ok(v)
    }

    /// 整条记录单字段：0/1 位（`dim-config`）。
    fn expect_bool_only(&mut self, kw: &str) -> Result<bool, String> {
        let r = self.expect(kw)?;
        let mut sc = Sc::new(r.payload);
        let v = sc.take_bool()?;
        sc.expect_end()?;
        Ok(v)
    }
}

impl<'a> Mp<'a> {
    fn emit(
        &mut self,
        tag: i32,
        line: i32,
        col: i32,
        ival: i64,
        str1: i32,
        str2: i32,
        aux: i32,
        kids: &[i32],
    ) -> i32 {
        let off = self.out.children.len() as i32;
        self.out.children.extend_from_slice(kids);
        let id = self.out.node_tag.len() as i32;
        self.out.node_tag.push(tag);
        self.out.node_line.push(line);
        self.out.node_col.push(col);
        self.out.node_ival.push(ival);
        self.out.node_str1.push(str1);
        self.out.node_str2.push(str2);
        self.out.node_aux.push(aux);
        self.out.node_child_off.push(off);
        self.out.node_child_cnt.push(kids.len() as i32);
        id
    }

    fn take_quoted_id(&mut self, sc: &mut Sc<'a>) -> Result<i32, String> {
        let s = sc.take_quoted()?;
        self.intern_cow(s)
    }

    fn take_type_bit(&mut self, sc: &mut Sc<'a>) -> Result<i32, String> {
        let v = sc.take_i32()?;
        match v {
            0 | 1 => Ok(v),
            _ => Err(format!("类型位应为 0/1，实为 {v}")),
        }
    }

    /// `( expr ... )` 列表。
    fn parse_expr_list(&mut self, sc: &mut Sc<'a>, depth: usize) -> Result<Vec<i32>, String> {
        sc.open()?;
        let mut ids = Vec::new();
        loop {
            match sc.peek()? {
                b')' => {
                    sc.close()?;
                    break;
                }
                _ => ids.push(self.parse_expr(sc, depth)?),
            }
        }
        Ok(ids)
    }

    fn parse_expr(&mut self, sc: &mut Sc<'a>, depth: usize) -> Result<i32, String> {
        if depth > MAX_DEPTH {
            return Err("表达式嵌套过深".to_string());
        }
        sc.open()?;
        let tag = sc.take_bare()?;
        let id = match tag {
            "int" => {
                let v = sc.take_i64()?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                sc.close()?;
                self.emit(NODE_INT, line, col, v, -1, -1, 0, &[])
            }
            "float" => {
                let v = sc.take_f64()?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                sc.close()?;
                self.emit(NODE_FLOAT, line, col, v.to_bits() as i64, -1, -1, 0, &[])
            }
            "str" => {
                let sid = self.take_quoted_id(sc)?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                sc.close()?;
                self.emit(NODE_STR, line, col, 0, sid, -1, 0, &[])
            }
            "null" => {
                let is_int = sc.take_bool()?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                sc.close()?;
                self.emit(NODE_NULL, line, col, 0, -1, -1, i32::from(is_int), &[])
            }
            "var" => {
                let name = self.take_quoted_id(sc)?;
                let sub = match sc.peek()? {
                    b'"' => Some(self.take_quoted_id(sc)?),
                    _ => {
                        if sc.take_bare()? != "-" {
                            return Err("var 的 subKey 必须是引号串或 -".to_string());
                        }
                        None
                    }
                };
                let ty = self.take_type_bit(sc)?;
                let no_arg = sc.take_bool()?;
                let is_const = sc.take_bool()?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                let kids = self.parse_expr_list(sc, depth + 1)?;
                sc.close()?;
                let aux = ty | (i32::from(no_arg) << 2) | (i32::from(is_const) << 3);
                self.emit(NODE_VAR, line, col, 0, name, sub.unwrap_or(-1), aux, &kids)
            }
            "kidx" => {
                let var_name = self.take_quoted_id(sc)?;
                let dim = sc.take_i32()?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                let child = self.parse_expr(sc, depth + 1)?;
                sc.close()?;
                self.emit(NODE_KIDX, line, col, 0, var_name, -1, dim, &[child])
            }
            "call" => {
                let name = self.take_quoted_id(sc)?;
                let ty = self.take_type_bit(sc)?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                sc.open()?;
                let mut kids = Vec::new();
                loop {
                    match sc.peek()? {
                        b')' => {
                            sc.close()?;
                            break;
                        }
                        b'(' => kids.push(self.parse_expr(sc, depth + 1)?),
                        _ => {
                            if sc.take_bare()? != "-" {
                                return Err("call 实参必须是表达式或 -".to_string());
                            }
                            kids.push(-1);
                        }
                    }
                }
                sc.close()?;
                self.emit(NODE_CALL, line, col, 0, name, -1, ty, &kids)
            }
            "unary" | "unarya" => {
                let op_tok = sc.take_bare()?;
                let ord = *self.op_ord.get(op_tok).ok_or_else(|| format!("未知运算符 {op_tok}"))?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                let child = self.parse_expr(sc, depth + 1)?;
                sc.close()?;
                let node_tag = if tag == "unary" { NODE_UNARY } else { NODE_UNARYA };
                self.emit(node_tag, line, col, 0, -1, -1, ord, &[child])
            }
            "binary" => {
                let op_tok = sc.take_bare()?;
                let ord = *self.op_ord.get(op_tok).ok_or_else(|| format!("未知运算符 {op_tok}"))?;
                let ty = self.take_type_bit(sc)?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                let left = self.parse_expr(sc, depth + 1)?;
                let right = self.parse_expr(sc, depth + 1)?;
                sc.close()?;
                self.emit(NODE_BINARY, line, col, 0, -1, -1, (ord << 2) | ty, &[left, right])
            }
            "tern" => {
                let ty = self.take_type_bit(sc)?;
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                let cond = self.parse_expr(sc, depth + 1)?;
                let t = self.parse_expr(sc, depth + 1)?;
                let f = self.parse_expr(sc, depth + 1)?;
                sc.close()?;
                self.emit(NODE_TERN, line, col, 0, -1, -1, ty, &[cond, t, f])
            }
            "form" => {
                let line = sc.take_i32()?;
                let col = sc.take_i32()?;
                sc.open()?;
                let mut parts = Vec::new();
                loop {
                    match sc.peek()? {
                        b')' => {
                            sc.close()?;
                            break;
                        }
                        _ => parts.push(self.parse_part(sc, depth + 1)?),
                    }
                }
                sc.close()?;
                self.emit(NODE_FORM, line, col, 0, -1, -1, 0, &parts)
            }
            _ => return Err(format!("未知表达式标签: {tag}")),
        };
        Ok(id)
    }

    fn parse_part(&mut self, sc: &mut Sc<'a>, depth: usize) -> Result<i32, String> {
        sc.open()?;
        let tag: Cow<'a, str> = match sc.peek()? {
            b'"' => sc.take_quoted()?,
            _ => Cow::Borrowed(sc.take_bare()?),
        };
        let id = match tag.as_ref() {
            "t" => {
                let sid = self.take_quoted_id(sc)?;
                sc.close()?;
                self.emit(NODE_PART_TEXT, 0, 0, 0, sid, -1, 0, &[])
            }
            "e" => {
                let ast = self.parse_expr(sc, depth + 1)?;
                let conv = self.parse_conversion(sc, depth + 1)?;
                sc.close()?;
                self.emit(NODE_PART_EMB, 0, 0, 0, -1, -1, 0, &[ast, conv])
            }
            _ => return Err("未知 form 段标签".to_string()),
        };
        Ok(id)
    }

    fn parse_conversion(&mut self, sc: &mut Sc<'a>, depth: usize) -> Result<i32, String> {
        sc.open()?;
        let tag: Cow<'a, str> = match sc.peek()? {
            b'"' => sc.take_quoted()?,
            _ => Cow::Borrowed(sc.take_bare()?),
        };
        let id = match tag.as_ref() {
            "curly" | "percent" => {
                let width: Vec<i32> = match sc.peek()? {
                    b'(' => vec![self.parse_expr(sc, depth + 1)?],
                    _ => {
                        if sc.take_bare()? != "-" {
                            return Err("宽度位必须是表达式或 -".to_string());
                        }
                        Vec::new()
                    }
                };
                let align = sc.take_bare()?;
                let left = match align {
                    "0" => 0,
                    "1" => 1,
                    _ => return Err("form 转换对齐位应为 0/1".to_string()),
                };
                sc.close()?;
                let node_tag = if tag.as_ref() == "curly" { NODE_CONV_CURLY } else { NODE_CONV_PERCENT };
                self.emit(node_tag, 0, 0, 0, -1, -1, left, &width)
            }
            "yenat" => {
                let t = self.parse_expr(sc, depth + 1)?;
                let f = self.parse_expr(sc, depth + 1)?;
                sc.close()?;
                self.emit(NODE_CONV_YENAT, 0, 0, 0, -1, -1, 0, &[t, f])
            }
            _ => return Err("未知 form 转换".to_string()),
        };
        Ok(id)
    }
}

impl<'a> Mp<'a> {
    fn section_count(&mut self, kw: &str) -> Result<i32, String> {
        let n = self.expect_int_only(kw)?;
        if n < 0 {
            return Err(format!("{kw} 为负: {n}"));
        }
        Ok(n)
    }

    fn parse_all(mut self) -> Result<MetaResult, String> {
        // ---- 头部 ----
        let vr = self.next_rec()?;
        if vr.keyword != "format-version" {
            return Err("首条记录必须是 format-version".to_string());
        }
        let version = parse_i32(trim_kws(vr.payload)).map_err(|_| "format-version 不是整数".to_string())?;
        if version != 3 {
            // v1/v2 与非法/过高版本一律交回 Kotlin 原路径（错误文案与版本门控以它为准）。
            return Err(format!("原生仅支持 format-version 3，实为 {version}"));
        }
        let engine_id = self.expect_quoted_only("engine")?;
        let sha_rec = self.expect("program-sha256")?;
        let sha_id = if trim_kws(sha_rec.payload) == "-" {
            -1
        } else {
            let mut sc = Sc::new(sha_rec.payload);
            let s = sc.take_quoted()?;
            sc.expect_end()?;
            self.intern_cow(s)?
        };
        self.out.header.extend_from_slice(&[engine_id, sha_id, 0, 0]);

        self.parse_labels()?;
        self.parse_files()?;
        self.parse_data_sections()?;
        self.parse_functions()?;
        self.parse_global_dims()?;
        self.parse_private_dims()?;

        // ---- dim-config / macros / constants ----
        let sys_save = self.expect_bool_only("dim-config")?;
        self.out.header[2] = i32::from(sys_save);
        self.parse_macros()?;
        self.parse_constants()?;
        if self.next_kw_is("str-constants") {
            let n = self.section_count("str-constants")?;
            let mut seen: HashSet<i32> = HashSet::new();
            for _ in 0..n {
                let r = self.expect("str-const")?;
                let mut sc = Sc::new(r.payload);
                let k = self.take_quoted_id(&mut sc)?;
                let v = self.take_quoted_id(&mut sc)?;
                sc.expect_end()?;
                if !seen.insert(k) {
                    return Err("str-const 名重复".to_string());
                }
                self.out.str_const_keys.push(k);
                self.out.str_const_values.push(v);
            }
        }
        if self.next_kw_is("load-warnings") {
            let n = self.section_count("load-warnings")?;
            self.out.header[3] = 1;
            for _ in 0..n {
                let r = self.expect("load-warn")?;
                let mut sc = Sc::new(r.payload);
                let file = self.take_quoted_id(&mut sc)?;
                let line = sc.take_i32()?;
                let msg = self.take_quoted_id(&mut sc)?;
                sc.expect_end()?;
                self.out.load_warn_file.push(file);
                self.out.load_warn_line.push(line);
                self.out.load_warn_msg.push(msg);
            }
        }
        if self.next_kw_is("param-defaults") {
            self.parse_param_defaults()?;
        }
        if self.next_kw_is("method-types") {
            let n = self.section_count("method-types")?;
            let mut seen: HashSet<i32> = HashSet::new();
            for _ in 0..n {
                let r = self.expect("method-type")?;
                let mut sc = Sc::new(r.payload);
                let k = self.take_quoted_id(&mut sc)?;
                let tok = sc.take_bare()?;
                let code = match tok {
                    "I" => 0,
                    "S" => 1,
                    "U" => 2,
                    _ => return Err(format!("method-type 类型位只认 I/S/U，实为 {tok}")),
                };
                sc.expect_end()?;
                if !seen.insert(k) {
                    return Err("method-type 函数键重复".to_string());
                }
                self.out.method_keys.push(k);
                self.out.method_codes.push(code);
            }
        }
        let end = self.expect("end")?;
        if !line_blank(end.payload) {
            return Err("end 后不应有内容".to_string());
        }
        self.validate_tail()?;
        self.out.strings = std::mem::take(&mut self.pool.strings);
        Ok(self.out)
    }

    fn parse_labels(&mut self) -> Result<(), String> {
        let n = self.section_count("labels")?;
        let mut seen_keys: HashSet<i32> = HashSet::new();
        self.out.label_set_off.push(0);
        for _ in 0..n {
            let head = self.expect("labelset")?;
            let mut sc = Sc::new(head.payload);
            let key = self.take_quoted_id(&mut sc)?;
            let count = sc.take_i32()?;
            sc.expect_end()?;
            if count < 0 {
                return Err("labelset 条数为负".to_string());
            }
            if !seen_keys.insert(key) {
                return Err("labelset 函数键重复".to_string());
            }
            self.out.label_set_keys.push(key);
            let mut seen_names: HashSet<i32> = HashSet::new();
            for _ in 0..count {
                let r = self.expect("label")?;
                let mut sc = Sc::new(r.payload);
                let name = self.take_quoted_id(&mut sc)?;
                let pc = sc.take_i32()?;
                sc.expect_end()?;
                if !seen_names.insert(name) {
                    return Err("label 名重复".to_string());
                }
                self.out.label_names.push(name);
                self.out.label_pcs.push(pc);
            }
            self.out.label_set_off.push(self.out.label_names.len() as i32);
        }
        Ok(())
    }

    fn parse_files(&mut self) -> Result<(), String> {
        let n = self.section_count("files")?;
        let mut seen: HashSet<i32> = HashSet::new();
        for _ in 0..n {
            let r = self.expect("file")?;
            let mut sc = Sc::new(r.payload);
            let key = self.take_quoted_id(&mut sc)?;
            let path = self.take_quoted_id(&mut sc)?;
            sc.expect_end()?;
            if !seen.insert(key) {
                return Err("file 函数键重复".to_string());
            }
            self.out.file_keys.push(key);
            self.out.file_values.push(path);
        }
        Ok(())
    }

    fn parse_data_sections(&mut self) -> Result<(), String> {
        let n = self.section_count("data-sections")?;
        let mut seen: HashSet<i32> = HashSet::new();
        self.out.datasec_group_off.push(0);
        self.out.group_expr_off.push(0);
        for _ in 0..n {
            let r = self.expect("datasec")?;
            let mut sc = Sc::new(r.payload);
            let idx = sc.take_i32()?;
            if idx < 0 {
                return Err(format!("datasec 语句下标为负: {idx}"));
            }
            sc.open()?;
            loop {
                match sc.peek()? {
                    b')' => {
                        sc.close()?;
                        break;
                    }
                    b'(' => {
                        sc.open()?;
                        loop {
                            match sc.peek()? {
                                b')' => {
                                    sc.close()?;
                                    break;
                                }
                                _ => {
                                    let e = self.parse_expr(&mut sc, 0)?;
                                    self.out.group_expr_ids.push(e);
                                }
                            }
                        }
                        self.out.group_expr_off.push(self.out.group_expr_ids.len() as i32);
                    }
                    _ => return Err("datasec 载荷必须是组列表".to_string()),
                }
            }
            sc.expect_end()?;
            if !seen.insert(idx) {
                return Err(format!("datasec 语句下标重复: {idx}"));
            }
            self.out.datasec_idx.push(idx);
            self.out.datasec_group_off.push((self.out.group_expr_off.len() - 1) as i32);
        }
        Ok(())
    }

    fn parse_functions(&mut self) -> Result<(), String> {
        let n = self.section_count("functions")?;
        let mut seen: HashSet<i32> = HashSet::new();
        for _ in 0..n {
            let r = self.expect("function")?;
            let mut sc = Sc::new(r.payload);
            let index = sc.take_i32()?;
            if !(0..=0x000F_FFFF).contains(&index) {
                return Err(format!("function index 越界: {index}"));
            }
            if !seen.insert(index) {
                return Err(format!("function index 重复: {index}"));
            }
            let def_index = sc.take_i32()?;
            if def_index < 0 {
                return Err(format!("function defIndex 为负: {def_index}"));
            }
            let key = self.take_quoted_id(&mut sc)?;
            let name = self.take_quoted_id(&mut sc)?;
            let flags = sc.take_i32()?;
            if !(0..=127).contains(&flags) {
                return Err(format!("function flags 越界: {flags}"));
            }
            let arg_int = sc.take_i32()?;
            let arg_str = sc.take_i32()?;
            let local_size = sc.take_i32()?;
            let locals_size = sc.take_i32()?;
            if !(0..=255).contains(&arg_int) {
                return Err(format!("function argIntCount 越界: {arg_int}"));
            }
            if !(0..=255).contains(&arg_str) {
                return Err(format!("function argStrCount 越界: {arg_str}"));
            }
            if local_size < 0 || local_size == i32::MAX || locals_size < 0 || locals_size == i32::MAX {
                return Err("function localSize/localsSize 越界".to_string());
            }
            let (float_local_size, returns_float) = if sc.peek()? != b'"' {
                let fl = sc.take_i32()?;
                let rf = if sc.peek()? != b'"' { sc.take_bool()? } else { false };
                (fl, rf)
            } else {
                (0, false)
            };
            if float_local_size < 0 || float_local_size == i32::MAX {
                return Err(format!("function floatLocalSize 越界: {float_local_size}"));
            }
            if returns_float && (flags & 2) == 0 {
                return Err("function returnsFloat 只允许出现在方法上".to_string());
            }
            let position = self.take_quoted_id(&mut sc)?;
            sc.expect_end()?;
            self.out.functions.extend_from_slice(&[
                index,
                def_index,
                key,
                name,
                flags,
                arg_int,
                arg_str,
                local_size,
                locals_size,
                float_local_size,
                i32::from(returns_float),
                position,
            ]);
        }
        Ok(())
    }

    fn parse_global_dims(&mut self) -> Result<(), String> {
        let n = self.section_count("global-dims")?;
        let mut seen: HashSet<String> = HashSet::new();
        for _ in 0..n {
            let r = self.expect("global-dim")?;
            let mut sc = Sc::new(r.payload);
            let file = self.take_quoted_id(&mut sc)?;
            let line = sc.take_i32()?;
            let raw = self.take_quoted_id(&mut sc)?;
            sc.expect_end()?;
            let key = format!("{}\0{}\0{}", self.pool.strings[file as usize], line, self.pool.strings[raw as usize]);
            if !seen.insert(key) {
                return Err("global-dim 记录重复".to_string());
            }
            self.out.global_dims.extend_from_slice(&[file, line, raw]);
        }
        Ok(())
    }
}

impl<'a> Mp<'a> {
    fn parse_private_dims(&mut self) -> Result<(), String> {
        let n = self.section_count("private-dims")?;
        let mut seen: HashSet<String> = HashSet::new();
        for _ in 0..n {
            let r = self.expect("private-dim")?;
            let mut sc = Sc::new(r.payload);
            let func_key = self.take_quoted_id(&mut sc)?;
            let name = self.take_quoted_id(&mut sc)?;
            let key = format!("{}\0{}", self.pool.strings[func_key as usize], self.pool.strings[name as usize]);
            if !seen.insert(key) {
                return Err("private-dim 声明重复".to_string());
            }
            let is_str = sc.take_bool()?;
            let is_const = sc.take_bool()?;
            let is_ref = sc.take_bool()?;
            let is_global = sc.take_bool()?;
            let is_savedata = sc.take_bool()?;
            let is_chara = sc.take_bool()?;
            let is_static = sc.take_bool()?;
            let is_private = sc.take_bool()?;
            let is_float = sc.take_bool()?;
            let flags = i32::from(is_str)
                | (i32::from(is_const) << 1)
                | (i32::from(is_ref) << 2)
                | (i32::from(is_global) << 3)
                | (i32::from(is_savedata) << 4)
                | (i32::from(is_chara) << 5)
                | (i32::from(is_static) << 6)
                | (i32::from(is_private) << 7)
                | (i32::from(is_float) << 8);

            let dims_tok = sc.take_bare()?;
            let dims_off = self.out.private_dims_dims.len() as i32;
            if dims_tok != "-" {
                for seg in dims_tok.split(',') {
                    let v = parse_i32(seg)?;
                    if v < 0 {
                        return Err(format!("dims 段出现负长度: {v}"));
                    }
                    self.out.private_dims_dims.push(v);
                }
            }
            let dims_len = self.out.private_dims_dims.len() as i32 - dims_off;

            let (di_kind, di_off, di_len) = match sc.peek()? {
                b'"' => {
                    let s = sc.take_quoted()?;
                    if !s.is_empty() {
                        return Err("defaultsInt 引号串只能为空".to_string());
                    }
                    (1, 0, 0)
                }
                b'(' => return Err("defaultsInt 必须是裸记号或空引号串".to_string()),
                _ => {
                    let tok = sc.take_bare()?;
                    if tok == "-" {
                        (0, 0, 0)
                    } else {
                        let off = self.out.private_def_ints.len() as i32;
                        for seg in tok.split(',') {
                            let v = parse_i64(seg)?;
                            self.out.private_def_ints.push(v);
                        }
                        let len = self.out.private_def_ints.len() as i32 - off;
                        (2, off, len)
                    }
                }
            };

            let (ds_kind, ds_off, ds_len) = match sc.peek()? {
                b'(' => {
                    sc.open()?;
                    let off = self.out.private_def_str_ids.len() as i32;
                    loop {
                        match sc.peek()? {
                            b')' => {
                                sc.close()?;
                                break;
                            }
                            _ => {
                                let sid = self.take_quoted_id(&mut sc)?;
                                self.out.private_def_str_ids.push(sid);
                            }
                        }
                    }
                    (2, off, self.out.private_def_str_ids.len() as i32 - off)
                }
                b'"' => return Err("defaultsStr 必须是列表或 -".to_string()),
                _ => {
                    let tok = sc.take_bare()?;
                    if tok != "-" {
                        return Err("defaultsStr 必须是列表或 -".to_string());
                    }
                    (0, 0, 0)
                }
            };

            let mut df_kind = 0;
            let mut df_bits = 0i64;
            if !sc.at_end() {
                let tok = sc.take_bare()?;
                if tok != "-" {
                    let v = parse_f64(tok)?;
                    // 与 int/str 默认值同口径：2 = present（Kotlin 侧按 META_DEF_PRESENT 判定）。
                    df_kind = 2;
                    df_bits = v.to_bits() as i64;
                }
            }
            sc.expect_end()?;

            self.out.private_dims.extend_from_slice(&[
                func_key, name, flags, dims_off, dims_len, di_kind, di_off, di_len, ds_kind, ds_off, ds_len, df_kind,
            ]);
            self.out.private_def_float_bits.push(df_bits);
        }
        Ok(())
    }

    fn parse_macros(&mut self) -> Result<(), String> {
        let n = self.section_count("macros")?;
        let mut seen: HashSet<i32> = HashSet::new();
        for _ in 0..n {
            let r = self.expect("macro")?;
            let mut sc = Sc::new(r.payload);
            let k = self.take_quoted_id(&mut sc)?;
            let v = self.take_quoted_id(&mut sc)?;
            sc.expect_end()?;
            if !seen.insert(k) {
                return Err("macro 名重复".to_string());
            }
            self.out.macro_keys.push(k);
            self.out.macro_values.push(v);
        }
        Ok(())
    }

    fn parse_constants(&mut self) -> Result<(), String> {
        let n = self.section_count("constants")?;
        let mut seen: HashSet<i32> = HashSet::new();
        for _ in 0..n {
            let r = self.expect("const")?;
            let mut sc = Sc::new(r.payload);
            let k = self.take_quoted_id(&mut sc)?;
            let v = sc.take_i64()?;
            sc.expect_end()?;
            if !seen.insert(k) {
                return Err("const 名重复".to_string());
            }
            self.out.const_keys.push(k);
            self.out.const_values.push(v);
        }
        Ok(())
    }

    fn parse_param_defaults(&mut self) -> Result<(), String> {
        let n = self.section_count("param-defaults")?;
        let mut seen: HashSet<i32> = HashSet::new();
        self.out.param_arg_off.push(0);
        for _ in 0..n {
            let r = self.expect("param-default")?;
            let mut sc = Sc::new(r.payload);
            let k = self.take_quoted_id(&mut sc)?;
            if !seen.insert(k) {
                return Err("param-default 函数键重复".to_string());
            }
            sc.open()?;
            loop {
                match sc.peek()? {
                    b')' => {
                        sc.close()?;
                        break;
                    }
                    b'(' => {
                        let nid = self.parse_expr(&mut sc, 0)?;
                        let tag = self.out.node_tag[nid as usize];
                        if tag != NODE_INT && tag != NODE_STR {
                            return Err("param-default 默认值只认字面量（int/str）".to_string());
                        }
                        self.out.param_arg_nodes.push(nid);
                    }
                    _ => {
                        if sc.take_bare()? != "-" {
                            return Err("param-default 默认值只认字面量（int/str）".to_string());
                        }
                        self.out.param_arg_nodes.push(-1);
                    }
                }
            }
            sc.expect_end()?;
            self.out.param_keys.push(k);
            self.out.param_arg_off.push(self.out.param_arg_nodes.len() as i32);
        }
        Ok(())
    }

    /// `end` 之后的尾段：只接受「无内容 / 空白行」或「紧邻的 signatures 段头 + 连续 signature 行」。
    /// 其余形态在 Kotlin 侧会被 end 闸判为「end 之后还有记录」，这里一并报错走回退。
    fn validate_tail(&mut self) -> Result<(), String> {
        let Some((_, first)) = self.cur.next_raw() else {
            return Ok(());
        };
        if first.starts_with("signatures ") {
            while let Some((_, line)) = self.cur.next_raw() {
                if line.starts_with("signature ") {
                    continue;
                }
                if !line_blank(line) {
                    return Err("end 之后还有记录".to_string());
                }
                break;
            }
        } else if !line_blank(first) {
            return Err("end 之后还有记录".to_string());
        }
        while let Some((_, line)) = self.cur.next_raw() {
            if !line_blank(line) {
                return Err("end 之后还有内容".to_string());
            }
        }
        Ok(())
    }
}

/// 解析 `program.meta` 全文；`op_names` 为 `OperatorCode.entries` 名字以 `\n` 拼接（下标 = 枚举序号）。
/// 任何不支持/可疑形态返回 `Err`，由 Kotlin 侧回退原路径。
pub fn parse<'a>(text: &'a str, op_names: &'a str) -> Result<MetaResult, String> {
    let op_ord: HashMap<&'a str, i32> = op_names.split('\n').enumerate().map(|(i, n)| (n, i as i32)).collect();
    if op_ord.is_empty() || op_names.is_empty() {
        return Err("运算符名表为空".to_string());
    }
    Mp::new(text, &op_ord).parse_all()
}

/// 读文件（一次性 mmap + 严格 UTF-8 校验）并解析。
pub fn parse_file(path: &str, op_names: &str) -> Result<MetaResult, String> {
    use memmap2::Mmap;
    use std::fs::File;
    let file = File::open(path).map_err(|e| format!("open {path}: {e}"))?;
    let len = file.metadata().map_err(|e| format!("metadata: {e}"))?.len();
    if len == 0 {
        return Err("侧车为空".to_string());
    }
    if len > i32::MAX as u64 {
        return Err("侧车过大".to_string());
    }
    let mmap = unsafe { Mmap::map(&file) }.map_err(|e| format!("mmap: {e}"))?;
    let text = std::str::from_utf8(&mmap).map_err(|_| "严格 UTF-8 解码失败".to_string())?;
    parse(text, op_names)
}

