//! WAVE-18 / lane `wgpu-v5-upload`：canvas 上传路径消费 FrameIR v5 脏矩形验收。
//!
//! 与 `v5_patch.rs` 互补，本套件专门覆盖：
//! 1. v5 DIRTY 补丁按 `DirtyRect` 的 origin/size 精确写入目标纹理（非均匀像素，能抓住
//!    row-stride / origin 写错的实现），并保持 generation / bytes / base_bytes 不变、
//!    刷新 last_used、置 mip_stale；随后非 DIRTY 整幅上传复位 mip_stale 并整图替换。
//! 2. 同帧多补丁按上传段序应用（后写覆盖先写），贴边矩形合法。
//! 3. v4 帧行为零变化：普通整幅上传、以及手工带 DIRTY 位的 v4 帧仍按整幅 PERSISTENT 处理；
//!    v5 帧里不带 DIRTY 位的 PERSISTENT 上传仍是整幅上传。
//! 4. 协议层拒绝：DIRTY 上传非 Rgba8 / 缺 PERSISTENT / 非法格式字节。
//! 5. 协议层拒绝：脏矩形 upload_index 越界、x/w 或 y/h 越出目标尺寸（贴边合法）。
//! 6. 协议层拒绝：重复 upload_index、未配对的 DIRTY 上传、目标上传不是 DIRTY、
//!    rect 非零 pad / 未定义 flags。
//! 7. 运行期 Miss：目标纹理缺失、声明全尺寸不符 —— 不改像素、不新建、不污染账目并回执；
//!    非 Rgba8 驻留存储（BC7）同样 Miss。
//!
//! 没有可用 adapter 的机器直接跳过（与 image_assets.rs / v5_patch.rs 同口径）。

use canvas::images::FormatPolicy;
use canvas::{Canvas, CanvasConfig, FrameStats};
use frame_ir::{
    AssetEntry, AtlasFormat, Clip, Frame, FrameBuilder, FrameError, QuadInst, TexFormat,
    TexSemantic, WrapMode, DIRTY_RECT_SIZE, HEADER_SIZE, HEADER_SIZE_V4, UPLOAD_META_SIZE,
};

const BG: u32 = 0xFF00_0000;
const W: u32 = 16;
const H: u32 = 16;
const RED: [u8; 4] = [255, 0, 0, 255];
const GREEN: [u8; 4] = [0, 255, 0, 255];
const BLUE: [u8; 4] = [0, 0, 255, 255];
const WHITE: [u8; 4] = [255, 255, 255, 255];

fn headless(policy: FormatPolicy) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(W, H);
    cfg.atlas_size = 256;
    cfg.image_budget_bytes = 8 << 20;
    cfg.texture_policy = policy;
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

fn solid(w: u32, h: u32, c: [u8; 4]) -> Vec<u8> {
    let mut px = Vec::with_capacity((w * h * 4) as usize);
    for _ in 0..(w * h) {
        px.extend_from_slice(&c);
    }
    px
}

/// 非均匀像素：同一行内 x 变、跨行 y 变，用来抓 row-stride / origin 写错。
fn pattern_pixel(x: u16, y: u16, seed: u8) -> [u8; 4] {
    let xb = (x as u8).wrapping_mul(17).wrapping_add(seed);
    let yb = (y as u8).wrapping_mul(29).wrapping_add(seed);
    [xb, yb, xb ^ yb, 255]
}

fn pattern_pixels(w: u16, h: u16, seed: u8) -> Vec<u8> {
    let mut px = Vec::with_capacity(w as usize * h as usize * 4);
    for y in 0..h {
        for x in 0..w {
            px.extend_from_slice(&pattern_pixel(x, y, seed));
        }
    }
    px
}

fn quad(id: u64) -> QuadInst {
    QuadInst {
        id,
        dx: 0.0,
        dy: 0.0,
        dw: W as f32,
        dh: H as f32,
        u0: 0.0,
        v0: 0.0,
        u1: 1.0,
        v1: 1.0,
        color: 0xFFFF_FFFF,
        z: 0,
        flags: frame_ir::quad_flags::TEX_STANDALONE,
        blend: 0,
        clip: Clip::NONE,
    }
}

fn render(c: &mut Canvas, bytes: &[u8]) -> FrameStats {
    let f = Frame::decode(bytes).expect("decode");
    c.submit_and_wait(&f)
}

fn px_at(buf: &[u8], x: u32, y: u32) -> [u8; 4] {
    let i = ((y * W + x) * 4) as usize;
    [buf[i], buf[i + 1], buf[i + 2], buf[i + 3]]
}

/// v5 整幅 PERSISTENT 上传 + 覆盖全屏的 quad。
fn v5_full(id: u64, pixels: &[u8]) -> Vec<u8> {
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_persistent_rgba8(id, W as u16, H as u16, pixels);
    b.quad(quad(id));
    b.encode()
}

/// 构造一帧只带一条 v5 DIRTY 补丁的字节。
#[allow(clippy::too_many_arguments)]
fn v5_dirty_frame(
    id: u64,
    tex_w: u16,
    tex_h: u16,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    pixels: &[u8],
) -> Vec<u8> {
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_dirty_rgba8(id, tex_w, tex_h, x, y, w, h, pixels);
    b.quad(quad(id));
    b.encode()
}

fn put_u16_le(bytes: &mut [u8], at: usize, v: u16) {
    bytes[at..at + 2].copy_from_slice(&v.to_le_bytes());
}

fn put_u32_le(bytes: &mut [u8], at: usize, v: u32) {
    bytes[at..at + 4].copy_from_slice(&v.to_le_bytes());
}

/// 上传元数据 `upload_index` 在编码后帧里的字节偏移（头后紧接 uploads 段）。
fn upload_meta_off(upload_index: usize) -> usize {
    HEADER_SIZE + upload_index * UPLOAD_META_SIZE
}

/// 脏矩形段起点：v5 编码把 `DirtyRect[n_dirty]` 追加在全部 v4 段之后。
fn dirty_section_start(bytes: &[u8]) -> usize {
    let n = {
        let f = Frame::decode(bytes).expect("valid v5 frame");
        assert!(f.has_dirty(), "必须是 v5 布局");
        f.dirty_rect_count()
    };
    assert!(n > 0, "测试帧必须至少有一条脏矩形");
    assert_eq!(bytes.len() % 4, 0);
    bytes.len() - n * DIRTY_RECT_SIZE
}

fn decode_err(bytes: &[u8]) -> FrameError {
    match Frame::decode(bytes) {
        Ok(_) => panic!("畸形帧不应解码成功"),
        Err(e) => e,
    }
}

// ───────────────────────── 1. 正向局部 patch ─────────────────────────

#[test]
fn dirty_patch_subregion_exact_pixels_and_accounting() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_D001u64;

    let s1 = render(&mut c, &v5_full(id, &solid(W, H, RED)));
    assert_eq!(s1.image_uploads, 1);
    assert_eq!(s1.image_patches, 0);
    assert_eq!(s1.image_patch_misses, 0);
    assert_eq!(c.images().size_of(id), Some((W, H)));
    assert_eq!(c.images().generation_of(id), Some(0));
    assert_eq!(c.images().mip_stale_of(id), Some(false));
    let last0 = c.images().last_used_of(id).expect("驻留");
    let bytes0 = s1.image_bytes;
    let base0 = s1.image_base_bytes;
    let formats0 = s1.image_formats;
    assert_eq!(px_at(&c.read_pixels(), 0, 0), RED);

    // 3×2 非均匀像素写到 (4,5)。
    let patch = pattern_pixels(3, 2, 7);
    let bytes = v5_dirty_frame(id, W as u16, H as u16, 4, 5, 3, 2, &patch);
    assert!(Frame::decode(&bytes).is_ok(), "合法 v5 脏帧必须可解码");
    let s2 = render(&mut c, &bytes);
    assert_eq!(s2.image_patches, 1, "一条 DIRTY 补丁计一次");
    assert_eq!(s2.image_patch_misses, 0);
    assert_eq!(s2.image_uploads, 0, "补丁不得走整幅上传");
    assert_eq!(s2.image_touched, 0);
    assert_eq!(s2.image_bytes, bytes0, "补丁不改显存字节账");
    assert_eq!(s2.image_base_bytes, base0, "补丁不改 base 层字节账");
    assert_eq!(s2.image_formats, formats0);
    assert_eq!(c.images().size_of(id), Some((W, H)), "目标尺寸不变");
    assert_eq!(c.images().generation_of(id), Some(0), "补丁不换代");
    assert_eq!(
        c.images().mip_stale_of(id),
        Some(false),
        "CAP-40：补丁合入后同步重建 mip 链（不再 stale）",
    );
    let last1 = c.images().last_used_of(id).expect("驻留");
    assert!(last1 > last0, "补丁必须刷新 last_used");

    let got = c.read_pixels();
    for y in 0..H {
        for x in 0..W {
            let inside = (4..7).contains(&x) && (5..7).contains(&y);
            let want = if inside {
                pattern_pixel((x - 4) as u16, (y - 5) as u16, 7)
            } else {
                RED
            };
            assert_eq!(px_at(&got, x, y), want, "像素 ({x},{y}) 应为 {want:?}");
        }
    }

    // 非 DIRTY 的整幅上传：不动补丁路径、复位 mip_stale、整图替换。
    let s3 = render(&mut c, &v5_full(id, &solid(W, H, BLUE)));
    assert_eq!(s3.image_uploads, 1);
    assert_eq!(s3.image_patches, 0);
    assert_eq!(s3.image_patch_misses, 0);
    assert_eq!(c.images().mip_stale_of(id), Some(false), "整幅上传复位 stale");
    let got = c.read_pixels();
    for y in 0..H {
        for x in 0..W {
            assert_eq!(px_at(&got, x, y), BLUE, "整幅重传后 ({x},{y}) 应全蓝");
        }
    }
}

// ───────────────────────── 2. 多补丁段序 / 贴边 ─────────────────────────

#[test]
fn dirty_patches_apply_in_upload_order_and_boundary_rect_is_legal() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_D002u64;
    render(&mut c, &v5_full(id, &solid(W, H, BLUE)));

    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    // 先绿色 (0..8,0..8)，后白色 (4..8,4..8)：重叠区后者覆盖前者。
    b.upload_dirty_rgba8(id, W as u16, H as u16, 0, 0, 8, 8, &solid(8, 8, GREEN));
    b.upload_dirty_rgba8(id, W as u16, H as u16, 4, 4, 4, 4, &solid(4, 4, WHITE));
    // 右下角贴边（x+w == W 且 y+h == H）必须合法。
    b.upload_dirty_rgba8(
        id,
        W as u16,
        H as u16,
        12,
        12,
        4,
        4,
        &pattern_pixels(4, 4, 3),
    );
    b.quad(quad(id));
    let bytes = b.encode();
    assert!(Frame::decode(&bytes).is_ok(), "贴边脏矩形必须通过校验");

    let s = render(&mut c, &bytes);
    assert_eq!(s.image_patches, 3);
    assert_eq!(s.image_patch_misses, 0);
    assert_eq!(s.image_uploads, 0);

    let got = c.read_pixels();
    for y in 0..H {
        for x in 0..W {
            let want = if (4..8).contains(&x) && (4..8).contains(&y) {
                WHITE
            } else if (12..16).contains(&x) && (12..16).contains(&y) {
                pattern_pixel((x - 12) as u16, (y - 12) as u16, 3)
            } else if x < 8 && y < 8 {
                GREEN
            } else {
                BLUE
            };
            assert_eq!(px_at(&got, x, y), want, "像素 ({x},{y})");
        }
    }
}

// ───────────────────────── 3. v4 零变化 / 非 DIRTY 整幅 ─────────────────────────

#[test]
fn v4_full_upload_and_v5_non_dirty_upload_do_not_patch() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_D003u64;

    // 3a) 普通 v4 帧：整幅上传。
    let mut b = FrameBuilder::new(W, H);
    b.background(BG);
    b.upload_persistent_rgba8(id, W as u16, H as u16, &solid(W, H, RED));
    b.quad(quad(id));
    let v4 = b.encode();
    let f = Frame::decode(&v4).expect("v4 decode");
    assert!(!f.has_dirty());
    let s = c.submit_and_wait(&f);
    assert_eq!(s.image_uploads, 1);
    assert_eq!(s.image_patches, 0);
    assert_eq!(s.image_patch_misses, 0);
    assert_eq!(c.images().mip_stale_of(id), Some(false));
    assert_eq!(px_at(&c.read_pixels(), 0, 0), RED);

    // 3b) v4 帧手工把上传 flags 加上 DIRTY 位：v4 不解释脏语义，仍按整幅 PERSISTENT 上传。
    let mut b = FrameBuilder::new(W, H);
    b.background(BG);
    b.upload_persistent_rgba8(id, W as u16, H as u16, &solid(W, H, GREEN));
    b.quad(quad(id));
    let mut v4_dirty_bit = b.encode();
    let upload_off = HEADER_SIZE_V4;
    assert_eq!(
        v4_dirty_bit[upload_off + 13] & frame_ir::upload_flags::DIRTY,
        0,
        "构造时无 DIRTY 位"
    );
    v4_dirty_bit[upload_off + 13] |= frame_ir::upload_flags::DIRTY;
    let f = Frame::decode(&v4_dirty_bit).expect("v4 帧 flags 位不透明，应可解码");
    assert!(!f.has_dirty());
    assert_eq!(
        f.upload(0).flags,
        frame_ir::upload_flags::PERSISTENT | frame_ir::upload_flags::DIRTY
    );
    let s = c.submit_and_wait(&f);
    assert_eq!(s.image_uploads, 1, "v4 必须按整幅上传计");
    assert_eq!(s.image_patches, 0, "v4 不得走脏补丁");
    assert_eq!(s.image_patch_misses, 0);
    assert_eq!(c.images().mip_stale_of(id), Some(false));
    let got = c.read_pixels();
    for y in 0..H {
        for x in 0..W {
            assert_eq!(px_at(&got, x, y), GREEN, "v4 整幅覆盖 ({x},{y})");
        }
    }

    // 3c) v5 帧里不带 DIRTY 位的 PERSISTENT 上传：整幅上传，不走补丁。
    let s = render(&mut c, &v5_full(id, &solid(W, H, BLUE)));
    assert_eq!(s.image_uploads, 1);
    assert_eq!(s.image_patches, 0);
    assert_eq!(s.image_patch_misses, 0);
    assert_eq!(c.images().mip_stale_of(id), Some(false));
    let got = c.read_pixels();
    for y in 0..H {
        for x in 0..W {
            assert_eq!(px_at(&got, x, y), BLUE, "v5 非 DIRTY 整幅上传 ({x},{y})");
        }
    }
}

// ───────────────────────── 4. 非 Rgba8 / 非法格式上传拒绝 ─────────────────────────

#[test]
fn dirty_non_rgba8_or_bad_format_upload_is_rejected_by_validate() {
    let id = 0x5EED_D004u64;
    let valid = v5_dirty_frame(id, W as u16, H as u16, 0, 0, 4, 4, &solid(4, 4, GREEN));
    assert!(Frame::decode(&valid).is_ok(), "基线帧应合法");

    // 格式字节是每张上传元数据 +12；flags 在 +13。
    let fmt_off = upload_meta_off(0) + 12;
    let flags_off = upload_meta_off(0) + 13;

    for fmt in [AtlasFormat::R8 as u8, AtlasFormat::Msdf as u8] {
        let mut bytes = valid.clone();
        bytes[fmt_off] = fmt;
        match decode_err(&bytes) {
            FrameError::DirtyUploadFlags {
                upload_index,
                format,
                ..
            } => {
                assert_eq!(upload_index, 0);
                assert_eq!(format as u8, fmt, "错误体应报告实际格式");
            }
            other => panic!("非 Rgba8 的 DIRTY 上传应被 DirtyUploadFlags 拒绝，实得 {other:?}"),
        }
    }

    let mut bytes = valid.clone();
    bytes[fmt_off] = 9;
    assert!(
        matches!(decode_err(&bytes), FrameError::BadFormat(9)),
        "非法格式字节应被 validate_uploads 先拒"
    );

    // DIRTY 位保留但去掉 PERSISTENT。
    let mut bytes = valid.clone();
    bytes[flags_off] = frame_ir::upload_flags::DIRTY;
    match decode_err(&bytes) {
        FrameError::DirtyUploadFlags { upload_index, .. } => assert_eq!(upload_index, 0),
        other => panic!("缺 PERSISTENT 的 DIRTY 上传应被拒绝，实得 {other:?}"),
    }
}

// ───────────────────────── 5. 越界脏矩形拒绝 ─────────────────────────

#[test]
fn dirty_rect_out_of_range_is_rejected() {
    let id = 0x5EED_D005u64;
    let valid = v5_dirty_frame(id, W as u16, H as u16, 0, 0, 4, 4, &solid(4, 4, GREEN));
    let start = dirty_section_start(&valid);
    // DirtyRect 16 B：upload_index u32@0, x u16@4, y u16@6, w u16@8, h u16@10,
    // flags u16@12, pad u16@14。

    // a) upload_index 越界（n_uploads == 1）。
    let mut bytes = valid.clone();
    put_u32_le(&mut bytes, start, 5);
    match decode_err(&bytes) {
        FrameError::DirtyOutOfRange {
            index,
            upload_index,
            n_uploads,
        } => {
            assert_eq!(index, 0);
            assert_eq!(upload_index, 5);
            assert_eq!(n_uploads, 1);
        }
        other => panic!("upload_index 越界应 DirtyOutOfRange，实得 {other:?}"),
    }

    // b) x + w > 纹理宽（12 + 8 > 16；范围检查先于 data_len 对账）。
    let mut bytes = valid.clone();
    put_u16_le(&mut bytes, start + 4, 12);
    put_u16_le(&mut bytes, start + 8, 8);
    assert!(
        matches!(decode_err(&bytes), FrameError::DirtyOutOfRange { index: 0, .. }),
        "x+w 越界应 DirtyOutOfRange"
    );

    // c) y + h > 纹理高（15 + 2 > 16）。
    let mut bytes = valid.clone();
    put_u16_le(&mut bytes, start + 6, 15);
    put_u16_le(&mut bytes, start + 10, 2);
    assert!(
        matches!(decode_err(&bytes), FrameError::DirtyOutOfRange { index: 0, .. }),
        "y+h 越界应 DirtyOutOfRange"
    );

    // d) 贴边（x+w == W 且 y+h == H）合法，且真正能提交到 canvas。
    let boundary = v5_dirty_frame(
        id,
        W as u16,
        H as u16,
        12,
        12,
        4,
        4,
        &pattern_pixels(4, 4, 1),
    );
    assert!(Frame::decode(&boundary).is_ok(), "贴边脏矩形必须合法");
    if let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) {
        render(&mut c, &v5_full(id, &solid(W, H, RED)));
        let s = render(&mut c, &boundary);
        assert_eq!(s.image_patches, 1);
        assert_eq!(s.image_patch_misses, 0);
        let got = c.read_pixels();
        assert_eq!(px_at(&got, 12, 12), pattern_pixel(0, 0, 1));
        assert_eq!(px_at(&got, 15, 15), pattern_pixel(3, 3, 1));
        assert_eq!(px_at(&got, 11, 12), RED);
        assert_eq!(px_at(&got, 12, 11), RED);
    }
}

// ───────────────────────── 6. 重复 / 未配对 / 失配 / 保留字段 ─────────────────────────

#[test]
fn dirty_rect_duplicate_unpaired_mismatch_and_reserved_fields_are_rejected() {
    let id_a = 0x5EED_D006u64;
    let id_b = 0x5EED_D007u64;

    // a) 两条脏矩形指向同一 upload_index ⇒ DirtyDuplicate。
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_dirty_rgba8(id_a, W as u16, H as u16, 0, 0, 4, 4, &solid(4, 4, GREEN));
    b.upload_dirty_rgba8(id_b, W as u16, H as u16, 0, 0, 4, 4, &solid(4, 4, BLUE));
    let mut dup = b.encode();
    let start = dirty_section_start(&dup);
    assert_eq!(start + 2 * DIRTY_RECT_SIZE, dup.len());
    put_u32_le(&mut dup, start + DIRTY_RECT_SIZE, 0);
    match decode_err(&dup) {
        FrameError::DirtyDuplicate {
            index,
            upload_index,
        } => {
            assert_eq!(index, 1);
            assert_eq!(upload_index, 0);
        }
        other => panic!("重复 upload_index 应 DirtyDuplicate，实得 {other:?}"),
    }

    // 基线：两条合法脏上传的帧可解码。
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_dirty_rgba8(id_a, W as u16, H as u16, 0, 0, 4, 4, &solid(4, 4, GREEN));
    b.upload_persistent_rgba8(id_b, W as u16, H as u16, &solid(W, H, BLUE));
    let mixed = b.encode();
    assert!(Frame::decode(&mixed).is_ok(), "dirty + 普通整幅上传混合应合法");
    let rect_start = dirty_section_start(&mixed);

    // b) DIRTY 上传未被任何脏矩形引用 ⇒ DirtyUnpaired。
    let mut unpaired = mixed.clone();
    let flags_off_b = upload_meta_off(1) + 13;
    assert_eq!(
        unpaired[flags_off_b] & frame_ir::upload_flags::DIRTY,
        0,
        "构造时 upload 1 无 DIRTY 位"
    );
    unpaired[flags_off_b] |= frame_ir::upload_flags::DIRTY;
    match decode_err(&unpaired) {
        FrameError::DirtyUnpaired { upload_index } => assert_eq!(upload_index, 1),
        other => panic!("未配对 DIRTY 上传应 DirtyUnpaired，实得 {other:?}"),
    }

    // c) 脏矩形指向的 upload_index 是普通 PERSISTENT 上传（没有 DIRTY 位）⇒ 失配拒绝。
    let mut mismatch = mixed.clone();
    put_u32_le(&mut mismatch, rect_start, 1);
    match decode_err(&mismatch) {
        FrameError::DirtyUploadFlags { upload_index, .. } => {
            assert_eq!(upload_index, 1, "应点名失配的目标上传");
        }
        other => panic!("脏矩形目标非 DIRTY 上传应 DirtyUploadFlags，实得 {other:?}"),
    }

    // d) 保留字段：rect.pad 非 0 / rect.flags 未定义位 均拒绝，canvas 永远看不到这些帧。
    let valid = v5_dirty_frame(id_a, W as u16, H as u16, 0, 0, 4, 4, &solid(4, 4, GREEN));
    let start = dirty_section_start(&valid);
    let mut bytes = valid.clone();
    put_u16_le(&mut bytes, start + 14, 1);
    assert!(
        matches!(
            decode_err(&bytes),
            FrameError::DirtyPaddingNonZero { index: 0, pad: 1 }
        ),
        "rect.pad 非 0 应 DirtyPaddingNonZero"
    );
    let mut bytes = valid.clone();
    put_u16_le(&mut bytes, start + 12, 0x0002);
    assert!(
        matches!(
            decode_err(&bytes),
            FrameError::DirtyRectFlags { index: 0, flags: 2 }
        ),
        "rect.flags 未定义位应 DirtyRectFlags"
    );
    // 合法的 MERGE_ADJACENT 位（bit0）被接受，且渲染侧仍逐条 patch（协议不合并）。
    let mut bytes = valid;
    put_u16_le(&mut bytes, start + 12, frame_ir::dirty_flags::MERGE_ADJACENT);
    let f = Frame::decode(&bytes).expect("MERGE_ADJACENT 合法");
    assert_eq!(f.dirty_rect_count(), 1);
    assert_eq!(f.dirty(0).flags, frame_ir::dirty_flags::MERGE_ADJACENT);
}

// ───────────────────────── 7. 运行期 Miss：缺失 / 尺寸不符 ─────────────────────────

#[test]
fn dirty_patch_missing_target_and_dimension_mismatch_are_misses() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let ghost = 0x5EED_DEADu64;

    // a) 目标纹理从未上传 ⇒ 运行期 Miss，回执 missing_texture_ids，不得新建条目。
    let bytes = v5_dirty_frame(
        ghost,
        W as u16,
        H as u16,
        0,
        0,
        4,
        4,
        &solid(4, 4, GREEN),
    );
    let s = render(&mut c, &bytes);
    assert_eq!(s.image_patches, 0);
    assert_eq!(s.image_patch_misses, 1);
    assert_eq!(s.image_uploads, 0);
    assert!(s.missing_texture_ids.contains(&ghost));
    assert!(!c.images().contains(ghost));
    assert_eq!(c.images().size_of(ghost), None);
    assert_eq!(s.image_bytes, 0);
    assert_eq!(s.image_peak_bytes, 0);

    // b) 驻留纹理是 16×16，但补丁帧声明目标全尺寸 8×8（矩形在 8×8 内几何合法）⇒ Miss。
    let id = 0x5EED_D008u64;
    let s0 = render(&mut c, &v5_full(id, &solid(W, H, RED)));
    let before = c.read_pixels();
    let patch = v5_dirty_frame(id, 8, 8, 0, 0, 4, 4, &solid(4, 4, GREEN));
    assert!(
        Frame::decode(&patch).is_ok(),
        "协议层只看上传元数据，几何在 8×8 内应合法"
    );
    let s = render(&mut c, &patch);
    assert_eq!(s.image_patches, 0);
    assert_eq!(s.image_patch_misses, 1);
    assert!(s.missing_texture_ids.contains(&id), "Miss 必须回执整幅重传");
    assert_eq!(c.images().generation_of(id), Some(0));
    assert_eq!(c.images().mip_stale_of(id), Some(false), "Miss 不得改 stale");
    assert_eq!(c.images().size_of(id), Some((W, H)));
    assert_eq!(c.read_pixels(), before, "Miss 不得写任何像素");
    assert_eq!(s.image_bytes, s0.image_bytes, "Miss 不得改字节账");
    assert_eq!(s.image_base_bytes, s0.image_base_bytes);
}

// ───────────────────────── 8. 运行期 Miss：非 Rgba8 驻留存储 ─────────────────────────

#[test]
fn dirty_patch_non_rgba8_resident_storage_is_miss() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Bc7)) else {
        return;
    };
    if !c.texture_caps().supports(TexFormat::Bc7) {
        eprintln!("跳过：本机不支持 Bc7 压缩档");
        return;
    }
    let name = "v5-dirty-upload-bc7";
    let pixels = solid(W, H, RED);
    let surface =
        imgio::Surface::new(imgio::Format::Rgba8Unorm, W, H, &pixels).expect("surface");
    let mut enc = imgio::basis::BasisEncodeOptions::default();
    enc.codec = imgio::basis::BasisCodec::UastcLdr4x4;
    enc.uastc_level = 2;
    enc.mipmaps = true;
    enc.threads = 1;
    enc.srgb = false;
    let ktx2 = imgio::ktx2::encode_basis(&[surface], &enc, &Default::default()).expect("encode");
    let handle = AssetEntry::handle_for(name, W, H);
    assert!(c
        .upload_ktx2(name, handle, 1, &ktx2, TexSemantic::Linear, WrapMode::Clamp)
        .unwrap());
    let (storage, _, _, _) = c.images().format_of(handle).expect("驻留");
    assert_eq!(storage, TexFormat::Bc7);

    // 绘制一帧，确保纹理进入本帧使用集。
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.quad(quad(handle));
    let s0 = render(&mut c, &b.encode());
    assert_eq!(s0.image_misses, 0);
    let before = c.read_pixels();
    let gen0 = c.images().generation_of(handle);

    // 全尺寸匹配，但驻留存储不是 Rgba8 ⇒ 运行期 Miss，绝不能对压缩纹理 write_texture。
    let bytes = v5_dirty_frame(
        handle,
        W as u16,
        H as u16,
        0,
        0,
        4,
        4,
        &solid(4, 4, GREEN),
    );
    let s = render(&mut c, &bytes);
    assert_eq!(s.image_patches, 0);
    assert_eq!(s.image_patch_misses, 1);
    assert!(s.missing_texture_ids.contains(&handle));
    assert_eq!(c.images().generation_of(handle), gen0);
    assert_eq!(c.images().mip_stale_of(handle), Some(false));
    assert_eq!(c.read_pixels(), before, "Miss 不得改像素");
}
