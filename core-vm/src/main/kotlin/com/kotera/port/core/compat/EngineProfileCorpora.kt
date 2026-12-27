package com.kotera.port.core.compat

/**
 * 测试装置（:core-vm-testkit）跨模块读取语料身份生成物的最小公开门面。
 *
 * [EngineProfileData] 是 devtools/gen_engine_profiles.py 生成的超大对象（文件头 DO NOT EDIT，
 * 且带 detekt LargeClass 存量），不整体升 public；测试装置只需语料根目录名与认根标记，
 * 故在此暴露两个字符串视图，避免把生成类型泄漏到模块外。
 */
data class EngineCorpusView(
    val rootDir: String,
    val markerFile: String?,
)

object EngineProfileCorpora {
    /** 按语料版本 id 取身份视图；未知 id 返回 null（调用方据此显式失败，不静默回落）。 */
    fun corpus(id: String): EngineCorpusView? =
        EngineProfileData.CORPORA[id]?.let { EngineCorpusView(it.rootDir, it.markerFile) }

    /** 生成物内全部语料版本 id（用于错误文案列出可用键）。 */
    fun corpusKeys(): Set<String> = EngineProfileData.CORPORA.keys
}
