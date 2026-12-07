package com.eratw.port.modapi

/**
 * 宿主桥的极窄契约（ADR-015 S3 / §23.4 壳层能力探测）。
 *
 * 这几个接口回答同一个问题：**宿主（app 壳层）如何在不 import 任何业务 mod 具体类的前提下，
 * 用上业务 mod 愿意暴露的能力**。宿主只认识这里的接口名与几个纯数据签名，具体实现、业务口径、
 * 设置键、域名字符串全留在各业务 mod 自己的包里（铁律 11：语义收敛在拥有它的类）。
 *
 * 纪律：本文件只放「宿主必须认识的最小面」——不放任何业务类型（SuccessionView 之类一律不进
 * 契约层）、不给默认实现、不读设置、不持状态；新增成员必须先证明宿主真的需要它。
 */

/**
 * 家督继任的壳层桥（ADR-015 S3 手动继任的玩家入口）。
 *
 * 设置页只经这七个纯 JVM 方法读值与下动作：宿主不认识作者面类型、也不硬编码「哪个包提供继任」
 * 或「哪个模式名算手动」——那两者的业务口径全归实现方。
 */
interface HeirSelectionBridge {

    /** 本包当前继任模式原文（如 manual / eldest / youngest）；无值 / 未装配返回 null。 */
    fun successionMode(): String?

    /** 是否允许玩家在设置页手动指定（业务口径归实现方自己，宿主不硬编码模式名判断）。 */
    fun isManualSuccession(): Boolean

    /** 当前可选继任者（实现方保证确定性顺序）。 */
    fun candidates(): List<EntityId>

    /** 候选的显示名；缺名的 id 可以不在返回表里（UI 按 id 回落）。 */
    fun displayNames(ids: Collection<EntityId>): Map<EntityId, String>

    /** 指定继任者；返 false = 实现方按自己的口径拒绝（非手动规则 / 非法候选）。 */
    fun chooseSuccessor(successor: EntityId): Boolean

    /** 清除手动指定（交回当前继承规则）；返 false = 实现方拒绝。 */
    fun clearSuccessor(): Boolean

    /** 本局已指定的继任者；未指定返回 null。 */
    fun pendingSuccessor(): EntityId?
}

/** 能提供家督继任桥的载体：宿主按能力探测（不认包名）。 */
interface HeirSelectionCapable {

    /** 本载体的继任桥；实现方必须保证任何时点调用都不抛（壳层探测先于业务装配）。 */
    val heirSelectionBridge: HeirSelectionBridge
}

/**
 * 嵌套仲裁驱动：宿主把这个回调交给业务 mod，由 mod 在自己认为需要的时机发起一次嵌套轮解析。
 *
 * 与业务 mod 内部的驱动缝同形，但宿主只认识本类型 ⇒「宿主如何告诉 mod 去跑一轮」不再需要
 * app 依赖 mod 的具体类。
 */
fun interface NestedDecisionDriver {

    /** 宿主跑一轮 [domain] 域仲裁（[metadata] 原样透传），报告由宿主自行消费。 */
    fun resolve(domain: String, metadata: Map<String, String>)
}

/** 能接嵌套仲裁驱动的载体。 */
interface NestedArbitrationCapable {

    /** 绑定驱动（null = 解绑）；实现方保证幂等覆写、不抛。 */
    fun bindDecisionDriver(driver: NestedDecisionDriver?)
}

/**
 * 能声明「本 mod 参与页边界外轮仲裁的域」的载体。
 *
 * 外轮域清单由载体自己声明、宿主按 packageId 升序拼接 ⇒ 宿主不需要知道任何域名字符串常量；
 * 一个载体都不声明时清单为空表 = 外轮完全旁路（与「无候选 = 旁路」同语义）。
 */
interface OuterRoundDomainProvider {

    /** 本 mod 参与页边界外轮仲裁的域列表（保持确定性顺序）。 */
    fun outerRoundDomains(): List<String>
}
