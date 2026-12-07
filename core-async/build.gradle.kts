// core-async：异步底座（时钟 / 调度 / 邮箱 / 定时器）。
//
// 依赖方向（ASYNC-PLAN §2）：core-async -> core-vm 单向。core-vm 不认识本模块。
// P0 故意**零外部依赖**：调度用 JDK 执行器，协程只在 P1 由 EngineScope 引入
// （kotlinx-coroutines 已随 Compose 进 Gradle 缓存，接线时不改端口）。

plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    api(project(":core-vm"))
    // P1 协程底座：EngineScope / suspend 端口桥使用。
    // 版本固定 1.7.3（全工程协程版本必须单一）：app 侧经 androidx/Compose 传递的 kotlinx-coroutines-android 本就是 1.7.3，
    // 若 core-async 单方面升到 1.8.0，其 POM 会把 kotlinx-coroutines-bom:1.8.0 带进 app 运行时类路径，把 coroutines-android
    // 对齐到离线缓存缺失的 1.8.0，造成 core-jvm 与 android 两个制品版本撕裂并卡住 :app:compileDebugKotlin / checkDebugAarMetadata。
    // 故 core-jvm 与 app 侧对齐 1.7.3（本地缓存 core-jvm/core/bom/android 四件齐全，--offline 可解析）。
    // 只在本模块声明；core-vm 仍零协程依赖（ASYNC-PLAN I4），版本目录 libs.versions.toml 由调度方统一维护，本路线不改。
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.7.3")
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
