// Kotera 根工程 —— Kotlin 重写的 ERA 运行时（纯 JVM，零 Android 依赖）
//
// 模块：
//   :core-vm                ERA 语义虚拟机（ERB 字节码执行、变量/存档/内建函数）
//   :render                 纯 JVM 渲染层（字形缓存 / 网格 / 命中区 / 显示列表）
//   :render-api             渲染开放面：片段值类型 + 屏声明线格式 RT2SCREENS/1（core-vm / mod-api / render 的共同上游）
//   :sqlite-adapter         core 端口 ↔ AndroidX SQLite 通用 API 的唯一适配器（桌面走 bundled-jvm）
//   :mod-api                RT2 Mod SDK 契约层（mod 作者只依赖它，不依赖 core 内部）
//   :mod-family             Mod 参考实现：角色家族
//   :mod-memory             Mod 参考实现：记忆
//   :mod-livingworld        Mod 参考实现：NPC 生活世界
//   :mod-registry           内置载体注册表（扫 @ModCarrier 生成，取代双登记）
//   :mod-template           Mod 作者模板（给人抄的骨架，不装进生产注册表）
//   :mod-testing            Mod 作者单测台架（内存能力面 + runMod 装配）
//   :tools:erbcc            ERB → erbc 字节码容器编译器
//   :tools:freshness-parity erbc 新鲜度判定内核（buildSrc 与 vmdbg 共用同一份源码）
//   :tools:modgen           Mod 资产生成 / 脚手架 CLI
//   :tools:modgen-accessors Mod 访问器生成器
//   :tools:vmdbg            面向 agent 的无交互 VM 调试 CLI
//   :tools:uipreview        桌面渲染预览（浏览器贴帧）
//   :tools:fontsubset       字体子集再生成（纯 Python 工具目录，不是 Gradle 模块）
//   :tools:erbcc-rs         erbcc 的 Rust 侧（Cargo 工程，由 Gradle 对拍脚本接线）

pluginManagement {
    repositories {
        // 阿里云 gradle-plugin 镜像作兜底/加速（国内网络对 plugins.gradle.org 不稳）。
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        // androidx.sqlite（:sqlite-adapter）在 Google Maven；阿里云 google 镜像作兜底/加速。
        maven("https://maven.aliyun.com/repository/google")
        google()
        // 阿里云 public 镜像（聚合 central+jcenter），主源不可达时兜底。
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
}

rootProject.name = "Kotera"

include(":core-vm")
// SQLite 迁移：纯 JVM 适配器（core 端口 ↔ AndroidX SQLite 通用 API），桌面走 bundled-jvm 驱动。
include(":sqlite-adapter")
// RT2 Kotlin Mod SDK：契约层 + 三个参考实现（mod 作者只依赖 :mod-api）。
include(":mod-api")
include(":mod-family")
include(":mod-memory")
include(":mod-livingworld")
// 内置载体注册表：扫 mod-* 模块上打了 @ModCarrier 的声明 object，生成唯一 ModRegistry。
include(":mod-registry")
// Mod 作者工具链：最小载体模板（不装进生产注册表）与单测台架。
include(":mod-template")
include(":mod-testing")
// 渲染开放面：纯 JVM 的片段值类型与屏声明的线格式（RT2SCREENS/1）。
// 依赖方向单向：:core-vm / :mod-api / :render → :render-api，本模块只依赖 JDK。
include(":render-api")
include(":render")
include(":tools:erbcc")
// 产物新鲜度闸：erbcc 产物指纹与补丁面的唯一判定内核（纯 JVM，无外部依赖）。
include(":tools:freshness-parity")
include(":tools:modgen")
include(":tools:modgen-accessors")
include(":tools:vmdbg")
include(":tools:uipreview")
