package com.kotera.port.core.host

/**
 * 叙事文本叠层变换（NARR-1 批次 2a = CONTRACT-NARR1-FAMILY 批次 2 的引擎机制面）。
 *
 * 挂在 [LineBufferConsoleSink.print] 入口（全部叙事文本的唯一咽喉）：宿主注入实现后，
 * 每次打印先经本变换再进行缓冲；返回 `null` = 无译文，**放行原串引用**（不分配新串，
 * 关态零成本；miss 也是热路径，禁做重活）。译文是叠层——不改 ERB 源、不进存档、
 * 引擎游戏状态无感知，摘除注入即逐字节回到原版输出。
 *
 * ## 边界与口径
 *
 * - [apply] 收到的是**已插值后的打印片段**（`PRINTFORM` 的 `%…%` 已展开），与源 ERB
 *   字面量非 1:1——叠层缓存的键口径由宿主实现自定（BOARD NARR-1：先落「导入期批量预译 +
 *   叠层缓存」，纯文本字面量在运行期与源字面量逐字相同，插值行 miss 回退原文）。
 * - 选项/按钮文本同样走 print 口（[ButtonStringCreator] 产物），是否翻译由宿主实现按
 *   内容/上下文自行裁断，引擎不区分叙事与 UI 文本。
 * - 返回空串 = 按引擎既有空串语义忽略（[LineBufferConsoleSink.print] 空串直接 return）。
 * - 纯 JVM；实现方禁止在本回调里做阻塞 IO/长计算（打印在 VM 线程，§18.5）。
 *
 * TODO(verify)：本面是移植侧 RT2 自建机制面，原版 Emuera 无文本叠层可比；卡点 = 无官方
 * 对应物，只能以 NARR-1 契约判据与关态零漂移测试作依据。
 */
fun interface NarrTextTransform {

    /**
     * 对一条即将打印的文本求译文。
     *
     * @return 译文；`null` = 放行原文（不复制、不分配）。
     */
    fun apply(original: String): String?
}
