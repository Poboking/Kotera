package com.kotera.port.render.ir

import com.kotera.port.render.GlyphKey
import com.kotera.port.render.displaylist.DrawCmd
import com.kotera.port.render.glyph.CellMetrics
import com.kotera.port.render.glyph.GlyphEntry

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
    /**
     * 旧直连行顶回调（测试/无快照调用方）；生产接线改由 [publish] 传 `rowTops` 快照，
     * 编码器见快照非空就用快照，**不再回调读 View 字段**（CAP-11）。
     */
    rowTopPx: (row: Int) -> Int = { 0 },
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
                    contentLeftPx = snapshot.contentLeftPx,
                    shapeShiftPx = snapshot.shapeShiftPx,
                    frameClip = snapshot.frameClip,
                    rowTops = snapshot.rowTops,
                    lcdPlainBackground = snapshot.lcdPlainBackground,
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
     * @param lcdPlainBackground CAP-53：本帧正文背后是否为已知不透明纯底色（不含任何覆盖物）；
     *   缺省 false 保持灰度 AA，发布方只在场景确为纯底色时置 true。
     */
    fun publish(
        commands: List<DrawCmd>,
        generation: Long,
        backgroundColor: Int,
        images: FrameImages = FrameImages.EMPTY,
        contentLeftPx: Float = 0f,
        shapeShiftPx: Int = 0,
        frameClip: Clip = Clip.NONE,
        /** 本帧行顶快照（UI 线程当帧取，桥内**拷一份**后才交给泵线程，见 CAP-11）。 */
        rowTops: FloatArray = FloatArray(0),
        /** CAP-53：本帧正文背景纯底判据，随快照交泵线程交给编码器。 */
        lcdPlainBackground: Boolean = false,
    ): Boolean {
        // 拷进池内复用缓冲（禁止 alias 调用方的 commands）；FrameSnapshot 每帧一个包装对象，
        // 命令容器本身稳态不分配。
        val buffer = commandPool.acquire(commands)
        val snapshot = FrameSnapshot(
            commands = buffer,
            generation = generation,
            backgroundColor = backgroundColor,
            images = images,
            contentLeftPx = contentLeftPx,
            shapeShiftPx = shapeShiftPx,
            frameClip = frameClip,
            // 行顶数组必须脱离调用方（下一帧会覆盖同一只缓冲），DOUBLE-CHECK：空 = 不拷。
            rowTops = if (rowTops.isEmpty()) FloatArray(0) else rowTops.copyOf(),
            lcdPlainBackground = lcdPlainBackground,
        )
        val dropped = pump.publish(snapshot)
        commandPool.published(buffer, dropped)
        return dropped
    }

    val encodedFrames: Int get() = pump.encodedFrames

    val droppedFrames: Int get() = pump.droppedFrames

    val lastEncodeNanos: Long get() = pump.lastEncodeNanos
}
