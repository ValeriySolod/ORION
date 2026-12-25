package com.orion.playback.media3

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.TsPayloadReader

@UnstableApi
internal class Vc1Reader : ElementaryStreamReader {
    private lateinit var output: TrackOutput
    private lateinit var id: String
    private val sample = ParsableByteArray()
    private var size = 0
    private var prefix = -1
    private var frameStart = -1
    private var sequenceStart = -1
    private var entryPoint = false
    private var formatSet = false
    private var waitingForRandomAccess = true
    private var pesTimeUs = C.TIME_UNSET
    private var frameTimeUs = C.TIME_UNSET
    private var pesRandomAccess = false
    private var frameRandomAccess = false

    override fun seek() {
        resetSample()
        prefix = -1
        pesTimeUs = C.TIME_UNSET
        waitingForRandomAccess = true
    }

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        id = idGenerator.formatId
        output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_VIDEO)
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        this.pesTimeUs = pesTimeUs
        pesRandomAccess = flags and TsPayloadReader.FLAG_RANDOM_ACCESS_INDICATOR != 0
    }

    override fun consume(data: ParsableByteArray) {
        while (data.bytesLeft() > 0) {
            val value = data.readUnsignedByte()
            if (prefix == 1 && value in START_CODES) {
                val boundary = size - 3
                if (frameStart >= 0 && value in ACCESS_UNIT_BOUNDARIES) {
                    emit(boundary.coerceAtLeast(0))
                    resetSample()
                    append(0)
                    append(0)
                    append(1)
                }
                if (value == SEQUENCE) sequenceStart = (size - 3).coerceAtLeast(0)
                if (value == ENTRY_POINT) entryPoint = true
                if (value == FRAME) {
                    frameStart = (size - 3).coerceAtLeast(0)
                    frameTimeUs = pesTimeUs
                    frameRandomAccess = pesRandomAccess || entryPoint
                    prepareFormat()
                    pesRandomAccess = false
                }
            }
            append(value)
            prefix = ((prefix shl 8) or value) and 0xffffff
        }
    }

    override fun packetFinished() = Unit

    override fun endOfInputReached() {
        emit(size)
        resetSample()
    }

    private fun append(value: Int) {
        if (size == MAX_ACCESS_UNIT) {
            resetSample()
            waitingForRandomAccess = true
        }
        if (size == sample.data.size) sample.ensureCapacity(maxOf(4096, size * 2))
        sample.data[size++] = value.toByte()
    }

    private fun prepareFormat() {
        if (sequenceStart < 0 || frameStart - sequenceStart < 10) return
        val bytes = sample.data
        val first = sequenceStart + 4
        if ((bytes[first].toInt() and 0xc0) != 0xc0) return
        val header = ByteArray(6)
        var count = 0
        var zeros = 0
        for (index in first until frameStart) {
            val value = bytes[index].toInt() and 255
            if (zeros >= 2 && value == 3) {
                zeros = 0
                continue
            }
            header[count++] = bytes[index]
            if (count == header.size) break
            zeros = if (value == 0) zeros + 1 else 0
        }
        if (count != header.size) return
        val bits = androidx.media3.common.util.ParsableBitArray(header)
        bits.skipBits(16)
        val width = (bits.readBits(12) + 1) * 2
        val height = (bits.readBits(12) + 1) * 2
        output.format(Format.Builder()
            .setId(id)
            .setSampleMimeType(MimeTypes.VIDEO_VC1)
            .setContainerMimeType(MimeTypes.VIDEO_MP2T)
            .setWidth(width)
            .setHeight(height)
            .setInitializationData(listOf(bytes.copyOfRange(sequenceStart, frameStart)))
            .build())
        formatSet = true
    }

    private fun emit(length: Int) {
        if (!formatSet || frameStart < 0 || frameStart >= length || frameTimeUs == C.TIME_UNSET) return
        if (waitingForRandomAccess && !frameRandomAccess) return
        waitingForRandomAccess = false
        sample.setLimit(length)
        sample.setPosition(0)
        output.sampleData(sample, length)
        output.sampleMetadata(frameTimeUs, if (frameRandomAccess) C.BUFFER_FLAG_KEY_FRAME else 0, length, 0, null)
    }

    private fun resetSample() {
        size = 0
        frameStart = -1
        sequenceStart = -1
        entryPoint = false
        frameRandomAccess = false
    }

    private companion object {
        const val FRAME = 0x0d
        const val ENTRY_POINT = 0x0e
        const val SEQUENCE = 0x0f
        const val MAX_ACCESS_UNIT = 8 * 1024 * 1024
        val START_CODES = 0x0a..0x0f
        val ACCESS_UNIT_BOUNDARIES = FRAME..SEQUENCE
    }
}
