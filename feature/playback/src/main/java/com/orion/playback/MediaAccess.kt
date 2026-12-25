package com.orion.playback

import com.orion.network.MediaPath
import com.orion.network.MediaReader
import com.orion.network.MediaSource
import com.orion.playback.bluray.UdfImage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * In-process registry of sources open for playback. Engines and the content provider for external
 * players receive opaque tokens; NAS credentials stay inside the registered [MediaSource].
 */
object MediaAccess {
    private class Entry(val source: MediaSource, val expiresAt: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val images = ConcurrentHashMap<String, UdfImage>()
    private val imageLock = Mutex()

    fun register(source: MediaSource, lifetimeMs: Long = DEFAULT_LIFETIME_MS): String {
        purge()
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(source, System.currentTimeMillis() + lifetimeMs)
        return token
    }

    fun revoke(token: String) {
        entries.remove(token)
        images.keys.removeAll { it.startsWith("$token/") }
    }

    fun source(token: String): MediaSource? {
        val entry = entries[token] ?: return null
        if (entry.expiresAt < System.currentTimeMillis()) {
            revoke(token)
            return null
        }
        return entry.source
    }

    suspend fun open(ref: MediaRef): MediaReader {
        val source = source(ref.token) ?: throw IOException("Playback access expired")
        val inner = ref.inner ?: return source.openReader(ref.path)
        val image = image(ref.token, ref.path)
        return image.open(inner, source.openReader(ref.path))
    }

    suspend fun image(token: String, path: MediaPath): UdfImage {
        val key = "$token/$path"
        images[key]?.let { return it }
        return imageLock.withLock {
            images[key] ?: run {
                val source = source(token) ?: throw IOException("Playback access expired")
                source.openReader(path).use { UdfImage.read(BufferedMediaReader(it, 64 * 1024)) }.also { images[key] = it }
            }
        }
    }

    private fun purge() {
        val now = System.currentTimeMillis()
        entries.filterValues { it.expiresAt < now }.keys.forEach(::revoke)
    }

    const val DEFAULT_LIFETIME_MS = 12L * 60 * 60 * 1000
}

/** Read-ahead buffer for sequential access over network readers; random reads fall through. */
class BufferedMediaReader(private val upstream: MediaReader, bufferSize: Int = 1 shl 20) : MediaReader {
    private val buffer = ByteArray(bufferSize)
    private var bufferStart = -1L
    private var bufferLength = 0

    override val length: Long? get() = upstream.length

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bufferStart < 0 || position < bufferStart || position >= bufferStart + bufferLength) {
            if (length >= this.buffer.size) return upstream.read(position, buffer, offset, length)
            var filled = 0
            while (filled < this.buffer.size) {
                val count = upstream.read(position + filled, this.buffer, filled, this.buffer.size - filled)
                if (count < 0) break
                filled += count
                if (filled >= length) break
            }
            if (filled == 0) return -1
            bufferStart = position
            bufferLength = filled
        }
        val within = (position - bufferStart).toInt()
        val count = minOf(length, bufferLength - within)
        System.arraycopy(this.buffer, within, buffer, offset, count)
        return count
    }

    override fun close() = upstream.close()
}
