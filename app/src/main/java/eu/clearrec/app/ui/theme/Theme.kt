package eu.clearrec.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** The color names of this app; the values come from the shared scheme in ClearScheme.kt. */
data class ClearColors(
    val page: Color,
    /** What lies on the page: rows, the box around a waveform. */
    val card: Color,
    /** What lies above everything: dialogs, menus, sheets. */
    val raised: Color,
    /** Picked rows. */
    val tint: Color,
    /** Empty tracks, the selection when trimming. */
    val soft: Color,
    /** Buttons beside the main one. */
    val quiet: Color,
    val action: Color,
    val onAction: Color,
    val heading: Color,
    /** Additions, and symbols that are only decoration. */
    val body: Color,
    val mark: Color,
    /** Thin lines around menus. */
    val line: Color,
    val error: Color,
)

private fun ColorScheme.toClearColors(raised: Color) = ClearColors(
    page = background, card = surfaceContainer, raised = raised, tint = tertiaryContainer,
    soft = surfaceContainerHighest, quiet = secondaryContainer, action = primary, onAction = onPrimary,
    heading = onSurface, body = onSurfaceVariant, mark = tertiary, line = outlineVariant, error = error,
)

private val Light = ClearLight.toClearColors(raised = ClearLight.surfaceContainerLowest)
private val Dark = ClearDark.toClearColors(raised = ClearDark.surfaceContainerHigh)

val LocalClearColors = staticCompositionLocalOf { Light }

@Composable
fun ClearRecTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val c = if (darkTheme) Dark else Light
    val base = if (darkTheme) ClearDark else ClearLight
    // Menus and dialogs take these; both must stand out from the rows behind them.
    val scheme = base.copy(surfaceContainer = c.raised, surfaceContainerHigh = c.raised)
    CompositionLocalProvider(LocalClearColors provides c) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
