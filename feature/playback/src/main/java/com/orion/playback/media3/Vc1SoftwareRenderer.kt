package com.orion.playback.media3

import android.os.Handler
import android.view.Surface
import androidx.annotation.Keep
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer

@UnstableApi
internal class Vc1SoftwareRenderer(
    joiningTimeMs: Long,
    handler: Handler,
    listener: VideoRendererEventListener,
) : DecoderVideoRenderer(joiningTimeMs, handler, listener, 50) {
    private var decoder: Vc1Decoder? = null

    override fun getName() = "ORION FFmpeg VC-1"

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        when {
            format.sampleMimeType != MimeTypes.VIDEO_VC1 -> C.FORMAT_UNSUPPORTED_TYPE
            format.drmInitData != null -> C.FORMAT_UNSUPPORTED_DRM
            !Vc1Native.available -> C.FORMAT_UNSUPPORTED_SUBTYPE
            format.width > 4096 || format.height > 2304 -> C.FORMAT_EXCEEDS_CAPABILITIES
            else -> C.FORMAT_HANDLED
        },
    )

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?,
    ): Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> =
        Vc1Decoder(format).also { decoder = it }

    override fun setDecoderOutputMode(outputMode: Int) {
        decoder?.mode = outputMode
    }

    override fun renderOutputBufferToSurface(buffer: VideoDecoderOutputBuffer, surface: Surface) {
        try {
            if (decoder?.draw(buffer, surface) != true) throw DecoderException("VC-1 surface output failed")
        } finally {
            buffer.release()
        }
    }
}

@UnstableApi
private class Vc1Decoder(format: Format) : Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {
    private val input = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    private val frameInfo = LongArray(3)
    private var context = Vc1Native.open(format.initializationData.fold(ByteArray(0)) { data, next -> data + next })
    private var queued = false
    private var draining = false
    private var outputStartUs = Long.MIN_VALUE
    private var lastInputTimeUs = 0L
    private var availableOutput: VideoDecoderOutputBuffer? = null
    var mode = C.VIDEO_OUTPUT_MODE_NONE

    init {
        if (context == 0L) throw DecoderException("FFmpeg could not initialize the VC-1 decoder")
    }

    override fun getName() = "FFmpeg VC-1"

    override fun setOutputStartTimeUs(outputStartTimeUs: Long) {
        outputStartUs = outputStartTimeUs
    }

    override fun dequeueInputBuffer(): DecoderInputBuffer? =
        if (queued || draining) null else input.also { it.clear() }

    override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) {
        val end = inputBuffer.isEndOfStream
        val data = inputBuffer.data
        if (!end && (data == null || !data.hasRemaining())) return
        if (Vc1Native.send(context, if (end) null else data, data?.position() ?: 0, data?.remaining() ?: 0,
                inputBuffer.timeUs, end) < 0
        ) throw DecoderException("FFmpeg could not read a VC-1 access unit")
        queued = true
        draining = end
        if (!end) lastInputTimeUs = inputBuffer.timeUs
    }

    override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? {
        if (!queued) return null
        val frame = Vc1Native.receive(context, frameInfo)
        if (frame < 0L) throw DecoderException("FFmpeg could not decode a VC-1 frame")
        if (frame == 0L) {
            queued = false
            if (!draining) return null
            return output().also { it.addFlag(C.BUFFER_FLAG_END_OF_STREAM) }
        }
        val timeUs = if (frameInfo[0] == Long.MIN_VALUE) lastInputTimeUs else frameInfo[0]
        if (timeUs < outputStartUs) {
            Vc1Native.freeFrame(frame)
            return null
        }
        return output().also {
            it.init(timeUs, mode, null)
            it.initForPrivateFrame(frameInfo[1].toInt(), frameInfo[2].toInt())
            it.decoderPrivate = frame
        }
    }

    private fun output(): VideoDecoderOutputBuffer =
        (availableOutput?.also { availableOutput = null } ?: VideoDecoderOutputBuffer { buffer ->
            if (buffer.decoderPrivate != 0L) Vc1Native.freeFrame(buffer.decoderPrivate)
            buffer.decoderPrivate = 0
            availableOutput = buffer
        }).also { it.clear() }

    fun draw(buffer: VideoDecoderOutputBuffer, surface: Surface) =
        Vc1Native.draw(context, buffer.decoderPrivate, surface)

    override fun flush() {
        Vc1Native.flush(context)
        queued = false
        draining = false
    }

    override fun release() {
        Vc1Native.close(context)
        context = 0
        availableOutput = null
    }
}

@Keep
internal object Vc1Native {
    val available by lazy {
        try {
            System.loadLibrary("ffmpegJNI")
            supported()
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic private external fun supported(): Boolean
    @JvmStatic external fun open(extra: ByteArray): Long
    @JvmStatic external fun send(context: Long, data: ByteBuffer?, position: Int, size: Int, timeUs: Long, end: Boolean): Int
    @JvmStatic external fun receive(context: Long, frameInfo: LongArray): Long
    @JvmStatic external fun draw(context: Long, frame: Long, surface: Surface): Boolean
    @JvmStatic external fun freeFrame(frame: Long)
    @JvmStatic external fun flush(context: Long)
    @JvmStatic external fun close(context: Long)
}
