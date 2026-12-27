//! 帧内分段计时探针（`KOTERA_WGPU_PROBE` 环境变量开启；默认关，零 `Instant::now()` 开销）。
//!
//! 只做观测：所有字段单位纳秒，未开启或该段未发生时保持 0。
//! 跨语言出口见 `host-ffi` 的 `kotera_host_last_probe` / `KoteraHostProbe`。

use std::sync::OnceLock;

/// 开关环境变量名。值 `1/true/yes/on`（大小写不敏感，忽略首尾空白）为开，其余为关。
pub const ENV: &str = "KOTERA_WGPU_PROBE";

fn flag_is_on(value: &str) -> bool {
    matches!(
        value.trim().to_ascii_lowercase().as_str(),
        "1" | "true" | "yes" | "on"
    )
}

/// 进程级只解析一次。
pub fn enabled() -> bool {
    static ON: OnceLock<bool> = OnceLock::new();
    *ON.get_or_init(|| std::env::var(ENV).map(|v| flag_is_on(&v)).unwrap_or(false))
}

/// 一帧提交/呈现/读回的分段耗时（纳秒）。
///
/// 层级关系（同一帧内）：
/// `total_ns ≈ upload_ns + build_ns + target_ns + render_ns + capture_ns + present_ns + gpu_wait_ns`
/// （`decode/lock/submit/total` 由 host-ffi 侧填，`total` 比 `submit_ns` 多解码与加锁）。
/// `capture_ns ≈ capture_copy_ns + capture_wait_ns + capture_swizzle_ns + 分配/收尾`。
#[derive(Clone, Copy, Debug, Default)]
pub struct FrameProbe {
    /// `submit_inner` 全程。
    pub total_ns: u64,
    /// 1) 帧首 + 图集/独立纹理上传 + 预算淘汰。
    pub upload_ns: u64,
    /// 2–4) 命令流实例化 + 实例缓冲写入 + 相机。
    pub build_ns: u64,
    /// 目标获取（离屏 / 换链 / surface acquire + 等比映射源重建）。
    pub target_ns: u64,
    /// 渲染编码 + `queue.submit`（含上屏 blit 的 encoder）。
    pub render_ns: u64,
    /// `queue.present` 调用本身。
    pub present_ns: u64,
    /// `grab_target` 整体（含读回）。
    pub capture_ns: u64,
    /// 读回：建缓冲 + 编码 + `queue.submit`。
    pub capture_copy_ns: u64,
    /// 读回：`map_async` + `device.poll(Wait)` + `rx.recv`（等 GPU 画完）。
    pub capture_wait_ns: u64,
    /// 读回：行拷贝 + BGRA→RGBA 归一 + 解除映射收尾。
    pub capture_swizzle_ns: u64,
    /// `finish_frame` 的 `device.poll(Wait)`（仅 `submit_and_wait`）。
    pub gpu_wait_ns: u64,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flag_parsing_is_explicit() {
        for on in ["1", "true", "TRUE", " on ", "Yes"] {
            assert!(flag_is_on(on), "{on:?} 应判开");
        }
        for off in ["", "0", "false", "no", "off", "2", "truth"] {
            assert!(!flag_is_on(off), "{off:?} 应判关");
        }
    }

    #[test]
    fn default_probe_is_all_zero() {
        let p = FrameProbe::default();
        assert_eq!(p.total_ns, 0);
        assert_eq!(p.upload_ns, 0);
        assert_eq!(p.capture_wait_ns, 0);
        assert_eq!(p.present_ns, 0);
    }
}
