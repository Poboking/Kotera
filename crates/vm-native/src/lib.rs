//! kotera Kotlin VM 的原生装载/扁平语句编码内核。
//!
//! 边界：只读 `.erbc`（一次性 mmap）+ `program.stmt.idx` 侧车，按块把语句记录直接
//! 编码成与 Kotlin `FlatStatements` 逐槽同形的扁平流，经 [`jni`] 以每块一次 JNI
//! 调用回传。语义真源仍是 `core-vm` 的 `FlatStatements.kt` / `RecordSource.readStatement`
//! 与 `ErbcWriter.kt`；本 crate 不持有执行状态、不做表达式求值，因此任何解析歧义都
//! 只会返回错误让 Kotlin 侧回退到原路径，不会静默改变语义。

mod jni;
pub mod meta;

use memmap2::Mmap;
use std::collections::HashMap;
use std::fs::File;
use std::path::{Path, PathBuf};

pub const NONE_REF: u32 = u32::MAX;

/// 三条枚举名→ordinal 表由 Kotlin 侧在 open 时随二进制 blob 传入（避免在 Rust 里
/// 复刻一份会漂移的枚举名单）。
pub struct EnumTables {
    fn_code: HashMap<String, u32>,
    arg_type: HashMap<String, u32>,
    operator: HashMap<String, u32>,
}

/// 不可变的程序镜像；`build_block` 纯 `&self`，可跨线程共享。
pub struct Image {
    erbc: Mmap,
    idx: Mmap,
    node_count: u32,
    stmt_count: u32,
    record_from: usize,
    sec3_end: usize,
    str_count: u32,
    str_offsets: usize,
    str_data: usize,
    str_data_len: usize,
    enums: EnumTables,
}

/// 原生块产物；字符串借自 `Image` 的 mmap 串池（零分配），同槽附带来源串池下标
/// `u32::MAX` = 合成串（例如无载荷时的空串），用于 JNI 侧按 strId 复用 Java String。
pub struct BlockData<'a> {
    pub ops: Vec<i32>,
    pub heads: Vec<i32>,
    pub lines: Vec<i32>,
    pub stream: Vec<i32>,
    pub extra_ids: Vec<i32>,
    pub strings: Vec<(u32, &'a str)>,
}

fn rd_u8(b: &[u8], at: usize) -> Result<u8, String> {
    b.get(at).copied().ok_or_else(|| format!("读取越界: {at}"))
}

fn rd_u32(b: &[u8], at: usize) -> Result<u32, String> {
    let s = b
        .get(at..at + 4)
        .ok_or_else(|| format!("读取越界: {at} + 4"))?;
    Ok(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

fn parse_enum_blob(blob: &[u8]) -> Result<EnumTables, String> {
    let mut at = 0usize;
    fn section(b: &[u8], at: &mut usize) -> Result<HashMap<String, u32>, String> {
        let n = rd_u32(b, *at)? as usize;
        *at += 4;
        if n > 100_000 {
            return Err(format!("枚举名表条目数异常: {n}"));
        }
        let mut map = HashMap::with_capacity(n);
        for ord in 0..n {
            let len = rd_u32(b, *at)? as usize;
            *at += 4;
            let bytes = b
                .get(*at..*at + len)
                .ok_or_else(|| "枚举名 blob 越界".to_string())?;
            *at += len;
            let name = std::str::from_utf8(bytes)
                .map_err(|_| "枚举名 blob 非 UTF-8".to_string())?
                .to_string();
            map.insert(name, ord as u32);
        }
        Ok(map)
    }
    let fn_code = section(blob, &mut at)?;
    let arg_type = section(blob, &mut at)?;
    let operator = section(blob, &mut at)?;
    if at != blob.len() {
        return Err(format!("枚举名 blob 尾随 {} 字节", blob.len() - at));
    }
    Ok(EnumTables {
        fn_code,
        arg_type,
        operator,
    })
}

struct NodeCur<'a> {
    b: &'a [u8],
    at: usize,
    end: usize,
}

impl<'a> NodeCur<'a> {
    fn new(b: &'a [u8], at: usize, end: usize) -> Self {
        Self { b, at, end }
    }
    fn skip(&mut self, n: usize) -> Result<(), String> {
        let e = self
            .at
            .checked_add(n)
            .ok_or_else(|| "节点偏移溢出".to_string())?;
        if e > self.end {
            return Err(format!("节点记录读到 {} 越界（终 {}）", e, self.end));
        }
        self.at = e;
        Ok(())
    }
    fn u8(&mut self) -> Result<u8, String> {
        let v = rd_u8(self.b, self.at)?;
        self.skip(1)?;
        Ok(v)
    }
    fn u32(&mut self) -> Result<u32, String> {
        let v = rd_u32(self.b, self.at)?;
        self.skip(4)?;
        Ok(v)
    }
    fn pos(&mut self) -> Result<(), String> {
        self.skip(8)
    }
}

/// 跳过单个表达式节点记录，布局逐字照 `ErbcWriter.writeNode` / `rewrite.rs::encode_expr_node`。
fn skip_node(b: &[u8], at: usize, end: usize) -> Result<usize, String> {
    let mut c = NodeCur::new(b, at, end);
    let tag = c.u8()?;
    match tag {
        1 | 12 => {
            c.skip(8)?;
            c.pos()?;
        }
        2 => {
            c.skip(4)?;
            c.pos()?;
        }
        3 => {
            c.skip(1)?;
            c.pos()?;
        }
        4 => {
            c.skip(4)?;
            c.skip(4)?;
            c.skip(2)?;
            let n = c.u32()? as usize;
            c.skip(n.checked_mul(4).ok_or_else(|| "VAR_REF 索引表溢出".to_string())?)?;
            c.pos()?;
        }
        5 => {
            c.skip(4)?;
            c.skip(4)?;
            c.skip(4)?;
            c.pos()?;
        }
        6 => {
            c.skip(4)?;
            c.skip(1)?;
            let n = c.u32()? as usize;
            c.skip(n.checked_mul(4).ok_or_else(|| "FUNC_CALL 实参表溢出".to_string())?)?;
            c.pos()?;
        }
        7 | 8 => {
            c.skip(4)?;
            c.skip(4)?;
            c.pos()?;
        }
        9 | 10 => {
            c.skip(4)?;
            c.skip(4)?;
            c.skip(4)?;
            c.skip(1)?;
            c.pos()?;
        }
        11 => {
            let n = c.u32()? as usize;
            if n > 1_000_000 {
                return Err(format!("FORM_STRING 部件数异常: {n}"));
            }
            for _ in 0..n {
                let part = c.u8()?;
                match part {
                    1 => c.skip(4)?,
                    2 => {
                        c.skip(4)?;
                        let conv = c.u8()?;
                        match conv {
                            1 | 2 => {
                                c.skip(4)?;
                                c.skip(1)?;
                            }
                            3 => {
                                c.skip(4)?;
                                c.skip(4)?;
                            }
                            other => return Err(format!("未知格式转换标签 {other}")),
                        }
                    }
                    other => return Err(format!("未知格式部件标签 {other}")),
                }
            }
            c.pos()?;
        }
        other => return Err(format!("未知表达式标签 {other}")),
    }
    Ok(c.at)
}

impl Image {
    pub fn open(path: &str, enum_blob: &[u8]) -> Result<Image, String> {
        let enums = parse_enum_blob(enum_blob)?;
        let p = Path::new(path);
        let erbc_path: PathBuf = if p.is_dir() {
            p.join("program.erbc")
        } else {
            p.to_path_buf()
        };
        let idx_path = erbc_path.with_file_name("program.stmt.idx");
        let file = File::open(&erbc_path).map_err(|e| format!("打开 {} 失败: {e}", erbc_path.display()))?;
        // SAFETY: 只读映射；语料/产物在装载期不被改写，文件句柄生命周期由 Mmap 持有。
        let erbc = unsafe { Mmap::map(&file) }.map_err(|e| format!("映射 {} 失败: {e}", erbc_path.display()))?;
        if erbc.len() < 10 || &erbc[0..4] != b"ERBC" {
            return Err("erbc 魔数不符".to_string());
        }
        let version = u16::from_le_bytes([erbc[4], erbc[5]]);
        // v1 段表 7 槽、v2 追加段 7/8（call_args / param_names），段 0..6 逐字节同构
        // （ErbcFormat.kt:20-27, 98-100）；本模块只读段 3，两版共用同一解析路径。
        if version != 1 && version != 2 {
            return Err(format!("erbc 版本不支持: {version}"));
        }
        let sc = u16::from_le_bytes([erbc[8], erbc[9]]) as usize;
        if sc <= 3 {
            return Err(format!("erbc 段数非法: {sc}"));
        }
        let hdr = 10usize + 4 * sc;
        if hdr > erbc.len() {
            return Err("erbc 段表越界".to_string());
        }
        let sec3_off = rd_u32(&erbc, 10 + 4 * 3)? as usize;
        if sec3_off == 0 || sec3_off >= erbc.len() {
            return Err("erbc 缺语句段".to_string());
        }
        let sec3_end = if sc > 4 {
            let o4 = rd_u32(&erbc, 10 + 4 * 4)? as usize;
            if o4 > sec3_off && o4 <= erbc.len() {
                o4
            } else {
                erbc.len()
            }
        } else {
            erbc.len()
        };
        let node_count = rd_u32(&erbc, sec3_off)?;
        let stmt_count = rd_u32(&erbc, sec3_off + 4)?;
        let str_count = rd_u32(&erbc, sec3_off + 8)?;
        let str_data_len = rd_u32(&erbc, sec3_off + 12)? as usize;
        let str_offsets = sec3_off + 16;
        let offs_bytes = (str_count as usize)
            .checked_add(1)
            .and_then(|n| n.checked_mul(4))
            .ok_or_else(|| "串池偏移表溢出".to_string())?;
        let str_data = str_offsets
            .checked_add(offs_bytes)
            .ok_or_else(|| "串池偏移溢出".to_string())?;
        let table_end = str_data
            .checked_add(str_data_len)
            .ok_or_else(|| "串池数据溢出".to_string())?;
        if table_end > sec3_end || table_end > erbc.len() {
            return Err("语句段串池越界".to_string());
        }
        let mut at = table_end;
        for i in 0..node_count {
            at = skip_node(&erbc, at, sec3_end)
                .map_err(|e| format!("语句段第 {i}/{node_count} 个节点：{e}"))?;
        }
        let record_from = at;

        let idx_file = File::open(&idx_path).map_err(|e| format!("打开 {} 失败: {e}", idx_path.display()))?;
        // SAFETY: 同 erbc，只读映射。
        let idx = unsafe { Mmap::map(&idx_file) }.map_err(|e| format!("映射 {} 失败: {e}", idx_path.display()))?;
        let need = 24usize
            .checked_add((stmt_count as usize).checked_mul(4).ok_or_else(|| "侧车偏移表溢出".to_string())?)
            .ok_or_else(|| "侧车偏移表溢出".to_string())?;
        if idx.len() < need {
            return Err(format!("语句侧车过短: {} < {need}", idx.len()));
        }
        if &idx[0..8] != b"ERSTMT01" {
            return Err("语句侧车魔数不符".to_string());
        }
        let idx_ver = rd_u32(&idx, 8)?;
        if idx_ver != 2 {
            return Err(format!("语句侧车版本不支持: {idx_ver}"));
        }
        let idx_count = rd_u32(&idx, 12)?;
        if idx_count != stmt_count {
            return Err(format!("语句侧车条数不符: {idx_count} != {stmt_count}"));
        }
        let record_region = sec3_end - record_from;
        let mut prev = 0u32;
        for i in 0..stmt_count {
            let off = rd_u32(&idx, 24 + 4 * i as usize)?;
            if i == 0 {
                if off != 0 {
                    return Err("语句侧车首偏移非 0".to_string());
                }
            } else if off <= prev {
                return Err(format!("语句侧车偏移非递增: idx {i} {off} <= {prev}"));
            }
            if off as usize >= record_region {
                return Err(format!("语句侧车偏移越界: idx {i} {off} >= {record_region}"));
            }
            prev = off;
        }

        Ok(Image {
            erbc,
            idx,
            node_count,
            stmt_count,
            record_from,
            sec3_end,
            str_count,
            str_offsets,
            str_data,
            str_data_len,
            enums,
        })
    }

    fn str_bytes(&self, id: u32) -> Result<&[u8], String> {
        if id >= self.str_count {
            return Err(format!("语句段串池下标越界: {id}（长 {}）", self.str_count));
        }
        let a = rd_u32(&self.erbc, self.str_offsets + 4 * id as usize)? as usize;
        let b = rd_u32(&self.erbc, self.str_offsets + 4 * (id as usize + 1))? as usize;
        if a > b || b > self.str_data_len {
            return Err(format!("语句段串池区间非法: id {id} [{a},{b})"));
        }
        Ok(&self.erbc[self.str_data + a..self.str_data + b])
    }

    /// 严格 UTF-8 解码（与 Kotlin `StrictUtf8` 同口径：拒绝过长编码/代理项/越界码点/截断），
    /// 直接借用 mmap 串池字节，不分配。
    fn str_ref(&self, id: u32) -> Result<&str, String> {
        let bytes = self.str_bytes(id)?;
        std::str::from_utf8(bytes).map_err(|_| "非法 UTF-8 序列（严格解码失败）".to_string())
    }

    pub fn build_block(&self, from: u32, until: u32) -> Result<BlockData<'_>, String> {
        if from > until || until > self.stmt_count {
            return Err(format!(
                "语句区间非法: [{from}, {until}) 超出 {}",
                self.stmt_count
            ));
        }
        let n = (until - from) as usize;
        let mut ctx = BuildCtx::new(self, n);
        for i in from..until {
            let rel = rd_u32(&self.idx, 24 + 4 * i as usize)? as usize;
            let off = self.record_from + rel;
            if off >= self.sec3_end {
                return Err(format!("语句记录偏移越界: {i}"));
            }
            let rec = &self.erbc[off..self.sec3_end];
            let (line, op) = ctx
                .parse_statement(rec)
                .map_err(|e| format!("语句记录 {i}（偏移 {}）：{e}", off))?;
            ctx.ops.push(op);
            ctx.lines.push(line);
        }
        ctx.heads.push(ctx.stream.len() as i32);
        Ok(BlockData {
            ops: ctx.ops,
            heads: ctx.heads,
            lines: ctx.lines,
            stream: ctx.stream,
            extra_ids: ctx.extra_ids,
            strings: ctx.strings,
        })
    }

    pub fn node_count(&self) -> u32 {
        self.node_count
    }
    pub fn stmt_count(&self) -> u32 {
        self.stmt_count
    }

    /// 只读取第 `index` 条语句记录的首字节（`StmtTag`），不解析整条语句。
    /// 用于按语句类别定向抽样与全量函数段发现；仍是只读、不缓存。
    pub fn statement_tag(&self, index: u32) -> Result<u8, String> {
        if index >= self.stmt_count {
            return Err(format!(
                "语句下标越界: {index}（共 {} 条）",
                self.stmt_count
            ));
        }
        let rel = rd_u32(&self.idx, 24 + 4 * index as usize)? as usize;
        let off = self.record_from + rel;
        if off >= self.sec3_end {
            return Err(format!("语句记录偏移越界: {index}"));
        }
        Ok(self.erbc[off])
    }
}

impl BlockData<'_> {
    /// 调试用紧凑二进制（旧 v1 协议；JNI 走直传数组路径 `buildBlock` 不再经它，
    /// 仅留给 Rust 侧测试/诊断核对块内容）。
    #[allow(dead_code)]
    pub fn serialize(&self) -> Vec<u8> {
        const MAGIC: i32 = 0x544C_464E; // "NFLT" little-endian
        let mut out = Vec::with_capacity(
            24 + 4 * (self.ops.len() * 3 + 1 + self.stream.len() + self.extra_ids.len())
                + self
                    .strings
                    .iter()
                    .map(|(_, s)| 4 + s.len())
                    .sum::<usize>(),
        );
        fn put(out: &mut Vec<u8>, v: i32) {
            out.extend_from_slice(&v.to_le_bytes());
        }
        put(&mut out, MAGIC);
        put(&mut out, 1);
        put(&mut out, self.ops.len() as i32);
        put(&mut out, self.stream.len() as i32);
        put(&mut out, self.extra_ids.len() as i32);
        put(&mut out, self.strings.len() as i32);
        for &v in &self.ops {
            put(&mut out, v);
        }
        for &v in &self.heads {
            put(&mut out, v);
        }
        for &v in &self.lines {
            put(&mut out, v);
        }
        for &v in &self.stream {
            put(&mut out, v);
        }
        for &v in &self.extra_ids {
            put(&mut out, v);
        }
        for (_, s) in &self.strings {
            put(&mut out, s.len() as i32);
            out.extend_from_slice(s.as_bytes());
        }
        out
    }
}

struct Cur<'a> {
    b: &'a [u8],
    at: usize,
}

impl<'a> Cur<'a> {
    fn new(b: &'a [u8]) -> Self {
        Self { b, at: 0 }
    }
    fn take(&mut self, n: usize) -> Result<&'a [u8], String> {
        let e = self.at.checked_add(n).ok_or_else(|| "记录游标溢出".to_string())?;
        if e > self.b.len() {
            return Err(format!("记录读到 {} 越界（段长 {}）", e, self.b.len()));
        }
        let s = &self.b[self.at..e];
        self.at = e;
        Ok(s)
    }
    fn u8(&mut self) -> Result<u8, String> {
        Ok(self.take(1)?[0])
    }
    fn u16(&mut self) -> Result<u16, String> {
        let s = self.take(2)?;
        Ok(u16::from_le_bytes([s[0], s[1]]))
    }
    fn u32(&mut self) -> Result<u32, String> {
        let s = self.take(4)?;
        Ok(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
    }
    fn i32(&mut self) -> Result<i32, String> {
        Ok(self.u32()? as i32)
    }
    fn i64(&mut self) -> Result<i64, String> {
        let s = self.take(8)?;
        Ok(i64::from_le_bytes([
            s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7],
        ]))
    }
    fn f64_bits(&mut self) -> Result<u64, String> {
        let s = self.take(8)?;
        Ok(u64::from_le_bytes([
            s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7],
        ]))
    }
    fn count(&mut self) -> Result<usize, String> {
        let n = self.u32()?;
        if n > 100_000_000 {
            return Err(format!("列表条数异常: {n}"));
        }
        Ok(n as usize)
    }
}

struct BuildCtx<'a> {
    img: &'a Image,
    ops: Vec<i32>,
    heads: Vec<i32>,
    lines: Vec<i32>,
    stream: Vec<i32>,
    strings: Vec<(u32, &'a str)>,
    string_map: HashMap<&'a str, i32>,
    extra_ids: Vec<i32>,
    extra_map: HashMap<u32, i32>,
    str_cache: HashMap<u32, &'a str>,
    code_cache: HashMap<u32, i32>,
    arg_type_cache: HashMap<u32, i32>,
    op_cache: HashMap<u32, i32>,
}

impl<'a> BuildCtx<'a> {
    fn new(img: &'a Image, n: usize) -> Self {
        Self {
            img,
            ops: Vec::with_capacity(n),
            heads: Vec::with_capacity(n + 1),
            lines: Vec::with_capacity(n),
            stream: Vec::with_capacity(n * 12),
            strings: Vec::new(),
            string_map: HashMap::new(),
            extra_ids: Vec::new(),
            extra_map: HashMap::new(),
            str_cache: HashMap::new(),
            code_cache: HashMap::new(),
            arg_type_cache: HashMap::new(),
            op_cache: HashMap::new(),
        }
    }

    fn map_expr_opt(&mut self, raw: u32) -> Result<i32, String> {
        if raw == NONE_REF {
            return Ok(-1);
        }
        if raw >= self.img.node_count {
            return Err(format!(
                "表达式下标越界: {raw}（节点表长 {}）",
                self.img.node_count
            ));
        }
        if let Some(&idx) = self.extra_map.get(&raw) {
            return Ok(idx);
        }
        let idx = self.extra_ids.len() as i32;
        self.extra_ids.push(raw as i32);
        self.extra_map.insert(raw, idx);
        Ok(idx)
    }

    fn map_expr(&mut self, raw: u32) -> Result<i32, String> {
        if raw == NONE_REF {
            return Err("非可选表达式位出现 NONE_REF".to_string());
        }
        self.map_expr_opt(raw)
    }

    fn intern_str(&mut self, origin: u32, s: &'a str) -> i32 {
        if let Some(&idx) = self.string_map.get(s) {
            return idx;
        }
        let idx = self.strings.len() as i32;
        self.strings.push((origin, s));
        self.string_map.insert(s, idx);
        idx
    }

    /// 同块内按 strId 缓存严格解码结果（避免同一串被反复校验与哈希）。
    fn str_of(&mut self, id: u32) -> Result<&'a str, String> {
        if let Some(&s) = self.str_cache.get(&id) {
            return Ok(s);
        }
        let s = self.img.str_ref(id)?;
        self.str_cache.insert(id, s);
        Ok(s)
    }

    fn map_str(&mut self, id: u32) -> Result<i32, String> {
        let s = self.str_of(id)?;
        Ok(self.intern_str(id, s))
    }

    fn map_str_opt(&mut self, id: u32) -> Result<i32, String> {
        if id == NONE_REF {
            Ok(-1)
        } else {
            self.map_str(id)
        }
    }

    fn map_code(&mut self, id: u32) -> Result<i32, String> {
        if let Some(&v) = self.code_cache.get(&id) {
            return Ok(v);
        }
        let name = self.str_of(id)?;
        let ord = *self
            .img
            .enums
            .fn_code
            .get(name)
            .ok_or_else(|| format!("未知 FunctionCode 名: {name}"))?;
        let v = ord as i32;
        self.code_cache.insert(id, v);
        Ok(v)
    }

    fn map_arg_type(&mut self, id: u32) -> Result<i32, String> {
        if let Some(&v) = self.arg_type_cache.get(&id) {
            return Ok(v);
        }
        let name = self.str_of(id)?;
        let ord = *self
            .img
            .enums
            .arg_type
            .get(name)
            .ok_or_else(|| format!("未知 ArgType 名: {name}"))?;
        let v = ord as i32;
        self.arg_type_cache.insert(id, v);
        Ok(v)
    }

    fn map_op(&mut self, id: u32) -> Result<i32, String> {
        if let Some(&v) = self.op_cache.get(&id) {
            return Ok(v);
        }
        let name = self.str_of(id)?;
        let ord = *self
            .img
            .enums
            .operator
            .get(name)
            .ok_or_else(|| format!("未知 OperatorCode 名: {name}"))?;
        let v = ord as i32;
        self.op_cache.insert(id, v);
        Ok(v)
    }

    fn push_long(&mut self, v: i64) {
        self.stream.push(v as i32);
        self.stream.push((v >> 32) as i32);
    }

    fn push_u64_bits(&mut self, bits: u64) {
        self.stream.push(bits as u32 as i32);
        self.stream.push((bits >> 32) as u32 as i32);
    }

    fn push_bool(&mut self, b: u8) {
        self.stream.push(if b != 0 { 1 } else { 0 });
    }

    fn parse_string_list(&mut self, c: &mut Cur) -> Result<(), String> {
        let n = c.count()?;
        self.stream.push(n as i32);
        for _ in 0..n {
            let id = c.u32()?;
            let idx = self.map_str(id)?;
            self.stream.push(idx);
        }
        Ok(())
    }

    fn parse_string_list_opt(&mut self, c: &mut Cur) -> Result<(), String> {
        let raw = c.u32()?;
        if raw == NONE_REF {
            self.stream.push(-1);
            return Ok(());
        }
        if raw > 100_000_000 {
            return Err(format!("列表条数异常: {raw}"));
        }
        let n = raw as usize;
        self.stream.push(n as i32);
        for _ in 0..n {
            let id = c.u32()?;
            let idx = self.map_str(id)?;
            self.stream.push(idx);
        }
        Ok(())
    }

    fn parse_child_list(&mut self, c: &mut Cur) -> Result<(), String> {
        let n = c.count()?;
        self.stream.push(n as i32);
        for _ in 0..n {
            let raw = c.u32()?;
            let idx = self.map_expr(raw)?;
            self.stream.push(idx);
        }
        Ok(())
    }

    fn parse_child_opt_list(&mut self, c: &mut Cur) -> Result<(), String> {
        let n = c.count()?;
        self.stream.push(n as i32);
        for _ in 0..n {
            let raw = c.u32()?;
            let idx = self.map_expr_opt(raw)?;
            self.stream.push(idx);
        }
        Ok(())
    }

    fn parse_int_array(&mut self, c: &mut Cur) -> Result<(), String> {
        let n = c.count()?;
        self.stream.push(n as i32);
        for _ in 0..n {
            let v = c.i32()?;
            self.stream.push(v);
        }
        Ok(())
    }

    fn parse_long_list(&mut self, c: &mut Cur) -> Result<(), String> {
        let n = c.count()?;
        self.stream.push(n as i32);
        for _ in 0..n {
            let v = c.i64()?;
            self.push_long(v);
        }
        Ok(())
    }

    fn parse_long_list_opt(&mut self, c: &mut Cur) -> Result<(), String> {
        let raw = c.u32()?;
        if raw == NONE_REF {
            self.stream.push(-1);
            return Ok(());
        }
        if raw > 100_000_000 {
            return Err(format!("列表条数异常: {raw}"));
        }
        let n = raw as usize;
        self.stream.push(n as i32);
        for _ in 0..n {
            let v = c.i64()?;
            self.push_long(v);
        }
        Ok(())
    }

    fn parse_mixed_list(&mut self, c: &mut Cur, opt: bool) -> Result<(), String> {
        let raw = c.u32()?;
        if opt && raw == NONE_REF {
            self.stream.push(-1);
            return Ok(());
        }
        if raw > 100_000_000 {
            return Err(format!("列表条数异常: {raw}"));
        }
        let n = raw as usize;
        self.stream.push(n as i32);
        for _ in 0..n {
            let raw_expr = c.u32()?;
            let b = c.u8()?;
            let idx = self.map_expr_opt(raw_expr)?;
            self.stream.push(idx);
            self.push_bool(b);
        }
        Ok(())
    }

    fn parse_case_list(&mut self, c: &mut Cur) -> Result<(), String> {
        let n = c.count()?;
        self.stream.push(n as i32);
        for _ in 0..n {
            let ty = c.u8()?;
            if ty > 2 {
                return Err(format!("未知识别 CaseType 线值: {ty}"));
            }
            let l = c.u32()?;
            let r = c.u32()?;
            let op_id = c.u32()?;
            let l = self.map_expr_opt(l)?;
            let r = self.map_expr_opt(r)?;
            let op = self.map_op(op_id)?;
            self.stream.push(ty as i32);
            self.stream.push(l);
            self.stream.push(r);
            self.stream.push(op);
        }
        Ok(())
    }

    fn parse_expressions(&mut self, c: &mut Cur) -> Result<(), String> {
        let n = c.count()?;
        self.stream.push(n as i32);
        for _ in 0..n {
            let ty = c.u8()?;
            let mapped: i32 = match ty {
                0 => -1,
                1 => 0,
                2 => 1,
                3 => 2,
                other => return Err(format!("未知 Expressions 类型线值: {other}")),
            };
            let term = c.u32()?;
            let idx = self.map_expr_opt(term)?;
            self.stream.push(mapped);
            self.stream.push(idx);
        }
        Ok(())
    }

    fn parse_argument(&mut self, c: &mut Cur) -> Result<(), String> {
        let tag = c.u8()?;
        if tag == 0 {
            return Err("语句参数记录读到 ArgTag.NONE".to_string());
        }
        let header = c.u8()?;
        if header & 0xFC != 0 {
            return Err(format!("参数头含未知位: 0x{header:02X}"));
        }
        let is_const = header & 1 != 0;
        let (const_origin, const_text, const_int) = if header & 2 != 0 {
            let sid = c.u32()?;
            let text = self.str_of(sid)?;
            let v = c.i64()?;
            (sid, text, v)
        } else {
            (u32::MAX, "", 0i64)
        };
        let has_payload = is_const || !const_text.is_empty() || const_int != 0;
        if tag == 47 {
            return Err("扁平化不支持的参数类: HtmlPrintArgument".to_string());
        }
        self.stream.push(tag as i32);
        let out_header = (if is_const { 1 } else { 0 }) | (if has_payload { 2 } else { 0 });
        self.stream.push(out_header);
        if has_payload {
            let s = self.intern_str(const_origin, const_text);
            self.stream.push(s);
            self.push_long(const_int);
        }
        match tag {
            1 => {}
            2 => {
                let e = c.u32()?;
                let idx = self.map_expr_opt(e)?;
                self.stream.push(idx);
            }
            3 => self.parse_child_opt_list(c)?,
            4 => self.parse_expressions(c)?,
            5 => {
                let name_id = c.u32()?;
                let s = self.map_str(name_id)?;
                self.stream.push(s);
                self.parse_int_array(c)?;
                let exp = c.u32()?;
                let e = self.map_expr_opt(exp)?;
                self.stream.push(e);
            }
            6 => {
                let name_id = c.u32()?;
                let s = self.map_str(name_id)?;
                self.stream.push(s);
                self.parse_int_array(c)?;
                let val = c.u32()?;
                let v = self.map_str_opt(val)?;
                self.stream.push(v);
            }
            7 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                self.parse_child_list(c)?;
            }
            8 => self.parse_case_list(c)?,
            9 | 10 | 12 => {
                let e = c.u32()?;
                let idx = self.map_expr_opt(e)?;
                self.stream.push(idx);
            }
            11 => {
                let ref_name = c.u32()?;
                let rn = self.map_str(ref_name)?;
                self.stream.push(rn);
                let src_name = c.u32()?;
                let sn = self.map_str_opt(src_name)?;
                self.stream.push(sn);
                let src_term = c.u32()?;
                let st = self.map_expr_opt(src_term)?;
                self.stream.push(st);
                let by_name = c.u8()?;
                self.push_bool(by_name);
            }
            13 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                let a = c.u32()?;
                let a = self.map_expr_opt(a)?;
                let b = c.u32()?;
                let b = self.map_expr_opt(b)?;
                self.stream.push(d);
                self.stream.push(a);
                self.stream.push(b);
            }
            14 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                for _ in 0..4 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            15 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                let sort = c.u8()?;
                if sort > 2 {
                    return Err(format!("未知 SortOrder 线值: {sort}"));
                }
                self.stream.push(sort as i32);
                let a = c.u32()?;
                let a = self.map_expr_opt(a)?;
                let b = c.u32()?;
                let b = self.map_expr_opt(b)?;
                self.stream.push(a);
                self.stream.push(b);
            }
            16 => {
                for _ in 0..3 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            17 => {
                for _ in 0..2 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            18 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                for _ in 0..4 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            19 | 20 | 21 => {
                let f = c.u32()?;
                let f = self.map_expr_opt(f)?;
                self.stream.push(f);
                self.parse_child_opt_list(c)?;
                self.parse_child_opt_list(c)?;
            }
            22 => {
                let r = c.u32()?;
                let g = c.u32()?;
                let b = c.u32()?;
                let rgb = c.u32()?;
                if rgb != NONE_REF {
                    let x = self.map_expr_opt(rgb)?;
                    self.stream.push(-1);
                    self.stream.push(-1);
                    self.stream.push(-1);
                    self.stream.push(x);
                } else {
                    let r = self.map_expr_opt(r)?;
                    let g = self.map_expr_opt(g)?;
                    let b = self.map_expr_opt(b)?;
                    self.stream.push(r);
                    self.stream.push(g);
                    self.stream.push(b);
                    self.stream.push(-1);
                }
            }
            23 => {
                for _ in 0..2 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            24 => {
                let dt_raw = c.u32()?;
                let col_raw = c.u32()?;
                let n = c.count()?;
                let mut opts = Vec::with_capacity(n);
                for _ in 0..n {
                    opts.push(c.u8()?);
                }
                let dt = self.map_expr_opt(dt_raw)?;
                let col = self.map_expr_opt(col_raw)?;
                self.stream.push(dt);
                self.stream.push(col);
                self.stream.push(n as i32);
                for o in opts {
                    self.stream.push(o as i32);
                }
                self.parse_child_opt_list(c)?;
            }
            25 => {
                let cnt = c.u32()?;
                let cnt = self.map_expr(cnt)?;
                self.stream.push(cnt);
                for _ in 0..3 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            26 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
            }
            27 => {
                for _ in 0..2 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            28 => {
                let target = c.u32()?;
                let t = self.map_expr_opt(target)?;
                self.stream.push(t);
                let name_id = c.u32()?;
                let s = self.map_str(name_id)?;
                self.stream.push(s);
                let num = c.u32()?;
                let n = self.map_expr_opt(num)?;
                self.stream.push(n);
            }
            29 => {
                for _ in 0..3 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            30 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                for _ in 0..2 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            31 => {
                for _ in 0..3 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
                self.parse_mixed_list(c, true)?;
            }
            32 => self.parse_mixed_list(c, false)?,
            33 => self.parse_child_list(c)?,
            34 => {
                for _ in 0..2 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            35 => {
                for _ in 0..2 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
                self.parse_string_list(c)?;
            }
            36 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                let term = c.u32()?;
                let t = self.map_expr_opt(term)?;
                self.stream.push(t);
                let add = c.u8()?;
                self.push_bool(add);
            }
            37 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                self.parse_child_opt_list(c)?;
                self.parse_long_list_opt(c)?;
                self.parse_string_list_opt(c)?;
            }
            38 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                let sort = c.u8()?;
                if sort > 2 {
                    return Err(format!("未知 SortOrder 线值: {sort}"));
                }
                self.stream.push(sort as i32);
            }
            39 => {
                let target = c.u32()?;
                let t = self.map_expr_opt(target)?;
                self.stream.push(t);
                let split = c.u32()?;
                let sp = self.map_expr_opt(split)?;
                self.stream.push(sp);
                let name_id = c.u32()?;
                let s = self.map_str(name_id)?;
                self.stream.push(s);
                let num = c.u32()?;
                let n = self.map_expr_opt(num)?;
                self.stream.push(n);
            }
            40 => {
                for _ in 0..2 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            41 => {
                for _ in 0..2 {
                    let e = c.u32()?;
                    let x = self.map_expr(e)?;
                    self.stream.push(x);
                }
            }
            42 => {
                for _ in 0..6 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            43 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                let bits = c.f64_bits()?;
                self.push_u64_bits(bits);
            }
            44 => {
                let dest = c.u32()?;
                let d = self.map_expr(dest)?;
                self.stream.push(d);
                for _ in 0..3 {
                    let e = c.u32()?;
                    let x = self.map_expr_opt(e)?;
                    self.stream.push(x);
                }
            }
            45 => {
                let name_id = c.u32()?;
                let s = self.map_str(name_id)?;
                self.stream.push(s);
            }
            46 => {
                let term = c.u32()?;
                let t = self.map_expr_opt(term)?;
                self.stream.push(t);
                let bits = c.f64_bits()?;
                self.push_u64_bits(bits);
            }
            other => return Err(format!("未知参数标签 {other}")),
        }
        Ok(())
    }

    fn parse_statement(&mut self, rec: &[u8]) -> Result<(i32, i32), String> {
        let mut c = Cur::new(rec);
        let tag = c.u8()?;
        let line = c.i32()?;
        let _raw = c.u32()?;
        let code_id = c.u32()?;
        let code_ord = self.map_code(code_id)?;
        self.heads.push(self.stream.len() as i32);
        self.stream.push(tag as i32);
        self.stream.push(code_ord);
        match tag {
            2 => {
                let arg_type_id = c.u32()?;
                let ord = self.map_arg_type(arg_type_id)?;
                let suffix = c.u16()? as i32;
                let flag = c.i32()?;
                self.stream.push(ord);
                self.stream.push(suffix);
                self.stream.push(flag);
                self.parse_argument(&mut c)?;
            }
            4 => {
                let dest = c.u32()?;
                let op_id = c.u32()?;
                let d = self.map_expr(dest)?;
                let op = self.map_op(op_id)?;
                self.stream.push(d);
                self.stream.push(op);
                self.parse_argument(&mut c)?;
            }
            5 | 6 | 7 => {
                let s = c.u32()?;
                let idx = self.map_str_opt(s)?;
                self.stream.push(idx);
                self.parse_argument(&mut c)?;
            }
            9 => {
                let s = c.u32()?;
                let idx = self.map_str(s)?;
                self.stream.push(idx);
                self.parse_argument(&mut c)?;
            }
            11 => {
                let e = c.u32()?;
                let single = c.u8()?;
                let e = self.map_expr(e)?;
                self.stream.push(e);
                self.push_bool(single);
                self.parse_argument(&mut c)?;
            }
            12 | 15 | 23 => {
                let e = c.u32()?;
                let e = self.map_expr(e)?;
                self.stream.push(e);
                self.parse_argument(&mut c)?;
            }
            16 => {
                self.parse_case_list(&mut c)?;
                self.parse_argument(&mut c)?;
            }
            26 => {
                let e = c.u32()?;
                let e = self.map_expr_opt(e)?;
                self.stream.push(e);
                self.parse_argument(&mut c)?;
            }
            32 => {
                self.parse_child_opt_list(&mut c)?;
                self.parse_argument(&mut c)?;
            }
            33 => {
                let e = c.u32()?;
                let e = self.map_expr_opt(e)?;
                self.stream.push(e);
                self.parse_argument(&mut c)?;
            }
            34 => {
                let s = c.u32()?;
                let idx = self.map_str(s)?;
                self.stream.push(idx);
                self.parse_string_list(&mut c)?;
                let derived = c.u8()?;
                if derived != 0 {
                    return Err(format!("FUNC_LABEL 派生参数标签应为 0，实为 {derived}"));
                }
                self.stream.push(1);
                self.stream.push(0);
            }
            35 => {
                let s = c.u32()?;
                let idx = self.map_str(s)?;
                self.stream.push(idx);
                let derived = c.u8()?;
                if derived != 0 {
                    return Err(format!("GOTO_LABEL 派生参数标签应为 0，实为 {derived}"));
                }
                self.stream.push(1);
                self.stream.push(0);
            }
            36 => {
                let kw = c.u32()?;
                let kw_idx = self.map_str(kw)?;
                self.stream.push(kw_idx);
                self.parse_long_list(&mut c)?;
                let name = c.u32()?;
                let name_idx = self.map_str_opt(name)?;
                self.stream.push(name_idx);
                let is_str = c.u8()?;
                self.push_bool(is_str);
                let derived = c.u8()?;
                if derived != 0 {
                    return Err(format!("SHARP 派生参数标签应为 0，实为 {derived}"));
                }
                self.stream.push(1);
                self.stream.push(0);
            }
            37 => {
                let s = c.u32()?;
                let idx = self.map_str(s)?;
                self.stream.push(idx);
                self.parse_argument(&mut c)?;
            }
            1 | 3 | 8 | 10 | 13 | 14 | 17 | 18 | 19 | 20 | 21 | 22 | 24 | 25 | 27 | 28 | 29 | 30 | 31 => {
                self.parse_argument(&mut c)?;
            }
            other => return Err(format!("未知语句标签 {other}")),
        }
        Ok((line, code_ord))
    }
}

/// 纯测试/诊断入口：只开镜像并返回计数。
pub fn open_counts(path: &str, enum_blob: &[u8]) -> Result<(u32, u32), String> {
    let img = Image::open(path, enum_blob)?;
    Ok((img.node_count(), img.stmt_count()))
}
