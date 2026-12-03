package com.eratw.port.core.lineage.genetics

/**
 * 种族部件白名单（L2.1 genetics，CONTRACT-HIMERA-W3.md §2-L2.1）。
 *
 * 本特性为 W3 新增能力，契约只规定「部件集只能来自白名单」，未给语料 C# 锚；
 * 下列枚举项是本 lane 定义的最小通用种族部件集（兽耳 / 尾 / 角 / 翼 / 獠牙 / 爪 / 鳞 / 羽）。
 * 装配层（后续波次）若要扩项，必须先在本枚举登记，再由 [RaceParts.fromNames] 放行——
 * 禁止在调用方用字符串或裸整数绕过白名单。
 */
enum class Part {
    /** 兽耳 / 尖耳。 */
    EARS,

    /** 尾巴。 */
    TAIL,

    /** 角。 */
    HORNS,

    /** 翼。 */
    WINGS,

    /** 獠牙。 */
    FANGS,

    /** 爪。 */
    CLAWS,

    /** 鳞片。 */
    SCALES,

    /** 羽毛。 */
    FEATHERS,
    ;
}

/**
 * 部件白名单入口：[Part] 枚举本身即封闭白名单；[fromNames] 给装配层一个 fail-closed 的
 * 字符串解析口（未知名字直接抛 [IllegalArgumentException]，不静默丢弃）。
 */
object RaceParts {
    /** 全部合法部件；[Part.entries] 的不可变快照。 */
    val WHITELIST: Set<Part> = Part.entries.toSet()

    /**
     * 把外部名字（如存档侧车 / 装配配置里的字符串）解析成部件集合。
     * 名字大小写不敏感、首尾空白容忍；空白项与未知项一律 fail-closed。
     */
    fun fromNames(names: Collection<String>): Set<Part> {
        val out = LinkedHashSet<Part>()
        for (raw in names) {
            val name = raw.trim()
            require(name.isNotEmpty()) { "种族部件名不能为空" }
            val part = runCatching { Part.valueOf(name.uppercase()) }.getOrNull()
            require(part != null) {
                "未知种族部件：$name；合法白名单=${WHITELIST.joinToString(",") { it.name }}"
            }
            out.add(part)
        }
        return out
    }

    /**
     * 校验部件集合全部在白名单内。枚举类型天然封闭，此口供未来非枚举载体（如掩码解码）复用。
     */
    fun requireWhitelist(parts: Set<Part>) {
        val illegal = parts.filterNot { it in WHITELIST }
        require(illegal.isEmpty()) {
            "种族部件越出白名单：$illegal；合法白名单=${WHITELIST.joinToString(",") { it.name }}"
        }
    }
}
