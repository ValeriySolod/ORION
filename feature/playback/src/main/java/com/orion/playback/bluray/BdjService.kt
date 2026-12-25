package com.orion.playback.bluray

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import androidx.annotation.Keep
import androidx.media3.common.util.UnstableApi
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Hosts libbluray with the bundled JVM in the separate ":bdj" process. The process is started for a
 * BD-J disc menu only and ends as soon as the session closes or the app process goes away: a JVM
 * cannot be unloaded from a process, so ending the process is what returns all of its memory.
 */
@UnstableApi
class BdjService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var session: Session? = null

    override fun onBind(intent: Intent?): IBinder = Session().also { session = it }

    override fun onUnbind(intent: Intent?): Boolean {
        session?.close()
        return false
    }

    /** Ends the process after the current binder reply has been delivered. */
    private fun finish() {
        handler.postDelayed({
            stopSelf()
            Process.killProcess(Process.myPid())
        }, 100)
    }

    private inner class Session : IBdjSession.Stub() {
        private val navigation = DiscNavigation()
        private var overlay: SharedMemory? = null
        private var pixels: ByteBuffer? = null
        private var started = false
        private var closed = false
        private var generation = 0
        private var shownBitmap: Bitmap? = null
        private var argbShown = false
        private val size = IntArray(2)
        private var files: IDiscFiles? = null
        private val death = IBinder.DeathRecipient { close() }

        override fun start(files: IDiscFiles, overlay: SharedMemory): Boolean = synchronized(this) {
            if (started || closed) return false
            started = true
            this.files = files
            runCatching { files.asBinder().linkToDeath(death, 0) }.onFailure { return false }
            this.overlay = overlay
            pixels = runCatching { overlay.mapReadWrite() }.getOrNull() ?: return false
            val paths = runCatching { BdjRuntime.prepare(applicationContext) }.getOrNull() ?: return false
            return navigation.startBdj(RemoteDiscAccess(files), paths)
        }

        override fun read(data: ByteArray): Int {
            var filled = 0
            while (filled + PACKET_UNIT <= data.size) {
                val count = try {
                    navigation.read(data, filled, data.size - filled)
                } catch (_: IOException) {
                    -1
                }
                if (count < 0) return if (filled > 0) filled else -1
                if (count == 0) break
                filled += count
            }
            return filled
        }

        override fun update(pts: Long, ended: Boolean, nowMs: Long, key: Int, sound: Boolean): IntArray = synchronized(this) {
            if (closed) return intArrayOf(generation, 0, 0)
            val bitmap = navigation.updateAt(pts, ended, nowMs, key.takeIf { it >= 0 }, sound)
            val target = pixels ?: return intArrayOf(generation, 0, 0)
            when (val argb = navigation.argb(target, size)) {
                1 -> { generation++; argbShown = true; shownBitmap = null }
                0 -> Unit
                else -> {
                    if (argbShown) {
                        argbShown = false
                        generation++
                    }
                    if (bitmap !== shownBitmap) {
                        shownBitmap = bitmap
                        generation++
                        if (bitmap != null && bitmap.byteCount <= target.capacity()) {
                            target.rewind()
                            bitmap.copyPixelsToBuffer(target)
                        }
                    }
                    val shown = shownBitmap
                    return if (shown == null || shown.byteCount > target.capacity()) intArrayOf(generation, 0, 0)
                    else intArrayOf(generation, shown.width, shown.height)
                }
            }
            return intArrayOf(generation, size[0], size[1])
        }

        override fun advance(): Boolean = navigation.advance()

        override fun close() {
            synchronized(this) {
                if (closed) return
                closed = true
            }
            navigation.close()
            pixels?.let(SharedMemory::unmap)
            overlay?.close()
            runCatching { files?.asBinder()?.unlinkToDeath(death, 0) }
            finish()
        }
    }
}

/** Disc access through the app process; the native adapter calls open and list by name. */
@Keep
internal class RemoteDiscAccess(private val files: IDiscFiles) {
    fun open(path: String): DiscFile? = try {
        val handle = files.open(path)
        if (handle < 0) null else RemoteDiscFile(files, handle, files.size(handle))
    } catch (_: RemoteException) {
        null
    }

    fun list(path: String): Array<String>? = try {
        files.list(path)
    } catch (_: RemoteException) {
        null
    }
}

@Keep
internal class RemoteDiscFile(private val files: IDiscFiles, private val handle: Long, size: Long) : DiscFile(size) {
    override fun read(position: Long, data: ByteArray, count: Int): Int = try {
        if (count == data.size) files.read(handle, position, data)
        else {
            val part = ByteArray(count)
            files.read(handle, position, part).also { if (it > 0) part.copyInto(data, 0, 0, it) }
        }
    } catch (_: RemoteException) {
        -1
    }

    override fun close() {
        try {
            files.close(handle)
        } catch (_: RemoteException) {
        }
    }
}

/** Overlay buffer shared with the BD-J process: one full HD plane as RGBA. */
internal object BdjOverlay {
    const val BYTES = 1920 * 1080 * 4

    fun create(): SharedMemory = SharedMemory.create("orion-bdj-overlay", BYTES)

    fun mapForReading(memory: SharedMemory): ByteBuffer = memory.mapReadOnly()
}

private const val PACKET_UNIT = 6144
