package com.mtschoen.windowstream.viewer.xr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure pose math for the spatial window manager's drawer panel.
 *
 * The drawer is the persistent control surface: it lists the server's window
 * catalogue and carries the Exit Immersive control. It is placed on a polar
 * bearing around the Subspace origin so it sits within arm's reach and squarely
 * faces the user, instead of hanging far out to one side and seen edge on.
 *
 * ## Coordinate system
 *
 * ActivitySpace, the Subspace root, is right handed and measured in meters:
 * `+x` is to the user's right, `+y` is up, and `+z` is behind the user, so
 * `-z` points forward. A panel with no rotation faces `+z`, which is toward a
 * user standing at the origin and looking down `-z`.
 *
 * ## Bearing to offsets
 *
 * A leftward bearing of `b` degrees rotates the forward direction `(0, 0, -1)`
 * toward the user's left, which is `-x`. The resulting unit direction is
 * `(-sin b, 0, -cos b)`, so at distance `d` the drawer sits at
 * `x = -d sin b` and `z = -d cos b`. Both are negative for a bearing between 0
 * and 90 degrees: left of the user, and in front of the user.
 *
 * ## Yaw sign
 *
 * `SubspaceModifier.rotate(pitch, yaw, roll)` takes degrees and builds
 * `Quaternion.fromEulerAngles`, whose yaw term is a right handed rotation about
 * `Vector3.Up`, which is `(0, 1, 0)`. A right handed rotation of `t` degrees
 * about `+y` maps the panel's default facing `(0, 0, 1)` to `(sin t, 0, cos t)`.
 *
 * The drawer has to face from its own position back toward the origin, which is
 * the normalized direction `-(x, 0, z)`, that is `(sin b, 0, cos b)`. Matching
 * the two expressions gives `t = b`: the yaw equals the leftward bearing, with
 * the SAME sign. A drawer to the user's left therefore takes a POSITIVE yaw.
 * Negating it would turn the panel away from the user and double the oblique
 * angle this placement exists to remove.
 *
 * ## Modifier order
 *
 * Apply the offset BEFORE the rotation in the modifier chain, as
 * `.offset(...).rotate(yaw = ...)`. Compose for XR measures and places the
 * modifier chain from its head, and the head is the first modifier written, so
 * this order translates the panel and then turns it about its own center. The
 * reverse order rotates the offset vector itself and lands the panel on a
 * bearing of `2b` while facing `b`.
 *
 * ## What the origin is anchored to
 *
 * The Subspace resolves against ActivitySpace, whose origin is the user's
 * recenter point and not a live head pose; the platform documents that origin
 * as arbitrary and user resettable. Reading the real head pose under Jetpack XR
 * 1.0.0-alpha13 means `ArDevice.state.devicePose` transformed out of perception
 * space into ActivitySpace, which requires configuring the session with a
 * `DeviceTrackingMode` other than `DISABLED` and yields a continuously updating
 * pose. This object stays deliberately static: the drawer is placed relative to
 * the recenter origin, which is where the user is looking from on entering Full
 * Space, and it stays put afterward so it can be grabbed and moved.
 */
object DrawerPlacement {
    /** Width of the drawer panel, in meters. */
    const val WIDTH_METERS: Float = 0.42f

    /** Height of the drawer panel, in meters. */
    const val HEIGHT_METERS: Float = 0.64f

    /** Distance from the Subspace origin to the drawer, in meters. */
    const val DEFAULT_DISTANCE_METERS: Float = 1.0f

    /**
     * Bearing of the drawer to the user's left, in degrees.
     *
     * Chosen so the drawer clears a single default window panel rather than
     * occluding its edge. A [PanelPlacement.DEFAULT_WIDTH_METERS] wide panel at
     * [PanelPlacement.DEFAULT_DISTANCE_METERS] subtends about 21.8 degrees
     * either side of straight ahead, and half of [WIDTH_METERS] subtends about
     * 11.9 degrees at [DEFAULT_DISTANCE_METERS], so anything from about 34
     * degrees clears it. Fanned multi panel layouts are wider than that and can
     * still overlap the drawer; both the drawer and the window panels are
     * movable, so the user can separate them.
     */
    const val DEFAULT_LEFTWARD_BEARING_DEGREES: Float = 35.0f

    /**
     * Largest bearing magnitude accepted, in degrees. Keeps the drawer in the
     * hemisphere in front of the user, where a static pose can face them.
     */
    const val MAXIMUM_BEARING_DEGREES: Float = 90.0f

    /**
     * Offset along the x axis, in meters, for a drawer [distanceMeters] away on
     * a bearing of [leftwardBearingDegrees] to the user's left. Negative values
     * are to the user's left.
     */
    fun horizontalOffsetMeters(distanceMeters: Float, leftwardBearingDegrees: Float): Float {
        requirePositiveDistance(distanceMeters)
        requireBearingInFrontOfUser(leftwardBearingDegrees)
        return -distanceMeters * sin(leftwardBearingDegrees * DEGREES_TO_RADIANS)
    }

    /**
     * Offset along the z axis, in meters, for a drawer [distanceMeters] away on
     * a bearing of [leftwardBearingDegrees] to the user's left. Negative values
     * are in front of the user.
     */
    fun depthOffsetMeters(distanceMeters: Float, leftwardBearingDegrees: Float): Float {
        requirePositiveDistance(distanceMeters)
        requireBearingInFrontOfUser(leftwardBearingDegrees)
        return -distanceMeters * cos(leftwardBearingDegrees * DEGREES_TO_RADIANS)
    }

    /**
     * Yaw in degrees, about the up axis, that turns a drawer on a bearing of
     * [leftwardBearingDegrees] back toward the origin. See the yaw sign
     * derivation on [DrawerPlacement]: the yaw equals the leftward bearing.
     */
    fun facingYawDegrees(leftwardBearingDegrees: Float): Float {
        requireBearingInFrontOfUser(leftwardBearingDegrees)
        return leftwardBearingDegrees
    }

    private fun requirePositiveDistance(distanceMeters: Float) {
        require(distanceMeters > 0.0f) {
            "distanceMeters must be positive, was $distanceMeters"
        }
    }

    private fun requireBearingInFrontOfUser(leftwardBearingDegrees: Float) {
        require(leftwardBearingDegrees >= -MAXIMUM_BEARING_DEGREES) {
            "leftwardBearingDegrees must be at least -$MAXIMUM_BEARING_DEGREES, " +
                "was $leftwardBearingDegrees"
        }
        require(leftwardBearingDegrees <= MAXIMUM_BEARING_DEGREES) {
            "leftwardBearingDegrees must be at most $MAXIMUM_BEARING_DEGREES, " +
                "was $leftwardBearingDegrees"
        }
    }

    private val DEGREES_TO_RADIANS: Float = (PI / 180.0).toFloat()
}
