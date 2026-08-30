package com.mtschoen.windowstream.viewer.connection

import com.mtschoen.windowstream.viewer.control.WindowDescriptor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WindowReopenPlannerTest {

    private fun descriptor(windowId: ULong, hwnd: Long) = WindowDescriptor(
        windowId = windowId,
        hwnd = hwnd,
        processId = 1234,
        processName = "notepad",
        title = "Untitled",
        physicalWidth = 1920,
        physicalHeight = 1080
    )

    @Test
    fun `maps previously open handles onto the fresh window ids a restarted server assigned`() {
        val plan = WindowReopenPlanner.plan(
            previousWindowHandles = listOf(1_000L, 2_000L),
            catalogue = listOf(descriptor(77UL, 2_000L), descriptor(42UL, 1_000L)),
            reconnectedToSameServer = true
        )
        assertEquals(listOf(42UL, 77UL), plan.windowIdsToReopen)
        assertEquals(emptyList<Long>(), plan.missingWindowHandles)
    }

    @Test
    fun `reports handles that are no longer in the catalogue`() {
        val plan = WindowReopenPlanner.plan(
            previousWindowHandles = listOf(1_000L, 9_999L),
            catalogue = listOf(descriptor(42UL, 1_000L)),
            reconnectedToSameServer = true
        )
        assertEquals(listOf(42UL), plan.windowIdsToReopen)
        assertEquals(listOf(9_999L), plan.missingWindowHandles)
    }

    @Test
    fun `an empty previous set produces an empty plan`() {
        val plan = WindowReopenPlanner.plan(
            previousWindowHandles = emptyList(),
            catalogue = listOf(descriptor(42UL, 1_000L)),
            reconnectedToSameServer = true
        )
        assertEquals(emptyList<ULong>(), plan.windowIdsToReopen)
        assertEquals(emptyList<Long>(), plan.missingWindowHandles)
    }

    @Test
    fun `an empty catalogue makes every previous handle missing`() {
        val plan = WindowReopenPlanner.plan(
            previousWindowHandles = listOf(1_000L, 2_000L),
            catalogue = emptyList(),
            reconnectedToSameServer = true
        )
        assertEquals(emptyList<ULong>(), plan.windowIdsToReopen)
        assertEquals(listOf(1_000L, 2_000L), plan.missingWindowHandles)
    }

    /**
     * Regression test for reopening windows on the wrong machine: HWNDs are only meaningful on
     * the server that issued them, so a reconnect that landed on a different server must never
     * replay the previous server's handles against the new one's catalogue, even when a handle
     * value happens to coincide with a window that really exists there.
     */
    @Test
    fun `reconnecting to a different server discards the plan even on a coincidental handle match`() {
        val plan = WindowReopenPlanner.plan(
            previousWindowHandles = listOf(1_000L, 2_000L),
            catalogue = listOf(descriptor(42UL, 1_000L), descriptor(77UL, 2_000L)),
            reconnectedToSameServer = false
        )
        assertEquals(emptyList<ULong>(), plan.windowIdsToReopen)
        assertEquals(emptyList<Long>(), plan.missingWindowHandles)
    }

    @Test
    fun `reconnecting to the same server still reopens as usual`() {
        val plan = WindowReopenPlanner.plan(
            previousWindowHandles = listOf(1_000L),
            catalogue = listOf(descriptor(42UL, 1_000L)),
            reconnectedToSameServer = true
        )
        assertEquals(listOf(42UL), plan.windowIdsToReopen)
    }
}
