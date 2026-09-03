package com.mtschoen.windowstream.viewer.xr

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HoverFocusAffordanceTest {

    @Test
    fun `isActive is false when neither hovered nor focused`() {
        assertEquals(false, HoverFocusAffordance.isActive(isHovered = false, isFocused = false))
    }

    @Test
    fun `isActive is true when hovered only`() {
        assertEquals(true, HoverFocusAffordance.isActive(isHovered = true, isFocused = false))
    }

    @Test
    fun `isActive is true when focused only`() {
        assertEquals(true, HoverFocusAffordance.isActive(isHovered = false, isFocused = true))
    }

    @Test
    fun `isActive is true when both hovered and focused`() {
        assertEquals(true, HoverFocusAffordance.isActive(isHovered = true, isFocused = true))
    }

    @Test
    fun `recommended target matches xr guidance`() {
        assertEquals(56f, HoverFocusAffordance.RECOMMENDED_TARGET_DP)
    }

    @Test
    fun `recommended spacing keeps neighbouring targets distinct`() {
        assertEquals(8f, HoverFocusAffordance.RECOMMENDED_SPACING_DP)
    }

    @Test
    fun `border width remains visible without consuming the target`() {
        assertEquals(2f, HoverFocusAffordance.BORDER_WIDTH_DP)
    }

    @Test
    fun `contrast ratio spans the WCAG range`() {
        assertEquals(21.0, HoverFocusAffordance.contrastRatio(BLACK, WHITE), 0.01)
        assertEquals(21.0, HoverFocusAffordance.contrastRatio(WHITE, BLACK), 0.01)
        assertEquals(1.0, HoverFocusAffordance.contrastRatio(WHITE, WHITE), 0.0001)
    }

    @Test
    fun `outline clears the focus indicator minimum against the panel surface`() {
        val ratio = HoverFocusAffordance.contrastRatio(HoverFocusAffordance.OUTLINE_COLOR_ARGB, DARK_SCHEME_SURFACE)
        assertTrue(ratio >= HoverFocusAffordance.MINIMUM_OUTLINE_CONTRAST, "outline vs surface was $ratio")
    }

    @Test
    fun `outline clears the focus indicator minimum against the primary fill`() {
        val ratio = HoverFocusAffordance.contrastRatio(HoverFocusAffordance.OUTLINE_COLOR_ARGB, DARK_SCHEME_PRIMARY)
        assertTrue(ratio >= HoverFocusAffordance.MINIMUM_OUTLINE_CONTRAST, "outline vs primary was $ratio")
    }

    private companion object {
        const val BLACK: Long = 0xFF000000L
        const val WHITE: Long = 0xFFFFFFFFL

        /** Material 3 `darkColorScheme()` surface, what the drawer and chrome panels paint behind their buttons. */
        const val DARK_SCHEME_SURFACE: Long = 0xFF1C1B1FL

        /** Material 3 `darkColorScheme()` primary, the fill of the drawer's Open button. */
        const val DARK_SCHEME_PRIMARY: Long = 0xFFD0BCFFL
    }
}
