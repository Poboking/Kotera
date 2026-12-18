//! WAVE-18 ktx2-pack：超大 sheet 源矩形裁剪路径的 canvas 侧验收。
//!
//! 背景（审计读数见 `evidence/lanes/ktx2-pack.md`）：4.981 语料存在 8000x4000 / 6962x6189
//! 等 CSV 拼图父图，整表 RGBA8 + mip 链超过 `CanvasConfig::default().image_budget_bytes`
//! （64 MiB）——canvas 的 `ImageStore::upsert_rgba8` 会按预算拒收，且 122~164 MiB 的整表
//! 像素拷贝本身就是桌面/真机的峰值来源。裁剪路径把「整表上传」换成「按 sprite 源矩形
//! 裁剪后的小纹理上传」，本文件在 canvas 边界钉死两条事实：
//! 1. 超预算整表上传被拒收、计 `rejected`，引用它的 quad 记 `image_misses` 并进
//!    `missing_texture_ids`（编码侧据此重传；不会出现静默假画）；
//! 2. 同一张 sheet 的源矩形裁剪块（64x64）逐像素精确渲染、总占用在预算内。
//!
//! 合成 sheet 取 2048x2048 RGBA8（base 16 MiB，mip 链 ~22.4 MiB）配 8 MiB 预算，
//! 与 8000x4000 配 64 MiB 预算同构（链/预算比 ~2.8x vs ~3.3x）。没有可用 adapter 的机器
//! 直接跳过（与 v5_patch.rs / image_assets.rs 同口径）。

use canvas::images::FormatPolicy;
use canvas::{Canvas, CanvasConfig, FrameStats};
use frame_ir::{asset_upload_bytes, Frame, FrameBuilder, QuadInst, TexFormat};

const W: u32 = 128;
const H: u32 = 64;
const BG: u32 = 0xFF00_0000;
const BUDGET: u64 = 8 << 20;
const TILE: u32 = 64;
const SHEET_SIDE: u32 = 2048;

fn headless(budget: u64) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(W, H);
    cfg.atlas_size = 256;
    cfg.image_budget_bytes = budget;
    cfg.texture_policy = FormatPolicy::Force(TexFormat::Rgba8);
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

/// 确定性 RGBA8 测试图案：每个坐标唯一可辨。
fn pixel(x: u32, y: u32) -> [u8; 4] {
    [
        (x.wrapping_mul(3) + y.wrapping_mul(5) + 17) as u8,
        (x.wrapping_add(y.wrapping_mul(7)) ^ 0x5A) as u8,
        (x.wrapping_mul(11) + y * 2 + 3) as u8,
        255,
    ]
}

fn sheet_pixels(side: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity((side * side * 4) as usize);
    for y in 0..side {
        for x in 0..side {
            out.extend_from_slice(&pixel(x, y));
        }
    }
    out
}

/// 从 sheet 行主序 RGBA8 里裁出 `(x, y, w, h)` 子矩形（源矩形裁剪的等价物）。
fn crop(sheet: &[u8], sheet_w: u32, x: u32, y: u32, w: u32, h: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity((w * h * 4) as usize);
    for row in y..y + h {
        let start = ((row * sheet_w + x) * 4) as usize;
        out.extend_from_slice(&sheet[start..start + (w * 4) as usize]);
    }
    out
}

fn quad(id: u64, dx: f32, dy: f32, dw: f32, dh: f32) -> QuadInst {
    QuadInst {
        id,
        dx,
        dy,
        dw,
        dh,
        u0: 0.0,
        v0: 0.0,
        u1: 1.0,
        v1: 1.0,
        color: 0xFFFF_FFFF,
        z: 0,
        flags: frame_ir::quad_flags::TEX_STANDALONE,
        blend: 0,
        clip: frame_ir::Clip::NONE,
    }
}

fn render(c: &mut Canvas, bytes: &[u8]) -> FrameStats {
    let f = Frame::decode(bytes).expect("decode");
    c.submit_and_wait(&f)
}

fn px_at(buf: &[u8], x: u32, y: u32) -> [u8; 4] {
    let i = ((y * W + x) * 4) as usize;
    [buf[i], buf[i + 1], buf[i + 2], buf[i + 3]]
}

#[test]
fn oversized_sheet_upload_is_rejected_and_reported_missing() {
    let Some(mut small) = headless(BUDGET) else {
        return;
    };
    let sheet = sheet_pixels(SHEET_SIDE);
    let whole_chain = asset_upload_bytes(TexFormat::Rgba8, SHEET_SIDE, SHEET_SIDE);
    assert!(whole_chain > BUDGET, "合成 sheet 必须超预算（chain={whole_chain}）");

    let id = 0x5EED_0010u64;
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_persistent_rgba8(id, SHEET_SIDE as u16, SHEET_SIDE as u16, &sheet);
    b.quad(quad(id, 0.0, 0.0, W as f32, H as f32));
    let stats = render(&mut small, &b.encode());

    assert!(small.images().format_of(id).is_none(), "超预算整表不得驻留");
    assert_eq!(small.images().used_bytes(), 0);
    assert_eq!(small.image_bytes().0, 0);
    // rejected = upsert 预算闸拒收 1 次 + 本帧 quad 的 touch 失败 1 次（ImageStore::touch 缺条目也计 rejected）。
    assert_eq!(small.images().rejected, 2, "预算闸拒收 + touch miss 各记一次 rejected");
    assert_eq!(stats.image_uploads, 0, "拒收的上传不得计入 image_uploads");
    assert_eq!(stats.image_misses, 1, "引用了未驻留的独立纹理必须记 miss");
    assert_eq!(stats.missing_texture_ids, vec![id]);
    assert!(small.images().budget_bytes() >= small.images().used_bytes());
    let got = small.read_pixels();
    assert_eq!(px_at(&got, 0, 0), [0, 0, 0, 255], "缺图 quad 被跳过，露出清屏底色");

    // 预算放开（32 MiB > 22.4 MiB 链）时同一份整表可被接受 —— 证明拒收是预算判定而非数据问题。
    let Some(mut roomy) = headless(32 << 20) else {
        return;
    };
    let id2 = 0x5EED_0011u64;
    let mut b2 = FrameBuilder::new_v5(W, H);
    b2.background(BG);
    b2.upload_persistent_rgba8(id2, SHEET_SIDE as u16, SHEET_SIDE as u16, &sheet);
    b2.quad(quad(id2, 0.0, 0.0, W as f32, H as f32));
    let stats2 = render(&mut roomy, &b2.encode());
    assert_eq!(stats2.image_uploads, 1);
    assert_eq!(stats2.image_misses, 0);
    assert_eq!(roomy.images().rejected, 0);
    assert_eq!(roomy.images().used_bytes(), whole_chain, "驻留字节 = 整条 mip 链");
    // image_bytes() 的元组序是 (used, peak, base)：base 层合计 = 单层 RGBA8。
    let (used2, peak2, base2) = roomy.image_bytes();
    assert_eq!(used2, whole_chain);
    assert_eq!(peak2, whole_chain);
    assert_eq!(base2, u64::from(SHEET_SIDE) * u64::from(SHEET_SIDE) * 4);
}

#[test]
fn cropped_region_tiles_render_exact_within_budget() {
    let Some(mut c) = headless(BUDGET) else {
        return;
    };
    let sheet = sheet_pixels(SHEET_SIDE);
    let (ax, ay) = (0u32, 0u32);
    let (bx, by) = (1536u32, 1024u32);
    let tile_a = crop(&sheet, SHEET_SIDE, ax, ay, TILE, TILE);
    let tile_b = crop(&sheet, SHEET_SIDE, bx, by, TILE, TILE);
    let id_a = 0x5EED_00A1u64;
    let id_b = 0x5EED_00B2u64;
    let tile_chain = asset_upload_bytes(TexFormat::Rgba8, TILE, TILE);

    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_persistent_rgba8(id_a, TILE as u16, TILE as u16, &tile_a);
    b.upload_persistent_rgba8(id_b, TILE as u16, TILE as u16, &tile_b);
    b.quad(quad(id_a, 0.0, 0.0, TILE as f32, TILE as f32));
    b.quad(quad(id_b, TILE as f32, 0.0, TILE as f32, TILE as f32));
    let stats = render(&mut c, &b.encode());

    assert_eq!(stats.image_uploads, 2);
    assert_eq!(stats.image_misses, 0);
    assert_eq!(c.images().rejected, 0);
    assert_eq!(c.images().used_bytes(), tile_chain * 2);
    let (bytes, peak, base) = c.image_bytes();
    assert_eq!(bytes, tile_chain * 2);
    assert_eq!(base, u64::from(TILE) * u64::from(TILE) * 4 * 2);
    assert!(peak >= bytes && bytes <= BUDGET, "裁剪块总占用必须在预算内");
    assert!(
        bytes < asset_upload_bytes(TexFormat::Rgba8, SHEET_SIDE, SHEET_SIDE) / 8,
        "裁剪后显存占用远小于整表"
    );

    let got = c.read_pixels();
    for y in 0..H {
        for x in 0..W {
            let want = if x < TILE {
                pixel(ax + x, ay + y)
            } else {
                pixel(bx + (x - TILE), by + y)
            };
            assert_eq!(px_at(&got, x, y), want, "裁剪块像素 ({x},{y}) 必须逐字节一致");
        }
    }
}

#[test]
fn budget_is_enforced_per_cropped_tile() {
    const TILE_BUDGET: u64 = 1 << 20;
    let Some(mut c) = headless(TILE_BUDGET) else {
        return;
    };
    let sheet = sheet_pixels(SHEET_SIDE);
    let big_side = 512u32;
    let small_side = 256u32;
    let big_chain = asset_upload_bytes(TexFormat::Rgba8, big_side, big_side);
    let small_chain = asset_upload_bytes(TexFormat::Rgba8, small_side, small_side);
    assert!(big_chain > TILE_BUDGET && small_chain <= TILE_BUDGET);

    let id_big = 0x5EED_0B16u64;
    let id_small = 0x5EED_0531u64;
    let big = crop(&sheet, SHEET_SIDE, 0, 0, big_side, big_side);
    let small = crop(&sheet, SHEET_SIDE, 64, 32, small_side, small_side);
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_persistent_rgba8(id_big, big_side as u16, big_side as u16, &big);
    b.upload_persistent_rgba8(id_small, small_side as u16, small_side as u16, &small);
    b.quad(quad(id_big, 0.0, 0.0, 64.0, 64.0));
    b.quad(quad(id_small, 64.0, 0.0, 64.0, 64.0));
    let stats = render(&mut c, &b.encode());

    assert!(c.images().format_of(id_big).is_none(), "超大裁剪块仍被预算拒收");
    assert!(c.images().format_of(id_small).is_some(), "预算内的裁剪块正常驻留");
    // rejected = 大块 upsert 拒收 1 + 其 quad touch miss 1。
    assert_eq!(c.images().rejected, 2);
    assert_eq!(c.images().used_bytes(), small_chain);
    assert_eq!(stats.image_uploads, 1);
    assert_eq!(stats.image_misses, 1);
    assert_eq!(stats.missing_texture_ids, vec![id_big]);
    // 左半缺图露出底色，右半 256x256 -> 64x64 缩绘成功（只验证非底色，逐像素比对见上一个用例）。
    let got = c.read_pixels();
    assert_eq!(px_at(&got, 0, 0), [0, 0, 0, 255]);
    assert_ne!(px_at(&got, 96, 32), [0, 0, 0, 255]);
}
