//! 独立纹理 mip 链（大图缩小不闪）的验收：**链的数值** + **缩小采样的像素**。
//!
//! 前半段是纯函数断言（不依赖 GPU）：层数、逐级盒式平均、预乘平均反预乘；
//! 后半段走 headless 离屏，断言「8×8 棋盘缩到 1×1」读出中灰（单级双线性会读出纯黑或纯白，
//! 那正是走动时频闪的成因），并保证 1:1 档与 mip 链引入前逐像素相同。

use canvas::images::{build_mip_chain, mip_levels, premultiply_rgba8};
use canvas::{Canvas, CanvasConfig};
use frame_ir::{quad_flags, Frame, FrameBuilder, QuadInst};

#[test]
fn mip_levels_counts_down_to_single_pixel() {
    assert_eq!(mip_levels(1, 1), 1);
    assert_eq!(mip_levels(2, 2), 2);
    assert_eq!(mip_levels(3, 5), 3, "非 2 的幂按最长边取 log2 上取整档");
    assert_eq!(mip_levels(256, 256), 9);
    assert_eq!(mip_levels(1024, 4), 11, "1×N 条带同样到底");
}

/// WGPU-VERIFY-02 数字归因：设置页往返后 `imageBytes=7,679,680` 恰好等于一张
/// 1200×1200 RGBA8 独立纹理的整条 mip 链（不是多张泄漏叠加；预算 64 MiB 下由 ImageStore 缓存保留）。
#[test]
fn settings_page_residual_bytes_match_one_1200_square_mip_chain() {
    assert_eq!(mip_levels(1200, 1200), 11);
    assert_eq!(
        frame_ir::asset_upload_bytes(frame_ir::TexFormat::Rgba8, 1200, 1200),
        7_679_680
    );
}

#[test]
fn mip_chain_averages_four_texels_per_level() {
    // 2×2：红 / 绿 / 蓝 / 白 ⇒ level1 只有 1 px，四色各占 1/4。
    let src: [u8; 16] = [
        255, 0, 0, 255, //
        0, 255, 0, 255, //
        0, 0, 255, 255, //
        255, 255, 255, 255,
    ];
    let chain = build_mip_chain(2, 2, &src);
    assert_eq!(chain.len(), 1);
    let (w, h, px) = &chain[0];
    assert_eq!((*w, *h), (1, 1));
    // 每个通道各有两个 255、四个 0 ⇒ 平均 = 255*2/4 = 127.5 → 127 或 128。
    for ch in 0..3 {
        assert!(
            (127..=128).contains(&px[ch]),
            "通道 {ch} 平均值 {} 不在 127..=128",
            px[ch]
        );
    }
    assert_eq!(px[3], 255);
}

#[test]
fn mip_chain_averages_in_premultiplied_space() {
    // 直通输入：一个不透明红 + 三个全透明**白**。上传前预乘后，透明像素的 RGB 归零，
    // mip 在预乘空间直接平均 ⇒ 输出仍是纯红（不再被透明像素的白拉灰），alpha = 255/4 ≈ 63。
    let straight: [u8; 16] = [
        255, 0, 0, 255, //
        255, 255, 255, 0, //
        255, 255, 255, 0, //
        255, 255, 255, 0,
    ];
    let premul = premultiply_rgba8(&straight).expect("有半透明/全透明像素时必须产出预乘副本");
    let chain = build_mip_chain(2, 2, &premul);
    let (_, _, px) = &chain[0];
    assert!(px[0] >= 62 && px[0] <= 64, "预乘红的平均值应 ≈63：{:?}", px);
    assert!(px[1] <= 1 && px[2] <= 1, "透明像素的白色不应混进预乘 RGB：{:?}", px);
    assert!((62..=64).contains(&px[3]), "覆盖率应为 255/4：{}", px[3]);

    // 全不透明零拷贝：不分配、返回 None。
    let opaque: [u8; 8] = [1, 2, 3, 255, 4, 5, 6, 255];
    assert!(premultiply_rgba8(&opaque).is_none());
}

#[test]
fn scaled_image_does_not_bleed_transparent_rgb() {
    // 2×2：左上不透明红，其余全透明**白**（直通口径）。放大到 4×4 时，硬件双线性在
    // 红边与透明白之间插值；旧口径会对直通 RGB 插值再预乘，边缘泛粉（G/B ≈ 48）。
    // 预乘后上传，透明像素 RGB 已归零，边缘只能读出纯红（G/B ≈ 0）。
    let Some(mut c) = headless(4) else { return };
    let straight: [u8; 16] = [
        255, 0, 0, 255, //
        255, 255, 255, 0, //
        255, 255, 255, 0, //
        255, 255, 255, 0,
    ];
    let mut b = FrameBuilder::new(4, 4);
    b.background(BG);
    b.upload_persistent_rgba8(21, 2, 2, &straight);
    let mut q = quad(21, 0.0, 0.0, 4.0, 4.0);
    q.flags = quad_flags::TEX_STANDALONE;
    b.quad(q);
    submit(&mut c, &b.encode());
    let buf = c.read_pixels();
    let edge = px(&buf, 4, 1, 0);
    assert!(edge[0] > 130, "红边仍应有覆盖：{:?}", edge);
    assert!(
        edge[1] <= 2 && edge[2] <= 2,
        "透明像素的白色渗进了红边（预期纯红，实际 {:?}）",
        edge
    );
}

#[test]
fn mip_chain_keeps_full_transparency() {
    let src = [0u8; 4 * 16];
    let chain = build_mip_chain(4, 4, &src);
    assert_eq!(chain.len(), 2, "4×4 的链 = 2×2 + 1×1");
    for (_, _, px) in &chain {
        assert!(px.iter().all(|v| *v == 0));
    }
}

// ---------------------------------------------------------------- GPU 侧

const BG: u32 = 0xFF00_0000;

fn headless(size: u32) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(size, size);
    cfg.atlas_size = 256;
    cfg.image_budget_bytes = 1 << 20;
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

fn submit(c: &mut Canvas, bytes: &[u8]) -> canvas::FrameStats {
    let f = Frame::decode(bytes).expect("decode");
    c.submit_and_wait(&f)
}

fn px(buf: &[u8], w: u32, x: u32, y: u32) -> [u8; 4] {
    let o = ((y * w + x) * 4) as usize;
    [buf[o], buf[o + 1], buf[o + 2], buf[o + 3]]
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
        flags: quad_flags::TEX_STANDALONE,
        blend: 0,
        clip: frame_ir::Clip::NONE,
    }
}

/// 8×8 棋盘：黑 / 白交替（RGB 与 alpha 全不透明）。
fn checkerboard8() -> Vec<u8> {
    let mut out = vec![0u8; 8 * 8 * 4];
    for y in 0..8u32 {
        for x in 0..8u32 {
            let v = if (x + y) % 2 == 0 { 0u8 } else { 255u8 };
            let i = ((y * 8 + x) * 4) as usize;
            out[i] = v;
            out[i + 1] = v;
            out[i + 2] = v;
            out[i + 3] = 255;
        }
    }
    out
}

#[test]
fn downscaled_image_reads_average_not_checker() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.upload_persistent_rgba8(11, 8, 8, &checkerboard8());
    // 整张棋盘铺进 1×1 像素：只有 mip 链能在「一个像素里」平均掉 64 个 texel。
    b.quad(quad(11, 3.0, 3.0, 1.0, 1.0));
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.draw_calls, 1);
    let buf = c.read_pixels();
    let w = 8u32;
    let p = px(&buf, w, 3, 3);
    assert!(
        (118..=138).contains(&p[0]),
        "棋盘缩到 1 px 应读出中灰，实读 {:?}（单级双线性会出 0/255 的频闪值）",
        p
    );
    assert_eq!(p[3], 255);
}

#[test]
fn mip_chain_does_not_change_one_to_one_pixels() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.upload_persistent_rgba8(12, 8, 8, &checkerboard8());
    b.quad(quad(12, 0.0, 0.0, 8.0, 8.0));
    submit(&mut c, &b.encode());
    let buf = c.read_pixels();
    let w = 8u32;
    // 1:1 档必须仍是硬边棋盘：level 0 未被 mip 生成破坏。
    for y in 0..8u32 {
        for x in 0..8u32 {
            let want = if (x + y) % 2 == 0 { 0u8 } else { 255u8 };
            let got = px(&buf, w, x, y)[0];
            assert!(
                (got as i32 - want as i32).abs() <= 1,
                "({x},{y}) 期望 {want}，实读 {got}"
            );
        }
    }
}

#[test]
fn mip_bytes_count_against_budget() {
    // 4/3 记账：256² 的链 = 256 KiB + 64 KiB + …，预算按**链总字节**卡（不是 base 一层）。
    let Some(mut c) = headless(8) else { return };
    let px_count = 256usize * 256usize;
    let mut big = vec![0u8; px_count * 4];
    for chunk in big.chunks_exact_mut(4) {
        chunk[3] = 255;
    }
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.upload_persistent_rgba8(13, 256, 256, &big);
    // 必须真被一条 quad 引用：没人引用的上传不落到 ImageStore（与 LRU「只留要画的图」同义）。
    b.quad(quad(13, 0.0, 0.0, 2.0, 2.0));
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.image_uploads, 1, "320 KiB（含 mip 链）在 1 MiB 测试预算内");
    assert_eq!(stats.image_misses, 0, "有图在库时不该记 miss");
}
