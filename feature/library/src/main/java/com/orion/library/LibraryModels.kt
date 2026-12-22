package com.orion.library

import com.orion.network.MediaPath
import com.orion.scanner.MediaTechnical
import com.orion.scanner.ScanItem
import com.orion.scanner.ScanSourceKey
import java.text.Normalizer
import java.util.Locale

enum class WorkKind { FILM, SERIES, PERSONAL_VIDEO }

enum class EditionKind { THEATRICAL, DIRECTORS_CUT, EXTENDED, UNRATED, REMASTERED, IMAX, FINAL_CUT, SPECIAL, OTHER }

/** [label] keeps the user's or the file's own wording when it is not a plain known edition name. */
data class Edition(val kind: EditionKind, val label: String? = null)

enum class WatchStatus { UNWATCHED, STARTED, WATCHED }

/** One scanned catalog file with its effective metadata (manual values already have priority). */
data class CatalogFile(
    val entryId: String,
    val source: ScanSourceKey,
    val item: ScanItem,
    val fields: Map<String, String>,
    val workHint: String?,
    val poster: String?,
    val backdrop: String?,
    val addedAt: Long?,
    val revision: Long,
    val availableHere: Boolean,
    val detailScore: Int = 0,
)

data class MediaLocation(
    val entryId: String,
    val source: ScanSourceKey,
    val path: MediaPath,
    val name: String,
    val size: Long?,
    val availableHere: Boolean,
)

/** A distinct file content of a work. Identical copies (verified by content digest) are its locations. */
data class MediaVersion(
    val id: String,
    val edition: Edition?,
    val technical: MediaTechnical,
    val locations: List<MediaLocation>,
    val addedAt: Long?,
) {
    val primary: MediaLocation get() = locations.firstOrNull { it.availableHere } ?: locations.first()
}

data class WorkDetails(
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val cast: String? = null,
    val directors: String? = null,
    val rating: String? = null,
    val collection: String? = null,
    val capturedAt: String? = null,
)

data class Artwork(val poster: String? = null, val backdrop: String? = null)

data class Episode(
    val id: String,
    val seriesId: String,
    val season: Int?,
    val number: Int?,
    val title: String?,
    val description: String?,
    val versions: List<MediaVersion>,
    val entryIds: Set<String>,
    val art: Artwork,
    val addedAt: Long?,
)

data class Season(val number: Int?, val episodes: List<Episode>)

data class Work(
    val id: String,
    val kind: WorkKind,
    val details: WorkDetails,
    val art: Artwork,
    val versions: List<MediaVersion>,
    val seasons: List<Season>,
    val entryIds: Set<String>,
    val addedAt: Long?,
    val recency: Long,
    val collectionKey: String?,
) {
    val episodes: List<Episode> get() = seasons.flatMap { it.episodes }
    val allVersions: List<MediaVersion> get() = versions + episodes.flatMap { it.versions }
}

data class FranchiseCollection(val id: String, val name: String, val workIds: List<String>)

data class Library(val works: List<Work>, val franchises: List<FranchiseCollection>) {
    val byId: Map<String, Work> = works.associateBy { it.id }
    val episodes: Map<String, Episode> = works.flatMap { it.episodes }.associateBy { it.id }
    val workOfEntry: Map<String, String> = works.flatMap { work -> work.entryIds.map { it to work.id } }.toMap()
    val unitOfEntry: Map<String, String> = works.flatMap { work ->
        if (work.kind == WorkKind.SERIES) work.episodes.flatMap { episode -> episode.entryIds.map { it to episode.id } }
        else work.entryIds.map { it to work.id }
    }.toMap()
    val seriesOfEpisode: Map<String, String> = episodes.mapValues { it.value.seriesId }

    fun versionsOfUnit(unitId: String): List<MediaVersion> =
        episodes[unitId]?.versions ?: byId[unitId]?.takeIf { it.kind != WorkKind.SERIES }?.versions.orEmpty()

    /** Units are films, personal videos and episodes: what can be watched and marked as watched. */
    fun units(work: Work): List<String> = if (work.kind == WorkKind.SERIES) work.episodes.map { it.id } else listOf(work.id)

    companion object {
        val EMPTY = Library(emptyList(), emptyList())
    }
}

object Editions {
    private val plex = Regex("\\{edition-([^\\}]{1,80})\\}", RegexOption.IGNORE_CASE)
    private val patterns = listOf(
        EditionKind.DIRECTORS_CUT to "director'?s[ ._-]?cut|режисерськ\\p{L}*",
        EditionKind.FINAL_CUT to "final[ ._-]?cut",
        EditionKind.EXTENDED to "extended(?:[ ._-]?(?:cut|edition|version))?|розширен\\p{L}*",
        EditionKind.THEATRICAL to "theatrical(?:[ ._-]?(?:cut|edition|version))?|(?:кіно)?театральн\\p{L}*",
        EditionKind.UNRATED to "unrated|uncut",
        EditionKind.REMASTERED to "remaster(?:ed)?",
        EditionKind.IMAX to "imax",
        EditionKind.SPECIAL to "special[ ._-]?edition|ultimate[ ._-]?(?:cut|edition)|collector'?s[ ._-]?edition|" +
            "anniversary[ ._-]?edition",
    ).map { (kind, pattern) -> kind to Regex("(?<![\\p{L}\\p{N}])(?:$pattern)(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE) }

    fun kindOf(text: String): EditionKind? = patterns.firstOrNull { it.second.containsMatchIn(text) }?.first

    /** A manual value wins; otherwise only explicit edition labels in the file name are used. */
    fun detect(fileName: String, manual: String?): Edition? {
        manual?.trim()?.takeIf(String::isNotEmpty)?.let { return Edition(kindOf(it) ?: EditionKind.OTHER, it) }
        val stem = fileName.substringBeforeLast('.')
        plex.find(stem)?.groupValues?.get(1)?.trim()?.takeIf(String::isNotEmpty)?.let {
            return Edition(kindOf(it) ?: EditionKind.OTHER, it)
        }
        return kindOf(stem)?.let { Edition(it) }
    }
}

fun normalizedTitle(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
