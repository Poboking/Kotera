/** C 档：引 mod-api jvmMain 的 ActionApi 族（ActionApi.kt），commonMain 不可见；keyOf 已去 Locale.ROOT。 */
package com.kotera.port.modtesting

import com.kotera.port.modapi.ActionApi
import com.kotera.port.modapi.ActionCandidate
import com.kotera.port.modapi.ActionConstraint
import com.kotera.port.modapi.ActionConstraintContext
import com.kotera.port.modapi.ActionHandler
import com.kotera.port.modapi.ActionProvider
import com.kotera.port.modapi.ActionSelectionContext
import com.kotera.port.modapi.EntityId
import com.kotera.port.modapi.FunctionApi
import com.kotera.port.modapi.ModCallArg
import com.kotera.port.modapi.ModFunction
import com.kotera.port.modapi.Registration
import com.kotera.port.modapi.RosterProjectionApi
/**
 * 台架内存三面（ModDX4-B6 之后的最小可实现面）：[InMemoryRoster] / [InMemoryActions] /
 * [InMemoryFunctions]，由 [BenchFaces.inMemory] 一次装到 [BenchFaces] 上。
 *
 * ## 定位：与 fail-closed 桩并存，不取代它
 *
 * 缺省台架（[TestRoster] / [TestActions] / [TestFunctions]）故意抛 [UnsupportedOperationException]：
 * 作者用例若隐式依赖某个未装配的能力面，必须在跑用例时炸掉，而不是拿到静默的 -1 / false / 空表
 * 之后把「引擎没接线」误当成「业务逻辑不对」（假绿来源见 [UnsupportedFaces] 顶部 KDoc）。
 * 这一层负控在册且被用例断言，**不改**。本文件给的是另一条路：作者显式声明「我这条用例就要这三面」，
 * 由作者自己承担语义责任，台架只提供**最小可用**的内存实现。
 *
 * ## 边界：这是台架实现，不是生产实现
 *
 * 三个类只做「注册/查询/调用」的函数级语义，production 那层的东西一概没有：没有仲裁器的
 * 冷却 / 每日与每行动者限额 / 预留 / 优先级分层 + 加权抽取，没有包作用域隔离，没有 per-mod
 * Registration 收集器与 onDisable 撤销，没有存档往返与世代持久化。写成「便宜的内存字典」，
 * 好让作者把**自家 Mod 的业务逻辑**（谁注册了什么、约束怎么短路、函数收到什么实参）跑通；
 * 要验真仲裁语义就按 [BenchFaces] 的 KDoc 注入 core-vm 真实现（`DecisionPipeline.of(...)`）。
 */
class InMemoryRoster(
    /**
     * 实体存在性 seam（F-M2-02）：生产 `RealCharaSlotProjector` 对不存在 / 未注册实体返回 -1
     * （core-vm `RealCharaSlotProjector.kt:177-180`），台架无内核，缺省 `{ true }` 保持
     * 「显式 project 即建档」的便利（[BenchFaces.inMemory] 无内核可传）。严格验真时注入
     * `{ it in knownIds }`：不存在的 id 直接返回 -1、不分配新行。
     *
     * 本桩**不模拟**实体存在性 / 包隔离 / 活动栈；要验真语义请注入 core-vm 的
     * `RealCharaSlotProjector`（见 [BenchFaces] KDoc）。
     */
    private val exists: (EntityId) -> Boolean = { true },
) : RosterProjectionApi {

    /** 投射表：插入序 = 尾部追加序，值是当前 charIndex（删行后整表重排）。 */
    private val rows = LinkedHashMap<EntityId, Int>()

    /** 行排列世代：只在 [unproject] 删行时递增（与生产面「尾部追加不递增」逐字同口径）。 */
    private var generation = 0L

    override fun project(id: EntityId): Int {
        rows[id]?.let { return it }
        // 对齐生产：新 id 先过存在性闸，不存在返回 -1 且不建档（旧实现无条件 rows.size 分配新行）。
        if (!exists(id)) return -1
        val charIndex = rows.size
        rows[id] = charIndex
        return charIndex
    }

    override fun unproject(id: EntityId): Boolean {
        if (rows.remove(id) == null) return false
        renumber()
        generation += 1
        return true
    }

    override val rosterGeneration: Long get() = generation

    /**
     * 世代校验换行号：严格对齐 [RosterProjectionApi.charIndexOfChecked] 的权威契约
     * （RosterProjectionApi.kt:54-59）—— 世代过期**或**未投射一律返回 -1，不抛异常。
     * 台架与生产面同口径：让「拿旧世代硬用」读成 -1 由调用方重新投射，不在台架自造一条
     * 生产面 / 契约面都没有的炸法（否则作者在台架上养成 try/catch 习惯，上真引擎语义分叉）。
     */
    override fun charIndexOfChecked(id: EntityId, expectedGeneration: Long): Int {
        if (expectedGeneration != generation) return -1
        return rows[id] ?: -1
    }

    /** 测试观测：当前已投射实体（按 charIndex 升序，即行排列序）。 */
    fun projectedEntities(): List<EntityId> = rows.keys.toList()

    /** 测试观测：某个实体的 charIndex（未投射 = -1）；不校验世代，只给断言用。 */
    fun charIndexOf(id: EntityId): Int = rows[id] ?: -1

    /** 删行后剩余行左移，保持 charIndex 与行排列序一致。 */
    private fun renumber() {
        val ordered = rows.keys.toList()
        rows.clear()
        ordered.forEachIndexed { index, id -> rows[id] = index }
    }
}

/**
 * 行动/事件仲裁面（[ActionApi]）的内存实现：按 domain 挂 provider、按 key 挂 handler 与约束，
 * 每次注册返回**真能撤销**的 [Registration]。
 *
 * 语义刻意停在「注册表」这一层：同名 key 后注册者覆盖先注册者（生产面由宿主收集器管命名冲突，
 * 台架不复制那条判据），撤销时只摘掉「自己装的那一份」，不会把后来覆盖它的实现顺手删掉。
 */
class InMemoryActions : ActionApi {

    /** domain ⇒ provider 列表（保持注册序；[candidatesFor] 按此序拼接）。 */
    private val providers = LinkedHashMap<String, MutableList<ActionProvider>>()

    /** handlerKey ⇒ 处理本体。 */
    private val handlers = LinkedHashMap<String, ActionHandler>()

    /** 约束 key ⇒ 谓词。 */
    private val constraints = LinkedHashMap<String, ActionConstraint>()

    override fun provide(domain: String, provider: ActionProvider): Registration {
        val list = providers.getOrPut(domain) { mutableListOf() }
        list += provider
        return registration {
            list.remove(provider)
            if (list.isEmpty()) providers.remove(domain)
        }
    }

    override fun on(handlerKey: String, handler: ActionHandler): Registration {
        handlers[handlerKey] = handler
        return registration {
            if (handlers[handlerKey] === handler) handlers.remove(handlerKey)
        }
    }

    override fun constraint(key: String, predicate: ActionConstraint): Registration {
        constraints[key] = predicate
        return registration {
            if (constraints[key] === predicate) constraints.remove(key)
        }
    }

    /** 测试驱动：把该 domain 全部 provider 的候选按注册序拼起来（不去重、不排序、不剪枝）。 */
    fun candidatesFor(context: ActionSelectionContext): List<ActionCandidate> =
        providers[context.domain].orEmpty().flatMap { it.provide(context) }

    /** 测试观测：该 handlerKey 是否已挂处理本体。 */
    fun hasHandler(handlerKey: String): Boolean = handlers.containsKey(handlerKey)

    /** 测试观测：取处理本体（未挂 = null）。 */
    fun handlerOf(handlerKey: String): ActionHandler? = handlers[handlerKey]

    /** 测试观测：该约束 key 是否已挂谓词。 */
    fun hasConstraint(key: String): Boolean = constraints.containsKey(key)

    /** 撤销动作包成 [Registration]（[Registration] 不是 fun interface，只能显式实现）。 */
    private fun registration(action: () -> Unit): Registration = object : Registration {
        override fun unregister() = action()
    }

    /** 测试驱动：跑一个约束（未注册 ⇒ 抛 [IllegalArgumentException]，拼错的 key 当场红）。 */
    fun evaluateConstraint(key: String, context: ActionConstraintContext): Boolean {
        val predicate = constraints[key]
            ?: throw IllegalArgumentException("InMemoryActions：约束 $key 未注册")
        return predicate.test(context)
    }
}

/**
 * ERB 可调函数面（[FunctionApi]）的内存实现：名字按大写归一取键，新增/替换双闸与 mod-api 的
 * 契约逐条对齐（[register] 重名抛 IAE、[override] 未注册抛 IAE、[has] 大小写不敏感）。
 *
 * 多给一个 [invoke] 只作**测试驱动入口**：生产侧由 CALLSHARP 语句层把实参转成 [ModCallArg] 数组
 * 交给函数本体，台架没有语句层，所以让用例自己喂实参数组、自己读回写出参。
 *
 * 撤销（v22 起；v35 双口）：[registerTracked] / [overrideTracked] 返回**真能撤销**的 [Registration]，
 * 语义对齐 `NativeMethodRegistry`（PluginMethods.kt 的 unregister / restore）——只在当前槽**仍是
 * 自己装的那一个**（引用相等）时移除 / 回滚到前一个实现，后来者已覆盖就 fail-closed 不动它；
 * `unregister()` 幂等，重复兑现是 no-op。旧 Unit 口（register/override）转调 tracked 但不返回回执。
 */
class InMemoryFunctions : FunctionApi {

    /** 大写归一名字 ⇒ 函数本体。 */
    private val functions = LinkedHashMap<String, ModFunction>()

    override fun registerTracked(name: String, function: ModFunction): Registration {
        val key = keyOf(name)
        require(key !in functions) { "InMemoryFunctions：$name 已注册（新增加重名，覆盖请走 override）" }
        functions[key] = function
        return registration {
            val stillMine = functions[key] === function
            if (stillMine) functions.remove(key)
            stillMine
        }
    }

    override fun overrideTracked(name: String, function: ModFunction): Registration {
        val key = keyOf(name)
        val previous = functions[key] ?: throw IllegalArgumentException(
            "InMemoryFunctions：$name 未注册，无法 override（拼错的名字不当新增处理）",
        )
        functions[key] = function
        return registration {
            val stillMine = functions[key] === function
            if (stillMine) functions[key] = previous
            stillMine
        }
    }

    // 二进制兼容旧口（Unit 描述符）：转调 tracked 并丢弃回执；台架用例若需撤销句柄请用 tracked 口。
    @Deprecated("二进制兼容保留：新代码用 registerTracked。", level = DeprecationLevel.WARNING)
    override fun register(name: String, function: ModFunction) {
        registerTracked(name, function)
    }

    @Deprecated("二进制兼容保留：新代码用 overrideTracked。", level = DeprecationLevel.WARNING)
    override fun override(name: String, function: ModFunction) {
        overrideTracked(name, function)
    }

    override fun has(name: String): Boolean = keyOf(name) in functions

    /** 测试驱动：调一个已注册函数（未注册 ⇒ 抛 [IllegalArgumentException]）。 */
    fun invoke(name: String, args: Array<ModCallArg> = emptyArray()) {
        val function = functions[keyOf(name)]
            ?: throw IllegalArgumentException("InMemoryFunctions：$name 未注册，调不到本体")
        function.call(args)
    }

    private fun keyOf(name: String): String = name.trim().uppercase()

    /**
     * 撤销句柄（与 core-vm `NativeFunctionApi` 同形）：一次成功撤销后即失效，重复 `unregister()` 是 no-op。
     * 这次没撤成（槽已被后续覆盖者换掉）时句柄保持有效，待覆盖者回滚后再撤仍能生效——
     * 链式覆盖逐层回滚靠的就是这一点。
     */
    private fun registration(revert: () -> Boolean): Registration = object : Registration {
        private var active = true

        override fun unregister() {
            if (!active) return
            if (revert()) active = false
        }
    }
}
