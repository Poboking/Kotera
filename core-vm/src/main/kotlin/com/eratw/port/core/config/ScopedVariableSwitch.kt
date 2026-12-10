package com.eratw.port.core.config

import com.eratw.port.core.code.Program

/**
 * VARI/VARS 语句在**产物里**的存在性探测（[ScopedVariableSwitch] 的语料侧判据）。
 *
 * 走 [Program.scanStatementHeaders]：只读语句记录头的代码名与源行号，**不物化语句**
 * （成本与理由见该方法 KDoc 的实测：全量 1,716,636 条记录一趟 cold 196–214 ms / hot 131–136 ms）。
 * 同一个原语已经是装载期命令面审计（`core/proc/CompatCommandAudit`）的取数口。
 *
 * 只认 `VARI` / `VARS` 两条**指令**：`#DIMS VARS` 这类预处理行在产物里是
 * `__NULL__`（`Statement.kt` 的 SharpStmt），不会命中 —— 这条区分是必需的，
 * eraSQC / eraAkumaMaid 的 `VARS = CFLAG` 一族虽与内建命令同名，但整切片已在编译期
 * 按 `parse-allowlist.tsv` 降级成 THROW 桩（见 `ports/erasqc/NOTES.md` §3），
 * 产物里根本没有这两条指令 ⇒ 探测恒空，本开关不因它们翻面。
 */
internal object ScopedVariableCorpusProbe {

    /** 作用域变量声明指令名（`FunctionCode.VARI.name` / `VARS.name`）。 */
    fun isScopedVarDecl(name: String): Boolean =
        name.equals("VARI", ignoreCase = true) || name.equals("VARS", ignoreCase = true)

    /**
     * 语料侧使用情况；null = 产物里一条都没有。
     *
     * @param count 命中条数（一趟扫完，不早退）
     * @param firstLine 首条命中的源行号（记录头里的源行；产物不带文件名）
     * @param firstName 首条命中的指令名（大小写按产物原样）
     */
    data class Usage(val count: Int, val firstLine: Int, val firstName: String) {
        /** 留痕文案用的短描述：`VARI/VARS 共 N 处，首见第 42 行`。 */
        val summary: String get() = "$firstName/VARI-VARS 共 $count 处，首见第 $firstLine 行"
    }

    fun scan(program: Program): Usage? {
        var count = 0
        var firstLine = -1
        var firstName = ""
        program.scanStatementHeaders { name, line ->
            // 用 equals(ignoreCase=true) 而不是 uppercase()：热循环里不为 1.7M 条记录各造一个字符串。
            if (isScopedVarDecl(name)) {
                if (count == 0) {
                    firstLine = line
                    firstName = name
                }
                count++
            }
        }
        return if (count == 0) null else Usage(count, firstLine, firstName)
    }
}

/**
 * `UseScopedVariableInstruction` 的**取值裁决**（2026-12-10 eraFL 首事件阻断的处置）。
 *
 * ## 裁决表（顺序即优先级）
 *
 * | setting.json | 语料 | 结果 | 依据 |
 * |---|---|---|---|
 * | 有该键 | 任意 | **按文件值** | 原版 `JSONConfig.Data.UseScopedVariableInstruction` 的唯一真源 |
 * | 无该键/无文件 | 产物含 VARI/VARS | **启用 + 留痕** | 见下「为什么敢代填」 |
 * | 无该键/无文件 | 产物零 VARI/VARS | 关闭（=原版缺省） | 值不可观测：门只在执行该语句时才起作用 |
 *
 * ## 为什么「无该键」时才敢代填
 *
 * 原版把「没写」与「写了 false」当同一件事（C# `bool` 缺省即 false，
 * `JSONConfigData.cs:13` 无初值）。移植侧的差别在于**证据来源**：PC 上 `setting.json`
 * 是语料自带文件，eraFL 发行包明确写着 `"UseScopedVariableInstruction":true`；
 * 而 Android 出包链当前**不随包**该文件（`buildSrc/.../BundledAssets.kt` 的
 * `stagedConfigFiles` 只列 emuera.config/default.config/fixed.config），
 * 于是「语料作者表态开」在包里退化成「语料作者没表态」。
 *
 * 两条纪律：
 *
 * 1. **显式 false 一律尊重** —— 作者写了 `false` 就是写了，代填只发生在**缺键**时。
 *    这保证 eraTW 4.980（自带 `false`、语料零 VARI/VARS）与 eraFL（自带 `true`）
 *    在 PC / 设备两侧同解。
 * 2. **零语料面翻面** —— 判据是**产物里的指令表**，不是语料源码文本：降级切片
 *    （eraSQC / eraAkumaMaid 的 `@DEBUG_FLAG`）编不进产物，就不会触发代填，
 *    既有的「保留名冲突 → parse-allowlist」结局原样保留，一行不动。
 *
 * ## 留痕
 *
 * 触发时返回一条 [Resolution.notice]，由 `proc/GameSession` 收进会话读数面
 * （`scopedVariableNotices`，形状同 `erdWarnings`/`mouseWarnings`）。
 * **不是静默改语义**：取值来源（文件 / 语料代填 / 缺省）对外可读。
 */
internal object ScopedVariableSwitch {

    /**
     * @param enabled 真正进 `SemConfig.useScopedVariableInstruction` 的值
     * @param source 取值来源（`setting.json` / `corpus` / `default`），进留痕用
     * @param notice 需要宿主看得见的一条说明；不触发代填时 null
     */
    data class Resolution(val enabled: Boolean, val source: String, val notice: String?)

    /**
     * @param setting 本游戏目录的 `setting.json` 读数（[JsonSetting.loadGameDir]）
     * @param usage 语料侧使用情况（[ScopedVariableCorpusProbe.scan]）；null = 产物零 VARI/VARS
     */
    fun resolve(setting: JsonSetting, usage: ScopedVariableCorpusProbe.Usage?): Resolution = when {
        // ① 作者表态（真源）：写 true 就 true，写 false 就 false。
        setting.useScopedVariableInstructionDeclared ->
            Resolution(setting.useScopedVariableInstruction, SOURCE_SETTING_JSON, notice = null)
        // ② 缺键 + 产物确有 VARI/VARS：代填开启并留痕（见类头「为什么敢代填」）。
        usage != null -> Resolution(
            enabled = true,
            source = SOURCE_CORPUS,
            notice = "已按语料启用 UseScopedVariableInstruction" +
                "（setting.json 未声明该键，${usage.summary}）",
        )
        // ③ 缺键 + 产物零 VARI/VARS：值不可观测，按原版缺省 false。
        else -> Resolution(setting.useScopedVariableInstruction, SOURCE_DEFAULT, notice = null)
    }

    /** 取值来源标记：`setting.json` 有该键。 */
    const val SOURCE_SETTING_JSON: String = "setting.json"

    /** 取值来源标记：`setting.json` 无该键但语料用到 ⇒ 代填开启（留痕）。 */
    const val SOURCE_CORPUS: String = "corpus"

    /** 取值来源标记：既无该键、语料也不用 ⇒ 原版缺省 false（值不可观测）。 */
    const val SOURCE_DEFAULT: String = "default"
}
