package com.mtschoen.windowstream.viewer.xr

import com.mtschoen.windowstream.viewer.control.StallCause
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpatialWindowManagerTest {

    private fun manager() = SpatialWindowManager()

    private fun SpatialWindowManager.add(windowId: ULong, streamId: Int = windowId.toInt()) =
        addPanel(
            windowId = windowId,
            streamId = streamId,
            title = "Window $windowId",
            contentWidthPixels = 1920,
            contentHeightPixels = 1080,
        )

    @Test
    fun `starts empty`() {
        val manager = manager()
        assertTrue(manager.panels.value.isEmpty())
        assertTrue(manager.openWindowIds.value.isEmpty())
        assertFalse(manager.isOpen(1uL))
    }

    @Test
    fun `addPanel adds a panel and marks the window open`() {
        val manager = manager()
        manager.add(7uL, streamId = 42)

        val panel = manager.panels.value.single()
        assertEquals(7uL, panel.windowId)
        assertEquals(42, panel.streamId)
        assertEquals("Window 7", panel.title)
        assertEquals(1920, panel.contentWidthPixels)
        assertFalse(panel.minimized)
        assertEquals(1.0f, panel.scale)
        assertTrue(manager.isOpen(7uL))
        assertEquals(setOf(7uL), manager.openWindowIds.value)
    }

    @Test
    fun `addPanel is idempotent per window`() {
        val manager = manager()
        manager.add(7uL, streamId = 1)
        manager.add(7uL, streamId = 2)

        assertEquals(1, manager.panels.value.size)
        assertEquals(1, manager.panels.value.single().streamId)
    }

    @Test
    fun `addPanel preserves spawn order across windows`() {
        val manager = manager()
        manager.add(1uL)
        manager.add(2uL)
        manager.add(3uL)

        assertEquals(listOf(1uL, 2uL, 3uL), manager.panels.value.map { it.windowId })
        assertEquals(setOf(1uL, 2uL, 3uL), manager.openWindowIds.value)
    }

    @Test
    fun `removePanel removes an existing panel`() {
        val manager = manager()
        manager.add(1uL)
        manager.add(2uL)

        manager.removePanel(1uL)

        assertEquals(listOf(2uL), manager.panels.value.map { it.windowId })
        assertEquals(setOf(2uL), manager.openWindowIds.value)
        assertFalse(manager.isOpen(1uL))
    }

    @Test
    fun `removePanel for an unknown window is a no-op`() {
        val manager = manager()
        manager.add(1uL)

        manager.removePanel(99uL)

        assertEquals(listOf(1uL), manager.panels.value.map { it.windowId })
    }

    @Test
    fun `toggleMinimize flips the flag and returns the new value`() {
        val manager = manager()
        manager.add(1uL)

        assertEquals(true, manager.toggleMinimize(1uL))
        assertTrue(manager.panels.value.single().minimized)

        assertEquals(false, manager.toggleMinimize(1uL))
        assertFalse(manager.panels.value.single().minimized)
    }

    @Test
    fun `toggleMinimize on an unknown window returns null and changes nothing`() {
        val manager = manager()
        manager.add(1uL)

        assertNull(manager.toggleMinimize(99uL))
        assertFalse(manager.panels.value.single().minimized)
    }

    @Test
    fun `adjustScale changes only the matching panel`() {
        val manager = manager()
        manager.add(1uL)
        manager.add(2uL)

        manager.adjustScale(1uL, SpatialPanelLayout.SCALE_STEP)

        val byId = manager.panels.value.associateBy { it.windowId }
        assertEquals(1.0f + SpatialPanelLayout.SCALE_STEP, byId.getValue(1uL).scale)
        assertEquals(1.0f, byId.getValue(2uL).scale)
    }

    @Test
    fun `adjustScale clamps at the bounds`() {
        val manager = manager()
        manager.add(1uL)

        manager.adjustScale(1uL, 100f)
        assertEquals(SpatialPanelLayout.MAX_SCALE, manager.panels.value.single().scale)

        manager.adjustScale(1uL, -100f)
        assertEquals(SpatialPanelLayout.MIN_SCALE, manager.panels.value.single().scale)
    }

    @Test
    fun `adjustScale on an unknown window leaves panels untouched`() {
        val manager = manager()
        manager.add(1uL)

        manager.adjustScale(99uL, 1f)

        assertEquals(1.0f, manager.panels.value.single().scale)
    }

    @Test
    fun `updateDimensions updates only the matching panel`() {
        val manager = manager()
        manager.add(1uL)
        manager.add(2uL)

        manager.updateDimensions(1uL, 1280, 720)

        val byId = manager.panels.value.associateBy { it.windowId }
        assertEquals(1280, byId.getValue(1uL).contentWidthPixels)
        assertEquals(720, byId.getValue(1uL).contentHeightPixels)
        assertEquals(1920, byId.getValue(2uL).contentWidthPixels)
    }

    @Test
    fun `updateDimensions on an unknown window leaves panels untouched`() {
        val manager = manager()
        manager.add(1uL)

        manager.updateDimensions(99uL, 1280, 720)

        assertEquals(1920, manager.panels.value.single().contentWidthPixels)
    }

    @Test
    fun `setStalled marks the matching panel stalled and clears on resume`() {
        val manager = manager()
        manager.add(windowId = 5uL, streamId = 4)
        manager.add(windowId = 6uL, streamId = 5)

        manager.setStalled(streamId = 4, stalled = true, cause = StallCause.SourceStalled)

        val stalledPanel = manager.panels.value.single { it.streamId == 4 }
        val unstalledPanel = manager.panels.value.single { it.streamId == 5 }
        assertTrue(stalledPanel.isStalled)
        assertEquals(StallCause.SourceStalled, stalledPanel.stallCause)
        assertFalse(unstalledPanel.isStalled)
        assertNull(unstalledPanel.stallCause)

        manager.setStalled(streamId = 4, stalled = false, cause = null)

        val resumedPanel = manager.panels.value.single { it.streamId == 4 }
        assertFalse(resumedPanel.isStalled)
        assertNull(resumedPanel.stallCause)
    }

    @Test
    fun `setStalled for an unknown streamId leaves panels unchanged`() {
        val manager = manager()
        manager.add(windowId = 1uL, streamId = 1)

        manager.setStalled(streamId = 99, stalled = true, cause = StallCause.SourceStalled)

        val panel = manager.panels.value.single()
        assertFalse(panel.isStalled)
        assertNull(panel.stallCause)
    }

    @Test
    fun `markPendingClose marks an open panel as pending close`() {
        val manager = manager()
        manager.add(1uL)
        manager.add(2uL)

        assertTrue(manager.markPendingClose(1uL))
        assertTrue(manager.isPendingClose(1uL))
        assertFalse(manager.isPendingClose(2uL))

        val panel = manager.panels.value.single { it.windowId == 1uL }
        assertTrue(panel.isPendingClose)
    }

    @Test
    fun `markPendingClose on an unknown window returns false and leaves panels untouched`() {
        val manager = manager()
        manager.add(1uL)

        assertFalse(manager.markPendingClose(99uL))
        assertFalse(manager.isPendingClose(1uL))
        assertFalse(manager.isPendingClose(99uL))
    }

    @Test
    fun `cancelPendingClose clears the pending close flag`() {
        val manager = manager()
        manager.add(1uL)
        manager.markPendingClose(1uL)
        assertTrue(manager.isPendingClose(1uL))

        assertTrue(manager.cancelPendingClose(1uL))
        assertFalse(manager.isPendingClose(1uL))

        val panel = manager.panels.value.single { it.windowId == 1uL }
        assertFalse(panel.isPendingClose)
    }

    @Test
    fun `cancelPendingClose on an unknown window returns false and leaves panels untouched`() {
        val manager = manager()
        manager.add(1uL)

        assertFalse(manager.cancelPendingClose(99uL))
        assertFalse(manager.isPendingClose(1uL))
    }

    @Test
    fun `addPanel on an already open pending-close panel cancels pending close`() {
        val manager = manager()
        manager.add(1uL)
        manager.markPendingClose(1uL)
        assertTrue(manager.isPendingClose(1uL))

        manager.add(1uL)
        assertFalse(manager.isPendingClose(1uL))
        assertEquals(1, manager.panels.value.size)
    }

    @Test
    fun `isMinimized returns true when panel is minimized and false when restored or unknown`() {
        val manager = manager()
        manager.add(1uL)
        assertFalse(manager.isMinimized(1uL))
        assertFalse(manager.isMinimized(99uL))

        manager.toggleMinimize(1uL)
        assertTrue(manager.isMinimized(1uL))

        manager.toggleMinimize(1uL)
        assertFalse(manager.isMinimized(1uL))
    }

    @Test
    fun `removeAllPanels clears all panels and open ids`() {
        val manager = manager()
        manager.add(1uL)
        manager.add(2uL)

        manager.removeAllPanels()

        assertTrue(manager.panels.value.isEmpty())
        assertTrue(manager.openWindowIds.value.isEmpty())
        assertFalse(manager.isOpen(1uL))
        assertFalse(manager.isOpen(2uL))
    }

    @Test
    fun `removeAllPanels on empty manager is a no-op`() {
        val manager = manager()
        manager.removeAllPanels()

        assertTrue(manager.panels.value.isEmpty())
        assertTrue(manager.openWindowIds.value.isEmpty())
    }
}
