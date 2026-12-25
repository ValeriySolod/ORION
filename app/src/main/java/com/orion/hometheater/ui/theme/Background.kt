package com.orion.hometheater.ui.theme

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.orion.hometheater.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class OrionWallpaper(val image: Int, internal val blurred: Int, val label: Int) {
    Rocks(R.drawable.orion_wall_skeli, R.drawable.orion_blur_skeli, R.string.orion_wall_rocks),
    Winter(R.drawable.orion_wall_zyma, R.drawable.orion_blur_zyma, R.string.orion_wall_winter),
    Sunset(R.drawable.orion_wall_zakhid, R.drawable.orion_blur_zakhid, R.string.orion_wall_sunset),
    BlueForest(R.drawable.orion_wall_synii_lis, R.drawable.orion_blur_synii_lis, R.string.orion_wall_forest),
    Aurora(R.drawable.orion_wall_siaivo, R.drawable.orion_blur_siaivo, R.string.orion_wall_aurora),
    City(R.drawable.orion_wall_misto_nich, R.drawable.orion_blur_misto_nich, R.string.orion_wall_city),
}

val OrionLight.image: Int
    get() = when (this) {
        OrionLight.Graphite -> R.drawable.orion_svitlo_hrafit
        OrionLight.Midnight -> R.drawable.orion_svitlo_opivnich
        OrionLight.Bordeaux -> R.drawable.orion_svitlo_bordo
        OrionLight.Emerald -> R.drawable.orion_svitlo_smarahd
        OrionLight.Bronze -> R.drawable.orion_svitlo_bronza
        OrionLight.Plum -> R.drawable.orion_svitlo_slyva
    }

sealed interface OrionBackdrop {
    data class Wallpaper(val wallpaper: OrionWallpaper) : OrionBackdrop
    data class Coloured(val light: OrionLight) : OrionBackdrop
    data class Artwork(val image: Int, val blurred: Int? = null) : OrionBackdrop
    data object Solid : OrionBackdrop
}

enum class OrionBackdropUse { Home, Section, Offline, FullScreen }

@Stable
private class BackdropCoordinates {
    var origin by mutableStateOf(Offset.Zero)
    var size by mutableStateOf(IntSize.Zero)
}

private data class GlassBackdrop(
    val coordinates: BackdropCoordinates,
    val blurred: Int?,
    val scrim: Color,
)

private val LocalGlassBackdrop = staticCompositionLocalOf<GlassBackdrop?> { null }

@Composable
fun OrionBackground(
    backdrop: OrionBackdrop,
    modifier: Modifier = Modifier,
    use: OrionBackdropUse = OrionBackdropUse.Section,
    moveLight: Boolean = true,
    videoPlaying: Boolean = false,
    oledProtection: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val appearance = LocalOrionAppearance.current
    val pointer = LocalOrionPointerMode.current
    val coordinates = remember { BackdropCoordinates() }
    val duration = appearance.motion.duration(600)
    val animateLight = moveLight && appearance.motion == OrionMotion.Full && !appearance.lowPower
    val scrim = when {
        use == OrionBackdropUse.FullScreen -> Color.Transparent
        use == OrionBackdropUse.Offline -> OrionColors.scrimOffline
        appearance.glass == OrionGlass.Opaque -> OrionColors.scrimOpaque
        appearance.glass == OrionGlass.High -> OrionColors.scrimHigh
        use == OrionBackdropUse.Home -> OrionColors.scrimHome
        else -> OrionColors.scrimSection
    }

    Box(
        modifier.fillMaxSize()
            .background(OrionColors.surfaceApp)
            .onPreviewKeyEvent { pointer?.key(it.key) ?: false }
            .onGloballyPositioned {
                coordinates.origin = it.positionInRoot()
                coordinates.size = it.size
            },
    ) {
        Crossfade(
            targetState = backdrop,
            modifier = Modifier.matchParentSize(),
            animationSpec = if (duration == 0) snap() else tween(duration),
            label = "Orion background",
        ) { shown ->
            Box(Modifier.fillMaxSize()) {
                when (shown) {
                    is OrionBackdrop.Wallpaper -> BackdropImage(shown.wallpaper.image)
                    is OrionBackdrop.Artwork -> BackdropImage(shown.image)
                    is OrionBackdrop.Coloured -> if (animateLight) {
                        MovingLight(shown.light, !videoPlaying && !oledProtection && shown == backdrop)
                    } else {
                        BackdropImage(shown.light.image)
                    }
                    OrionBackdrop.Solid -> Unit
                }
                if (shown is OrionBackdrop.Wallpaper || shown is OrionBackdrop.Artwork) {
                    Box(Modifier.matchParentSize().background(scrim))
                }
            }
        }

        val blurred = when (backdrop) {
            is OrionBackdrop.Wallpaper -> backdrop.wallpaper.blurred
            is OrionBackdrop.Artwork -> backdrop.blurred
            else -> null
        }
        CompositionLocalProvider(
            LocalOrionLight provides (backdrop as? OrionBackdrop.Coloured)?.light,
            LocalGlassBackdrop provides GlassBackdrop(coordinates, blurred, scrim),
        ) {
            content()
        }
    }
}

@Composable
private fun BackdropImage(image: Int) {
    Image(painterResource(image), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
}

private data class LightSpot(
    val image: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val opacity: Float,
    val period: Float,
    val secondColour: Boolean = false,
)

private val lightSpots = listOf(
    LightSpot(R.drawable.orion_light_1, -130, -210, 625, 500, .66f, 60f),
    LightSpot(R.drawable.orion_light_2, 560, -150, 550, 440, .47f, 71f, true),
    LightSpot(R.drawable.orion_light_3, 310, 240, 600, 480, .43f, 83f),
    LightSpot(R.drawable.orion_light_4, 750, 310, 400, 320, .27f, 90f, true),
)

@Composable
private fun MovingLight(light: OrionLight, running: Boolean) {
    val elapsed = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(running) {
        if (running) {
            var previous = withFrameNanos { it }
            while (true) {
                val current = withFrameNanos { it }
                elapsed.floatValue += (current - previous) / 1_000_000_000f
                previous = current
            }
        }
    }
    val painters = lightSpots.map { painterResource(it.image) }
    val grain = ImageBitmap.imageResource(R.drawable.orion_grain)
    val grainBrush = remember(grain) { ShaderBrush(ImageShader(grain, TileMode.Repeated, TileMode.Repeated)) }
    Canvas(Modifier.fillMaxSize().background(light.base)) {
        val seconds = elapsed.floatValue
        val scale = maxOf(size.width / 960f, size.height / 540f)
        val origin = Offset((size.width - 960f * scale) / 2f, (size.height - 540f * scale) / 2f)
        clipRect {
            lightSpots.forEachIndexed { index, spot ->
                val angle = (seconds / spot.period) * (2.0 * PI)
                val x = origin.x + (spot.x - 180f + 20f * (cos(angle).toFloat() - 1f)) * scale
                val y = origin.y + (spot.y - 180f + 20f * sin(angle).toFloat()) * scale
                val tint = ColorFilter.tint(if (spot.secondColour) light.light2 else light.light1)
                translate(x, y) {
                    with(painters[index]) {
                        draw(
                            Size((spot.width + 360f) * scale, (spot.height + 360f) * scale),
                            alpha = spot.opacity,
                            colorFilter = tint,
                        )
                    }
                }
            }
        }
        drawRect(grainBrush)
    }
}

@Composable
fun OrionGlassPanel(
    modifier: Modifier = Modifier,
    strong: Boolean = false,
    overVideo: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val appearance = LocalOrionAppearance.current
    val backdrop = LocalGlassBackdrop.current
    val shape = OrionShapes.panel.rounded()
    val panel = if (strong) appearance.glass.panelStrong else appearance.glass.panel
    val position = remember { mutableStateOf(Offset.Zero) }

    Box(modifier.onGloballyPositioned { position.value = it.positionInRoot() }) {
        Box(Modifier.matchParentSize().clip(shape)) {
            if (!overVideo && appearance.glass != OrionGlass.Opaque && backdrop != null) {
                val duration = appearance.motion.duration(600)
                Crossfade(
                    targetState = backdrop.blurred,
                    modifier = Modifier.matchParentSize(),
                    animationSpec = if (duration == 0) snap() else tween(duration),
                    label = "Orion glass backdrop",
                ) { resource ->
                    if (resource != null) {
                        val painter = painterResource(resource)
                        Canvas(Modifier.fillMaxSize()) {
                            val root = backdrop.coordinates.size
                            if (root.width == 0 || root.height == 0) return@Canvas
                            val scale = maxOf(root.width / 16f, root.height / 9f)
                            val width = scale * 16f
                            val height = scale * 9f
                            val offset = backdrop.coordinates.origin - position.value
                            translate(
                                offset.x + (root.width - width) / 2f,
                                offset.y + (root.height - height) / 2f,
                            ) {
                                with(painter) { draw(Size(width, height)) }
                            }
                            drawRect(backdrop.scrim)
                        }
                    }
                }
            }
            Box(
                Modifier.matchParentSize()
                    .background(panel)
                    .border(.75.dp, OrionColors.textPrimary.copy(alpha = .18f), shape),
            )
        }

        content()
    }
}

