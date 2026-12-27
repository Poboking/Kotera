//! PNG 写出（FIR 离屏截图证据用；复用 `png` crate）。

use std::path::Path;

/// 把 RGBA8（行主序、无填充）写成 PNG。
pub fn write_png(path: impl AsRef<Path>, width: u32, height: u32, rgba: &[u8]) -> Result<(), String> {
    let path = path.as_ref();
    let file =
        std::fs::File::create(path).map_err(|e| format!("创建 {} 失败: {e}", path.display()))?;
    let mut enc = png::Encoder::new(std::io::BufWriter::new(file), width, height);
    enc.set_color(png::ColorType::Rgba);
    enc.set_depth(png::BitDepth::Eight);
    let mut writer = enc.write_header().map_err(|e| e.to_string())?;
    writer.write_image_data(rgba).map_err(|e| e.to_string())?;
    Ok(())
}
