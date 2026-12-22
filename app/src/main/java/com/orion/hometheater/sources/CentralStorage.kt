package com.orion.hometheater.sources

import android.content.Context
import android.provider.Settings
import com.orion.network.NasFiles
import com.orion.storage.NasRepository
import com.orion.storage.Record
import com.orion.storage.RecordKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal enum class StorageStatus { UNCONFIGURED, CONNECTING, READ_WRITE, READ_ONLY, UNAVAILABLE }

internal class CentralStorage private constructor(context: Context) {
    private val store = SourceStore(context, "central-storage")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var repository: NasRepository? = null
    private var loaded = false
    private var nextWriteProbe = 0L
    private val connectionState = MutableStateFlow<SavedSource?>(null)
    private val statusState = MutableStateFlow(StorageStatus.CONNECTING)
    private val indexState = MutableStateFlow(emptyMap<RecordKey, Record>())
    val connection = connectionState.asStateFlow()
    val status = statusState.asStateFlow()
    val index = indexState.asStateFlow()

    val deviceId = UUID.nameUUIDFromBytes(
        ("ORION:" + requireNotNull(Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)))
            .toByteArray(Charsets.UTF_8),
    )

    init {
        scope.launch {
            while (true) {
                lock.withLock {
                    try {
                        load()
                        val current = repository
                        if (current != null) {
                            indexState.value = current.snapshot()
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (statusState.value != StorageStatus.READ_WRITE || now >= nextWriteProbe) {
                                nextWriteProbe = now + 120_000
                                statusState.value = if (canWrite(current)) StorageStatus.READ_WRITE
                                else StorageStatus.READ_ONLY
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        statusState.value = StorageStatus.UNAVAILABLE
                    }
                }
                delay(15_000)
            }
        }
    }

    suspend fun configure(source: SavedSource, create: Boolean) = lock.withLock {
        val candidate = open(source)
        val id = candidate.connect(create)
        val snapshot = candidate.snapshot()
        val writable = canWrite(candidate)
        val binding = SavedSource(source.settings.copy(id = id), source.credentials)
        store.replace(binding)
        repository = candidate
        loaded = true
        indexState.value = snapshot
        connectionState.value = binding
        nextWriteProbe = android.os.SystemClock.elapsedRealtime() + 120_000
        statusState.value = if (writable) StorageStatus.READ_WRITE else StorageStatus.READ_ONLY
    }

    suspend fun <T> withRepository(block: suspend (NasRepository) -> T): T = lock.withLock {
        load()
        block(repository ?: throw IllegalStateException())
    }

    suspend fun <T> writeTo(expected: NasRepository, block: suspend (NasRepository) -> T): T = lock.withLock {
        if (repository !== expected || statusState.value != StorageStatus.READ_WRITE) throw IllegalStateException()
        try {
            val result = block(expected)
            try {
                indexState.value = expected.snapshot()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                statusState.value = StorageStatus.UNAVAILABLE
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            statusState.value = StorageStatus.UNAVAILABLE
            throw failure
        }
    }

    private suspend fun load() {
        if (loaded) return
        val saved = store.load().singleOrNull()
        connectionState.value = saved
        if (saved == null) {
            statusState.value = StorageStatus.UNCONFIGURED
        } else {
            val candidate = open(saved)
            candidate.connect(false, saved.settings.id)
            repository = candidate
        }
        loaded = true
    }

    private fun open(saved: SavedSource) = NasRepository(NasFiles(saved.settings, saved.credentials))

    private suspend fun canWrite(repository: NasRepository): Boolean = try {
        repository.writable()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    companion object {
        @Volatile private var instance: CentralStorage? = null

        fun get(context: Context): CentralStorage = instance ?: synchronized(this) {
            instance ?: CentralStorage(context.applicationContext).also { instance = it }
        }
    }
}
