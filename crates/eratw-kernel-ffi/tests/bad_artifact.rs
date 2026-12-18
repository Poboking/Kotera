//! M0-5 坏产物拒收面（契约 §4.6）：magic 错 / 截断 / version 不匹配 / flags 不一致
//! 四个坏样本各自 `ERATW_STATUS_LOAD_ERROR`、进程不 panic、last_error 非空稳定前缀，
//! 且坏产物**不** Poison 会话（之后仍可装载好产物并调用）。
#![deny(unsafe_op_in_unsafe_fn)]

use std::ffi::c_char;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use eratw_kernel_ffi::exports::{
    eratw_kernel_buf_free, eratw_kernel_call, eratw_kernel_close, eratw_kernel_last_error,
    eratw_kernel_open, EratwByteBuf,
};
use eratw_kernel_ffi::handle::EratwKernel;
use eratw_kernel_wire as w;
use eratw_kernel_wire::{Cmd, KernelConfig, ReplyEnvelope};
use eratw_vm_exec::{FuncMeta, ProgramBuilder, Site, NO_EXPR, OP_RETURN};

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

fn cfg() -> KernelConfig {
    KernelConfig {
        log_level: 0,
        heap_soft_limit_bytes: 0,
        window_max_blocks: 0,
        flags: w::KERNEL_FLAGS_NONE,
        log_path: None,
    }
}

fn good_bytes() -> Vec<u8> {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    b.add_func(meta("MAIN", 0, 1));
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    b.encode().expect("encode good image")
}

fn write_temp(bytes: &[u8], tag: &str) -> PathBuf {
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!(
        "eratw-bad-{}-{}-{}.erbc",
        std::process::id(),
        tag,
        seq
    ));
    std::fs::write(&path, bytes).expect("write temp erbc");
    path
}

fn open_raw() -> *mut EratwKernel {
    let cfg_bytes = cfg().encode().expect("encode cfg");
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

fn last_error(k: *mut EratwKernel) -> String {
    let mut buf = [0u8; 512];
    let mut len: u32 = 0;
    let st = unsafe {
        eratw_kernel_last_error(k, buf.as_mut_ptr() as *mut c_char, buf.len() as u32, &mut len)
    };
    assert_eq!(st, w::STATUS_OK);
    let n = (len as usize).min(buf.len());
    String::from_utf8_lossy(&buf[..n]).into_owned()
}

/// 走一遍「写坏文件 → open → LoadArtifact → 断言 LOAD_ERROR 与稳定前缀 → 会话未 Poison →
/// Stats 仍 OK → close」，返回 last_error 文本。
fn load_bad(bytes: &[u8], tag: &str, expect_contains: &str) -> String {
    let path = write_temp(bytes, tag);
    let path_str = path.to_str().expect("utf8 path").to_string();
    let k = open_raw();
    unsafe {
        let (st, _env) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(&path_str),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_LOAD_ERROR, "tag={tag}");
        let msg = last_error(k);
        assert!(
            msg.starts_with("load: bad artifact: "),
            "tag={tag} msg={msg:?}"
        );
        assert!(msg.contains(expect_contains), "tag={tag} msg={msg:?}");
        // 坏产物不 Poison：Stats 仍 OK 且 poisoned=0
        let (st, env) = send(k, Cmd::Stats);
        assert_eq!(st, w::STATUS_OK, "tag={tag}");
        match eratw_kernel_wire::Reply::decode(env.reply_tag, &env.reply).expect("decode stats") {
            eratw_kernel_wire::Reply::Stats(s) => {
                assert_eq!(s.poisoned, 0, "tag={tag}");
            }
            other => panic!("expected Stats, got {other:?}"),
        }
        // 未装载 ⇒ CallFunction 报 NOT_OPEN
        let (st, _env) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 10,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_NOT_OPEN, "tag={tag}");
        eratw_kernel_close(k);
    }
    let _ = std::fs::remove_file(&path);
    // 上次断言后 last_error 会被 NOT_OPEN 覆盖；重新用一个新会话取稳定前缀文本
    let path2 = write_temp(bytes, tag);
    let path2_str = path2.to_str().expect("utf8 path").to_string();
    let k2 = open_raw();
    let out = unsafe {
        let (st, _env) = send(
            k2,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(&path2_str),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_LOAD_ERROR);
        let m = last_error(k2);
        eratw_kernel_close(k2);
        m
    };
    let _ = std::fs::remove_file(&path2);
    out
}

#[test]
fn bad_artifact_magic() {
    let mut bytes = good_bytes();
    bytes[0] = b'X';
    let msg = load_bad(&bytes, "magic", "bad magic");
    assert!(msg.starts_with("load: bad artifact: bad magic"));
}

#[test]
fn bad_artifact_truncated_header() {
    let mut bytes = good_bytes();
    bytes.truncate(10);
    let msg = load_bad(&bytes, "trunc", "truncated header");
    assert!(msg.starts_with("load: bad artifact: truncated header"));
}

#[test]
fn bad_artifact_version_mismatch() {
    let mut bytes = good_bytes();
    bytes[4] = 0x63; // 99 LE 低字节
    bytes[5] = 0x00;
    let msg = load_bad(&bytes, "version", "unsupported version");
    assert!(msg.starts_with("load: bad artifact: unsupported version"));
}

#[test]
fn bad_artifact_flags_mismatch() {
    let mut bytes = good_bytes();
    bytes[6] = 1;
    bytes[7] = 0;
    let msg = load_bad(&bytes, "flags", "bad flags");
    assert!(msg.starts_with("load: bad artifact: bad flags"));
}

#[test]
fn bad_artifact_does_not_poison_session() {
    // 坏产物之后再装好产物仍成功并可调用（未被锁死）
    let mut bad = good_bytes();
    bad[0] = b'X';
    let bad_path = write_temp(&bad, "nopoison");
    let bad_str = bad_path.to_str().unwrap().to_string();
    let good_path = write_temp(&good_bytes(), "nopoison-good");
    let good_str = good_path.to_str().unwrap().to_string();
    let k = open_raw();
    unsafe {
        let (st, _env) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(&bad_str),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_LOAD_ERROR);
        let (st, _env) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(&good_str),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_OK, "last_error={}", last_error(k));
        let (st, env) = send(k, Cmd::CallFunction(w::CallFunction {
            name: text("MAIN"),
            max_instructions: 10,
            now_ms: 0,
        }));
        assert_eq!(st, w::STATUS_OK, "env={env:?}");
        eratw_kernel_close(k);
    }
    let _ = std::fs::remove_file(&bad_path);
    let _ = std::fs::remove_file(&good_path);
}
