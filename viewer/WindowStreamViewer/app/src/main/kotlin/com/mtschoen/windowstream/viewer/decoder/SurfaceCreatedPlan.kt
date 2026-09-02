package com.mtschoen.windowstream.viewer.decoder

/**
 * What a window runtime does when an output surface becomes available.
 *
 * [requestsKeyframe] is false for [START_FRESH_DECODER] because starting a decoder
 * already asks the server for a keyframe.
 */
enum class SurfaceCreatedPlan(val requestsKeyframe: Boolean) {
    /** No stream is open yet; the surface only has to be published to the sink. */
    PROVIDE_SURFACE_ONLY(requestsKeyframe = false),

    /** A decoder is present, so its live codec is re-pointed at the new surface. */
    RETARGET_LIVE_DECODER(requestsKeyframe = true),

    /** The codec was released with the previous surface, so a new decoder is started. */
    START_FRESH_DECODER(requestsKeyframe = false),
}
