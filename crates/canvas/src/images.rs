//! 独立纹理仓库（R13）：**句柄键控** + 端内格式选档 + 压缩 mip 链 + 显存账。
//!
//! ## 数据流
//!
//! ```text
//! 资源名 ──(frame_ir::texture_id)──▶ 句柄 u64 ──▶ ImageStore 条目 ──▶ wgpu 纹理
//!                 ▲                                    ▲
//!        AssetBundle（加载期，带外）              FrameIR quad.id（每帧）
//! ```
//!
//! 上传、换代、LRU 全部以句柄为键；帧里只出现句柄，不出现字节。同一个句柄重复投递
//! 同一 `generation` 是**幂等**的（直接跳过），所以编码侧不必维护「传没传过」的状态 ——
//! 缺图时按 `FrameStats::image_misses` 整包重发即可。
//!
//! ## 端内选档
//!
//! 存储类阶梯 [`FORMAT_LADDER`] = BC7 → ASTC 4×4 → ETC2 RGBA8 → RGBA8，按
//! [`PlatformCaps`] 逐项过滤：桌面 D3D/Metal/Vulkan 走 BC7，移动端（无 BC）走 ASTC，
//! GLES 老机走 ETC2，全都不支持才回落到 `Rgba8Unorm`。
//!
//! 资源以 **KTX2 + Basis Universal（UASTC 4×4）** 离线打包；加载期按本端能力用
//! `imgio::ktx2` 转码到目标块格式，端内不再保留自研编码器。缺档时转码到 RGBA8，
//! 这是转码而非解码，`image_fallbacks` 同时记录「目标档不可用」的次数。
//!
//! ## sRGB 与 clamp 是语义，不是格式
//!
//! 资源只声明 [`TexSemantic`]（Linear / Srgb）与 [`WrapMode`]；具体 `wgpu::TextureFormat`
//! 由 `(存储类, 语义)` 查表得出，采样器由 `wrap` 选。块载荷与语义正交 ⇒ 一份数据两种语义。
//!
//! ## 显存账
//!
//! `bytes` 是**整条 mip 链**按块布局算出的真实字节（RGBA8 4 B/texel、BC7/ASTC 1 B/texel、
//! ETC2 RGBA8 1 B/texel，逐级 2×2 递减，最小 1 块）。预算/LRU/`FrameStats` 全用这一个数，
//! 不再有「按 base 层估」的口径漂移。

use std::collections::HashMap;

use frame_ir::{
    asset_level_dims, asset_mip_levels, asset_upload_bytes, asset_writable_levels, AssetBundle,
    AssetEntry, TexFormat, TexSemantic, WrapMode,
};

/// 存储类优先级：质量/位宽比从高到低；最后一项是无损兜底。
pub const FORMAT_LADDER: [TexFormat; 4] =
    [TexFormat::Bc7, TexFormat::Astc4x4, TexFormat::Etc2Rgba8, TexFormat::Rgba8];

/// 存储类 → imgio 块格式（**只用非 sRGB 变体**，语义由 wgpu 视图格式承担）。
pub fn imgio_format(format: TexFormat) -> imgio::Format {
    match format {
        TexFormat::Rgba8 => imgio::Format::Rgba8Unorm,
        TexFormat::Bc7 => imgio::Format::Bc7Unorm,
        TexFormat::Etc2Rgba8 => imgio::Format::Etc2Rgba,
        TexFormat::Astc4x4 => imgio::Format::Astc(imgio::AstcBlock::B4x4, imgio::AstcKind::Unorm),
    }
}

/// 本端能力（从 `wgpu::Features` 派生；请求过哪些压缩特性就代表适配器支持哪些）。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct PlatformCaps {
    pub bc: bool,
    pub astc: bool,
    pub etc2: bool,
}

impl PlatformCaps {
    pub fn from_features(f: wgpu::Features) -> Self {
        Self {
            bc: f.contains(wgpu::Features::TEXTURE_COMPRESSION_BC),
            astc: f.contains(wgpu::Features::TEXTURE_COMPRESSION_ASTC),
            etc2: f.contains(wgpu::Features::TEXTURE_COMPRESSION_ETC2),
        }
    }

    pub fn supports(&self, format: TexFormat) -> bool {
        match format {
            TexFormat::Rgba8 => true,
            TexFormat::Bc7 => self.bc,
            TexFormat::Astc4x4 => self.astc,
            TexFormat::Etc2Rgba8 => self.etc2,
        }
    }

    /// 本端首选档（阶梯过滤）。
    pub fn pick(&self) -> TexFormat {
        FORMAT_LADDER
            .into_iter()
            .find(|f| self.supports(*f))
            .unwrap_or(TexFormat::Rgba8)
    }

    pub fn describe(&self) -> String {
        format!(
            "bc7={} astc={} etc2={} → {}",
            self.bc,
            self.astc,
            self.etc2,
            match self.pick() {
                TexFormat::Bc7 => "bc7",
                TexFormat::Astc4x4 => "astc4x4",
                TexFormat::Etc2Rgba8 => "etc2-rgba8",
                TexFormat::Rgba8 => "rgba8(fallback)",
            }
        )
    }
}

/// 选档策略：`Auto` 按能力阶梯；`Force` 只在测试/对拍里用（不被支持的档自动降级）。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum FormatPolicy {
    #[default]
    Auto,
    Force(TexFormat),
}

impl FormatPolicy {
    /// 策略 × 能力 ⇒ 目标存储类（**一定**是本端能建的格式）。
    pub fn resolve(self, caps: PlatformCaps) -> TexFormat {
        match self {
            Self::Auto => caps.pick(),
            Self::Force(f) if caps.supports(f) => f,
            Self::Force(_) => caps.pick(),
        }
    }
}

/// 一张独立纹理 + 它自己的 bind group（binding 1 = 本纹理，0/2 与图集共用）。
struct ImageTex {
    /// 资源名（诊断用；句柄是唯一键）。
    name: String,
    width: u32,
    height: u32,
    /// 存储类（决定块布局与字节账）。
    storage: TexFormat,
    /// 落到显存的真实格式（含 sRGB 位）。
    format: wgpu::TextureFormat,
    semantic: TexSemantic,
    wrap: WrapMode,
    levels: u32,
    /// 保住纹理句柄：同句柄同尺寸换代要 `write_texture` 回同一张纹理。
    texture: wgpu::Texture,
    bind_group: wgpu::BindGroup,
    /// CAP-42：同一张纹理的「最近邻」采样档 bind group（`quad_flags::NEAREST` 时换绑）。
    bind_group_point: wgpu::BindGroup,
    /// 整条 mip 链的显存字节。
    bytes: u64,
    /// base 一层字节（压缩比读数用）。
    base_bytes: u64,
    /// 资源代号：同句柄同尺寸、像素换代时自增；相同即跳过重写。
    generation: u32,
    /// 是因为缺档而解码回落的（统计用）。
    decoded: bool,
    last_used: u64,
    /// base 层被 v5 脏补丁改过、派生 mip 链尚未重建（采样 >0 级可能读到旧像素）。
    mip_stale: bool,
    /// RGBA8 条目的 CPU 侧预乘 base 副本（仅多级 mip 时保留）：v5 脏补丁合入后据此重算整条
    /// mip 链并重写 GPU 高层（CAP-40）。
    cpu_base: Option<Vec<u8>>,
    /// RGBA8 条目 base 像素内容哈希：`upsert_rgba8` 同内容早退，避免每帧重复建 mip/上传。
    content_hash: u64,
}

/// 内容指纹（FNV-1a 64）：只用于同内容早退，碰撞时还有 `cpu_base` 逐字节复核兜底。
fn hash64(bytes: &[u8]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in bytes {
        h ^= u64::from(b);
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    h
}

/// v5 脏矩形补丁的结果。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PatchOutcome {
    /// 已写入 base 层（generation/字节账不变，mip 链置 stale）。
    Applied,
    /// 目标纹理缺失 / 全尺寸不符 / 存储类不是 `Rgba8` / 补丁越界 / 像素长度不符：
    /// 未写任何像素，未新建纹理。
    Miss,
}

/// 一次资源安装的规格（`levels[0]` = base）。
struct Install<'a> {
    handle: u64,
    name: &'a str,
    width: u32,
    height: u32,
    semantic: TexSemantic,
    wrap: WrapMode,
    generation: u32,
    storage: TexFormat,
    decoded: bool,
    levels: Vec<(u32, u32, &'a [u8])>,
}

#[derive(Default)]
pub struct ImageStore {
    entries: HashMap<u64, ImageTex>,
    used_bytes: u64,
    peak_bytes: u64,
    budget_bytes: u64,
    /// 帧号（每 `begin_frame` +1）。0 = 尚未开始任何帧。
    frame: u64,
    caps: PlatformCaps,
    policy: FormatPolicy,
    /// 诊断计数（每帧在 `begin_frame` 归零）。
    pub uploaded: u32,
    pub touched: u32,
    pub evicted: u64,
    pub rejected: u64,
    /// 因本端缺档而「解码回 RGBA8」的条目数（**会话累计**：能力事实，不按帧归零）。
    pub fallbacks: u32,
}

impl ImageStore {
    pub fn new(budget_bytes: u64, caps: PlatformCaps, policy: FormatPolicy) -> Self {
        Self {
            budget_bytes,
            caps,
            policy,
            ..Default::default()
        }
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    pub fn used_bytes(&self) -> u64 {
        self.used_bytes
    }

    pub fn peak_bytes(&self) -> u64 {
        self.peak_bytes
    }

    pub fn budget_bytes(&self) -> u64 {
        self.budget_bytes
    }

    pub fn caps(&self) -> PlatformCaps {
        self.caps
    }

    pub fn policy(&self) -> FormatPolicy {
        self.policy
    }

    pub fn set_policy(&mut self, policy: FormatPolicy) {
        self.policy = policy;
    }

    pub fn contains(&self, id: u64) -> bool {
        self.entries.contains_key(&id)
    }

    /// base 层字节合计（压缩比读数：`used_bytes / base_bytes` 的倒数关系见 README）。
    pub fn base_bytes(&self) -> u64 {
        self.entries.values().map(|e| e.base_bytes).sum()
    }

    /// 各存储类驻留张数，顺序 = [`FORMAT_LADDER`] 反序（Rgba8, Etc2, Astc, Bc7）。
    pub fn format_counts(&self) -> [u32; 4] {
        let mut out = [0u32; 4];
        for e in self.entries.values() {
            out[match e.storage {
                TexFormat::Rgba8 => 0,
                TexFormat::Etc2Rgba8 => 1,
                TexFormat::Astc4x4 => 2,
                TexFormat::Bc7 => 3,
            }] += 1;
        }
        out
    }

    /// 帧首：推进帧号、归零计数、把陈旧纹理淘汰回预算内。
    pub fn begin_frame(&mut self) {
        self.frame += 1;
        self.uploaded = 0;
        self.touched = 0;
        self.evicted = 0;
        self.rejected = 0;
        self.evict_to_budget();
    }

    /// 淘汰「本帧尚未使用」的纹理直到落回预算；本帧用过的永不淘汰。
    pub fn evict_to_budget(&mut self) {
        if self.used_bytes <= self.budget_bytes {
            return;
        }
        let snapshot: Vec<(u64, u64, u64)> = self
            .entries
            .iter()
            .map(|(id, e)| (*id, e.last_used, e.bytes))
            .collect();
        let victims = victims(&snapshot, self.used_bytes, self.budget_bytes, self.frame);
        for id in victims {
            if let Some(e) = self.entries.remove(&id) {
                self.used_bytes = self.used_bytes.saturating_sub(e.bytes);
                self.evicted += 1;
            }
        }
    }

    /// 加载一张 KTX2（Basis Universal UASTC/ETC1S）并按本端能力转码上传。
    ///
    /// - 目标档 = [`FormatPolicy::resolve`] 选出的存储类；目标不可转码或块对齐不可上传时退 RGBA8。
    /// - `generation` 与句柄一起构成幂等键：同句柄同代同尺寸同档 ⇒ 跳过并返回 `Ok(false)`。
    /// - KTX2 的尺寸/级数由容器自述，调用方只提供逻辑句柄与语义。
    #[allow(clippy::too_many_arguments)]
    pub fn apply_ktx2(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        layout: &wgpu::BindGroupLayout,
        globals: &wgpu::Buffer,
        samplers: &[wgpu::Sampler; 6],
        name: &str,
        handle: u64,
        generation: u32,
        ktx2: &[u8],
        semantic: TexSemantic,
        wrap: WrapMode,
    ) -> Result<bool, String> {
        let file = imgio::ktx2::Ktx2File::parse(ktx2)
            .map_err(|e| format!("资源 {name} 的 KTX2 解析失败: {e}"))?;
        if file.layer_count() != 1 || file.face_count() != 1 {
            return Err(format!("资源 {name} 不是单层 2D 纹理"));
        }
        let (width, height) = (file.width(), file.height());
        if width == 0 || height == 0 {
            return Err(format!("资源 {name} 尺寸为 0"));
        }
        let preferred = self.policy.resolve(self.caps);
        let target = if file.can_transcode_to(imgio_format(preferred))
            && asset_writable_levels(preferred, width, height) > 0
        {
            preferred
        } else {
            TexFormat::Rgba8
        };
        if !file.can_transcode_to(imgio_format(target)) {
            return Err(format!("资源 {name} 无法转码到 {target:?}"));
        }
        if let Some(e) = self.entries.get(&handle) {
            if e.generation == generation
                && e.width == width
                && e.height == height
                && e.storage == target
            {
                return Ok(false);
            }
        }
        let mut owned: Vec<(u32, u32, Vec<u8>)> = Vec::with_capacity(file.level_count() as usize);
        // UASTC → ETC2 直转（basisu 低层快路径）在 64×64 对拍图硬边/蓝通道上单通道差到 70，
        // 且不受 `TranscodeOptions.high_quality` 影响（ETC2_RGBA 分支不走该标志）。这里对
        // UASTC 源改走「UASTC → RGBA8 → imgio ETC2 RGBA High 编码」：实测同图 max 差 70→13、
        // PSNR 33.85→42.26 dB。只影响 ETC2 目标（GLES 老机/无 BC7·ASTC 的设备，一次性纹理装载）；
        // ETC1S 源与 BC7/ASTC 目标仍走各自直转，不改热路径。
        let uastc_to_etc2 = target == TexFormat::Etc2Rgba8
            && matches!(file.tex_format(), Some(imgio::basis::BasisTexFormat::UastcLdr4x4));
        for level in 0..file.level_count() {
            let (w, h) = file.level_dim(level);
            let data = if uastc_to_etc2 {
                let rgba = file
                    .transcode_to_buffer(level, 0, 0, imgio::Format::Rgba8Unorm)
                    .map_err(|e| format!("资源 {name} 第 {level} 级转 RGBA8 失败: {e}"))?;
                let surface = imgio::Surface::new(imgio::Format::Rgba8Unorm, w, h, &rgba)
                    .map_err(|e| format!("资源 {name} 第 {level} 级 RGBA8 surface 失败: {e}"))?;
                imgio::encode_to_buffer(
                    &surface,
                    imgio_format(TexFormat::Etc2Rgba8),
                    &imgio::EncodeOptions { quality: imgio::Quality::High, ..Default::default() },
                )
                .map_err(|e| format!("资源 {name} 第 {level} 级 ETC2 重编码失败: {e}"))?
            } else {
                file.transcode_to_buffer(level, 0, 0, imgio_format(target))
                    .map_err(|e| format!("资源 {name} 第 {level} 级转码失败: {e}"))?
            };
            owned.push((w, h, data.to_vec()));
        }
        let fallback = target != preferred;
        if fallback {
            self.fallbacks += 1;
        }
        let levels: Vec<(u32, u32, &[u8])> =
            owned.iter().map(|(w, h, d)| (*w, *h, d.as_slice())).collect();
        self.install(
            device,
            queue,
            layout,
            globals,
            samplers,
            Install {
                handle,
                name,
                width,
                height,
                semantic,
                wrap,
                generation,
                storage: target,
                decoded: fallback,
                levels,
            },
        )?;
        Ok(true)
    }

    /// 加载期资源带：逐条解析、选档、上传。幂等（同 generation 命中即跳过）。
    ///
    /// 返回 `(上传/重写数, 命中跳过数, 拒收数)`。
    pub fn apply_bundle(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        layout: &wgpu::BindGroupLayout,
        globals: &wgpu::Buffer,
        samplers: &[wgpu::Sampler; 6],
        bundle: &AssetBundle,
    ) -> (u32, u32, u32) {
        let (mut up, mut skip, mut rej) = (0u32, 0u32, 0u32);
        for entry in bundle.entries() {
            match self.install_entry(device, queue, layout, globals, samplers, entry) {
                Ok(true) => up += 1,
                Ok(false) => skip += 1,
                Err(_) => {
                    self.rejected += 1;
                    rej += 1;
                }
            }
        }
        if up > 0 {
            self.evict_to_budget();
        }
        (up, skip, rej)
    }

    fn install_entry(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        layout: &wgpu::BindGroupLayout,
        globals: &wgpu::Buffer,
        samplers: &[wgpu::Sampler; 6],
        entry: &AssetEntry,
    ) -> Result<bool, String> {
        if entry.validate().is_err() {
            return Err(format!("资源 {} 元信息非法", entry.name));
        }
        let target = self.policy.resolve(self.caps);
        // 目标档没有变体 ⇒ 沿阶梯找**本端可建**的变体；都没有就把最好的那个解回 RGBA8。
        // 压缩格式还要求 base 宽高是 4 的倍数（wgpu 拷贝对齐），否则同样算不可用。
        let (storage, decoded) = match pick_variant(entry, target, self.caps) {
            Some(s) if asset_writable_levels(s, entry.width, entry.height) > 0 => (s, false),
            _ => (TexFormat::Rgba8, true),
        };
        if let Some(e) = self.entries.get(&entry.handle) {
            if e.generation == entry.generation
                && e.width == entry.width
                && e.height == entry.height
                && e.storage == storage
            {
                return Ok(false);
            }
        }
        let levels: Vec<(u32, u32, &[u8])> = if decoded {
            // 旧资源带的回落只认 RGBA8 变体：压缩载荷的端内解码器（texcodec）已随
            // KTX2 链路退场，压缩资源应离线打成 KTX2 走 [`Self::apply_ktx2`]。
            let src = entry
                .variant(TexFormat::Rgba8)
                .ok_or_else(|| format!("资源 {} 无 RGBA8 变体（压缩资源需走 KTX2）", entry.name))?;
            let mut out = Vec::with_capacity(src.levels.len());
            for (i, data) in src.levels.iter().enumerate() {
                let (w, h) = asset_level_dims(entry.width, entry.height, i as u32);
                out.push((w, h, premultiply_rgba8(data).unwrap_or_else(|| data.to_vec())));
            }
            self.fallbacks += 1;
            // 解码产物是局部所有权，单独走一条安装路径。
            return self.install_owned(
                device, queue, layout, globals, samplers, entry, TexFormat::Rgba8, true, out,
            );
        } else if storage == TexFormat::Rgba8 {
            // 旧资源带直接带 RGBA8（直通 alpha）：预乘后上传，与 KTX2/内联路径同口径。
            let src = entry
                .variant(TexFormat::Rgba8)
                .expect("pick_variant 只返回存在的变体");
            let mut out = Vec::with_capacity(src.levels.len());
            for (i, data) in src.levels.iter().enumerate() {
                let (w, h) = asset_level_dims(entry.width, entry.height, i as u32);
                out.push((w, h, premultiply_rgba8(data).unwrap_or_else(|| data.to_vec())));
            }
            return self.install_owned(
                device, queue, layout, globals, samplers, entry, TexFormat::Rgba8, false, out,
            );
        } else {
            entry
                .variant(storage)
                .expect("pick_variant 只返回存在的变体")
                .levels
                .iter()
                .enumerate()
                .map(|(i, d)| {
                    let (w, h) = asset_level_dims(entry.width, entry.height, i as u32);
                    (w, h, d.as_slice())
                })
                .collect()
        };
        self.install(
            device,
            queue,
            layout,
            globals,
            samplers,
            Install {
                handle: entry.handle,
                name: &entry.name,
                width: entry.width,
                height: entry.height,
                semantic: entry.semantic,
                wrap: entry.wrap,
                generation: entry.generation,
                storage,
                decoded: false,
                levels,
            },
        )?;
        Ok(true)
    }

    #[allow(clippy::too_many_arguments)]
    fn install_owned(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        layout: &wgpu::BindGroupLayout,
        globals: &wgpu::Buffer,
        samplers: &[wgpu::Sampler; 6],
        entry: &AssetEntry,
        storage: TexFormat,
        decoded: bool,
        owned: Vec<(u32, u32, Vec<u8>)>,
    ) -> Result<bool, String> {
        let levels: Vec<(u32, u32, &[u8])> =
            owned.iter().map(|(w, h, d)| (*w, *h, d.as_slice())).collect();
        self.install(
            device,
            queue,
            layout,
            globals,
            samplers,
            Install {
                handle: entry.handle,
                name: &entry.name,
                width: entry.width,
                height: entry.height,
                semantic: entry.semantic,
                wrap: entry.wrap,
                generation: entry.generation,
                storage,
                decoded,
                levels,
            },
        )?;
        Ok(true)
    }

    /// 上传/重写一张 RGBA8 纹理（旧帧内联路径，**全不透明时恒无损**）。
    ///
    /// 入参是直通 alpha（编码侧 `argbToRgba` 口径）；这里统一预乘后上传，
    /// 与 KTX2 资源、旧 Canvas 的预乘 `Bitmap` 保持同一过滤/混合空间。
    /// 这条路径保留是为了兼容「字节随帧走」的老合同；新代码应走 [`Self::apply_bundle`]。
    #[allow(clippy::too_many_arguments)]
    pub fn upsert_rgba8(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        layout: &wgpu::BindGroupLayout,
        globals: &wgpu::Buffer,
        samplers: &[wgpu::Sampler; 6],
        id: u64,
        width: u32,
        height: u32,
        pixels: &[u8],
    ) -> bool {
        if width == 0 || height == 0 || pixels.len() != width as usize * height as usize * 4 {
            self.rejected += 1;
            return false;
        }
        let expect = TexFormat::Rgba8.chain_bytes(width, height);
        if expect > self.budget_bytes {
            self.rejected += 1;
            return false;
        }
        // 同 id 同尺寸同代（内联路径无 generation 概念，视为 0）⇒ 原地重写。
        // 直通 alpha 入参先预乘：全不透明时零拷贝，半透明时分配一份预乘副本。
        let premul = premultiply_rgba8(pixels);
        let base: &[u8] = premul.as_deref().unwrap_or(pixels);
        let hash = hash64(base);
        // CAP-40 早退：同 id / 同尺寸 / 同存储 / 同内容（逐字节复核）⇒ 只刷新 LRU，不重建 mip、
        // 不重写 GPU（编码侧周期重发同一张图时不再每帧白烧一次 CPU 建链 + 上传）。
        if let Some(e) = self.entries.get(&id) {
            let same = e.storage == TexFormat::Rgba8
                && e.width == width
                && e.height == height
                && e.generation == 0
                && e.semantic == TexSemantic::Linear
                && e.wrap == WrapMode::Clamp
                && e.content_hash == hash
                && e.cpu_base.as_deref().map_or(true, |b| b == base);
            if same {
                let frame = self.frame;
                let e = self.entries.get_mut(&id).expect("checked above");
                e.last_used = frame;
                self.touched += 1;
                return true;
            }
        }
        let chain = build_mip_chain(width, height, base);
        let mut levels: Vec<(u32, u32, &[u8])> = Vec::with_capacity(chain.len() + 1);
        levels.push((width, height, base));
        for (w, h, d) in &chain {
            levels.push((*w, *h, d.as_slice()));
        }
        let installed = self.install(
            device,
            queue,
            layout,
            globals,
            samplers,
            Install {
                handle: id,
                name: "",
                width,
                height,
                semantic: TexSemantic::Linear,
                wrap: WrapMode::Clamp,
                generation: 0,
                storage: TexFormat::Rgba8,
                decoded: false,
                levels,
            },
        );
        match installed {
            Ok(()) => true, // install 内部已累计 uploaded
            Err(_) => {
                self.rejected += 1;
                false
            }
        }
    }

    /// v5 脏矩形补丁：把 `w×h` 的 RGBA8 像素写到已驻留纹理 base 层的 `(x, y)`。
    ///
    /// 只改 base 层：`generation`、`bytes`、`base_bytes` 均不变，`last_used` 刷新到本帧，
    /// 派生 mip 链置 `mip_stale`（本方法不重建链）。以下任一条件不满足即
    /// [`PatchOutcome::Miss`]，不写像素、不新建纹理、不改账：
    /// - 条目已存在，且 `tex_w/tex_h` 与该条目全尺寸一致；
    /// - 存储类为 [`TexFormat::Rgba8`]（Linear / Srgb 语义都可补丁）；
    /// - `w/h > 0`、`x + w <= tex_w`、`y + h <= tex_h`；
    /// - `pixels.len() == w * h * 4`（按 `w*4` 字节/行紧密排放）。
    #[allow(clippy::too_many_arguments)]
    pub fn patch_rgba8(
        &mut self,
        queue: &wgpu::Queue,
        id: u64,
        tex_w: u32,
        tex_h: u32,
        x: u32,
        y: u32,
        w: u32,
        h: u32,
        pixels: &[u8],
    ) -> PatchOutcome {
        let Some(e) = self.entries.get(&id) else {
            self.rejected += 1;
            return PatchOutcome::Miss;
        };
        let expect = u64::from(w) * u64::from(h) * 4;
        let fits = w > 0
            && h > 0
            && e.storage == TexFormat::Rgba8
            && e.width == tex_w
            && e.height == tex_h
            && u64::from(x) + u64::from(w) <= u64::from(e.width)
            && u64::from(y) + u64::from(h) <= u64::from(e.height)
            && expect == pixels.len() as u64;
        if !fits {
            self.rejected += 1;
            return PatchOutcome::Miss;
        }
        let frame = self.frame;
        // 补丁入参同样是直通 alpha：写进预乘纹理前先预乘，口径与整幅上传一致。
        let premul = premultiply_rgba8(pixels);
        let pixels = premul.as_deref().unwrap_or(pixels);
        let e = self.entries.get_mut(&id).expect("checked above");
        queue.write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &e.texture,
                mip_level: 0,
                origin: wgpu::Origin3d { x, y, z: 0 },
                aspect: wgpu::TextureAspect::All,
            },
            pixels,
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(w * 4),
                rows_per_image: Some(h),
            },
            wgpu::Extent3d {
                width: w,
                height: h,
                depth_or_array_layers: 1,
            },
        );
        e.last_used = frame;
        // CAP-40：把补丁合入 CPU base 副本并同步重算/重写派生 mip 链，清 stale —— 否则独立
        // 纹理的 Linear mipmap 采样（缩放立绘/CBG）会一直采到补丁前的旧高层像素（残影）。
        let width = e.width;
        let height = e.height;
        let levels = e.levels;
        if let Some(base) = e.cpu_base.as_mut() {
            let row_bytes = w as usize * 4;
            let stride = width as usize * 4;
            for row in 0..h as usize {
                let src = &pixels[row * row_bytes..(row + 1) * row_bytes];
                let dst_off = (y as usize + row) * stride + x as usize * 4;
                base[dst_off..dst_off + row_bytes].copy_from_slice(src);
            }
        }
        if let Some(base) = e.cpu_base.as_deref() {
            let chain = build_mip_chain(width, height, base);
            let max_writes = (levels as usize).saturating_sub(1);
            for (i, (lw, lh, data)) in chain.iter().take(max_writes).enumerate() {
                write_level(queue, &e.texture, (i + 1) as u32, *lw, *lh, TexFormat::Rgba8, data);
            }
            e.content_hash = hash64(base);
            e.mip_stale = false;
        } else {
            // 单级纹理没有派生链可陈旧；多级却无 CPU base 不应发生（仅为保守起见保留标记）。
            e.mip_stale = levels > 1;
        }
        PatchOutcome::Applied
    }

    #[allow(clippy::too_many_arguments)]
    fn install(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        layout: &wgpu::BindGroupLayout,
        globals: &wgpu::Buffer,
        samplers: &[wgpu::Sampler; 6],
        spec: Install<'_>,
    ) -> Result<(), String> {
        let writable = asset_writable_levels(spec.storage, spec.width, spec.height);
        let level_count = spec.levels.len().min(writable as usize) as u32;
        if level_count == 0 {
            return Err(format!("资源 {} 的 {:?} 不可上传（块对齐/级数）", spec.name, spec.storage));
        }
        let bytes = asset_upload_bytes(spec.storage, spec.width, spec.height);
        if bytes > self.budget_bytes {
            return Err(format!(
                "资源 {} 单张 {} B 超过预算 {} B",
                spec.name, bytes, self.budget_bytes
            ));
        }
        let format = wgpu_format(spec.storage, spec.semantic);

        // 同句柄：尺寸/格式/环绕一致 ⇒ 复用纹理与 bind group，只重写像素（换代最常见形态）。
        let reuse = self
            .entries
            .get(&spec.handle)
            .map(|e| (e.width, e.height, e.format, e.wrap) == (spec.width, spec.height, format, spec.wrap))
            .unwrap_or(false);
        if reuse {
            let e = self.entries.get(&spec.handle).expect("checked");
            for (i, (w, h, d)) in spec.levels.iter().take(level_count as usize).enumerate() {
                write_level(queue, &e.texture, i as u32, *w, *h, spec.storage, d);
            }
            let base = spec.storage.surface_bytes(spec.width, spec.height);
            let e = self.entries.get_mut(&spec.handle).expect("checked");
            let old = e.bytes;
            e.bytes = bytes;
            e.base_bytes = base;
            e.generation = spec.generation;
            e.decoded = spec.decoded;
            e.wrap = spec.wrap;
            e.semantic = spec.semantic;
            e.last_used = self.frame;
            e.mip_stale = false;
            if spec.storage == TexFormat::Rgba8 {
                e.content_hash = hash64(spec.levels[0].2);
                e.cpu_base = if level_count > 1 {
                    Some(spec.levels[0].2.to_vec())
                } else {
                    None
                };
            } else {
                e.content_hash = 0;
                e.cpu_base = None;
            }
            self.used_bytes = self.used_bytes.saturating_sub(old) + bytes;
            self.peak_bytes = self.peak_bytes.max(self.used_bytes);
            self.uploaded += 1;
            return Ok(());
        }
        if let Some(old) = self.entries.remove(&spec.handle) {
            self.used_bytes = self.used_bytes.saturating_sub(old.bytes);
        }
        let tex = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("kotera-image"),
            size: wgpu::Extent3d {
                width: spec.width,
                height: spec.height,
                depth_or_array_layers: 1,
            },
            mip_level_count: level_count,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
            texture_binding_view_dimension: Some(wgpu::TextureViewDimension::D2),
        });
        for (i, (w, h, d)) in spec.levels.iter().take(level_count as usize).enumerate() {
            write_level(queue, &tex, i as u32, *w, *h, spec.storage, d);
        }
        let view = tex.create_view(&Default::default());
        let wrap_i = wrap_index(spec.wrap);
        let bind_group = make_bind_group(
            device,
            layout,
            globals,
            &view,
            &samplers[wrap_i * SAMPLER_TIERS],
        );
        let bind_group_point = make_bind_group(
            device,
            layout,
            globals,
            &view,
            &samplers[wrap_i * SAMPLER_TIERS + 1],
        );
        self.entries.insert(
            spec.handle,
            ImageTex {
                name: spec.name.to_string(),
                width: spec.width,
                height: spec.height,
                storage: spec.storage,
                format,
                semantic: spec.semantic,
                wrap: spec.wrap,
                levels: level_count,
                texture: tex,
                bind_group,
                bind_group_point,
                bytes,
                base_bytes: spec.storage.surface_bytes(spec.width, spec.height),
                generation: spec.generation,
                decoded: spec.decoded,
                last_used: self.frame,
                mip_stale: false,
                cpu_base: if spec.storage == TexFormat::Rgba8 && level_count > 1 {
                    Some(spec.levels[0].2.to_vec())
                } else {
                    None
                },
                content_hash: if spec.storage == TexFormat::Rgba8 {
                    hash64(spec.levels[0].2)
                } else {
                    0
                },
            },
        );
        self.used_bytes += bytes;
        self.peak_bytes = self.peak_bytes.max(self.used_bytes);
        self.uploaded += 1;
        Ok(())
    }

    /// 仅触摸（LRU 刷新）。纹理不在 ⇒ `false`（调用方跳过该 quad，下一帧编码侧会带字节重传）。
    pub fn touch(&mut self, id: u64) -> bool {
        match self.entries.get_mut(&id) {
            Some(e) => {
                e.last_used = self.frame;
                self.touched += 1;
                true
            }
            None => {
                self.rejected += 1;
                false
            }
        }
    }

    /// 取 bind group（只读；触摸由 [Self::touch] 单独做）。缺失 ⇒ `None`。
    /// CAP-42：`point=true` 取最近邻档，`false` 取双线性 + 三线性 mip 档。
    pub fn bind_group_for(&self, id: u64, point: bool) -> Option<&wgpu::BindGroup> {
        self.entries
            .get(&id)
            .map(|e| if point { &e.bind_group_point } else { &e.bind_group })
    }

    /// 该纹理的实际尺寸（诊断 / 测试用）。
    pub fn size_of(&self, id: u64) -> Option<(u32, u32)> {
        self.entries.get(&id).map(|e| (e.width, e.height))
    }

    /// 该纹理的存储类与落盘格式（诊断 / 测试用）。
    pub fn format_of(&self, id: u64) -> Option<(TexFormat, wgpu::TextureFormat, u32, u64)> {
        self.entries
            .get(&id)
            .map(|e| (e.storage, e.format, e.levels, e.bytes))
    }

    /// 该纹理是否因缺档回落（诊断用）。
    pub fn decoded_of(&self, id: u64) -> Option<bool> {
        self.entries.get(&id).map(|e| e.decoded)
    }

    /// 该纹理的资源代号（诊断 / 测试用）。
    pub fn generation_of(&self, id: u64) -> Option<u32> {
        self.entries.get(&id).map(|e| e.generation)
    }

    /// 该纹理的派生 mip 链是否因 v5 脏补丁而 stale（诊断 / 测试用）。
    pub fn mip_stale_of(&self, id: u64) -> Option<bool> {
        self.entries.get(&id).map(|e| e.mip_stale)
    }

    /// 诊断 / 测试：取 CPU 侧重建的 mip 链某一级 `(level, x, y)` 的 RGBA8 像素（RGBA8 条目）。
    ///
    /// 内容与 `patch_rgba8` 实际重写进 GPU 高层的是同一份 `build_mip_chain` 输出，用于断言
    /// 补丁后高层确实不再是旧颜色（CAP-40 验收）。
    pub fn mip_pixel_of(&self, id: u64, level: u32, x: u32, y: u32) -> Option<[u8; 4]> {
        let e = self.entries.get(&id)?;
        let base = e.cpu_base.as_deref()?;
        if level == 0 {
            if x >= e.width || y >= e.height {
                return None;
            }
            let i = ((y * e.width + x) * 4) as usize;
            return Some([base[i], base[i + 1], base[i + 2], base[i + 3]]);
        }
        let chain = build_mip_chain(e.width, e.height, base);
        let (lw, lh, d) = chain.get((level - 1) as usize)?;
        if x >= *lw || y >= *lh {
            return None;
        }
        let i = ((y * *lw + x) * 4) as usize;
        Some([d[i], d[i + 1], d[i + 2], d[i + 3]])
    }

    /// 该纹理最近一次上传 / 触摸 / 补丁时的帧号（诊断 / 测试用）。
    pub fn last_used_of(&self, id: u64) -> Option<u64> {
        self.entries.get(&id).map(|e| e.last_used)
    }

    /// 一条目的可读描述（JNI `imageStats` / demo 对拍用）。
    pub fn entry_summary(&self, id: u64) -> Option<String> {
        self.entries.get(&id).map(|e| {
            format!(
                "{} {:#x} {}x{} {:?} {} mips {} B{}",
                if e.name.is_empty() { "<inline>" } else { &e.name },
                id,
                e.width,
                e.height,
                e.storage,
                e.levels,
                e.bytes,
                match e.semantic {
                    TexSemantic::Linear => "",
                    TexSemantic::Srgb => " srgb",
                }
            )
        })
    }

    /// 该纹理的环绕模式（诊断 / 测试用）。
    pub fn wrap_of(&self, id: u64) -> Option<WrapMode> {
        self.entries.get(&id).map(|e| e.wrap)
    }

    /// 一行诊断（demo / 日志用）。
    pub fn describe(&self) -> String {
        let c = self.format_counts();
        format!(
            "images={} bytes={} (base={}) peak={} rgba8={} etc2={} astc={} bc7={} caps[{}]",
            self.entries.len(),
            self.used_bytes,
            self.base_bytes(),
            self.peak_bytes,
            c[0],
            c[1],
            c[2],
            c[3],
            self.caps.describe()
        )
    }
}

/// 在「本端可建」的变体里选一档，优先 `target`。没有可用变体 ⇒ `None`（调用方回落解码）。
///
/// **`Rgba8` 目标只认 RGBA8 变体**：它是「无损」语义（能力全缺或显式 Force），
/// 拿压缩变体顶上会悄悄变成有损。缺 RGBA8 变体就让调用方解码回落，并在统计里记一笔。
pub fn pick_variant(entry: &AssetEntry, target: TexFormat, caps: PlatformCaps) -> Option<TexFormat> {
    if target == TexFormat::Rgba8 {
        return entry.variant(TexFormat::Rgba8).map(|_| TexFormat::Rgba8);
    }
    if entry.variant(target).is_some() && caps.supports(target) {
        return Some(target);
    }
    FORMAT_LADDER
        .into_iter()
        .filter(|f| caps.supports(*f))
        .find(|f| entry.variant(*f).is_some())
}

/// `(存储类, 语义)` → 落盘格式。
pub fn wgpu_format(storage: TexFormat, semantic: TexSemantic) -> wgpu::TextureFormat {
    use wgpu::TextureFormat as W;
    match (storage, semantic) {
        (TexFormat::Rgba8, TexSemantic::Linear) => W::Rgba8Unorm,
        (TexFormat::Rgba8, TexSemantic::Srgb) => W::Rgba8UnormSrgb,
        (TexFormat::Bc7, TexSemantic::Linear) => W::Bc7RgbaUnorm,
        (TexFormat::Bc7, TexSemantic::Srgb) => W::Bc7RgbaUnormSrgb,
        (TexFormat::Etc2Rgba8, TexSemantic::Linear) => W::Etc2Rgba8Unorm,
        (TexFormat::Etc2Rgba8, TexSemantic::Srgb) => W::Etc2Rgba8UnormSrgb,
        (TexFormat::Astc4x4, TexSemantic::Linear) => W::Astc {
            block: wgpu::AstcBlock::B4x4,
            channel: wgpu::AstcChannel::Unorm,
        },
        (TexFormat::Astc4x4, TexSemantic::Srgb) => W::Astc {
            block: wgpu::AstcBlock::B4x4,
            channel: wgpu::AstcChannel::UnormSrgb,
        },
    }
}

/// 采样档数（CAP-42：每档 WrapMode 下 Linear / Nearest 两套采样器）。
pub const SAMPLER_TIERS: usize = 2;

fn wrap_index(wrap: WrapMode) -> usize {
    match wrap {
        WrapMode::Clamp => 0,
        WrapMode::Repeat => 1,
        WrapMode::MirrorRepeat => 2,
    }
}

/// 写一级 mip 的像素。行字节按存储类算（压缩块行 = `ceil(w/4)*block_bytes`）。
fn write_level(
    queue: &wgpu::Queue,
    tex: &wgpu::Texture,
    level: u32,
    w: u32,
    h: u32,
    storage: TexFormat,
    pixels: &[u8],
) {
    let block = storage.block_dim();
    queue.write_texture(
        wgpu::TexelCopyTextureInfo {
            texture: tex,
            mip_level: level,
            origin: wgpu::Origin3d::ZERO,
            aspect: wgpu::TextureAspect::All,
        },
        pixels,
        wgpu::TexelCopyBufferLayout {
            offset: 0,
            // 压缩格式的「行」是**块行**：`bytes_per_row` 按块算，`rows_per_image` 也是块行数
            // （按 texel 行数传会把整幅图斜切成条带 —— R13 对拍时踩过）。
            bytes_per_row: Some(storage.row_bytes(w)),
            rows_per_image: Some(h.div_ceil(block)),
        },
        wgpu::Extent3d {
            width: w,
            height: h,
            depth_or_array_layers: 1,
        },
    );
}

fn make_bind_group(
    device: &wgpu::Device,
    layout: &wgpu::BindGroupLayout,
    globals: &wgpu::Buffer,
    view: &wgpu::TextureView,
    sampler: &wgpu::Sampler,
) -> wgpu::BindGroup {
    device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("kotera-image-bind-group"),
        layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: globals.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: wgpu::BindingResource::TextureView(view),
            },
            wgpu::BindGroupEntry {
                binding: 2,
                resource: wgpu::BindingResource::Sampler(sampler),
            },
        ],
    })
}

// ---------------------------------------------------------------------------
// CPU 侧 mip 生成（RGBA8 直通 alpha；预乘空间平均后反预乘）
// ---------------------------------------------------------------------------

/// mip 层数：与**线格式同源**（[`frame_ir::asset_mip_levels`]），不再各算一份。
///
/// 两处口径一旦分岔，就会出现「包里有 6 级、纹理建 5 级」的静默半上传。
pub fn mip_levels(width: u32, height: u32) -> u32 {
    asset_mip_levels(width, height)
}

/// 直通 alpha RGBA8 图 → 预乘 alpha。
///
/// 全不透明（alpha 全 255）时返回 `None`，调用方可零拷贝直接用原切片。
/// 预乘在 8 位数值空间做（与 Android `Bitmap` 默认 `premultiplied` 一致），
/// 这样硬件线性过滤、mip 生成、压缩块插值全都在预乘空间，透明像素的 RGB
/// 不会混进可见边缘（旧 Canvas 的 Bitmap 本身就是预乘存储）。
pub fn premultiply_rgba8(pixels: &[u8]) -> Option<Vec<u8>> {
    if pixels.chunks_exact(4).all(|p| p[3] == 255) {
        return None;
    }
    let mut out = Vec::with_capacity(pixels.len());
    for p in pixels.chunks_exact(4) {
        let a = p[3] as u32;
        out.push(((p[0] as u32 * a + 127) / 255) as u8);
        out.push(((p[1] as u32 * a + 127) / 255) as u8);
        out.push(((p[2] as u32 * a + 127) / 255) as u8);
        out.push(p[3]);
    }
    Some(out)
}

/// 一级盒式降采样（2×2 平均；奇数边取 floor，最小 1）。
///
/// 输入/输出都是**预乘 alpha**（上传前所有 RGBA8 已预乘、KTX2 打包端已预乘）。
/// 预乘空间直接做四通道平均就是正确的盒式滤波：等价于旧 Canvas 对预乘
/// `Bitmap` 缩小时的加权平均，不会把透明边的 RGB 混进可见区。
fn downsample_premul(width: u32, height: u32, src: &[u8]) -> (u32, u32, Vec<u8>) {
    let w = (width / 2).max(1);
    let h = (height / 2).max(1);
    let mut out = vec![0u8; w as usize * h as usize * 4];
    for y in 0..h {
        for x in 0..w {
            let mut acc = [0u32; 4];
            let mut n = 0u32;
            for dy in 0..2u32 {
                let sy = y * 2 + dy;
                if sy >= height {
                    continue;
                }
                for dx in 0..2u32 {
                    let sx = x * 2 + dx;
                    if sx >= width {
                        continue;
                    }
                    let i = ((sy * width + sx) * 4) as usize;
                    for ch in 0..4 {
                        acc[ch] += src[i + ch] as u32;
                    }
                    n += 1;
                }
            }
            let i = ((y * w + x) * 4) as usize;
            let n = n.max(1);
            for ch in 0..4 {
                out[i + ch] = ((acc[ch] + n / 2) / n) as u8;
            }
        }
    }
    (w, h, out)
}

/// 生成 level 1..n 的整条 mip 链（不含 level 0，那一级就是入参本身）。
pub fn build_mip_chain(width: u32, height: u32, pixels: &[u8]) -> Vec<(u32, u32, Vec<u8>)> {
    let levels = asset_mip_levels(width, height);
    let mut chain: Vec<(u32, u32, Vec<u8>)> = Vec::with_capacity(levels.saturating_sub(1) as usize);
    let (mut w, mut h) = (width, height);
    for _ in 1..levels {
        // 上一级就是输入（第一级用入参切片）—— 不复制 base 图，省一次整幅 memcpy。
        let src: &[u8] = match chain.last() {
            Some((_, _, data)) => data,
            None => pixels,
        };
        let (nw, nh, next) = downsample_premul(w, h, src);
        chain.push((nw, nh, next));
        w = nw;
        h = nh;
    }
    chain
}

/// 纯淘汰策略：给定 `(id, last_used, bytes)` 快照与预算，返回要淘汰的 id（最久未用优先）。
///
/// **本帧用过的（`last_used == frame`）永不入选**：它们正要被这一帧的 draw 引用，
/// 淘汰就是「画面缺一块」。当只剩本帧条目时直接停手 ⇒ 允许暂时超额。
///
/// 独立成纯函数是为了不依赖 GPU 就能钉死策略（`lru_victims_*` 单测）。
pub fn victims(
    entries: &[(u64, u64, u64)],
    used_bytes: u64,
    budget_bytes: u64,
    frame: u64,
) -> Vec<u64> {
    if used_bytes <= budget_bytes {
        return Vec::new();
    }
    let mut order: Vec<&(u64, u64, u64)> =
        entries.iter().filter(|(_, last, _)| *last < frame).collect();
    order.sort_by_key(|(_, last, _)| *last);
    let mut over = used_bytes - budget_bytes;
    let mut out = Vec::new();
    for (id, _, bytes) in order {
        if over == 0 {
            break;
        }
        out.push(*id);
        over = over.saturating_sub(*bytes);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lru_victims_prefers_oldest_first() {
        // 预算 100，已用 300，三个条目分别在第 1/2/3 帧最后一次使用，当前帧 4。
        let entries = [(10u64, 1u64, 100u64), (20, 2, 100), (30, 3, 100)];
        let v = victims(&entries, 300, 100, 4);
        // 需要淘汰 200 B ⇒ 最久未用的两个
        assert_eq!(v, vec![10, 20]);
    }

    #[test]
    fn lru_victims_never_drops_current_frame_entries() {
        // 只剩本帧条目 ⇒ 一个都不淘汰（宁可暂时超额，也不让这一帧缺图）
        let entries = [(10u64, 4u64, 100u64), (20, 4, 100)];
        assert!(victims(&entries, 200, 100, 4).is_empty());
        // 混合：只淘汰陈旧的那个，本帧的留下
        let entries = [(10u64, 3u64, 100u64), (20, 4, 100)];
        assert_eq!(victims(&entries, 200, 100, 4), vec![10]);
    }

    #[test]
    fn lru_victims_noop_under_budget() {
        let entries = [(10u64, 1u64, 100u64)];
        assert!(victims(&entries, 100, 100, 2).is_empty());
    }

    #[test]
    fn caps_ladder_is_bc7_astc_etc2_rgba() {
        let all = PlatformCaps { bc: true, astc: true, etc2: true };
        assert_eq!(all.pick(), TexFormat::Bc7);
        let mobile = PlatformCaps { bc: false, astc: true, etc2: true };
        assert_eq!(mobile.pick(), TexFormat::Astc4x4);
        let gles = PlatformCaps { bc: false, astc: false, etc2: true };
        assert_eq!(gles.pick(), TexFormat::Etc2Rgba8);
        let none = PlatformCaps::default();
        assert_eq!(none.pick(), TexFormat::Rgba8);
    }

    #[test]
    fn forced_policy_degrades_to_caps() {
        let mobile = PlatformCaps { bc: false, astc: true, etc2: true };
        assert_eq!(FormatPolicy::Force(TexFormat::Bc7).resolve(mobile), TexFormat::Astc4x4);
        assert_eq!(
            FormatPolicy::Force(TexFormat::Rgba8).resolve(mobile),
            TexFormat::Rgba8
        );
        assert_eq!(FormatPolicy::Auto.resolve(mobile), TexFormat::Astc4x4);
    }

    #[test]
    fn semantic_maps_to_srgb_format() {
        assert_eq!(
            wgpu_format(TexFormat::Bc7, TexSemantic::Srgb),
            wgpu::TextureFormat::Bc7RgbaUnormSrgb
        );
        assert_eq!(
            wgpu_format(TexFormat::Astc4x4, TexSemantic::Linear),
            wgpu::TextureFormat::Astc {
                block: wgpu::AstcBlock::B4x4,
                channel: wgpu::AstcChannel::Unorm,
            }
        );
        assert_eq!(
            wgpu_format(TexFormat::Rgba8, TexSemantic::Srgb),
            wgpu::TextureFormat::Rgba8UnormSrgb
        );
    }

    #[test]
    fn compressed_chain_is_at_most_a_quarter_of_rgba8() {
        // 1024×1400 立绘：RGBA8 链 ≈ 7.6 MB；BC7/ASTC 链 ≈ 1.9 MB ⇒ −75%。
        let w = 1024u32;
        let h = 1400u32;
        let rgba = TexFormat::Rgba8.chain_bytes(w, h);
        let bc7 = TexFormat::Bc7.chain_bytes(w, h);
        let astc = TexFormat::Astc4x4.chain_bytes(w, h);
        let etc2 = TexFormat::Etc2Rgba8.chain_bytes(w, h);
        assert!(bc7 * 4 <= rgba + 4096, "bc7 {bc7} vs rgba {rgba}");
        assert_eq!(bc7, astc);
        assert!(etc2 * 5 <= rgba * 3, "etc2 {etc2} vs rgba {rgba}");
        // 目标：峰值显存 −60% 以上（BC7/ASTC −75%，ETC2 −62.5%）。
        assert!((rgba - astc) as f64 / rgba as f64 > 0.6);
        assert!((rgba - etc2) as f64 / rgba as f64 > 0.6);
    }
}
