//! FrameIR v5 脏段协议测试（WAVE-18）。
//!
//! 覆盖：v5 round-trip（头 144 B、`DirtyRect` 16 B、`PERSISTENT | DIRTY` 上传）、
//! 空脏段与 v4 同语义、相邻矩形带合并提示不合并、同纹理多条补丁按段序覆盖、
//! v4 兼容读 / 旧 v4-only 解码器遇 v5 拒绝、以及各类畸形字节的 fail-closed 拒绝。
use frame_ir::{
    dirty_flags, group_flags, upload_flags, AtlasFormat, Clip, DirtyRect, Frame, FrameBuilder,
    FrameError, Layout, RectInst, Ruby, TextRun, TextStyle, CMD_SIZE, DIRTY_RECT_SIZE,
    GLYPH_SPEC_SIZE, GRADIENT_STOP_SIZE, HEADER_SIZE, HEADER_SIZE_V4, MAX_DIRTY_RECTS,
    RECT_INST_SIZE, RUBY_SIZE, TEXT_RUN_SIZE, TEXT_STYLE_SIZE, UPLOAD_META_SIZE, VERSION,
    VERSION_V4,
};

// ---------------------------------------------------------------------------
// 字节小工具（测试侧自带，不依赖私有 helper）
// ---------------------------------------------------------------------------

fn rd16(b: &[u8], at: usize) -> u16 {
    u16::from_le_bytes([b[at], b[at + 1]])
}

fn rd32(b: &[u8], at: usize) -> u32 {
    u32::from_le_bytes([b[at], b[at + 1], b[at + 2], b[at + 3]])
}

fn rd64(b: &[u8], at: usize) -> u64 {
    let mut a = [0u8; 8];
    a.copy_from_slice(&b[at..at + 8]);
    u64::from_le_bytes(a)
}

fn wr16(b: &mut [u8], at: usize, v: u16) {
    b[at..at + 2].copy_from_slice(&v.to_le_bytes());
}

fn wr32(b: &mut [u8], at: usize, v: u32) {
    b[at..at + 4].copy_from_slice(&v.to_le_bytes());
}

fn wr64(b: &mut [u8], at: usize, v: u64) {
    b[at..at + 8].copy_from_slice(&v.to_le_bytes());
}

/// 按帧头计数推算各段在字节里的偏移（只服务合法帧夹具）。
#[derive(Debug, Clone, Copy)]
struct Offsets {
    uploads: usize,
    upload_data: usize,
    quads: usize,
    rects: usize,
    gradients: usize,
    specs: usize,
    cmds: usize,
    styles: usize,
    runs: usize,
    strings: usize,
    rubies: usize,
    dirty: usize,
    end: usize,
}

fn offsets(bytes: &[u8]) -> Offsets {
    let f = Frame::decode(bytes).expect("fixture must decode");
    let l = f.layout;
    let uploads = l.header_size();
    let upload_data = uploads + f.upload_count() * UPLOAD_META_SIZE;
    let quads = upload_data + f.header.upload_bytes as usize;
    let rects = quads + f.quad_count() * l.quad_size();
    let gradients = rects + f.rect_count() * l.rect_size();
    let specs = gradients + f.header.n_gradients as usize * GRADIENT_STOP_SIZE;
    let cmds = specs + f.spec_count() * GLYPH_SPEC_SIZE;
    let styles = cmds + f.cmd_count() * CMD_SIZE;
    let runs = styles + f.text_style_count() * TEXT_STYLE_SIZE;
    let strings = runs + f.text_run_count() * TEXT_RUN_SIZE;
    let rubies = strings + f.text_string_bytes();
    let dirty = rubies + f.ruby_count() * RUBY_SIZE;
    let end = dirty + f.dirty_rect_count() * DIRTY_RECT_SIZE;
    Offsets {
        uploads,
        upload_data,
        quads,
        rects,
        gradients,
        specs,
        cmds,
        styles,
        runs,
        strings,
        rubies,
        dirty,
        end,
    }
}

/// 最小合法 v5 帧：1 条 `PERSISTENT | DIRTY` 上传（目标 16x16，补丁 4x4 @ (1,2)）+ 1 条脏矩形。
fn minimal_v5() -> Vec<u8> {
    let mut b = FrameBuilder::new_v5(16, 16);
    let idx = b.upload_dirty_rgba8(7, 16, 16, 1, 2, 4, 4, &[0x5A; 64]);
    assert_eq!(idx, 0);
    b.encode()
}

/// 两条脏上传：同目标 8x8 纹理 id 9，补丁相邻（0,0,2,2）与（2,0,2,2）。
fn two_adjacent_patches() -> Vec<u8> {
    let mut b = FrameBuilder::new_v5(8, 2);
    let i0 = b.upload_dirty_rgba8(9, 8, 2, 0, 0, 2, 2, &[1u8; 16]);
    let i1 = b.upload_dirty_rgba8(9, 8, 2, 2, 0, 2, 2, &[2u8; 16]);
    assert_eq!((i0, i1), (0, 1));
    b.encode()
}

/// 同内容帧：`v5 == false` 用 v4 构建器，`true` 用 v5 构建器（空脏段）。
fn twin(v5: bool) -> Vec<u8> {
    let mut b = if v5 {
        FrameBuilder::new_v5(200, 100)
    } else {
        FrameBuilder::new(200, 100)
    };
    b.generation(3).screen_key(77).background(0xFF20_3040);
    b.viewport(8.0, 4.0, 184.0, 92.0).content_scale(2.0, 2.0);
    b.camera(0.0, 0.0, 400.0, 200.0);
    b.upload_rgba8(5, 2, 2, &[9u8; 16]);
    b.upload_persistent_rgba8(6, 2, 1, &[1u8; 8]);
    b.touch_texture(6);
    b.rect(RectInst::solid(0.0, 0.0, 10.0, 10.0, 0xFF00_0000));
    b.begin_layer_id(128, group_flags::ADDITIVE, 7);
    b.rect(RectInst::solid(4.0, 4.0, 8.0, 8.0, 0xFF00_FF00));
    b.end_layer();
    b.text_style(TextStyle {
        font_id: 0,
        size_q: 384,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    });
    let (o, l) = b.push_text("Hi");
    b.text_run(TextRun {
        box_: [0.0, 0.0, 10.0, 20.0],
        str_off: o,
        str_len: l,
        style_id: 0,
        color_argb: 0xFF11_2233,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    });
    b.encode()
}

/// 富样本：4 个上传（独立图 / 触摸 / 两条同 id 重叠脏补丁）+ 2 rect + 组 + 文本 + ruby。
fn sample_v5() -> Vec<u8> {
    let mut b = FrameBuilder::new_v5(256, 128);
    b.generation(9).screen_key(0xDEAD_BEEF).background(0xFF01_0203);
    b.viewport(4.0, 2.0, 248.0, 124.0).content_scale(1.5, 1.5);
    b.camera(0.0, 0.0, 384.0, 192.0);
    let base: Vec<u8> = (1..=16u8).collect();
    b.upload_persistent_rgba8(11, 2, 2, &base);
    b.touch_texture(12);
    let pa: Vec<u8> = (0..48u32)
        .map(|i| (i as u8).wrapping_mul(3).wrapping_add(1))
        .collect();
    assert_eq!(b.upload_dirty_rgba8(11, 8, 4, 2, 1, 4, 3, &pa), 2);
    let pb: Vec<u8> = vec![
        200, 10, 20, 30, 210, 40, 50, 60, 220, 70, 80, 90, 230, 100, 110, 120,
    ];
    assert_eq!(b.upload_dirty_rgba8(11, 8, 4, 3, 2, 2, 2, &pb), 3);
    b.rect(RectInst::solid(0.0, 0.0, 10.0, 10.0, 0x80FF_0000));
    b.begin_layer(128, 0);
    b.rect(RectInst::solid(1.0, 1.0, 2.0, 2.0, 0xFF00_FF00));
    b.end_layer();
    b.text_style(TextStyle {
        font_id: 0,
        size_q: 384,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    });
    let (o, l) = b.push_text("ab😀漢");
    b.text_run(TextRun {
        box_: [4.0, 8.0, 0.0, 20.0],
        str_off: o,
        str_len: l,
        style_id: 0,
        color_argb: 0xFF11_2233,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    });
    let (oa, la) = b.push_text("かんじ");
    b.ruby(Ruby {
        run_index: 0,
        base_off: 0,
        base_len: 2,
        anno_off: oa,
        anno_len: la,
        size_permille: 500,
        pad: 0,
    });
    b.encode()
}

// ---------------------------------------------------------------------------
// 正向：round-trip 与语义
// ---------------------------------------------------------------------------

#[test]
fn v5_dirty_roundtrip() {
    let bytes = sample_v5();
    let f = Frame::decode(&bytes).expect("v5 必须解码");
    assert_eq!(f.layout, Layout::V5);
    assert_eq!(f.header.version, VERSION);
    assert_eq!(f.header.version, 5);
    assert_eq!(HEADER_SIZE, 144);
    assert_eq!(f.header.n_dirty, 2);
    assert_eq!(f.header.dirty_flags, 0);
    assert_eq!(f.header.reserved4, 0);
    assert!(f.has_dirty());
    assert_eq!(f.dirty_rect_count(), 2);

    // 头 128..144：n_dirty=2、dirty_flags=0、reserved4=0
    assert_eq!(rd32(&bytes, 128), 2);
    assert_eq!(rd32(&bytes, 132), 0);
    assert_eq!(rd64(&bytes, 136), 0);

    let d0 = DirtyRect::new(2, 2, 1, 4, 3);
    let d1 = DirtyRect::new(3, 3, 2, 2, 2);
    assert_eq!(f.dirty(0), d0);
    assert_eq!(f.dirty(1), d1);
    assert_eq!(f.dirty_for_upload(2), Some(d0));
    assert_eq!(f.dirty_for_upload(3), Some(d1));
    assert_eq!(f.dirty_for_upload(0), None);
    assert_eq!(f.dirty_for_upload(1), None);
    assert_eq!(f.dirty_for_upload(4), None);

    // 脏上传 meta：w/h 记目标纹理全尺寸，data_len = 补丁尺寸 * 4
    let u2 = f.upload(2);
    assert_eq!(u2.id, 11);
    assert_eq!((u2.w, u2.h), (8, 4));
    assert_eq!(u2.format, AtlasFormat::Rgba8);
    assert_eq!(u2.flags, upload_flags::PERSISTENT | upload_flags::DIRTY);
    assert_eq!(u2.data_len, 48);
    let pa: Vec<u8> = (0..48u32)
        .map(|i| (i as u8).wrapping_mul(3).wrapping_add(1))
        .collect();
    assert_eq!(f.upload_pixels(&u2), &pa[..]);

    let u3 = f.upload(3);
    assert_eq!((u3.id, u3.w, u3.h, u3.data_len), (11, 8, 4, 16));
    assert_eq!(u3.flags, upload_flags::PERSISTENT | upload_flags::DIRTY);
    let pb: [u8; 16] = [
        200, 10, 20, 30, 210, 40, 50, 60, 220, 70, 80, 90, 230, 100, 110, 120,
    ];
    assert_eq!(f.upload_pixels(&u3), &pb[..]);

    // 其余段与 v4 一等公民不受影响
    assert_eq!(f.upload_count(), 4);
    assert_eq!(f.quad_count(), 0);
    assert_eq!(f.rect_count(), 2);
    assert_eq!(f.cmd_count(), 5, "2 draw + push + pop + 1 TEXT");
    assert_eq!(f.text_style_count(), 1);
    assert_eq!(f.text_run_count(), 1);
    assert_eq!(f.ruby_count(), 1);
    assert_eq!(f.text_string(f.text_run(0)), "ab😀漢");
    assert_eq!(f.header.generation, 9);
    assert_eq!(f.header.viewport_w, 248.0);
    assert_eq!(f.header.content_scale_x, 1.5);

    // 段偏移：头 144 起算；脏段在全部 v4 段（含文本四段）之后、帧尾
    let o = offsets(&bytes);
    assert_eq!(o.uploads, HEADER_SIZE);
    assert_eq!(o.upload_data, HEADER_SIZE + 4 * UPLOAD_META_SIZE);
    assert_eq!(o.quads, o.upload_data + f.header.upload_bytes as usize);
    assert_eq!(o.rects, o.quads);
    assert_eq!(o.gradients, o.rects + 2 * RECT_INST_SIZE);
    assert_eq!(o.specs, o.gradients);
    assert_eq!(o.cmds, o.specs);
    assert_eq!(o.styles, o.cmds + 5 * CMD_SIZE);
    assert_eq!(o.runs, o.styles + TEXT_STYLE_SIZE);
    assert_eq!(o.strings, o.runs + TEXT_RUN_SIZE);
    assert_eq!(o.rubies, o.strings + f.text_string_bytes());
    assert_eq!(o.dirty, o.rubies + RUBY_SIZE);
    assert_eq!(o.end, bytes.len());
    assert_eq!(o.dirty + 2 * DIRTY_RECT_SIZE, bytes.len());
    // 脏段首条字节 = 小端 (upload_index=2, x=2, y=1, w=4, h=3, flags=0, pad=0)
    assert_eq!(rd32(&bytes, o.dirty), 2);
    assert_eq!(rd16(&bytes, o.dirty + 4), 2);
    assert_eq!(rd16(&bytes, o.dirty + 6), 1);
    assert_eq!(rd16(&bytes, o.dirty + 8), 4);
    assert_eq!(rd16(&bytes, o.dirty + 10), 3);
    assert_eq!(rd16(&bytes, o.dirty + 12), 0);
    assert_eq!(rd16(&bytes, o.dirty + 14), 0);
}

#[test]
fn v5_empty_dirty_equals_v4_semantics() {
    let v4 = twin(false);
    let v5 = twin(true);
    assert_eq!(rd16(&v4, 4), VERSION_V4);
    assert_eq!(rd16(&v5, 4), VERSION);
    assert_eq!(v5.len(), v4.len() + 16, "v5 空脏段 = v4 + 16 B 尾头");
    assert_eq!(&v5[0..4], &v4[0..4]);
    assert_eq!(
        &v5[6..HEADER_SIZE_V4],
        &v4[6..HEADER_SIZE_V4],
        "除 version 字外前 128 B 与 v4 逐字节相同"
    );
    assert_eq!(
        &v5[HEADER_SIZE_V4..HEADER_SIZE],
        &[0u8; 16],
        "n_dirty/dirty_flags/reserved4 全 0"
    );
    assert_eq!(
        &v5[HEADER_SIZE..],
        &v4[HEADER_SIZE_V4..],
        "除头尾外全部段字节逐字节相同"
    );

    let f4 = Frame::decode(&v4).expect("v4 兼容读");
    let f5 = Frame::decode(&v5).expect("v5 空脏段解码");
    assert_eq!(f4.layout, Layout::V4);
    assert_eq!(f5.layout, Layout::V5);
    assert!(!f4.has_dirty());
    assert!(f5.has_dirty());
    assert_eq!(f4.dirty_rect_count(), 0);
    assert_eq!(f5.dirty_rect_count(), 0);
    assert_eq!(f5.header.n_dirty, 0);
    assert_eq!(f5.header.dirty_flags, 0);
    assert_eq!(f5.header.reserved4, 0);
    assert_eq!(f4.upload_count(), f5.upload_count());
    assert_eq!(f4.rect_count(), f5.rect_count());
    assert_eq!(f4.cmd_count(), f5.cmd_count());
    assert_eq!(f4.text_run_count(), f5.text_run_count());
    assert_eq!(f5.text_string(f5.text_run(0)), "Hi");
    assert_eq!(
        f5.upload_pixels(&f5.upload(0)),
        f4.upload_pixels(&f4.upload(0))
    );
    assert_eq!(f5.dirty_for_upload(0), None);
    assert_eq!(f5.header.generation, 3);
    assert_eq!(f5.header.viewport_w, 184.0);
    assert_eq!(f5.header.content_scale_x, 2.0);
}

#[test]
fn v5_adjacent_merge_hint_is_not_merged() {
    let mut bytes = two_adjacent_patches();
    let o = offsets(&bytes);
    wr16(&mut bytes, o.dirty + 12, dirty_flags::MERGE_ADJACENT);
    wr16(
        &mut bytes,
        o.dirty + DIRTY_RECT_SIZE + 12,
        dirty_flags::MERGE_ADJACENT,
    );
    let f = Frame::decode(&bytes).expect("MERGE_ADJACENT 提示位合法");
    assert_eq!(f.dirty_rect_count(), 2, "协议层不合并相邻矩形");
    assert_eq!(
        f.dirty(0),
        DirtyRect::new(0, 0, 0, 2, 2).with_flags(dirty_flags::MERGE_ADJACENT)
    );
    assert_eq!(
        f.dirty(1),
        DirtyRect::new(1, 2, 0, 2, 2).with_flags(dirty_flags::MERGE_ADJACENT)
    );
    assert_eq!(f.upload(0).flags, upload_flags::PERSISTENT | upload_flags::DIRTY);

    // 模拟渲染侧按段序 patch 到一张 8x2 纹理：两块补丁相邻且各自落在正确坐标
    let mut tex = vec![0u8; 8 * 2 * 4];
    for i in 0..f.dirty_rect_count() {
        let r = f.dirty(i);
        let u = f.upload(r.upload_index as usize);
        let px = f.upload_pixels(&u);
        let stride = 8 * 4;
        for row in 0..r.h as usize {
            let dst = (r.y as usize + row) * stride + r.x as usize * 4;
            let src = row * r.w as usize * 4;
            tex[dst..dst + r.w as usize * 4].copy_from_slice(&px[src..src + r.w as usize * 4]);
        }
    }
    assert_eq!(&tex[0..8], &[1u8; 8]);
    assert_eq!(&tex[8..16], &[2u8; 8]);
    assert_eq!(&tex[16..32], &[0u8; 16]);
    assert_eq!(&tex[32..40], &[1u8; 8]);
    assert_eq!(&tex[40..48], &[2u8; 8]);
    assert_eq!(&tex[48..64], &[0u8; 16]);
}

#[test]
fn v5_overlapping_patches_same_texture_apply_in_segment_order() {
    let mut b = FrameBuilder::new_v5(4, 4);
    let p0 = vec![10u8; 4 * 4 * 4];
    let p1 = vec![20u8; 2 * 2 * 4];
    let p2 = vec![30u8; 2 * 2 * 4];
    assert_eq!(b.upload_dirty_rgba8(77, 4, 4, 0, 0, 4, 4, &p0), 0);
    assert_eq!(b.upload_dirty_rgba8(77, 4, 4, 0, 0, 2, 2, &p1), 1);
    assert_eq!(b.upload_dirty_rgba8(77, 4, 4, 1, 1, 2, 2, &p2), 2);
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("同纹理多条补丁必须合法");
    assert_eq!(f.upload_count(), 3);
    assert_eq!(f.dirty_rect_count(), 3);
    for i in 0..3 {
        assert_eq!(f.upload(i).id, 77);
        assert_eq!((f.upload(i).w, f.upload(i).h), (4, 4));
        assert_eq!(f.dirty(i).upload_index, i as u32);
        assert_eq!(f.dirty(i).flags, 0);
    }
    assert_eq!(f.dirty(0), DirtyRect::new(0, 0, 0, 4, 4));
    assert_eq!(f.dirty(1), DirtyRect::new(1, 0, 0, 2, 2));
    assert_eq!(f.dirty(2), DirtyRect::new(2, 1, 1, 2, 2));

    // 按段序（upload_index 递增）依次 patch：p0 → p1 → p2，后者覆盖前者
    let mut tex = vec![0u8; 4 * 4 * 4];
    for i in 0..3 {
        let r = f.dirty(i);
        let u = f.upload(r.upload_index as usize);
        let px = f.upload_pixels(&u);
        assert_eq!(u.data_len as usize, r.w as usize * r.h as usize * 4);
        for row in 0..r.h as usize {
            let dst = ((r.y as usize + row) * 4 + r.x as usize) * 4;
            let src = row * r.w as usize * 4;
            tex[dst..dst + r.w as usize * 4].copy_from_slice(&px[src..src + r.w as usize * 4]);
        }
    }
    let px_at = |x: usize, y: usize| -> [u8; 4] {
        let i = (y * 4 + x) * 4;
        [tex[i], tex[i + 1], tex[i + 2], tex[i + 3]]
    };
    assert_eq!(px_at(0, 0), [20; 4], "p1 覆盖 p0");
    assert_eq!(px_at(1, 0), [20; 4]);
    assert_eq!(px_at(0, 1), [20; 4]);
    assert_eq!(px_at(1, 1), [30; 4], "p2 最后生效，覆盖 p0 与 p1");
    assert_eq!(px_at(2, 2), [30; 4]);
    assert_eq!(px_at(3, 3), [10; 4], "仅 p0 覆盖的角落保持基值");
}

#[test]
fn v4_compat_and_version_gates() {
    assert_eq!(VERSION, 5);
    assert_eq!(VERSION_V4, 4);
    assert_eq!(HEADER_SIZE, 144);
    assert_eq!(HEADER_SIZE_V4, 128);
    assert_eq!(DIRTY_RECT_SIZE, 16);
    assert_eq!(MAX_DIRTY_RECTS, 4096);
    assert_eq!(Layout::of(5).unwrap(), Layout::V5);
    assert_eq!(Layout::of(4).unwrap(), Layout::V4);
    for v in [0u16, 1, 2, 3, 6, 7, 0xFFFF] {
        assert!(matches!(Layout::of(v), Err(FrameError::VersionMismatch(x)) if x == v));
    }

    // 旧版 v4-only 解码器（只接 version == 4）遇 v5 字节：VersionMismatch(5)，不混版双栈
    fn v4_only_gate(version: u16) -> Result<(), FrameError> {
        if version == VERSION_V4 {
            Ok(())
        } else {
            Err(FrameError::VersionMismatch(version))
        }
    }
    let v4 = twin(false);
    let v5 = twin(true);
    assert_eq!(v4_only_gate(rd16(&v4, 4)), Ok(()));
    assert!(matches!(
        v4_only_gate(rd16(&v5, 4)),
        Err(FrameError::VersionMismatch(5))
    ));

    let f4 = Frame::decode(&v4).expect("v4 兼容读");
    assert_eq!(f4.layout, Layout::V4);
    assert!(!f4.has_dirty());
    assert_eq!(f4.dirty_rect_count(), 0);
    assert_eq!(f4.dirty_for_upload(0), None);
    let f5 = Frame::decode(&v5).expect("v5 解码");
    assert_eq!(f5.layout, Layout::V5);
    assert_eq!(f5.header.version, 5);

    // v1..v3 一律拒绝
    for v in 1u16..=3 {
        let mut bad = v4.clone();
        wr16(&mut bad, 4, v);
        assert!(matches!(Frame::decode(&bad), Err(FrameError::VersionMismatch(x)) if x == v));
    }
}

// ---------------------------------------------------------------------------
// 拒绝用例（fail-closed：Err、不 panic、不做病态分配）
// ---------------------------------------------------------------------------

#[test]
fn v5_rejects_unknown_versions() {
    for v in [0u16, 1, 2, 3, 6, 7, 0xFFFF] {
        let mut b = minimal_v5();
        wr16(&mut b, 4, v);
        assert!(
            matches!(Frame::decode(&b), Err(FrameError::VersionMismatch(x)) if x == v),
            "version={v} 必须 VersionMismatch"
        );
    }
}

#[test]
fn v5_rejects_truncation() {
    let b = minimal_v5();
    assert!(matches!(Frame::decode(&b[..10]), Err(FrameError::TooShort(10))));
    assert!(matches!(
        Frame::decode(&b[..HEADER_SIZE - 1]),
        Err(FrameError::TooShort(n)) if n == HEADER_SIZE - 1
    ));
    assert!(matches!(
        Frame::decode(&b[..HEADER_SIZE]),
        Err(FrameError::Overflow("uploads"))
    ));
    assert!(matches!(
        Frame::decode(&b[..b.len() - 1]),
        Err(FrameError::Overflow("dirty"))
    ));
    assert!(matches!(
        Frame::decode(&b[..b.len() - 8]),
        Err(FrameError::Overflow("dirty"))
    ));
}

#[test]
fn v5_rejects_count_length_and_trailing_bytes() {
    let base = minimal_v5();
    let o = offsets(&base);

    // n_dirty = 2 但只有 1 条矩形
    let mut b = base.clone();
    wr32(&mut b, 128, 2);
    assert!(matches!(Frame::decode(&b), Err(FrameError::Overflow("dirty"))));

    // n_dirty = 0 但脏段字节还在
    let mut b = base.clone();
    wr32(&mut b, 128, 0);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::TrailingBytes { at, extra: 16 }) if at == o.dirty
    ));

    // 帧尾多出未归属字节
    let mut b = base.clone();
    let at = b.len();
    b.extend_from_slice(&[0, 0, 0]);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::TrailingBytes { at: x, extra: 3 }) if x == at
    ));

    // upload_bytes 少 1 ⇒ 段错位、尾余 1 字节
    let mut b = base.clone();
    let ub = rd32(&b, 72);
    wr32(&mut b, 72, ub - 1);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::TrailingBytes { extra: 1, .. })
    ));

    // upload_bytes 多 1 ⇒ 脏段读出界
    let mut b = base.clone();
    wr32(&mut b, 72, ub + 1);
    assert!(matches!(Frame::decode(&b), Err(FrameError::Overflow("dirty"))));

    // 上传 data_off 越界
    let mut b = base.clone();
    wr32(&mut b, o.uploads + 16, 0xFFFF_FF00);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::UploadOutOfRange { id: 7, off: 0xFFFF_FF00, len: 64, total: 64 })
    ));

    // 上传计数病态
    let mut b = base.clone();
    wr32(&mut b, 52, 1000);
    assert!(matches!(Frame::decode(&b), Err(FrameError::Overflow("uploads"))));

    // data_len 字段（@20）被改成 0 ⇒ 上传与脏矩形尺寸不一致（脏段校验报，而不是崩溃）
    let mut b = base.clone();
    wr32(&mut b, o.uploads + 20, 0);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtySizeMismatch { expect: 64, got: 0, .. })
    ));
}

#[test]
fn v5_rejects_dirty_count_over_limit() {
    for count in [MAX_DIRTY_RECTS + 1, u32::MAX] {
        let mut b = minimal_v5();
        wr32(&mut b, 128, count);
        assert!(matches!(
            Frame::decode(&b),
            Err(FrameError::DirtyTooMany { count: c, max }) if c == count && max == MAX_DIRTY_RECTS
        ));
    }
}

#[test]
fn v5_rejects_dirty_out_of_range() {
    let base = minimal_v5();
    let dirty = offsets(&base).dirty;

    // upload_index 越界
    let mut b = base.clone();
    wr32(&mut b, dirty, 1);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyOutOfRange { index: 0, upload_index: 1, n_uploads: 1 })
    ));

    // x + w > 目标纹理宽
    let mut b = base.clone();
    wr16(&mut b, dirty + 4, 13);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyOutOfRange { index: 0, upload_index: 0, n_uploads: 1 })
    ));

    // y + h > 目标纹理高
    let mut b = base.clone();
    wr16(&mut b, dirty + 6, 13);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyOutOfRange { index: 0, upload_index: 0, n_uploads: 1 })
    ));

    // 边界正好贴合（x+w == W，y+h == H）必须放过
    let mut b = base.clone();
    wr16(&mut b, dirty + 4, 12);
    wr16(&mut b, dirty + 6, 12);
    let f = Frame::decode(&b).expect("x+w==W 且 y+h==H 合法");
    assert_eq!((f.dirty(0).x, f.dirty(0).y), (12, 12));
}

#[test]
fn v5_rejects_dirty_size_mismatch() {
    let base = minimal_v5();
    let o = offsets(&base);
    let dirty = o.dirty;

    // rect w=3 ⇒ expect 3*4*4=48 ≠ data_len 64
    let mut b = base.clone();
    wr16(&mut b, dirty + 8, 3);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtySizeMismatch { index: 0, upload_index: 0, expect: 48, got: 64 })
    ));

    // rect h=0 ⇒ expect 0
    let mut b = base.clone();
    wr16(&mut b, dirty + 10, 0);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtySizeMismatch { index: 0, upload_index: 0, expect: 0, got: 64 })
    ));

    // rect w=0 ⇒ expect 0
    let mut b = base.clone();
    wr16(&mut b, dirty + 8, 0);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtySizeMismatch { index: 0, upload_index: 0, expect: 0, got: 64 })
    ));

    // 上传 data_len 改小到 60（在 upload_data 段内，不触发 UploadOutOfRange）
    let mut b = base.clone();
    wr32(&mut b, o.uploads + 20, 60);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtySizeMismatch { index: 0, upload_index: 0, expect: 64, got: 60 })
    ));
}

#[test]
fn v5_rejects_dirty_upload_flags_and_format() {
    let base = minimal_v5();
    let meta = offsets(&base).uploads;

    // DIRTY 但缺 PERSISTENT
    let mut b = base.clone();
    b[meta + 13] = upload_flags::DIRTY;
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyUploadFlags {
            upload_index: 0,
            flags: 2,
            format: AtlasFormat::Rgba8
        })
    ));

    // 全尺寸合法上传但只有 PERSISTENT（无 DIRTY），被脏矩形引用
    let mut b = base.clone();
    wr16(&mut b, meta + 8, 4);
    wr16(&mut b, meta + 10, 4);
    b[meta + 13] = upload_flags::PERSISTENT;
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyUploadFlags {
            upload_index: 0,
            flags: 1,
            format: AtlasFormat::Rgba8
        })
    ));

    // flags = 0，仍被脏矩形引用
    let mut b = base.clone();
    wr16(&mut b, meta + 8, 4);
    wr16(&mut b, meta + 10, 4);
    b[meta + 13] = 0;
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyUploadFlags {
            upload_index: 0,
            flags: 0,
            format: AtlasFormat::Rgba8
        })
    ));

    // 格式 R8 / Msdf 即使带 PERSISTENT | DIRTY 也拒绝
    let mut b = base.clone();
    b[meta + 12] = 1;
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyUploadFlags {
            upload_index: 0,
            flags: 3,
            format: AtlasFormat::R8
        })
    ));
    let mut b = base.clone();
    b[meta + 12] = 2;
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyUploadFlags {
            upload_index: 0,
            flags: 3,
            format: AtlasFormat::Msdf
        })
    ));

    // 非法格式枚举值
    let mut b = base.clone();
    b[meta + 12] = 9;
    assert!(matches!(Frame::decode(&b), Err(FrameError::BadFormat(9))));
}

#[test]
fn v5_rejects_dirty_rect_flags_pad_and_duplicates() {
    let base = minimal_v5();
    let dirty = offsets(&base).dirty;

    let mut b = base.clone();
    wr16(&mut b, dirty + 12, 0x0002);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyRectFlags { index: 0, flags: 2 })
    ));

    let mut b = base.clone();
    wr16(&mut b, dirty + 12, 0x8000);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyRectFlags { index: 0, flags: 0x8000 })
    ));

    let mut b = base.clone();
    wr16(&mut b, dirty + 12, 0xFFFF);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyRectFlags { index: 0, flags: 0xFFFF })
    ));

    let mut b = base.clone();
    wr16(&mut b, dirty + 14, 1);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyPaddingNonZero { index: 0, pad: 1 })
    ));

    // bit0 是唯一定义位，必须放过
    let mut b = base.clone();
    wr16(&mut b, dirty + 12, dirty_flags::MERGE_ADJACENT);
    let f = Frame::decode(&b).expect("MERGE_ADJACENT 合法");
    assert_eq!(f.dirty(0).flags, dirty_flags::MERGE_ADJACENT);

    // 两条脏矩形指向同一 upload_index
    let mut b = two_adjacent_patches();
    let o = offsets(&b);
    wr32(&mut b, o.dirty + DIRTY_RECT_SIZE, 0);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyDuplicate { index: 1, upload_index: 0 })
    ));
}

#[test]
fn v5_rejects_unpaired_upload_and_reserved_header() {
    // 两条脏上传只留一条脏矩形 ⇒ 第二条未配对
    let mut b = two_adjacent_patches();
    let o = offsets(&b);
    wr32(&mut b, 128, 1);
    b.truncate(b.len() - DIRTY_RECT_SIZE);
    assert_eq!(b.len(), o.dirty + DIRTY_RECT_SIZE);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyUnpaired { upload_index: 1 })
    ));

    // 头保留位非 0
    let mut b = minimal_v5();
    wr32(&mut b, 132, 1);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyHeaderReserved { dirty_flags: 1, reserved4: 0 })
    ));
    let mut b = minimal_v5();
    wr64(&mut b, 136, 1);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyHeaderReserved { dirty_flags: 0, reserved4: 1 })
    ));
    let mut b = minimal_v5();
    wr32(&mut b, 132, u32::MAX);
    assert!(matches!(
        Frame::decode(&b),
        Err(FrameError::DirtyHeaderReserved { dirty_flags: 0xFFFF_FFFF, reserved4: 0 })
    ));
}

#[test]
fn v5_non_dirty_upload_size_still_checked() {
    // v5 帧里的普通（非 DIRTY）上传仍按全尺寸 w*h*bpp 对账
    let mut b = FrameBuilder::new_v5(8, 8);
    b.upload_r8(1, 4, 4, &[0u8; 16]);
    let mut bytes = b.encode();
    let o = offsets(&bytes);
    wr16(&mut bytes, o.uploads + 8, 5);
    assert!(matches!(
        Frame::decode(&bytes),
        Err(FrameError::UploadSizeMismatch { id: 1, w: 5, h: 4, len: 16, .. })
    ));
}

#[test]
fn v5_cmd_and_text_validation_still_fail_closed() {
    let v5 = twin(true);
    let o = offsets(&v5);

    // 未知命令操作码
    let mut bad = v5.clone();
    bad[o.cmds] = 9;
    assert!(matches!(Frame::decode(&bad), Err(FrameError::UnknownCmdOp(9))));

    // 文本样式 size_q = 0
    let mut bad = v5.clone();
    wr16(&mut bad, o.styles + 4, 0);
    assert!(matches!(
        Frame::decode(&bad),
        Err(FrameError::TextSizeZero { style: 0 })
    ));

    // 字节尾部追加垃圾 → TrailingBytes（v5 严格长度）
    let mut bad = v5.clone();
    bad.push(0);
    assert!(matches!(
        Frame::decode(&bad),
        Err(FrameError::TrailingBytes { extra: 1, .. })
    ));

    // 段偏移动作系数一致性（确保 offsets helper 本身正确）
    assert_eq!(o.quads, o.upload_data + rd32(&v5, 72) as usize);
    assert_eq!(o.end, v5.len());
    assert_eq!(o.end, o.dirty);
}
