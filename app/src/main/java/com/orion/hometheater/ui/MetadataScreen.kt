package com.orion.hometheater.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.orion.hometheater.R
import com.orion.hometheater.sources.MetadataEntry
import com.orion.hometheater.sources.MetadataLibrary
import com.orion.hometheater.sources.MetadataPreferences
import com.orion.hometheater.sources.MetadataRecords
import com.orion.hometheater.sources.MetadataSearch
import com.orion.hometheater.sources.assetChoice
import com.orion.hometheater.sources.isArchiveArtwork
import com.orion.metadata.ImageRole
import com.orion.metadata.MetadataField
import com.orion.metadata.Provider
import com.orion.scanner.ContentKind
import com.orion.storage.RecordKey
import com.orion.storage.NasRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun MetadataScreen(library: MetadataLibrary, onBack: () -> Unit, initial: RecordKey? = null) {
    val records by library.central.index.collectAsState()
    val sessions by library.sessions.collectAsState()
    val storageStatus by library.central.status.collectAsState()
    val storageConnection by library.central.connection.collectAsState()
    val now by library.now.collectAsState()
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val entries = remember(records) { MetadataRecords.entries(records).sortedBy { it.item.name.lowercase() } }
    val settings = records[MetadataRecords.settings]
    val prefs = remember(settings) { MetadataPreferences.read(settings) }

    var selected by remember { mutableStateOf(initial) }
    var showSettings by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var showImages by remember { mutableStateOf(false) }
    var confirmPublicSource by remember(selected) { mutableStateOf(false) }
    var confirmTmdbRevocation by remember(showSettings) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    var title by remember(selected) { mutableStateOf("") }
    var search by remember(selected) { mutableStateOf<MetadataSearch?>(null) }
    var filter by remember { mutableStateOf("") }
    val entry = entries.firstOrNull { it.key == selected }
    val record = entry?.let { records[it.metadataKey] }
    val json = remember(record) { MetadataRecords.read(record) }
    val cacheTime = maxOf(now, System.currentTimeMillis())
    val tmdbId = json.optString("tmdb").takeIf { !prefs.tmdbRevoked && NasRepository.tmdbUsable(it, cacheTime) }
    var tmdbFields by remember(tmdbId, storageConnection) { mutableStateOf(emptyMap<String, MetadataField>()) }
    LaunchedEffect(tmdbId, storageStatus, storageConnection) { tmdbFields = tmdbId?.let { library.tmdbFields(it) }.orEmpty() }
    val session = entry?.let { sessions[it.key.id] }?.takeIf {
        it.revision == entry?.revision && it.expiresAt > now
    }
    val fields = entry?.let { library.fields(it, record, session, tmdbFields) }.orEmpty()
    val options = session?.images.orEmpty().filter {
        !prefs.tmdbRevoked || !it.url.startsWith("https://image.tmdb.org/")
    }
    val originalRecord = remember(search) { record }
    val originalEntry = remember(search) { entry }
    val editRecord = remember(editing) { record }
    val editEntry = remember(editing) { entry }
    val originalFields = remember(editing) { fields }
    val editKeys = remember(editing) { entry?.let { editableFields(it, fields.keys) }.orEmpty() }
    var changes by remember(editing) { mutableStateOf(emptyMap<String, String>()) }
    LaunchedEffect(search) {
        val result = search ?: return@LaunchedEffect
        delay((result.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
        if (search === result) search = null
    }

    fun goBack() {
        message = null
        when {
            confirmTmdbRevocation -> confirmTmdbRevocation = false
            confirmPublicSource -> confirmPublicSource = false
            editing -> editing = false
            showImages -> showImages = false
            search != null -> search = null
            selected != null -> if (selected == initial) onBack() else selected = null
            showSettings -> showSettings = false
            showAbout -> showAbout = false
            else -> onBack()
        }
    }

    fun operation(block: suspend () -> Int?) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                message = block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = R.string.metadata_error
            } finally {
                busy = false
            }
        }
    }

    fun website(url: String) {
        try { uriHandler.openUri(url) } catch (_: RuntimeException) { message = R.string.metadata_error }
    }

    BackHandler { if (!busy) goBack() }
    Surface(modifier = Modifier.fillMaxSize()) {
        key(selected, showSettings, showAbout, editing, showImages, search != null) {
            val focus = remember { FocusRequester() }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 48.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Button(onClick = { if (!busy) goBack() }, modifier = Modifier.focusRequester(focus)) {
                        Text(stringResource(R.string.back))
                    }
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
                if (busy) item { Text(stringResource(R.string.metadata_busy)) }
                message?.let { item { Text(stringResource(it)) } }
                when {
                    showAbout -> {
                        item { Text(stringResource(R.string.metadata_about), style = MaterialTheme.typography.headlineMedium) }
                        item {
                            Image(painterResource(R.drawable.tmdb_logo), "TMDB", Modifier.width(64.dp).height(48.dp))
                            Text(stringResource(R.string.metadata_tmdb_notice))
                            Text(stringResource(R.string.metadata_logo_credit))
                            Text(stringResource(R.string.metadata_licenses))
                        }
                        items(providerLinks.entries.toList()) { (provider, url) ->
                            Button(onClick = { website(url) }) { Text(provider.label()) }
                        }
                        item {
                            Button(onClick = { website("https://creativecommons.org/licenses/by-sa/4.0/") }) {
                                Text(stringResource(R.string.metadata_share_alike))
                            }
                        }
                    }
                    showSettings -> {
                        item { Text(stringResource(R.string.metadata_settings), style = MaterialTheme.typography.headlineMedium) }
                        item {
                            var language by remember(settings) { mutableStateOf(prefs.language) }
                            SourceField(R.string.metadata_language, language, !busy) { language = it.take(6) }
                            Button(enabled = !busy, onClick = { operation {
                                if (library.settings(prefs.copy(language = language.trim()), settings?.revision))
                                    R.string.metadata_saved else R.string.metadata_conflict
                            } }) { Text(stringResource(R.string.metadata_save)) }
                        }
                        items(MetadataPreferences.external.toList()) { provider ->
                            val enabled = provider in prefs.enabled
                            Button(enabled = !busy && (provider != Provider.TMDB || !prefs.tmdbRevoked), onClick = { operation {
                                val next = if (enabled) prefs.enabled - provider else prefs.enabled + provider
                                if (library.settings(prefs.copy(enabled = next), settings?.revision))
                                    R.string.metadata_saved else R.string.metadata_conflict
                            } }) {
                                Text(stringResource(if (enabled) R.string.metadata_disable else R.string.metadata_enable,
                                    provider.label()))
                            }
                        }
                        item {
                            if (prefs.tmdbRevoked) {
                                Text(stringResource(R.string.metadata_tmdb_revoked))
                            } else if (confirmTmdbRevocation) {
                                Text(stringResource(R.string.metadata_tmdb_revoke_confirm))
                                Button(enabled = !busy, onClick = { operation {
                                    confirmTmdbRevocation = false
                                    val next = prefs.copy(enabled = prefs.enabled - Provider.TMDB, tmdbRevoked = true)
                                    if (library.settings(next, settings?.revision)) R.string.metadata_saved
                                    else R.string.metadata_conflict
                                } }) { Text(stringResource(R.string.metadata_tmdb_revoke)) }
                            } else {
                                Button(enabled = !busy, onClick = { confirmTmdbRevocation = true }) {
                                    Text(stringResource(R.string.metadata_tmdb_revoke))
                                }
                            }
                        }
                        item {
                            var token by remember { mutableStateOf("") }
                            SourceField(R.string.metadata_key, token, !busy, KeyboardType.Password) { token = it.take(64) }
                            Button(enabled = token.isNotBlank() && !busy, onClick = { operation {
                                library.setKey(token)
                                token = ""
                                R.string.metadata_saved
                            } }) { Text(stringResource(R.string.metadata_save_key)) }
                            Button(enabled = !busy, onClick = { operation {
                                library.setKey("")
                                token = ""
                                R.string.metadata_saved
                            } }) { Text(stringResource(R.string.metadata_clear_key)) }
                        }
                    }
                    entry != null -> {
                        item {
                            Text(fields["title"]?.value?.takeIf(String::isNotBlank) ?: entry.item.name,
                                style = MaterialTheme.typography.headlineMedium)
                        }
                        val result = search
                        when {
                            editing -> {
                                items(editKeys) { name ->
                                    val value = changes[name] ?: originalFields[name]?.value.orEmpty()
                                    SourceField(fieldLabel(name), value, !busy) {
                                        changes = changes + (name to it.take(12000))
                                    }
                                }
                                item {
                                    Button(enabled = changes.isNotEmpty() && !busy, onClick = { operation {
                                        if (library.edit(editEntry ?: entry, editRecord, changes)) {
                                            editing = false
                                            R.string.metadata_saved
                                        } else R.string.metadata_conflict
                                    } }) { Text(stringResource(R.string.metadata_save)) }
                                }
                            }
                            showImages -> {
                                val local = json.optJSONObject("artwork")
                                val choices = json.optJSONObject("imageChoices")
                                for (role in ImageRole.entries) {
                                    val ids = local?.let { assets ->
                                        assets.keys().asSequence().filter { it.substringBefore(':') == role.name }
                                            .map(assets::getString).distinct().toList()
                                    }.orEmpty()
                                    val cached = json.optJSONObject("providerArtwork")?.optJSONObject(role.name)
                                        ?.optString("asset")?.takeIf { id ->
                                            id.isNotBlank() && (!id.startsWith("tmdb:") || !prefs.tmdbRevoked &&
                                                NasRepository.tmdbUsable(id.removePrefix("tmdb:"), cacheTime))
                                        }
                                    val roleOptions = options.filter { it.role == role }
                                    val chosen = choices?.optString(role.name)
                                    if (ids.isEmpty() && roleOptions.isEmpty() && cached == null) continue
                                    item { Text(stringResource(role.label())) }
                                    if (cached != null) item {
                                        MetadataPreview(library, role, cached, null, stringResource(role.label()))
                                    }
                                    items(ids, key = { role.name + it }) { id ->
                                        MetadataPreview(library, role, id, null, stringResource(role.label()))
                                        Button(enabled = !busy, onClick = { operation {
                                            if (library.chooseImage(entry, record, role, null, id)) R.string.metadata_saved
                                            else R.string.metadata_conflict
                                        } }) {
                                            Text(stringResource(if (chosen == "local:$id") R.string.metadata_selected
                                                else R.string.metadata_use_local))
                                        }
                                    }
                                    items(roleOptions, key = { it.role.name + it.url }) { option ->
                                        MetadataPreview(library, role, null, option.url, stringResource(role.label()))
                                        val archive = isArchiveArtwork(option.url)
                                        var rights by remember(option.url) { mutableStateOf("") }
                                        val isSelected = chosen == assetChoice(option.url)
                                        if (archive && !isSelected) {
                                            Button(onClick = { website(option.url) }) { Text(Provider.COVER_ART_ARCHIVE.label()) }
                                            SourceField(R.string.metadata_cover_rights, rights, !busy) { rights = it.take(1000) }
                                        }
                                        Button(enabled = !busy && !isSelected && (!archive || rights.isNotBlank()),
                                            onClick = { operation {
                                                if (library.chooseImage(entry, record, role, option.url, rights = rights))
                                                    R.string.metadata_selected else R.string.metadata_conflict
                                            } }) {
                                            Text(stringResource(if (isSelected) R.string.metadata_selected
                                                else R.string.metadata_use_image))
                                        }
                                    }
                                }
                            }
                            result != null -> {
                                if (result.matches.isEmpty()) item { Text(stringResource(R.string.metadata_no_matches)) }
                                if (result.failed.isNotEmpty()) item {
                                    Text(stringResource(R.string.metadata_provider_error,
                                        result.failed.map { it.label() }.joinToString()))
                                }
                                items(result.matches.filter { !prefs.tmdbRevoked || it.provider != Provider.TMDB }) { match ->
                                    Button(enabled = !busy, onClick = { operation {
                                        if (library.select(originalEntry ?: entry, originalRecord, result, match)) {
                                            search = null
                                            R.string.metadata_saved
                                        } else R.string.metadata_conflict
                                    } }) {
                                        Text(listOfNotNull(match.fields["title"]?.value, match.fields["year"]?.value,
                                            match.fields["artist"]?.value, match.fields["album"]?.value,
                                            match.provider.label(), match.id).joinToString(" · "))
                                    }
                                }
                            }
                            else -> {
                                item {
                                    Button(enabled = !busy, onClick = { editing = true }) {
                                        Text(stringResource(R.string.metadata_edit))
                                    }
                                    Button(enabled = !busy, onClick = { showImages = true }) {
                                        Text(stringResource(R.string.metadata_images))
                                    }
                                }
                                if (entry.item.kind in setOf(ContentKind.FILM, ContentKind.SERIES, ContentKind.MUSIC)) item {
                                    SourceField(R.string.metadata_search_title, title, !busy) { title = it.take(200) }
                                    Text(stringResource(R.string.metadata_search_explain))
                                    if (json.optBoolean("ambiguous")) Text(stringResource(R.string.metadata_ambiguous))
                                    if (entry.item.kind != ContentKind.MUSIC) {
                                        val public = entry.sourceKey in prefs.publicVideoSources
                                        Button(enabled = !busy, onClick = {
                                            if (!public) confirmPublicSource = true else operation {
                                                val next = prefs.copy(publicVideoSources = prefs.publicVideoSources - entry.sourceKey)
                                                if (library.settings(next, settings?.revision)) R.string.metadata_saved
                                                else R.string.metadata_conflict
                                            }
                                        }) {
                                            Text(stringResource(if (public) R.string.metadata_source_public_disable
                                                else R.string.metadata_source_public))
                                        }
                                        if (confirmPublicSource) {
                                            Text(stringResource(R.string.metadata_source_public_confirm))
                                            Button(enabled = !busy, onClick = { operation {
                                                confirmPublicSource = false
                                                val next = prefs.copy(publicVideoSources = prefs.publicVideoSources + entry.sourceKey)
                                                if (library.settings(next, settings?.revision)) R.string.metadata_saved
                                                else R.string.metadata_conflict
                                            } }) { Text(stringResource(R.string.metadata_source_public_enable)) }
                                        }
                                    }
                                    Button(enabled = !busy, onClick = { operation {
                                        search = library.search(entry, title.takeIf(String::isNotBlank))
                                        if (search == null) R.string.metadata_error else null
                                    } }) { Text(stringResource(R.string.metadata_search)) }
                                }
                                val artwork = json.optJSONObject("artwork")
                                val choices = json.optJSONObject("imageChoices")
                                for (role in ImageRole.entries) {
                                    val cached = json.optJSONObject("providerArtwork")?.optJSONObject(role.name)
                                    val providerAsset = cached?.optString("asset")?.takeIf { id ->
                                        id.isNotBlank() && (!id.startsWith("tmdb:") ||
                                            !prefs.tmdbRevoked && NasRepository.tmdbUsable(id.removePrefix("tmdb:"), cacheTime))
                                    }
                                    val chosen = choices?.optString(role.name)?.takeIf(String::isNotBlank)
                                    val providerChoice = cached?.optString("choice").orEmpty()
                                        .ifBlank { cached?.optString("url").orEmpty() }
                                    val localId = chosen?.takeIf { it.startsWith("local:") }?.substringAfter(':')
                                    val local = artwork?.let { assets ->
                                        localId?.takeIf { id -> assets.keys().asSequence().any { assets.optString(it) == id } }
                                            ?: assets.optString(role.name).takeIf(String::isNotBlank)
                                    }
                                    val remote = options.firstOrNull { it.role == role }?.url
                                        ?.takeIf { local == null && providerAsset == null && chosen == null }
                                    val asset = when {
                                        chosen == providerChoice && providerAsset != null -> providerAsset
                                        chosen != null -> local
                                        else -> local ?: providerAsset
                                    }
                                    if (asset != null || remote != null) item {
                                        MetadataPreview(library, role, asset, remote, stringResource(role.label()))
                                        if (asset != null && asset == providerAsset) {
                                            val provider = cached?.optString("provider")?.let { name ->
                                                Provider.entries.firstOrNull { it.name == name }
                                            } ?: Provider.TVMAZE
                                            val origin = cached?.optString("url")?.takeIf(String::isNotBlank)
                                                ?: providerLinks.getValue(provider)
                                            Button(onClick = { website(origin) }) { Text(provider.label()) }
                                        }
                                    }
                                }
                                val work = json.optString("work").takeIf(String::isNotBlank)
                                val hint = entry.item.filmGroupingHint?.takeIf { it.year != null }
                                val related = if (work == null && hint == null) emptyList() else entries.filter { other ->
                                    val otherWork = MetadataRecords.read(records[other.metadataKey]).optString("work")
                                    val otherHint = other.item.filmGroupingHint
                                    other.key != entry.key && other.item.kind == entry.item.kind &&
                                        other.item.metadata.season == entry.item.metadata.season &&
                                        other.item.metadata.episode == entry.item.metadata.episode &&
                                        (if (work != null) otherWork == work else otherHint?.year == hint?.year &&
                                            otherHint?.title.equals(hint?.title, ignoreCase = true))
                                }
                                if (related.isNotEmpty()) {
                                    item { Text(stringResource(if (work == null) R.string.metadata_possible_versions
                                        else R.string.metadata_versions)) }
                                    items(related, key = { it.key.id }) { other ->
                                        Button(onClick = { selected = other.key }) { Text(other.item.name) }
                                    }
                                }
                                items(fields.entries.toList(), key = { it.key }) { (name, field) ->
                                    val label = if (fieldLabel(name) == R.string.metadata_field_other) name
                                        else stringResource(fieldLabel(name))
                                    Text("$label · ${field.value}")
                                    val source = listOfNotNull(field.provider.label(), field.origin, field.language).joinToString(" · ")
                                    if (field.attribution != null) Button(onClick = { website(field.attribution!!) }) {
                                        Text(source)
                                    } else Text(source)
                                }
                            }
                        }
                    }
                    else -> {
                        item {
                            Text(stringResource(R.string.metadata_title), style = MaterialTheme.typography.headlineMedium)
                            Button(onClick = { showSettings = true }) { Text(stringResource(R.string.metadata_settings)) }
                            Button(onClick = { showAbout = true }) { Text(stringResource(R.string.metadata_about)) }
                            SourceField(R.string.metadata_filter, filter, !busy) { filter = it.take(200) }
                            if (entries.isEmpty()) Text(stringResource(R.string.metadata_empty))
                        }
                        items(entries.filter { entry ->
                            entry.item.name.contains(filter, ignoreCase = true) ||
                                entry.item.metadata.title?.contains(filter, ignoreCase = true) == true
                        }, key = { it.key.id }) { item ->
                            Button(onClick = { selected = item.key }) { Text(item.item.name) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetadataPreview(
    library: MetadataLibrary, role: ImageRole, local: String?, remote: String?, label: String, height: Int = 136,
) {
    var image by remember(local, remote) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(local, remote) {
        image = try {
            library.preview(role, local, remote) ?: if (local != null && remote != null)
                library.preview(role, local, null) else null
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        }
    }
    image?.let { Image(it.asImageBitmap(), label, Modifier.height(height.dp)) }
}

private fun editableFields(entry: MetadataEntry, available: Set<String>): List<String> {
    val allowed = when (entry.item.kind) {
        ContentKind.MUSIC -> setOf("title", "artist", "album", "track", "year", "genre")
        ContentKind.PHOTO -> setOf("title", "capturedAt", "latitude", "longitude", "exif.Orientation")
        ContentKind.PERSONAL_VIDEO -> setOf("title", "description", "capturedAt", "year")
        ContentKind.FILM -> setOf("title", "originalTitle", "description", "year", "genre", "cast", "directors",
            "rating.local", "collection", "edition")
        ContentKind.SERIES -> setOf("title", "originalTitle", "series", "description", "year", "genre",
            "cast", "directors", "rating.local", "season", "episode", "episodeTitle", "episodeDescription", "edition")
    }
    return (MetadataLibrary.editable.filter { it in allowed } +
        available.filter { it.startsWith("exif.") }).distinct()
}

private fun fieldLabel(name: String): Int = when (name) {
    "title" -> R.string.metadata_field_title
    "originalTitle" -> R.string.metadata_field_original
    "series" -> R.string.metadata_field_series
    "description", "episodeDescription" -> R.string.metadata_field_description
    "year" -> R.string.metadata_field_year
    "genre" -> R.string.metadata_field_genre
    "cast" -> R.string.metadata_field_cast
    "directors" -> R.string.metadata_field_directors
    "rating.local", "rating.tmdb", "rating.tvmaze" -> R.string.metadata_field_rating
    "collection" -> R.string.metadata_field_collection
    "edition" -> R.string.metadata_field_edition
    "season", "seasons" -> R.string.metadata_field_season
    "episode", "episodes" -> R.string.metadata_field_episode
    "episodeTitle" -> R.string.metadata_field_episode_title
    "artist" -> R.string.metadata_field_artist
    "album" -> R.string.metadata_field_album
    "track" -> R.string.metadata_field_track
    "capturedAt" -> R.string.metadata_field_capture
    "exif.Orientation" -> R.string.metadata_field_orientation
    "latitude" -> R.string.metadata_field_latitude
    "longitude" -> R.string.metadata_field_longitude
    else -> R.string.metadata_field_other
}

private fun ImageRole.label() = when (this) {
    ImageRole.POSTER -> R.string.metadata_poster
    ImageRole.BACKDROP -> R.string.metadata_backdrop
    ImageRole.COVER -> R.string.metadata_cover
}

@Composable
private fun Provider.label(): String = when (this) {
    Provider.LOCAL -> stringResource(R.string.metadata_local)
    Provider.MANUAL -> stringResource(R.string.metadata_manual)
    Provider.TMDB -> "TMDB"
    Provider.TVMAZE -> "TVmaze"
    Provider.MUSICBRAINZ -> "MusicBrainz"
    Provider.COVER_ART_ARCHIVE -> "Cover Art Archive"
}

private val providerLinks = mapOf(
    Provider.TMDB to "https://www.themoviedb.org",
    Provider.TVMAZE to "https://www.tvmaze.com/api",
    Provider.MUSICBRAINZ to "https://musicbrainz.org/doc/About/Data_License",
    Provider.COVER_ART_ARCHIVE to "https://musicbrainz.org/doc/Cover_Art_Archive",
)


