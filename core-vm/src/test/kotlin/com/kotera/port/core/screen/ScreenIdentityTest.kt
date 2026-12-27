package com.kotera.port.core.screen

import com.kotera.port.core.host.LineBufferConsoleSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * H1 屏指纹的定点验证：行形状分类、FNV-1a 64 位确定性、动态内容脱敏。
 *
 * 纯 JVM 单测，不依赖语料；真语料屏探测见 HybridW1CorpusProbeTest。
 */
class ScreenIdentityTest {

    @Test
    fun rowShapesCoverStableStructuralCategories() {
        assertEquals(RowShape.EMPTY, ScreenKeyBuilder.classify(""))
        assertEquals(RowShape.EMPTY, ScreenKeyBuilder.classify("   "))
        assertEquals(RowShape.DIVIDER, ScreenKeyBuilder.classify("────────"))
        assertEquals(RowShape.HEADER, ScreenKeyBuilder.classify("【菜单】"))
        assertEquals(RowShape.KEY_VALUE, ScreenKeyBuilder.classify("体力：100"))
        assertEquals(
            RowShape.STEPPER,
            ScreenKeyBuilder.classify(
                "[－] [＋]",
                listOf(
                    ScreenRowControl("－", "-1", 0, 3),
                    ScreenRowControl("＋", "+1", 4, 7),
                ),
            ),
        )
        assertEquals(
            RowShape.BUTTON_ROW,
            ScreenKeyBuilder.classify("开始", listOf(ScreenRowControl("开始", "1", 0, 4))),
        )
        assertEquals(RowShape.TEXT, ScreenKeyBuilder.classify("说明文字"))
    }

    @Test
    fun shapeHashIsDeterministicAndFunctionScoped() {
        val rows = listOf(
            ScreenRow("【人物作成】"),
            ScreenRow("体力：100"),
            ScreenRow("开始", listOf(ScreenRowControl("开始", "1", 0, 4))),
        )
        val a = ScreenKeyBuilder.build("CHARA_MAKE", rows)
        val b = ScreenKeyBuilder.build("CHARA_MAKE", rows)
        assertEquals(a, b)
        assertEquals(a.shapeHash, b.shapeHash)
        assertEquals("CHARA_MAKE@" + a.shapeHash.toULong().toString(16), a.stableId)

        val otherFunction = ScreenKeyBuilder.build("CHARA_LIST", rows)
        assertNotEquals(a.shapeHash, otherFunction.shapeHash, "函数键必须进哈希：同形状不同函数不得同指纹")

        val otherShape = ScreenKeyBuilder.build(
            "CHARA_MAKE",
            listOf(ScreenRow("【人物作成】"), ScreenRow("体力：100"), ScreenRow("说明文字")),
        )
        assertNotEquals(a.shapeHash, otherShape.shapeHash, "行结构不同必须换指纹")
    }

    @Test
    fun dynamicValuesAndNamesDoNotLeakIntoHash() {
        val base = listOf(
            ScreenRow("【转生】"),
            ScreenRow("体力：100"),
            ScreenRow("金钱：2500"),
            ScreenRow("回合：12 / 100"),
        )
        val changed = listOf(
            ScreenRow("【转生】"),
            ScreenRow("体力：87"),
            ScreenRow("金钱：9300"),
            ScreenRow("回合：13 / 100"),
        )
        assertEquals(
            ScreenKeyBuilder.build("TURN", base).shapeHash,
            ScreenKeyBuilder.build("TURN", changed).shapeHash,
            "数字变更不得污染形状哈希",
        )

        val named = listOf(ScreenRow("角色：灵梦"), ScreenRow("好感：5"))
        val namedOther = listOf(ScreenRow("角色：魔理沙"), ScreenRow("好感：9"))
        assertEquals(
            ScreenKeyBuilder.build("TURN", named, names = setOf("灵梦", "魔理沙")).shapeHash,
            ScreenKeyBuilder.build("TURN", namedOther, names = setOf("灵梦", "魔理沙")).shapeHash,
            "显式传入的角色名集合必须被脱敏",
        )
    }

    @Test
    fun productionFrameSnapshotAndOptionsBuildComparableKey() {
        val sink = LineBufferConsoleSink(clientWidth = 24)
        sink.printLine("【菜单】")
        sink.printButton("开始", 1L)
        sink.print(" ")
        sink.printButton("退出", 2L)
        sink.newLine()
        val key = ScreenKeyBuilder.build("TITLE_LIKE", sink.frameSnapshot(), sink.publishedOptions())
        assertEquals(2, key.rows.size)
        assertEquals(RowShape.HEADER, key.rows[0])
        assertEquals(RowShape.BUTTON_ROW, key.rows[1])
        assertTrue(key.structuralFragments >= 2)
    }

    @Test
    fun contentHashSeparatesContentFromStructure() {
        val plain = listOf(ScreenRow("【说明】"), ScreenRow("甲乙丙"))
        val otherText = listOf(ScreenRow("【说明】"), ScreenRow("丁戊己"))
        val a = ScreenKeyBuilder.build("TEXT_SCREEN", plain)
        val b = ScreenKeyBuilder.build("TEXT_SCREEN", otherText)
        assertEquals(a.shapeHash, b.shapeHash, "正文不同但形状相同：结构指纹必须一致")
        assertEquals(a.stableId, b.stableId, "stableId 只看结构，跨正文稳定")
        assertNotEquals(a.contentHash, b.contentHash, "正文必须进内容指纹")
        assertNotEquals(a.contentId, b.contentId, "contentId 随正文变化")
        assertEquals(a.stableId + "#" + a.contentHash.toULong().toString(16), a.contentId)
    }

    @Test
    fun normalizedContentHashIgnoresDigitsAndNames() {
        val base = listOf(ScreenRow("体力：100"), ScreenRow("回合：12 / 100"))
        val changed = listOf(ScreenRow("体力：87"), ScreenRow("回合：13 / 100"))
        val a = ScreenKeyBuilder.build("TURN", base)
        val b = ScreenKeyBuilder.build("TURN", changed)
        assertEquals(a.contentHash, b.contentHash, "数字归一成 # 后内容指纹不变")
        assertEquals(a.contentId, b.contentId)

        val named = listOf(ScreenRow("角色：灵梦"), ScreenRow("好感：5"))
        val namedOther = listOf(ScreenRow("角色：魔理沙"), ScreenRow("好感：9"))
        assertEquals(
            ScreenKeyBuilder.build("TURN", named, names = setOf("灵梦", "魔理沙")).contentHash,
            ScreenKeyBuilder.build("TURN", namedOther, names = setOf("灵梦", "魔理沙")).contentHash,
            "显式角色名集合脱敏后内容指纹不变",
        )
    }

    @Test
    fun threeArgumentConstructionDefaultsContentHashToShapeHash() {
        val rows = listOf(ScreenRow("【菜单】"), ScreenRow("说明文字"))
        val built = ScreenKeyBuilder.build("MENU", rows)
        val legacy = ScreenKey("MENU", built.shapeHash, built.rows)
        assertEquals(legacy.shapeHash, legacy.contentHash, "三参构造必须向后兼容：内容指纹缺省等于结构指纹")
        assertEquals(legacy.stableId + "#" + legacy.shapeHash.toULong().toString(16), legacy.contentId)
    }
}
