package com.kotera.port.core.host

/**
 * `javaClass.simpleName` 的 common 等价（诊断文案专用）。
 *
 * common 的 `KClass.simpleName` 是 `String?`（匿名类 / 局部类可能没有），会污染所有拼接点；
 * 这里一次性收口成非空：优先 `simpleName`，其次 `qualifiedName`，都没有就给 `"anonymous"`。
 * JVM 上与被替换的 `javaClass.simpleName` 逐字一致（JVM 的 `KClass.simpleName` 只对匿名类为 null，
 * 而这些调用点本来就是异常类 / 语句节点一类具名类型）。
 *
 * 反射面（`ArgInterner.shapeOf`、`ArgSignatureCheck.fieldsOf`、`LiveSetCensus`）**不用**本函数：
 * 它们要的是 `Class<*>` 本身，判 C 档语义、留 jvmMain。
 */
internal fun Any.typeSimpleName(): String =
    this::class.simpleName ?: this::class.qualifiedName ?: "anonymous"
