package com.kotera.port.core.plugin

import com.kotera.port.core.fn.NativeMethod

/**
 * `AiKeyProtect.dll` 在 ERB 侧暴露的 4 个方法（`AiKeySeal` / `AiKeyUnprotect` /
 * `AiKeySelfTest` / `AiDefaultConfig`）。
 *
 * 语义对齐上游：
 * - `AiKeySeal(plain, out)`：空明文 ⇒ 空串；否则加密后**当场解回比对**，一致才输出密文，
 *   否则输出空串（ERB 据此保留明文占位，不把 key 弄丢）；
 * - `AiKeyUnprotect(cipher, out)`：解不开（跨机/跨账户/坏密文）一律输出空串，不抛；
 * - `AiKeySelfTest(out)`：输出 `OK（密文 N 字符，可解回原值）｜Seal 正常(N)` 形态的
 *   自检文本，失败给 `FAIL: ...` / `｜Seal 不可用`（与上游同结构）；
 * - `AiDefaultConfig(api, key, model)`：读 `plugins/AiKeyBuiltin.txt`，按 [BuiltinAiConfig]
 *   解析 + 解码 key；文件缺失回落默认地址/模型与空 key。
 *
 * 上游把失败原因追加写到 `plugins/AiKeyProtect.log`；Android 侧端口内部按需打日志，
 * core 不碰文件系统。
 */
internal class PluginKeyMethods(
    private val vault: PluginKeyVaultPort,
    private val builtin: PluginBuiltinConfigPort,
) {

    private var cachedBuiltinText: String? = null
    private var cachedBuiltinConfig: BuiltinAiConfig = BuiltinAiConfig.FALLBACK

    /** `AiKeySeal(plain, out)`。 */
    val sealMethod: NativeMethod = NativeMethod { args ->
        if (args.size >= 2) args[1].strValue = sealVerified(args[0].strValue)
    }

    /** `AiKeyUnprotect(cipher, out)`。 */
    val unprotectMethod: NativeMethod = NativeMethod { args ->
        if (args.size >= 2) args[1].strValue = unprotectSafe(args[0].strValue)
    }

    /** `AiKeySelfTest(out)`。 */
    val selfTestMethod: NativeMethod = NativeMethod { args ->
        if (args.isNotEmpty()) args[0].strValue = selfTest()
    }

    /** `AiDefaultConfig(api, key, model)`：三个出参都写。 */
    val defaultConfigMethod: NativeMethod = NativeMethod { args ->
        if (args.size >= DEFAULT_CONFIG_ARGS) {
            val cfg = currentBuiltinConfig()
            args[0].strValue = cfg.api
            args[1].strValue = cfg.key
            args[2].strValue = cfg.model
        }
    }

    /** 加密并当场解回比对；任一步失败返回空串（上游 `Dpapi.Seal`）。 */
    private fun sealVerified(plain: String): String {
        if (plain.isEmpty()) return ""
        val sealed = runCatching { vault.seal(plain) }.getOrDefault("")
        val back = if (sealed.isEmpty()) "" else runCatching { vault.unprotect(sealed) }.getOrDefault("")
        return if (sealed.isNotEmpty() && back == plain) sealed else ""
    }

    private fun unprotectSafe(cipher: String): String {
        val trimmed = cipher.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching { vault.unprotect(trimmed) }.getOrDefault("")
    }

    /** 自检文本：结构与上游 `Dpapi.SelfTest` 一致（先 Protect/Unprotect，再 Seal 验往返）。 */
    private fun selfTest(): String {
        val encrypted = runCatching { vault.seal("ping") }.getOrDefault("")
        val first = if (encrypted.isEmpty()) {
            "FAIL: 加密失败"
        } else {
            val back = runCatching { vault.unprotect(encrypted) }.getOrDefault("")
            if (back == "ping") {
                "OK（密文 ${encrypted.length} 字符，可解回原值）"
            } else {
                "FAIL: 解不回原值（密文 ${encrypted.length} 字符，回读 ${back.length} 字符）"
            }
        }
        val sealed = sealVerified("ping")
        val second = if (sealed.isEmpty()) "｜Seal 不可用" else "｜Seal 正常(${sealed.length})"
        return first + second
    }

    /**
     * 读内置配置：端口返回同一份文本时复用上次解析结果（避免每回合重复解析）；
     * 文件缺失 / 读失败回落 [BuiltinAiConfig.FALLBACK]。
     */
    private fun currentBuiltinConfig(): BuiltinAiConfig {
        val text = runCatching { builtin.readText() }.getOrNull()
        return when {
            text == null -> BuiltinAiConfig.FALLBACK
            text == cachedBuiltinText -> cachedBuiltinConfig
            else -> BuiltinAiConfig.parse(text).also {
                cachedBuiltinText = text
                cachedBuiltinConfig = it
            }
        }
    }

    private companion object {
        const val DEFAULT_CONFIG_ARGS = 3
    }
}
