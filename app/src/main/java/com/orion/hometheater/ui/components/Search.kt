package com.orion.hometheater.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.orion.hometheater.R
import com.orion.hometheater.ui.theme.OrionColors
import com.orion.hometheater.ui.theme.OrionGlassPanel
import com.orion.hometheater.ui.theme.OrionShapes
import com.orion.hometheater.ui.theme.OrionTypography

@Composable
fun OrionSearchField(
    query: String,
    onMicrophone: (() -> Unit)?,
    modifier: Modifier = Modifier,
    microphoneModifier: Modifier = Modifier,
    resultCount: Int? = null,
    showCursor: Boolean = true,
    listening: Boolean = false,
    voiceLevel: Float = 0f,
) {
    val frame = modifier.size(720.dp, 56.dp).then(
        if (listening) Modifier.searchOutline(OrionShapes.panel) else Modifier,
    )
    OrionGlassPanel(frame) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OrionSymbol(if (listening) OrionIcon.Microphone else OrionIcon.Search, size = 22.dp)
            Spacer(Modifier.width(11.dp))
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                OrionText(query, OrionTypography.search, Modifier.weight(1f, fill = false))
                if (listening) {
                    Spacer(Modifier.width(12.dp))
                    OrionVoiceLevel(voiceLevel)
                } else if (showCursor) {
                    Spacer(Modifier.width(3.dp))
                    Box(Modifier.size(2.dp, 27.dp).background(OrionColors.surfaceFocus))
                }
            }
            if (resultCount != null) {
                Spacer(Modifier.width(8.dp))
                OrionText(stringResource(R.string.orion_search_result_count, resultCount), OrionTypography.details)
            }
            if (onMicrophone != null && !listening) {
                Spacer(Modifier.width(18.dp))
                val interactions = remember { MutableInteractionSource() }
                val focused by interactions.collectIsFocusedAsState()
                OrionSymbol(
                    OrionIcon.Microphone,
                    microphoneModifier.then(if (focused) Modifier.searchOutline(OrionShapes.button) else Modifier)
                        .orionClickable(interactions, Role.Button, onMicrophone),
                    description = stringResource(R.string.orion_voice_search),
                )
            }
        }
    }
}

private fun Modifier.searchOutline(radius: Dp): Modifier = drawWithCache {
    val stroke = 2.5.dp.toPx()
    val outset = stroke / 2f
    onDrawWithContent {
        drawContent()
        drawRoundRect(
            OrionColors.lineFocus,
            Offset(-outset, -outset),
            Size(size.width + stroke, size.height + stroke),
            CornerRadius(radius.toPx() + outset),
            style = Stroke(stroke),
        )
    }
}

@Composable
private fun OrionVoiceLevel(level: Float) {
    val fraction = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
    Canvas(Modifier.size(39.dp, 24.dp)) {
        val ratios = listOf(.32f, .64f, 1f, .54f, .28f)
        ratios.forEachIndexed { index, ratio ->
            val barHeight = size.height * ratio * (.27f + .73f * fraction)
            val barWidth = 3.dp.toPx()
            val x = index * size.width / ratios.size
            drawRoundRect(
                OrionColors.textPrimary,
                Offset(x, (size.height - barHeight) / 2),
                Size(barWidth, barHeight),
                CornerRadius(barWidth / 2),
            )
        }
    }
}

sealed interface OrionKeyboardAction {
    data class Insert(val text: String) : OrionKeyboardAction
    data class Replace(val text: String) : OrionKeyboardAction
    data object Delete : OrionKeyboardAction
    data object Clear : OrionKeyboardAction
}

@Composable
fun OrionKeyboard(
    onAction: (OrionKeyboardAction) -> Unit,
    modifier: Modifier = Modifier,
    firstKeyModifier: Modifier = Modifier,
) {
    val letters = stringResource(R.string.orion_keyboard_letters).split(' ')
    OrionGlassPanel(modifier.size(280.dp, 424.dp)) {
        Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            letters.chunked(6).forEachIndexed { row, keys ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    keys.forEachIndexed { column, key ->
                        OrionKeyboardKey(
                            key, { onAction(OrionKeyboardAction.Insert(key)) },
                            modifier = if (row == 0 && column == 0) firstKeyModifier else Modifier,
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OrionKeyboardKey(stringResource(R.string.orion_keyboard_space), { onAction(OrionKeyboardAction.Insert(" ")) }, span = 2)
                OrionKeyboardKey(stringResource(R.string.orion_keyboard_delete), { onAction(OrionKeyboardAction.Delete) }, span = 2)
                OrionKeyboardKey(stringResource(R.string.orion_keyboard_clear), { onAction(OrionKeyboardAction.Clear) }, span = 2)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val sciFi = stringResource(R.string.orion_keyboard_scifi)
                val drama = stringResource(R.string.orion_keyboard_drama_4k)
                OrionKeyboardKey(sciFi, { onAction(OrionKeyboardAction.Replace(sciFi)) }, span = 3)
                OrionKeyboardKey(drama, { onAction(OrionKeyboardAction.Replace(drama)) }, span = 3)
            }
        }
    }
}

@Composable
fun OrionKeyboardKey(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, span: Int = 1) {
    val columns = span.coerceIn(1, 3)
    OrionControl(
        modifier.size((43 * columns - 4).dp, 46.5.dp),
        OrionShapes.control,
        0.dp,
        OrionColors.surfaceKey,
        onClick,
        arrangement = Arrangement.Center,
    ) { color ->
        OrionText(text, if (columns == 1) OrionTypography.key else OrionTypography.wideKey, color = color)
    }
}

