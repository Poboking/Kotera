package com.kotera.port.core.mod

/**
 * 第三方代码包在包内 `manifest.json` 的 `permissions` 里**自述**的能力位（路 B S4「能力声明」面）。
 *
 * ## 只登记、不强制
 *
 * 本枚举只解决一件事：设置页能把「作者声明这个包会用到什么」显示给玩家。它**不参与任何装载
 * 判定**——声明缺失 = [DeclaredPermissions.EMPTY]（不是「非法」）；未知名字原样留在
 * [DeclaredPermissions.unknown] 里（不是「拒载理由」；前向兼容：新引擎才认识的名字在老引擎上
 * 只多一行未识别说明）；字段类型写错（数字 / 对象 / null）按「没声明」处理。因此下游**禁止**
 * 把它当闸用：不得据此拒载、降级、改装载结论或刷屏告警。
 *
 * ## 为什么不复用 mod-api 的 ModApiCapability
 *
 * 那个枚举是**准入协商位**：`EraMod.requiredCapabilities` 与真实接线集求差，差集非空就拒该
 * mod。把它当声明面，等于「作者多写一个字符」就「包装不上」，与只登记不强制相反；它还绑定
 * 引擎接线态，而作者编译包时的引擎未必是本机这一版。本枚举是**作者话术**，语义不同，共用
 * 一张表迟早漂移。
 *
 * ## 值域来源（不编造）
 *
 * 宿主侧 5 面取本应用 `app/src/main/AndroidManifest.xml` 的 `uses-permission` 实清单：
 * INTERNET（:12）/ ACCESS_NETWORK_STATE（:25）/ REQUEST_INSTALL_PACKAGES（:34）/
 * FOREGROUND_SERVICE（:45 与 :46 的 FOREGROUND_SERVICE_DATA_SYNC 合为一面）/ POST_NOTIFICATIONS（:47）。
 * 引擎侧 6 面取 mod-api 作者面里有真实接线的 API 家族：StorageApi（files）/ GameStateApi
 * （game-state）/ EntityApi（entity）/ RandomApi（random）/ AudioApi（audio）/ UiApi（ui-surface）。
 * 清单封闭 + 未知名字原样保留 = 既不膨大成一张与 mod-api 漂移的全量能力表，也不把新名字判成错误。
 *
 * 线上名 [wireName] 小写连字符形（与 `kotera-pack.json` 里 `compiledSurface` 这类键同风格）；
 * 解析时再做一次归一（大小写、下划线 → 连字符），见 [parseDeclared]。
 */
enum class ModPermission(
    /** manifest.json 里作者写的名字（小写连字符；解析时按此归一比对）。 */
    val wireName: String,
) {
    /** 联网（宿主 `android.permission.INTERNET`）：包里自己发 HTTP 请求。 */
    NETWORK("network"),

    /** 读网络状态（宿主 `ACCESS_NETWORK_STATE`）：先判断在线/离线再决定行为。 */
    NETWORK_STATE("network-state"),

    /** 发通知（宿主 `POST_NOTIFICATIONS`）。 */
    NOTIFICATIONS("notifications"),

    /** 前台服务（宿主 `FOREGROUND_SERVICE` 与 `FOREGROUND_SERVICE_DATA_SYNC` 同一面）：长任务驻留。 */
    FOREGROUND_SERVICE("foreground-service"),

    /** 触发安装（宿主 `REQUEST_INSTALL_PACKAGES`）：拉起 APK 安装器。 */
    INSTALL_PACKAGES("install-packages"),

    /** 读写宿主文件（mod-api 的 `StorageApi`）：包自己的存档 / 日志 / 清单。 */
    FILES("files"),

    /** 读写游戏状态（`GameStateApi`）：变量、存档面。 */
    GAME_STATE("game-state"),

    /** 角色实体（`EntityApi`）：新增 / 改动角色与关系。 */
    ENTITY("entity"),

    /** 随机数（`RandomApi`）：独立 SFMT19937 派生流，不与引擎主 RNG 共流。 */
    RANDOM("random"),

    /** 音频（`AudioApi`）：播放 / 注册音效与 BGM。 */
    AUDIO("audio"),

    /** 界面接管（`UiApi`）：屏面 / 面板级 UI 侵入。 */
    UI_SURFACE("ui-surface"),
    ;

    companion object {
        /** 一次声明最多登记多少条（防作者把整段日志贴进 permissions，把设置页那行撑爆）。 */
        const val MAX_DECLARED: Int = 64

        /** 单个名字最多保留多少字符；超出截成「前 63 字 + …」，原文前缀仍可辨认。 */
        const val MAX_TOKEN_CHARS: Int = 64

        /** 分隔符：空白 / 逗号 / 分号（对齐 `requires` 那种「数组或空格分隔」的宽松写法）。 */
        private val SEPARATORS: Regex = Regex("[\\s,;]+")

        private val byWire: Map<String, ModPermission> = entries.associateBy { it.wireName }

        /** 线上名归一：去空白、转小写、下划线当连字符（`NETWORK_STATE` 与 `network-state` 等价）。 */
        fun normalize(wireName: String): String = wireName.trim().lowercase().replace('_', '-')

        /** 归一后的线上名 → 枚举；未知返回 null（**不是错误**，由调用方留原文）。 */
        fun ofWire(wireName: String): ModPermission? = byWire[normalize(wireName)]

        /**
         * 解析一份声明：数组的每一项可以是单个名字，也可以是空白 / 逗号 / 分号分隔的整串
         * （两种写法在作者工具里都出现过，见 [ModPermission] 的线上名说明）。
         *
         * 纪律（全部是「不拒载」）：不抛异常、不因未知名字报错、不因超限报错。已知名字按声明
         * 顺序去重进 [DeclaredPermissions.known]，未知名字去重后**原样**进
         * [DeclaredPermissions.unknown]（保留作者写法，大小写不强行改），空项丢弃。非 String 的
         * JSON 节点由调用方先滤掉（本函数只吃字符串）。
         */
        fun parseDeclared(entries: List<String>): DeclaredPermissions {
            val known = LinkedHashSet<ModPermission>()
            val unknown = LinkedHashSet<String>()
            val seen = HashSet<String>()
            var total = 0
            // 先摊平成名字清单（数组项本身也可能是分隔串），再单层遍历：两层 for + if 会触发
            // detekt 的 NestedBlockDepth，摊平后判定顺序与逐个 raw 展开完全一致。
            val tokens = entries.flatMap { raw -> raw.split(SEPARATORS).map { it.trim() } }
            for (token in tokens) {
                val kept = clampToken(token)
                val key = normalize(kept)
                // 只有「还有名额 + 归一后非空 + 本份声明里没见过」才登记；
                // 超限 / 重复 / 空项一律静默跳过（不抛、不报错 = 不拒载）。
                val fresh = total < MAX_DECLARED && key.isNotEmpty() && seen.add(key)
                if (fresh) {
                    total++
                    val hit = byWire[key]
                    if (hit != null) known.add(hit) else unknown.add(kept)
                }
            }
            return DeclaredPermissions(known.toList(), unknown.toList())
        }

        /** 单个名字的超长截断：保留可辨认前缀 + 省略号，长度封顶 [MAX_TOKEN_CHARS]。 */
        private fun clampToken(token: String): String =
            if (token.length > MAX_TOKEN_CHARS) token.take(MAX_TOKEN_CHARS - 1) + "\u2026" else token
    }
}

/**
 * 一个包自述的能力声明解析结果（[ModPermission.parseDeclared]）。
 *
 * [known] = 认得的能力位（按声明顺序去重）；[unknown] = 认不得的名字原文（按声明顺序去重，
 * 多为「作者用了比本机引擎更新的名字」——只展示、不拒载）。两者都空 = 未声明（[isEmpty]）；
 * 「读不到元数据」是另一回事，由调用方用 null 表达，不许与未声明混为一谈。
 */
data class DeclaredPermissions(
    /** 认得的能力位（声明顺序去重）。 */
    val known: List<ModPermission> = emptyList(),
    /** 认不得的名字原文（声明顺序去重；只展示，不参与任何判定）。 */
    val unknown: List<String> = emptyList(),
) {
    /** 未声明（两条列表都空）。 */
    val isEmpty: Boolean get() = known.isEmpty() && unknown.isEmpty()

    companion object {
        /** 未声明（缺字段 / 空数组 / 类型写错 / 空串）。 */
        val EMPTY: DeclaredPermissions = DeclaredPermissions()
    }
}
