//! 图集多页（R8）：页内装箱 → 溢出进第二页 → 冷页整页重置 → 全热才拒收。
//!
//! 断言的是**读回的像素**与计数：页号错、第二页 bind group 没接、冷页重置没清 UV
//! 登记，任何一种都会让这里的红。无 adapter 的机器跳过（CI 无 GPU 不许假红）。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{Frame, FrameBuilder, QuadInst};

const BG: u32 = 0xFF00_0000;
/// 64² 页按 8×8 装箱：每行 8 格、每列 8 层 = **每页 64 格**。
const PER_PAGE: u32 = 64;

fn headless() -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(64, 64);
    cfg.atlas_size = 64;
    cfg.atlas_pages = 2;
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

/// 图集槽位四边形：uv 置零 = 「按图集登记矩形取 UV」（生产编码器的同一口径）。
fn atlas_quad(id: u64, dx: f32, dy: f32, dw: f32, dh: f32) -> QuadInst {
    QuadInst {
        id,
        dx,
        dy,
        dw,
        dh,
        u0: 0.0,
        v0: 0.0,
        u1: 0.0,
        v1: 0.0,
        color: 0xFFFF_FFFF,
        z: 0,
        flags: 0,
        blend: 0,
        clip: frame_ir::Clip::NONE,
    }
}

fn uploads(b: &mut FrameBuilder, base: u64, count: u32, value: u8) {
    let block = [value; 64];
    for i in 0..count {
        b.upload_r8(base + u64::from(i), 8, 8, &block);
    }
}

fn submit(c: &mut Canvas, b: &FrameBuilder) -> canvas::FrameStats {
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f)
}

#[test]
fn overflow_lands_on_second_page_and_both_draw() {
    let Some(mut c) = headless() else { return };
    let mut b = FrameBuilder::new(64, 64);
    b.background(BG);
    uploads(&mut b, 1, PER_PAGE, 255); // 页 0 全满（白）
    uploads(&mut b, 1000, 36, 128); // 溢出 → 页 1（半亮）
    b.quad(atlas_quad(1, 0.0, 0.0, 8.0, 8.0));
    b.quad(atlas_quad(1000, 8.0, 0.0, 8.0, 8.0));
    let s = submit(&mut c, &b);
    assert_eq!(s.atlas_rejected, 0, "两页容量内不许拒收");
    assert_eq!(s.draw_calls, 2, "跨页 = 两次换 bind group 的 draw");

    let buf = c.read_pixels();
    let a = px(&buf, 64, 3, 3);
    let bpx = px(&buf, 64, 11, 3);
    assert_eq!(a[0], 255, "页 0 的格：{a:?}");
    assert_eq!(bpx[0], 128, "页 1 的格（第二页 bind group 必须生效）：{bpx:?}");
}

#[test]
fn cold_page_is_recycled_next_frame() {
    let Some(mut c) = headless() else { return };
    let mut b1 = FrameBuilder::new(64, 64);
    b1.background(BG);
    uploads(&mut b1, 1, PER_PAGE, 255);
    uploads(&mut b1, 1000, PER_PAGE, 128); // 两页都填满，下一帧才有整页可回收
    let s1 = submit(&mut c, &b1);
    assert_eq!(s1.atlas_rejected, 0);

    // 第二帧：全新 100 个字形 ⇒ 两页都「本帧未用」⇒ 整页重置回收，不许拒收。
    let mut b2 = FrameBuilder::new(64, 64);
    b2.background(BG);
    uploads(&mut b2, 5000, 100, 200);
    b2.quad(atlas_quad(5000, 0.0, 0.0, 8.0, 8.0));
    b2.quad(atlas_quad(5099, 8.0, 0.0, 8.0, 8.0));
    let s2 = submit(&mut c, &b2);
    assert_eq!(s2.atlas_rejected, 0, "冷页回收后 100 格必须全收");
    assert_eq!(s2.draw_calls, 2);

    let buf = c.read_pixels();
    assert_eq!(px(&buf, 64, 3, 3)[0], 200, "回收页里的新字形");
    assert_eq!(px(&buf, 64, 11, 3)[0], 200, "跨页后的新字形");
}

#[test]
fn fully_hot_overflow_is_counted_not_panicked() {
    let Some(mut c) = headless() else { return };
    let mut b = FrameBuilder::new(64, 64);
    b.background(BG);
    // 一帧 200 格 > 两页 128 格容量，且没有一页「本帧未用」⇒ 余下必须计入拒收。
    uploads(&mut b, 1, 200, 255);
    let s = submit(&mut c, &b);
    assert_eq!(s.atlas_rejected, 200 - PER_PAGE * 2, "热页不许被牺牲");
    assert_eq!(s.glyph_uploads, PER_PAGE * 2);
}

#[test]
fn single_page_config_keeps_old_behaviour() {
    let mut cfg = CanvasConfig::new(8, 8);
    cfg.atlas_size = 64;
    cfg.atlas_pages = 1;
    let Ok(mut one) = Canvas::headless(cfg) else {
        return;
    };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    uploads(&mut b, 1, PER_PAGE + 1, 255);
    let s = submit(&mut one, &b);
    assert_eq!(s.atlas_rejected, 1, "单页满 = 拒收，行为与旧版一致");
}
