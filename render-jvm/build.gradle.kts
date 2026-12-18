// :render-jvm —— 桌面与工具共用的纯 JVM 渲染配件（CONTRACT-DESKTOP-1 D-1）。
//
// 归属裁定（R1 = a）：AwtGlyphRaster / JvmImageFrames / JvmGraphicsSink / InkPainter
// 原住 :tools:uipreview，而该模块带 compose.desktop.currentOs（Skiko 全套）。
// 生产模块（:desktop）不能依赖工具层，故整件下沉到本模块，工具与产物共用一份。
//
// 依赖面：只依赖 :render（+ :core-vm 的类型）。禁 Android API、禁 Compose/Skiko ——
// 一旦这里出现 Skiko，下沉的意义就没有了。
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    // 公开签名暴露 render 的类型（GlyphRaster / ImageFrameSource / GraphicsSink / Raster）。
    api(project(":render"))
    // 公开签名也暴露 core-vm 的类型（SpritePool / RuntimeAux / GraphicsBuffer / GraphicsSink）。
    implementation(project(":core-vm"))
    implementation(project(":render-ir"))
    implementation(libs.twelvemonkeys.webp)
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
