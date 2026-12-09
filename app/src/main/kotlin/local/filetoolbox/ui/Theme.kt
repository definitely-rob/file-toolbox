package local.filetoolbox.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF1F4E4A),
    onPrimary = Color.White,
    background = Color(0xFFF7F8F7),
    onBackground = Color(0xFF1A1D1C),
    surface = Color(0xFFF7F8F7),
    onSurface = Color(0xFF1A1D1C),
    surfaceContainerHighest = Color(0xFFE5EAE8),
    onSurfaceVariant = Color(0xFF4A5452),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8FCFC7),
    onPrimary = Color(0xFF0B2E2B),
    background = Color(0xFF121615),
    onBackground = Color(0xFFE3E7E5),
    surface = Color(0xFF121615),
    onSurface = Color(0xFFE3E7E5),
    surfaceContainerHighest = Color(0xFF242B29),
    onSurfaceVariant = Color(0xFFB0BBB8),
)

@Composable
fun ToolboxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}
