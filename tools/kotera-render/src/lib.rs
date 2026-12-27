//! kotera-render —— 双端 wgpu 渲染层（契约 `CONTRACT-RENDER-WGPU-1`）。
//!
//! 边界（§1）：
//! - 窗口与 GPU 归本 crate（桌面 `winit`，Android `ANativeWindow`）；
//! - JVM 只产 `FlatFrame` 绘制指令，像素永不出 Rust；
//! - 排版权威在 Kotlin 的 `ScreenComposer`，本 crate 不重排。
//!
//! 当前进度 = **R1**：仅桌面演示宿主（`src/main.rs`）。
//! FlatFrame codec（R2）/ 图集（R3）/ 文本合批（R4）尚未落地，故此处只有版本号。

/// FlatFrame 协议版本（与契约 §2 的 `version` 字段同值）。
pub const FLATFRAME_VERSION: u16 = 1;

/// 本 crate 的 ABI 版本：JNI 签名变更时必须 +1，Kotlin 侧 `init` 校验不匹配即拒。
pub const ABI_VERSION: u32 = 1;

/// 后端优先级（契约 §5）：DX12 → Vulkan → GL；macOS 只有 Metal。
pub fn preferred_backends() -> wgpu::Backends {
    wgpu::Backends::PRIMARY
}
