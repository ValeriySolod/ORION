package com.orion.hometheater.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.orion.hometheater.R
import com.orion.hometheater.ui.theme.LocalOrionAppearance
import com.orion.hometheater.ui.theme.OrionColors
import com.orion.hometheater.ui.theme.OrionFocusEasing
import com.orion.hometheater.ui.theme.OrionLight
import com.orion.hometheater.ui.theme.OrionMotion
import com.orion.hometheater.ui.theme.OrionShapes
import com.orion.hometheater.ui.theme.OrionTypography
import com.orion.hometheater.ui.theme.OrionWallpaper
import com.orion.hometheater.ui.theme.image
import com.orion.hometheater.ui.theme.rounded

@Composable
private fun OrionTileSurface(
    modifier: Modifier,
    radius: Dp,
    onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val appearance = LocalOrionAppearance.current
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val duration = appearance.motion.duration(450)
    val focus by animateFloatAsState(
        if (focused) 1f else 0f,
        if (duration == 0) snap() else tween(duration, easing = OrionFocusEasing),
        label = "Orion tile focus",
    )
    Box(
        modifier
            .zIndex(if (focused) 1f else 0f)
            .graphicsLayer {
                val scale = if (appearance.motion == OrionMotion.Full) 1f + .02f * focus else 1f
                scaleX = scale
                scaleY = scale
            }
            .drawWithCache {
                val corner = radius.toPx()
                val stroke = 2.5.dp.toPx()
                val shadow = if (appearance.lowPower) null else OrionShadow(
                    android.graphics.RectF(0f, 0f, size.width, size.height),
                    corner,
                    (20f + 20f * focus).dp.toPx(),
                    (7f + 8f * focus).dp.toPx(),
                    Color.Black.copy(alpha = .38f + .22f * focus),
                )
                onDrawWithContent {
                    shadow?.let { drawIntoCanvas { canvas -> it.draw(canvas.nativeCanvas) } }
                    drawContent()
                    if (focused || focus > 0f) {
                        val opacity = if (focused) maxOf(.65f, focus) else focus
                        drawRoundRect(
                            OrionColors.lineFocus.copy(alpha = opacity),
                            Offset(-stroke / 2f, -stroke / 2f),
                            Size(size.width + stroke, size.height + stroke),
                            CornerRadius(corner + stroke / 2f),
                            style = Stroke(stroke),
                        )
                    }
                }
            }
            .orionClickable(interactions, Role.Button, onClick),
    ) {
        Box(Modifier.matchParentSize().clip(radius.rounded()), content = content)
    }
}

enum class OrionMediaTileKind { Standard, AlbumOrEpisode, Poster, Small }

@Composable
fun OrionMediaTile(
    title: String,
    artwork: Painter?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    label: String? = null,
    progress: Float? = null,
    available: Boolean = true,
    kind: OrionMediaTileKind = OrionMediaTileKind.Standard,
    titleLogo: Painter? = null,
    alignment: Alignment = Alignment.Center,
) {
    val poster = kind == OrionMediaTileKind.Poster
    val small = kind == OrionMediaTileKind.Small
    val titleStyle = if (kind == OrionMediaTileKind.AlbumOrEpisode || small) {
        OrionTypography.smallTileTitle
    } else OrionTypography.tileTitle
    val frame = when (kind) {
        OrionMediaTileKind.Poster -> modifier.size(134.5.dp, 213.dp)
        OrionMediaTileKind.Small -> modifier.size(160.dp, 93.dp)
        else -> modifier.defaultMinSize(minWidth = 171.dp, minHeight = 156.dp)
    }
    val filter = if (available) null else remember {
        val grayscale = ColorMatrix().apply { setToSaturation(.15f) }
        ColorFilter.colorMatrix(ColorMatrix().apply {
            setToScale(.62f, .62f, .62f, 1f)
            timesAssign(grayscale)
        })
    }
    OrionTileSurface(frame, if (small) OrionShapes.tileSmall else OrionShapes.tile, onClick) {
        Box(Modifier.matchParentSize().background(LocalOrionAppearance.current.glass.panel))
        if (artwork != null) {
            Image(
                artwork, null, Modifier.matchParentSize(),
                alignment = alignment, contentScale = ContentScale.Crop, colorFilter = filter,
            )
            TileGradient(Modifier.matchParentSize(), if (poster) .62f else .78f)
        }
        val badge = if (available) label else stringResource(R.string.orion_unavailable)
        if (badge != null) {
            OrionText(
                badge,
                OrionTypography.tileLabel,
                Modifier.align(Alignment.TopStart).padding(10.dp)
                    .background(OrionColors.surfaceLabel, OrionShapes.label.rounded())
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
        val gap = if (poster) 3.dp else 4.dp
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(
                start = if (poster) 11.dp else if (small) 10.dp else 14.dp,
                end = if (poster || small) 7.dp else 14.dp,
                bottom = if (poster) 11.dp else if (small) 8.dp else 13.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            if (titleLogo == null) {
                OrionText(title, titleStyle, lines = 2)
            } else {
                val height = if (kind == OrionMediaTileKind.AlbumOrEpisode || small) 38.dp else 40.dp
                Image(titleLogo, title, Modifier.fillMaxWidth().height(height), alignment = Alignment.CenterStart)
            }
            if (subtitle != null) {
                OrionText(subtitle, if (poster) OrionTypography.tileYear else OrionTypography.tileSubtitle)
            }
            if (progress != null) {
                OrionProgress(progress, Modifier.fillMaxWidth(), height = 4.dp)
            }
        }
    }
}

@Composable
private fun TileGradient(modifier: Modifier, fraction: Float) {
    Canvas(modifier) {
        drawRect(
            Brush.verticalGradient(
                listOf(Color.Transparent, Color.Black.copy(alpha = .8f)),
                startY = size.height * (1f - fraction),
                endY = size.height,
            ),
        )
    }
}

@Composable
fun OrionPhotoTile(
    image: Painter,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier,
    alignment: Alignment = Alignment.Center,
) {
    OrionTileSurface(modifier, OrionShapes.tile, onClick) {
        Image(image, description, Modifier.matchParentSize(), alignment = alignment, contentScale = ContentScale.Crop)
    }
}

@Composable
fun OrionAppTile(
    title: String,
    palette: OrionAppPalette,
    onClick: () -> Unit,
    modifier: Modifier,
    wide: Boolean = false,
    titleStyle: androidx.compose.ui.text.TextStyle = if (wide) OrionTypography.appLarge else OrionTypography.app,
) {
    OrionTileSurface(modifier, OrionShapes.tile, onClick) {
        Canvas(
            Modifier.matchParentSize()
                .border(.75.dp, Color.White.copy(alpha = .22f), OrionShapes.tile.rounded()),
        ) {
            val direction = Offset(.5f, .8660254f)
            val length = size.width * direction.x + size.height * direction.y
            val delta = direction * (length / 2f)
            drawRect(Brush.linearGradient(listOf(palette.light, palette.dark), center - delta, center + delta))
        }
        OrionText(
            title,
            titleStyle.copy(textAlign = TextAlign.Center),
            Modifier.align(Alignment.Center).padding(horizontal = 10.dp),
            if (palette.darkText) OrionColors.appTextDark else OrionColors.textPrimary,
        )
    }
}

@Composable
fun OrionWallpaperSample(
    wallpaper: OrionWallpaper,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OrionBackgroundSample(wallpaper.image, stringResource(wallpaper.label), selected, onClick, modifier.height(88.dp))
}

@Composable
fun OrionColourSample(
    light: OrionLight,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = when (light) {
        OrionLight.Graphite -> R.string.orion_light_graphite
        OrionLight.Midnight -> R.string.orion_light_midnight
        OrionLight.Bordeaux -> R.string.orion_light_bordeaux
        OrionLight.Emerald -> R.string.orion_light_emerald
        OrionLight.Bronze -> R.string.orion_light_bronze
        OrionLight.Plum -> R.string.orion_light_plum
    }
    OrionBackgroundSample(light.image, stringResource(label), selected, onClick, modifier.height(65.dp))
}

@Composable
private fun OrionBackgroundSample(
    image: Int,
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    OrionTileSurface(modifier.width(145.dp).semantics { this.selected = selected }, OrionShapes.tileSmall, onClick) {
        Image(painterResource(image), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        TileGradient(Modifier.matchParentSize(), .60f)
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 9.dp, end = 9.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OrionText(title, OrionTypography.tileSubtitleStrong, Modifier.weight(1f))
            if (selected) OrionText(stringResource(R.string.orion_selected), OrionTypography.tileSubtitleStrong)
        }
    }
}

@Composable
fun OrionTilePlaceholder(modifier: Modifier, title: String? = null, wide: Boolean = false, large: Boolean = false) {
    val shape = OrionShapes.tile.rounded()
    Box(
        modifier.background(LocalOrionAppearance.current.glass.panel, shape)
            .border(.75.dp, Color.White.copy(alpha = .18f), shape)
            .padding(14.dp),
    ) {
        if (title != null) OrionText(title, OrionTypography.smallTileTitle)
        Column(Modifier.align(Alignment.BottomStart), verticalArrangement = Arrangement.spacedBy(if (large) 24.dp else 6.dp)) {
            val bar = Modifier.background(OrionColors.surfaceActive, OrionShapes.badge.rounded())
            Box(bar.size(if (wide || large) 130.dp else 94.dp, if (large) 24.dp else 15.dp))
            Box(bar.size(if (wide || large) 84.dp else 64.dp, 11.dp))
        }
    }
}

