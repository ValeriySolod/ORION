package com.orion.hometheater.sources

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.orion.metadata.CoverArtArchiveProvider
import com.orion.metadata.ImageRole
import com.orion.metadata.LocalMetadataProvider
import com.orion.metadata.MetadataField
import com.orion.metadata.MetadataImage
import com.orion.metadata.MetadataMatch
import com.orion.metadata.MetadataProvider
import com.orion.metadata.MetadataQuery
import com.orion.metadata.MusicBrainzProvider
import com.orion.metadata.Provider
import com.orion.metadata.ProviderHttp
import com.orion.metadata.TmdbProvider
import com.orion.metadata.TvmazeProvider
import com.orion.metadata.uniqueMatch
import com.orion.network.MediaSource
import com.orion.scanner.ContentKind
import com.orion.scanner.ScanSourceKey
import com.orion.scanner.embeddedFrontCover
import com.orion.storage.Mutation
import com.orion.storage.NasRepository
import com.orion.storage.Publication
import com.orion.storage.Record
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal data class MetadataPreferences(
    val language: String,
    val enabled: Set<Provider>,
    val publicVideoSources: Set<String>,
    val tmdbRevoked: Boolean = false,
) {
    companion object {
        val external = setOf(Provider.TMDB, Provider.TVMAZE, Provider.MUSICBRAINZ, Provider.COVER_ART_ARCHIVE)
        fun read(record: Record?): MetadataPreferences {
            val json = MetadataRecords.read(record)
            val array = json.optJSONArray("enabled")
            return MetadataPreferences(json.optString("language", "uk-UA"),
                if (array == null) external else external.filterTo(mutableSetOf()) { provider ->
                    (0 until array.length()).any { array.optString(it) == provider.name }
                }, json.optJSONArray("publicVideoSources")?.let { sources ->
                    (0 until sources.length()).map(sources::getString).toSet()
                }.orEmpty(), json.optBoolean("tmdbRevoked"))
        }
    }
}

internal data class MetadataSearch(
    val query: MetadataQuery,
    val matches: List<MetadataMatch>,
    val failed: Set<Provider>,
    val expiresAt: Long,
    val entryRevision: Long? = null,
)

internal data class MetadataSession(
    val revision: Long,
    val language: String,
    val expiresAt: Long,
    val fields: Map<String, MetadataField>,
    val images: List<MetadataImage>,
)

internal class MetadataLibrary private constructor(context: Context) {
    val central = CentralStorage.get(context)
    private val keys = MetadataKeyStore(context)
    private val userAgent = "ORION-Home-Theater/1.0 (https://github.com/ValeriySolod/ORION)"
    private val tmdbHttp = ProviderHttp(150, userAgent, cacheResponses = false)
    private val tvmaze = TvmazeProvider(ProviderHttp(550, userAgent))
    private val musicbrainz = MusicBrainzProvider(ProviderHttp(1100, userAgent))
    private val coverArchive = CoverArtArchiveProvider(ProviderHttp(1000, userAgent))
    private val sessionState = MutableStateFlow(emptyMap<String, MetadataSession>())
    val sessions = sessionState.asStateFlow()
    private val lock = Mutex()
    private val maintenanceLock = Mutex()
    private val cacheClock = MutableStateFlow(System.currentTimeMillis())
    val now = cacheClock.asStateFlow()

    init {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            delay(15_000L)
            while (true) {
                maintainTmdb()
                delay(15 * 60_000L)
            }
        }
        scope.launch {
            while (true) {
                delay(15_000L)
                val now = System.currentTimeMillis()
                cacheClock.value = now
                lock.withLock { sessionState.value = sessionState.value.filterValues { it.expiresAt > now } }
            }
        }
    }

    fun fields(entry: MetadataEntry, record: Record?, session: MetadataSession?,
        tmdb: Map<String, MetadataField>): Map<String, MetadataField> {
        val json = MetadataRecords.read(record)
        val external = entry.item.kind !in setOf(ContentKind.PHOTO, ContentKind.PERSONAL_VIDEO)
        return LocalMetadataProvider(entry.item).read().fields +
            (if (external) MetadataRecords.fields(json.optJSONObject("automatic")) else emptyMap()) +
            session?.takeIf { external && it.revision == entry.revision && it.expiresAt > System.currentTimeMillis() }
                ?.fields.orEmpty() + (if (external) tmdb else emptyMap()) +
            MetadataRecords.fields(json.optJSONObject("manual"))
    }

    suspend fun setKey(value: String) = withContext(Dispatchers.IO) {
        keys.write(value.trim())
        tmdbHttp.clear()
        lock.withLock { sessionState.value = emptyMap() }
    }

    suspend fun settings(preferences: MetadataPreferences, expected: Long?): Boolean = withContext(Dispatchers.IO) {
        require(preferences.language.matches(Regex("[a-z]{2,3}(?:-[A-Z]{2})?")))
        val repository = central.withRepository { it }
        central.writeTo(repository) {
            it.commit(UUID.randomUUID(), listOf(Mutation(MetadataRecords.settings, expected,
                JSONObject().put("language", preferences.language)
                    .put("enabled", JSONArray(preferences.enabled.map(Provider::name).sorted()))
                    .put("tmdbRevoked", preferences.tmdbRevoked)
                    .put("publicVideoSources", JSONArray(preferences.publicVideoSources.sorted())).toString()
            ))) == Publication.APPLIED
        }.also { saved ->
            if (saved) {
                lock.withLock { sessionState.value = emptyMap() }
                if (preferences.tmdbRevoked) {
                    tmdbHttp.clear()
                    repository.purgeTmdbMaterials(revoked = true)
                }
            }
        }
    }

    suspend fun edit(entry: MetadataEntry, record: Record?, changes: Map<String, String>): Boolean =
        withContext(Dispatchers.IO) {
            val repository = central.withRepository { it }
            val json = MetadataRecords.read(record)
            val manual = MetadataRecords.fields(json.optJSONObject("manual"))
            require(changes.keys.all { it in editable || it.startsWith("exif.") })
            require(changes.all { (name, value) -> validEdit(name, value.trim()) })
            json.put("manual", MetadataRecords.encode(manual + changes.mapValues {
                MetadataField(it.value.trim(), Provider.MANUAL)
            }))
            commit(repository, entry, record, json)
        }

    private fun validEdit(name: String, value: String): Boolean {
        if (value.length > 12000 || '\u0000' in value) return false
        if (value.isEmpty()) return true
        return when (name) {
            "year" -> value.toIntOrNull()?.let { it in 1..9999 } == true
            "season", "episode" -> value.toIntOrNull()?.let { it in 0..9999 } == true
            "track" -> value.matches(Regex("[0-9]{1,4}(/[0-9]{1,4})?"))
            "exif.Orientation" -> value.toIntOrNull()?.let { it in 1..8 } == true
            "latitude" -> value.toDoubleOrNull()?.let { it in -90.0..90.0 } == true
            "longitude" -> value.toDoubleOrNull()?.let { it in -180.0..180.0 } == true
            else -> true
        }
    }

    suspend fun search(entry: MetadataEntry, title: String?): MetadataSearch? = withContext(Dispatchers.IO) {
        val snapshot = central.index.value
        val preferences = MetadataPreferences.read(snapshot[MetadataRecords.settings])
        val data = MetadataRecords.read(snapshot[entry.metadataKey])
        val manual = MetadataRecords.fields(data.optJSONObject("manual"))
        fun override(name: String, original: String?) = manual[name]?.value ?: original
        val tags = entry.item.metadata
        val corrected = tags.copy(
            title = override("title", tags.title), originalTitle = override("originalTitle", tags.originalTitle),
            series = override("series", tags.series), year = override("year", tags.year?.toString())?.toIntOrNull(),
            season = override("season", tags.season?.toString())?.toIntOrNull(),
            episode = override("episode", tags.episode?.toString())?.toIntOrNull(),
            artist = override("artist", tags.artist), album = override("album", tags.album),
            track = override("track", tags.track),
        )
        val query = MetadataQuery.from(entry.item.copy(metadata = corrected), preferences.language, title)
            ?: return@withContext null
        val stored = data.optJSONObject("selected")
        val selected = stored?.let { id ->
            mapOf(id.getString("provider").lowercase(java.util.Locale.ROOT) to id.getString("id"))
        }.orEmpty()
        val selectedRelease = stored?.optString("release")?.takeIf(String::isNotBlank)
        val ids = query.ids + selected + listOfNotNull(selectedRelease?.let { "release" to it })
        val effective = if (title.isNullOrBlank()) query.copy(ids = ids) else query
        searchProviders(effective, preferences).copy(entryRevision = entry.revision)
    }

    suspend fun select(entry: MetadataEntry, record: Record?, search: MetadataSearch, match: MetadataMatch): Boolean =
        withContext(Dispatchers.IO) {
            if (search.entryRevision != entry.revision) return@withContext false
            require(match in search.matches && search.expiresAt > System.currentTimeMillis())
            val prefsRecord = central.index.value[MetadataRecords.settings]
            val preferences = MetadataPreferences.read(prefsRecord)
            if (preferences.language != search.query.language || match.provider !in preferences.enabled ||
                match.provider == Provider.TMDB && preferences.tmdbRevoked) return@withContext false
            val adapter = (providers(preferences) + coverArchive).firstOrNull { it.provider == match.provider }
                ?: return@withContext false
            val resolved = adapter.resolve(search.query, match)
            val repository = central.withRepository { it }
            val json = MetadataRecords.read(record)
            val enriched = covers(search.query, resolved, preferences)
            json.put("selected", JSONObject().put("provider", match.provider.name).put("id", match.id)
                .put("release", match.fields["id.release"]?.value))
            storeMatch(json, enriched)
            if (enriched.provider == Provider.TMDB) {
                cacheTmdb(repository, json, enriched, search.query.language)
                json.put("tmdbRevision", entry.revision)
            } else {
                json.remove("tmdb")
                json.remove("tmdbLookup")
                json.remove("tmdbPending")
                cacheTvmazeImages(repository, json, enriched)
            }
            json.remove("ambiguous")
            json.remove("searched")
            val saved = commit(repository, entry, record, json, prefsRecord?.revision, requireSettings = true)
            if (saved) remember(entry, search.query.language, enriched)
            saved
        }


    suspend fun chooseImage(
        entry: MetadataEntry, record: Record?, role: ImageRole, url: String?, localId: String? = null,
        rights: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        val session = sessions.value[entry.key.id]
        if (url != null && (session == null || session.revision != entry.revision ||
                session.expiresAt <= System.currentTimeMillis() || MetadataImage(role, url) !in session.images)
        ) return@withContext false
        val json = MetadataRecords.read(record)
        val choices = json.optJSONObject("imageChoices") ?: JSONObject()
        val settings = central.index.value[MetadataRecords.settings]
        val prefs = MetadataPreferences.read(settings)
        val repository = central.withRepository { it }
        if (localId != null) {
            val artwork = json.optJSONObject("artwork") ?: return@withContext false
            if (artwork.keys().asSequence().none {
                    it.substringBefore(':') == role.name && artwork.optString(it) == localId
                }) return@withContext false
        }
        val choice = if (url == null) {
            localId?.let { "local:$it" } ?: "local"
        } else {
            val provider = imageProvider(url) ?: return@withContext false
            if (provider !in prefs.enabled || provider == Provider.TMDB && prefs.tmdbRevoked) return@withContext false
            val permission = rights?.trim()
            if (provider == Provider.COVER_ART_ARCHIVE && (permission == null || permission.length !in 1..1000))
                return@withContext false
            val asset = downloadArtwork(repository, role, url, provider, permission) ?: return@withContext false
            val cached = json.optJSONObject("providerArtwork") ?: JSONObject()
            cached.put(role.name, asset)
            json.put("providerArtwork", cached)
            assetChoice(url)
        }
        choices.put(role.name, choice)
        json.put("imageChoices", choices)
        commit(repository, entry, record, json, settings?.revision, requireSettings = url != null)
    }

    suspend fun preview(role: ImageRole, local: String?, remote: String?): Bitmap? = withContext(Dispatchers.IO) {
        val prefs = MetadataPreferences.read(central.index.value[MetadataRecords.settings])
        if (prefs.tmdbRevoked && (local?.startsWith("tmdb:") == true ||
                remote?.let(::imageProvider) == Provider.TMDB)) return@withContext null
        val bytes = if (remote != null) remoteImage(remote) else local?.let { id ->
            central.withRepository {
                if (id.startsWith("tmdb:")) it.readTmdbMaterial(id.removePrefix("tmdb:"))
                else it.readArtwork(MetadataRecords.artwork(role), id)
            }
        }
        bytes?.let(::decodePreview)
    }

    suspend fun tmdbFields(id: String): Map<String, MetadataField> = attempt {
        central.withRepository { it.readTmdbMaterial(id) }?.let {
            MetadataRecords.fields(JSONObject(it.toString(Charsets.UTF_8)))
        }
    }.orEmpty()

    suspend fun maintainTmdb() = withContext(Dispatchers.IO) {
        maintenanceLock.withLock {
            attempt {
                val repository = central.withRepository { it }
                val snapshot = repository.snapshot()
                val settings = snapshot[MetadataRecords.settings]
                val prefs = MetadataPreferences.read(settings)
                repository.purgeTmdbMaterials(prefs.tmdbRevoked)
                val adapter = providers(prefs).filterIsInstance<TmdbProvider>().singleOrNull() ?: return@attempt
                val time = System.currentTimeMillis()
                for (entry in MetadataRecords.entries(snapshot)) {
                    val record = snapshot[entry.metadataKey] ?: continue
                    val json = MetadataRecords.read(record)
                    val id = json.optString("tmdbLookup").takeIf { it.matches(Regex("[0-9]{1,12}")) } ?: continue
                    val assets = json.optJSONObject("providerArtwork")
                    val imageDue = ImageRole.entries.any { role ->
                        val asset = assets?.optJSONObject(role.name)?.optString("asset").orEmpty()
                        val choice = json.optJSONObject("imageChoices")?.optString(role.name).orEmpty()
                        asset.startsWith("tmdb:") && (choice.isEmpty() || choice.startsWith("tmdb:")) &&
                            !NasRepository.tmdbUsable(asset.removePrefix("tmdb:"), time, 5)
                    }
                    if (NasRepository.tmdbUsable(json.optString("tmdb"), time, 5) &&
                        !json.optBoolean("tmdbPending") && !imageDue &&
                        json.optLong("tmdbRevision") == entry.revision && json.optString("tmdbLanguage") == prefs.language
                    ) continue
                    val query = MetadataQuery.from(entry.item, prefs.language, title = id) ?: continue
                    attempt {
                        val match = adapter.download(query, id)
                        cacheTmdb(repository, json, match, query.language)
                        json.put("tmdbRevision", entry.revision)
                        if (commit(repository, entry, record, json, settings?.revision, requireSettings = true))
                            remember(entry, query.language, match)
                    }
                }
            }
            Unit
        }
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Exception) {
        null
    }

    suspend fun refreshSource(repository: NasRepository, source: ScanSourceKey, media: MediaSource) {
        val prefix = "${source.id}/${source.selection}/item/"
        val snapshot = central.index.value
        val prefsRecord = snapshot[MetadataRecords.settings]
        val preferences = MetadataPreferences.read(prefsRecord)
        val adapters = providers(preferences)
        val enabled = adapters.joinToString(",") { it.provider.name } +
            if (Provider.COVER_ART_ARCHIVE in preferences.enabled) ",covers" else ""
        val pending = mutableListOf<MetadataUpdate>()
        for (entry in MetadataRecords.entries(snapshot).filter { it.key.id.startsWith(prefix) }) {
            try {
                val record = snapshot[entry.metadataKey]
                val json = MetadataRecords.read(record)
                val titleLookup = entry.sourceKey in preferences.publicVideoSources
                val settingsStamp = "${entry.revision}:${preferences.language}:$enabled:$titleLookup"
                val existingSession = sessions.value[entry.key.id]
                val currentAssets = json.optLong("artworkRevision") == entry.revision
                val recent = existingSession?.let {
                    it.revision == entry.revision && it.language == preferences.language &&
                        it.expiresAt > System.currentTimeMillis()
                } == true
                val needsSearch = !recent && (json.optString("searched") != settingsStamp ||
                    json.optLong("nextSearch") <= System.currentTimeMillis())
                if (currentAssets && !needsSearch) continue
                val query = MetadataQuery.from(entry.item, preferences.language)
                if (query == null && entry.item.artwork.isEmpty() && record == null) continue
                val result = if (needsSearch && query != null && query.title.isNotBlank() &&
                    (query.kind == ContentKind.MUSIC || titleLookup ||
                        query.ids.keys.any { it in videoIds } || json.has("selected"))
                ) {
                    val selected = json.optJSONObject("selected")
                    val provider = selected?.optString("provider")?.let(Provider::valueOf)
                    val id = selected?.optString("id")?.takeIf(String::isNotBlank)
                    val release = selected?.optString("release")?.takeIf(String::isNotBlank)
                    val effective = if (provider != null && id != null) query.copy(ids =
                        query.ids + (provider.name.lowercase(java.util.Locale.ROOT) to id) +
                            listOfNotNull(release?.let { "release" to it })) else query
                    searchProviders(effective, preferences,
                        if (json.has("tmdbLookup")) emptyList()
                        else if (provider != null) adapters.filter { it.provider == provider } else adapters,
                        identifiersOnly = query.kind != ContentKind.MUSIC && !titleLookup)
                } else null
                val resolved = result?.let { autoResolve(it, preferences, adapters) }
                if (resolved != null) {
                    storeMatch(json, resolved)
                    if (resolved.provider == Provider.TMDB) {
                        cacheTmdb(repository, json, resolved, preferences.language)
                        json.put("tmdbRevision", entry.revision)
                    } else cacheTvmazeImages(repository, json, resolved)
                    json.remove("ambiguous")
                } else if (!json.has("selected")) {
                    val localIds = if (query?.kind == ContentKind.FILM || query?.kind == ContentKind.SERIES)
                        validatedIds(entry.item.metadata.externalIds) else emptyMap()
                    val identity = listOf("imdb", "tvdb", "tmdb", "tvmaze").firstNotNullOfOrNull { name ->
                        localIds[name]?.let { "id.$name:$it" }
                    }
                    if (json.optJSONObject("automatic") == null) json.put("work", workId(identity))
                }
                if (!currentAssets) {
                    val assets = JSONObject()
                    for ((name, asset) in entry.item.artwork) {
                        val bytes = readLocalImage(media, asset.first, asset.second.size) ?: continue
                        val observed = media.metadata(asset.first)
                        if (observed.size != asset.second.size || observed.modifiedMillis != asset.second.modifiedMillis)
                            throw IOException()
                        val role = ImageRole.valueOf(name.substringBefore(':'))
                        val id = repository.storeArtwork(MetadataRecords.artwork(role), bytes)
                        assets.put(name, id)
                    }
                    if (entry.item.hasEmbeddedCover && !assets.has(ImageRole.COVER.name)) {
                        val output = ByteArrayOutputStream()
                        val limit = 256 * 1024L
                        val length = minOf(entry.item.stamp.size ?: limit, limit)
                        if (length > 0L) media.readRange(entry.item.path, 0, length).collect { chunk ->
                            if (chunk.size > limit - output.size()) throw IOException()
                            output.write(chunk)
                        }
                        val observed = media.metadata(entry.item.path)
                        if (observed.size != entry.item.stamp.size ||
                            observed.modifiedMillis != entry.item.stamp.modifiedMillis) throw IOException()
                        embeddedFrontCover(output.toByteArray())?.takeIf(::validImage)?.let { bytes ->
                            assets.put(ImageRole.COVER.name, repository.storeArtwork(MetadataRecords.artwork(ImageRole.COVER), bytes))
                        }
                    }
                    json.put("artwork", assets).put("artworkRevision", entry.revision)
                }
                if (resolved == null && result?.matches?.isNotEmpty() == true &&
                    result.failed.isEmpty() && !json.has("selected")
                ) json.put("ambiguous", true)
                if (needsSearch) {
                    val period = when {
                        result?.failed?.isNotEmpty() == true -> 15 * 60_000L
                        resolved?.provider == Provider.COVER_ART_ARCHIVE ||
                            resolved?.fields?.containsKey("id.coverArtRelease") == true -> SESSION_MS
                        resolved != null -> 7 * 24 * 60 * 60_000L
                        result != null -> 24 * 60 * 60_000L
                        else -> 0L
                    }
                    json.put("searched", settingsStamp)
                        .put("nextSearch", if (result == null) Long.MAX_VALUE else System.currentTimeMillis() + period)
                }
                pending += MetadataUpdate(entry, Mutation(entry.metadataKey, record?.revision, json.toString()), resolved)
                if (pending.size >= 8) {
                    publishUpdates(repository, pending.toList(), preferences, prefsRecord?.revision)
                    pending.clear()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                if (pending.size >= 8) pending.clear()
                continue
            }
        }
        if (pending.isNotEmpty()) {
            try {
                publishUpdates(repository, pending, preferences, prefsRecord?.revision)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                return
            }
        }
    }

    private data class MetadataUpdate(val entry: MetadataEntry, val mutation: Mutation, val match: MetadataMatch?)

    private suspend fun publishUpdates(
        repository: NasRepository, updates: List<MetadataUpdate>, preferences: MetadataPreferences, settingsRevision: Long?,
    ) {
        val settings = mapOf(MetadataRecords.settings to settingsRevision)
        val saved = central.writeTo(repository) { repo ->
            val revisions = settings + updates.associate { it.entry.key to it.entry.revision }
            if (repo.commit(UUID.randomUUID(), updates.map { it.mutation }, revisions) == Publication.APPLIED) updates
            else updates.filter { update ->
                repo.commit(UUID.randomUUID(), listOf(update.mutation),
                    settings + (update.entry.key to update.entry.revision)) == Publication.APPLIED
            }
        }
        for (update in saved) update.match?.let { remember(update.entry, preferences.language, it) }
    }

    private suspend fun autoResolve(
        result: MetadataSearch,
        preferences: MetadataPreferences,
        adapters: List<MetadataProvider>,
    ): MetadataMatch? {
        for (adapter in adapters + coverArchive) {
            val matches = result.matches.filter { it.provider == adapter.provider }
            if (matches.isEmpty()) continue
            val linkedId = when (adapter.provider) {
                Provider.TMDB -> result.query.ids["imdb"] != null && result.query.ids["tmdb"] == null
                Provider.TVMAZE -> result.query.ids.keys.any { it == "imdb" || it == "tvdb" } &&
                    result.query.ids["tvmaze"] == null
                else -> false
            }
            val match = (if (linkedId || adapter.provider == Provider.COVER_ART_ARCHIVE) matches.singleOrNull()
                else uniqueMatch(result.query, matches)) ?: return null
            return try {
                if (adapter.provider == Provider.COVER_ART_ARCHIVE) match
                else covers(result.query, adapter.resolve(result.query, match), preferences)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun providers(preferences: MetadataPreferences): List<MetadataProvider> = buildList {
        if (Provider.TMDB in preferences.enabled && !preferences.tmdbRevoked) {
            runCatching { keys.read() }.getOrNull()?.let { add(TmdbProvider(tmdbHttp, it)) }
        }
        if (Provider.TVMAZE in preferences.enabled) add(tvmaze)
        if (Provider.MUSICBRAINZ in preferences.enabled) add(musicbrainz)
    }

    private suspend fun searchProviders(
        query: MetadataQuery,
        preferences: MetadataPreferences,
        adapters: List<MetadataProvider> = providers(preferences),
        identifiersOnly: Boolean = false,
    ): MetadataSearch {
        val matches = mutableListOf<MetadataMatch>()
        val failed = mutableSetOf<Provider>()
        val cleanQuery = query.copy(ids = validatedIds(query.ids))
        for (adapter in adapters) {
            if (identifiersOnly) {
                val accepted = when (adapter.provider) {
                    Provider.TMDB -> setOf("tmdb", "imdb")
                    Provider.TVMAZE -> setOf("tvmaze", "imdb", "tvdb")
                    else -> emptySet()
                }
                if (cleanQuery.ids.keys.none { it in accepted }) continue
            }
            try {
                matches += adapter.search(cleanQuery)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                failed += adapter.provider
            }
        }
        if (Provider.COVER_ART_ARCHIVE in preferences.enabled && matches.none { it.provider == Provider.MUSICBRAINZ }) {
            try {
                matches += coverArchive.search(cleanQuery)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                failed += Provider.COVER_ART_ARCHIVE
            }
        }
        return MetadataSearch(cleanQuery, matches, failed, System.currentTimeMillis() + SESSION_MS)
    }

    private fun validatedIds(ids: Map<String, String>) = ids.filter { (key, value) ->
        when (key) {
            "imdb" -> value.matches(Regex("tt[0-9]{5,12}"))
            "tmdb", "tvmaze", "tvdb" -> value.matches(Regex("[0-9]{1,12}"))
            "musicbrainz", "release", "artist" ->
                value.matches(Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))
            else -> false
        }
    }

    private suspend fun covers(query: MetadataQuery, match: MetadataMatch, preferences: MetadataPreferences): MetadataMatch {
        if (Provider.COVER_ART_ARCHIVE !in preferences.enabled) return match
        if (match.provider == Provider.COVER_ART_ARCHIVE) return match
        val release = match.fields["id.release"]?.value ?: query.ids["release"] ?: return match
        return try {
            val art = coverArchive.search(query.copy(ids = mapOf("release" to release))).singleOrNull()
            if (art == null) match else match.copy(fields = match.fields + art.fields, images = match.images + art.images)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            match
        }
    }


    private suspend fun cacheTmdb(
        repository: NasRepository, json: JSONObject, match: MetadataMatch, language: String,
    ) {
        val receivedAt = System.currentTimeMillis()
        val fields = MetadataRecords.encode(match.fields.filterValues { it.provider == Provider.TMDB })
        val id = repository.storeTmdbMaterial(fields.toString().toByteArray(Charsets.UTF_8), receivedAt)
        val sameWork = json.optString("tmdbLookup") == match.id
        val assets = json.optJSONObject("providerArtwork") ?: JSONObject()
        val choices = json.optJSONObject("imageChoices")
        var pending = false
        for (role in listOf(ImageRole.POSTER, ImageRole.BACKDROP)) {
            val old = assets.optJSONObject(role.name)
            val choice = choices?.optString(role.name).orEmpty()
            if (old?.optString("provider") == Provider.TMDB.name && !sameWork) assets.remove(role.name)
            if (choice.isNotBlank() && !choice.startsWith("tmdb:")) continue
            val options = match.images.filter { it.role == role }
            val selected = if (choice.isBlank()) options.firstOrNull()
                else options.firstOrNull { assetChoice(it.url) == choice }
            if (selected == null) {
                if (old?.optString("provider") == Provider.TMDB.name) assets.remove(role.name)
                continue
            }
            val image = downloadArtwork(repository, role, selected.url, Provider.TMDB)
            if (image == null) pending = true else assets.put(role.name, image)
        }
        json.put("tmdb", id).put("tmdbLookup", match.id).put("tmdbLanguage", language)
            .put("tmdbPending", pending).put("providerArtwork", assets)
    }

    private suspend fun downloadArtwork(
        repository: NasRepository, role: ImageRole, url: String, provider: Provider, rights: String? = null,
    ): JSONObject? {
        if (imageProvider(url) != provider) return null
        val bytes = attempt { remoteImage(url) }?.takeIf(::validImage) ?: return null
        val time = System.currentTimeMillis()
        val id = if (provider == Provider.TMDB) "tmdb:" + repository.storeTmdbMaterial(bytes, time)
            else repository.storeArtwork(MetadataRecords.artwork(role), bytes)
        return JSONObject().put("asset", id).put("provider", provider.name).put("receivedAt", time)
            .put("choice", assetChoice(url)).put("rights", rights)
            .apply { if (provider != Provider.TMDB) put("url", url) }
    }

    private fun imageProvider(address: String): Provider? {
        val host = URL(address).host
        return when {
            host == "image.tmdb.org" -> Provider.TMDB
            host == "static.tvmaze.com" -> Provider.TVMAZE
            host in setOf("coverartarchive.org", "archive.org") || host.endsWith(".archive.org") -> Provider.COVER_ART_ARCHIVE
            else -> null
        }
    }

    private suspend fun cacheTvmazeImages(repository: NasRepository, json: JSONObject, match: MetadataMatch) {
        if (match.provider != Provider.TVMAZE) return
        val assets = json.optJSONObject("providerArtwork") ?: JSONObject()
        val choices = json.optJSONObject("imageChoices")
        for ((role, images) in match.images.groupBy { it.role }) {
            if (choices?.has(role.name) == true) continue
            val url = images.first().url
            if (assets.optJSONObject(role.name)?.optString("url") == url) continue
            val bytes = try {
                remoteImage(url)?.takeIf(::validImage)
            } catch (failure: IOException) {
                null
            } ?: continue
            val id = repository.storeArtwork(MetadataRecords.artwork(role), bytes)
            assets.put(role.name, JSONObject().put("asset", id).put("url", url))
        }
        json.put("providerArtwork", assets)
    }

    private fun storeMatch(json: JSONObject, match: MetadataMatch) {
        val durable = match.fields.filter { (name, field) ->
            field.provider == Provider.TVMAZE || field.provider == Provider.MUSICBRAINZ && name != "genre"
        }
        val identity = match.fields.filterKeys { it.startsWith("id.") }
        val group = listOf("id.imdb", "id.tvdb", "id.tmdb", "id.tvmaze", "id.musicbrainz")
            .firstNotNullOfOrNull { name -> identity[name]?.let { name + ":" + it.value } }
        json.put("automatic", MetadataRecords.encode(durable))
            .put("work", workId(group))
    }

    private fun workId(identity: String?): String? =
        identity?.let { UUID.nameUUIDFromBytes(it.toByteArray(Charsets.UTF_8)).toString() }

    private suspend fun remember(entry: MetadataEntry, language: String, match: MetadataMatch) = lock.withLock {
        val now = System.currentTimeMillis()
        sessionState.value = (sessionState.value.filterValues { it.expiresAt > now }.entries.toList().takeLast(127)
            .associate { it.toPair() }) + (entry.key.id to MetadataSession(entry.revision, language,
            now + SESSION_MS, match.fields.filterValues { it.provider != Provider.TMDB }, match.images))
    }

    private suspend fun commit(
        repository: NasRepository, entry: MetadataEntry, record: Record?, json: JSONObject,
        settingsRevision: Long? = null, requireSettings: Boolean = false,
    ) = central.writeTo(repository) {
        val required = mapOf(entry.key to entry.revision) +
            (if (requireSettings || settingsRevision != null) mapOf(MetadataRecords.settings to settingsRevision)
                else emptyMap())
        it.commit(UUID.randomUUID(), listOf(Mutation(entry.metadataKey, record?.revision, json.toString())),
            required) == Publication.APPLIED
    }

    private suspend fun readLocalImage(media: MediaSource, path: com.orion.network.MediaPath, size: Long?): ByteArray? {
        if (size != null && size !in 1..IMAGE_LIMIT.toLong()) return null
        val output = ByteArrayOutputStream()
        media.readRange(path, 0, size ?: (IMAGE_LIMIT + 1L)).collect { chunk ->
            if (chunk.size > IMAGE_LIMIT - output.size()) throw IOException()
            output.write(chunk)
        }
        val bytes = output.toByteArray()
        if (size != null && size != bytes.size.toLong()) throw IOException()
        return bytes.takeIf { validImage(it) }
    }

    private fun remoteImage(address: String): ByteArray? {
        var target = URL(address)
        val origin = imageProvider(address) ?: return null
        repeat(5) {
            if (!allowedImage(target) || imageProvider(target.toString()) != origin) return null
            val connection = target.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                if (origin == Provider.TMDB) connection.setRequestProperty("Cache-Control", "no-cache")
                connection.connectTimeout = 6_000
                connection.readTimeout = 8_000
                when (connection.responseCode) {
                    200 -> return connection.inputStream.use { stream ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (count > IMAGE_LIMIT - output.size()) return null
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: return null
                        target = URL(target, location.replaceFirst("http://", "https://"))
                    }
                    else -> return null
                }
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    private fun allowedImage(url: URL) = url.protocol == "https" && url.userInfo == null &&
        (url.host in setOf("image.tmdb.org", "static.tvmaze.com", "coverartarchive.org", "archive.org") ||
            url.host.endsWith(".archive.org"))

    private fun validImage(bytes: ByteArray) = bounds(bytes).outMimeType in
        setOf("image/jpeg", "image/png", "image/webp")

    private fun bounds(bytes: ByteArray) = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
    }

    private fun decodePreview(bytes: ByteArray): Bitmap? {
        val info = bounds(bytes)
        if (info.outWidth <= 0 || info.outHeight <= 0) return null
        var sample = 1
        while (maxOf(info.outWidth, info.outHeight) / sample > 768) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
        })
    }

    companion object {
        val editable = listOf("title", "originalTitle", "series", "description", "year", "genre", "cast", "directors",
            "rating.local", "collection", "season", "episode", "episodeTitle", "episodeDescription", "artist",
            "album", "track", "capturedAt", "exif.Orientation", "latitude", "longitude", "edition")
        private val videoIds = setOf("tmdb", "tvmaze", "imdb", "tvdb")
        private const val SESSION_MS = 60 * 60_000L
        private const val IMAGE_LIMIT = 8 * 1024 * 1024
        @Volatile private var instance: MetadataLibrary? = null

        fun get(context: Context): MetadataLibrary = instance ?: synchronized(this) {
            instance ?: MetadataLibrary(context.applicationContext).also { instance = it }
        }
    }
}

