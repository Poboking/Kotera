// Kotera 根工程 —— Kotlin 重写的 ERA 运行时（纯 JVM，零 Android 依赖）
//
// 模块：
//   :core-vm                ERA 语义虚拟机（ERB 字节码执行、变量/存档/内建函数）
//   :core-platform          KMP 跨端平台端口契约（Byte/Clock/Compression/FileSystem/Hashing/Log/TextCodec，
//                           纯 JVM 端口 + jvm 实现；壳层仓的 :platform 是它的 Android 实现）
//   :core-async             引擎异步底座（帧泵 / JobSystem / VmMailbox / TimerQueue；纯 JVM，无 Android）
//   :render                 纯 JVM 渲染层（字形缓存 / 网格 / 命中区 / 显示列表）
//   :render-api             渲染开放面：片段值类型 + 屏声明线格式 RT2SCREENS/1（core-vm / himera-api / render 的共同上游）
//   :sqlite-adapter         core 端口 ↔ AndroidX SQLite 通用 API 的唯一适配器（桌面走 bundled-jvm）
//   :himera-api             Himera Mod SDK 契约层（mod 作者只依赖它，不依赖 core 内部；原 :mod-api）
//   :samples:family         Mod 参考实现：角色家族（原 :mod-family）
//   :samples:memory         Mod 参考实现：记忆（原 :mod-memory）
//   :samples:livingworld    Mod 参考实现：NPC 生活世界（原 :mod-livingworld）
//   :samples:template       Mod 作者模板（给人抄的骨架，不装进生产注册表；原 :mod-template）
//   :himera-testing         Mod 作者单测台架（内存能力面 + runMod 装配；原 :mod-testing）
//   :render-ir              帧图 IR：场景装配与字节编码
//   :render-wgpu            wgpu 渲染层门面（JNI 出口 + 门面语义；Android View 绑定留在壳层仓）
//   :desktop                无窗口 JVM 桌面宿主（真实装载同一份 erbc.v1，跑到 boot 与回合）
//   :tools:erbcc            ERB → erbc 字节码容器编译器
//   :tools:freshness-parity erbc 新鲜度判定内核（buildSrc 与 vmdbg 共用同一份源码）
//   :tools:modgen           Mod 资产生成 / 脚手架 CLI
//   :tools:modgen-accessors Mod 访问器生成器
//   :tools:vmdbg            面向 agent 的无交互 VM 调试 CLI
//   :tools:uipreview        桌面渲染预览（浏览器贴帧）
//   :tools:wgpu-parity      wgpu 渲染层对拍工具（Java2D 参考 vs FrameIR 几何）
//   :tools:fontsubset       字体子集再生成（纯 Python 工具目录，不是 Gradle 模块）
//   :tools:erbcc-rs         erbcc 的 Rust 侧（Cargo 工程，由 Gradle 对拍脚本接线）
//
// 内置载体注册表（HIMERA-W1，2026-12-07）：原 :mod-registry 与壳层宿主机层合流为姊妹仓
// kotera-pocket 的 :himera-runtime，本仓不再有独立注册表模块；samples 下样例仍在此实现
// `@ModCarrier`，由壳层构建期扫描生成 ModRegistry。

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
// 平台端口契约：零消费者（KMP-IOS-2 W1 骨架），原子仓库的同名模块整体迁入，包名
// com.kotera.port.platform 与其 jvm 子包原样保留 —— 端口契约是跨端共享面，归引擎仓。
include(":core-platform")
// 引擎异步底座：帧泵 / JobSystem / VmMailbox / TimerQueue（纯 JVM，协程版本锁 1.7.3）。
include(":core-async")
// SQLite 迁移：纯 JVM 适配器（core 端口 ↔ AndroidX SQLite 通用 API），桌面走 bundled-jvm 驱动。
include(":sqlite-adapter")
// Himera Mod SDK：契约层 + 台架（mod 作者只依赖 :himera-api）。
include(":himera-api")
include(":himera-testing")
// Mod 参考实现与作者模板（HIMERA-W1 起收进 samples/ 目录）。
include(":samples:family")
include(":samples:memory")
include(":samples:livingworld")
include(":samples:template")
// 渲染开放面：纯 JVM 的片段值类型与屏声明的线格式（RT2SCREENS/1）。
// 依赖方向单向：:core-vm / :himera-api / :render → :render-api，本模块只依赖 JDK。
include(":render-api")
include(":render")
// 桌面/工具共用的纯 JVM 渲染配件（AWT 字形光栅、取图、GraphicsSink、真墨后处理）。
// :desktop 与 :tools:uipreview 共用同一份实现（InkPainter 等已从 uipreview 下沉至此）。
include(":render-jvm")
include(":render-ir")
// wgpu 渲染核心门面：FrameIR v1 字节 → 原生 wgpu（纯 JVM，零 Android）；Android SurfaceView 归壳层仓 :app。
include(":render-wgpu")
// 无窗口 JVM 桌面宿主（DS-2/DS-3）：只依赖 :core-vm 的 main API，真实装载与 boot。
include(":desktop")
include(":tools:erbcc")
// 产物新鲜度闸：erbcc 产物指纹与补丁面的唯一判定内核（纯 JVM，无外部依赖）。
include(":tools:freshness-parity")
include(":tools:modgen")
include(":tools:modgen-accessors")
include(":tools:vmdbg")
include(":tools:uipreview")
// wgpu 渲染对拍：Java2D 参考图与 FrameIR 几何/渲染的自包含取证工具（纯 JVM）。
include(":tools:wgpu-parity")
