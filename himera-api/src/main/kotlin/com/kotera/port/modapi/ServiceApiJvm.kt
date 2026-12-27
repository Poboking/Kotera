package com.kotera.port.modapi

import kotlin.jvm.internal.Reflection
import kotlin.reflect.KClass

/**
 * JVM 侧 `Class<T>` 收口（v37 服务注册面迁移）。
 *
 * commonMain 的 [ModServiceRegistry] 三个方法已改为 [KClass]（Kotlin/Native 没有 `java.lang.Class`）。
 * 本文件只在 jvmMain 提供同名扩展，让既有 JVM 源码里的 `Foo::class.java` 调用点**源码照旧可编**：
 * 实参 `Class<T>` 经 [Class.toKClass] 转成 [KClass<T>] 后转发到 commonMain 成员方法
 * （经 kotlin-stdlib 内部桥，不引入 kotlin-reflect）。
 *
 * 仅源码兼容，**不承诺二进制兼容**（mod 本就随内核每版重编）；新代码应直接写 `Foo::class`。
 * 跨包调用这些扩展时需 `import com.kotera.port.modapi.publish` / `find` / `owners`。
 */
fun <T : Any> ModServiceRegistry.publish(type: Class<T>, service: T, owner: String) {
    this.publish(type.toKClass(), service, owner)
}

/** 见 [publish]：`Class<T>` 入参的 JVM 源码收口，转发到 [ModServiceRegistry.find]。 */
fun <T : Any> ModServiceRegistry.find(type: Class<T>): T? = this.find(type.toKClass())

/** 见 [publish]：`Class<T>` 入参的 JVM 源码收口，转发到 [ModServiceRegistry.owners]。 */
fun <T : Any> ModServiceRegistry.owners(type: Class<T>): List<String> = this.owners(type.toKClass())

/**
 * `Class<T>` → [KClass<T>]：经 kotlin-stdlib 内部桥 [Reflection.getOrCreateKotlinClass]，
 * 不引入 kotlin-reflect。反射桥返回原始 `KClass`，这里集中做一次 unchecked 转换。
 */
@Suppress("UNCHECKED_CAST")
private fun <T : Any> Class<T>.toKClass(): KClass<T> =
    Reflection.getOrCreateKotlinClass(this) as KClass<T>
