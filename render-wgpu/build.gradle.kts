// :render-wgpu —— wgpu 渲染核心的跨端门面（JVM 侧：JNI 出口 + 门面语义）。
//
// 归属：wgpu 渲染层归引擎仓 Kotera（Android View 绑定留在 kotera-pocket 的 :render-canvas / :app）。
// 公开仓采用纯 JVM 模块布局：commonMain + jvmMain 合并到 src/main。
// 依赖方向：只吃 :render-ir（FrameIR 字节是唯一交接面），不依赖 :render / :render-canvas。
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    api(project(":render-ir"))
}