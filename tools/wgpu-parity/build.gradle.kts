// :tools:wgpu-parity —— WGPU-S0 判据③的取证工具（桌面，纯 JVM）。
//
// 同一份字形位图、同一套几何，分别喂给两条路径：
//   A) Java2D SrcOver 合成  → reference.png（老 Canvas 路径的语义等价物）
//   B) FrameIR v1 + wgpu     → rendered.png（新渲染核心）
// 逐像素 diff 落在容差内 = 「换芯后画面不变」的机器证据。
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    implementation(project(":render-ir"))
    implementation(project(":render-jvm"))
    implementation(project(":render"))
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

application {
    mainClass.set("com.kotera.port.tools.wgpu.ParityMainKt")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
