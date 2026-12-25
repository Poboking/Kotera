//! 文本效果层掩码：从字形 R8 覆盖位图派生外扩掩码（描边/发光共用）。
//!
//! 口径（精确欧氏圆盘）：
//! - 外扩 = 圆盘结构元的最大滤波（`dx² + dy² <= r²`），四边各扩 `radius` 像素后
//!   输出新 [`RasterGlyph`]；`left -= r`、`top += r`。
//! - 实现：按行偏移 `dy ∈ [-r, r]` 取水平半宽 `hx = floor(sqrt(r² - dy²))`，对源行做
//!   O(W) 滑窗最大值再与输出行取 max；总 O((2r+1)·W·H)，无新依赖。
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
            color: false,
            subpixel: false,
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

    // 圆盘最大滤波：对每个纵向偏移 dy，横向窗口半宽 hx = floor(sqrt(r² - dy²))。
    let mut out = vec![0u8; pw * ph];
    let mut row_in = vec![0u8; pw];
    let mut row_out = vec![0u8; pw];
    let rr = r as i64 * r as i64;
    for dy in -(r as i32)..=r as i32 {
        let rem = rr - dy as i64 * dy as i64;
        if rem < 0 {
            continue;
        }
        let mut hx = (rem as f64).sqrt() as i64;
        while (hx + 1) * (hx + 1) <= rem {
            hx += 1;
        }
        while hx * hx > rem {
            hx -= 1;
        }
        let hx = hx.max(0) as usize;
        for y in 0..ph {
            let sy = y as i32 - dy;
            if sy < 0 || sy >= ph as i32 {
                continue;
            }
            let soff = sy as usize * pw;
            row_in.copy_from_slice(&placed[soff..soff + pw]);
            max_filter_1d(&row_in, hx, &mut row_out);
            let doff = y * pw;
            for x in 0..pw {
                if row_out[x] > out[doff + x] {
                    out[doff + x] = row_out[x];
                }
            }
        }
    }

    RasterGlyph {
        width: pw as u32,
        height: ph as u32,
        left: src.left - r as i32,
        top: src.top + r as i32,
        color: false,
        subpixel: false,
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
            color: false,
            subpixel: false,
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
        // 中心点 (1,1) 在输出里的 (2,2)，半径 1 的圆盘膨胀覆盖十字形 [1..=3]² 去掉四角。
        for y in 0..5 {
            for x in 0..5 {
                let corner = (x == 1 || x == 3) && (y == 1 || y == 3);
                let inside = (1..=3).contains(&x) && (1..=3).contains(&y) && !corner;
                let want = if inside { 255 } else { 0 };
                assert_eq!(dst.data[y * 5 + x], want, "({x},{y})");
            }
        }
    }

    /// 半径 2 圆盘：dy=0 横跨 ±2，dy=±1 横跨 ±1，dy=±2 只取正上/正下。
    #[test]
    fn dilation_is_euclidean_disk_not_square() {
        let mut src = glyph(1, 1);
        src.data[0] = 255;
        let dst = dilate_glyph(&src, 2);
        assert_eq!((dst.width, dst.height), (5, 5));
        let on = |x: i32, y: i32| (x * x + y * y) <= 4;
        for y in -2..=2 {
            for x in -2..=2 {
                let got = dst.data[((y + 2) * 5 + (x + 2)) as usize];
                let want = if on(x, y) { 255 } else { 0 };
                assert_eq!(got, want, "offset ({x},{y})");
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
        // 中间行 dy=0 全宽可见 → [10,200,200,200]；上下行 dy=±1 只看同列 → [0,10,200,0]。
        assert_eq!(&dst.data[0..4], &[0, 10, 200, 0], "row 0");
        assert_eq!(&dst.data[4..8], &[10, 200, 200, 200], "row 1");
        assert_eq!(&dst.data[8..12], &[0, 10, 200, 0], "row 2");
    }
}
