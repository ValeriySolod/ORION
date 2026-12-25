package com.orion.playback.media3

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.orion.network.AccessState
import com.orion.network.MediaAccessException
import com.orion.network.MediaPath
import com.orion.network.MediaReader
import com.orion.playback.BufferedMediaReader
import com.orion.playback.MediaAccess
import com.orion.playback.MediaRef
import com.orion.playback.Transport
import kotlinx.coroutines.runBlocking
import java.io.IOException

/** orion://<token>/<path…>?iso=<inner path>&t=m2ts — carries no credentials. */
object MediaRefUri {
    const val SCHEME = "orion"

    fun build(ref: MediaRef, transport: Transport = Transport.PLAIN): Uri = Uri.Builder().scheme(SCHEME).authority(ref.token)
        .apply {
            ref.path.segments.forEach { appendPath(it) }
            ref.inner?.let { appendQueryParameter("iso", it.segments.joinToString("/")) }
            if (transport == Transport.M2TS) appendQueryParameter("t", "m2ts")
        }.build()

    fun parse(uri: Uri): Pair<MediaRef, Transport> {
        require(uri.scheme == SCHEME)
        val token = requireNotNull(uri.authority)
        val inner = uri.getQueryParameter("iso")?.split('/')?.filter(String::isNotEmpty)?.let(::MediaPath)
        val transport = if (uri.getQueryParameter("t") == "m2ts") Transport.M2TS else Transport.PLAIN
        return MediaRef(token, MediaPath(uri.pathSegments), inner) to transport
    }
}

/**
 * Reads ORION media through [MediaAccess]. M2TS files (192-byte packets) are presented as plain
 * 188-byte transport streams, so the standard TS extractor and its seeking apply.
 */
@UnstableApi
class OrionDataSource : BaseDataSource(/* isNetwork= */ true) {
    private var uri: Uri? = null
    private var reader: MediaReader? = null
    private var transport = Transport.PLAIN
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    class Factory : DataSource.Factory {
        override fun createDataSource(): DataSource = OrionDataSource()
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val (ref, framing) = try {
            MediaRefUri.parse(dataSpec.uri)
        } catch (failure: IllegalArgumentException) {
            throw DataSourceException(failure, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        }
        transport = framing
        val raw = try {
            runBlocking { MediaAccess.open(ref) }
        } catch (failure: MediaAccessException) {
            throw DataSourceException(failure, errorCode(failure.state))
        } catch (failure: IOException) {
            throw DataSourceException(failure, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        val buffered = BufferedMediaReader(raw)
        val physical = buffered.length
        val total = physical?.let { if (transport == Transport.M2TS) it / M2TS_PACKET * TS_PACKET else it }
        if (total != null && dataSpec.position > total) {
            val failure = DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            try {
                buffered.close()
            } catch (closeFailure: IOException) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
        reader = buffered
        position = dataSpec.position
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            total != null -> total - position
            else -> Long.MAX_VALUE
        }
        this.opened = true
        transferStarted(dataSpec)
        return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length
        else total?.let { it - dataSpec.position } ?: C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val source = reader ?: throw IOException("Not opened")
        val wanted = minOf(length.toLong(), remaining).toInt()
        val count = try {
            if (transport == Transport.PLAIN) source.read(position, buffer, offset, wanted)
            else readM2ts(source, buffer, offset, wanted)
        } catch (failure: MediaAccessException) {
            throw DataSourceException(failure, errorCode(failure.state))
        }
        if (count < 0) return C.RESULT_END_OF_INPUT
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    /** Copies TS packets, dropping the 4-byte TP_extra_header of each M2TS packet. */
    private fun readM2ts(source: MediaReader, buffer: ByteArray, offset: Int, length: Int): Int {
        var filled = 0
        var virtual = position
        while (filled < length) {
            val packet = virtual / TS_PACKET
            val within = (virtual % TS_PACKET).toInt()
            val physical = packet * M2TS_PACKET + 4 + within
            val chunk = minOf(length - filled, TS_PACKET - within)
            val count = source.read(physical, buffer, offset + filled, chunk)
            if (count <= 0) break
            filled += count
            virtual += count
        }
        return if (filled == 0) -1 else filled
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try {
            reader?.close()
        } catch (_: IOException) {
        } finally {
            reader = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private fun errorCode(state: AccessState) = when (state) {
        AccessState.NETWORK_UNAVAILABLE, AccessState.CONNECTION_FAILED -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        AccessState.TIMEOUT -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        AccessState.ACCESS_DENIED -> PlaybackException.ERROR_CODE_IO_NO_PERMISSION
        AccessState.FOLDER_UNAVAILABLE -> PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
        AccessState.AVAILABLE -> PlaybackException.ERROR_CODE_IO_UNSPECIFIED
    }

    private companion object {
        const val TS_PACKET = 188
        const val M2TS_PACKET = 192
    }
}
