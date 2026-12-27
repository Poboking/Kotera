package com.kotera.port.core.mod

import com.kotera.port.core.vars.VariableStore
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.MilestoneContext
import com.kotera.port.modapi.MilestoneHandler
import com.kotera.port.modapi.Registration

/**
 * 实体里程碑遍历器（FAMILY-READY M5 实体里程碑波；会话级一份、全链共享、纯 JVM 无静态
 * 可变全局）。
 *
 * ## 语义（引擎供机制）
 *
 * [sweep] = 每日一次的实体遍历：枚举角色表（`store.characters.count`，同
 * `ModWitnessFrameReader` / `DatingForensics` 的枚举先例）→ 经 `store.charaSlotProjector`
 * 取 [EntityId]（未投射的角色跳过，不发明身份）→ 对每个实体按注册序调全部 handler。
 * 日变判定与会话节拍归宿主（[sweep] 由宿主在 `DAY` 变化后的页边界调一次）；本类只在
 * 被叫到时做一轮、不做自己的定时。
 *
 * ## 失败隔离与开销
 *
 * 单 handler 抛异常：记 WARN（[logSink]）并继续下一个 handler / 下一个实体——一个 mod
 * 的 bug 不许掐掉别的 mod 的日拍观察（§18.4 注册隔离同口径）。无注册 handler 时
 * [sweep] 直接返回 0（先闸后建：连角色枚举都不发生）；角色未投射时同样零成本。
 */
class MilestoneRegistry {

    /** 失败隔离的日志面（宿主装配注入；缺省静默）。 */
    var logSink: (String) -> Unit = {}

    private data class Sink(val packageId: String, val handler: MilestoneHandler)

    private val handlers = ArrayList<Sink>()

    /** 是否有任何注册（宿主可据此跳过日变判定外的重活）。 */
    val hasHandlers: Boolean get() = handlers.isNotEmpty()

    /**
     * 注册一个每日 handler。
     *
     * @return 撤销句柄（幂等；只摘本次注册项，不误删同包后续注册）。
     */
    fun register(packageId: String, handler: MilestoneHandler): Registration {
        val sink = Sink(packageId, handler)
        handlers.add(sink)
        return object : Registration {
            override fun unregister() {
                handlers.remove(sink)
            }
        }
    }

    /**
     * 跑一轮遍历：对每个「已投射实体」的角色号按注册序调全部 handler。
     *
     * @return 实际派发的（实体 × handler）次数（0 = 无注册/无实体，零成本旁路）。
     */
    fun sweep(store: VariableStore, day: Long): Int {
        val projector = store.charaSlotProjector
        if (handlers.isEmpty() || projector == null) return 0
        val count = runCatching { store.characters.count }.getOrDefault(0)
        var dispatched = 0
        for (chara in 0 until count) {
            val raw = runCatching { projector.entityAt(chara) }.getOrNull() ?: 0L
            if (raw != 0L) {
                val context = MilestoneContext(entity = EntityId(raw), charaNo = chara, day = day)
                for (sink in handlers.toList()) {
                    runCatching { sink.handler.onDaily(context) }.onFailure { t ->
                        logSink(
                            "[${sink.packageId}][WARN] milestone 日拍 handler 异常已隔离 " +
                                "chara=$chara day=$day cause=${t::class.simpleName}: ${t.message}",
                        )
                    }
                    dispatched += 1
                }
            }
        }
        return dispatched
    }

    /** 摘除一个包的全部 handler（包卸载兜底；Registration 已能逐项撤）。 */
    fun evictPackage(packageId: String) {
        handlers.removeAll { it.packageId == packageId }
    }
}

/**
 * 里程碑作者面适配器（按包作用域）：`context.milestones` 的实现，委托会话级
 * [MilestoneRegistry] 并盖上归属包。
 */
class MilestoneApiAdapter(
    private val registry: MilestoneRegistry,
    private val packageId: String,
) : com.kotera.port.modapi.MilestoneApi {

    override fun onDaily(handler: MilestoneHandler): Registration =
        registry.register(packageId, handler)
}
