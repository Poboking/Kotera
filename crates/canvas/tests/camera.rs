//! R7：正交相机（帧头 `cam_*`）与上屏等比映射。
//!
//! 相机在着色器里消费（`shader.wgsl` 的 `g.cam`），等比映射是纯函数 [`canvas::fit_rect`]。
//! 这里两件事都验：像素级断言「相机矩形即取景框」，以及各种屏幕尺寸下的适配矩形。

use canvas::{fit_rect, Canvas, CanvasConfig};
use frame_ir::{Frame, FrameBuilder, RectInst};

const BG: u32 = 0xFF00_0000;

fn headless(size: u32) -> Option<Canvas> {
    match Canvas::headless(CanvasConfig::new(size, size)) {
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

fn submit(c: &mut Canvas, b: &FrameBuilder) -> canvas::FrameStats {
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f)
}

#[test]
fn camera_rect_zooms_and_pans() {
    let Some(mut c) = headless(8) else { return };

    // 相机取左上 1/4（0,0,4,4）⇒ 画布 8×8 的目标上，画布 4×4 的区域铺满整屏。
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.camera(0.0, 0.0, 4.0, 4.0);
    b.rect(RectInst::solid(0.0, 0.0, 2.0, 2.0, 0xFFFF_FFFF));
    submit(&mut c, &b);
    let buf = c.read_pixels();
    assert_eq!(px(&buf, 8, 1, 1), [255, 255, 255, 255], "2×2 的色块应放大成 4×4");
    assert_eq!(px(&buf, 8, 3, 3), [255, 255, 255, 255], "放大后的右下角");
    assert_eq!(px(&buf, 8, 4, 4), [0, 0, 0, 255], "取景框之外不画");

    // 同一场景、相机平移到右下 1/4（4,4,8,8）⇒ 色块移到屏幕左上。
    let mut b2 = FrameBuilder::new(8, 8);
    b2.background(BG);
    b2.camera(4.0, 4.0, 8.0, 8.0);
    b2.rect(RectInst::solid(4.0, 4.0, 2.0, 2.0, 0xFFFF_FFFF));
    submit(&mut c, &b2);
    let buf = c.read_pixels();
    assert_eq!(px(&buf, 8, 0, 0), [255, 255, 255, 255], "平移后色块贴左上");
    assert_eq!(px(&buf, 8, 3, 3), [255, 255, 255, 255]);
    assert_eq!(px(&buf, 8, 4, 4), [0, 0, 0, 255]);
}

#[test]
fn default_camera_matches_full_canvas() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.rect(RectInst::solid(0.0, 0.0, 8.0, 8.0, 0xFF3C_3C3C));
    submit(&mut c, &b);
    // 缺省 cam = (0,0,w,h) 时，整屏一个纯色 = 与「按视口尺寸归一」逐像素等价。
    for (x, y) in [(0, 0), (7, 0), (0, 7), (7, 7), (4, 4)] {
        assert_eq!(px(&c.read_pixels(), 8, x, y), [0x3C, 0x3C, 0x3C, 255], "({x},{y})");
    }
}

#[test]
fn fit_rect_handles_common_screens() {
    // CAP-41：连续缩放（不再向下取整）——1080p 表面里的 1280×720 画布按 1.5× 铺满。
    assert_eq!(fit_rect((1280, 720), (1920, 1080)), [0.0, 0.0, 1920.0, 1080.0]);
    // 1440p：2× 同样铺满。
    assert_eq!(fit_rect((1280, 720), (2560, 1440)), [0.0, 0.0, 2560.0, 1440.0]);
    // 非整数 1.4× / 0.73×：长边贴满、不取整留黑边，短边居中。
    let [x, y, w, h] = fit_rect((1000, 500), (1400, 700));
    assert_eq!((x, y, w, h), (0.0, 0.0, 1400.0, 700.0));
    let [x, y, w, h] = fit_rect((1000, 1000), (730, 1000));
    assert!((w - 730.0).abs() < 0.01 && (h - 730.0).abs() < 0.01, "0.73× 铺满短边 {w}x{h}");
    assert!((x - 0.0).abs() < 0.01 && (y - 135.0).abs() < 0.51, "居中 {x},{y}");
    // 4:3 表面里的 4:3 画布按 1.25× 连续放大并居中（高度 750，上下各留 125）。
    assert_eq!(fit_rect((800, 600), (1000, 1000)), [0.0, 125.0, 1000.0, 750.0]);
    // 缩小：铺满较窄的一边。
    assert_eq!(fit_rect((1920, 1080), (1280, 720)), [0.0, 0.0, 1280.0, 720.0]);
    // 折叠屏展开（1080×2400）：宽边定标，上下黑边。
    let [x, y, w, h] = fit_rect((1280, 720), (1080, 2400));
    assert_eq!((x, w), (0.0, 1080.0));
    assert!((h - 607.5).abs() < 0.01, "高度按比例 {h}");
    assert!((y - 896.0).abs() < 0.51, "上下居中 {y}");
    // 退化输入不出 0 尺寸矩形（wgpu 会拒绝 0 宽视口）。
    let [_, _, w, h] = fit_rect((0, 0), (0, 0));
    assert!(w >= 1.0 && h >= 1.0);
}
