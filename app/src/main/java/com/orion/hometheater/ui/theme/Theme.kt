package com.orion.hometheater.ui.theme

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import com.orion.hometheater.R

object OrionSpacing {
    val s4 = 2.dp
    val s6 = 3.dp
    val s8 = 4.dp
    val s10 = 5.dp
    val s12 = 6.dp
    val s14 = 7.dp
    val s16 = 8.dp
    val s18 = 9.dp
    val s20 = 10.dp
    val s22 = 11.dp
    val s24 = 12.dp
    val s30 = 15.dp
    val s36 = 18.dp
    val s48 = 24.dp
}

object OrionShapes {
    val progress = 3.dp
    val badge = 4.dp
    val label = 7.dp
    val control = 8.dp
    val button = 9.dp
    val tileSmall = 11.dp
    val tile = 14.dp
    val panel = 18.dp
}

enum class OrionMotion(val label: Int) {
    Full(R.string.orion_motion_full),
    Calm(R.string.orion_motion_calm),
    Off(R.string.orion_motion_off);

    internal fun duration(full: Int) = when (this) {
        Full -> full
        Calm -> minOf(150, full)
        Off -> 0
    }
}

enum class OrionButtonStyle(val label: Int) {
    Polished(R.string.orion_style_polished),
    BackgroundColour(R.string.orion_style_colour),
}

data class OrionAppearance(
    val transparency: OrionTransparency = OrionTransparency.Medium,
    val motion: OrionMotion = OrionMotion.Full,
    val buttonStyle: OrionButtonStyle = OrionButtonStyle.Polished,
    val lowPower: Boolean = false,
    val screenInset: Dp = OrionSpacing.s48,
) {
    val glass: OrionGlass
        get() = if (lowPower) OrionGlass.Opaque else when (transparency) {
            OrionTransparency.Medium -> OrionGlass.Medium
            OrionTransparency.High -> OrionGlass.High
            OrionTransparency.Opaque -> OrionGlass.Opaque
        }
}

internal val OrionFocusEasing = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
val LocalOrionAppearance = staticCompositionLocalOf { OrionAppearance() }
internal val LocalOrionLight = staticCompositionLocalOf<OrionLight?> { null }

@Stable
internal class OrionPointerMode {
    var enabled by mutableStateOf(true)
        private set

    fun move() {
        enabled = true
    }

    fun key(key: Key): Boolean {
        if (key == Key.DirectionUp || key == Key.DirectionDown ||
            key == Key.DirectionLeft || key == Key.DirectionRight
        ) {
            enabled = false
        }
        return false
    }
}

internal val LocalOrionPointerMode = staticCompositionLocalOf<OrionPointerMode?> { null }

internal fun Dp.rounded() = RoundedCornerShape(this)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun ORIONHomeTheaterTheme(
    appearance: OrionAppearance = OrionAppearance(),
    content: @Composable () -> Unit,
) {
    val pointerMode = remember { OrionPointerMode() }
    CompositionLocalProvider(
        LocalOrionAppearance provides appearance,
        LocalOrionPointerMode provides pointerMode,
    ) {
        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = OrionColors.surfaceFocus,
                onPrimary = OrionColors.textOnFocus,
                background = OrionColors.surfaceApp,
                onBackground = OrionColors.textPrimary,
                surface = OrionColors.surfaceApp,
                onSurface = OrionColors.textPrimary,
            ),
            typography = Typography(
                displayLarge = OrionTypography.appLarge,
                displayMedium = OrionTypography.screen,
                displaySmall = OrionTypography.trackTitle,
                headlineLarge = OrionTypography.message,
                headlineMedium = OrionTypography.panel,
                headlineSmall = OrionTypography.subpanel,
                titleLarge = OrionTypography.tileTitle,
                titleMedium = OrionTypography.menu,
                titleSmall = OrionTypography.rowTitle,
                bodyLarge = OrionTypography.rowValue,
                bodyMedium = OrionTypography.description,
                bodySmall = OrionTypography.details,
                labelLarge = OrionTypography.button,
                labelMedium = OrionTypography.filter,
                labelSmall = OrionTypography.tileLabel,
            ),
            content = content,
        )
    }
}

@Composable
fun <T> OrionScreenTransition(target: T, content: @Composable (T) -> Unit) {
    val duration = LocalOrionAppearance.current.motion.duration(250)
    Crossfade(
        targetState = target,
        animationSpec = if (duration == 0) snap() else tween(duration),
        label = "Orion screen",
        content = content,
    )
}

