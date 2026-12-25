//! CAP-70M 颜色矩阵离屏渲染验收：矩阵在 shader 实例路径上真正作用于纹理像素。
//!
//! 用 headless wgpu 回读 RGBA 断言：R↔B 通道互换、alpha 行乘 0.5、偏移列加色；
//! 无可用 adapter 的机器直接跳过（CI 无 GPU 时不许假红）。矩阵元素口径与 Kotlin
//! `cbgSkiaMatrix` 对齐：第 5 列偏移已是 ×255 刻度，shader 内再 /255 归一。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{quad_flags, Frame, FrameBuilder, QuadInst};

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

fn close(a: [u8; 4], b: [u8; 4], tol: i32) -> bool {
    a.iter()
        .zip(b.iter())
        .all(|(x, y)| (*x as i32 - *y as i32).abs() <= tol)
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
        clip: frame_ir::Clip::NONE,
    }
}

/// 2×2 四色图：`(0,0)` 红、`(1,0)` 绿、`(0,1)` 蓝、`(1,1)` 白。
const TEXELS: [u8; 16] = [
    255, 0, 0, 255, // 红
    0, 255, 0, 255, // 绿
    0, 0, 255, 255, // 蓝
    255, 255, 255, 255, // 白
];

/// R↔B 互换（行优先 4×5，偏移列 0）。
fn swap_red_blue() -> [f32; 20] {
    let mut m = [0f32; 20];
    m[0] = 0.0;
    m[1] = 0.0;
    m[2] = 1.0; // R 行 = B
    m[6] = 1.0; // G 行 = G
    m[10] = 1.0; // B 行 = R
    m[18] = 1.0; // A 行 = A
    m
}

/// 直通 RGB，alpha 行乘 0.5。
fn alpha_half() -> [f32; 20] {
    let mut m = [0f32; 20];
    m[0] = 1.0;
    m[6] = 1.0;
    m[12] = 1.0;
    m[18] = 0.5;
    m
}

/// 直通 RGB，R 偏移列加 0.5（×255 刻度 = 127.5）。
fn add_red_offset() -> [f32; 20] {
    let mut m = [0f32; 20];
    m[0] = 1.0;
    m[6] = 1.0;
    m[12] = 1.0;
    m[18] = 1.0;
    m[4] = 127.5;
    m
}

#[test]
fn swap_red_blue_quad_reorders_channels() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.upload_persistent_rgba8(7, 2, 2, &TEXELS);
    let idx = b.add_color_matrix(&swap_red_blue()).expect("matrix 入表");
    b.quad_matrix(quad(7, 1.0, 1.0, 2.0, 2.0, 0), idx);
    let stats = Frame::decode(&b.encode())
        .map(|f| c.submit_and_wait(&f))
        .expect("decode");
    assert_eq!(stats.image_misses, 0);

    let buf = c.read_pixels();
    // 红 texel (1,1) ⇒ 互换后变蓝；绿 texel (2,1) 保持绿。
    assert!(
        close(px(&buf, 8, 1, 1), [0, 0, 255, 255], 1),
        "红经 R↔B 互换应变蓝，实际 {:?}",
        px(&buf, 8, 1, 1)
    );
    assert!(
        close(px(&buf, 8, 2, 1), [0, 255, 0, 255], 1),
        "绿通道直通应保持绿，实际 {:?}",
        px(&buf, 8, 2, 1)
    );
}

#[test]
fn alpha_matrix_scales_alpha_to_half() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.upload_persistent_rgba8(7, 2, 2, &TEXELS);
    let idx = b.add_color_matrix(&alpha_half()).expect("matrix 入表");
    b.quad_matrix(quad(7, 1.0, 1.0, 2.0, 2.0, 0), idx);
    let stats = Frame::decode(&b.encode())
        .map(|f| c.submit_and_wait(&f))
        .expect("decode");
    assert_eq!(stats.image_misses, 0);

    let buf = c.read_pixels();
    // 白 texel (2,2)：alpha 行乘 0.5，矩阵分支就地重预乘 ⇒ 叠在不透黑底上 RGB ≈128；
    // 目标 alpha 经与不透底混合后恒为 1.0（255），不能作为 alpha 行的观测通道。
    let px_white = px(&buf, 8, 2, 2);
    assert!(
        (px_white[0] as i32 - 128).abs() <= 2,
        "重预乘后 R 应 ≈128，实际 {:?}",
        px_white
    );
    assert!(
        (px_white[1] as i32 - 128).abs() <= 2,
        "重预乘后 G 应 ≈128，实际 {:?}",
        px_white
    );
    assert!(
        (px_white[2] as i32 - 128).abs() <= 2,
        "重预乘后 B 应 ≈128，实际 {:?}",
        px_white
    );
}

#[test]
fn offset_column_adds_color_to_channel() {
    let Some(mut c) = headless(8) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.upload_persistent_rgba8(7, 2, 2, &TEXELS);
    let idx = b.add_color_matrix(&add_red_offset()).expect("matrix 入表");
    b.quad_matrix(quad(7, 1.0, 1.0, 2.0, 2.0, 0), idx);
    let stats = Frame::decode(&b.encode())
        .map(|f| c.submit_and_wait(&f))
        .expect("decode");
    assert_eq!(stats.image_misses, 0);

    let buf = c.read_pixels();
    // 绿 texel (2,1)：R 加 0.5 ⇒ 约 128，G 直通 255，B 0。
    let px_green = px(&buf, 8, 2, 1);
    assert!(
        (px_green[0] as i32 - 128).abs() <= 2,
        "R 偏移加 0.5 后 ≈128，实际 {:?}",
        px_green
    );
    assert!(
        close(px_green, [128, 255, 0, 255], 2),
        "绿 + R 偏移应 ≈[128,255,0,255]，实际 {:?}",
        px_green
    );
}
