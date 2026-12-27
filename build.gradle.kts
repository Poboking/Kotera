import com.kotera.port.buildlogic.DiffGateInput
import com.kotera.port.buildlogic.collectChangedSourceFiles
import com.kotera.port.buildlogic.runDetektDiffGate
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
    group = "com.kotera.port"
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

// ---- 公开仓测试档位：仓外输入缺位时整类不生成 -------------------------------------
//
// 这些用例类天生要读公开仓之外的东西：游戏语料（KOTERA_CORPUS / KOTERA_GAMEDIR）、真存档样本、
// 已编译的 erbc 产物（KOTERA_ERBC_DIR）、反编译参考树（reference/emuera-cs），或者姊妹仓
// kotera-pocket 的 app / platform 源码。缺这些输入时它们无从判定，整类不生成 ——
// 与「变量缺失即不生成」同一口径，不是把失败藏进 skipped。
//
// 想跑全量：导出任一 KOTERA_* 变量、把 reference 树放到 ../reference，或加 -PkoteraFullTests。
val externalInputsPresent = listOf("KOTERA_GAMEDIR", "KOTERA_CORPUS", "KOTERA_ERBC_DIR", "KOTERA_SAVE_SAMPLES")
    .any { providers.environmentVariable(it).isPresent } ||
    providers.gradleProperty("koteraFullTests").isPresent ||
    file("$rootDir/../reference/emuera-cs").isDirectory

/** 依赖仓外输入的用例类（全限定名；新增同类用例时补这里）。 */
val externalInputTestClasses = listOf(
    // 语料 / XML / 配置 / 图像
    "com.kotera.port.core.config.ConfigChainTest",
    "com.kotera.port.core.config.ConfigChainWireTest",
    "com.kotera.port.core.config.ConfigPreserveTest",
    "com.kotera.port.core.config.EmueraConfigGoldenTest",
    "com.kotera.port.core.compile.DimFailTriageTest",
    "com.kotera.port.core.xml.RealCorpusXmlTest",
    "com.kotera.port.core.xml.ResourceXmlScanTest",
    "com.kotera.port.core.xml.XmlBomLoadTest",
    "com.kotera.port.core.xml.XmlFamilyAuditTest",
    "com.kotera.port.core.image.PngDecoderTest",
    "com.kotera.port.core.image.WebpDecoderTest",
    // 存档样本 / 侧车回环
    "com.kotera.port.core.data.SaveFormatTest",
    "com.kotera.port.core.data.save.SaveFormatMutatedWriteTest",
    "com.kotera.port.core.save.SaveEmPoolTest",
    "com.kotera.port.core.save.SaveFormatAuditTest",
    "com.kotera.port.core.save.SaveRoundTripTest",
    "com.kotera.port.core.save.SaveRoundTripAuditTest",
    "com.kotera.port.core.save.RealSaveSamplesProbeTest",
    // 全量执行对拍（golden / L3 链）
    "com.kotera.port.e2e.E2EGoldenTest",
    "com.kotera.port.e2e.InternedArgsE2ETest",
    "com.kotera.port.core.e2e.EventInteractionRealCorpusE2ETest",
    "com.kotera.port.core.e2e.HookRealCorpusE2ETest",
    "com.kotera.port.core.e2e.KojoRouteRealCorpusE2ETest",
    "com.kotera.port.l3.L3HashChainTest",
    "com.kotera.port.perf.PerfGoldenInternedEquivalenceTest",
    // 跨仓哨兵：要读姊妹仓 app / platform 源码或 reference 树
    "com.kotera.port.core.mod.CallSharpOverrideTest",
    "com.kotera.port.core.mod.HookEventKeyBindingTest",
    "com.kotera.port.core.save.SaveVolumeProbeSentinelTest",
    "com.kotera.port.core.compat.ReferenceAuthoritySentinelTest",
    "com.kotera.port.core.lexer.LangKeySourceTableTest",
    "com.kotera.port.modgen.PackModGuardDualityTest",
    "com.kotera.port.modgen.PackModImportContractTest",
    "com.kotera.port.modgen.PackModLimitsSentinelTest",
)

/** android.jar 可定位时 `AndroidApiCompatTest` 才跑得起来（CI 的 runner 自带 SDK）。 */
val androidJarLocatable = listOf("KOTERA_ANDROID_JAR", "ANDROID_HOME", "ANDROID_SDK_ROOT")
    .any { providers.environmentVariable(it).isPresent }

subprojects {
    tasks.withType<Test>().configureEach {
        if (!externalInputsPresent) {
            externalInputTestClasses.forEach { filter { excludeTestsMatching(it) } }
        }
        if (!androidJarLocatable) {
            filter { excludeTestsMatching("com.kotera.port.core.AndroidApiCompatTest") }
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
