package com.orion.hometheater.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.orion.hometheater.R
import com.orion.hometheater.sources.LibraryStore
import com.orion.hometheater.sources.StorageStatus
import com.orion.library.Edition
import com.orion.library.EditionKind
import com.orion.library.Episode
import com.orion.library.LibraryFilter
import com.orion.library.LibraryView
import com.orion.library.MediaLocation
import com.orion.library.MediaVersion
import com.orion.library.PlaybackHandoffResult
import com.orion.library.PlaybackRequest
import com.orion.library.WatchStatus
import com.orion.library.Work
import com.orion.library.WorkKind
import com.orion.metadata.ImageRole
import com.orion.scanner.AudioFormat
import com.orion.scanner.HdrFormat
import com.orion.scanner.MediaTechnical
import com.orion.scanner.Resolution
import com.orion.scanner.Stereo3d
import com.orion.scanner.TechnicalOrigin
import com.orion.scanner.VideoCodec
import com.orion.storage.RecordKey
import com.orion.storage.Section
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

private enum class Tab { ALL, GENRES, COLLECTIONS, NEW, FAVORITES }

private sealed interface Route {
    data class Browse(val tab: Tab) : Route
    data object Filters : Route
    data class Genre(val name: String) : Route
    data class Franchise(val id: String) : Route
    data class Collection(val id: String) : Route
    data class Detail(val workId: String) : Route
    data class EpisodeDetail(val episodeId: String) : Route
    data class AddToCollection(val workId: String) : Route
    data class EditMetadata(val entryId: String) : Route
}

private data class UiMessage(val text: Int, val argument: String? = null)

private val CARD_WIDTH = 176.dp
private const val COLUMNS = 6

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun LibraryScreen(
    store: LibraryStore,
    kind: WorkKind,
    onBack: () -> Unit,
    initialWorkId: String? = null,
    showNew: Boolean = false,
) {
    val view by store.view.collectAsState()
    val storage by store.central.status.collectAsState()
    val scope = rememberCoroutineScope()
    var stack by remember(kind, initialWorkId, showNew) {
        mutableStateOf(listOfNotNull(
            Route.Browse(if (showNew) Tab.NEW else Tab.ALL),
            initialWorkId?.let { Route.Detail(it) },
        ))
    }
    var filter by remember(kind) { mutableStateOf(LibraryFilter()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<UiMessage?>(null) }
    var lastOpened by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val listStates = remember(kind) { mutableMapOf<Route, LazyListState>() }
    val route = stack.last()

    fun open(next: Route, from: String? = null) {
        message = null
        confirmDelete = false
        if (from != null) lastOpened = from
        stack = stack + next
    }

    fun back() {
        message = null
        confirmDelete = false
        if (stack.size > 1) stack = stack.dropLast(1) else onBack()
    }

    fun operation(block: suspend () -> UiMessage?) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                message = block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = UiMessage(R.string.library_error)
            } finally {
                busy = false
            }
        }
    }

    fun saved(result: Boolean) = UiMessage(if (result) R.string.library_saved else R.string.library_conflict)

    fun play(work: Work, unitId: String, version: MediaVersion, location: MediaLocation, title: String, choose: Boolean) = operation {
        val resume = view.resume(unitId)?.takeIf { it.versionId == null || it.versionId == version.id }
        val request = PlaybackRequest(work.id, unitId, version.id, location, title, version.edition, version.technical,
            resume?.positionMs, choose)
        when (store.handoff.hand(request)) {
            PlaybackHandoffResult.STARTED -> null
            PlaybackHandoffResult.PLAYER_NOT_AVAILABLE -> UiMessage(R.string.library_player_unavailable, location.name)
            PlaybackHandoffResult.SOURCE_NOT_AVAILABLE -> UiMessage(R.string.library_source_elsewhere, location.name)
        }
    }

    if (route is Route.EditMetadata) {
        MetadataScreen(store.metadata, onBack = { back() }, initial = RecordKey(Section.CATALOG, route.entryId))
        return
    }

    BackHandler { if (!busy) back() }
    val library = view.library
    val works = library.works.filter { it.kind == kind }
    val grid: List<Work> = when (route) {
        is Route.Browse -> when (route.tab) {
            Tab.ALL -> view.filter(kind, filter)
            Tab.NEW -> view.newArrivals(kind)
            Tab.FAVORITES -> works.filter { it.id in view.favorites }
            else -> emptyList()
        }
        is Route.Genre -> works.filter { work -> work.details.genres.any { it.equals(route.name, ignoreCase = true) } }
        is Route.Franchise -> library.franchises.firstOrNull { it.id == route.id }?.workIds.orEmpty().mapNotNull { library.byId[it] }
        is Route.Collection -> view.collections.firstOrNull { it.id == route.id }?.workIds.orEmpty().mapNotNull { library.byId[it] }
        else -> emptyList()
    }
    val episodeTargets = (route as? Route.Detail)?.let { library.byId[it.workId] }?.episodes.orEmpty().map { it.id }
    val restoring = lastOpened != null && (grid.any { it.id == lastOpened } || lastOpened in episodeTargets)

    Surface(modifier = Modifier.fillMaxSize()) {
        key(route) {
            val focus = remember { FocusRequester() }
            val restore = remember { FocusRequester() }
            val listState = listStates.getOrPut(route) { LazyListState() }
            LaunchedEffect(Unit) {
                val restored = restoring && runCatching { restore.requestFocus() }.isSuccess
                if (!restored) runCatching { focus.requestFocus() }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 48.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Button(onClick = { if (!busy) back() }, modifier = Modifier.focusRequester(focus)) {
                        Text(stringResource(R.string.back))
                    }
                }
                item { Text(stringResource(kind.title()), style = MaterialTheme.typography.headlineMedium) }
                storage.notice()?.let { notice -> item { Text(stringResource(notice)) } }
                if (busy) item { Text(stringResource(R.string.library_busy)) }
                message?.let { current ->
                    item {
                        Text(if (current.argument == null) stringResource(current.text)
                            else stringResource(current.text, current.argument))
                    }
                }
                when (route) {
                    is Route.Browse -> {
                        item {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                items(Tab.entries) { tab ->
                                    Button(onClick = {
                                        message = null
                                        stack = stack.dropLast(1) + Route.Browse(tab)
                                    }) { Text(selected(stringResource(tab.title()), tab == route.tab)) }
                                }
                                item {
                                    Button(onClick = { open(Route.Filters) }) {
                                        Text(selected(stringResource(R.string.library_filters), !filter.isEmpty))
                                    }
                                }
                            }
                        }
                        when (route.tab) {
                            Tab.GENRES -> {
                                val genres = view.genres(kind)
                                if (genres.isEmpty()) item { Text(stringResource(R.string.library_no_genres)) }
                                items(genres.chunked(COLUMNS)) { row ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        row.forEach { genre ->
                                            Button(onClick = { open(Route.Genre(genre)) }) { Text(genre) }
                                        }
                                    }
                                }
                            }
                            Tab.COLLECTIONS -> collections(view, kind, busy,
                                onOpenFranchise = { open(Route.Franchise(it)) },
                                onOpenCollection = { open(Route.Collection(it)) },
                                onCreate = { name -> operation { saved(store.createCollection(name)) } })
                            else -> {
                                if (route.tab == Tab.ALL && !filter.isEmpty) item {
                                    Button(onClick = { filter = LibraryFilter() }) {
                                        Text(stringResource(R.string.library_clear_filters))
                                    }
                                }
                                if (works.isEmpty()) item { Text(stringResource(R.string.library_empty)) }
                                else if (grid.isEmpty()) item { Text(stringResource(R.string.library_nothing_found)) }
                                workGrid(store, view, grid, lastOpened, restore) { open(Route.Detail(it.id), it.id) }
                            }
                        }
                    }
                    Route.Filters -> filters(view, kind, filter) { filter = it }
                    is Route.Genre -> {
                        item { Text(route.name, style = MaterialTheme.typography.titleLarge) }
                        workGrid(store, view, grid, lastOpened, restore) { open(Route.Detail(it.id), it.id) }
                    }
                    is Route.Franchise -> {
                        val franchise = library.franchises.firstOrNull { it.id == route.id }
                        item {
                            Text(franchise?.name ?: stringResource(R.string.library_not_available),
                                style = MaterialTheme.typography.titleLarge)
                            Text(stringResource(R.string.library_franchise_auto))
                        }
                        workGrid(store, view, grid, lastOpened, restore) { open(Route.Detail(it.id), it.id) }
                    }
                    is Route.Collection -> {
                        val collection = view.collections.firstOrNull { it.id == route.id }
                        if (collection == null) item { Text(stringResource(R.string.library_not_available)) }
                        else {
                            item {
                                Text(collection.name, style = MaterialTheme.typography.titleLarge)
                                var name by remember(collection.name) { mutableStateOf(collection.name) }
                                SourceField(R.string.library_collection_name, name, !busy) { name = it.take(200) }
                                Button(enabled = !busy && name.isNotBlank() && name != collection.name, onClick = {
                                    operation { saved(store.renameCollection(collection.id, name)) }
                                }) { Text(stringResource(R.string.library_rename)) }
                                if (confirmDelete) {
                                    Text(stringResource(R.string.library_delete_confirm))
                                    Button(enabled = !busy, onClick = {
                                        confirmDelete = false
                                        operation {
                                            val deleted = store.deleteCollection(collection.id)
                                            if (deleted) stack = stack.dropLast(1)
                                            saved(deleted)
                                        }
                                    }) { Text(stringResource(R.string.library_delete)) }
                                } else {
                                    Button(enabled = !busy, onClick = { confirmDelete = true }) {
                                        Text(stringResource(R.string.library_delete))
                                    }
                                }
                            }
                            if (grid.isEmpty()) item { Text(stringResource(R.string.library_collection_empty)) }
                            workGrid(store, view, grid, lastOpened, restore) { open(Route.Detail(it.id), it.id) }
                        }
                    }
                    is Route.Detail -> {
                        val work = library.byId[route.workId]
                        if (work == null) item { Text(stringResource(R.string.library_not_available)) }
                        else workDetail(store, view, work, busy, lastOpened, restore,
                            onFavorite = { operation { saved(store.setFavorite(work, work.id !in view.favorites)) } },
                            onWatched = { units, watched -> operation { saved(store.setWatched(units, watched)) } },
                            onCollections = { open(Route.AddToCollection(work.id)) },
                            onFranchise = { open(Route.Franchise(it)) },
                            onEdit = { open(Route.EditMetadata(it)) },
                            onEpisode = { open(Route.EpisodeDetail(it.id), it.id) },
                            onPlay = { version, location, choose -> play(work, work.id, version, location, work.details.title, choose) })
                    }
                    is Route.EpisodeDetail -> {
                        val episode = library.episodes[route.episodeId]
                        val series = episode?.let { library.byId[it.seriesId] }
                        if (episode == null || series == null) item { Text(stringResource(R.string.library_not_available)) }
                        else episodeDetail(store, view, series, episode, busy,
                            onWatched = { watched -> operation { saved(store.setWatched(listOf(episode.id), watched)) } },
                            onEdit = { open(Route.EditMetadata(it)) },
                            onPlay = { version, location, choose ->
                                play(series, episode.id, version, location, series.details.title + " · " +
                                    (episode.title ?: location.name), choose)
                            })
                    }
                    is Route.AddToCollection -> {
                        val work = library.byId[route.workId]
                        if (work == null) item { Text(stringResource(R.string.library_not_available)) }
                        else {
                            item { Text(work.details.title, style = MaterialTheme.typography.titleLarge) }
                            if (view.collections.isEmpty()) item { Text(stringResource(R.string.library_no_collections)) }
                            items(view.collections, key = { it.id }) { collection ->
                                val member = work.id in collection.workIds
                                Button(enabled = !busy, onClick = {
                                    operation { saved(store.setInCollection(collection.id, work, !member)) }
                                }) {
                                    Text(stringResource(if (member) R.string.library_remove_from else R.string.library_add_to,
                                        collection.name))
                                }
                            }
                            item {
                                var name by remember { mutableStateOf("") }
                                SourceField(R.string.library_new_collection, name, !busy) { name = it.take(200) }
                                Button(enabled = !busy && name.isNotBlank(), onClick = {
                                    val value = name
                                    name = ""
                                    operation { saved(store.createCollection(value)) }
                                }) { Text(stringResource(R.string.library_create_collection)) }
                            }
                        }
                    }
                    is Route.EditMetadata -> Unit
                }
            }
        }
    }
}

private fun LazyListScope.workGrid(
    store: LibraryStore,
    view: LibraryView,
    works: List<Work>,
    lastOpened: String?,
    restore: FocusRequester,
    onOpen: (Work) -> Unit,
) {
    items(works.chunked(COLUMNS)) { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            row.forEach { work ->
                WorkCard(store, view, work, if (work.id == lastOpened) restore else null) { onOpen(work) }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun WorkCard(store: LibraryStore, view: LibraryView, work: Work, focus: FocusRequester?, onClick: () -> Unit) {
    Button(onClick = onClick,
        modifier = Modifier.width(CARD_WIDTH).then(if (focus != null) Modifier.focusRequester(focus) else Modifier)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Poster(store, work.art.poster, ImageRole.POSTER, CARD_WIDTH - 32.dp, 200.dp, work.details.title)
            Text(work.details.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(work.details.year?.toString(), stringResource(view.status(work).title()),
                if (work.id in view.favorites) stringResource(R.string.library_favorite_mark) else null).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun Poster(store: LibraryStore, asset: String?, role: ImageRole, width: Dp, height: Dp, description: String) {
    var image by remember(asset) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(asset) { image = asset?.let { store.image(it, role) } }
    val bitmap = image
    if (bitmap != null) {
        Image(bitmap.asImageBitmap(), description, Modifier.width(width).height(height), contentScale = ContentScale.Crop)
    } else {
        Box(Modifier.width(width).height(height), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.library_no_image), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
private fun LazyListScope.collections(
    view: LibraryView,
    kind: WorkKind,
    busy: Boolean,
    onOpenFranchise: (String) -> Unit,
    onOpenCollection: (String) -> Unit,
    onCreate: (String) -> Unit,
) {
    val franchises = view.library.franchises.filter { franchise ->
        franchise.workIds.any { view.library.byId[it]?.kind == kind }
    }
    if (kind == WorkKind.FILM) {
        item { Text(stringResource(R.string.library_franchises), style = MaterialTheme.typography.titleLarge) }
        if (franchises.isEmpty()) item { Text(stringResource(R.string.library_no_franchises)) }
        items(franchises, key = { it.id }) { franchise ->
            Button(onClick = { onOpenFranchise(franchise.id) }) {
                Text(stringResource(R.string.library_collection_count, franchise.name, franchise.workIds.size))
            }
        }
    }
    item { Text(stringResource(R.string.library_manual_collections), style = MaterialTheme.typography.titleLarge) }
    if (view.collections.isEmpty()) item { Text(stringResource(R.string.library_no_collections)) }
    items(view.collections, key = { it.id }) { collection ->
        val count = collection.workIds.count { view.library.byId[it]?.kind == kind }
        Button(onClick = { onOpenCollection(collection.id) }) {
            Text(stringResource(R.string.library_collection_count, collection.name, count))
        }
    }
    item {
        var name by remember { mutableStateOf("") }
        SourceField(R.string.library_new_collection, name, !busy) { name = it.take(200) }
        Button(enabled = !busy && name.isNotBlank(), onClick = {
            val value = name
            name = ""
            onCreate(value)
        }) { Text(stringResource(R.string.library_create_collection)) }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
private fun LazyListScope.filters(view: LibraryView, kind: WorkKind, filter: LibraryFilter, change: (LibraryFilter) -> Unit) {
    val options = view.options(kind)
    item { Text(stringResource(R.string.library_filters), style = MaterialTheme.typography.titleLarge) }
    item {
        Button(enabled = !filter.isEmpty, onClick = { change(LibraryFilter()) }) {
            Text(stringResource(R.string.library_clear_filters))
        }
    }
    filterRow(R.string.library_filter_status, WatchStatus.entries, filter.status, { stringResource(it.title()) }) {
        change(filter.copy(status = it))
    }
    item {
        Button(onClick = { change(filter.copy(favoritesOnly = !filter.favoritesOnly)) }) {
            Text(selected(stringResource(R.string.library_favorites_only), filter.favoritesOnly))
        }
    }
    val genres = view.genres(kind)
    filterRow(R.string.library_filter_genre, genres, filter.genre, { it }) { change(filter.copy(genre = it)) }
    filterRow(R.string.library_filter_resolution, options.resolutions.toList(), filter.resolution, { it.label() }) {
        change(filter.copy(resolution = it))
    }
    if (options.has3d) item {
        Button(onClick = { change(filter.copy(only3d = !filter.only3d)) }) {
            Text(selected(stringResource(R.string.library_filter_3d), filter.only3d))
        }
    }
    filterRow(R.string.library_filter_hdr, options.hdr.toList(), filter.hdr, { it.label() }) { change(filter.copy(hdr = it)) }
    filterRow(R.string.library_filter_video_codec, options.videoCodecs.toList(), filter.videoCodec, { it.label() }) {
        change(filter.copy(videoCodec = it))
    }
    filterRow(R.string.library_filter_audio, options.audio.toList(), filter.audio, { it.label() }) {
        change(filter.copy(audio = it))
    }
    filterRow(R.string.library_filter_audio_language, options.audioLanguages.toList(), filter.audioLanguage,
        { languageName(it) }) { change(filter.copy(audioLanguage = it)) }
    filterRow(R.string.library_filter_subtitle_language, options.subtitleLanguages.toList(), filter.subtitleLanguage,
        { languageName(it) }) { change(filter.copy(subtitleLanguage = it)) }
    item { Text(stringResource(R.string.library_filter_note)) }
}

@OptIn(ExperimentalTvMaterial3Api::class)
private fun <T> LazyListScope.filterRow(
    title: Int,
    values: List<T>,
    current: T?,
    label: @Composable (T) -> String,
    choose: (T?) -> Unit,
) {
    if (values.isEmpty()) return
    item {
        Text(stringResource(title))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(values) { value ->
                Button(onClick = { choose(if (value == current) null else value) }) {
                    Text(selected(label(value), value == current))
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
private fun LazyListScope.workDetail(
    store: LibraryStore,
    view: LibraryView,
    work: Work,
    busy: Boolean,
    lastOpened: String?,
    restore: FocusRequester,
    onFavorite: () -> Unit,
    onWatched: (List<String>, Boolean) -> Unit,
    onCollections: () -> Unit,
    onFranchise: (String) -> Unit,
    onEdit: (String) -> Unit,
    onEpisode: (Episode) -> Unit,
    onPlay: (MediaVersion, MediaLocation, Boolean) -> Unit,
) {
    val details = work.details
    item {
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Poster(store, work.art.poster, ImageRole.POSTER, 200.dp, 300.dp, details.title)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(details.title, style = MaterialTheme.typography.headlineSmall)
                details.originalTitle?.takeIf { it != details.title }?.let { Text(it) }
                Text(listOfNotNull(details.year?.toString(), details.rating?.let { stringResource(R.string.library_rating, it) },
                    stringResource(view.status(work).title())).joinToString(" · "))
                if (details.genres.isNotEmpty()) Text(details.genres.joinToString(", "))
                details.capturedAt?.let { Text(stringResource(R.string.library_captured, it)) }
                details.directors?.let { Text(stringResource(R.string.library_directors, it)) }
                details.cast?.let { Text(stringResource(R.string.library_cast, it), maxLines = 3, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
    details.description?.let { item { Text(it) } }
    item {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Button(enabled = !busy, onClick = onFavorite) {
                    Text(stringResource(if (work.id in view.favorites) R.string.library_unfavorite else R.string.library_favorite))
                }
            }
            item {
                val watched = view.status(work) == WatchStatus.WATCHED
                Button(enabled = !busy, onClick = { onWatched(view.library.units(work), !watched) }) {
                    Text(stringResource(if (watched) R.string.library_mark_unwatched else R.string.library_mark_watched))
                }
            }
            item { Button(enabled = !busy, onClick = onCollections) { Text(stringResource(R.string.library_collections_button)) } }
            val entry = work.versions.firstOrNull()?.primary?.entryId ?: work.episodes.firstOrNull()?.versions?.firstOrNull()?.primary?.entryId
            if (entry != null) item {
                Button(enabled = !busy, onClick = { onEdit(entry) }) { Text(stringResource(R.string.library_edit_metadata)) }
            }
        }
    }
    val franchise = view.library.franchises.firstOrNull { work.id in it.workIds }
    if (franchise != null) item {
        Button(onClick = { onFranchise(franchise.id) }) { Text(stringResource(R.string.library_open_franchise, franchise.name)) }
    }
    if (work.kind == WorkKind.SERIES) {
        for (season in work.seasons) {
            item {
                Text(season.number?.let { stringResource(R.string.library_season, it) }
                    ?: stringResource(R.string.library_season_unknown), style = MaterialTheme.typography.titleLarge)
                val ids = season.episodes.map { it.id }
                val watched = ids.all { view.status(it) == WatchStatus.WATCHED }
                Button(enabled = !busy, onClick = { onWatched(ids, !watched) }) {
                    Text(stringResource(if (watched) R.string.library_season_unwatched else R.string.library_season_watched))
                }
            }
            items(season.episodes, key = { it.id }) { episode ->
                Button(onClick = { onEpisode(episode) },
                    modifier = if (episode.id == lastOpened) Modifier.focusRequester(restore) else Modifier) {
                    Text(listOfNotNull(episode.number?.let { stringResource(R.string.library_episode_number, it) }, episode.title,
                        stringResource(view.status(episode.id).title()),
                        if (episode.versions.size > 1) stringResource(R.string.library_version_count, episode.versions.size) else null)
                        .joinToString(" · "))
                }
            }
        }
    } else {
        versions(work.versions, busy, onEdit, onPlay)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
private fun LazyListScope.episodeDetail(
    store: LibraryStore,
    view: LibraryView,
    series: Work,
    episode: Episode,
    busy: Boolean,
    onWatched: (Boolean) -> Unit,
    onEdit: (String) -> Unit,
    onPlay: (MediaVersion, MediaLocation, Boolean) -> Unit,
) {
    item {
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Poster(store, episode.art.poster ?: series.art.poster, ImageRole.POSTER, 160.dp, 240.dp, series.details.title)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(series.details.title, style = MaterialTheme.typography.titleLarge)
                Text(listOfNotNull(episode.season?.let { stringResource(R.string.library_season, it) },
                    episode.number?.let { stringResource(R.string.library_episode_number, it) }).joinToString(" · "))
                episode.title?.let { Text(it, style = MaterialTheme.typography.headlineSmall) }
                Text(stringResource(view.status(episode.id).title()))
            }
        }
    }
    episode.description?.let { item { Text(it) } }
    item {
        val watched = view.status(episode.id) == WatchStatus.WATCHED
        Button(enabled = !busy, onClick = { onWatched(!watched) }) {
            Text(stringResource(if (watched) R.string.library_mark_unwatched else R.string.library_mark_watched))
        }
    }
    versions(episode.versions, busy, onEdit, onPlay)
}

@OptIn(ExperimentalTvMaterial3Api::class)
private fun LazyListScope.versions(
    versions: List<MediaVersion>,
    busy: Boolean,
    onEdit: (String) -> Unit,
    onPlay: (MediaVersion, MediaLocation, Boolean) -> Unit,
) {
    item {
        Text(stringResource(R.string.library_versions, versions.size), style = MaterialTheme.typography.titleLarge)
    }
    items(versions, key = { it.id }) { version ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(listOfNotNull(editionLabel(version.edition), version.technical.resolution?.label()).joinToString(" · ")
                .ifEmpty { version.primary.name }, style = MaterialTheme.typography.titleMedium)
            technicalLines(version.technical).forEach { Text(it) }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(version.locations, key = { it.entryId }) { location ->
                    Button(enabled = !busy, onClick = { onPlay(version, location, false) }) {
                        Text(if (version.locations.size == 1) stringResource(R.string.library_play_version)
                            else stringResource(R.string.library_play_copy, location.name))
                    }
                }
                items(version.locations, key = { "with-" + it.entryId }) { location ->
                    Button(enabled = !busy, onClick = { onPlay(version, location, true) }) {
                        Text(if (version.locations.size == 1) stringResource(R.string.library_play_with)
                            else stringResource(R.string.library_play_copy_with, location.name))
                    }
                }
                item {
                    Button(enabled = !busy, onClick = { onEdit(version.id) }) {
                        Text(stringResource(R.string.library_edit_version))
                    }
                }
            }
            version.locations.forEach { location ->
                Text(listOfNotNull(location.name, if (!location.availableHere) stringResource(R.string.library_other_device) else null)
                    .joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            }
            if (version.locations.size > 1) Text(stringResource(R.string.library_identical_copies),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun technicalLines(info: MediaTechnical): List<String> {
    if (info.isEmpty) return listOf(stringResource(R.string.library_tech_unknown))
    val lines = mutableListOf<String>()
    val video = listOfNotNull(
        if (info.width != null && info.height != null) "${info.width}×${info.height}" else info.resolution?.label(),
        info.videoCodec?.label(),
        info.hdr.sortedBy { it.ordinal }.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.label() },
        info.stereo3d?.let { stringResource(it.title()) },
    )
    if (video.isNotEmpty()) lines += stringResource(R.string.library_tech_video, video.joinToString(" · "))
    info.audioTracks.forEachIndexed { index, track ->
        val parts = listOfNotNull(track.language?.let(::languageName),
            track.formats.sortedBy { it.ordinal }.takeIf { it.isNotEmpty() }?.joinToString(" + ") { it.label() },
            track.channels?.let { stringResource(R.string.library_tech_channels, it) })
        lines += stringResource(R.string.library_tech_audio_track, index + 1,
            parts.joinToString(" · ").ifEmpty { stringResource(R.string.library_tech_unknown_short) })
    }
    if (info.audioLabels.isNotEmpty()) lines += stringResource(R.string.library_tech_audio_labels,
        info.audioLabels.sortedBy { it.ordinal }.joinToString(", ") { it.label() })
    val unknownShort = stringResource(R.string.library_tech_unknown_short)
    val forcedLabel = stringResource(R.string.library_tech_forced)
    if (info.subtitleTracks.isNotEmpty()) lines += stringResource(R.string.library_tech_subtitles,
        info.subtitleTracks.joinToString(", ") { track ->
            listOfNotNull(track.language?.let(::languageName) ?: unknownShort,
                track.format, if (track.forced) forcedLabel else null).joinToString(" ")
        })
    lines += stringResource(R.string.library_tech_origin, info.origins.sortedBy { it.ordinal }
        .map { stringResource(it.title()) }.joinToString(", "))
    return lines
}

@Composable
private fun editionLabel(edition: Edition?): String? = when {
    edition == null -> null
    edition.label != null -> edition.label
    else -> stringResource(edition.kind.title())
}

private fun StorageStatus.notice(): Int? = when (this) {
    StorageStatus.UNCONFIGURED -> R.string.library_storage_unconfigured
    StorageStatus.UNAVAILABLE -> R.string.library_storage_unavailable
    StorageStatus.READ_ONLY -> R.string.library_storage_read_only
    StorageStatus.CONNECTING, StorageStatus.READ_WRITE -> null
}

private fun selected(label: String, active: Boolean) = if (active) "✓ $label" else label

private val iso3: Map<String, String> by lazy {
    Locale.getISOLanguages().associateBy { code -> runCatching { Locale(code).isO3Language }.getOrDefault("") }
}

private fun languageName(code: String): String {
    val locale = Locale(iso3[code] ?: code)
    return locale.getDisplayLanguage(Locale.getDefault()).takeIf { it.isNotBlank() && it != code }
        ?.replaceFirstChar { it.titlecase(Locale.getDefault()) } ?: code
}

private fun WorkKind.title() = when (this) {
    WorkKind.FILM -> R.string.library_films
    WorkKind.SERIES -> R.string.library_series
    WorkKind.PERSONAL_VIDEO -> R.string.library_personal
}

private fun Tab.title() = when (this) {
    Tab.ALL -> R.string.library_tab_all
    Tab.GENRES -> R.string.library_tab_genres
    Tab.COLLECTIONS -> R.string.library_tab_collections
    Tab.NEW -> R.string.library_tab_new
    Tab.FAVORITES -> R.string.library_tab_favorites
}

private fun WatchStatus.title() = when (this) {
    WatchStatus.UNWATCHED -> R.string.library_status_unwatched
    WatchStatus.STARTED -> R.string.library_status_started
    WatchStatus.WATCHED -> R.string.library_status_watched
}

private fun EditionKind.title() = when (this) {
    EditionKind.THEATRICAL -> R.string.library_edition_theatrical
    EditionKind.DIRECTORS_CUT -> R.string.library_edition_directors
    EditionKind.EXTENDED -> R.string.library_edition_extended
    EditionKind.UNRATED -> R.string.library_edition_unrated
    EditionKind.REMASTERED -> R.string.library_edition_remastered
    EditionKind.IMAX -> R.string.library_edition_imax
    EditionKind.FINAL_CUT -> R.string.library_edition_final
    EditionKind.SPECIAL -> R.string.library_edition_special
    EditionKind.OTHER -> R.string.library_edition_other
}

private fun Stereo3d.title() = when (this) {
    Stereo3d.SIDE_BY_SIDE -> R.string.library_3d_sbs
    Stereo3d.TOP_BOTTOM -> R.string.library_3d_tab
    Stereo3d.MVC -> R.string.library_3d_mvc
    Stereo3d.UNSPECIFIED -> R.string.library_3d
}

private fun TechnicalOrigin.title() = when (this) {
    TechnicalOrigin.CONTAINER -> R.string.library_origin_container
    TechnicalOrigin.NFO -> R.string.library_origin_nfo
    TechnicalOrigin.FILE_NAME -> R.string.library_origin_file_name
}

internal fun Resolution.label() = when (this) {
    Resolution.SD -> "SD"
    Resolution.HD -> "HD 720p"
    Resolution.FULL_HD -> "Full HD"
    Resolution.UHD_4K -> "4K UHD"
    Resolution.UHD_8K -> "8K"
}

private fun HdrFormat.label() = when (this) {
    HdrFormat.HDR10 -> "HDR10"
    HdrFormat.HDR10_PLUS -> "HDR10+"
    HdrFormat.DOLBY_VISION -> "Dolby Vision"
    HdrFormat.HLG -> "HLG"
}

private fun VideoCodec.label() = when (this) {
    VideoCodec.H264 -> "H.264/AVC"
    VideoCodec.HEVC -> "HEVC/H.265"
    VideoCodec.AV1 -> "AV1"
    VideoCodec.VP9 -> "VP9"
    VideoCodec.VP8 -> "VP8"
    VideoCodec.MPEG2 -> "MPEG-2"
    VideoCodec.MPEG4 -> "MPEG-4 Part 2"
    VideoCodec.VC1 -> "VC-1"
}

private fun AudioFormat.label() = when (this) {
    AudioFormat.DOLBY_ATMOS -> "Dolby Atmos"
    AudioFormat.DTS_X -> "DTS:X"
    AudioFormat.DTS_HD_MA -> "DTS-HD MA"
    AudioFormat.DOLBY_TRUEHD -> "Dolby TrueHD"
    AudioFormat.DTS_HD_HRA -> "DTS-HD HRA"
    AudioFormat.DTS -> "DTS"
    AudioFormat.DOLBY_DIGITAL_PLUS -> "Dolby Digital Plus"
    AudioFormat.DOLBY_DIGITAL -> "Dolby Digital"
    AudioFormat.AAC -> "AAC"
    AudioFormat.FLAC -> "FLAC"
    AudioFormat.PCM -> "PCM"
    AudioFormat.OPUS -> "Opus"
    AudioFormat.VORBIS -> "Vorbis"
    AudioFormat.MP3 -> "MP3"
}
