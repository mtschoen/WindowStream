package com.mtschoen.windowstream.viewer.xr

/**
 * Placement constants shared by the Compose for XR window panels.
 *
 * The drawer panel has its own pose model in [DrawerPlacement].
 */
object PanelPlacement {
    /**
     * Distance in front of the Subspace origin at which window panels sit, in
     * meters. Panels fan sideways from there; see [SpatialPanelLayout].
     */
    const val DEFAULT_DISTANCE_METERS: Float = 1.5f

    /**
     * Width of a window panel in meters. The height follows from the decoded
     * stream aspect ratio, so the image is never stretched.
     */
    const val DEFAULT_WIDTH_METERS: Float = 1.2f
}
