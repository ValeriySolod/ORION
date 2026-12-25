package com.orion.playback.media3

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.TsPayloadReader
import kotlin.math.abs

/** How a Dolby Vision Profile 7 stream reaches the decoder, chosen from what device and display declare. */
enum class DolbyVisionMode {
    /** Base layer, enhancement layer and RPU in one track for a decoder that declares Profile 7. */
    DUAL_LAYER,
    /** Base layer with the RPU rewritten to Profile 8.1 for a decoder that declares Profile 8. */
    PROFILE_81,
    /** HDR10 base layer only. */
    BASE_LAYER,
}

/** Annex B helpers for HEVC and AVC access units. */
internal object AnnexB {
    /** Calls [block] with (start, end) of every NAL unit payload (after the start code). */
    inline fun forEachNal(data: ByteArray, size: Int, block: (Int, Int) -> Unit) {
        var start = -1
        var i = 0
        while (i + 2 < size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                if (start >= 0) {
                    var end = i
                    while (end > start && data[end - 1].toInt() == 0) end--
                    block(start, end)
                }
                i += 3
                start = i
            } else i++
        }
        if (start in 0 until size) block(start, size)
    }

    fun hevcType(data: ByteArray, start: Int) = (data[start].toInt() ushr 1) and 0x3f

    val START = byteArrayOf(0, 0, 0, 1)
}

/** Collects the bytes of complete samples written to a [TrackOutput]. */
@UnstableApi
internal open class SampleCollector(private val callback: ((Long, Int, ByteArray) -> Unit)? = null) : TrackOutput {
    private var buffer = ByteArray(256 * 1024)
    private var filled = 0

    override fun format(format: Format) = Unit

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        ensure(length)
        val count = input.read(buffer, filled, length)
        if (count == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw java.io.EOFException()
        }
        filled += count
        return count
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        ensure(length)
        data.readBytes(buffer, filled, length)
        filled += length
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val start = filled - offset - size
        if (start < 0 || size <= 0) {
            filled = 0
            return
        }
        onSample(timeUs, flags, buffer.copyOfRange(start, start + size))
        buffer.copyInto(buffer, 0, filled - offset, filled)
        filled = offset
    }

    protected open fun onSample(timeUs: Long, flags: Int, data: ByteArray) {
        callback?.invoke(timeUs, flags, data)
    }

    fun reset() {
        filled = 0
    }

    private fun ensure(extra: Int) {
        if (filled + extra > MAX_SAMPLE) throw java.io.IOException("Video access unit too large")
        if (filled + extra > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, filled + extra))
    }

    private companion object {
        const val MAX_SAMPLE = 32 * 1024 * 1024
    }
}

/**
 * Joins the base video PID with a second PID of the same pictures: the MVC dependent view (0x1012) or
 * the Dolby Vision enhancement layer of a UHD Blu-ray. Both carry the same presentation times; samples
 * are matched in decode order and written as one access unit to the base track.
 */
@UnstableApi
internal class PairedVideo(
    private val secondaryPid: Int,
    private val mvc: Boolean,
    private val dolbyVision: (Format) -> DolbyVisionMode,
) {
    private class Sample(val timeUs: Long, val flags: Int, val data: ByteArray)

    private val base = ArrayDeque<Sample>()
    private val second = ArrayDeque<Sample>()
    private var baseBytes = 0L
    private var secondBytes = 0L
    private var output: TrackOutput? = null
    private var mode = DolbyVisionMode.BASE_LAYER
    private var secondaryDeclared = false

    fun output(output: ExtractorOutput, id: Int, type: Int): TrackOutput = when {
        type != C.TRACK_TYPE_VIDEO -> output.track(id, type)
        id == secondaryPid -> {
            secondaryDeclared = true
            SampleCollector { time, flags, data -> onSecondary(Sample(time, flags, data)) }
        }
        id == BASE_PID && this.output == null -> {
            val real = output.track(id, type)
            this.output = real
            object : SampleCollector({ time, flags, data -> onBase(Sample(time, flags, data)) }) {
                override fun format(format: Format) = real.format(transform(format))
            }
        }
        else -> output.track(id, type)
    }

    private fun transform(format: Format): Format {
        if (mvc) return format.buildUpon().setSampleMimeType(MvcNative.MIME_TYPE).build()
        mode = dolbyVision(format)
        val profile = when (mode) {
            DolbyVisionMode.DUAL_LAYER -> "07"
            DolbyVisionMode.PROFILE_81 -> "08"
            DolbyVisionMode.BASE_LAYER -> return format
        }
        return format.buildUpon()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.$profile.${DolbyVisionProfile7.level(format)}")
            .build()
    }

    private fun onBase(sample: Sample) {
        base.addLast(sample)
        baseBytes += sample.data.size
        match(false)
    }

    private fun onSecondary(sample: Sample) {
        if (!mvc && mode == DolbyVisionMode.BASE_LAYER) return
        second.addLast(sample)
        secondBytes += sample.data.size
        while (secondBytes > QUEUE_BYTES || second.size > QUEUE_SAMPLES) dropSecond()
        match(false)
    }

    private fun match(flush: Boolean) {
        while (base.isNotEmpty()) {
            val head = base.first()
            val wanted = secondaryDeclared && (mvc || mode != DolbyVisionMode.BASE_LAYER)
            val index = if (wanted) second.indexOfFirst { abs(it.timeUs - head.timeUs) <= MATCH_US } else -1
            when {
                index >= 0 -> {
                    repeat(index) { dropSecond() }
                    emit(takeBase(), dropSecond())
                }
                !wanted || flush || second.size > MATCH_WINDOW || baseBytes > QUEUE_BYTES || base.size > QUEUE_SAMPLES ->
                    emit(takeBase(), null)
                else -> return
            }
        }
    }

    private fun takeBase() = base.removeFirst().also { baseBytes -= it.data.size }

    private fun dropSecond() = second.removeFirst().also { secondBytes -= it.data.size }

    private fun emit(head: Sample, partner: Sample?) {
        val target = output ?: return
        val data = when {
            partner == null -> head.data
            mvc -> head.data + partner.data
            mode == DolbyVisionMode.DUAL_LAYER -> head.data + enhancement(partner.data)
            mode == DolbyVisionMode.PROFILE_81 -> head.data + (rpu(partner.data) ?: ByteArray(0))
            else -> head.data
        }
        target.sampleData(ParsableByteArray(data), data.size)
        target.sampleMetadata(head.timeUs, head.flags, data.size, 0, null)
    }

    /** Enhancement-layer NAL units travel as type 63 units; the RPU keeps its own type 62 header. */
    private fun enhancement(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(data.size + 256)
        AnnexB.forEachNal(data, data.size) { start, end ->
            if (end - start < 2) return@forEachNal
            out.write(AnnexB.START)
            if (AnnexB.hevcType(data, start) != RPU_TYPE) {
                out.write(0x7E)
                out.write(0x01)
            }
            out.write(data, start, end - start)
        }
        return out.toByteArray()
    }

    private fun rpu(data: ByteArray): ByteArray? {
        var converted: ByteArray? = null
        AnnexB.forEachNal(data, data.size) { start, end ->
            if (converted == null && end - start > 2 && AnnexB.hevcType(data, start) == RPU_TYPE) {
                converted = DolbyVisionRpu.toProfile81(data, start, end - start)
            }
        }
        return converted?.let { AnnexB.START + it }
    }

    fun reset() {
        base.clear()
        second.clear()
        baseBytes = 0
        secondBytes = 0
    }

    fun endOfInput() = match(true)

    companion object {
        const val BASE_PID = 0x1011
        const val MVC_DEPENDENT_PID = 0x1012
        private const val RPU_TYPE = 62
        private const val MATCH_US = 1_500L
        private const val MATCH_WINDOW = 24
        private const val QUEUE_SAMPLES = 360
        private const val QUEUE_BYTES = 48L * 1024 * 1024
    }
}

/** Routes the tracks of [extractor] through [paired] and keeps its queues in step with seeks. */
@UnstableApi
internal class PairedVideoExtractor(
    private val extractor: Extractor,
    private val paired: PairedVideo,
) : Extractor by extractor {
    override fun getUnderlyingImplementation(): Extractor = extractor.underlyingImplementation

    override fun init(output: ExtractorOutput) {
        extractor.init(object : ExtractorOutput by output {
            override fun track(id: Int, type: Int): TrackOutput = paired.output(output, id, type)
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        extractor.read(input, seekPosition).also { if (it == Extractor.RESULT_END_OF_INPUT) paired.endOfInput() }

    override fun seek(position: Long, timeUs: Long) {
        paired.reset()
        extractor.seek(position, timeUs)
    }
}

/** One PES packet as one access unit: Blu-ray video carries one picture per PES packet. */
@UnstableApi
internal class AccessUnitReader : ElementaryStreamReader {
    private lateinit var output: TrackOutput
    private var data = ByteArray(512 * 1024)
    private var size = 0
    private var timeUs = C.TIME_UNSET

    override fun seek() {
        size = 0
        timeUs = C.TIME_UNSET
    }

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_VIDEO)
        if (output is DiscardingTrackOutput) return
        output.format(Format.Builder().setId(idGenerator.formatId).setSampleMimeType(MimeTypes.VIDEO_H264).build())
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        flush()
        timeUs = pesTimeUs
    }

    override fun consume(data: ParsableByteArray) {
        val count = data.bytesLeft()
        if (size + count > MAX) {
            data.skipBytes(count)
            size = -1
            return
        }
        if (size < 0) {
            data.skipBytes(count)
            return
        }
        if (size + count > this.data.size) this.data = this.data.copyOf(maxOf(this.data.size * 2, size + count))
        data.readBytes(this.data, size, count)
        size += count
    }

    override fun packetFinished() = flush()

    override fun endOfInputReached() = flush()

    private fun flush() {
        if (size > 0 && timeUs != C.TIME_UNSET) {
            output.sampleData(ParsableByteArray(data.copyOf(size)), size)
            output.sampleMetadata(timeUs, 0, size, 0, null)
        }
        size = 0
        timeUs = C.TIME_UNSET
    }

    private companion object {
        const val MAX = 16 * 1024 * 1024
    }
}

/**
 * Rewrites single-track Profile 7 samples (MKV, MP4) into Profile 8.1: enhancement-layer NAL units
 * (type 63) are dropped and the RPU (type 62) is converted. Samples that cannot be converted lose
 * only their RPU.
 */
@UnstableApi
internal class Profile81TrackOutput(private val target: TrackOutput) : SampleCollector() {
    override fun format(format: Format) = target.format(format)

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        if (cryptoData != null) throw IllegalStateException("Protected Dolby Vision is not rewritten")
        super.sampleMetadata(timeUs, flags, size, offset, null)
    }

    override fun onSample(timeUs: Long, flags: Int, data: ByteArray) {
        val out = java.io.ByteArrayOutputStream(data.size)
        AnnexB.forEachNal(data, data.size) { start, end ->
            if (end <= start) return@forEachNal
            when (AnnexB.hevcType(data, start)) {
                63 -> Unit
                62 -> DolbyVisionRpu.toProfile81(data, start, end - start)?.let { out.write(AnnexB.START); out.write(it) }
                else -> { out.write(AnnexB.START); out.write(data, start, end - start) }
            }
        }
        val bytes = out.toByteArray()
        target.sampleData(ParsableByteArray(bytes), bytes.size)
        target.sampleMetadata(timeUs, flags, bytes.size, 0, null)
    }
}
