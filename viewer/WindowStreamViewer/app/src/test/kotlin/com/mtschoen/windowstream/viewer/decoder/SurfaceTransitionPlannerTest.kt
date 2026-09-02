package com.mtschoen.windowstream.viewer.decoder

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SurfaceTransitionPlannerTest {

    @Test
    fun `surface created before the stream opens only publishes the surface`() {
        assertEquals(
            SurfaceCreatedPlan.PROVIDE_SURFACE_ONLY,
            SurfaceTransitionPlanner.planForSurfaceCreated(isStreamOpen = false, isDecoderPresent = false)
        )
    }

    @Test
    fun `surface created before the stream opens ignores a decoder that is still starting`() {
        assertEquals(
            SurfaceCreatedPlan.PROVIDE_SURFACE_ONLY,
            SurfaceTransitionPlanner.planForSurfaceCreated(isStreamOpen = false, isDecoderPresent = true)
        )
    }

    @Test
    fun `surface created with a present decoder retargets the live codec`() {
        assertEquals(
            SurfaceCreatedPlan.RETARGET_LIVE_DECODER,
            SurfaceTransitionPlanner.planForSurfaceCreated(isStreamOpen = true, isDecoderPresent = true)
        )
    }

    @Test
    fun `surface created on an open stream with no decoder starts a fresh one`() {
        assertEquals(
            SurfaceCreatedPlan.START_FRESH_DECODER,
            SurfaceTransitionPlanner.planForSurfaceCreated(isStreamOpen = true, isDecoderPresent = false)
        )
    }

    @Test
    fun `surface destroyed with a decoder attached releases the decoder`() {
        assertEquals(
            SurfaceDestroyedPlan.RELEASE_DECODER_AND_SINK,
            SurfaceTransitionPlanner.planForSurfaceDestroyed(isDecoderPresent = true)
        )
    }

    @Test
    fun `surface destroyed with no decoder attached releases only the sink`() {
        assertEquals(
            SurfaceDestroyedPlan.RELEASE_SINK_ONLY,
            SurfaceTransitionPlanner.planForSurfaceDestroyed(isDecoderPresent = false)
        )
    }

    @Test
    fun `only retargeting a live codec asks for an immediate keyframe`() {
        assertFalse(SurfaceCreatedPlan.PROVIDE_SURFACE_ONLY.requestsKeyframe)
        assertTrue(SurfaceCreatedPlan.RETARGET_LIVE_DECODER.requestsKeyframe)
        assertFalse(SurfaceCreatedPlan.START_FRESH_DECODER.requestsKeyframe)
        assertEquals(
            listOf(SurfaceCreatedPlan.RETARGET_LIVE_DECODER),
            SurfaceCreatedPlan.entries.filter { it.requestsKeyframe }
        )
    }

    @Test
    fun `only the decoder-bearing destroy plan releases a decoder`() {
        assertFalse(SurfaceDestroyedPlan.RELEASE_SINK_ONLY.releasesDecoder)
        assertTrue(SurfaceDestroyedPlan.RELEASE_DECODER_AND_SINK.releasesDecoder)
        assertEquals(
            listOf(SurfaceDestroyedPlan.RELEASE_DECODER_AND_SINK),
            SurfaceDestroyedPlan.entries.filter { it.releasesDecoder }
        )
    }
}
