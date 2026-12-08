package dev.openvm.app.insets

/**
 * Pure inset padding math for the terminal screen (SPEC.md section 2: the UI must respect
 * insets — content is padded below the status bar and above the gesture/navigation bar,
 * with `enableEdgeToEdge()` + WindowInsets-driven padding).
 *
 * Kept free of Android classes so the math is unit-testable on the plain JVM; the
 * Compose layer (`Insets.kt`, owned by the core UI agent) feeds it real window inset
 * pixel values and applies the result.
 */
object InsetsMath {

    /**
     * Computes the terminal paddings from raw inset pixel values.
     *
     * @param statusTop top inset (status bar height) -> becomes the top padding
     * @param navBottom bottom inset of the gesture/navigation bar
     * @param imeBottom bottom inset of the IME (soft keyboard)
     * @return Triple `(topPadding, navBottomPadding, effectiveBottomPadding)` where the
     *         effective bottom padding is `max(navBottom, imeBottom)` — the deeper of the
     *         navigation bar and the keyboard wins, so content is never overlapped by
     *         either, and returns to the nav-bar-only height once the IME is dismissed.
     */
    fun terminalPadding(statusTop: Int, navBottom: Int, imeBottom: Int): Triple<Int, Int, Int> =
        Triple(statusTop, navBottom, maxOf(navBottom, imeBottom))
}
