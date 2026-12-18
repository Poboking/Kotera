//! PNG 读写 + 逐像素对拍：对拍工具链的**唯一实现**。
//!
//! `demo`（PoC CLI）与 `eratw-desktop`（M2 桌面宿主）都从这里取，
//! 避免出现两份容差/通道序处理不一致的「同名不同义」对拍。

use std::path::Path;

/// 逐像素对拍读数。`over` 是「超过容差」的像素数，`any_diff` 是「有任何差异」的像素数。
#[derive(Clone, Copy, Debug, Default)]
pub struct DiffReport {
    pub width: u32,
    pub height: u32,
    pub max: i32,
    pub mean: f64,
    pub tol: i32,
    pub over: u64,
    pub any_diff: u64,
    pub total: u64,
}

impl DiffReport {
    pub fn line(&self) -> String {
        format!(
            "diff: {}x{} max={} mean={:.4} over{}={} ({:.4}%) any_diff={} ({:.3}%)",
            self.width,
            self.height,
            self.max,
            self.mean,
            self.tol,
            self.over,
            self.over as f64 / self.total.max(1) as f64 * 100.0,
            self.any_diff,
            self.any_diff as f64 / self.total.max(1) as f64 * 100.0,
        )
    }
}

pub fn write_png(path: impl AsRef<Path>, w: u32, h: u32, rgba: &[u8]) -> Result<(), String> {
    let path = path.as_ref();
    let file =
        std::fs::File::create(path).map_err(|e| format!("创建 {} 失败: {e}", path.display()))?;
    let mut enc = png::Encoder::new(std::io::BufWriter::new(file), w, h);
    enc.set_color(png::ColorType::Rgba);
    enc.set_depth(png::BitDepth::Eight);
    let mut writer = enc.write_header().map_err(|e| e.to_string())?;
    writer.write_image_data(rgba).map_err(|e| e.to_string())?;
    Ok(())
}

/// 读 PNG → RGBA8 行主序（灰度/调色板统一展开，缺 alpha 补 255）。
pub fn read_png(path: impl AsRef<Path>) -> Result<(u32, u32, Vec<u8>), String> {
    let path = path.as_ref();
    let file =
        std::fs::File::open(path).map_err(|e| format!("打开 {} 失败: {e}", path.display()))?;
    let dec = png::Decoder::new(std::io::BufReader::new(file));
    let mut reader = dec.read_info().map_err(|e| e.to_string())?;
    let mut buf = vec![0u8; reader.output_buffer_size().unwrap_or(0)];
    let info = reader.next_frame(&mut buf).map_err(|e| e.to_string())?;
    let n = (info.width * info.height) as usize;
    let mut out = vec![0u8; n * 4];
    match info.color_type {
        png::ColorType::Rgba => out.copy_from_slice(&buf[..n * 4]),
        png::ColorType::Rgb => {
            for i in 0..n {
                out[i * 4] = buf[i * 3];
                out[i * 4 + 1] = buf[i * 3 + 1];
                out[i * 4 + 2] = buf[i * 3 + 2];
                out[i * 4 + 3] = 255;
            }
        }
        png::ColorType::Grayscale => {
            for i in 0..n {
                let v = buf[i];
                out[i * 4] = v;
                out[i * 4 + 1] = v;
                out[i * 4 + 2] = v;
                out[i * 4 + 3] = 255;
            }
        }
        other => return Err(format!("不支持的 PNG 色彩类型 {other:?}")),
    }
    Ok((info.width, info.height, out))
}

/// 逐像素最大通道差（含 alpha）。尺寸不一致直接报错，绝不裁剪后硬比。
pub fn diff(a: &[u8], b: &[u8], w: u32, h: u32, tol: i32) -> Result<DiffReport, String> {
    let expect = (w as usize) * (h as usize) * 4;
    if a.len() != expect || b.len() != expect {
        return Err(format!(
            "像素缓冲尺寸不符: 期望 {expect} B, a={} B, b={} B",
            a.len(),
            b.len()
        ));
    }
    let mut rep = DiffReport {
        width: w,
        height: h,
        tol,
        total: (w as u64) * (h as u64),
        ..Default::default()
    };
    let mut sum = 0i64;
    for (x, y) in a.chunks_exact(4).zip(b.chunks_exact(4)) {
        let mut d = 0i32;
        for c in 0..4 {
            d = d.max((x[c] as i32 - y[c] as i32).abs());
        }
        if d > 0 {
            rep.any_diff += 1;
        }
        if d > tol {
            rep.over += 1;
        }
        rep.max = rep.max.max(d);
        sum += i64::from(d);
    }
    rep.mean = sum as f64 / rep.total.max(1) as f64;
    Ok(rep)
}

/// 差异热力图：超容差 = 纯红，有差异未超 = 纯黄，相同 = 黑。给人看的取证附件。
pub fn write_diff_map(
    path: impl AsRef<Path>,
    w: u32,
    h: u32,
    a: &[u8],
    b: &[u8],
    tol: i32,
) -> Result<(), String> {
    let mut out = vec![0u8; a.len()];
    for (i, (x, y)) in a.chunks_exact(4).zip(b.chunks_exact(4)).enumerate() {
        let mut d = 0i32;
        for c in 0..4 {
            d = d.max((x[c] as i32 - y[c] as i32).abs());
        }
        let px: [u8; 4] = if d > tol {
            [255, 0, 0, 255]
        } else if d > 0 {
            [160, 140, 0, 255]
        } else {
            [0, 0, 0, 255]
        };
        out[i * 4..i * 4 + 4].copy_from_slice(&px);
    }
    write_png(path, w, h, &out)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 容差判据本身：`d == tol` 不算超，`d == tol+1` 才算超。对拍结论全靠这条边界，
    /// 它错了会把「刚好卡线」的整屏差异放过去（或反过来把合格帧判红）。
    #[test]
    fn diff_tolerance_is_inclusive() {
        let w = 4u32;
        let h = 1u32;
        let base = vec![10u8; 16];
        let mut exact = base.clone();
        exact[3] = 10 + 12; // alpha 差正好 12
        let mut over = base.clone();
        over[3] = 10 + 13;

        let r = diff(&base, &base, w, h, 12).unwrap();
        assert_eq!((r.max, r.any_diff, r.over), (0, 0, 0));

        let r = diff(&base, &exact, w, h, 12).unwrap();
        assert_eq!((r.max, r.over), (12, 0));
        assert_eq!(r.any_diff, 1);

        let r = diff(&base, &over, w, h, 12).unwrap();
        assert_eq!((r.max, r.over), (13, 1));
    }

    #[test]
    fn diff_rejects_size_mismatch() {
        assert!(diff(&[0; 16], &[0; 12], 4, 1, 12).is_err());
    }
}
