package com.eratw.port.render.ir

import com.eratw.port.render.GlyphKey
import com.eratw.port.render.displaylist.DrawCmd
import com.eratw.port.render.glyph.CellMetrics
import com.eratw.port.render.glyph.GlyphEntry

/**
 * 控制台渲染层的**唯一帧出口**：`DrawCmd[] → FrameIR → sink`。
 *
 * 设计边界（高内聚低耦合）：
 * - 本类只认识 `DrawCmd` / `GlyphEntry` / `FrameIrSink`，不认识 Android、不认识 wgpu、不认识 Surface；
 *   视图侧只负责「装一次 sink」与「每帧 publish 一次」，不许自己攒线程或算图集。
 * - 命令表在 [publish] 当场拷进 [FrameCommandPool] 的复用缓冲：调用方的 `frameCmds` 是复用缓冲，
 *   跨线程编码必须拿快照，否则泵线程读到的是下一帧半成品（这是本桥存在的主要理由，不是可省的一次分配）。
 *   池内三只 `ArrayList`（双缓冲 + 一只在途）轮换、稳态不新建命令容器；泵编码结束即归还，
 *   发布方只取 FREE 槽，永不写泵已取走/正在编码的那只。
 * - 尺寸与行顶表在构造时固定；窗口尺寸/行高变了必须重建本桥（与视图的行缓存同一条重建纪律）。
 */
class FrameIrBridge(
    private val widthPx: Int,
    private val heightPx: Int,
    metrics: CellMetrics,
    rowTopPx: (row: Int) -> Int,
    entryOf: (GlyphKey, Int) -> GlyphEntry?,
    sink: FrameIrSink,
    dirty: FrameIrDirtyConfig = FrameIrDirtyConfig.DISABLED,
) {

    private val commandPool = FrameCommandPool()

    private val encoder = FrameIrEncoder(
        widthPx = widthPx,
        heightPx = heightPx,
        metrics = metrics,
        rowTopPx = rowTopPx,
        entryOf = entryOf,
        dirty = dirty,
    )

    private val pump = FrameIrPump(
        encode = { snapshot ->
            // 编码开始标记在途、结束（含异常）归还命令缓冲；归还发生在 sink 回调之前，
            // 故 sink 不得在 onFrame 里保留/改写 snapshot.commands（生产 sink 只读 generation）。
            commandPool.beginEncode(snapshot.commands)
            try {
                encoder.encode(
                    commands = snapshot.commands,
                    generation = snapshot.generation,
                    backgroundColor = snapshot.backgroundColor,
                    images = snapshot.images,
                )
            } finally {
                commandPool.release(snapshot.commands)
            }
        },
        sink = sink,
    )

    fun start() = pump.start()

    fun stop() = pump.stop()

    /**
     * 发布一帧（非阻塞）。返回是否丢弃了尚未编码的上一帧。
     *
     * @param images 本帧已解析的场景图（落点 + z 由视图侧定；缺省空 = 只画字形与色块）
     */
    fun publish(
        commands: List<DrawCmd>,
        generation: Long,
        backgroundColor: Int,
        images: FrameImages = FrameImages.EMPTY,
    ): Boolean {
        // 拷进池内复用缓冲（禁止 alias 调用方的 commands）；FrameSnapshot 每帧一个包装对象，
        // 命令容器本身稳态不分配。
        val buffer = commandPool.acquire(commands)
        val snapshot = FrameSnapshot(
            commands = buffer,
            generation = generation,
            backgroundColor = backgroundColor,
            images = images,
        )
        val dropped = pump.publish(snapshot)
        commandPool.published(buffer, dropped)
        return dropped
    }

    val encodedFrames: Int get() = pump.encodedFrames

    val droppedFrames: Int get() = pump.droppedFrames

    val lastEncodeNanos: Long get() = pump.lastEncodeNanos
}
