package dev.lhrb.app.glowkin.ui.theme

import androidx.compose.ui.graphics.Color

internal val Paper = Color(0xFFFFFCF0)
internal val Ink = Color(0xFF100F0F)
internal val Phosphor = Color(0xFF8EEA57)

internal val WarmSurface = Color(0xFFF2F0E5)
internal val WarmVariant = Color(0xFFE6E2D3)
internal val MutedInk = Color(0xFF575653)
internal val WarmOutline = Color(0xFFC8C4B7)
internal val Forest = Color(0xFF3B7D3F)
internal val GreenSelection = Color(0xFFDCECC8)
internal val WarmRed = Color(0xFFAF3029)

// Keep this order and size stable so existing herd names keep their colors.
private val AgentBodyColors = listOf(
    Color(0xFF9AAE58), // Lichen
    Color(0xFF639D66), // Fern
    Color(0xFF4D9C84), // Jade
    Color(0xFF6895B5), // Slate Blue
    Color(0xFF9787B6), // Iris
    Color(0xFFC38070), // Clay
    Color(0xFFC0954E), // Ochre
    Color(0xFFB17A97), // Rose
)

internal fun agentBodyColor(herdName: String): Color =
    AgentBodyColors[Math.floorMod(herdName.hashCode(), AgentBodyColors.size)]
