package com.mtschoen.windowstream.viewer.decoder

/** What a window runtime does when its output surface goes away. */
enum class SurfaceDestroyedPlan(val releasesDecoder: Boolean) {
    /** Nothing is attached to the dying surface; only the sink is released. */
    RELEASE_SINK_ONLY(releasesDecoder = false),

    /** A decoder is attached and must be released before the surface disappears. */
    RELEASE_DECODER_AND_SINK(releasesDecoder = true),
}
