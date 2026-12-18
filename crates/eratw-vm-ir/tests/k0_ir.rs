//! K0 / `eratw-vm-ir` 定向单测：容器 / 串池 UTF-16 / `.stmt.idx` / `program.meta` /
//! `ProgramImage` 按块解语句 / `FlatStmt` Copy 记录 / `BlockWindow` LRU 与预算。
//!
//! 语料夹具来自同仓 `tools/erbcc-rs/tests/data/rust-manifest/erbc.v1/` 的 3 件
//! （950B erbc + 882B meta + 48B stmt.idx，2 函数 6 语句），复制到
//! `crates/eratw-vm-ir/tests/data/erbc.v1/` 只读。

use std::path::{Path, PathBuf};

use eratw_vm_ir::block::{Block, WindowBudget};
use eratw_vm_ir::{
    BlockBuilder, BlockWindow, FlatStmt, FlatStmtSource, LoadError, LoadOptions, ProgramImage,
    ProgramStrings, StmtIdx,
};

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
        "eratw-vm-ir-{tag}-{}-{nanos}",
        std::process::id()
    ));
    std::fs::create_dir_all(&d).unwrap();
    d
}

fn copy_fixture_without_idx(tag: &str) -> (PathBuf, PathBuf, PathBuf, PathBuf) {
    let (e, m, s) = fixture_paths();
    let dir = temp_dir(tag);
    let de = dir.join("program.erbc");
    let dm = dir.join("program.meta");
    let ds = dir.join("program.stmt.idx");
    std::fs::copy(&e, &de).unwrap();
    std::fs::copy(&m, &dm).unwrap();
    let _ = s;
    (dir, de, dm, ds)
}

// ---------------------------------------------------------------------------
// 1. 容器 / 串池 / 侧车 / meta 基础解码
// ---------------------------------------------------------------------------

#[test]
fn fixture_opens_and_decodes_program_image() {
    let img = open_default();
    // 默认选项解析：block_stmts=4096、max_blocks=8。
    assert_eq!(img.block_stmts(), 4096);
    assert_eq!(img.max_blocks(), 8);
    // 夹具：2 函数、6 语句、6 条记录；侧车 recordBytes=219。
    assert_eq!(img.stmt_count(), 6);
    assert_eq!(img.stmt_idx().version, 2);
    assert_eq!(img.stmt_idx().record_bytes, 219);
    assert_eq!(img.functions().len(), 2);
    assert!(img.stats().mapped_program_bytes == 950);
    assert_eq!(img.stats().stmts, 6);
    // 该夹具的段 0 串池为空（字符串在语句局部池）；计数口径与 arena 一致即可。
    assert_eq!(img.stats().program_strings_count, img.strings().count());
    assert_eq!(img.stats().program_strings_bytes, img.strings().arena_bytes());

    // 函数名查询（精确）。
    let f0 = img.functions()[0].name.clone();
    assert!(matches!(img.function(&f0), eratw_vm_ir::Lookup::Found(_)));
    assert!(matches!(img.function("THIS_FUNCTION_DOES_NOT_EXIST"), eratw_vm_ir::Lookup::NotFound));
    // ASCII 大写回退。
    assert!(matches!(img.function(&f0.to_ascii_lowercase()), eratw_vm_ir::Lookup::Found(_)));

    // 逐条解语句：tag/line/pc 关系与摘要一致。
    for pc in 0..img.stmt_count() {
        let st = img.decode_stmt(pc).unwrap();
        let sum = img.stmt_summary(pc).unwrap();
        assert_eq!(sum.pc, pc);
        assert_eq!(sum.tag, st.tag);
        assert_eq!(sum.line, st.line);
        assert_eq!(sum.raw, st.raw);
        assert_eq!(sum.code, st.code);
        assert!(img.stmt_code_name(st.code).is_some());
        // 语句下标对应记录偏移单调递增。
        assert_eq!(
            img.stmt_of_record_offset(img.stmt_idx().offsets()[pc as usize]),
            Some(pc)
        );
    }
}

#[test]
fn container_header_roundtrip_and_rejections() {
    let (e, _, _) = fixture_paths();
    let raw = std::fs::read(&e).unwrap();
    let h = eratw_vm_ir::container::parse(&raw).expect("夹具头合法");
    assert_eq!(h.version, 2);
    assert_eq!(h.section_count, 9);
    assert_eq!(h.offsets.len(), 9);
    assert!(h.offsets.iter().any(|o| o.is_some()), "至少一个段在场");
    for s in 0..h.offsets.len() {
        if h.is_present(s) {
            assert!(h.section_range(s, raw.len()).is_ok(), "在场段 {s} 区间应合法");
        }
    }

    // magic 不符。
    let mut b = raw.clone();
    b[0] = b'X';
    assert!(eratw_vm_ir::container::parse(&b).is_err());

    // 版本不符（v3）。
    let mut b = raw.clone();
    b[4] = 3;
    b[5] = 0;
    assert!(eratw_vm_ir::container::parse(&b).is_err());

    // 未定义 flags 位。
    let mut b = raw.clone();
    b[6] = 0xff;
    assert!(eratw_vm_ir::container::parse(&b).is_err());

    // 截断到文件头以下。
    let short = &raw[..8];
    assert!(eratw_vm_ir::container::parse(short).is_err());

    // 段偏移落在文件头内。
    let mut b = raw.clone();
    b[10..14].copy_from_slice(&4u32.to_le_bytes());
    assert!(eratw_vm_ir::container::parse(&b).is_err());
}

#[test]
fn program_strings_utf16_arena_and_invalid_utf8() {
    // 构造段 0：count, dataLen, offsets[count+1], data(UTF-8)。
    fn pool(items: &[&[u8]]) -> Vec<u8> {
        let mut data = Vec::new();
        let mut offsets = Vec::new();
        for it in items {
            offsets.push(data.len() as u32);
            data.extend_from_slice(it);
        }
        offsets.push(data.len() as u32);
        let mut out = Vec::new();
        out.extend_from_slice(&(items.len() as u32).to_le_bytes());
        out.extend_from_slice(&(data.len() as u32).to_le_bytes());
        for o in &offsets {
            out.extend_from_slice(&o.to_le_bytes());
        }
        out.extend_from_slice(&data);
        out
    }

    let body = pool(&["AB".as_bytes(), "😀z".as_bytes(), "中文".as_bytes()]);
    let ps = ProgramStrings::decode_section(&body).expect("合法 UTF-8 串池");
    assert_eq!(ps.count(), 3);
    assert_eq!(ps.get(0).unwrap(), &[0x41u16, 0x42]);
    // 非 BMP 字符编码为代理对。
    assert_eq!(ps.get(1).unwrap(), &[0xD83Du16, 0xDE00, 0x7A]);
    assert_eq!(ps.get(2).unwrap(), &[0x4E2Du16, 0x6587]);
    assert!(ps.get(3).is_none());
    assert_eq!(ps.unit_count(), 2 + 3 + 2);
    assert_eq!(ps.get_lossy(2).as_deref(), Some("中文"));
    // find_units 精确命中。
    assert_eq!(ps.find_units(&[0x4E2D, 0x6587]), Some(2));
    assert_eq!(ps.find_units(&[0x99, 0x99]), None);

    // 非法 UTF-8 拒收。
    let bad = pool(&[&[0xff, 0xfe]]);
    assert!(ProgramStrings::decode_section(&bad).is_err());

    // 偏移越过数据长度拒收。
    let mut bad2 = pool(&["a".as_bytes()]);
    bad2[8..12].copy_from_slice(&9u32.to_le_bytes());
    assert!(ProgramStrings::decode_section(&bad2).is_err());

    // 尾部多余字节拒收。
    let mut bad3 = pool(&["a".as_bytes()]);
    bad3.push(0);
    assert!(ProgramStrings::decode_section(&bad3).is_err());
}

#[test]
fn stmt_idx_parse_v1_v2_and_verify() {
    let (_, _, s) = fixture_paths();
    let raw = std::fs::read(&s).unwrap();
    let idx = StmtIdx::parse(&raw).expect("夹具侧车合法");
    assert_eq!(idx.version, 2);
    assert_eq!(idx.record_bytes, 219);
    assert_eq!(idx.offsets(), &[0, 44, 85, 114, 146, 187]);
    assert_eq!(idx.record_span(0), Some((0, 44)));
    assert_eq!(idx.record_span(5), Some((187, 219)));
    assert_eq!(idx.record_span(6), None);
    assert_eq!(idx.offset_of(3), Some(114));
    // CRC 对正确记录区通过，翻转一字节即拒。
    let mut region = vec![0u8; 219];
    let _ = &mut region;
    // 用侧车 headers 的 CRC 校验一个错误内容必失败（record 内容为 0 ≠ 实际）。
    assert!(idx.verify_against(&region).is_err());
    // recordBytes 不符也拒。
    assert!(idx.verify_against(&region[..10]).is_err());

    // v1（20 字节头，无 CRC）。
    let mut v1 = Vec::new();
    v1.extend_from_slice(b"ERSTMT01");
    v1.extend_from_slice(&1u32.to_le_bytes());
    v1.extend_from_slice(&1u32.to_le_bytes());
    v1.extend_from_slice(&5u32.to_le_bytes());
    v1.extend_from_slice(&0u32.to_le_bytes());
    let i1 = StmtIdx::parse(&v1).expect("v1 侧车解析");
    assert_eq!(i1.version, 1);
    assert_eq!(i1.record_bytes, 5);
    assert_eq!(i1.offsets(), &[0]);
    assert!(i1.verify_against(&[0u8; 5]).is_err());

    // 长度不符 / 版本不符 / 首项非 0 / 偏移非严格递增。
    assert!(StmtIdx::parse(&raw[..raw.len() - 1]).is_err());
    let mut bad = raw.clone();
    bad[0] = b'X';
    assert!(StmtIdx::parse(&bad).is_err());
    let mut bad = raw.clone();
    bad[24..28].copy_from_slice(&4u32.to_le_bytes());
    assert!(StmtIdx::parse(&bad).is_err());
    // 首项必须为 0。
    let mut v1b = v1.clone();
    v1b[20..24].copy_from_slice(&1u32.to_le_bytes());
    assert!(StmtIdx::parse(&v1b).is_err());
}

#[test]
fn boot_meta_fixture_fields() {
    let (_, m, _) = fixture_paths();
    let img = open_default();
    let meta = img.meta();
    assert_eq!(meta.format_version, 3);
    assert_eq!(meta.files.len(), 2);
    assert_eq!(meta.labels.len(), 2);
    assert_eq!(meta.functions.len(), 2);
    assert_eq!(meta.functions[0].name, "SYSTEM_TITLE");
    assert_eq!(meta.functions[1].name, "MINI_UTIL");
    assert_eq!(meta.global_dims.len(), 1);
    assert_eq!(meta.global_dims[0].file, "00_const.ERH");
    assert_eq!(meta.private_dims.len(), 1);
    assert_eq!(meta.dim_parse_config.macros.len(), 1);
    assert_eq!(meta.dim_parse_config.macros[0], ("G_FLAG".into(), "1".into()));
    assert_eq!(meta.dim_parse_config.int_constants.len(), 2);
    assert_eq!(meta.dim_parse_config.str_constants.len(), 3);
    assert_eq!(meta.signatures.len(), 2);
    let _ = m;
}

// ---------------------------------------------------------------------------
// 2. ProgramImage：按块解 / 边界 / 缺侧车回退 / 侧车篡改拒收
// ---------------------------------------------------------------------------

#[test]
fn build_block_granular_and_out_of_range() {
    let (e, m, s) = fixture_paths();
    let opts = LoadOptions { window_max_blocks: 2, block_stmts: 2 };
    let img = ProgramImage::open(&e, &m, &s, &opts).unwrap();
    assert_eq!(img.block_stmts(), 2);
    assert_eq!(img.max_blocks(), 2);
    assert_eq!(img.block_count(), 3);
    assert_eq!(img.block_for_stmt(0), 0);
    assert_eq!(img.block_for_stmt(1), 0);
    assert_eq!(img.block_for_stmt(2), 1);
    assert_eq!(img.block_for_stmt(5), 2);

    let mut b0 = Block::default();
    img.build_block(0, &mut b0).unwrap();
    assert_eq!(b0.block_id, 0);
    assert_eq!(b0.first_pc, 0);
    assert_eq!(b0.count, 2);
    assert_eq!(b0.stmts.len(), 2);
    assert_eq!(b0.stmts[0].pc, 0);
    assert_eq!(b0.stmts[1].pc, 1);

    let mut b2 = Block::default();
    img.build_block(2, &mut b2).unwrap();
    assert_eq!(b2.first_pc, 4);
    assert_eq!(b2.count, 2);
    assert_eq!(b2.stmts[0].pc, 4);
    assert_eq!(b2.stmts[1].pc, 5);

    // 越界块（3 块之外）拒。
    let mut bx = Block::default();
    let err = img.build_block(3, &mut bx).unwrap_err();
    assert!(matches!(err, LoadError::Format(_)), "越界应为 Format: {err}");

    // 缺 block_stmts=0 → 默认 4096（opts 默认解析）。
    let d = LoadOptions::default();
    assert_eq!(d.resolved_block_stmts(), 4096);
    assert_eq!(d.resolved_max_blocks(), 8);

    // 语句下标越界拒。
    assert!(img.decode_stmt(6).is_err());
    assert!(img.flat_stmt(6).is_err());
}

#[test]
fn flat_record_is_copy_and_matches_block() {
    fn assert_copy<T: Copy>() {}
    assert_copy::<FlatStmt>();

    let img = open_default();
    let mut blk = Block::default();
    img.build_block(0, &mut blk).unwrap();
    assert_eq!(blk.stmts.len(), 6);
    for (i, st) in blk.stmts.iter().enumerate() {
        // Copy 小记录（非引用、非 Box）。
        let copy = *st;
        assert_eq!(copy.pc, i as u32);
        assert_eq!(copy.pc, img.flat_stmt(i as u32).unwrap().pc);
        // FlatStmtSource 同源同值（extra 起点依赖承载块 payload 布局，只比标量字段）。
        let via_trait = FlatStmtSource::stmt(&img, i as u32).unwrap();
        assert_eq!(via_trait.pc, st.pc);
        assert_eq!(via_trait.line, st.line);
        assert_eq!(via_trait.raw, st.raw);
        assert_eq!(via_trait.tag, st.tag);
        assert_eq!(via_trait.body_kind, st.body_kind);
        assert_eq!(via_trait.arg_tag, st.arg_tag);
        assert_eq!(via_trait.arg_body, st.arg_body);
        assert_eq!(via_trait.a, st.a);
        assert_eq!(via_trait.b, st.b);
        assert_eq!(via_trait.c, st.c);
        assert_eq!(via_trait.body_extra_len, st.body_extra_len);
        assert_eq!(via_trait.arg_extra_len, st.arg_extra_len);
    }
    // 记录本身是被 Block SoA 承载的；块内 pc 恒为全局下标。
    let last = blk.stmts.last().unwrap().pc;
    assert_eq!(last, img.stmt_count() - 1);
    // 记录体量：小记录（≤128B）。
    assert!(std::mem::size_of::<FlatStmt>() <= 128, "FlatStmt 大小 {}", std::mem::size_of::<FlatStmt>());
    // BlockBuilder 直接吃语句也能重建等价块。
    let stmts: Vec<_> = (0..img.stmt_count()).map(|pc| img.decode_stmt(pc).unwrap()).collect();
    let rebuilt = BlockBuilder::build(0, 0, &stmts);
    assert_eq!(rebuilt.stmts, blk.stmts);
}

#[test]
fn missing_stmt_idx_falls_back_to_record_scan() {
    let (dir, de, dm, ds) = copy_fixture_without_idx("no-idx");
    assert!(!ds.exists());
    let img = ProgramImage::open(&de, &dm, &ds, &LoadOptions::default())
        .expect("缺侧车应扫描回退");
    let reference = open_default();
    assert_eq!(img.stmt_count(), reference.stmt_count());
    assert_eq!(img.stmt_idx().version, 2);
    for pc in 0..img.stmt_count() {
        assert_eq!(img.decode_stmt(pc).unwrap(), reference.decode_stmt(pc).unwrap());
    }
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn tampered_or_truncated_sidecar_rejected() {
    let (dir, de, dm, ds) = copy_fixture_without_idx("bad-idx");
    let (_, _, s) = fixture_paths();
    let raw = std::fs::read(&s).unwrap();
    // CRC 字节破坏。
    let mut bad = raw.clone();
    bad[20] ^= 0xff;
    std::fs::write(&ds, &bad).unwrap();
    let err = ProgramImage::open(&de, &dm, &ds, &LoadOptions::default()).err().unwrap();
    assert!(matches!(err, LoadError::StmtIdx(_)), "CRC 破坏应 StmtIdx: {err}");

    // 偏移表破坏成非严格递增（第 2 项归 0）→ 侧车头解析拒收。
    let mut bad = raw.clone();
    bad[28..32].copy_from_slice(&0u32.to_le_bytes());
    std::fs::write(&ds, &bad).unwrap();
    let err = ProgramImage::open(&de, &dm, &ds, &LoadOptions::default()).err().unwrap();
    assert!(matches!(err, LoadError::StmtIdx(_)));

    // 截断的侧车。
    std::fs::write(&ds, &raw[..raw.len() - 4]).unwrap();
    let err = ProgramImage::open(&de, &dm, &ds, &LoadOptions::default()).err().unwrap();
    assert!(matches!(err, LoadError::StmtIdx(_)));

    // 恢复非法/缺失 meta。
    let (_, m, _) = fixture_paths();
    let _ = std::fs::remove_dir_all(&dir);
    let d2 = temp_dir("bad-meta");
    let de2 = d2.join("program.erbc");
    let dm2 = d2.join("program.meta");
    let ds2 = d2.join("program.stmt.idx");
    let (e, _j, sx) = fixture_paths();
    std::fs::copy(&e, &de2).unwrap();
    std::fs::copy(&sx, &ds2).unwrap();
    std::fs::write(&dm2, b"format-version \xff\xfe").unwrap();
    let err = ProgramImage::open(&de2, &dm2, &ds2, &LoadOptions::default()).err().unwrap();
    assert!(matches!(err, LoadError::Meta(_)), "坏 meta 应 Meta: {err}");
    // meta 缺未知段也应报错。
    let meta_text = std::fs::read_to_string(&m).unwrap();
    let bad_meta = meta_text.replacen("format-version 3", "format-version 3\nunknown-section 1", 1);
    std::fs::write(&dm2, bad_meta).unwrap();
    assert!(ProgramImage::open(&de2, &dm2, &ds2, &LoadOptions::default()).is_err());
    let _ = std::fs::remove_dir_all(&d2);
}

// ---------------------------------------------------------------------------
// 3. BlockWindow：LRU 逐出 / 保护块 / 预算门
// ---------------------------------------------------------------------------

struct CountingBudget {
    limit: u64,
    committed: u64,
}

impl WindowBudget for CountingBudget {
    fn try_charge(&mut self, bytes: u64) -> Result<(), (u64, u64)> {
        if self.committed + bytes > self.limit {
            Err((self.committed, self.limit))
        } else {
            self.committed += bytes;
            Ok(())
        }
    }
    fn release(&mut self, bytes: u64) {
        self.committed = self.committed.saturating_sub(bytes);
    }
}

#[test]
fn window_lru_eviction_and_metrics() {
    let (e, m, s) = fixture_paths();
    let img = ProgramImage::open(
        &e,
        &m,
        &s,
        &LoadOptions { window_max_blocks: 2, block_stmts: 2 },
    )
    .unwrap();
    let mut win = BlockWindow::new(2);
    let build = |id: u32, out: &mut Block| img.build_block(id, out);

    // 取块 0、1：入窗。
    assert_eq!(win.acquire(0, &[], build).unwrap().block_id, 0);
    assert_eq!(win.acquire(1, &[], build).unwrap().block_id, 1);
    assert_eq!(win.len(), 2);
    assert_eq!(win.builds(), 2);
    assert_eq!(win.evictions(), 0);

    // 命中 0 → 1 变最冷。
    assert_eq!(win.acquire(0, &[], build).unwrap().block_id, 0);
    assert_eq!(win.builds(), 2);
    assert_eq!(win.len(), 2);

    // 取块 2：应逐出 1（最冷），保留 0。
    assert_eq!(win.acquire(2, &[], build).unwrap().block_id, 2);
    assert_eq!(win.len(), 2);
    assert_eq!(win.evictions(), 1);
    assert!(win.contains(0));
    assert!(win.contains(2));
    assert!(!win.contains(1));
    assert!(win.window_bytes() > 0);

    // 保护块不可逐出：窗满且全部受保护时拒。
    let err = win.acquire(1, &[0, 2], build).unwrap_err();
    assert!(matches!(err, LoadError::Format(_)), "全保护应 Format: {err}");
    // 受保护子集：0 受保护，逐出 2。
    assert_eq!(win.acquire(1, &[0], build).unwrap().block_id, 1);
    assert!(win.contains(0));
    assert!(win.contains(1));
}

#[test]
fn window_budget_gate_with_eviction_and_exhaustion() {
    let (e, m, s) = fixture_paths();
    let img = ProgramImage::open(
        &e,
        &m,
        &s,
        &LoadOptions { window_max_blocks: 4, block_stmts: 2 },
    )
    .unwrap();
    let mut probe = Block::default();
    img.build_block(0, &mut probe).unwrap();
    let blk_bytes = probe.bytes.max(1);
    assert!(blk_bytes > 0);

    // 预算只够 1 块：第 2 块需逐出第 1 块后装入。
    let budget = CountingBudget { limit: blk_bytes, committed: 0 };
    let mut win = BlockWindow::with_budget(4, Box::new(budget));
    let build = |id: u32, out: &mut Block| img.build_block(id, out);
    win.acquire(0, &[], build).unwrap();
    assert_eq!(win.len(), 1);
    win.acquire(1, &[], build).unwrap();
    assert_eq!(win.len(), 1);
    assert!(win.contains(1));
    assert!(win.window_bytes() <= blk_bytes);

    // 预算 0：永远不足 → Budget 错误（无块可逐出）。
    let mut win0 = BlockWindow::with_budget(4, Box::new(CountingBudget { limit: 0, committed: 0 }));
    let err = win0.acquire(0, &[], build).unwrap_err();
    match err {
        LoadError::Budget { requested, committed, limit } => {
            assert_eq!(requested, blk_bytes);
            assert_eq!(committed, 0);
            assert_eq!(limit, 0);
        }
        other => panic!("应 Budget 错误: {other}"),
    }
    assert_eq!(win0.len(), 0);
    // 预算不足后释放/无块时也不得隐含成功。
    assert!(matches!(win0.acquire(0, &[0], build).unwrap_err(), LoadError::Budget { .. }));
}

#[test]
fn window_transient_and_clear_release_budget() {
    let (e, m, s) = fixture_paths();
    let img = ProgramImage::open(&e, &m, &s, &LoadOptions { block_stmts: 2, ..Default::default() }).unwrap();
    let mut probe = Block::default();
    img.build_block(0, &mut probe).unwrap();
    let blk_bytes = probe.bytes.max(1);
    let mut win = BlockWindow::with_budget(2, Box::new(CountingBudget { limit: blk_bytes, committed: 0 }));
    let build = |id: u32, out: &mut Block| img.build_block(id, out);
    // transient：不缓存，但走 charge→release。
    let t = win.load_transient(0, build).unwrap();
    assert_eq!(t.block_id, 0);
    assert_eq!(win.len(), 0);
    // 之后仍可装入整块（预算已归还）。
    win.acquire(0, &[], build).unwrap();
    assert_eq!(win.len(), 1);
    // invalidate 清空并归还预算。
    win.invalidate(0);
    assert_eq!(win.len(), 0);
    assert_eq!(win.window_bytes(), 0);
    win.acquire(0, &[], build).unwrap();
}

// FlatStmtSource trait 形态兼容性检查（对象安全 + 签名）。
fn _trait_shape(src: &dyn FlatStmtSource) -> u32 {
    let mut n = 0;
    for pc in 0..src.stmt_count() {
        if src.stmt(pc).is_some() {
            n += 1;
        }
    }
    n
}
