//! R13 资源多平台像素验收（阶段 2 起走 KTX2 + Basis Universal）：
//! **同一份 KTX2、四种目标档、同一帧**。
//!
//! 覆盖的是：
//! 1. 句柄化：帧里只出现句柄，上传走带外 KTX2，重复投递幂等；
//! 2. 端内选档：`Auto` 落在能力阶梯首项，`Force` 不被支持时自动降级；
//! 3. 转码 mip：级数、显存字节按块布局算，目标档由设备能力决定；
//! 4. 三档同资产同像素：每种存储类转码后与 RGBA8 参考对拍（PSNR/最大差）；
//! 5. 块对齐兜底：目标压缩档无法整块拷贝时退 RGBA8 并计数，而不是悄悄丢级。
//!
//! 没有可用 adapter 的机器直接跳过（CI 无 GPU 时不许假红）。

use canvas::images::{FormatPolicy, PlatformCaps};
use canvas::{Canvas, CanvasConfig};
use frame_ir::{
    asset_upload_bytes, asset_writable_levels, Frame, FrameBuilder, QuadInst, TexFormat,
    TexSemantic, WrapMode,
};

const BG: u32 = 0xFF00_0000;
const W: u32 = 64;
const H: u32 = 64;

fn headless(size: u32, policy: FormatPolicy) -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(size, size);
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

/// 类立绘测试图：双色渐变 + 软圆 + 细节环（平滑区与硬边都有，块压缩的两种失效模式都覆盖）。
fn art(w: u32, h: u32) -> Vec<u8> {
    let mut px = vec![0u8; (w * h * 4) as usize];
    for y in 0..h {
        for x in 0..w {
            let u = x as f32 / (w - 1).max(1) as f32;
            let v = y as f32 / (h - 1).max(1) as f32;
            let r = ((u - 0.5f32).powi(2) + (v - 0.5f32).powi(2)).sqrt();
            let ring = if (r - 0.28).abs() < 0.03 { 70.0 } else { 0.0 };
            let i = ((y * w + x) * 4) as usize;
            px[i] = (36.0 + 190.0 * u + ring).min(255.0) as u8;
            px[i + 1] = (28.0 + 130.0 * v + ring).min(255.0) as u8;
            px[i + 2] = (210.0 - 170.0 * u * v).min(255.0) as u8;
            px[i + 3] = 255;
        }
    }
    px
}

/// 离线打包：RGBA8 → KTX2（UASTC 4×4 + 全 mip 链），确定性由 `threads=1` 保证。
fn pack_ktx2(name: &str, w: u32, h: u32) -> (u64, Vec<u8>) {
    let pixels = art(w, h);
    let surface = imgio::Surface::new(imgio::Format::Rgba8Unorm, w, h, &pixels).expect("surface");
    let mut enc = imgio::basis::BasisEncodeOptions::default();
    enc.codec = imgio::basis::BasisCodec::UastcLdr4x4;
    enc.uastc_level = 2;
    enc.mipmaps = true;
    enc.threads = 1;
    enc.srgb = false;
    let ktx2 = imgio::ktx2::encode_basis(&[surface], &enc, &Default::default()).expect("encode");
    (frame_ir::AssetEntry::handle_for(name, w, h), (&*ktx2).to_vec())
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
        clip: frame_ir::Clip::NONE,
    }
}

fn frame_with(handle: u64) -> Vec<u8> {
    let mut b = FrameBuilder::new(W, H);
    b.background(BG);
    b.quad(quad(handle));
    b.encode()
}

fn render(c: &mut Canvas, bytes: &[u8]) -> canvas::FrameStats {
    let f = Frame::decode(bytes).expect("decode");
    c.submit_and_wait(&f)
}

fn psnr(a: &[u8], b: &[u8]) -> f32 {
    let mut sum = 0f64;
    for (x, y) in a.iter().zip(b) {
        let d = f64::from(*x) - f64::from(*y);
        sum += d * d;
    }
    if sum == 0.0 {
        return f32::INFINITY;
    }
    10.0 * (255.0f64 * 255.0 / (sum / a.len() as f64)).log10() as f32
}

/// 本机能力内可用的压缩档（RGBA8 恒可用）。
fn usable(caps: PlatformCaps) -> Vec<TexFormat> {
    [TexFormat::Bc7, TexFormat::Astc4x4, TexFormat::Etc2Rgba8]
        .into_iter()
        .filter(|f| caps.supports(*f))
        .collect()
}

#[test]
fn auto_picks_ladder_and_reports_vram() {
    let Some(mut c) = headless(W, FormatPolicy::Auto) else { return };
    let caps = c.texture_caps();
    let (handle, bytes) = pack_ktx2("立绘A", W, H);
    assert!(c.upload_ktx2("立绘A", handle, 1, &bytes, TexSemantic::Linear, WrapMode::Clamp).unwrap());
    assert!(!c.upload_ktx2("立绘A", handle, 1, &bytes, TexSemantic::Linear, WrapMode::Clamp).unwrap());

    // 选档必须落在能力阶梯首项；显存按块布局记账（含 mip 链）。
    let (storage, format, levels, nbytes) = c.images().format_of(handle).expect("驻留");
    assert_eq!(storage, caps.pick(), "Auto 应选阶梯首项（{}）", caps.describe());
    assert_eq!(levels, asset_writable_levels(storage, W, H), "压缩档的链按块对齐截断");
    assert_eq!(nbytes, asset_upload_bytes(storage, W, H), "显存 = 可写级的块字节");
    if storage.is_compressed() {
        assert!(nbytes * 2 < asset_upload_bytes(TexFormat::Rgba8, W, H), "压缩档至少要省一半");
        assert_ne!(format, wgpu::TextureFormat::Rgba8Unorm);
    }

    let stats = render(&mut c, &frame_with(handle));
    assert_eq!(stats.image_uploads, 0, "帧里只带句柄，不许再传字节");
    assert_eq!(stats.image_bytes, nbytes);
    assert_eq!(stats.image_base_bytes, storage.surface_bytes(W, H));
    assert_eq!(stats.image_peak_bytes, nbytes);
    assert_eq!(stats.image_formats.iter().sum::<u32>(), 1);
    assert_eq!(stats.draw_calls, 1);
}

#[test]
fn every_compressed_tier_matches_rgba8_reference() {
    let Some(mut c) = headless(W, FormatPolicy::Force(TexFormat::Rgba8)) else { return };
    let caps = c.texture_caps();
    let (handle, bytes) = pack_ktx2("同资产", W, H);

    // 参考：KTX2 → RGBA8 转码（无块压缩）。
    c.upload_ktx2("同资产", handle, 1, &bytes, TexSemantic::Linear, WrapMode::Clamp).unwrap();
    render(&mut c, &frame_with(handle));
    let reference = c.read_pixels();
    assert_eq!(
        c.images().format_of(handle).map(|f| f.0),
        Some(TexFormat::Rgba8),
        "Force(Rgba8) 必须无损"
    );

    for tier in usable(caps) {
        let Some(mut c2) = headless(W, FormatPolicy::Force(tier)) else { return };
        c2.upload_ktx2("同资产", handle, 1, &bytes, TexSemantic::Linear, WrapMode::Clamp).unwrap();
        let stats = render(&mut c2, &frame_with(handle));
        assert_eq!(
            c2.images().format_of(handle).map(|f| f.0),
            Some(tier),
            "{tier:?} 未被选中（本端应支持）"
        );
        assert_eq!(stats.image_fallbacks, 0, "{tier:?} 不应回落");
        let got = c2.read_pixels();
        let p = psnr(&reference, &got);
        let (max, max_idx) = reference
            .iter()
            .zip(&got)
            .enumerate()
            .map(|(i, (a, b))| (a.abs_diff(*b), i))
            .max()
            .unwrap_or((0, 0));
        assert!(
            p > 30.0,
            "{tier:?} 对 RGBA8 参考 PSNR {p:.2} dB 过低（max 差 {max} @ ch {max_idx}）"
        );
        assert!(
            max <= 64,
            "{tier:?} 最大通道差 {max} 过大 @ 像素 ({}, {}) 通道 {}（参考 {} vs 实测 {}），PSNR {p:.2} dB",
            (max_idx / 4) as u32 % W,
            (max_idx / 4) as u32 / W,
            max_idx % 4,
            reference[max_idx],
            got[max_idx]
        );
    }
}

#[test]
fn unaligned_dimensions_fall_back_to_rgba8_and_count() {
    // 30×30：压缩档的 mip 链在 30 宽（非 4 的倍数）时不可整块拷贝 ⇒ 必须退 RGBA8。
    let Some(mut c) = headless(32, FormatPolicy::Auto) else { return };
    let (handle, bytes) = pack_ktx2("非对齐", 30, 30);
    assert!(c.upload_ktx2("非对齐", handle, 1, &bytes, TexSemantic::Linear, WrapMode::Clamp).unwrap());
    let (storage, format, _, nbytes) = c.images().format_of(handle).expect("驻留");
    assert_eq!(storage, TexFormat::Rgba8, "块对齐不可写时应退 RGBA8");
    assert_eq!(format, wgpu::TextureFormat::Rgba8Unorm);
    assert_eq!(nbytes, asset_upload_bytes(TexFormat::Rgba8, 30, 30));
    assert_eq!(c.images().decoded_of(handle), Some(true), "回落必须留痕");
    let stats = render(&mut c, &frame_with(handle));
    assert_eq!(stats.image_fallbacks, 1, "回落必须计数");
}

#[test]
fn generation_bump_rewrites_in_place_and_keeps_bytes() {
    let Some(mut c) = headless(W, FormatPolicy::Auto) else { return };
    let (handle, bytes) = pack_ktx2("换代", W, H);
    c.upload_ktx2("换代", handle, 1, &bytes, TexSemantic::Linear, WrapMode::Clamp).unwrap();
    let before = render(&mut c, &frame_with(handle));
    let px_before = c.read_pixels();

    // 同句柄同尺寸、generation+1、整张白图。
    let white = vec![255u8; (W * H * 4) as usize];
    let surface = imgio::Surface::new(imgio::Format::Rgba8Unorm, W, H, &white).expect("surface");
    let mut enc = imgio::basis::BasisEncodeOptions::default();
    enc.codec = imgio::basis::BasisCodec::UastcLdr4x4;
    enc.mipmaps = true;
    enc.threads = 1;
    enc.srgb = false;
    let ktx2 = imgio::ktx2::encode_basis(&[surface], &enc, &Default::default()).expect("encode");
    assert!(c.upload_ktx2("换代", handle, 2, &ktx2, TexSemantic::Linear, WrapMode::Clamp).unwrap());
    let after = render(&mut c, &frame_with(handle));
    assert_eq!(after.image_bytes, before.image_bytes, "同尺寸换代不许涨显存");
    assert_ne!(c.read_pixels(), px_before, "像素必须真的换了");
}

#[test]
fn srgb_semantic_lands_on_srgb_format() {
    let Some(mut c) = headless(W, FormatPolicy::Auto) else { return };
    let caps = c.texture_caps();
    let (handle, bytes) = pack_ktx2("sRGB图", W, H);
    c.upload_ktx2("sRGB图", handle, 1, &bytes, TexSemantic::Srgb, WrapMode::Clamp).unwrap();
    let (storage, format, _, _) = c.images().format_of(handle).expect("驻留");
    assert_eq!(storage, caps.pick(), "sRGB 不改变存储类选择");
    let want = canvas::images::wgpu_format(storage, TexSemantic::Srgb);
    assert_eq!(format, want, "语义 = sRGB ⇒ 落盘格式必须带 sRGB 位");
    assert_ne!(
        format,
        canvas::images::wgpu_format(storage, TexSemantic::Linear),
        "{storage:?} 的 sRGB 与线性格式必须有别"
    );
    assert_eq!(c.images().wrap_of(handle), Some(WrapMode::Clamp));
}

#[test]
fn ktx2_pack_is_reproducible_and_rejects_truncated() {
    let (_, a) = pack_ktx2("可重复", 32, 32);
    let (_, b) = pack_ktx2("可重复", 32, 32);
    assert_eq!(a, b, "同输入同参数必须逐字节相同（threads=1）");

    let Some(mut c) = headless(32, FormatPolicy::Auto) else { return };
    let (handle, _) = pack_ktx2("坏包", 32, 32);
    let err = c
        .upload_ktx2("坏包", handle, 1, &a[..a.len() / 2], TexSemantic::Linear, WrapMode::Clamp)
        .expect_err("截断的 KTX2 必须拒收");
    assert!(err.contains("KTX2"), "错误信息应指向容器: {err}");
}

#[test]
fn zstd_supercompressed_ktx2_decodes_identically_and_uploads() {
    // 全量素材走 zstd 超压缩（ktx2_pack 缺省 --zstd 3）：解码产物必须与未压缩逐字节相同，
    // 且能通过 apply_ktx2 走完整转码上传（Android 运行时同一路径）。
    let pixels = art(W, H);
    let mk = |zstd: Option<i32>| {
        let surface = imgio::Surface::new(imgio::Format::Rgba8Unorm, W, H, &pixels).expect("surface");
        let mut enc = imgio::basis::BasisEncodeOptions::default();
        enc.codec = imgio::basis::BasisCodec::UastcLdr4x4;
        enc.uastc_level = 2;
        enc.mipmaps = true;
        enc.threads = 1;
        enc.srgb = false;
        let mut opts = imgio::ktx2::BasisKtx2Options::default();
        opts.zstd = zstd;
        (&*imgio::ktx2::encode_basis(&[surface], &enc, &opts).expect("encode")).to_vec()
    };
    let plain = mk(None);
    let packed = mk(Some(3));
    assert!(packed.len() < plain.len(), "zstd 超压缩应更小：{} vs {}", packed.len(), plain.len());
    let fp = imgio::ktx2::Ktx2File::parse(&plain).expect("parse plain");
    let fz = imgio::ktx2::Ktx2File::parse(&packed).expect("parse zstd");
    assert_eq!((fz.width(), fz.height(), fz.level_count()), (W, H, fp.level_count()));
    for level in 0..fp.level_count() {
        let a = fp.transcode_to_buffer(level, 0, 0, imgio::Format::Rgba8Unorm).expect("plain transcode");
        let b = fz.transcode_to_buffer(level, 0, 0, imgio::Format::Rgba8Unorm).expect("zstd transcode");
        assert_eq!(&*a, &*b, "第 {level} 级 zstd 解码结果必须与未压缩一致");
    }
    let Some(mut c) = headless(W, FormatPolicy::Auto) else { return };
    let (handle, _) = pack_ktx2("zstd图", W, H);
    assert!(c.upload_ktx2("zstd图", handle, 1, &packed, TexSemantic::Linear, WrapMode::Clamp).unwrap());
    assert!(!c.upload_ktx2("zstd图", handle, 1, &packed, TexSemantic::Linear, WrapMode::Clamp).unwrap());
}

#[test]
fn etc1s_pack_transcodes_to_every_storage_tier() {
    // 混合分发里 4095/4150 张是 ETC1S：必须确认 ETC1S 容器能直转到四档存储类，
    // 且每一级输出字节数严格等于显存账本口径（4×4 块 16 B；RGBA8 为 4 B/texel）。
    let pixels = art(W, H);
    let surface = imgio::Surface::new(imgio::Format::Rgba8Unorm, W, H, &pixels).expect("surface");
    let mut enc = imgio::basis::BasisEncodeOptions::default();
    enc.codec = imgio::basis::BasisCodec::Etc1s;
    enc.mipmaps = true;
    enc.threads = 1;
    enc.srgb = false;
    let ktx2 = imgio::ktx2::encode_basis(&[surface], &enc, &Default::default()).expect("encode etc1s");
    let file = imgio::ktx2::Ktx2File::parse(&ktx2).expect("parse etc1s");
    assert_eq!((file.width(), file.height()), (W, H));

    let tiers = [
        (imgio::Format::Rgba8Unorm, TexFormat::Rgba8),
        (imgio::Format::Etc2Rgba, TexFormat::Etc2Rgba8),
        (imgio::Format::Bc7Unorm, TexFormat::Bc7),
        (
            imgio::Format::Astc(imgio::AstcBlock::B4x4, imgio::AstcKind::Unorm),
            TexFormat::Astc4x4,
        ),
    ];
    for (imgio_fmt, ir_fmt) in tiers {
        assert!(
            file.can_transcode_to(imgio_fmt),
            "ETC1S 源必须可转到 {ir_fmt:?}（{}）",
            file.tex_format().map(|t| format!("{t:?}")).unwrap_or_default()
        );
        let writable = asset_writable_levels(ir_fmt, W, H) as u32;
        assert!(writable >= 1, "{ir_fmt:?} 至少首级必须可写");
        let mut total = 0usize;
        for level in 0..writable.min(file.level_count()) {
            let (w, h) = file.level_dim(level);
            let out = file
                .transcode_to_buffer(level, 0, 0, imgio_fmt)
                .unwrap_or_else(|e| panic!("{ir_fmt:?} 第 {level} 级转码失败: {e}"));
            let blocks = w.div_ceil(4) * h.div_ceil(4);
            let want = if ir_fmt == TexFormat::Rgba8 { (w * h * 4) as usize } else { (blocks * 16) as usize };
            assert_eq!(out.len(), want, "{ir_fmt:?} 第 {level} 级字节数不符（{w}x{h}）");
            total += out.len();
        }
        assert!((total as u64) <= asset_upload_bytes(ir_fmt, W, H), "{ir_fmt:?} 转码输出超过账本上限");
    }
}

#[test]
fn frame_carries_handles_only_regardless_of_texture_size() {
    // 同一句柄、独立纹理 256×256：帧字节 = 固定头 + 一个 quad + 一条 draw 命令，
    // 与纹理尺寸无关。
    let Some(mut c) = headless(8, FormatPolicy::Auto) else { return };
    let (handle, bytes) = pack_ktx2("大图", 256, 256);
    c.upload_ktx2("大图", handle, 1, &bytes, TexSemantic::Linear, WrapMode::Clamp).unwrap();
    let bytes = frame_with(handle);
    let f = Frame::decode(&bytes).expect("decode");
    assert_eq!(f.upload_count(), 0, "帧内上传条目必须为 0");
    assert_eq!(
        bytes.len(),
        frame_ir::HEADER_SIZE_V4 + frame_ir::QUAD_INST_SIZE + frame_ir::CMD_SIZE,
        "帧字节 = 头 + 一个 quad（句柄）+ 一条命令，不含任何资产字节"
    );
    let stats = c.submit_and_wait(&f);
    assert_eq!(stats.image_uploads, 0);
    assert_eq!(stats.image_misses, 0);
}
