package dev.openvm.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// OpenVM terminal palette (dark-only app; the platform theme in themes.xml is dark too).
private val TerminalGreen = Color(0xFF4ADE80)
private val TerminalGreenDark = Color(0xFF052E16)
private val TerminalGreenContainer = Color(0xFF14532D)
private val TerminalGreenOnContainer = Color(0xFFBBF7D0)
private val LinkBlue = Color(0xFF60A5FA)
private val LinkBlueDark = Color(0xFF0B1E3A)
private val BootingAmber = Color(0xFFFBBF24)
private val BootingAmberDark = Color(0xFF3A2503)
private val AppBackground = Color(0xFF0B0E14)
private val AppOnBackground = Color(0xFFE6EAF2)
private val AppSurface = Color(0xFF111826)
private val AppSurfaceVariant = Color(0xFF1C2433)
private val AppOnSurfaceVariant = Color(0xFFB6C0D4)
private val AppError = Color(0xFFF87171)
private val AppOnError = Color(0xFF450A0A)
private val AppOutline = Color(0xFF3A465C)

private val OpenVMDarkColors = darkColorScheme(
    primary = TerminalGreen,
    onPrimary = TerminalGreenDark,
    primaryContainer = TerminalGreenContainer,
    onPrimaryContainer = TerminalGreenOnContainer,
    secondary = LinkBlue,
    onSecondary = LinkBlueDark,
    tertiary = BootingAmber,
    onTertiary = BootingAmberDark,
    background = AppBackground,
    onBackground = AppOnBackground,
    surface = AppSurface,
    onSurface = AppOnBackground,
    surfaceVariant = AppSurfaceVariant,
    onSurfaceVariant = AppOnSurfaceVariant,
    error = AppError,
    onError = AppOnError,
    outline = AppOutline,
)

/**
 * OpenVM Compose theme. The app is dark-only (terminal aesthetic, pinned by the dark
 * platform theme in res/values/themes.xml), so no light/dynamic variants are provided.
 */
@Composable
fun OpenVMTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OpenVMDarkColors,
        content = content,
    )
}
