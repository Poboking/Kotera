// 后处理链（M4）：scene → bloom(4 级 down/up) → grade(LUT) → tint/vignette → present。
//
// 管线约定：
// - 全屏三角不带顶点缓冲（`vi` 直接出 NDC 三点）；
// - 场景先画到 `Rgba8Unorm` 场景纹理（存 sRGB 数字，2D 混合保持旧 Canvas 的 sRGB 数值口径）；
//   后处理采样时用 `decode_srgb` 转线性，bloom 各级在 `Rgba16Float` 里累加（线性、可 >1），
//   合成时写回目标格式；目标是 sRGB 时由硬件编码，非 sRGB 目标由片元手工编（`encode_gamma`）。
// - 所有 pass 共用一份 `Post` uniform（bloom/grade/vignette 强度、tint、阈值、编码开关）。

struct Post {
    bloom: f32,
    grade: f32,
    vignette: f32,
    encode_gamma: f32,
    tint: vec4<f32>,
    p2: vec4<f32>, // x = bloom 阈值
};

@group(0) @binding(0) var<uniform> u: Post;
@group(0) @binding(1) var src_tex: texture_2d<f32>;
@group(0) @binding(2) var src_smp: sampler;

struct VsOut {
    @builtin(position) pos: vec4<f32>,
    @location(0) uv: vec2<f32>,
};

@vertex
fn vs_full(@builtin(vertex_index) vi: u32) -> VsOut {
    var corners = array<vec2<f32>, 3>(
        vec2<f32>(-1.0, -1.0),
        vec2<f32>(3.0, -1.0),
        vec2<f32>(-1.0, 3.0),
    );
    let p = corners[vi];
    var out: VsOut;
    out.pos = vec4<f32>(p, 0.0, 1.0);
    // NDC y 向上，纹素 y 向下
    out.uv = vec2<f32>((p.x + 1.0) * 0.5, 1.0 - (p.y + 1.0) * 0.5);
    return out;
}

fn texel() -> vec2<f32> {
    return 1.0 / max(vec2<f32>(textureDimensions(src_tex)), vec2<f32>(1.0));
}

fn box4(uv: vec2<f32>) -> vec3<f32> {
    let t = texel();
    var c = textureSample(src_tex, src_smp, uv + vec2<f32>(-t.x, -t.y)).rgb;
    c = c + textureSample(src_tex, src_smp, uv + vec2<f32>(t.x, -t.y)).rgb;
    c = c + textureSample(src_tex, src_smp, uv + vec2<f32>(-t.x, t.y)).rgb;
    c = c + textureSample(src_tex, src_smp, uv + vec2<f32>(t.x, t.y)).rgb;
    return c * 0.25;
}

/// sRGB 传输函数逆变换（场景纹理是 Unorm，存的是 sRGB 数字）。
fn decode_srgb(c: vec3<f32>) -> vec3<f32> {
    let x = clamp(c, vec3<f32>(0.0), vec3<f32>(1.0));
    let lo = x / 12.92;
    let hi = pow((x + vec3<f32>(0.055)) / 1.055, vec3<f32>(2.4));
    return select(hi, lo, x <= vec3<f32>(0.04045));
}

/// 第一级降采样：场景纹理先解码到线性，再做带软阈值的盒式降采样。
@fragment
fn fs_down_threshold(in: VsOut) -> @location(0) vec4<f32> {
    let t = texel();
    var c = decode_srgb(textureSample(src_tex, src_smp, in.uv + vec2<f32>(-t.x, -t.y)).rgb);
    c = c + decode_srgb(textureSample(src_tex, src_smp, in.uv + vec2<f32>(t.x, -t.y)).rgb);
    c = c + decode_srgb(textureSample(src_tex, src_smp, in.uv + vec2<f32>(-t.x, t.y)).rgb);
    c = c + decode_srgb(textureSample(src_tex, src_smp, in.uv + vec2<f32>(t.x, t.y)).rgb);
    c = c * 0.25;
    let lum = dot(c, vec3<f32>(0.2126, 0.7152, 0.0722));
    let f = max(lum - u.p2.x, 0.0) / max(lum, 0.0001);
    c = c * f;
    return vec4<f32>(c, 1.0);
}

/// 其余各级：纯 box 降采样。
@fragment
fn fs_down(in: VsOut) -> @location(0) vec4<f32> {
    return vec4<f32>(box4(in.uv), 1.0);
}

/// 上采样：双线性 4 抽样 + **加法混合**（目标里已有本级 box 结果）。
@fragment
fn fs_up(in: VsOut) -> @location(0) vec4<f32> {
    return vec4<f32>(box4(in.uv), 1.0);
}

// ---- 合成 ----------------------------------------------------------------
// 组 0：0=uniform、1=scene、2=bloom、3=采样器、4=LUT(3D)
@group(0) @binding(3) var bloom_tex: texture_2d<f32>;
@group(0) @binding(4) var lut_tex: texture_3d<f32>;

/// LUT 采样：`c` 在 0..1，取 texel 中心（与离线生成 LUT 的格点对齐）。
fn sample_lut(c: vec3<f32>) -> vec3<f32> {
    let n = vec3<f32>(textureDimensions(lut_tex));
    let uv = clamp(c, vec3<f32>(0.0), vec3<f32>(1.0)) * ((n - vec3<f32>(1.0)) / n) + (vec3<f32>(0.5) / n);
    return textureSample(lut_tex, src_smp, uv).rgb;
}

/// 线性 → sRGB 传输函数（目标是 Unorm 而非 Srgb 时手工编，精确式，不用 1/2.2 近似）。
fn encode_srgb(c: vec3<f32>) -> vec3<f32> {
    let lo = c * 12.92;
    let hi = 1.055 * pow(max(c, vec3<f32>(0.0)), vec3<f32>(1.0 / 2.4)) - 0.055;
    return select(hi, lo, c <= vec3<f32>(0.0031308));
}

@fragment
fn fs_composite(in: VsOut) -> @location(0) vec4<f32> {
    var c = decode_srgb(textureSample(src_tex, src_smp, in.uv).rgb);
    if (u.bloom > 0.0) {
        c = c + textureSample(bloom_tex, src_smp, in.uv).rgb * u.bloom;
    }
    if (u.grade > 0.0) {
        c = mix(c, sample_lut(c), u.grade);
    }
    c = c * u.tint.rgb;
    if (u.vignette > 0.0) {
        let d = length(in.uv - vec2<f32>(0.5)) * 1.41421356;
        c = c * clamp(1.0 - u.vignette * d * d, 0.0, 1.0);
    }
    if (u.encode_gamma > 0.5) {
        c = encode_srgb(clamp(c, vec3<f32>(0.0), vec3<f32>(1.0)));
    }
    return vec4<f32>(clamp(c, vec3<f32>(0.0), vec3<f32>(1.0)), 1.0);
}
