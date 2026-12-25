package com.orion.hometheater.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.orion.hometheater.R
import com.orion.hometheater.ui.theme.OrionColors
import com.orion.hometheater.ui.theme.OrionGlassPanel
import com.orion.hometheater.ui.theme.OrionShapes
import com.orion.hometheater.ui.theme.OrionTypography

enum class OrionSection(val label: Int, val icon: OrionIcon) {
    Home(R.string.orion_menu_home, OrionIcon.Home),
    Search(R.string.orion_menu_search, OrionIcon.Search),
    Movies(R.string.orion_menu_movies, OrionIcon.Movies),
    Series(R.string.orion_menu_series, OrionIcon.Series),
    Music(R.string.orion_menu_music, OrionIcon.Music),
    Photos(R.string.orion_menu_photos, OrionIcon.Photos),
    Apps(R.string.orion_menu_apps, OrionIcon.Apps),
    Settings(R.string.orion_menu_settings, OrionIcon.Settings),
}

internal object OrionHomeDimensions {
    val width = 960.dp
    val height = 540.dp
    val menuWidth = 176.dp
    val menuHeight = 492.dp
}

@Composable
fun OrionSideMenu(
    section: OrionSection,
    clock: String,
    nasConnected: Boolean,
    onSelect: (OrionSection) -> Unit,
    modifier: Modifier = Modifier,
    itemModifier: (OrionSection) -> Modifier = { Modifier },
) {
    OrionGlassPanel(modifier.size(OrionHomeDimensions.menuWidth, OrionHomeDimensions.menuHeight)) {
        Column(Modifier.fillMaxHeight().padding(start = 10.dp, end = 10.dp, top = 17.dp, bottom = 14.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 11.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrionText(stringResource(R.string.orion_wordmark), OrionTypography.logo)
                OrionText(clock, OrionTypography.clock)
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                OrionSection.entries.forEach { item ->
                    val active = item == section
                    OrionControl(
                        itemModifier(item).size(156.dp, 33.dp).semantics { selected = active },
                        OrionShapes.button,
                        10.dp,
                        if (active) OrionColors.surfaceActive else Color.Transparent,
                        { onSelect(item) },
                    ) { color ->
                        OrionSymbol(item.icon, tint = color)
                        Spacer(Modifier.width(10.dp))
                        OrionText(stringResource(item.label), OrionTypography.menu, color = color)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Box(Modifier.fillMaxWidth().height(.75.dp).background(OrionColors.lineDivider))
            val status = if (nasConnected) R.string.orion_nas_connected else R.string.orion_nas_unavailable
            val color = if (nasConnected) OrionColors.textPrimary else OrionColors.statusWarning
            Row(
                Modifier.padding(start = 10.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OrionSymbol(OrionIcon.Nas, tint = color)
                OrionText(stringResource(status), OrionTypography.details, color = color)
            }
        }
    }
}

@Composable
fun OrionSetupHeader(step: Int, modifier: Modifier = Modifier) {
    Row(
        modifier.size(386.dp, 19.dp).padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OrionText(stringResource(R.string.orion_wordmark), OrionTypography.logo)
        OrionText(stringResource(R.string.orion_setup_step, step.coerceIn(1, 6), 6), OrionTypography.details)
    }
}

@Composable
fun OrionSetupSteps(step: Int, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(6) { index ->
            OrionProgress(if (index < step) 1f else 0f, Modifier.width(57.5.dp), height = 3.dp)
        }
    }
}

