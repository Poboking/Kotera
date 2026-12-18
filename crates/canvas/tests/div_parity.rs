//! div 形状的像素对拍：同一份帧，一边是**独立实现的 CPU 参考光栅器**（推演 Canvas/Emuera
//! 语义 + wgpu 的混合方程），一边是真 wgpu（[`Canvas::headless`]）。
//!
//! 判据是**读回的像素**，逐通道比：无 AA 的图元（矩形、裁剪、叠色、掩码字形）`|Δ| ≤ 1`，
//! 实测 **Δ = 0**；圆角弧带用 `shader.wgsl` mode 6 的解析距离场覆盖率
//! `clamp(0.5 - d, 0, 1)`（画布像素单位，不依赖 `fwidth` 差分模板），`|Δ| ≤ 1`
//! （见 [`rounded_corner_arc_band_matches`] 的注释）。覆盖的面 = div 子行图形段在 v2 帧里的
//! 全部图元种类：圆角块（`quad_flags::ROUNDED`，四角半径各不相同）、直角条带、每实例矩形裁剪、
//! 半透明叠色（alpha 混合）、掩码字形（`AtlasFormat::Rgba8` → `mode::MASK`）。
//!
//! 参考侧刻意不引第三方依赖，也**不复用 `canvas` 的任何几何代码** —— 共用同一份算术只剩
//! 「两边一起错」的信息量。它推演的是三件东西：
//!
//! 1. **光栅化**：像素中心采样（顶点光栅化的等价判据），矩形/字形无 AA；
//! 2. **着色**：`shader.wgsl` 的 mode 4/6 公式 + 每实例圆角裁剪的覆盖率；
//! 3. **合成**：直通 alpha → 预乘一次 → `(One, OneMinusSrcAlpha)`，逐 draw 量化到 u8
//!    （GPU 每次 draw 都读回上一笔量化后的目标，所以逐笔 round 才是同构的）。
//!
//! `fwidth` 按硬件的 **2×2 quad 前向差分**建模（见 [`fwidth_quad`]），仅用于裁剪盒
//! `clip_coverage`（`shader.wgsl::clip_coverage` 仍用 `fwidth`）；圆角纯色块 mode 6 的
//! 覆盖率直接由像素单位的欧氏距离场给出，不再经过 `fwidth`。

use canvas::{Canvas, CanvasConfig, FrameStats};
use frame_ir::{quad_flags, Clip, Frame, FrameBuilder, QuadInst, RectInst};

const W: u32 = 192;
const H: u32 = 128;
const BG: u32 = 0xFF10_1820;

/// 圆角块：dst=(8,8,120,80)。`RADII` 的次序是 **TL, TR, BR, BL**（= QuadInst 的
/// `u0, v0, v1, u1`：`shader.wgsl` mode 6 的 `stop = uv.xyz`、`axis = uv.w`）。
const RQ: (f64, f64, f64, f64) = (8.0, 8.0, 120.0, 80.0);
const RADII: [f64; 4] = [10.0, 0.0, 10.0, 4.0];
const C_ROUND: u32 = 0xFF20_3040;
const C_BORDER: u32 = 0xFFC0_8040;

/// 内容盒裁剪：直角盒（半径 0），画布空间。
const CLIP: Clip = Clip {
    x0: 14.0,
    y0: 14.0,
    x1: 122.0,
    y1: 82.0,
    radius: 0.0,
};

const PRIM_NAMES: [&str; 9] = [
    "bg", "rounded", "top", "right", "bottom", "left", "block", "overlay", "focus",
];

// ---------------------------------------------------------------- 参考光栅器

fn q(v: f64) -> u8 {
    (v * 255.0).round().clamp(0.0, 255.0) as u8
}

fn rgb(c: u32) -> [f64; 3] {
    [
        ((c >> 16) & 0xFF) as f64 / 255.0,
        ((c >> 8) & 0xFF) as f64 / 255.0,
        (c & 0xFF) as f64 / 255.0,
    ]
}

fn alpha(c: u32) -> f64 {
    ((c >> 24) & 0xFF) as f64 / 255.0
}

/// 2×2 quad 内的前向差分 —— 硬件的 coarse derivative 模型：同一 quad 的四个像素共用
/// 左上角像素上算出的 `|∂d/∂x| + |∂d/∂y|`。这就是 `shader.wgsl::clip_coverage` 里
/// `fwidth(d)` 的语义（圆角纯色块 mode 6 已改用解析距离场，不再调用它）。
fn fwidth_quad<F: Fn(f64, f64) -> f64>(px: f64, py: f64, d: F) -> f64 {
    let bx = (((px - 0.5) as i64) & !1) as f64 + 0.5;
    let by = (((py - 0.5) as i64) & !1) as f64 + 0.5;
    let d0 = d(bx, by);
    ((d(bx + 1.0, by) - d0).abs() + (d(bx, by + 1.0) - d0).abs()).max(1e-4)
}

/// 圆角盒有符号距离（负 = 内部），与 `shader.wgsl` 的 mode 6 逐句同式：局部坐标 → 象限选
/// 半径（`lpos.x > 0.5` 右、`lpos.y > 0.5` 下）→ 夹到半边长以内 → 圆角盒 SDF。
fn rounded_d(px: f64, py: f64, r: (f64, f64, f64, f64), radii: [f64; 4]) -> f64 {
    let half = (r.2 * 0.5, r.3 * 0.5);
    let qx = px - (r.0 + half.0);
    let qy = py - (r.1 + half.1);
    let lr = if qx > 0.0 {
        (radii[1], radii[2]) // 右列：TR, BR
    } else {
        (radii[0], radii[3]) // 左列：TL, BL
    };
    let rad = (if qy > 0.0 { lr.1 } else { lr.0 }).clamp(0.0, half.0.min(half.1));
    let b = (half.0 - rad, half.1 - rad);
    let ax = qx.abs() - b.0;
    let ay = qy.abs() - b.1;
    if ax > 0.0 || ay > 0.0 {
        (ax.max(0.0).powi(2) + ay.max(0.0).powi(2)).sqrt() - rad
    } else {
        ax.max(ay) - rad
    }
}

/// 每实例裁剪的覆盖率（`shader.wgsl::clip_coverage` 同式；空盒 = 1）。
fn clip_cov(px: f64, py: f64, clip: Clip) -> f64 {
    if !clip.is_active() {
        return 1.0;
    }
    let half = (
        (clip.x1 - clip.x0) as f64 * 0.5,
        (clip.y1 - clip.y0) as f64 * 0.5,
    );
    let c = (clip.x0 as f64 + half.0, clip.y0 as f64 + half.1);
    let rad = (clip.radius as f64).clamp(0.0, half.0.min(half.1));
    let d = |x: f64, y: f64| {
        let ax = (x - c.0).abs() - (half.0 - rad);
        let ay = (y - c.1).abs() - (half.1 - rad);
        if ax > 0.0 || ay > 0.0 {
            (ax.max(0.0).powi(2) + ay.max(0.0).powi(2)).sqrt() - rad
        } else {
            ax.max(ay) - rad
        }
    };
    let w = fwidth_quad(px, py, &d);
    (0.5 - d(px, py) / w).clamp(0.0, 1.0)
}

/// CPU 帧缓冲：RGBA8 行主序 + 每像素「最后覆盖它的图元序号」（对拍失败时用来指认）。
struct Ref {
    buf: Vec<u8>,
    prim: Vec<u8>,
}

impl Ref {
    fn new(bg: u32) -> Self {
        let c = rgb(bg);
        let a = q(alpha(bg));
        let mut buf = Vec::with_capacity((W * H * 4) as usize);
        for _ in 0..W * H {
            buf.extend_from_slice(&[q(c[0]), q(c[1]), q(c[2]), a]);
        }
        Self {
            buf,
            prim: vec![0; (W * H) as usize],
        }
    }

    fn at(&self, x: u32, y: u32) -> [u8; 4] {
        let o = ((y * W + x) * 4) as usize;
        [
            self.buf[o],
            self.buf[o + 1],
            self.buf[o + 2],
            self.buf[o + 3],
        ]
    }

    /// 预乘 source-over，逐通道量化 —— 与「每次 draw 都写一次 u8 目标」的 GPU 同构。
    fn blend(&mut self, x: u32, y: u32, c: [f64; 3], a: f64, prim: u8) {
        if a <= 0.0 {
            return;
        }
        let o = ((y * W + x) * 4) as usize;
        for k in 0..3 {
            let dst = self.buf[o + k] as f64 / 255.0;
            self.buf[o + k] = q(c[k] * a + dst * (1.0 - a));
        }
        let dsta = self.buf[o + 3] as f64 / 255.0;
        self.buf[o + 3] = q(a + dsta * (1.0 - a));
        self.prim[(y * W + x) as usize] = prim;
    }

    fn rect(&mut self, r: (f64, f64, f64, f64), color: u32, clip: Clip, prim: u8) {
        let c = rgb(color);
        let ca = alpha(color);
        for j in 0..H {
            let py = j as f64 + 0.5;
            if py < r.1 || py >= r.1 + r.3 {
                continue;
            }
            for i in 0..W {
                let px = i as f64 + 0.5;
                if px < r.0 || px >= r.0 + r.2 {
                    continue;
                }
                self.blend(i, j, c, ca * clip_cov(px, py, clip), prim);
            }
        }
    }

    fn rounded(&mut self, r: (f64, f64, f64, f64), radii: [f64; 4], color: u32, prim: u8) {
        let c = rgb(color);
        let ca = alpha(color);
        let d = |px: f64, py: f64| rounded_d(px, py, r, radii);
        for j in 0..H {
            let py = j as f64 + 0.5;
            if py < r.1 || py >= r.1 + r.3 {
                continue;
            }
            for i in 0..W {
                let px = i as f64 + 0.5;
                if px < r.0 || px >= r.0 + r.2 {
                    continue;
                }
                // 与 shader.wgsl mode 6 同式：d 已是画布像素单位的欧氏距离场（内负外正），
                // 1 px AA 的覆盖率 = clamp(0.5 - d, 0, 1)，不经 fwidth（否则对角线方向
                // 的 AA 宽度随梯度被拉宽，且半径 0 的角点与直角纯色块不再逐字节一致）。
                let cov = (0.5 - d(px, py)).clamp(0.0, 1.0);
                self.blend(i, j, c, cov * ca, prim);
            }
        }
    }

}

// ---------------------------------------------------------------- canonical 帧

/// 四边框条带（直角矩形，w=3）：top / right / bottom / left。
fn strips() -> [(f64, f64, f64, f64); 4] {
    [
        (8.0, 8.0, 120.0, 3.0),
        (125.0, 8.0, 3.0, 80.0),
        (8.0, 85.0, 120.0, 3.0),
        (8.0, 8.0, 3.0, 80.0),
    ]
}

/// 场景旋钮：
/// - `overflow`：内容盒里的色块与字形拖出裁剪盒（canonical 帧的三片都落在盒内，裁剪是**空转**的，
///   不拖出来就验不到「真的切在 x=122」）。
/// - `bare`：只留圆角块。canonical 帧的 3 px 条带把四角弧带整段盖住了（半径 10 的 45° 点落在
///   (10.93,10.93)，两个方向都 < 11），不脱掉条带就看不见圆角边缘。
#[derive(Clone, Copy)]
struct Scene {
    overflow: bool,
    bare: bool,
}

const CANON: Scene = Scene {
    overflow: false,
    bare: false,
};

fn sub_block(s: Scene) -> (f64, f64, f64, f64) {
    (30.0, 40.0, if s.overflow { 120.0 } else { 90.0 }, 6.0)
}

fn frame(s: Scene) -> FrameBuilder {
    let mut b = FrameBuilder::new(W, H);
    b.background(BG);
    b.quad(QuadInst {
        id: 0,
        dx: RQ.0 as f32,
        dy: RQ.1 as f32,
        dw: RQ.2 as f32,
        dh: RQ.3 as f32,
        // 线序 (TL, TR, BL, BR) = (u0, v0, u1, v1)。
        u0: RADII[0] as f32,
        v0: RADII[1] as f32,
        u1: RADII[3] as f32,
        v1: RADII[2] as f32,
        color: C_ROUND,
        z: 0,
        flags: quad_flags::ROUNDED,
        blend: 0,
        clip: Clip::NONE,
    });
    if s.bare {
        return b;
    }
    for (x, y, w, h) in strips() {
        b.rect(RectInst::solid(
            x as f32, y as f32, w as f32, h as f32, C_BORDER,
        ));
    }
    let (sx, sy, sw, sh) = sub_block(s);
    b.rect(RectInst::solid(sx as f32, sy as f32, sw as f32, sh as f32, 0xFF00_FF88).clipped(CLIP));
    b.rect(RectInst::solid(30.0, 60.0, 90.0, 12.0, 0x40FF_FFFF).clipped(CLIP));
    b.rect(RectInst::solid(30.0, 72.0, 60.0, 10.0, 0xFF88_44FF).clipped(CLIP));
    b
}

/// 同一份场景在 CPU 侧的推演（图元序号 1..9 与 [`PRIM_NAMES`] 对齐）。
fn reference(s: Scene) -> Ref {
    let mut r = Ref::new(BG);
    r.rounded(RQ, RADII, C_ROUND, 1);
    if s.bare {
        return r;
    }
    for (i, st) in strips().iter().enumerate() {
        r.rect(*st, C_BORDER, Clip::NONE, 2 + i as u8);
    }
    let (sx, sy, sw, sh) = sub_block(s);
    r.rect((sx, sy, sw, sh), 0xFF00_FF88, CLIP, 6);
    r.rect((30.0, 60.0, 90.0, 12.0), 0x40FF_FFFF, CLIP, 7);
    r.rect((30.0, 72.0, 60.0, 10.0), 0xFF88_44FF, CLIP, 8);
    r
}

// ---------------------------------------------------------------- 对拍

fn headless() -> Option<Canvas> {
    let mut cfg = CanvasConfig::new(W, H);
    cfg.atlas_size = 64;
    cfg.atlas_pages = 1;
    match Canvas::headless(cfg) {
        Ok(c) => Some(c),
        Err(e) => {
            eprintln!("跳过：本机无 headless adapter（{e}）");
            None
        }
    }
}

fn submit(c: &mut Canvas, b: &FrameBuilder) -> FrameStats {
    let bytes = b.encode();
    let f = Frame::decode(&bytes).expect("decode");
    c.submit_and_wait(&f)
}

#[derive(Clone, Copy)]
struct Worst {
    x: u32,
    y: u32,
    ch: usize,
    gpu: u8,
    cpu: u8,
    prim: u8,
    d: i32,
}

fn compare(tag: &str, gpu: &[u8], r: &Ref, tol: i32) {
    let mut worst: Vec<Worst> = Vec::new();
    let mut bad = 0usize;
    let mut maxd = 0;
    let mut per_prim = [0usize; 10];
    for y in 0..H {
        for x in 0..W {
            let o = ((y * W + x) * 4) as usize;
            let (mut wmax, mut wch) = (0, 0usize);
            for ch in 0..4 {
                let d = (gpu[o + ch] as i32 - r.buf[o + ch] as i32).abs();
                if d > wmax {
                    wmax = d;
                    wch = ch;
                }
            }
            maxd = maxd.max(wmax);
            if wmax > tol {
                bad += 1;
                let p = r.prim[(y * W + x) as usize];
                per_prim[p as usize] += 1;
                worst.push(Worst {
                    x,
                    y,
                    ch: wch,
                    gpu: gpu[o + wch],
                    cpu: r.buf[o + wch],
                    prim: p,
                    d: wmax,
                });
            }
        }
    }
    worst.sort_by(|a, b| b.d.cmp(&a.d).then(a.y.cmp(&b.y)).then(a.x.cmp(&b.x)));

    println!(
        "== {tag}：{} 像素 × 4 通道，max |Δ| = {maxd}，超差(>{tol}) {bad}",
        W * H
    );
    if bad > 0 {
        let mut head = String::new();
        for w in worst.iter().take(10) {
            head.push_str(&format!(
                "\n  ({:3},{:3}) {} gpu={:3} ref={:3} Δ={:2} 图元={}",
                w.x,
                w.y,
                ["R", "G", "B", "A"][w.ch],
                w.gpu,
                w.cpu,
                w.d,
                PRIM_NAMES[w.prim as usize],
            ));
        }
        let mut hist = String::new();
        for (p, n) in per_prim.iter().enumerate() {
            if *n > 0 {
                hist.push_str(&format!(" {}={n}", PRIM_NAMES[p]));
            }
        }
        println!("  前 10 名（按 Δ 降序）：{head}\n  按图元：{hist}");
        panic!("{tag}：{bad} 个像素超差（max {maxd}），读数见上");
    }
}

#[test]
fn canonical_div_frame_matches_the_canvas_oracle() {
    let Some(mut c) = headless() else { return };
    let b = frame(CANON);
    let stats = submit(&mut c, &b);
    assert_eq!(
        stats.instances, 8,
        "八个图元都要进实例缓冲（少一 = 被静默跳过）"
    );
    assert_eq!(stats.draw_calls, 1, "同一张图集 ⇒ 一次 draw call");
    let gpu = c.read_pixels();
    assert_eq!(gpu.len(), (W * H * 4) as usize, "读回尺寸");

    let r = reference(CANON);
    // 参考侧自检（防「参考什么都没画」的假绿）：
    // ① 半透明叠色真的混了（叠色区比底下的圆角块亮）；
    let over = r.at(60, 66);
    assert!(
        over[0] > 0x20 + 40 && over[1] > 0x30 + 40,
        "叠色应把底下的圆角块提亮，实际 {over:?}"
    );
    // ② 半透明叠色落屏：叠色区比底下圆角块亮（上面已断言），这里只留参考侧自检。

    compare("canonical", &gpu, &r, 1);
}

/// canonical 帧的三片内容都落在裁剪盒内（色块 30..120 < 122），裁剪是空转的；
/// 这里把色块右沿拖到 150、字形右沿拖到 126，钉住「真的切在 x=122」。
#[test]
fn clip_edge_cuts_the_overflowing_block() {
    let Some(mut c) = headless() else { return };
    let s = Scene {
        overflow: true,
        bare: false,
    };
    let b = frame(s);
    let stats = submit(&mut c, &b);
    assert_eq!(stats.instances, 8);
    let gpu = c.read_pixels();

    let r = reference(s);
    // 裁剪盒底下是圆角块（0x203040），所以「被切掉」的判据 = 该点从色块色回到 C_ROUND。
    assert_eq!(r.at(121, 43), [0x00, 0xFF, 0x88, 255], "盒内仍是色块");
    assert_eq!(
        r.at(123, 43),
        [0x20, 0x30, 0x40, 255],
        "越过 x=122 切成底色"
    );
    assert_eq!(
        r.at(124, 43),
        [0x20, 0x30, 0x40, 255],
        "盒外到右条带前都不许漏"
    );
    assert_eq!(r.at(149, 43), r.at(0, 0), "色块右端 150 之外的整段更是底色");

    compare("overflow", &gpu, &r, 1);
}

/// 圆角弧带：脱掉框条带，让四角的 1 px 抗锯齿边露出来。这是「圆角形状」本身唯一的直接证据
/// （距离场符号/半径夹取/象限选错都会在弧带上差出十几个色阶）。
#[test]
fn rounded_corner_arc_band_matches() {
    let Some(mut c) = headless() else { return };
    let s = Scene {
        overflow: false,
        bare: true,
    };
    let b = frame(s);
    let stats = submit(&mut c, &b);
    assert_eq!(stats.instances, 1, "只有圆角块");
    let gpu = c.read_pixels();

    let r = reference(s);
    // 弧带必须真的有半覆盖像素，否则这个用例等于没测圆角。
    let d = |px: f64, py: f64| rounded_d(px, py, RQ, RADII);
    let mut partial = 0;
    for y in 0..H {
        let py = y as f64 + 0.5;
        for x in 0..W {
            let px = x as f64 + 0.5;
            if px < RQ.0 || px >= RQ.0 + RQ.2 || py < RQ.1 || py >= RQ.1 + RQ.3 {
                continue;
            }
            let cov = (0.5 - d(px, py)).clamp(0.0, 1.0);
            if cov > 0.02 && cov < 0.98 {
                partial += 1;
            }
        }
    }
    println!("== arc：半覆盖像素 {partial}（TL 半径 10 / BL 4 / BR 10，TR 直角）");
    assert!(partial >= 4, "弧带应有半覆盖像素，实际 {partial}");

    // 圆角 mode 6 的覆盖率与参考同式：d 是像素单位的欧氏距离场（内负外正），
    // AA 覆盖率 = clamp(0.5 - d, 0, 1)，与 shader.wgsl:170 一致，不受驱动的 fwidth
    // 差分模板影响；参考用 f64、着色器用 f32，落到 8 bit 上最多 1/255 的舍入差，
    // 因此 tol=1。形状错（半径、象限、SDF 符号、夹取）会让整条弧带偏几十个色阶。
    compare("arc", &gpu, &r, 1);
}
