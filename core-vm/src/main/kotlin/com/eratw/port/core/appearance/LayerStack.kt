package com.eratw.port.core.appearance

/**
 * 纸娃娃合成核的 12 层叠放槽位（W3-L2.2 纯 JVM 数学核）。
 *
 * 语义出处：CONTRACT-HIMERA-W3.md §2-L2.2「LayerStack（12 层，Z 0..11）」。
 * 本核不接渲染层、不接图片解码库；[LayerStack] 只负责 Z 域常量、合法性校验与
 * 「按 Z 升序、同 Z 按输入稳定序」的绘制序，**不按层名排序**——层名仅为可读性标签，
 * 合成是否生效只认 [PaperdollPart.layer] 这个整数 Z。
 *
 * 注意：下面 12 个语义名是本核内的占位标签，不构成与游戏立绘真实图层的权威映射；
 * 权威层位映射归 W3 后续接线路（L2.3 部件包 / L2.4 立绘接线），本路只保证 Z 0..11 与绘制序。
 */
object LayerStack {
    /** 层数固定为 12，Z 取值 0..11。 */
    const val LAYER_COUNT: Int = 12

    /** 最底层 Z。 */
    const val MIN_Z: Int = 0

    /** 最顶层 Z。 */
    const val MAX_Z: Int = LAYER_COUNT - 1

    /** Z 从底（0）到顶（11）的占位层名，列表下标即 Z；仅用于日志与可读性。 */
    val LAYER_NAMES: List<String> = listOf(
        "BASE",
        "BODY",
        "LEGS",
        "TORSO",
        "ARMS",
        "UNDERWEAR",
        "BOTTOM",
        "TOP",
        "OUTERWEAR",
        "HAIR_BACK",
        "FACE",
        "HAIR_FRONT",
    )

    /** Z 是否在 0..11 合法区间。 */
    fun isValidZ(z: Int): Boolean = z in MIN_Z..MAX_Z

    /** 校验 Z，越界抛 [IllegalArgumentException]（fail-closed，不静默钳制）。 */
    fun requireValidZ(z: Int) {
        require(isValidZ(z)) { "纸娃娃层 Z 必须在 $MIN_Z..$MAX_Z，实际=$z" }
    }

    /** 取 Z 对应的占位层名；调用前应先过 [requireValidZ]。 */
    fun layerName(z: Int): String = LAYER_NAMES[z]

    /**
     * 返回部件在合成时的绘制下标序列：按 [PaperdollPart.layer] 升序（底→顶），
     * 同 Z 保持调用方给定的原始下标顺序（稳定排序，后者后画、盖在前者之上）。
     *
     * 排序只认整数 Z 与原始下标，与部件名、像素内容无关；因此调换输入列表顺序但 Z 不变时，
     * 绘制序不变（Z 才是权威），而调换两个部件的 Z 会改变绘制序与重叠像素。
     */
    fun paintOrder(parts: List<PaperdollPart>): List<Int> {
        return parts.indices.sortedWith(
            compareBy(
                { index -> parts[index].layer },
                { index -> index },
            ),
        )
    }
}
