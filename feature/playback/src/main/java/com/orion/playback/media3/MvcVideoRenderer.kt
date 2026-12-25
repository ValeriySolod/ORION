package com.orion.playback.media3

import android.os.Handler
import android.view.Surface
import androidx.annotation.Keep
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.orion.playback.StereoOutput
import java.nio.ByteBuffer

/** Stereo output chosen for one playback; read on the playback thread. */
internal class StereoControl {
    @Volatile var output = StereoOutput.MONO
    @Volatile var baseViewRight = false
}

/**
 * Software MVC renderer for access units built by [PairedVideoExtractor]: base view followed by the
 * dependent view. Android exposes no standard MVC hardware decoder, so both views are decoded by
 * edge264 and composed into one frame (side by side or top and bottom) for a TV in the matching 3D mode.
 * The reported video size stays that of one view so the picture keeps its aspect ratio.
 */
@UnstableApi
internal class MvcVideoRenderer(
    joiningTimeMs: Long,
    handler: Handler,
    listener: VideoRendererEventListener,
    private val stereo: StereoControl,
) : DecoderVideoRenderer(joiningTimeMs, handler, listener, 50) {
    private var decoder: MvcDecoder? = null

    override fun getName() = "ORION edge264 MVC"

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        when {
            format.sampleMimeType != MvcNative.MIME_TYPE -> C.FORMAT_UNSUPPORTED_TYPE
            format.drmInitData != null -> C.FORMAT_UNSUPPORTED_DRM
            !MvcNative.available -> C.FORMAT_UNSUPPORTED_SUBTYPE
            format.width > 1920 || format.height > 1088 -> C.FORMAT_EXCEEDS_CAPABILITIES
            else -> C.FORMAT_HANDLED
        },
    )

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> =
        MvcDecoder().also { decoder = it }

    override fun setDecoderOutputMode(outputMode: Int) {
        decoder?.mode = outputMode
    }

    override fun renderOutputBufferToSurface(buffer: VideoDecoderOutputBuffer, surface: Surface) {
        try {
            val drawn = decoder?.draw(buffer, surface, stereo.output.ordinal, stereo.baseViewRight) == true
            if (!drawn) throw DecoderException("MVC surface output failed")
        } finally {
            buffer.release()
        }
    }
}

@UnstableApi
private class MvcDecoder : Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {
    private val input = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    private val info = LongArray(4)
    private var context = MvcNative.open(0)
    private var queued = false
    private var draining = false
    private var outputStartUs = Long.MIN_VALUE
    private val spare = ArrayDeque<VideoDecoderOutputBuffer>()
    var mode = C.VIDEO_OUTPUT_MODE_NONE

    init {
        if (context == 0L) throw DecoderException("edge264 could not start")
    }

    override fun getName() = "edge264 MVC"

    override fun setOutputStartTimeUs(outputStartTimeUs: Long) {
        outputStartUs = outputStartTimeUs
    }

    override fun dequeueInputBuffer(): DecoderInputBuffer? = if (queued || draining) null else input.also { it.clear() }

    override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) {
        if (inputBuffer.isEndOfStream) {
            MvcNative.endOfStream(context)
            draining = true
            queued = true
            return
        }
        val data = inputBuffer.data ?: return
        if (!data.hasRemaining()) return
        if (MvcNative.decode(context, data, data.position(), data.remaining(), inputBuffer.timeUs) < 0) {
            throw DecoderException("edge264 rejected an MVC access unit")
        }
        queued = true
    }

    override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? {
        if (!queued) return null
        while (true) {
            val picture = MvcNative.receive(context, info)
            if (picture == 0L) {
                queued = false
                return if (draining) output().also { it.addFlag(C.BUFFER_FLAG_END_OF_STREAM) } else null
            }
            if (info[0] < outputStartUs) {
                MvcNative.release(context, picture)
                continue
            }
            return output().also {
                it.init(info[0], mode, null)
                it.initForPrivateFrame(info[1].toInt(), info[2].toInt())
                it.decoderPrivate = picture
            }
        }
    }

    private fun output(): VideoDecoderOutputBuffer = (spare.removeFirstOrNull() ?: VideoDecoderOutputBuffer { buffer ->
        if (buffer.decoderPrivate != 0L && context != 0L) MvcNative.release(context, buffer.decoderPrivate)
        buffer.decoderPrivate = 0
        if (spare.size < 4) spare.addLast(buffer)
    }).also { it.clear() }

    fun draw(buffer: VideoDecoderOutputBuffer, surface: Surface, layout: Int, swap: Boolean) =
        MvcNative.draw(context, buffer.decoderPrivate, surface, layout, swap)

    override fun flush() {
        MvcNative.flush(context)
        queued = false
        draining = false
    }

    override fun release() {
        MvcNative.close(context)
        context = 0
        spare.clear()
    }
}

@Keep
internal object MvcNative {
    /** Sample type of combined base and dependent MVC access units. */
    const val MIME_TYPE = "video/x-orion-mvc"

    val available by lazy {
        try {
            System.loadLibrary("orion_mvc")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic external fun open(threads: Int): Long
    @JvmStatic external fun decode(context: Long, data: ByteBuffer, position: Int, size: Int, timeUs: Long): Int
    @JvmStatic external fun endOfStream(context: Long)
    @JvmStatic external fun receive(context: Long, info: LongArray): Long
    @JvmStatic external fun draw(context: Long, picture: Long, surface: Surface, layout: Int, swapViews: Boolean): Boolean
    @JvmStatic external fun release(context: Long, picture: Long)
    @JvmStatic external fun flush(context: Long)
    @JvmStatic external fun close(context: Long)
}
