package dev.openvm.app.insets

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Plain-JVM tests for the pure insets padding math used by the terminal screen:
 * top padding follows the status bar, the bottom padding is the deeper of the
 * navigation bar and the IME (keyboard).
 */
class InsetsMathTest {

    @Test
    fun navigationBarOnly_usesNavBottom() {
        val (top, nav, bottom) = InsetsMath.terminalPadding(statusTop = 24, navBottom = 48, imeBottom = 0)
        assertEquals(24, top)
        assertEquals(48, nav)
        assertEquals(48, bottom)
    }

    @Test
    fun keyboardOpen_imeWinsOverNavBar() {
        val (top, nav, bottom) = InsetsMath.terminalPadding(statusTop = 24, navBottom = 48, imeBottom = 300)
        assertEquals(24, top)
        assertEquals(48, nav)
        assertEquals(300, bottom)
    }

    @Test
    fun keyboardTallerThanEverything_bottomFollowsIme() {
        assertEquals(320, InsetsMath.terminalPadding(66, 0, 320).third)
    }

    @Test
    fun imeDismissed_bottomReturnsToNavHeight() {
        // While the keyboard is open the IME wins.
        assertEquals(300, InsetsMath.terminalPadding(24, 48, 300).third)
        // After the keyboard closes the effective bottom collapses back to the nav bar.
        assertEquals(48, InsetsMath.terminalPadding(24, 48, 0).third)
    }

    @Test
    fun noInsets_yieldsZeroPadding() {
        val (top, nav, bottom) = InsetsMath.terminalPadding(0, 0, 0)
        assertEquals(0, top)
        assertEquals(0, nav)
        assertEquals(0, bottom)
    }

    @Test
    fun imeZero_effectiveBottomEqualsNav() {
        // With the keyboard hidden the effective bottom is exactly the nav bar height.
        assertEquals(24, InsetsMath.terminalPadding(0, 24, 0).third)
        assertEquals(24, InsetsMath.terminalPadding(0, 24, 0).second)
        // Equal insets collapse to the same value.
        assertEquals(48, InsetsMath.terminalPadding(24, 48, 48).third)
    }

    @Test
    fun tripleCarriesStatusTopUnchanged() {
        assertEquals(66, InsetsMath.terminalPadding(66, 16, 48).first)
    }
}
