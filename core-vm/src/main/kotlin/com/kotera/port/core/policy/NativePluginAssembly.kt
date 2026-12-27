package com.kotera.port.core.policy

import com.kotera.port.core.compat.NativePluginConfigField
import com.kotera.port.core.compat.NativePluginDescriptor

/**
 * NativePlugin 装配层：把「清单 + 本次启用集合」投影成编译期/运行期共用的结果。
 *
 * 这是 [NativePluginDescriptor] 的唯一消费入口。erbcc / app 一律经本对象拿到同一份判定：
 *
 * - [activePlugins]：启用插件的描述符，erbcc 按 [NativePluginDescriptor.constOverrides]
 *   做常量覆盖，宿主按 [NativePluginDescriptor.transportId] 注册适配器；
 * - [constOverrides]：启用插件的编译期常量覆盖，erbcc 在不改磁盘语料的前提下中和硬编码 key；
 * - [unknownIds]：启用集合里清单未登记的 id，调用方必须判红。
 *
 * **与 ERB 禁载的关系（PLUGIN-ENABLE-1，2026-12-04）**：本对象只管插件装配，不从「未启用」
 * 反推任何禁载/缺席位。禁载由**账本同一个布尔**派生（[com.kotera.port.core.compat.NativePluginData
 * .DERIVED_ERB_DISABLE_RULES]：`enabled: false` 插件的 erbPathPrefixes），在 erbcc 侧恒生效。
 * 于是「启用状态」只有一个真源，而消费它的两条链（适配器装配 / 编译期禁载）各自从账本取，
 * 不再互相推导 —— 也就不会出现「改了一处、另一处没跟上」的静默失效。
 */
object NativePluginAssembly {

    data class Result(
        val activePlugins: List<NativePluginDescriptor>,
        val constOverrides: Map<String, String>,
        val unknownIds: List<String>,
    ) {
        val ok: Boolean get() = unknownIds.isEmpty()
    }

    /**
     * 解析构建期/宿主传入的启用集合。`none/off/0/false` 与空白都视为空表；
     * 其余按逗号分隔、去空白、小写归一。格式本身不在这里判红 —— 未知 id 交给
     * [resolve] 的 [Result.unknownIds] 统一报，避免两处各写一套错误口径。
     */
    fun parseEnabledIds(raw: String?): Set<String> {
        val trimmed = raw?.trim().orEmpty()
        val emptyTokens = setOf("none", "off", "0", "false")
        if (trimmed.isEmpty() || trimmed.lowercase() in emptyTokens) return emptySet()
        return trimmed.split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /**
     * 纯函数装配。描述表顺序决定输出顺序，不引入额外排序，保证编译清单与宿主日志可逐条对账。
     *
     * 两个启用插件若声明了同名常量覆盖，直接判红：那意味着两份清单在抢同一个语料常量，
     * 静默选一边会让产物语义依赖列表顺序，属于必须显式修的清单冲突。
     */
    fun resolve(
        descriptors: List<NativePluginDescriptor>,
        enabledIds: Set<String>,
    ): Result {
        val known = descriptors.map { it.id.lowercase() }.toSet()
        val normalizedEnabled = enabledIds.map { it.trim().lowercase() }.toSet()
        val unknown = (normalizedEnabled - known).sorted()

        val active = descriptors.filter { it.id.lowercase() in normalizedEnabled }
        val overrides = LinkedHashMap<String, String>()
        val owners = LinkedHashMap<String, String>()
        active.forEach { plugin ->
            plugin.constOverrides.forEach { (name, value) ->
                val previousOwner = owners[name]
                require(previousOwner == null) {
                    "NativePlugin 清单冲突：常量 $name 同时被 $previousOwner 与 ${plugin.id} 覆盖"
                }
                owners[name] = plugin.id
                overrides[name] = value
            }
        }

        return Result(
            activePlugins = active,
            constOverrides = overrides.toMap(),
            unknownIds = unknown,
        )
    }

    /** 设置页文案/配置面按 descriptor 的字段 id 渲染；这里只做形状校验，不碰 SharedPreferences。 */
    fun configFieldsOf(plugin: NativePluginDescriptor): List<NativePluginConfigField> = plugin.configFields
}
