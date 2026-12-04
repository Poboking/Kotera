// 内置载体注册表（2026-11-16）：`@ModCarrier` 自动发现的唯一名单。
//
// 以前新增一个 Kotlin 载体要在两处各抄一行：构建期资产生产者
// （`tools/modgen/.../BuiltinManifestBuild.carriers`）与设备侧装配
// （`app/.../ModCarrierRegistry.providers()`）。漏一处不报错、不失败，只是那个 mod
// **静默不生效**。本模块把这两处收成一处：扫 `mod-*` 模块 main 源集里打了
// `@ModCarrier` 的声明 object，生成 `ModRegistry`，两边都只读它。
//
// 「哪些模块算载体模块」由**目录名**决定（`mod-*`，除 `:mod-api` 契约层、本模块自己，
// 以及 `:mod-template` / `:mod-testing` 两个作者工具链模块 —— 模板的 `@ModCarrier` 是给人
// 抄的样例，不该被装进生产注册表；测试台架根本不是载体），依赖也据此自动挂上 ——
// 新增载体模块不需要在这里登记。
//
// HIMERA-H2（2026-12-03 主人令「内置 MOD 默认不随包」）：这份名单整体受 `-PhimeraSamples`
// 控制，**缺省关** —— 关时本模块连 `implementation(project(":mod-*"))` 都不挂，生成的
// `ModRegistry.carriers` 是空表，release/debug 的 dex 里都没有样例类。要内置载体
// （开发档、载体相关单测、modgen 资产对账）显式给 `-PhimeraSamples=1`。
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    api(project(":mod-api"))
}

/** `-PhimeraSamples` 缺省关（内置包不随包）；只认 1/0、true/false、on/off，写错当场失败。 */
val himeraSamples: Boolean =
    when (val raw = providers.gradleProperty("himeraSamples").orNull?.trim()?.lowercase()) {
        null, "", "0", "false", "off", "no" -> false
        "1", "true", "on", "yes" -> true
        else -> throw GradleException("-PhimeraSamples 只认 1/0（true/false），实际给的是「$raw」")
    }

/** 载体模块目录（`mod-*`，排除契约层 `:mod-api` 与本模块）；样例关时为空表。 */
val carrierModuleDirs: List<File> =
    if (!himeraSamples) {
        emptyList()
    } else {
        (rootProject.projectDir.listFiles() ?: emptyArray())
            .filter { it.isDirectory && it.name.startsWith("mod-") }
            .filter { it.name != "mod-api" && it.name != "mod-registry" }
            .filter { it.name != "mod-template" && it.name != "mod-testing" }
            .filter { rootProject.findProject(":${it.name}") != null && it.resolve("build.gradle.kts").isFile }
            .sortedBy { it.name }
    }

// 依赖自动挂：每个载体模块都要在**运行期**可见（生成的注册表直接引用它的声明 object）。
//
// W2-2D 起刻意用 implementation 而不是 api：生产面**编译期物理隔断** app 直接 import 业务
// 载体具体类。生成的 ModRegistry.carriers 仍按运行期类路径装配，装配与装载行为零变化；需要
// 看见声明类型的构建期工具（:tools:modgen）自己点名依赖，白盒测试源集（:app 的 test）按需
// 加 testImplementation —— 生产 implementation 一律不加。
dependencies {
    carrierModuleDirs.forEach { dir -> implementation(rootProject.project(":${dir.name}")) }
}

val modRegistryOutput = layout.buildDirectory.dir("generated/modRegistry/kotlin")

val generateModRegistry by tasks.registering {
    group = "build"
    description = "Scan @ModCarrier declarations across mod-* modules and generate ModRegistry.kt"
    carrierModuleDirs.forEach { dir ->
        val sources = dir.resolve("src/main/kotlin")
        if (sources.isDirectory) {
            inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("carrier-${dir.name}")
        }
    }
    outputs.dir(modRegistryOutput)
    // 开关本身也是输入：从「关」翻到「开」时输入目录集合会变，但显式钉一条属性更稳 ——
    // 否则一次 `-PhimeraSamples=1` 生成过的文件在下次缺省跑时可能被误判 UP-TO-DATE，
    // 留下带载体的旧注册表（这正是「默认不进包」最怕的静默回流）。
    inputs.property("himeraSamples", himeraSamples)
    doLast {
        val declarations = carrierModuleDirs.flatMap { dir ->
            scanCarriers(dir.resolve("src/main/kotlin"))
        }
        val targetDir = modRegistryOutput.get().asFile.resolve("com/eratw/port/modapi/registry")
        targetDir.mkdirs()
        val body = declarations.joinToString("\n") { "        $it," }
        val source = buildString {
            append("package com.eratw.port.modapi.registry\n\n")
            append("import com.eratw.port.modapi.ModCarrierDeclaration\n\n")
            append("/**\n")
            append(" * 内置载体注册表 —— **生成物，请勿手改**。\n")
            append(" *\n")
            append(" * 源 = 各 `mod-*` 模块 main 源集里打了 `@ModCarrier` 的声明 object（共 ${declarations.size} 个）。\n")
            append(" * 新增载体只要在其中实现 `ModCarrierDeclaration` 并打上注解，本文件由\n")
            append(" * `:mod-registry:generateModRegistry` 重新生成，设备侧装配与资产生产者同时跟上。\n")
            append(" */\n")
            append("object ModRegistry {\n")
            append("    /** 全部内置载体，按 packageId 升序（与目录扫描顺序无关，保证逐位确定）。 */\n")
            if (declarations.isEmpty()) {
                // 空表要写成 emptyList()，不能写成 listOf().sortedBy { it.packageId }：
                // 后者在 Kotlin 里推不出元素类型（`it` 是 Nothing），缺省档直接编译失败
                // （2026-12-03 首次实测）。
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
 * 应当先改契约，而不是让这里长大。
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
