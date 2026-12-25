package com.orion.hometheater.sources

import com.orion.library.LibraryView
import com.orion.library.StoredReference
import com.orion.playback.SkipMarks
import com.orion.playback.StereoOutput
import com.orion.storage.Mutation
import com.orion.storage.Publication
import com.orion.storage.Record
import com.orion.storage.RecordKey
import com.orion.storage.Section
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Player choice and playback options. Device-bound values are kept per device in the shared NAS settings. */
internal data class PlaybackSettings(
    val defaultPlayer: String = INTERNAL,
    val frameRateMatching: Boolean = true,
    val resolutionMatching: Boolean = false,
    val passthrough: Boolean = true,
    val audioLanguage: String? = null,
    val subtitleLanguage: String? = null,
    val subtitlesEnabled: Boolean = false,
    val skipPrompts: Boolean = true,
    /** How MVC 3D titles are shown; depends on the TV connected to this device. */
    val stereoOutput: StereoOutput = StereoOutput.MONO,
) {
    companion object {
        const val INTERNAL = "internal"
        const val ASK = "ask"
    }
}

internal enum class SaveOutcome { SAVED, NEWER_ELSEWHERE, NOT_WRITABLE, FAILED }

internal data class PlayedEntry(val reference: StoredReference, val at: Long, val player: String?)

/**
 * Settings, playback positions, history and skip marks, all published as NAS commits. Nothing here is
 * kept as a persistent local copy.
 */
internal class PlaybackRecords(private val central: CentralStorage) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val shared = RecordKey(Section.SETTINGS, "playback")
    private val device get() = RecordKey(Section.SETTINGS, "playback/device/${central.deviceId}")

    val writable: Boolean get() = central.status.value == StorageStatus.READ_WRITE

    fun settings(records: Map<RecordKey, Record> = central.index.value): PlaybackSettings {
        val common = records[shared]?.json?.let(::JSONObject) ?: JSONObject()
        val local = records[device]?.json?.let(::JSONObject) ?: JSONObject()
        val defaults = PlaybackSettings()
        return PlaybackSettings(
            defaultPlayer = local.optString("player").ifBlank { defaults.defaultPlayer },
            frameRateMatching = local.optBoolean("frameRateMatching", defaults.frameRateMatching),
            resolutionMatching = local.optBoolean("resolutionMatching", defaults.resolutionMatching),
            passthrough = local.optBoolean("passthrough", defaults.passthrough),
            audioLanguage = common.optString("audioLanguage").ifBlank { null },
            subtitleLanguage = common.optString("subtitleLanguage").ifBlank { null },
            subtitlesEnabled = common.optBoolean("subtitlesEnabled", defaults.subtitlesEnabled),
            skipPrompts = common.optBoolean("skipPrompts", defaults.skipPrompts),
            stereoOutput = StereoOutput.entries.firstOrNull { it.name == local.optString("stereoOutput") } ?: defaults.stereoOutput,
        )
    }

    suspend fun saveSettings(settings: PlaybackSettings): SaveOutcome = publish { records ->
        val common = JSONObject().put("audioLanguage", settings.audioLanguage ?: "")
            .put("subtitleLanguage", settings.subtitleLanguage ?: "")
            .put("subtitlesEnabled", settings.subtitlesEnabled).put("skipPrompts", settings.skipPrompts).toString()
        val local = JSONObject().put("player", settings.defaultPlayer).put("frameRateMatching", settings.frameRateMatching)
            .put("resolutionMatching", settings.resolutionMatching).put("passthrough", settings.passthrough)
            .put("stereoOutput", settings.stereoOutput.name).toString()
        listOfNotNull(
            Mutation(shared, records[shared]?.revision, common).takeIf { records[shared]?.json != common },
            Mutation(device, records[device]?.revision, local).takeIf { records[device]?.json != local },
        )
    }

    /**
     * Stores a position bound to the playback session. A record written by another session that started
     * later than this one is newer and is never overwritten.
     */
    suspend fun savePosition(position: PositionUpdate): SaveOutcome = publish { records ->
        val key = RecordKey(Section.POSITIONS, UNIT + position.unitId)
        val existing = records[key]?.json?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (existing != null && existing.optString("session") != position.session.toString() &&
            existing.optLong("at") > position.sessionStartedAt
        ) return@publish null
        val now = System.currentTimeMillis()
        val json = encode(position.reference).put("unit", position.unitId).put("work", position.workId)
            .put("version", position.versionId).put("positionMs", position.positionMs)
            .put("durationMs", position.durationMs ?: 0L).put("completed", position.completed).put("at", now)
            .put("session", position.session.toString()).put("startedAt", position.sessionStartedAt)
            .put("device", central.deviceId.toString()).put("player", position.player)
        val historyKey = RecordKey(Section.HISTORY, PLAYED + position.unitId)
        val history = encode(position.reference).put("unit", position.unitId).put("work", position.workId)
            .put("version", position.versionId).put("at", now).put("player", position.player)
        listOf(
            Mutation(key, records[key]?.revision, json.toString()),
            Mutation(historyKey, records[historyKey]?.revision, history.toString()),
        )
    }

    /** Fire-and-forget variant for lifecycle callbacks; completes even when the screen is gone. */
    fun savePositionLater(position: PositionUpdate, done: (SaveOutcome) -> Unit = {}) {
        scope.launch { done(withContext(NonCancellable) { savePosition(position) }) }
    }

    fun skipMarks(unitId: String): SkipMarks? {
        val json = central.index.value[RecordKey(Section.METADATA, SKIP + unitId)]?.json?.let(::JSONObject) ?: return null
        fun time(name: String) = if (json.has(name) && !json.isNull(name)) json.optLong(name).takeIf { it >= 0 } else null
        return SkipMarks(time("introStartMs"), time("introEndMs"), time("creditsStartMs")).takeUnless { it.isEmpty }
    }

    suspend fun saveSkipMarks(unitId: String, reference: StoredReference, marks: SkipMarks): SaveOutcome = publish { records ->
        val key = RecordKey(Section.METADATA, SKIP + unitId)
        val value = if (marks.isEmpty) null else encode(reference)
            .put("introStartMs", marks.introStartMs ?: JSONObject.NULL)
            .put("introEndMs", marks.introEndMs ?: JSONObject.NULL)
            .put("creditsStartMs", marks.creditsStartMs ?: JSONObject.NULL)
            .put("at", System.currentTimeMillis()).toString()
        if (records[key] == null && value == null) emptyList() else listOf(Mutation(key, records[key]?.revision, value))
    }

    fun history(records: Map<RecordKey, Record> = central.index.value): List<PlayedEntry> = records.mapNotNull { (key, record) ->
        if (key.section != Section.HISTORY || !key.id.startsWith(PLAYED)) return@mapNotNull null
        val json = record.json?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@mapNotNull null
        PlayedEntry(reference(json.optString("unit").ifBlank { key.id.removePrefix(PLAYED) }, json), json.optLong("at"),
            json.optString("player").ifBlank { null })
    }.sortedByDescending { it.at }

    private suspend fun publish(changes: (Map<RecordKey, Record>) -> List<Mutation>?): SaveOutcome = withContext(Dispatchers.IO) {
        if (!writable) return@withContext SaveOutcome.NOT_WRITABLE
        try {
            val repository = central.withRepository { it }
            central.writeTo(repository) { repo ->
                repeat(3) {
                    val records = repo.snapshot()
                    val mutations = changes(records) ?: return@writeTo SaveOutcome.NEWER_ELSEWHERE
                    if (mutations.isEmpty() || repo.commit(UUID.randomUUID(), mutations) == Publication.APPLIED) {
                        return@writeTo SaveOutcome.SAVED
                    }
                }
                SaveOutcome.FAILED
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            SaveOutcome.FAILED
        }
    }

    private fun encode(reference: StoredReference) = JSONObject().put("key", reference.key)
        .put("entries", JSONArray(reference.entries.sorted()))

    private fun reference(key: String, json: JSONObject): StoredReference {
        val entries = json.optJSONArray("entries")
        return StoredReference(key, (0 until (entries?.length() ?: 0)).mapNotNullTo(mutableSetOf()) {
            entries?.optString(it)?.takeIf(String::isNotBlank)
        })
    }

    companion object {
        private const val UNIT = "unit/"
        private const val PLAYED = "played/"
        private const val SKIP = "skip/"

        @Volatile private var instance: PlaybackRecords? = null

        fun get(central: CentralStorage): PlaybackRecords = instance ?: synchronized(this) {
            instance ?: PlaybackRecords(central).also { instance = it }
        }
    }
}

internal data class PositionUpdate(
    val unitId: String,
    val workId: String,
    val versionId: String,
    val reference: StoredReference,
    val positionMs: Long,
    val durationMs: Long?,
    val completed: Boolean,
    val session: UUID,
    val sessionStartedAt: Long,
    val player: String,
)

internal fun LibraryView.referenceFor(unitId: String): StoredReference =
    unitReference(unitId) ?: StoredReference(unitId, emptySet())
