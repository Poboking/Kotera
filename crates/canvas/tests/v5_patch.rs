//! WAVE-18 / FrameIR v5：canvas 脏上传（DIRTY）消费路径验收。
//!
//! 覆盖：
//! 1. v5 帧的 DIRTY 补丁写入 base 层子区域：像素精确、generation/bytes/base_bytes 不变、
//!    last_used 刷新、mip 链置 stale；整幅重传后 stale 复位。
//! 2. 边界：贴边条带与右下角单像素；同帧多条补丁按上传段序后写覆盖。
//! 3. 失败即 Miss：缺目标纹理、全尺寸不符、存储类非 Rgba8 —— 不写像素、不新建纹理、
//!    不污染账目，计入 `image_patch_misses` 并进 `missing_texture_ids` 回执。
//! 4. v4 帧不解释 DIRTY 位：同字节当普通 PERSISTENT 整幅上传。
//!
//! 没有可用 adapter 的机器直接跳过（与 image_assets.rs 同口径）。

use canvas::images::FormatPolicy;
use canvas::{Canvas, CanvasConfig, FrameStats};
use frame_ir::{
    AssetEntry, Clip, Frame, FrameBuilder, QuadInst, TexFormat, TexSemantic, WrapMode,
    HEADER_SIZE_V4, UPLOAD_META_SIZE,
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

/// 读回画面里 (x, y) 处的 RGBA。
fn px_at(buf: &[u8], x: u32, y: u32) -> [u8; 4] {
    let i = ((y * W + x) * 4) as usize;
    [buf[i], buf[i + 1], buf[i + 2], buf[i + 3]]
}

/// 整幅 PERSISTENT 上传 + 覆盖全屏的 quad（v5 帧）。
fn v5_full(id: u64, pixels: &[u8]) -> Vec<u8> {
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_persistent_rgba8(id, W as u16, H as u16, pixels);
    b.quad(quad(id));
    b.encode()
}

/// 一帧只带一条 DIRTY 补丁（v5）。
#[allow(clippy::too_many_arguments)]
fn v5_patch(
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

#[test]
fn dirty_patch_writes_subregion_and_preserves_accounting() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_0001u64;

    let s1 = render(&mut c, &v5_full(id, &solid(W, H, RED)));
    assert_eq!(s1.image_uploads, 1);
    assert_eq!(s1.image_patches, 0);
    assert_eq!(s1.image_patch_misses, 0);
    assert_eq!(c.images().generation_of(id), Some(0));
    assert_eq!(c.images().mip_stale_of(id), Some(false));
    let last0 = c.images().last_used_of(id).expect("驻留");
    let bytes0 = s1.image_bytes;
    let base0 = s1.image_base_bytes;
    let frames0 = c.read_pixels();
    assert_eq!(px_at(&frames0, 0, 0), RED);

    // 在 (4,5) 写 3×2 的绿色块。
    let patch = solid(3, 2, GREEN);
    let s2 = render(&mut c, &v5_patch(id, W as u16, H as u16, 4, 5, 3, 2, &patch));
    assert_eq!(s2.image_patches, 1, "一条 DIRTY 补丁计一次");
    assert_eq!(s2.image_patch_misses, 0);
    assert_eq!(s2.image_uploads, 0, "补丁不算整幅上传");
    assert_eq!(s2.image_touched, 0, "补丁不算零字节 touch");
    assert_eq!(s2.image_bytes, bytes0, "补丁不改显存字节账");
    assert_eq!(s2.image_base_bytes, base0, "补丁不改 base 层字节账");
    assert_eq!(s2.image_formats, s1.image_formats);
    assert_eq!(c.images().generation_of(id), Some(0), "补丁不换代");
    assert_eq!(
        c.images().mip_stale_of(id),
        Some(false),
        "CAP-40：补丁合入后同步重建 mip 链，不再留 stale",
    );
    let last1 = c.images().last_used_of(id).expect("驻留");
    assert!(last1 > last0, "补丁必须刷新 last_used");

    let got = c.read_pixels();
    for y in 0..H {
        for x in 0..W {
            let inside = (4..7).contains(&x) && (5..7).contains(&y);
            let want = if inside { GREEN } else { RED };
            assert_eq!(
                px_at(&got, x, y),
                want,
                "像素 ({x},{y}) 应为 {want:?}"
            );
        }
    }

    // 整幅重传：stale 复位、像素变蓝（RGBA8 整幅上传 generation 恒 0，换代走 KTX2 句柄路径）。
    let s3 = render(&mut c, &v5_full(id, &solid(W, H, BLUE)));
    assert_eq!(s3.image_uploads, 1);
    assert_eq!(s3.image_patches, 0);
    assert_eq!(c.images().generation_of(id), Some(0));
    assert_eq!(c.images().mip_stale_of(id), Some(false));
    let got = c.read_pixels();
    assert_eq!(px_at(&got, 0, 0), BLUE);
    assert_eq!(px_at(&got, 5, 5), BLUE);
}

#[test]
fn dirty_patch_edges_and_single_pixel() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_0002u64;
    render(&mut c, &v5_full(id, &solid(W, H, BLUE)));

    // 顶行整条（0,0,16,1）绿 + 右下角单像素（15,15,1,1）白。
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_dirty_rgba8(id, W as u16, H as u16, 0, 0, W as u16, 1, &solid(W, 1, GREEN));
    b.upload_dirty_rgba8(id, W as u16, H as u16, 15, 15, 1, 1, &solid(1, 1, WHITE));
    b.quad(quad(id));
    let s = render(&mut c, &b.encode());
    assert_eq!(s.image_patches, 2);
    assert_eq!(s.image_patch_misses, 0);

    let got = c.read_pixels();
    for x in 0..W {
        assert_eq!(px_at(&got, x, 0), GREEN, "顶行 ({x},0)");
    }
    for y in 1..H - 1 {
        for x in 0..W {
            assert_eq!(px_at(&got, x, y), BLUE, "内部 ({x},{y}) 不应被改");
        }
    }
    assert_eq!(px_at(&got, 15, 15), WHITE, "右下角单像素");
    assert_eq!(px_at(&got, 14, 15), BLUE);
    assert_eq!(px_at(&got, 15, 14), BLUE);
}

#[test]
fn dirty_patch_missing_texture_is_miss_and_reported() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let ghost = 0x5EED_DEADu64;
    // 目标纹理从未上传：v5 解码合法（几何在 tex_w/tex_h 内），提交时 Miss。
    let bytes = {
        let mut b = FrameBuilder::new_v5(W, H);
        b.background(BG);
        b.upload_dirty_rgba8(ghost, W as u16, H as u16, 0, 0, 4, 4, &solid(4, 4, GREEN));
        b.encode()
    };
    let s = render(&mut c, &bytes);
    assert_eq!(s.image_patches, 0);
    assert_eq!(s.image_patch_misses, 1);
    assert_eq!(s.image_uploads, 0);
    assert!(
        s.missing_texture_ids.contains(&ghost),
        "Miss 必须进 missing_texture_ids 回执"
    );
    assert!(!c.images().contains(ghost), "Miss 不得新建纹理");
    assert_eq!(c.images().size_of(ghost), None);
    assert_eq!(s.image_bytes, 0, "Miss 不得污染字节账");
    assert_eq!(s.image_peak_bytes, 0);
    assert_eq!(s.image_formats.iter().sum::<u32>(), 0);
}

#[test]
fn dirty_patch_dimension_mismatch_is_miss_without_touching_pixels() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_0003u64;
    let s0 = render(&mut c, &v5_full(id, &solid(W, H, RED)));
    let before = c.read_pixels();

    // 条目是 16×16，但补丁声明的目标全尺寸是 8×8（且在 8×8 内合法）：全尺寸不符 ⇒ Miss。
    let bytes = v5_patch(id, 8, 8, 0, 0, 4, 4, &solid(4, 4, GREEN));
    let s = render(&mut c, &bytes);
    assert_eq!(s.image_patches, 0);
    assert_eq!(s.image_patch_misses, 1);
    assert!(s.missing_texture_ids.contains(&id), "尺寸不符要回执整幅重传");
    assert_eq!(c.images().generation_of(id), Some(0));
    assert_eq!(c.images().mip_stale_of(id), Some(false), "Miss 不得改 stale");
    assert_eq!(c.read_pixels(), before, "Miss 不得写任何像素");
    assert_eq!(s.image_bytes, s0.image_bytes, "Miss 不得改字节账");
    assert_eq!(s.image_base_bytes, s0.image_base_bytes);
}

#[test]
fn dirty_patch_non_rgba8_storage_is_miss() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Bc7)) else {
        return;
    };
    if !c.texture_caps().supports(TexFormat::Bc7) {
        eprintln!("跳过：本机不支持 Bc7 压缩档");
        return;
    }
    let name = "v5-patch-bc7";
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

    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.quad(quad(handle));
    let s0 = render(&mut c, &b.encode());
    assert_eq!(s0.image_misses, 0);
    let before = c.read_pixels();
    let gen0 = c.images().generation_of(handle);

    // 全尺寸匹配，但存储类不是 Rgba8 ⇒ Miss（绝不能对压缩纹理 write_texture）。
    let bytes = v5_patch(handle, W as u16, H as u16, 0, 0, 4, 4, &solid(4, 4, GREEN));
    let s = render(&mut c, &bytes);
    assert_eq!(s.image_patches, 0);
    assert_eq!(s.image_patch_misses, 1);
    assert!(s.missing_texture_ids.contains(&handle));
    assert_eq!(c.images().generation_of(handle), gen0, "Miss 不得换代");
    assert_eq!(c.images().mip_stale_of(handle), Some(false));
    assert_eq!(c.read_pixels(), before, "Miss 不得改像素");
}

#[test]
fn v4_frame_ignores_dirty_flag_and_uploads_full() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_0004u64;

    // v4 帧里一条 PERSISTENT 整幅上传，手工把 flags 字节改成 PERSISTENT|DIRTY。
    let mut b = FrameBuilder::new(W, H);
    b.background(BG);
    b.upload_persistent_rgba8(id, W as u16, H as u16, &solid(W, H, GREEN));
    b.quad(quad(id));
    let mut bytes = b.encode();
    assert_eq!(Frame::decode(&bytes).expect("decode").has_dirty(), false);
    let flag_off = HEADER_SIZE_V4 + 13;
    assert_eq!(bytes[flag_off] & frame_ir::upload_flags::DIRTY, 0, "原始无 DIRTY");
    bytes[flag_off] |= frame_ir::upload_flags::DIRTY;
    let f = Frame::decode(&bytes).expect("v4 帧应接受 DIRTY 位（不透明 flags）");
    assert!(!f.has_dirty(), "v4 没有脏段");
    assert_eq!(f.upload_count(), 1);
    assert_eq!(
        f.upload(0).flags,
        frame_ir::upload_flags::PERSISTENT | frame_ir::upload_flags::DIRTY
    );

    let s = c.submit_and_wait(&f);
    assert_eq!(s.image_patches, 0, "v4 不得把 DIRTY 当补丁");
    assert_eq!(s.image_patch_misses, 0);
    assert_eq!(s.image_uploads, 1, "v4 按普通 PERSISTENT 整幅上传");
    assert_eq!(s.missing_texture_ids.len(), 0);
    assert_eq!(c.images().size_of(id), Some((W, H)));
    assert_eq!(c.images().mip_stale_of(id), Some(false));
    let got = c.read_pixels();
    assert_eq!(px_at(&got, 0, 0), GREEN);
    assert_eq!(px_at(&got, W - 1, H - 1), GREEN);
    // 确认没有把上传元数据错位解释（UPLOAD_META_SIZE 常量被使用）。
    assert_eq!(UPLOAD_META_SIZE, 24);
}

#[test]
fn multiple_dirty_patches_apply_in_upload_order() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_0005u64;
    render(&mut c, &v5_full(id, &solid(W, H, RED)));

    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    // 先绿 (0..8, 0..8)，后蓝 (4..8, 4..8)：重叠区后者覆盖前者。
    b.upload_dirty_rgba8(id, W as u16, H as u16, 0, 0, 8, 8, &solid(8, 8, GREEN));
    b.upload_dirty_rgba8(id, W as u16, H as u16, 4, 4, 4, 4, &solid(4, 4, BLUE));
    b.quad(quad(id));
    let s = render(&mut c, &b.encode());
    assert_eq!(s.image_patches, 2);
    assert_eq!(s.image_patch_misses, 0);

    let got = c.read_pixels();
    for y in 0..H {
        for x in 0..W {
            let want = if (4..8).contains(&x) && (4..8).contains(&y) {
                BLUE
            } else if x < 8 && y < 8 {
                GREEN
            } else {
                RED
            };
            assert_eq!(px_at(&got, x, y), want, "像素 ({x},{y})");
        }
    }
}

/// CAP-40：补丁后高层 mip 内容必须真的更新（不只是 `mip_stale_of == false` 字段）。
#[test]
fn dirty_patch_rebuilds_mip_chain_content() {
    let Some(mut c) = headless(FormatPolicy::Force(TexFormat::Rgba8)) else {
        return;
    };
    let id = 0x5EED_00A1u64;
    // 16×16：左半红、右半蓝。
    let mut img = Vec::with_capacity((W * H * 4) as usize);
    for _y in 0..H {
        for x in 0..W {
            img.extend_from_slice(if x < W / 2 { &RED } else { &BLUE });
        }
    }
    render(&mut c, &v5_full(id, &img));
    assert_eq!(c.images().mip_stale_of(id), Some(false));
    // 4×4（level 2）左上像素 = 左半红区域的降采样结果，红占优。
    let before = c.images().mip_pixel_of(id, 2, 0, 0).expect("RGBA8 保留 CPU mip 链");
    assert!(before[0] > 200 && before[2] < 60, "补丁前 mip 应为红：{before:?}");
    let before_r = c.images().mip_pixel_of(id, 2, 3, 0).expect("右上像素");
    assert!(before_r[2] > 200 && before_r[0] < 60, "补丁前 mip 右上应为蓝：{before_r:?}");

    // 把左半改绿：mip 高层同区域必须不再是旧红色。
    let patch = solid(W / 2, H, GREEN);
    let s = render(&mut c, &v5_patch(id, W as u16, H as u16, 0, 0, (W / 2) as u16, H as u16, &patch));
    assert_eq!(s.image_patches, 1);
    assert_eq!(c.images().mip_stale_of(id), Some(false), "补丁后 stale 必须清零");
    let after = c.images().mip_pixel_of(id, 2, 0, 0).expect("补丁后 mip");
    assert!(after[1] > 200 && after[0] < 60, "补丁后 mip 左半应为绿（不是旧红）：{after:?}");
    let after_r = c.images().mip_pixel_of(id, 2, 3, 0).expect("右上像素");
    assert!(after_r[2] > 200 && after_r[1] < 60, "未补丁的右半蓝不应被破坏：{after_r:?}");

    // GPU 侧：把 16×16 纹理缩到 2×2 采样（走高层 mip），左上像素应采到补丁后的绿而非旧红。
    let mut b = FrameBuilder::new_v5(W, H);
    b.background(BG);
    b.upload_dirty_rgba8(id, W as u16, H as u16, 0, 0, (W / 2) as u16, H as u16, &patch);
    let mut small = quad(id);
    small.dw = 2.0;
    small.dh = 2.0;
    b.quad(small);
    let _ = render(&mut c, &b.encode());
    let got = c.read_pixels();
    let tl = px_at(&got, 0, 0);
    assert!(tl[1] > 150 && tl[0] < 100, "缩采样左上应按新 mip 呈绿，而不是旧红：{tl:?}");
}
