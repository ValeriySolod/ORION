package com.orion.playback.bluray

import androidx.annotation.Keep
import com.orion.network.MediaEntry
import com.orion.network.MediaPath
import com.orion.network.MediaReader
import com.orion.playback.BlurayLocation
import com.orion.playback.MediaAccess
import com.orion.playback.MediaRef
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.Locale

@Keep
internal object Libbluray {
    val available by lazy {
        try {
            System.loadLibrary("orion_bluray")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun inspect(location: BlurayLocation, image: UdfImage?, playlist: String?): DiscMetadata? {
        if (!available) return null
        val access = DiscAccess(location.token, location.path, image, location.bdmvAtRoot)
        val result = discMetadata(access, playlist?.toIntOrNull() ?: -1) ?: return null
        return DiscMetadata(
            result[0].takeIf { it in 0..99_999 }?.let { String.format(Locale.ROOT, "%05d", it) },
            result[1] != 0, result[2] != 0, result[3] != 0, result.drop(4),
        )
    }

    /** Loads libraries of the BD-J runtime by absolute path, in the given order, without JNI_OnLoad. */
    fun preload(paths: Array<String>): Boolean = available && preloadNative(paths)

    @JvmStatic
    private external fun discMetadata(access: DiscAccess, playlist: Int): IntArray?

    @JvmStatic
    private external fun preloadNative(paths: Array<String>): Boolean
}

internal data class DiscMetadata(
    val playlist: String?,
    val hdmv: Boolean,
    val bdj: Boolean,
    val mvcBaseViewRight: Boolean,
    val dolbyVisionEnhancementPids: List<Int>,
)

@Keep
internal class DiscAccess(
    private val token: String,
    private val disc: MediaPath,
    private val image: UdfImage?,
    private val bdmvAtRoot: Boolean,
) {
    private val folders = mutableMapOf<MediaPath, List<MediaEntry>>()

    fun open(relativePath: String): DiscFile? {
        return try {
            val relative = path(relativePath)
            val media = if (image != null) {
                if (image.file(relative) == null) return null
                MediaRef(token, disc, relative)
            } else {
                MediaRef(token, runBlocking { networkPath(relative) } ?: return null)
            }
            val reader = runBlocking { MediaAccess.open(media) }
            val length = reader.length
            if (length == null) {
                reader.close()
                null
            } else ReaderDiscFile(reader, length)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun list(relativePath: String): Array<String>? = try {
        val relative = path(relativePath)
        if (bdmvAtRoot && relative.segments.isEmpty()) arrayOf("BDMV")
        else if (image != null) image.list(relative).toTypedArray()
        else runBlocking { networkPath(relative)?.let { entries(it).map(MediaEntry::name).toTypedArray() } }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private suspend fun networkPath(relative: MediaPath): MediaPath? {
        var current = disc
        val segments = if (bdmvAtRoot) {
            if (!"BDMV".equals(relative.segments.firstOrNull(), ignoreCase = true)) return null
            relative.segments.drop(1)
        } else relative.segments
        for (segment in segments) {
            val candidates = entries(current)
            val match = candidates.firstOrNull { it.name == segment }
                ?: candidates.singleOrNull { it.name.equals(segment, ignoreCase = true) }
                ?: return null
            current = current.child(match.pathSegment)
        }
        return current
    }

    private suspend fun entries(folder: MediaPath): List<MediaEntry> = folders[folder]
        ?: (MediaAccess.source(token)?.list(folder) ?: throw IOException("Disc access expired"))
            .also { if (folders.size < 32) folders[folder] = it }

    private fun path(value: String): MediaPath = MediaPath(if (value.isEmpty()) emptyList() else value.split('/'))
}

/** A disc file as libbluray reads it; the native adapter calls these methods by name. */
@Keep
internal abstract class DiscFile(val size: Long) {
    abstract fun read(position: Long, data: ByteArray, count: Int): Int
    abstract fun close()
}

@Keep
internal class ReaderDiscFile(private val reader: MediaReader, size: Long) : DiscFile(size) {
    override fun read(position: Long, data: ByteArray, count: Int): Int = try {
        reader.read(position, data, 0, count).coerceAtLeast(0)
    } catch (_: IOException) {
        -1
    }

    override fun close() {
        try {
            reader.close()
        } catch (_: IOException) {
        }
    }
}
