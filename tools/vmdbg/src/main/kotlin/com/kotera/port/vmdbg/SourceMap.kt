package com.kotera.port.vmdbg

/**
 * `srcmap` 的类型面**只剩别名**：实现已整体提升到 `com.kotera.port.core.debug`
 * （DEBUG-API v1 第 4 项：CLI 与宿主/Kojo 共用同一份纯函数层，不再各写一套）。
 *
 * 这里保留同名别名，是为了让 vmdbg 的既有调用点（`SourceMap.of(...)`、`PositionKind.FILE_LINE`
 * …）与输出逐字节不变 —— 行为、字段、退出码全部由 core 那份决定，本文件不含任何逻辑。
 */
typealias SourceMap = com.kotera.port.core.debug.SourceMap

typealias SourceLocation = com.kotera.port.core.debug.SourceLocation

typealias ParsedPosition = com.kotera.port.core.debug.ParsedPosition

typealias PositionKind = com.kotera.port.core.debug.PositionKind

typealias FuncSummary = com.kotera.port.core.debug.FuncSummary

typealias AuditReport = com.kotera.port.core.debug.AuditReport
