//! W18 k0-adapter-v2：验证 AdaptedImage 直接取用 `ProgramImage` 新访问器
//! （raw_bytes / decoded / call_args / functions().param_names）后的行为。
//! 旧 5 例黄金用例在 `m0_golden.rs`。

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use eratw_vm_exec::FlatStmtSource;
use eratw_vm_ir::{LoadOptions, ProgramImage};
use eratw_vm_runtime::{default_fixtures_root, AdapterError, AdaptedImage, ParamNameCheck};

const SHA256_FLOW: &str = "6cbb71f10a6b0c1610aed1a0dac026a3b4e667e6ebbd11148fbdc6173f26efc7";
const SHA256_BIG: &str = "54e04e36454184fe5fe605c5a38e5a5fd43b2c98c8db7f9b9cc2250e2cc012ba";

fn fixture_dir(name: &str) -> PathBuf {
    default_fixtures_root().join("kernel-m0").join(name)
}

fn open_image(dir: &Path) -> ProgramImage {
    ProgramImage::open(
        &dir.join("program.erbc"),
        &dir.join("program.meta"),
        &dir.join("program.stmt.idx"),
        &LoadOptions::default(),
    )
    .unwrap_or_else(|e| panic!("ProgramImage::open {} failed: {e}", dir.display()))
}

fn copy_fixture(name: &str, tmp: &TempDir) {
    let src = fixture_dir(name);
    for f in ["program.erbc", "program.meta", "program.stmt.idx"] {
        fs::copy(src.join(f), tmp.path.join(f)).unwrap_or_else(|e| panic!("copy {f}: {e}"));
    }
}

static TEMP_SEQ: AtomicU64 = AtomicU64::new(0);

/// 不引外部 crate 的临时目录 Guard；Drop 清理。
struct TempDir {
    path: PathBuf,
}

impl TempDir {
    fn new(tag: &str) -> Self {
        let n = TEMP_SEQ.fetch_add(1, Ordering::SeqCst);
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let path = std::env::temp_dir().join(format!(
            "eratw-k0-adapter-v2-{tag}-{}-{stamp}-{n}",
            std::process::id()
        ));
        fs::create_dir_all(&path).unwrap();
        Self { path }
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

#[test]
fn raw_bytes_matches_disk_sha_and_from_image_reads_no_disk_after_load() {
    for (name, expected_sha, expected_len) in [
        ("erbc-out", SHA256_FLOW, 3498usize),
        ("erbc-out-big", SHA256_BIG, 220175usize),
    ] {
        let dir = fixture_dir(name);
        let disk = fs::read(dir.join("program.erbc")).unwrap();
        assert_eq!(disk.len(), expected_len, "{name}: program.erbc size");
        assert_eq!(sha256_hex(&disk), expected_sha, "{name}: disk sha256");

        let image = open_image(&dir);
        assert_eq!(image.raw_bytes(), disk.as_slice(), "{name}: raw_bytes vs disk");
        assert_eq!(
            image.raw_bytes().len(),
            expected_len,
            "{name}: raw_bytes len"
        );
        assert_eq!(
            sha256_hex(image.raw_bytes()),
            expected_sha,
            "{name}: raw_bytes sha256"
        );

        let direct = AdaptedImage::from_image(&image).unwrap();
        assert_eq!(
            direct.image_checks().raw_bytes_len,
            expected_len,
            "{name}: image_checks raw_bytes_len"
        );
        assert_eq!(direct, AdaptedImage::open(&dir).unwrap());
        assert_eq!(
            AdaptedImage::from_image_and_bytes(&image, &disk).unwrap(),
            direct
        );

        // 零重读证明：先让 ProgramImage 完成唯一一次磁盘读取，再删掉源 program.erbc，
        // 之后 from_image 仍成功且观测完全一致；此时新 open 因缺文件失败。
        let tmp = TempDir::new(name);
        copy_fixture(name, &tmp);
        let erbc = tmp.path.join("program.erbc");
        let copied = open_image(&tmp.path);
        let before = AdaptedImage::from_image(&copied).unwrap();
        assert_eq!(before, direct);
        fs::remove_file(&erbc).unwrap();
        assert!(!erbc.exists());
        let after = AdaptedImage::from_image(&copied).unwrap();
        assert_eq!(after, before);
        assert_eq!(copied.raw_bytes(), disk.as_slice());
        assert_eq!(after.image_checks().raw_bytes_len, expected_len);
        assert_eq!(
            after.image_checks().functions.len(),
            copied.functions().len()
        );
        match AdaptedImage::open(&tmp.path) {
            Err(AdapterError::Io(m)) => assert!(
                m.contains("program.erbc"),
                "missing erbc io error should name program.erbc, got {m}"
            ),
            other => panic!("open after deleting program.erbc should be Io, got {other:?}"),
        }
    }
}

#[test]
fn per_function_param_names_and_param_count_match_decoded() {
    let dir = fixture_dir("erbc-out");
    let image = open_image(&dir);
    let prog = image.decoded().unwrap();
    let adapted = AdaptedImage::from_image(&image).unwrap();
    let checks = adapted.image_checks();

    assert_eq!(checks.functions.len(), prog.functions.len());
    assert_eq!(checks.functions.len(), image.functions().len());
    for (i, (c, pf)) in checks.functions.iter().zip(prog.functions.iter()).enumerate() {
        let im = &image.functions()[i];
        assert_eq!(c.function, pf.name.as_ref(), "function[{i}] name vs decoded");
        assert_eq!(c.function, im.name, "function[{i}] name vs image");
        assert_eq!(c.image_param_count, im.param_count(), "function[{i}] image param_count");
        assert_eq!(
            c.decoded_param_count,
            pf.arity.max(0) as usize,
            "function[{i}] decoded declared count"
        );
        assert_eq!(c.image_param_count, c.decoded_param_count);
        let decoded_names: Vec<String> = pf.param_names.iter().map(|s| s.to_string()).collect();
        assert_eq!(c.param_names, decoded_names, "function[{i}] param_names vs decoded");
        assert_eq!(c.param_names, im.param_names, "function[{i}] param_names vs image");
    }
    assert_eq!(
        checks.functions[0],
        ParamNameCheck {
            function: "MAIN".into(),
            image_param_count: 0,
            decoded_param_count: 0,
            param_names: Vec::new(),
        }
    );
    assert_eq!(
        checks.functions[1],
        ParamNameCheck {
            function: "ADD2".into(),
            image_param_count: 2,
            decoded_param_count: 2,
            param_names: vec!["ARG".into(), "ARG:1".into()],
        }
    );

    // 形参表实际驱动 exec 函数元数据（ADD2 两枚位置参数）。
    let add2 = adapted.flat().func(1);
    assert_eq!(add2.name, "ADD2");
    assert_eq!(add2.arg_int, 2);
    assert_eq!(add2.arg_str, 0);
    assert_eq!(add2.int_required, 2);
    assert_eq!(add2.str_required, 0);
}

#[test]
fn call_args_uses_image_accessor_and_matches_decoded() {
    for name in ["erbc-out", "erbc-out-big"] {
        let dir = fixture_dir(name);
        let image = open_image(&dir);
        let prog = image.decoded().unwrap();
        let from_image = image.call_args().unwrap();
        assert_eq!(from_image, prog.call_args, "{name}: call_args vs decoded");

        let adapted = AdaptedImage::from_image(&image).unwrap();
        let checks = adapted.image_checks();
        assert_eq!(checks.call_args_sites, from_image.len(), "{name}: site count");
        assert_eq!(
            checks.call_args_args,
            from_image.iter().map(|s| s.args.len()).sum::<usize>(),
            "{name}: arg count"
        );
        if name == "erbc-out" {
            assert_eq!(checks.call_args_sites, 1);
            assert_eq!(checks.call_args_args, 2);
            assert_eq!(from_image[0].pc, 15);
        } else {
            assert_eq!(checks.call_args_sites, 0);
            assert_eq!(checks.call_args_args, 0);
        }

        // 字节降级路径（无 image 访问器）仍应产出同一 FlatImage。
        let by_bytes = AdaptedImage::from_bytes(image.raw_bytes()).unwrap();
        assert_eq!(by_bytes.flat(), adapted.flat(), "{name}: flat vs from_bytes");
    }
}

#[test]
fn compat_entry_accepts_raw_bytes_and_rejects_foreign_bytes() {
    let dir = fixture_dir("erbc-out");
    let image = open_image(&dir);
    let adapted = AdaptedImage::from_image(&image).unwrap();
    assert_eq!(
        AdaptedImage::from_image_and_bytes(&image, image.raw_bytes()).unwrap(),
        adapted
    );

    let mut bad = image.raw_bytes().to_vec();
    bad[0] ^= 0xFF;
    match AdaptedImage::from_image_and_bytes(&image, &bad) {
        Err(AdapterError::ImageMismatch(m)) => assert!(m.contains("raw_bytes"), "{m}"),
        other => panic!("flipped byte should be ImageMismatch, got {other:?}"),
    }
    match AdaptedImage::from_image_and_bytes(&image, &image.raw_bytes()[..10]) {
        Err(AdapterError::ImageMismatch(m)) => assert!(m.contains("raw_bytes"), "{m}"),
        other => panic!("truncated bytes should be ImageMismatch, got {other:?}"),
    }
}

#[test]
fn m0_fixture_opcode_inventory_is_covered_by_adapter() {
    let cases: [(&str, &[(i32, usize)]); 2] = [
        (
            "erbc-out",
            &[
                (2, 4),
                (4, 2),
                (19, 5),
                (22, 1),
                (23, 2),
                (27, 2),
                (44, 2),
                (70, 7),
                (121, 13),
                (246, 3),
                (247, 2),
            ],
        ),
        (
            "erbc-out-big",
            &[
                (2, 1),
                (19, 3),
                (23, 1),
                (27, 1),
                (44, 1),
                (70, 2),
                (121, 4203),
                (246, 2),
                (247, 1),
            ],
        ),
    ];
    for (name, expected_ops) in cases {
        let dir = fixture_dir(name);
        let image = open_image(&dir);
        let mut hist: BTreeMap<i32, usize> = BTreeMap::new();
        for inst in image.code() {
            *hist.entry(inst.op).or_insert(0) += 1;
        }
        let expected: BTreeMap<i32, usize> = expected_ops.iter().copied().collect();
        assert_eq!(hist, expected, "{name}: actual opcode inventory");

        let adapted = AdaptedImage::from_image(&image)
            .unwrap_or_else(|e| panic!("adapter must cover all {name} opcodes: {e:?}"));
        assert_eq!(
            adapted.image_checks().functions.len(),
            image.functions().len()
        );
        assert!(adapted.flat().stmt_count() > 0);
    }
}

#[test]
fn malformed_program_erbc_open_reports_load_error_without_panicking() {
    let tmp = TempDir::new("bad");
    copy_fixture("erbc-out", &tmp);
    fs::write(
        tmp.path.join("program.erbc"),
        b"ERBC\x01\x00\x00\x00\x00\x00\x00\x00",
    )
    .unwrap();
    match AdaptedImage::open(&tmp.path) {
        Err(AdapterError::Load(m)) => assert!(!m.is_empty()),
        other => panic!("truncated erbc should be Load error, got {other:?}"),
    }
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
