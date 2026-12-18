// 上屏 blit：把画布尺寸的源纹理等比铺进表面矩形，其余留黑边。
// 顶点位置由 uniform 里的目标矩形算出（像素坐标 → NDC，y 向下）；片元直接采样。

struct Params {
    dst: vec4<f32>,     // x, y, w, h（目标像素）
    size: vec4<f32>,    // 目标宽, 目标高, 源宽, 源高
};

@group(0) @binding(0) var<uniform> p: Params;
@group(0) @binding(1) var src_tex: texture_2d<f32>;
@group(0) @binding(2) var src_smp: sampler;

struct VsOut {
    @builtin(position) pos: vec4<f32>,
    @location(0) uv: vec2<f32>,
};

@vertex
fn vs_main(@builtin(vertex_index) vi: u32) -> VsOut {
    var corners = array<vec2<f32>, 6>(
        vec2<f32>(0.0, 0.0),
        vec2<f32>(1.0, 0.0),
        vec2<f32>(0.0, 1.0),
        vec2<f32>(0.0, 1.0),
        vec2<f32>(1.0, 0.0),
        vec2<f32>(1.0, 1.0),
    );
    let c = corners[vi];
    let px = p.dst.xy + c * p.dst.zw;
    let ndc = vec2<f32>(
        px.x / max(p.size.x, 1.0) * 2.0 - 1.0,
        1.0 - px.y / max(p.size.y, 1.0) * 2.0,
    );
    var out: VsOut;
    out.pos = vec4<f32>(ndc, 0.0, 1.0);
    out.uv = c;
    return out;
}

@fragment
fn fs_main(in: VsOut) -> @location(0) vec4<f32> {
    return textureSample(src_tex, src_smp, in.uv);
}
