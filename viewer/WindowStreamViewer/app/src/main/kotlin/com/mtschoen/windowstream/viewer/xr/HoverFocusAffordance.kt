package com.mtschoen.windowstream.viewer.xr

/**
 * Pure decision logic and sizing constants for the explicit hover/focus
 * affordance drawn on every interactive control in both the spatial window
 * manager scene (chrome bar and drawer) and the View-based Home Space shell.
 * Kept outside the UI presentation layers so it is unit-testable;
 * `SpatialWindowManagerScene.kt` and `TwoDimensionalStreamingShell.kt`, like
 * the rest of the UI presentation layer, are excluded from the coverage gate.
 *
 * Android XR's eye-tracking hover state is drawn by the system and withheld
 * from the application for privacy (see the "Hover and focus states"
 * section of developer.android.com/design/ui/xr/guides/visual-design). A
 * hand-ray or controller pointer instead targets the 2D content inside a
 * `SpatialPanel` with standard indirect pointer input, which Compose's
 * `MutableInteractionSource` already reports through
 * `collectIsHoveredAsState()` / `collectIsFocusedAsState()` - no
 * XR-specific input plumbing is required, only a visible reaction to those
 * states. That reaction is the private `hoverFocusOutline` modifier in
 * `SpatialWindowManagerScene.kt`, driven by the decision below and drawn in
 * [OUTLINE_COLOR_ARGB].
 */
object HoverFocusAffordance {
    /**
     * Recommended interaction target size, in dp, per the XR visual design
     * guide's "56dp x 56dp or larger" recommendation. Applied as the minimum
     * width and height of every interactive control in both presentations.
     */
    const val RECOMMENDED_TARGET_DP: Float = 56f

    /** Minimum space, in dp, between neighbouring interaction targets. */
    const val RECOMMENDED_SPACING_DP: Float = 8f

    /** Width, in dp, of the outline drawn around a hovered or focused control. */
    const val BORDER_WIDTH_DP: Float = 2f

    /**
     * Colour of the outline, as ARGB. One mid grey for every control, tuned
     * to the balance point between the darkest and the lightest thing the
     * ring borders in the dark colour scheme: the panel surface behind the
     * buttons and the primary fill of the Open button. It clears the 3:1
     * contrast WCAG 2.4.13 asks of a focus indicator against both, which no
     * colour taken from either neighbour can: a primary ring vanished on the
     * Open button, and a ring in each control's content colour then vanished
     * against the panel surface (owner reports, 2026-09-02 on-head). The unit
     * test pins the two ratios, so a palette change that breaks either shows
     * up there rather than on-head.
     */
    const val OUTLINE_COLOR_ARGB: Long = 0xFF6A6A6AL

    /** Minimum contrast between a focus indicator and what it borders (WCAG 2.4.13). */
    const val MINIMUM_OUTLINE_CONTRAST: Double = 3.0

    /**
     * Whether the explicit hover/focus outline should be drawn. Hovered and
     * focused get the same treatment: a hand-ray or controller pointer
     * resting on a control reports hovered, and a control reached without a
     * pointer (controller focus traversal) reports focused. Either one means
     * the user is about to activate this control.
     */
    fun isActive(isHovered: Boolean, isFocused: Boolean): Boolean = isHovered || isFocused

    /**
     * WCAG contrast ratio between two opaque ARGB colours, from 1.0 (identical)
     * to 21.0 (black on white). Alpha is ignored.
     */
    fun contrastRatio(firstArgb: Long, secondArgb: Long): Double {
        val first: Double = relativeLuminance(firstArgb)
        val second: Double = relativeLuminance(secondArgb)
        return (maxOf(first, second) + 0.05) / (minOf(first, second) + 0.05)
    }

    private fun relativeLuminance(argb: Long): Double {
        val red: Double = linearChannel(((argb shr 16) and 0xFF).toInt())
        val green: Double = linearChannel(((argb shr 8) and 0xFF).toInt())
        val blue: Double = linearChannel((argb and 0xFF).toInt())
        return 0.2126 * red + 0.7152 * green + 0.0722 * blue
    }

    private fun linearChannel(value: Int): Double {
        val encoded: Double = value / 255.0
        return if (encoded <= 0.03928) encoded / 12.92 else Math.pow((encoded + 0.055) / 1.055, 2.4)
    }
}
