package com.eratw.port.core.lineage.lexicon

/**
 * 四层作用域键解析（L4.2 薄层第一片）：包 → 全局 → 角色 → 场景。
 *
 * **只做键运算**：本类不持有词条、牌堆、权重——那是 `core/mod/LexiconRegistry` 的唯一职责。
 * 同名槽按「最具体层优先、查到即停」返回物理键序列；调用方拿键去 registry 逐层探测，首个
 * 非空命中即胜出，全部空则返回空串。
 *
 * 物理键形状（`/` 分层，与 `LexiconApiAdapter` 的 `"<pkg>/<slot>"` 前缀族天然隔离）：
 * - 包层：`pkg/<package>/<slot>`
 * - 全局层：`global/<package>/<slot>`
 * - 角色层：`chara/<package>/<charaId>/<slot>`
 * - 场景层：`scene/<package>/<charaId>/<scene>/<slot>`
 *
 * 最具体层优先 ⇒ 返回顺序 = 场景 → 角色 → 全局 → 包。salt 由 [LexiconDraw] 编进最终键，
 * 不参与本类的键形状（salt 是抽取上下文，不是作用域层）。
 */
object LexiconScope {
    private const val PACKAGE_LAYER = "pkg"
    private const val GLOBAL_LAYER = "global"
    private const val CHARA_LAYER = "chara"
    private const val SCENE_LAYER = "scene"
    private const val MAX_LAYERS = 4
    private const val NO_CHARA = 0
    private const val NO_SCENE = ""

    /** 作用域坐标：[package] 必填；[charaId] / [scene] 用 0 / 空串表示该层不参与。 */
    data class Key(
        val packageId: String,
        val slot: String,
        val charaId: Int = NO_CHARA,
        val scene: String = NO_SCENE,
    ) {
        init {
            require(packageId.isNotBlank()) { "词库作用域 packageId 不能空白（fail-closed）" }
            require(slot.isNotBlank()) { "词库作用域 slot 不能空白（fail-closed）" }
        }
    }

    /** 由最具体 → 最宽返回候选物理键；缺省层不生成键。列表最多 [MAX_LAYERS] 项。 */
    fun keys(key: Key): List<String> {
        val out = ArrayList<String>(MAX_LAYERS)
        if (key.scene.isNotBlank() && key.charaId != NO_CHARA) {
            out.add("$SCENE_LAYER/${key.packageId}/${key.charaId}/${key.scene}/${key.slot}")
        }
        if (key.charaId != NO_CHARA) {
            out.add("$CHARA_LAYER/${key.packageId}/${key.charaId}/${key.slot}")
        }
        out.add("$GLOBAL_LAYER/${key.packageId}/${key.slot}")
        out.add("$PACKAGE_LAYER/${key.packageId}/${key.slot}")
        return out
    }
}
