//! bit1 文本 advances 可选尾段（CAP-51/54）编解码往返与缺省零字节口径。

use frame_ir::{Clip, Frame, FrameBuilder, TextRun, TextStyle};

fn one_run(builder: &mut FrameBuilder, text: &str) {
    let style = TextStyle {
        font_id: 0,
        size_q: 384,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    };
    builder.text_style(style);
    let (off, len) = builder.push_text(text);
    let run = TextRun {
        box_: [0.0, 0.0, 24.0, 20.0],
        str_off: off,
        str_len: len,
        style_id: 0,
        color_argb: 0xFF11_2233,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    };
    builder.text_run(run);
}

#[test]
fn text_advances_roundtrip_bit1() {
    let mut b = FrameBuilder::new(128, 64);
    one_run(&mut b, "AB");
    b.text_advances(0, &[12.0, 24.0]);
    let bytes = b.encode();
    // 头部 flags bit1 置位（@6 LE 低 16 位）；bit0 归另一 lane，本侧不置。
    assert_eq!(bytes[6] & 0x02, 0x02);

    let f = Frame::decode(&bytes).expect("带 advances 的帧必须解码");
    assert_eq!(f.text_run_count(), 1);
    assert_eq!(f.text_advances(0), Some(&[12.0f32, 24.0][..]));
    assert_eq!(f.text_advances(1), None, "未登记 run 必须返回 None");
}

#[test]
fn text_advances_empty_writes_no_flag_and_no_tail() {
    let mut b = FrameBuilder::new(128, 64);
    one_run(&mut b, "あ");
    let bytes = b.encode();
    // 无登记：flags bit1=0，且不追加任何尾段字节（老帧逐字节口径保持）。
    assert_eq!(bytes[6] & 0x02, 0x00);
    let f = Frame::decode(&bytes).expect("缺省帧必须解码");
    assert_eq!(f.text_advances(0), None);
}

#[test]
fn text_advances_rejects_run_index_out_of_range() {
    let mut b = FrameBuilder::new(128, 64);
    one_run(&mut b, "AB");
    b.text_advances(0, &[12.0, 24.0]);
    let mut bytes = b.encode();
    // 篡改尾段条目：run_index 改成越界 99（计数/数值保留），整帧必须 fail-closed 拒收。
    let tail = bytes.len();
    // 原尾段：pad(0) + u32 n=1 + u32 run_index + u32 count=2 + 2×f32。
    let run_index_off = tail - 4 - 4 - 2 * 4;
    bytes[run_index_off..run_index_off + 4].copy_from_slice(&99u32.to_le_bytes());
    assert!(matches!(
        Frame::decode(&bytes),
        Err(frame_ir::FrameError::TextAdvancesOutOfRange { run: 99, runs: 1 })
    ));
}
