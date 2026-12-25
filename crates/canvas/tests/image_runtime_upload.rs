//! 运行期 RGBA8 纹理注册路径（不经帧上传段）的像素级验收。
//!
//! 宿主解码链把解码好的位图经 [`Canvas::upload_rgba8`] 按句柄喂进 `ImageStore`，
//! 帧里的独立纹理 quad 用同一句柄引用。本文件钉死三条事实：
//! 1. 运行期注册的纹理能被 quad 采样，矩形内部像素与位图一致，邻域不露底色；
//! 2. 同句柄重写复用同一条目（去重），不重复建纹理；
//! 3. 直通 alpha 纹理按 alpha 与底色混合（与帧上传段同口径）。
//!
//! 无可用 adapter 的机器直接跳过（与 `image_pipeline.rs` 同口径，CI 无 GPU 不许假红）。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{quad_flags, Clip, Frame, FrameBuilder, QuadInst};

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

fn px(buf: &[u8], w: u32, x: u32, y: u32) -> [u8; 4] {
    let o = ((y * w + x) * 4) as usize;
    [buf[o], buf[o + 1], buf[o + 2], buf[o + 3]]
}

fn quad(id: u64, dx: f32, dy: f32, dw: f32, dh: f32, z: i16) -> QuadInst {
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
        z,
        flags: quad_flags::TEX_STANDALONE,
        blend: 0,
        clip: Clip::NONE,
    }
}

/// 填色 `(r,g,b)` 的 `side×side` 不透明位图。
fn solid(r: u8, g: u8, b: u8, side: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity((side * side * 4) as usize);
    for _ in 0..side * side {
        out.extend_from_slice(&[r, g, b, 255]);
    }
    out
}

#[test]
fn runtime_registered_texture_quads_pixel_exact() {
    let Some(mut c) = headless(8) else { return };
    let id = 0xBEEF_0001u64;
    let ok = c.upload_rgba8(id, 4, 4, &solid(255, 0, 0, 4));
    assert!(ok, "合法 4x4 RGBA8 必须注册成功");
    assert!(c.images().format_of(id).is_some(), "条目必须驻留");

    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.quad(quad(id, 0.0, 0.0, 4.0, 4.0, 0));
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    let stats = c.submit_and_wait(&f);
    assert_eq!(stats.image_misses, 0, "运行期注册的纹理不得记 miss");

    let buf = c.read_pixels();
    // 矩形内部：红；邻域：黑底。
    assert_eq!(px(&buf, 8, 1, 1), [255, 0, 0, 255], "矩形内部 texel");
    assert_eq!(px(&buf, 8, 3, 3), [255, 0, 0, 255], "矩形右下 texel");
    assert_eq!(px(&buf, 8, 5, 1), [0, 0, 0, 255], "右邻不露图");
    assert_eq!(px(&buf, 8, 1, 5), [0, 0, 0, 255], "下邻不露图");
}

#[test]
fn same_handle_reregister_reuses_one_entry() {
    let Some(mut c) = headless(8) else { return };
    let id = 0xBEEF_0002u64;

    c.upload_rgba8(id, 4, 4, &solid(255, 0, 0, 4));
    let entries_after_first = c.images().len();
    let used_after_first = c.images().used_bytes();

    // 同句柄同尺寸重写为绿：复用纹理与条目，不新建第二条。
    c.upload_rgba8(id, 4, 4, &solid(0, 255, 0, 4));
    assert_eq!(c.images().len(), entries_after_first, "同句柄不得新增条目");
    assert_eq!(c.images().used_bytes(), used_after_first, "占用字节不得变");

    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.quad(quad(id, 0.0, 0.0, 4.0, 4.0, 0));
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f);

    let buf = c.read_pixels();
    assert_eq!(px(&buf, 8, 1, 1), [0, 255, 0, 255], "重写后的像素必须生效");
}

#[test]
fn runtime_texture_alpha_blends_over_background() {
    let Some(mut c) = headless(4) else { return };
    let id = 0xBEEF_0003u64;
    // 半透明蓝（alpha 128）压在黑底上 ⇒ 蓝通道 ≈ 128，红绿 ≈ 0。
    let mut blue = Vec::with_capacity(4 * 4 * 4);
    for _ in 0..4 * 4 {
        blue.extend_from_slice(&[0, 0, 255, 128]);
    }
    assert!(c.upload_rgba8(id, 4, 4, &blue));

    let mut b = FrameBuilder::new(4, 4);
    b.background(BG);
    b.quad(quad(id, 0.0, 0.0, 4.0, 4.0, 0));
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f);

    let buf = c.read_pixels();
    let p = px(&buf, 4, 1, 1);
    assert!(p[0] <= 2, "半透明蓝压黑红通道应≈0，实际 {p:?}");
    assert!(p[1] <= 2, "半透明蓝压黑绿通道应≈0，实际 {p:?}");
    assert!(
        (p[2] as i32 - 128).abs() <= 2,
        "半透明蓝压黑蓝通道应≈128，实际 {p:?}"
    );
}
