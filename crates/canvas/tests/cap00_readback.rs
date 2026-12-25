//! CAP-00：显式回读 presenter 源纹理（`read_presented_source_rgba`）的像素验收。
//!
//! 验证「提交一帧已知颜色/几何 FrameIR 后读回非空 RGBA，抽样像素颜色与坐标完全吻合」，
//! 且与离屏目标回读逐字节一致；生产帧 submit 不经过该接口（无额外 GPU 同步等待）。

use canvas::{Canvas, CanvasConfig};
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

#[test]
fn presented_source_readback_matches_submitted_pixels() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    // (2,2) 起 2×2 的纯白色块，周围是黑底。
    b.rect(RectInst::solid(2.0, 2.0, 2.0, 2.0, 0xFFFF_FFFF));
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f);

    assert_eq!(c.presented_source_size(), Some((8, 8)), "源纹理尺寸 = 画布尺寸");
    let presented = c.read_presented_source_rgba();
    assert_eq!(presented.len(), 8 * 8 * 4, "回读必须是非空紧凑 RGBA8");
    // 抽样：色块内全白，色块外全黑。
    assert_eq!(px(&presented, 8, 2, 2), [255, 255, 255, 255], "色块左上");
    assert_eq!(px(&presented, 8, 3, 3), [255, 255, 255, 255], "色块右下");
    assert_eq!(px(&presented, 8, 1, 1), [0, 0, 0, 255], "色块左上外");
    assert_eq!(px(&presented, 8, 4, 4), [0, 0, 0, 255], "色块右下外");
    // 与离屏回读同一份像素（离屏档 presenter 源就是离屏目标）。
    assert_eq!(presented, c.read_pixels(), "presented 回读与离屏回读逐字节一致");
}