plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    implementation(project(":core-vm"))
    // RT2-B③：内置 manifest 的唯一真源在各载体模块的声明 object。2026-11-16 起不再逐个点名
    // 载体模块 —— 名单由 `@ModCarrier` 扫描生成（ModRegistry.carriers），本模块只读它；
    // 于是「新增载体要在这里加一行」这条双登记义务消失了。
    // 双仓形态：设备侧的 ModRegistry 由姊妹仓 kotera-pocket 的 :himera-runtime 生成（HIMERA-W1
    // 把宿主机与注册表合流）；本仓的构建期工具没有那条依赖通道，改为在下方
    // `generateModRegistry` 用同一份扫描判据就地生成同形注册表（同一批声明 object，
    // 与壳层清单的双向相等由壳层仓 HimeraArchitectureTest 钉死）。
    // 方向仍是 mod 侧只依赖 :himera-api；引擎内部只由 :tools:modgen 这个构建期工具看见。
    // 兼容入口（assetFileName / bytes()）仍以 family 为载体样板，源码里显式引用它。
    implementation(project(":samples:family"))
    // RT2-M91：记忆 Mod 声明真源（M9-1），同上——构建期工具读声明，方向闸不破。
    implementation(project(":samples:memory"))
    // M10-1：Living World Demo 四包声明真源（kotera.lw.*），同上——构建期工具读声明。
    implementation(project(":samples:livingworld"))
    // RT2-ERBM：demo 模块真源（erbm-demo 下的 ERB）要经 erbcc 的零基线模块编译档
    // （ErbModuleCompiler.specFromErb + compile + write）落成 .erbm；modgen 与 erbcc 同属
    // 构建期工具层，无方向闸（tools 内部互依不违反 P1-6 的「mod 侧不依赖引擎内部」判据）。
    implementation(project(":tools:erbcc"))
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // 生成物「真跑」面：新设置/服务/耗时三面示范要有运行时断言（TestWorld 发 context、
    // 手动 fire 每日任务、录制 settings/log），所以测试源集依赖台架模块（只进 test，不进产物）。
    testImplementation(project(":himera-testing"))
    // check-mod 与 new-mod 对齐用例直接复用 accessor 生成器的解析/校验/渲染（modgen-accessors
    // 不依赖 modgen，无环；生成器口径只有一份真源，免得 check 里再抄一套校验规则）。
    implementation(project(":tools:modgen-accessors"))
}

// ---------------------------------------------------------------- 构建期 ModRegistry
//
// 与壳层仓 :himera-runtime 的 `generateModRegistry` 同一判据（`@ModCarrier` 独占一行 + 紧跟
// object 声明）、同一产物形状（com.kotera.port.modapi.registry.ModRegistry.carriers，按
// packageId 升序）。差别只在名单来源：壳层按显式清单（决定 APK 装什么），这里扫本仓
// samples/*/src/main/kotlin 全集并剔除 template（模板是给人抄的骨架，永不是产品）。
// 两份产物若分叉（samples 加了声明没进壳层清单），壳层的清单漂移闸与这里的资产对账用例
// （BuiltinManifestAssetTest 对比壳层入库资产）都会当场红，不存在静默窗口。

/** 载体模块目录：samples/ 下除 template 外的全部样例（与壳层清单的期望集合同由漂移闸钉）。 */
val carrierModuleDirs: List<File> =
    (rootProject.projectDir.resolve("samples").listFiles() ?: emptyArray())
        .filter { it.isDirectory && it.name != "template" }
        .filter { rootProject.findProject(":samples:${it.name}") != null && it.resolve("build.gradle.kts").isFile }
        .sortedBy { it.name }

val modRegistryOutput = layout.buildDirectory.dir("generated/modRegistry/kotlin")

val generateModRegistry by tasks.registering {
    group = "build"
    description = "Scan @ModCarrier declarations across samples/ and generate the build-time ModRegistry.kt"
    carrierModuleDirs.forEach { dir ->
        val sources = dir.resolve("src/main/kotlin")
        if (sources.isDirectory) {
            inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE)
                .withPropertyName("carrier-${dir.name}")
        }
    }
    outputs.dir(modRegistryOutput)
    doLast {
        val declarations = carrierModuleDirs.flatMap { dir ->
            scanCarriers(dir.resolve("src/main/kotlin"))
        }
        val targetDir = modRegistryOutput.get().asFile.resolve("com/kotera/port/modapi/registry")
        targetDir.mkdirs()
        val body = declarations.joinToString("\n") { "        $it," }
        val source = buildString {
            append("package com.kotera.port.modapi.registry\n\n")
            append("import com.kotera.port.modapi.ModCarrierDeclaration\n\n")
            append("/**\n")
            append(" * 内置载体注册表（构建期工具侧投影）—— **生成物，请勿手改**。\n")
            append(" *\n")
            append(" * 源 = `samples/` 各模块 main 源集打了 `@ModCarrier` 的声明 object（共 ${declarations.size} 个，\n")
            append(" * template 除外）。设备侧装载清单由姊妹仓 kotera-pocket 的 :himera-runtime 生成，\n")
            append(" * 两侧同判据；分叉由壳层清单漂移闸与本仓资产对账用例共同钉死。\n")
            append(" */\n")
            append("object ModRegistry {\n")
            append("    /** 全部内置载体，按 packageId 升序（与扫描顺序无关，保证逐位确定）。 */\n")
            if (declarations.isEmpty()) {
                append("    val carriers: List<ModCarrierDeclaration> = emptyList()\n")
            } else {
                append("    val carriers: List<ModCarrierDeclaration> = listOf(\n")
                append(body).append('\n')
                append("    ).sortedBy { it.packageId }\n")
            }
            append("}\n")
        }
        targetDir.resolve("ModRegistry.kt").writeText(source)
    }
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(generateModRegistry)
}

tasks.named("compileKotlin") {
    dependsOn(generateModRegistry)
}

/**
 * 扫一个 main 源集目录，返回打了 `@ModCarrier` 的声明 object 的**全限定名**。
 *
 * 判据刻意极小：`@ModCarrier` 独占一行，紧跟的那个 `object <名字>` 就是载体声明对象，
 * 包名取同文件的 `package` 声明。不做语法分析 —— 需要的话（比如注解带参数、写在类上）
 * 应当先改契约，而不是让这里长大。与壳层仓 :himera-runtime 的同名函数逐字同形。
 */
private fun scanCarriers(sourceRoot: File): List<String> {
    if (!sourceRoot.isDirectory) return emptyList()
    val found = mutableListOf<String>()
    sourceRoot.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .forEach { file ->
            val lines = file.readLines()
            val packageName = lines.firstOrNull { it.startsWith("package ") }?.removePrefix("package ")?.trim()
            if (packageName.isNullOrBlank()) return@forEach
            lines.forEachIndexed { index, line ->
                if (line.trim() != "@ModCarrier") return@forEachIndexed
                val next = lines.drop(index + 1).firstOrNull { it.isNotBlank() } ?: return@forEachIndexed
                val match = Regex("""^\s*(?:public\s+)?object\s+([A-Za-z][A-Za-z0-9_]*)""").find(next)
                    ?: error("${file.path}: @ModCarrier 后面必须是 object 声明，实际是「${next.trim()}」")
                found += "$packageName.${match.groupValues[1]}"
            }
        }
    return found.sorted()
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // RT2 闭环夹具自刷新旋钮：`.\gradlew.bat -Dkotera.refreshPackFixture=true :tools:modgen:test`
    // 直接生效。命令行 -D 进不了 fork 出来的 test worker JVM，必须在这里显式转发；
    // 缺省 "false" ⇒ 未指定时行为与未接线前逐位一致（照旧逐字节比对冻结夹具）。
    systemProperty(
        "kotera.refreshPackFixture",
        System.getProperty("kotera.refreshPackFixture") ?: "false",
    )
}

tasks.register<JavaExec>("generateSampleManifest") {
    group = "build"
    description = "Generate the minimal RT2 Manifest asset (-PmanifestOutput=<file>)."
    mainClass.set("com.kotera.port.modgen.ManifestBuildKt")
    classpath = sourceSets["main"].runtimeClasspath
    val outputFile = providers.gradleProperty("manifestOutput")
        .map { file(it) }
        .orElse(layout.buildDirectory.file("manifests/minimal.manifest").map { it.asFile })
    outputs.file(outputFile)
    doFirst {
        args(outputFile.get().absolutePath)
    }
}

// RT2-B③：内置 Kotlin 载体 manifest 的重生入口。产物是**入库的静态资产**
// （app 模块 assets 目录下 mods 子树的 rt2 子目录），不是每次构建都生成：
// 声明改了就跑一次本任务，随后资产对账用例会逼你把新字节一起提交。
// RT2-M91 起一次跑出全部载体资产（family + memory 双真源，见 BuiltinManifestBuild.carriers），
// 产物参数从单文件改为输出目录。
tasks.register<JavaExec>("generateBuiltinRt2Manifest") {
    group = "build"
    description = "Rebuild the bundled RT2 manifest assets from all carrier declarations (-PmanifestOutputDir=<dir>)."
    // 入口是 object 内的 @JvmStatic main（不是 BuiltinManifestBuildKt 顶层 main），
    // 以免与 ManifestBuild.kt 的顶层 main 争抢同包裸 main(...) 的解析。
    mainClass.set("com.kotera.port.modgen.BuiltinManifestBuild")
    classpath = sourceSets["main"].runtimeClasspath
    val defaultOutput = rootProject.projectDir.parentFile.resolve("kotera-pocket/app/src/main/assets-samples/mods/rt2")
    val outputDir = providers.gradleProperty("manifestOutputDir")
        .map { file(it) }
        .orElse(defaultOutput)
    outputs.dir(outputDir)
    // 重生入口不做增量：声明没变也允许重跑，字节由资产对账用例兜底。
    outputs.upToDateWhen { false }
    doFirst {
        args(outputDir.get().absolutePath)
    }
}

// RT2-ERBM：demo ERB Mod 两件套（kotera.demo.erbm + kotera.demo.manifest）的重生入口。
// 与 generateBuiltinRt2Manifest 同口径：产物是**入库的静态资产**，不是每次构建都生成；
// 真源 DEMO.ERB 改了就跑一次本任务，随后 DemoModuleAssetTest 会把新字节逼进提交。
tasks.register<JavaExec>("generateDemoErbModule") {
    group = "build"
    description = "Rebuild the bundled kotera.demo .erbm + manifest assets (-PdemoModuleOutput=<dir>)."
    // 入口是 object 内的 @JvmStatic main（同 BuiltinManifestBuild 的先例，不与既有顶层 main 抢解析）。
    mainClass.set("com.kotera.port.modgen.DemoModuleBuild")
    classpath = sourceSets["main"].runtimeClasspath
    val defaultOutput = rootProject.projectDir.parentFile.resolve("kotera-pocket/app/src/main/assets-samples/mods/rt2")
    val outputDir = providers.gradleProperty("demoModuleOutput")
        .map { file(it) }
        .orElse(defaultOutput)
    outputs.dir(outputDir)
    // 重生入口不做增量：真源没变也允许重跑，字节由资产对账用例兜底。
    outputs.upToDateWhen { false }
    doFirst {
        args(outputDir.get().absolutePath)
    }
}

// RT2-SCAFFOLD：`new-mod` 的冒烟面。真跑一次 CLI 生成骨架，再把生成物挂进 test 源集 ——
// 模板一旦写出语法错/路径越界/引用缺失，:tools:modgen:compileTestKotlin 立刻红；生成的
// SmokeModTest 也会被 JUnit 真跑。「生成物能编译」不靠人工目测，靠这条构建依赖兜底。
val scaffoldSmokeModule = layout.buildDirectory.dir("scaffold-smoke/mod-smoke")
val generateScaffoldSmoke by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Generate a mod skeleton via new-mod for test-source compilation smoke."
    // 入口是 object 内的 @JvmStatic main（同 BuiltinManifestBuild 的先例）。
    mainClass.set("com.kotera.port.modgen.NewModScaffold")
    classpath = sourceSets["main"].runtimeClasspath
    inputs.files(sourceSets["main"].output)
    outputs.dir(scaffoldSmokeModule)
    args(
        "new-mod",
        "--package", "kotera.smoke",
        "--name", "Smoke",
        "--out", scaffoldSmokeModule.get().asFile.absolutePath,
        "--force",
    )
}

kotlin.sourceSets.named("test") {
    kotlin.srcDir(scaffoldSmokeModule.map { it.dir("src/main/kotlin") })
    kotlin.srcDir(scaffoldSmokeModule.map { it.dir("src/test/kotlin") })
}
tasks.named("compileTestKotlin") {
    dependsOn(generateScaffoldSmoke)
}

tasks.named("processTestResources") {
    // 仅排序显式的资产重生成；普通测试不得重写 golden 来掩盖字节差异。
    mustRunAfter("generateSampleManifest")
    mustRunAfter("generateBuiltinRt2Manifest")
    mustRunAfter("generateDemoErbModule")
}
