package com.orion.hometheater.ui.theme

import androidx.compose.ui.graphics.Color
import com.orion.hometheater.R

object OrionColors {
    val textPrimary = Color(0xFFFFFFFF)
    val textSecondary = Color(0xD9FFFFFF)
    val textOnFocus = Color(0xFF0C0D10)
    val iconPrimary = Color(0xFFFFFFFF)
    val statusWarning = Color(0xFFFFC46B)
    val surfaceApp = Color(0xFF08090C)
    val surfaceLabel = Color(0x9E0A0C12)
    val surfaceButton = Color(0x38FFFFFF)
    val surfaceActive = Color(0x30FFFFFF)
    val surfaceKey = Color(0x1FFFFFFF)
    val surfaceSelected = Color(0xF05C6276)
    val surfaceFocus = Color(0xFFFFFFFF)
    val surfaceFocusLow = Color(0xFFB9CDF5)
    val glowFocus = Color(0xFF3AA0D8)
    val lineDivider = Color(0x33FFFFFF)
    val lineFocus = Color(0xFFFFFFFF)
    val progressTrack = Color(0x54FFFFFF)
    val progressFill = Color(0xFFFFFFFF)
    val scrimHome = Color(0x570C0E14)
    val scrimSection = Color(0x6B0C0E14)
    val scrimOffline = Color(0x7F0C0E14)
    val scrimHigh = Color(0x4D0C0E14)
    val scrimOpaque = Color(0x850C0E14)
    val appTextDark = Color(0xFF16171B)
    val chapter = Color(0xFF3A2A1C)
}

enum class OrionTransparency(val label: Int) {
    Medium(R.string.orion_glass_medium),
    High(R.string.orion_glass_high),
    Opaque(R.string.orion_glass_opaque),
}

enum class OrionGlass(val panel: Color, val panelStrong: Color) {
    Medium(Color(0x8F12141C), Color(0xA30E1018)),
    High(Color(0x6112141C), Color(0x750E1018)),
    Opaque(Color(0xFA14161E), Color(0xFA14161E)),
}

enum class OrionLight(
    val base: Color,
    val light1: Color,
    val light2: Color,
    val buttonStart: Color,
    val buttonEnd: Color,
) {
    Graphite(Color(0xFF14161D), Color(0xFF5B6478), Color(0xFF8A8F9E), Color(0xFF5B6478), Color(0xFF5D606A)),
    Midnight(Color(0xFF081027), Color(0xFF2F5FC4), Color(0xFF3AA0D8), Color(0xFF2F5FC4), Color(0xFF276C91)),
    Bordeaux(Color(0xFF22060F), Color(0xFFB03049), Color(0xFFE07A4E), Color(0xFFB03049), Color(0xFF975234)),
    Emerald(Color(0xFF05201B), Color(0xFF1F9A78), Color(0xFF7CC46A), Color(0xFF197B60), Color(0xFF4B7740)),
    Bronze(Color(0xFF241404), Color(0xFFC08434), Color(0xFFE0B460), Color(0xFF9A6A2A), Color(0xFF886D3B)),
    Plum(Color(0xFF150A2A), Color(0xFF7D46C0), Color(0xFFD05AA8), Color(0xFF7D46C0), Color(0xFF8C3D71)),
}

