package com.orion.hometheater.playback

import android.content.Context
import android.net.ConnectivityManager
import android.view.Display
import androidx.media3.common.util.UnstableApi
import com.orion.hometheater.sources.CentralStorage
import com.orion.hometheater.sources.DeviceSourceRecords
import com.orion.hometheater.sources.LibraryStore
import com.orion.hometheater.sources.LocalMediaSource
import com.orion.hometheater.sources.LocalSourceStore
import com.orion.hometheater.sources.PlaybackRecords
import com.orion.hometheater.sources.PlaybackSettings
import com.orion.hometheater.sources.PositionUpdate
import com.orion.hometheater.sources.SaveOutcome
import com.orion.hometheater.sources.SharedSourceStore
import com.orion.hometheater.sources.referenceFor
import com.orion.library.PlaybackRequest
import com.orion.network.MediaSource
import com.orion.network.NetworkMediaSources
import com.orion.playback.ContainerKind
import com.orion.playback.MediaAccess
import com.orion.playback.MediaRef
import com.orion.playback.PlaybackPreparer
import com.orion.playback.android.DeviceCapabilityProbe
import com.orion.playback.android.ExternalPlayer
import com.orion.playback.android.ExternalResult
import com.orion.playback.capability.CapabilityResolver
import com.orion.playback.capability.Compatibility
import com.orion.playback.capability.DeviceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One playback attempt: the request, the source token and the session used for position records. */
internal class PlaybackSession(
    val id: String,
    val request: PlaybackRequest,
    val token: String,
    val settings: PlaybackSettings,
    val profile: DeviceProfile,
    val precheck: Compatibility,
    val session: UUID = UUID.randomUUID(),
    val startedAt: Long = System.currentTimeMillis(),
) {
    val ref: MediaRef get() = MediaRef(token, request.location.path, displayName = request.location.name)
}

internal object PlaybackSessions {
    private val sessions = ConcurrentHashMap<String, PlaybackSession>()

    fun put(session: PlaybackSession) {
        sessions[session.id] = session
    }

    fun get(id: String?): PlaybackSession? = id?.let { sessions[it] }

    fun finish(id: String) {
        sessions.remove(id)?.let { finished ->
            if (sessions.values.none { it.token == finished.token }) MediaAccess.revoke(finished.token)
        }
    }
}

@UnstableApi
internal class PlaybackCoordinator private constructor(private val context: Context) {
    private val central = CentralStorage.get(context)
    private val networkStore = SharedSourceStore(context)
    private val localStore = LocalSourceStore(context)
    private val deviceSources = DeviceSourceRecords(central)
    private val network = NetworkMediaSources {
        context.getSystemService(ConnectivityManager::class.java).activeNetwork != null
    }
    val records = PlaybackRecords.get(central)
    val library = LibraryStore.get(context)

    /** Opens the source of a catalog location on this device; credentials stay inside the source. */
    suspend fun openSource(request: PlaybackRequest): MediaSource? = withContext(Dispatchers.IO) {
        val id = request.location.source.id
        networkStore.load().firstOrNull { it.settings.id == id }?.let { return@withContext network.open(it.settings, it.credentials) }
        localStore.load().firstOrNull { deviceSources.id(it) == id }?.let {
            return@withContext LocalMediaSource(context.contentResolver, it.tree)
        }
        null
    }

    suspend fun createSession(request: PlaybackRequest, display: Display?): PlaybackSession? {
        val source = openSource(request) ?: return null
        val settings = records.settings()
        val profile = withContext(Dispatchers.IO) {
            DeviceCapabilityProbe.probe(context, display, request.technical.videoCodec)
        }
        val precheck = CapabilityResolver.resolve(request.technical, containerOf(request.location.name), profile, settings.passthrough)
        val session = PlaybackSession(UUID.randomUUID().toString(), request, MediaAccess.register(source), settings, profile, precheck)
        PlaybackSessions.put(session)
        return session
    }

    /**
     * The file an external player receives. Blu-ray folders are shared through their only clip when the
     * main title has exactly one; multi-clip titles need the built-in player.
     */
    suspend fun externalTarget(session: PlaybackSession): Pair<MediaRef, Long?>? = withContext(Dispatchers.IO) {
        val name = session.request.location.name
        if (PlaybackPreparer.extension(name) == "bdmv") {
            val prepared = runCatching {
                PlaybackPreparer().prepare(session.token, session.request.location.path, session.request.title,
                    displayName = name)
            }.getOrNull() ?: return@withContext null
            val clip = prepared.clips.singleOrNull() ?: return@withContext null
            return@withContext clip.ref to null
        }
        session.ref to session.request.location.size
    }

    /** Records what an external player returned; without a reported position nothing is written. */
    suspend fun recordExternal(session: PlaybackSession, player: ExternalPlayer, result: ExternalResult?): SaveOutcome? {
        if (result == null) return null
        val position = result.positionMs ?: if (result.completed) (result.durationMs ?: 0L) else return null
        val duration = result.durationMs?.takeIf { it > 0 }
        val completed = result.completed || (duration != null && position >= duration * COMPLETION_RATIO)
        return records.savePosition(update(session, position, duration, completed, player.packageName))
    }

    fun update(session: PlaybackSession, positionMs: Long, durationMs: Long?, completed: Boolean, player: String) = PositionUpdate(
        unitId = session.request.unitId,
        workId = session.request.workId,
        versionId = session.request.versionId,
        reference = library.view.value.referenceFor(session.request.unitId),
        positionMs = positionMs,
        durationMs = durationMs,
        completed = completed,
        session = session.session,
        sessionStartedAt = session.startedAt,
        player = player,
    )

    companion object {
        const val COMPLETION_RATIO = 0.95

        fun containerOf(name: String): ContainerKind = when (PlaybackPreparer.extension(name)) {
            "iso" -> ContainerKind.BLURAY_ISO
            "bdmv" -> ContainerKind.BLURAY_FOLDER
            "m2ts", "mts" -> ContainerKind.M2TS
            "ts" -> ContainerKind.TS
            "mkv", "mk3d" -> ContainerKind.MKV
            "webm" -> ContainerKind.WEBM
            "mp4", "m4v" -> ContainerKind.MP4
            "mov" -> ContainerKind.MOV
            "avi" -> ContainerKind.AVI
            else -> ContainerKind.OTHER
        }

        @Volatile private var instance: PlaybackCoordinator? = null

        fun get(context: Context): PlaybackCoordinator = instance ?: synchronized(this) {
            instance ?: PlaybackCoordinator(context.applicationContext).also { instance = it }
        }
    }
}
