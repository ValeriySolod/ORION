package com.orion.hometheater.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.orion.hometheater.R
import com.orion.hometheater.launch.InstalledTvApp
import com.orion.hometheater.launch.LaunchMode
import com.orion.hometheater.sources.HomePreferences
import com.orion.hometheater.sources.HomeTile
import com.orion.hometheater.sources.LibraryStore
import com.orion.hometheater.sources.StorageStatus
import com.orion.hometheater.sources.updateHome
import com.orion.hometheater.ui.components.OrionHomeDimensions
import com.orion.hometheater.ui.components.OrionMediaTile
import com.orion.hometheater.ui.components.OrionMediaTileKind
import com.orion.hometheater.ui.components.OrionSection
import com.orion.hometheater.ui.components.OrionSideMenu
import com.orion.hometheater.ui.components.OrionText
import com.orion.hometheater.ui.theme.OrionBackdrop
import com.orion.hometheater.ui.theme.OrionBackdropUse
import com.orion.hometheater.ui.theme.OrionBackground
import com.orion.hometheater.ui.theme.OrionLight
import com.orion.hometheater.ui.theme.OrionSpacing
import com.orion.hometheater.ui.theme.OrionTypography
import com.orion.hometheater.ui.theme.OrionWallpaper
import com.orion.library.PlaybackHandoffResult
import com.orion.library.WorkKind
import com.orion.metadata.ImageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Date
import kotlin.math.abs

private enum class HomeRoute { Home, Apps, Settings, Sources, Storage, Metadata, Library, Watching, Playback }

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun OrionHomeScreen(
    store: LibraryStore,
    launchMode: LaunchMode,
    installedApps: List<InstalledTvApp>,
    errorMessage: Int?,
    onOpenApps: () -> Unit,
    onLaunchApp: (InstalledTvApp) -> Unit,
    onOpenSettings: () -> Unit,
    onChooseHome: () -> Unit,
    onOpenSystemHome: () -> Unit,
    onClearError: () -> Unit,
    sources: @Composable (() -> Unit) -> Unit,
    storage: @Composable (() -> Unit) -> Unit,
    metadata: @Composable (() -> Unit) -> Unit,
    library: @Composable (WorkKind, String?, Boolean, () -> Unit) -> Unit,
    watching: @Composable (() -> Unit) -> Unit,
    playbackSettings: @Composable (() -> Unit) -> Unit,
) {
    var route by rememberSaveable { mutableStateOf(HomeRoute.Home) }
    var kind by rememberSaveable { mutableStateOf(WorkKind.FILM) }
    var workId by rememberSaveable { mutableStateOf<String?>(null) }
    var showNew by rememberSaveable { mutableStateOf(false) }
    var lastTile by rememberSaveable { mutableStateOf<HomeTile?>(null) }
    var lastMenu by rememberSaveable { mutableStateOf<OrionSection?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun open(destination: HomeRoute) {
        notice = null
        onClearError()
        route = destination
    }
    fun openLibrary(category: WorkKind, id: String? = null, new: Boolean = false) {
        kind = category
        workId = id
        showNew = new
        open(HomeRoute.Library)
    }

    val back = { open(HomeRoute.Home) }
    val settingsBack = { open(HomeRoute.Settings) }
    when (route) {
        HomeRoute.Library -> return library(kind, workId, showNew, back)
        HomeRoute.Sources -> return sources(settingsBack)
        HomeRoute.Storage -> return storage(settingsBack)
        HomeRoute.Metadata -> return metadata(settingsBack)
        HomeRoute.Watching -> return watching(settingsBack)
        HomeRoute.Playback -> return playbackSettings(settingsBack)
        else -> Unit
    }

    val index by store.central.index.collectAsState()
    val status by store.central.status.collectAsState()
    val record = index[HomePreferences.key]
    val preferences = remember(record) { HomePreferences.read(record) }
    val connected = status == StorageStatus.READ_ONLY || status == StorageStatus.READ_WRITE

    if (route == HomeRoute.Home) {
        val view by store.view.collectAsState()
        val media = remember(view) { homeMedia(view) }
        HomeMosaic(
            preferences, media, connected, errorMessage ?: notice, lastTile, lastMenu,
            stayOnHome = launchMode == LaunchMode.LAUNCHER,
            onTileFocus = { lastTile = it; lastMenu = null },
            onMenuFocus = { lastMenu = it },
            onSelect = { section ->
                when (section) {
                    OrionSection.Home -> Unit
                    OrionSection.Movies -> openLibrary(WorkKind.FILM)
                    OrionSection.Series -> openLibrary(WorkKind.SERIES)
                    OrionSection.Apps -> {
                        open(HomeRoute.Apps)
                        onOpenApps()
                    }
                    OrionSection.Settings -> open(HomeRoute.Settings)
                    OrionSection.Search, OrionSection.Music, OrionSection.Photos -> {
                        onClearError()
                        notice = R.string.home_section_unavailable
                    }
                }
            },
            onTileClick = { tile, item ->
                when (tile) {
                    HomeTile.Continue -> {
                        val request = item.watch?.request
                        if (!busy && request != null) {
                            busy = true
                            onClearError()
                            scope.launch {
                                try {
                                    notice = when (store.handoff.hand(request)) {
                                        PlaybackHandoffResult.STARTED -> null
                                        PlaybackHandoffResult.PLAYER_NOT_AVAILABLE -> R.string.watching_player_unavailable
                                        PlaybackHandoffResult.SOURCE_NOT_AVAILABLE -> R.string.library_source_elsewhere_short
                                    }
                                } catch (failure: CancellationException) {
                                    throw failure
                                } catch (_: Exception) {
                                    notice = R.string.watching_player_unavailable
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    }
                    HomeTile.New -> openLibrary(WorkKind.FILM, new = true)
                    HomeTile.Random, HomeTile.Favorite -> openLibrary(WorkKind.FILM, item.work.id)
                    HomeTile.Next -> openLibrary(WorkKind.SERIES, item.work.id)
                    HomeTile.Music, HomeTile.Photos -> Unit
                }
            },
        )
        return
    }

    fun change(transform: (HomePreferences) -> HomePreferences) {
        if (busy || status != StorageStatus.READ_WRITE) return
        busy = true
        notice = null
        scope.launch {
            try {
                if (!store.central.updateHome(transform)) notice = R.string.library_conflict
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                notice = R.string.home_save_failed
            } finally {
                busy = false
            }
        }
    }

    BackHandler(onBack = back)
    key(route) {
        val initial = remember { FocusRequester() }
        Surface(Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(OrionSpacing.s48),
                verticalArrangement = Arrangement.spacedBy(OrionSpacing.s24),
            ) {
                item {
                    Button(onClick = back, modifier = Modifier.focusRequester(initial)) {
                        Text(stringResource(R.string.back))
                    }
                    LaunchedEffect(Unit) { initial.requestFocus() }
                }
                (errorMessage ?: notice)?.let { message -> item { Text(stringResource(message)) } }
                if (route == HomeRoute.Apps) {
                    if (installedApps.isEmpty()) item { Text(stringResource(R.string.no_installed_apps)) }
                    items(installedApps, key = { it.component.flattenToString() }) { app ->
                        Button(onClick = { onLaunchApp(app) }) { Text(app.label) }
                    }
                } else {
                    item {
                        Button(onClick = { open(HomeRoute.Sources) }) { Text(stringResource(R.string.sources)) }
                    }
                    item {
                        Button(onClick = { open(HomeRoute.Storage) }) { Text(stringResource(R.string.storage_title)) }
                    }
                    item {
                        Button(onClick = { open(HomeRoute.Metadata) }) { Text(stringResource(R.string.metadata_title)) }
                    }
                    item {
                        Button(onClick = { open(HomeRoute.Playback) }) { Text(stringResource(R.string.settings_playback_title)) }
                    }
                    item {
                        Button(onClick = { open(HomeRoute.Watching) }) { Text(stringResource(R.string.watching_title)) }
                    }
                    item {
                        Button(onClick = { openLibrary(WorkKind.PERSONAL_VIDEO) }) { Text(stringResource(R.string.library_personal)) }
                    }
                    item {
                        Button(onClick = onOpenSettings) { Text(stringResource(R.string.system_settings)) }
                    }
                    item {
                        Button(onClick = onChooseHome) { Text(stringResource(R.string.choose_home_app)) }
                    }
                    if (launchMode == LaunchMode.LAUNCHER) {
                        item { Button(onClick = onOpenSystemHome) { Text(stringResource(R.string.open_system_home)) } }
                    }
                    item { Text(stringResource(R.string.home_customize)) }
                    if (status != StorageStatus.READ_WRITE) {
                        item { Text(stringResource(R.string.home_settings_read_only)) }
                    }
                    val editable = status == StorageStatus.READ_WRITE
                    items(preferences.order, key = { it.name }) { tile ->
                        val name = stringResource(tile.label)
                        Row(horizontalArrangement = Arrangement.spacedBy(OrionSpacing.s16)) {
                            Button(enabled = editable, onClick = {
                                change { current ->
                                    current.copy(hidden = if (tile in current.hidden) current.hidden - tile else current.hidden + tile)
                                }
                            }) {
                                Text(stringResource(
                                    if (tile in preferences.hidden) R.string.home_show_tile else R.string.home_hide_tile, name,
                                ))
                            }
                            Button(enabled = editable && tile != preferences.order.first(), onClick = {
                                change { it.move(tile, -1) }
                            }) { Text(stringResource(R.string.home_move_earlier, name)) }
                            Button(enabled = editable && tile != preferences.order.last(), onClick = {
                                change { it.move(tile, 1) }
                            }) { Text(stringResource(R.string.home_move_later, name)) }
                        }
                    }
                    item { Text(stringResource(R.string.home_background)) }
                    items(OrionWallpaper.entries) { wallpaper ->
                        val value = wallpaper.name
                        Button(enabled = editable, onClick = { change { it.copy(background = value) } }) {
                            Text(backgroundLabel(wallpaper.label, value == preferences.wallpaper().name && preferences.light() == null))
                        }
                    }
                    items(OrionLight.entries) { light ->
                        Button(enabled = editable, onClick = { change { it.copy(background = "light:" + light.name) } }) {
                            Text(backgroundLabel(lightLabel(light), light == preferences.light()))
                        }
                    }
                }
            }
        }
    }
}

private fun HomePreferences.move(tile: HomeTile, step: Int): HomePreferences {
    val index = order.indexOf(tile)
    val target = index + step
    if (index < 0 || target !in order.indices) return this
    return copy(order = order.toMutableList().apply {
        this[index] = this[target]
        this[target] = tile
    })
}

private fun HomePreferences.wallpaper() = OrionWallpaper.entries.firstOrNull { it.name == background } ?: OrionWallpaper.Rocks

private fun HomePreferences.light() = OrionLight.entries.firstOrNull { "light:" + it.name == background }

private fun lightLabel(light: OrionLight): Int = when (light) {
    OrionLight.Graphite -> R.string.orion_light_graphite
    OrionLight.Midnight -> R.string.orion_light_midnight
    OrionLight.Bordeaux -> R.string.orion_light_bordeaux
    OrionLight.Emerald -> R.string.orion_light_emerald
    OrionLight.Bronze -> R.string.orion_light_bronze
    OrionLight.Plum -> R.string.orion_light_plum
}

@Composable
private fun backgroundLabel(label: Int, selected: Boolean): String {
    val name = stringResource(label)
    return if (selected) stringResource(R.string.home_current_background, name) else name
}

@Composable
private fun HomeMosaic(
    preferences: HomePreferences,
    media: Map<HomeTile, HomeMedia>,
    connected: Boolean,
    notice: Int?,
    lastTile: HomeTile?,
    lastMenu: OrionSection?,
    stayOnHome: Boolean,
    onTileFocus: (HomeTile) -> Unit,
    onMenuFocus: (OrionSection) -> Unit,
    onSelect: (OrionSection) -> Unit,
    onTileClick: (HomeTile, HomeMedia) -> Unit,
) {
    val backdrop = remember(preferences.background) {
        preferences.light()?.let { OrionBackdrop.Coloured(it) } ?: OrionBackdrop.Wallpaper(preferences.wallpaper())
    }
    val tiles = remember(preferences.order, preferences.hidden, media.keys) {
        homeMosaic(preferences.order.filter { it !in preferences.hidden && it in media })
    }
    val tileFocus = remember { HomeTile.entries.associateWith { FocusRequester() } }
    val menuFocus = remember { OrionSection.entries.associateWith { FocusRequester() } }
    val initial = tiles.firstOrNull { it.tile == HomeTile.Continue } ?: tiles.firstOrNull()
    val returnTile = tiles.firstOrNull { it.tile == lastTile } ?: initial
    var focusedTile by remember { mutableStateOf<HomeTile?>(null) }
    var automaticMenuFocus by remember { mutableStateOf(tiles.isEmpty() && lastMenu == null && lastTile == null) }

    LaunchedEffect(Unit) {
        val target = lastMenu?.let(menuFocus::getValue) ?: returnTile?.let { tileFocus.getValue(it.tile) }
        (target ?: menuFocus.getValue(OrionSection.Home)).requestFocus()
    }
    LaunchedEffect(tiles) {
        val current = focusedTile
        if (current != null && tiles.none { it.tile == current }) {
            (tiles.firstOrNull()?.let { tileFocus.getValue(it.tile) } ?: menuFocus.getValue(OrionSection.Home)).requestFocus()
        } else if (automaticMenuFocus && initial != null) {
            automaticMenuFocus = false
            tileFocus.getValue(initial.tile).requestFocus()
        }
    }
    val focusIsInMosaic = lastMenu == null && lastTile != null
    BackHandler(enabled = stayOnHome || focusIsInMosaic) {
        if (focusIsInMosaic) menuFocus.getValue(OrionSection.Home).requestFocus()
    }
    OrionBackground(backdrop, use = OrionBackdropUse.Home) {
        HomeFrame {
            val menuWidth = OrionHomeDimensions.menuWidth
            val menuHeight = OrionHomeDimensions.menuHeight
            val menuGap = OrionSpacing.s16 + OrionSpacing.s16
            val gap = OrionSpacing.s24
            val gridWidth = OrionHomeDimensions.width - OrionSpacing.s48 * 2 - menuWidth - menuGap
            val gridHeight = menuHeight
            val cellWidth = (gridWidth - gap * 3) / 4
            val cellHeight = (gridHeight - gap * 2) / 3

            HomeMenu(connected, onSelect, Modifier.align(Alignment.TopStart)) { section ->
                Modifier.focusRequester(menuFocus.getValue(section))
                    .onFocusChanged {
                        if (it.isFocused) {
                            focusedTile = null
                            if (section != OrionSection.Home) automaticMenuFocus = false
                            onMenuFocus(section)
                        }
                    }
                    .focusProperties {
                        val index = section.ordinal
                        up = OrionSection.entries.getOrNull(index - 1)?.let(menuFocus::getValue) ?: FocusRequester.Cancel
                        down = OrionSection.entries.getOrNull(index + 1)?.let(menuFocus::getValue) ?: FocusRequester.Cancel
                        left = FocusRequester.Cancel
                        right = returnTile?.let { tileFocus.getValue(it.tile) } ?: FocusRequester.Cancel
                    }
            }
            for (cell in tiles) key(cell.tile) {
                val modifier = Modifier.offset(
                    x = menuWidth + menuGap + (cellWidth + gap) * cell.column,
                    y = (cellHeight + gap) * cell.row,
                ).size(
                    cellWidth * cell.tile.columns + gap * (cell.tile.columns - 1),
                    cellHeight * cell.tile.rows + gap * (cell.tile.rows - 1),
                ).focusRequester(tileFocus.getValue(cell.tile))
                    .onFocusChanged {
                        if (it.isFocused) {
                            automaticMenuFocus = false
                            focusedTile = cell.tile
                            onTileFocus(cell.tile)
                        }
                    }
                    .focusProperties {
                        fun target(dx: Int, dy: Int) = cell.neighbor(tiles, dx, dy)?.let { tileFocus.getValue(it.tile) }
                        left = target(-1, 0) ?: menuFocus.getValue(OrionSection.Home)
                        right = target(1, 0) ?: FocusRequester.Cancel
                        up = target(0, -1) ?: FocusRequester.Cancel
                        down = target(0, 1) ?: FocusRequester.Cancel
                    }
                val item = media.getValue(cell.tile)
                HomeMediaTile(cell.tile, item, modifier) { onTileClick(cell.tile, item) }
            }
            if (notice != null) {
                OrionText(
                    stringResource(notice), OrionTypography.details,
                    Modifier.align(Alignment.BottomEnd).padding(OrionSpacing.s24),
                )
            }
        }
    }
}

@Composable
private fun HomeFrame(content: @Composable BoxScope.() -> Unit) {
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = { Box(Modifier.fillMaxSize().padding(OrionSpacing.s48), content = content) },
    ) { measurables, constraints ->
        val width = OrionHomeDimensions.width.roundToPx()
        val height = OrionHomeDimensions.height.roundToPx()
        val scale = minOf(constraints.maxWidth.toFloat() / width, constraints.maxHeight.toFloat() / height)
        val frame = measurables.single().measure(Constraints.fixed(width, height))
        layout(constraints.maxWidth, constraints.maxHeight) {
            frame.placeWithLayer(
                ((constraints.maxWidth - width * scale) / 2).toInt(),
                ((constraints.maxHeight - height * scale) / 2).toInt(),
            ) {
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = scale
                scaleY = scale
            }
        }
    }
}

private fun HomeCell.neighbor(cells: List<HomeCell>, dx: Int, dy: Int): HomeCell? {
    fun distance(other: HomeCell): Int {
        val forward = when {
            dx < 0 -> column - other.right
            dx > 0 -> other.column - right
            dy < 0 -> row - other.bottom
            else -> other.row - bottom
        }
        if (forward < 0) return Int.MAX_VALUE
        val side = if (dx != 0) maxOf(row - other.bottom + 1, other.row - bottom + 1, 0)
            else maxOf(column - other.right + 1, other.column - right + 1, 0)
        val center = if (dx != 0) abs(row + bottom - other.row - other.bottom)
            else abs(column + right - other.column - other.right)
        return forward * 12 + side * 16 + center
    }
    return cells.asSequence().filter { it != this && distance(it) != Int.MAX_VALUE }.minByOrNull(::distance)
}

@Composable
private fun HomeMenu(
    connected: Boolean,
    onSelect: (OrionSection) -> Unit,
    modifier: Modifier,
    itemModifier: (OrionSection) -> Modifier,
) {
    val context = LocalContext.current
    val clock by produceState("", context) {
        while (true) {
            val now = System.currentTimeMillis()
            value = android.text.format.DateFormat.getTimeFormat(context).format(Date(now))
            delay(60_000L - now % 60_000L)
        }
    }
    OrionSideMenu(OrionSection.Home, clock, connected, onSelect, modifier, itemModifier)
}

@Composable
private fun HomeMediaTile(type: HomeTile, item: HomeMedia, modifier: Modifier, onClick: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { LibraryStore.get(context) }
    val bitmap by produceState<Bitmap?>(null, store, item.art) {
        value = null
        value = item.art.backdrop?.let { store.image(it, ImageRole.BACKDROP) }
            ?: item.art.poster?.let { store.image(it, ImageRole.POSTER) }
    }
    val artwork = remember(bitmap) { bitmap?.let { BitmapPainter(it.asImageBitmap()) } }
    val position = item.position
    val duration = position?.durationMs?.takeIf { it > 0 }
    val subtitle = when {
        position != null && duration != null -> {
            val minutes = ((duration - position.positionMs).coerceAtLeast(0) + 59_999) / 60_000
            stringResource(R.string.home_minutes_left, minutes)
        }
        position != null -> item.watch?.subtitle
        item.season != null && item.episode != null -> stringResource(R.string.home_season_episode, item.season, item.episode)
        else -> {
            val resolution = item.work.versions.firstOrNull()?.technical?.resolution
            listOfNotNull(resolution?.label(), item.subtitle)
                .joinToString(" · ").ifEmpty { null }
        }
    }
    OrionMediaTile(
        title = item.work.details.title,
        artwork = artwork,
        onClick = onClick,
        modifier = modifier,
        subtitle = subtitle,
        label = stringResource(type.label),
        progress = if (position != null && duration != null) (position.positionMs.toFloat() / duration).coerceIn(0f, 1f) else null,
        kind = if (type == HomeTile.Next) OrionMediaTileKind.AlbumOrEpisode else OrionMediaTileKind.Standard,
    )
}
