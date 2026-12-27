plugins {
    alias(libs.plugins.kotlin.jvm)
    // Wave 3 HYBRID-OPEN-W4A：渲染开放面的本地发布面。作者不把本仓当源码依赖，
    // 而是 implementation("com.kotera.port:render-api:1.0.0-api25")；只进 ~/.m2，
    // 不推任何远端仓（口径同 :himera-api）。
    id("maven-publish")
}

// 最小 Mod 渲染开放面的**纯 JVM 契约层**（Wave 3 / HYBRID-OPEN-W4A）。
//
// 铁边界：零业务依赖 —— 不依赖 :core-vm、不依赖 :render、不依赖 :himera-api（依赖方向是
// :render / :himera-api / :core-vm -> :render-api，本模块永不反向依赖）。这里只有值类型、
// 渲染原语、声明形态与 RT2SCREENS/1 编解码；AGENTS.md 铁律 4：禁 Android API、
// 禁 kotlin.random、禁静态可变全局。
//
// 为什么单独成模块：片段值类型原本长在 :render 的 frame 包里，而 mod 作者面（:himera-api）
// 不能依赖渲染实现（那会把整条渲染链塞进作者编译面）。把 12 个纯数据值类型抬到本模块，
// :render 用 api 暴露给引擎侧，:himera-api 用 api 暴露给作者侧 —— 同一份类型、两处同源。
kotlin {
    // 17 走 catalog 的 versions.jvmTarget（全仓 JVM 面同源）。
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

// Sources JAR：作者在 IDE 里要能跳进 KDoc 看校验器护栏与线格式判据。
java {
    withSourcesJar()
}

/**
 * 本地发布坐标：`com.kotera.port:render-api:<version>`。
 *
 * 版本号 = `1.0.0-api<N>`，其中 `N` 与 :himera-api 的作者面版本 [com.kotera.port.modapi.ModApi.VERSION]
 * 同步（当前 25）。渲染面首次随 v25 开放，故本模块首发即 api25；后续只随作者面大版本一起动。
 *
 * 只发布到本地 Maven 仓（`./gradlew :render-api:publishToMavenLocal`），不接远端仓库。
 */
publishing {
    publications {
        create<MavenPublication>("renderApi") {
            from(components["java"])
            groupId = "com.kotera.port"
            artifactId = "render-api"
            version = "1.0.0-api25"
        }
    }
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    maxHeapSize = "1g"
}
