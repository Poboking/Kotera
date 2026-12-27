package com.kotera.port.core.nativevm

import com.kotera.port.core.expr.OperatorCode
import com.kotera.port.core.loader.BootMetadata
import com.kotera.port.spi.FileStreamPort
import com.kotera.port.spi.TextCodecPort
import com.kotera.port.spi.jvm.JvmFileStreamPort
import com.kotera.port.spi.jvm.JvmTextCodecPort

/**
 * Kotlin 侧唯一的原生 `program.meta` 解析桥（热点 H10：库装载 / 开关 / 运算符名表 / 失败收口都在这里）。
 *
 * 语义边界：
 * - 仅在「默认 JVM 文件/文本端口 + `KOTERA_VM_NATIVE` 未关闭 + 非测试强制 Kotlin」时尝试原生；
 * - 原生只接受规范 v3 文本，任何不支持/可疑形态返回 null，本桥再返回 null 让
 *   [com.kotera.port.core.loader.BootMetadata.read] 回退 Kotlin 原路径（错误文案与严格 UTF-8 校验不变）；
 * - `auto` 档失败只一次性 stderr 提示，`strict` 档直接抛出（仅测试/诊断用）。
 */
internal object NativeBootMetaBridge {
    private object LoadState {
        val error: String?
        init {
            var err: String? = null
            val explicit = System.getProperty("kotera.vm.native.lib")?.takeIf { it.isNotBlank() }
                ?: System.getenv("KOTERA_VM_NATIVE_LIB")?.takeIf { it.isNotBlank() }
            try {
                if (explicit != null) {
                    System.load(explicit)
                } else {
                    val libName = System.mapLibraryName("kotera_vm_native")
                    val rel = listOf(
                        "crates/target/release/$libName",
                        "../crates/target/release/$libName",
                        "kotera-android/crates/target/release/$libName",
                    ).map { java.io.File(it) }.firstOrNull { it.isFile }
                    if (rel != null) System.load(rel.absolutePath) else System.loadLibrary("kotera_vm_native")
                }
            } catch (e: UnsatisfiedLinkError) {
                err = e.javaClass.name + ": " + (e.message ?: "")
            } catch (e: SecurityException) {
                err = e.javaClass.name + ": " + (e.message ?: "")
            }
            error = err
        }
    }

    private val offWords = setOf("0", "off", "false", "no", "kotlin", "none")

    private val engineMode: String? by lazy {
        System.getProperty("kotera.vm.native") ?: System.getenv("KOTERA_VM_NATIVE")
    }

    private val strictMode: Boolean by lazy {
        engineMode == "strict" ||
            System.getProperty("kotera.vm.native.strict") == "true" ||
            System.getenv("KOTERA_VM_NATIVE_STRICT") == "true"
    }

    private val metaEnabled: Boolean by lazy { engineMode?.lowercase() !in offWords }

    private val opNames: String by lazy { OperatorCode.entries.joinToString("\n") { it.name } }

    private var nativeParses = 0L
    private var warned = false

    /** 仅测试用：强制走 Kotlin 原路径，用于同进程 A/B 逐字段对拍。 */
    @Volatile
    internal var forceKotlinForTest: Boolean = false

    /** 诊断/测试读数：本进程内经原生完成解析+装配的次数（回退不计数）。 */
    internal fun nativeParsesForTest(): Long = synchronized(this) { nativeParses }

    internal fun resetForTest() {
        synchronized(this) {
            nativeParses = 0L
            warned = false
        }
    }

    /** 返回 null 表示原生库可用；否则为装载失败原因（仅测试/诊断）。 */
    internal fun checkNativeAvailableForTest(): String? = LoadState.error

    /**
     * 尝试走原生解析；返回 null 表示「应走 Kotlin 原路径」。非默认端口（如内存假端口）直接放弃原生，
     * 避免读错数据源或绕开调用方自定义的解码口径。
     */
    internal fun read(path: String, streams: FileStreamPort, text: TextCodecPort): BootMetadata? {
        val eligible = !forceKotlinForTest && metaEnabled &&
            streams is JvmFileStreamPort && text is JvmTextCodecPort
        return if (eligible) attempt(path) else null
    }

    private fun attempt(path: String): BootMetadata? {
        val loadErr = LoadState.error
        val raw = if (loadErr == null) {
            runCatching { NativeBootMetaApi.parseMeta(path, opNames) }.getOrNull()
        } else {
            null
        }
        val assembled = if (raw == null) null else runCatching { NativeBootMetaAssembler.assemble(raw) }
        val model = assembled?.getOrNull()
        return when {
            loadErr != null -> fail("原生库不可用: $loadErr")
            raw == null -> fallback("侧车解析失败: " + (NativeBootMetaApi.lastError() ?: "未知错误"))
            model == null -> {
                val e = assembled?.exceptionOrNull()
                fallback("原生结果装配失败: " + (e?.let { it.javaClass.name + ": " + (it.message ?: "") } ?: "未知错误"))
            }
            else -> {
                synchronized(this) { nativeParses++ }
                model
            }
        }
    }

    /** 库装载失败：auto 回退 Kotlin，strict 抛出（测试/诊断要能发现库没装上）。 */
    private fun fail(message: String): BootMetadata? {
        if (strictMode) throw IllegalStateException(message)
        return fallback(message)
    }

    /** 输入侧失败（坏格式/不支持形态）：必须回退 Kotlin 原路径，错误文案与校验口径逐字不变。 */
    private fun fallback(message: String): BootMetadata? {
        synchronized(this) {
            if (!warned) {
                warned = true
                System.err.println("[vm-native] $message（回退 Kotlin 原路径）")
            }
        }
        return null
    }
}
