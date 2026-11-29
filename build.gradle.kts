import com.eratw.port.buildlogic.DiffGateInput
import com.eratw.port.buildlogic.collectChangedSourceFiles
import com.eratw.port.buildlogic.runDetektDiffGate
import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.DetektCreateBaselineTask

// 根构建脚本：仅做插件版本声明与全模块公共配置
//
// 插件版本一律走 gradle/libs.versions.toml（版本目录），本脚本不再出现字面版本。
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    // uipreview 的 Compose Desktop 渲染口；编译器插件版本必须与 Kotlin 同版（catalog 里同 ref）。
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    // 质量闸：detekt 只应用在根工程，`gradlew detekt` 单任务扫全仓，
    // 扫描面由下面的 detektSourceDirs 收集，不需要动任何子模块构建脚本。
    alias(libs.plugins.detekt)
}

allprojects {
    group = "com.eratw.port"
    version = "0.1.0-SNAPSHOT"

    // CI 上失败摘要只给类名不给消息；完整栈/消息直接进 stdout，排障不用翻 XML 报告。
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = false
        }
    }
}

// detekt 扫描面：全部子模块的 main + test Kotlin 目录（新增模块自动纳入）。
val detektSourceDirs = files(
    subprojects.flatMap { sub ->
        listOf("src/main/kotlin", "src/main/java", "src/test/kotlin", "src/test/java")
            .map { sub.file(it) }
    }
)

// detekt 面：不做 baseline 抑制。判据是 git diff —— 常规 `gradlew detekt` 的扫描面
// 本身就是本次改动面（秒级、不刷屏），末尾的闸门只对「本次 diff 触碰到的行」判红；
// 要全仓存量读数时显式 `-PdetektFull=true`（全仓一遍数分钟，属审计跑）。
detekt {
    buildUponDefaultConfig = true
    parallel = true
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    ignoreFailures = true // 违例判红交给增量闸，原始扫描本身不拦构建
}

val detektDiffBase = (project.findProperty("detektDiffBase") as String?) ?: "origin/main"
val detektDiffDeclarationSpan = (project.findProperty("detektDiffDeclarationSpan") as String?)?.toBoolean() ?: false
val detektFullScan = (project.findProperty("detektFull") as String?)?.toBoolean() ?: false
val detektGitPath = project.findProperty("detektGit") as String?

// 日常扫描面 = 本次 diff 触碰到的源文件（含未跟踪新文件）。空改动面时 detekt 判 NO-SOURCE
// 直接跳过，闸门也就不判红 —— 没有 diff 就没有增量可言。
val detektScanSources = if (detektFullScan) {
    detektSourceDirs
} else {
    files(provider { collectChangedSourceFiles(rootDir, detektDiffBase, detektGitPath, logger) })
}

tasks.withType<Detekt>().configureEach {
    setSource(detektScanSources.asFileTree)
}

// baseline 已退休：留着这个任务只会让人把债重新写回一个静态文件。
tasks.named<DetektCreateBaselineTask>("detektBaseline") {
    setSource(detektSourceDirs.asFileTree)
    enabled = false
}

tasks.named<Detekt>("detekt") {
    // 增量闸的判据是工作树 diff，Gradle 的输入指纹看不见它：必须每次真跑。
    outputs.upToDateWhen { false }
    // 报告要挂在任务上而不是 detekt{} 扩展上：扩展里的 outputLocation 对 detekt 任务无效。
    reports {
        xml {
            required.set(true)
            outputLocation.set(layout.buildDirectory.file("reports/detekt/detekt.xml"))
        }
        html.required.set(false)
        sarif.required.set(false)
        txt.required.set(false)
        md.required.set(false)
    }
    doLast {
        runDetektDiffGate(
            DiffGateInput(
                repoRoot = rootDir,
                reportXml = layout.buildDirectory.file("reports/detekt/detekt.xml").get().asFile,
                reportTarget = layout.buildDirectory.file("reports/detekt/diff-gate.md").get().asFile,
                baseRef = detektDiffBase,
                declarationSpan = detektDiffDeclarationSpan,
                logger = logger,
                gitPath = detektGitPath,
                fullScan = detektFullScan,
            )
        )
    }
}
