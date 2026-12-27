package com.kotera.port.core.config

import com.kotera.port.core.proc.defaultFileSystemPort
import com.kotera.port.spi.FileSystemPort

/**
 * 原版 `setting.json`（`JSONConfigData`）里本引擎**有消费点**的开关。
 *
 * 原版把这几项放在 `<gameRoot>/setting.json` 而不是 `emuera.config`：`JSONConfigData.cs:13`
 * 的 `UseScopedVariableInstruction` 由 `FunctionIdentifier.cs:4123-4127` 决定 VARI/VARS
 * 是否注册进指令表、由 `IdentifierDictionary.cs:624` 决定关闭时的 CanNotUseVAR 报错；
 * `JSONConfig.Load` 在启动期读盘，缺文件/缺键都取 C# `bool` 缺省 false。
 *
 * 移植侧必须同样按**每个游戏自己的** setting.json 取值：kotera 4.980 是 false（语料零
 * VARI/VARS），eraFL 是 true（`EQUIP_MENU.ERB` 一族大量用 VARI/VARS）。把任一侧写死
 * 都会让另一边在运行期抛/误拒 —— 这是兼容层要拆掉的引擎耦合。
 *
 * ## 原版「怎么活」的取证（2026-12-10，eraFL 首事件冒烟阻断的定性）
 *
 * **不是**默认值差异，**也不是**玩家必须去设置里手开：
 *
 * - 3 棵 C# 参考树（`emuera-cs/.../JSONConfigData.cs:13`、`emuera-em/.../JSONConfigData.cs:14`、
 *   `emuera-skia-4.981/.../JSONConfigData.cs:15`）都是 `public bool UseScopedVariableInstruction
 *   { get; set; }` —— **无初值** ⇒ CLR 缺省 false；同一文件同形的 `UseNewRandom`/
 *   `UseButtonFocusBackgroundColor` 亦无初值。
 * - `Emuera1824+v24`（`src1824/.../Function/FunctionIdentifier.cs`）**零 `UseScopedVariableInstruction`**
 *   命中，也没有 VARI/VARS 的注册项 ⇒ 该引擎族根本没有这条指令，开关与它无关。
 * - `emuera-skia-4.981/.../JSON/JSONConfig.cs` 的 `Load()`：文件**不存在**时先
 *   `JsonSerializer.Serialize(new JSONConfigData())` 写出一份**全缺省（=false）**的
 *   setting.json 再读回；`Save()` 由设置对话框（`ConfigDialog.cs:1087` 的 `_useVAR`）回写。
 * - eraFL 发行包**自带** `setting.json`：`{"UseButtonFocusBackgroundColor":false,
 *   "UseNewRandom":false,"UseScopedVariableInstruction":true}`（`C:\game\eraFL\setting.json`，
 *   96 B，随包文件之一）。PC 上「能玩」= 这份语料自带的数据文件把开关打开了，
 *   既不是引擎默认，也不是玩家操作。
 * - 语料侧实形：`ERB/SYSTEM/UPDATE.ERB:42` `VARI CSV_NO`、`:50` `VARI ITER_I`；
 *   全语料 191 个文件 1450 处（本仓扫描，另 eraSQC/eraAkumaMaid 各 9 处且全在
 *   `SYSTEM_DEBUG.ERB` 的 `@DEBUG_FLAG` 降级切片里，编不进产物）。
 *
 * 结论：**开关的值是语料自带数据**。移植侧只要**按同一个文件取值**就与原版逐字同解；
 * 读不到该文件时不得静默按 false 处理 —— 见 [ScopedVariableSwitch] 的语料自适应兜底。
 *
 * 解析只认本类声明的布尔键，其余键与未知内容原样忽略（原版 System.Text.Json 容忍
 * 未知字段）；文件缺失、读失败、非法 JSON 一律回落缺省，不阻断游戏启动。
 */
data class JsonSetting(
    /** `UseScopedVariableInstruction`。spec: JSONConfigData.cs:13 + FunctionIdentifier.cs:4123-4127 */
    val useScopedVariableInstruction: Boolean = false,
    /**
     * 该键是否**在文件里显式出现过**（缺文件、缺键、坏 JSON 一律 false）。
     *
     * 为什么要与值分开记：原版把「没写 ⇒ false」与「写了 false」当同一件事（C# 缺省即 false），
     * 但移植侧两者**证据强度不同** —— 前者是「语料作者没表态」，后者是「语料作者表态关掉」。
     * Android 出包链当前不随包 `setting.json`（`BundledAssets.kt` 的 `stagedConfigFiles`
     * 只有 emuera.config/default.config/fixed.config），eraFL 这类「靠自带 setting.json 打开」
     * 的游戏因此在包里读不到键；把它当成「作者关掉」就会重现 2026-12-10 的首事件阻断
     * （UPDATE 行42 `VARI CSV_NO` → 回合中止）。消费点见 [ScopedVariableSwitch]。
     */
    val useScopedVariableInstructionDeclared: Boolean = false,
) {
    companion object {
        /** `setting.json` 内的键名 → 字段；只收有消费点的键。 */
        private val BOOL_KEYS: Map<String, (JsonSetting, Boolean) -> JsonSetting> = mapOf(
            "UseScopedVariableInstruction" to { s, v ->
                s.copy(useScopedVariableInstruction = v, useScopedVariableInstructionDeclared = true)
            },
        )

        /** 逐键正则（`"Key" : true|false`，大小写不敏感、允许任意空白）。 */
        private val KEY_PATTERNS: Map<String, Regex> = BOOL_KEYS.keys.associateWith { key ->
            Regex("\"${Regex.escape(key)}\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE)
        }

        fun parse(text: String): JsonSetting {
            var out = JsonSetting()
            for ((key, pattern) in KEY_PATTERNS) {
                val m = pattern.find(text) ?: continue
                val value = m.groupValues[1].equals("true", ignoreCase = true)
                out = BOOL_KEYS.getValue(key)(out, value)
            }
            return out
        }

        fun loadFile(
            path: String,
            files: FileSystemPort = defaultFileSystemPort(),
        ): JsonSetting {
            // 读字节走 FileSystemPort；UTF-8 严格解码（REPORT），非法字节/读失败一律回落缺省
            // （setting.json 原版就是 System.Text.Json 容忍缺文件/坏文件）。
            val bytes = if (files.isFile(path)) {
                runCatching { files.readBytes(path) }.getOrNull()
            } else {
                null
            }
            val text = bytes?.let {
                runCatching {
                    java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                        .decode(java.nio.ByteBuffer.wrap(it))
                        .toString()
                }.getOrNull()
            }
            return if (text == null) JsonSetting() else parse(text)
        }

        /** `<gameRoot>/setting.json`（原版 `Program.ExeDir + "setting.json"`）。 */
        fun loadGameDir(
            gameRoot: String,
            files: FileSystemPort = defaultFileSystemPort(),
        ): JsonSetting {
            val target = files.resolve(gameRoot, FILE_NAME) ?: return JsonSetting()
            return loadFile(target, files)
        }

        /** 过渡重载：GameSession 等仍传 java.nio.file.Path；跨模块调用方迁 String 后删除。 */
        fun loadFile(path: java.nio.file.Path): JsonSetting = loadFile(path.toString())

        /** 过渡重载：GameSession 等仍传 java.nio.file.Path；跨模块调用方迁 String 后删除。 */
        fun loadGameDir(gameRoot: java.nio.file.Path): JsonSetting = loadGameDir(gameRoot.toString())

        const val FILE_NAME: String = "setting.json"
    }
}
