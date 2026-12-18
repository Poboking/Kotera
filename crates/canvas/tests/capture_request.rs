//! 截图抓取必须由显式请求驱动，且请求只对紧接着的一次 submit 生效。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{Frame, FrameBuilder};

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

#[test]
fn submit_does_not_capture_until_requested_and_request_is_one_shot() {
    let Some(mut c) = headless(16) else { return };
    let mut b = FrameBuilder::new(16, 16);
    b.background(0xFF11_2233);
    let bytes = b.encode();
    let frame = Frame::decode(&bytes).expect("decode");

    c.submit(&frame);
    assert!(c.take_capture().is_none(), "默认 submit 不许抓帧/回读");

    c.request_capture();
    c.submit(&frame);
    let cap = c.take_capture().expect("显式请求后应抓到一帧");
    assert_eq!((cap.width, cap.height), (16, 16));
    assert!(!cap.from_surface, "离屏宿主抓的是离屏目标");
    assert_eq!(cap.rgba.len(), 16 * 16 * 4);
    assert_eq!(&cap.rgba[..4], &[0x11, 0x22, 0x33, 0xFF]);
    assert!(c.take_capture().is_none(), "take_capture 取走清空");

    c.submit(&frame);
    assert!(
        c.take_capture().is_none(),
        "capture 请求只对下一次 submit 生效"
    );
}
