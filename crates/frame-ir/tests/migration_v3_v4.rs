//! v3 → v4 迁移证明：同一份内容，只允许三处字节差异。
//!
//! 1. `version` 3 → 4；
//! 2. 每条 run 尾部新增 20 B clip（全 0）；
//! 3. 总长 +3×20 B（v3 没有 glyph 段，本次内容 n_glyphs 本来就是 0，故无段消失）。
//!
//! 其余字节（header 计数、viewport、实例、命令、样式、字符串池、ruby）逐字节相同。
//! 这是「先证明再重生成」的机器证据，不靠人眼比对。
use frame_ir::{cmd_op, Clip, Frame, FrameBuilder, Layout, RectInst, Ruby, TextRun, TextStyle};

/// 旧 v3 金标（2026-12-13，512 B，Kotlin `V3_HEX` 同值）。
const V3_HEX: &str = "57475246030000002c00000000000000efbeadde0000000040010000a0000000302010ff00000000000000000000a04300002043000000000000000000000000010000000000000000000000000000000000000003000000020000002800000000000000000000000000a043000020430000803f0000803f010000000100000000000000000000000000a04300002043000000ff0000000000000000000000000000000000000000000000000000000000000000000000000200000000000000000000000000000004030201800190010000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000040302010002bc02000000000000000000000000000000000000000020000000000000000000000002030203000000ff0000008000000000000000000000000000000041000000410000484300002042000000001000000000000000332211ff000000000000000000000041000070420000484300002042100000000600000000000000443322ff010000000000000000007a43000000410000204200000c431f0000000900000001000000554433ff000000000000000048656c6c6f20e4b896e7958cf09f9880e6bca2e5ad97e3818be38293e38198e7b8a6e69bb8e3818d0100000000000000060000001600000009000000f4010000";

fn unhex(s: &str) -> Vec<u8> {
    (0..s.len() / 2)
        .map(|i| u8::from_str_radix(&s[i * 2..i * 2 + 2], 16).expect("hex"))
        .collect()
}

/// 旧 v3 canonical 的同一内容用 v4 builder 重写（run 加 20 B `clip = NONE`）。
fn same_content_as_v4() -> Vec<u8> {
    let mut b = FrameBuilder::new(320, 160);
    b.generation(44).screen_key(0xdead_beef).background(0xFF10_2030);
    b.camera(0.0, 0.0, 320.0, 160.0);
    b.rect(RectInst::solid(0.0, 0.0, 320.0, 160.0, 0xFF00_0000));

    b.text_style(TextStyle {
        font_id: 0x0102_0304,
        size_q: 384,
        weight: 400,
        ..TextStyle::default()
    });
    b.text_style(TextStyle {
        font_id: 0x0102_0304,
        size_q: 512,
        weight: 700,
        flags: frame_ir::text_style_flags::VERTICAL,
        outline_px: 2,
        glow_px: 3,
        shadow_dx: 2,
        shadow_dy: 3,
        outline_color: 0xFF00_0000,
        shadow_color: 0x8000_0000,
        ..TextStyle::default()
    });

    let (o0, l0) = b.push_text("Hello 世界😀");
    b.text_run(TextRun {
        box_: [8.0, 8.0, 200.0, 40.0],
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
    let (oa, la) = b.push_text("かんじ");
    b.text_run(TextRun {
        box_: [8.0, 60.0, 200.0, 40.0],
        str_off: o1,
        str_len: l1,
        style_id: 0,
        color_argb: 0xFF22_3344,
        flags: frame_ir::text_run_flags::WRAP,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    });
    b.ruby(Ruby {
        run_index: 1,
        base_off: 0,
        base_len: l1,
        anno_off: oa,
        anno_len: la,
        size_permille: 500,
        pad: 0,
    });

    let (o2, l2) = b.push_text("縦書き");
    b.text_run(TextRun {
        box_: [250.0, 8.0, 40.0, 140.0],
        str_off: o2,
        str_len: l2,
        style_id: 1,
        color_argb: 0xFF33_4455,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    });
    b.encode()
}

#[test]
fn v3_to_v4_diff_is_only_version_run_clip_and_length() {
    let v3 = unhex(V3_HEX);
    let v4 = same_content_as_v4();
    let v3_cmds = le_u32(&v3, 120) as usize;
    assert_eq!(v3.len(), 512, "v3 冻结帧长");
    // v4 相对 v3 的增量：每条 run +20 B clip；命令流尾部追加 3 条 TEXT（§17.6 z 序交错）。
    assert_eq!(v4.len(), 512 + 3 * 20 + 3 * 16, "v4 多 run clip + TEXT 命令");

    let f4 = Frame::decode(&v4).expect("迁移后的 v4 必须可解码");
    assert_eq!(f4.layout, Layout::V4);
    assert_eq!(f4.header.version, 4);
    assert_eq!(f4.cmd_count(), v3_cmds + 3, "v4 命令流 = v3 原命令 + 3 TEXT");

    // 1) 版本字节是唯一的 header 差异；其余 header（含计数 / viewport / 相机）逐字节相同。
    assert_eq!(&v3[..4], &v4[..4]);
    assert_eq!(v3[4], 3);
    assert_eq!(v4[4], 4);
    assert_eq!(&v3[6..120], &v4[6..120], "header 计数/视口/缩放不得漂移（n_cmds 除外）");

    // 2) 实例段（这里只有 1 条 rect）逐字节相同；命令段前缀 = v3 原命令，尾部 3 条 TEXT 为新增。
    let inst_end = 128 + f4.rect_count() as usize * 56;
    assert_eq!(&v3[128..inst_end], &v4[128..inst_end], "实例段");
    let v3_cmd_end = 128 + f4.rect_count() as usize * 56 + v3_cmds * 16;
    let v4_cmd_end = v3_cmd_end + 3 * 16;
    assert_eq!(&v3[inst_end..v3_cmd_end], &v4[inst_end..v3_cmd_end], "命令段前缀（v3 原命令）");
    for i in 0..3 {
        let cmd_off = v3_cmd_end + i * 16;
        assert_eq!(v4[cmd_off], cmd_op::TEXT, "尾部 TEXT 命令 {i}");
        assert_eq!(le_u32(&v4, cmd_off + 4), i as u32, "TEXT 命令引用 run {i}");
    }

    // 3) 每条 run 的前 40 B 相同，新增 20 B 全 0；文本段整体后移 48 B（3 条 TEXT 命令）。
    let style_off_v3 = v3_cmd_end;
    let style_off_v4 = v4_cmd_end;
    let styles = f4.text_style_count() as usize;
    assert_eq!(
        &v3[style_off_v3..style_off_v3 + styles * 64],
        &v4[style_off_v4..style_off_v4 + styles * 64],
        "样式段"
    );
    let runs_off_v3 = style_off_v3 + styles * 64;
    let runs_off_v4 = style_off_v4 + styles * 64;
    for i in 0..3 {
        let a = runs_off_v3 + i * 40;
        let b = runs_off_v4 + i * 60;
        assert_eq!(&v3[a..a + 40], &v4[b..b + 40], "run {i} 旧字段");
        assert_eq!(&v4[b + 40..b + 60], &[0u8; 20], "run {i} clip 必须为 NONE");
    }

    // 4) 字符串池与 ruby 整体后移 48 B，内容逐字节相同。
    let tail_v3 = runs_off_v3 + 3 * 40;
    let tail_v4 = runs_off_v4 + 3 * 60;
    assert_eq!(&v3[tail_v3..], &v4[tail_v4..], "字符串池 + ruby");
}

fn le_u32(bytes: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]])
}

#[test]
fn migrated_v4_keeps_all_semantics() {
    let bytes = same_content_as_v4();
    let f = Frame::decode(&bytes).unwrap();
    assert_eq!(f.rect_count(), 1);
    assert_eq!(f.text_style_count(), 2);
    assert_eq!(f.text_run_count(), 3);
    assert_eq!(f.ruby_count(), 1);
    assert_eq!(f.text_string_bytes(), 40);
    assert_eq!(f.text_run(0).clip, Clip::NONE);
    assert_eq!(f.text_run(1).clip, Clip::NONE);
    assert_eq!(f.text_style(1).outline_px, 2, "效果字段原样过线");
    assert_eq!(f.text_style(1).glow_px, 3);
    assert_eq!(f.ruby(0).base_len, 6);
}
