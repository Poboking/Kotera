plugins {
    alias(libs.plugins.kotlin.jvm)
    // 任务 1（Wave 3A）：本地 Maven 发布面。mod 作者要能只写
    // `implementation("com.kotera.port:mod-api:1.0.0-api35")` 就把 SDK 拉进自己的工程，
    // 而不是把本仓当源码依赖；发布物只进 ~/.m2（publishToMavenLocal），不推任何远端仓。
    // Kotlin JVM 插件自带 java 插件，故这里直接用 id(...)，不需要额外的插件坐标。
    id("maven-publish")
}

// Himera Mod Framework 的作者面契约层（HIMERA-W1：原 `mod-api`，era-arch-v61u.md §18.2/§18.3）。
//
// 品牌与 ABI 分家（CONTRACT-HIMERA-W1 §0）：模块目录/项目名随框架改名成 `himera-api`，
// 而**公开包名 `com.kotera.port.modapi` 与发布坐标 `com.kotera.port:mod-api` 一律不动** ——
// 作者工程里那行 `implementation("com.kotera.port:mod-api:1.0.0-apiNN")` 不因改名而失效。
// 品牌是壳，ABI 是契约；混在一起就会把一次改名变成一次断代。
//
// 铁边界：本模块**零 :core-vm 依赖**——mod 作者只依赖 :himera-api，不依赖引擎内部。
// 这里只有接口、值类型与声明形态（纯 JVM，禁 Android API、禁 kotlin.random、禁静态可变全局，
// AGENTS.md §2 铁律 4）；facade 的适配器（wrap IEntityKernel / NativeMethodRegistry /
// DeclarationRegistry / SaveService）落在 :core-vm 侧（`com.kotera.port.core.mod`），
// 依赖方向单向 :core-vm -> :himera-api，本模块永不反向依赖引擎（六条方向由 HimeraArchitectureTest 钉死）。
//
// clean 语义（主人 2026-11-09 裁定，§18.7）：本 facade 契约取干净语义，不复刻官方 bug；
// ADR-005 仍约束 ERB/vanilla VM 面（语料逐位不变），mod 经 API 边界参与、不执行 ERB opcode、
// 不替换 ERB dispatch，故不继承 VM 怪癖，但须守引擎契约（roster 世代 §7、转移边界 §18.4、事件序 §6.1）。
kotlin {
    // A-5：17 走 catalog 的 versions.jvmTarget（全仓 JVM 面同源）。
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

// 任务 1：Sources JAR 让作者在 IDE 里能跳进 KDoc 与接口定义（发布面必须比 classes 多这一件，
// 否则 SDK 只有字节码，作者读不到 `RosterProjectionApi` 的世代口径这类关键契约说明）。
java {
    withSourcesJar()
}

/**
 * 本地发布坐标：`com.kotera.port:mod-api:<version>`。
 *
 * 版本号 = `1.0.0-api<N>`，其中 `N` 必须等于 [com.kotera.port.modapi.ModApi.VERSION]
 * （当前 35）。bump `ModApi.VERSION` 时同步改这里的 N：作者工程用 `1.0.0-api35` 依赖，
 * 引擎侧装载期再按 `ModApi.VERSION` 做 ABI 闸，两侧靠这串版本号对齐。
 *
 * 只发布到本地 Maven 仓（`./gradlew :himera-api:publishToMavenLocal`），不接任何远端仓库：
 * SDK 与引擎同版本发布，远端仓属出包链（kotera-pack SKILL）的事，不在构建期模块里。
 */
publishing {
    publications {
        create<MavenPublication>("modApi") {
            from(components["java"])
            groupId = "com.kotera.port"
            // 刻意保留 `mod-api`：这是作者工程里写死的坐标，属公开 ABI 面（见文件头）。
            // 改它等于让所有作者的 build.gradle.kts 失效，而收益只是「名字好看」。
            artifactId = "mod-api"
            version = "1.0.0-api35"
        }
    }
}

dependencies {
    // v25 渲染声明面：作者面要直接见到 RenderDecl / RenderNode 等渲染模型类型。
    // 方向仍是单向：:himera-api -> :render-api（:render-api 只依赖 JDK，绝不回吃 :himera-api）。
    api(project(":render-api"))
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    maxHeapSize = "1g"
    // 作者面快照自刷新旋钮：命令行 -D 只进 Gradle 进程，fork 出去的 test worker 读不到，
    // 必须显式转发（与 :tools:modgen 的 kotera.refreshPackFixture 同一形态）。
    // 未置位时转发 "false"，测试行为与只读模式完全一致。
    systemProperty("kotera.refreshApiSurface", System.getProperty("kotera.refreshApiSurface") ?: "false")
}