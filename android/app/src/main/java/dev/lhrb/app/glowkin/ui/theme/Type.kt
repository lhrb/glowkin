package dev.lhrb.app.glowkin.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.lhrb.app.glowkin.R

private val PlexSans = FontFamily(
    Font(R.font.ibm_plex_sans_regular),
    Font(R.font.ibm_plex_sans_medium, FontWeight.Medium),
    Font(R.font.ibm_plex_sans_bold, FontWeight.Bold),
    Font(R.font.ibm_plex_sans_italic, style = FontStyle.Italic),
)

internal val PlexMono = FontFamily(Font(R.font.ibm_plex_mono_regular))

internal val Typography.terminalMetadata
    get() = bodySmall.copy(fontFamily = PlexMono, letterSpacing = 0.sp)

internal val GlowkinTypography = Typography().let { defaults ->
    defaults.copy(
        displayLarge = defaults.displayLarge.copy(fontFamily = PlexSans),
        displayMedium = defaults.displayMedium.copy(fontFamily = PlexSans),
        displaySmall = defaults.displaySmall.copy(fontFamily = PlexSans),
        headlineLarge = defaults.headlineLarge.copy(fontFamily = PlexSans, fontWeight = FontWeight.Bold),
        headlineMedium = defaults.headlineMedium.copy(fontFamily = PlexSans, fontWeight = FontWeight.Bold),
        headlineSmall = defaults.headlineSmall.copy(fontFamily = PlexSans, fontWeight = FontWeight.Bold),
        titleLarge = defaults.titleLarge.copy(fontFamily = PlexSans, fontWeight = FontWeight.Bold),
        titleMedium = defaults.titleMedium.copy(fontFamily = PlexSans),
        titleSmall = defaults.titleSmall.copy(fontFamily = PlexSans),
        bodyLarge = defaults.bodyLarge.copy(fontFamily = PlexSans, letterSpacing = 0.sp),
        bodyMedium = defaults.bodyMedium.copy(fontFamily = PlexSans, letterSpacing = 0.sp),
        bodySmall = defaults.bodySmall.copy(fontFamily = PlexSans, letterSpacing = 0.sp),
        labelLarge = defaults.labelLarge.copy(fontFamily = PlexSans),
        labelMedium = defaults.labelMedium.copy(fontFamily = PlexSans),
        labelSmall = defaults.labelSmall.copy(fontFamily = PlexSans),
    )
}
