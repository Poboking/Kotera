package com.kotera.port.core.patch

/**
 * 屏声明侧车指针（`RT2MANIFEST/9` 的 `screens` 段，恒 2 行）。
 *
 * 只记录文件名与内容摘要，不内嵌屏声明本身：读侧拿到指针后由装载相位按 [fileName] 读同目录
 * 侧车、按 [sha256] 校验字节内容，再交给 `ScreenManifestCodec` 解码（结构合法的判定归
 * 解码器，本类只做格式 fail-closed）。
 *
 * 文件名必须与包名绑定（`<packageId>.screens`，由 [ModuleDescriptor] 构造期再核一次包名），
 * 摘要必须是 64 位小写十六进制，不接受大写、短写或空白。
 */
data class ScreenManifestRef(
    val fileName: String,
    val sha256: String,
) {
    init {
        require(fileName.isNotEmpty()) { "screens 段文件名不能为空" }
        require(fileName.endsWith(SUFFIX)) { "screens 段文件名必须以 $SUFFIX 收口：$fileName" }
        require(HEX_SHA256.matches(sha256)) {
            "screens 段 sha256 必须是 64 位小写十六进制：$sha256"
        }
    }

    private companion object {
        /** 侧车固定后缀（与 `RT2SCREENS/1` 的落盘命名一致）。 */
        const val SUFFIX = ".screens"

        /** 64 位小写十六进制摘要（不放过大写与短写）。 */
        val HEX_SHA256 = Regex("[0-9a-f]{64}")
    }
}
