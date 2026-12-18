//! W18 k0-adapter-real：真实 erbc 入口索引、私有 LOCAL_MAP 适配与真实四件套边界记录。
//!
//! 常规夹具走 `fixtures/kernel-m0/erbc-out`（入仓、确定）；
//! deskplay 真实四件套在 `target\erbc-deskplay\erbc.v1`（可用
//! `ERATW_REAL_ERBC_DIR` 覆盖）——缺失时打印 SKIP 并通过，存在时必须过了
//! `LOCAL_MAP` 私有变量门，且只允许停在已记录的下一个明确缺口。

use std::fs;
use std::path::{Path, PathBuf};

use eratw_vm_exec::{ExecConfig, KernelExec};
use eratw_vm_ir::{LoadOptions, ProgramImage};
use eratw_vm_runtime::{
    default_fixtures_root, run_entry_id, AdaptedImage, AdapterError,
};

fn open_image(dir: &Path) -> ProgramImage {
    ProgramImage::open(
        &dir.join("program.erbc"),
        &dir.join("program.meta"),
        &dir.join("program.stmt.idx"),
        &LoadOptions::default(),
    )
    .unwrap_or_else(|e| panic!("ProgramImage::open {} failed: {e}", dir.display()))
}

fn real_deskplay_dir() -> PathBuf {
    std::env::var_os("ERATW_REAL_ERBC_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(r"target\erbc-deskplay\erbc.v1"))
}

#[test]
fn real_fixture_runs_entry_by_program_index() {
    let dir = default_fixtures_root().join("kernel-m0").join("erbc-out");
    let adapted = AdaptedImage::open(&dir).expect("open real erbc fixture");
    assert_eq!(adapted.entry_function_id(), 0);
    assert_eq!(adapted.entry_function_name(), "MAIN");
    let mut kernel = KernelExec::new(adapted, ExecConfig::default());
    let entry = kernel.image().entry_function_id();
    let (ret, steps) = run_entry_id(&mut kernel, entry, 50_000_000, 1_000_000)
        .expect("run entry by program.entry_function index");
    assert_eq!(ret, 40);
    assert!(steps > 0);
}

#[test]
fn deskplay_real_erbc_passes_private_gate_and_records_first_gap() {
    let dir = real_deskplay_dir();
    if !dir.join("program.erbc").is_file() {
        eprintln!("SKIP: real deskplay erbc fixture absent at {}", dir.display());
        return;
    }
    let image = open_image(&dir);
    let prog = image.decoded().expect("decode real program");
    assert_eq!(
        image.entry_function(),
        prog.entry_function,
        "ProgramImage entry_function must match decoded program"
    );
    let entry_name = prog.functions[prog.entry_function as usize].name.as_ref();
    assert_eq!(entry_name, "ANOTHERTARGET_TALK");
    assert_ne!(entry_name, "MAIN", "real entry is selected by index, not by name");
    assert!(
        image
            .meta()
            .private_dims
            .iter()
            .any(|d| d.function_key == entry_name && d.name == "LOCAL_MAP" && d.spec.is_private),
        "real meta must declare private LOCAL_MAP for its entry function"
    );

    match AdaptedImage::from_image(&image) {
        Ok(adapted) => {
            assert_eq!(adapted.entry_function_id(), prog.entry_function);
            assert_eq!(adapted.entry_function_name(), entry_name);
        }
        Err(AdapterError::Unsupported { pc, what }) => {
            assert_eq!(pc, 3, "first remaining gap must be entry pc 3");
            assert!(
                !what.contains("variable `LOCAL_MAP`"),
                "LOCAL_MAP private-variable gate must already pass: {what}"
            );
            assert!(
                what.contains("FuncCall"),
                "entry pc 3 next gap should be FuncCall, got: {what}"
            );
        }
        Err(other) => panic!("unexpected adaptation failure for real entry: {other:?}"),
    }

    // 四件套完整存在性与真实入口 pc 3 的指令身份（op=121, statement pool index 0）。
    for name in ["program.erbc", "program.meta", "program.stmt.idx"] {
        assert!(dir.join(name).is_file(), "missing real artifact {name}");
    }
    let pc3 = &prog.code[3];
    assert_eq!(pc3.op, 121);
    assert_eq!(pc3.a, 0);
    let stmt0 = &prog.stmts.as_ref().expect("statement pool").stmts[0];
    assert_eq!(stmt0.tag, 4);
    let _ = fs::metadata(dir.join("program.erbc")).expect("stat program.erbc");
}
