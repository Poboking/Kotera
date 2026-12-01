package com.eratw.port.render.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 原语树护栏：每条上限一个正例与一个负例。 */
class RenderNodeValidatorTest {
    private fun validTree(): RenderNode = RenderNode.Column(
        key = "root",
        children = listOf(
            RenderNode.Text(key = "title", text = "标题", emphasis = RenderEmphasis.STRONG),
            RenderNode.Gauge(key = "hp", label = "体力", current = 10, max = 10),
            RenderNode.Row(
                key = "actions",
                children = listOf(
                    RenderNode.Button(key = "ok", label = "确定", submitValue = "1"),
                    RenderNode.ImageSlot(key = "portrait", name = "chara", altText = "立绘"),
                ),
            ),
        ),
        gapUnit = 2,
    )

    @Test
    fun 合法树无违例() {
        assertEquals(emptyList(), RenderNodeValidator.validate(validTree()))
        assertTrue(RenderNodeValidator.isValid(validTree()))
    }

    @Test
    fun 树深超过四层被拒() {
        val deep = RenderNode.Column(
            key = "d1",
            children = listOf(
                RenderNode.Column(
                    key = "d2",
                    children = listOf(
                        RenderNode.Column(
                            key = "d3",
                            children = listOf(
                                RenderNode.Column(
                                    key = "d4",
                                    children = listOf(RenderNode.Text(key = "d5", text = "深")),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val violations = RenderNodeValidator.validate(deep)
        assertTrue(violations.any { it.contains("最大树深") }, violations.toString())
    }

    @Test
    fun 节点总数超过三十二被拒() {
        val children = (1..32).map { RenderNode.Text(key = "t$it", text = "行") }
        val violations = RenderNodeValidator.validate(RenderNode.Column(key = "root", children = children))
        assertTrue(violations.any { it.contains("节点总数") }, violations.toString())
    }

    @Test
    fun 文本超过九十六字符被拒() {
        val long = RenderNode.Text(key = "long", text = "字".repeat(97))
        assertTrue(RenderNodeValidator.validate(long).any { it.contains("超过 96") })
    }

    @Test
    fun 提交值超过三十二字符被拒() {
        val button = RenderNode.Button(key = "b", label = "确定", submitValue = "1".repeat(33))
        assertTrue(RenderNodeValidator.validate(button).any { it.contains("submitValue") })
    }

    @Test
    fun key非法与重复被拒() {
        val bad = RenderNode.Row(
            key = "bad key",
            children = listOf(
                RenderNode.Text(key = "ok", text = "一"),
                RenderNode.Text(key = "ok", text = "二"),
            ),
        )
        val violations = RenderNodeValidator.validate(bad)
        assertTrue(violations.any { it.contains("key 非法") }, violations.toString())
        assertTrue(violations.any { it.contains("key 重复") }, violations.toString())
    }

    @Test
    fun gapUnit越界被拒() {
        val row = RenderNode.Row(key = "row", children = emptyList(), gapUnit = 3)
        assertTrue(RenderNodeValidator.validate(row).any { it.contains("gapUnit") })
    }

    @Test
    fun 图片边长越界被拒() {
        val small = RenderNode.ImageSlot(key = "i", name = "n", altText = "a", maxSideDp = 15)
        val large = RenderNode.ImageSlot(key = "i", name = "n", altText = "a", maxSideDp = 49)
        assertTrue(RenderNodeValidator.validate(small).any { it.contains("maxSideDp") })
        assertTrue(RenderNodeValidator.validate(large).any { it.contains("maxSideDp") })
    }
}
