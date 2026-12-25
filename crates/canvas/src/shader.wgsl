// FrameIR 实例化 2D 管线 —— 三种 mode 共用一条 draw call。
//
// 顶点：每实例 6 个顶点（两个三角形），顶点位置由实例矩形与角点表算出。
// 坐标：像素坐标，原点左上，y 向下；视口尺寸来自 Globals。
// 颜色：直通 alpha，片元内统一预乘，混合 = (One, OneMinusSrcAlpha)。

// 正交相机矩形（画布像素，原点左上，y 向下）：l, t, r, b。
// 帧头 cam_* 缺省 = 整个画布，此时投影与「按视口尺寸归一」逐位等价。
struct Globals {
    cam: vec4<f32>,
};

@group(0) @binding(0) var<uniform> g: Globals;
@group(0) @binding(1) var atlas_tex: texture_2d<f32>;
@group(0) @binding(2) var atlas_smp: sampler;

/// 帧内颜色矩阵表（20 f32/条，4 行 × 5 列行优先；第 5 列偏移为 0..255 刻度，此处除 255 归一）。
/// 空表时绑定一个 1-f32 dummy 数组；无矩阵 quad 的 matrix_index = 0xFFFFFFFF。
@group(1) @binding(0) var<storage, read> color_matrices: array<f32>;

struct Inst {
    @location(0) rect: vec4<f32>,   // x, y, w, h（画布空间）
    @location(1) uv: vec4<f32>,     // u0, v0, u1, v1（渐变时 = 终点 rgb + 轴；圆角时 = 四角半径）
    @location(2) color: vec4<f32>,  // straight alpha rgba（组不透明度已乘进 a）
    @location(3) mode: u32,         // 0=coverage, 1=texture, 2=solid, 3=gradient, 4=mask, 5=msdf, 6=rounded, 7=color glyph, 8=LCD glyph
    @location(4) extra: f32,        // 渐变终点 alpha（其余 mode 恒 0）
    // 效果打包：低 8 位描边 px、次 8 位发光 px、bit16 = 加色组、bit17 = 源已预乘。
    @location(5) effects: u32,
    // 圆角裁剪盒（画布空间 x0,y0,x1,y1；空盒 = 不裁剪）+ 半径 px。
    @location(6) clip: vec4<f32>,
    @location(7) clip_r: f32,
    /// 绕实例中心旋转弧度（0 = 不旋转；复用实例尾部 pad 槽，不扩 stride）。
    @location(8) rot: f32,
    /// 颜色矩阵槽位：`0` = 无矩阵；`N>0` = 矩阵表下标 `N-1`；只对纹理 quad 有效。
    @location(9) matrix_slot: u32,
};

struct VsOut {
    @builtin(position) pos: vec4<f32>,
    @location(0) uv: vec2<f32>,
    @location(1) color: vec4<f32>,
    @location(2) lpos: vec2<f32>,               // 实例内的归一化局部坐标（0..1），渐变取轴用
    @location(3) stop: vec3<f32>,               // 渐变终点色（= 实例 uv.xyz）/ 圆角半径 r,tl..br
    @location(4) @interpolate(flat) stop_a: f32, // 渐变终点 alpha / MSDF 描边 px
    @location(5) @interpolate(flat) axis: f32,  // 渐变轴（= 实例 uv.w）/ 圆角左下半径
    @location(6) @interpolate(flat) mode: u32,
    @location(7) @interpolate(flat) size: vec2<f32>,
    @location(8) @interpolate(flat) effects: u32,
    @location(9) canvas: vec2<f32>,             // 片元的画布空间像素坐标（裁剪距离场用）
    @location(10) @interpolate(flat) clip: vec4<f32>,
    @location(11) @interpolate(flat) clip_r: f32,
    @location(12) @interpolate(flat) matrix_slot: u32,
};

/// 加色组标志位（与 Rust 侧 `canvas::EFFECT_ADDITIVE` 同值）。
const EFFECT_ADDITIVE: u32 = 0x10000u;

/// 预乘组标志位（与 Rust 侧 `canvas::EFFECT_PREMUL` 同值）：rgb 已乘过 alpha，不再乘第二次。
const EFFECT_PREMUL: u32 = 0x20000u;

/// 目标为 sRGB 变体（硬件写目标时编码一次）：片元输出的 sRGB 数字要先转线性，
/// 否则会二次 gamma 整体变亮，与 Canvas 像素对不上。
const EFFECT_LINEARIZE: u32 = 0x40000u;

fn srgb_to_linear_channel(c: f32) -> f32 {
    let x = clamp(c, 0.0, 1.0);
    if (x <= 0.04045) {
        return x / 12.92;
    }
    return pow((x + 0.055) / 1.055, 2.4);
}

@vertex
fn vs_main(@builtin(vertex_index) vi: u32, inst: Inst) -> VsOut {
    var corners = array<vec2<f32>, 6>(
        vec2<f32>(0.0, 0.0),
        vec2<f32>(1.0, 0.0),
        vec2<f32>(0.0, 1.0),
        vec2<f32>(0.0, 1.0),
        vec2<f32>(1.0, 0.0),
        vec2<f32>(1.0, 1.0),
    );
    let c = corners[vi];
    var px = inst.rect.xy + c * inst.rect.zw;
    if (inst.rot != 0.0) {
        // 绕矩形中心旋转；裁剪/渐变仍用未旋转的 lpos，画布位置用旋转后的 px。
        let center = inst.rect.xy + inst.rect.zw * 0.5;
        let local = (c - vec2<f32>(0.5)) * inst.rect.zw;
        let cs = cos(inst.rot);
        let sn = sin(inst.rot);
        px = center + vec2<f32>(local.x * cs - local.y * sn, local.x * sn + local.y * cs);
    }
    let span = max(g.cam.zw - g.cam.xy, vec2<f32>(1.0, 1.0));
    let ndc = vec2<f32>(
        (px.x - g.cam.x) / span.x * 2.0 - 1.0,
        1.0 - (px.y - g.cam.y) / span.y * 2.0,
    );
    var out: VsOut;
    out.pos = vec4<f32>(ndc, 0.0, 1.0);
    out.uv = inst.uv.xy + c * (inst.uv.zw - inst.uv.xy);
    out.color = inst.color;
    out.lpos = c;
    out.stop = inst.uv.xyz;
    out.stop_a = inst.extra;
    out.axis = inst.uv.w;
    out.mode = inst.mode;
    // 实例尺寸的单一来源 = 矩形（不再占独立顶点属性）。
    out.size = inst.rect.zw;
    out.effects = inst.effects;
    // 画布空间位置：裁剪必须活在画布空间，才不受 scissor 的屏幕轴对齐限制。
    out.canvas = px;
    out.clip = inst.clip;
    out.clip_r = inst.clip_r;
    out.matrix_slot = inst.matrix_slot;
    return out;
}

/// 圆角盒有符号距离（负 = 内部）。
fn sd_round_box(p: vec2<f32>, half: vec2<f32>, r: f32) -> f32 {
    let b = max(half - vec2<f32>(r, r), vec2<f32>(0.0));
    let q = abs(p) - b;
    return length(max(q, vec2<f32>(0.0, 0.0))) + min(max(q.x, q.y), 0.0) - r;
}

/// 4×5 颜色矩阵变换：输入直通 alpha `src`（rgb 未乘 a），返回直通 alpha 结果。
/// 矩阵行 `m[r*5+0..3]` 权重，第 5 列 `m[r*5+4]` 为 0..255 刻度偏移，除 255 归一。
fn apply_color_matrix(mi: u32, src: vec4<f32>) -> vec4<f32> {
    var out = vec4<f32>(0.0);
    for (var r = 0u; r < 4u; r = r + 1u) {
        let base = mi * 20u + r * 5u;
        let row = vec4<f32>(
            color_matrices[base],
            color_matrices[base + 1],
            color_matrices[base + 2],
            color_matrices[base + 3]);
        let bias = color_matrices[base + 4] / 255.0;
        var v = dot(src, row) + bias;
        if (v != v) { v = 0.0; }
        out[r] = clamp(v, 0.0, 1.0);
    }
    return out;
}

/// 裁剪覆盖率：`fwidth` 必须在**一致控制流**里调用（WGSL 导数要求），
/// 所以距离场无条件算，空盒用 `select` 退回 1.0 —— 不开裁剪的实例多花约 10 条 ALU，
/// 换掉的是「片元级分支内取导数」的未定义行为。
fn clip_coverage(canvas_px: vec2<f32>, clip: vec4<f32>, clip_r: f32) -> f32 {
    let on = clip.z > clip.x && clip.w > clip.y;
    let half = max((clip.zw - clip.xy) * 0.5, vec2<f32>(0.0));
    let center = clip.xy + half;
    let r = clamp(clip_r, 0.0, min(half.x, half.y));
    let d = sd_round_box(canvas_px - center, half, r);
    let w = max(fwidth(d), 1e-4);
    return select(1.0, clamp(-d / w + 0.5, 0.0, 1.0), on);
}

/// 单实例着色（**直通 alpha**：rgb 不带 alpha，预乘在 fs_main 里做一次）。
fn shade(in: VsOut) -> vec4<f32> {
    let ca = in.color.a;
    if (in.mode == 0u) {
        // 覆盖度：图集 R 通道（SDF 或有符号覆盖）
        let cov = textureSample(atlas_tex, atlas_smp, in.uv).r;
        let a = cov * ca;
        return vec4<f32>(in.color.rgb, a);
    } else if (in.mode == 1u) {
        // 有色纹理（图片/立绘等）：**纹理已预乘 alpha**（打包端 KTX2 预乘 / 上传前 RGBA8 预乘，
        // 与旧 Canvas premultiplied Bitmap 同口径），硬件线性过滤与 mip 都在预乘空间，透明边不渗色。
        let t = textureSample(atlas_tex, atlas_smp, in.uv);
        if (in.matrix_slot != 0u) {
            // 矩阵分支：忽略顶点 tint / 组不透明度（C# `EmueraConsole.cs:1977-1980`、
            // `ImageLayerManager.cs:129-138` 矩阵优先于 Opacity）。先从预乘 t 还原直通 src，
            // 过矩阵后就地重新预乘返回。槽位 1 基，解码回 0 基矩阵下标。
            let mi = in.matrix_slot - 1u;
            let src_a = t.a;
            let src_rgb = select(vec3<f32>(0.0), t.rgb / src_a, src_a > 1e-6);
            let m = apply_color_matrix(mi, vec4<f32>(src_rgb, src_a));
            return vec4<f32>(m.rgb * m.a, m.a);
        }
        let a = t.a * ca;
        // 预乘组（离屏已合成）时实例色 rgb 已含 alpha，不再乘 ca。
        let k = select(ca, 1.0, (in.effects & EFFECT_PREMUL) != 0u);
        return vec4<f32>(t.rgb * in.color.rgb * k, a);
    } else if (in.mode == 3u) {
        // 两停点线性渐变：起点 = color.rgb、终点 = stop，轴由 axis 选（0 = 水平，1 = 垂直）。
        // 插值在 sRGB 数值空间做（与 Android LinearGradient 的逐通道线性同口径）。
        let k = clamp(select(in.lpos.x, in.lpos.y, in.axis > 0.5), 0.0, 1.0);
        let rgb = mix(in.color.rgb, in.stop, k);
        let a = mix(ca, in.stop_a, k);
        return vec4<f32>(rgb, a);
    } else if (in.mode == 4u) {
        // 直通 alpha **掩码**：RGB 只由实例色决定（与老路径 `(a shl 24) or fore` 同义）。
        // 字形位图的 RGB 不是颜色，可能是白也可能是灰（缺字盒），乘进去会变暗。
        let t = textureSample(atlas_tex, atlas_smp, in.uv);
        let a = t.a * ca;
        return vec4<f32>(in.color.rgb, a);
    } else if (in.mode == 5u) {
        // MSDF：三通道**中值**才是距离（单通道阈值会在笔画交接的角点塌陷）。
        // `fwidth` 把距离场换算成屏幕空间像素宽 —— 同一个字形位图在任意 DPR / 缩放档下
        // 都保持 1 px 抗锯齿边，这是「多档字号共用一个字形」的前提。
        let s = textureSample(atlas_tex, atlas_smp, in.uv).rgb;
        let dist = max(min(s.r, s.g), min(max(s.r, s.g), s.b)) - 0.5;
        let w = max(fwidth(dist), 1e-4);
        // 效果位：低 8 位描边 px、次 8 位发光 px。因为 `dist / w` 已经是「以屏幕像素
        // 为单位」的距离，直接加像素数就是外扩 —— 不需要知道字形的距离场范围。
        // 全关（effects == 0）时下面两段都退化为 `clamp(dist / w + 0.5)` 的原路径。
        let outline = f32(in.effects & 0xFFu);
        let glow = f32((in.effects >> 8u) & 0xFFu);
        var a = clamp(dist / w + 0.5 + outline, 0.0, 1.0);
        if (glow > 0.0) {
            // 发光：字形边界外 glow px 的软外晕（二次衰减，边界处 0.5），与实心覆盖取 max；
            // 不改变内部实心值，也不需要第二条实例或第二个颜色。`dist / w` 换成屏幕像素，
            // 距离为**有符号**（外负内正）：光晕从边界向外 0→0.5 递减，内部恒 0.5 被 max 吃掉。
            let t = clamp(1.0 + dist / w / glow, 0.0, 1.0);
            a = max(a, t * t * 0.5);
        }
        a = a * ca;
        return vec4<f32>(in.color.rgb, a);
    } else if (in.mode == 7u) {
        // 彩色字形（COLR/emoji）：图集是 RGBA **直通 alpha**，保留字形自带 RGB，只乘组不透明度。
        // 非预乘组返回直通色（fs_main 统一乘 a 预乘）；预乘组就地预乘，避免 fs_main 跳过后偏亮。
        let t = textureSample(atlas_tex, atlas_smp, in.uv);
        let a = t.a * ca;
        let k = select(1.0, a, (in.effects & EFFECT_PREMUL) != 0u);
        return vec4<f32>(t.rgb * k, a);
    } else if (in.mode == 8u) {
        // LCD RGB 亚像素字形：图集三通道即为 R/G/B 子像素覆盖率。片元只输出覆盖率
        // （在 fs_main 里早退），文字色由 LCD 专用管线的 blend constant 提供：
        // dst.rgb * (1 - cov.rgb) + color.rgb * cov.rgb，逐通道精确混合。
        let cov = textureSample(atlas_tex, atlas_smp, in.uv).rgb;
        return vec4<f32>(cov, ca);
    } else if (in.mode == 6u) {
        // 圆角纯色块：局部像素坐标 → 圆角盒有符号距离（负=内部），1 px 抗锯齿。
        // 四角半径来自 uv（tl,tr,br,bl），按所在象限选一个；半径先夹到半边长的一半以内。
        let px = in.lpos * in.size;
        let half = in.size * 0.5;
        let q = px - half;
        let lr = select(vec2<f32>(in.stop.x, in.stop.z), vec2<f32>(in.stop.y, in.axis), in.lpos.x > 0.5);
        let rad = clamp(select(lr.x, lr.y, in.lpos.y > 0.5), 0.0, min(half.x, half.y));
        let b = half - vec2<f32>(rad, rad);
        let u = abs(q) - b;
        let d = length(max(u, vec2<f32>(0.0, 0.0)))
            + min(max(u.x, u.y), 0.0) - rad;
        // 覆盖率：直边/内部区域 = clamp(0.5 - d)（像素中心到边界的距离即面积差）。
        // 圆角外侧象限里法线是斜的（45° 时 √2），且像素方框与小半径圆弧的相对位置远，
        // `0.5 - d` 会在圆角切点高估覆盖（实测差 10~17/255）。这里用「局部切平面 = 单位
        // 法线 n 的 半平面」与单位像素方框的精确交面积（两个均匀分布之和的 CDF）：
        // S=A·X+B·Y（X,Y∈[-.5,.5]，A=max(|nx|,|ny|), B=min(...)），求 P(S<=t)，t=-d。
        // 曲率二阶误差 ~1/(24R)，半径 ≥8 时 <0.6/255。
        let corner = u.x > 0.0 && u.y > 0.0;
        var cov = clamp(0.5 - d, 0.0, 1.0);
        if (corner) {
            let lu = length(u);
            let A = max(u.x, u.y) / lu;
            let B = min(u.x, u.y) / lu;
            if (B > 1e-5) {
                let h = (A + B) * 0.5;
                let m = (A - B) * 0.5;
                let t = -d;
                if (t <= -h) {
                    cov = 0.0;
                } else if (t >= h) {
                    cov = 1.0;
                } else if (t <= -m) {
                    cov = (t + h) * (t + h) / (2.0 * A * B);
                } else if (t >= m) {
                    cov = 1.0 - (h - t) * (h - t) / (2.0 * A * B);
                } else {
                    cov = B / (2.0 * A) + (t + m) / A;
                }
            }
        }
        let a = clamp(cov, 0.0, 1.0) * ca;
        return vec4<f32>(in.color.rgb, a);
    }
    // 纯色
    return vec4<f32>(in.color.rgb, ca);
}

@fragment
fn fs_main(in: VsOut) -> @location(0) vec4<f32> {
    let s = shade(in);
    if (in.mode == 8u) {
        // LCD 管线：rgb = 覆盖率（含实例 alpha 与裁剪），混合常量负责文字 RGB；
        // alpha = cov_a + dst.a*(1-cov_a)（与管线 alpha 混合因子 One/OneMinusSrcAlpha 对应）。
        let cov = clamp(s.rgb * s.a, vec3<f32>(0.0), vec3<f32>(1.0));
        let c = cov * clip_coverage(in.canvas, in.clip, in.clip_r);
        let a = dot(c, vec3<f32>(0.299, 0.587, 0.114));
        return vec4<f32>(c, a);
    }
    var rgb = s.rgb;
    if ((in.effects & EFFECT_LINEARIZE) != 0u) {
        rgb = vec3<f32>(
            srgb_to_linear_channel(rgb.r),
            srgb_to_linear_channel(rgb.g),
            srgb_to_linear_channel(rgb.b),
        );
    }
    // 预乘只在这里做一次：管线唯一的混合方程是 premultiplied `(One, OneMinusSrcAlpha)`。
    // 默认档 = 帧里是直通 alpha ⇒ 乘一次；预乘组（离屏已合成好的层）或 mode 1（纹理已预乘，
    // shade 已乘过 tint/ca）⇒ rgb 原样上屏。
    // 括号不能省：WGSL 里 `&` 的优先级**高于** `!=`，`a & b != 0u` 会被解析成 `a & (b != 0u)`。
    let already_premul = ((in.effects & EFFECT_PREMUL) != 0u) || (in.mode == 1u);
    var c = select(
        vec4<f32>(rgb * s.a, s.a),
        vec4<f32>(rgb, s.a),
        already_premul,
    );
    // 圆角裁剪：预乘空间里乘覆盖率等价于乘 alpha（rgb 已预乘）。
    c = c * clip_coverage(in.canvas, in.clip, in.clip_r);
    // 加色组：输出 alpha = 0 ⇒ 混合方程 (One, OneMinusSrcAlpha) 退化成 dst' = c + dst（纯加色、
    // 不写 dst alpha）。于是「整组加光」不需要第二套 pipeline、不增加 draw call。
    if ((in.effects & EFFECT_ADDITIVE) != 0u) {
        c.a = 0.0;
    }
    return c;
}
