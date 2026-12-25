//! bit0 颜色矩阵块与 bit1 文本 advances 尾段同帧共存往返（CAP-70M × CAP-51/54 合流口径）。
//!
//! 线序约定：基础段（含 dirty）→ bit0 颜色矩阵块 → bit1 text_advances 尾段；flags 两位独立按位或。

use frame_ir::{
    Clip, Frame, FrameBuilder, FrameError, QuadInst, TextRun, TextStyle, MATRIX_FLAG_BIT,
    MATRIX_INDEX_NONE,
};

const HEADER_FLAG_TEXT_ADVANCES: u16 = 1 << 1;

fn sample_quad(id: u64) -> QuadInst {
    QuadInst {
        id,
        dx: 1.0,
        dy: 2.0,
        dw: 32.0,
        dh: 16.0,
        u0: 0.0,
        v0: 0.0,
        u1: 1.0,
        v1: 1.0,
        color: 0xFFFF_FFFF,
        z: 0,
        flags: 0,
        blend: 0,
        clip: Clip::NONE,
    }
}

fn push_run(builder: &mut FrameBuilder, text: &str, style_id: u32) {
    let style = TextStyle {
        font_id: 0,
        size_q: 384,
        weight: 400,
        wrap: 1,
        ..TextStyle::default()
    };
    builder.text_style(style);
    let (off, len) = builder.push_text(text);
    builder.text_run(TextRun {
        box_: [0.0, 0.0, 24.0, 20.0],
        str_off: off,
        str_len: len,
        style_id,
        color_argb: 0xFF11_2233,
        flags: 0,
        pad: 0,
        pad2: 0,
        clip: Clip::NONE,
    });
}

fn non_identity_matrix() -> [f32; 20] {
    [
        0.0, 0.0, 1.0, 0.0, 0.0, // R <- B
        0.0, 1.0, 0.0, 0.0, 0.0, // G <- G
        1.0, 0.0, 0.0, 0.0, 0.0, // B <- R
        0.0, 0.0, 0.0, 1.0, 0.0, // A <- A
    ]
}

fn build_combo(with_matrix: bool, with_advances: bool) -> Vec<u8> {
    let mut b = FrameBuilder::new(128, 64);
    // 字符串长度取奇数（3+4=7 B），使基础段总长非 4 对齐，两个尾段的 pad 都非 0。
    push_run(&mut b, "ABC", 0);
    push_run(&mut b, "DEFG", 1);
    if with_matrix {
        let m = non_identity_matrix();
        let idx = b.add_color_matrix(&m).expect("matrix registered");
        b.quad_matrix(sample_quad(10), idx);
    } else {
        b.quad(sample_quad(10));
    }
    b.quad(sample_quad(11));
    if with_advances {
        b.text_advances(1, &[13.5, 27.0, 40.25, 8.0]);
    }
    let bytes = b.encode();
    assert_eq!(bytes.len(), b.total_size());
    bytes
}

#[test]
fn both_tails_coexist_and_decode_independently() {
    for (with_matrix, with_advances) in [(false, false), (true, false), (false, true), (true, true)] {
        let bytes = build_combo(with_matrix, with_advances);
        let flags = u16::from_le_bytes([bytes[6], bytes[7]]);
        let expected_flags = (if with_matrix { MATRIX_FLAG_BIT } else { 0 })
            | (if with_advances {
                HEADER_FLAG_TEXT_ADVANCES
            } else {
                0
            });
        assert_eq!(flags, expected_flags, "组合 ({with_matrix},{with_advances}) flags 必须精确");

        let f = Frame::decode(&bytes).expect("四种组合都必须解码成功");
        assert_eq!(f.text_run_count(), 2);
        if with_matrix {
            assert_eq!(f.color_matrix_count(), 1);
            assert_eq!(f.color_matrix(0), non_identity_matrix());
            assert_eq!(f.quad_matrix_index(0), 0);
            assert_eq!(f.quad_matrix_index(1), MATRIX_INDEX_NONE);
        } else {
            assert_eq!(f.color_matrix_count(), 0);
            assert_eq!(f.quad_matrix_index(0), MATRIX_INDEX_NONE);
        }
        if with_advances {
            assert_eq!(f.text_advances(0), None, "未登记的 run 0 必须为 None");
            assert_eq!(
                f.text_advances(1),
                Some(&[13.5f32, 27.0, 40.25, 8.0][..]),
                "bit1 尾段必须紧跟在 bit0 块之后完整读回"
            );
        } else {
            assert_eq!(f.text_advances(1), None);
        }
    }
}

#[test]
fn both_tails_exact_block_sizes() {
    let base_len = build_combo(false, false).len();
    let only_matrix = build_combo(true, false);
    let only_adv = build_combo(false, true);
    let both = build_combo(true, true);

    let m_pad = (4 - base_len % 4) % 4;
    let m_block = m_pad + 4 + 80 + 2 * 4;
    assert_eq!(only_matrix.len(), base_len + m_block, "bit0 块长须含自身 pad");

    // 只开 bit1 时：bit1 起点是 base_len（与 base_len 对齐）；双开时：bit1 起点是 base_len + m_block。
    let a_block_solo = (4 - base_len % 4) % 4 + 4 + 8 + 4 * 4;
    let a_block_after_m = (4 - (base_len + m_block) % 4) % 4 + 4 + 8 + 4 * 4;
    assert_eq!(only_adv.len(), base_len + a_block_solo);
    assert_eq!(both.len(), base_len + m_block + a_block_after_m);
}

#[test]
fn matrix_tail_truncation_returns_err_without_panic() {
    let full = build_combo(true, false);
    // 1) bit0 尾段区间内逐字节截断（覆盖矩阵体、下标表尾与计数头）
    for cut in 1..110usize {
        let slice = &full[..full.len() - cut];
        assert!(Frame::decode(slice).is_err(), "截断 {cut} 字节后必须 fail-closed");
    }
    // 2) 直接把 flags bit0 置 1 但完全不附带 bit0 块：off == bytes.len()，绝不越界 panic
    let bare = build_combo(false, false);
    let mut forged = bare.clone();
    forged[6] |= MATRIX_FLAG_BIT as u8;
    assert!(Frame::decode(&forged).is_err());
    // 3) 只给 1..3 字节 pad（不足 u32 计数）：同样必须 Err 而非切片 panic
    for extra in 1..4usize {
        let mut forged = bare.clone();
        forged[6] |= MATRIX_FLAG_BIT as u8;
        forged.extend(std::iter::repeat(0u8).take(extra));
        assert!(matches!(
            Frame::decode(&forged),
            Err(FrameError::Overflow(_))
        ));
    }
}
