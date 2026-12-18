//! 文本效果层掩码：从字形 R8 覆盖位图派生外扩掩码（描边/发光共用）。
//!
//! 近似口径（本轮不引新依赖、不改 shader）：
//! - 外扩 = 可分离盒式最大滤波（Chebyshev 距离，`O(W*H)` 滑窗单调队列），
//!   四边各扩 `radius` 像素后输出新 [`RasterGlyph`]；`left -= r`、`top += r`。
//! - 边框/光晕的形状是方形圆角（盒式）而非欧氏圆：比圆盘在斜角多约 r*(√2-1) 像素，
//!   属有意近似；真圆盘可用欧氏距离变换替换本文件单一入口。
//! - 描边层 = `radius = outline_px` 的膨胀掩码垫在填充层下面（外描边，填充盖住内部）；
//!   发光层 = 多个半径的外扩掩码按 `alpha` 递减从外到内叠画（见 `text_draw.rs`）。

use super::RasterGlyph;
use std::collections::VecDeque;

/// 效果半径上界（设备像素）。`TextStyle.outline_px/glow_px` 是 u8（0..=255），
/// 这里饱和截到 64：更大的半径对标题级文字已覆盖整字且会让单字形图集爆炸。
pub(crate) const MAX_EFFECT_RADIUS: u32 = 64;

/// 将 `src` 覆盖位图按 `radius` 像素外扩。零半径原样克隆；零尺寸/数据不足返回空光栅（不 panic）。
pub(crate) fn dilate_glyph(src: &RasterGlyph, radius: u32) -> RasterGlyph {
    let sw = src.width as usize;
    let sh = src.height as usize;
    if radius == 0 {
        return src.clone();
    }
    if sw == 0 || sh == 0 || src.data.len() < sw * sh {
        return RasterGlyph {
            width: 0,
            height: 0,
            left: 0,
            top: 0,
            data: Vec::new(),
        };
    }
    let r = radius as usize;
    let pw = sw + 2 * r;
    let ph = sh + 2 * r;
    let mut placed = vec![0u8; pw * ph];
    for y in 0..sh {
        let src_off = y * sw;
        let dst_off = (y + r) * pw + r;
        placed[dst_off..dst_off + sw].copy_from_slice(&src.data[src_off..src_off + sw]);
    }

    // 横向最大滤波（半径 r）。
    let mut tmp = vec![0u8; pw * ph];
    let mut row_in = vec![0u8; pw];
    let mut row_out = vec![0u8; pw];
    for y in 0..ph {
        let off = y * pw;
        row_in.copy_from_slice(&placed[off..off + pw]);
        max_filter_1d(&row_in, r, &mut row_out);
        tmp[off..off + pw].copy_from_slice(&row_out);
    }

    // 纵向最大滤波（半径 r）。
    let mut out = vec![0u8; pw * ph];
    let mut col_in = vec![0u8; ph];
    let mut col_out = vec![0u8; ph];
    for x in 0..pw {
        for y in 0..ph {
            col_in[y] = tmp[y * pw + x];
        }
        max_filter_1d(&col_in, r, &mut col_out);
        for y in 0..ph {
            out[y * pw + x] = col_out[y];
        }
    }

    RasterGlyph {
        width: pw as u32,
        height: ph as u32,
        left: src.left - r as i32,
        top: src.top + r as i32,
        data: out,
    }
}

/// 一维滑窗最大值：`out[i] = max(input[j], j in [i-radius, i+radius])`，单调队列 O(n)。
fn max_filter_1d(input: &[u8], radius: usize, out: &mut [u8]) {
    let n = input.len().min(out.len());
    if n == 0 {
        return;
    }
    let mut dq: VecDeque<usize> = VecDeque::new();
    let mut next = 0usize;
    for i in 0..n {
        let hi = (i + radius).min(n - 1);
        while next <= hi {
            while let Some(&back) = dq.back() {
                if input[back] <= input[next] {
                    dq.pop_back();
                } else {
                    break;
                }
            }
            dq.push_back(next);
            next += 1;
        }
        let lo = i.saturating_sub(radius);
        while let Some(&front) = dq.front() {
            if front < lo {
                dq.pop_front();
            } else {
                break;
            }
        }
        out[i] = dq.front().map_or(0, |&idx| input[idx]);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn glyph(width: u32, height: u32) -> RasterGlyph {
        RasterGlyph {
            width,
            height,
            left: 2,
            top: 9,
            data: vec![0; (width * height) as usize],
        }
    }

    #[test]
    fn dilation_expands_canvas_and_pads_mask_by_radius() {
        let mut src = glyph(3, 3);
        src.data[4] = 255; // 中心单点
        let dst = dilate_glyph(&src, 1);
        assert_eq!((dst.width, dst.height), (5, 5));
        assert_eq!((dst.left, dst.top), (1, 10), "left -= r, top += r");
        // 中心点 (1,1) 在输出里的 (2,2)，半径 1 的盒式膨胀覆盖 [1..=3]²。
        for y in 0..5 {
            for x in 0..5 {
                let want = if (1..=3).contains(&x) && (1..=3).contains(&y) { 255 } else { 0 };
                assert_eq!(dst.data[y * 5 + x], want, "({x},{y})");
            }
        }
    }

    #[test]
    fn zero_radius_is_identity_and_zero_size_is_empty_without_panic() {
        let src = glyph(2, 2);
        let same = dilate_glyph(&src, 0);
        assert_eq!(same.data, src.data);
        assert_eq!((same.width, same.height), (2, 2));

        let empty = glyph(0, 3);
        let out = dilate_glyph(&empty, 4);
        assert_eq!((out.width, out.height), (0, 0));
        assert!(out.data.is_empty());

        // 数据不足（坏输入）同样返回空光栅。
        let mut bad = glyph(2, 2);
        bad.data.clear();
        let out = dilate_glyph(&bad, 2);
        assert_eq!((out.width, out.height), (0, 0));
    }

    #[test]
    fn dilation_keeps_max_coverage_not_sum() {
        let mut src = glyph(2, 1);
        src.data = vec![10, 200];
        let dst = dilate_glyph(&src, 1);
        assert_eq!((dst.width, dst.height), (4, 3));
        // 每行：列 0 只看得到 10 → 10；列 1/2 窗口含 200 → 200；列 3 → 200。
        for y in 0..3 {
            assert_eq!(&dst.data[y * 4..(y + 1) * 4], &[10, 200, 200, 200], "row {y}");
        }
    }
}
