//! 资源带（R13）：`资源名 → 句柄 → 显存条目` 的**带外**载体。
//!
//! ## 为什么不在 FrameIR 里
//!
//! FrameIR 是每帧合同：它必须小、必须 O(可见实例数)、必须与资产字节数无关。
//! 图片字节一旦塞进帧缓冲，就等于每帧都在搬运「已经躺在显存里的东西」，而且
//! 编码侧必须自己记住「这帧该不该重传」——这就是旧的 `content_hash + 每帧字节` 形态的病根。
//!
//! 现在分成两半：
//!
//! - **本模块 `AssetBundle`**：资源名 → 句柄 → 每 handle 的**多端变体**（RGBA8/BC7/ETC2/ASTC，
//!   各自带完整 mip 链）。加载期生成一次、走带外通道送进渲染核心（JNI `uploadAssetBundle`）。
//! - **`FrameIR`**：quad 只带句柄（`QuadInst.id`），零字节。缺图由 `FrameStats::image_misses`
//!   回报，编码侧据此重发整包（幂等：句柄 + `generation` + 尺寸命中即跳过）。
//!
//! ## 为什么句柄由资源名派生
//!
//! `handle = texture_id(name, w, h)`（与 Kotlin `FrameIrIds.textureId` 逐字节同源）。
//! 名字是唯一真源，句柄是它的纯函数 ⇒ 两侧都不需要维护「名字表」，也不可能出现
//! 「同一个名字在一侧是新资源、另一侧是旧资源」。尺寸进哈希意味着换图（同名不同尺寸）
//! 必换句柄，旧条目变成没人引用的冷条目、由 LRU 收走 —— 不需要任何显式失效通知。
//! **换代**（同名同尺寸、像素不同）不换句柄，靠 `generation` 自增触发原地重写。
//!
//! ## 语义格式，不是像素格式
//!
//! 上层只声明 [`TexSemantic`]（线性 / sRGB）与 [`WrapMode`]，不关心落到
//! `Bc7RgbaUnorm` 还是 `Astc4x4RgbaUnormSrgb`。具体格式由渲染核心按端能力探测选档
//! （[`TexFormat`] 是**存储类**：RGBA8 / BC7 / ETC2 RGBA8 / ASTC 4×4），sRGB 只是同一份
//! 块数据在采样时的一次解码，因此变体数据与语义正交、无需为 sRGB 再存一份。
//!
//! ## 线格式（全部小端）
//!
//! ```text
//! header: magic "WATB"(u32) | version u16 | reserved u16 | entry_count u32
//! entry : handle u64 | generation u32 | width u32 | height u32 | semantic u8 | wrap u8
//!         | name_len u16 | variant_count u8 | mip_count u8 | reserved u16
//!         | name[name_len]
//!         | variant * variant_count:
//!              format u8 | pad u8 | reserved u16 | payload_len u32 | payload[payload_len]
//! ```
//!
//! `payload` 是各 mip 级按序拼接；每级字节数由 `(format, 该级尺寸)` 唯一决定，
//! 所以线格式里不重复存每级长度 —— 解码时逐级累加校验，长度不符即整包拒收。

use crate::texture_id;

/// 资源带 magic：`W A T B`（"WGPU Asset Table Bundle"）。
pub const ASSET_MAGIC: u32 = 0x4254_4157;
/// 资源带版本。改线格式必须 +1，且旧版本显式拒收（宁可报错也不许半解析）。
pub const ASSET_VERSION: u16 = 1;
/// 单个 entry 的定长头（不含名字与变体载荷）。
pub const ASSET_ENTRY_HEADER: usize = 8 + 4 + 4 + 4 + 1 + 1 + 2 + 1 + 1 + 2;
/// 变体头：format u8 + pad u8 + reserved u16 + payload_len u32。
pub const ASSET_VARIANT_HEADER: usize = 8;

/// 一张图（含 mip 链）的层数：`floor(log2(max(w,h))) + 1`。
///
/// 与 `canvas::images::mip_levels` 同一口径（那边是显存侧，这里是线格式侧，
/// 两边必须一致 —— 不一致就会「包里有 6 级、纹理只建 5 级」）。
pub fn asset_mip_levels(width: u32, height: u32) -> u32 {
    let longest = width.max(height);
    if longest <= 1 {
        return 1;
    }
    (u32::BITS - longest.leading_zeros()).max(1)
}

/// 第 `level` 级的尺寸（0 = base）。
pub fn asset_level_dims(width: u32, height: u32, level: u32) -> (u32, u32) {
    let w = (width >> level).max(1);
    let h = (height >> level).max(1);
    (w, h)
}

/// 可写入显存的级数。
///
/// 压缩格式的每次 `write_texture` 宽高**必须是块尺寸（4）的整数倍**（wgpu 校验硬规则），
/// 所以链只写到「宽高都还是 4 的倍数」那一级为止；RGBA8 可以写满。base 本身就不是
/// 4 的倍数时返回 0 ⇒ 该存储类在本图不可用（调用方回落 RGBA8，不许传一半）。
pub fn asset_writable_levels(format: TexFormat, width: u32, height: u32) -> u32 {
    let total = asset_mip_levels(width, height);
    if !format.is_compressed() {
        return total;
    }
    let mut n = 0u32;
    for level in 0..total {
        let (w, h) = asset_level_dims(width, height, level);
        if w % 4 != 0 || h % 4 != 0 {
            break;
        }
        n += 1;
    }
    n
}

/// 真正会上传的字节数（= 可写级数的块字节和）。
///
/// 与 [`TexFormat::chain_bytes`] 的区别：后者是「整条链的理论字节」，这里按 wgpu 的
/// 拷贝对齐规则截断 —— **显存账必须用这个数**，否则预算会比实际占用偏大。
pub fn asset_upload_bytes(format: TexFormat, width: u32, height: u32) -> u64 {
    let levels = asset_writable_levels(format, width, height);
    (0..levels)
        .map(|l| {
            let (w, h) = asset_level_dims(width, height, l);
            format.surface_bytes(w, h)
        })
        .sum()
}

/// 存储类：块布局（每 texel 多少字节、块多大），与采样语义正交。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum TexFormat {
    /// 4 B/texel，无损。
    Rgba8 = 0,
    /// BC7：16 B / 4×4 块（1 B/texel），桌面 D3D/Vulkan/Metal。
    Bc7 = 1,
    /// ETC2 RGBA8（EAC alpha 8 B + color 8 B）：16 B / 4×4 块（1 B/texel），GLES3 全量、桌面多数可解码。
    Etc2Rgba8 = 2,
    /// ASTC 4×4：16 B / 4×4 块（1 B/texel），移动端主档。
    Astc4x4 = 3,
}

impl TexFormat {
    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            0 => Self::Rgba8,
            1 => Self::Bc7,
            2 => Self::Etc2Rgba8,
            3 => Self::Astc4x4,
            _ => return None,
        })
    }

    /// 块的像素边长（RGBA8 视为 1）。
    pub fn block_dim(self) -> u32 {
        match self {
            Self::Rgba8 => 1,
            _ => 4,
        }
    }

    /// 每块字节数（RGBA8 的「块」就是 1 texel）。
    pub fn bytes_per_block(self) -> u32 {
        match self {
            Self::Rgba8 => 4,
            Self::Bc7 => 16,
            Self::Etc2Rgba8 => 16,
            Self::Astc4x4 => 16,
        }
    }

    pub fn is_compressed(self) -> bool {
        !matches!(self, Self::Rgba8)
    }

    /// 一级图的行字节（不含行填充；`write_texture` 允许非 256 对齐）。
    pub fn row_bytes(self, width: u32) -> u32 {
        let b = self.block_dim();
        width.div_ceil(b) * self.bytes_per_block()
    }

    /// 一级图的字节数。
    pub fn surface_bytes(self, width: u32, height: u32) -> u64 {
        let b = self.block_dim();
        u64::from(width.div_ceil(b)) * u64::from(height.div_ceil(b)) * u64::from(self.bytes_per_block())
    }

    /// 整条 mip 链的字节数（显存账口径）。
    pub fn chain_bytes(self, width: u32, height: u32) -> u64 {
        let mut total = 0u64;
        for level in 0..asset_mip_levels(width, height) {
            let (w, h) = asset_level_dims(width, height, level);
            total += self.surface_bytes(w, h);
        }
        total
    }
}

/// 采样语义：只声明「这段 8 bit 值是线性光还是 sRGB 编码」，具体格式落盘由端决定。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum TexSemantic {
    /// 值即线性（UI 直通色、距离场、遮罩）。与历史 `Rgba8Unorm` 逐字节一致。
    Linear = 0,
    /// 值是 sRGB 编码，采样时由硬件解码成线性光。
    Srgb = 1,
}

impl TexSemantic {
    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            0 => Self::Linear,
            1 => Self::Srgb,
            _ => return None,
        })
    }
}

/// 环绕模式。当前资产全部 Clamp；枚举留全，避免以后为 Repeat 再造一套格式。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum WrapMode {
    Clamp = 0,
    Repeat = 1,
    MirrorRepeat = 2,
}

impl WrapMode {
    pub fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            0 => Self::Clamp,
            1 => Self::Repeat,
            2 => Self::MirrorRepeat,
            _ => return None,
        })
    }
}

/// 一个存储类的完整 mip 链（`levels[0]` = base）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AssetVariant {
    pub format: TexFormat,
    pub levels: Vec<Vec<u8>>,
}

/// 一个资源：句柄 + 元信息 + 多端变体。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AssetEntry {
    pub handle: u64,
    /// 资源名（唯一真源；句柄必须等于 `texture_id(name, width, height)`）。
    pub name: String,
    pub width: u32,
    pub height: u32,
    pub semantic: TexSemantic,
    pub wrap: WrapMode,
    /// 资源代号：同句柄同尺寸、像素换代时 +1。渲染核心据此决定原地重写还是跳过。
    pub generation: u32,
    pub variants: Vec<AssetVariant>,
}

impl AssetEntry {
    /// 按名字派生句柄（尺寸参与哈希 ⇒ 换图必换句柄）。
    pub fn handle_for(name: &str, width: u32, height: u32) -> u64 {
        texture_id(name, width, height)
    }

    /// 取某存储类的变体。
    pub fn variant(&self, format: TexFormat) -> Option<&AssetVariant> {
        self.variants.iter().find(|v| v.format == format)
    }

    /// 校验：句柄与名字/尺寸一致、每级字节数与 `(format, 尺寸)` 一致。
    pub fn validate(&self) -> Result<(), AssetError> {
        if self.width == 0 || self.height == 0 {
            return Err(AssetError::BadEntry("尺寸为 0"));
        }
        if self.handle != Self::handle_for(&self.name, self.width, self.height) {
            return Err(AssetError::HandleMismatch {
                handle: self.handle,
                expected: Self::handle_for(&self.name, self.width, self.height),
            });
        }
        if self.variants.is_empty() {
            return Err(AssetError::BadEntry("没有变体"));
        }
        let levels = asset_mip_levels(self.width, self.height);
        for v in &self.variants {
            if v.levels.len() as u32 != levels {
                return Err(AssetError::BadEntry("mip 级数与尺寸不符"));
            }
            for (i, data) in v.levels.iter().enumerate() {
                let (w, h) = asset_level_dims(self.width, self.height, i as u32);
                let expect = v.format.surface_bytes(w, h);
                if data.len() as u64 != expect {
                    return Err(AssetError::PayloadSize {
                        level: i as u32,
                        expect,
                        got: data.len() as u64,
                    });
                }
            }
        }
        Ok(())
    }

    /// 该资源在本端某档下的显存字节（含 mip 链）。
    pub fn bytes_for(&self, format: TexFormat) -> u64 {
        format.chain_bytes(self.width, self.height)
    }
}

/// 资源带解析错误（独立于 `FrameError`：这是加载期通道，不进每帧路径）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AssetError {
    TooShort(usize),
    BadMagic(u32),
    VersionMismatch(u16),
    BadEntry(&'static str),
    BadFormat(u8),
    BadSemantic(u8),
    BadWrap(u8),
    HandleMismatch { handle: u64, expected: u64 },
    PayloadSize { level: u32, expect: u64, got: u64 },
    Overflow(&'static str),
}

impl std::fmt::Display for AssetError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::TooShort(n) => write!(f, "AssetBundle too short: {n} bytes"),
            Self::BadMagic(m) => write!(f, "AssetBundle magic mismatch: {m:#010x}"),
            Self::VersionMismatch(v) => write!(f, "AssetBundle version mismatch: {v}"),
            Self::BadEntry(s) => write!(f, "AssetBundle entry invalid: {s}"),
            Self::BadFormat(v) => write!(f, "AssetBundle unknown tex format {v}"),
            Self::BadSemantic(v) => write!(f, "AssetBundle unknown semantic {v}"),
            Self::BadWrap(v) => write!(f, "AssetBundle unknown wrap {v}"),
            Self::HandleMismatch { handle, expected } => write!(
                f,
                "AssetBundle handle {handle:#x} != texture_id(name,w,h) {expected:#x}"
            ),
            Self::PayloadSize { level, expect, got } => {
                write!(f, "AssetBundle level {level} expects {expect} bytes, got {got}")
            }
            Self::Overflow(s) => write!(f, "AssetBundle overflow at {s}"),
        }
    }
}

impl std::error::Error for AssetError {}

/// 一组资源（加载期一次性产物）。
#[derive(Clone, Debug, Default)]
pub struct AssetBundle {
    entries: Vec<AssetEntry>,
}

impl AssetBundle {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn push(&mut self, entry: AssetEntry) -> Result<(), AssetError> {
        entry.validate()?;
        self.entries.push(entry);
        Ok(())
    }

    pub fn entries(&self) -> &[AssetEntry] {
        &self.entries
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    /// 按句柄取（线性查找：一包几十张，且只在加载期/缺图时走）。
    pub fn get(&self, handle: u64) -> Option<&AssetEntry> {
        self.entries.iter().find(|e| e.handle == handle)
    }

    /// 整包字节数（编码后）。
    pub fn encoded_len(&self) -> usize {
        let mut n = 12usize;
        for e in &self.entries {
            n += ASSET_ENTRY_HEADER + e.name.len();
            for v in &e.variants {
                n += ASSET_VARIANT_HEADER;
                n += v.levels.iter().map(Vec::len).sum::<usize>();
            }
        }
        n
    }

    /// 编成线格式。调用前每个 entry 必须已 [`AssetEntry::validate`] 过（`push` 已保证）。
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.encoded_len());
        out.extend_from_slice(&ASSET_MAGIC.to_le_bytes());
        out.extend_from_slice(&ASSET_VERSION.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&(self.entries.len() as u32).to_le_bytes());
        for e in &self.entries {
            out.extend_from_slice(&e.handle.to_le_bytes());
            out.extend_from_slice(&e.generation.to_le_bytes());
            out.extend_from_slice(&e.width.to_le_bytes());
            out.extend_from_slice(&e.height.to_le_bytes());
            out.push(e.semantic as u8);
            out.push(e.wrap as u8);
            out.extend_from_slice(&(e.name.len() as u16).to_le_bytes());
            out.push(e.variants.len() as u8);
            out.push(asset_mip_levels(e.width, e.height) as u8);
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(e.name.as_bytes());
            for v in &e.variants {
                let payload: usize = v.levels.iter().map(Vec::len).sum();
                out.push(v.format as u8);
                out.push(0);
                out.extend_from_slice(&0u16.to_le_bytes());
                out.extend_from_slice(&(payload as u32).to_le_bytes());
                for level in &v.levels {
                    out.extend_from_slice(level);
                }
            }
        }
        out
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, AssetError> {
        if bytes.len() < 12 {
            return Err(AssetError::TooShort(bytes.len()));
        }
        let magic = u32::from_le_bytes(bytes[0..4].try_into().expect("4"));
        if magic != ASSET_MAGIC {
            return Err(AssetError::BadMagic(magic));
        }
        let version = u16::from_le_bytes(bytes[4..6].try_into().expect("2"));
        if version != ASSET_VERSION {
            return Err(AssetError::VersionMismatch(version));
        }
        let count = u32::from_le_bytes(bytes[8..12].try_into().expect("4")) as usize;
        let mut off = 12usize;
        let mut entries = Vec::with_capacity(count.min(4096));
        for _ in 0..count {
            if bytes.len() < off + ASSET_ENTRY_HEADER {
                return Err(AssetError::TooShort(bytes.len()));
            }
            let handle = u64::from_le_bytes(bytes[off..off + 8].try_into().expect("8"));
            let generation = u32::from_le_bytes(bytes[off + 8..off + 12].try_into().expect("4"));
            let width = u32::from_le_bytes(bytes[off + 12..off + 16].try_into().expect("4"));
            let height = u32::from_le_bytes(bytes[off + 16..off + 20].try_into().expect("4"));
            let semantic = TexSemantic::from_u8(bytes[off + 20]).ok_or(AssetError::BadSemantic(bytes[off + 20]))?;
            let wrap = WrapMode::from_u8(bytes[off + 21]).ok_or(AssetError::BadWrap(bytes[off + 21]))?;
            let name_len = u16::from_le_bytes(bytes[off + 22..off + 24].try_into().expect("2")) as usize;
            let variant_count = bytes[off + 24] as usize;
            let mip_count = bytes[off + 25] as u32;
            off += ASSET_ENTRY_HEADER;
            if bytes.len() < off + name_len {
                return Err(AssetError::TooShort(bytes.len()));
            }
            let name = std::str::from_utf8(&bytes[off..off + name_len])
                .map_err(|_| AssetError::BadEntry("名字不是合法 UTF-8"))?
                .to_string();
            off += name_len;
            if mip_count != asset_mip_levels(width, height) {
                return Err(AssetError::BadEntry("mip 级数与尺寸不符"));
            }
            let mut variants = Vec::with_capacity(variant_count);
            for _ in 0..variant_count {
                if bytes.len() < off + ASSET_VARIANT_HEADER {
                    return Err(AssetError::TooShort(bytes.len()));
                }
                let format = TexFormat::from_u8(bytes[off]).ok_or(AssetError::BadFormat(bytes[off]))?;
                let payload_len =
                    u32::from_le_bytes(bytes[off + 4..off + 8].try_into().expect("4")) as usize;
                off += ASSET_VARIANT_HEADER;
                if bytes.len() < off + payload_len {
                    return Err(AssetError::TooShort(bytes.len()));
                }
                let payload = &bytes[off..off + payload_len];
                off += payload_len;
                let mut levels = Vec::with_capacity(mip_count as usize);
                let mut cur = 0usize;
                for level in 0..mip_count {
                    let (w, h) = asset_level_dims(width, height, level);
                    let n = format.surface_bytes(w, h) as usize;
                    if cur + n > payload.len() {
                        return Err(AssetError::PayloadSize {
                            level,
                            expect: n as u64,
                            got: (payload.len() - cur) as u64,
                        });
                    }
                    levels.push(payload[cur..cur + n].to_vec());
                    cur += n;
                }
                if cur != payload.len() {
                    return Err(AssetError::Overflow("变体载荷尾部有残留"));
                }
                variants.push(AssetVariant { format, levels });
            }
            let entry = AssetEntry {
                handle,
                name,
                width,
                height,
                semantic,
                wrap,
                generation,
                variants,
            };
            entry.validate()?;
            entries.push(entry);
        }
        if off != bytes.len() {
            return Err(AssetError::Overflow("资源带尾部有残留"));
        }
        Ok(Self { entries })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn solid(w: u32, h: u32, rgba: [u8; 4]) -> Vec<u8> {
        rgba.iter().copied().cycle().take((w * h * 4) as usize).collect()
    }

    fn entry(name: &str, w: u32, h: u32) -> AssetEntry {
        let levels = asset_mip_levels(w, h);
        let rgba: Vec<Vec<u8>> = (0..levels)
            .map(|l| {
                let (lw, lh) = asset_level_dims(w, h, l);
                solid(lw, lh, [10, 20, 30, 255])
            })
            .collect();
        let bc7: Vec<Vec<u8>> = (0..levels)
            .map(|l| {
                let (lw, lh) = asset_level_dims(w, h, l);
                vec![0u8; TexFormat::Bc7.surface_bytes(lw, lh) as usize]
            })
            .collect();
        AssetEntry {
            handle: AssetEntry::handle_for(name, w, h),
            name: name.to_string(),
            width: w,
            height: h,
            semantic: TexSemantic::Srgb,
            wrap: WrapMode::Clamp,
            generation: 3,
            variants: vec![
                AssetVariant { format: TexFormat::Rgba8, levels: rgba },
                AssetVariant { format: TexFormat::Bc7, levels: bc7 },
            ],
        }
    }

    #[test]
    fn bundle_round_trips_with_all_fields() {
        let mut b = AssetBundle::new();
        b.push(entry("立绘A", 5, 3)).expect("push");
        b.push(entry("CBG_街", 4, 4)).expect("push");
        let bytes = b.encode();
        assert_eq!(bytes.len(), b.encoded_len(), "编码长度与预估一致");
        let back = AssetBundle::decode(&bytes).expect("decode");
        assert_eq!(back.len(), 2);
        let a = back.get(AssetEntry::handle_for("立绘A", 5, 3)).expect("立绘A");
        assert_eq!(a.semantic, TexSemantic::Srgb);
        assert_eq!(a.wrap, WrapMode::Clamp);
        assert_eq!(a.generation, 3);
        assert_eq!(a.variants.len(), 2);
        assert_eq!(a.variants[0].levels.len(), asset_mip_levels(5, 3) as usize);
    }

    #[test]
    fn handle_is_name_plus_dims() {
        // 名字是唯一定位：同尺寸同名字必同句柄，尺寸变一个像素必换句柄。
        assert_eq!(
            AssetEntry::handle_for("立绘A", 100, 200),
            crate::texture_id("立绘A", 100, 200)
        );
        assert_ne!(
            AssetEntry::handle_for("立绘A", 100, 200),
            AssetEntry::handle_for("立绘A", 101, 200)
        );
    }

    #[test]
    fn block_math_matches_wgpu() {
        // 5×5 ASTC 4×4 ⇒ 2×2 块 × 16 B = 64 B；BC7 与 ETC2 RGBA8 同为 16 B/块。
        assert_eq!(TexFormat::Astc4x4.surface_bytes(5, 5), 64);
        assert_eq!(TexFormat::Bc7.surface_bytes(5, 5), 64);
        assert_eq!(TexFormat::Etc2Rgba8.surface_bytes(5, 5), 64);
        assert_eq!(TexFormat::Rgba8.surface_bytes(5, 5), 100);
        // 链：8×8 RGBA8 = 256 + 64 + 16 + 4 = 340；BC7 每级至少一块 = 64+16+16+16 = 112。
        assert_eq!(TexFormat::Rgba8.chain_bytes(8, 8), 340);
        assert_eq!(TexFormat::Bc7.chain_bytes(8, 8), 112);
        assert_eq!(TexFormat::Bc7.row_bytes(5), 32);
    }

    #[test]
    fn wrong_handle_is_rejected_on_push_and_decode() {
        let mut e = entry("图", 4, 4);
        e.handle ^= 1;
        assert!(matches!(
            AssetBundle::new().push(e.clone()),
            Err(AssetError::HandleMismatch { .. })
        ));
        // 直接改字节里的 handle，decode 也必须拒。
        let mut b = AssetBundle::new();
        b.push(entry("图", 4, 4)).expect("push");
        let mut bytes = b.encode();
        bytes[12] ^= 0xFF;
        assert!(matches!(
            AssetBundle::decode(&bytes),
            Err(AssetError::HandleMismatch { .. })
        ));
    }

    #[test]
    fn truncated_or_padded_bundles_are_rejected() {
        let mut b = AssetBundle::new();
        b.push(entry("图", 4, 4)).expect("push");
        let bytes = b.encode();
        assert!(AssetBundle::decode(&bytes[..bytes.len() - 3]).is_err());
        let mut padded = bytes.clone();
        padded.push(0);
        assert!(matches!(
            AssetBundle::decode(&padded),
            Err(AssetError::Overflow(_))
        ));
        let mut bad_version = bytes.clone();
        bad_version[4] = 9;
        assert!(matches!(
            AssetBundle::decode(&bad_version),
            Err(AssetError::VersionMismatch(9))
        ));
    }

    #[test]
    fn bad_payload_size_is_rejected() {
        let mut b = AssetBundle::new();
        b.push(entry("图", 8, 8)).expect("push");
        let mut bytes = b.encode();
        // 去掉 base 层最后一个字节：payload_len 与实际级数不再匹配。
        let cut = bytes.len() - 1;
        bytes.truncate(cut);
        assert!(AssetBundle::decode(&bytes).is_err());
    }
}
