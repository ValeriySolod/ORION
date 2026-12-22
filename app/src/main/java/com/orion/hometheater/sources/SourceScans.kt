package com.orion.hometheater.sources

import android.content.Context
import android.net.ConnectivityManager
import com.orion.network.AccessState
import com.orion.network.MediaKind
import com.orion.network.MediaSource
import com.orion.network.NetworkMediaSources
import com.orion.scanner.CompletedScan
import com.orion.scanner.ScanPublication
import com.orion.scanner.ContentKind
import com.orion.scanner.DuplicateCandidate
import com.orion.scanner.LocalMetadataReader
import com.orion.scanner.MediaScanner
import com.orion.scanner.ScanIssue
import com.orion.scanner.ScanLocation
import com.orion.scanner.ScanMode
import com.orion.scanner.ScanProgress
import com.orion.scanner.ScanResult
import com.orion.scanner.ScanSourceKey
import com.orion.scanner.ScanTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.security.MessageDigest
import java.util.UUID

internal sealed interface ScanStatus {
    data object Queued : ScanStatus
    data class Running(val progress: ScanProgress) : ScanStatus
    data class Done(
        val progress: ScanProgress,
        val added: Int,
        val changed: Int,
        val missing: Int,
        val duplicateGroups: Int,
        val deferredDuplicates: Int,
        val categories: Map<ContentKind, Int>,
        val issue: ScanIssue?,
        val issueCount: Int,
        val mode: ScanMode,
        val trigger: ScanTrigger,
    ) : ScanStatus
    data object Cancelled : ScanStatus
    data object Failed : ScanStatus
    data object StorageUnavailable : ScanStatus
    data object CatalogConflict : ScanStatus
}

internal class SourceScans private constructor(private val context: Context) {
    private val networkStore = SharedSourceStore(context)
    private val localStore = LocalSourceStore(context)
    private val network = NetworkMediaSources {
        context.getSystemService(ConnectivityManager::class.java).activeNetwork != null
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val scanLock = Mutex()
    private val central = CentralStorage.get(context)
    private val deviceSources = DeviceSourceRecords(central)
    private val metadata = MetadataLibrary.get(context)
    private val scanner = MediaScanner(LocalMetadataReader(AndroidEmbeddedMetadata()))
    private val active = mutableMapOf<UUID, Job>()
    private val pendingConfirmations = mutableMapOf<UUID, Job>()
    private val states = MutableStateFlow(emptyMap<UUID, ScanStatus>())
    val status = states.asStateFlow()
    val schedules = ScanSchedules(context)

    fun start(id: UUID, networkSource: Boolean, mode: ScanMode, trigger: ScanTrigger): Job? {
        if (active[id]?.isCompleted == false) return null
        pendingConfirmations.remove(id)?.cancel()
        states.value += id to ScanStatus.Queued
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                var enrich: (suspend () -> Unit)? = null
                scanLock.withLock {
                    states.value += id to ScanStatus.Running(ScanProgress())
                    val completed = withContext(Dispatchers.IO) {
                        scan(id, networkSource, mode, trigger) { enrich = it }
                    }
                    if (completed != null) states.value += id to completed
                    else {
                        states.value -= id
                        schedules.remove(id)
                    }
                }
                try {
                    withContext(Dispatchers.IO) { enrich?.invoke() }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                states.value += id to ScanStatus.Failed
            } finally {
                if (active[id] === currentCoroutineContext()[Job]) {
                    if (states.value[id] is ScanStatus.Queued || states.value[id] is ScanStatus.Running) {
                        states.value += id to ScanStatus.Cancelled
                    }
                    active.remove(id)
                }
            }
        }
        active[id] = job
        job.start()
        return job
    }

    fun cancel(id: UUID) {
        val job = active.remove(id) ?: return
        job.cancel()
        states.value += id to ScanStatus.Cancelled
    }

    fun invalidate(id: UUID, removed: Boolean) {
        cancel(id)
        pendingConfirmations.remove(id)?.cancel()
        states.value -= id
        if (removed) schedules.remove(id)
    }

    private suspend fun scan(
        id: UUID,
        networkSource: Boolean,
        mode: ScanMode,
        trigger: ScanTrigger,
        afterPublication: (suspend () -> Unit) -> Unit,
    ): ScanStatus? {
        val source = findSource(id, networkSource) ?: return null
        val repository = try {
            central.withRepository { it }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            return ScanStatus.StorageUnavailable
        }
        val networkRevision = if (networkSource) {
            try {
                val connection = networkStore.load().firstOrNull { it.settings.id == id } ?: return null
                if (toSource(connection).key != source.key) return ScanStatus.CatalogConflict
                networkStore.register(connection)
                val registered = networkStore.load().firstOrNull { it.settings.id == id }
                    ?: return ScanStatus.CatalogConflict
                if (toSource(registered).key != source.key) return ScanStatus.CatalogConflict
                registered.sharedRevision ?: return ScanStatus.StorageUnavailable
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                return ScanStatus.StorageUnavailable
            }
        } else null
        val catalog = NasScanCatalog(central, repository, source.localDescriptor, networkRevision)
        val last = try {
            catalog.baseline(source.key)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            return ScanStatus.StorageUnavailable
        }
        val result = scanner.scan(source.key, source.media, source.kinds, mode, trigger, last,
            rootLabel = source.label,
            excludeOrionStorage = true,
            loadCandidates = { samples -> candidates(source, samples) },
            onProgress = { progress ->
                withContext(Dispatchers.Main.immediate) { states.value += id to ScanStatus.Running(progress) }
            })
        currentCoroutineContext().ensureActive()
        val current = findSource(id, networkSource)
        if (current?.key != source.key) throw CancellationException()
        val completed = CompletedScan.from(result, UUID.randomUUID()) ?: return summary(result)
        val publication = try {
            catalog.publish(completed)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            withContext(Dispatchers.Main.immediate) {
                pendingConfirmations[id] = scope.launch {
                    try {
                        val binding = central.connection.value
                        repeat(12) {
                            delay(15_000)
                            if (central.connection.value !== binding) return@launch
                            try {
                                if (repository.hasCommitted(completed.operationId)) {
                                    states.value += id to summary(result)
                                    withContext(Dispatchers.IO) { metadata.refreshSource(repository, source.key, source.media) }
                                }
                                return@launch
                            } catch (failure: CancellationException) {
                                throw failure
                            } catch (_: Exception) {
                            }
                        }
                    } finally {
                        if (pendingConfirmations[id] === currentCoroutineContext()[Job]) {
                            pendingConfirmations.remove(id)
                        }
                    }
                }
            }
            return ScanStatus.StorageUnavailable
        }
        return when (publication) {
            ScanPublication.APPLIED -> {
                afterPublication { metadata.refreshSource(repository, source.key, source.media) }
                summary(result)
            }
            ScanPublication.STALE_BASELINE -> ScanStatus.CatalogConflict
            ScanPublication.UNAVAILABLE -> ScanStatus.StorageUnavailable
        }
    }

    private suspend fun candidates(
        current: ScannerSource,
        samples: Set<String>,
    ): Map<String, List<DuplicateCandidate>> {
        if (samples.isEmpty()) return emptyMap()
        val sources = availableConnections { localStore.load().map(::toSource) } +
            availableConnections { networkStore.load().map(::toSource) }
        val candidates = linkedMapOf<String, MutableList<DuplicateCandidate>>()
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            if (source.key.id == current.key.id) continue
            var available: Boolean? = null
            for (item in NasScanCatalog.baseline(central.index.value, source.key)?.items?.values.orEmpty()) {
                val sample = item.sample ?: continue
                if (sample !in samples) continue
                val candidate = DuplicateCandidate(ScanLocation(source.key, item.path)) {
                    val readable = available ?: (source.media.availability() == AccessState.AVAILABLE)
                        .also { available = it }
                    if (readable) scanner.compareCandidate(source.media, item) else null
                }
                candidates.getOrPut(sample) { mutableListOf() }.add(candidate)
            }
        }
        return candidates
    }

    private suspend fun findSource(id: UUID, networkSource: Boolean): ScannerSource? =
        if (networkSource) networkStore.load().firstOrNull { it.settings.id == id }?.let(::toSource)
        else localStore.load().firstOrNull { it.id == id }?.let(::toSource)

    private inline fun availableConnections(load: () -> List<ScannerSource>): List<ScannerSource> =
        try {
            load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }

    private fun toSource(source: LocalSource) = ScannerSource(
        key(deviceSources.id(source), source.kinds, "local", source.tree.toString()),
        source.kinds,
        source.name,
        LocalMediaSource(context.contentResolver, source.tree),
        deviceSources.describe(source),
    )

    private fun toSource(source: SavedSource) = with(source.settings) {
        ScannerSource(
            key(id, kinds, protocol.name, host, share, folder.toString()),
            kinds,
            folder.segments.lastOrNull() ?: name,
            network.open(this, source.credentials),
        )
    }

    private fun key(id: UUID, kinds: Set<MediaKind>, vararg selection: String): ScanSourceKey {
        val encoded = JSONArray(selection.toList() + kinds.sorted().map { it.name }).toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(Charsets.UTF_8))
        return ScanSourceKey(id, digest.joinToString("") { "%02x".format(it) })
    }

    private fun summary(result: ScanResult) = ScanStatus.Done(
        result.progress, result.changes.added.size, result.changes.changed.size, result.changes.missing.size,
        result.duplicates.size, result.deferredDuplicates, result.items.values.groupingBy { it.kind }.eachCount(),
        result.issues.firstOrNull(), result.issues.size, result.mode, result.trigger,
    )

    private data class ScannerSource(
        val key: ScanSourceKey,
        val kinds: Set<MediaKind>,
        val label: String,
        val media: MediaSource,
        val localDescriptor: String? = null,
    )

    companion object {
        @Volatile private var instance: SourceScans? = null

        fun get(context: Context): SourceScans = instance ?: synchronized(this) {
            instance ?: SourceScans(context.applicationContext).also { instance = it }
        }
    }
}
