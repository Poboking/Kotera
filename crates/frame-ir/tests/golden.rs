//! FrameIR v4 跨语言金标（Rust 侧）。V4_HEX 与 Kotlin
//! `render-ir/src/jvmTest/.../GoldenFrameTest.kt::V4_HEX` 是同一串字节。
//!
//! v4 = v3 段序 - glyphs 段 + 60 B 文本 run（尾部 20 B clip）；version=4 是唯一可解版本。
use frame_ir::{
    cmd_op, group_flags, quad_flags, text_run_flags, Clip, Frame, FrameBuilder, FrameError, Layout,
    QuadInst, RectInst, Ruby, TextRun, TextStyle,
};

/// v4 冻结帧（896 B）：2 上传 + 1 quad + 2 rect + 8 命令 + 2 样式 + 3 run + 1 ruby。
const V4_HEX: &str = "57475246040000002c0000000000000078563412000000008000000040000000302010ff0000000000000000000060430000e04203000000000000000100000002000000000000000c000000000000000000000003000000020000002800000000000041000080400000e042000060420000004000000040080000000100000007000000000000000200020001000000000000000400000001efcdab000000000200010000010000040000000800000001efcdab0000000000000000000100000c000000000000000080ff01010203040506070801efcdab000000000000803f00000040000040400000804000000000000000000000803f0000803fffffffff05000100000000000000000000000000000000000000000000000000000000000000000000002041000020410000ff800000000000000000000000000000000000000000000000000000000000000000000000000000804000008040000000410000004100ff00ff000000000000000000000000000000000000000000000000000000000000000000000000010000000000000000000000000000000200000000000000000000000000000003018000070000000000000000000000020000000100000000000000000000000400000000000000000000000000000005000000000000000000000000000000050000000100000000000000000000000500000002000000000000000000000000000000800190010000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000000000000002bc0200000000000000000000000000000000000000000000000000010000000000000203000000000000000000000000000000000000000000000000804000000041000000000000a041000000001000000000000000332211ff00000000000000000000000000000000000000000000000000000000000000410000c0410000c8420000a041100000000600000000000000665544ff0000000000000000000000410000c0410000d842000030420000c04000000041000020420000a0420000a041160000000900000001000000998877ff0000000000000000000000000000000000000000000000000000000048656c6c6f20e4b896e7958cf09f9880e6bca2e5ad97e7b8a6e69bb8e3818de3818be38293e381980100000000000000060000001f00000009000000f4010000";

fn canonical_v4() -> Vec<u8> {
    let mut b = FrameBuilder::new(128, 64);
    b.generation(44).screen_key(0x1234_5678).background(0xFF10_2030);
    b.viewport(8.0, 4.0, 112.0, 56.0).content_scale(2.0, 2.0);
    b.camera(0.0, 0.0, 224.0, 112.0);
    b.upload_r8(7, 2, 2, &[0, 128, 255, 1]);
    b.upload_persistent_rgba8(0xABCD_EF01, 2, 1, &[1, 2, 3, 4, 5, 6, 7, 8]);
    b.touch_texture(0xABCD_EF01);
    b.quad(QuadInst {
        id: 0xABCD_EF01,
        dx: 1.0,
        dy: 2.0,
        dw: 3.0,
        dh: 4.0,
        u0: 0.0,
        v0: 0.0,
        u1: 1.0,
        v1: 1.0,
        color: 0xFFFF_FFFF,
        z: 5,
        flags: quad_flags::TEX_STANDALONE,
        blend: 0,
        clip: Clip::NONE,
    });
    b.rect(RectInst::solid(0.0, 0.0, 10.0, 10.0, 0x80FF_0000));
    b.begin_layer_id(128, group_flags::ADDITIVE, 7);
    let mut r = RectInst::solid(4.0, 4.0, 8.0, 8.0, 0xFF00_FF00);
    r.z = 0;
    b.rect(r);
    b.end_layer();

    let normal = TextStyle {
        font_id: 0,
        size_q: 384,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    };
    let effect = TextStyle {
        font_id: 0,
        size_q: 512,
        weight: 700,
        wrap: 1,
        outline_px: 2,
        glow_px: 3,
        ..TextStyle::default()
    };
    b.text_style(normal);
    b.text_style(effect);

    let (o0, l0) = b.push_text("Hello 世界😀");
    b.text_run(TextRun {
        box_: [4.0, 8.0, 0.0, 20.0],
        str_off: o0,
        str_len: l0,
        style_id: 0,
        color_argb: 0xFF11_2233,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    });
    let (o1, l1) = b.push_text("漢字");
    b.text_run(TextRun {
        box_: [8.0, 24.0, 100.0, 20.0],
        str_off: o1,
        str_len: l1,
        style_id: 0,
        color_argb: 0xFF44_5566,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Clip::new(8.0, 24.0, 108.0, 44.0, 6.0),
    });
    let (o2, l2) = b.push_text("縦書き");
    b.text_run(TextRun {
        box_: [8.0, 40.0, 80.0, 20.0],
        str_off: o2,
        str_len: l2,
        style_id: 1,
        color_argb: 0xFF77_8899,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    });
    let (oa, la) = b.push_text("かんじ");
    b.ruby(Ruby {
        run_index: 1,
        base_off: 0,
        base_len: 6,
        anno_off: oa,
        anno_len: la,
        size_permille: 500,
        pad: 0,
    });
    b.encode()
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn unhex(s: &str) -> Vec<u8> {
    (0..s.len() / 2)
        .map(|i| u8::from_str_radix(&s[i * 2..i * 2 + 2], 16).expect("hex"))
        .collect()
}

#[test]
fn v4_bytes_are_byte_identical() {
    let bytes = canonical_v4();
    assert_eq!(bytes.len(), 896, "v4 帧长");
    assert_eq!(hex(&bytes), V4_HEX, "v4 逐字节（Kotlin 侧同值）");
}

#[test]
fn v4_frame_decodes_all_sections() {
    let bytes = unhex(V4_HEX);
    let f = Frame::decode(&bytes).expect("v4 必须解码");
    assert_eq!(f.layout, Layout::V4);
    assert_eq!(f.header.version, 4);
    assert_eq!(f.header.viewport_x, 8.0);
    assert_eq!(f.header.content_scale_x, 2.0);
    assert_eq!(f.header.device_size(), (224, 112));
    assert_eq!(f.glyph_count(), 0);
    assert_eq!(f.quad_count(), 1);
    assert_eq!(f.rect_count(), 2);
    assert_eq!(f.cmd_count(), 8, "2 draw + push/push/draw/pop + 3 TEXT");
    assert_eq!(f.text_style_count(), 2);
    assert_eq!(f.text_run_count(), 3);
    assert_eq!(f.ruby_count(), 1);
    assert_eq!(f.text_string_bytes(), 40);

    let r1 = f.text_run(1);
    assert_eq!(f.text_string(r1), "漢字");
    assert_eq!(r1.clip, Clip::new(8.0, 24.0, 108.0, 44.0, 6.0));
    assert_eq!(f.text_run(0).clip, Clip::NONE);
    assert_eq!(f.text_style(1).outline_px, 2, "效果字段保留在合同里");
    assert_eq!(f.quad(0).clip, Clip::NONE);
    assert_eq!(f.cmd(2).opacity, 128);
    assert_eq!(f.cmd(2).flags, group_flags::ADDITIVE);
}

#[test]
fn v4_rejects_legacy_versions() {
    let bytes = unhex(V4_HEX);
    for v in 1u16..=3 {
        let mut bad = bytes.clone();
        bad[4..6].copy_from_slice(&v.to_le_bytes());
        assert!(matches!(Frame::decode(&bad), Err(FrameError::VersionMismatch(_))));
    }
}

#[test]
fn v4_rejects_nonzero_glyph_section() {
    let mut bytes = unhex(V4_HEX);
    bytes[56..60].copy_from_slice(&1u32.to_le_bytes());
    assert!(matches!(
        Frame::decode(&bytes),
        Err(FrameError::GlyphSectionForbidden { n_glyphs: 1 })
    ));
}

#[test]
fn v4_rejects_glyph_command() {
    let original = unhex(V4_HEX);
    let f = Frame::decode(&original).unwrap();
    let cmds_at = 128
        + f.upload_count() * 24
        + f.header.upload_bytes as usize
        + f.quad_count() * 72
        + f.rect_count() * 56
        + f.header.n_gradients as usize * 8
        + f.spec_count() * 24;
    let mut bytes = original;
    bytes[cmds_at] = cmd_op::GLYPH;
    assert!(matches!(Frame::decode(&bytes), Err(FrameError::GlyphCmdForbidden { .. })));
}

#[test]
fn v4_rejects_zero_size_style_and_bad_utf8() {
    let original = unhex(V4_HEX);
    let f = Frame::decode(&original).unwrap();
    let cmds_at = 128
        + f.upload_count() * 24
        + f.header.upload_bytes as usize
        + f.quad_count() * 72
        + f.rect_count() * 56
        + f.header.n_gradients as usize * 8
        + f.spec_count() * 24;
    let runs_at = cmds_at + f.cmd_count() * 16 + f.text_style_count() * 64;
    let styles_at = cmds_at + f.cmd_count() * 16;
    let bad_len = f.text_run(0).str_len - 1;

    let mut zero = original.clone();
    zero[styles_at + 4..styles_at + 6].copy_from_slice(&0u16.to_le_bytes());
    assert!(matches!(
        Frame::decode(&zero),
        Err(FrameError::TextSizeZero { style: 0 })
    ));

    let mut cut = original;
    cut[runs_at + 20..runs_at + 24].copy_from_slice(&bad_len.to_le_bytes());
    assert!(matches!(Frame::decode(&cut), Err(FrameError::TextUtf8Boundary { .. })));
}

#[test]
fn v4_accepts_text_wrap_flag_and_clip() {
    let bytes = unhex(V4_HEX);
    let f = Frame::decode(&bytes).unwrap();
    assert_eq!(f.text_run(0).flags & text_run_flags::WRAP, 0, "预断行 run");
    assert_ne!(f.text_style(0).wrap, 0);
}

/// 反向证明：TEXT 命令的 run 下标越界必须 fail-closed，不允许读不存在的 run。
#[test]
fn v4_rejects_text_command_index_out_of_range() {
    let original = unhex(V4_HEX);
    let f = Frame::decode(&original).unwrap();
    let cmds_at = 128
        + f.upload_count() * 24
        + f.header.upload_bytes as usize
        + f.quad_count() * 72
        + f.rect_count() * 56
        + f.header.n_gradients as usize * 8
        + f.spec_count() * 24;
    // 命令序：QUAD RECT PUSH_GROUP RECT POP_GROUP TEXT(0..2)。第 6 条即首条 TEXT。
    let mut bytes = original;
    let text_cmd = 5;
    bytes[cmds_at + text_cmd * 16 + 4..cmds_at + text_cmd * 16 + 8]
        .copy_from_slice(&9u32.to_le_bytes());
    assert!(matches!(
        Frame::decode(&bytes),
        Err(FrameError::CmdOutOfRange { .. })
    ));
}
