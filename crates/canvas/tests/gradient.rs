//! 两停点线性渐变（`quad_flags::GRADIENT`）的像素级验收。
//!
//! 渐变条是语料里唯一的「逐列 1px 填充」大户（`@HTML_RECT_BAR` 的 100 段小矩形折成一条带），
//! 编码侧按相邻停点拆成 ≤15 个四边形 —— 这里钉住「真的在插值、轴选对了、alpha 照乘」。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{quad_flags, Frame, FrameBuilder, QuadInst};

const BG: u32 = 0xFF00_0000;

fn headless(size: u32) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(size, size);
    cfg.atlas_size = 64;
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

/// 起点色 ARGB + 终点色填进 `uv.xyz`（0..1），`uv.w` = 轴。
fn grad(dx: f32, dy: f32, dw: f32, dh: f32, from: u32, to: u32, axis: f32) -> QuadInst {
    let ch = |s: u32| ((to >> s) & 0xFF) as f32 / 255.0;
    QuadInst {
        id: 0,
        dx,
        dy,
        dw,
        dh,
        u0: ch(16),
        v0: ch(8),
        u1: ch(0),
        v1: axis,
        color: from,
        z: 0,
        flags: quad_flags::GRADIENT,
        // 终点 alpha 走 blend 字节（见 frame_ir::quad_flags::GRADIENT）
        blend: ((to >> 24) & 0xFF) as u8,
        clip: frame_ir::Clip::NONE,
    }
}

fn submit(c: &mut Canvas, bytes: &[u8]) -> canvas::FrameStats {
    let f = Frame::decode(bytes).expect("decode");
    c.submit_and_wait(&f)
}

#[test]
fn horizontal_gradient_interpolates_and_needs_no_texture() {
    let Some(mut c) = headless(16) else { return };
    let mut b = FrameBuilder::new(16, 16);
    b.background(BG);
    // 黑 → 白，横跨整屏（8 条相邻段，与编码侧的拆法同构）
    let segs = 8;
    for i in 0..segs {
        let x = 16.0 * i as f32 / segs as f32;
        let w = 16.0 / segs as f32;
        let from = 0xFF00_0000 | (i as u32 * 255 / segs) * 0x0101_01;
        let to = 0xFF00_0000 | ((i + 1) as u32 * 255 / segs) * 0x0101_01;
        b.quad(grad(x, 4.0, w, 8.0, from, to, 0.0));
    }
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.image_uploads, 0, "渐变不采样纹理，不许产生上传");
    assert_eq!(stats.image_misses, 0, "渐变不是缺图");
    let buf = c.read_pixels();
    let left = px(&buf, 16, 0, 8)[0] as i32;
    let mid = px(&buf, 16, 8, 8)[0] as i32;
    let right = px(&buf, 16, 15, 8)[0] as i32;
    assert!(left <= 8, "左端应近黑，实际 {left}");
    assert!((mid - 128).abs() <= 10, "中段应 ≈128（真插值，不是台阶），实际 {mid}");
    assert!(right >= 240, "右端应近白，实际 {right}");
    // 纵向不变（h 之外的背景色）
    assert_eq!(px(&buf, 16, 8, 2), [0, 0, 0, 255]);
}

#[test]
fn vertical_axis_and_alpha_are_honoured() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(0xFFFF_FFFF);
    // 半透明黑（alpha=128）纵向渐变到不透明黑：上边应被底白透出一半
    b.quad(grad(0.0, 0.0, 8.0, 8.0, 0x8000_0000, 0xFF00_0000, 1.0));
    submit(&mut c, &b.encode());
    let buf = c.read_pixels();
    let top = px(&buf, 8, 4, 0)[0] as i32;
    let bottom = px(&buf, 8, 4, 7)[0] as i32;
    // 首行像素中心 k = 0.0625（8px 高）⇒ alpha ≈ 0.53 ⇒ 白底透出 ≈ 0.47*255 ≈ 119。
    assert!(
        (top - 119).abs() <= 8,
        "上沿应 ≈119（alpha 从 0.5 起步的线性斜坡），实际 {top}"
    );
    assert!(bottom <= 8, "下沿不透明 ⇒ 近黑，实际 {bottom}");
}

