package com.orion.playback.bluray

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.IBinder
import android.os.RemoteException
import android.os.SharedMemory
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import com.orion.playback.ContainerKind
import com.orion.playback.MediaAccess
import com.orion.playback.PreparedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.coroutines.resume

/**
 * App-process side of a BD-J session. Transport packets and graphics come from [BdjService]; the disc
 * is read here through [DiscFilesServer] so that no NAS access leaves the app process.
 */
@UnstableApi
internal class RemoteDiscNavigation private constructor(
    private val context: Context,
    private val connection: ServiceConnection,
    private val session: IBdjSession,
    private val files: DiscFilesServer,
    private val memory: SharedMemory,
    private val pixels: ByteBuffer,
) : DiscSession {
    @Volatile override var timestampAdjuster = TimestampAdjuster(0)
        private set

    private val chunk = ByteArray(96 * 1024)
    private var chunkPosition = 0
    private var chunkLimit = 0
    private var ended = false
    private val bitmaps = arrayOfNulls<Bitmap>(2)
    private var next = 0
    private var generation = -1
    private var visible: Bitmap? = null
    private var closed = false

    @Synchronized
    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (closed || ended) return -1
        if (chunkPosition == chunkLimit) {
            val count = remote { session.read(chunk) }
            if (count < 0) {
                ended = true
                return -1
            }
            chunkPosition = 0
            chunkLimit = count
            if (count == 0) return 0
        }
        val count = minOf(length, chunkLimit - chunkPosition)
        chunk.copyInto(target, offset, chunkPosition, chunkPosition + count)
        chunkPosition += count
        return count
    }

    override fun update(positionMs: Long, playbackEnded: Boolean, nowMs: Long, key: Int?, soundEnabled: Boolean): Bitmap? {
        val state = remote { session.update(DiscNavigation.pts(timestampAdjuster, positionMs), playbackEnded, nowMs, key ?: -1, soundEnabled) }
        if (state.size < 3 || state[0] == generation) return visible
        generation = state[0]
        val width = state[1]
        val height = state[2]
        visible = if (width <= 0 || height <= 0 || width.toLong() * height * 4 > BdjOverlay.BYTES) null else {
            val bitmap = bitmaps[next]?.takeIf { it.width == width && it.height == height }
                ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmaps[next] = it }
            pixels.rewind()
            bitmap.copyPixelsFromBuffer(pixels)
            next = 1 - next
            bitmap
        }
        return visible
    }

    @Synchronized
    override fun advance(): Boolean {
        if (!remote { session.advance() }) return false
        ended = false
        chunkPosition = 0
        chunkLimit = 0
        timestampAdjuster = TimestampAdjuster(0)
        return true
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        try {
            session.close()
        } catch (_: RemoteException) {
        }
        runCatching { context.unbindService(connection) }
        files.closeAll()
        SharedMemory.unmap(pixels)
        memory.close()
        bitmaps.fill(null)
        visible = null
    }

    private inline fun <T> remote(block: () -> T): T = try {
        block()
    } catch (failure: RemoteException) {
        throw IOException("BD-J process ended", failure)
    } catch (failure: RuntimeException) {
        throw IOException("BD-J process failed", failure)
    }

    companion object {
        private const val START_TIMEOUT_MS = 15_000L

        /** Starts the BD-J process for the disc of [media]; null when BD-J cannot run. */
        suspend fun open(context: Context, media: PreparedMedia): RemoteDiscNavigation? {
            val location = media.menuLocation ?: return null
            if (!BdjRuntime.packaged(context)) return null
            val app = context.applicationContext
            val image = if (media.container == ContainerKind.BLURAY_ISO) {
                withContext(Dispatchers.IO) { MediaAccess.image(location.token, location.path) }
            } else null
            val files = DiscFilesServer(DiscAccess(location.token, location.path, image, location.bdmvAtRoot))
            var connection: ServiceConnection? = null
            val binder = withTimeoutOrNull(START_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val callback = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, service: IBinder) {
                            if (continuation.isActive) continuation.resume(service)
                        }

                        override fun onServiceDisconnected(name: ComponentName?) = Unit
                    }
                    connection = callback
                    if (!app.bindService(Intent(app, BdjService::class.java), callback, Context.BIND_AUTO_CREATE)) {
                        continuation.resume(null)
                    }
                }
            }
            val bound = connection
            if (binder == null) {
                bound?.let { runCatching { app.unbindService(it) } }
                return null
            }
            val session = IBdjSession.Stub.asInterface(binder)
            val memory = BdjOverlay.create()
            val started = withContext(Dispatchers.IO) {
                try {
                    session.start(files, memory)
                } catch (_: RemoteException) {
                    false
                }
            }
            if (!started) {
                runCatching { session.close() }
                runCatching { app.unbindService(bound!!) }
                files.closeAll()
                memory.close()
                return null
            }
            return RemoteDiscNavigation(app, bound!!, session, files, memory, BdjOverlay.mapForReading(memory))
        }
    }
}

/** Serves disc files of one menu session to the BD-J process. */
internal class DiscFilesServer(private val access: DiscAccess) : IDiscFiles.Stub() {
    private val open = HashMap<Long, DiscFile>()
    private var nextHandle = 1L

    override fun open(path: String): Long {
        val file = synchronized(access) { access.open(path) } ?: return -1
        synchronized(open) {
            if (open.size >= MAX_OPEN) {
                file.close()
                return -1
            }
            val handle = nextHandle++
            open[handle] = file
            return handle
        }
    }

    override fun size(handle: Long): Long = synchronized(open) { open[handle]?.size ?: -1 }

    override fun read(handle: Long, position: Long, data: ByteArray): Int {
        val file = synchronized(open) { open[handle] } ?: return -1
        return file.read(position, data, data.size)
    }

    override fun close(handle: Long) {
        synchronized(open) { open.remove(handle) }?.close()
    }

    override fun list(path: String): Array<String>? = synchronized(access) { access.list(path) }

    fun closeAll() {
        val files = synchronized(open) { open.values.toList().also { open.clear() } }
        files.forEach(DiscFile::close)
    }

    private companion object {
        const val MAX_OPEN = 64
    }
}
