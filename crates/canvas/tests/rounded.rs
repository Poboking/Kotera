//! 圆角纯色块（`quad_flags::ROUNDED` / `mode::ROUNDED`）：四角半径走 uv，片元算圆角盒距离场。
//!
//! 断言的是**读回的像素**：半径 0 必须与直角纯色块等价；半径 > 0 时角点透明、中心与边中点
//! 实心；四角半径可以各不相同。半径没夹紧、象限选错、距离场符号写反，任何一种都会红。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{quad_flags, Frame, FrameBuilder, QuadInst, RectInst};

const BG: u32 = 0xFF00_0000;
const SIZE: f32 = 64.0;

fn headless() -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(64, 64);
    cfg.atlas_size = 64;
    cfg.atlas_pages = 1;
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

fn px(buf: &[u8], x: u32, y: u32) -> [u8; 4] {
    let o = ((y * 64 + x) * 4) as usize;
    [buf[o], buf[o + 1], buf[o + 2], buf[o + 3]]
}

fn submit(c: &mut Canvas, b: &FrameBuilder) -> canvas::FrameStats {
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f)
}

/// 画一个 `SIZE²` 的块；`radii = [tl, tr, br, bl]`，用 ROUNDED 标志（uv 载半径）。
fn render(c: &mut Canvas, radii: [f32; 4], rounded: bool) -> Vec<u8> {
    let mut b = FrameBuilder::new(64, 64);
    b.background(BG);
    if rounded {
        b.quad(QuadInst {
            id: 0,
            dx: 0.0,
            dy: 0.0,
            dw: SIZE,
            dh: SIZE,
            u0: radii[0],
            v0: radii[1],
            u1: radii[2],
            v1: radii[3],
            color: 0xFFFF_FFFF,
            z: 0,
            flags: quad_flags::ROUNDED,
            blend: 0,
            clip: frame_ir::Clip::NONE,
        });
    } else {
        // 对照组走老路径的纯色矩形（RectInst → mode SOLID），与圆角块逐字节比。
        b.rect(RectInst::solid(0.0, 0.0, SIZE, SIZE, 0xFFFF_FFFF));
    }
    let s = submit(c, &b);
    assert_eq!(s.draw_calls, 1, "一个块一次 draw");
    c.read_pixels()
}

#[test]
fn zero_radius_matches_plain_solid_rect() {
    let Some(mut c) = headless() else { return };
    let plain = render(&mut c, [0.0; 4], false);
    let rounded = render(&mut c, [0.0; 4], true);
    assert_eq!(plain, rounded, "半径 0 必须与直角纯色块逐字节相同");
    assert_eq!(px(&plain, 1, 1), [255, 255, 255, 255], "角点应实心");
}

#[test]
fn rounded_corners_are_cut_but_center_and_edge_mid_stay_solid() {
    let Some(mut c) = headless() else { return };
    let buf = render(&mut c, [16.0; 4], true);
    assert!(px(&buf, 1, 1)[0] < 8, "圆角外的角点必须透明：{:?}", px(&buf, 1, 1));
    assert!(px(&buf, 32, 32)[0] > 240, "中心必须实心");
    assert!(px(&buf, 32, 1)[0] > 240, "上边中点必须实心（半径不该裁到边中）");
    assert!(px(&buf, 1, 32)[0] > 240, "左边中点必须实心");
}

#[test]
fn capsule_radius_reaches_top_center_only() {
    let Some(mut c) = headless() else { return };
    // 半径 = 半边长 ⇒ 每边都收成半圆（胶囊/圆）。
    let buf = render(&mut c, [32.0; 4], true);
    assert!(px(&buf, 1, 1)[0] < 8, "角落必须透明");
    assert!(px(&buf, 32, 1)[0] > 240, "顶端中点必须实心（半圆的极点）");
    assert!(px(&buf, 32, 32)[0] > 240, "中心必须实心");
}

#[test]
fn per_corner_radii_are_independent() {
    let Some(mut c) = headless() else { return };
    // 只有左上圆角 32，其余直角。
    let buf = render(&mut c, [32.0, 0.0, 0.0, 0.0], true);
    assert!(px(&buf, 1, 1)[0] < 8, "左上角必须被裁掉");
    assert!(px(&buf, 62, 1)[0] > 240, "右上角必须仍是直角（实心）");
    assert!(px(&buf, 62, 62)[0] > 240, "右下角必须仍是直角（实心）");
    assert!(px(&buf, 1, 62)[0] > 240, "左下角必须仍是直角（实心）");
}
