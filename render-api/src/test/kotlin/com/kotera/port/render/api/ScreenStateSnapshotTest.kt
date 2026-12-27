package com.kotera.port.render.api

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** W4B B5：ScreenStateSnapshot.hud 是预留字段，构造期只允许空列表。 */
class ScreenStateSnapshotTest {

    @Test
    fun 空hud可构造() {
        val snapshot = snapshot()
        assertTrue(snapshot.hud.isEmpty())
    }

    @Test
    fun 非空hud拒构造并点名预留字段() {
        val error = assertFailsWith<IllegalArgumentException> {
            snapshot(hud = listOf("所持金" to "1200"))
        }
        assertTrue(error.message.orEmpty().contains("hud 为预留字段"), error.message.orEmpty())
    }

    private fun snapshot(hud: List<Pair<String, String>> = emptyList()): ScreenStateSnapshot =
        ScreenStateSnapshot(
            generation = 1L,
            screenKey = "sk",
            functionKey = "MENU",
            visibleRowBase = 0,
            rows = listOf("row"),
            fragments = emptyList(),
            hud = hud,
            language = "zh",
        )
}
