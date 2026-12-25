package com.orion.hometheater.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.orion.hometheater.ui.theme.OrionColors
import com.orion.hometheater.ui.theme.OrionShapes
import com.orion.hometheater.ui.theme.OrionTypography
import com.orion.hometheater.ui.theme.rounded

@Composable
fun OrionProgress(
    progress: Float,
    modifier: Modifier = Modifier,
    chapters: List<Float> = emptyList(),
    height: Dp = 6.dp,
) {
    val fraction = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
    Canvas(
        modifier.height(height).semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) },
    ) {
        val radius = CornerRadius(OrionShapes.progress.toPx())
        drawRoundRect(OrionColors.progressTrack, cornerRadius = radius)
        if (fraction > 0f) {
            drawRoundRect(OrionColors.progressFill, size = Size(size.width * fraction, size.height), cornerRadius = radius)
        }
        val marker = 2.dp.toPx()
        if (size.width >= marker) {
            chapters.forEach { chapter ->
                if (chapter.isFinite() && chapter > 0f && chapter < 1f) {
                    val x = (chapter * size.width - marker / 2).coerceIn(0f, size.width - marker)
                    drawRect(OrionColors.chapter, Offset(x, 0f), Size(marker, size.height))
                }
            }
        }
    }
}

@Composable
fun OrionPlayerTimeline(
    elapsed: String,
    remaining: String,
    progress: Float,
    modifier: Modifier = Modifier,
    chapters: List<Float> = emptyList(),
) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OrionText(elapsed, OrionTypography.playerTime)
        OrionProgress(progress, Modifier.weight(1f), chapters)
        OrionText(remaining, OrionTypography.playerTime)
    }
}

@Composable
fun OrionQualityBadge(label: String, modifier: Modifier = Modifier) {
    Box(
        modifier.height(18.dp)
            .border(1.dp, OrionColors.lineFocus.copy(alpha = .65f), OrionShapes.badge.rounded())
            .padding(horizontal = 4.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        OrionText(label, OrionTypography.tileLabel)
    }
}

