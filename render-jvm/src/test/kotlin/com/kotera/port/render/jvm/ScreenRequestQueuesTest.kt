package com.kotera.port.render.jvm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScreenRequestQueuesTest {

    @Test
    fun drainPreservesKindOrderAndFifoWithinEachQueue() {
        val q = ScreenRequestQueues()
        q.tap(1, 2, 1)
        q.tap(3, 4, 2)
        q.pointer(10, 20)
        q.pointer(30, 40)
        q.scroll(5)
        q.scroll(-10)

        val events = ArrayList<String>()
        q.drain(
            onTap = { x, y, b -> events.add("tap:$x,$y,$b") },
            onPointer = { x, y -> events.add("ptr:$x,$y") },
            onScroll = { rows -> events.add("scr:$rows") },
        )

        assertEquals(
            listOf(
                "tap:1,2,1",
                "tap:3,4,2",
                "ptr:10,20",
                "ptr:30,40",
                "scr:5",
                "scr:-10",
            ),
            events,
        )
    }

    @Test
    fun drainIsIdempotentAndScrollZeroIsFiltered() {
        val q = ScreenRequestQueues()
        q.scroll(0)
        q.scroll(3)
        var scrolls = 0
        var others = 0
        q.drain(
            onTap = { _, _, _ -> others += 1 },
            onPointer = { _, _ -> others += 1 },
            onScroll = { scrolls += it },
        )
        assertEquals(3, scrolls)
        assertEquals(0, others)

        q.drain(
            onTap = { _, _, _ -> others += 1 },
            onPointer = { _, _ -> others += 1 },
            onScroll = { scrolls += it },
        )
        assertEquals(3, scrolls, "第二轮不得重复消费")
        assertEquals(0, others)
    }

    @Test
    fun callbacksEnqueueingDuringDrainAreConsumedInSameRound() {
        val q = ScreenRequestQueues()
        q.tap(1, 1, 1)
        val seen = ArrayList<String>()
        q.drain(
            onTap = { x, _, _ ->
                seen.add("tap:$x")
                if (x == 1) {
                    q.pointer(7, 8)
                    q.scroll(2)
                }
            },
            onPointer = { x, y -> seen.add("ptr:$x,$y") },
            onScroll = { rows -> seen.add("scr:$rows") },
        )
        assertEquals(listOf("tap:1", "ptr:7,8", "scr:2"), seen)
    }

    @Test
    fun pointerExitQueueDrainsToExitCallbackOncePerEnqueue() {
        val q = ScreenRequestQueues()
        q.pointerExit()
        q.pointerExit()
        var exits = 0
        q.drain(
            onTap = { _, _, _ -> },
            onPointer = { _, _ -> },
            onScroll = { },
            onPointerUp = { _, _ -> },
            onPointerExit = { exits++ },
        )
        assertEquals(2, exits, "每条 pointerExit 入队都必须排空到 onPointerExit")

        q.drain(
            onTap = { _, _, _ -> },
            onPointer = { _, _ -> },
            onScroll = { },
            onPointerUp = { _, _ -> },
            onPointerExit = { exits++ },
        )
        assertEquals(2, exits, "第二轮不得重复消费已排空的退出条目")
    }

    @Test
    fun blankTapDecisionMatchesMainWindowButtons() {
        // MainWindow.cs:806-823：等任意键时左/右提交，中键不动作；非任意键等待不补回车。
        assertEquals(false, blankTapMesSkip(awaitingAnyKey = true, button = HostInput.BUTTON_LEFT))
        assertEquals(true, blankTapMesSkip(awaitingAnyKey = true, button = HostInput.BUTTON_RIGHT))
        assertNull(blankTapMesSkip(awaitingAnyKey = true, button = HostInput.BUTTON_MIDDLE))
        assertNull(blankTapMesSkip(awaitingAnyKey = false, button = HostInput.BUTTON_LEFT))
    }
}
