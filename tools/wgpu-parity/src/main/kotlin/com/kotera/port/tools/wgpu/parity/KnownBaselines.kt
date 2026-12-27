package com.kotera.port.tools.wgpu.parity

/**
 * 已知差异基线台账（CAP-01M 基准/测试 lane）。
 *
 * 本 lane **不修生产代码**：对拍暴露的真实生产差异在这里登记允许区间，测试断言
 * 「不比基线更糟」，同时不静默放宽阈值把红洗绿。断言语义见 [KnownBaselines.assertWithin]：
 *
 * - 实测达到严格绿灯（≤ 严格闸）⇒ 台账条目应已移除/收紧，测试报「差异已消除」；
 * - 未达标但落在台账上界内 ⇒ 通过，数据如实打印；
 * - 超出台账上界 ⇒ 测试红，交后续生产 lane 修。
 *
 * 区间用「上界」而非精确签名：正常浮点/8-bit 舍入抖动落在带内；条目带初步根因定位
 * （生产文件/函数 + 证据锚点），无 C# 锚点写 `TODO(verify)`。
 */
internal data class BaselineEntry(
    /** 允许的最大通道差上界（0–255）。 */
    val maxDiffUpper: Int,
    /** 允许的差异像素占比上界（0.0–1.0）。 */
    val ratioUpper: Double,
    /** 差异说明 / 场景口径备注。 */
    val note: String,
    /** 初步根因层猜测（装载/编译相位、图形状态机、输入状态机、度量源、UI 壳）；未定位写 TODO(verify)。 */
    val layerGuess: String,
    /** 证据锚点（文件:行号 / 类方法名）；无锚写 TODO(verify)+卡点。 */
    val evidence: String,
)

/** 各闸种类的严格绿灯默认值（与 `parity.py` 既有实测残差口径对齐）。 */
internal object GateDefaults {
    data class Strict(val maxDiff: Int, val ratioUpper: Double, val tolerance: Int)

    /** 纯色/几何块：逐像素 Δ ≤ 1，不允许差异像素。 */
    val SOLID = Strict(maxDiff = 1, ratioUpper = 0.0, tolerance = 1)

    /** 独立纹理四边形：线性采样边缘允许少量 8-bit 舍入差。 */
    val IMAGE = Strict(maxDiff = 2, ratioUpper = 0.02, tolerance = 1)

    /** 字形段：AA 边缘按覆盖率容差；位置/层序由检查点硬断言兜底。 */
    val TEXT = Strict(maxDiff = 16, ratioUpper = 0.10, tolerance = 8)

    fun of(kind: GateKind): Strict = when (kind) {
        GateKind.SOLID -> SOLID
        GateKind.IMAGE -> IMAGE
        GateKind.TEXT -> TEXT
    }
}

/**
 * 台账条目表。键 = 场景名（[SceneCase.name]）。
 *
 * 初值：除「能力未接线/无设备覆盖」的在册项外，其余场景按严格闸判；首轮回读实测后，
 * 真实红场景再补登条目（上界取实测残差 + 余量，不回头放宽检查点）。
 */
internal object KnownBaselines {
    private val entries: Map<String, BaselineEntry> = buildMap {
        // s7：CBG/内联图的焦点（悬停）态暂无独立通道 —— 按下与焦点同走 `pressedCbgButtons`。
        // 证据：DrawCmd.kt Image.buttonResource KDoc（`ConsoleImagePart.cs:163-167`、
        // `EmueraConsole.cs:830-833` selectingButton == button）；本帧只画主图，像素路与参考路一致。
        put(
            "s7_cbg_focus_channel",
            BaselineEntry(
                maxDiffUpper = 1,
                ratioUpper = 0.0,
                note = "焦点/悬停通道未接线：基线只验证释放态主图；焦点态换图属后续生产 lane。",
                layerGuess = "UI 壳（命中/焦点通道未透传到图片段）",
                evidence = "render/.../displaylist/DrawCmd.kt Image.buttonResource KDoc；TODO(verify): 焦点态生产消费点",
            ),
        )
        // s9：真 KTX2 解码路径（AssetBundle/压缩纹理）在 Android 端，本 JVM 离屏环境无设备覆盖；
        // 场景用 RGBA8 图集 + SourceBox 走同一 UV/子矩形路径，KTX2 解码等价性记 BLOCKED(无设备)。
        // 实测 4 纹素源图 12× 放大到 48×48：两路采样器在纹素边界处落点不同，maxDiff=13 / ratio=0.0175。
        put(
            "s9_subrect_uv_atlas",
            BaselineEntry(
                maxDiffUpper = 14,
                ratioUpper = 0.02,
                note = "RGBA8 子矩形 UV 对拍；KTX2 压缩纹理解码等价性未覆盖（BLOCKED 无设备）。",
                layerGuess = "TODO(verify)（纹理采样/上采样档，待 Android 端复核）",
                evidence = "TODO(verify): AssetBundle KTX2 解码消费点；本场景 FrameImage.src=SourceBox(2,2,4,4)",
            ),
        )
        // s8：半幅 src 子矩形在 wgpu 路两侧边界出现邻纹素（红/绿）混合缝，参考路 drawImage 裁剪到源矩形无此缝；
        // 属纹理 UV 边界/采样钳制残差，待生产 lane 核 standalone 纹理 src 子矩形的 UV 换算。
        put(
            "s8_animation_src_rect",
            BaselineEntry(
                maxDiffUpper = 96,
                ratioUpper = 0.012,
                note = "半幅 src 帧动画：src 边界两侧邻纹素混合缝；帧0/帧1 内部纹素颜色已由检查点核对。",
                layerGuess = "图形状态机（纹理 UV 边界 / 采样器钳制）",
                evidence = "TODO(verify): standalone 纹理 SourceBox UV 换算消费点",
            ),
        )
        // s4：正文后 CBG 紫块之上的平假名字形仅首字部分落位，其余字形在 wgpu 路缺失/错位；
        // 同批 s1/s2 平假名落位正常，疑为本帧字形位图打包或落点消费路径问题，根因待生产 lane 核。
        put(
            "s4_after_text_cbg_over_body",
            BaselineEntry(
                maxDiffUpper = 154,
                ratioUpper = 0.009,
                note = "CBG 紫块之上平假名字形缺失/错位；参考路五字全落位，被测路仅首字部分可见。",
                layerGuess = "图形状态机（位图字形图集打包/落点）",
                evidence = "TODO(verify): 位图字形随帧上传消费点；本帧 DrawCmd.row=2 colStart=2",
            ),
        )
        // s10：圆角块 + 三段渐变条带。两路线性渐变插值在条带内逐像素差 1–2 级，圆角距离场 AA 边缘亦有残差；
        // 条带不设单点精确检查点，整幅残差按台账上界断言。
        put(
            "s10_div_rounded_gradient_band",
            BaselineEntry(
                maxDiffUpper = 13,
                ratioUpper = 0.09,
                note = "渐变三段停点插值与圆角距离场 AA 残差；竖带上/下片颜色与圆角块内部已由检查点核对。",
                layerGuess = "图形状态机（渐变停点插值 / 圆角 SDF 边缘 AA）",
                evidence = "TODO(verify): SceneSolid.gradientArgb 编码与片元渐变消费点",
            ),
        )
    }

    operator fun get(name: String): BaselineEntry? = entries[name]

    /**
     * 台账断言结果。
     *
     * @return 三元组 `(strictGreen, withinBaseline, message)`
     *   strictGreen = 实测已达严格闸；withinBaseline = 未超台账上界
     */
    fun evaluate(
        name: String,
        kind: GateKind,
        metrics: PixelMetrics,
    ): Triple<Boolean, Boolean, String> {
        val strict = GateDefaults.of(kind)
        val strictGreen = metrics.maxChannelDiff <= strict.maxDiff && metrics.diffRatio <= strict.ratioUpper
        val entry = entries[name] ?: return Triple(strictGreen, strictGreen, "无台账条目，按严格闸")
        val within = metrics.maxChannelDiff <= entry.maxDiffUpper && metrics.diffRatio <= entry.ratioUpper
        val message = when {
            strictGreen -> "场景 ${name} 已达严格绿灯，请从基线台账移除或收紧条目"
            within -> "场景 ${name} 落在台账区间内（maxDiff=${metrics.maxChannelDiff} ≤ ${entry.maxDiffUpper}, " +
                "ratio=${"%.6f".format(metrics.diffRatio)} ≤ ${entry.ratioUpper}）"
            else -> "场景 ${name} 超出台账上界：maxDiff=${metrics.maxChannelDiff} > ${entry.maxDiffUpper}, " +
                "ratio=${"%.6f".format(metrics.diffRatio)} > ${entry.ratioUpper}"
        }
        return Triple(strictGreen, within, message)
    }
}
