package com.kotera.port.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * HIMERA-W1 的内置载体注册表生成器（`@ModCarrier` 扫描 → 生成 `ModRegistry.kt`）。
 *
 * 抽成 buildSrc 任务类是为了 **configuration cache**（2026-12-08 实测：脚本版 `doLast`
 * 捕获脚本对象引用——`carrierProjects` 是 `List<Project>`、扫描函数是脚本类的方法——
 * CC 拒绝存条目）。类字段全部走 Gradle 序列化面：源目录集、开关、清单都是输入，
 * 输出目录 `build/generated/modRegistry/kotlin`。
 *
 * 语义与原脚本版逐字一致：
 * - 缺省（`himeraSamples=false`）载体集为空 ⇒ 生成 `carriers = emptyList()`（默认不进包）；
 * - 空表要写成 `emptyList()`，`listOf().sortedBy { it.packageId }` 推不出元素类型
 *   （`it` 是 Nothing），缺省档直接编译失败（2026-12-03 首次实测）；
 * - 扫描判据刻意极小：`@ModCarrier` 独占一行，紧跟的 `object <名字>` 就是载体声明对象，
 *   包名取同文件的 `package` 声明。不做语法分析——需要的话先改契约，不让这里长大；
 * - 声明按 packageId 升序，与清单顺序无关，保证逐位确定。
 */
abstract class GenerateModRegistryTask : DefaultTask() {

    /** 各载体的 main Kotlin 源集根目录（配置期物化，缺省空表 = 默认不进包）。 */
    @get:InputFiles
    abstract val carrierSourceDirs: ListProperty<File>

    /** `-PhimeraSamples` 开关本身也是输入：翻开关时输入目录集合变化，钉属性防误判 UP-TO-DATE。 */
    @get:Input
    abstract val himeraSamples: org.gradle.api.provider.Property<Boolean>

    /** 载体清单内容（目录同名、路径不同时防误判 UP-TO-DATE）。 */
    @get:Input
    abstract val himeraCarriersList: org.gradle.api.provider.Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        // 排序口径：各目录先按全限定名扫出声明，生成物再**全局按 packageId 升序**排序
        // （`sortedBy { it.packageId }`），因此清单顺序不影响结果，逐位确定性由 packageId 唯一性保证。
        val declarations = carrierSourceDirs.get().flatMap(::scanCarriers)
        val targetDir = outputDir.get().asFile.resolve("com/kotera/port/modapi/registry")
        targetDir.mkdirs()
        val body = declarations.joinToString("\n") { "        $it," }
        val source = buildString {
            append("package com.kotera.port.modapi.registry\n\n")
            append("import com.kotera.port.modapi.ModCarrierDeclaration\n\n")
            append("/**\n")
            append(" * 内置载体注册表 —— **生成物，请勿手改**。\n")
            append(" *\n")
            append(" * 源 = `himera-runtime/build.gradle.kts` 的显式清单 [himeraCarriers] 里各模块\n")
            append(" * main 源集打了 `@ModCarrier` 的声明 object（共 ${declarations.size} 个）。\n")
            append(" * 新增载体 = 在 samples 下实现 `ModCarrierDeclaration` + 打注解 + 把它写进清单，\n")
            append(" * 本文件由 `:himera-runtime:generateModRegistry` 重新生成，设备侧装配与资产生产者同时跟上。\n")
            append(" */\n")
            append("object ModRegistry {\n")
            append("    /** 全部内置载体，按 packageId 升序（与清单顺序无关，保证逐位确定）。 */\n")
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

/** 扫一个 main 源集目录，返回打了 `@ModCarrier` 的声明 object 的全限定名（判据极小，见类 KDoc）。 */
internal fun scanCarriers(sourceRoot: File): List<String> {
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
