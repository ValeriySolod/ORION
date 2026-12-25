package com.orion.hometheater.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.orion.hometheater.R
import com.orion.hometheater.ui.theme.LocalOrionAppearance
import com.orion.hometheater.ui.theme.OrionColors
import com.orion.hometheater.ui.theme.OrionShapes
import com.orion.hometheater.ui.theme.OrionSpacing
import com.orion.hometheater.ui.theme.OrionTypography

enum class OrionIcon(val image: Int, val defaultSize: Dp = 16.dp) {
    Home(R.drawable.orion_ic_home),
    Search(R.drawable.orion_ic_search),
    Movies(R.drawable.orion_ic_movies),
    Series(R.drawable.orion_ic_series),
    Music(R.drawable.orion_ic_music),
    Photos(R.drawable.orion_ic_photos),
    Apps(R.drawable.orion_ic_apps),
    Settings(R.drawable.orion_ic_settings),
    Nas(R.drawable.orion_ic_nas),
    Play(R.drawable.orion_ic_play, 15.dp),
    Back(R.drawable.orion_ic_back, 14.dp),
    Previous(R.drawable.orion_ic_previous, 19.dp),
    Next(R.drawable.orion_ic_next, 19.dp),
    Microphone(R.drawable.orion_ic_microphone, 22.dp),
    Warning(R.drawable.orion_ic_warning, 42.dp),
}

@Composable
fun OrionSymbol(
    icon: OrionIcon,
    modifier: Modifier = Modifier,
    description: String? = null,
    size: Dp = icon.defaultSize,
    tint: Color = if (icon == OrionIcon.Warning) OrionColors.statusWarning else OrionColors.iconPrimary,
) {
    Image(
        painter = painterResource(icon.image),
        contentDescription = description,
        modifier = modifier.size(size),
        colorFilter = ColorFilter.tint(tint),
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun OrionText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = OrionColors.textPrimary,
    lines: Int = 1,
) {
    Text(text, modifier, color = color, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis)
}

enum class OrionActionKind { Light, Dark, Player, Music }

@Composable
fun OrionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: OrionActionKind = OrionActionKind.Light,
    icon: OrionIcon? = null,
    active: Boolean = false,
) {
    val (height, padding, style) = when (kind) {
        OrionActionKind.Light -> Triple(34.dp, 15.dp, OrionTypography.button)
        OrionActionKind.Dark -> Triple(30.dp, 12.dp, OrionTypography.button)
        OrionActionKind.Player -> Triple(31.dp, 12.dp, OrionTypography.player)
        OrionActionKind.Music -> Triple(34.dp, 10.dp, OrionTypography.detailsStrong)
    }
    val resting = when {
        kind == OrionActionKind.Light || active -> OrionColors.surfaceButton
        kind == OrionActionKind.Dark -> OrionColors.surfaceLabel
        else -> Color.Transparent
    }
    OrionControl(
        modifier.height(height),
        OrionShapes.button,
        padding,
        resting,
        onClick,
        arrangement = Arrangement.Center,
    ) { color ->
        if (icon != null) {
            OrionSymbol(icon, size = 15.dp, tint = color)
            Spacer(Modifier.width(OrionSpacing.s12))
        }
        OrionText(text, style, color = color)
    }
}

@Composable
fun OrionIconButton(icon: OrionIcon, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OrionControl(
        modifier.size(39.dp, 34.dp),
        OrionShapes.button,
        0.dp,
        Color.Transparent,
        onClick,
        arrangement = Arrangement.Center,
    ) { color ->
        OrionSymbol(icon, description = label, size = 19.dp, tint = color)
    }
}

@Composable
fun OrionBackButton(
    label: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    overArtwork: Boolean = false,
) {
    OrionControl(
        modifier.height(if (overArtwork) 33.dp else 26.dp),
        if (overArtwork) OrionShapes.tileSmall else OrionShapes.label,
        0.dp,
        if (overArtwork) LocalOrionAppearance.current.glass.panel else Color.Transparent,
        onBack,
    ) { color ->
        Spacer(Modifier.width(9.dp))
        OrionSymbol(OrionIcon.Back, size = if (overArtwork) 15.dp else 14.dp, tint = color)
        Spacer(Modifier.width(6.dp))
        OrionText(label, if (overArtwork) OrionTypography.button else OrionTypography.player, color = color)
        Spacer(Modifier.width(if (overArtwork) 13.dp else 9.dp))
    }
}

@Composable
fun <T> OrionFilters(
    choices: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(OrionSpacing.s10)) {
        choices.forEach { choice ->
            val isSelected = choice == selected
            OrionFilter(label(choice), isSelected, { onSelect(choice) })
        }
    }
}

@Composable
fun OrionFilter(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OrionControl(
        modifier.height(27.dp).semantics { this.selected = selected },
        OrionShapes.control,
        OrionSpacing.s22,
        if (selected) OrionColors.surfaceSelected else OrionColors.surfaceLabel,
        onClick,
    ) { color ->
        OrionText(text, OrionTypography.filter, color = color)
    }
}

@Composable
fun OrionButtonRow(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(OrionSpacing.s14),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun OrionSettingsRow(label: String, value: String, onNext: () -> Unit, modifier: Modifier = Modifier) {
    OrionControl(modifier.height(36.dp), OrionShapes.control, 10.dp, Color.Transparent, onNext) { color ->
        OrionText(label, OrionTypography.rowTitle, Modifier.weight(1f), color)
        Spacer(Modifier.width(OrionSpacing.s20))
        OrionText(value, OrionTypography.rowValue, color = color)
    }
}

@Composable
fun <T> OrionCyclingSetting(
    label: String,
    choices: List<T>,
    index: Int,
    valueLabel: @Composable (T) -> String,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val choice = choices.getOrNull(index) ?: return
    OrionSettingsRow(label, valueLabel(choice), { onSelect((index + 1) % choices.size) }, modifier)
}

@Composable
fun OrionChoiceRow(
    label: String,
    value: String,
    index: Int,
    count: Int,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OrionControl(modifier.size(364.dp, 29.dp), OrionShapes.control, 9.dp, Color.Transparent, onNext) { color ->
        OrionText(label, OrionTypography.details, Modifier.width(80.dp), color)
        OrionText(value, OrionTypography.detailsStrong, Modifier.weight(1f), color)
        Spacer(Modifier.width(OrionSpacing.s12))
        OrionText(stringResource(R.string.orion_choice_count, index, count), OrionTypography.details, color = color)
    }
}

@Composable
fun OrionPanelRow(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val style = if (selected) OrionTypography.currentTrack else OrionTypography.track
    OrionControl(
        modifier.size(258.dp, 32.dp).semantics { this.selected = selected },
        OrionShapes.control,
        9.dp,
        Color.Transparent,
        onClick,
    ) { color ->
        OrionText(label, style, Modifier.weight(1f), color)
        if (selected) {
            Spacer(Modifier.width(OrionSpacing.s12))
            OrionText(stringResource(R.string.orion_selected), style, color = color)
        }
    }
}

@Composable
fun OrionCategory(label: String, active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OrionControl(
        modifier.size(190.dp, 34.dp).semantics { selected = active },
        OrionShapes.button,
        10.dp,
        if (active) OrionColors.surfaceActive else Color.Transparent,
        onClick,
    ) { color ->
        OrionText(label, OrionTypography.button, color = color)
    }
}

@Composable
fun OrionTrackRow(
    number: String,
    title: String,
    playing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val style = if (playing) OrionTypography.currentTrack else OrionTypography.track
    OrionControl(
        modifier.size(332.dp, 38.dp),
        OrionShapes.button,
        10.dp,
        if (playing) OrionColors.surfaceActive else Color.Transparent,
        onClick,
    ) { color ->
        OrionText(number, style, Modifier.width(17.dp), color)
        Spacer(Modifier.width(11.dp))
        OrionText(title, style, Modifier.weight(1f), color)
        if (playing) {
            Spacer(Modifier.width(OrionSpacing.s12))
            OrionText(stringResource(R.string.orion_playing), style, color = color)
        }
    }
}

