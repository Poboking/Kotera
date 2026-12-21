//! `QuadInst.blend` 字节的契约口径：它只对渐变有定义（终点 alpha，锚 Kotlin
//! `FrameIr.kt:692`）；其余模式带非零值属于未定义态，canvas 记账而不是静默丢弃。
//!
//! 本文件钉住：非渐变 quad 非零 blend 进 `stats.blend_ignored`；渐变 quad 的 blend
//! 被当作终点 alpha 消费、不计入 ignored。

use canvas::{Canvas, CanvasConfig, FrameStats};
use frame_ir::{quad_flags, Clip, Frame, FrameBuilder, QuadInst};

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

fn submit(c: &mut Canvas, bytes: &[u8]) -> FrameStats {
    let f = Frame::decode(bytes).expect("decode");
    c.submit_and_wait(&f)
}

fn rounded(blend: u8) -> QuadInst {
    QuadInst {
        id: 0,
        dx: 0.0,
        dy: 0.0,
        dw: 8.0,
        dh: 8.0,
        u0: 0.0,
        v0: 0.0,
        u1: 0.0,
        v1: 0.0,
        color: 0xFF40_4040,
        z: 0,
        flags: quad_flags::ROUNDED,
        blend,
        clip: Clip::NONE,
    }
}

#[test]
fn non_zero_blend_on_non_gradient_quad_is_recorded_not_silently_dropped() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(0xFF00_0000);
    b.quad(rounded(5));
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.blend_ignored, 1, "非渐变 quad 非零 blend 必须记账");
}

#[test]
fn non_zero_blend_on_gradient_quad_is_consumed_as_endpoint_alpha() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(0xFF00_0000);
    // 渐变：blend = 终点 alpha（128），被着色器消费，不算 ignored。
    let mut g = rounded(128);
    g.flags = quad_flags::GRADIENT;
    g.u0 = 0.0;
    g.v0 = 0.0;
    g.u1 = 0.0;
    g.v1 = 0.0;
    b.quad(g);
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.blend_ignored, 0, "渐变的 blend 是终点 alpha，已被消费");
}

#[test]
fn zero_blend_is_neutral_on_non_gradient_quad() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(0xFF00_0000);
    b.quad(rounded(0));
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.blend_ignored, 0);
}
