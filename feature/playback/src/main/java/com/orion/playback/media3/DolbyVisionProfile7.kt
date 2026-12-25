package com.orion.playback.media3

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.view.Display
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput

/**
 * Chooses how Dolby Vision Profile 7 reaches the decoder. Only hardware decoders count, and only when
 * the connected display declares Dolby Vision:
 * - a decoder that declares Profile 7 (dvhe.dtb) receives base layer, enhancement layer and RPU;
 * - a decoder that declares Profile 8 (dvhe.st) receives the base layer with an RPU rewritten to 8.1;
 * - otherwise the HDR10 base layer is decoded as HEVC.
 * A declared Profile 7 does not prove that the decoder composes the full enhancement layer; that
 * remains a property of the device.
 */
@UnstableApi
internal class DolbyVisionProfile7(private val context: Context) {
    private val hardwareDecoders by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.asSequence()
                .filter { !it.isEncoder && it.isHardwareAccelerated && MimeTypes.VIDEO_DOLBY_VISION in it.supportedTypes }
                .mapNotNull { runCatching { it.getCapabilitiesForType(MimeTypes.VIDEO_DOLBY_VISION) }.getOrNull() }
                .toList()
        }.getOrDefault(emptyList())
    }

    private fun displaySupportsDolbyVision(): Boolean {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
        @Suppress("DEPRECATION")
        return display.hdrCapabilities?.supportedHdrTypes?.contains(Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) == true
    }

    private fun decoderAccepts(format: Format, profile: Int): Boolean {
        if (format.width <= 0 || format.height <= 0) return false
        val input = MediaFormat.createVideoFormat(MimeTypes.VIDEO_DOLBY_VISION, format.width, format.height)
        input.setInteger(MediaFormat.KEY_PROFILE, profile)
        if (format.frameRate > 0) input.setFloat(MediaFormat.KEY_FRAME_RATE, format.frameRate)
        return hardwareDecoders.any { capabilities ->
            capabilities.profileLevels.any { it.profile == profile } &&
                runCatching { capabilities.isFormatSupported(input) }.getOrDefault(false)
        }
    }

    fun mode(format: Format): DolbyVisionMode = when {
        !displaySupportsDolbyVision() -> DolbyVisionMode.BASE_LAYER
        decoderAccepts(format, CodecProfileLevel.DolbyVisionProfileDvheDtb) -> DolbyVisionMode.DUAL_LAYER
        decoderAccepts(format, CodecProfileLevel.DolbyVisionProfileDvheSt) -> DolbyVisionMode.PROFILE_81
        else -> DolbyVisionMode.BASE_LAYER
    }

    /** Single-track Profile 7 (MKV, MP4): the layers already share one track. */
    fun wrap(extractor: Extractor): Extractor = object : Extractor by extractor {
        override fun getUnderlyingImplementation(): Extractor = extractor.underlyingImplementation

        override fun init(output: ExtractorOutput) {
            extractor.init(object : ExtractorOutput by output {
                override fun track(id: Int, type: Int): TrackOutput {
                    val track = output.track(id, type)
                    if (type != C.TRACK_TYPE_VIDEO) return track
                    return object : ForwardingTrackOutput(track) {
                        private var rewriter: TrackOutput? = null

                        override fun format(format: Format) {
                            val profile7 = format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
                                format.codecs?.substringBefore('.') in setOf("dvhe", "dvh1") &&
                                format.codecs?.substringAfter('.')?.substringBefore('.') == "07"
                            rewriter = null
                            val selected = if (!profile7) format else when (mode(format)) {
                                DolbyVisionMode.DUAL_LAYER -> format
                                DolbyVisionMode.PROFILE_81 -> {
                                    rewriter = Profile81TrackOutput(track)
                                    format.buildUpon().setCodecs("${format.codecs!!.substringBefore('.')}.08.${level(format)}").build()
                                }
                                DolbyVisionMode.BASE_LAYER ->
                                    format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build()
                            }
                            super.format(selected)
                        }

                        override fun sampleData(
                            input: androidx.media3.common.DataReader,
                            length: Int,
                            allowEndOfInput: Boolean,
                            sampleDataPart: Int,
                        ): Int = rewriter?.sampleData(input, length, allowEndOfInput, sampleDataPart)
                            ?: super.sampleData(input, length, allowEndOfInput, sampleDataPart)

                        override fun sampleData(data: androidx.media3.common.util.ParsableByteArray, length: Int, sampleDataPart: Int) {
                            rewriter?.sampleData(data, length, sampleDataPart) ?: super.sampleData(data, length, sampleDataPart)
                        }

                        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                            rewriter?.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                                ?: super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                        }
                    }
                }
            })
        }
    }

    companion object {
        /** Dolby Vision level from resolution and frame rate, as used in the codecs string. */
        fun level(format: Format): String {
            val rate = format.frameRate.takeIf { it > 0 } ?: 24f
            val pixels = format.width.toLong() * format.height
            val value = when {
                pixels <= 1280L * 720 -> if (rate <= 24.5f) 1 else 2
                pixels <= 1920L * 1080 -> if (rate <= 24.5f) 3 else if (rate <= 30.5f) 4 else 5
                pixels <= 3840L * 2160 -> if (rate <= 24.5f) 6 else if (rate <= 30.5f) 7 else if (rate <= 48.5f) 8 else 9
                else -> if (rate <= 30.5f) 10 else 11
            }
            return value.toString().padStart(2, '0')
        }
    }
}
