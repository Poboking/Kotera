//! FrameIR v2 的「树」语义：每实例圆角裁剪、组不透明度、加色组、命令序 vs z 序。
//!
//! 断言的是**读回的像素** —— 槽位写错、裁剪场符号写反、组不透明度漏乘、加色写了 dst alpha，
//! 任何一种都会在这里红。边界情形（空盒、无组）另由 `v1` 直通用例钉住不回归。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{group_flags, Clip, Frame, FrameBuilder, RectInst};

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

fn run(c: &mut Canvas, b: &FrameBuilder) -> Vec<u8> {
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f);
    c.read_pixels()
}

/// 整屏白块 + 每实例 clip，背景全黑不透明。
fn clipped(clip: Clip) -> Vec<u8> {
    let Some(mut c) = headless(64) else { return Vec::new() };
    let mut b = FrameBuilder::new(64, 64);
    b.background(0xFF00_0000);
    b.rect(RectInst::solid(0.0, 0.0, 64.0, 64.0, 0xFFFF_FFFF).clipped(clip));
    run(&mut c, &b)
}

#[test]
fn clip_box_cuts_outside_the_box() {
    let buf = clipped(Clip::rect(16.0, 16.0, 48.0, 48.0));
    if buf.is_empty() {
        return;
    }
    assert_eq!(px(&buf, 64, 32, 32), [255, 255, 255, 255], "盒内必须实心");
    assert_eq!(px(&buf, 64, 8, 32), [0, 0, 0, 255], "盒外左侧必须露出背景");
    assert_eq!(px(&buf, 64, 32, 56), [0, 0, 0, 255], "盒外下方必须露出背景");
    assert_eq!(px(&buf, 64, 16, 16), [255, 255, 255, 255], "盒角（半径 0）应实心");
}

#[test]
fn clip_radius_eats_corners_only() {
    let buf = clipped(Clip::new(16.0, 16.0, 48.0, 48.0, 16.0));
    if buf.is_empty() {
        return;
    }
    assert_eq!(px(&buf, 64, 17, 17)[0], 0, "圆角外的角点必须透明");
    assert_eq!(px(&buf, 64, 47, 17)[0], 0, "右上角同样被裁");
    assert_eq!(px(&buf, 64, 32, 17), [255, 255, 255, 255], "上边中点必须实心");
    assert_eq!(px(&buf, 64, 17, 32), [255, 255, 255, 255], "左边中点必须实心");
    assert_eq!(px(&buf, 64, 32, 32), [255, 255, 255, 255], "中心必须实心");
}

#[test]
fn group_opacity_multiplies_and_nests() {
    let Some(mut c) = headless(32) else { return };
    let mut b = FrameBuilder::new(32, 32);
    b.background(0xFF00_0000);
    b.begin_layer(128, 0);
    b.rect(RectInst::solid(0.0, 0.0, 32.0, 32.0, 0xFFFF_FFFF));
    b.end_layer();
    let buf = run(&mut c, &b);
    let one = px(&buf, 32, 16, 16)[0] as i32;
    assert!((one - 128).abs() <= 2, "单层 50% 组应 ≈128，实际 {one}");

    // 双层各 50% ⇒ 0.25 ⇒ ≈64（连乘，不是取最内层）。
    let mut b = FrameBuilder::new(32, 32);
    b.background(0xFF00_0000);
    b.begin_layer(128, 0);
    b.begin_layer(128, 0);
    b.rect(RectInst::solid(0.0, 0.0, 32.0, 32.0, 0xFFFF_FFFF));
    b.end_layer();
    b.end_layer();
    let buf = run(&mut c, &b);
    let two = px(&buf, 32, 16, 16)[0] as i32;
    assert!((two - 64).abs() <= 2, "嵌套组应连乘到 ≈64，实际 {two}");
}

#[test]
fn additive_group_adds_light_without_writing_alpha() {
    let Some(mut c) = headless(32) else { return };
    // 全透明底：加色后颜色 = 源色、alpha 仍是 0（证明没写 dst alpha）。
    let mut b = FrameBuilder::new(32, 32);
    b.background(0x0000_0000);
    b.begin_layer(255, group_flags::ADDITIVE);
    b.rect(RectInst::solid(0.0, 0.0, 32.0, 32.0, 0xFF40_4040));
    b.end_layer();
    let buf = run(&mut c, &b);
    let add = px(&buf, 32, 16, 16);
    assert!(add[0] >= 62 && add[0] <= 66, "加色后颜色应 ≈0x40，实际 {add:?}");
    assert_eq!(add[3], 0, "加色组不许写 dst alpha");

    // 同一块不开加色：颜色相同但 alpha 被写满 —— 对照组，证明差异来自组标志。
    let mut b = FrameBuilder::new(32, 32);
    b.background(0x0000_0000);
    b.rect(RectInst::solid(0.0, 0.0, 32.0, 32.0, 0xFF40_4040));
    let buf = run(&mut c, &b);
    let plain = px(&buf, 32, 16, 16);
    assert_eq!(plain[3], 255, "普通组应写 alpha");
    assert!(plain[0] >= 62 && plain[0] <= 66, "无底叠加仍是 0x40，实际 {plain:?}");
}

/// 预乘组：帧里 rgb 已乘过 alpha ⇒ 着色器只透传；直通档则再乘一次。同一份实例，
/// 只差组标志位，像素必须差出来 —— 这条是「混合模式不是死字段」的唯一证据。
#[test]
fn premultiplied_group_skips_the_second_multiply() {
    let Some(mut c) = headless(32) else { return };
    // a = 0x40、rgb = 0xFF0000：直通档上屏 ≈0x40，预乘档上屏 ≈0xFF。
    let paint = |c: &mut Canvas, flags: u8| {
        let mut b = FrameBuilder::new(32, 32);
        b.background(0xFF00_0000);
        b.begin_layer(255, flags);
        b.rect(RectInst::solid(0.0, 0.0, 32.0, 32.0, 0x40FF_0000));
        b.end_layer();
        run(c, &b)
    };
    let straight = px(&paint(&mut c, 0), 32, 16, 16)[0] as i32;
    assert!((straight - 64).abs() <= 2, "直通档应再乘一次 alpha ≈0x40，实际 {straight}");
    let premul = px(&paint(&mut c, group_flags::SRC_PREMULTIPLIED), 32, 16, 16)[0] as i32;
    assert!(premul >= 253, "预乘档 rgb 原样上屏 ≈0xFF，实际 {premul}");
}

/// v4：命令序即画笔序，`z` 不参与排序。
#[test]
fn v4_uses_command_order() {
    let Some(mut c) = headless(32) else { return };
    // 先发白 z=5，再发红 z=0（覆盖同一块）。
    let mut b = FrameBuilder::new(32, 32);
    b.background(0xFF00_0000);
    let mut white = RectInst::solid(0.0, 0.0, 32.0, 32.0, 0xFFFF_FFFF);
    white.z = 5;
    let mut red = RectInst::solid(0.0, 0.0, 32.0, 32.0, 0xFFFF_0000);
    red.z = 0;
    b.rect(white).rect(red);
    let buf = run(&mut c, &b);
    assert_eq!(px(&buf, 32, 16, 16), [255, 0, 0, 255], "v4 只认命令序：后发的红在上");
}
