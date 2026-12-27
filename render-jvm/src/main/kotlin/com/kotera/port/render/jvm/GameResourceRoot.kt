package com.kotera.port.render.jvm

import java.nio.file.Files
import java.nio.file.Path

/**
 * 桌面/预览的图片资源根解析（素材分仓布局）。
 *
 * 语料的物理布局：`<gameRoot>/resources` 只是同步链落的**镜像位**（可为空目录），
 * 真实素材在分仓 `kotera-resources`（游戏根 `resources.lock` 的 `path_hint` 指明，
 * 例：`"path_hint":"../kotera-resources"`）。`ResourceContents.load` 只扫一个资源根 ——
 * 传了空镜像根时 sprite 表一条都不登记，`<img>` 按原版单出口（`ConsoleImagePart.cs:60-65`）
 * 退化成 AltText 文本。
 *
 * 解析顺序（[resolve]）：
 * 1. 环境变量 `KOTERA_RESOURCES_DIR`（与资源同步脚本 `tools/sync_resources.py` 同优先级，显式覆盖）；
 * 2. `<gameRoot>/resources` 存在且至少有一个直接子项；
 * 3. `resources.lock` 的 `path_hint` 按游戏根解析（支持相对与绝对路径）；
 * 4. 本机开发树里语料根嵌在项目目录下、镜像目录在项目父级（`<project>/../kotera-resources`）时，
 *    从游戏根逐级向上找与 `path_hint` 末段同名的目录（最多 [MAX_ANCESTOR_DEPTH] 级）。
 *
 * 本对象只负责「哪个目录才是当前生效的资源根」，不扫表、不解码、不改图；全部候选落空时
 * 返回 `<gameRoot>/resources`（真无资源，按原版空表语义走 AltText）。
 */
internal object GameResourceRoot {

    const val RESOURCES_DIR = "resources"
    const val LOCK_FILE = "resources.lock"

    /** 与 `tools/sync_resources.py` 的 `KOTERA_RESOURCES_DIR` 同名同义。 */
    const val ENV_RESOURCES_DIR = "KOTERA_RESOURCES_DIR"

    /** 向上找镜像目录的层数上限（开发树：语料根 → 项目根 → 盘符根，正常命中在 2 级内）。 */
    private const val MAX_ANCESTOR_DEPTH = 6

    /** 只取锁文件的 `"path_hint":"..."` 字段；锁文件其余字段不关心，不做完整 JSON 解析。 */
    private val PATH_HINT = Regex("\"path_hint\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])+)\"")

    /** 解析生效资源根；永不抛异常（坏锁文件/坏路径按「没有该候选」处理）。 */
    fun resolve(gameRoot: Path): Path {
        val local = gameRoot.resolve(RESOURCES_DIR)
        return envResources()
            ?: local.takeIf { hasEntries(it) }
            ?: readPathHint(gameRoot)?.let { hint -> hintResolved(gameRoot, hint) }
            ?: local
    }

    /** 按锁文件提示先直查 `gameRoot` 相对/绝对路径，落空再逐级向上找同名镜像目录。 */
    private fun hintResolved(gameRoot: Path, hint: String): Path? {
        val direct = runCatching { gameRoot.resolve(hint).normalize() }.getOrNull()
        if (direct != null && hasEntries(direct)) return direct
        val leaf = runCatching { Path.of(hint).fileName?.toString() }.getOrNull().orEmpty()
        return if (leaf.isEmpty()) null else findAncestorMirror(gameRoot, leaf)
    }

    /** 环境变量显式指定的资源根（须存在且非空，否则当没设）。 */
    private fun envResources(): Path? {
        val raw = System.getenv(ENV_RESOURCES_DIR)?.trim().orEmpty()
        return if (raw.isEmpty()) {
            null
        } else {
            runCatching { Path.of(raw) }.getOrNull()?.takeIf { hasEntries(it) }
        }
    }

    /** 从游戏根的上级逐级向上找 `<ancestor>/<leaf>`（镜像目录约定名，如 `kotera-resources`）。 */
    private fun findAncestorMirror(gameRoot: Path, leaf: String): Path? {
        var cursor: Path? = runCatching { gameRoot.toAbsolutePath().normalize().parent }.getOrNull()
        var depth = 0
        while (cursor != null && depth < MAX_ANCESTOR_DEPTH) {
            val candidate = cursor.resolve(leaf)
            if (hasEntries(candidate)) return candidate
            cursor = cursor.parent
            depth++
        }
        return null
    }

    /** 有效资源根的判据：是目录且至少有一个直接子项（空镜像是本次缺陷的字面现场）。 */
    private fun hasEntries(dir: Path): Boolean =
        Files.isDirectory(dir) &&
            runCatching { Files.list(dir).use { it.findAny().isPresent } }.getOrDefault(false)

    private fun readPathHint(gameRoot: Path): String? {
        val lock = gameRoot.resolve(LOCK_FILE)
        val text = if (Files.isRegularFile(lock)) runCatching { Files.readString(lock) }.getOrNull() else null
        val raw = text?.let { PATH_HINT.find(it)?.groupValues?.getOrNull(1)?.trim() }.orEmpty()
        // JSON 字符串里转义的 `\/` / `\\` 还原成路径分隔符写法。
        return if (raw.isEmpty()) null else raw.replace("\\/", "/").replace("\\\\", "\\")
    }
}
