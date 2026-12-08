package dev.openvm.app.insets

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable

/**
 * Compose-side inset helpers implementing the SPEC.md section 2 UI rules: content is
 * padded below the status bar and above the gesture/navigation bar / keyboard, driven
 * entirely by WindowInsets (the app runs edge-to-edge via `enableEdgeToEdge()`).
 *
 * The pure pixel math is owned by [InsetsMath] (kept Android-free for JVM unit tests);
 * these helpers feed it real window insets and apply the result.
 */

/**
 * Pure, JVM-testable combined bottom inset: the navigation bar and the IME overlap, so
 * the deeper of the two wins. Delegates to [InsetsMath.terminalPadding] so the Compose
 * layer and the unit-tested math stay in lockstep.
 */
fun bottomInsetPx(navigationBarsBottomPx: Int, imeBottomPx: Int): Int =
    InsetsMath.terminalPadding(statusTop = 0, navBottom = navigationBarsBottomPx, imeBottom = imeBottomPx).third

/** Padding that keeps content below the status bar (top edge-to-edge inset). */
@Composable
fun statusBarPaddingValues(): PaddingValues = WindowInsets.statusBars.asPaddingValues()

/**
 * Padding that keeps content above the soft keyboard. Use this for content that already
 * sits above a material3 NavigationBar (the NavigationBar pads itself by the navigation
 * bar inset; adding it again would double-pad).
 */
@Composable
fun imePaddingValues(): PaddingValues = WindowInsets.ime.asPaddingValues()

/**
 * Padding that keeps content above BOTH the navigation bar and the keyboard. Use this
 * only for content that spans the full window with no bottom NavigationBar sibling.
 */
@Composable
fun navigationBarAndImePaddingValues(): PaddingValues =
    WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues()
