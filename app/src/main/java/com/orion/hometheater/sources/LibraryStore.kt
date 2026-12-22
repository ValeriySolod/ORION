package com.orion.hometheater.sources

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.orion.library.CatalogFile
import com.orion.library.Library
import com.orion.library.LibraryBuilder
import com.orion.library.LibraryView
import com.orion.library.ManualCollection
import com.orion.library.PlaybackHandoff
import com.orion.library.PlaybackHandoffResult
import com.orion.library.PlaybackPosition
import com.orion.library.PlaybackRequest
import com.orion.library.StoredReference
import com.orion.library.UserData
import com.orion.library.WatchMark
import com.orion.library.Work
import com.orion.metadata.ImageRole
import com.orion.metadata.MetadataField
import com.orion.metadata.Provider
import com.orion.scanner.ContentKind
import com.orion.scanner.ScanSourceKey
import com.orion.storage.Mutation
import com.orion.storage.NasRepository
import com.orion.storage.Publication
import com.orion.storage.Record
import com.orion.storage.RecordKey
import com.orion.storage.Section
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Catalog view over the shared NAS records. Favorites, manual collections and watch marks are
 * published as NAS commits; the device keeps only temporary caches.
 */
internal class LibraryStore private constructor(context: Context) {
    val metadata = MetadataLibrary.get(context)
    val central = metadata.central
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tmdbCache = MutableStateFlow(emptyMap<String, Map<String, MetadataField>>())
    private val images = LruCache<String, Bitmap>(64)
    private val pending = MutableStateFlow<PlaybackRequest?>(null)
    val lastHandoff = pending.asStateFlow()

    val view: StateFlow<LibraryView> = combine(central.index, tmdbCache, metadata.sessions) { records, tmdb, sessions ->
        build(records, tmdb, sessions)
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, LibraryView(Library.EMPTY, UserData()))

    /** Temporary handoff until the built-in player exists: the request is kept and reported as not started. */
    val handoff = object : PlaybackHandoff {
        override suspend fun hand(request: PlaybackRequest): PlaybackHandoffResult {
            pending.value = request
            return if (!request.location.availableHere) PlaybackHandoffResult.SOURCE_NOT_AVAILABLE
            else PlaybackHandoffResult.PLAYER_NOT_AVAILABLE
        }
    }

    init {
        scope.launch {
            central.index.collectLatest { records -> loadTmdb(records) }
        }
    }

    private suspend fun loadTmdb(records: Map<RecordKey, Record>) {
        val prefs = MetadataPreferences.read(records[MetadataRecords.settings])
        val now = System.currentTimeMillis()
        val needed = if (prefs.tmdbRevoked) emptySet() else MetadataRecords.entries(records).mapNotNullTo(mutableSetOf()) {
            if (it.item.kind !in videoKinds) return@mapNotNullTo null
            MetadataRecords.read(records[it.metadataKey]).optString("tmdb").takeIf { id -> NasRepository.tmdbUsable(id, now) }
        }
        tmdbCache.value = tmdbCache.value.filterKeys { it in needed }
        val loaded = mutableMapOf<String, Map<String, MetadataField>>()
        for (id in needed - tmdbCache.value.keys) {
            val fields = metadata.tmdbFields(id)
            if (fields.isNotEmpty()) loaded[id] = fields
            if (loaded.size >= 32) {
                tmdbCache.value = tmdbCache.value + loaded
                loaded.clear()
            }
        }
        if (loaded.isNotEmpty()) tmdbCache.value = tmdbCache.value + loaded
    }

    private fun build(
        records: Map<RecordKey, Record>,
        tmdb: Map<String, Map<String, MetadataField>>,
        sessions: Map<String, MetadataSession>,
    ): LibraryView {
        val prefs = MetadataPreferences.read(records[MetadataRecords.settings])
        val now = System.currentTimeMillis()
        val foreign = records.mapNotNullTo(mutableSetOf()) { (key, record) ->
            if (key.section != Section.SOURCES || !key.id.startsWith("device/")) return@mapNotNullTo null
            val owner = record.json?.let(::JSONObject)?.optString("owner")
            key.id.removePrefix("device/").takeIf { owner != null && owner != central.deviceId.toString() }
        }
        val files = MetadataRecords.entries(records).filter { it.item.kind in videoKinds }.mapNotNull { entry ->
            val record = records[entry.metadataKey]
            val json = MetadataRecords.read(record)
            val tmdbFields = json.optString("tmdb").takeIf { !prefs.tmdbRevoked && NasRepository.tmdbUsable(it, now) }
                ?.let { tmdb[it] }.orEmpty()
            val fields = metadata.fields(entry, record, sessions[entry.key.id], tmdbFields)
            val values = fields.mapValues { it.value.value }.toMutableMap()
            if (entry.item.kind == ContentKind.SERIES) {
                val series = fields["series"]?.takeIf { it.provider == Provider.MANUAL }
                    ?: fields["title"]?.takeIf { it.provider == Provider.TMDB || it.provider == Provider.TVMAZE }
                    ?: fields["series"]
                series?.value?.let { values["series"] = it }
            }
            val sourceParts = entry.sourceKey.split('/', limit = 2)
            val sourceId = sourceParts[0]
            val sourceUuid = runCatching { UUID.fromString(sourceId) }.getOrNull() ?: return@mapNotNull null
            val addedAt = records[entry.key]?.json?.let(::JSONObject)?.optLong(NasScanCatalog.ADDED_AT)?.takeIf { it > 0 }
            CatalogFile(
                entryId = entry.key.id,
                source = ScanSourceKey(sourceUuid, sourceParts.getOrElse(1) { "" }),
                item = entry.item,
                fields = values,
                workHint = json.optString("work").takeIf(String::isNotBlank),
                poster = MetadataRecords.displayedArtwork(json, ImageRole.POSTER, prefs, now),
                backdrop = MetadataRecords.displayedArtwork(json, ImageRole.BACKDROP, prefs, now),
                addedAt = addedAt,
                revision = entry.revision,
                availableHere = sourceId !in foreign,
                detailScore = when {
                    fields.values.any { it.provider == Provider.MANUAL } -> 2
                    fields.values.any { it.provider != Provider.LOCAL } -> 1
                    else -> 0
                },
            )
        }
        return LibraryView(LibraryBuilder.build(files), userData(records))
    }

    private fun userData(records: Map<RecordKey, Record>): UserData {
        val favorites = mutableListOf<StoredReference>()
        val collections = mutableListOf<ManualCollection>()
        val marks = mutableListOf<WatchMark>()
        val positions = mutableListOf<PlaybackPosition>()
        for ((key, record) in records) {
            val json = record.json?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
            when (key.section) {
                Section.FAVORITES -> if (key.id.startsWith(FAVORITE)) {
                    favorites += reference(key.id.removePrefix(FAVORITE), json)
                }
                Section.COLLECTIONS -> if (key.id.startsWith(COLLECTION)) {
                    val items = json.optJSONArray("items")
                    collections += ManualCollection(key.id.removePrefix(COLLECTION), json.optString("name"),
                        (0 until (items?.length() ?: 0)).mapNotNull { index ->
                            items?.optJSONObject(index)?.let { reference(it.optString("key"), it) }
                        }, record.revision)
                }
                Section.HISTORY -> if (key.id.startsWith(WATCH)) {
                    marks += WatchMark(reference(key.id.removePrefix(WATCH), json), json.optBoolean("watched"),
                        json.optLong("at"))
                }
                Section.POSITIONS -> positions += PlaybackPosition(
                    reference(json.optString("unit").ifBlank { key.id }, json),
                    json.optString("version").takeIf(String::isNotBlank),
                    json.optLong("positionMs"),
                    json.optLong("durationMs").takeIf { it > 0 },
                    json.optBoolean("completed"),
                    json.optLong("at"),
                )
                else -> Unit
            }
        }
        return UserData(favorites, collections, marks, positions)
    }

    private fun reference(key: String, json: JSONObject): StoredReference {
        val entries = json.optJSONArray("entries")
        return StoredReference(key, (0 until (entries?.length() ?: 0)).mapNotNullTo(mutableSetOf()) {
            entries?.optString(it)?.takeIf(String::isNotBlank)
        })
    }

    private fun encode(reference: StoredReference) = JSONObject().put("key", reference.key)
        .put("entries", JSONArray(reference.entries.sorted()))

    suspend fun setFavorite(work: Work, favorite: Boolean): Boolean = publish { records, current ->
        val keys = records.filterKeys { it.section == Section.FAVORITES && it.id.startsWith(FAVORITE) }
            .filter { (key, record) ->
                record.json != null && current.resolveWork(reference(key.id.removePrefix(FAVORITE), JSONObject(record.json!!))) == work.id
            }
        if (favorite) {
            if (keys.isNotEmpty()) emptyList()
            else listOf(Mutation(RecordKey(Section.FAVORITES, FAVORITE + work.id), records[RecordKey(Section.FAVORITES, FAVORITE + work.id)]?.revision,
                encode(current.reference(work)).put("at", System.currentTimeMillis()).toString()))
        } else keys.map { (key, record) -> Mutation(key, record.revision, null) }
    }

    suspend fun setWatched(units: List<String>, watched: Boolean): Boolean = publish { records, current ->
        val now = System.currentTimeMillis()
        units.mapNotNull { unit ->
            val reference = current.unitReference(unit) ?: return@mapNotNull null
            val key = RecordKey(Section.HISTORY, WATCH + unit)
            Mutation(key, records[key]?.revision,
                encode(reference).put("watched", watched).put("at", now).toString())
        }
    }

    suspend fun createCollection(name: String): Boolean = publish { records, _ ->
        val key = RecordKey(Section.COLLECTIONS, COLLECTION + UUID.randomUUID())
        listOf(Mutation(key, records[key]?.revision, JSONObject().put("name", validName(name))
            .put("items", JSONArray()).put("createdAt", System.currentTimeMillis()).toString()))
    }

    suspend fun renameCollection(id: String, name: String): Boolean = updateCollection(id) { it.put("name", validName(name)) }

    suspend fun deleteCollection(id: String): Boolean = publish { records, _ ->
        val key = RecordKey(Section.COLLECTIONS, COLLECTION + id)
        val record = records[key]?.takeIf { it.json != null } ?: return@publish emptyList()
        listOf(Mutation(key, record.revision, null))
    }

    suspend fun setInCollection(id: String, work: Work, member: Boolean): Boolean {
        val current = view.value
        return updateCollection(id) { json ->
            val items = json.optJSONArray("items") ?: JSONArray()
            val kept = (0 until items.length()).mapNotNull(items::optJSONObject).filter { item ->
                current.resolveWork(reference(item.optString("key"), item)) != work.id
            }
            json.put("items", JSONArray(if (member) kept + encode(current.reference(work)) else kept))
        }
    }

    private suspend fun updateCollection(id: String, change: (JSONObject) -> JSONObject): Boolean = publish { records, _ ->
        val key = RecordKey(Section.COLLECTIONS, COLLECTION + id)
        val record = records[key] ?: return@publish emptyList()
        val json = record.json?.let(::JSONObject) ?: return@publish emptyList()
        listOf(Mutation(key, record.revision, change(json).toString()))
    }

    private fun validName(name: String): String {
        val value = name.trim()
        require(value.length in 1..200 && value.none { it.isISOControl() })
        return value
    }

    /** Re-reads the NAS state inside the write lock and applies the user's intent to the latest revision. */
    private suspend fun publish(
        changes: (Map<RecordKey, Record>, LibraryView) -> List<Mutation>,
    ): Boolean = withContext(Dispatchers.IO) {
        val repository = central.withRepository { it }
        central.writeTo(repository) { repo ->
            val records = repo.snapshot()
            val mutations = changes(records, view.value)
            mutations.isEmpty() || repo.commit(UUID.randomUUID(), mutations) == Publication.APPLIED
        }
    }

    suspend fun image(asset: String, role: ImageRole): Bitmap? {
        val cacheKey = role.name + ":" + asset
        images.get(cacheKey)?.let { return it }
        return try {
            metadata.preview(role, asset, null)?.also { images.put(cacheKey, it) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val FAVORITE = "work/"
        private const val COLLECTION = "manual/"
        private const val WATCH = "watch/"
        private val videoKinds = setOf(ContentKind.FILM, ContentKind.SERIES, ContentKind.PERSONAL_VIDEO)

        @Volatile private var instance: LibraryStore? = null

        fun get(context: Context): LibraryStore = instance ?: synchronized(this) {
            instance ?: LibraryStore(context.applicationContext).also { instance = it }
        }
    }
}
