// core-platform：KMP-IOS-2 W1 平台端口骨架（纯 JVM 模块）。
// 公共契约面 = com.kotera.port.platform 下 7 个文件（CONTRACT-KMP-IOS-2 §2 逐字冻结）；
// jvm 子包是 JVM 侧实现，允许 JDK 类型。零 Android / Compose 依赖，不接 BootHosts（接线在 W4）。
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    // 17 走 catalog 的 versions.jvmTarget（全仓 JVM 面同源）。
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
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
