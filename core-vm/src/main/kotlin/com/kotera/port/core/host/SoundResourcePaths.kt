package com.kotera.port.core.host

import com.kotera.port.core.mod.EraA3AssetOverlay
import com.kotera.port.core.proc.defaultFileSystemPort
import com.kotera.port.spi.FileSystemPort

/**
 * `sound/` 资源名的解析（Windows 口径），PLAYSOUND / PLAYBGM / EXISTSOUND 共用同一个判定。
 *
 * ## 原版口径
 * 三条语句/函数都是同一句 `File.Exists(Path.GetFullPath(".\\sound\\" + name))`：
 * PLAYSOUND（spec: FunctionIdentifier.cs:2622-2628）、PLAYBGM（:2691-2696）、
 * EXISTSOUND（spec: FunctionMethodCreator.cs:8214-8218）。存在才建解码器
 * （Sound.cs:83-96 按扩展名选 reader），不存在直接静默返回。
 *
 * ## 为什么需要大小写回落
 * Windows 的 NTFS 默认大小写不敏感，`File.Exists("x.MP3")` 对磁盘上的 `x.mp3` 返回 true；
 * Android/Linux 的大小写敏感文件系统则返回 false。语料里两侧不一致是既成事实：
 * `ERB/TITLE.ERB:132` 的 `PLAYSOUND "bad-apple-audio.MP3"` 对应 `sound/bad-apple-audio.mp3`，
 * `ERB/口上・メッセージ関連/054 Patchouli [パチュリー]/小图书馆/M_KOJO_K54_2_事件系.ERB:200-231`
 * 引用的 `*.MP3` 对应 `sound/小图书馆` 下的同名小写文件。判定收到本函数一处，
 * 播放与 EXISTSOUND 不会分叉。
 *
 * ## 安全边界（与 com.kotera.port.platform.audio.FileSoundSourceResolver 同源）
 * `.` / `..` 先按 `Path.GetFullPath` 折叠；折叠后仍落在 [soundDir] 之内才解析，
 * 逃出根目录（`../secret.mp3`、根相对路径、盘符路径、NTFS 数据流的 `:`）一律判为不存在。
 *
 * ## 尾随点 / 空格（Win32 归一）
 * Win32 在**每个路径分量末尾**剥掉空格与点：`File.Exists(".\sound\x.mp3 ")` 命中的是磁盘上的
 * `x.mp3`（同理 `x.mp3.`）。Android/Linux 的文件系统按字面名匹配，直接照抄名字会漏掉这类调用。
 * 因此原名（精确 + 大小写回落）都落空后，再按 Win32 归一后的名字走一遍同样的两级查找 ——
 * **纯追加**：原名能命中的调用结果一字不变（语料实测零例尾随点/空格，见 `ERB` 目录里
 * PLAYSOUND 实参），只有原本漏判的那些变成命中。归一回空的分量（如 `...`）判为不存在：
 * 那在 Win32 上也不是一个正常文件名。
 *
 * ## K1 迁移口径
 * 公开签名一律 String 路径，盘上判定（isFile/list/exists）走 [FileSystemPort]；
 * 路径拼接用 `/`（Windows 侧 `java.io.File` 同样接受，等价旧 `File(parent, child)`）。
 * 仅在两个跨 lane 边界保留 FQN `java.io.File`（无 import 行）：fn/HostMethods 的 soundDir
 * 仍是 File 链（音频/P3 lane 待迁），以及 [EraA3AssetOverlay.AssetMap.resolveSafeFile]
 * （mod 面签名吃 File）。这两处桥待对应 lane 收口后删除。
 */
object SoundResourcePaths {

    /** 原版拼接的前缀 `.\sound\`（FunctionIdentifier.cs:2622、:2691）。 */
    const val SOUND_DIR_NAME: String = "sound"

    /**
     * 名字 → 存在的普通文件路径；不存在 / 越界 / 非法路径返回 null。
     *
     * 先按原名精确命中（一次 `isFile`，热路径不列目录），落空才逐段做大小写不敏感回落；
     * 再落空才用 Win32 归一后的名字（尾随点/空格已剥）重走一遍这两级。
     */
    fun resolve(
        soundDir: String,
        name: String,
        files: FileSystemPort = defaultFileSystemPort(),
    ): String? =
        normalize(name)?.let { segments ->
            lookup(soundDir, segments, files)
                ?: win32Trimmed(segments)?.let { win32 -> lookup(soundDir, win32, files) }
        }

    /** 一组段的两级查找：先精确命中（热路径不列目录），落空再逐段大小写不敏感回落。 */
    private fun lookup(root: String, segments: List<String>, files: FileSystemPort): String? =
        exactFile(root, segments, files) ?: caseInsensitiveFile(root, segments, files)

    /**
     * 兼容 `fn/HostMethods` 的 `soundDir` File 根（`BuiltinHost.soundDir` 仍是 `java.io.File?`，
     * 属音频/P3 lane 待迁链）。只做 File→String 适配；**待 `fn/HostMethods` 的 `soundDir` 链
     * 迁 String 后删除本重载**（类 KDoc 里的 mod 面 FQN 桥 `EraA3AssetOverlay.resolveSafeFile`
     * 同属待删边界，由对应 lane 收口）。
     */
    fun resolve(soundDir: java.io.File, name: String): String? =
        resolve(soundDir.toString(), name)

    /**
     * Win32 的分量归一：逐段剥掉**末尾**的空格与点（`"x.mp3 "` / `"x.mp3."` → `"x.mp3"`）。
     *
     * @return 与入参相同（没有可剥的字符）时返回 null —— 调用方据此不再重复查一遍；
     *   任一分量归一后为空（`"..."`、`" "`）同样返回 null（见类 KDoc）。
     */
    private fun win32Trimmed(segments: List<String>): List<String>? {
        var changed = false
        val out = ArrayList<String>(segments.size)
        for (segment in segments) {
            val trimmed = segment.trimEnd('.', ' ')
            if (trimmed.isEmpty()) return null
            if (trimmed != segment) changed = true
            out += trimmed
        }
        return if (changed) out else null
    }

    /** 原名逐段拼接后的文件；目录或不存在 = null（与 Windows `File.Exists` 同判）。 */
    private fun exactFile(root: String, segments: List<String>, files: FileSystemPort): String? {
        var current = root
        for (segment in segments) {
            current = joinPath(current, segment)
        }
        return if (files.isFile(current)) current else null
    }

    /**
     * 逐段大小写不敏感回落：每段先取同名子项，落空再在目录列表里找 `equals(ignoreCase)`
     * 的第一项。任何一段找不到 = null；末段必须是普通文件。
     */
    private fun caseInsensitiveFile(root: String, segments: List<String>, files: FileSystemPort): String? {
        var current = root
        for (segment in segments) {
            val direct = joinPath(current, segment)
            val listed = files.list(current).firstOrNull { it.equals(segment, ignoreCase = true) }
                ?: return null
            current = if (files.exists(direct)) direct else joinPath(current, listed)
        }
        return if (files.isFile(current)) current else null
    }

    /**
     * 名字 → 折叠后的相对段列表；`null` = 不可解析。
     *
     * 两种分隔符都当目录分隔符（Windows 原版的 `/` 与 `\` 都可用）；`.` 段丢弃；
     * `..` 段回退一级，回退越过根就整条判为不存在。绝对路径（`/x`、`\x`）、盘符（`C:`）
     * 与以分隔符结尾的名字（目录形态）直接拒绝 —— 原版是前缀拼接，不解释绝对路径，
     * `File.Exists` 对目录也返回 false。
     */
    private fun normalize(name: String): List<String>? {
        if (name.isEmpty() || name.contains('\u0000')) return null
        if (name.startsWith('/') || name.startsWith('\\')) return null
        if (name.endsWith('/') || name.endsWith('\\')) return null
        val segments = mutableListOf<String>()
        for (segment in name.split('/', '\\')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isEmpty()) return null else segments.removeAt(segments.lastIndex)
                else -> {
                    // Windows 保留字符 `:`（盘符或 NTFS 数据流）在语料名字里不会出现，按不可解析处理。
                    if (segment.contains(':')) return null
                    segments += segment
                }
            }
        }
        return segments.ifEmpty { null }
    }

    /** 以游戏根（`Program.ExeDir` 口径）为基准：根下的 `sound/`。 */
    fun resolveInGameRoot(
        gameRoot: String,
        name: String,
        files: FileSystemPort = defaultFileSystemPort(),
    ): String? = resolveInGameRoot(gameRoot, name, EraA3AssetOverlay.AssetMap.EMPTY, files)

    /**
     * 带覆盖表的游戏根解析口（ERA-A3 方案 B / 二期 B，BGM 真消费面）。
     *
     * 「先过侧车映射，再回落官方」：名字命中 BGM 映射且 mod 资源文件在场 ⇒ 返回 mod 文件路径；
     * 否则（无映射 / 目标缺失 / 坏档空表）落回既有 [resolve]，逐字等同改造前。
     * 映射目标相对 gameRoot（`mods/rt2/<pkg>.assets/<modName>`），与官方 `sound/` 同处一根，
     * 交给播放器的是同一形态的绝对路径，下游 `FileSoundSourceResolver` 的格式闸不感知来源差异。
     *
     * 生产装配点在 `FileSoundSourceResolver.forGameRoot`（`FileSoundSourceResolver.kt`）——
     * 该文件不在本波独占面，注入覆盖表属「需组长接线」；本口 + 上面的空表重载保证未接线时
     * 现有 BGM 解析逐字不变。
     *
     * fail-closed：映射目标必须通过 AssetMap 的单源安全闸（Target.resolveSafeFile：非符号链接、
     * 不逃出游戏根与包目录、不超字节上限），不通过即回落官方，不静默吞错也不崩。
     */
    fun resolveInGameRoot(
        gameRoot: String,
        name: String,
        assetOverlay: EraA3AssetOverlay.AssetMap,
        files: FileSystemPort = defaultFileSystemPort(),
    ): String? {
        // mod 面 resolveSafeFile 吃 java.io.File（mod/* 不在本 lane 独占面）；结果取路径字符串。
        val modFile = assetOverlay.sound(name)?.resolveSafeFile(java.io.File(gameRoot))
        return modFile?.toString() ?: resolve(joinPath(gameRoot, SOUND_DIR_NAME), name, files)
    }

    /** 纯字符串路径拼接：空 base 直接返回 segment；否则用 `/` 连接（Windows File 同样接受）。 */
    private fun joinPath(base: String, segment: String): String =
        when {
            base.isEmpty() -> segment
            base.endsWith('/') || base.endsWith('\\') -> base + segment
            else -> "$base/$segment"
        }
}
