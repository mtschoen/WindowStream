package com.mtschoen.windowstream.viewer.xr

import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DrawerPlacementTest {

    @Test
    fun `bearing of zero puts the drawer straight ahead`() {
        val distance = 1.0f
        assertEquals(0.0f, DrawerPlacement.horizontalOffsetMeters(distance, 0.0f), TOLERANCE)
        assertEquals(-distance, DrawerPlacement.depthOffsetMeters(distance, 0.0f), TOLERANCE)
        assertEquals(0.0f, DrawerPlacement.facingYawDegrees(0.0f), TOLERANCE)
    }

    @Test
    fun `a leftward bearing puts the drawer left of and in front of the user`() {
        val horizontal = DrawerPlacement.horizontalOffsetMeters(1.0f, 35.0f)
        val depth = DrawerPlacement.depthOffsetMeters(1.0f, 35.0f)
        assertTrue(horizontal < 0.0f, "expected a negative x offset, was $horizontal")
        assertTrue(depth < 0.0f, "expected a negative z offset, was $depth")
    }

    @Test
    fun `a rightward bearing mirrors the horizontal offset and keeps the depth`() {
        val leftHorizontal = DrawerPlacement.horizontalOffsetMeters(1.0f, 35.0f)
        val rightHorizontal = DrawerPlacement.horizontalOffsetMeters(1.0f, -35.0f)
        assertEquals(-leftHorizontal, rightHorizontal, TOLERANCE)
        assertEquals(
            DrawerPlacement.depthOffsetMeters(1.0f, 35.0f),
            DrawerPlacement.depthOffsetMeters(1.0f, -35.0f),
            TOLERANCE,
        )
    }

    @Test
    fun `a bearing of ninety degrees puts the drawer directly beside the user`() {
        assertEquals(-2.0f, DrawerPlacement.horizontalOffsetMeters(2.0f, 90.0f), TOLERANCE)
        assertEquals(0.0f, DrawerPlacement.depthOffsetMeters(2.0f, 90.0f), TOLERANCE)
    }

    @Test
    fun `the offsets keep the requested distance from the origin`() {
        val distance = 1.4f
        val bearing = 22.5f
        val horizontal = DrawerPlacement.horizontalOffsetMeters(distance, bearing)
        val depth = DrawerPlacement.depthOffsetMeters(distance, bearing)
        assertEquals(distance, sqrt(horizontal * horizontal + depth * depth), TOLERANCE)
    }

    @Test
    fun `distance scales the offsets linearly`() {
        val nearHorizontal = DrawerPlacement.horizontalOffsetMeters(1.0f, 35.0f)
        val farHorizontal = DrawerPlacement.horizontalOffsetMeters(3.0f, 35.0f)
        assertEquals(3.0f * nearHorizontal, farHorizontal, TOLERANCE)
    }

    @Test
    fun `the yaw equals the leftward bearing so the panel turns back toward the user`() {
        val bearing = DrawerPlacement.DEFAULT_LEFTWARD_BEARING_DEGREES
        assertEquals(bearing, DrawerPlacement.facingYawDegrees(bearing), TOLERANCE)
    }

    @Test
    fun `the yawed panel normal points from the drawer back at the origin`() {
        // A panel with no rotation faces (0, 0, 1). A right handed yaw of t
        // degrees about the up axis turns that facing into (sin t, 0, cos t).
        // The direction from the drawer back to the origin is -(x, 0, z) / d.
        for (bearing in listOf(-90.0f, -35.0f, 0.0f, 17.5f, 35.0f, 90.0f)) {
            val distance = 1.2f
            val horizontal = DrawerPlacement.horizontalOffsetMeters(distance, bearing)
            val depth = DrawerPlacement.depthOffsetMeters(distance, bearing)
            val yawRadians = DrawerPlacement.facingYawDegrees(bearing) * DEGREES_TO_RADIANS
            assertEquals(-horizontal / distance, sin(yawRadians), TOLERANCE)
            assertEquals(-depth / distance, cos(yawRadians), TOLERANCE)
        }
    }

    @Test
    fun `the default bearing clears a single default window panel`() {
        val drawerHalfAngleDegrees = atan(
            (DrawerPlacement.WIDTH_METERS / 2.0f) / DrawerPlacement.DEFAULT_DISTANCE_METERS
        ) / DEGREES_TO_RADIANS
        val panelHalfAngleDegrees = atan(
            (PanelPlacement.DEFAULT_WIDTH_METERS / 2.0f) / PanelPlacement.DEFAULT_DISTANCE_METERS
        ) / DEGREES_TO_RADIANS
        val drawerNearEdgeDegrees =
            DrawerPlacement.DEFAULT_LEFTWARD_BEARING_DEGREES - drawerHalfAngleDegrees
        assertTrue(
            drawerNearEdgeDegrees > panelHalfAngleDegrees,
            "drawer near edge at $drawerNearEdgeDegrees degrees overlaps a window panel " +
                "reaching $panelHalfAngleDegrees degrees",
        )
    }

    @Test
    fun `the default drawer sits nearer than the window panel plane`() {
        assertTrue(
            DrawerPlacement.DEFAULT_DISTANCE_METERS < PanelPlacement.DEFAULT_DISTANCE_METERS,
            "the drawer should be within reach, ahead of the window panel plane",
        )
    }

    @Test
    fun `zero distance is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            DrawerPlacement.horizontalOffsetMeters(0.0f, 35.0f)
        }
    }

    @Test
    fun `negative distance is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            DrawerPlacement.depthOffsetMeters(-1.0f, 35.0f)
        }
    }

    @Test
    fun `a bearing behind the user on the left is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            DrawerPlacement.horizontalOffsetMeters(1.0f, 120.0f)
        }
    }

    @Test
    fun `a bearing behind the user on the right is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            DrawerPlacement.depthOffsetMeters(1.0f, -120.0f)
        }
    }

    @Test
    fun `facingYawDegrees rejects a bearing behind the user`() {
        assertThrows(IllegalArgumentException::class.java) {
            DrawerPlacement.facingYawDegrees(-181.0f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DrawerPlacement.facingYawDegrees(181.0f)
        }
    }

    @Test
    fun `the defaults are sane constants`() {
        assertEquals(1.0f, DrawerPlacement.DEFAULT_DISTANCE_METERS, TOLERANCE)
        assertEquals(35.0f, DrawerPlacement.DEFAULT_LEFTWARD_BEARING_DEGREES, TOLERANCE)
        assertEquals(90.0f, DrawerPlacement.MAXIMUM_BEARING_DEGREES, TOLERANCE)
        assertTrue(DrawerPlacement.WIDTH_METERS > 0.0f)
        assertTrue(DrawerPlacement.HEIGHT_METERS > DrawerPlacement.WIDTH_METERS)
        assertTrue(
            DrawerPlacement.DEFAULT_LEFTWARD_BEARING_DEGREES
                <= DrawerPlacement.MAXIMUM_BEARING_DEGREES
        )
    }

    private companion object {
        const val TOLERANCE: Float = 1e-5f
        const val DEGREES_TO_RADIANS: Float = 0.017453292f
    }
}
