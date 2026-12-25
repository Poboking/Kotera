//! FrameIR v2 —— Kotlin 叙事层与 Rust wgpu 渲染核心之间的**扁平帧合同**。
//!
//! # 为什么是扁平字节缓冲
//!
//! 铁律（CONTRACT-WGPU-RENDER §0）：单生产者、零跨线程对象。VM/泵线程产出
//! `DrawCmd` 后由**唯一写者**编码进一块连续字节缓冲，Rust 渲染线程只读这块缓冲，
//! 两侧不共享任何对象、不互相回调。因此本 crate 零依赖：不引 serde、不引 bytemuck，
//! 全部按 little-endian 手写读写 —— 合同一旦发布，字节序就是唯一权威。
//!
//! # 布局（v2，全部 little-endian；权威正文 = CONTRACT-WGPU-RENDER §13）
//!
//! ```text
//! Header (v2 = 128 B；前 96 B 与 v1 逐字段同位)
//!   0   u32 magic         = 0x46524757（字节 'W','G','R','F'）
//!   4   u16 version       = 2（v1 = 1；其余版本整帧丢弃）
//!   6   u16 flags         = 0（保留）
//!   8   u64 generation    ScreenStateSnapshot.generation；消费侧不一致整帧丢弃
//!   16  u64 screen_key    屏标识哈希（诊断用）
//!   24  u32 canvas_w      逻辑画布宽
//!   28  u32 canvas_h      逻辑画布高
//!   32  u32 bg_color      0xAARRGGBB（straight alpha）
//!   36  f32 cam_l         **设备空间**可见矩形（原点左上，y 向下）
//!   40  f32 cam_t
//!   44  f32 cam_r
//!   48  f32 cam_b
//!   52  u32 n_uploads
//!   56  u32 n_glyphs
//!   60  u32 n_quads
//!   64  u32 n_rects
//!   68  u32 n_gradients
//!   72  u32 upload_bytes
//!   76  u32 n_specs        需要渲染核心自建字形的规格数（SDF 源）
//!   80  u32 n_fonts        保留（字体走带外 register_font，不在帧内传字节）
//!   84  u32 reserved0      v2 仍全 0（v1 前缀保持可读）
//!   88  u32 reserved1
//!   92  u32 reserved2
//!   96  f32 viewport_x     逻辑画布中内容矩形左上角
//!   100 f32 viewport_y
//!   104 f32 viewport_w     缺省 = canvas_w
//!   108 f32 viewport_h     缺省 = canvas_h
//!   112 f32 content_scale_x 逻辑 → 设备像素缩放（缺省 1）
//!   116 f32 content_scale_y
//!   120 u32 n_cmds         命令流条数（0 = 无命令流，按 v1 的 z 稳定排序）
//!   124 u32 reserved3
//! Sections（依次紧排，每段起点 4 字节对齐；upload_data 尾部补齐到 4）
//!   UploadMeta  [n_uploads]   24 B（v1 同）
//!   upload_data [upload_bytes]
//!   GlyphInst   [n_glyphs]    56 B（v1 32 B + clip 20 B + pad 4）
//!   QuadInst    [n_quads]     72 B（v1 48 B + clip 20 B + pad 4）
//!   RectInst    [n_rects]     56 B（v1 32 B + clip 20 B + pad 4）
//!   GradientStop[n_gradients]  8 B
//!   GlyphSpec   [n_specs]     24 B
//!   Cmd         [n_cmds]      16 B（v2 新增）
//! ```
//!
//! # 坐标（v2 唯一口径）
//!
//! `device = (logical - viewport.xy) * content_scale`，`ndc` 由 `cam`（设备空间）张成。
//! viewport = 整画布、scale = 1、cam = (0,0,w,h) 时与 v1 逐位等价。
//!
//! # 裁剪（v2 每实例）
//!
//! `clip` 是**画布空间**的圆角盒 `x0,y0,x1,y1`（`x1<=x0 ∨ y1<=y0` = 不裁剪），`clip_r` 为圆角半径 px。
//! 渲染侧在片元里做圆角矩形距离场裁剪（不依赖 scissor），因此圆角与「实例自带变换」同时成立。
//! 嵌套裁剪的求交由编码侧完成（FrameIR 是扁平线，树在 Kotlin 侧）。
//!
//! # 命令语义
//!
//! 三类实例（glyph / quad / rect）共用一条 instanced 管线：每实例 6 顶点，
//! **一个 draw call 画完整帧**（S0 判据①）。`z` 为 i16，越大越晚画（painter's order），
//! 编码顺序即同 z 内的稳定次序。
//!
//! 颜色一律为 `0xAARRGGBB` 的**直通 alpha**；渲染器在写实例缓冲时预乘
//! （`rgb *= a`），混合方程固定 `src=One, dst=OneMinusSrcAlpha`。
//! 这条与 Java2D `AlphaComposite.SrcOver` 的字节空间合成逐像素等价，
//! 是 S0 逐像素对拍的前提。
//!
//! # 字形标识
//!
//! 字形槽位 id 是 `(字体名, styleMask, 码位, 字号)` 的 FNV-1a 64 哈希（见 [`glyph_id`]），
//! Kotlin 与 Rust 各自独立计算、必须逐位相同。图集分配（`id → page/rect`）由渲染核心
//! 独占；帧里只出现 id，不出现 UV —— 这样 Kotlin 侧不需要知道图集布局，
//! 图集扩容/淘汰时帧合同不变。
//!
//! # 版本策略
//!
//! 解码器接受 `version == 4`（v4 兼容读）与 `version == 5`（当前写出版本）；
//! 其余版本（含 v1/v2/v3）一律 [`FrameError::VersionMismatch`] fail-closed。
//! 只接受 v4 的旧解码器遇 v5 字节同样报 `VersionMismatch(5)` 整帧丢弃。
//! v5 只加不改：头 128→144 B（`n_dirty`/`dirty_flags`/`reserved4`），全部 v4 段之后
//! 追加 `DirtyRect[n_dirty]`（16 B/条，见 [`DirtyRect`] 与 [`upload_flags::DIRTY`]）。
//!
//! 已语义化的 flags（v1 内，不改布局）：
//! - [`upload_flags::PERSISTENT`]：上传条目写的是**独立纹理**（图片/立绘/CBG），不进图集；
//!   零字节条目 = 仅触摸（LRU 刷新）。
//! - [`quad_flags::TEX_STANDALONE`]：四边形引用独立纹理而非图集块。
//!
//! 独立纹理 id 走 [`texture_id`]（资源名 + 尺寸），与图集 id 不同域。

#![forbid(unsafe_code)]

mod asset;

pub use asset::{
    asset_level_dims, asset_mip_levels, asset_upload_bytes, asset_writable_levels, AssetBundle,
    AssetEntry, AssetError, AssetVariant, TexFormat, TexSemantic, WrapMode, ASSET_ENTRY_HEADER,
    ASSET_MAGIC, ASSET_VARIANT_HEADER, ASSET_VERSION,
};

use std::fmt;

pub const MAGIC: u32 = 0x4652_4757; // 'W','G','R','F'
/// 当前写出版本：v5（FrameIR v5 脏段协议，WAVE-18）。
///
/// 解码器同时接受 v4（历史 golden / 迁移夹具兼容读）与 v5；v1/v2/v3 以及
/// 其它未知版本一律 [`FrameError::VersionMismatch`] fail-closed。旧版 v4-only
/// 解码器（只接受 `version == 4`）遇 v5 字节同样报 `VersionMismatch(5)` 整帧丢弃。
pub const VERSION: u16 = 5;
/// 历史版本常量（只用于解码器拒绝、v4 兼容读与旧测试取证）。
pub const VERSION_V1: u16 = 1;
/// 历史版本常量（v2）。
pub const VERSION_V2: u16 = 2;
/// 历史版本常量（v3）。
pub const VERSION_V3: u16 = 3;
/// v4：仍可解码（兼容读），不再是默认写出版本。
pub const VERSION_V4: u16 = 4;
pub const HEADER_SIZE_V1: usize = 96;
/// v4（及 v2/v3）头长。
pub const HEADER_SIZE_V4: usize = 128;
/// 当前 v5 头长 = v4 头 128 B + `n_dirty`/`dirty_flags`/`reserved4` 16 B。
pub const HEADER_SIZE: usize = 144;
/// v5 脏矩形条目定长 16 B。
pub const DIRTY_RECT_SIZE: usize = 16;
/// v5 单帧脏矩形条数硬上限（协议层 fail-closed：超限整帧拒绝，不做病态计数分配）。
/// 设计草案未给具体数值，本 lane 取 4096（64 KiB 脏段），可随契约调整。
pub const MAX_DIRTY_RECTS: u32 = 4096;
pub const UPLOAD_META_SIZE: usize = 24;
pub const GLYPH_INST_SIZE_V1: usize = 32;
pub const QUAD_INST_SIZE_V1: usize = 48;
pub const RECT_INST_SIZE_V1: usize = 32;
pub const GLYPH_INST_SIZE: usize = 56;
pub const QUAD_INST_SIZE: usize = 72;
pub const RECT_INST_SIZE: usize = 56;
pub const GRADIENT_STOP_SIZE: usize = 8;
pub const GLYPH_SPEC_SIZE: usize = 24;
pub const CMD_SIZE: usize = 16;
/// §17.3 文本样式表条目定长 64 B。
pub const TEXT_STYLE_SIZE: usize = 64;
/// v4 文本 run 定长 60 B：v3 的 40 B + 尾部 20 B `clip`（5×f32）。
pub const TEXT_RUN_SIZE: usize = 60;
/// §17.5 注音条目定长 24 B。
pub const RUBY_SIZE: usize = 24;

/// 帧头 `flags`(@6) bit0：quad 颜色矩阵扩展块存在位（CAP-70M）。
///
/// 可选尾段顺序：既有段（含 dirty）→ bit0 颜色矩阵块 → bit1 文本 advances 尾段。
/// 解码器只按置位的已知位顺序消费，未知 flags 位不单独报错（但若启用脏段/可选尾段，
/// 帧尾必须恰好消费完）。
pub const MATRIX_FLAG_BIT: u16 = 0x0001;
/// 头部 `flags`（@6）bit1：文本逐格目标前进宽可选尾段存在（CAP-51/54）。
pub const HEADER_FLAG_TEXT_ADVANCES: u16 = 1 << 1;
/// 一条颜色矩阵 = 4 行 × 5 列 = 20 个 `f32`（80 B LE）。
pub const COLOR_MATRIX_FLOATS: usize = 20;
/// 一条颜色矩阵在帧内的字节长度（20 × f32 LE）。
pub const COLOR_MATRIX_SIZE: usize = COLOR_MATRIX_FLOATS * 4;
/// 单帧颜色矩阵条数硬上限（协议 fail-closed，超限整帧拒收）。
pub const MAX_COLOR_MATRICES: u32 = 4096;
/// quad 矩阵下标侧表的「无矩阵」哨兵值（u32 全 1）。
pub const MATRIX_INDEX_NONE: u32 = u32::MAX;

/// 单帧带逐格 advances 的文本 run 条数硬上限（协议层 fail-closed：超限整帧拒绝）。
pub const MAX_TEXT_ADV_RUNS: u32 = 4096;

/// 单条 run 的 advances 个数硬上限（= 该 run 码点数；超限整帧拒绝）。
pub const MAX_TEXT_ADV_PER_RUN: u32 = 4096;

/// 帧内实例的布局。**可解码布局 = v4 / v5**（v5 脏段协议见 [`DirtyRect`]）；
/// V1/V2/V3 仅保留给历史常量与测试取证，[`Layout::of`] 不再返回它们。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum Layout {
    V1,
    V2,
    V3,
    V4,
    #[default]
    V5,
}

impl Layout {
    pub fn of(version: u16) -> Result<Self, FrameError> {
        match version {
            VERSION => Ok(Self::V5),
            VERSION_V4 => Ok(Self::V4),
            other => Err(FrameError::VersionMismatch(other)),
        }
    }

    pub fn header_size(self) -> usize {
        match self {
            Self::V1 => HEADER_SIZE_V1,
            Self::V2 | Self::V3 | Self::V4 => HEADER_SIZE_V4,
            Self::V5 => HEADER_SIZE,
        }
    }

    pub fn glyph_size(self) -> usize {
        match self {
            Self::V1 => GLYPH_INST_SIZE_V1,
            Self::V2 | Self::V3 | Self::V4 | Self::V5 => GLYPH_INST_SIZE,
        }
    }

    pub fn quad_size(self) -> usize {
        match self {
            Self::V1 => QUAD_INST_SIZE_V1,
            Self::V2 | Self::V3 | Self::V4 | Self::V5 => QUAD_INST_SIZE,
        }
    }

    pub fn rect_size(self) -> usize {
        match self {
            Self::V1 => RECT_INST_SIZE_V1,
            Self::V2 | Self::V3 | Self::V4 | Self::V5 => RECT_INST_SIZE,
        }
    }

    /// v2 起有命令流（组语义 + 绘制序）。
    pub fn has_cmds(self) -> bool {
        matches!(self, Self::V2 | Self::V3 | Self::V4 | Self::V5)
    }

    /// v3 起有尾部文本段；文本段是 v4/v5 的一等公民。
    pub fn has_text(self) -> bool {
        matches!(self, Self::V3 | Self::V4 | Self::V5)
    }

    /// v5 有尾部 `DirtyRect[n_dirty]` 脏段与 144 B 头。
    pub fn has_dirty(self) -> bool {
        matches!(self, Self::V5)
    }
}

/// 图集上传的像素格式。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum AtlasFormat {
    /// 直通 alpha RGBA8（Kotlin 侧 `RasterizedGlyph.bitmap` 转出来的形态）。
    Rgba8 = 0,
    /// 单通道覆盖度（SDF 或有符号覆盖度），R 通道有效。
    R8 = 1,
    /// 多通道有符号距离场（MSDF）：RGB 三通道各带一组边的距离，**无 alpha**（3 B/px）。
    /// 采样后取三通道**中值**做阈值才是 MSDF 的正确解码（见 shader mode::MSDF）。
    /// 图集页纹理恒为 Rgba8Unorm，上传时由 `atlas::to_rgba8` 补 A=255 —— 线格式
    /// 与页纹理格式的唯一换算点在那里，别在别处再按 4 B/px 假设一次。
    Msdf = 2,
    /// LCD 亚像素字形覆盖度：RGB 三通道分别是 R/G/B 子像素覆盖率（3 B/px，无 alpha）。
    /// 图集页仍为 Rgba8Unorm，上传时补 A=255；必须配合独立 LCD 混合管线（Color＝文字色，
    /// 目标按通道衰减 `1 - coverage`），不能走灰度覆盖路径。
    Subpixel = 3,
}

impl AtlasFormat {
    pub fn from_u8(v: u8) -> Result<Self, FrameError> {
        match v {
            0 => Ok(Self::Rgba8),
            1 => Ok(Self::R8),
            2 => Ok(Self::Msdf),
            3 => Ok(Self::Subpixel),
            other => Err(FrameError::BadFormat(other)),
        }
    }

    /// 每像素字节数。
    pub fn bpp(self) -> usize {
        match self {
            Self::Rgba8 => 4,
            // 光栅器按 channels=3 输出 w*h*3（无 alpha）；与 Rgba8 的 4 B/px 不同。
            Self::Msdf => 3,
            Self::Subpixel => 3,
            Self::R8 => 1,
        }
    }
}

/// 实例着色模式（与 shader 的 `mode` 一一对应）。
pub mod mode {
    /// 用图集 R 通道做覆盖度（SDF / 单通道位图）。
    pub const COVERAGE: u8 = 0;
    /// 用图集 RGBA 直通 alpha 纹理。
    pub const TEXTURE: u8 = 1;
    /// 纯色矩形，忽略纹理。
    pub const SOLID: u8 = 2;
    /// 直通 alpha **掩码**：只取 `t.a`，RGB 由实例色决定。
    ///
    /// 与 [TEXTURE] 的区别是取舍：字形位图（Kotlin `AwtGlyphRaster` / 真机光栅）
    /// 的 RGB 只是掩码载体（正常是白、缺字盒可能是灰），墨色一律由 `color` 决定。
    /// 老路径 `InkPainter` 的口径就是 `(a shl 24) or fore`（丢弃源 RGB），
    /// 所以字形**必须**走本 mode，否则缺字盒这类非纯白掩码会被乘暗（2026-12-11 逐像素对拍抓到）。
    pub const MASK: u8 = 4;
    /// MSDF 字形：取 RGB 三通道中值当距离，用屏幕空间导数归一后阈值（多档字号同一个字形位图）。
    pub const MSDF: u8 = 5;
    /// 圆角纯色块（quad_flags::ROUNDED）：四角半径在 `uv`，局部坐标算圆角盒距离场。
    pub const ROUNDED: u8 = 6;
    /// 两停点线性渐变（[quad_flags::GRADIENT]）：`uv.xyz` 是终点色、`uv.w` 是轴。
    pub const GRADIENT: u8 = 3;
    /// 彩色字形（COLR/COLRv1/emoji）：图集是 **RGBA 直通 alpha**，保留字形自带颜色，
    /// 只乘组不透明度（不染色，避免把 emoji/彩色字形变成单色剪影）。
    pub const COLOR_GLYPH: u8 = 7;
    /// LCD RGB 亚像素字形：图集是 **RGB 三通道覆盖率**，必须走 LCD 专用混合管线
    /// （片元输出覆盖率，管线以文字色为混合常量、目标按 `1 - coverage` 逐通道衰减）。
    pub const LCD_GLYPH: u8 = 8;
}

/// 上传条目的 flags 位（v1 `UploadMeta.flags` 语义化，不改布局）。
pub mod upload_flags {
    /// 独立纹理（`PRINT_IMG` / 立绘 / CBG），**不进图集**。
    ///
    /// 语义（v1 内按 flags 区分，无需升 v2）：
    /// - 置位 + `data_len > 0`：把 `w×h` 的 RGBA8 写成/重写一张 id 键控的独立纹理；
    /// - 置位 + `data_len == 0`：**仅触摸**（LRU 刷新），纹理字节已在显存里，
    ///   本帧不重传 —— 立绘/CBG 这类大图就是这样做到「一帧只传一次」的；
    /// - 未置位：老路径，进共享图集（字形、小图标）。
    ///
    /// 触摸条目允许 `w == h == 0`：尺寸对渲染核心无意义（纹理已存在），
    /// 校验按「触摸不看 w*h」放行（见 [`Frame::validate_uploads`] 的注释）。
    pub const PERSISTENT: u8 = 1 << 0;

    /// v5：脏矩形补丁上传（与 [`PERSISTENT`] 同时置位，且必须带字节）。
    ///
    /// 语义：`UploadMeta.w/h` 仍是**目标纹理全尺寸**；`data_len = dirty_w * dirty_h * 4`；
    /// `upload_data` 按 `dirty_w * 4` 字节/行紧密排放；每帧带本位的上传必须与
    /// `DirtyRect[]` 中恰好一条 `upload_index` 对应（1:1，见 [`Frame::validate_dirty`]）。
    /// v4 帧里没有该语义（v4 解码器把 flags 当不透明位，不按脏段分派）。
    pub const DIRTY: u8 = 1 << 1;
}

/// v5 `DirtyRect.flags` 位。
pub mod dirty_flags {
    /// bit0：允许编码侧把相邻矩形合并（预留，仅作编码侧提示）。
    /// 协议层**不合并**：解码后按 `upload_index` 原样逐条保留，渲染侧按段序依次 patch。
    pub const MERGE_ADJACENT: u16 = 1 << 0;
}

/// 四边形实例 flags 位。
pub mod quad_flags {
    /// `QuadInst.id` 指**独立纹理**（[upload_flags::PERSISTENT] 上传的那类），
    /// 不是图集块。渲染核心据此选 bind group；未置位 = 图集块（老路径）。
    pub const TEX_STANDALONE: u8 = 1 << 0;
    /// **两停点线性渐变**：不采样纹理。`color` 是起点色（含该段 alpha），
    /// `uv.x/.y/.z` 是终点色 RGB（0..1），`uv.w` 是轴（0 = 左→右，1 = 上→下）。
    /// 由编码侧把「相邻停点一段」拆成若干四边形（见 Kotlin `FrameIr.QUAD_FLAG_GRADIENT`）。
    pub const GRADIENT: u8 = 1 << 1;
    /// **圆角纯色块**：不采样纹理。`uv = [左上, 右上, 左下, 右下]` 四角半径（像素，0 = 直角；
    /// 线序必须与 `crates/canvas/src/shader.wgsl` mode 6 的取法一致 —— `lr = select(vec2(stop.x, stop.z),
    /// vec2(stop.y, axis), lpos.x > .5)`、`rad = select(lr.x, lr.y, lpos.y > .5)`；CSS 的 LT/RT/RB/LB 要重排成它），
    pub const ROUNDED: u8 = 1 << 2;

    /// 绕矩形中心旋转（bit3）：`blend` 字节编码 0..255 → 0..2π（0 = 不旋转）。
    /// 与旧 Canvas 水平/垂直翻转可由 UV 交换表达互补，给二游级 UI 的倾斜卡片/旋转立绘留位。
    pub const ROTATE: u8 = 1 << 3;

    /// CAP-42：独立纹理按**最近邻**采样（Point / 像素风 / 1:1 贴图档）；未置位仍走双线性 + 三线性 mip。
    /// 只对 [`TEX_STANDALONE`] 有意义；图集块由格式（位图字形 Nearest / MSDF Linear）自决。
    pub const NEAREST: u8 = 1 << 4;
}

/// 字形实例 flags 位。
pub mod glyph_flags {
    /// 颜色已预乘（编码侧正常不置位；渲染器统一预乘）。
    pub const PREMULTIPLIED: u8 = 1 << 0;
    /// 该字形来自 SDF 生成（S1 起用于描边/发光阈值分支）。
    pub const SDF: u8 = 1 << 1;
    /// 该字形是缺字方框（诊断用）。
    pub const NOTDEF: u8 = 1 << 2;
    /// `x/y` 是**笔位/基线**而非位图左上角：渲染核心需加上字形自带的
    /// `left/top` 偏移（SDF 源由核心自建字形，尺寸只有核心知道）。
    pub const BASELINE: u8 = 1 << 3;

    /// 描边宽度的位偏移：高半字节 its 4..8 存 0..=15 px（够标题级描边；要更宽就加实例字段）。
    pub const OUTLINE_SHIFT: u8 = 4;

    /// 描边宽度（屏幕像素）。只对距离场字形（AtlasFormat::Msdf，mode::MSDF）有效 ——
    /// 位图字形没有距离可用，值会被忽略。
    pub fn outline_px(flags: u8) -> f32 {
        f32::from((flags >> OUTLINE_SHIFT) & 0x0F)
    }

    /// 写入描边宽度（截到 0..=15），保留低半字节的其它标志。
    pub fn with_outline(flags: u8, px: u8) -> u8 {
        (flags & 0x0F) | (px.min(0x0F) << OUTLINE_SHIFT)
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Header {
    /// 帧版本（1 / 2）。解码后如实回显，消费侧据此选布局。
    pub version: u16,
    pub flags: u16,
    pub generation: u64,
    pub screen_key: u64,
    pub canvas_w: u32,
    pub canvas_h: u32,
    pub bg_color: u32,
    pub cam_l: f32,
    pub cam_t: f32,
    pub cam_r: f32,
    pub cam_b: f32,
    pub n_uploads: u32,
    pub n_glyphs: u32,
    pub n_quads: u32,
    pub n_rects: u32,
    pub n_gradients: u32,
    pub upload_bytes: u32,
    /// 需要渲染核心自建字形的规格数（SDF 源）。
    pub n_specs: u32,
    /// 保留（字体字节走带外 `registerFont`，不进帧）。
    pub n_fonts: u32,
    pub reserved0: u32,
    pub reserved1: u32,
    pub reserved2: u32,
    /// 内容矩形在逻辑画布中的原点（v2；v1 解码填 0）。
    pub viewport_x: f32,
    pub viewport_y: f32,
    /// 内容矩形尺寸（v2；v1 解码填 `canvas_w/h`）。
    pub viewport_w: f32,
    pub viewport_h: f32,
    /// 逻辑 → 设备像素缩放（v2；v1 解码填 1）。
    pub content_scale_x: f32,
    pub content_scale_y: f32,
    /// 命令流条数（v2；v1 恒 0）。
    pub n_cmds: u32,
    pub reserved3: u32,
    /// v5 脏矩形条数（v4 帧恒 0；`DirtyRect[n_dirty]` 追加在全部 v4 段之后）。
    pub n_dirty: u32,
    /// v5 头保留位（必须为 0，非 0 整帧拒绝）。
    pub dirty_flags: u32,
    /// v5 头保留位（必须为 0，非 0 整帧拒绝）。
    pub reserved4: u64,
}

impl Header {
    /// v2 缺省头：viewport = 整画布、scale = 1、cam = 整画布 —— 与 v1 逐位等价。
    pub fn new(canvas_w: u32, canvas_h: u32) -> Self {
        Self {
            version: VERSION,
            flags: 0,
            generation: 0,
            screen_key: 0,
            canvas_w,
            canvas_h,
            bg_color: 0xFF00_0000,
            cam_l: 0.0,
            cam_t: 0.0,
            cam_r: canvas_w as f32,
            cam_b: canvas_h as f32,
            n_uploads: 0,
            n_glyphs: 0,
            n_quads: 0,
            n_rects: 0,
            n_gradients: 0,
            upload_bytes: 0,
            n_specs: 0,
            n_fonts: 0,
            reserved0: 0,
            reserved1: 0,
            reserved2: 0,
            viewport_x: 0.0,
            viewport_y: 0.0,
            viewport_w: canvas_w as f32,
            viewport_h: canvas_h as f32,
            content_scale_x: 1.0,
            content_scale_y: 1.0,
            n_cmds: 0,
            reserved3: 0,
            n_dirty: 0,
            dirty_flags: 0,
            reserved4: 0,
        }
    }

    /// 设备目标尺寸 = `round(viewport.wh * content_scale)`（至少 1×1）。
    ///
    /// 渲染核心据此定离屏/后处理目标，**不是** `canvas_w/h`：后者是逻辑尺寸，DPR 档下两者不等。
    pub fn device_size(&self) -> (u32, u32) {
        let w = (self.viewport_w.max(0.0) * self.content_scale_x.max(0.0)).round();
        let h = (self.viewport_h.max(0.0) * self.content_scale_y.max(0.0)).round();
        let clamp = |v: f32| v.clamp(1.0, u32::MAX as f32) as u32;
        if w <= 0.0 || h <= 0.0 {
            (self.canvas_w.max(1), self.canvas_h.max(1))
        } else {
            (clamp(w), clamp(h))
        }
    }
}

/// 一张图集上传的元数据。`data_off` 是相对于 `upload_data` 段起点的偏移。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct UploadMeta {
    pub id: u64,
    pub w: u16,
    pub h: u16,
    pub format: AtlasFormat,
    pub flags: u8,
    pub data_off: u32,
    pub data_len: u32,
}

impl UploadMeta {
    pub fn encode(&self, out: &mut Vec<u8>) {
        put_u64(out, self.id);
        put_u16(out, self.w);
        put_u16(out, self.h);
        out.push(self.format as u8);
        out.push(self.flags);
        put_u16(out, 0);
        put_u32(out, self.data_off);
        put_u32(out, self.data_len);
    }

    fn decode(b: &[u8]) -> UploadMeta {
        UploadMeta {
            id: rd_u64(b, 0),
            w: rd_u16(b, 8),
            h: rd_u16(b, 10),
            // 非法格式字节在 validate_uploads 里按原始字节拒绝；此处兜底只服务于合法帧。
            format: AtlasFormat::from_u8(b[12]).unwrap_or(AtlasFormat::Rgba8),
            flags: b[13],
            data_off: rd_u32(b, 16),
            data_len: rd_u32(b, 20),
        }
    }
}

/// v5 脏矩形（16 B，little-endian）。位于全部 v4 段（含文本四段）之后。
///
/// 语义（与 [`upload_flags::DIRTY`] 上传 1:1 配对）：
/// - `upload_index` 指向本帧第 i 个 [`UploadMeta`]（该上传必须同时带 `PERSISTENT | DIRTY`、
///   格式 `Rgba8`、`data_len == w * h * 4`，像素按 `w * 4` 字节/行紧密排放）；
/// - `(x, y)` 是目标纹理上的目标左上角，`(w, h)` 是补丁尺寸；`x + w <= UploadMeta.w`
///   且 `y + h <= UploadMeta.h`（后两者是目标纹理全尺寸）；
/// - `flags` 仅定义 bit0 [`dirty_flags::MERGE_ADJACENT`]（编码侧合并提示，协议层不合并，
///   解码后原样逐条保留，渲染侧按段序依次 patch，后者覆盖前者）；
/// - `pad` 必须为 0。
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub struct DirtyRect {
    /// 指向本帧第 i 个 `UploadMeta`。
    pub upload_index: u32,
    pub x: u16,
    pub y: u16,
    pub w: u16,
    pub h: u16,
    /// 位 0 = [`dirty_flags::MERGE_ADJACENT`]，其余位必须为 0。
    pub flags: u16,
    /// 保留，必须为 0。
    pub pad: u16,
}

impl DirtyRect {
    pub fn new(upload_index: u32, x: u16, y: u16, w: u16, h: u16) -> Self {
        Self {
            upload_index,
            x,
            y,
            w,
            h,
            flags: 0,
            pad: 0,
        }
    }

    pub fn with_flags(mut self, flags: u16) -> Self {
        self.flags = flags;
        self
    }

    pub fn encode(&self, out: &mut Vec<u8>) {
        put_u32(out, self.upload_index);
        put_u16(out, self.x);
        put_u16(out, self.y);
        put_u16(out, self.w);
        put_u16(out, self.h);
        put_u16(out, self.flags);
        put_u16(out, self.pad);
    }

    fn decode(b: &[u8]) -> Self {
        Self {
            upload_index: rd_u32(b, 0),
            x: rd_u16(b, 4),
            y: rd_u16(b, 6),
            w: rd_u16(b, 8),
            h: rd_u16(b, 10),
            flags: rd_u16(b, 12),
            pad: rd_u16(b, 14),
        }
    }
}

/// 每实例裁剪（v2）：**画布空间**的圆角盒 + 圆角半径。
///
/// 为什么在画布空间而不是局部空间：裁剪是父容器（滚动区/卡片）的属性，父容器活在画布空间；
/// 片元拿到的是插值后的画布坐标，于是「不依赖 scissor」「圆角」「实例将来带旋转/斜切」
/// 三件事同时成立。`x1 <= x0 ∨ y1 <= y0` = 不裁剪（[`Clip::NONE`] 即 (0,0,0,0)）。
#[derive(Clone, Copy, Debug, PartialEq, Default)]
pub struct Clip {
    pub x0: f32,
    pub y0: f32,
    pub x1: f32,
    pub y1: f32,
    /// 圆角半径（画布 px）。渲染侧夹到 `min(w,h)/2`。
    pub radius: f32,
}

impl Clip {
    /// 不裁剪（哨兵）。零初始化的实例天然就是它。
    pub const NONE: Clip = Clip {
        x0: 0.0,
        y0: 0.0,
        x1: 0.0,
        y1: 0.0,
        radius: 0.0,
    };

    pub fn new(x0: f32, y0: f32, x1: f32, y1: f32, radius: f32) -> Self {
        Self {
            x0,
            y0,
            x1,
            y1,
            radius,
        }
    }

    /// 直角裁剪盒。
    pub fn rect(x0: f32, y0: f32, x1: f32, y1: f32) -> Self {
        Self::new(x0, y0, x1, y1, 0.0)
    }

    /// 是否真的裁剪（空盒 = 不裁剪）。
    pub fn is_active(&self) -> bool {
        self.x1 > self.x0 && self.y1 > self.y0
    }

    /// 点是否落在裁剪盒内；空盒（[Clip::NONE]）不裁剪，恒真。
    pub fn contains(&self, x: f32, y: f32) -> bool {
        !self.is_active() || (x >= self.x0 && x < self.x1 && y >= self.y0 && y < self.y1)
    }

    pub fn encode(&self, out: &mut Vec<u8>) {
        put_f32(out, self.x0);
        put_f32(out, self.y0);
        put_f32(out, self.x1);
        put_f32(out, self.y1);
        put_f32(out, self.radius);
    }

    fn decode(b: &[u8]) -> Self {
        Self {
            x0: rd_f32(b, 0),
            y0: rd_f32(b, 4),
            x1: rd_f32(b, 8),
            y1: rd_f32(b, 12),
            radius: rd_f32(b, 16),
        }
    }

    /// 求交（编码侧把祖先组 clip 与自身 clip 收敛成一条）：盒求交、半径取 min ——
    /// 两层圆角嵌套且半径不同时按更紧的一侧收敛，保守不失真。
    pub fn intersect(self, other: Clip) -> Clip {
        if !self.is_active() {
            return other;
        }
        if !other.is_active() {
            return self;
        }
        Clip {
            x0: self.x0.max(other.x0),
            y0: self.y0.max(other.y0),
            x1: self.x1.min(other.x1),
            y1: self.y1.min(other.y1),
            radius: self.radius.min(other.radius),
        }
    }
}

/// 字形实例：图集槽位 id + 目标矩形左上角 + 尺寸 + 颜色。
///
/// 目标尺寸恒等于字形位图尺寸（S0 无缩放）；`sx/sy` 留给 S3 的 DPI 缩放。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct GlyphInst {
    pub id: u64,
    pub x: f32,
    pub y: f32,
    pub sx: f32,
    pub sy: f32,
    /// 0xAARRGGBB（直通 alpha）
    pub color: u32,
    pub z: i16,
    pub flags: u8,
    /// 描边**发光**外晕宽度（px，`0..=255`）。落在 v1 的保留字节（offset 31）：
    /// 编码侧当前默认 0，旧帧该字节本来就是 0 ⇒ 历史帧逐字节不变。
    /// 与 `flags` 高半字节的描边宽度一起，由渲染核心打包进一个 u32 实例字段。
    pub glow_px: u8,
    /// 每实例圆角裁剪（v2 新增；v1 布局无此字段，解码填 [`Clip::NONE`]）。
    pub clip: Clip,
}

impl GlyphInst {
    pub fn new(id: u64, x: f32, y: f32, sx: f32, sy: f32, color: u32) -> Self {
        Self {
            id,
            x,
            y,
            sx,
            sy,
            color,
            z: 0,
            flags: 0,
            glow_px: 0,
            clip: Clip::NONE,
        }
    }

    /// 带裁剪的构造（builder 风格的链式辅助）。
    pub fn clipped(mut self, clip: Clip) -> Self {
        self.clip = clip;
        self
    }

    pub fn encode(&self, out: &mut Vec<u8>, layout: Layout) {
        put_u64(out, self.id);
        put_f32(out, self.x);
        put_f32(out, self.y);
        put_f32(out, self.sx);
        put_f32(out, self.sy);
        put_u32(out, self.color);
        put_i16(out, self.z);
        out.push(self.flags);
        out.push(self.glow_px);
        if layout.has_cmds() {
            self.clip.encode(out);
            put_u32(out, 0);
        }
    }

    fn decode(b: &[u8], layout: Layout) -> Self {
        Self {
            id: rd_u64(b, 0),
            x: rd_f32(b, 8),
            y: rd_f32(b, 12),
            sx: rd_f32(b, 16),
            sy: rd_f32(b, 20),
            color: rd_u32(b, 24),
            z: rd_i16(b, 28),
            flags: b[30],
            glow_px: b[31],
            clip: if layout.has_cmds() {
                Clip::decode(&b[32..52])
            } else {
                Clip::NONE
            },
        }
    }
}

/// 任意纹理四边形（S1 起承载 `PRINT_IMG` / 立绘 / CBG）。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct QuadInst {
    pub id: u64,
    pub dx: f32,
    pub dy: f32,
    pub dw: f32,
    pub dh: f32,
    pub u0: f32,
    pub v0: f32,
    pub u1: f32,
    pub v1: f32,
    pub color: u32,
    pub z: i16,
    pub flags: u8,
    pub blend: u8,
    /// 每实例圆角裁剪（v2；v1 填 [`Clip::NONE`]）。
    pub clip: Clip,
}

impl QuadInst {
    pub fn encode(&self, out: &mut Vec<u8>, layout: Layout) {
        put_u64(out, self.id);
        put_f32(out, self.dx);
        put_f32(out, self.dy);
        put_f32(out, self.dw);
        put_f32(out, self.dh);
        put_f32(out, self.u0);
        put_f32(out, self.v0);
        put_f32(out, self.u1);
        put_f32(out, self.v1);
        put_u32(out, self.color);
        put_i16(out, self.z);
        out.push(self.flags);
        out.push(self.blend);
        if layout.has_cmds() {
            self.clip.encode(out);
            put_u32(out, 0);
        }
    }

    fn decode(b: &[u8], layout: Layout) -> Self {
        Self {
            id: rd_u64(b, 0),
            dx: rd_f32(b, 8),
            dy: rd_f32(b, 12),
            dw: rd_f32(b, 16),
            dh: rd_f32(b, 20),
            u0: rd_f32(b, 24),
            v0: rd_f32(b, 28),
            u1: rd_f32(b, 32),
            v1: rd_f32(b, 36),
            color: rd_u32(b, 40),
            z: rd_i16(b, 44),
            flags: b[46],
            blend: b[47],
            clip: if layout.has_cmds() {
                Clip::decode(&b[48..68])
            } else {
                Clip::NONE
            },
        }
    }
}

/// 实心/渐变矩形（屏底色、按钮底、`PRINT_RECT`）。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct RectInst {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub color: u32,
    pub z: i16,
    pub flags: u8,
    /// 渐变停点在 `gradients` 段中的起点；`gradient_count == 0` 时用纯色。
    pub gradient_off: u32,
    pub gradient_count: u32,
    /// 每实例圆角裁剪（v2；v1 填 [`Clip::NONE`]）。
    pub clip: Clip,
}

impl RectInst {
    pub fn solid(x: f32, y: f32, w: f32, h: f32, color: u32) -> Self {
        Self {
            x,
            y,
            w,
            h,
            color,
            z: 0,
            flags: 0,
            gradient_off: 0,
            gradient_count: 0,
            clip: Clip::NONE,
        }
    }

    /// 带裁剪的构造。
    pub fn clipped(mut self, clip: Clip) -> Self {
        self.clip = clip;
        self
    }

    pub fn encode(&self, out: &mut Vec<u8>, layout: Layout) {
        put_f32(out, self.x);
        put_f32(out, self.y);
        put_f32(out, self.w);
        put_f32(out, self.h);
        put_u32(out, self.color);
        put_i16(out, self.z);
        out.push(self.flags);
        out.push(0);
        put_u32(out, self.gradient_off);
        put_u32(out, self.gradient_count);
        if layout.has_cmds() {
            self.clip.encode(out);
            put_u32(out, 0);
        }
    }

    fn decode(b: &[u8], layout: Layout) -> Self {
        Self {
            x: rd_f32(b, 0),
            y: rd_f32(b, 4),
            w: rd_f32(b, 8),
            h: rd_f32(b, 12),
            color: rd_u32(b, 16),
            z: rd_i16(b, 20),
            flags: b[22],
            gradient_off: rd_u32(b, 24),
            gradient_count: rd_u32(b, 28),
            clip: if layout.has_cmds() {
                Clip::decode(&b[32..52])
            } else {
                Clip::NONE
            },
        }
    }
}

/// 渐变停点：`pos` ∈ [0,1]，颜色 0xAARRGGBB。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct GradientStop {
    pub pos: f32,
    pub color: u32,
}

impl GradientStop {
    pub fn encode(&self, out: &mut Vec<u8>) {
        put_f32(out, self.pos);
        put_u32(out, self.color);
    }

    fn decode(b: &[u8]) -> Self {
        Self {
            pos: rd_f32(b, 0),
            color: rd_u32(b, 4),
        }
    }
}

/// 字体族 id：FNV-1a 32 over 族名 UTF-8 字节（与 Kotlin `FrameIrFontId` 同值）。
/// 字体字节不经帧传（`registerFont` 带外一次注册），帧内只出现本 id。
pub fn font_id(family: &str) -> u32 {
    const OFFSET: u32 = 0x811c_9dc5;
    const PRIME: u32 = 0x0100_0193;
    let mut h = OFFSET;
    for b in family.as_bytes() {
        h ^= u32::from(*b);
        h = h.wrapping_mul(PRIME);
    }
    h
}

/// 命令流操作码（v2）。每条 [16 B][`CMD_SIZE`]，见 CONTRACT-WGPU-RENDER §13.4。
pub mod cmd_op {
    /// 画一条 `glyphs[index]`。
    pub const GLYPH: u8 = 0;
    /// 画一条 `quads[index]`。
    pub const QUAD: u8 = 1;
    /// 画一条 `rects[index]`。
    pub const RECT: u8 = 2;
    /// 开一个组（不透明度 / 混合模式向下继承，直到对应 `POP_GROUP`）。
    pub const PUSH_GROUP: u8 = 3;
    /// 关一个组。
    pub const POP_GROUP: u8 = 4;
    /// 画一条 `text_runs[index]`（§17.6 z 序交错：文本纳入命令流画笔序）。
    pub const TEXT: u8 = 5;
}

/// `PUSH_GROUP` 的 flags 位。
pub mod group_flags {
    /// 加色混合：组内片元输出 alpha = 0 ⇒ `dst' = c + dst`（纯加色、不写 dst alpha）。
    pub const ADDITIVE: u8 = 1 << 0;
    /// 编码侧已把颜色预乘（渲染侧只透传 rgb，不再乘一次 alpha）。给离屏预合成好的整层用。
    pub const SRC_PREMULTIPLIED: u8 = 1 << 1;
}

/// 一条命令流记录（v2）。v1 没有命令流，顺序由 `(z, 段内序)` 稳定排序决定。
///
/// 顺序权威：v2 的绘制顺序 = 命令流顺序（含组嵌套），`z` 不参与 v2 排序 ——
/// 编码器按画笔序调用 builder，渲染侧因此不再排序（省一次 O(n log n)）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Cmd {
    pub op: u8,
    /// `PUSH_GROUP`：见 [`group_flags`]；draw 恒 0。
    pub flags: u8,
    /// `PUSH_GROUP`：组不透明度 `0..=255`（/255）；draw 恒 0。
    pub opacity: u8,
    /// draw：实例在**本段**内的下标；`PUSH_GROUP`：组 id（诊断/嵌套回显）。
    pub index: u32,
}

impl Cmd {
    pub fn draw(op: u8, index: u32) -> Self {
        Self {
            op,
            flags: 0,
            opacity: 0,
            index,
        }
    }

    pub fn push_group(flags: u8, opacity: u8, group_id: u32) -> Self {
        Self {
            op: cmd_op::PUSH_GROUP,
            flags,
            opacity,
            index: group_id,
        }
    }

    pub fn pop_group() -> Self {
        Self {
            op: cmd_op::POP_GROUP,
            flags: 0,
            opacity: 0,
            index: 0,
        }
    }

    pub fn is_draw(&self) -> bool {
        self.op == cmd_op::TEXT || self.op <= cmd_op::RECT
    }

    pub fn encode(&self, out: &mut Vec<u8>) {
        out.push(self.op);
        out.push(self.flags);
        out.push(self.opacity);
        out.push(0);
        put_u32(out, self.index);
        put_u32(out, 0);
        put_u32(out, 0);
    }

    fn decode(b: &[u8]) -> Self {
        Self {
            op: b[0],
            flags: b[1],
            opacity: b[2],
            index: rd_u32(b, 4),
        }
    }
}

/// 「请渲染核心自建这个字形」的规格（SDF 源）。
///
/// 渲染核心在帧开始前遍历本表：已进图集的 id 跳过，否则按 `font_id` 找已注册字体、
/// 用 skrifa 取 outline、自研 SDF 光栅化、装箱。`id` 必须等于 [`glyph_id`]
/// （`(族名, style, cp, size)` 的哈希），Kotlin 侧保证一致。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct GlyphSpec {
    pub id: u64,
    pub font_id: u32,
    pub code_point: u32,
    pub size_px: u32,
    pub style_mask: u8,
    pub flags: u8,
    pub reserved: u16,
}

impl GlyphSpec {
    pub fn new(font_id: u32, style_mask: u8, code_point: u32, size_px: u32) -> Self {
        Self {
            id: 0,
            font_id,
            code_point,
            size_px,
            style_mask,
            flags: 0,
            reserved: 0,
        }
    }

    pub fn encode(&self, out: &mut Vec<u8>) {
        put_u64(out, self.id);
        put_u32(out, self.font_id);
        put_u32(out, self.code_point);
        put_u32(out, self.size_px);
        out.push(self.style_mask);
        out.push(self.flags);
        put_u16(out, self.reserved);
    }

    fn decode(b: &[u8]) -> Self {
        Self {
            id: rd_u64(b, 0),
            font_id: rd_u32(b, 8),
            code_point: rd_u32(b, 12),
            size_px: rd_u32(b, 16),
            style_mask: b[20],
            flags: b[21],
            reserved: rd_u16(b, 22),
        }
    }
}

/// 字形槽位 id：FNV-1a 64 over
/// `fontName(utf8) || 0x00 || styleMask(u8) || codePoint(u32 LE) || sizePx(u32 LE)`。
///
/// Kotlin 侧必须逐字节复刻本函数（`:render-ir` 的 `FrameIrGlyphId`）。
pub fn glyph_id(font_name: &str, style_mask: u8, code_point: u32, size_px: u32) -> u64 {
    const OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
    const PRIME: u64 = 0x0000_0100_0000_01b3;
    let mut h = OFFSET;
    for b in font_name.as_bytes() {
        h ^= u64::from(*b);
        h = h.wrapping_mul(PRIME);
    }
    h ^= 0u64;
    h = h.wrapping_mul(PRIME);
    h ^= u64::from(style_mask);
    h = h.wrapping_mul(PRIME);
    for b in code_point.to_le_bytes() {
        h ^= u64::from(b);
        h = h.wrapping_mul(PRIME);
    }
    for b in size_px.to_le_bytes() {
        h ^= u64::from(b);
        h = h.wrapping_mul(PRIME);
    }
    h
}

/// 独立纹理 id（`PRINT_IMG` / 立绘 / CBG）：FNV-1a 64 over
/// `b"tex\0" || 资源名(utf8) || 0x00 || w(u32 LE) || h(u32 LE)`。
///
/// 为什么带尺寸：同一个资源名可能在 `SPRITECREATE` 覆盖后被换成不同的图（同名不同尺寸
/// 是最常见的形态），把尺寸并进哈希就等于「换图必换 id」，渲染核心无需任何失效通知；
/// 尺寸相同但像素被重写的情形由编码侧**每帧重传**覆盖（见 `upload_persistent_rgba8`）。
///
/// Kotlin 侧必须逐字节复刻（`:render-ir` 的 `FrameIrTextureId`）。
pub fn texture_id(name: &str, w: u32, h: u32) -> u64 {
    const OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
    const PRIME: u64 = 0x0000_0100_0000_01b3;
    let mut acc = OFFSET;
    for b in b"tex\0".iter().chain(name.as_bytes()) {
        acc ^= u64::from(*b);
        acc = acc.wrapping_mul(PRIME);
    }
    for b in w.to_le_bytes() {
        acc ^= u64::from(b);
        acc = acc.wrapping_mul(PRIME);
    }
    for b in h.to_le_bytes() {
        acc ^= u64::from(b);
        acc = acc.wrapping_mul(PRIME);
    }
    acc
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FrameError {
    TooShort(usize),
    BadMagic(u32),
    VersionMismatch(u16),
    Overflow(&'static str),
    BadFormat(u8),
    UploadOutOfRange {
        id: u64,
        off: u32,
        len: u32,
        total: u32,
    },
    UploadSizeMismatch {
        id: u64,
        w: u16,
        h: u16,
        format: AtlasFormat,
        len: u32,
    },
    /// v4：帧内字形段必须为空（`n_glyphs` 必须为 0）。
    GlyphSectionForbidden {
        n_glyphs: u32,
    },
    /// v4：命令流不得出现 `GLYPH` 操作（文本只经 `text_runs`）。
    GlyphCmdForbidden {
        index: u32,
    },
    /// 命令流引用了不存在的实例下标（fail-closed：绝不读越界实例）。
    CmdOutOfRange {
        op: u8,
        index: u32,
        count: u32,
    },
    /// 命令流里有未知操作码。
    UnknownCmdOp(u8),
    /// 组未闭合（`PUSH_GROUP` 多于 `POP_GROUP`）。
    GroupUnbalanced {
        depth: u32,
    },
    /// v3 文本：`str_off/str_len` 越界或切在 UTF-8 字符边界中间（fail-closed 整帧丢弃）。
    TextUtf8Boundary {
        run: u32,
        off: u32,
        len: u32,
    },
    /// v3 文本：样式 `size_q == 0`（非法字号，整帧丢弃）。
    TextSizeZero {
        style: u32,
    },
    /// v3 文本：run 引用了不存在的样式。
    TextStyleOutOfRange {
        run: u32,
        style_id: u32,
        count: u32,
    },
    /// v3 文本：ruby 引用了不存在的 run，或注音/基文区间越界/不在字符边界。
    TextRubyOutOfRange {
        ruby: u32,
        run_index: u32,
    },
    /// v5：脏矩形条数超过 [`MAX_DIRTY_RECTS`]（协议硬上限，fail-closed）。
    DirtyTooMany {
        count: u32,
        max: u32,
    },
    /// v5：头 @132 `dirty_flags` 或 @136 `reserved4` 非 0（保留位必须为 0）。
    DirtyHeaderReserved {
        dirty_flags: u32,
        reserved4: u64,
    },
    /// v5：`DirtyRect.flags` 出现未定义的位（只允许 bit0 `MERGE_ADJACENT`）。
    DirtyRectFlags {
        index: u32,
        flags: u16,
    },
    /// v5：`DirtyRect.pad` 非 0。
    DirtyPaddingNonZero {
        index: u32,
        pad: u16,
    },
    /// v5：`upload_index` 越界、或脏矩形超出目标纹理全尺寸（`x+w>W` / `y+h>H`）。
    DirtyOutOfRange {
        index: u32,
        upload_index: u32,
        n_uploads: u32,
    },
    /// v5：同一 `upload_index` 被多条脏矩形重复引用。
    DirtyDuplicate {
        index: u32,
        upload_index: u32,
    },
    /// v5：脏矩形尺寸为 0、或 `UploadMeta.data_len != w*h*4`。
    DirtySizeMismatch {
        index: u32,
        upload_index: u32,
        expect: u64,
        got: u64,
    },
    /// v5：带 DIRTY 位的上传缺 `PERSISTENT` 位 / 非 `Rgba8`；或被脏矩形引用的上传
    /// 没有同时带 `PERSISTENT | DIRTY`。
    DirtyUploadFlags {
        upload_index: u32,
        flags: u8,
        format: AtlasFormat,
    },
    /// v5：带 DIRTY 位的上传没有被任何脏矩形引用（脏段与脏上传必须 1:1）。
    DirtyUnpaired {
        upload_index: u32,
    },
    /// v5：脏段之后多出未归属字节（长度/计数不一致）。
    TrailingBytes {
        at: usize,
        extra: usize,
    },
    /// bit0 颜色矩阵块：条数超过 [`MAX_COLOR_MATRICES`]（fail-closed）。
    ColorMatrixTooMany {
        count: u32,
        max: u32,
    },
    /// bit0 颜色矩阵块：4 字节对齐填充位非 0。
    ColorMatrixPaddingNonZero {
        at: usize,
    },
    /// bit0 颜色矩阵块：flag 置位但矩阵条数为 0（非法）。
    ColorMatrixCountZero,
    /// bit0 颜色矩阵块：某 quad 的矩阵下标既非 [`MATRIX_INDEX_NONE`] 又越出矩阵表。
    ColorMatrixIndexOutOfRange {
        quad: u32,
        index: u32,
        count: u32,
    },
    /// bit1 文本 advances 尾段：条目引用的 run 下标越界。
    TextAdvancesOutOfRange {
        run: u32,
        runs: u32,
    },
    /// bit1 文本 advances 尾段：条数或单条个数超过硬上限。
    TextAdvancesTooMany {
        count: u32,
        max: u32,
    },
}

impl fmt::Display for FrameError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::TooShort(n) => write!(f, "FrameIR too short: {n} bytes"),
            Self::BadMagic(m) => write!(f, "FrameIR magic mismatch: {m:#010x}"),
            Self::VersionMismatch(v) => write!(f, "FrameIR version mismatch: {v}"),
            Self::Overflow(s) => write!(f, "FrameIR section overflow at {s}"),
            Self::BadFormat(v) => write!(f, "FrameIR unknown atlas format {v}"),
            Self::UploadOutOfRange { id, off, len, total } => write!(
                f,
                "FrameIR upload {id:#x} data [{off}, +{len}) outside blob of {total}"
            ),
            Self::UploadSizeMismatch {
                id,
                w,
                h,
                format,
                len,
            } => write!(
                f,
                "FrameIR upload {id:#x} {w}x{h} {format:?} expects {} bytes, got {len}",
                usize::from(*w) * usize::from(*h) * format.bpp()
            ),
            Self::GlyphSectionForbidden { n_glyphs } => write!(
                f,
                "FrameIR v4 forbids in-frame glyphs (n_glyphs={n_glyphs}, must be 0)"
            ),
            Self::GlyphCmdForbidden { index } => write!(
                f,
                "FrameIR v4 forbids GLYPH commands (text must go through text_runs; index={index})"
            ),
            Self::CmdOutOfRange { op, index, count } => write!(
                f,
                "FrameIR cmd op {op} references instance {index} outside 0..{count}"
            ),
            Self::UnknownCmdOp(op) => write!(f, "FrameIR unknown cmd op {op}"),
            Self::GroupUnbalanced { depth } => {
                write!(f, "FrameIR command stream ends with {depth} unclosed group(s)")
            }
            Self::TextUtf8Boundary { run, off, len } => write!(
                f,
                "FrameIR text run {run} str [{off}, +{len}) is out of pool or not on a UTF-8 boundary"
            ),
            Self::TextSizeZero { style } => {
                write!(f, "FrameIR text style {style} has size_q=0 (illegal)")
            }
            Self::TextStyleOutOfRange {
                run,
                style_id,
                count,
            } => write!(
                f,
                "FrameIR text run {run} references style {style_id} outside 0..{count}"
            ),
            Self::TextRubyOutOfRange { ruby, run_index } => write!(
                f,
                "FrameIR ruby {ruby} references run {run_index} or an out-of-range span"
            ),
            Self::DirtyTooMany { count, max } => {
                write!(f, "FrameIR v5 has {count} dirty rects, exceeding limit {max}")
            }
            Self::DirtyHeaderReserved {
                dirty_flags,
                reserved4,
            } => write!(
                f,
                "FrameIR v5 reserved header fields must be 0 (dirty_flags={dirty_flags}, reserved4={reserved4})"
            ),
            Self::DirtyRectFlags { index, flags } => write!(
                f,
                "FrameIR dirty rect {index} has undefined flag bits {flags:#06x}"
            ),
            Self::DirtyPaddingNonZero { index, pad } => {
                write!(f, "FrameIR dirty rect {index} has non-zero pad {pad}")
            }
            Self::DirtyOutOfRange {
                index,
                upload_index,
                n_uploads,
            } => write!(
                f,
                "FrameIR dirty rect {index} (upload_index={upload_index}, n_uploads={n_uploads}) is out of range"
            ),
            Self::DirtyDuplicate {
                index,
                upload_index,
            } => write!(
                f,
                "FrameIR dirty rect {index} duplicates upload_index {upload_index}"
            ),
            Self::DirtySizeMismatch {
                index,
                upload_index,
                expect,
                got,
            } => write!(
                f,
                "FrameIR dirty rect {index} (upload_index={upload_index}) expects {expect} bytes, got {got}"
            ),
            Self::DirtyUploadFlags {
                upload_index,
                flags,
                format,
            } => write!(
                f,
                "FrameIR dirty upload {upload_index} must be PERSISTENT|DIRTY Rgba8 (flags={flags:#04x}, format={format:?})"
            ),
            Self::DirtyUnpaired { upload_index } => write!(
                f,
                "FrameIR dirty upload {upload_index} is not referenced by any dirty rect"
            ),
            Self::TrailingBytes { at, extra } => write!(
                f,
                "FrameIR v5 has {extra} trailing byte(s) after the last section (at {at})"
            ),
            Self::ColorMatrixTooMany { count, max } => write!(
                f,
                "FrameIR color matrix block has {count} matrices, exceeding limit {max}"
            ),
            Self::ColorMatrixPaddingNonZero { at } => {
                write!(f, "FrameIR color matrix block padding at {at} must be 0")
            }
            Self::ColorMatrixCountZero => {
                write!(f, "FrameIR color matrix block flag set but matrix count is 0")
            }
            Self::ColorMatrixIndexOutOfRange {
                quad,
                index,
                count,
            } => write!(
                f,
                "FrameIR quad {quad} matrix index {index} outside 0..{count}"
            ),
            Self::TextAdvancesOutOfRange { run, runs } => write!(
                f,
                "FrameIR text advances entry references run {run} outside 0..{runs}"
            ),
            Self::TextAdvancesTooMany { count, max } => write!(
                f,
                "FrameIR text advances count {count} exceeds limit {max}"
            ),
        }
    }
}

impl std::error::Error for FrameError {}

/// v3 文本样式 flags 位（CONTRACT-WGPU-RENDER §17.3，位次冻结）。
pub mod text_style_flags {
    /// bit0 斜体。
    pub const ITALIC: u32 = 1 << 0;
    /// bit1 下划线。
    pub const UNDERLINE: u32 = 1 << 1;
    /// bit2 删除线。
    pub const STRIKETHROUGH: u32 = 1 << 2;
    /// bit3 上划线。
    pub const OVERLINE: u32 = 1 << 3;
    /// bit4 省略号。
    pub const ELLIPSIS: u32 = 1 << 4;
    /// bit5 竖排。
    pub const VERTICAL: u32 = 1 << 5;
    /// bit6 RTL 基准。
    pub const RTL: u32 = 1 << 6;
    /// bit7 两端对齐。
    pub const JUSTIFY: u32 = 1 << 7;
    /// bit8 balance。
    pub const BALANCE: u32 = 1 << 8;
    /// bit9 pretty。
    pub const PRETTY: u32 = 1 << 9;
}

/// v3 文本样式 reserved `extra` 字段位（保留区首次启用位，其余位仍为 0）。
pub mod text_style_extra {
    /// bit0：单字形 run 的覆盖图横向缩放到 `TextRun.box.w`（等价旧 Canvas `textScaleX`）。
    pub const FIT_BOX: u32 = 1 << 0;
    /// bit1：请求 LCD RGB 亚像素字形（R/G/B 子像素覆盖率分别混合）。
    /// 默认关闭以保持旧 Canvas 灰度抗锯齿的同口径；需要更高横向清晰度或后续二游级 UI
    /// 文字时由编码侧显式打开。
    pub const LCD_SUBPIXEL: u32 = 1 << 1;
}

/// v3 文本 run flags 位（§17.4）。
pub mod text_run_flags {
    /// bit0 = 渲染侧负责断行；0 = 编码侧已断好、逐行一条 run（不得二次折行）。
    pub const WRAP: u16 = 1 << 0;
}

/// v3 文本样式表条目（**定长 64 B**，CONTRACT-WGPU-RENDER §17.3）。
///
/// 所有数值字段按合同偏移编解码；`size_q` 单位 1/16 px，**0 = 非法**（解码整帧丢弃）。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct TextStyle {
    pub font_id: u32,
    pub size_q: u16,
    pub weight: u16,
    pub letter_spacing_q: i16,
    pub line_height_q: u16,
    pub features_on: u32,
    pub features_off: u32,
    pub lang: [u8; 4],
    pub script: [u8; 4],
    pub flags: u32,
    pub align: u8,
    pub wrap: u8,
    pub max_lines: u16,
    pub first_indent_q: i16,
    pub hanging_indent_q: i16,
    pub outline_px: u8,
    pub glow_px: u8,
    pub shadow_dx: i8,
    pub shadow_dy: i8,
    pub outline_color: u32,
    pub shadow_color: u32,
    pub tab_stop_q: u16,
    pub pad0: u16,
    pub extra: u32,
    pub pad1: u32,
}

impl Default for TextStyle {
    fn default() -> Self {
        Self {
            font_id: 0,
            size_q: 0,
            weight: 400,
            letter_spacing_q: 0,
            line_height_q: 0,
            features_on: 0,
            features_off: 0,
            lang: [0; 4],
            script: [0; 4],
            flags: 0,
            align: 0,
            wrap: 0,
            max_lines: 0,
            first_indent_q: 0,
            hanging_indent_q: 0,
            outline_px: 0,
            glow_px: 0,
            shadow_dx: 0,
            shadow_dy: 0,
            outline_color: 0,
            shadow_color: 0,
            tab_stop_q: 0,
            pad0: 0,
            extra: 0,
            pad1: 0,
        }
    }
}

impl TextStyle {
    pub fn encode(&self, out: &mut Vec<u8>) {
        put_u32(out, self.font_id); // 0
        put_u16(out, self.size_q); // 4
        put_u16(out, self.weight); // 6
        put_u16(out, self.letter_spacing_q as u16); // 8
        put_u16(out, self.line_height_q); // 10
        put_u32(out, self.features_on); // 12
        put_u32(out, self.features_off); // 16
        out.extend_from_slice(&self.lang); // 20
        out.extend_from_slice(&self.script); // 24
        put_u32(out, self.flags); // 28
        out.push(self.align); // 32
        out.push(self.wrap); // 33
        put_u16(out, self.max_lines); // 34
        put_u16(out, self.first_indent_q as u16); // 36
        put_u16(out, self.hanging_indent_q as u16); // 38
        out.push(self.outline_px); // 40
        out.push(self.glow_px); // 41
        out.push(self.shadow_dx as u8); // 42
        out.push(self.shadow_dy as u8); // 43
        put_u32(out, self.outline_color); // 44
        put_u32(out, self.shadow_color); // 48
        put_u16(out, self.tab_stop_q); // 52
        put_u16(out, self.pad0); // 54
        put_u32(out, self.extra); // 56
        put_u32(out, self.pad1); // 60
    }

    fn decode(b: &[u8]) -> Self {
        Self {
            font_id: rd_u32(b, 0),
            size_q: rd_u16(b, 4),
            weight: rd_u16(b, 6),
            letter_spacing_q: rd_u16(b, 8) as i16,
            line_height_q: rd_u16(b, 10),
            features_on: rd_u32(b, 12),
            features_off: rd_u32(b, 16),
            lang: [b[20], b[21], b[22], b[23]],
            script: [b[24], b[25], b[26], b[27]],
            flags: rd_u32(b, 28),
            align: b[32],
            wrap: b[33],
            max_lines: rd_u16(b, 34),
            first_indent_q: rd_u16(b, 36) as i16,
            hanging_indent_q: rd_u16(b, 38) as i16,
            outline_px: b[40],
            glow_px: b[41],
            shadow_dx: b[42] as i8,
            shadow_dy: b[43] as i8,
            outline_color: rd_u32(b, 44),
            shadow_color: rd_u32(b, 48),
            tab_stop_q: rd_u16(b, 52),
            pad0: rd_u16(b, 54),
            extra: rd_u32(b, 56),
            pad1: rd_u32(b, 60),
        }
    }
}

/// v3 文本 run（**定长 40 B**，CONTRACT-WGPU-RENDER §17.4）。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct TextRun {
    /// 逻辑坐标盒 `[x, y, w, h]`；`w <= 0` = 水平不约束（逐行 run 口径）。
    pub box_: [f32; 4],
    pub str_off: u32,
    pub str_len: u32,
    pub style_id: u32,
    pub color_argb: u32,
    pub flags: u16,
    pub pad: u16,
    pub pad2: u32,
    /// v4 追加：画布空间圆角裁剪盒（与实例 clip 同口径）；[`Clip::NONE`] = 不裁剪。
    pub clip: Clip,
}

impl TextRun {
    pub fn encode(&self, out: &mut Vec<u8>) {
        for v in self.box_ {
            put_f32(out, v); // 0..16
        }
        put_u32(out, self.str_off); // 16
        put_u32(out, self.str_len); // 20
        put_u32(out, self.style_id); // 24
        put_u32(out, self.color_argb); // 28
        put_u16(out, self.flags); // 32
        put_u16(out, self.pad); // 34
        put_u32(out, self.pad2); // 36
        self.clip.encode(out); // 40..60
    }

    fn decode(b: &[u8]) -> Self {
        Self {
            box_: [rd_f32(b, 0), rd_f32(b, 4), rd_f32(b, 8), rd_f32(b, 12)],
            str_off: rd_u32(b, 16),
            str_len: rd_u32(b, 20),
            style_id: rd_u32(b, 24),
            color_argb: rd_u32(b, 28),
            flags: rd_u16(b, 32),
            pad: rd_u16(b, 34),
            pad2: rd_u32(b, 36),
            clip: Clip::decode(&b[40..60]),
        }
    }
}

/// v3 注音条目（**定长 24 B**，CONTRACT-WGPU-RENDER §17.5）。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Ruby {
    pub run_index: u32,
    /// run 内字节相对偏移（基文）。
    pub base_off: u32,
    pub base_len: u32,
    /// 字符串池绝对偏移（注音文本）。
    pub anno_off: u32,
    pub anno_len: u32,
    pub size_permille: u16,
    pub pad: u16,
}

impl Ruby {
    pub fn encode(&self, out: &mut Vec<u8>) {
        put_u32(out, self.run_index); // 0
        put_u32(out, self.base_off); // 4
        put_u32(out, self.base_len); // 8
        put_u32(out, self.anno_off); // 12
        put_u32(out, self.anno_len); // 16
        put_u16(out, self.size_permille); // 20
        put_u16(out, self.pad); // 22
    }

    fn decode(b: &[u8]) -> Self {
        Self {
            run_index: rd_u32(b, 0),
            base_off: rd_u32(b, 4),
            base_len: rd_u32(b, 8),
            anno_off: rd_u32(b, 12),
            anno_len: rd_u32(b, 16),
            size_permille: rd_u16(b, 20),
            pad: rd_u16(b, 22),
        }
    }
}

/// 帧构建器（编码侧）。一次构建 = 一块连续字节缓冲。
///
/// [`Self::new`] 写 **v4**（历史 golden / 迁移基线逐字节不变），[`Self::new_v5`] 写
/// **v5**（144 B 头 + 尾部脏段）。v1/v2/v3 已无写入口；文本段与 `TextRun.clip` 是
/// v4/v5 的一等公民。
#[derive(Default)]
pub struct FrameBuilder {
    header: Option<Header>,
    layout: Layout,
    uploads: Vec<UploadMeta>,
    upload_data: Vec<u8>,
    /// v4 恒空：字形实例是渲染内部产物，不进帧。字段保留只为让旧解码结构零改动。
    glyphs: Vec<GlyphInst>,
    quads: Vec<QuadInst>,
    rects: Vec<RectInst>,
    gradients: Vec<GradientStop>,
    specs: Vec<GlyphSpec>,
    cmds: Vec<Cmd>,
    // —— v4 文本四段 ——
    text_styles: Vec<TextStyle>,
    text_runs: Vec<TextRun>,
    text_strings: Vec<u8>,
    rubies: Vec<Ruby>,
    // —— v5 脏段（仅 Layout::V5 写出）——
    dirty_rects: Vec<DirtyRect>,
    // —— bit0 颜色矩阵块（CAP-70M）——
    /// 已去重的颜色矩阵表（位模式全等即同一条）。
    color_matrices: Vec<[f32; COLOR_MATRIX_FLOATS]>,
    /// 与 quad 段一一对应的矩阵下标；[MATRIX_INDEX_NONE] = 该 quad 无矩阵。
    quad_matrix: Vec<u32>,
    // —— bit1 可选尾段：逐格目标前进宽（按 text_runs 下标关联；空 = 不写尾段、flags bit1=0）——
    text_advances: Vec<(u32, Vec<f32>)>,
}

impl FrameBuilder {
    /// 构建一帧 **v4**（字节与历史 golden 完全一致）。
    pub fn new(canvas_w: u32, canvas_h: u32) -> Self {
        Self {
            header: Some(Header::new(canvas_w, canvas_h)),
            layout: Layout::V4,
            ..Default::default()
        }
    }

    /// 构建一帧 **v5**（144 B 头 + 尾部 `DirtyRect[n_dirty]` 脏段）。
    ///
    /// 不追加任何脏矩形时，v5 帧 = v4 字节 + 16 B 全零尾头（`n_dirty=0, dirty_flags=0,
    /// reserved4=0`）且 version 字 = 5，语义与 v4 一致。
    pub fn new_v5(canvas_w: u32, canvas_h: u32) -> Self {
        Self {
            header: Some(Header::new(canvas_w, canvas_h)),
            layout: Layout::V5,
            ..Default::default()
        }
    }

    pub fn layout(&self) -> Layout {
        self.layout
    }

    /// 追加一条文本样式（§17.3，64 B）。
    pub fn text_style(&mut self, style: TextStyle) -> &mut Self {
        assert!(
            self.layout.has_text(),
            "文本段只在 FrameIR v4/v5 帧有效"
        );
        self.text_styles.push(style);
        self
    }

    /// 追加一条文本 run（v4，60 B，尾部带 `clip`）。`str_off/len` 由 [`Self::push_text`] 分配。
    ///
    /// §17.6 z 序交错：同步往命令流追加一条 `CMD_OP_TEXT`，`index` = 本 run 在 `text_runs`
    /// 段内的下标；渲染侧按命令流画笔序在该位置发射本 run 的字形实例。
    pub fn text_run(&mut self, run: TextRun) -> &mut Self {
        assert!(
            self.layout.has_text(),
            "文本段只在 FrameIR v4/v5 帧有效"
        );
        let index = self.text_runs.len() as u32;
        self.text_runs.push(run);
        self.draw_cmd(cmd_op::TEXT, index);
        self
    }

    /// 把一段 UTF-8 文本追加进字符串池，返回 `(str_off, str_len)`（§17.5，无结尾 0）。
    pub fn push_text(&mut self, text: &str) -> (u32, u32) {
        assert!(
            self.layout.has_text(),
            "文本段只在 FrameIR v4/v5 帧有效"
        );
        let off = self.text_strings.len() as u32;
        let len = text.len() as u32;
        self.text_strings.extend_from_slice(text.as_bytes());
        (off, len)
    }

    /// 追加一条注音（§17.5，24 B）。
    pub fn ruby(&mut self, ruby: Ruby) -> &mut Self {
        assert!(
            self.layout.has_text(),
            "文本段只在 FrameIR v4/v5 帧有效"
        );
        self.rubies.push(ruby);
        self
    }

    pub fn text_style_count(&self) -> usize {
        self.text_styles.len()
    }

    pub fn text_run_count(&self) -> usize {
        self.text_runs.len()
    }

    pub fn ruby_count(&self) -> usize {
        self.rubies.len()
    }

    /// 登记一条文本 run 的逐格目标前进宽（物理 px，码点序与该 run 文本一致）。
    ///
    /// 空切片等价未登记；只有非空登记时编码器才置头部 `flags` bit1 并追加自描述尾段。
    /// `run_index` 必须是 [`Self::text_run`] 已登记的下标（调用方保证）。
    pub fn text_advances(&mut self, run_index: u32, advances: &[f32]) -> &mut Self {
        if !advances.is_empty() {
            self.text_advances
                .push((run_index, advances.to_vec()));
        }
        self
    }

    /// bit1 尾段占位字节数。块起点对齐到 4 B（前端 0..3 个 0x00 pad），再是 `u32 n` + 条目体；
    /// pad 取决于尾段之前的总长度 `base`（与 encode 时 `out.len()` 对齐口径一致）。
    fn text_advances_bytes(&self, base: usize) -> usize {
        if self.text_advances.is_empty() {
            return 0;
        }
        let body = 4
            + self
                .text_advances
                .iter()
                .map(|(_, v)| 8 + v.len() * 4)
                .sum::<usize>();
        let pad = (4 - base % 4) % 4;
        pad + body
    }

    pub fn header_mut(&mut self) -> &mut Header {
        self.header.as_mut().expect("header initialized in new()")
    }

    /// 内容矩形（逻辑画布坐标）：逻辑 → 设备映射的起点。v2 缺省 = 整画布。
    pub fn viewport(&mut self, x: f32, y: f32, w: f32, h: f32) -> &mut Self {
        let head = self.header_mut();
        head.viewport_x = x;
        head.viewport_y = y;
        head.viewport_w = w;
        head.viewport_h = h;
        self
    }

    /// 逻辑 → 设备像素缩放（DPR 档 = (dpr, dpr)）。v2 缺省 = 1。
    pub fn content_scale(&mut self, sx: f32, sy: f32) -> &mut Self {
        let head = self.header_mut();
        head.content_scale_x = sx;
        head.content_scale_y = sy;
        self
    }

    pub fn generation(&mut self, generation: u64) -> &mut Self {
        self.header_mut().generation = generation;
        self
    }

    pub fn screen_key(&mut self, key: u64) -> &mut Self {
        self.header_mut().screen_key = key;
        self
    }

    pub fn background(&mut self, argb: u32) -> &mut Self {
        self.header_mut().bg_color = argb;
        self
    }

    pub fn camera(&mut self, l: f32, t: f32, r: f32, b: f32) -> &mut Self {
        let h = self.header_mut();
        h.cam_l = l;
        h.cam_t = t;
        h.cam_r = r;
        h.cam_b = b;
        self
    }

    /// 上传一张 RGBA8 直通 alpha 图集块（行主序，`w*h*4` 字节）。
    pub fn upload_rgba8(&mut self, id: u64, w: u16, h: u16, pixels: &[u8]) -> &mut Self {
        self.upload(id, w, h, AtlasFormat::Rgba8, pixels)
    }

    /// 上传一张 R8 覆盖度图集块（`w*h` 字节）。
    pub fn upload_r8(&mut self, id: u64, w: u16, h: u16, pixels: &[u8]) -> &mut Self {
        self.upload(id, w, h, AtlasFormat::R8, pixels)
    }

    /// 上传一张 MSDF 图集块（RGBA，`w*h*4` 字节；RGB = 三组边距离，A 忽略）。
    ///
    /// 与 [Self::upload_rgba8] 字节布局相同、**语义不同**：渲染核心据此选 `mode::MSDF`
    /// 解码（三通道中值 + 屏幕空间导数阈值），同一块可服务任意字号。
    pub fn upload_msdf(&mut self, id: u64, w: u16, h: u16, pixels: &[u8]) -> &mut Self {
        self.upload(id, w, h, AtlasFormat::Msdf, pixels)
    }

    fn upload(&mut self, id: u64, w: u16, h: u16, format: AtlasFormat, pixels: &[u8]) -> &mut Self {
        self.upload_flagged(id, w, h, format, 0, pixels)
    }

    /// 上传一张 **独立纹理**（RGBA8，直通 alpha，不进图集）。同 id 重传 = 覆盖。
    ///
    /// 用于 `PRINT_IMG` / 立绘 / CBG 这类按资源名键控、尺寸不受图集管理的图；
    /// 帧内后续四边形用 [quad_flags::TEX_STANDALONE] 引用它。
    pub fn upload_persistent_rgba8(
        &mut self,
        id: u64,
        w: u16,
        h: u16,
        pixels: &[u8],
    ) -> &mut Self {
        self.upload_flagged(
            id,
            w,
            h,
            AtlasFormat::Rgba8,
            upload_flags::PERSISTENT,
            pixels,
        )
    }

    /// 只**触摸**一张已在显存里的独立纹理（LRU 刷新，零字节）。
    ///
    /// 编码侧每帧对「本帧要画、但字节没变」的图调它一次 —— 不触摸的纹理在预算
    /// 紧张时会被渲染核心按 LRU 淘汰，下次用又要重传解码后的整张位图。
    pub fn touch_texture(&mut self, id: u64) -> &mut Self {
        self.uploads.push(UploadMeta {
            id,
            w: 0,
            h: 0,
            format: AtlasFormat::Rgba8,
            flags: upload_flags::PERSISTENT,
            data_off: self.upload_data.len() as u32,
            data_len: 0,
        });
        self
    }

    fn upload_flagged(
        &mut self,
        id: u64,
        w: u16,
        h: u16,
        format: AtlasFormat,
        flags: u8,
        pixels: &[u8],
    ) -> &mut Self {
        assert_eq!(
            pixels.len(),
            usize::from(w) * usize::from(h) * format.bpp(),
            "上传像素长度与 w*h*bpp 不符"
        );
        let off = self.upload_data.len();
        self.upload_data.extend_from_slice(pixels);
        while !self.upload_data.len().is_multiple_of(4) {
            self.upload_data.push(0);
        }
        self.uploads.push(UploadMeta {
            id,
            w,
            h,
            format,
            flags,
            data_off: off as u32,
            data_len: pixels.len() as u32,
        });
        self
    }

    /// **v4 禁用**：字形实例是渲染内部产物，帧里只有文本段。调用即 panic（编码器 bug），
    /// 不允许静默产出一帧 `n_glyphs>0` 的非法 v4 字节。
    pub fn glyph(&mut self, _g: GlyphInst) -> &mut Self {
        panic!("FrameIR v4 禁止帧内字形实例：文本必须走 text_run / push_text")
    }

    pub fn quad(&mut self, q: QuadInst) -> &mut Self {
        self.quad_matrix(q, MATRIX_INDEX_NONE)
    }

    /// 追加一条带颜色矩阵的 quad；`matrix_index` 来自 [`Self::add_color_matrix`]，
    /// 传 [`MATRIX_INDEX_NONE`] 与 [`Self::quad`] 等价（普通 alpha 路径）。
    pub fn quad_matrix(&mut self, q: QuadInst, matrix_index: u32) -> &mut Self {
        let index = self.quads.len() as u32;
        self.quads.push(q);
        self.quad_matrix.push(matrix_index);
        self.draw_cmd(cmd_op::QUAD, index);
        self
    }

    /// 登记一条颜色矩阵（20 个 `f32`，4 行 × 5 列行优先），返回表内下标；
    /// 位模式完全相同的矩阵按首次出现顺序去重。
    ///
    /// 恒等矩阵 / null / 长度非 20 的过滤由生产侧完成（CAP-70M 编码口径）；本方法只做
    /// 去重与上限 fail-closed。
    pub fn add_color_matrix(&mut self, m: &[f32]) -> Result<u32, FrameError> {
        if m.len() != COLOR_MATRIX_FLOATS {
            return Err(FrameError::ColorMatrixTooMany {
                count: self.color_matrices.len() as u32,
                max: MAX_COLOR_MATRICES,
            });
        }
        for (i, existing) in self.color_matrices.iter().enumerate() {
            if existing.iter().zip(m.iter()).all(|(a, b)| a.to_bits() == b.to_bits()) {
                return Ok(i as u32);
            }
        }
        if self.color_matrices.len() as u32 >= MAX_COLOR_MATRICES {
            return Err(FrameError::ColorMatrixTooMany {
                count: self.color_matrices.len() as u32,
                max: MAX_COLOR_MATRICES,
            });
        }
        let mut row = [0f32; COLOR_MATRIX_FLOATS];
        row.copy_from_slice(m);
        self.color_matrices.push(row);
        Ok((self.color_matrices.len() - 1) as u32)
    }

    pub fn rect(&mut self, r: RectInst) -> &mut Self {
        let index = self.rects.len() as u32;
        self.rects.push(r);
        self.draw_cmd(cmd_op::RECT, index);
        self
    }

    fn draw_cmd(&mut self, op: u8, index: u32) {
        if self.layout.has_cmds() {
            self.cmds.push(Cmd::draw(op, index));
        }
    }

    /// 开一个组：直到对应 [`Self::end_layer`] 的实例都乘上 `opacity/255`，
    /// `flags` 带 [`group_flags::ADDITIVE`] 时整组按加色叠加（片元输出 alpha = 0）。
    ///
    /// 组是**命令流概念**，不进实例缓冲 —— 所以「整组加光」不需要改每一行 quad。
    pub fn begin_layer(&mut self, opacity: u8, flags: u8) -> &mut Self {
        self.begin_layer_id(opacity, flags, 0)
    }

    /// 同上，附带组 id（诊断/嵌套回显）。
    pub fn begin_layer_id(&mut self, opacity: u8, flags: u8, group_id: u32) -> &mut Self {
        assert!(
            self.layout.has_cmds(),
            "FrameIR v1 没有命令流：组只能出现在 v2 帧"
        );
        self.cmds.push(Cmd::push_group(flags, opacity, group_id));
        self
    }

    /// 关一个组。
    pub fn end_layer(&mut self) -> &mut Self {
        assert!(
            self.layout.has_cmds(),
            "FrameIR v1 没有命令流：组只能出现在 v2 帧"
        );
        self.cmds.push(Cmd::pop_group());
        self
    }

    pub fn cmd_count(&self) -> usize {
        self.cmds.len()
    }

    pub fn gradient(&mut self, s: GradientStop) -> &mut Self {
        self.gradients.push(s);
        self
    }

    /// 登记一条「渲染核心自建字形」规格（SDF 源）。同 id 重复登记由消费侧去重。
    pub fn spec(&mut self, s: GlyphSpec) -> &mut Self {
        self.specs.push(s);
        self
    }

    pub fn spec_count(&self) -> usize {
        self.specs.len()
    }

    pub fn glyph_count(&self) -> usize {
        self.glyphs.len()
    }

    pub fn upload_count(&self) -> usize {
        self.uploads.len()
    }

    /// 追加一条脏矩形（v5 专用）。协议层不合并、不排序，按调用顺序写出。
    ///
    /// 调用方须保证它与某条 [`upload_flags::DIRTY`] 上传 1:1 配对且坐标/尺寸合法；
    /// 非法配对由解码侧 [`Frame::validate_dirty`] 整帧拒绝。
    pub fn dirty_rect(&mut self, r: DirtyRect) -> &mut Self {
        assert!(
            self.layout.has_dirty(),
            "脏段只在 FrameIR v5 帧有效（用 FrameBuilder::new_v5）"
        );
        self.dirty_rects.push(r);
        self
    }

    /// 追加一次**脏矩形 RGBA8 补丁上传**（v5）：像素按 `w*4` 字节/行紧密排放，
    /// `UploadMeta.w/h` 记目标纹理全尺寸 `tex_w/tex_h`，`data_len = w*h*4`。
    ///
    /// 返回本帧的 `upload_index`（供解码侧 1:1 校验）；同帧同 id 多条补丁按调用顺序
    /// 依次应用（后者覆盖前者）。
    #[allow(clippy::too_many_arguments)]
    pub fn upload_dirty_rgba8(
        &mut self,
        id: u64,
        tex_w: u16,
        tex_h: u16,
        x: u16,
        y: u16,
        w: u16,
        h: u16,
        pixels: &[u8],
    ) -> u32 {
        assert!(
            self.layout.has_dirty(),
            "脏段只在 FrameIR v5 帧有效（用 FrameBuilder::new_v5）"
        );
        assert_eq!(
            pixels.len(),
            usize::from(w) * usize::from(h) * 4,
            "脏段像素长度必须为 dirty_w*dirty_h*4"
        );
        let upload_index = self.uploads.len() as u32;
        let off = self.upload_data.len();
        self.upload_data.extend_from_slice(pixels);
        while !self.upload_data.len().is_multiple_of(4) {
            self.upload_data.push(0);
        }
        self.uploads.push(UploadMeta {
            id,
            w: tex_w,
            h: tex_h,
            format: AtlasFormat::Rgba8,
            flags: upload_flags::PERSISTENT | upload_flags::DIRTY,
            data_off: off as u32,
            data_len: pixels.len() as u32,
        });
        self.dirty_rects
            .push(DirtyRect::new(upload_index, x, y, w, h));
        upload_index
    }

    pub fn dirty_rect_count(&self) -> usize {
        self.dirty_rects.len()
    }

    pub fn total_size(&self) -> usize {
        let l = self.layout;
        let pre = l.header_size()
            + self.uploads.len() * UPLOAD_META_SIZE
            + self.upload_data.len()
            + self.quads.len() * l.quad_size()
            + self.rects.len() * l.rect_size()
            + self.gradients.len() * GRADIENT_STOP_SIZE
            + self.specs.len() * GLYPH_SPEC_SIZE
            + self.cmds.len() * CMD_SIZE
            + self.text_styles.len() * TEXT_STYLE_SIZE
            + self.text_runs.len() * TEXT_RUN_SIZE
            + self.text_strings.len()
            + self.rubies.len() * RUBY_SIZE
            + if l.has_dirty() {
                self.dirty_rects.len() * DIRTY_RECT_SIZE
            } else {
                0
            };
        let after_matrix = pre + self.matrix_block_size(pre);
        after_matrix + self.text_advances_bytes(after_matrix)
    }

    /// bit0 颜色矩阵块字节数（无矩阵 = 0；含 0..3 字节对齐填充 + 计数 + 矩阵表 + quad 下标侧表）。
    /// `pre` = 块之前既有段的总字节数，用于把 `n_color_matrices` 起点对齐到 4 字节。
    fn matrix_block_size(&self, pre: usize) -> usize {
        if self.color_matrices.is_empty() {
            return 0;
        }
        let pad = (4 - pre % 4) % 4;
        pad + 4 + self.color_matrices.len() * COLOR_MATRIX_SIZE + self.quads.len() * 4
    }

    pub fn encode(&self) -> Vec<u8> {
        let l = self.layout;
        assert!(
            matches!(l, Layout::V4 | Layout::V5),
            "FrameBuilder 只写 v4 / v5"
        );
        assert!(
            self.glyphs.is_empty(),
            "FrameIR v4/v5 不允许帧内字形实例（n_glyphs 必须为 0）"
        );
        if !l.has_dirty() {
            assert!(
                self.dirty_rects.is_empty(),
                "脏段只在 FrameIR v5 帧有效"
            );
        }
        let mut h = self.header.expect("FrameBuilder::new");
        h.version = match l {
            Layout::V4 => VERSION_V4,
            Layout::V5 => VERSION,
            _ => unreachable!("FrameBuilder 只写 v4 / v5"),
        };
        h.n_uploads = self.uploads.len() as u32;
        h.n_glyphs = 0;
        h.n_quads = self.quads.len() as u32;
        h.n_rects = self.rects.len() as u32;
        h.n_gradients = self.gradients.len() as u32;
        h.upload_bytes = self.upload_data.len() as u32;
        h.n_specs = self.specs.len() as u32;
        h.n_fonts = 0;
        h.n_cmds = self.cmds.len() as u32;
        h.reserved0 = self.text_runs.len() as u32;
        h.reserved1 = self.text_styles.len() as u32;
        h.reserved2 = self.text_strings.len() as u32;
        h.reserved3 = self.rubies.len() as u32;
        h.n_dirty = if l.has_dirty() {
            self.dirty_rects.len() as u32
        } else {
            0
        };
        h.dirty_flags = 0;
        h.reserved4 = 0;
        let has_matrices = !self.color_matrices.is_empty();
        h.flags = 0;
        if has_matrices {
            h.flags |= MATRIX_FLAG_BIT;
        }
        if !self.text_advances.is_empty() {
            h.flags |= HEADER_FLAG_TEXT_ADVANCES;
        }
        debug_assert_eq!(
            self.group_depth(),
            0,
            "命令流的组必须闭合（begin_layer 与 end_layer 成对）"
        );

        let mut out = Vec::with_capacity(self.total_size());
        put_u32(&mut out, MAGIC);
        put_u16(&mut out, h.version);
        put_u16(&mut out, h.flags);
        put_u64(&mut out, h.generation);
        put_u64(&mut out, h.screen_key);
        put_u32(&mut out, h.canvas_w);
        put_u32(&mut out, h.canvas_h);
        put_u32(&mut out, h.bg_color);
        put_f32(&mut out, h.cam_l);
        put_f32(&mut out, h.cam_t);
        put_f32(&mut out, h.cam_r);
        put_f32(&mut out, h.cam_b);
        put_u32(&mut out, h.n_uploads);
        put_u32(&mut out, h.n_glyphs);
        put_u32(&mut out, h.n_quads);
        put_u32(&mut out, h.n_rects);
        put_u32(&mut out, h.n_gradients);
        put_u32(&mut out, h.upload_bytes);
        put_u32(&mut out, h.n_specs);
        put_u32(&mut out, h.n_fonts);
        put_u32(&mut out, h.reserved0);
        put_u32(&mut out, h.reserved1);
        put_u32(&mut out, h.reserved2);
        if l.has_cmds() {
            put_f32(&mut out, h.viewport_x);
            put_f32(&mut out, h.viewport_y);
            put_f32(&mut out, h.viewport_w);
            put_f32(&mut out, h.viewport_h);
            put_f32(&mut out, h.content_scale_x);
            put_f32(&mut out, h.content_scale_y);
            put_u32(&mut out, h.n_cmds);
            put_u32(&mut out, h.reserved3);
        }
        if l.has_dirty() {
            put_u32(&mut out, h.n_dirty);
            put_u32(&mut out, h.dirty_flags);
            put_u64(&mut out, h.reserved4);
        }
        debug_assert_eq!(out.len(), l.header_size());

        for u in &self.uploads {
            u.encode(&mut out);
        }
        out.extend_from_slice(&self.upload_data);
        // v4 没有 glyphs 段：字形实例不进帧。
        for q in &self.quads {
            q.encode(&mut out, l);
        }
        for r in &self.rects {
            r.encode(&mut out, l);
        }
        for s in &self.gradients {
            s.encode(&mut out);
        }
        for s in &self.specs {
            s.encode(&mut out);
        }
        if l.has_cmds() {
            for c in &self.cmds {
                c.encode(&mut out);
            }
        }
        // §17.2 段序尾部四段：text_styles → text_runs → text_strings → ruby。
        // 计数为 0 时各段零字节；text_strings 是裸 UTF-8 流，不做 4 字节对齐填充。
        if l.has_text() {
            for s in &self.text_styles {
                s.encode(&mut out);
            }
            for r in &self.text_runs {
                r.encode(&mut out);
            }
            out.extend_from_slice(&self.text_strings);
            for r in &self.rubies {
                r.encode(&mut out);
            }
        }
        // v5 脏段：追加在全部 v4 段（含文本四段）之后，16 B/条。
        if l.has_dirty() {
            for r in &self.dirty_rects {
                r.encode(&mut out);
            }
        }
        // bit0 颜色矩阵扩展块：紧跟既有段之后，位于 bit1 之前。
        if has_matrices {
            let pad = (4 - out.len() % 4) % 4;
            out.extend(std::iter::repeat(0u8).take(pad));
            put_u32(&mut out, self.color_matrices.len() as u32);
            for m in &self.color_matrices {
                for v in m {
                    put_f32(&mut out, *v);
                }
            }
            for idx in &self.quad_matrix {
                put_u32(&mut out, *idx);
            }
        }
        // bit1 文本 advances 可选尾段：bit0 块之后；自描述、4 B 对齐。
        // 布局：0..3 个 0x00 对齐 pad → u32 n → 条目 [u32 run_index, u32 count, count×f32]。
        if !self.text_advances.is_empty() {
            let pad = (4 - out.len() % 4) % 4;
            out.extend(std::iter::repeat(0u8).take(pad));
            put_u32(&mut out, self.text_advances.len() as u32);
            for (run_index, advances) in &self.text_advances {
                put_u32(&mut out, *run_index);
                put_u32(&mut out, advances.len() as u32);
                for v in advances {
                    put_f32(&mut out, *v);
                }
            }
        }
        debug_assert_eq!(out.len(), self.total_size());
        out
    }

    /// 命令流里未闭合的组层数（0 = 合法）。
    fn group_depth(&self) -> u32 {
        let mut depth: u32 = 0;
        for c in &self.cmds {
            match c.op {
                cmd_op::PUSH_GROUP => depth += 1,
                cmd_op::POP_GROUP => depth = depth.saturating_sub(1),
                _ => {}
            }
        }
        depth
    }
}

/// 解码后的帧视图（零拷贝；只读原始字节）。
pub struct Frame<'a> {
    pub header: Header,
    /// 帧布局（由 `header.version` 决定）；实例段长按它解释。
    pub layout: Layout,
    uploads: &'a [u8],
    upload_data: &'a [u8],
    glyphs: &'a [u8],
    quads: &'a [u8],
    rects: &'a [u8],
    gradients: &'a [u8],
    specs: &'a [u8],
    cmds: &'a [u8],
    // —— v3 文本四段（§17.2）；v1/v2 恒为空切片 ——
    text_styles: &'a [u8],
    text_runs: &'a [u8],
    text_strings: &'a [u8],
    rubies: &'a [u8],
    // —— v5 脏段（v4 恒空切片）——
    dirty_rects: &'a [u8],
    // —— bit0 颜色矩阵块（无矩阵时恒空切片）——
    color_matrices: &'a [u8],
    quad_matrix_indices: &'a [u8],
    // —— bit1 文本 advances 尾段（flags bit1=0 时为空；按下标取 Option）——
    text_advances: Vec<Option<Vec<f32>>>,
}

impl<'a> Frame<'a> {
    pub fn decode(bytes: &'a [u8]) -> Result<Self, FrameError> {
        if bytes.len() < HEADER_SIZE_V1 {
            return Err(FrameError::TooShort(bytes.len()));
        }
        let magic = rd_u32(bytes, 0);
        if magic != MAGIC {
            return Err(FrameError::BadMagic(magic));
        }
        let version = rd_u16(bytes, 4);
        let layout = Layout::of(version)?;
        if bytes.len() < layout.header_size() {
            return Err(FrameError::TooShort(bytes.len()));
        }
        let canvas_w = rd_u32(bytes, 24);
        let canvas_h = rd_u32(bytes, 28);
        let mut header = Header {
            version,
            flags: rd_u16(bytes, 6),
            generation: rd_u64(bytes, 8),
            screen_key: rd_u64(bytes, 16),
            canvas_w,
            canvas_h,
            bg_color: rd_u32(bytes, 32),
            cam_l: rd_f32(bytes, 36),
            cam_t: rd_f32(bytes, 40),
            cam_r: rd_f32(bytes, 44),
            cam_b: rd_f32(bytes, 48),
            n_uploads: rd_u32(bytes, 52),
            n_glyphs: rd_u32(bytes, 56),
            n_quads: rd_u32(bytes, 60),
            n_rects: rd_u32(bytes, 64),
            n_gradients: rd_u32(bytes, 68),
            upload_bytes: rd_u32(bytes, 72),
            n_specs: rd_u32(bytes, 76),
            n_fonts: rd_u32(bytes, 80),
            reserved0: rd_u32(bytes, 84),
            reserved1: rd_u32(bytes, 88),
            reserved2: rd_u32(bytes, 92),
            // v1 缺省 = 整画布、缩放 1 —— 与 v1 的语义逐位等价。
            viewport_x: 0.0,
            viewport_y: 0.0,
            viewport_w: canvas_w as f32,
            viewport_h: canvas_h as f32,
            content_scale_x: 1.0,
            content_scale_y: 1.0,
            n_cmds: 0,
            reserved3: 0,
            n_dirty: 0,
            dirty_flags: 0,
            reserved4: 0,
        };
        if layout.has_cmds() {
            header.viewport_x = rd_f32(bytes, 96);
            header.viewport_y = rd_f32(bytes, 100);
            header.viewport_w = rd_f32(bytes, 104);
            header.viewport_h = rd_f32(bytes, 108);
            header.content_scale_x = rd_f32(bytes, 112);
            header.content_scale_y = rd_f32(bytes, 116);
            header.n_cmds = rd_u32(bytes, 120);
            header.reserved3 = rd_u32(bytes, 124);
        }
        if layout.has_dirty() {
            header.n_dirty = rd_u32(bytes, 128);
            header.dirty_flags = rd_u32(bytes, 132);
            header.reserved4 = rd_u64(bytes, 136);
            if header.n_dirty > MAX_DIRTY_RECTS {
                return Err(FrameError::DirtyTooMany {
                    count: header.n_dirty,
                    max: MAX_DIRTY_RECTS,
                });
            }
        }

        let mut off = layout.header_size();
        if header.n_glyphs != 0 {
            return Err(FrameError::GlyphSectionForbidden {
                n_glyphs: header.n_glyphs,
            });
        }
        let (uploads, next) = take(bytes, off, header.n_uploads, UPLOAD_META_SIZE, "uploads")?;
        off = next;
        let (upload_data, next) = take(bytes, off, header.upload_bytes, 1, "upload_data")?;
        off = next;
        let glyphs: &[u8] = &[];
        let (quads, next) = take(bytes, off, header.n_quads, layout.quad_size(), "quads")?;
        off = next;
        let (rects, next) = take(bytes, off, header.n_rects, layout.rect_size(), "rects")?;
        off = next;
        let (gradients, next) = take(
            bytes,
            off,
            header.n_gradients,
            GRADIENT_STOP_SIZE,
            "gradients",
        )?;
        off = next;
        let (specs, next) = take(bytes, off, header.n_specs, GLYPH_SPEC_SIZE, "specs")?;
        off = next;
        let (cmds, next) = take(bytes, off, header.n_cmds, CMD_SIZE, "cmds")?;
        off = next;

        // §17.2 尾部四段（仅 v3）：text_styles → text_runs → text_strings → ruby。
        // 计数为 0 时 take 返回空切片、off 不动；text_strings 是裸字节流（item=1）。
        let (text_styles, text_runs, text_strings, rubies) = if layout.has_text() {
            let (styles, next) = take(
                bytes,
                off,
                header.reserved1,
                TEXT_STYLE_SIZE,
                "text_styles",
            )?;
            off = next;
            let (runs, next) = take(bytes, off, header.reserved0, TEXT_RUN_SIZE, "text_runs")?;
            off = next;
            let (strings, next) = take(bytes, off, header.reserved2, 1, "text_strings")?;
            off = next;
            let (rubies, next) = take(bytes, off, header.reserved3, RUBY_SIZE, "ruby")?;
            off = next;
            (styles, runs, strings, rubies)
        } else {
            (&[][..], &[][..], &[][..], &[][..])
        };
        // v5 脏段：追加在全部 v4 段（含文本四段）之后，16 B/条。
        let (dirty_rects, next) = if layout.has_dirty() {
            take(bytes, off, header.n_dirty, DIRTY_RECT_SIZE, "dirty")?
        } else {
            (&[][..], off)
        };
        off = next;
        // 可选尾段统一顺序：基础段（含 dirty）→ bit0 颜色矩阵块 → bit1 文本 advances 块。
        let has_matrices = header.flags & MATRIX_FLAG_BIT != 0;
        let (color_matrices, quad_matrix_indices) = if has_matrices {
            let pad = (4 - off % 4) % 4;
            let header_end = off
                .checked_add(pad)
                .and_then(|v| v.checked_add(4))
                .ok_or(FrameError::Overflow("color_matrices header"))?;
            if header_end > bytes.len() {
                return Err(FrameError::Overflow("color_matrices header"));
            }
            for b in &bytes[off..off + pad] {
                if *b != 0 {
                    return Err(FrameError::ColorMatrixPaddingNonZero { at: off });
                }
            }
            off += pad;
            let count = rd_u32(bytes, off);
            off += 4;
            if count == 0 {
                return Err(FrameError::ColorMatrixCountZero);
            }
            if count > MAX_COLOR_MATRICES {
                return Err(FrameError::ColorMatrixTooMany {
                    count,
                    max: MAX_COLOR_MATRICES,
                });
            }
            let (mats, next) = take(
                bytes,
                off,
                count,
                COLOR_MATRIX_SIZE,
                "color_matrices",
            )?;
            off = next;
            let n_quads = header.n_quads as usize;
            let (indices, next) = take(bytes, off, n_quads as u32, 4, "quad_matrix_indices")?;
            off = next;
            for qi in 0..n_quads {
                let idx = rd_u32(indices, qi * 4);
                if idx != MATRIX_INDEX_NONE && idx >= count {
                    return Err(FrameError::ColorMatrixIndexOutOfRange {
                        quad: qi as u32,
                        index: idx,
                        count,
                    });
                }
            }
            (mats, indices)
        } else {
            (&[][..], &[][..])
        };

        let has_advances = header.flags & HEADER_FLAG_TEXT_ADVANCES != 0;
        let n_runs = header.reserved0 as usize;
        let text_advances = if has_advances {
            decode_text_advances(bytes, off, n_runs)?
        } else {
            (Vec::new(), off)
        };
        off = text_advances.1;
        if (layout.has_dirty() || has_matrices || has_advances) && off != bytes.len() {
            return Err(FrameError::TrailingBytes {
                at: off,
                extra: bytes.len() - off,
            });
        }

        let frame = Self {
            header,
            layout,
            uploads,
            upload_data,
            glyphs,
            quads,
            rects,
            gradients,
            specs,
            cmds,
            text_styles,
            text_runs,
            text_strings,
            rubies,
            dirty_rects,
            color_matrices,
            quad_matrix_indices,
            text_advances: text_advances.0,
        };
        frame.validate_uploads()?;
        frame.validate_dirty()?;
        frame.validate_cmds()?;
        frame.validate_text()?;
        Ok(frame)
    }

    /// v3 文本段 fail-closed（§17.4/§17.5）：
    /// - 每个样式 `size_q != 0`；
    /// - 每条 run 的 `str_off/len` 落在字符串池内、两端都在 UTF-8 字符边界、切片为合法 UTF-8；
    /// - `style_id` 不越界；
    /// - 每条 ruby 的 `run_index` 合法，注音区间在池内且在字符边界，基文区间落在该 run 串内。
    ///
    /// 任一不满足即整帧丢弃（不做「跳过坏 run」的静默降级）。
    fn validate_text(&self) -> Result<(), FrameError> {
        if !self.layout.has_text() {
            return Ok(());
        }
        let n_styles = self.header.reserved1 as usize;
        let n_runs = self.header.reserved0 as usize;
        let pool = self.text_strings;

        for i in 0..n_styles {
            let s = self.text_style(i);
            if s.size_q == 0 {
                return Err(FrameError::TextSizeZero { style: i as u32 });
            }
        }

        for i in 0..n_runs {
            let r = self.text_run(i);
            if r.style_id as usize >= n_styles {
                return Err(FrameError::TextStyleOutOfRange {
                    run: i as u32,
                    style_id: r.style_id,
                    count: n_styles as u32,
                });
            }
            let start = r.str_off as usize;
            let end = start.checked_add(r.str_len as usize).ok_or(FrameError::Overflow("text_strings"))?;
            if end > pool.len()
                || !is_utf8_boundary(pool, start)
                || !is_utf8_boundary(pool, end)
            {
                return Err(FrameError::TextUtf8Boundary {
                    run: i as u32,
                    off: r.str_off,
                    len: r.str_len,
                });
            }
            // 两端在边界且区间不越界 ⇒ 切片必为合法 UTF-8（边界校验已覆盖），这里再显式确认。
            if std::str::from_utf8(&pool[start..end]).is_err() {
                return Err(FrameError::TextUtf8Boundary {
                    run: i as u32,
                    off: r.str_off,
                    len: r.str_len,
                });
            }
        }

        for i in 0..self.header.reserved3 as usize {
            let rb = self.ruby(i);
            if rb.run_index as usize >= n_runs {
                return Err(FrameError::TextRubyOutOfRange {
                    ruby: i as u32,
                    run_index: rb.run_index,
                });
            }
            let run = self.text_run(rb.run_index as usize);
            // 注音文本：字符串池绝对偏移 + 字符边界。
            let a0 = rb.anno_off as usize;
            let a1 = a0
                .checked_add(rb.anno_len as usize)
                .ok_or(FrameError::Overflow("ruby_anno"))?;
            if a1 > pool.len() || !is_utf8_boundary(pool, a0) || !is_utf8_boundary(pool, a1) {
                return Err(FrameError::TextRubyOutOfRange {
                    ruby: i as u32,
                    run_index: rb.run_index,
                });
            }
            // 基文：run 内相对偏移，必须落在该 run 的字符串字节区间内且在字符边界。
            let base_len = run.str_len as usize;
            let b0 = rb.base_off as usize;
            let b1 = b0
                .checked_add(rb.base_len as usize)
                .ok_or(FrameError::Overflow("ruby_base"))?;
            if b1 > base_len
                || !is_utf8_boundary(self.run_bytes(run), b0)
                || !is_utf8_boundary(self.run_bytes(run), b1)
            {
                return Err(FrameError::TextRubyOutOfRange {
                    ruby: i as u32,
                    run_index: rb.run_index,
                });
            }
        }
        Ok(())
    }

    /// 命令流 fail-closed：未知操作码、实例下标越界、组未闭合 —— 任一即整帧丢弃。
    fn validate_cmds(&self) -> Result<(), FrameError> {
        let mut depth: u32 = 0;
        for i in 0..self.header.n_cmds as usize {
            let c = self.cmd(i);
            match c.op {
                cmd_op::GLYPH => return Err(FrameError::GlyphCmdForbidden { index: c.index }),
                cmd_op::QUAD => Self::check_index(c, c.index, self.header.n_quads)?,
                cmd_op::RECT => Self::check_index(c, c.index, self.header.n_rects)?,
                cmd_op::TEXT => Self::check_index(c, c.index, self.header.reserved0)?,
                cmd_op::PUSH_GROUP => depth += 1,
                cmd_op::POP_GROUP => depth = depth.saturating_sub(1),
                other => return Err(FrameError::UnknownCmdOp(other)),
            }
        }
        if depth != 0 {
            return Err(FrameError::GroupUnbalanced { depth });
        }
        Ok(())
    }

    fn check_index(c: Cmd, index: u32, count: u32) -> Result<(), FrameError> {
        if index >= count {
            return Err(FrameError::CmdOutOfRange {
                op: c.op,
                index,
                count,
            });
        }
        Ok(())
    }

    fn validate_uploads(&self) -> Result<(), FrameError> {
        let total = self.upload_data.len() as u32;
        for i in 0..self.header.n_uploads as usize {
            // 非法格式枚举必须整帧拒绝：UploadMeta::decode 的兜底只服务于合法帧访问器。
            let raw_format = self.uploads[i * UPLOAD_META_SIZE + 12];
            AtlasFormat::from_u8(raw_format)?;
            let u = self.upload(i);
            let end = u.data_off.checked_add(u.data_len).ok_or(FrameError::Overflow("upload"))?;
            if end > total {
                return Err(FrameError::UploadOutOfRange {
                    id: u.id,
                    off: u.data_off,
                    len: u.data_len,
                    total,
                });
            }
            let expect = usize::from(u.w) * usize::from(u.h) * u.format.bpp();
            // 「仅触摸」条目（独立纹理 + 零字节）没有像素可校验：尺寸字段对渲染核心
            // 无意义（纹理早已驻显存）。其余形态仍按 w*h*bpp 严格对账。
            // v5 脏上传按脏矩形尺寸对账（在 validate_dirty 里做），不按全尺寸对账。
            let dirty_v5 = self.layout.has_dirty() && (u.flags & upload_flags::DIRTY != 0);
            let touch = !dirty_v5 && u.flags & upload_flags::PERSISTENT != 0 && u.data_len == 0;
            if !touch && !dirty_v5 && expect != u.data_len as usize {
                return Err(FrameError::UploadSizeMismatch {
                    id: u.id,
                    w: u.w,
                    h: u.h,
                    format: u.format,
                    len: u.data_len,
                });
            }
        }
        Ok(())
    }

    /// v5 脏段 fail-closed 校验（v4 直接放行）：
    /// - 头保留位 `dirty_flags` / `reserved4` 必须为 0；`n_dirty <= MAX_DIRTY_RECTS`（decode 已先查）；
    /// - 每条带 `DIRTY` 位的上传必须同时带 `PERSISTENT` 位且格式为 `Rgba8`；
    /// - 每条脏矩形：`upload_index < n_uploads`、不重复、`pad == 0`、`flags` 只允许
    ///   [`dirty_flags::MERGE_ADJACENT`]、目标上传同时带 `PERSISTENT | DIRTY` 且 `Rgba8`、
    ///   `w != 0 && h != 0`、`x + w <= UploadMeta.w`、`y + h <= UploadMeta.h`、
    ///   `data_len == w * h * 4`；
    /// - 每条带 `DIRTY` 位的上传必须被恰好一条脏矩形引用（1:1）。
    fn validate_dirty(&self) -> Result<(), FrameError> {
        if !self.layout.has_dirty() {
            return Ok(());
        }
        if self.header.dirty_flags != 0 || self.header.reserved4 != 0 {
            return Err(FrameError::DirtyHeaderReserved {
                dirty_flags: self.header.dirty_flags,
                reserved4: self.header.reserved4,
            });
        }
        if self.header.n_dirty > MAX_DIRTY_RECTS {
            return Err(FrameError::DirtyTooMany {
                count: self.header.n_dirty,
                max: MAX_DIRTY_RECTS,
            });
        }
        for i in 0..self.header.n_uploads as usize {
            let u = self.upload(i);
            if u.flags & upload_flags::DIRTY != 0
                && (u.flags & upload_flags::PERSISTENT == 0 || u.format != AtlasFormat::Rgba8)
            {
                return Err(FrameError::DirtyUploadFlags {
                    upload_index: i as u32,
                    flags: u.flags,
                    format: u.format,
                });
            }
        }
        // seen 按 n_uploads 开表：n_uploads 已受帧长 / 24 约束，O(1) 查重与配对。
        let mut seen = vec![false; self.header.n_uploads as usize];
        for i in 0..self.header.n_dirty as usize {
            let r = self.dirty(i);
            if r.pad != 0 {
                return Err(FrameError::DirtyPaddingNonZero {
                    index: i as u32,
                    pad: r.pad,
                });
            }
            if r.flags & !dirty_flags::MERGE_ADJACENT != 0 {
                return Err(FrameError::DirtyRectFlags {
                    index: i as u32,
                    flags: r.flags,
                });
            }
            if r.upload_index >= self.header.n_uploads {
                return Err(FrameError::DirtyOutOfRange {
                    index: i as u32,
                    upload_index: r.upload_index,
                    n_uploads: self.header.n_uploads,
                });
            }
            if seen[r.upload_index as usize] {
                return Err(FrameError::DirtyDuplicate {
                    index: i as u32,
                    upload_index: r.upload_index,
                });
            }
            seen[r.upload_index as usize] = true;
            let u = self.upload(r.upload_index as usize);
            if u.flags & upload_flags::DIRTY == 0
                || u.flags & upload_flags::PERSISTENT == 0
                || u.format != AtlasFormat::Rgba8
            {
                return Err(FrameError::DirtyUploadFlags {
                    upload_index: r.upload_index,
                    flags: u.flags,
                    format: u.format,
                });
            }
            if r.w == 0 || r.h == 0 {
                return Err(FrameError::DirtySizeMismatch {
                    index: i as u32,
                    upload_index: r.upload_index,
                    expect: 0,
                    got: u64::from(u.data_len),
                });
            }
            let x_end = u32::from(r.x) + u32::from(r.w);
            let y_end = u32::from(r.y) + u32::from(r.h);
            if x_end > u32::from(u.w) || y_end > u32::from(u.h) {
                return Err(FrameError::DirtyOutOfRange {
                    index: i as u32,
                    upload_index: r.upload_index,
                    n_uploads: self.header.n_uploads,
                });
            }
            let expect = u64::from(r.w) * u64::from(r.h) * 4;
            if expect != u64::from(u.data_len) {
                return Err(FrameError::DirtySizeMismatch {
                    index: i as u32,
                    upload_index: r.upload_index,
                    expect,
                    got: u64::from(u.data_len),
                });
            }
        }
        for i in 0..self.header.n_uploads as usize {
            let u = self.upload(i);
            if u.flags & upload_flags::DIRTY != 0 && !seen[i] {
                return Err(FrameError::DirtyUnpaired {
                    upload_index: i as u32,
                });
            }
        }
        Ok(())
    }

    pub fn upload(&self, i: usize) -> UploadMeta {
        let b = &self.uploads[i * UPLOAD_META_SIZE..(i + 1) * UPLOAD_META_SIZE];
        UploadMeta::decode(b)
    }

    pub fn upload_pixels(&self, u: &UploadMeta) -> &'a [u8] {
        &self.upload_data[u.data_off as usize..(u.data_off + u.data_len) as usize]
    }

    pub fn glyph(&self, i: usize) -> GlyphInst {
        let n = self.layout.glyph_size();
        GlyphInst::decode(&self.glyphs[i * n..(i + 1) * n], self.layout)
    }

    pub fn quad(&self, i: usize) -> QuadInst {
        let n = self.layout.quad_size();
        QuadInst::decode(&self.quads[i * n..(i + 1) * n], self.layout)
    }

    /// 颜色矩阵条数（无矩阵块时恒 0）。
    pub fn color_matrix_count(&self) -> usize {
        self.color_matrices.len() / COLOR_MATRIX_SIZE
    }

    /// 第 `i` 条颜色矩阵（20 个 `f32`，4 行 × 5 列行优先；越界即 panic）。
    pub fn color_matrix(&self, i: usize) -> [f32; COLOR_MATRIX_FLOATS] {
        let b = &self.color_matrices[i * COLOR_MATRIX_SIZE..(i + 1) * COLOR_MATRIX_SIZE];
        let mut out = [0f32; COLOR_MATRIX_FLOATS];
        for (k, slot) in out.iter_mut().enumerate() {
            *slot = rd_f32(b, k * 4);
        }
        out
    }

    /// 第 `quad_i` 条 quad 绑定的矩阵下标；[`MATRIX_INDEX_NONE`] = 该 quad 无矩阵。
    pub fn quad_matrix_index(&self, quad_i: usize) -> u32 {
        if self.quad_matrix_indices.is_empty() {
            MATRIX_INDEX_NONE
        } else {
            rd_u32(self.quad_matrix_indices, quad_i * 4)
        }
    }

    pub fn rect(&self, i: usize) -> RectInst {
        let n = self.layout.rect_size();
        RectInst::decode(&self.rects[i * n..(i + 1) * n], self.layout)
    }

    /// 命令流第 `i` 条（v1 帧 `n_cmds == 0`，越界即 panic —— 消费侧先看 [`Self::cmd_count`]）。
    pub fn cmd(&self, i: usize) -> Cmd {
        Cmd::decode(&self.cmds[i * CMD_SIZE..(i + 1) * CMD_SIZE])
    }

    pub fn cmd_count(&self) -> usize {
        self.header.n_cmds as usize
    }

    pub fn gradient(&self, i: usize) -> GradientStop {
        GradientStop::decode(&self.gradients[i * GRADIENT_STOP_SIZE..(i + 1) * GRADIENT_STOP_SIZE])
    }

    pub fn spec(&self, i: usize) -> GlyphSpec {
        GlyphSpec::decode(&self.specs[i * GLYPH_SPEC_SIZE..(i + 1) * GLYPH_SPEC_SIZE])
    }

    pub fn spec_count(&self) -> usize {
        self.header.n_specs as usize
    }

    pub fn glyph_count(&self) -> usize {
        self.header.n_glyphs as usize
    }

    pub fn upload_count(&self) -> usize {
        self.header.n_uploads as usize
    }

    /// v5 脏矩形条数（v4 恒 0）。
    pub fn dirty_rect_count(&self) -> usize {
        self.header.n_dirty as usize
    }

    /// 第 `i` 条脏矩形（先看 [`Self::dirty_rect_count`]，越界即 panic）。
    pub fn dirty(&self, i: usize) -> DirtyRect {
        let n = DIRTY_RECT_SIZE;
        DirtyRect::decode(&self.dirty_rects[i * n..(i + 1) * n])
    }

    /// 按 `upload_index` 查脏矩形（v4 或没有配对时返回 `None`）。
    pub fn dirty_for_upload(&self, upload_index: u32) -> Option<DirtyRect> {
        (0..self.dirty_rect_count())
            .map(|i| self.dirty(i))
            .find(|r| r.upload_index == upload_index)
    }

    /// 本帧布局是否带 v5 脏段语义。
    pub fn has_dirty(&self) -> bool {
        self.layout.has_dirty()
    }

    pub fn quad_count(&self) -> usize {
        self.header.n_quads as usize
    }

    pub fn rect_count(&self) -> usize {
        self.header.n_rects as usize
    }

    // —— v3 文本段访问器（§17.3–17.5）；v1/v2 计数为 0，越界即 panic（先看 count）。 ——

    pub fn text_style_count(&self) -> usize {
        self.header.reserved1 as usize
    }

    pub fn text_run_count(&self) -> usize {
        self.header.reserved0 as usize
    }

    pub fn ruby_count(&self) -> usize {
        self.header.reserved3 as usize
    }

    /// 字符串池总字节数（= 头 `text_bytes`）。
    pub fn text_string_bytes(&self) -> usize {
        self.text_strings.len()
    }

    /// 字符串池原始字节（注音等池绝对偏移区间用；UTF-8 合法性已在解码期校验）。
    pub fn text_pool(&self) -> &'a [u8] {
        self.text_strings
    }

    pub fn text_style(&self, i: usize) -> TextStyle {
        let n = TEXT_STYLE_SIZE;
        TextStyle::decode(&self.text_styles[i * n..(i + 1) * n])
    }

    pub fn text_run(&self, i: usize) -> TextRun {
        let n = TEXT_RUN_SIZE;
        TextRun::decode(&self.text_runs[i * n..(i + 1) * n])
    }

    /// 第 `i` 条文本 run 的逐格目标前进宽（物理 px，码点序与该 run 文本一致）；
    /// bit1 尾段缺省（`flags` bit1=0 或该 run 未登记）时返回 `None`。
    pub fn text_advances(&self, i: usize) -> Option<&[f32]> {
        self.text_advances.get(i).and_then(|v| v.as_deref())
    }

    pub fn ruby(&self, i: usize) -> Ruby {
        let n = RUBY_SIZE;
        Ruby::decode(&self.rubies[i * n..(i + 1) * n])
    }

    /// 一条 run 指向的原始 UTF-8 字节切片（已在 [`Self::validate_text`] 验过边界）。
    pub fn run_bytes(&self, run: TextRun) -> &'a [u8] {
        let s = run.str_off as usize;
        let e = s + run.str_len as usize;
        &self.text_strings[s..e]
    }

    /// 一条 run 指向的文本（合法 UTF-8；解码期已校验）。
    pub fn text_string(&self, run: TextRun) -> &'a str {
        std::str::from_utf8(self.run_bytes(run)).expect("validate_text 已保证 UTF-8")
    }
}

/// 字节偏移是否落在 UTF-8 字符边界（`i == len` 也算；续字节 `0x80..=0xBF` 不是边界）。
fn is_utf8_boundary(b: &[u8], i: usize) -> bool {
    i == b.len() || b[i] < 0x80 || b[i] >= 0xC0
}

fn take<'a>(
    bytes: &'a [u8],
    off: usize,
    count: u32,
    item: usize,
    name: &'static str,
) -> Result<(&'a [u8], usize), FrameError> {
    let len = (count as usize)
        .checked_mul(item)
        .ok_or(FrameError::Overflow(name))?;
    let end = off.checked_add(len).ok_or(FrameError::Overflow(name))?;
    if end > bytes.len() {
        return Err(FrameError::Overflow(name));
    }
    Ok((&bytes[off..end], end))
}

/// 解码 bit1 文本 advances 尾段（CAP-51/54）。
///
/// 布局：0..3 个 `0x00` 对齐 pad（块起点对齐 4 B）→ `u32 n` →
/// 条目 `[u32 run_index, u32 count, count×f32 目标前进宽 px]`。返回按下标索引的表与新偏移。
fn decode_text_advances(
    bytes: &[u8],
    off: usize,
    n_runs: usize,
) -> Result<(Vec<Option<Vec<f32>>>, usize), FrameError> {
    let pad = (4 - off % 4) % 4;
    if off.checked_add(pad).ok_or(FrameError::Overflow("text_advances pad"))? > bytes.len() {
        return Err(FrameError::Overflow("text_advances pad"));
    }
    if bytes[off..off + pad].iter().any(|&p| p != 0) {
        return Err(FrameError::TrailingBytes { at: off, extra: pad });
    }
    let mut off = off + pad;
    if off + 4 > bytes.len() {
        return Err(FrameError::Overflow("text_advances count"));
    }
    let n = rd_u32(bytes, off);
    off += 4;
    if n > MAX_TEXT_ADV_RUNS {
        return Err(FrameError::TextAdvancesTooMany {
            count: n,
            max: MAX_TEXT_ADV_RUNS,
        });
    }
    let mut table: Vec<Option<Vec<f32>>> = vec![None; n_runs];
    for _ in 0..n {
        if off + 8 > bytes.len() {
            return Err(FrameError::Overflow("text_advances entry"));
        }
        let run_index = rd_u32(bytes, off);
        off += 4;
        let count = rd_u32(bytes, off);
        off += 4;
        if run_index as usize >= n_runs {
            return Err(FrameError::TextAdvancesOutOfRange {
                run: run_index,
                runs: n_runs as u32,
            });
        }
        if count > MAX_TEXT_ADV_PER_RUN {
            return Err(FrameError::TextAdvancesTooMany {
                count,
                max: MAX_TEXT_ADV_PER_RUN,
            });
        }
        let len = count as usize;
        let data_end = off
            .checked_add(len * 4)
            .ok_or(FrameError::Overflow("text_advances data"))?;
        if data_end > bytes.len() {
            return Err(FrameError::Overflow("text_advances data"));
        }
        let mut values = Vec::with_capacity(len);
        for _ in 0..len {
            values.push(rd_f32(bytes, off));
            off += 4;
        }
        table[run_index as usize] = Some(values);
    }
    Ok((table, off))
}

// ---------------------------------------------------------------------------
// LE 读写helpers（无 unsafe、无 bytemuck）
// ---------------------------------------------------------------------------

fn put_u16(o: &mut Vec<u8>, v: u16) {
    o.extend_from_slice(&v.to_le_bytes());
}
fn put_i16(o: &mut Vec<u8>, v: i16) {
    o.extend_from_slice(&v.to_le_bytes());
}
fn put_u32(o: &mut Vec<u8>, v: u32) {
    o.extend_from_slice(&v.to_le_bytes());
}
fn put_u64(o: &mut Vec<u8>, v: u64) {
    o.extend_from_slice(&v.to_le_bytes());
}
fn put_f32(o: &mut Vec<u8>, v: f32) {
    o.extend_from_slice(&v.to_le_bytes());
}
fn rd_u16(b: &[u8], o: usize) -> u16 {
    u16::from_le_bytes([b[o], b[o + 1]])
}
fn rd_i16(b: &[u8], o: usize) -> i16 {
    i16::from_le_bytes([b[o], b[o + 1]])
}
fn rd_u32(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}
fn rd_u64(b: &[u8], o: usize) -> u64 {
    u64::from_le_bytes([
        b[o], b[o + 1], b[o + 2], b[o + 3], b[o + 4], b[o + 5], b[o + 6], b[o + 7],
    ])
}
fn rd_f32(b: &[u8], o: usize) -> f32 {
    f32::from_bits(rd_u32(b, o))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn glyph_id_is_stable_and_discriminating() {
        let a = glyph_id("Saitamaar", 0, 'あ' as u32, 24);
        let b = glyph_id("Saitamaar", 0, 'あ' as u32, 24);
        assert_eq!(a, b);
        assert_ne!(a, glyph_id("Saitamaar", 1, 'あ' as u32, 24));
        assert_ne!(a, glyph_id("Saitamaar", 0, 'い' as u32, 24));
        assert_ne!(a, glyph_id("Saitamaar", 0, 'あ' as u32, 32));
        // 金标：Kotlin `FrameIrGlyphIdTest` 必须复刻同一常量
        assert_eq!(glyph_id("Saitamaar", 0, 0x3042, 24), GOLDEN_ID);
    }

    /// `glyph_id("Saitamaar", 0, 0x3042, 24)`；Kotlin 侧同值，改哈希即双端红。
    const GOLDEN_ID: u64 = 0x42d8_9919_d782_a568;

    #[test]
    fn persistent_texture_upload_and_touch_roundtrip() {
        let mut b = FrameBuilder::new(64, 64);
        b.upload_persistent_rgba8(TEX, 2, 1, &[1, 2, 3, 4, 5, 6, 7, 8]);
        b.touch_texture(TEX);
        b.quad(QuadInst {
            id: TEX,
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
        let bytes = b.encode();
        let f = Frame::decode(&bytes).expect("decode");
        assert_eq!(f.upload_count(), 2);
        let up = f.upload(0);
        assert_eq!(up.flags, upload_flags::PERSISTENT);
        assert_eq!((up.w, up.h, up.data_len), (2, 1, 8));
        assert_eq!(f.upload_pixels(&up), &[1, 2, 3, 4, 5, 6, 7, 8]);
        // 触摸条目：零字节、零尺寸，必须能通过解码校验
        let touch = f.upload(1);
        assert_eq!(touch.flags, upload_flags::PERSISTENT);
        assert_eq!(touch.data_len, 0);
        assert!(f.upload_pixels(&touch).is_empty());
        let q = f.quad(0);
        assert_eq!(q.id, TEX);
        assert_eq!(q.flags, quad_flags::TEX_STANDALONE);
        assert_eq!((q.z, q.blend), (5, 0));
    }

    /// 本文件的固定纹理 id（避开十六进制字面量里出现非数字）。
    const TEX: u64 = 0x1_2345_6789;

    /// 金标：独立纹理 id 与字形 id 走**同一个** FNV 口径（见 [`texture_id`]）。
    #[test]
    fn texture_id_is_stable_and_namespaced() {
        assert_eq!(texture_id("立绘A", 100, 200), texture_id("立绘A", 100, 200));
        assert_ne!(texture_id("立绘A", 100, 200), texture_id("立绘B", 100, 200));
        assert_ne!(texture_id("立绘A", 100, 200), texture_id("立绘A", 101, 200));
        // 与字形 id 不撞：前缀域不同（`tex\0` vs 字体名）
        assert_ne!(texture_id("Saitamaar", 0, 0), glyph_id("Saitamaar", 0, 0, 0));
        assert_eq!(texture_id("Saitamaar", 0x3042, 24), TEX_GOLDEN_ID);
    }

    /// `texture_id("Saitamaar", 0x3042, 24)`；Kotlin 侧同值。
    const TEX_GOLDEN_ID: u64 = 0x8457_3ee4_deb3_b999;

    #[test]
    fn roundtrip_header_and_instances() {
        let mut b = FrameBuilder::new(1280, 720);
        b.generation(42).screen_key(0xdead_beef).background(0xFF10_2030);
        b.upload_r8(7, 2, 2, &[0, 128, 255, 1]);
        b.upload_rgba8(9, 1, 1, &[10, 20, 30, 40]);
        b.rect(RectInst::solid(0.0, 0.0, 10.0, 10.0, 0x80FF_0000));
        let bytes = b.encode();
        assert_eq!(bytes.len(), b.total_size());
        let f = Frame::decode(&bytes).expect("decode");
        assert_eq!(f.header.canvas_w, 1280);
        assert_eq!(f.header.generation, 42);
        assert_eq!(f.header.screen_key, 0xdead_beef);
        assert_eq!(f.glyph_count(), 0);
        assert_eq!(f.upload_count(), 2);
        assert_eq!(f.rect_count(), 1);
        let u7 = f.upload(0);
        assert_eq!((u7.w, u7.h, u7.format), (2, 2, AtlasFormat::R8));
        assert_eq!(f.upload_pixels(&u7), &[0, 128, 255, 1]);
        let u9 = f.upload(1);
        assert_eq!((u9.w, u9.h, u9.format), (1, 1, AtlasFormat::Rgba8));
        assert_eq!(f.upload_pixels(&u9), &[10, 20, 30, 40]);
    }

    #[test]
    fn rejects_bad_magic_and_version() {
        let mut b = FrameBuilder::new(4, 4);
        b.rect(RectInst::solid(0.0, 0.0, 1.0, 1.0, 0xFFFF_FFFF));
        let mut bytes = b.encode();
        bytes[0] ^= 0xFF;
        assert!(matches!(Frame::decode(&bytes), Err(FrameError::BadMagic(_))));

        let mut bytes = b.encode();
        bytes[4] = 3;
        assert!(matches!(
            Frame::decode(&bytes),
            Err(FrameError::VersionMismatch(3))
        ));
    }

    #[test]
    fn rejects_truncated_and_out_of_range_upload() {
        let mut b = FrameBuilder::new(4, 4);
        b.upload_r8(1, 4, 4, &[0u8; 16]);
        let bytes = b.encode();
        assert!(matches!(
            Frame::decode(&bytes[..40]),
            Err(FrameError::TooShort(40))
        ));
        let mut bad = bytes.clone();
        // 把 upload data_len 改大 1 ⇒ 超出 upload_data 段
        let off = HEADER_SIZE_V4 + 20;
        let v = rd_u32(&bad, off);
        bad[off..off + 4].copy_from_slice(&(v + 1).to_le_bytes());
        assert!(matches!(
            Frame::decode(&bad),
            Err(FrameError::UploadOutOfRange { .. })
        ));
        // v2 头只有 96 B 时也算截断：先过 magic/版本，再在头部长度上挡住。
        let mut short = bytes.clone();
        short[4] = VERSION as u8;
        assert!(matches!(
            Frame::decode(&short[..110]),
            Err(FrameError::TooShort(110))
        ));
    }

    // ---------------------------------------------------------------
    // v4：viewport / content_scale / clip / 命令流
    // ---------------------------------------------------------------

    #[test]
    fn v4_layout_is_the_only_layout() {
        let b = FrameBuilder::new(320, 240);
        let bytes = b.encode();
        assert_eq!(bytes.len(), HEADER_SIZE_V4, "v4 空帧只有 128 B 头");
        assert_eq!(rd_u16(&bytes, 4), VERSION_V4);
        let f = Frame::decode(&bytes).expect("v4 必须解码");
        assert_eq!(f.layout, Layout::V4);
        assert_eq!(f.header.viewport_w, 320.0);
        assert_eq!(f.header.content_scale_x, 1.0);
        assert_eq!(f.cmd_count(), 0);
        assert_eq!(f.header.device_size(), (320, 240));
    }

    #[test]
    fn v4_clip_and_nested_groups_roundtrip() {
        let mut b = FrameBuilder::new(200, 100);
        b.viewport(10.0, 5.0, 180.0, 90.0).content_scale(2.0, 2.0);
        b.camera(0.0, 0.0, 360.0, 180.0);
        let clip = Clip::new(8.0, 4.0, 100.0, 60.0, 6.0);
        b.rect(RectInst::solid(0.0, 0.0, 10.0, 10.0, 0x80FF_0000).clipped(clip));
        b.begin_layer(128, group_flags::ADDITIVE);
        b.begin_layer(64, 0);
        b.rect(RectInst::solid(1.0, 1.0, 2.0, 2.0, 0x40FF_CC00));
        b.end_layer();
        b.end_layer();
        let bytes = b.encode();
        let f = Frame::decode(&bytes).expect("v4 必须解码");
        assert_eq!(f.layout, Layout::V4);
        assert_eq!(f.header.viewport_x, 10.0);
        assert_eq!(f.header.viewport_w, 180.0);
        assert_eq!(f.header.content_scale_x, 2.0);
        assert_eq!(f.header.device_size(), (360, 180));
        assert_eq!(f.rect(0).clip, clip);
        assert_eq!(f.rect(1).clip, Clip::NONE);
        assert_eq!(f.cmd_count(), 6, "2 draw + push/push/draw/pop/pop");
        let c0 = f.cmd(0);
        assert_eq!((c0.op, c0.index), (cmd_op::RECT, 0));
        let c1 = f.cmd(1);
        assert_eq!(c1.op, cmd_op::PUSH_GROUP);
        assert_eq!(c1.opacity, 128);
        assert_eq!(c1.flags, group_flags::ADDITIVE);
        assert_eq!(f.cmd(2).opacity, 64, "嵌套组各自携带自己的不透明度");
        assert_eq!(f.cmd(3).op, cmd_op::RECT);
        assert_eq!(f.cmd(3).index, 1);
        assert_eq!(f.cmd(5).op, cmd_op::POP_GROUP);
    }

    #[test]
    fn v2_cmd_stream_is_fail_closed() {
        // 实例下标越界
        let mut b = FrameBuilder::new(8, 8);
        b.rect(RectInst::solid(0.0, 0.0, 1.0, 1.0, 0xFFFF_FFFF));
        let mut bytes = b.encode();
        let cmd_off = bytes.len() - CMD_SIZE;
        bytes[cmd_off + 4..cmd_off + 8].copy_from_slice(&9u32.to_le_bytes());
        assert!(matches!(
            Frame::decode(&bytes),
            Err(FrameError::CmdOutOfRange {
                op: cmd_op::RECT,
                index: 9,
                count: 1
            })
        ));
        // 未知操作码
        let mut bytes = b.encode();
        bytes[cmd_off] = 9;
        assert!(matches!(
            Frame::decode(&bytes),
            Err(FrameError::UnknownCmdOp(9))
        ));
        // 组未闭合：把闭合的 POP 改成 PUSH（编码侧 debug_assert 会挡住未闭合的构建，
        // 所以这里只从字节侧伪造，验证解码侧同样 fail-closed）。
        let mut b = FrameBuilder::new(8, 8);
        b.begin_layer(255, 0);
        b.rect(RectInst::solid(0.0, 0.0, 1.0, 1.0, 0xFFFF_FFFF));
        b.end_layer();
        let mut bytes = b.encode();
        let last = bytes.len() - CMD_SIZE;
        bytes[last] = cmd_op::PUSH_GROUP;
        assert!(matches!(
            Frame::decode(&bytes),
            Err(FrameError::GroupUnbalanced { depth: 2 })
        ));
    }

    #[test]
    fn clip_intersect_is_conservative() {
        let a = Clip::new(0.0, 0.0, 100.0, 100.0, 8.0);
        let b = Clip::new(50.0, 20.0, 200.0, 80.0, 4.0);
        let i = a.intersect(b);
        assert_eq!((i.x0, i.y0, i.x1, i.y1), (50.0, 20.0, 100.0, 80.0));
        assert_eq!(i.radius, 4.0, "半径取更紧的一侧");
        assert_eq!(a.intersect(Clip::NONE), a, "空盒 = 不裁剪，不能把裁剪吃掉");
        assert_eq!(Clip::NONE.intersect(b), b);
        assert!(!Clip::NONE.is_active());
        assert!(i.is_active());
    }

    #[test]
    fn v4_instance_sizes_match_contract() {
        assert_eq!(Layout::V4.glyph_size(), GLYPH_INST_SIZE_V1 + 20 + 4);
        assert_eq!(Layout::V4.quad_size(), QUAD_INST_SIZE_V1 + 20 + 4);
        assert_eq!(Layout::V4.rect_size(), RECT_INST_SIZE_V1 + 20 + 4);
        assert_eq!(Layout::V4.header_size(), HEADER_SIZE_V4);
        assert_eq!(Layout::V4.header_size(), 128);
        assert_eq!(Layout::V5.header_size(), HEADER_SIZE);
        assert_eq!(Layout::V5.header_size(), 144);
        assert_eq!(Layout::V5.glyph_size(), GLYPH_INST_SIZE);
        assert_eq!(Layout::V5.quad_size(), QUAD_INST_SIZE);
        assert_eq!(Layout::V5.rect_size(), RECT_INST_SIZE);
        assert!(!Layout::V4.has_dirty());
        assert!(Layout::V5.has_dirty());
        assert_eq!(TEXT_RUN_SIZE, 60);
    }

    #[test]
    fn empty_frame_is_valid() {
        let b = FrameBuilder::new(320, 240);
        let bytes = b.encode();
        let f = Frame::decode(&bytes).expect("decode");
        assert_eq!(f.glyph_count(), 0);
        assert_eq!(f.header.cam_r, 320.0);
    }
}
