//! 独立纹理通道（M3）的像素级验收：**同一帧里既有图集内容又有独立纹理**。
//!
//! 这些用例跑在 headless wgpu 上（离屏 Rgba8Unorm），断言的是**读回的像素**，
//! 不看「有没有调用」—— 采样器、UV 方向、预乘混合、bind group 换绑任何一处错都会红。
//! 没有可用 adapter 的机器直接跳过（CI 无 GPU 时不许假红）。

use canvas::{Canvas, CanvasConfig};
use frame_ir::{quad_flags, Frame, FrameBuilder, QuadInst, RectInst};

const BG: u32 = 0xFF00_0000;

fn headless(size: u32, image_budget: u64) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(size, size);
    cfg.atlas_size = 256;
    cfg.image_budget_bytes = image_budget;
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

fn submit(c: &mut Canvas, bytes: &[u8]) -> canvas::FrameStats {
    let f = Frame::decode(bytes).expect("decode");
    c.submit_and_wait(&f)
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

#[test]
fn image_quad_is_pixel_exact_at_1to1() {
    let Some(mut c) = headless(8, 1 << 20) else { return };
    let mut b = FrameBuilder::new(8, 8);
    b.background(BG);
    b.upload_persistent_rgba8(7, 2, 2, &TEXELS);
    b.quad(quad(7, 1.0, 1.0, 2.0, 2.0, 0));
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.draw_calls, 1, "单张独立纹理 = 1 次 draw");
    assert_eq!(stats.image_uploads, 1);
    assert_eq!(stats.image_misses, 0);

    let buf = c.read_pixels();
    // 方向：v=0 是纹理第一行（顶）⇒ 屏上 (1,1) 是红，(1,2) 是蓝。
    assert_eq!(px(&buf, 8, 1, 1), [255, 0, 0, 255], "左上 texel");
    assert_eq!(px(&buf, 8, 2, 1), [0, 255, 0, 255], "右上 texel");
    assert_eq!(px(&buf, 8, 1, 2), [0, 0, 255, 255], "左下 texel");
    assert_eq!(px(&buf, 8, 2, 2), [255, 255, 255, 255], "右下 texel");
    // 四边不外溢
    assert_eq!(px(&buf, 8, 0, 1), [0, 0, 0, 255], "左邻");
    assert_eq!(px(&buf, 8, 3, 1), [0, 0, 0, 255], "右邻");
    assert_eq!(px(&buf, 8, 1, 0), [0, 0, 0, 255], "上邻");
    assert_eq!(px(&buf, 8, 1, 3), [0, 0, 0, 255], "下邻");
}

#[test]
fn image_alpha_blends_over_solid_rect() {
    let Some(mut c) = headless(4, 1 << 20) else { return };
    let mut b = FrameBuilder::new(4, 4);
    b.background(BG);
    // 底：全屏白（z=0）
    b.rect(RectInst::solid(0.0, 0.0, 4.0, 4.0, 0xFFFF_FFFF));
    // 面：2×2 半透明黑（z=1）⇒ 预乘混合后应为 ~127
    b.upload_persistent_rgba8(9, 2, 2, &[0, 0, 0, 128, 0, 0, 0, 128, 0, 0, 0, 128, 0, 0, 0, 128]);
    b.quad(quad(9, 0.0, 0.0, 2.0, 2.0, 1));
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.draw_calls, 2, "图集(纯色) run + 独立纹理 run");

    let buf = c.read_pixels();
    let blended = px(&buf, 4, 0, 0);
    assert!(
        (blended[0] as i32 - 127).abs() <= 2,
        "半透明黑压白应 ≈127，实际 {blended:?}"
    );
    // z 序：2×2 之外的仍是白
    assert_eq!(px(&buf, 4, 3, 3), [255, 255, 255, 255]);
}

#[test]
fn missing_texture_skips_quad_and_counts_it() {
    let Some(mut c) = headless(4, 1 << 20) else { return };
    let mut b = FrameBuilder::new(4, 4);
    b.background(BG);
    b.quad(quad(0xDEAD_BEEF, 0.0, 0.0, 4.0, 4.0, 0));
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.image_misses, 1, "缺纹理要计数，不许静默正常");
    assert_eq!(stats.draw_calls, 0);
    assert_eq!(px(&c.read_pixels(), 4, 0, 0), [0, 0, 0, 255]);
}

#[test]
fn second_frame_touches_instead_of_reuploading() {
    let Some(mut c) = headless(8, 1 << 20) else { return };

    let mut b1 = FrameBuilder::new(8, 8);
    b1.background(BG);
    b1.upload_persistent_rgba8(7, 2, 2, &TEXELS);
    b1.quad(quad(7, 0.0, 0.0, 2.0, 2.0, 0));
    let s1 = submit(&mut c, &b1.encode());
    assert_eq!(s1.image_uploads, 1);
    let once = c.read_pixels();

    let mut b2 = FrameBuilder::new(8, 8);
    b2.background(BG);
    b2.touch_texture(7);
    b2.quad(quad(7, 0.0, 0.0, 2.0, 2.0, 0));
    let s2 = submit(&mut c, &b2.encode());
    assert_eq!(s2.image_uploads, 0, "第二帧不许重传");
    assert_eq!(s2.image_touched, 1);
    assert_eq!(s2.image_misses, 0);
    assert_eq!(c.read_pixels(), once, "零字节触摸后像素必须逐字节相同");
}

/// WGPU-VERIFY-02：显存预算内的纹理不会因「下一帧没用它」被立刻淘汰——设置页往返后
/// `imageBytes` 保留的是 LRU 缓存（一张 1200×1200 RGBA8 含 mip 链恰 7,679,680 B），不是泄漏。
#[test]
fn unused_texture_stays_resident_within_budget_and_is_reused() {
    let Some(mut c) = headless(8, 1 << 20) else { return };

    let mut b1 = FrameBuilder::new(8, 8);
    b1.background(BG);
    b1.upload_persistent_rgba8(7, 2, 2, &TEXELS);
    b1.quad(quad(7, 0.0, 0.0, 2.0, 2.0, 0));
    let s1 = submit(&mut c, &b1.encode());
    assert_eq!(s1.image_uploads, 1);
    assert_eq!(s1.image_bytes, 20);

    // 第二帧完全不提这张图：预算内保留（不淘汰、不改字节账）。
    let mut b2 = FrameBuilder::new(8, 8);
    b2.background(BG);
    let s2 = submit(&mut c, &b2.encode());
    assert_eq!(s2.image_uploads, 0);
    assert_eq!(s2.image_evicted, 0, "预算内不做无谓淘汰");
    assert_eq!(s2.image_bytes, 20, "离开画面但仍在缓存，字节账保留");

    // 第三帧回来：只 touch，不重传，像素仍正确。
    let mut b3 = FrameBuilder::new(8, 8);
    b3.background(BG);
    b3.touch_texture(7);
    b3.quad(quad(7, 0.0, 0.0, 2.0, 2.0, 0));
    let s3 = submit(&mut c, &b3.encode());
    assert_eq!(s3.image_uploads, 0, "缓存命中不重传");
    assert_eq!(s3.image_touched, 1);
    assert_eq!(s3.image_misses, 0);
    assert_eq!(px(&c.read_pixels(), 8, 0, 0), [255, 0, 0, 255]);
}

#[test]
fn oversize_texture_is_rejected_not_thrashed() {
    let Some(mut c) = headless(4, 12) else { return };
    let mut b = FrameBuilder::new(4, 4);
    b.background(BG);
    // 2×2 含 mip 链 = 16 + 4 = 20 B > 预算 12 B ⇒ 拒收，不传
    b.upload_persistent_rgba8(7, 2, 2, &TEXELS);
    b.quad(quad(7, 0.0, 0.0, 2.0, 2.0, 0));
    let stats = submit(&mut c, &b.encode());
    assert_eq!(stats.image_uploads, 0);
    assert_eq!(stats.image_bytes, 0);
    assert_eq!(stats.image_misses, 1);
}

#[test]
fn lru_evicts_previous_frame_texture() {
    // 预算恰好一张 2×2 的链（16 + 4 = 20 B）：第二帧传新图 ⇒ 上一帧那张被淘汰。
    let Some(mut c) = headless(8, 20) else { return };

    let mut b1 = FrameBuilder::new(8, 8);
    b1.background(BG);
    b1.upload_persistent_rgba8(1, 2, 2, &TEXELS);
    b1.quad(quad(1, 0.0, 0.0, 2.0, 2.0, 0));
    let s1 = submit(&mut c, &b1.encode());
    assert_eq!(s1.image_bytes, 20, "2×2 base 16 B + 链上一级 1×1 4 B");

    let white = [255u8; 16];
    let mut b2 = FrameBuilder::new(8, 8);
    b2.background(BG);
    b2.upload_persistent_rgba8(2, 2, 2, &white);
    b2.quad(quad(2, 4.0, 4.0, 2.0, 2.0, 0));
    let s2 = submit(&mut c, &b2.encode());
    assert_eq!(s2.image_evicted, 1, "上一帧的图应被 LRU 淘汰");
    assert_eq!(s2.image_bytes, 20);
    assert_eq!(s2.image_misses, 0);
    let buf = c.read_pixels();
    assert_eq!(px(&buf, 8, 4, 4), [255, 255, 255, 255]);
    assert_eq!(px(&buf, 8, 0, 0), [0, 0, 0, 255], "被淘汰的图不再出现在画面上");
}

/// 淘汰 →（编码侧仍只发 touch）→ 回执 → 编码侧重传 → 像素恢复 的完整闭环。
#[test]
fn eviction_receipt_drives_reupload_and_restores_pixels() {
    // 预算恰好一张 2×2 的链（20 B）。
    let Some(mut c) = headless(8, 20) else { return };
    let white = [255u8; 16];

    // 帧 1：传纹理 1（作为「背景」），建立驻留。
    let mut b1 = FrameBuilder::new(8, 8);
    b1.background(BG);
    b1.upload_persistent_rgba8(1, 2, 2, &TEXELS);
    b1.quad(quad(1, 0.0, 0.0, 2.0, 2.0, 0));
    let s1 = submit(&mut c, &b1.encode());
    assert_eq!(s1.image_uploads, 1);
    assert!(s1.missing_texture_ids.is_empty());

    // 帧 2：传纹理 2 挤出纹理 1。编码侧此刻还不知道 1 被淘汰。
    let mut b2 = FrameBuilder::new(8, 8);
    b2.background(BG);
    b2.upload_persistent_rgba8(2, 2, 2, &white);
    b2.quad(quad(2, 4.0, 4.0, 2.0, 2.0, 0));
    let s2 = submit(&mut c, &b2.encode());
    assert_eq!(s2.image_evicted, 1, "纹理 1 应被 LRU 淘汰");
    assert!(s2.missing_texture_ids.is_empty(), "淘汰本身不是缺图");

    // 帧 3：模拟编码侧旧行为——只对纹理 1 发零字节 touch（sent 里仍记着 1）。
    let mut b3 = FrameBuilder::new(8, 8);
    b3.background(BG);
    b3.touch_texture(1);
    b3.quad(quad(1, 0.0, 0.0, 2.0, 2.0, 0));
    let s3 = submit(&mut c, &b3.encode());
    assert_eq!(s3.image_misses, 1, "淘汰后该帧缺图一次");
    assert_eq!(
        s3.missing_texture_ids,
        vec![1u64],
        "触摸失败必须回执缺纹理 id（上传与绘制两处去重）"
    );
    assert!(!s3.missing_texture_ids_truncated);

    // 编码侧读到回执：清 sent/gidSent 后下一帧整幅重传纹理 1。
    let mut b4 = FrameBuilder::new(8, 8);
    b4.background(BG);
    b4.upload_persistent_rgba8(1, 2, 2, &TEXELS);
    b4.quad(quad(1, 0.0, 0.0, 2.0, 2.0, 0));
    let s4 = submit(&mut c, &b4.encode());
    assert_eq!(s4.image_uploads, 1, "回执后必须带字节重传");
    assert_eq!(s4.image_misses, 0);
    assert!(s4.missing_texture_ids.is_empty(), "重传成功帧不再有回执");
    let buf = c.read_pixels();
    assert_eq!(px(&buf, 8, 0, 0), [255, 0, 0, 255], "左上 texel 恢复");
    assert_eq!(px(&buf, 8, 1, 0), [0, 255, 0, 255], "右上 texel 恢复");
    assert_eq!(px(&buf, 8, 0, 1), [0, 0, 255, 255], "左下 texel 恢复");
    assert_eq!(px(&buf, 8, 1, 1), [255, 255, 255, 255], "右下 texel 恢复");
}

/// 同帧多次 touch 失败同一 id 只记一次；超过 32 条置截断位且不越界。
#[test]
fn missing_texture_receipt_is_deduped_and_truncated() {
    let Some(mut c) = headless(4, 1 << 20) else { return };

    // 同一 id 发三次零字节 touch：只记一次。
    let mut b = FrameBuilder::new(4, 4);
    b.background(BG);
    b.touch_texture(0xDEAD_BEEF);
    b.touch_texture(0xDEAD_BEEF);
    b.touch_texture(0xDEAD_BEEF);
    let s = submit(&mut c, &b.encode());
    assert_eq!(s.missing_texture_ids, vec![0xDEAD_BEEF]);
    assert!(!s.missing_texture_ids_truncated);

    // 33 个不同缺失 id：前 32 个按序入表，第 33 个只置截断位。
    let mut b2 = FrameBuilder::new(4, 4);
    b2.background(BG);
    for id in 100..133u64 {
        b2.touch_texture(id);
    }
    let s2 = submit(&mut c, &b2.encode());
    assert_eq!(s2.missing_texture_ids.len(), canvas::MISSING_TEXTURE_IDS_CAP);
    assert_eq!(s2.missing_texture_ids[0], 100);
    assert_eq!(*s2.missing_texture_ids.last().unwrap(), 131);
    assert!(s2.missing_texture_ids_truncated);
}

/// CAP-42：独立纹理采样档位分离 —— 缺省（双线性 + 三线性 mip）放大 2× 时相邻 texel 混合，
/// `quad_flags::NEAREST` 时同一像素严格取最近 texel（像素风 / 1:1 贴图不糊边）。
#[test]
fn nearest_flag_switches_standalone_texture_to_point_sampling() {
    let Some(mut c) = headless(8, 1 << 20) else { return };

    let mut linear_frame = FrameBuilder::new(8, 8);
    linear_frame.background(BG);
    linear_frame.upload_persistent_rgba8(7, 2, 2, &TEXELS);
    // 2×2 → 4×4 放大：像素 (1,1) 中心落在 2×2 图片的四 texel 交汇处，线性采样必混色。
    linear_frame.quad(quad(7, 0.0, 0.0, 4.0, 4.0, 0));
    submit(&mut c, &linear_frame.encode());
    let linear_px = px(&c.read_pixels(), 8, 1, 1);
    assert_ne!(
        linear_px,
        [255, 0, 0, 255],
        "线性档下 (1,1) 应混入邻 texel，不是纯红"
    );

    let mut point_frame = FrameBuilder::new(8, 8);
    point_frame.background(BG);
    point_frame.touch_texture(7);
    let mut q = quad(7, 0.0, 0.0, 4.0, 4.0, 0);
    q.flags |= quad_flags::NEAREST;
    point_frame.quad(q);
    let stats = submit(&mut c, &point_frame.encode());
    assert_eq!(stats.image_misses, 0);
    let point_px = px(&c.read_pixels(), 8, 1, 1);
    assert_eq!(
        point_px, [255, 0, 0, 255],
        "NEAREST 档下 (1,1) 必须严格取左上红色 texel"
    );
}
