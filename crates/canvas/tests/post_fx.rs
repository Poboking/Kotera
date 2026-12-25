//! 后处理链（M4）的像素级验收：**恒等参数必须与直画逐字节同构**，
//! 而每一项效果都必须真的改变画面。
//!
//! 判据取自 CONTRACT-WGPU-RENDER §12.4：「全关必须与关前逐字节相同」。这里把它落成三条：
//! 1. `PostFx::is_off()`（默认值）根本不进链 —— 与不设后处理的画布逐字节相同；
//! 2. 链上开着但参数恒等（grade=1 + 恒等 LUT、tint=1、bloom=0、vignette=0）时，
//!    往返（sRGB 解码 → 链内线性 → 精确 sRGB 编码）只允许 8 bit 量化级差；
//! 3. bloom / vignette 打开后画面必须变（否则「开关有效」是假的）。
//!
//! 没有可用 adapter 的机器直接跳过（CI 无 GPU 时不许假红）。

use canvas::post::PostFx;
use canvas::{Canvas, CanvasConfig};
use frame_ir::{Frame, FrameBuilder, RectInst};

const BG: u32 = 0xFF00_0000;

fn headless(size: u32) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(size, size);
    cfg.atlas_size = 256;
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

/// 一张有亮部、有暗部的测试帧：底色黑 + 中央白色方块（bloom 的种子）。
fn bright_box_frame(size: u32) -> Vec<u8> {
    let mut b = FrameBuilder::new(size, size);
    b.background(BG);
    let q = size as f32 / 4.0;
    b.rect(RectInst::solid(q, q, q * 2.0, q * 2.0, 0xFFFF_FFFF));
    b.encode()
}

fn px(buf: &[u8], w: u32, x: u32, y: u32) -> [u8; 4] {
    let o = ((y * w + x) * 4) as usize;
    [buf[o], buf[o + 1], buf[o + 2], buf[o + 3]]
}

fn max_diff(a: &[u8], b: &[u8]) -> (u32, usize) {
    assert_eq!(a.len(), b.len());
    let mut max = 0u32;
    let mut over2 = 0usize;
    for (x, y) in a.iter().zip(b.iter()) {
        let d = (*x as i32 - *y as i32).unsigned_abs();
        max = max.max(d);
        if d > 2 {
            over2 += 1;
        }
    }
    (max, over2)
}

#[test]
fn post_off_is_byte_identical_to_no_post() {
    let Some(mut a) = headless(32) else { return };
    let Some(mut b) = headless(32) else { return };
    let bytes = bright_box_frame(32);
    let frame = Frame::decode(&bytes).expect("decode");
    a.submit_and_wait(&frame);
    // 显式再设一次默认值（`is_off()` 必须为真，否则这条用例本身失效）
    b.set_post(PostFx::default());
    assert!(b.post().is_off(), "默认参数必须判全关");
    b.submit_and_wait(&frame);
    let (max, over2) = max_diff(&a.read_pixels(), &b.read_pixels());
    assert_eq!((max, over2), (0, 0), "全关后处理必须逐字节相同");
}

#[test]
fn identity_chain_roundtrips_within_quantization() {
    let Some(mut base) = headless(32) else { return };
    let Some(mut post) = headless(32) else { return };
    let bytes = bright_box_frame(32);
    let frame = Frame::decode(&bytes).expect("decode");
    base.submit_and_wait(&frame);
    // 恒等：grade=1 用缺省恒等 LUT，tint=1，bloom/vignette=0 ⇒ 只有一次往返编码损耗。
    post.set_post(PostFx {
        grade: 1.0,
        ..PostFx::default()
    });
    post.submit_and_wait(&frame);
    let (max, over2) = max_diff(&base.read_pixels(), &post.read_pixels());
    assert!(
        max <= 2 && over2 == 0,
        "恒等链只允许 8bit 量化级差，实际 max={max} over2={over2}"
    );
}

/// 半透明多色叠加在 sRGB 数值空间混合：场景纹理改 Rgba8Unorm 后，恒等后处理链
/// 与直画的差异必须仍只有 8bit 量化级差（旧 sRGB 场景会在 sdRGB 空间混合，偏差远大于 2）。
#[test]
fn identity_chain_preserves_srgb_blend_of_translucent_layers() {
    let Some(mut base) = headless(64) else { return };
    let Some(mut post) = headless(64) else { return };
    let mut b = FrameBuilder::new(64, 64);
    b.background(0xFF10_2040);
    b.rect(RectInst::solid(8.0, 8.0, 40.0, 40.0, 0x80FF_8040));
    b.rect(RectInst::solid(20.0, 20.0, 30.0, 30.0, 0x8000_FF80));
    let bytes = b.encode();
    let frame = Frame::decode(&bytes).expect("decode");
    base.submit_and_wait(&frame);
    post.set_post(PostFx {
        grade: 1.0,
        ..PostFx::default()
    });
    post.submit_and_wait(&frame);
    let (max, over2) = max_diff(&base.read_pixels(), &post.read_pixels());
    assert!(
        max <= 2 && over2 == 0,
        "半透明叠加在恒等链只允许量化级差，实际 max={max} over2={over2}"
    );
}

#[test]
fn bloom_bleeds_light_outside_the_box() {
    let Some(mut base) = headless(32) else { return };
    let Some(mut glow) = headless(32) else { return };
    let bytes = bright_box_frame(32);
    let frame = Frame::decode(&bytes).expect("decode");
    base.submit_and_wait(&frame);
    glow.set_post(PostFx {
        bloom: 2.0,
        threshold: 0.5,
        ..PostFx::default()
    });
    glow.submit_and_wait(&frame);
    let a = base.read_pixels();
    let b = glow.read_pixels();
    assert_eq!(px(&a, 32, 4, 4), [0, 0, 0, 255], "框外原为纯黑");
    let leaked = px(&b, 32, 4, 4);
    assert!(
        leaked[0] > 8,
        "bloom 应把亮部溢出到框外，实际 {leaked:?}"
    );
}

#[test]
fn vignette_darkens_corners_more_than_centre() {
    let Some(mut c) = headless(32) else { return };
    let mut builder = FrameBuilder::new(32, 32);
    builder.background(0xFFFF_FFFF);
    let bytes = builder.encode();
    let frame = Frame::decode(&bytes).expect("decode");
    c.set_post(PostFx {
        vignette: 1.0,
        ..PostFx::default()
    });
    c.submit_and_wait(&frame);
    let buf = c.read_pixels();
    let centre = px(&buf, 32, 16, 16)[0];
    let corner = px(&buf, 32, 0, 0)[0];
    assert!(
        corner + 40 < centre,
        "暗角应显著压暗四角：centre={centre} corner={corner}"
    );
}

#[test]
fn grade_lut_is_applied_when_strength_is_one() {
    let Some(mut c) = headless(8) else { return };
    // 8³ LUT：把 RGB 整体压到 1/4（每个格点自己乘 0.25）。
    let n = 8u32;
    let mut lut = vec![0u8; (n * n * n * 4) as usize];
    for b in 0..n {
        for g in 0..n {
            for r in 0..n {
                let o = (((b * n + g) * n + r) * 4) as usize;
                lut[o] = (r * 64 / (n - 1)) as u8;
                lut[o + 1] = (g * 64 / (n - 1)) as u8;
                lut[o + 2] = (b * 64 / (n - 1)) as u8;
                lut[o + 3] = 255;
            }
        }
    }
    c.set_lut(n, &lut).expect("LUT 尺寸正确");
    let mut builder = FrameBuilder::new(8, 8);
    builder.background(0xFFFF_FFFF);
    let bytes = builder.encode();
    let frame = Frame::decode(&bytes).expect("decode");
    c.set_post(PostFx {
        grade: 1.0,
        ..PostFx::default()
    });
    c.submit_and_wait(&frame);
    let v = px(&c.read_pixels(), 8, 4, 4)[0];
    assert!(
        (100..=140).contains(&v),
        "LUT 把纯白压到约 1/4（sRGB 编码后 ≈137），实际 {v}"
    );
}

#[test]
fn bad_lut_length_is_rejected() {
    let Some(mut c) = headless(8) else { return };
    let err = c.set_lut(4, &[0u8; 8]).expect_err("长度不对必须报错");
    assert!(err.contains("LUT"), "错误信息要点名 LUT，实际：{err}");
}



