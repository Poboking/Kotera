package com.eratw.port.core.appearance

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 判据⑤：扫描本包**主源**源码文件，断言没有任何 Android 平台引用（纯 JVM 核）。
 *
 * 这里直接读盘上的 .kt 源文件文本逐行匹配，而不是只在注释里声明；
 * 测试源集自身为了构造匹配正则会出现该字面量，故只扫 main 源目录。
 */
class AppearanceNoAndroidApiTest {

    @Test
    fun `appearance 主源源码无 android 平台引用`() {
        val dir = resolveMainDir()
        val ktFiles = dir.walkTopDown().filter { it.isFile && it.extension == KT_EXTENSION }.toList()
        assertTrue(ktFiles.isNotEmpty(), "未找到 appearance 主源 kt 文件：${dir.absolutePath}")

        val violations = mutableListOf<String>()
        for (file in ktFiles) {
            val lines = file.readText(Charsets.UTF_8).lineSequence().toList()
            lines.forEachIndexed { index, line ->
                if (ANDROID_REF.containsMatchIn(line)) {
                    violations += "${file.name}:${index + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            violations.isEmpty(),
            "appearance 主源发现 Android 平台引用（纯 JVM 禁触）：\n${violations.joinToString("\n")}",
        )
    }

    private fun resolveMainDir(): File {
        val userDir = File(System.getProperty(USER_DIR_PROPERTY))
        val directSuffix = "src/main/kotlin/com/eratw/port/core/appearance"
        val candidates = listOf(
            File(userDir, directSuffix),
            File(userDir, MAIN_RELATIVE_PATH),
            File(userDir.parentFile ?: userDir, MAIN_RELATIVE_PATH),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("找不到 appearance 主源目录，user.dir=${userDir.absolutePath}")
    }

    private companion object {
        const val KT_EXTENSION = "kt"
        const val USER_DIR_PROPERTY = "user.dir"
        const val MAIN_RELATIVE_PATH = "core-vm/src/main/kotlin/com/eratw/port/core/appearance"
        val ANDROID_REF = Regex("""\bandroid\.""")
    }
}
