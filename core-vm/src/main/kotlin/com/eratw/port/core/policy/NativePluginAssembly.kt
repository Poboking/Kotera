package com.eratw.port.core.policy

import com.eratw.port.core.compat.NativePluginConfigField
import com.eratw.port.core.compat.NativePluginDescriptor

/**
 * NativePlugin 装配层：把「清单 + 本次启用集合」投影成编译期/运行期共用的四份结果。
 *
 * 这是 [NativePluginDescriptor] 的唯一消费入口。`DisabledErbPatchCatalog` 不再承担
 * 「哪个插件被禁用」的真相，只在无装配结果的旧调用点作兼容缺省；app / erbcc 一律
 * 经本对象拿到同一份判定：
 *
 * - [disabledEntries]：未启用插件的 ERB 禁载条目，直接喂 [ErbPatchPolicy.isExcluded]；
 * - [absentMethods]：未启用插件的 CALLSHARP 名字，宿主打进策略缺席位静默空转；
 * - [activePlugins]：启用插件的描述符，宿主按 [NativePluginDescriptor.transportId] 注册适配器；
 * - [constOverrides]：启用插件的编译期常量覆盖，erbcc 在不改磁盘语料的前提下中和硬编码 key。
 *
 * 启用集合为空 ⇒ [disabledEntries] 与当前 `DisabledErbPatchCatalog.all` 等价，
 * 出厂禁用档行为零变化；启用集合含未知 id ⇒ [unknownIds] 非空，调用方必须判红，
 * 不许把拼写错误静默当成「插件没写」。
 */
object NativePluginAssembly {

    data class Result(
        val disabledEntries: List<ErbPatchPolicy.Entry>,
        val absentMethods: List<String>,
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
        val disabled = descriptors.filter { it.id.lowercase() !in normalizedEnabled }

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
            disabledEntries = disabled.map {
                ErbPatchPolicy.Entry(
                    id = it.id,
                    erbPathPrefixes = it.erbPathPrefixes,
                    nativeMethodNames = it.nativeMethods,
                )
            },
            absentMethods = disabled.flatMap { it.nativeMethods }.distinct(),
            activePlugins = active,
            constOverrides = overrides.toMap(),
            unknownIds = unknown,
        )
    }

    /** 设置页文案/配置面按 descriptor 的字段 id 渲染；这里只做形状校验，不碰 SharedPreferences。 */
    fun configFieldsOf(plugin: NativePluginDescriptor): List<NativePluginConfigField> = plugin.configFields
}
