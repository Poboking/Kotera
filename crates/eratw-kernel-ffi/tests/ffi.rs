//! FFI 行为定向单测：句柄生命周期 / wire 收发 / 预算续跑 / OOM 锁存 / 跨线程 /
//! 错误缓冲与 panic 兜底入口（契约 §4.3 / §4.6 / design §7.5）。
//!
//! 每个用例自带临时 `program.erbc` 文件；退出时删掉。单线程会话：每个用例在自己的线程
//! 里 open→…→close，跨线程用例只让 abort 跨线程（契约允许）。
#![deny(unsafe_op_in_unsafe_fn)]

use std::ffi::{c_char, CStr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use eratw_kernel_ffi::exports::{
    eratw_kernel_abort, eratw_kernel_buf_free, eratw_kernel_call, eratw_kernel_close,
    eratw_kernel_drain, eratw_kernel_last_error, eratw_kernel_open, EratwByteBuf,
};
use eratw_kernel_ffi::handle::{EratwKernel, KERNEL_MAGIC};
use eratw_kernel_wire as w;
use eratw_kernel_wire::{Cmd, GetConsole, KernelConfig, Reply, ReplyEnvelope};
use eratw_vm_exec::{
    FuncMeta, ProgramBuilder, Site, VarRef, NO_EXPR, OP_ASSIGN, OP_JUMP, OP_PRINTV, OP_RETURN,
};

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

fn cfg(heap_soft_limit_bytes: u64) -> KernelConfig {
    KernelConfig {
        log_level: 0,
        heap_soft_limit_bytes,
        window_max_blocks: 0,
        flags: w::KERNEL_FLAGS_NONE,
        log_path: None,
    }
}

static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

fn write_temp_erbc(b: &ProgramBuilder, tag: &str) -> PathBuf {
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let path = std::env::temp_dir().join(format!(
        "eratw-ffi-{}-{}-{}.erbc",
        std::process::id(),
        tag,
        seq
    ));
    let bytes = b.encode().expect("encode image");
    std::fs::write(&path, bytes).expect("write temp erbc");
    path
}

fn text(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn open_raw(cfg: &KernelConfig) -> *mut EratwKernel {
    let cfg_bytes = cfg.encode().expect("encode cfg");
    let mut k: *mut EratwKernel = std::ptr::null_mut();
    let st = unsafe {
        eratw_kernel_open(
            cfg_bytes.as_ptr(),
            cfg_bytes.len() as u32,
            &mut k as *mut *mut EratwKernel,
        )
    };
    assert_eq!(st, w::STATUS_OK, "open must succeed");
    assert!(!k.is_null());
    k
}

unsafe fn send(k: *mut EratwKernel, cmd: Cmd) -> (i32, ReplyEnvelope, usize) {
    let req = cmd.request().expect("build request").encode().expect("encode req");
    let mut out = EratwByteBuf::empty();
    let status = unsafe { eratw_kernel_call(k, req.as_ptr(), req.len() as u32, &mut out) };
    let bytes: &[u8] = if out.len == 0 {
        &[]
    } else {
        assert!(!out.ptr.is_null());
        unsafe { std::slice::from_raw_parts(out.ptr, out.len as usize) }
    };
    let env = ReplyEnvelope::decode(bytes).expect("reply envelope must decode");
    let raw_len = out.len as usize;
    unsafe { eratw_kernel_buf_free(&mut out) };
    assert!(out.ptr.is_null());
    assert_eq!(out.len, 0);
    (status, env, raw_len)
}

unsafe fn load(k: *mut EratwKernel, b: &ProgramBuilder, tag: &str) -> PathBuf {
    let path = write_temp_erbc(b, tag);
    let path_str = path.to_str().expect("utf8 temp path");
    let (st, env, _) = unsafe {
        send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(path_str),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        )
    };
    assert_eq!(st, w::STATUS_OK, "load failed: status={st} env={env:?}");
    path
}

fn reply(env: &ReplyEnvelope) -> Reply {
    Reply::decode(env.reply_tag, &env.reply).expect("decode typed reply")
}

fn step_report(env: &ReplyEnvelope) -> w::StepReport {
    match reply(env) {
        Reply::Step(r) => r,
        other => panic!("expected Step reply, got {other:?}"),
    }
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

fn build_counter(n: usize) -> ProgramBuilder {
    let mut b = ProgramBuilder::new();
    b.globals(1, 0);
    let zero = b.int_const(0);
    let one = b.int_const(1);
    let g = b.var_expr(VarRef::GlobalInt(0));
    let inc = b.binary(eratw_vm_exec::EXPR_ADD, g, one);
    b.add_func(meta("MAIN", 0, (2 + n) as u32));
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: zero });
    for _ in 0..n {
        b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::GlobalInt(0), expr: inc });
    }
    b.add_stmt(OP_RETURN, Site::Return { expr: g });
    b
}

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

fn build_oom(heap_limit: u64) -> ProgramBuilder {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    let s = b.str_const("abcdefghij"); // 10 units → align8(12+20)=32
    let mut m = meta("MAIN", 0, 2);
    m.local_str = 1;
    b.add_func(m);
    b.add_stmt(OP_ASSIGN, Site::Assign { dst: VarRef::LocalStr(0), expr: s });
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    let _ = heap_limit;
    b
}

fn build_spin_and_ok() -> ProgramBuilder {
    let mut b = ProgramBuilder::new();
    b.globals(0, 0);
    b.add_func(meta("SPIN", 0, 1));
    b.add_stmt(OP_JUMP, Site::Jump { target: 0 });
    b.add_func(meta("OK", 1, 2));
    b.add_stmt(OP_RETURN, Site::Return { expr: NO_EXPR });
    b
}

// ---------- 1. 版本与 open/close 生命周期 ----------

#[test]
fn abi_version_and_double_close_safe() {
    assert_eq!(eratw_kernel_ffi::eratw_kernel_abi_version(), 0x0001_0000);
    let s = eratw_kernel_ffi::eratw_kernel_abi_version_string();
    assert_eq!(unsafe { CStr::from_ptr(s) }.to_str().unwrap(), "1.0");
    let k = open_raw(&cfg(0));
    unsafe {
        eratw_kernel_close(k);
        eratw_kernel_close(std::ptr::null_mut());
    }
}

#[test]
fn open_rejects_bad_cfg_without_deref() {
    let mut out: *mut EratwKernel = 0x1 as *mut EratwKernel;
    unsafe {
        // null cfg
        assert_eq!(
            eratw_kernel_open(std::ptr::null(), 0, &mut out),
            w::STATUS_INVALID_ARG
        );
        assert!(out.is_null());
        // truncated cfg
        let bad = [0u8; 3];
        out = 0x1 as *mut EratwKernel;
        assert_eq!(
            eratw_kernel_open(bad.as_ptr(), bad.len() as u32, &mut out),
            w::STATUS_INVALID_ARG
        );
        assert!(out.is_null());
        // null out
        let cfg = cfg(0).encode().unwrap();
        assert_eq!(
            eratw_kernel_open(cfg.as_ptr(), cfg.len() as u32, std::ptr::null_mut()),
            w::STATUS_INVALID_ARG
        );
        // 错 abi 的 cfg？cfg 本身无 abi 头；多余字节被 decode 拒收。
        let mut long = cfg.clone();
        long.push(0xFF);
        out = 0x1 as *mut EratwKernel;
        assert_eq!(
            eratw_kernel_open(long.as_ptr(), long.len() as u32, &mut out),
            w::STATUS_INVALID_ARG
        );
        assert!(out.is_null());
    }
}

// ---------- 2. 未 load 的 call 路径与坏参数 ----------

#[test]
fn call_before_load_is_not_open_and_bad_inputs() {
    let k = open_raw(&cfg(0));
    unsafe {
        let (st, _, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 10,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_NOT_OPEN);
        assert!(last_error(k).contains("not_open") || !last_error(k).is_empty());

        // 空输入 → INVALID_ARG
        let mut out = EratwByteBuf::empty();
        assert_eq!(
            eratw_kernel_call(k, std::ptr::null(), 0, &mut out),
            w::STATUS_INVALID_ARG
        );
        if !out.ptr.is_null() {
            eratw_kernel_buf_free(&mut out);
        }
        // 坏信封（长度溢出）→ INVALID_ARG
        let garbage = [0u8; 4];
        out = EratwByteBuf::empty();
        let st = eratw_kernel_call(k, garbage.as_ptr(), garbage.len() as u32, &mut out);
        assert_eq!(st, w::STATUS_INVALID_ARG);
        if !out.ptr.is_null() {
            eratw_kernel_buf_free(&mut out);
        }
        // 错 abi_major → BAD_ABI
        let mut req = Cmd::Stats.request().unwrap();
        req.abi_major = 2;
        let bytes = req.encode().unwrap();
        out = EratwByteBuf::empty();
        let st = eratw_kernel_call(k, bytes.as_ptr(), bytes.len() as u32, &mut out);
        assert_eq!(st, w::STATUS_BAD_ABI);
        if !out.ptr.is_null() {
            eratw_kernel_buf_free(&mut out);
        }
        eratw_kernel_close(k);
    }
}

// ---------- 3. load 错误 / 载荷校验 ----------

#[test]
fn load_errors_and_last_error_text() {
    let k = open_raw(&cfg(0));
    unsafe {
        // 文件不存在
        let (st, _env, _) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text("Z:\\definitely-missing-eratw\\no.erbc"),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_LOAD_ERROR);
        let e = last_error(k);
        assert!(e.starts_with("load:"), "last_error={e}");

        // 坏产物
        let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let bad = std::env::temp_dir().join(format!("eratw-ffi-bad-{}-{}.erbc", std::process::id(), seq));
        std::fs::write(&bad, b"not an erbc").unwrap();
        let (st, _, _) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(bad.to_str().unwrap()),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_LOAD_ERROR);
        let e = last_error(k);
        assert!(e.starts_with("load:"), "last_error={e}");
        let _ = std::fs::remove_file(&bad);

        // Stats 在未 load 时也可用
        let (st, env, _) = send(k, Cmd::Stats);
        assert_eq!(st, w::STATUS_OK);
        match reply(&env) {
            Reply::Stats(s) => {
                assert_eq!(s.abi_major, w::ABI_MAJOR);
                assert_eq!(s.abi_minor, w::ABI_MINOR);
                assert_eq!(s.heap_soft_limit, 0);
            }
            other => panic!("expected Stats, got {other:?}"),
        }
        eratw_kernel_close(k);
    }
}

// ---------- 4. 预算续跑与 call 状态机 ----------

#[test]
fn budget_resume_over_ffi_accumulates_call_executed() {
    let k = open_raw(&cfg(0));
    unsafe {
        let img = build_counter(5);
        let path = load(k, &img, "counter");
        let (st, env, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 2,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_OK);
        let r = step_report(&env);
        assert_eq!(r.yield_kind, w::YieldKind::BudgetExhausted);
        assert_eq!(r.executed, 2);

        // 运行中再 call → INVALID_ARG
        let (st, _, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 100,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_INVALID_ARG);
        assert!(last_error(k).starts_with("call:"));

        // step 3 条：本次 3，按「本次 call 累计」上报 2+3=5
        let (st, env, _) = send(
            k,
            Cmd::Step(w::Step { max_instructions: 3, now_ms: 0 }),
        );
        assert_eq!(st, w::STATUS_OK);
        let r = step_report(&env);
        assert_eq!(r.yield_kind, w::YieldKind::BudgetExhausted);
        assert_eq!(r.executed, 5);

        // step 100：返回 5，累计 7
        let (st, env, _) = send(
            k,
            Cmd::Step(w::Step { max_instructions: 100, now_ms: 0 }),
        );
        assert_eq!(st, w::STATUS_OK);
        let r = step_report(&env);
        assert_eq!(r.yield_kind, w::YieldKind::Returned);
        assert_eq!(r.value_kind, w::ValueKind::Int);
        assert_eq!(r.int, 5);
        assert_eq!(r.executed, 7);

        // 返回后再 step → INVALID_ARG
        let (st, _, _) = send(k, Cmd::Step(w::Step { max_instructions: 1, now_ms: 0 }));
        assert_eq!(st, w::STATUS_INVALID_ARG);

        // 未 load 的句柄 CallFunction → NOT_OPEN（用另一个句柄）
        let k2 = open_raw(&cfg(0));
        let (st, _, _) = send(
            k2,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 1,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_NOT_OPEN);
        eratw_kernel_close(k2);

        eratw_kernel_close(k);
        let _ = std::fs::remove_file(path);
    }
}

#[test]
fn unknown_function_is_script_error() {
    let k = open_raw(&cfg(0));
    unsafe {
        let img = build_counter(1);
        let path = write_temp_erbc(&img, "unknown");
        let (st, _, _) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(path.to_str().unwrap()),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_OK);
        let (st, _, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("NO_SUCH_FN"),
                max_instructions: 10,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_SCRIPT_ERROR);
        let e = last_error(k);
        assert!(e.contains("NO_SUCH_FN"), "last_error={e}");
        eratw_kernel_close(k);
        let _ = std::fs::remove_file(path);
    }
}

// ---------- 5. 控制台增量与 drain ----------

#[test]
fn console_delta_and_drain_over_ffi() {
    let k = open_raw(&cfg(0));
    unsafe {
        let img = build_print();
        let path = write_temp_erbc(&img, "print");
        let (st, _, _) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(path.to_str().unwrap()),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_OK);
        let (st, env, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 100,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_OK);
        let r = step_report(&env);
        assert_eq!(r.yield_kind, w::YieldKind::Returned);
        assert!(r.console_seq >= 2);

        let (st, env, _) = send(k, Cmd::GetConsole(GetConsole { since_seq: 0 }));
        assert_eq!(st, w::STATUS_OK);
        match reply(&env) {
            Reply::Console(c) => {
                assert_eq!(c.seq_base, 0);
                let texts: Vec<String> = c
                    .chunks
                    .iter()
                    .filter(|ch| ch.kind == w::PrintKind::Text)
                    .map(|ch| String::from_utf16(&ch.text).unwrap())
                    .collect();
                assert_eq!(texts, vec!["3".to_string(), "7".to_string()]);
            }
            other => panic!("expected Console, got {other:?}"),
        }

        // drain：M0 无事件，空批次
        let mut out = EratwByteBuf::empty();
        let st = eratw_kernel_drain(k, &mut out);
        assert_eq!(st, w::STATUS_OK);
        let env = ReplyEnvelope::decode(std::slice::from_raw_parts(out.ptr, out.len as usize)).unwrap();
        assert!(env.is_ok());
        assert!(env.events.is_empty());
        eratw_kernel_buf_free(&mut out);

        eratw_kernel_close(k);
        let _ = std::fs::remove_file(path);
    }
}

// ---------- 6. OOM 锁存 / 诊断缓冲格式 ----------

#[test]
fn oom_poisons_and_error_text_is_exact() {
    let k = open_raw(&cfg(24));
    unsafe {
        let img = build_oom(24);
        let path = write_temp_erbc(&img, "oom");
        let (st, _, _) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(path.to_str().unwrap()),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_OK);
        let (st, _, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 100,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_OOM);
        assert_eq!(last_error(k), "class=3 requested=32 committed=8 limit=24");

        // 之后所有执行/修改/读取命令 → POISONED；Stats/last_error/close 仍可用
        let (st, _, _) = send(k, Cmd::Step(w::Step { max_instructions: 1, now_ms: 0 }));
        assert_eq!(st, w::STATUS_POISONED);
        let (st, _, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 1,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_POISONED);
        let (st, _, _) = send(k, Cmd::GetConsole(GetConsole { since_seq: 0 }));
        assert_eq!(st, w::STATUS_POISONED);
        let (st, env, _) = send(k, Cmd::SetHeapLimit(w::SetHeapLimit { bytes: 0 }));
        assert_eq!(st, w::STATUS_POISONED);
        let _ = env;
        let (st, env, _) = send(k, Cmd::Stats);
        assert_eq!(st, w::STATUS_OK);
        match reply(&env) {
            Reply::Stats(s) => {
                assert_eq!(s.poisoned, 1);
                assert_eq!(s.poison_class, 3);
            }
            other => panic!("expected Stats, got {other:?}"),
        }
        // OOM 文本在后续命令后保持（不被覆盖）
        assert_eq!(last_error(k), "class=3 requested=32 committed=8 limit=24");

        let mut out = EratwByteBuf::empty();
        assert_eq!(eratw_kernel_drain(k, &mut out), w::STATUS_POISONED);
        if !out.ptr.is_null() {
            eratw_kernel_buf_free(&mut out);
        }
        eratw_kernel_close(k);
        let _ = std::fs::remove_file(path);
    }
}

#[test]
fn set_heap_limit_before_call_changes_budget() {
    let k = open_raw(&cfg(0));
    unsafe {
        let img = build_oom(0);
        let path = write_temp_erbc(&img, "setlimit");
        let (st, _, _) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(path.to_str().unwrap()),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_OK);
        let (st, env, _) = send(k, Cmd::SetHeapLimit(w::SetHeapLimit { bytes: 24 }));
        assert_eq!(st, w::STATUS_OK);
        match reply(&env) {
            Reply::Empty => {}
            other => panic!("expected Empty, got {other:?}"),
        }
        let (st, env, _) = send(k, Cmd::Stats);
        assert_eq!(st, w::STATUS_OK);
        match reply(&env) {
            Reply::Stats(s) => assert_eq!(s.heap_soft_limit, 24),
            other => panic!("expected Stats, got {other:?}"),
        }
        let (st, _, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("MAIN"),
                max_instructions: 100,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_OOM);
        eratw_kernel_close(k);
        let _ = std::fs::remove_file(path);
    }
}

// ---------- 7. abort 跨线程 / 再调用恢复 ----------

#[test]
fn abort_from_other_thread_and_call_again() {
    let k = open_raw(&cfg(0));
    unsafe {
        let img = build_spin_and_ok();
        let path = write_temp_erbc(&img, "abort");
        let (st, _, _) = send(
            k,
            Cmd::LoadArtifact(w::LoadArtifact {
                erbc: text(path.to_str().unwrap()),
                meta: Vec::new(),
                stmt_idx: Vec::new(),
            }),
        );
        assert_eq!(st, w::STATUS_OK);

        let k_addr = k as usize;
        let handle = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(40));
            eratw_kernel_abort(k_addr as *mut EratwKernel);
        });
        let (st, env, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("SPIN"),
                max_instructions: 2_000_000_000,
                now_ms: 0,
            }),
        );
        handle.join().unwrap();
        assert_eq!(st, w::STATUS_ABORTED);
        let r = step_report(&env);
        assert_eq!(r.yield_kind, w::YieldKind::Aborted);

        // abort 后同一句柄可重新 call（干净恢复）
        let (st, env, _) = send(
            k,
            Cmd::CallFunction(w::CallFunction {
                name: text("OK"),
                max_instructions: 10,
                now_ms: 0,
            }),
        );
        assert_eq!(st, w::STATUS_OK);
        let r = step_report(&env);
        assert_eq!(r.yield_kind, w::YieldKind::Returned);
        eratw_kernel_close(k);
        let _ = std::fs::remove_file(path);
    }
}

// ---------- 8. 跨线程与非所有者守卫 ----------

#[test]
fn non_owner_threads_get_wrong_thread_only_abort_allowed() {
    let k = open_raw(&cfg(0));
    let addr = k as usize;
    let joined = std::thread::spawn(move || {
        let kk = addr as *mut EratwKernel;
        let req = Cmd::Stats.request().unwrap().encode().unwrap();
        let mut out = EratwByteBuf::empty();
        let st = unsafe { eratw_kernel_call(kk, req.as_ptr(), req.len() as u32, &mut out) };
        assert_eq!(st, 12);
        if !out.ptr.is_null() {
            unsafe { eratw_kernel_buf_free(&mut out) };
        }
        let mut out2 = EratwByteBuf::empty();
        let st2 = unsafe { eratw_kernel_drain(kk, &mut out2) };
        assert_eq!(st2, 12);
        if !out2.ptr.is_null() {
            unsafe { eratw_kernel_buf_free(&mut out2) };
        }
        let mut buf = [0u8; 8];
        let mut len: u32 = 0;
        let st3 = unsafe {
            eratw_kernel_last_error(kk, buf.as_mut_ptr() as *mut c_char, 8, &mut len)
        };
        assert_eq!(st3, 12);
        assert_eq!(len, 0);
        // abort 允许任意线程
        unsafe { eratw_kernel_abort(kk) };
    });
    joined.join().unwrap();
    unsafe { eratw_kernel_close(k) };
}

#[test]
fn forged_handle_is_invalid_handle() {
    // 手工构造一个合法 magic 但随后篡改；用 Box 自由管理避免 close 释放两次。
    let mut boxed = Box::new(EratwKernel::new(&cfg(0)));
    let ptr: *mut EratwKernel = &mut *boxed;
    boxed.magic = KERNEL_MAGIC ^ 0xDEAD_BEEF;
    unsafe {
        let req = Cmd::Stats.request().unwrap().encode().unwrap();
        let mut out = EratwByteBuf::empty();
        let st = eratw_kernel_call(ptr, req.as_ptr(), req.len() as u32, &mut out);
        assert_eq!(st, w::STATUS_INVALID_HANDLE);
        if !out.ptr.is_null() {
            eratw_kernel_buf_free(&mut out);
        }
        let mut out2 = EratwByteBuf::empty();
        assert_eq!(eratw_kernel_drain(ptr, &mut out2), w::STATUS_INVALID_HANDLE);
        if !out2.ptr.is_null() {
            eratw_kernel_buf_free(&mut out2);
        }
        let mut buf = [0u8; 8];
        let mut len: u32 = 0;
        assert_eq!(
            eratw_kernel_last_error(ptr, buf.as_mut_ptr() as *mut c_char, 8, &mut len),
            w::STATUS_INVALID_HANDLE
        );
    }
    drop(boxed);
}

// ---------- 9. last_error 截断语义与 buf_free 空安全 ----------

#[test]
fn last_error_truncates_and_reports_needed_length() {
    let k = open_raw(&cfg(0));
    unsafe {
        // 触发一条较长错误
        let req = Cmd::Stats.request().unwrap();
        let mut req2 = req.clone();
        req2.abi_major = 9;
        let bytes = req2.encode().unwrap();
        let mut out = EratwByteBuf::empty();
        let st = eratw_kernel_call(k, bytes.as_ptr(), bytes.len() as u32, &mut out);
        assert_eq!(st, w::STATUS_BAD_ABI);
        if !out.ptr.is_null() {
            eratw_kernel_buf_free(&mut out);
        }
        let mut small = [0xEEu8; 4];
        let mut len: u32 = 0;
        assert_eq!(
            eratw_kernel_last_error(
                k,
                small.as_mut_ptr() as *mut c_char,
                small.len() as u32,
                &mut len
            ),
            w::STATUS_OK
        );
        let full = last_error(k);
        assert_eq!(len as usize, full.len());
        assert_eq!(&small[..], &full.as_bytes()[..4]);

        // null out + cap 0 只取长度
        let mut len0: u32 = 0;
        assert_eq!(
            eratw_kernel_last_error(k, std::ptr::null_mut(), 0, &mut len0),
            w::STATUS_OK
        );
        assert_eq!(len0 as usize, full.len());
        // null buf 但 cap>0 → INVALID_ARG
        assert_eq!(
            eratw_kernel_last_error(k, std::ptr::null_mut(), 8, &mut len0),
            w::STATUS_INVALID_ARG
        );
        // null len
        assert_eq!(
            eratw_kernel_last_error(k, small.as_mut_ptr() as *mut c_char, 4, std::ptr::null_mut()),
            w::STATUS_INVALID_ARG
        );

        // buf_free 空安全
        eratw_kernel_buf_free(std::ptr::null_mut());
        let mut empty = EratwByteBuf::empty();
        eratw_kernel_buf_free(&mut empty);
        assert!(empty.ptr.is_null());

        eratw_kernel_close(k);
    }
}

#[test]
fn reentrant_call_is_detected_through_in_call_flag() {
    let k = open_raw(&cfg(0));
    unsafe {
        // 模拟同线程重入：把 in_call 置真再进 call。
        (*k).in_call.store(true, Ordering::Release);
        let req = Cmd::Stats.request().unwrap().encode().unwrap();
        let mut out = EratwByteBuf::empty();
        assert_eq!(
            eratw_kernel_call(k, req.as_ptr(), req.len() as u32, &mut out),
            w::STATUS_REENTRANT
        );
        if !out.ptr.is_null() {
            eratw_kernel_buf_free(&mut out);
        }
        // 重入检测在 catch_unwind 之前：in_call 仍是 true（由调用方/守卫恢复）
        (*k).in_call.store(false, Ordering::Release);
        let mut out2 = EratwByteBuf::empty();
        assert_eq!(
            eratw_kernel_call(k, req.as_ptr(), req.len() as u32, &mut out2),
            w::STATUS_OK
        );
        if !out2.ptr.is_null() {
            eratw_kernel_buf_free(&mut out2);
        }
        eratw_kernel_close(k);
    }
}
