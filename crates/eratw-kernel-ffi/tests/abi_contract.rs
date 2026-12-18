//! 只读 ABI 契约对拍（header ↔ Rust FFI ↔ wire）。
//!
//! 数据来源（编译期 `include_str!`，不执行任何写操作）：
//! - `include/eratw_kernel.h`：宏、状态枚举、`EratwByteBuf` 字段、函数原型；
//! - `src/exports.rs`：`#[no_mangle]` 导出函数签名与 `EXPORTED_FUNCTIONS` 清单；
//! - `eratw-kernel-wire/src/*.rs`：状态常量、信封/StepReport/KernelStats 文档布局表；
//! - `src/handle.rs` / `src/error.rs`：FFI 状态码定义与返回路径台账。
//!
//! 断言全部从上述文本/常量**推导**期望值，再与真实 Rust 布局、wire 编解码字节以及
//! 经 C 导出入口走出来的真实回复字节对照；不在测试里手抄第二份偏移/数值表。
//! 发现的不一致以失败暴露（反向证明：临时改错 header 常量应使本文件变红）。
#![deny(unsafe_op_in_unsafe_fn)]

use std::collections::BTreeMap;
use std::ffi::CStr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use eratw_kernel_ffi::error::STATUS_WRONG_THREAD;
use eratw_kernel_ffi::exports::{
    eratw_kernel_abi_version, eratw_kernel_abi_version_string, eratw_kernel_abort,
    eratw_kernel_buf_free, eratw_kernel_call, eratw_kernel_close, eratw_kernel_drain,
    eratw_kernel_last_error, eratw_kernel_open, EratwByteBuf, EXPORTED_FUNCTIONS,
};
use eratw_kernel_ffi::handle::EratwKernel;
use eratw_kernel_wire as w;
use eratw_kernel_wire::{
    Cmd, Event, KernelConfig, KernelStats, Reply, ReplyEnvelope, Request, StepReport, WireError,
};
use eratw_vm_exec::{
    FuncMeta, ProgramBuilder, Site, NO_EXPR, OP_PRINTV, OP_RETURN,
};

const HEADER: &str = include_str!("../include/eratw_kernel.h");
const EXPORTS_RS: &str = include_str!("../src/exports.rs");
const FFI_ERROR_RS: &str = include_str!("../src/error.rs");
const FFI_HANDLE_RS: &str = include_str!("../src/handle.rs");
const WIRE_ERROR_RS: &str = include_str!("../../eratw-kernel-wire/src/error.rs");
const WIRE_ENVELOPE_RS: &str = include_str!("../../eratw-kernel-wire/src/envelope.rs");
const WIRE_REPLY_RS: &str = include_str!("../../eratw-kernel-wire/src/reply.rs");
const WIRE_STATS_RS: &str = include_str!("../../eratw-kernel-wire/src/stats.rs");

// ---------------------------------------------------------------------------
// header 文本解析
// ---------------------------------------------------------------------------

fn normalize_ws(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// 解析 `#define <name> <numeric>`（无值宏如 include guard 被跳过；后缀 `u/U/l/L` 剥掉）。
fn parse_header_defines() -> BTreeMap<String, u64> {
    let mut out = BTreeMap::new();
    for line in HEADER.lines() {
        let t = line.trim();
        let Some(rest) = t.strip_prefix("#define ") else {
            continue;
        };
        let mut it = rest.split_whitespace();
        let (Some(name), Some(value)) = (it.next(), it.next()) else {
            continue;
        };
        let v = value.trim_end_matches(|c: char| matches!(c, 'u' | 'U' | 'l' | 'L'));
        let n = if let Some(hex) = v.strip_prefix("0x").or_else(|| v.strip_prefix("0X")) {
            u64::from_str_radix(hex, 16).expect("hex macro")
        } else {
            v.parse::<u64>().expect("decimal macro")
        };
        assert!(
            out.insert(name.to_string(), n).is_none(),
            "duplicate header macro {name}"
        );
    }
    out
}

#[derive(Debug, Clone)]
struct StatusRow {
    full: String,
    short: String,
    value: i32,
}

/// 解析 header 的 `enum { ERATW_STATUS_X = n, ... };`。
fn parse_header_statuses() -> Vec<StatusRow> {
    let mut in_enum = false;
    let mut rows = Vec::new();
    for line in HEADER.lines() {
        let t = line.trim();
        if t.starts_with("enum {") {
            in_enum = true;
            continue;
        }
        if !in_enum {
            continue;
        }
        if t.starts_with("};") {
            break;
        }
        let code = t.split("/*").next().unwrap_or("").trim();
        let code = code.trim_end_matches(',').trim();
        let Some((name, value)) = code.split_once('=') else {
            continue;
        };
        let full = name.trim().to_string();
        let short = full
            .strip_prefix("ERATW_STATUS_")
            .unwrap_or_else(|| panic!("unexpected enum member {full}"))
            .to_string();
        let value = value.trim().parse::<i32>().expect("status value");
        rows.push(StatusRow {
            full,
            short,
            value,
        });
    }
    rows
}

fn status_value(rows: &[StatusRow], short: &str) -> i32 {
    rows.iter()
        .find(|r| r.short == short)
        .unwrap_or_else(|| panic!("header missing ERATW_STATUS_{short}"))
        .value
}

#[derive(Debug)]
struct HeaderProto {
    name: String,
    ret: String,
    params: Vec<String>,
}

/// 解析 header 中的函数原型（带 `eratw_kernel_`、以 `;` 结尾的行）。
fn parse_header_prototypes() -> Vec<HeaderProto> {
    let mut out = Vec::new();
    for line in HEADER.lines() {
        let t = line.trim();
        if !t.ends_with(';') || t.starts_with('#') || !t.contains("eratw_kernel_") {
            continue;
        }
        let open = t.find('(').unwrap_or_else(|| panic!("prototype without '(': {t}"));
        let close = t.rfind(')').unwrap_or_else(|| panic!("prototype without ')': {t}"));
        let prefix = t[..open].trim();
        let name_start = prefix.find("eratw_kernel_").expect("kernel symbol in prefix");
        let tail = &prefix[name_start..];
        let name_end = tail
            .find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
            .unwrap_or(tail.len());
        let name = tail[..name_end].to_string();
        let ret = normalize_ws(&prefix[..name_start]);
        let inner = t[open + 1..close].trim();
        let params = if inner == "void" || inner.is_empty() {
            Vec::new()
        } else {
            inner
                .split(',')
                .map(|p| {
                    let p = p.trim();
                    let bytes = p.as_bytes();
                    let mut i = bytes.len();
                    while i > 0 && (bytes[i - 1].is_ascii_alphanumeric() || bytes[i - 1] == b'_') {
                        i -= 1;
                    }
                    let ctype = normalize_ws(&p[..i]);
                    assert!(!ctype.is_empty(), "param has no type: {p}");
                    ctype
                })
                .collect()
        };
        out.push(HeaderProto { name, ret, params });
    }
    out
}

/// C 类型（header 原型里出现的有限集合）→ Rust 类型。
fn c_type_to_rust(c: &str) -> String {
    match normalize_ws(c).as_str() {
        "void" => "()".to_string(),
        "uint32_t" => "u32".to_string(),
        "int32_t" => "i32".to_string(),
        "const char *" => "*const c_char".to_string(),
        "char *" => "*mut c_char".to_string(),
        "uint32_t *" => "*mut u32".to_string(),
        "const uint8_t *" => "*const u8".to_string(),
        "EratwKernel *" => "*mut EratwKernel".to_string(),
        "EratwKernel **" => "*mut *mut EratwKernel".to_string(),
        "const EratwKernel *" => "*const EratwKernel".to_string(),
        "EratwByteBuf *" => "*mut EratwByteBuf".to_string(),
        other => panic!("unmapped C type in header: {other}"),
    }
}

#[derive(Debug)]
struct RustFn {
    name: String,
    ret: String,
    params: Vec<String>,
}

/// 解析 exports.rs 里的 `#[no_mangle]` 导出函数（只认独占一行的属性，跳过文档注释里的提及）。
fn parse_exports_rs() -> Vec<RustFn> {
    let lines: Vec<&str> = EXPORTS_RS.lines().collect();
    let mut out = Vec::new();
    for (i, line) in lines.iter().enumerate() {
        if line.trim() != "#[no_mangle]" {
            continue;
        }
        let mut sig = String::new();
        for l in &lines[i + 1..] {
            sig.push_str(l.trim());
            sig.push(' ');
            if l.contains('{') {
                break;
            }
        }
        let fn_pos = sig.find("fn ").expect("fn after no_mangle");
        let after = sig[fn_pos + 3..].trim_start();
        let name_end = after
            .find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
            .expect("fn name end");
        let name = after[..name_end].to_string();
        assert!(
            name.starts_with("eratw_kernel_"),
            "unexpected no_mangle export {name}"
        );
        let open = after.find('(').expect("fn open paren");
        let bytes = after.as_bytes();
        let mut depth = 0usize;
        let mut close = None;
        for (idx, b) in bytes.iter().enumerate().skip(open) {
            match b {
                b'(' => depth += 1,
                b')' => {
                    depth -= 1;
                    if depth == 0 {
                        close = Some(idx);
                        break;
                    }
                }
                _ => {}
            }
        }
        let close = close.expect("balanced fn parens");
        let params_str = after[open + 1..close].trim();
        let params = if params_str.is_empty() {
            Vec::new()
        } else {
            params_str
                .split(',')
                .map(str::trim)
                .filter(|p| !p.is_empty())
                .map(|p| {
                    let (_, ty) = p
                        .split_once(':')
                        .unwrap_or_else(|| panic!("bad rust param {p} in {name}"));
                    normalize_ws(ty)
                })
                .collect()
        };
        let rest = after[close + 1..].trim();
        let ret = if let Some(r) = rest.strip_prefix("->") {
            let r = r.trim_start();
            let end = r.find('{').expect("fn body brace");
            normalize_ws(&r[..end])
        } else {
            "()".to_string()
        };
        out.push(RustFn { name, ret, params });
    }
    out
}

/// 解析 `typedef struct EratwByteBuf { ... } EratwByteBuf;` 的 (字段名, C 类型) 列表。
fn parse_byte_buf_fields() -> Vec<(String, String)> {
    let marker = "typedef struct EratwByteBuf {";
    let start = HEADER
        .find(marker)
        .unwrap_or_else(|| panic!("header missing {marker}"));
    let rest = &HEADER[start + marker.len()..];
    let end = rest.find('}').expect("EratwByteBuf closing brace");
    rest[..end]
        .split(';')
        .filter(|s| !s.trim().is_empty())
        .map(|f| {
            let f = f.trim();
            let bytes = f.as_bytes();
            let mut i = bytes.len();
            while i > 0 && (bytes[i - 1].is_ascii_alphanumeric() || bytes[i - 1] == b'_') {
                i -= 1;
            }
            let name = f[i..].trim().to_string();
            let ty = normalize_ws(&f[..i]);
            assert!(!name.is_empty() && !ty.is_empty(), "bad field {f}");
            (name, ty)
        })
        .collect()
}

fn align_up(n: usize, align: usize) -> usize {
    (n + align - 1) / align * align
}

/// 按 C ABI 规则从 header 字段类型推导 (偏移, 大小, 对齐)。
fn c_struct_layout(fields: &[(String, String)]) -> (Vec<(String, usize)>, usize, usize) {
    let mut offsets = Vec::new();
    let mut cur = 0usize;
    let mut max_align = 1usize;
    for (name, ty) in fields {
        let (size, align) = if ty.ends_with('*') {
            let p = std::mem::size_of::<*mut u8>();
            (p, p)
        } else {
            match ty.as_str() {
                "uint8_t" | "int8_t" | "char" => (1, 1),
                "uint16_t" | "int16_t" => (2, 2),
                "uint32_t" | "int32_t" => (4, 4),
                "uint64_t" | "int64_t" => (8, 8),
                other => panic!("unmapped C field type {other}"),
            }
        };
        cur = align_up(cur, align);
        offsets.push((name.clone(), cur));
        cur += size;
        max_align = max_align.max(align);
    }
    (offsets, align_up(cur, max_align), max_align)
}

// ---------------------------------------------------------------------------
// wire 源文本解析
// ---------------------------------------------------------------------------

/// `error.rs` 中 `pub const STATUS_*: i32 = n;`。
fn parse_wire_status_consts() -> BTreeMap<String, i32> {
    let mut out = BTreeMap::new();
    for line in WIRE_ERROR_RS.lines() {
        let t = line.trim();
        let Some(rest) = t.strip_prefix("pub const STATUS_") else {
            continue;
        };
        let (name_tail, after_colon) = rest.split_once(':').expect("status const colon");
        let value = after_colon
            .split_once('=')
            .expect("status const equals")
            .1
            .trim()
            .trim_end_matches(';')
            .trim();
        let n = value.parse::<i32>().expect("status const literal");
        out.insert(format!("STATUS_{}", name_tail.trim()), n);
    }
    out
}

/// 解析 `//!` 文档里的数字布局表（`偏移 长度 字段 ...`；长度为 `n` 的可变行记为 `None`）。
/// 遇到 offset 回到 0 视为新表。
fn parse_doc_layout_tables(src: &str) -> Vec<Vec<(usize, Option<usize>, String)>> {
    let mut tables: Vec<Vec<(usize, Option<usize>, String)>> = Vec::new();
    let mut cur: Vec<(usize, Option<usize>, String)> = Vec::new();
    for line in src.lines() {
        let t = line.trim();
        let Some(rest) = t.strip_prefix("//!") else {
            continue;
        };
        let tokens: Vec<&str> = rest.split_whitespace().collect();
        if tokens.len() < 3 {
            continue;
        }
        let Ok(offset) = tokens[0].parse::<usize>() else {
            continue;
        };
        let width = if tokens[1] == "n" {
            None
        } else {
            let Ok(w) = tokens[1].parse::<usize>() else {
                continue;
            };
            Some(w)
        };
        let name = tokens[2].trim_end_matches(',').to_string();
        if !name
            .chars()
            .next()
            .map(|c| c.is_ascii_alphabetic() || c == '_')
            .unwrap_or(false)
        {
            continue;
        }
        if offset == 0 && !cur.is_empty() {
            tables.push(std::mem::take(&mut cur));
        }
        cur.push((offset, width, name));
    }
    if !cur.is_empty() {
        tables.push(cur);
    }
    tables
}

/// 解析 reply.rs 里 StepReport 的 `[0]` / `[2..10)` 布局注释。
fn parse_step_report_doc(src: &str) -> Vec<(usize, usize, String)> {
    let mut rows = Vec::new();
    for line in src.lines() {
        let t = line.trim();
        let Some(rest) = t.strip_prefix("//!") else {
            continue;
        };
        let rest = rest.trim();
        let Some(rest) = rest.strip_prefix('[') else {
            continue;
        };
        // 单字节槽写作 `[0]`，区间槽写作 `[2..10)`：两种闭合符都要认。
        let Some(end) = rest.find(|c| c == ']' || c == ')') else {
            continue;
        };
        let spec = &rest[..end];
        let after = rest[end + 1..].trim();
        let name = after.split_whitespace().next().unwrap_or("");
        if name.is_empty()
            || !name
                .chars()
                .next()
                .map(|c| c.is_ascii_alphabetic() || c == '_')
                .unwrap_or(false)
        {
            continue;
        }
        let (start, stop) = if let Some((a, b)) = spec.split_once("..") {
            (
                a.trim().parse::<usize>().expect("range start"),
                b.trim_end_matches(')').trim().parse::<usize>().expect("range end"),
            )
        } else {
            let n = spec.trim().parse::<usize>().expect("index");
            (n, n + 1)
        };
        rows.push((start, stop, name.to_string()));
    }
    rows
}

// ---------------------------------------------------------------------------
// FFI 调用辅助
// ---------------------------------------------------------------------------

fn open_handle(cfg: &KernelConfig) -> *mut EratwKernel {
    let cfg_bytes = cfg.encode().expect("encode cfg");
    let mut k: *mut EratwKernel = std::ptr::null_mut();
    let st = unsafe {
        eratw_kernel_open(
            cfg_bytes.as_ptr(),
            cfg_bytes.len() as u32,
            &mut k as *mut *mut EratwKernel,
        )
    };
    assert_eq!(st, w::STATUS_OK, "open failed");
    assert!(!k.is_null());
    k
}

fn call_raw(k: *mut EratwKernel, bytes: &[u8]) -> (i32, Vec<u8>) {
    let mut out = EratwByteBuf::empty();
    let input = if bytes.is_empty() {
        std::ptr::NonNull::<u8>::dangling().as_ptr() as *const u8
    } else {
        bytes.as_ptr()
    };
    let st = unsafe { eratw_kernel_call(k, input, bytes.len() as u32, &mut out) };
    let raw = if out.len == 0 {
        Vec::new()
    } else {
        assert!(!out.ptr.is_null());
        unsafe { std::slice::from_raw_parts(out.ptr, out.len as usize) }.to_vec()
    };
    unsafe { eratw_kernel_buf_free(&mut out) };
    assert!(out.ptr.is_null() && out.len == 0 && out.cap == 0);
    (st, raw)
}

fn send_cmd(k: *mut EratwKernel, cmd: Cmd) -> (i32, Vec<u8>) {
    let req = cmd.request().expect("build request").encode().expect("encode request");
    call_raw(k, &req)
}

fn call_drain(k: *mut EratwKernel) -> (i32, Vec<u8>) {
    let mut out = EratwByteBuf::empty();
    let st = unsafe { eratw_kernel_drain(k, &mut out) };
    let raw = if out.len == 0 {
        Vec::new()
    } else {
        assert!(!out.ptr.is_null());
        unsafe { std::slice::from_raw_parts(out.ptr, out.len as usize) }.to_vec()
    };
    unsafe { eratw_kernel_buf_free(&mut out) };
    assert!(out.ptr.is_null() && out.len == 0 && out.cap == 0);
    (st, raw)
}

fn le_u16(b: &[u8], off: usize) -> u16 {
    u16::from_le_bytes(b[off..off + 2].try_into().unwrap())
}
fn le_u32(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes(b[off..off + 4].try_into().unwrap())
}
fn le_i32(b: &[u8], off: usize) -> i32 {
    i32::from_le_bytes(b[off..off + 4].try_into().unwrap())
}
fn le_u64(b: &[u8], off: usize) -> u64 {
    u64::from_le_bytes(b[off..off + 8].try_into().unwrap())
}

fn utf16(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn meta(name: &str, entry: u32, end: u32) -> FuncMeta {
    FuncMeta {
        name: name.to_string(),
        entry,
        end,
        local_int: 0,
        local_str: 0,
        arg_int: 0,
        arg_str: 0,
        int_required: 0,
        str_required: 0,
        int_defaults: Vec::new(),
        str_defaults: Vec::new(),
    }
}

static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

fn write_temp_erbc(b: &ProgramBuilder, tag: &str) -> PathBuf {
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!(
        "eratw-abi-contract-{}-{}-{}.erbc",
        std::process::id(),
        tag,
        seq
    ));
    let bytes = b.encode().expect("encode program");
    std::fs::write(&path, bytes).expect("write temp erbc");
    path
}

// ---------------------------------------------------------------------------
// 1. header 宏 ↔ Rust 常量 ↔ 导出函数返回值
// ---------------------------------------------------------------------------

#[test]
fn header_abi_macros_match_wire_and_exported_version() {
    let defines = parse_header_defines();
    let expected = ["ERATW_KERNEL_ABI_MAJOR", "ERATW_KERNEL_ABI_MINOR", "ERATW_KERNEL_ABI_VERSION"];
    assert_eq!(
        defines.keys().map(String::as_str).collect::<Vec<_>>(),
        expected,
        "header #define 面漂移（新增宏请同步本对拍）"
    );
    let major = defines["ERATW_KERNEL_ABI_MAJOR"];
    let minor = defines["ERATW_KERNEL_ABI_MINOR"];
    let version = defines["ERATW_KERNEL_ABI_VERSION"];
    assert!(major <= u32::MAX as u64 && minor <= u32::MAX as u64 && version <= u32::MAX as u64);
    assert_eq!(major as u32, w::ABI_MAJOR as u32);
    assert_eq!(minor as u32, w::ABI_MINOR as u32);
    assert_eq!(version as u32, w::ABI_VERSION);
    // 版本字由宏的值推导：major<<16 | minor。
    assert_eq!(version as u32, ((major as u32) << 16) | minor as u32);
    // wire 的版本字符串必须与 (major, minor) 一致且 NUL 结尾。
    let expected_str = format!("{major}.{minor}\0");
    assert_eq!(w::ABI_VERSION_STRING.as_bytes(), expected_str.as_bytes());
    // 导出的 abi_version / abi_version_string 与 header 宏一致。
    assert_eq!(eratw_kernel_abi_version(), version as u32);
    let ptr = eratw_kernel_abi_version_string();
    assert!(!ptr.is_null());
    let s = unsafe { CStr::from_ptr(ptr) }.to_str().expect("utf8 version string");
    assert_eq!(s, format!("{major}.{minor}"));
}

// ---------------------------------------------------------------------------
// 2. header 状态枚举 ↔ wire 常量/status_name ↔ ffi 12 扩展
// ---------------------------------------------------------------------------

#[test]
fn header_status_enum_matches_wire_and_ffi_extension() {
    let rows = parse_header_statuses();
    assert_eq!(rows.len(), 13, "header status enum count drifted");
    for (i, row) in rows.iter().enumerate() {
        assert_eq!(row.value, i as i32, "status enum must be dense/ordered: {row:?}");
    }
    let wire_table: &[(i32, &str)] = &[
        (w::STATUS_OK, "OK"),
        (w::STATUS_INVALID_ARG, "INVALID_ARG"),
        (w::STATUS_BAD_ABI, "BAD_ABI"),
        (w::STATUS_INVALID_HANDLE, "INVALID_HANDLE"),
        (w::STATUS_REENTRANT, "REENTRANT"),
        (w::STATUS_NOT_OPEN, "NOT_OPEN"),
        (w::STATUS_LOAD_ERROR, "LOAD_ERROR"),
        (w::STATUS_SCRIPT_ERROR, "SCRIPT_ERROR"),
        (w::STATUS_OOM, "OOM"),
        (w::STATUS_POISONED, "POISONED"),
        (w::STATUS_ABORTED, "ABORTED"),
        (w::STATUS_PANIC, "PANIC"),
    ];
    assert_eq!(wire_table.len(), 12, "wire covers status 0..=11");
    for (value, short) in wire_table {
        let row = rows
            .iter()
            .find(|r| r.short == *short)
            .unwrap_or_else(|| panic!("header missing status {short}"));
        assert_eq!(row.value, *value, "header vs wire constant mismatch for {short}");
        assert_eq!(row.full, format!("ERATW_STATUS_{short}"));
        // status_name 必须产出 header 里的完整符号名（0..=11）。
        assert_eq!(w::status_name(*value), row.full);
    }
    // 12 是 ffi 扩展，header 有、wire 0..=11 没有（wire status_name(12) = UNKNOWN）。
    let wt = rows.iter().find(|r| r.short == "WRONG_THREAD").expect("header WRONG_THREAD");
    assert_eq!(wt.value, STATUS_WRONG_THREAD);
    assert_eq!(STATUS_WRONG_THREAD, 12);
    assert_eq!(w::status_name(12), "ERATW_STATUS_UNKNOWN");
    // wire 的 ERATW_STATUS_* 别名与 STATUS_* 一值一号。
    let aliases: &[(&str, &str, i32)] = &[
        ("ERATW_STATUS_OK", "STATUS_OK", w::STATUS_OK),
        ("ERATW_STATUS_INVALID_ARG", "STATUS_INVALID_ARG", w::STATUS_INVALID_ARG),
        ("ERATW_STATUS_BAD_ABI", "STATUS_BAD_ABI", w::STATUS_BAD_ABI),
        ("ERATW_STATUS_INVALID_HANDLE", "STATUS_INVALID_HANDLE", w::STATUS_INVALID_HANDLE),
        ("ERATW_STATUS_REENTRANT", "STATUS_REENTRANT", w::STATUS_REENTRANT),
        ("ERATW_STATUS_NOT_OPEN", "STATUS_NOT_OPEN", w::STATUS_NOT_OPEN),
        ("ERATW_STATUS_LOAD_ERROR", "STATUS_LOAD_ERROR", w::STATUS_LOAD_ERROR),
        ("ERATW_STATUS_SCRIPT_ERROR", "STATUS_SCRIPT_ERROR", w::STATUS_SCRIPT_ERROR),
        ("ERATW_STATUS_OOM", "STATUS_OOM", w::STATUS_OOM),
        ("ERATW_STATUS_POISONED", "STATUS_POISONED", w::STATUS_POISONED),
        ("ERATW_STATUS_ABORTED", "STATUS_ABORTED", w::STATUS_ABORTED),
        ("ERATW_STATUS_PANIC", "STATUS_PANIC", w::STATUS_PANIC),
    ];
    for (full, short, value) in aliases {
        let row = rows.iter().find(|r| r.full == *full).expect("alias name in header");
        assert_eq!(row.value, *value);
        assert!(WIRE_ERROR_RS.contains(&format!("pub const {full}: i32 = {short};")));
    }
}

// ---------------------------------------------------------------------------
// 3. EratwByteBuf C 布局（从 header 字段类型推导）↔ Rust repr(C)
// ---------------------------------------------------------------------------

#[test]
fn byte_buf_layout_derived_from_header_matches_rust() {
    // 头文件里的指针字段按 64 位平台布局（Android arm64/x86_64、桌面 x64）；钉死前提。
    assert_eq!(std::mem::size_of::<*mut u8>(), 8, "layout contract assumes 64-bit pointers");
    let fields = parse_byte_buf_fields();
    let names: Vec<&str> = fields.iter().map(|(n, _)| n.as_str()).collect();
    assert_eq!(names, ["ptr", "len", "cap"], "EratwByteBuf field order drifted");
    let (offsets, size, align) = c_struct_layout(&fields);
    assert_eq!(offsets[0].1, std::mem::offset_of!(EratwByteBuf, ptr));
    assert_eq!(offsets[1].1, std::mem::offset_of!(EratwByteBuf, len));
    assert_eq!(offsets[2].1, std::mem::offset_of!(EratwByteBuf, cap));
    assert_eq!(size, std::mem::size_of::<EratwByteBuf>());
    assert_eq!(align, std::mem::align_of::<EratwByteBuf>());
    // 头里的 EratwKernel 必须保持不透明（不能提前长出一个 C 可见 struct 体）。
    assert!(HEADER.contains("typedef struct EratwKernel EratwKernel;"));
    assert!(
        !HEADER.contains("struct EratwKernel {"),
        "EratwKernel must stay opaque in the public header"
    );
}

// ---------------------------------------------------------------------------
// 4. 导出符号面：header 声明 ↔ #[no_mangle] fn ↔ EXPORTED_FUNCTIONS，签名类型逐项核对
// ---------------------------------------------------------------------------

#[test]
fn header_declarations_match_no_mangle_exports_and_signatures() {
    let protos = parse_header_prototypes();
    let rust_fns = parse_exports_rs();
    let mut declared: Vec<String> = protos.iter().map(|p| p.name.clone()).collect();
    let mut exported_rs: Vec<String> = rust_fns.iter().map(|f| f.name.clone()).collect();
    let mut listed: Vec<String> = EXPORTED_FUNCTIONS.iter().map(|s| s.to_string()).collect();
    declared.sort();
    exported_rs.sort();
    listed.sort();
    assert_eq!(declared.len(), protos.len(), "duplicate header function declaration");
    assert_eq!(exported_rs.len(), rust_fns.len(), "duplicate #[no_mangle] export");
    assert_eq!(listed.len(), EXPORTED_FUNCTIONS.len(), "duplicate EXPORTED_FUNCTIONS entry");
    assert_eq!(declared, exported_rs, "header declarations vs #[no_mangle] fns");
    assert_eq!(declared, listed, "header declarations vs EXPORTED_FUNCTIONS");
    // M0 冻结面实际为 9 个函数：header 原型 / #[no_mangle] / EXPORTED_FUNCTIONS 三方一致。
    assert_eq!(declared.len(), 9, "M0 exported function count drifted");
    // 每个函数的返回类型与参数类型逐一对照（C 类型映射成 Rust 类型后比较）。
    for proto in &protos {
        let rf = rust_fns
            .iter()
            .find(|f| f.name == proto.name)
            .unwrap_or_else(|| panic!("no Rust export for {}", proto.name));
        assert_eq!(
            c_type_to_rust(&proto.ret),
            rf.ret,
            "return type mismatch for {}",
            proto.name
        );
        let c_params: Vec<String> = proto.params.iter().map(|t| c_type_to_rust(t)).collect();
        assert_eq!(c_params, rf.params, "parameter types mismatch for {}", proto.name);
    }
}

// ---------------------------------------------------------------------------
// 5. 状态码台账：header 每个状态都在 wire/ffi 有定义，并有可达的返回路径引用
// ---------------------------------------------------------------------------

#[test]
fn status_code_ledger_defines_and_references_every_header_code() {
    let rows = parse_header_statuses();
    let wire_consts = parse_wire_status_consts();
    assert_eq!(wire_consts.len(), 12, "wire error.rs 应定义 STATUS_0..=11 共 12 个常量");
    let ffi_src = format!("{FFI_ERROR_RS}\n{EXPORTS_RS}\n{FFI_HANDLE_RS}");
    for row in &rows {
        let wire_const = format!("STATUS_{}", row.short);
        if row.value <= 11 {
            assert_eq!(
                wire_consts.get(&wire_const).copied(),
                Some(row.value),
                "wire definition mismatch for {}",
                row.full
            );
            assert!(
                WIRE_ERROR_RS.contains(&format!(
                    "pub const ERATW_STATUS_{}: i32 = {wire_const};",
                    row.short
                )),
                "wire missing ERATW alias for {}",
                row.full
            );
            assert!(
                FFI_ERROR_RS.contains(&row.full) && FFI_ERROR_RS.contains(&wire_const),
                "ffi error.rs does not re-export {}",
                row.full
            );
            if row.short == "BAD_ABI" {
                // BAD_ABI 在 ffi 不是字面返回，而是经 WireError::status_code() 映射：
                // 断言两边映射都存在。
                assert!(WIRE_ERROR_RS.contains("WireError::AbiMismatch { .. } => STATUS_BAD_ABI"));
                assert!(EXPORTS_RS.contains("e.status_code()"));
            } else {
                assert!(
                    ffi_src.contains(&wire_const),
                    "ffi sources have no return-path reference for {}",
                    row.full
                );
            }
        } else {
            assert_eq!(row.short, "WRONG_THREAD");
            assert_eq!(row.value, STATUS_WRONG_THREAD);
            assert!(!wire_consts.contains_key("STATUS_WRONG_THREAD"));
            assert!(FFI_ERROR_RS.contains("pub const STATUS_WRONG_THREAD: i32 = 12;"));
            assert!(EXPORTS_RS.contains("STATUS_WRONG_THREAD"));
        }
    }
}

// ---------------------------------------------------------------------------
// 6. wire 错误 → 状态映射（行为 + header 值）
// ---------------------------------------------------------------------------

#[test]
fn wire_error_status_mapping_uses_header_values() {
    let rows = parse_header_statuses();
    let invalid_arg = status_value(&rows, "INVALID_ARG");
    let bad_abi = status_value(&rows, "BAD_ABI");
    let variants = [
        WireError::Truncated { at: 0, need: 1, have: 0 },
        WireError::LengthOverflow { at: 0, declared: 8, available: 0 },
        WireError::TrailingBytes { at: 4, extra: 1 },
        WireError::InvalidTag { field: "x", value: 9 },
        WireError::UnknownOp { op: 99 },
        WireError::EncodeTooLong { field: "x", len: 1, max: 0 },
    ];
    for e in &variants {
        assert_eq!(e.status_code(), invalid_arg, "default mapping for {e:?}");
    }
    let abi = WireError::AbiMismatch {
        got_major: 2,
        got_minor: 0,
        expected_major: w::ABI_MAJOR,
        expected_minor: w::ABI_MINOR,
    };
    assert_eq!(abi.status_code(), bad_abi);
}

// ---------------------------------------------------------------------------
// 7. wire 文档布局表 ↔ 真实编码字节（信封 / StepReport / KernelStats）
// ---------------------------------------------------------------------------

#[test]
fn wire_documented_layouts_match_encoded_bytes() {
    // --- 信封：从 envelope.rs 注释表解析出两张表 ---
    let tables = parse_doc_layout_tables(WIRE_ENVELOPE_RS);
    assert_eq!(tables.len(), 2, "envelope layout tables drifted: {tables:?}");
    let req_table = tables
        .iter()
        .find(|t| t.iter().any(|(_, _, n)| n == "abi_major"))
        .expect("request table");
    let rep_table = tables
        .iter()
        .find(|t| t.iter().any(|(_, _, n)| n == "status"))
        .expect("reply table");
    let fixed_end = |t: &Vec<(usize, Option<usize>, String)>| -> usize {
        let mut end = 0;
        for (off, width, _) in t {
            if let Some(w) = width {
                end = end.max(off + w);
            }
        }
        end
    };
    let req_header = req_table
        .iter()
        .find(|(_, w, n)| w.is_none() && n == "payload")
        .map(|(o, _, _)| *o)
        .expect("request payload offset");
    assert_eq!(req_header, fixed_end(req_table));
    assert_eq!(req_header, w::REQUEST_HEADER_LEN);
    let rep_header = rep_table
        .iter()
        .find(|(_, w, n)| w.is_none() && n == "reply")
        .map(|(o, _, _)| *o)
        .expect("reply payload offset");
    assert_eq!(rep_header, fixed_end(rep_table));
    assert_eq!(rep_header, w::REPLY_HEADER_LEN);
    assert_eq!(w::EVENT_HEADER_LEN, 8);

    // 请求真实编码：逐字段按文档偏移核对。
    let req = Request::new(w::OP_STEP, vec![0xAA, 0xBB, 0xCC]);
    let rb = req.encode().unwrap();
    assert_eq!(rb.len(), req_header + req.payload.len());
    for (off, width, name) in req_table {
        let Some(wdt) = width else {
            assert_eq!(name, "payload");
            assert_eq!(&rb[*off..*off + req.payload.len()], &req.payload[..]);
            continue;
        };
        let wdt = *wdt;
        let expect: Vec<u8> = match name.as_str() {
            "abi_major" => req.abi_major.to_le_bytes().to_vec(),
            "abi_minor" => req.abi_minor.to_le_bytes().to_vec(),
            "op" => req.op.to_le_bytes().to_vec(),
            "payload_len" => (req.payload.len() as u32).to_le_bytes().to_vec(),
            "payload" => req.payload.clone(),
            other => panic!("unexpected request field {other}"),
        };
        assert_eq!(expect.len(), wdt, "width mismatch for {name}");
        assert_eq!(&rb[*off..*off + wdt], &expect[..], "request field {name} at {off}");
    }

    // 回复真实编码（带事件）：逐字段按文档偏移核对。
    let events = vec![Event::new(7, vec![9, 9])];
    let rep = ReplyEnvelope::ok_with_events(w::REPLY_STEP, vec![1, 2, 3], events.clone());
    let rp = rep.encode().unwrap();
    for (off, width, name) in rep_table {
        let Some(wdt) = width else {
            assert_eq!(name, "reply");
            assert_eq!(&rp[*off..*off + rep.reply.len()], &rep.reply[..]);
            continue;
        };
        let wdt = *wdt;
        let expect: Vec<u8> = match name.as_str() {
            "status" => rep.status.to_le_bytes().to_vec(),
            "reply_tag" => rep.reply_tag.to_le_bytes().to_vec(),
            "reply_len" => (rep.reply.len() as u32).to_le_bytes().to_vec(),
            "events_count" => (rep.events.len() as u32).to_le_bytes().to_vec(),
            "reply" => rep.reply.clone(),
            other => panic!("unexpected reply field {other}"),
        };
        assert_eq!(expect.len(), wdt, "width mismatch for {name}");
        assert_eq!(&rp[*off..*off + wdt], &expect[..], "reply field {name} at {off}");
    }
    let ev_start = rep_header + rep.reply.len();
    assert_eq!(rp.len(), ev_start + w::EVENT_HEADER_LEN + 2);
    assert_eq!(le_u32(&rp, ev_start), 7);
    assert_eq!(le_u32(&rp, ev_start + 4), 2);
    assert_eq!(&rp[ev_start + 8..], &[9, 9]);
    assert_eq!(ReplyEnvelope::decode(&rp).unwrap(), rep);

    // --- StepReport：解析 reply.rs 的 [offset] / [a..b) 注释 ---
    let step_rows = parse_step_report_doc(WIRE_REPLY_RS);
    let step_names: Vec<&str> = step_rows.iter().map(|(_, _, n)| n.as_str()).collect();
    assert_eq!(step_names, ["yield_kind", "value_kind", "int", "executed", "console_seq"]);
    let mut cursor = 0usize;
    for (start, stop, name) in &step_rows {
        assert_eq!(*start, cursor, "StepReport doc gap before {name}");
        assert!(*stop > *start);
        cursor = *stop;
    }
    assert_eq!(cursor, w::STEP_REPORT_WIRE_LEN);
    let sr = StepReport {
        yield_kind: w::YieldKind::Aborted,
        value_kind: w::ValueKind::Int,
        int: -0x0102_0304_0506_0708,
        executed: 0x1122_3344_5566_7788,
        console_seq: 0x99AA_BBCC_DDEE_FF00,
    };
    let sb = sr.encode();
    assert_eq!(sb.len(), w::STEP_REPORT_WIRE_LEN);
    for (start, stop, name) in &step_rows {
        let expect: Vec<u8> = match name.as_str() {
            "yield_kind" => vec![sr.yield_kind.to_u8()],
            "value_kind" => vec![sr.value_kind.to_u8()],
            "int" => sr.int.to_le_bytes().to_vec(),
            "executed" => sr.executed.to_le_bytes().to_vec(),
            "console_seq" => sr.console_seq.to_le_bytes().to_vec(),
            other => panic!("unexpected StepReport field {other}"),
        };
        assert_eq!(expect.len(), stop - start, "width mismatch for {name}");
        assert_eq!(&sb[*start..*stop], &expect[..], "StepReport field {name}");
    }
    assert_eq!(StepReport::decode(&sb).unwrap(), sr);

    // --- KernelStats：解析 stats.rs 注释中的偏移/长度表 ---
    let stat_tables = parse_doc_layout_tables(WIRE_STATS_RS);
    assert_eq!(stat_tables.len(), 1, "stats layout table drifted: {stat_tables:?}");
    let stat_rows = &stat_tables[0];
    let mut covered = vec![false; w::STATS_WIRE_LEN];
    for (off, width, _) in stat_rows {
        let wdt = width.expect("stats fields all fixed width");
        assert!(*off + wdt <= w::STATS_WIRE_LEN, "stats field overruns table");
        for slot in &mut covered[*off..*off + wdt] {
            assert!(!*slot, "overlapping stats fields at {off}");
            *slot = true;
        }
    }
    assert!(covered.iter().all(|c| *c), "stats doc table does not cover 170 bytes");
    let s = KernelStats {
        abi_major: 0x0102,
        abi_minor: 0x0304,
        heap_used: 0x1112_1314_1516_1718,
        heap_peak: 0x2122_2324_2526_2728,
        alloc_count: 0x3132_3334_3536_3738,
        heap_soft_limit: 0x4142_4344_4546_4748,
        class_committed: [
            0x5152_5354_5556_5758,
            0x6162_6364_6566_6768,
            0x7172_7374_7576_7778,
            0x8182_8384_8586_8788,
            0x9192_9394_9596_9798,
            0xA1A2_A3A4_A5A6_A7A8,
            0xB1B2_B3B4_B5B6_B7B8,
            0xC1C2_C3C4_C5C6_C7C8,
        ],
        mapped_program_bytes: 0xD1D2_D3D4_D5D6_D7D8,
        program_strings_bytes: 0xE1E2_E3E4_E5E6_E7E8,
        block_window_bytes: 0xF1F2_F3F4_F5F6_F7F8,
        block_blocks: 0xA1A2_A3A4,
        variables_bytes: 0xB1B2_B3B4_B5B6_B7B8,
        strings_live_bytes: 0xC1C2_C3C4_C5C6_C7C8,
        strings_live_count: 0xD1D2_D3D4_D5D6_D7D8,
        console_bytes: 0xE1E2_E3E4_E5E6_E7E8,
        module_bytes: 0xF1F2_F3F4_F5F6_F7F8,
        poisoned: 0x5A,
        poison_class: 0xA5,
    };
    let stb = s.encode();
    assert_eq!(stb.len(), w::STATS_WIRE_LEN);
    for (off, width, name) in stat_rows {
        let wdt = width.unwrap();
        let expect: Vec<u8> = match name.as_str() {
            "abi_major" => s.abi_major.to_le_bytes().to_vec(),
            "abi_minor" => s.abi_minor.to_le_bytes().to_vec(),
            "heap_used" => s.heap_used.to_le_bytes().to_vec(),
            "heap_peak" => s.heap_peak.to_le_bytes().to_vec(),
            "alloc_count" => s.alloc_count.to_le_bytes().to_vec(),
            "heap_soft_limit" => s.heap_soft_limit.to_le_bytes().to_vec(),
            "class_committed" => s
                .class_committed
                .iter()
                .flat_map(|v| v.to_le_bytes())
                .collect(),
            "mapped_program_bytes" => s.mapped_program_bytes.to_le_bytes().to_vec(),
            "program_strings_bytes" => s.program_strings_bytes.to_le_bytes().to_vec(),
            "block_window_bytes" => s.block_window_bytes.to_le_bytes().to_vec(),
            "block_blocks" => s.block_blocks.to_le_bytes().to_vec(),
            "variables_bytes" => s.variables_bytes.to_le_bytes().to_vec(),
            "strings_live_bytes" => s.strings_live_bytes.to_le_bytes().to_vec(),
            "strings_live_count" => s.strings_live_count.to_le_bytes().to_vec(),
            "console_bytes" => s.console_bytes.to_le_bytes().to_vec(),
            "module_bytes" => s.module_bytes.to_le_bytes().to_vec(),
            "poisoned" => vec![s.poisoned],
            "poison_class" => vec![s.poison_class],
            other => panic!("unexpected KernelStats field {other}"),
        };
        assert_eq!(expect.len(), wdt, "width mismatch for {name}");
        assert_eq!(&stb[*off..*off + wdt], &expect[..], "KernelStats field {name} at {off}");
    }
    assert_eq!(KernelStats::decode(&stb).unwrap(), s);
}

// ---------------------------------------------------------------------------
// 8. wire op → reply tag 映射（静态面）
// ---------------------------------------------------------------------------

#[test]
fn op_reply_map_is_total_and_names_are_stable() {
    // 每个 M0 op 都应有 reply_tag_for_op，且与 Reply 变体包成信封后的 tag 一致。
    let cases: [(u32, &str, Reply); 6] = [
        (w::OP_LOAD_ARTIFACT, "OP_LOAD_ARTIFACT", Reply::Load(w::LoadReply { program_id: 1 })),
        (
            w::OP_CALL_FUNCTION,
            "OP_CALL_FUNCTION",
            Reply::Step(StepReport::returned(false, 0, 1, 0)),
        ),
        (w::OP_STEP, "OP_STEP", Reply::Step(StepReport::returned(false, 0, 1, 0))),
        (w::OP_GET_CONSOLE, "OP_GET_CONSOLE", Reply::Console(Default::default())),
        (w::OP_SET_HEAP_LIMIT, "OP_SET_HEAP_LIMIT", Reply::Empty),
        (w::OP_STATS, "OP_STATS", Reply::Stats(KernelStats::default())),
    ];
    let mut ops: Vec<u32> = Vec::new();
    for (op, op_name_expected, reply) in &cases {
        ops.push(*op);
        assert_eq!(w::op_name(*op), *op_name_expected);
        assert!(wire_lib_rs_contains_op(op_name_expected), "lib.rs missing {op_name_expected}");
        let env = reply.envelope().expect("reply envelope");
        assert_eq!(env.status, w::STATUS_OK);
        assert_eq!(env.reply_tag, reply.tag());
        assert_eq!(
            w::reply_tag_for_op(*op),
            Some(env.reply_tag),
            "op->reply mapping for {op_name_expected}"
        );
        assert!(reply.reply_tag_name_is_consistent());
    }
    ops.sort_unstable();
    for pair in ops.windows(2) {
        assert!(pair[0] < pair[1], "duplicate op tag in mapping cases");
    }
    for unknown in [0u32, 7, 99, u32::MAX] {
        assert_eq!(w::reply_tag_for_op(unknown), None);
        assert_eq!(w::op_name(unknown), "OP_UNKNOWN");
    }
    // 命令的 op() 必须落在映射表里。
    let cmds = [
        Cmd::LoadArtifact(Default::default()),
        Cmd::CallFunction(Default::default()),
        Cmd::Step(Default::default()),
        Cmd::GetConsole(Default::default()),
        Cmd::SetHeapLimit(Default::default()),
        Cmd::Stats,
    ];
    for cmd in &cmds {
        let op = cmd.op();
        assert!(w::reply_tag_for_op(op).is_some(), "cmd {cmd:?} op {op} unmapped");
        assert_eq!(w::Cmd::decode(op, &cmd.encode_payload().unwrap()).unwrap(), *cmd);
    }
}

// 小工具：在 wire/src/lib.rs 里找 `pub const <name>: u32 =`。
fn wire_lib_rs_contains_op(name: &str) -> bool {
    WIRE_LIB_RS.contains(&format!("pub const {name}: u32 = "))
}
const WIRE_LIB_RS: &str = include_str!("../../eratw-kernel-wire/src/lib.rs");

trait ReplyTagNameCheck {
    fn reply_tag_name_is_consistent(&self) -> bool;
}
impl ReplyTagNameCheck for Reply {
    fn reply_tag_name_is_consistent(&self) -> bool {
        match (w::reply_tag_name(self.tag()), self) {
            ("REPLY_EMPTY", Reply::Empty)
            | ("REPLY_LOAD", Reply::Load(_))
            | ("REPLY_STEP", Reply::Step(_))
            | ("REPLY_CONSOLE", Reply::Console(_))
            | ("REPLY_STATS", Reply::Stats(_)) => true,
            _ => false,
        }
    }
}

// ---------------------------------------------------------------------------
// 9. FFI 真实字节：状态信封、drain、open/call/stats/heaplimit
// ---------------------------------------------------------------------------

#[test]
fn ffi_error_and_stats_reply_bytes_match_wire_and_header() {
    let statuses = parse_header_statuses();
    let not_open = status_value(&statuses, "NOT_OPEN");
    let invalid_arg = status_value(&statuses, "INVALID_ARG");
    let bad_abi = status_value(&statuses, "BAD_ABI");
    let ok = status_value(&statuses, "OK");

    let cfg = KernelConfig {
        heap_soft_limit_bytes: 0x1122_3344_5566_7788,
        ..Default::default()
    };
    let k = open_handle(&cfg);

    // 9.1 未装载 Step/CallFunction/GetConsole → NOT_OPEN，且 out 为 16B 错误信封。
    let preload_cmds = [
        Cmd::Step(Default::default()),
        Cmd::CallFunction(Default::default()),
        Cmd::GetConsole(Default::default()),
    ];
    for cmd in preload_cmds {
        let (st, raw) = send_cmd(k, cmd);
        assert_eq!(st, not_open);
        assert_eq!(raw.len(), w::REPLY_HEADER_LEN, "error envelope must have no reply/events");
        assert_eq!(le_i32(&raw, 0), not_open);
        assert_eq!(le_u32(&raw, 4), 0);
        assert_eq!(le_u32(&raw, 8), 0);
        assert_eq!(le_u32(&raw, 12), 0);
        assert_eq!(ReplyEnvelope::decode(&raw).unwrap(), ReplyEnvelope::error(not_open));
    }

    // 9.2 空/截断请求 → INVALID_ARG（header 值 1），错误信封。
    let (st, raw) = call_raw(k, &[]);
    assert_eq!(st, invalid_arg);
    assert_eq!(raw.len(), w::REPLY_HEADER_LEN);
    assert_eq!(le_i32(&raw, 0), invalid_arg);
    assert_eq!(ReplyEnvelope::decode(&raw).unwrap(), ReplyEnvelope::error(invalid_arg));

    // 9.3 abi_major=2 的合法请求 → BAD_ABI（header 值 2）。
    let bad_abi_req = Cmd::Stats
        .request_with_abi(2, 0)
        .unwrap()
        .encode()
        .unwrap();
    let (st, raw) = call_raw(k, &bad_abi_req);
    assert_eq!(st, bad_abi);
    assert_eq!(raw.len(), w::REPLY_HEADER_LEN);
    assert_eq!(le_i32(&raw, 0), bad_abi);
    assert_eq!(ReplyEnvelope::decode(&raw).unwrap(), ReplyEnvelope::error(bad_abi));

    // 9.4 drain：无事件空信封（16B 全零），与 ReplyEnvelope::drain(vec![]) 逐字节同。
    let (st, raw) = call_drain(k);
    assert_eq!(st, ok);
    let expected_drain = ReplyEnvelope::drain(Vec::new()).encode().unwrap();
    assert_eq!(raw, expected_drain);
    assert_eq!(raw.len(), w::REPLY_HEADER_LEN);

    // 9.5 OP_SET_HEAP_LIMIT → REPLY_EMPTY（tag 0、无载荷、16B）。
    let limit = 0x0BAD_BEEF_CAFE_F00Du64;
    let (st, raw) = send_cmd(k, Cmd::SetHeapLimit(w::SetHeapLimit { bytes: limit }));
    assert_eq!(st, ok);
    assert_eq!(raw.len(), w::REPLY_HEADER_LEN);
    assert_eq!(le_i32(&raw, 0), ok);
    assert_eq!(le_u32(&raw, 4), w::REPLY_EMPTY);
    assert_eq!(w::reply_tag_for_op(w::OP_SET_HEAP_LIMIT), Some(le_u32(&raw, 4)));
    assert_eq!(le_u32(&raw, 8), 0);
    assert_eq!(le_u32(&raw, 12), 0);

    // 9.6 OP_STATS → REPLY_STATS + 170B KernelStats；FFI 回复字节 == wire 重编码字节。
    let (st, raw) = send_cmd(k, Cmd::Stats);
    assert_eq!(st, ok);
    assert_eq!(raw.len(), w::REPLY_HEADER_LEN + w::STATS_WIRE_LEN);
    assert_eq!(le_i32(&raw, 0), ok);
    let reply_tag = le_u32(&raw, 4);
    assert_eq!(reply_tag, w::REPLY_STATS);
    assert_eq!(w::reply_tag_for_op(w::OP_STATS), Some(reply_tag));
    assert_eq!(le_u32(&raw, 8) as usize, w::STATS_WIRE_LEN);
    assert_eq!(le_u32(&raw, 12), 0);
    let payload = &raw[w::REPLY_HEADER_LEN..];
    let stats = KernelStats::decode(payload).expect("stats payload decodes");
    assert_eq!(stats.heap_soft_limit, limit);
    assert_eq!(stats.abi_major, w::ABI_MAJOR);
    assert_eq!(stats.abi_minor, w::ABI_MINOR);
    assert_eq!(le_u16(payload, 0), w::ABI_MAJOR);
    assert_eq!(le_u16(payload, 2), w::ABI_MINOR);
    // 从 stats.rs 文档表里找 heap_soft_limit 的偏移，不手抄 28。
    let stat_table = &parse_doc_layout_tables(WIRE_STATS_RS)[0];
    let hp_off = stat_table
        .iter()
        .find(|(_, _, n)| n == "heap_soft_limit")
        .map(|(o, _, _)| *o)
        .expect("stats doc has heap_soft_limit");
    assert_eq!(le_u64(payload, hp_off), limit);
    let env = ReplyEnvelope::decode(&raw).unwrap();
    assert_eq!(env, ReplyEnvelope::ok(reply_tag, payload.to_vec()));
    let reencoded = Reply::Stats(stats.clone()).envelope().unwrap().encode().unwrap();
    assert_eq!(raw, reencoded, "FFI stats reply bytes must equal wire re-encode");
    assert_eq!(Reply::decode(env.reply_tag, &env.reply).unwrap(), Reply::Stats(stats));

    unsafe { eratw_kernel_close(k) };
}

// ---------------------------------------------------------------------------
// 10. FFI 真实字节：load / call / console 全链路 op→reply 对应 wire 定义
// ---------------------------------------------------------------------------

fn build_print() -> ProgramBuilder {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let v3 = b.int_const(3);
    let v7 = b.int_const(7);
    b.add_func(meta("MAIN", 0, 3));
    b.add_stmt(OP_PRINTV, Site::PrintValue { expr: v3, newline: true });
    b.add_stmt(OP_PRINTV, Site::PrintValue { expr: v7, newline: false });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    b
}

#[test]
fn ffi_load_call_console_reply_bytes_match_wire_layout() {
    let cfg = KernelConfig::default();
    let k = open_handle(&cfg);
    let img = build_print();
    let path = write_temp_erbc(&img, "print");

    // LoadArtifact → REPLY_LOAD{program_id:u64}（8B 载荷）。
    let path_text = utf16(path.to_str().expect("utf8 path"));
    let (st, raw) = send_cmd(
        k,
        Cmd::LoadArtifact(w::LoadArtifact {
            erbc: path_text,
            meta: Vec::new(),
            stmt_idx: Vec::new(),
        }),
    );
    assert_eq!(st, w::STATUS_OK);
    assert_eq!(raw.len(), w::REPLY_HEADER_LEN + 8);
    assert_eq!(le_i32(&raw, 0), w::STATUS_OK);
    let load_tag = le_u32(&raw, 4);
    assert_eq!(load_tag, w::REPLY_LOAD);
    assert_eq!(w::reply_tag_for_op(w::OP_LOAD_ARTIFACT), Some(load_tag));
    assert_eq!(le_u32(&raw, 8), 8);
    assert_eq!(le_u32(&raw, 12), 0);
    let load_payload = &raw[w::REPLY_HEADER_LEN..];
    let load_reply = w::LoadReply::decode(load_payload).unwrap();
    assert_ne!(load_reply.program_id, 0);
    assert_eq!(le_u64(load_payload, 0), load_reply.program_id);

    // CallFunction → REPLY_STEP + StepReport（26B）。
    let (st, raw) = send_cmd(
        k,
        Cmd::CallFunction(w::CallFunction {
            name: utf16("MAIN"),
            max_instructions: 100,
            now_ms: 0,
        }),
    );
    assert_eq!(st, w::STATUS_OK);
    assert_eq!(raw.len(), w::REPLY_HEADER_LEN + w::STEP_REPORT_WIRE_LEN);
    assert_eq!(le_u32(&raw, 4), w::REPLY_STEP);
    assert_eq!(w::reply_tag_for_op(w::OP_CALL_FUNCTION), Some(le_u32(&raw, 4)));
    assert_eq!(le_u32(&raw, 8) as usize, w::STEP_REPORT_WIRE_LEN);
    assert_eq!(le_u32(&raw, 12), 0);
    let step_payload = &raw[w::REPLY_HEADER_LEN..];
    let report = StepReport::decode(step_payload).expect("StepReport decodes");
    assert_eq!(report.yield_kind, w::YieldKind::Returned);
    assert_eq!(report.value_kind, w::ValueKind::None);
    assert!(report.executed > 0, "MAIN executed at least one statement");
    assert!(report.console_seq >= 2, "two PRINTV statements advanced console_seq");
    // FFI 真实字节 == wire StepReport 重编码（偏移/字段宽度由 wire 编码器定义）。
    assert_eq!(step_payload, report.encode().as_slice());
    // 逐字段按 reply.rs 文档注释表核对。
    let step_rows = parse_step_report_doc(WIRE_REPLY_RS);
    for (start, stop, name) in &step_rows {
        let expect: Vec<u8> = match name.as_str() {
            "yield_kind" => vec![report.yield_kind.to_u8()],
            "value_kind" => vec![report.value_kind.to_u8()],
            "int" => report.int.to_le_bytes().to_vec(),
            "executed" => report.executed.to_le_bytes().to_vec(),
            "console_seq" => report.console_seq.to_le_bytes().to_vec(),
            other => panic!("unexpected StepReport field {other}"),
        };
        assert_eq!(&step_payload[*start..*stop], &expect[..]);
    }

    // GetConsole → REPLY_CONSOLE + ConsoleDelta。
    let (st, raw) = send_cmd(k, Cmd::GetConsole(w::GetConsole { since_seq: 0 }));
    assert_eq!(st, w::STATUS_OK);
    assert_eq!(le_u32(&raw, 4), w::REPLY_CONSOLE);
    assert_eq!(w::reply_tag_for_op(w::OP_GET_CONSOLE), Some(le_u32(&raw, 4)));
    let console_payload = &raw[w::REPLY_HEADER_LEN..];
    let delta = w::ConsoleDelta::decode(console_payload).expect("ConsoleDelta decodes");
    assert_eq!(le_u32(&raw, 8) as usize, console_payload.len());
    assert_eq!(le_u32(&raw, 12), 0);
    assert_eq!(console_payload, delta.encode().unwrap().as_slice());
    let texts: Vec<String> = delta
        .chunks
        .iter()
        .filter(|c| c.kind == w::PrintKind::Text)
        .map(|c| String::from_utf16(&c.text).unwrap())
        .collect();
    assert_eq!(texts, vec!["3".to_string(), "7".to_string()]);
    assert!(delta
        .chunks
        .iter()
        .any(|c| c.kind == w::PrintKind::Newline));
    assert_eq!(w::PRINT_KIND_TEXT, w::PrintKind::Text.to_u8());
    assert_eq!(w::PRINT_KIND_NEWLINE, w::PrintKind::Newline.to_u8());

    // abi_version 导出与 header 宏的调用面交叉（经 extern "C" 调用）。
    assert_eq!(eratw_kernel_abi_version(), w::ABI_VERSION);
    unsafe { eratw_kernel_abort(k) }; // 允许，无副作用检查（仅确认导出可调用）
    let _ = eratw_kernel_last_error; // 引用导出符号（已有行为测试覆盖）

    unsafe { eratw_kernel_close(k) };
    let _ = std::fs::remove_file(&path);
}

// 引用其余导出函数以确认它们存在于链接面（行为由既有 ffi.rs / bad_artifact.rs 覆盖）。
#[allow(dead_code)]
fn exported_symbol_references() {
    let _ = eratw_kernel_buf_free;
    let _ = eratw_kernel_drain;
}
