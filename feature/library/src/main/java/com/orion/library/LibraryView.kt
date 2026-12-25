package com.orion.library

import com.orion.scanner.AudioFormat
import com.orion.scanner.HdrFormat
import com.orion.scanner.Resolution
import com.orion.scanner.VideoCodec

/**
 * A stored link to a work or a unit. [entries] keeps catalog file ids so the link survives a later
 * change of the grouping key, for example after a metadata match.
 */
data class StoredReference(val key: String, val entries: Set<String>)

data class WatchMark(val reference: StoredReference, val watched: Boolean, val at: Long)

/** Written by the player on the NAS; read here to show started items and offer resume. */
data class PlaybackPosition(
    val reference: StoredReference,
    val versionId: String?,
    val positionMs: Long,
    val durationMs: Long?,
    val completed: Boolean,
    val at: Long,
)

data class ManualCollection(val id: String, val name: String, val items: List<StoredReference>, val revision: Long)

data class UserData(
    val favorites: List<StoredReference> = emptyList(),
    val collections: List<ManualCollection> = emptyList(),
    val marks: List<WatchMark> = emptyList(),
    val positions: List<PlaybackPosition> = emptyList(),
)

data class ResolvedCollection(val id: String, val name: String, val workIds: List<String>, val revision: Long)

class LibraryView(val library: Library, data: UserData) {
    val favorites: Set<String> = data.favorites.mapNotNullTo(mutableSetOf()) { resolveWork(it) }
    val collections: List<ResolvedCollection> = data.collections.map { collection ->
        ResolvedCollection(collection.id, collection.name,
            collection.items.mapNotNull { resolveWork(it) }.distinct(), collection.revision)
    }.sortedBy { normalizedTitle(it.name) }
    private val marks: Map<String, WatchMark> = data.marks.mapNotNull { mark -> resolveUnit(mark.reference)?.let { it to mark } }
        .groupBy({ it.first }, { it.second }).mapValues { (_, list) -> list.maxBy { it.at } }
    private val positions: Map<String, PlaybackPosition> = data.positions
        .mapNotNull { position -> resolveUnit(position.reference)?.let { it to position } }
        .groupBy({ it.first }, { it.second }).mapValues { (_, list) -> list.maxBy { it.at } }

    fun resolveWork(reference: StoredReference): String? =
        reference.key.takeIf { it in library.byId }
            ?: reference.entries.firstNotNullOfOrNull { library.workOfEntry[it] }

    fun resolveUnit(reference: StoredReference): String? =
        reference.key.takeIf { it in library.byId && library.byId[it]?.kind != WorkKind.SERIES || it in library.episodes }
            ?: reference.entries.firstNotNullOfOrNull { library.unitOfEntry[it] }

    fun status(unitId: String): WatchStatus {
        val mark = marks[unitId]
        val position = positions[unitId]
        if (mark != null && (position == null || mark.at >= position.at)) {
            return if (mark.watched) WatchStatus.WATCHED else WatchStatus.UNWATCHED
        }
        return when {
            position == null -> WatchStatus.UNWATCHED
            position.completed -> WatchStatus.WATCHED
            position.positionMs > 0 -> WatchStatus.STARTED
            else -> WatchStatus.UNWATCHED
        }
    }

    fun status(work: Work): WatchStatus {
        val units = library.units(work).map { status(it) }
        return when {
            units.isEmpty() -> WatchStatus.UNWATCHED
            units.all { it == WatchStatus.WATCHED } -> WatchStatus.WATCHED
            units.any { it != WatchStatus.UNWATCHED } -> WatchStatus.STARTED
            else -> WatchStatus.UNWATCHED
        }
    }

    /** Resume point only when the last recorded state is an unfinished position. */
    fun resume(unitId: String): PlaybackPosition? =
        positions[unitId]?.takeIf { status(unitId) == WatchStatus.STARTED }

    fun reference(work: Work) = StoredReference(work.id, work.entryIds.take(MAX_REFERENCE_ENTRIES).toSet())

    fun unitReference(unitId: String): StoredReference? {
        val entries = library.episodes[unitId]?.entryIds ?: library.byId[unitId]?.entryIds ?: return null
        return StoredReference(unitId, entries.take(MAX_REFERENCE_ENTRIES).toSet())
    }

    fun newArrivals(kind: WorkKind, limit: Int = 40): List<Work> =
        library.works.filter { it.kind == kind }
            .sortedWith(compareByDescending<Work> { it.addedAt ?: Long.MIN_VALUE }.thenByDescending { it.recency })
            .take(limit)

    fun genres(kind: WorkKind): List<String> = library.works.filter { it.kind == kind }
        .flatMap { it.details.genres }.distinctBy { it.lowercase() }.sortedBy { normalizedTitle(it) }

    fun options(kind: WorkKind): FilterOptions {
        val versions = library.works.filter { it.kind == kind }.flatMap { it.allVersions }.map { it.technical }
        return FilterOptions(
            resolutions = versions.mapNotNullTo(sortedSetOf()) { it.resolution },
            has3d = versions.any { it.stereo3d != null },
            hdr = versions.flatMapTo(sortedSetOf()) { it.hdr },
            videoCodecs = versions.mapNotNullTo(sortedSetOf()) { it.videoCodec },
            audio = versions.flatMapTo(sortedSetOf()) { it.audioFormats },
            audioLanguages = versions.flatMapTo(sortedSetOf()) { it.audioLanguages },
            subtitleLanguages = versions.flatMapTo(sortedSetOf()) { it.subtitleLanguages },
        )
    }

    fun filter(kind: WorkKind, filter: LibraryFilter): List<Work> =
        library.works.filter { it.kind == kind && matches(it, filter) }

    fun matches(work: Work, filter: LibraryFilter): Boolean {
        if (filter.favoritesOnly && work.id !in favorites) return false
        if (filter.status != null && status(work) != filter.status) return false
        if (filter.genre != null && work.details.genres.none { it.equals(filter.genre, ignoreCase = true) }) return false
        if (!filter.technical) return true
        return work.allVersions.any { filter.matches(it) }
    }

    companion object {
        const val MAX_REFERENCE_ENTRIES = 64
    }
}

data class FilterOptions(
    val resolutions: Set<Resolution>,
    val has3d: Boolean,
    val hdr: Set<HdrFormat>,
    val videoCodecs: Set<VideoCodec>,
    val audio: Set<AudioFormat>,
    val audioLanguages: Set<String>,
    val subtitleLanguages: Set<String>,
)

/** Technical criteria apply to one version together, so a work matches only through a real file. */
data class LibraryFilter(
    val status: WatchStatus? = null,
    val genre: String? = null,
    val favoritesOnly: Boolean = false,
    val resolution: Resolution? = null,
    val only3d: Boolean = false,
    val hdr: HdrFormat? = null,
    val videoCodec: VideoCodec? = null,
    val audio: AudioFormat? = null,
    val audioLanguage: String? = null,
    val subtitleLanguage: String? = null,
) {
    val technical: Boolean
        get() = resolution != null || only3d || hdr != null || videoCodec != null || audio != null ||
            audioLanguage != null || subtitleLanguage != null

    val isEmpty: Boolean get() = this == LibraryFilter()

    fun matches(version: MediaVersion): Boolean {
        val info = version.technical
        return (resolution == null || info.resolution == resolution) &&
            (!only3d || info.stereo3d != null) &&
            (hdr == null || hdr in info.hdr) &&
            (videoCodec == null || info.videoCodec == videoCodec) &&
            (audio == null || audio in info.audioFormats) &&
            (audioLanguage == null || audioLanguage in info.audioLanguages) &&
            (subtitleLanguage == null || subtitleLanguage in info.subtitleLanguages)
    }
}

/** What the player receives: one concrete file of a selected version. Credentials are resolved by the player side. */
data class PlaybackRequest(
    val workId: String,
    val unitId: String,
    val versionId: String,
    val location: MediaLocation,
    val title: String,
    val edition: Edition?,
    val technical: com.orion.scanner.MediaTechnical,
    val resumeFromMs: Long?,
    /** Ask which player to use instead of the default one. */
    val choosePlayer: Boolean = false,
)

enum class PlaybackHandoffResult { STARTED, PLAYER_NOT_AVAILABLE, SOURCE_NOT_AVAILABLE }

interface PlaybackHandoff {
    suspend fun hand(request: PlaybackRequest): PlaybackHandoffResult
}
