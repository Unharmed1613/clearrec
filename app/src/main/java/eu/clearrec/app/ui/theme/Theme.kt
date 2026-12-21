package eu.clearrec.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** The shared color roles of all clear apps (clear-design.css). */
data class ClearColors(
    val page: Color,
    val raised: Color,
    val tint: Color,
    val soft: Color,
    val action: Color,
    val onAction: Color,
    val heading: Color,
    val body: Color,
    val mark: Color,
    val error: Color,
)

private val Light = ClearColors(
    page = Color(0xFFEAF2F8), raised = Color(0xFFFFFFFF), tint = Color(0xFFC3D8E9), soft = Color(0xFFD5E6F5),
    action = Color(0xFF0F304A), onAction = Color(0xFFFFFFFF), heading = Color(0xFF0F304A), body = Color(0xFF38566E),
    mark = Color(0xFF2D628C), error = Color(0xFFA4161A),
)

private val Dark = ClearColors(
    page = Color(0xFF00070D), raised = Color(0xFF142C3E), tint = Color(0xFF23445D), soft = Color(0xFF0B1F2E),
    action = Color(0xFFB6CFE3), onAction = Color(0xFF00070D), heading = Color(0xFFFFFFFF), body = Color(0xFFFFFFFF),
    mark = Color(0xFF8FB9DC), error = Color(0xFFFFB4AB),
)

val LocalClearColors = staticCompositionLocalOf { Light }

@Composable
fun ClearRecTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val c = if (darkTheme) Dark else Light
    val base = if (darkTheme) darkColorScheme() else lightColorScheme()
    // Only menus and dialogs use Material colors.
    val scheme = base.copy(
        primary = c.mark, onPrimary = c.onAction, background = c.page, onBackground = c.heading,
        surface = c.raised, onSurface = c.heading, surfaceVariant = c.soft, onSurfaceVariant = c.body,
        surfaceContainer = c.raised, surfaceContainerHigh = c.raised, surfaceContainerHighest = c.soft,
        outline = c.mark, error = c.error,
    )
    CompositionLocalProvider(LocalClearColors provides c) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
