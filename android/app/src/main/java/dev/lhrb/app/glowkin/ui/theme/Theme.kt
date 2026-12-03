package dev.lhrb.app.glowkin.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightColorScheme = lightColorScheme(
    primary = Forest,
    onPrimary = Paper,
    primaryContainer = GreenSelection,
    onPrimaryContainer = Ink,
    inversePrimary = Phosphor,
    secondary = MutedInk,
    onSecondary = Paper,
    secondaryContainer = WarmVariant,
    onSecondaryContainer = Ink,
    tertiary = Color(0xFF246F64),
    onTertiary = Paper,
    tertiaryContainer = Color(0xFFD8EDE5),
    onTertiaryContainer = Ink,
    background = Paper,
    onBackground = Ink,
    surface = Paper,
    onSurface = Ink,
    surfaceTint = Forest,
    surfaceVariant = WarmVariant,
    onSurfaceVariant = MutedInk,
    surfaceBright = Paper,
    surfaceDim = WarmVariant,
    surfaceContainerLowest = Paper,
    surfaceContainerLow = Color(0xFFF8F5E9),
    surfaceContainer = WarmSurface,
    surfaceContainerHigh = Color(0xFFEDE9DC),
    surfaceContainerHighest = WarmVariant,
    inverseSurface = Color(0xFF282726),
    inverseOnSurface = Paper,
    outline = Color(0xFF827E73),
    outlineVariant = WarmOutline,
    error = WarmRed,
    onError = Paper,
    errorContainer = Color(0xFFF7DCD4),
    onErrorContainer = Color(0xFF641B17),
    scrim = Ink,
)

private val DarkColorScheme = darkColorScheme(
    primary = Phosphor,
    onPrimary = Ink,
    primaryContainer = Color(0xFF29472A),
    onPrimaryContainer = GreenSelection,
    inversePrimary = Forest,
    secondary = WarmOutline,
    onSecondary = Ink,
    secondaryContainer = Color(0xFF34322C),
    onSecondaryContainer = WarmVariant,
    tertiary = Color(0xFF83CFC0),
    onTertiary = Ink,
    tertiaryContainer = Color(0xFF1E413A),
    onTertiaryContainer = Color(0xFFD8EDE5),
    background = Ink,
    onBackground = Paper,
    surface = Ink,
    onSurface = Paper,
    surfaceTint = Phosphor,
    surfaceVariant = Color(0xFF34322C),
    onSurfaceVariant = WarmOutline,
    surfaceBright = Color(0xFF3E3B34),
    surfaceDim = Ink,
    surfaceContainerLowest = Ink,
    surfaceContainerLow = Color(0xFF1C1B18),
    surfaceContainer = Color(0xFF23211D),
    surfaceContainerHigh = Color(0xFF282726),
    surfaceContainerHighest = Color(0xFF34322C),
    inverseSurface = WarmVariant,
    inverseOnSurface = Ink,
    outline = Color(0xFF938F83),
    outlineVariant = Color(0xFF48453D),
    error = Color(0xFFFFB4A8),
    onError = Color(0xFF641B17),
    errorContainer = Color(0xFF641B17),
    onErrorContainer = Color(0xFFF7DCD4),
    scrim = Ink,
)

@Composable
fun GlowkinTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = GlowkinTypography,
        content = content,
    )
}
