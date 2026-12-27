//! 上屏 blit：把**画布尺寸**的场景纹理按等比重映射到**表面尺寸**（R7）。
//!
//! 为什么要有这一层：控制台画面是有逻辑分辨率的（FrameIR 帧头 `canvas_w/h`），
//! 而表面尺寸由系统给定（1080p / 1440p / 折叠屏展开后都不一样）。把画布直接渲染到
//! 任意表面尺寸会让「同一场景在不同屏幕上构图不同」；正确做法是画布尺寸固定、
//! 上屏做等比映射并留黑边，于是 DPR / 分辨率只影响清晰度，不影响取景。
//!
//! 采样用 `Linear`（CAP-41）：非整数缩放（窗口过渡/不同 DPR）下文字笔画不再丢、不会因
//! 放大取整倍率在四周突然留出大面积黑边。表面尺寸与画布尺寸相同时**根本不走这里**
//! （调用方直画），逐字节与旧路径相同；UV 此时精确 1:1。

/// 等比适配矩形：返回目标像素坐标系里的 `(x, y, w, h)`，居中、连续缩放（不向下取整）。
///
/// 缩放系数取 `min(dstW/srcW, dstH/srcH)` 保持纵横比；铺满可用区域的那一边贴边，
/// 余量按 `floor` 取整居中（像素对齐，避免半像素黑缝）。
pub fn fit_rect(src: (u32, u32), dst: (u32, u32)) -> [f32; 4] {
    let (sw, sh) = (src.0.max(1) as f32, src.1.max(1) as f32);
    let (dw, dh) = (dst.0.max(1) as f32, dst.1.max(1) as f32);
    let scale = (dw / sw).min(dh / sh);
    let w = (sw * scale).clamp(1.0, dw);
    let h = (sh * scale).clamp(1.0, dh);
    [((dw - w) * 0.5).floor(), ((dh - h) * 0.5).floor(), w, h]
}

/// 上屏 blit 管线：一条全屏两三角形 + `Linear` 采样，绑定源 = 画布纹理。
pub struct Presenter {
    pipeline: wgpu::RenderPipeline,
    layout: wgpu::BindGroupLayout,
    sampler: wgpu::Sampler,
    uniform: wgpu::Buffer,
    source: Option<Source>,
}

struct Source {
    texture: wgpu::Texture,
    view: wgpu::TextureView,
    group: wgpu::BindGroup,
    size: (u32, u32),
}

impl Presenter {
    pub fn new(device: &wgpu::Device, format: wgpu::TextureFormat) -> Self {
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("kotera-blit"),
            source: wgpu::ShaderSource::Wgsl(include_str!("blit.wgsl").into()),
        });
        let layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("kotera-blit-layout"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::VERTEX,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Uniform,
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 1,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                        view_dimension: wgpu::TextureViewDimension::D2,
                        multisampled: false,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 2,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
                    count: None,
                },
            ],
        });
        let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("kotera-blit-pl"),
            bind_group_layouts: &[Some(&layout)],
            immediate_size: 0,
        });
        let pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
            label: Some("kotera-blit"),
            layout: Some(&pipeline_layout),
            vertex: wgpu::VertexState {
                module: &shader,
                entry_point: Some("vs_main"),
                compilation_options: Default::default(),
                buffers: &[],
            },
            fragment: Some(wgpu::FragmentState {
                module: &shader,
                entry_point: Some("fs_main"),
                compilation_options: Default::default(),
                targets: &[Some(wgpu::ColorTargetState {
                    format,
                    blend: None,
                    write_mask: wgpu::ColorWrites::ALL,
                })],
            }),
            primitive: wgpu::PrimitiveState::default(),
            depth_stencil: None,
            multisample: wgpu::MultisampleState::default(),
            multiview_mask: None,
            cache: None,
        });
        let sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("kotera-blit-sampler"),
            address_mode_u: wgpu::AddressMode::ClampToEdge,
            address_mode_v: wgpu::AddressMode::ClampToEdge,
            address_mode_w: wgpu::AddressMode::ClampToEdge,
            // CAP-41：非整数缩放要保住笔画连续性 ⇒ 线性采样（源纹理只有 1 级 mip，mip 过滤不参与）。
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            mipmap_filter: wgpu::MipmapFilterMode::Nearest,
            ..Default::default()
        });
        let uniform = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("kotera-blit-uniform"),
            size: 32,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        Self {
            pipeline,
            layout,
            sampler,
            uniform,
            source: None,
        }
    }

    /// 源纹理尺寸；与 [Self::ensure_source] 的请求不符时返回 false（调用方须先重建）。
    pub fn source_size(&self) -> Option<(u32, u32)> {
        self.source.as_ref().map(|s| s.size)
    }

    /// 准备一张 `size` 大小的画布离屏纹理（尺寸不变时复用，含 bind group）。
    pub fn ensure_source(&mut self, device: &wgpu::Device, format: wgpu::TextureFormat, size: (u32, u32)) {
        if self.source.as_ref().is_some_and(|s| s.size == size) {
            return;
        }
        let texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("kotera-present-src"),
            size: wgpu::Extent3d {
                width: size.0.max(1),
                height: size.1.max(1),
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format,
            // COPY_SRC：场景纹理是窗口帧的回读源（截图/对拍直接从它读回，不经交换链后缓冲）。
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT
                | wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
            texture_binding_view_dimension: Some(wgpu::TextureViewDimension::D2),
        });
        let view = texture.create_view(&Default::default());
        let group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("kotera-blit-group"),
            layout: &self.layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: self.uniform.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: wgpu::BindingResource::TextureView(&view),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::Sampler(&self.sampler),
                },
            ],
        });
        self.source = Some(Source {
            texture,
            view,
            group,
            size,
        });
    }

    /// 源纹理视图（画布尺寸）—— 场景先画进这里。
    pub fn source_view(&self) -> Option<&wgpu::TextureView> {
        self.source.as_ref().map(|s| &s.view)
    }

    /// 把源等比映射进 `dst` 的 `enc`。`bg` 是黑边颜色（与帧背景同色，取景框才不突兀）。
    pub fn draw(
        &self,
        queue: &wgpu::Queue,
        enc: &mut wgpu::CommandEncoder,
        dst: &wgpu::TextureView,
        dst_size: (u32, u32),
        bg: wgpu::Color,
    ) {
        let Some(src) = self.source.as_ref() else {
            return;
        };
        let rect = fit_rect(src.size, dst_size);
        let mut data = [0f32; 8];
        data[..4].copy_from_slice(&rect);
        data[4] = dst_size.0 as f32;
        data[5] = dst_size.1 as f32;
        queue.write_buffer(&self.uniform, 0, crate::f32_slice_as_bytes(&data));
        let mut pass = enc.begin_render_pass(&wgpu::RenderPassDescriptor {
            label: Some("kotera-present"),
            color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                view: dst,
                resolve_target: None,
                depth_slice: None,
                ops: wgpu::Operations {
                    load: wgpu::LoadOp::Clear(bg),
                    store: wgpu::StoreOp::Store,
                },
            })],
            depth_stencil_attachment: None,
            timestamp_writes: None,
            occlusion_query_set: None,
            multiview_mask: None,
        });
        pass.set_pipeline(&self.pipeline);
        pass.set_bind_group(0, &src.group, &[]);
        pass.draw(0..6, 0..1);
    }

    /// 源纹理本体（截图/对拍时读回画布尺寸那一帧用得到）。
    pub fn source_texture(&self) -> Option<&wgpu::Texture> {
        self.source.as_ref().map(|s| &s.texture)
    }
}
