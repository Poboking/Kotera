// CONTRACT-ERBCGATE1：erbc 新鲜度判据单源模块（ErbcFreshnessKernel + parity 基线表）。
//
// 纯 JVM：禁 Android API；主源集零依赖（kernel 判据只用 JDK），测试面才挂 :core-vm
// （FreshExpectation 测试用例取 `Version.VERSION` 做版本钉）与 :tools:erbcc
// （FreshnessParityTest 用 ArtifactFreshness.check / KIND_MAP 做两侧对拍）。
// buildSrc 不走 project 依赖（buildscript classpath 拿不到本项目产物），而是把本模块
// 的 src/main/kotlin 与 src/main/resources 挂进自己的 sourceSet —— 挂载口径见
// buildSrc/build.gradle.kts，两边以同一份源码为准，不产生第二份拷贝。
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    // A-5：17 走 catalog 的 versions.jvmTarget（全仓 JVM 面同源）。
    jvmToolchain(libs.versions.jvmTarget.get().toInt())
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // P1-1（TASKBOOK-ERBCGATE3 §1）：FreshnessParityTest / FreshnessKernelNailTest 的
    // `import com.kotera.port.core.Version` 落在 :core-vm —— 测试面显式挂，主源集保持零依赖。
    testImplementation(project(":core-vm"))
    // FreshnessParityTest 的 erbcc 侧读数：ArtifactFreshness.check + KIND_MAP。
    testImplementation(project(":tools:erbcc"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // parity 套要跑 erbcc 的合成语料编译（ArtifactFreshnessTest 同款装置），默认 512m 会 OOM：
    // 与 :tools:erbcc 同口径给 3g；KOTERA_* 语料 env 由发起方显式 export（AGENTS §5）。
    maxHeapSize = "3g"
    System.getenv().filterKeys { it.startsWith("KOTERA_") }.forEach { (k, v) -> environment(k, v) }
}
