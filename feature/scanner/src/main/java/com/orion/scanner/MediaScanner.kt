package com.orion.scanner

import com.orion.network.AccessState
import com.orion.network.MediaAccessException
import com.orion.network.MediaEntry
import com.orion.network.MediaKind
import com.orion.network.MediaPath
import com.orion.network.MediaSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

class MediaScanner(private val metadataReader: LocalMetadataReader) {
    suspend fun scan(
        key: ScanSourceKey,
        source: MediaSource,
        kinds: Set<MediaKind>,
        requestedMode: ScanMode,
        trigger: ScanTrigger,
        baseline: ScanBaseline?,
        rootLabel: String? = null,
        loadCandidates: suspend (Set<String>) -> Map<String, List<DuplicateCandidate>> = { emptyMap() },
        excludeOrionStorage: Boolean = false,
        onProgress: suspend (ScanProgress) -> Unit,
    ): ScanResult = withContext(Dispatchers.IO) {
        require(kinds.isNotEmpty())
        val mode = if (baseline == null) ScanMode.FULL else requestedMode
        val previous = baseline?.items.orEmpty()
        val items = linkedMapOf<MediaPath, ScanItem>()
        val issues = mutableListOf<ScanIssue>()
        var progress = ScanProgress()
        val pending = ArrayDeque<Folder>()
        pending.add(Folder(MediaPath(), listOfNotNull(rootLabel)))
        val rootAccess = source.availability()
        if (rootAccess != AccessState.AVAILABLE) {
            issues.add(ScanIssue(MediaPath(), ScanProblem.ACCESS, rootAccess))
            pending.clear()
        }
        var observed = 0
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val folder = pending.removeLast()
            if (observed >= MAX_ENTRIES) {
                issues.add(ScanIssue(folder.path, ScanProblem.LIMIT))
                break
            }
            if (folder.path.segments.size >= MAX_DEPTH) {
                issues.add(ScanIssue(folder.path, ScanProblem.LIMIT))
                continue
            }
            val entries = observe(folder.path, issues) { source.list(folder.path) } ?: continue
            if (excludeOrionStorage && entries.any { !it.directory && it.name == "repository.json" } &&
                entries.any { it.directory && it.name == "commits" } &&
                entries.any { it.directory && it.name == "staging" }
            ) {
                if (folder.path.segments.isEmpty()) issues.add(ScanIssue(folder.path, ScanProblem.INVALID_LISTING))
                continue
            }
            if (entries.size >= MAX_ENTRIES - observed) {
                issues.add(ScanIssue(folder.path, ScanProblem.LIMIT))
                break
            }
            observed += entries.size + 1
            progress = progress.copy(folders = progress.folders + 1)
            onProgress(progress)
            val valid = entries.sortedBy(MediaEntry::pathSegment)
            if (valid.any { !MediaPath.validSegment(it.pathSegment) } ||
                valid.zipWithNext().any { (left, right) -> left.pathSegment == right.pathSegment }) {
                issues.add(ScanIssue(folder.path, ScanProblem.INVALID_LISTING))
                continue
            }
            val byName = valid.filterNot(MediaEntry::directory).groupBy { it.name.lowercase(Locale.ROOT) }
            val showFile = if (MediaKind.VIDEO in kinds) byName["tvshow.nfo"]?.singleOrNull() else null
            val show = if (showFile != null && (showFile.size ?: NFO_LIMIT) <= NFO_LIMIT) {
                val path = folder.path.child(showFile.pathSegment)
                observe(path, issues) {
                    val data = source.prefix(path, NFO_LIMIT + 1)
                    if (showFile.size != null && data.size.toLong() != showFile.size) throw ChangedFile()
                    if (data.size.toLong() > NFO_LIMIT) null
                    else metadataReader.readSeriesNfo(data)?.let { SeriesSidecar(path to showFile.stamp(), it) }
                }
            } else folder.series
            val videoCount = valid.count { !it.directory && mediaKind(it.name) == MediaKind.VIDEO }
            val artworkByFile = valid.asSequence().filterNot(MediaEntry::directory).mapNotNull { file ->
                val kind = mediaKind(file.name) ?: return@mapNotNull null
                if (kind == MediaKind.PHOTO || kind !in kinds) return@mapNotNull null
                file.pathSegment to artwork(byName, folder.path, file.name.substringBeforeLast('.'), kind)
            }.toMap()
            val artworkPaths = artworkByFile.values.flatMap { it.values }.map { it.first }.toSet()
            for (entry in valid) {
                currentCoroutineContext().ensureActive()
                val path = folder.path.child(entry.pathSegment)
                if (entry.directory) {
                    if (entry.pathSegment in folder.path.segments && entry.pathSegment.startsWith("~")) {
                        issues.add(ScanIssue(path, ScanProblem.INVALID_LISTING))
                    } else {
                        pending.add(Folder(path, folder.names + entry.name, show))
                    }
                    continue
                }
                val kind = mediaKind(entry.name) ?: continue
                if (kind !in kinds || kind == MediaKind.PHOTO && path in artworkPaths) continue
                val stem = entry.name.substringBeforeLast('.')
                val sidecar = byName[stem.lowercase(Locale.ROOT) + ".nfo"]?.singleOrNull()
                    ?: if (kind == MediaKind.VIDEO && videoCount == 1) byName["movie.nfo"]?.singleOrNull() else null
                val sidecarPath = sidecar?.let { folder.path.child(it.pathSegment) }
                val series = show?.takeIf { kind == MediaKind.VIDEO }
                val localArt = artworkByFile[entry.pathSegment].orEmpty()
                val stamp = entry.stamp()
                val sidecarStamp = sidecar?.stamp()
                val old = previous[path]
                val item = if (mode == ScanMode.INCREMENTAL && old != null &&
                    old.name == entry.name && old.folders == folder.names && old.stamp == stamp &&
                    stamp.reusable() && old.sidecar == sidecarPath && old.sidecarStamp == sidecarStamp &&
                    sidecarStamp?.reusable() != false && old.metadataVersion == METADATA_VERSION &&
                    old.seriesSidecar == series?.location && series?.location?.second?.reusable() != false &&
                    old.artwork == localArt && localArt.values.all { it.second.reusable() }
                ) {
                    old
                } else {
                    observe(path, issues) {
                        val limit = when (kind) {
                            MediaKind.VIDEO -> 64 * 1024
                            MediaKind.MUSIC, MediaKind.PHOTO -> 256 * 1024
                        }
                        val size = entry.size
                        val head = source.prefix(path, minOf(limit.toLong(), size ?: Long.MAX_VALUE))
                        if (size != null && head.size.toLong() != minOf(limit.toLong(), size)) {
                            throw ChangedFile()
                        }
                        val nfo = if (sidecarPath != null && sidecar != null &&
                            (sidecar.size ?: NFO_LIMIT) <= NFO_LIMIT
                        ) {
                            val data = source.prefix(sidecarPath, NFO_LIMIT + 1)
                            if (sidecar.size != null && data.size.toLong() != sidecar.size) throw ChangedFile()
                            data.takeIf { it.size.toLong() <= NFO_LIMIT }
                        } else null
                        val (category, tags) = metadataReader.recognize(kind, stem, folder.names, head, nfo, series?.metadata)
                        val sample = if (head.isEmpty() || size == null) null
                        else sample(head, size)
                        ScanItem(path, entry.name, stamp, category, tags, sidecarPath, sidecarStamp, sample,
                            folders = folder.names, artwork = localArt, metadataVersion = METADATA_VERSION,
                            seriesSidecar = series?.location,
                            hasEmbeddedCover = kind == MediaKind.MUSIC && localArt.isEmpty() &&
                                embeddedFrontCover(head) != null,
                            technical = if (kind == MediaKind.VIDEO) metadataReader.technical(entry.name, head, nfo)
                                else MediaTechnical())
                    }
                }
                if (item != null) items[path] = item
                progress = progress.copy(files = progress.files + 1)
                if (progress.files % 16 == 0) onProgress(progress)
                delay(2)
            }
        }
        var deferred = 0
        val duplicates = mutableListOf<DuplicateFiles>()
        val sampled = items.values.filter { it.sample != null }.groupBy { requireNotNull(it.sample) }
        val otherCandidates = if (issues.isEmpty()) loadCandidates(sampled.keys) else emptyMap()
        progress = progress.copy(duplicateCandidates = sampled.count { (signature, group) ->
            group.size + otherCandidates[signature].orEmpty().size > 1
        })
        if (progress.duplicateCandidates > 0) onProgress(progress)
        for ((sample, group) in sampled) {
            val external = otherCandidates[sample].orEmpty().filter { it.location.source.id != key.id }
            if (group.size + external.size < 2) continue
            val verified = linkedMapOf<String, MutableList<ScanLocation>>()
            for (item in group) {
                val digest = item.contentDigest ?: observe(item.path, issues) { digest(source, item) } ?: continue
                items[item.path] = item.copy(contentDigest = digest)
                verified.getOrPut(digest) { mutableListOf() }.add(ScanLocation(key, item.path))
            }
            for (candidate in external) {
                if (verified.isEmpty()) break
                val digest = candidate.readDigest()
                if (digest == null) deferred++
                else verified[digest]?.add(candidate.location)
            }
            for ((digest, locations) in verified) {
                val distinct = locations.distinct()
                if (distinct.size > 1) duplicates.add(DuplicateFiles(digest, distinct))
            }
            progress = progress.copy(duplicateCandidatesChecked = progress.duplicateCandidatesChecked + 1)
            onProgress(progress)
        }
        onProgress(progress)
        ScanResult(key, baseline?.revision, mode, trigger, progress, items,
            ScanChanges(
                added = items.values.filter { it.path !in previous },
                changed = items.values.filter { item ->
                    previous[item.path]?.let { old ->
                        old.copy(contentDigest = item.contentDigest) != item ||
                            (old.contentDigest != null && item.contentDigest != null &&
                                old.contentDigest != item.contentDigest)
                    } ?: false
                },
                missing = if (issues.isEmpty()) previous.keys.filter { it !in items } else emptyList(),
            ), duplicates, issues, deferred)
    }

    suspend fun compareCandidate(source: MediaSource, item: ScanItem): String? =
        observe(item.path, mutableListOf()) { digest(source, item) }

    private suspend fun digest(source: MediaSource, item: ScanItem): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val expected = item.stamp.size ?: throw ChangedFile()
        if (source.metadata(item.path).stamp() != item.stamp) throw ChangedFile()
        var bytes = 0L
        var sincePause = 0
        source.readRange(item.path, 0, expected).collect { chunk ->
            currentCoroutineContext().ensureActive()
            hash.update(chunk)
            bytes += chunk.size
            sincePause += chunk.size
            if (sincePause >= 256 * 1024) {
                delay(24)
                sincePause = 0
            }
        }
        if (bytes != expected || source.metadata(item.path).stamp() != item.stamp) throw ChangedFile()
        return hash.digest().hex()
    }

    private inline fun <T> observe(path: MediaPath, issues: MutableList<ScanIssue>, action: () -> T): T? =
        try {
            action()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: MediaAccessException) {
            issues.add(ScanIssue(path, ScanProblem.ACCESS, failure.state))
            null
        } catch (_: ChangedFile) {
            issues.add(ScanIssue(path, ScanProblem.CHANGED_DURING_SCAN))
            null
        } catch (_: IOException) {
            issues.add(ScanIssue(path, ScanProblem.IO))
            null
        } catch (_: SecurityException) {
            issues.add(ScanIssue(path, ScanProblem.ACCESS, AccessState.ACCESS_DENIED))
            null
        }

    private data class Folder(val path: MediaPath, val names: List<String>, val series: SeriesSidecar? = null)
    private data class SeriesSidecar(val location: Pair<MediaPath, MediaStamp>, val metadata: NfoMetadata)
    private class ChangedFile : IOException()

    private companion object {
        const val MAX_DEPTH = 96
        const val MAX_ENTRIES = 50_000
        const val NFO_LIMIT = 128L * 1024
        const val METADATA_VERSION = 3
    }
}

private fun artwork(
    byName: Map<String, List<MediaEntry>>,
    folder: MediaPath,
    stem: String,
    kind: MediaKind,
): Map<String, Pair<MediaPath, MediaStamp>> {
    val names = when (kind) {
        MediaKind.VIDEO -> mapOf("POSTER" to listOf("$stem-poster", "poster"),
            "BACKDROP" to listOf("$stem-fanart", "$stem-backdrop", "fanart", "backdrop"))
        MediaKind.MUSIC -> mapOf("COVER" to listOf("$stem-cover", "cover", "folder", "front"))
        MediaKind.PHOTO -> emptyMap()
    }
    return names.flatMap { (role, choices) ->
        choices.flatMap { base ->
            listOf("jpg", "jpeg", "png", "webp").mapNotNull { extension ->
                byName[base.lowercase(Locale.ROOT) + "." + extension]?.singleOrNull()
            }
        }.distinctBy { it.pathSegment }.take(8).mapIndexed { index, image ->
            val name = if (index == 0) role else "$role:$index"
            name to (folder.child(image.pathSegment) to image.stamp())
        }
    }.toMap()
}

private fun MediaEntry.stamp() = MediaStamp(size, modifiedMillis)
private fun MediaStamp.reusable() = size != null && modifiedMillis > 0
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
private fun sample(head: ByteArray, size: Long): String {
    val prefix = head.copyOfRange(0, minOf(head.size, 64 * 1024))
    return size.toString() + ":" + MessageDigest.getInstance("SHA-256").digest(prefix).hex()
}
private suspend fun MediaSource.prefix(path: MediaPath, length: Long): ByteArray {
    if (length == 0L) return ByteArray(0)
    val buffer = ByteArrayOutputStream(length.toInt())
    readRange(path, 0, length).collect { chunk ->
        if (chunk.size.toLong() > length - buffer.size()) throw IOException()
        buffer.write(chunk)
    }
    return buffer.toByteArray()
}
