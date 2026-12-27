package com.kotera.port.core.config

import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * `setting.json`（原版 JSONConfig）读取口径：
 *
 * - 键存在时取字面布尔（大小写不敏感、允许任意空白）；
 * - 缺文件 / 缺键 / 非法内容一律回落 C# `bool` 缺省 false（`JSONConfigData.cs:13`）；
 * - 只认本引擎有消费点的键，其余键忽略（System.Text.Json 的未知字段容忍）。
 *
 * 判据用例取真实游戏目录的原文：kotera 4.980 与 eraFL 的 `setting.json`。
 */
class JsonSettingTest {

    @Test
    fun `eraFL写法取true`() {
        val s = JsonSetting.parse(
            """{"UseButtonFocusBackgroundColor":false,"UseNewRandom":false,"UseScopedVariableInstruction":true}""",
        )
        assertTrue(s.useScopedVariableInstruction, "eraFL setting.json 原文：UseScopedVariableInstruction=true")
    }

    @Test
    fun `kotera写法取false`() {
        val s = JsonSetting.parse(
            """{"UseButtonFocusBackgroundColor":false,"UseNewRandom":false,"UseScopedVariableInstruction":false}""",
        )
        assertFalse(s.useScopedVariableInstruction)
    }

    @Test
    fun `缺键与空串回落缺省false`() {
        assertFalse(JsonSetting.parse("""{"UseNewRandom":true}""").useScopedVariableInstruction)
        assertFalse(JsonSetting.parse("").useScopedVariableInstruction)
        assertFalse(JsonSetting.parse("not json").useScopedVariableInstruction)
    }

    @Test
    fun `大小写与空白不敏感`(@TempDir dir: Path) {
        val f = dir.resolve(JsonSetting.FILE_NAME)
        f.writeText("""{ "useScopedVariableInstruction" :   TRUE }""")
        val loaded = JsonSetting.loadFile(f)
        assertTrue(loaded.useScopedVariableInstruction)
    }

    @Test
    fun `文件缺失回落缺省false`(@TempDir dir: Path) {
        assertFalse(JsonSetting.loadGameDir(dir).useScopedVariableInstruction)
    }

    // --- 「键是否显式出现」与值分开记（2026-12-10 eraFL 阻断处置的证据面）-------------
    // 原版把「没写」与「写了 false」当一件事（C# bool 缺省即 false）；移植侧必须能区分，
    // 因为 Android 出包链不随包 setting.json ⇒ eraFL 的 `true` 在包里退化成「没写」。

    @Test
    fun `eraFL写法标记为已声明`() {
        val s = JsonSetting.parse(
            """{"UseButtonFocusBackgroundColor":false,"UseNewRandom":false,"UseScopedVariableInstruction":true}""",
        )
        assertTrue(s.useScopedVariableInstructionDeclared, "有该键 ⇒ 已声明（代填不许越过作者的 explicit true）")
    }

    @Test
    fun `kotera写法同样标记为已声明`() {
        val s = JsonSetting.parse(
            """{"UseButtonFocusBackgroundColor":false,"UseNewRandom":false,"UseScopedVariableInstruction":false}""",
        )
        assertTrue(
            s.useScopedVariableInstructionDeclared,
            "显式 false 也是作者表态 ⇒ 已声明（代填只发生在缺键时）",
        )
        assertFalse(s.useScopedVariableInstruction)
    }

    @Test
    fun `缺键与缺文件都不算已声明`(@TempDir dir: Path) {
        assertFalse(JsonSetting.parse("""{"UseNewRandom":true}""").useScopedVariableInstructionDeclared)
        assertFalse(JsonSetting.parse("").useScopedVariableInstructionDeclared)
        assertFalse(JsonSetting.parse("not json").useScopedVariableInstructionDeclared)
        assertFalse(
            JsonSetting.loadGameDir(dir).useScopedVariableInstructionDeclared,
            "文件缺失 = 缺键（语料作者没表态）⇒ 允许语料自适应兜底",
        )
    }

    @Test
    fun `大小写与空白不影响已声明判定`(@TempDir dir: Path) {
        val f = dir.resolve(JsonSetting.FILE_NAME)
        f.writeText("""{ "useScopedVariableInstruction" :   TRUE }""")
        assertTrue(JsonSetting.loadFile(f).useScopedVariableInstructionDeclared)
    }
}
