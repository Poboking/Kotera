//! 后处理链（M4）：`scene → bloom(4 级 down/up) → grade(LUT) → tint/vignette → present`。
//!
//! ## 为什么要有独立模块
//!
//! 后处理是**整帧**的语义（与实例批处理无关），把它塞进 `lib.rs` 会让「画一帧实例」与
//! 「调一条链」两种变化率混在同一个文件里。这里只对外露一个 [`PostFx`] 参数块：
//! 强度全为 0（默认）时 `Canvas` 走**完全原来那条路**（直接画到目标），逐字节不变；
//! 一旦有一项非 0 才切到「场景纹理 + 链」的路径。
//!
//! ## 颜色口径（容易错的一层）
//!
//! - 场景纹理固定 `Rgba8Unorm`：实例着色器直写 sRGB 数字、不做线性化，场景内 alpha
//!   混合保持和旧 Canvas 一样的 sRGB 数值空间口径；后处理采样 scene 时在着色器里
//!   `decode_srgb` 转线性，之后 bloom/调色/染色/暗角全部在线性空间；
//! - bloom 各级 `Rgba16Float`（线性、可 >1，加法累加不早停）；
//! - 合成写目标：目标是 sRGB 变体则硬件编码（`encode_gamma = 0`），是 Unorm 变体
//!   （headless 离屏）则由片元按精确 sRGB 传输函数手工编（`encode_gamma = 1`）。
//!
//! 三条一起才保证「开关后处理」与「不开」在恒等参数下像素一致（`tests/post_fx.rs` 钉住）。

use std::collections::HashMap;

use bytemuck::{Pod, Zeroable};

/// 后处理参数（一帧一份；改它不需要重建任何管线）。
#[derive(Clone, Copy, Debug)]
pub struct PostFx {
    /// bloom 强度（0 = 关）。线性加性权重。
    pub bloom: f32,
    /// 调色强度（0 = 关，1 = 完全按 LUT）。LUT 缺省是恒等。
    pub grade: f32,
    /// 顶点色之外的整帧染色乘子（1,1,1 = 不染）。
    pub tint: [f32; 3],
    /// 暗角强度（0 = 关；1 = 四角压到全黑）。
    pub vignette: f32,
    /// bloom 亮部阈值（线性亮度，0..1）。
    pub threshold: f32,
}

impl Default for PostFx {
    fn default() -> Self {
        Self {
            bloom: 0.0,
            grade: 0.0,
            tint: [1.0, 1.0, 1.0],
            vignette: 0.0,
            threshold: 0.75,
        }
    }
}

impl PostFx {
    /// 全关 = 走原路径（不建场景纹理、不多一个 pass）。
    pub fn is_off(&self) -> bool {
        self.bloom <= 0.0
            && self.grade <= 0.0
            && self.vignette <= 0.0
            && self.tint == [1.0, 1.0, 1.0]
    }

    /// 扁平编码长度：`[bloom, grade, tint_r, tint_g, tint_b, vignette, threshold]`。
    pub const SLICE_LEN: usize = 7;

    /// 打包成扁平 `f32` 序列（JNI / FFI / 配置文件共用的唯一线上格式）。
    pub fn to_slice(self) -> [f32; Self::SLICE_LEN] {
        [
            self.bloom,
            self.grade,
            self.tint[0],
            self.tint[1],
            self.tint[2],
            self.vignette,
            self.threshold,
        ]
    }

    /// 从扁平序列还原。**长度必须正好 [Self::SLICE_LEN]、全部有限、强度非负** ——
    /// 非有限值会经 GPU 传播成整屏 NaN/黑，所以坏输入在这里当场拒收而不是「夹一下凑合」。
    pub fn from_slice(v: &[f32]) -> Result<Self, String> {
        if v.len() != Self::SLICE_LEN {
            return Err(format!(
                "后处理参数长度 {} ≠ {}",
                v.len(),
                Self::SLICE_LEN
            ));
        }
        if v.iter().any(|x| !x.is_finite()) {
            return Err("后处理参数含 NaN/Inf".to_string());
        }
        if v[0] < 0.0 || v[1] < 0.0 || v[5] < 0.0 {
            return Err("后处理强度必须非负".to_string());
        }
        if v[2] < 0.0 || v[3] < 0.0 || v[4] < 0.0 {
            return Err("染色乘子必须非负".to_string());
        }
        Ok(Self {
            bloom: v[0],
            grade: v[1],
            tint: [v[2], v[3], v[4]],
            vignette: v[5],
            threshold: v[6].clamp(0.0, 1.0),
        })
    }
}


/// 场景纹理格式：**Unorm**（存 sRGB 数字，2D 混合与旧 Canvas 同口径）；后处理采样时手工解码。
pub(crate) const SCENE_FORMAT: wgpu::TextureFormat = wgpu::TextureFormat::Rgba8Unorm;

/// bloom 级数（每级半分辨率）。
const BLOOM_LEVELS: usize = 4;

/// LUT 边长（16³ = 4096 格，RGBA8 = 64 KiB）。
const LUT_SIZE: u32 = 16;

#[repr(C)]
#[derive(Clone, Copy, Pod, Zeroable)]
struct PostParams {
    bloom: f32,
    grade: f32,
    vignette: f32,
    encode_gamma: f32,
    tint: [f32; 4],
    p2: [f32; 4],
}

/// 一个分辨率档下的全部中间纹理与绑定组（尺寸变了整组重建）。
struct Targets {
    size: (u32, u32),
    scene_view: wgpu::TextureView,
    /// 各级 bloom 目标（依次半分辨率）。
    mips: Vec<wgpu::TextureView>,
    /// 降采样各级的源绑定（level 0 源 = 场景纹理）。
    down_groups: Vec<wgpu::BindGroup>,
    /// 上采样各级的源绑定（level i 源 = mip[i+1]）。
    up_groups: Vec<wgpu::BindGroup>,
    composite_group: wgpu::BindGroup,
}

pub(crate) struct PostChain {
    pub fx: PostFx,
    params: wgpu::Buffer,
    sampler: wgpu::Sampler,
    /// LUT 纹理本体：view 不持有所有权，纹理掉了 view 就是悬空的。
    _lut_tex: wgpu::Texture,
    lut_view: wgpu::TextureView,
    sample_layout: wgpu::BindGroupLayout,
    composite_layout: wgpu::BindGroupLayout,
    pipe_down_threshold: wgpu::RenderPipeline,
    pipe_down: wgpu::RenderPipeline,
    pipe_up: wgpu::RenderPipeline,
    composites: HashMap<wgpu::TextureFormat, wgpu::RenderPipeline>,
    targets: Option<Targets>,
}

impl PostChain {
    /// 建链：此时还不知道目标格式，合成管线在首次提交时按格式惰性建。
    ///
    pub fn new(device: &wgpu::Device) -> Self {
        let sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("kotera-post-sampler"),
            address_mode_u: wgpu::AddressMode::ClampToEdge,
            address_mode_v: wgpu::AddressMode::ClampToEdge,
            address_mode_w: wgpu::AddressMode::ClampToEdge,
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            mipmap_filter: wgpu::MipmapFilterMode::Nearest,
            ..Default::default()
        });
        let (lut_tex, lut_view) = identity_lut(device);
        let params = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("kotera-post-params"),
            size: std::mem::size_of::<PostParams>() as u64,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });

        let sample_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("kotera-post-sample-layout"),
            entries: &[
                uniform_entry(0),
                texture_entry(1),
                sampler_entry(2),
            ],
        });
        let composite_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("kotera-post-composite-layout"),
            entries: &[
                uniform_entry(0),
                texture_entry(1),
                sampler_entry(2),
                texture_entry(3),
                wgpu::BindGroupLayoutEntry {
                    binding: 4,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                        view_dimension: wgpu::TextureViewDimension::D3,
                        multisampled: false,
                    },
                    count: None,
                },
            ],
        });

        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("kotera-post-shader"),
            source: wgpu::ShaderSource::Wgsl(include_str!("post.wgsl").into()),
        });
        let sample_pipeline_layout =
            device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
                label: Some("kotera-post-sample-pl"),
                bind_group_layouts: &[Some(&sample_layout)],
                immediate_size: 0,
            });
        let _ = &sample_pipeline_layout;

        let mip_format = wgpu::TextureFormat::Rgba16Float;
        let pipe_down_threshold = fullscreen_pipeline(
            device,
            &shader,
            &sample_pipeline_layout,
            "fs_down_threshold",
            mip_format,
            None,
            "kotera-post-down-threshold",
        );
        let pipe_down = fullscreen_pipeline(
            device,
            &shader,
            &sample_pipeline_layout,
            "fs_down",
            mip_format,
            None,
            "kotera-post-down",
        );
        // 上采样是**加法**：目标里已有本级降采样结果，叠加后成为「本级 + 上一级」。
        let pipe_up = fullscreen_pipeline(
            device,
            &shader,
            &sample_pipeline_layout,
            "fs_up",
            mip_format,
            Some(wgpu::BlendState {
                color: wgpu::BlendComponent {
                    src_factor: wgpu::BlendFactor::One,
                    dst_factor: wgpu::BlendFactor::One,
                    operation: wgpu::BlendOperation::Add,
                },
                alpha: wgpu::BlendComponent {
                    src_factor: wgpu::BlendFactor::One,
                    dst_factor: wgpu::BlendFactor::One,
                    operation: wgpu::BlendOperation::Add,
                },
            }),
            "kotera-post-up",
        );
        Self {
            fx: PostFx::default(),
            params,
            sampler,
            _lut_tex: lut_tex,
            lut_view,
            sample_layout,
            composite_layout,
            pipe_down_threshold,
            pipe_down,
            pipe_up,
            composites: HashMap::new(),
            targets: None,
        }
    }

    /// 换调色 LUT：`size³` 格 RGBA8 行主序。`grade` 强度调制混合比。
    pub fn set_lut(&mut self, device: &wgpu::Device, size: u32, rgba: &[u8]) -> Result<(), String> {
        let n = size.max(2);
        let need = (n * n * n * 4) as usize;
        if rgba.len() != need {
            return Err(format!("LUT 字节数 {} != {n}³×4 = {need}", rgba.len()));
        }
        let tex = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("kotera-post-lut"),
            size: wgpu::Extent3d {
                width: n,
                height: n,
                depth_or_array_layers: n,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D3,
            format: wgpu::TextureFormat::Rgba8Unorm,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
            texture_binding_view_dimension: Some(wgpu::TextureViewDimension::D3),
        });
        device.queue().write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &tex,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            rgba,
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(n * 4),
                rows_per_image: Some(n),
            },
            wgpu::Extent3d {
                width: n,
                height: n,
                depth_or_array_layers: n,
            },
        );
        self.lut_view = tex.create_view(&Default::default());
        self._lut_tex = tex;
        // 绑定组里持有的是旧 view：尺寸/内容变了必须重建整组。
        self.targets = None;
        Ok(())
    }

    /// 换分辨率时必须调用：中间纹理与绑定组全部作废。
    pub fn invalidate(&mut self) {
        self.targets = None;
    }

    fn ensure_targets(&mut self, device: &wgpu::Device, w: u32, h: u32) {
        if matches!(&self.targets, Some(t) if t.size == (w, h)) {
            return;
        }
        let scene_tex = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("kotera-post-scene"),
            size: wgpu::Extent3d {
                width: w,
                height: h,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: SCENE_FORMAT,
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::TEXTURE_BINDING,
            view_formats: &[],
            texture_binding_view_dimension: Some(wgpu::TextureViewDimension::D2),
        });
        let scene_view = scene_tex.create_view(&Default::default());

        let mut mips = Vec::with_capacity(BLOOM_LEVELS);
        let mut down_groups = Vec::with_capacity(BLOOM_LEVELS);
        let mut mw = w;
        let mut mh = h;
        let mut prev = scene_view.clone();
        for _ in 0..BLOOM_LEVELS {
            mw = (mw / 2).max(1);
            mh = (mh / 2).max(1);
            let tex = device.create_texture(&wgpu::TextureDescriptor {
                label: Some("kotera-post-mip"),
                size: wgpu::Extent3d {
                    width: mw,
                    height: mh,
                    depth_or_array_layers: 1,
                },
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format: wgpu::TextureFormat::Rgba16Float,
                usage: wgpu::TextureUsages::RENDER_ATTACHMENT
                    | wgpu::TextureUsages::TEXTURE_BINDING,
                view_formats: &[],
                texture_binding_view_dimension: Some(wgpu::TextureViewDimension::D2),
            });
            let view = tex.create_view(&Default::default());
            down_groups.push(self.sample_group(device, &prev));
            prev = view.clone();
            mips.push(view);
        }
        // 上采样：level i 的源是 mip[i+1]
        let mut up_groups = Vec::with_capacity(BLOOM_LEVELS - 1);
        for i in 0..(BLOOM_LEVELS - 1) {
            up_groups.push(self.sample_group(device, &mips[i + 1]));
        }
        let composite_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("kotera-post-composite"),
            layout: &self.composite_layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: self.params.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: wgpu::BindingResource::TextureView(&scene_view),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::Sampler(&self.sampler),
                },
                wgpu::BindGroupEntry {
                    binding: 3,
                    resource: wgpu::BindingResource::TextureView(&mips[0]),
                },
                wgpu::BindGroupEntry {
                    binding: 4,
                    resource: wgpu::BindingResource::TextureView(&self.lut_view),
                },
            ],
        });
        self.targets = Some(Targets {
            size: (w, h),
            scene_view,
            mips,
            down_groups,
            up_groups,
            composite_group,
        });
    }

    fn sample_group(&self, device: &wgpu::Device, view: &wgpu::TextureView) -> wgpu::BindGroup {
        device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("kotera-post-sample"),
            layout: &self.sample_layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: self.params.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: wgpu::BindingResource::TextureView(view),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::Sampler(&self.sampler),
                },
            ],
        })
    }

    /// 按目标格式惰性建合成管线（surface 与离屏格式可能不同）。
    fn ensure_composite(&mut self, device: &wgpu::Device, format: wgpu::TextureFormat) {
        if self.composites.contains_key(&format) {
            return;
        }
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("kotera-post-composite-shader"),
            source: wgpu::ShaderSource::Wgsl(include_str!("post.wgsl").into()),
        });
        let layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("kotera-post-composite-pl"),
            bind_group_layouts: &[Some(&self.composite_layout)],
            immediate_size: 0,
        });
        let pipe = fullscreen_pipeline(
            device,
            &shader,
            &layout,
            "fs_composite",
            format,
            None,
            "kotera-post-composite",
        );
        self.composites.insert(format, pipe);
    }

    /// 画一整帧：场景 → bloom → 合成到 `target`。
    ///
    /// @param draw_scene 画场景的回调（由 `Canvas` 提供：它持有实例缓冲与 run 表）
    pub fn render(
        &mut self,
        device: &wgpu::Device,
        queue: &wgpu::Queue,
        width: u32,
        height: u32,
        target: &wgpu::TextureView,
        target_format: wgpu::TextureFormat,
        bg: wgpu::Color,
        mut draw_scene: impl FnMut(&mut wgpu::CommandEncoder, &wgpu::TextureView),
    ) {
        self.ensure_targets(device, width, height);
        self.ensure_composite(device, target_format);
        let params = PostParams {
            bloom: self.fx.bloom,
            grade: self.fx.grade,
            vignette: self.fx.vignette,
            encode_gamma: if is_srgb(target_format) { 0.0 } else { 1.0 },
            tint: [self.fx.tint[0], self.fx.tint[1], self.fx.tint[2], 1.0],
            p2: [self.fx.threshold, 0.0, 0.0, 0.0],
        };
        queue.write_buffer(&self.params, 0, bytemuck::bytes_of(&params));

        let mut encoder = device.create_command_encoder(&wgpu::CommandEncoderDescriptor {
            label: Some("kotera-post-encoder"),
        });
        let targets = self.targets.as_ref().expect("ensured");
        // 1) 场景 → scene_view
        draw_scene(&mut encoder, &targets.scene_view);
        // 2) 降采样链（level 0 带亮部阈值）
        for (i, group) in targets.down_groups.iter().enumerate() {
            let pipe = if i == 0 {
                &self.pipe_down_threshold
            } else {
                &self.pipe_down
            };
            fullscreen_pass(
                &mut encoder,
                pipe,
                group,
                &targets.mips[i],
                wgpu::LoadOp::Clear(wgpu::Color::TRANSPARENT),
            );
        }
        // 3) 上采样链（从最小级往回叠，加法混合）
        for i in (0..(BLOOM_LEVELS - 1)).rev() {
            fullscreen_pass(
                &mut encoder,
                &self.pipe_up,
                &targets.up_groups[i],
                &targets.mips[i],
                wgpu::LoadOp::Load,
            );
        }
        // 4) 合成 → 目标
        let composite = self
            .composites
            .get(&target_format)
            .expect("composite pipeline ensured");
        {
            let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("kotera-post-composite"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: target,
                    resolve_target: None,
                    depth_slice: None,
                    ops: wgpu::Operations {
                        // 合成写满整幅，不需要清屏（清屏也只是多一次带宽）。
                        load: wgpu::LoadOp::Clear(bg),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
                multiview_mask: None,
            });
            pass.set_pipeline(composite);
            pass.set_bind_group(0, &targets.composite_group, &[]);
            pass.draw(0..3, 0..1);
        }
        queue.submit(Some(encoder.finish()));
    }
}

fn uniform_entry(binding: u32) -> wgpu::BindGroupLayoutEntry {
    wgpu::BindGroupLayoutEntry {
        binding,
        visibility: wgpu::ShaderStages::FRAGMENT,
        ty: wgpu::BindingType::Buffer {
            ty: wgpu::BufferBindingType::Uniform,
            has_dynamic_offset: false,
            min_binding_size: None,
        },
        count: None,
    }
}

fn texture_entry(binding: u32) -> wgpu::BindGroupLayoutEntry {
    wgpu::BindGroupLayoutEntry {
        binding,
        visibility: wgpu::ShaderStages::FRAGMENT,
        ty: wgpu::BindingType::Texture {
            sample_type: wgpu::TextureSampleType::Float { filterable: true },
            view_dimension: wgpu::TextureViewDimension::D2,
            multisampled: false,
        },
        count: None,
    }
}

/// 该格式是否是 sRGB 变体（硬件会自动做线性 → sRGB 编码）。
fn is_srgb(format: wgpu::TextureFormat) -> bool {
    matches!(
        format,
        wgpu::TextureFormat::Rgba8UnormSrgb | wgpu::TextureFormat::Bgra8UnormSrgb
    )
}

fn sampler_entry(binding: u32) -> wgpu::BindGroupLayoutEntry {    wgpu::BindGroupLayoutEntry {
        binding,
        visibility: wgpu::ShaderStages::FRAGMENT,
        ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
        count: None,
    }
}

fn fullscreen_pipeline(
    device: &wgpu::Device,
    shader: &wgpu::ShaderModule,
    layout: &wgpu::PipelineLayout,
    entry: &str,
    format: wgpu::TextureFormat,
    blend: Option<wgpu::BlendState>,
    label: &str,
) -> wgpu::RenderPipeline {
    device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
        label: Some(label),
        layout: Some(layout),
        vertex: wgpu::VertexState {
            module: shader,
            entry_point: Some("vs_full"),
            compilation_options: Default::default(),
            buffers: &[],
        },
        primitive: wgpu::PrimitiveState {
            topology: wgpu::PrimitiveTopology::TriangleList,
            strip_index_format: None,
            front_face: wgpu::FrontFace::Ccw,
            cull_mode: None,
            polygon_mode: wgpu::PolygonMode::Fill,
            unclipped_depth: false,
            conservative: false,
        },
        depth_stencil: None,
        multisample: wgpu::MultisampleState::default(),
        fragment: Some(wgpu::FragmentState {
            module: shader,
            entry_point: Some(entry),
            compilation_options: Default::default(),
            targets: &[Some(wgpu::ColorTargetState {
                format,
                blend,
                write_mask: wgpu::ColorWrites::ALL,
            })],
        }),
        multiview_mask: None,
        cache: None,
    })
}

fn fullscreen_pass(
    encoder: &mut wgpu::CommandEncoder,
    pipeline: &wgpu::RenderPipeline,
    group: &wgpu::BindGroup,
    target: &wgpu::TextureView,
    load: wgpu::LoadOp<wgpu::Color>,
) {
    let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
        label: Some("kotera-post-pass"),
        color_attachments: &[Some(wgpu::RenderPassColorAttachment {
            view: target,
            resolve_target: None,
            depth_slice: None,
            ops: wgpu::Operations {
                load,
                store: wgpu::StoreOp::Store,
            },
        })],
        depth_stencil_attachment: None,
        timestamp_writes: None,
        occlusion_query_set: None,
        multiview_mask: None,
    });
    pass.set_pipeline(pipeline);
    pass.set_bind_group(0, group, &[]);
    pass.draw(0..3, 0..1);
}

/// 恒等 LUT：`out = in`。有了它，`grade` 强度调到 1 也只是多一次采样。
fn identity_lut(device: &wgpu::Device) -> (wgpu::Texture, wgpu::TextureView) {
    let n = LUT_SIZE;
    let mut data = vec![0u8; (n * n * n * 4) as usize];
    for b in 0..n {
        for g in 0..n {
            for r in 0..n {
                let o = (((b * n + g) * n + r) * 4) as usize;
                data[o] = scale_channel(r, n);
                data[o + 1] = scale_channel(g, n);
                data[o + 2] = scale_channel(b, n);
                data[o + 3] = 255;
            }
        }
    }
    let tex = device.create_texture(&wgpu::TextureDescriptor {
        label: Some("kotera-post-lut"),
        size: wgpu::Extent3d {
            width: n,
            height: n,
            depth_or_array_layers: n,
        },
        mip_level_count: 1,
        sample_count: 1,
        dimension: wgpu::TextureDimension::D3,
        format: wgpu::TextureFormat::Rgba8Unorm,
        usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
        view_formats: &[],
        texture_binding_view_dimension: Some(wgpu::TextureViewDimension::D3),
    });
    device
        .queue()
        .write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &tex,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            &data,
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(n * 4),
                rows_per_image: Some(n),
            },
            wgpu::Extent3d {
                width: n,
                height: n,
                depth_or_array_layers: n,
            },
        );
    let view = tex.create_view(&Default::default());
    (tex, view)
}

fn scale_channel(v: u32, n: u32) -> u8 {
    ((v * 255 + (n - 1) / 2) / (n - 1)).min(255) as u8
}
