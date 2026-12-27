plugins {
    alias(libs.plugins.kotlin.jvm)
}

// M4 渲染层：纯 JVM（ADR-001 的重设计区 + AGENTS.md 铁律），全部回归在桌面跑，不碰模拟器。
// Android 绑定模块（:render-canvas）后续单独加入并依赖本模块；本模块一律不许出现 Android API。
// 依赖方向单向 :render -> :core-vm（渲染层消费引擎产物，`:core-vm` 永不反向依赖本模块）。
kotlin {
    // A-5：17 走 catalog 的 versions.jvmTarget（全仓 JVM 面同源）。
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    // 片段值类型已抬到 :render-api（Wave 3 HYBRID-OPEN-W4A）：本模块与引擎侧共同消费同一份
    // 类型定义，用 api 是因为本模块的公开签名暴露它们（FragmentSnapshot 等）。
    api(project(":render-api"))
    implementation(project(":core-vm"))
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // J6 逐字段对拍（HYBRID-UI-1 W3）：真语料开局驱动装置放在 :core-vm 的 testFixtures
    // 源集（同一实现同时服务 :core-vm:test 与本模块），这里只消费，不复制任何 Java/Kotlin 源。
    testImplementation(testFixtures(project(":core-vm")))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // 缺省 6g：纯片段用例几百兆就够，但 J6 对拍要在同一 JVM 里留住全量编译产物（4,370 文件）
    // 再跑两路真语料驱动、各留一份逐字段快照。实测 1g 直接 OOM 降级成 400 文件切片、3g/4g
    // 仍在路 B 爆堆，6g 才稳（本机 64 GB）；需要更紧的口径用 `-PtestXmx=…` 覆盖。
    maxHeapSize = providers.gradleProperty("testXmx").orNull ?: "6g"
    System.getenv().filterKeys { it.startsWith("KOTERA_") }.forEach { (k, v) -> environment(k, v) }
}
