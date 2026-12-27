package com.kotera.port.core.screen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 多语状态词表（P1-4 词表外置）的定点验证：中／日／英三档词表、纯读数语法、
 * 自定义 extraMarkers 扩展，以及历史词表的覆盖不回退。
 *
 * 只断词表口径，不依赖语料与渲染层。
 */
class ScreenVocabularyTest {

    @Test
    fun chineseStatusLinesAreRecognized() {
        assertTrue(ScreenVocabulary.isStatusLine("体力 2300/2300"))
        assertTrue(ScreenVocabulary.isStatusLine("所持金：99999"))
        assertTrue(ScreenVocabulary.isStatusLine("你的仓库　清洁度:最高"))
        assertTrue(ScreenVocabulary.isStatusLine("时间停止 3 回合"))
        assertFalse(ScreenVocabulary.isStatusLine("售罄"), "售罄不是状态行")
        assertFalse(ScreenVocabulary.isStatusLine(""))
        assertFalse(ScreenVocabulary.isStatusLine("   "))
    }

    @Test
    fun japaneseStatusLinesAreRecognized() {
        assertTrue(ScreenVocabulary.isStatusLine("春之月 1日(一)元旦7时00分"))
        assertTrue(ScreenVocabulary.isStatusLine("気力 2000"))
        assertTrue(ScreenVocabulary.isStatusLine("残り 3日"))
        assertTrue(ScreenVocabulary.containsStatusMarker("時間停止"))
        assertFalse(ScreenVocabulary.containsStatusMarker("説明文だけ"))
    }

    @Test
    fun englishStatusLinesAreRecognized() {
        assertTrue(ScreenVocabulary.isStatusLine("HP 2300/2300"))
        assertTrue(ScreenVocabulary.isStatusLine("Money: 99999"))
        assertTrue(ScreenVocabulary.isStatusLine("Stamina 42"))
        assertFalse(ScreenVocabulary.isStatusLine("The quick brown fox jumps over the lazy dog"))
    }

    @Test
    fun gaugeSyntaxIsRecognizedWithoutMarkerWords() {
        assertTrue(ScreenVocabulary.isStatusLine("( 100/ 100)"))
        assertTrue(ScreenVocabulary.isStatusLine("你  体( 2300)气( 2000)"))
        assertFalse(
            ScreenVocabulary.containsStatusMarker("你  体( 2300)气( 2000)"),
            "纯读数不是词命中，两档判定必须分开",
        )
        assertFalse(ScreenVocabulary.isStatusLine("只有一条读数( 100)"), "单条读数不当状态行")
        assertTrue(ScreenVocabulary.isStatusLine("体力　２３００／２３００"), "全角数字与全角斜杠也要认")
    }

    @Test
    fun extraMarkersExtendVocabularyLocally() {
        assertFalse(ScreenVocabulary.isStatusLine("気合 30"))
        assertTrue(ScreenVocabulary.isStatusLine("気合 30", setOf("気合")))
        val custom = ScreenVocabularyProfile("custom", ScreenVocabulary.DEFAULT_STATUS_MARKERS + "気合")
        assertTrue(custom.isStatusLine("気合 30"))
        assertTrue(custom.containsStatusMarker("気合"))
        assertTrue(
            ScreenVocabularyProfile("empty", emptySet()).isStatusLine("体力 1"),
            "档案只叠加词，不屏蔽缺省词表",
        )
    }

    @Test
    fun profilesCarryTheirOwnMarkerTables() {
        assertEquals(ScreenVocabulary.DEFAULT_STATUS_MARKERS, ScreenVocabulary.DEFAULT_PROFILE.statusMarkers)
        assertTrue(ScreenVocabulary.JAPANESE_PROFILE.statusMarkers.contains("気力"))
        assertFalse(ScreenVocabulary.CHINESE_PROFILE.statusMarkers.contains("気力"), "中文档词表没有日文专有词")
        assertTrue(ScreenVocabulary.ENGLISH_PROFILE.statusMarkers.contains("Money"))
        assertFalse(ScreenVocabulary.ENGLISH_PROFILE.statusMarkers.contains("体力"))
    }

    @Test
    fun defaultMarkersKeepLegacyCoverage() {
        val legacy = listOf(
            "所持金", "体力", "気力", "气力", "TSP", "精力", "時間", "时间", "時刻", "时刻", "刻",
            "残り", "HP", "MP", "LV", "日目", "曜日", "春之月", "夏之月", "秋之月", "冬之月",
            "清洁度", "时间停止", "時間停止",
        )
        for (marker in legacy) {
            assertTrue(ScreenVocabulary.containsStatusMarker(marker), "历史词表 $marker 必须仍在默认表")
        }
        assertTrue(ScreenVocabulary.DEFAULT_STATUS_MARKERS.containsAll(ScreenVocabulary.CHINESE_STATUS_MARKERS))
        assertTrue(ScreenVocabulary.DEFAULT_STATUS_MARKERS.containsAll(ScreenVocabulary.JAPANESE_STATUS_MARKERS))
        assertTrue(ScreenVocabulary.DEFAULT_STATUS_MARKERS.containsAll(ScreenVocabulary.ENGLISH_STATUS_MARKERS))
    }
}
