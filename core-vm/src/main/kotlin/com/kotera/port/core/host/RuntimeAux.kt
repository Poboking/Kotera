package com.kotera.port.core.host

/**
 * 每 VM 一份的附属运行时状态容器（与 [com.kotera.port.core.vars.VariableStore] 同生命周期）。
 *
 * 为什么需要它：XML 文档池 / Map 池 / DataTable 池 / 图形缓冲 / Sprite 都是**跨调用存活**的
 * 进程级状态（原版是 `Program.*` 静态字段或 `GlobalStatic`），但移植版必须做到「一个 VM 实例
 * 一套状态」——测试并行、存档/读档重建、未来多开都不能串味。
 *
 * 设计取舍：不做强类型字段表，避免 `core.host` 反向依赖 `core.fn` 的具体类型；用**按名字取槽**
 * 的弱结构容器。槽一旦创建即固定类型，取错类型抛 [ClassCastException]（属于编程错误，不静默）。
 *
 * 用法：
 * ```
 * val pool = c.store.aux.slot("xml") { XmlPool() }
 * ```
 * 约定：槽名以所属能力家族为前缀（`xml` / `map` / `dt` / `gfx` / `sprite`），全小写。
 */
class RuntimeAux {
    /**
     * 槽表。`@PublishedApi` 只因 [slot] / [peek] 是 `inline`：调用点需要直接读写它。
     * 语义仍是「槽一旦创建即固定类型」—— 类型校验在下面两个函数里（审查 F3）。
     */
    @PublishedApi
    internal val slots = HashMap<String, Any>()

    /**
     * 取槽；不存在则用 [create] 建一个并存入。非线程安全：VM 单线程（ADR-003）。
     *
     * 泛型擦除下 `as T` 不做运行期检查，同名不同 T 的误用会延后到调用方解引用才
     * `ClassCastException`（栈指向无辜业务代码）。`reified` 让取槽当场比对并抛带槽名的错
     * （审查 F3）。注意比对的是**原始类**：`ArrayList<String>` 与 `ArrayList<Long>` 这类
     * 同一泛型的类型参数差异运行期无法区分（擦除），这里只拦「根本不是同一种对象」。
     */
    inline fun <reified T : Any> slot(name: String, create: () -> T): T {
        slots[name]?.let {
            if (it !is T) {
                throw ClassCastException(
                    "槽 '$name' 已存放 ${it::class.qualifiedName}，本处要求 ${T::class.qualifiedName.orEmpty()}",
                )
            }
            return it
        }
        val v = create()
        slots[name] = v
        return v
    }

    /** 只查不建；不存在返回 null。类型不符同 [slot] 当场抛（审查 F3）。 */
    inline fun <reified T : Any> peek(name: String): T? {
        val value = slots[name] ?: return null
        if (value !is T) {
            throw ClassCastException(
                "槽 '$name' 已存放 ${value::class.qualifiedName}，本处要求 ${T::class.qualifiedName.orEmpty()}",
            )
        }
        return value
    }

    /**
     * 清空全部槽（RESTART / 读档后重建运行时用），并逐个关闭实现 [AutoCloseable] 的槽。
     *
     * 为什么 clear 必须真的 close（SQLite 迁移，CONTRACT-SQLITE-MIGRATION §2）：`"sql"` 槽里的
     * `SqlSession` 持有真实 SQLite 连接 / 语句，原版在 `GlobalStatic.Reset()` 里调
     * `SqlManager.CloseAll()`（自改说明 :258-259）；只丢引用不 close 会漏连接与文件句柄。
     * 同一个容器还挂着 XML / Map / DT / 图形 / Sprite 池，凡是持有原生资源的槽都在这里收口。
     *
     * 次序刻意是**先摘表、再关闭**：close 实现里若重入 [clear] / [slot] / [peek]，看到的是空表，
     * 不会二次关闭 —— [clear] 因此天然幂等（第二次没有槽可关）。
     *
     * 失败口径：**逐个都尝试**，非 [AutoCloseable] 槽只丢弃；普通失败留首个（其余以
     * [Throwable.addSuppressed] 附在首个上），全部尝试完再抛。`OutOfMemoryError` 一律上抛
     * （JVM 已给不出继续分配的保证），且优先于普通失败抛出 —— 不把 OOM 伪装成普通 close 失败。
     */
    @Suppress("TooGenericExceptionCaught")
    fun clear() {
        val closing = slots.values.toList()
        slots.clear()
        var failure: Throwable? = null
        var oom: OutOfMemoryError? = null
        for (value in closing) {
            if (value !is AutoCloseable) continue
            try {
                value.close()
            } catch (e: OutOfMemoryError) {
                if (oom == null) oom = e
            } catch (t: Throwable) {
                val first = failure
                if (first == null) failure = t else first.addSuppressed(t)
            }
        }
        oom?.let { throw it }
        failure?.let { throw it }
    }

    fun slotNames(): Set<String> = slots.keys.toSet()
}
