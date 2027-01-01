package com.kotera.port.core.mod

import com.kotera.port.core.host.fastUpperResourceName

/**
 * 覆盖优先级的**语义冻结 + 聚合读面**（ERA-A3 方案 B / 二期 A+B）。
 *
 * ## 选位理由
 *
 * 与 [ModDx3AssetMap] 同包（`:core-vm` 的 `core.mod`）：三处消费面（CSV 资源表 / BGM 路径 /
 * mod 资源存储）都在 core-vm，聚合结果必须是 core 类型，app 侧只负责把链接序作为入参喂进来，
 * 不在这里写任何装配逻辑（GameHost / ModRuntimeAssembly 是禁触面）。
 *
 * ## 一、逐包侧车（不是全局单表）
 *
 * 声明落在**每包自己的** `mods/rt2/<packageId>.assetmap`（[ModDx3AssetMap]），不建一张跨包全局表：
 * - 作者声明局部化，导入期可按包独立校验，坏一包不影响其它包（fail-closed 的粒度）；
 * - 卸载/替换按包原子生效（全局表要在每次装卸时全量重写，且与「按包落盘」的既有合同冲突）；
 * - 跨包冲突不在写入期裁决，留到读取期按链接序定胜者（见二），避免两张表互写。
 *
 * ## 二、LinkOrder 定胜者：后者胜（last-wins）
 *
 * 聚合按**链接序**遍历，同官方名后到的包覆盖先到的包。与既有语义逐字同源：
 * `ModuleLinkOrder.kt:38-39` 冻结「链接序在 last-wins 语义下后者胜：列表靠前 = 先链接 =
 * 覆盖优先级更低」，本聚合不得另立一套「配置靠前优先」。链接序本身由 `ModuleLinkOrder.plan`
 * 按依赖约束 / 显式排序配置 / packageId 规范序产出（`ModuleLinkOrder.kt:92-98`），
 * **文件扫描序与目录枚举序不参与**（`:70-72`）。
 *
 * ## 三、与官方素材包的优先级：mod 覆盖 > 官方素材包 > 内置
 *
 * 组长建议裁决（待正式裁定，先按此冻结语义实现）：
 * - 消费面查到映射 ⇒ 取 mod 资源路径（`mods/rt2/<pkg>.assets/<modName>`）；
 * - 查不到映射 ⇒ 走**原样**既有路径，官方素材包重导覆盖同名文件的既有行为逐字不变
 *   （`ResourcePackStore.install` 报告 `overwrittenFiles`，见 RECON §1.1）；内置是最底层兜底。
 * 即映射只做「前置一层覆盖查询」，绝不改动官方/内置两条既有消费链。
 *
 * ## 四、fail-closed
 *
 * 坏侧车（[ModDx3AssetMap.Sidecar.ok] = false）整包**跳过、不采信**，该包声明的覆盖全部不生效，
 * 消费面回落既有官方行为；不静默吞错（读侧车时已由 [ModDx3AssetMap.read] 经 logSink 留 WARN），
 * 也不崩。坏侧车不会被部分采信成「只覆盖一半」。
 */
object EraA3AssetOverlay {

    /** 一条覆盖解析结果：胜出包 + 该包资源名；[resourcePath] 是相对 gameRoot 的盘上路径。 */
    class Target(val packageId: String, val modName: String) {
        /** 消费面据此读字节：与 [ModResourceStore.ASSET_DIR_SUFFIX] 同源拼接。 */
        val resourcePath: String
            get() = RT2_PREFIX + packageId + ModResourceStore.ASSET_DIR_SUFFIX + "/" + modName

        /**
         * 安全解析口（消费面唯一入口）：交给 resolveSafePackageAsset 全闸判定 ——
         * 包名/资源名形态、包目录与目标本身非符号链接、canonical 不逃出游戏根与包目录、
         * 目标存在且不超字节上限。任一失败返回 null，消费面据此回落官方素材。
         *
         * 改造前消费面各自拼 resourcePath 再判 isFile，可被符号链接指到根外、也可绕开
         * 单件字节上限；闸只此一处，新增消费面必须走本口（不许再拼 resourcePath 直接读盘）。
         */
        fun resolveSafeFile(
            gameRoot: String,
            maxFileBytes: Long = ModResourceStore.MAX_OVERRIDE_ASSET_BYTES,
            logSink: (String) -> Unit = {},
        ): String? = resolveSafePackageAsset(gameRoot, packageId, modName, maxFileBytes, logSink)

        /**
         * 过渡重载：core-vm 兄弟文件（SoundResourcePaths/BootHosts）迁移期仍传 [java.io.File]；
         * 主面为 String（K1-PD）。FQN 仅作过渡签名，不占 `import java.*` 计数。
         */
        fun resolveSafeFile(
            gameRoot: java.io.File,
            maxFileBytes: Long = ModResourceStore.MAX_OVERRIDE_ASSET_BYTES,
            logSink: (String) -> Unit = {},
        ): java.io.File? = resolveSafePackageAsset(gameRoot, packageId, modName, maxFileBytes, logSink)
    }

    /**
     * 聚合后的只读查表。[EMPTY] = 无覆盖（映射关掉的反向证明锚：传它就该拿到旧资源名）。
     *
     * 类名取 AssetMap（不叫 Map）：与 kotlin.collections.Map 同名会让本文件内的
     * `Map<String, Target>` 参数类型被解析成这个嵌套类、触发「No type arguments expected」。
     */
    class AssetMap internal constructor(
        private val sprites: Map<String, Target>,
        private val bgmExact: Map<String, Target>,
        private val bgmFolded: Map<String, Target>,
        private val files: Map<String, Target>,
        private val filesFolded: Map<String, Target>,
    ) {
        /**
         * CSV 资源名 → 覆盖目标；名字先按 `ResourceContents.parseRow` 的口径大写再查
         * （`tokens[0].trim().uppercase()`，见 `ResourceContents.kt:215`）。
         */
        fun sprite(officialName: String): Target? =
            if (sprites.isEmpty()) null else sprites[fastUpperResourceName(officialName)]

        /** 无任何 sprite 覆盖（CSV 资源表缓存可用判据）。 */
        fun hasNoSpriteOverrides(): Boolean = sprites.isEmpty()

        /**
         * BGM 相对名 → 覆盖目标。先精确命中，再按大小写不敏感回落 —— 与
         * `SoundResourcePaths.resolve` 的两级查找（`:47-48`）同形，避免侧车写了 `x.mp3`、
         * 语料调用 `X.MP3` 时漏覆盖。
         */
        fun sound(name: String): Target? = bgmExact[name] ?: bgmFolded[name.lowercase()]

        /**
         * 相对 gameRoot 的**路径** → 覆盖目标（v2 `FILE`）。精确命中优先，再看大小写不敏感
         * 回落的同形（语料里的 `src` 大小写与实际文件名不一致是常态，尤其从 PC 语料搬来的
         * 资源）；两条通道（VM 读字节 / 绘制解码）都**只**经本口，禁各自拼路径再判 isFile。
         *
         * 路径口径与 [GraphicsMethods.contentDirPath] 一致：`/` 分隔、去首尾空白、不含 `..`
         * 路径段（文件名内部允许连续点，如 `a..b.png`；F-K-05 前的 `contains("..")` 子串粗判
         * 会误杀这类合法文件名）。
         */
        fun file(path: String): Target? {
            val key = path.trim()
            // 段级判定：只拒空串、前导 `/`、反斜杠、空段与精确等于 `.`/`..` 的段（与
            // [AssetOverrideScope.allows] / ModResourceStore 名字闸同口径）；map 查找本身
            // 不触盘，命中后的安全解析仍由 [Target.resolveSafeFile] 兜底。
            if (key.isEmpty() || key.startsWith('/') || key.contains('\\') ||
                key.split('/').any { it.isEmpty() || it == "." || it == ".." }
            ) {
                return null
            }
            return files[key] ?: filesFolded[key.lowercase()]
        }

        companion object {
            /** 空表：映射关掉；传它时消费面行为逐字等同改造前。 */
            val EMPTY: AssetMap =
                AssetMap(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())
        }
    }

    /**
     * 按链接序聚合逐包侧车；[read] 注入读侧车纯函数（生产 = [ModDx3AssetMap.read] 绑定 rt2Dir，
     * 单测 = 内存表），便于 core 侧不碰 IO 也能钉死优先级语义。
     */
    fun collect(
        packageIdsInLinkOrder: List<String>,
        read: (String) -> ModDx3AssetMap.Sidecar,
    ): AssetMap {
        val sprites = HashMap<String, Target>()
        val bgmExact = HashMap<String, Target>()
        val bgmFolded = HashMap<String, Target>()
        val files = HashMap<String, Target>()
        val filesFolded = HashMap<String, Target>()
        for (packageId in packageIdsInLinkOrder) {
            val sidecar = read(packageId)
            // fail-closed：坏档整包跳过（read 已留 WARN），不部分采信。
            if (!sidecar.ok) continue
            for (entry in sidecar.entries) {
                addEntry(packageId, entry, sprites, bgmExact, bgmFolded, files, filesFolded, null)
            }
        }
        return AssetMap(sprites, bgmExact, bgmFolded, files, filesFolded)
    }

    /**
     * 生产入口：绑定 mods/rt2/ 目录读全部包侧车，并逐条过单源安全闸。
     *
     * 与上面的注入式重载的差别只在安全闸：注入式口是纯聚合语义（单测钉优先级用），
     * 本口是盘上真消费路径，必须拒绝符号链接逃逸 / 超限 / 形态非法的条目。
     * gameRoot 由 rt2Dir 反推（rt2Dir 必须是 gameRoot 下的 mods/rt2）；推不出即整表
     * fail-closed 返回 EMPTY（宁可不覆盖，也不把不可判定的路径塞给消费面）。
     */
    fun collect(
        rt2Dir: String,
        packageIdsInLinkOrder: List<String>,
        logSink: (String) -> Unit = {},
    ): AssetMap {
        val gameRoot = gameRootOfRt2(rt2Dir)
        if (gameRoot == null) {
            logSink(
                "[assetmap][WARN] 覆盖聚合目录 [" + rt2Dir + "] 不在 mods/rt2 布局下" +
                    "（推不出 gameRoot）—— 覆盖表整体 fail-closed，全部回落官方",
            )
            return AssetMap.EMPTY
        }
        val sprites = HashMap<String, Target>()
        val bgmExact = HashMap<String, Target>()
        val bgmFolded = HashMap<String, Target>()
        val files = HashMap<String, Target>()
        val filesFolded = HashMap<String, Target>()
        for (packageId in packageIdsInLinkOrder) {
            val sidecar = ModDx3AssetMap.read(rt2Dir, packageId, logSink)
            if (!sidecar.ok) continue
            for (entry in sidecar.entries) {
                // 不安全条目丢弃（闸内已 WARN 留痕），不部分采信、不抛。
                if (resolveSafePackageAsset(gameRoot, packageId, entry.modName, logSink = logSink) == null) {
                    continue
                }
                addEntry(packageId, entry, sprites, bgmExact, bgmFolded, files, filesFolded, logSink)
            }
        }
        return AssetMap(sprites, bgmExact, bgmFolded, files, filesFolded)
    }

    /**
     * 过渡重载：app/core-vm 调用方迁移期仍传 [java.io.File]；主面为 String 路径（K1-PD）。
     * FQN 仅作过渡签名，不占 `import java.*` 计数。
     */
    fun collect(
        rt2Dir: java.io.File,
        packageIdsInLinkOrder: List<String>,
        logSink: (String) -> Unit = {},
    ): AssetMap = collect(rt2Dir.path, packageIdsInLinkOrder, logSink)

    /**
     * 单条映射落表：两处聚合口共用的语义（先到先落，后到胜）。
     *
     * `FILE` 额外过**能力矩阵** [AssetOverrideScope]：未登记路径**忽略 + WARN**（不整包拒载，
     * 也不静默）—— 一条越界声明不该让同包合法覆盖失效，但必须让设置页与上报端点看得到。
     */
    private fun addEntry(
        packageId: String,
        entry: ModDx3AssetMap.Entry,
        sprites: MutableMap<String, Target>,
        bgmExact: MutableMap<String, Target>,
        bgmFolded: MutableMap<String, Target>,
        files: MutableMap<String, Target>,
        filesFolded: MutableMap<String, Target>,
        warn: ((String) -> Unit)?,
    ) {
        val target = Target(packageId, entry.modName)
        when (entry.kind) {
            ModDx3AssetMap.Kind.SPRITE -> sprites[entry.officialName.uppercase()] = target
            ModDx3AssetMap.Kind.BGM -> {
                bgmExact[entry.officialName] = target
                bgmFolded[entry.officialName.lowercase()] = target
            }
            ModDx3AssetMap.Kind.FILE -> {
                if (!AssetOverrideScope.allows(entry.officialName)) {
                    warn?.invoke(
                        "[assetmap][WARN] 包 [$packageId] 声明了不可覆盖的路径" +
                            " [${entry.officialName}]（能力矩阵只放 resources/ 与 sound/）—— 已忽略",
                    )
                    return
                }
                files[entry.officialName] = target
                filesFolded[entry.officialName.lowercase()] = target
            }
        }
    }

    /** 从 mods/rt2 布局反推 gameRoot；布局不符返回 null（聚合整体 fail-closed）。 */
    private fun gameRootOfRt2(rt2Dir: String): String? {
        val parent = java.io.File(rt2Dir).absoluteFile.parentFile
        return if (parent != null && parent.name.equals("mods", ignoreCase = true)) {
            parent.parentFile?.path
        } else {
            null
        }
    }

    private const val RT2_PREFIX = "mods/rt2/"
}
