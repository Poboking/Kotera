package com.kotera.port.core.host

/**
 * 按**引用相等**（`===`）寻址的键值表，语义对齐 JVM `java.util.IdentityHashMap`。
 *
 * 与普通 [Map]（`HashMap`）的分界：本类用 `===` 比较键，**不调用键的 `equals`**——
 * 两个结构相等但不同实例的键会被视为不同键；只有同一引用（`===`）才命中。
 * 典型用途：以语句 / 对象实例为键的反查表（`GameSession.dataSectionStatementIndex`），
 * 结构相等的不同实例绝不能被合并（`ProcessRuntime.installDataSectionStatementIndex` 的
 * KDoc 明确要求引用相等，普通 `HashMap` 会错误合并不同语句实例）。
 *
 * 实现：内部以包装键 + `kotlin.collections.HashMap` 承载；包装键的 `equals` 走 `===`，
 * `hashCode` 取被包装键自身的 `hashCode`（仅用于哈希桶分布；碰撞时 `equals` 仍以引用
 * 相等裁决，正确性不依赖哈希唯一）。纯 commonMain 实现，不依赖 `java.util.*`。
 *
 * 仅暴露本仓用到的只读 [Map] 面与构造期 [put] / [set]；建表完成后运行期不再增删。
 */
class IdentityKeyMap<K : Any, V>(initialCapacity: Int = 16) : AbstractMap<K, V>() {

    private class IdentityKey<K : Any>(val key: K) {
        override fun equals(other: Any?): Boolean =
            other is IdentityKey<*> && key === other.key

        override fun hashCode(): Int = key.hashCode()
    }

    private class EntryView<K, V>(override val key: K, override val value: V) : Map.Entry<K, V>

    private val backing = HashMap<IdentityKey<K>, V>(initialCapacity)

    override val size: Int get() = backing.size

    override fun containsKey(key: K): Boolean = backing.containsKey(IdentityKey(key))

    override fun get(key: K): V? = backing[IdentityKey(key)]

    override val entries: Set<Map.Entry<K, V>> =
        backing.entries.map { (k, v) -> EntryView(k.key, v) }.toSet()

    /** 构造期写入（对齐 `IdentityHashMap.put`）；返回旧值，无则 null。 */
    fun put(key: K, value: V): V? = backing.put(IdentityKey(key), value)

    /** 构造期下标赋值，使 `out[key] = value` 与旧 `IdentityHashMap` 写法同形。 */
    operator fun set(key: K, value: V) {
        put(key, value)
    }
}
