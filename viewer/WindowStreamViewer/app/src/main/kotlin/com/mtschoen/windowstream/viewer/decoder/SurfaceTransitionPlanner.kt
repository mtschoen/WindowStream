package com.mtschoen.windowstream.viewer.decoder

/**
 * Decides how a window runtime reacts to its output surface appearing or disappearing,
 * which happens on every switch between the 2D shell and the immersive spatial scene.
 *
 * A codec left attached to a destroyed surface dies within a few hundred milliseconds,
 * so the codec is released together with the surface and a fresh one is started when the
 * next surface arrives.
 */
object SurfaceTransitionPlanner {
    fun planForSurfaceCreated(isStreamOpen: Boolean, isDecoderPresent: Boolean): SurfaceCreatedPlan = when {
        !isStreamOpen -> SurfaceCreatedPlan.PROVIDE_SURFACE_ONLY
        isDecoderPresent -> SurfaceCreatedPlan.RETARGET_LIVE_DECODER
        else -> SurfaceCreatedPlan.START_FRESH_DECODER
    }

    fun planForSurfaceDestroyed(isDecoderPresent: Boolean): SurfaceDestroyedPlan =
        if (isDecoderPresent) {
            SurfaceDestroyedPlan.RELEASE_DECODER_AND_SINK
        } else {
            SurfaceDestroyedPlan.RELEASE_SINK_ONLY
        }
}
