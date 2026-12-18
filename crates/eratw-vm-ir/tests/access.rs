//! `ProgramImage` 原始字节 / decoded 只读视图（K0-IR-ACCESS）定向单测。
//!
//! 夹具 = 同仓 `tests/data/erbc.v1/`（950B v2 容器，仅段 3/4/5/6；无段 7/8）。
//! 段 7（call_args）/ 段 8（param_names）用 `program::CodeBuilder` 现场构造 v2 容器
//! 写到临时目录验证（不碰仓内夹具）。

use std::borrow::Cow;
use std::path::{Path, PathBuf};

use eratw_vm_ir::program::{self, CallArg, CodeBuilder};
use eratw_vm_ir::{container, LoadError, LoadOptions, ProgramImage};

const FIXTURE_SHA256: &str = "152f8d4430ce5a5b0e2ead87696608a603ff1cc0f4396fb7c54949439a4db9e3";

fn fixture_dir() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/erbc.v1")
}

fn fixture_paths() -> (PathBuf, PathBuf, PathBuf) {
    let d = fixture_dir();
    (d.join("program.erbc"), d.join("program.meta"), d.join("program.stmt.idx"))
}

fn open_default() -> ProgramImage {
    let (e, m, s) = fixture_paths();
    ProgramImage::open(&e, &m, &s, &LoadOptions::default()).expect("夹具四件套应能打开")
}

fn temp_dir(tag: &str) -> PathBuf {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let d = std::env::temp_dir().join(format!(
        "eratw-vm-ir-access-{tag}-{}-{nanos}",
        std::process::id()
    ));
    std::fs::create_dir_all(&d).unwrap();
    d
}

/// 构造含段 7（call_args）与段 8（param_names）的最小 v2 容器。
/// `MAIN`（0 参，idx 0）在 pc0 调 `ADD2`（2 参：ARG / ARGS，idx 1），带一条调用点记录。
fn synthetic_program_bytes() -> Vec<u8> {
    let mut b = CodeBuilder::new();
    b.emit(22, 1, 2, 1, 1); // pc0: _CALL callee=1 argc=2 dst=1
    b.emit(0, 0, 0, 0, 2); // pc1: 内部占位指令
    b.declare_function("MAIN", 0, 0, 0, vec![]).unwrap();
    b.declare_function("ADD2", 1, 2, 2, vec!["ARG".into(), "ARGS".into()]).unwrap();
    b.declare_call_args(
        0,
        vec![
            CallArg {
                position: 0,
                bucket: 0,
                is_str: false,
                present: true,
                is_float: false,
                name: Some(Cow::Borrowed("X")),
            },
            CallArg {
                position: 1,
                bucket: 1,
                is_str: true,
                present: true,
                is_float: false,
                name: None,
            },
        ],
    );
    b.build(0).unwrap().encode().unwrap()
}

/// 写一份可被 `ProgramImage::open` 打开的四件套（meta 复用夹具的合法 v3 文本；
/// 空语句池配 v1 空侧车：count=0 / recordBytes=0 的 20 字节头）。
fn write_synthetic(tag: &str, bytes: &[u8]) -> (PathBuf, PathBuf, PathBuf, PathBuf) {
    let dir = temp_dir(tag);
    let de = dir.join("program.erbc");
    let dm = dir.join("program.meta");
    let ds = dir.join("program.stmt.idx");
    std::fs::write(&de, bytes).unwrap();
    let (_, m, _) = fixture_paths();
    std::fs::copy(&m, &dm).unwrap();
    let mut sidecar = Vec::new();
    sidecar.extend_from_slice(b"ERSTMT01");
    sidecar.extend_from_slice(&1u32.to_le_bytes()); // version 1
    sidecar.extend_from_slice(&0u32.to_le_bytes()); // stmtCount 0
    sidecar.extend_from_slice(&0u32.to_le_bytes()); // recordBytes 0
    assert_eq!(sidecar.len(), 20);
    std::fs::write(&ds, &sidecar).unwrap();
    (dir, de, dm, ds)
}

fn open_bytes(tag: &str, bytes: &[u8]) -> Result<ProgramImage, LoadError> {
    let (dir, de, dm, ds) = write_synthetic(tag, bytes);
    let r = ProgramImage::open(&de, &dm, &ds, &LoadOptions::default());
    let _ = std::fs::remove_dir_all(&dir);
    r
}

fn open_synthetic(tag: &str) -> (ProgramImage, Vec<u8>) {
    let bytes = synthetic_program_bytes();
    let (dir, de, dm, ds) = write_synthetic(tag, &bytes);
    let img = ProgramImage::open(&de, &dm, &ds, &LoadOptions::default()).unwrap();
    let _ = std::fs::remove_dir_all(&dir);
    (img, bytes)
}

/// 纯测试用 SHA-256（无外部依赖）。
fn sha256_hex(data: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2,
    ];
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut msg = data.to_vec();
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());
    for chunk in msg.chunks_exact(64) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                chunk[4 * i],
                chunk[4 * i + 1],
                chunk[4 * i + 2],
                chunk[4 * i + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let (mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh) =
            (h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]);
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2);
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
        h[5] = h[5].wrapping_add(f);
        h[6] = h[6].wrapping_add(g);
        h[7] = h[7].wrapping_add(hh);
    }
    h.iter().map(|x| format!("{x:08x}")).collect()
}

// ---------------------------------------------------------------------------
// 1. raw_bytes：与磁盘逐字节/长度/sha 同，零拷贝
// ---------------------------------------------------------------------------

#[test]
fn raw_bytes_matches_disk_len_sha_and_bytes() {
    let (e, m, s) = fixture_paths();
    let img = ProgramImage::open(&e, &m, &s, &LoadOptions::default()).unwrap();
    let disk = std::fs::read(&e).unwrap();
    let raw = img.raw_bytes();
    assert_eq!(raw.len(), disk.len());
    assert_eq!(raw.len(), 950);
    assert_eq!(raw, disk.as_slice());
    assert_eq!(sha256_hex(raw), FIXTURE_SHA256);
    assert_eq!(sha256_hex(&disk), FIXTURE_SHA256);
    // 常驻统计与原始字节同口径。
    assert_eq!(img.stats().mapped_program_bytes, raw.len() as u64);
    // 零拷贝：同一次 open 的 raw_bytes 指向同一块内存（不复制、不重读盘）。
    assert_eq!(img.raw_bytes().as_ptr(), raw.as_ptr());
    // decoded 视图直接吃 raw_bytes（同一份字节，不重读文件）。
    let d = img.decoded().unwrap();
    assert_eq!(d.code.len(), img.code().len());
}

#[test]
fn raw_bytes_matches_disk_for_synthetic_v2() {
    let bytes = synthetic_program_bytes();
    let (dir, de, dm, ds) = write_synthetic("raw-syn", &bytes);
    let img = ProgramImage::open(&de, &dm, &ds, &LoadOptions::default()).unwrap();
    let disk = std::fs::read(&de).unwrap();
    assert_eq!(img.raw_bytes(), bytes.as_slice());
    assert_eq!(img.raw_bytes(), disk.as_slice());
    assert_eq!(sha256_hex(img.raw_bytes()), sha256_hex(&disk));
    // 容器头确实带段 7/8。
    let h = container::parse(img.raw_bytes()).unwrap();
    assert!(h.is_present(container::SECTION_CALL_ARGS));
    assert!(h.is_present(container::SECTION_PARAM_NAMES));
    let _ = std::fs::remove_dir_all(&dir);
}

// ---------------------------------------------------------------------------
// 2. param_names：段 8 填充进 FuncMeta，与 decoded 同
// ---------------------------------------------------------------------------

#[test]
fn fixture_without_section8_has_empty_param_names_like_decoded() {
    let img = open_default();
    let decoded = img.decoded().unwrap();
    assert_eq!(decoded.functions.len(), img.functions().len());
    for (meta, f) in img.functions().iter().zip(&decoded.functions) {
        assert_eq!(meta.name, f.name.as_ref());
        assert_eq!(meta.entry_pc, f.entry_pc);
        assert_eq!(meta.arity, f.arity);
        assert_eq!(meta.slot_count, f.slot_count);
        let meta_names: Vec<&str> = meta.param_names.iter().map(String::as_str).collect();
        let decoded_names: Vec<&str> = f.param_names.iter().map(|n| n.as_ref()).collect();
        assert_eq!(meta_names, decoded_names);
        assert!(meta.param_names.is_empty(), "夹具无段 8");
        assert_eq!(meta.param_count(), f.arity.max(0) as usize);
    }
    // 夹具无段 7。
    assert!(img.call_args().unwrap().is_empty());
    assert!(decoded.call_args.is_empty());
    assert!(img.param_defaults().is_empty());
}

#[test]
fn synthetic_v2_param_names_filled_into_funcmeta() {
    let (img, bytes) = open_synthetic("params");
    assert_eq!(img.raw_bytes(), bytes.as_slice());
    let decoded = img.decoded().unwrap();
    assert_eq!(img.functions().len(), 2);
    assert!(img.functions()[0].param_names.is_empty());
    assert_eq!(img.functions()[1].name, "ADD2");
    assert_eq!(img.functions()[1].param_names, vec!["ARG".to_string(), "ARGS".to_string()]);
    for (meta, f) in img.functions().iter().zip(&decoded.functions) {
        let decoded_names: Vec<String> = f.param_names.iter().map(|n| n.to_string()).collect();
        assert_eq!(meta.param_names, decoded_names);
    }
    assert_eq!(img.functions()[1].arity, 2);
    assert_eq!(img.functions()[1].param_count(), 2);
    // decoded() 与对 raw_bytes 直接 program::decode 等价。
    let direct = program::decode(img.raw_bytes()).unwrap();
    assert_eq!(img.decoded().unwrap(), direct);
}

// ---------------------------------------------------------------------------
// 3. call_args：段 7 只读视图（形状 + 与 decoded 同 + v1 无段为空）
// ---------------------------------------------------------------------------

#[test]
fn synthetic_v2_call_args_shape_matches_decoded() {
    let (img, _) = open_synthetic("callargs");
    let sites = img.call_args().unwrap();
    assert_eq!(sites.len(), 1);
    let site = &sites[0];
    assert_eq!(site.pc, 0);
    assert_eq!(site.args.len(), 2);
    let a0 = &site.args[0];
    assert_eq!(
        (a0.position, a0.bucket, a0.is_str, a0.present, a0.is_float),
        (0, 0, false, true, false)
    );
    assert_eq!(a0.flags(), 0x02);
    assert_eq!(a0.name.as_deref(), Some("X"));
    let a1 = &site.args[1];
    assert_eq!(
        (a1.position, a1.bucket, a1.is_str, a1.present, a1.is_float),
        (1, 1, true, true, false)
    );
    assert_eq!(a1.flags(), 0x03);
    assert!(a1.name.is_none());

    let decoded = img.decoded().unwrap();
    assert_eq!(sites, decoded.call_args);
    assert_eq!(decoded.call_args.len(), 1);
    assert_eq!(decoded.call_args[0].pc, 0);
    // 每次调用独立解码但内容相同（不常驻副本）。
    assert_eq!(img.call_args().unwrap(), sites);
}

#[test]
fn v1_container_has_empty_param_names_and_call_args() {
    let mut b = CodeBuilder::new();
    b.emit(22, 1, 2, 1, 1);
    b.emit(0, 0, 0, 0, 2);
    b.declare_function("MAIN", 0, 0, 0, vec![]).unwrap();
    b.declare_function("ADD2", 1, 2, 2, vec![]).unwrap();
    let mut prog = b.build(0).unwrap();
    prog.version = 1;
    let bytes = prog.encode().unwrap();
    let img = open_bytes("v1", &bytes).unwrap();
    let h = container::parse(img.raw_bytes()).unwrap();
    assert_eq!(h.version, 1);
    assert!(!h.is_present(container::SECTION_CALL_ARGS));
    assert!(!h.is_present(container::SECTION_PARAM_NAMES));
    assert_eq!(img.functions().len(), 2);
    assert!(img.functions().iter().all(|f| f.param_names.is_empty()));
    assert_eq!(img.functions()[1].param_count(), 2, "v1 无段 8 时参数个数仍取 arity");
    assert!(img.call_args().unwrap().is_empty());
    let decoded = img.decoded().unwrap();
    assert!(decoded.call_args.is_empty());
    assert!(decoded.functions[1].param_names.is_empty());
}

// ---------------------------------------------------------------------------
// 4. 坏段 7/8 在 open 即拒（与 Program::decode 同判据）
// ---------------------------------------------------------------------------

#[test]
fn malformed_sections7_and8_rejected_at_open() {
    let valid = synthetic_program_bytes();
    let h = container::parse(&valid).unwrap();
    let off7 = h.offsets[container::SECTION_CALL_ARGS].unwrap() as usize;
    let off8 = h.offsets[container::SECTION_PARAM_NAMES].unwrap() as usize;

    // 设段 7 站点数为 2（实际记录只有 1 条）→ 装载期拒。
    let mut bad7 = valid.clone();
    bad7[off7..off7 + 4].copy_from_slice(&2u32.to_le_bytes());
    let err = open_bytes("bad7", &bad7).err().expect("坏段 7 应拒");
    assert!(matches!(err, LoadError::Format(_)), "坏段 7 应为 Format: {err}");
    let msg = err.to_string();
    assert!(msg.contains("段 7"), "错误应点名段 7: {msg}");
    assert!(program::decode(&bad7).is_err());

    // 段 8 函数条数改成 3（函数表 2 条）→ 装载期拒。
    let mut bad8 = valid.clone();
    bad8[off8..off8 + 4].copy_from_slice(&3u32.to_le_bytes());
    let err = open_bytes("bad8", &bad8).err().expect("坏段 8 应拒");
    assert!(matches!(err, LoadError::Format(_)), "坏段 8 应为 Format: {err}");
    let msg = err.to_string();
    assert!(msg.contains("段 8"), "错误应点名段 8: {msg}");
    assert!(program::decode(&bad8).is_err());

    // 对照：原字节照常打开。
    assert!(open_bytes("good", &valid).is_ok());
}

// ---------------------------------------------------------------------------
// 5. 形参个数 / 默认值来源只读 accessor
// ---------------------------------------------------------------------------

#[test]
fn param_count_and_defaults_source_are_readonly_views() {
    let (img, _) = open_synthetic("defaults");
    let decoded = img.decoded().unwrap();
    for (meta, f) in img.functions().iter().zip(&decoded.functions) {
        assert_eq!(meta.param_count(), f.arity.max(0) as usize);
    }
    assert_eq!(img.functions()[0].param_count(), 0);
    assert_eq!(img.functions()[1].param_count(), 2);
    // 默认值来源 = BootMeta::param_defaults 原样视图（同一份数据，不造第二份表）。
    assert_eq!(img.param_defaults(), img.meta().param_defaults.as_slice());
    assert_eq!(img.param_defaults().as_ptr(), img.meta().param_defaults.as_ptr());
    assert!(img.param_defaults().is_empty());
}
