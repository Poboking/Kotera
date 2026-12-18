//! M0-7 定向单测（契约 §4.6）：`OP_STATS` 打开后返回可填字段（`mapped_program_bytes > 0`、
//! `program_strings_bytes`、`block_blocks`、固定 170 字节布局），`OP_SET_HEAP_LIMIT` 可调且
//! 后续 charge 生效。
#![deny(unsafe_op_in_unsafe_fn)]

use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use eratw_kernel_ffi::exports::{
    eratw_kernel_buf_free, eratw_kernel_call, eratw_kernel_close, eratw_kernel_last_error,
    eratw_kernel_open, EratwByteBuf,
};
use eratw_kernel_ffi::handle::EratwKernel;
use eratw_kernel_wire as w;
use eratw_kernel_wire::{Cmd, KernelConfig, KernelStats, Reply, ReplyEnvelope};
use eratw_vm_exec::{
    FuncMeta, ProgramBuilder, Site, VarRef, NO_EXPR, OP_ASSIGN, OP_RETURN,
};

static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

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

fn text(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn cfg(limit: u64) -> KernelConfig {
    KernelConfig {
        log_level: 0,
        heap_soft_limit_bytes: limit,
        window_max_blocks: 0,
        flags: w::KERNEL_FLAGS_NONE,
        log_path: None,
    }
}

fn write_temp(b: &ProgramBuilder, tag: &str) -> PathBuf {
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!(
        "eratw-stats-{}-{}-{}.erbc",
        std::process::id(),
        tag,
        seq
    ));
    std::fs::write(&path, b.encode().expect("encode image")).expect("write temp erbc");
    path
}

fn open_raw(limit: u64) -> *mut EratwKernel {
    let cfg_bytes = cfg(limit).encode().expect("encode cfg");
    let mut k: *mut EratwKernel = std::ptr::null_mut();
    let st = unsafe {
        eratw_kernel_open(
            cfg_bytes.as_ptr(),
            cfg_bytes.len() as u32,
            &mut k as *mut *mut EratwKernel,
        )
    };
    assert_eq!(st, w::STATUS_OK);
    assert!(!k.is_null());
    k
}

unsafe fn send(k: *mut EratwKernel, cmd: Cmd) -> (i32, ReplyEnvelope) {
    let req = cmd.request().expect("build req").encode().expect("encode req");
    let mut out = EratwByteBuf::empty();
    let status = unsafe { eratw_kernel_call(k, req.as_ptr(), req.len() as u32, &mut out) };
    let bytes: &[u8] = if out.len == 0 {
        &[]
    } else {
        unsafe { std::slice::from_raw_parts(out.ptr, out.len as usize) }
    };
    let env = ReplyEnvelope::decode(bytes).expect("decode reply envelope");
    unsafe { eratw_kernel_buf_free(&mut out) };
    (status, env)
}

fn stats_of(k: *mut EratwKernel) -> KernelStats {
    unsafe {
        let (st, env) = send(k, Cmd::Stats);
        assert_eq!(st, w::STATUS_OK, "Stats must be OK");
        match Reply::decode(env.reply_tag, &env.reply).expect("decode stats reply") {
            Reply::Stats(s) => s,
            other => panic!("expected Stats, got {other:?}"),
        }
    }
}

fn load(k: *mut EratwKernel, b: &ProgramBuilder, tag: &str) -> PathBuf {
    let path = write_temp(b, tag);
    let p = path.to_str().expect("utf8 path").to_string();
    unsafe {
        let (st, env) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(&p),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_OK, "load failed: env={env:?}");
    }
    path
}

fn build_simple_with_string() -> ProgramBuilder {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let _s = b.str_const("abc"); // 3 UTF-16 units → align8(12 + 2*3) = 24
    b.set_block_blocks(3);
    b.add_func(meta("MAIN", 0, 1));
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    b
}

fn build_string_charge() -> ProgramBuilder {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let s = b.str_const("abcdefghij"); // 10 units → align8(12 + 20) = 32
    let mut m = meta("MAIN", 0, 2);
    m.local_str = 1;
    b.add_func(m);
    b.add_stmt(
        OP_ASSIGN,
        Site::Assign {
            dst: VarRef::LocalStr(0),
            expr: s,
        },
    );
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    b
}

#[test]
fn stats_after_load_reports_image_fields_with_fixed_layout() {
    let b = build_simple_with_string();
    let k = open_raw(0);
    let path = load(k, &b, "simple");
    unsafe {
        let s = stats_of(k);
        assert_eq!(s.abi_major, 1);
        assert_eq!(s.abi_minor, 0);
        assert!(s.mapped_program_bytes > 0, "mapped={}", s.mapped_program_bytes);
        assert_eq!(s.program_strings_bytes, 24);
        assert_eq!(s.block_blocks, 3);
        assert_eq!(s.block_window_bytes, 0);
        assert_eq!(s.heap_soft_limit, 0);
        assert_eq!(s.poisoned, 0);
        // 固定布局 170 字节
        let bytes = s.encode();
        assert_eq!(bytes.len(), w::STATS_WIRE_LEN);
        assert_eq!(KernelStats::decode(&bytes).expect("stats decode"), s);
        // 编解码往返后字段一致
        eratw_kernel_close(k);
    }
    let _ = std::fs::remove_file(&path);
}

#[test]
fn set_heap_limit_changes_reported_limit_and_blocks_charge() {
    let b = build_string_charge();
    let k = open_raw(0);
    let path = load(k, &b, "charge");
    unsafe {
        // 初始不限（0 = 未设软上限）
        assert_eq!(stats_of(k).heap_soft_limit, 0);
        // 调紧到 24：变量类已占 8，字符串 32 的 charge 应超限
        let (st, _env) = send(k, Cmd::SetHeapLimit(w::SetHeapLimit { bytes: 24 }));
        assert_eq!(st, w::STATUS_OK);
        assert_eq!(stats_of(k).heap_soft_limit, 24);

        let (st, _env) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 100,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_OOM, "charge must honor updated limit");

        let s = stats_of(k);
        assert_eq!(s.poisoned, 1);
        assert_eq!(s.poison_class, 3, "poison class = STRINGS");
        let mut buf = [0u8; 256];
        let mut len: u32 = 0;
        assert_eq!(
            eratw_kernel_last_error(
                k,
                buf.as_mut_ptr() as *mut std::ffi::c_char,
                buf.len() as u32,
                &mut len
            ),
            w::STATUS_OK
        );
        let msg = String::from_utf8_lossy(&buf[..(len as usize).min(buf.len())]).into_owned();
        assert!(
            msg.starts_with("class=3 requested=32 committed=8 limit=24"),
            "msg={msg:?}"
        );
        eratw_kernel_close(k);
    }
    let _ = std::fs::remove_file(&path);
}

#[test]
fn raising_heap_limit_before_charge_lets_call_succeed() {
    let b = build_string_charge();
    let k = open_raw(24);
    let path = load(k, &b, "raise");
    unsafe {
        assert_eq!(stats_of(k).heap_soft_limit, 24);
        let (st, _env) = send(k, Cmd::SetHeapLimit(w::SetHeapLimit { bytes: 0 }));
        assert_eq!(st, w::STATUS_OK);
        assert_eq!(stats_of(k).heap_soft_limit, 0);
        let (st, _env) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 100,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_OK, "limit=0 means unlimited");
        let s = stats_of(k);
        assert_eq!(s.poisoned, 0);
        eratw_kernel_close(k);
    }
    let _ = std::fs::remove_file(&path);
}

#[test]
fn set_heap_limit_before_load_is_accepted_and_sticks() {
    // 契约里 SetHeapLimit 是会话级配置（§2.3 / §2.5.3）：在 LoadArtifact 之前设置也生效，
    // 供解码期 ProgramStrings/BlockWindow 预算使用；这里断言它写入并反映进 Stats。
    let k = open_raw(0);
    unsafe {
        let (st, _env) = send(k, Cmd::SetHeapLimit(w::SetHeapLimit { bytes: 16 }));
        assert_eq!(st, w::STATUS_OK);
        assert_eq!(stats_of(k).heap_soft_limit, 16);
        eratw_kernel_close(k);
    }
}
