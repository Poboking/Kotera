package com.kotera.port.core.policy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * [ErbPatchPolicy]（ERB 整体禁载的纯路径判定）的形状闸。
 *
 * 2026-12-04 解耦重构后本对象只剩机制没有配置：规则表由 erbcc `--erb-disable` 从
 * `specs/erb-disable.list` 显式传入，缺省空表 = 禁载机制完全不启用。这里钉的是判定面：
 * 目录边界、ERH 保留、路径归一；真编译两档对拍在 `:tools:erbcc` 的 `ErbPatchExclusionTest`。
 */
class ErbPatchPolicyTest {

    private val custom = listOf("DLC/PATCH_A/", "DLC/PATCH_B/单文件.ERB")

    @Test
    fun `空规则表零行为 且自定义规则无需改引擎代码`() {
        val rel = "DLC/PATCH_A/核心.ERB"
        assertFalse(ErbPatchPolicy.isExcluded(rel, emptyList()), "空规则表必须完全关闭禁载")
        assertNull(ErbPatchPolicy.ownerOf(rel, emptyList()))
        assertTrue(ErbPatchPolicy.isExcluded(rel, custom), "换成完全不相干的目录规则，同一套判定照样生效")
        assertEquals("DLC/PATCH_A/", ErbPatchPolicy.ownerOf(rel, custom))
        assertTrue(ErbPatchPolicy.isExcluded("DLC/PATCH_B/单文件.ERB", custom))
        assertFalse(ErbPatchPolicy.isExcluded("DLC/PATCH_B/别的.ERB", custom), "精确文件规则不得扩到同目录其它文件")
        assertFalse(ErbPatchPolicy.isExcluded("DLC/PATCH_C/核心.ERB", custom), "未登记的目录不受影响")
    }

    @Test
    fun `目录边界 前缀相似目录不得误伤`() {
        val rules = listOf("DLC/X/")
        assertTrue(ErbPatchPolicy.isExcluded("DLC/X/a.ERB", rules))
        assertTrue(ErbPatchPolicy.isExcluded("DLC/X/sub/b.ERB", rules), "目录前缀应覆盖子孙目录")
        assertFalse(ErbPatchPolicy.isExcluded("DLC/XY/a.ERB", rules))
        assertFalse(ErbPatchPolicy.isExcluded("DLC/X2/a.ERB", rules))
        assertFalse(ErbPatchPolicy.isExcluded("OTHER/DLC/X/a.ERB", rules))
    }

    @Test
    fun `只对 ERB 脚本生效 ERH 变量头一律保留`() {
        val rules = listOf("DLC/X/", "DLC/AI对话补丁/")
        assertTrue(ErbPatchPolicy.isErbScript("DLC/X/a.ERB"))
        assertTrue(ErbPatchPolicy.isErbScript("DLC/X/a.erb"))
        assertFalse(ErbPatchPolicy.isErbScript("DLC/X/a.ERH"))
        assertFalse(ErbPatchPolicy.isExcluded("DLC/X/变量.ERH", rules), "ERH 是全局符号面，删了主语料编译判红")
        assertFalse(ErbPatchPolicy.isExcluded("DLC/X/变量.erh", rules))
        assertFalse(ErbPatchPolicy.isExcluded("DLC/X/readme.txt", rules))
        assertFalse(
            ErbPatchPolicy.isExcluded("DLC/AI对话补丁/AI返回参数.ERH", rules),
            "4.981 AI 补丁的 ERH 被主语料 5 处静态引用，同样必须保留",
        )
    }

    @Test
    fun `路径归一 反斜杠 前导点 大小写不敏感`() {
        val rules = listOf("DLC/X/")
        assertEquals("DLC/X/a.ERB", ErbPatchPolicy.normalize("./DLC\\X\\a.ERB"))
        assertTrue(ErbPatchPolicy.isExcluded("DLC\\X\\a.ERB", rules))
        assertTrue(ErbPatchPolicy.isExcluded("./DLC/X/a.ERB", rules))
        assertTrue(ErbPatchPolicy.isExcluded("/DLC/X/a.ERB", rules))
        assertTrue(ErbPatchPolicy.isExcluded("dlc/x/A.ErB", rules), "目录与扩展名大小写不敏感")
    }
}
