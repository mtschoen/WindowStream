package com.mtschoen.windowstream.viewer.xr

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PanelPlacementTest {

    @Test
    fun `DEFAULT_DISTANCE_METERS is 1_5 meters`() {
        assertEquals(1.5f, PanelPlacement.DEFAULT_DISTANCE_METERS)
    }

    @Test
    fun `DEFAULT_WIDTH_METERS is 1_2 meters`() {
        assertEquals(1.2f, PanelPlacement.DEFAULT_WIDTH_METERS)
    }

    @Test
    fun `window panels sit within arm's length of the drawer plane`() {
        assertTrue(PanelPlacement.DEFAULT_DISTANCE_METERS > DrawerPlacement.DEFAULT_DISTANCE_METERS)
    }
}
