package com.kotera.port.core.mod

/**
 * 资产覆盖的**能力矩阵**（ASSET-OWN-1 L5）：哪一族路径允许被 Mod 的 v2 `FILE` 侧车换掉。
 *
 * ## 为什么需要一张常量表
 *
 * `FILE` 的键是「相对 gameRoot 的路径」，它比 SPRITE/BGM 的**名字**键强得多 —— 强到可以指向
 * `erbc.v1/program.erbc`（产物）、`CSV/CFLAG.csv`（语义表）、`sav/`（存档）。这些一旦可换，
 * 不是「换张图」，而是绕过引擎校验：产物可换 = 任意代码，语义表可换 = 任意规则。
 * 所以能力面必须是一张**白名单常量表**，而不是「除了黑名单都能换」。
 *
 * 依据（契约 §2 能力边界表）：4.981 的 `resources` 是图片/立绘素材根，`sound` 是音频根；
 * 只有这两族是「玩家换掉也不会破坏语义」的。
 *
 * 未登记路径的处理：**忽略 + WARN**（不是整包拒载）—— 一条越界声明不该让同包合法覆盖失效，
 * 但也不能静默：WARN 进侧车装载日志，设置页的失败小节与上报端点都看得到。
 */
object AssetOverrideScope {

    /** 允许被覆盖的根段（相对 gameRoot 的第一段，大小写敏感 = 与 APK 条目名同口径）。 */
    val OVERRIDABLE_ROOTS: Set<String> = setOf("resources", "sound")

    /** 永远不可覆盖的路径（冗余的保护，防将来有人放宽 [OVERRIDABLE_ROOTS] 时把产物/存档带进来）。 */
    private val FORBIDDEN_ROOTS: Set<String> = setOf("CSV", "erbc.v1", "sav", "update", "mods", "plugins")

    /** 永远不可覆盖的单文件。 */
    private val FORBIDDEN_FILES: Set<String> = setOf("emuera.config")

    /**
     * 这条相对路径（`/` 分隔）允不允许被覆盖。
     *
     * 拒绝形态：空串、绝对路径、任一段是 `.`/`..`、空段、根段不在 [OVERRIDABLE_ROOTS]、
     * 撞 [FORBIDDEN_ROOTS] / [FORBIDDEN_FILES]。
     */
    fun allows(rel: String): Boolean {
        val path = rel.trim()
        val segments = path.split('/')
        return path.isNotEmpty() &&
            !path.startsWith("/") &&
            !path.contains('\\') &&
            path !in FORBIDDEN_FILES &&
            segments.none { it.isEmpty() || it == "." || it == ".." } &&
            segments.first() !in FORBIDDEN_ROOTS &&
            segments.first() in OVERRIDABLE_ROOTS
    }
}
