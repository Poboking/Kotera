package com.eratw.port.core.lineage.genetics

import com.eratw.port.core.mech.MechanicRng

/**
 * 基因合成的确定性随机源工厂（L2.1 genetics）。
 *
 * 合成器内部不自建任何随机源：所有随机数都来自 [MechanicRng]（W2 机制层唯一接缝，
 * 只读复用，禁改）。宿主（后续装配波次）注入本接口的实现，按合成种子产出一条独立确定性流；
 * 同一 (seed, 双亲摘要, 血统浓度) 必须在任意进程逐字段复现，因此实现方须保证：
 * 1. 同 seed 每次返回同序列的全新流，不得依赖调用顺序、时间或外部可变状态；
 * 2. 不同 seed 之间流相互独立，至少不得共享游标。
 *
 * 本 lane 只定义接口；生产实现（例如基于引擎确定性随机器的适配器）归装配层，
 * 见交付「需组长接线」。
 */
fun interface GeneticsSeedSource {
    /** 按合成种子产出一条确定性随机流；同 seed 必须逐次同序列。 */
    fun rngFor(seed: Long): MechanicRng
}
