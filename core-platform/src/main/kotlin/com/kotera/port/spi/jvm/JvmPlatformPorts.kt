package com.kotera.port.spi.jvm

import com.kotera.port.spi.PlatformPorts

/**
 * JVM 侧端口默认装配（KMP-IOS-3 P0）。
 *
 * 九个端口实现都是无参构造、内部无可变共享状态（[JvmExecutorPort] 内部持有线程池，
 * 但每次装配新建一套、随调用方 shutdown 回收），因此「每次装配新建一套」是安全的；
 * 这里只消除调用方重复拼九个构造的噪音，不做单例——单例会成为跨测试的状态泄漏面。
 *
 * **装配根唯一**：生产装配只许在 `core-vm` 的引导装配点（`core/proc/BootHosts.kt` 一族的
 * `Rooted*` 构造链）调用本工厂一次，把结果沿构造链往下传；业务文件里禁止再 `new Jvm*Port()`
 * 或自建包内单例桥（`core/save/SavePorts.kt` 就是这类临时桥，P3/P4 收口时删除）。
 * 理由：端口是 iOS/JVM 唯一分歧点，只留一个注入面才能保证 iOS 换实现时不用翻遍全仓。
 *
 * 本对象位于 core-platform 的 jvmMain，`commonMain` 代码不得引用（会拖入 JVM 实现）。
 */
object JvmPlatformPorts {
    fun create(): PlatformPorts = PlatformPorts(
        files = JvmFileSystemPort(),
        text = JvmTextCodecPort(),
        compression = JvmCompressionPort(),
        hashing = JvmHashingPort(),
        clock = JvmClockPort(),
        log = JvmLogPort(),
        lock = JvmLockPort(),
        executor = JvmExecutorPort(),
        env = JvmHostEnvPort(),
    )
}
