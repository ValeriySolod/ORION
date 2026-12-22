package com.orion.scanner

import com.orion.network.AccessState
import com.orion.network.MediaKind
import com.orion.network.MediaPath
import java.util.UUID

enum class ScanMode { FULL, INCREMENTAL }
enum class ScanTrigger { MANUAL, SCHEDULED }
enum class ContentKind(val sourceKind: MediaKind) {
    FILM(MediaKind.VIDEO), SERIES(MediaKind.VIDEO), PERSONAL_VIDEO(MediaKind.VIDEO),
    MUSIC(MediaKind.MUSIC), PHOTO(MediaKind.PHOTO)
}

data class ScanSourceKey(val id: UUID, val selection: String)
data class MediaStamp(val size: Long?, val modifiedMillis: Long)
data class ScanLocation(val source: ScanSourceKey, val path: MediaPath)
data class LocalMetadata(
    val title: String? = null,
    val series: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val year: Int? = null,
    val artist: String? = null,
    val album: String? = null,
    val capturedAt: String? = null,
    val originalTitle: String? = null,
    val track: String? = null,
    val genre: String? = null,
    val extra: Map<String, String> = emptyMap(),
    val externalIds: Map<String, String> = emptyMap(),
    val origins: Map<String, String> = emptyMap(),
)

data class ScanItem(
    val path: MediaPath,
    val name: String,
    val stamp: MediaStamp,
    val kind: ContentKind,
    val metadata: LocalMetadata,
    val sidecar: MediaPath?,
    val sidecarStamp: MediaStamp?,
    val sample: String?,
    val contentDigest: String? = null,
    val folders: List<String> = emptyList(),
    val artwork: Map<String, Pair<MediaPath, MediaStamp>> = emptyMap(),
    val metadataVersion: Int = 0,
    val seriesSidecar: Pair<MediaPath, MediaStamp>? = null,
    val hasEmbeddedCover: Boolean = false,
    val technical: MediaTechnical = MediaTechnical(),
) {
    val filmGroupingHint: FilmGroupingHint?
        get() = if (kind != ContentKind.FILM) null else (metadata.originalTitle ?: metadata.title)
            ?.let { FilmGroupingHint(it, metadata.year) }
}

data class FilmGroupingHint(val title: String, val year: Int?)

data class ScanBaseline(val revision: String, val items: Map<MediaPath, ScanItem>)
data class ScanChanges(val added: List<ScanItem>, val changed: List<ScanItem>, val missing: List<MediaPath>)
data class DuplicateFiles(val digest: String, val files: List<ScanLocation>)
enum class ScanProblem { ACCESS, INVALID_LISTING, CHANGED_DURING_SCAN, LIMIT, IO }
data class ScanIssue(val path: MediaPath, val problem: ScanProblem, val access: AccessState? = null)
data class ScanProgress(
    val folders: Int = 0,
    val files: Int = 0,
    val duplicateCandidates: Int = 0,
    val duplicateCandidatesChecked: Int = 0,
)

data class ScanResult(
    val source: ScanSourceKey,
    val baselineRevision: String?,
    val mode: ScanMode,
    val trigger: ScanTrigger,
    val progress: ScanProgress,
    val items: Map<MediaPath, ScanItem>,
    val changes: ScanChanges,
    val duplicates: List<DuplicateFiles>,
    val issues: List<ScanIssue>,
    val deferredDuplicates: Int = 0,
) {
    val complete: Boolean get() = issues.isEmpty()
}

data class CompletedScan private constructor(
    val source: ScanSourceKey,
    val baselineRevision: String?,
    val observedChanges: ScanChanges,
    val duplicateGroups: List<DuplicateFiles>,
    val operationId: UUID,
) {
    companion object {
        fun from(result: ScanResult, operationId: UUID): CompletedScan? {
            if (!result.complete) return null
            return CompletedScan(result.source, result.baselineRevision, result.changes,
                result.duplicates, operationId)
        }
    }
}

interface ScanCatalog {
    suspend fun baseline(source: ScanSourceKey): ScanBaseline?
    suspend fun publish(scan: CompletedScan): ScanPublication
}

enum class ScanPublication { APPLIED, STALE_BASELINE, UNAVAILABLE }

data class DuplicateCandidate(
    val location: ScanLocation,
    val readDigest: suspend () -> String?,
)
