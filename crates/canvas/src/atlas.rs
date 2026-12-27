//! 字形图集：**多页** shelf 装箱 + 上传 + UV 查询 + 冷页重置。
//!
//! 为什么是多页：移动端 2×2048²、桌面 4 页（契约 §3.3 / 裁定 8），单页满了就丢字形
//! 在「多档字号 + MSDF（≥32px 档）」下必炸；而字形数据**每帧都会随帧重发**
//! （编码侧 `emitGlyphRun` 对每个字形都写一条 upload），所以「丢条目」不是永久丢 ——
//! 下一次提交会把用到的字形重新装回来。
//!
//! 淘汰口径因此刻意极简：**只重置「本帧一格都没用过」的整页**（清 shelves + 清该页条目）。
//! 不做条目级 LRU —— shelf 装箱回收不了洞，条目级淘汰只会把页切碎；而整页重置的代价
//! 上限 = 一页字形的下一帧重传。没有任何可重置页时返回 `None`（调用方记 `atlas_rejected`），
//! 仍然「响亮失败留在读数里，不留在崩溃栈里」。

use std::collections::HashMap;

use frame_ir::AtlasFormat;

#[derive(Clone, Copy, Debug)]
pub struct AtlasRect {
    pub x: u32,
    pub y: u32,
    pub w: u32,
    pub h: u32,
}

#[derive(Clone, Copy, Debug)]
struct Shelf {
    y: u32,
    h: u32,
    x: u32,
}

/// 一格的登记：所在页 + 页内矩形 + 源格式 + SDF 原点 + 最近使用帧号。
#[derive(Clone, Copy, Debug)]
struct Entry {
    page: u32,
    rect: AtlasRect,
    format: AtlasFormat,
    origin: (i32, i32),
    last_used: u64,
}

struct Page {
    texture: wgpu::Texture,
    view: wgpu::TextureView,
    shelves: Vec<Shelf>,
    used_px: u64,
}

/// 本帧新装箱、尚未上传到页纹理的字形/图标。
///
/// `insert` 只做装箱与登记，把 RGBA 字节暂存在这里；帧末 `flush_uploads` 按页
/// 合并成一次 staging buffer 写入 + 一个 encoder 内的逐块拷贝，避免每个新字形
/// 单独走一次 `queue.write_texture`（大批量新字形 / resize 重排时每次调用都有
/// staging belt 分配与提交开销）。
struct PendingUpload {
    page: u32,
    rect: AtlasRect,
    data: Vec<u8>,
}

pub struct Atlas {
    pub size: u32,
    pages: Vec<Page>,
    entries: HashMap<u64, Entry>,
    pending: Vec<PendingUpload>,
    frame_ix: u64,
}

impl Atlas {
    pub fn new(device: &wgpu::Device, size: u32, page_count: u32) -> Self {
        let pages = (0..page_count.max(1))
            .map(|_| new_page(device, size))
            .collect();
        Self {
            size,
            pages,
            entries: HashMap::new(),
            pending: Vec::new(),
            frame_ix: 0,
        }
    }

    pub fn page_count(&self) -> usize {
        self.pages.len()
    }

    /// 逐页纹理视图（渲染侧建 bind group 的唯一来源）。
    pub fn page_views(&self) -> Vec<&wgpu::TextureView> {
        self.pages.iter().map(|p| &p.view).collect()
    }

    /// 进入新一帧：使用计数换代（重置判据 = 「本帧没用过」）。
    pub fn begin_frame(&mut self) {
        self.frame_ix += 1;
    }

    pub fn contains(&self, id: u64) -> bool {
        self.entries.contains_key(&id)
    }

    /// 该格所在的（页号, 页内矩形）；未登记 ⇒ None。
    pub fn locate(&self, id: u64) -> Option<(u32, AtlasRect)> {
        self.entries.get(&id).map(|e| (e.page, e.rect))
    }

    pub fn rect(&self, id: u64) -> Option<AtlasRect> {
        self.entries.get(&id).map(|e| e.rect)
    }

    pub fn origin(&self, id: u64) -> Option<(i32, i32)> {
        self.entries.get(&id).map(|e| e.origin)
    }

    /// 该格的源格式；未登记 ⇒ None（调用方按覆盖度兜底）。
    pub fn format(&self, id: u64) -> Option<AtlasFormat> {
        self.entries.get(&id).map(|e| e.format)
    }

    pub fn set_origin(&mut self, id: u64, origin: (i32, i32)) {
        if let Some(e) = self.entries.get_mut(&id) {
            e.origin = origin;
        }
    }

    /// 归一化 UV（左上/右下）。加半个纹素，配合 Nearest 采样精确命中 texel 中心。
    pub fn uv(&self, r: &AtlasRect) -> (f32, f32, f32, f32) {
        let s = self.size as f32;
        let half = 0.5;
        (
            (r.x as f32 + half) / s,
            (r.y as f32 + half) / s,
            ((r.x + r.w) as f32 - half) / s,
            ((r.y + r.h) as f32 - half) / s,
        )
    }

    pub fn fill_ratio(&self) -> f32 {
        let used: u64 = self.pages.iter().map(|p| p.used_px).sum();
        (used as f32) / (self.size as f32 * self.size as f32 * self.pages.len() as f32)
    }

    /// 装箱 + 上传。同 id 重复插入 = 触摸（刷新使用帧号）并返回原位。
    ///
    /// @return `(页号, 页内矩形)`；所有页都放不下且没有可重置的冷页 ⇒ `None`。
    pub fn insert(
        &mut self,
        id: u64,
        w: u32,
        h: u32,
        format: AtlasFormat,
        data: &[u8],
    ) -> Option<(u32, AtlasRect)> {
        let frame = self.frame_ix;
        if let Some(e) = self.entries.get_mut(&id) {
            e.last_used = frame;
            return Some((e.page, e.rect));
        }
        if w == 0 || h == 0 || w > self.size || h > self.size {
            log::error!("图集拒收 {w}x{h}（页 {0}²）: id={id:#x}", self.size);
            return None;
        }
        let Some(page) = self.pick_page(w, h) else {
            log::error!(
                "图集已满（{} 页 × {}²，已用 {:.1}%），丢弃 id={id:#x}",
                self.pages.len(),
                self.size,
                self.fill_ratio() * 100.0
            );
            return None;
        };
        let rect = self.allocate(page, w, h).expect("pick_page 已验容量");
        let Some(rgba) = to_rgba8(format, w, h, data) else {
            log::error!("图集拒收 id={id:#x}：{w}x{h} 的 {format:?} 字节数与线格式不符");
            return None;
        };
        self.pending.push(PendingUpload {
            page,
            rect,
            data: rgba,
        });
        self.pages[page as usize].used_px += u64::from(w) * u64::from(h);
        self.entries.insert(
            id,
            Entry {
                page,
                rect,
                format,
                origin: (0, 0),
                last_used: frame,
            },
        );
        Some((page, rect))
    }

    /// 把本帧攒下的新条目按页合并上传到页纹理，返回上传条目数。
    ///
    /// 每页只建一个 staging buffer（行 stride 按 `COPY_BYTES_PER_ROW_ALIGNMENT`
    /// 对齐），一次 `write_buffer` 写入，再在同一个 encoder 内逐块
    /// `copy_buffer_to_texture`；整帧最多额外提交一次。必须在渲染编码器提交前调用。
    pub fn flush_uploads(&mut self, device: &wgpu::Device, queue: &wgpu::Queue) -> u32 {
        if self.pending.is_empty() {
            return 0;
        }
        let pending = std::mem::take(&mut self.pending);
        let count = pending.len() as u32;
        let mut buckets: Vec<Vec<PendingUpload>> = (0..self.pages.len()).map(|_| Vec::new()).collect();
        for p in pending {
            if let Some(bucket) = buckets.get_mut(p.page as usize) {
                bucket.push(p);
            }
        }
        let align = wgpu::COPY_BYTES_PER_ROW_ALIGNMENT;
        let mut encoder = device.create_command_encoder(&wgpu::CommandEncoderDescriptor {
            label: Some("kotera-atlas-upload"),
        });
        for (page_idx, items) in buckets.into_iter().enumerate() {
            if items.is_empty() {
                continue;
            }
            let mut total = 0u64;
            let mut layouts = Vec::with_capacity(items.len());
            for it in &items {
                let row_bytes = it.rect.w * 4;
                let stride = row_bytes.div_ceil(align) * align;
                layouts.push((total, stride));
                total += u64::from(stride) * u64::from(it.rect.h);
                total = total.next_multiple_of(4);
            }
            let size = total.max(4);
            let staging = device.create_buffer(&wgpu::BufferDescriptor {
                label: Some("kotera-atlas-staging"),
                size,
                usage: wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            });
            let mut packed = vec![0u8; size as usize];
            for (it, &(offset, stride)) in items.iter().zip(layouts.iter()) {
                let row_bytes = (it.rect.w * 4) as usize;
                for y in 0..it.rect.h as usize {
                    let src = &it.data[y * row_bytes..(y + 1) * row_bytes];
                    let dst = offset as usize + y * stride as usize;
                    packed[dst..dst + row_bytes].copy_from_slice(src);
                }
            }
            queue.write_buffer(&staging, 0, &packed);
            let texture = &self.pages[page_idx].texture;
            for (it, &(offset, stride)) in items.iter().zip(layouts.iter()) {
                encoder.copy_buffer_to_texture(
                    wgpu::TexelCopyBufferInfo {
                        buffer: &staging,
                        layout: wgpu::TexelCopyBufferLayout {
                            offset,
                            bytes_per_row: Some(stride),
                            rows_per_image: Some(it.rect.h),
                        },
                    },
                    wgpu::TexelCopyTextureInfo {
                        texture,
                        mip_level: 0,
                        origin: wgpu::Origin3d {
                            x: it.rect.x,
                            y: it.rect.y,
                            z: 0,
                        },
                        aspect: wgpu::TextureAspect::All,
                    },
                    wgpu::Extent3d {
                        width: it.rect.w,
                        height: it.rect.h,
                        depth_or_array_layers: 1,
                    },
                );
            }
        }
        queue.submit(Some(encoder.finish()));
        count
    }

    /// 找一页能放下 `w×h` 的：先按页序找现有空隙，全满则重置一页**本帧未用**的页再试。
    fn pick_page(&mut self, w: u32, h: u32) -> Option<u32> {
        for (i, page) in self.pages.iter().enumerate() {
            if fits(page, self.size, w, h) {
                return Some(i as u32);
            }
        }
        let frame = self.frame_ix;
        // 冷页重置：该页所有条目 last_used < 本帧。选**已用像素最少**的一页先牺牲。
        let cold = self
            .pages
            .iter()
            .enumerate()
            .filter(|(i, _)| self.page_is_cold(*i as u32, frame))
            .min_by_key(|(i, p)| (p.used_px, *i))
            .map(|(i, _)| i as u32)?;
        self.reset_page(cold);
        if fits(&self.pages[cold as usize], self.size, w, h) {
            Some(cold)
        } else {
            None
        }
    }

    fn page_is_cold(&self, page: u32, frame: u64) -> bool {
        self.entries
            .values()
            .filter(|e| e.page == page)
            .all(|e| e.last_used < frame)
    }

    fn reset_page(&mut self, page: u32) {
        self.entries.retain(|_, e| e.page != page);
        let p = &mut self.pages[page as usize];
        p.shelves.clear();
        p.used_px = 0;
        log::info!("图集第 {page} 页整体重置（冷页回收）");
    }


    fn allocate(&mut self, page: u32, w: u32, h: u32) -> Option<AtlasRect> {
        let size = self.size;
        let p = &mut self.pages[page as usize];
        for s in p.shelves.iter_mut() {
            if s.h >= h && s.x + w <= size {
                let rect = AtlasRect {
                    x: s.x,
                    y: s.y,
                    w,
                    h,
                };
                s.x += w;
                return Some(rect);
            }
        }
        let y = p.shelves.last().map(|s| s.y + s.h).unwrap_or(0);
        if y + h > size || w > size {
            return None;
        }
        p.shelves.push(Shelf { y, h, x: w });
        Some(AtlasRect { x: 0, y, w, h })
    }
}

/// 只读的容量判定（不改 shelf 状态，供 [Atlas::pick_page] 预检）。
fn fits(page: &Page, size: u32, w: u32, h: u32) -> bool {
    if page
        .shelves
        .iter()
        .any(|s| s.h >= h && s.x + w <= size)
    {
        return true;
    }
    let y = page.shelves.last().map(|s| s.y + s.h).unwrap_or(0);
    y + h <= size && w <= size
}

fn new_page(device: &wgpu::Device, size: u32) -> Page {
    let texture = device.create_texture(&wgpu::TextureDescriptor {
        label: Some("kotera-atlas-page"),
        size: wgpu::Extent3d {
            width: size,
            height: size,
            depth_or_array_layers: 1,
        },
        mip_level_count: 1,
        sample_count: 1,
        dimension: wgpu::TextureDimension::D2,
        format: wgpu::TextureFormat::Rgba8Unorm,
        usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
        view_formats: &[],
        texture_binding_view_dimension: Some(wgpu::TextureViewDimension::D2),
    });
    let view = texture.create_view(&Default::default());
    Page {
        texture,
        view,
        shelves: Vec::new(),
        used_px: 0,
    }
}

/// 线格式 → 页纹理（恒 Rgba8Unorm）的唯一换算点。
///
/// 页纹理是**单一格式**（同页混住 R8 字形、RGBA 位图与 MSDF），所以三种线格式
/// 都在这里补齐到 4 B/px。`data.len()` 必须严格等于 `w*h*format.bpp()`：
/// 光栅器 MSDF 输出 3 B/px，若此处仍按 4 B/px 直通，`write_texture` 会把邻行
/// 错位写进图集（2026-12-12 合并前实测错位点）。
fn to_rgba8(format: AtlasFormat, w: u32, h: u32, data: &[u8]) -> Option<Vec<u8>> {
    let px = (w as usize) * (h as usize);
    if data.len() != px * format.bpp() {
        return None;
    }
    match format {
        AtlasFormat::Rgba8 => Some(data.to_vec()),
        // 光栅器 MSDF 输出 RGB8（无 alpha）；采样端只读 .rgb，补 A=255 让页纹理自洽。
        AtlasFormat::Msdf => {
            let mut out = Vec::with_capacity(px * 4);
            for c in data.chunks_exact(3) {
                out.extend_from_slice(&[c[0], c[1], c[2], 255]);
            }
            Some(out)
        }
        // LCD 亚像素覆盖度也是 RGB 三通道（R/G/B 子像素覆盖率），A 补 255。
        AtlasFormat::Subpixel => {
            let mut out = Vec::with_capacity(px * 4);
            for c in data.chunks_exact(3) {
                out.extend_from_slice(&[c[0], c[1], c[2], 255]);
            }
            Some(out)
        }
        AtlasFormat::R8 => {
            let mut out = Vec::with_capacity(px * 4);
            for &v in data {
                out.extend_from_slice(&[v, 0, 0, 255]);
            }
            Some(out)
        }
    }
}
