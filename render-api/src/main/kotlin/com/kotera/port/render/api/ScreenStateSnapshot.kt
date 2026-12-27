package com.kotera.port.render.api

import com.kotera.port.render.frame.FragmentId
import com.kotera.port.render.frame.FragmentSnapshot

/**
 * 单拍一致的不可变批量状态快照。
 *
 * 由壳层在帧泵同一 tick 内一次性抓取：rows 是一份屏幕行文本，fragments 是同一拍
 * 的片段提取结果，generation 是控制台帧世代。作者只读，交付后宿主按 generation
 * 校验一致性，不一致即整拍丢弃。
 *
 * hud 是**预留字段，恒为空列表**：运行期没有 HUD 读数源（控制台只暴露日志、视口与
 * 按钮层）。W4B 起，屏声明里声明 hud 节点的 manifest 在装载期即被拒载（fail-closed），
 * 构造点再强制为空 —— 两条路都不允许把读数悄悄塞进来。
 */
data class ScreenStateSnapshot(
    val generation: Long,
    val screenKey: String,
    val functionKey: String,
    val visibleRowBase: Int,
    val rows: List<String>,
    val fragments: List<FragmentSnapshot>,
    /**
     * 预留字段，恒为空列表。类型保留键值对形状是为了不动既有作者面签名，但语义上
     * 已无任何生产者：构造非空即抛 [IllegalArgumentException]，降级成空列表同样被禁止。
     */
    val hud: List<Pair<String, String>>,
    val language: String,
) {
    init {
        require(generation >= 0L) { "generation 不得为负：$generation" }
        require(visibleRowBase >= 0) { "visibleRowBase 不得为负：$visibleRowBase" }
        require(hud.isEmpty()) { "hud 为预留字段，必须为空列表：$hud" }
    }

    /** 按片段标识取本拍片段；不存在返回 null。 */
    fun fragment(id: FragmentId): FragmentSnapshot? = fragments.firstOrNull { it.id == id }
}
