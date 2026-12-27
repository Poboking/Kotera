package com.kotera.port.modgen

import org.junit.jupiter.api.BeforeEach
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 哨兵：`pack-mod` 侧的 [PackLimits] 必须与 app 导入端 `ModZipGuard` **同源同值**。
 *
 * 构建工具不依赖 `:app`（方向不能倒过来），所以常量只能在 modgen 侧复制一份；本测试读
 * `app/src/main/kotlin/com/kotera/port/android/ModZipGuard.kt` 的**源码文本**，按定义形态抽数值
 * 与 `PackLimits` 的声明比对。任一侧改了数值而另一侧没跟上 ⇒ 这里红。
 *
 * 除数值外还钉住**判据形态**（与 guard 的 `>` / 边界口径一致，而非只看常量）：
 * - 条目数闸是「开条目时 `entries >= MAX_ENTRIES` 就拒」⇒ 恰好 512 条为上限；
 * - 体积闸是严格 `>` ⇒ 恰好等于上限放行；
 * - 压缩比先过 `RATIO_MIN_BYTES` 门槛，再用乘法 `MAX_COMPRESSION_RATIO * archiveBytes` 比较
 *   （不是整数除法，避免边界差一）。
 */
class PackModLimitsSentinelTest {

    @BeforeEach
    fun requireSiblingSources() = assumeSiblingSources()


    @Test
    fun limitsStayInSyncWithAppGuardSource() {
        val root = repoRoot()
        fun guard(name: String): Long = GuardSourceLimits.of(root, SOURCES, name)
        assertEquals(guard("MAX_ENTRIES").toInt(), PackLimits.MAX_ENTRIES)
        assertEquals(guard("MAX_ENTRY_BYTES"), PackLimits.MAX_ENTRY_BYTES)
        assertEquals(guard("MAX_TOTAL_BYTES"), PackLimits.MAX_TOTAL_BYTES)
        assertEquals(guard("MAX_COMPRESSION_RATIO"), PackLimits.MAX_COMPRESSION_RATIO)
        assertEquals(guard("RATIO_MIN_BYTES"), PackLimits.RATIO_MIN_BYTES)
        assertEquals(guard("BYTES_PER_MIB"), PackLimits.BYTES_PER_MIB)
    }

    @Test
    fun guardDecisionFormsMatchPackSideSemantics() {
        val source = repoRoot().resolve(GUARD_SOURCE).readText()
        assertTrue(
            ENTRY_COUNT_CLAUSE.containsMatchIn(source),
            "guard 的条目数判据形态变了（不再是开条目时 entries >= MAX_ENTRIES），PackLimits 的边界口径要跟着核",
        )
        assertTrue(
            ENTRY_SIZE_CLAUSE.containsMatchIn(source),
            "guard 的单条目判据形态变了（不再是 entryBytes > MAX_ENTRY_BYTES）",
        )
        assertTrue(
            TOTAL_SIZE_CLAUSE.containsMatchIn(source),
            "guard 的整包判据形态变了（不再是 totalBytes > MAX_TOTAL_BYTES）",
        )
        assertTrue(
            RATIO_CLAUSE.containsMatchIn(source),
            "guard 的压缩比判据形态变了（不再是 totalBytes > RATIO_MIN_BYTES && " +
                "totalBytes > MAX_COMPRESSION_RATIO * archiveBytes）",
        )
    }

    private companion object {
        /** 待比对真源：导入端的闸（只读）。 */
        const val GUARD_SOURCE = "himera-runtime/src/main/kotlin/com/kotera/port/android/ModZipGuard.kt"

        /** D4 限额单一真相：guard 的 MAX_TOTAL_BYTES / BYTES_PER_MIB 是引用它的派生常量。 */
        const val LIMITS_SOURCE = "himera-runtime/src/main/kotlin/com/kotera/port/android/ModImportLimits.kt"

        /** 求值要同时读这两份源码（引用链不能断在对象前缀上）。 */
        val SOURCES = listOf(GUARD_SOURCE, LIMITS_SOURCE)

        val ENTRY_COUNT_CLAUSE = Regex("""entries >= MAX_ENTRIES""")
        val ENTRY_SIZE_CLAUSE = Regex("""entryBytes > MAX_ENTRY_BYTES""")
        val TOTAL_SIZE_CLAUSE = Regex("""totalBytes > MAX_TOTAL_BYTES""")
        val RATIO_CLAUSE = Regex(
            """totalBytes > RATIO_MIN_BYTES &&\s*totalBytes > MAX_COMPRESSION_RATIO \* archiveBytes""",
        )
    }
}
