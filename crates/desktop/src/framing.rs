//! 逻辑画布 → 设备像素的取景（R12：桌面宿主的**唯一**缩放置信源）。
//!
//! 一道算术，三处消费：把帧改写成设备空间（[`crate::retarget`]）、把窗口像素逆映射成
//! 逻辑坐标（输入缝）、把读数里的 `scale/letterbox` 报出来。所以它必须是纯函数、无平台分支、
//! 无 wgpu 依赖 —— 换个壳层（winit / CAMetalLayer / SurfaceView）都不该动这里。
//!
//! ## 为什么是「内容矩形 + 等比 + 居中黑边」
//!
//! 窗口尺寸由玩家拖动决定，逻辑画布由游戏决定，两者比例几乎永远对不上。三条候选：
//!
//! 1. **拉伸填满**：取景随窗口变，等于让玩家用窗口改视野 —— 不接受。
//! 2. **blit 等比上屏**（R7 的 `Presenter`）：逻辑画布先画进源纹理，再整张拉上去 ——
//!    正确但多一张全屏纹理 + 一趟额外 pass，且放大档下文字是**位图插值**，糊。
//! 3. **本模块**：算 `scale = min(sw/cw, sh/ch)`，内容按整数或分数倍直接画在设备像素上，
//!    余量用底色留边。零额外 pass、零插值，字形按设备像素重栅格 ⇒ `文字不糊`。
//!
//! 于是「取景」= 内容矩形不随窗口变形，只整体等比缩放并在设备空间居中。

/// 逻辑空间矩形（左上右下，y 向下）。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Rect {
    pub l: f32,
    pub t: f32,
    pub r: f32,
    pub b: f32,
}

impl Rect {
    pub const fn new(l: f32, t: f32, r: f32, b: f32) -> Self {
        Self { l, t, r, b }
    }

    pub fn width(&self) -> f32 {
        self.r - self.l
    }

    pub fn height(&self) -> f32 {
        self.b - self.t
    }

    /// 有限且非空。NaN/Inf/零宽都算不可用 —— 调用方据此回落到画布矩形。
    pub fn is_usable(&self) -> bool {
        self.l.is_finite()
            && self.t.is_finite()
            && self.r.is_finite()
            && self.b.is_finite()
            && self.width() > 0.0
            && self.height() > 0.0
    }

    /// 等比缩放 + 平移（设备空间）。`offset` 就是 [`Framing::offset`] 那一笔。
    pub fn to_device(&self, scale: f32, offset: (f32, f32)) -> Self {
        Self {
            l: self.l * scale + offset.0,
            t: self.t * scale + offset.1,
            r: self.r * scale + offset.0,
            b: self.b * scale + offset.1,
        }
    }
}

/// 一份取景：内容矩形在逻辑空间里是谁、落到多大表面、等比多少、留边多少。
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Framing {
    /// 逻辑内容矩形（帧头 `cam_*`；不可用时回落整画布）。
    pub content: Rect,
    /// 设备目标尺寸（= 表面像素尺寸）。
    pub surface: (u32, u32),
    /// 逻辑 → 设备的等比倍数（x/y 同值：取景不许被窗口拉变形）。
    pub scale: f32,
    /// 居中留边（设备像素，左上）。
    pub pad: (f32, f32),
}

impl Framing {
    /// 1:1 取景（内容 = 整表面）。表面尺寸变化前的缺省，也是所有降级路径的落点。
    pub fn identity(surface: (u32, u32)) -> Self {
        let (w, h) = (surface.0.max(1) as f32, surface.1.max(1) as f32);
        Self {
            content: Rect::new(0.0, 0.0, w, h),
            surface: (surface.0.max(1), surface.1.max(1)),
            scale: 1.0,
            pad: (0.0, 0.0),
        }
    }

    /// 把 `content` 等比塞进 `surface` 并居中。
    ///
    /// 用 f64 算中间量再落回 f32：`scale` 与 `pad` 会被逐实例乘到坐标上，
    /// 几十万像素的画布在 f32 里已经掉到 0.25 px 分辨率，中间量再丢一次就会
    /// 出现「同一比例、不同表面尺寸下留边差 1 px」的假不一致。
    pub fn fit(content: Rect, surface: (u32, u32)) -> Self {
        let (sw, sh) = (surface.0.max(1), surface.1.max(1));
        let content = if content.is_usable() {
            content
        } else {
            return Self::identity((sw, sh));
        };
        let (cw, ch) = (f64::from(content.width()), f64::from(content.height()));
        let scale = (f64::from(sw) / cw).min(f64::from(sh) / ch);
        if !(scale.is_finite() && scale > 0.0) {
            return Self::identity((sw, sh));
        }
        // 留边不许为负：f64→f32 的末位误差会让「刚好贴合」的那一档差 -1e-7。
        let pad_x = ((f64::from(sw) - cw * scale) * 0.5).max(0.0) as f32;
        let pad_y = ((f64::from(sh) - ch * scale) * 0.5).max(0.0) as f32;
        Self {
            content,
            surface: (sw, sh),
            scale: scale as f32,
            pad: (pad_x, pad_y),
        }
    }

    /// 逻辑坐标 → 表面像素（读数的取景校验与截图取点用）。
    pub fn to_device(&self, lx: f32, ly: f32) -> (f32, f32) {
        let (ox, oy) = self.offset();
        (lx * self.scale + ox, ly * self.scale + oy)
    }

    /// 表面像素 → 逻辑坐标（输入缝的唯一换算）。像素落在留边上时得到的逻辑坐标在
    /// `content` 之外 —— 这是有意的：命中判定归宿主，本模块不替它夹取。
    pub fn to_logical(&self, px: f32, py: f32) -> (f32, f32) {
        let (ox, oy) = self.offset();
        (
            (px - ox) / self.scale,
            (py - oy) / self.scale,
        )
    }

    /// 等比之后要加的那一笔平移（设备像素）。
    ///
    /// 逻辑坐标的**原点不必是内容矩形的左上角**（Android 的 viewport 内容矩形经常带偏移），
    /// 而设备空间的原点是表面左上角，所以平移 = 居中留边 − 内容原点 × 比例。它与
    /// [`Rect::to_device`] 用的是同一条式子，帧改写（[`crate::retarget`]）照抄这一笔。
    pub fn offset(&self) -> (f32, f32) {
        (
            self.pad.0 - self.content.l * self.scale,
            self.pad.1 - self.content.t * self.scale,
        )
    }

    /// 内容落在设备空间的矩形（截图里「真内容」的包围盒，验收判据用它）。
    pub fn device_content(&self) -> Rect {
        self.content.to_device(self.scale, self.offset())
    }

    /// 取景是否需要改写帧（scale=1 且无平移 = 源帧原样就能上屏）。
    pub fn is_pixel_exact(&self) -> bool {
        self.scale == 1.0 && self.offset() == (0.0, 0.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn close(a: f32, b: f32, eps: f32) -> bool {
        (a - b).abs() <= eps
    }

    #[test]
    fn identical_aspect_scales_without_letterbox() {
        let f = Framing::fit(Rect::new(0.0, 0.0, 1280.0, 720.0), (2560, 1440));
        assert!(close(f.scale, 2.0, 1e-6));
        assert_eq!(f.pad, (0.0, 0.0));
        let d = f.device_content();
        assert!(close(d.l, 0.0, 1e-3) && close(d.r, 2560.0, 1e-3));
    }

    #[test]
    fn taller_surface_letters_boxes_top_and_bottom() {
        // 1280x720 → 1920x1200：宽度受限，scale = 1.5，上下各留 (1200-1080)/2 = 60。
        let f = Framing::fit(Rect::new(0.0, 0.0, 1280.0, 720.0), (1920, 1200));
        assert!(close(f.scale, 1.5, 1e-6));
        assert!(close(f.pad.0, 0.0, 1e-4));
        assert!(close(f.pad.1, 60.0, 1e-4));
        let d = f.device_content();
        assert!(close(d.t, 60.0, 1e-3) && close(d.b, 1140.0, 1e-3));
    }

    #[test]
    fn offset_content_rect_keeps_its_aspect() {
        // 非零原点（Android 的 viewport 内容矩形）也要落在正中，而不是按 canvas 原点贴边。
        let f = Framing::fit(Rect::new(8.0, 4.0, 120.0, 60.0), (224, 112));
        assert!(close(f.scale, 2.0, 1e-6));
        assert!(close(f.pad.0, 0.0, 1e-4) && close(f.pad.1, 0.0, 1e-4));
        // 内容原点落在表面 (0,0)，逆映射回逻辑必须是内容自己的原点。
        assert!(close(f.to_device(8.0, 4.0).0, 0.0, 1e-4));
        let (lx, ly) = f.to_logical(16.0, 8.0);
        assert!(close(lx, 16.0, 1e-4) && close(ly, 8.0, 1e-4));
        assert!(close(f.to_device(120.0, 60.0).0, 224.0, 1e-3));
    }

    #[test]
    fn mapping_round_trips_at_every_ratio() {
        for surface in [(640, 360), (800, 600), (1000, 1000), (1237, 803), (3840, 2160)] {
            let f = Framing::fit(Rect::new(0.0, 0.0, 515.0, 729.0), surface);
            for (lx, ly) in [(0.0, 0.0), (257.5, 364.5), (515.0, 729.0)] {
                let (dx, dy) = f.to_device(lx, ly);
                let (bx, by) = f.to_logical(dx, dy);
                assert!(close(bx, lx, 0.05), "surface={surface:?} lx={lx} bx={bx}");
                assert!(close(by, ly, 0.05), "surface={surface:?} ly={ly} by={by}");
            }
        }
    }

    #[test]
    fn same_surface_ratio_yields_same_framing_at_any_size() {
        // 「resize 到任意比例取景一致」的算术部分：同一长宽比的两种尺寸，
        // 内容包围盒归一后必须逐位相同。
        let a = Framing::fit(Rect::new(0.0, 0.0, 515.0, 729.0), (1030, 1458));
        let b = Framing::fit(Rect::new(0.0, 0.0, 515.0, 729.0), (1545, 2187));
        assert!(close(a.scale, 2.0, 1e-6) && close(b.scale, 3.0, 1e-6));
        assert_eq!(a.pad, b.pad);
        assert!(close(a.scale / b.scale, 2.0 / 3.0, 1e-5));
    }

    #[test]
    fn degenerate_content_falls_back_to_identity() {
        for content in [
            Rect::new(0.0, 0.0, 0.0, 10.0),
            Rect::new(0.0, 0.0, f32::NAN, 10.0),
            Rect::new(0.0, 0.0, f32::INFINITY, 10.0),
        ] {
            let f = Framing::fit(content, (800, 600));
            assert_eq!(f.scale, 1.0);
            assert_eq!(f.pad, (0.0, 0.0));
            assert_eq!(f.content.width(), 800.0);
        }
    }

    #[test]
    fn pixel_exact_only_when_nothing_to_do() {
        assert!(Framing::identity((800, 600)).is_pixel_exact());
        assert!(!Framing::fit(Rect::new(0.0, 0.0, 400.0, 300.0), (800, 600)).is_pixel_exact());
        // 内容矩形带非零原点、表面恰好同尺寸：仍要平移一笔（设备原点在表面左上角，
        // 而内容原点是 `cam_l/t`），所以不算「原样可上屏」。
        assert!(!Framing::fit(Rect::new(4.0, 4.0, 404.0, 304.0), (400, 300)).is_pixel_exact());
        assert_eq!(
            Framing::fit(Rect::new(4.0, 4.0, 404.0, 304.0), (400, 300)).to_logical(0.0, 0.0),
            (4.0, 4.0)
        );
    }
}
