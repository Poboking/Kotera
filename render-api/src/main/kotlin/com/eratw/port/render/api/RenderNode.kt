package com.eratw.port.render.api

/**
 * 开放渲染原语树：Mod 作者唯一可交付的绘制形态。
 *
 * 封闭性：只有下列 7 类节点，节点里没有绝对像素、边距、ARGB 或动画时长字段，
 * 颜色与间距一律走 [RenderTokenSet] 的语义档位。宿主渲染器只按 token 翻译，
 * 因此同一棵树在不同皮肤下自动适配，不会绕过设计令牌。
 *
 * 约束由 [RenderNodeValidator] 统一校验：树深不超过 4、节点总数不超过 32、
 * 单段文本不超过 96 字符、submitValue 不超过 32、key 匹配 [A-Za-z0-9._-]
 * 且长度 1 到 64、gapUnit 取 0 到 2、maxSideDp 取 16 到 48。
 */
sealed interface RenderNode {
    /** 树内唯一的稳定标识，用于复用、命中与诊断。 */
    val key: String

    data class Row(
        override val key: String,
        val children: List<RenderNode>,
        val gapUnit: Int = 1,
    ) : RenderNode

    data class Column(
        override val key: String,
        val children: List<RenderNode>,
        val gapUnit: Int = 1,
    ) : RenderNode

    data class Text(
        override val key: String,
        val text: String,
        val emphasis: RenderEmphasis = RenderEmphasis.NORMAL,
        val maxLines: Int = 1,
    ) : RenderNode

    data class Gauge(
        override val key: String,
        val label: String,
        val current: Int,
        val max: Int,
    ) : RenderNode

    data class Button(
        override val key: String,
        val label: String,
        val submitValue: String,
        val primary: Boolean = false,
    ) : RenderNode

    data class Badge(
        override val key: String,
        val label: String,
        val detail: String = "",
    ) : RenderNode

    data class ImageSlot(
        override val key: String,
        val name: String,
        val altText: String,
        val maxSideDp: Int = 40,
    ) : RenderNode
}

/** 文本强调档位，映射由壳层令牌决定，不含字号与颜色字面量。 */
enum class RenderEmphasis {
    NORMAL,
    STRONG,
    CAPTION,
    LABEL,
}

/**
 * 原语树护栏校验器。
 *
 * 校验失败不抛异常，返回逐条中文诊断（空列表表示通过），便于宿主把诊断上屏
 * 或落日志；需要 fail-fast 的调用方可用 [isValid] 先判。
 */
object RenderNodeValidator {
    const val MAX_DEPTH: Int = 4
    const val MAX_NODES: Int = 32
    const val MAX_TEXT_LENGTH: Int = 96
    const val MAX_SUBMIT_VALUE_LENGTH: Int = 32
    const val MIN_GAP_UNIT: Int = 0
    const val MAX_GAP_UNIT: Int = 2
    const val MIN_IMAGE_SIDE_DP: Int = 16
    const val MAX_IMAGE_SIDE_DP: Int = 48

    private val keyPattern = Regex("[A-Za-z0-9._-]{1,64}")

    /** 返回全部违例；为空即合法。 */
    fun validate(root: RenderNode): List<String> {
        val violations = ArrayList<String>()
        val keys = HashSet<String>()
        val budget = NodeBudget()
        checkNode(root, 1, keys, budget, violations)
        return violations
    }

    fun isValid(root: RenderNode): Boolean = validate(root).isEmpty()

    private fun checkNode(
        node: RenderNode,
        depth: Int,
        keys: MutableSet<String>,
        budget: NodeBudget,
        violations: MutableList<String>,
    ) {
        budget.count += 1
        if (budget.count > MAX_NODES && !budget.reported) {
            budget.reported = true
            violations += "节点总数超过 $MAX_NODES"
        }
        if (depth > MAX_DEPTH) {
            violations += "节点 ${node.key} 超过最大树深 $MAX_DEPTH"
        }
        checkKey(node, keys, violations)
        when (node) {
            is RenderNode.Row -> {
                checkGap(node.gapUnit, node.key, violations)
                node.children.forEach { checkNode(it, depth + 1, keys, budget, violations) }
            }

            is RenderNode.Column -> {
                checkGap(node.gapUnit, node.key, violations)
                node.children.forEach { checkNode(it, depth + 1, keys, budget, violations) }
            }

            is RenderNode.Text -> checkLength(node.text, "text", node.key, violations)
            is RenderNode.Gauge -> checkLength(node.label, "label", node.key, violations)
            is RenderNode.Button -> {
                checkLength(node.label, "label", node.key, violations)
                checkSubmitValue(node, violations)
            }

            is RenderNode.Badge -> {
                checkLength(node.label, "label", node.key, violations)
                checkLength(node.detail, "detail", node.key, violations)
            }

            is RenderNode.ImageSlot -> {
                checkLength(node.name, "name", node.key, violations)
                checkLength(node.altText, "altText", node.key, violations)
                if (node.maxSideDp !in MIN_IMAGE_SIDE_DP..MAX_IMAGE_SIDE_DP) {
                    violations += "节点 ${node.key} 的 maxSideDp 越界：${node.maxSideDp}"
                }
            }
        }
    }

    private fun checkKey(node: RenderNode, keys: MutableSet<String>, violations: MutableList<String>) {
        if (!keyPattern.matches(node.key)) {
            violations += "节点 key 非法：${node.key}"
        } else if (!keys.add(node.key)) {
            violations += "节点 key 重复：${node.key}"
        }
    }

    private fun checkGap(gapUnit: Int, key: String, violations: MutableList<String>) {
        if (gapUnit !in MIN_GAP_UNIT..MAX_GAP_UNIT) {
            violations += "节点 $key 的 gapUnit 越界：$gapUnit"
        }
    }

    private fun checkLength(value: String, field: String, key: String, violations: MutableList<String>) {
        if (value.length > MAX_TEXT_LENGTH) {
            violations += "节点 $key 的 $field 超过 $MAX_TEXT_LENGTH 字符：${value.length}"
        }
    }

    private fun checkSubmitValue(node: RenderNode.Button, violations: MutableList<String>) {
        if (node.submitValue.length > MAX_SUBMIT_VALUE_LENGTH) {
            violations += "节点 ${node.key} 的 submitValue 超过 $MAX_SUBMIT_VALUE_LENGTH 字符"
        }
    }

    private class NodeBudget {
        var count: Int = 0
        var reported: Boolean = false
    }
}
