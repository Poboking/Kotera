/*
 * :desktop 模块 —— DS-2 纯 JVM 桌面宿主最小闭环（2026-12-05）。
 *
 * 目标：在 Windows 上用 `:desktop:run` 一条命令起一个桌面 JVM 进程，经 core-vm
 * 既有装载链（ProgramLoader / BootMetadata / StmtOffsetSidecar；其中
 * StmtOffsetSidecar 由 ProgramLoader.loadMapped 内部消费，桌面侧不另造解析）装载
 * 【同一份】erbc.v1 四件套，跑通 boot（BEGIN TITLE）与至少一个回合（向 inputSink
 * 喂入并推进到下一等待点），把格式版本 / 装载件数与字节 / 各阶段耗时 / boot 结果 /
 * 回合可观测指标打到 stdout。
 *
 * 红线：
 *  - 不修改 core-vm / app / platform / render 任何源码；desktop 只依赖它们的公开面。
 *  - DS-2 段（无 --window）= headless 闭环，逐行行为不变；窗口化是 D-2，走 :render-jvm 的
 *    ScreenAssembly + AWT 自绘面板（不引 Compose/Skiko）。
 *  - 不写桩、不 mock、不用兜底假数据：真实装载、真实 boot、真实喂输入。
 *
 * 运行（工程根 = 本仓根）：
 *   gradlew :desktop:run -PkoteraArtProfile=dummy.prof `
 *     -Pdesktop.erbcDir=<erbc.v1 目录> `
 *     -Pdesktop.gameDir=<游戏根目录>
 * 可选：-Pdesktop.xmx=3g（默认 3g）；main 也接受 --erbc-dir / --game-dir / --turns / --input。
 */

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application {
    mainClass.set("com.kotera.port.desktop.DesktopBootMainKt")
}

kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    // :core-vm 是纯 kotlin.jvm + java-test-fixtures 模块（不是 Android 插件），
    // 桌面宿主可直接 implementation(project(":core-vm"))，无需 JNI。
    implementation(project(":core-vm"))
    // D-2 窗口化：渲染装配在 :render-jvm（纯 JVM，无 Compose/Skiko），排版与命中在 :render。
    // 两者都不带 Android API —— 这是「同一份渲染链跑在桌面」的前提。
    implementation(project(":render"))
    implementation(project(":render-jvm"))
    implementation(project(":render-ir"))
    implementation(libs.jna)
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // 真实 SQLite 引擎（与 tools:vmdbg 同一适配器 + sqlite-bundled-jvm 2.5.2 / SQLite 3.46.0）。
    // TITLE 链 @SYSTEM_TITLE → QOL_DB_INIT → GRAPH_DB_INIT 会真实执行 SQL；
    // 不接驱动会在 SQL_CONNECT 抛 CodeEE（实测阻断点）。写盘由适配器限定在沙箱 sql/ 子树。
    implementation(project(":sqlite-adapter"))
    implementation(libs.androidx.sqlite.bundled.jvm)
}

// 全量产物（program.erbc ~402MB 映射 + program.meta ~60MB 侧车 + 会话装配 + TITLE 回合）
// 需要较大堆；默认 3g（与 tools:vmdbg / core-vm 探针同档），可用 -Pdesktop.xmx 覆盖。
tasks.named<JavaExec>("run") {
    maxHeapSize = providers.gradleProperty("desktop.xmx").getOrElse("3g")
    jvmArgs(
        "-Dkotera.projectRoot=${rootProject.projectDir.absolutePath}",
        "-Dfile.encoding=UTF-8",
        "-Dsun.stdout.encoding=UTF-8",
        "-Dsun.stderr.encoding=UTF-8",
    )
    providers.gradleProperty("desktop.erbcDir").orNull?.let {
        jvmArgs("-Dkotera.erbcDir=$it")
    }
    providers.gradleProperty("desktop.gameDir").orNull?.let {
        jvmArgs("-Dkotera.gameDir=$it")
    }
    providers.gradleProperty("desktop.ffi").orNull?.let {
        jvmArgs("-Dkotera.desktop.ffi=$it")
    }
    // 尽力透传 KOTERA_* 环境变量（Gradle 守护进程若已在运行，其 System.getenv 是守护启动时
    // 的快照，故权威路径仍以 -Pdesktop.* / main 参数为准；这里仅作补充）。
    System.getenv().entries
        .filter { it.key.startsWith("KOTERA_") }
        .forEach { (k, v) -> environment(k, v) }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    System.getenv("KOTERA_DESKTOP_FFI")?.let { environment("KOTERA_DESKTOP_FFI", it) }
    System.getenv("KOTERA_WINDOW_TEST")?.let { environment("KOTERA_WINDOW_TEST", it) }
    providers.gradleProperty("desktop.ffi").orNull?.let {
        systemProperty("kotera.desktop.ffi", it)
    }
    providers.gradleProperty("desktop.window.test").orNull?.let {
        systemProperty("kotera.window.test", it)
    }
}

// 桌面 wgpu 壳（进程内 C ABI，无 stdin 管道）。
tasks.register<JavaExec>("wgpu") {
    group = "application"
    description = "桌面 wgpu 壳（进程内 C ABI）"
    mainClass.set("com.kotera.port.desktop.DesktopWgpuMainKt")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    providers.gradleProperty("desktop.ffi").orNull?.let {
        jvmArgs("-Dkotera.desktop.ffi=$it")
    }
    providers.gradleProperty("wgpuArgs").orNull?.split(' ')?.filter { it.isNotBlank() }?.let { args(it) }
}
