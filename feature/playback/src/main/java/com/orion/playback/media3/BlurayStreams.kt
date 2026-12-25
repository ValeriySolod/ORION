package com.orion.playback.media3

import android.net.Uri
import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.DtsReader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.ByteArrayOutputStream

/**
 * HDMV (Blu-ray / AVCHD) stream types differ from broadcast TS: 0x86 is DTS-HD MA rather than SCTE-35
 * and 0x80 is LPCM rather than DigiCipher video. This factory maps them and adds the streams Media3's
 * default TS factory does not read.
 */
@UnstableApi
class HdmvPayloadReaderFactory(
    private val trueHdPassthrough: Boolean = false,
    private val hdmv: Boolean = true,
    /** Reads the MVC dependent view (stream type 0x20) for stereo decoding. */
    private val mvc: Boolean = false,
) : TsPayloadReader.Factory {
    private val fallback = DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)

    override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> = fallback.createInitialPayloadReaders()

    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
        if (streamType == 0xEA) return PesReader(Vc1Reader())
        if (!hdmv) return fallback.createPayloadReader(streamType, esInfo)
        return when (streamType) {
            0x83 -> PesReader(
                if (trueHdPassthrough) HdmvTrueHdReader(
                    esInfo.language,
                    Ac3Reader(esInfo.language, esInfo.getRoleFlags(), MimeTypes.VIDEO_MP2T),
                )
                else Ac3CoreReader(Ac3Reader(esInfo.language, esInfo.getRoleFlags(), MimeTypes.VIDEO_MP2T)),
            )
            0x84 -> PesReader(Ac3Reader(esInfo.language, esInfo.getRoleFlags(), MimeTypes.VIDEO_MP2T))
            0x85, 0x86 -> PesReader(DtsReader(esInfo.language, esInfo.getRoleFlags(), DTS_EXTENSION_HEADER_MAX, MimeTypes.VIDEO_MP2T))
            0x90 -> PesReader(PgsReader(esInfo.language))
            0x80 -> PesReader(HdmvLpcmReader(esInfo.language))
            0x20 -> if (mvc) PesReader(AccessUnitReader()) else null
            0x91, 0x92, 0xA1, 0xA2 -> null
            else -> fallback.createPayloadReader(streamType, esInfo)
        }
    }

    companion object {
        private const val DTS_EXTENSION_HEADER_MAX = 4096

        internal fun extractors(
            trueHdPassthrough: Boolean = false,
            clock: TimestampAdjuster? = null,
            enhancementPid: Int? = null,
            dolbyVision: DolbyVisionProfile7? = null,
            mvc: Boolean = false,
        ): ExtractorsFactory = ExtractorsFactory {
            val extractor = tsExtractor(HdmvPayloadReaderFactory(trueHdPassthrough, mvc = mvc), clock ?: TimestampAdjuster(0))
            when {
                mvc -> arrayOf<Extractor>(PairedVideoExtractor(extractor,
                    PairedVideo(PairedVideo.MVC_DEPENDENT_PID, true) { DolbyVisionMode.BASE_LAYER }))
                enhancementPid != null && dolbyVision != null -> arrayOf<Extractor>(PairedVideoExtractor(extractor,
                    PairedVideo(enhancementPid, false, dolbyVision::mode)))
                enhancementPid != null -> arrayOf<Extractor>(object : Extractor by extractor {
                    override fun init(output: ExtractorOutput) {
                        extractor.init(object : ExtractorOutput by output {
                            override fun track(id: Int, type: Int): TrackOutput =
                                if (id == enhancementPid && type == C.TRACK_TYPE_VIDEO) DiscardingTrackOutput()
                                else output.track(id, type)
                        })
                    }
                })
                else -> arrayOf<Extractor>(extractor)
            }
        }

        internal fun standardExtractors(dolbyVision: DolbyVisionProfile7): ExtractorsFactory = object : ExtractorsFactory {
            private val standard = DefaultExtractorsFactory()

            override fun createExtractors(): Array<Extractor> = createExtractors(Uri.EMPTY, emptyMap())

            override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
                standard.createExtractors(uri, responseHeaders).apply {
                    val index = indexOfFirst { it is TsExtractor }
                    if (index >= 0) this[index] = tsExtractor(HdmvPayloadReaderFactory(hdmv = false))
                    for (extractorIndex in indices) this[extractorIndex] = dolbyVision.wrap(this[extractorIndex])
                }
        }

        private fun tsExtractor(factory: TsPayloadReader.Factory, clock: TimestampAdjuster = TimestampAdjuster(0)) = TsExtractor(
            TsExtractor.MODE_SINGLE_PMT, 0, DefaultSubtitleParserFactory(), clock,
            factory, TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
        )
    }
}

@UnstableApi
private class HdmvTrueHdReader(
    private val language: String?,
    private val core: ElementaryStreamReader,
) : ElementaryStreamReader {
    private lateinit var output: TrackOutput
    private lateinit var id: String
    private val packet = ParsableByteArray(65_535)
    private val sample = ParsableByteArray(16 * 8190)
    private var size = 0
    private var sampleSize = 0
    private var unitCount = 0
    private var packetTimeUs = C.TIME_UNSET
    private var packetFlags = 0
    private var sampleTimeUs = C.TIME_UNSET
    private var nextTimeUs = C.TIME_UNSET
    private var sampleRate = 0
    private var samplesPerUnit = 0
    private var channelCount = 0
    private var synchronized = false

    override fun seek() {
        size = 0
        loseSync()
        core.seek()
    }

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        id = idGenerator.formatId
        output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_AUDIO)
        core.createTracks(extractorOutput, idGenerator)
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        size = 0
        packetTimeUs = pesTimeUs
        packetFlags = flags
    }

    override fun consume(data: ParsableByteArray) {
        val length = data.bytesLeft()
        if (size < 0 || length > packet.data.size - size) {
            data.skipBytes(length)
            size = -1
            return
        }
        data.readBytes(packet.data, size, length)
        size += length
    }

    override fun packetFinished() {
        if (size < 2) {
            loseSync()
            return
        }
        val bytes = packet.data
        if (bytes[0] == 0x0b.toByte() && bytes[1] == 0x77.toByte()) {
            packet.setLimit(size)
            packet.setPosition(0)
            core.packetStarted(packetTimeUs, packetFlags)
            core.consume(packet)
            core.packetFinished()
            return
        }
        if (packetTimeUs != C.TIME_UNSET) nextTimeUs = packetTimeUs
        var offset = 0
        while (offset + 4 <= size) {
            val unitSize = (((bytes[offset].toInt() and 15) shl 8) or (bytes[offset + 1].toInt() and 255)) * 2
            if (unitSize < 4 || unitSize > size - offset) {
                loseSync()
                return
            }
            if (unitSize >= 12 && bytes[offset + 4] == 0xf8.toByte() && bytes[offset + 5] == 0x72.toByte() &&
                bytes[offset + 6] == 0x6f.toByte() && bytes[offset + 7] == 0xba.toByte()
            ) {
                val rateCode = (bytes[offset + 8].toInt() and 255) shr 4
                if ((rateCode and 7) > 2) {
                    loseSync()
                    return
                }
                val rate = (if (rateCode and 8 == 0) 48_000 else 44_100) shl (rateCode and 7)
                val extended = ((bytes[offset + 10].toInt() and 31) shl 8) or (bytes[offset + 11].toInt() and 255)
                val basic = ((bytes[offset + 9].toInt() and 15) shl 1) or ((bytes[offset + 10].toInt() and 255) shr 7)
                val channels = channelWeights.indices.sumOf { index ->
                    if ((extended.takeIf { it != 0 } ?: basic) and (1 shl index) != 0) channelWeights[index] else 0
                }.coerceAtLeast(2)
                if (rate != sampleRate || channels != channelCount) {
                    sampleSize = 0
                    unitCount = 0
                    sampleRate = rate
                    channelCount = channels
                    samplesPerUnit = 40 shl (rateCode and 7)
                    output.format(Format.Builder()
                        .setId(id)
                        .setLanguage(language)
                        .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                        .setSampleMimeType(MimeTypes.AUDIO_TRUEHD)
                        .setSampleRate(rate)
                        .setChannelCount(channels)
                        .build())
                }
                synchronized = true
            }
            if (synchronized && nextTimeUs != C.TIME_UNSET) {
                if (unitCount == 0) sampleTimeUs = nextTimeUs
                bytes.copyInto(sample.data, sampleSize, offset, offset + unitSize)
                sampleSize += unitSize
                unitCount++
                nextTimeUs += samplesPerUnit * 1_000_000L / sampleRate
                if (unitCount == 16) emitSample()
            }
            offset += unitSize
        }
        if (offset != size) loseSync()
    }

    override fun endOfInputReached() {
        emitSample()
        core.endOfInputReached()
    }

    private fun emitSample() {
        if (sampleSize == 0) return
        sample.setPosition(0)
        output.sampleData(sample, sampleSize)
        output.sampleMetadata(sampleTimeUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
        sampleSize = 0
        unitCount = 0
    }

    private fun loseSync() {
        synchronized = false
        sampleSize = 0
        unitCount = 0
        nextTimeUs = C.TIME_UNSET
    }

    private companion object {
        val channelWeights = intArrayOf(2, 1, 1, 2, 2, 2, 2, 1, 1, 2, 2, 1, 1)
    }
}

@UnstableApi
private class HdmvLpcmReader(private val language: String?) : ElementaryStreamReader {
    private lateinit var output: TrackOutput
    private lateinit var id: String
    private val packet = ByteArray(65_535)
    private val pcm = ParsableByteArray()
    private var size = 0
    private var timeUs = C.TIME_UNSET
    private var formatKey = -1

    override fun seek() {
        size = 0
        timeUs = C.TIME_UNSET
    }

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        id = idGenerator.formatId
        output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_AUDIO)
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        size = 0
        timeUs = pesTimeUs
    }

    override fun consume(data: ParsableByteArray) {
        val count = data.bytesLeft()
        if (size >= 0 && count <= packet.size - size) {
            data.readBytes(packet, size, count)
            size += count
        } else {
            size = -1
            data.skipBytes(count)
        }
    }

    override fun packetFinished() {
        if (size <= 4) return
        val payloadSize = ((packet[0].toInt() and 0xff) shl 8) or (packet[1].toInt() and 0xff)
        if (payloadSize != size - 4) return
        val descriptor = packet[2].toInt() and 0xff
        val layout = layouts.getOrNull(descriptor shr 4) ?: return
        val sampleRate = when (descriptor and 15) {
            1 -> 48_000
            4 -> 96_000
            5 -> 192_000
            else -> return
        }
        val depth = (packet[3].toInt() and 0xff) shr 6
        val sampleBytes = when (depth) {
            1 -> 2
            2, 3 -> 3
            else -> return
        }
        val sourceFrameBytes = ((layout.order.size + 1) and -2) * sampleBytes
        if (payloadSize % sourceFrameBytes != 0) return
        val key = descriptor * 4 + depth
        if (key != formatKey) {
            output.format(Format.Builder()
                .setId(id)
                .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setLanguage(language)
                .setSampleRate(sampleRate)
                .setChannelCount(layout.order.size)
                .setChannelMask(layout.mask)
                .setPcmEncoding(if (sampleBytes == 2) C.ENCODING_PCM_16BIT else C.ENCODING_PCM_24BIT)
                .build())
            formatKey = key
        }
        if (timeUs == C.TIME_UNSET) return
        val frames = payloadSize / sourceFrameBytes
        val pcmSize = frames * layout.order.size * sampleBytes
        pcm.reset(pcmSize)
        val target = pcm.data
        var cursor = 0
        for (frame in 0 until frames) {
            val source = 4 + frame * sourceFrameBytes
            for (channel in layout.order) {
                val sample = source + channel * sampleBytes
                for (byteIndex in sampleBytes - 1 downTo 0) target[cursor++] = packet[sample + byteIndex]
            }
        }
        output.sampleData(pcm, pcmSize)
        output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, pcmSize, 0, null)
    }

    private data class Layout(val mask: Int, val order: IntArray)

    private companion object {
        val layouts = arrayOf(
            null,
            Layout(0x4, intArrayOf(0)),
            null,
            Layout(0xc, intArrayOf(0, 1)),
            Layout(0x1c, intArrayOf(0, 1, 2)),
            Layout(0x40c, intArrayOf(0, 1, 2)),
            Layout(0x41c, intArrayOf(0, 1, 2, 3)),
            Layout(0xcc, intArrayOf(0, 1, 2, 3)),
            Layout(0xdc, intArrayOf(0, 1, 2, 3, 4)),
            Layout(0xfc, intArrayOf(0, 1, 2, 5, 3, 4)),
            Layout(0x18dc, intArrayOf(0, 1, 2, 4, 5, 3, 6)),
            Layout(0x18fc, intArrayOf(0, 1, 2, 7, 4, 5, 3, 6)),
        )
    }
}

/** Passes only PES packets that start with an AC-3 sync word; TrueHD access units are dropped. */
@UnstableApi
private class Ac3CoreReader(private val inner: ElementaryStreamReader) : ElementaryStreamReader {
    private enum class State { UNDECIDED, PASS, DROP }

    private var state = State.UNDECIDED
    private var timeUs = C.TIME_UNSET
    private var flags = 0

    override fun seek() {
        state = State.UNDECIDED
        inner.seek()
    }

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) =
        inner.createTracks(extractorOutput, idGenerator)

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        timeUs = pesTimeUs
        this.flags = flags
        state = State.UNDECIDED
    }

    override fun consume(data: ParsableByteArray) {
        if (state == State.UNDECIDED) {
            state = if (data.bytesLeft() >= 2 && data.data[data.position] == 0x0B.toByte() &&
                data.data[data.position + 1] == 0x77.toByte()
            ) {
                inner.packetStarted(timeUs, flags)
                State.PASS
            } else State.DROP
        }
        if (state == State.PASS) inner.consume(data) else data.skipBytes(data.bytesLeft())
    }

    override fun packetFinished() {
        if (state == State.PASS) inner.packetFinished()
    }

    override fun endOfInputReached() = inner.endOfInputReached()
}

/** Collects PGS segments of one display set (ended by an END segment) into one sample. */
@UnstableApi
private class PgsReader(private val language: String?) : ElementaryStreamReader {
    private lateinit var output: TrackOutput
    private val packet = ByteArrayOutputStream()
    private val displaySet = ByteArrayOutputStream()
    private var packetTimeUs = C.TIME_UNSET
    private var setTimeUs = C.TIME_UNSET
    private var packetOverflow = false

    override fun seek() {
        packet.reset()
        displaySet.reset()
        setTimeUs = C.TIME_UNSET
    }

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_TEXT)
        output.format(
            Format.Builder()
                .setId(idGenerator.formatId)
                .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                .setSampleMimeType(MimeTypes.APPLICATION_PGS)
                .setLanguage(language)
                .build(),
        )
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        packetTimeUs = pesTimeUs
        packet.reset()
        packetOverflow = false
    }

    override fun consume(data: ParsableByteArray) {
        val count = data.bytesLeft()
        if (count > MAX_DISPLAY_SET - packet.size()) packetOverflow = true
        if (!packetOverflow) packet.write(data.data, data.position, count)
        data.skipBytes(count)
    }

    override fun packetFinished() {
        if (packetOverflow || packet.size() > MAX_DISPLAY_SET - displaySet.size()) {
            packet.reset()
            displaySet.reset()
            setTimeUs = C.TIME_UNSET
            return
        }
        val bytes = packet.toByteArray()
        packet.reset()
        if (bytes.isEmpty()) return
        if (displaySet.size() == 0) setTimeUs = packetTimeUs
        displaySet.write(bytes)
        var position = 0
        var ended = false
        while (position + 3 <= bytes.size) {
            val type = bytes[position].toInt() and 0xff
            val length = ((bytes[position + 1].toInt() and 0xff) shl 8) or (bytes[position + 2].toInt() and 0xff)
            if (type == END_SEGMENT) ended = true
            position += 3 + length
        }
        if (ended && setTimeUs != C.TIME_UNSET) {
            val sample = displaySet.toByteArray()
            output.sampleData(ParsableByteArray(sample), sample.size)
            output.sampleMetadata(setTimeUs, C.BUFFER_FLAG_KEY_FRAME, sample.size, 0, null)
            displaySet.reset()
            setTimeUs = C.TIME_UNSET
        }
    }

    private companion object {
        const val END_SEGMENT = 0x80
        const val MAX_DISPLAY_SET = 4 * 1024 * 1024
    }
}
