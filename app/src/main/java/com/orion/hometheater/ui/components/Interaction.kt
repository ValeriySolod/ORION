package com.orion.hometheater.ui.components

import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.orion.hometheater.ui.theme.LocalOrionAppearance
import com.orion.hometheater.ui.theme.LocalOrionLight
import com.orion.hometheater.ui.theme.LocalOrionPointerMode
import com.orion.hometheater.ui.theme.OrionButtonStyle
import com.orion.hometheater.ui.theme.OrionColors
import com.orion.hometheater.ui.theme.OrionFocusEasing
import com.orion.hometheater.ui.theme.OrionLight

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.orionClickable(
    interactions: MutableInteractionSource,
    role: Role?,
    action: () -> Unit,
): Modifier {
    val pointerMode = LocalOrionPointerMode.current
    val requester = remember { FocusRequester() }
    return this
        .focusRequester(requester)
        .onPreviewKeyEvent { pointerMode?.key(it.key) ?: false }
        .pointerInput(pointerMode) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if ((event.type == PointerEventType.Move || event.type == PointerEventType.Enter) &&
                        event.changes.any { it.type == PointerType.Mouse }
                    ) {
                        pointerMode?.move()
                    }
                }
            }
        }
        .hoverable(interactions)
        .clickable(interactionSource = interactions, indication = null, role = role) {
            requester.requestFocus()
            action()
        }
}

@Composable
internal fun OrionControl(
    modifier: Modifier,
    radius: Dp,
    horizontalPadding: Dp,
    resting: Color,
    action: () -> Unit,
    role: Role? = Role.Button,
    arrangement: Arrangement.Horizontal = Arrangement.Start,
    content: @Composable RowScope.(Color) -> Unit,
) {
    val appearance = LocalOrionAppearance.current
    val light = LocalOrionLight.current ?: OrionLight.Midnight
    val pointerMode = LocalOrionPointerMode.current
    val coloured = appearance.buttonStyle == OrionButtonStyle.BackgroundColour
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    val pressed by interactions.collectIsPressedAsState()
    val hover = hovered && pointerMode?.enabled != false && !focused && !pressed
    val highlight = focused || pressed
    val duration = appearance.motion.duration(if (pressed) 80 else 150)
    val focusAmount by animateFloatAsState(
        if (highlight) 1f else 0f,
        if (duration == 0) snap() else tween(duration, easing = OrionFocusEasing),
        label = "Orion control focus",
    )
    val hoverAmount by animateFloatAsState(
        if (hover) 1f else 0f,
        if (duration == 0) snap() else tween(duration, easing = OrionFocusEasing),
        label = "Orion hover",
    )
    val outset by animateFloatAsState(
        when {
            pressed -> -.5f
            focused -> 1f
            else -> 0f
        },
        if (duration == 0) snap() else tween(duration, easing = OrionFocusEasing),
        label = "Orion control edge",
    )
    val opacity by animateFloatAsState(
        if (pressed) .85f else 1f,
        if (duration == 0) snap() else tween(duration),
        label = "Orion control opacity",
    )
    val foreground = if (highlight && !coloured && focusAmount >= .5f) {
        OrionColors.textOnFocus
    } else {
        OrionColors.textPrimary
    }
    val glow = light.light2
    Row(
        modifier
            .zIndex(if (highlight) 2f else if (hover) 1f else 0f)
            .drawWithCache {
                val edge = outset.dp.toPx()
                val corner = (radius.toPx() + edge).coerceAtLeast(0f)
                val topLeft = Offset(-edge, -edge)
                val extent = Size(size.width + edge * 2f, size.height + edge * 2f)
                val end = if (coloured) Offset(size.width, size.height) else Offset(0f, size.height)
                val focusStart = if (coloured) light.buttonStart else OrionColors.surfaceFocus
                val focusEnd = if (coloured) light.buttonEnd else OrionColors.surfaceFocusLow
                val hoverStart = if (coloured) glow.copy(alpha = .34f) else Color.White.copy(alpha = .30f)
                val hoverEnd = if (coloured) hoverStart else Color.White.copy(alpha = .10f)
                val fillStart = lerp(lerp(resting, hoverStart, hoverAmount), focusStart, focusAmount)
                val fillEnd = lerp(lerp(resting, hoverEnd, hoverAmount), focusEnd, focusAmount)
                val fill = Brush.linearGradient(
                    listOf(fillStart.copy(alpha = fillStart.alpha * opacity), fillEnd.copy(alpha = fillEnd.alpha * opacity)),
                    end = end,
                )
                val border = if (highlight) {
                    val white = OrionColors.lineFocus.copy(alpha = opacity)
                    Brush.linearGradient(listOf(white, white), end = end)
                } else {
                    val upper = if (coloured) glow.copy(alpha = .8f) else Color.White.copy(alpha = .7f)
                    val lower = if (coloured) upper else Color.White.copy(alpha = .1f)
                    Brush.verticalGradient(
                        listOf(upper.copy(alpha = upper.alpha * hoverAmount), lower.copy(alpha = lower.alpha * hoverAmount)),
                        endY = size.height,
                    )
                }
                val stroke = (if (highlight && coloured) 1.5.dp else 1.dp).toPx()
                val bounds = RectF(topLeft.x, topLeft.y, topLeft.x + extent.width, topLeft.y + extent.height)
                val shadow = if (focused && !pressed && !appearance.lowPower) {
                    OrionShadow(
                        bounds,
                        corner,
                        (if (coloured) 20.dp else 22.dp).toPx(),
                        (if (coloured) 4.dp else 7.dp).toPx(),
                        glow.copy(alpha = (if (coloured) .65f else .55f) * focusAmount),
                    )
                } else null
                val glint = Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = .75f * focusAmount), Color.Transparent),
                    startY = topLeft.y,
                    endY = topLeft.y + 5.dp.toPx(),
                )
                onDrawBehind {
                    shadow?.let { drawIntoCanvas { canvas -> it.draw(canvas.nativeCanvas) } }
                    drawRoundRect(fill, topLeft, extent, CornerRadius(corner))
                    if (focused && !pressed && !coloured && !appearance.lowPower) {
                        drawRoundRect(glint, topLeft, extent, CornerRadius(corner))
                    }
                    if (highlight || hoverAmount > 0f) {
                        drawRoundRect(
                            border,
                            topLeft - Offset(stroke / 2f, stroke / 2f),
                            Size(extent.width + stroke, extent.height + stroke),
                            CornerRadius(corner + stroke / 2f),
                            style = Stroke(stroke),
                        )
                    }
                }
            }
            .orionClickable(interactions, role, action)
            .padding(horizontal = horizontalPadding),
        horizontalArrangement = arrangement,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content(foreground)
    }
}

internal class OrionShadow(
    private val bounds: RectF,
    private val radius: Float,
    blur: Float,
    offset: Float,
    color: Color,
) {
    private val outline = Path().apply { addRoundRect(bounds, radius, radius, Path.Direction.CW) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = android.graphics.Color.BLACK
        setShadowLayer(blur / 2f, 0f, offset, color.toArgb())
    }

    fun draw(canvas: android.graphics.Canvas) {
        val saveCount = canvas.save()
        canvas.clipOutPath(outline)
        canvas.drawRoundRect(bounds, radius, radius, paint)
        canvas.restoreToCount(saveCount)
    }
}

