package com.kotera.port.spi

/**
 * 端口层 IO 异常（CONTRACT-KMP-IOS-2 §2.1，§2.5 E1 正式修订）。
 *
 * [kind] 是**错误分类**（[PortIoKind]），供调用方按「缺失 / 权限 / 已存在 / 其它」分流处置；
 * 它**不是消息的一部分**——[message] 仍只承载人类可读描述，不要把 kind 拼进 message 文本。
 *
 * 主构造器把 [kind] 放在 [message] 之后、[cause] 之前并给默认值 [PortIoKind.OTHER]，
 * 使既有 `PortIoException(message, cause)` 调用点经下方次级构造器零改动编译；
 * 需要带分类的新调用点走主构造器 `PortIoException(message, kind, cause)`。
 */
class PortIoException(
    message: String,
    val kind: PortIoKind = PortIoKind.OTHER,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {

    /** 兼容既有 `(message, cause)` 调用点：分类默认 [PortIoKind.OTHER]。 */
    constructor(message: String, cause: Throwable?) : this(message, PortIoKind.OTHER, cause)
}

/**
 * 端口 IO 错误分类（CONTRACT-KMP-IOS-2 §2.5 E1）。
 *
 * 由 JVM 实现按底层异常类型映射：`NoSuchFileException`→[MISSING]、
 * `AccessDeniedException`→[DENIED]、`FileAlreadyExistsException`→[EXISTS]、其余→[OTHER]。
 */
enum class PortIoKind {
    /** 目标文件 / 路径不存在（底层 `NoSuchFileException`）。 */
    MISSING,

    /** 权限不足或被占用拒绝（底层 `AccessDeniedException`）。 */
    DENIED,

    /** 目标已存在且操作要求不覆盖（底层 `FileAlreadyExistsException`）。 */
    EXISTS,

    /** 其余 IO 错误（未细分的 `FileSystemException` / `IOException` 等）。 */
    OTHER,

    /** 字符编码/解码失败（严格模式遇到坏字节、不可映射字符或孤立代理对）。 */
    INVALID_ENCODING,
}
