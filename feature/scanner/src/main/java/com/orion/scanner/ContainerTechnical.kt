package com.orion.scanner

import java.util.Locale

/** Reads track headers that are completely contained in the scanned file prefix. */
internal fun containerTechnical(head: ByteArray): MediaTechnical? = try {
    when {
        head.size >= 4 && (head[0].toInt() and 0xff) == 0x1A && (head[1].toInt() and 0xff) == 0x45 &&
            (head[2].toInt() and 0xff) == 0xDF && (head[3].toInt() and 0xff) == 0xA3 -> matroska(head)
        head.size >= 12 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> isoMedia(head)
        else -> null
    }
} catch (_: RuntimeException) {
    null
}

private data class Track(
    val type: Int,
    val codec: String,
    val language: String?,
    val name: String?,
    val forced: Boolean,
    val width: Int?,
    val height: Int?,
    val stereoMode: Int?,
    val transfer: Int?,
    val dolbyVision: DolbyVision?,
    val channels: Int?,
    val objectType: Int? = null,
)

private data class DolbyVision(val profile: Int, val compatibility: Int)

private const val VIDEO = 1
private const val AUDIO = 2
private const val SUBTITLE = 17

private fun technical(tracks: List<Track>, tracksComplete: Boolean, matroska: Boolean): MediaTechnical? {
    val video = tracks.firstOrNull { it.type == VIDEO }
    val audio = if (tracksComplete) tracks.filter { it.type == AUDIO } else emptyList()
    val subtitles = if (tracksComplete) tracks.filter { it.type == SUBTITLE } else emptyList()
    if (video == null && audio.isEmpty() && subtitles.isEmpty()) return null
    val codec = video?.let { if (matroska) matroskaVideo(it.codec) else isoVideo(it.codec) }
    val hdr = video?.let { track ->
        buildSet {
            val vision = track.dolbyVision ?: if (!matroska && track.codec in dolbyVisionEntries) DolbyVision(0, -1) else null
            if (vision != null) add(HdrFormat.DOLBY_VISION)
            if (track.transfer == 16 && (vision == null || vision.compatibility != 0) ||
                vision?.compatibility == 1 || vision?.compatibility == 6) add(HdrFormat.HDR10)
            if (track.transfer == 18 || vision?.compatibility == 4) add(HdrFormat.HLG)
        }
    }.orEmpty()
    val stereo = video?.stereoMode?.let {
        when (it) {
            0 -> null
            1, 11 -> Stereo3d.SIDE_BY_SIDE
            2, 3 -> Stereo3d.TOP_BOTTOM
            13, 14 -> Stereo3d.MVC
            else -> Stereo3d.UNSPECIFIED
        }
    }
    return MediaTechnical(
        width = video?.width?.takeIf { it in 16..16384 },
        height = video?.height?.takeIf { it in 16..16384 },
        videoCodec = codec,
        stereo3d = stereo,
        hdr = hdr,
        audioTracks = audio.map { track ->
            val formats = (if (matroska) matroskaAudio(track.codec) else isoAudio(track.codec, track.objectType)) +
                namedAudio(track.name, track.codec)
            AudioTrackInfo(formats, track.channels?.takeIf { it in 1..32 }, normalizeLanguage(track.language))
        },
        subtitleTracks = subtitles.map { track ->
            SubtitleTrackInfo(normalizeLanguage(track.language), subtitleFormat(track.codec), track.forced)
        },
        origins = setOf(TechnicalOrigin.CONTAINER),
    )
}

private fun namedAudio(name: String?, codec: String): Set<AudioFormat> {
    val text = name?.lowercase(Locale.ROOT) ?: return emptySet()
    return buildSet {
        if ("atmos" in text) add(AudioFormat.DOLBY_ATMOS)
        if (Regex("dts[ :.-]?x(?![a-z0-9])").containsMatchIn(text)) add(AudioFormat.DTS_X)
        val dts = codec.startsWith("A_DTS") || codec.startsWith("dts")
        if (dts && Regex("dts[ .-]?hd[ .-]?(ma|master)").containsMatchIn(text)) add(AudioFormat.DTS_HD_MA)
        if (dts && Regex("dts[ .-]?hd[ .-]?(hra|high)").containsMatchIn(text)) add(AudioFormat.DTS_HD_HRA)
    }
}

private fun matroskaVideo(codec: String): VideoCodec? = when {
    codec == "V_MPEG4/ISO/AVC" -> VideoCodec.H264
    codec == "V_MPEGH/ISO/HEVC" -> VideoCodec.HEVC
    codec == "V_AV1" -> VideoCodec.AV1
    codec == "V_VP9" -> VideoCodec.VP9
    codec == "V_VP8" -> VideoCodec.VP8
    codec == "V_MPEG2" -> VideoCodec.MPEG2
    codec.startsWith("V_MPEG4/ISO/") -> VideoCodec.MPEG4
    codec == "V_MS/VFW/FOURCC" -> null
    else -> null
}

private fun matroskaAudio(codec: String): Set<AudioFormat> = when {
    codec.startsWith("A_AAC") -> setOf(AudioFormat.AAC)
    codec == "A_AC3" -> setOf(AudioFormat.DOLBY_DIGITAL)
    codec == "A_EAC3" -> setOf(AudioFormat.DOLBY_DIGITAL_PLUS)
    codec == "A_TRUEHD" -> setOf(AudioFormat.DOLBY_TRUEHD)
    codec.startsWith("A_DTS") -> setOf(AudioFormat.DTS)
    codec == "A_FLAC" -> setOf(AudioFormat.FLAC)
    codec.startsWith("A_PCM") -> setOf(AudioFormat.PCM)
    codec == "A_OPUS" -> setOf(AudioFormat.OPUS)
    codec == "A_VORBIS" -> setOf(AudioFormat.VORBIS)
    codec == "A_MPEG/L3" -> setOf(AudioFormat.MP3)
    else -> emptySet()
}

private fun subtitleFormat(codec: String): String? = when (codec) {
    "S_TEXT/UTF8", "S_TEXT/ASCII" -> "SRT"
    "S_TEXT/ASS", "S_ASS" -> "ASS"
    "S_TEXT/SSA", "S_SSA" -> "SSA"
    "S_TEXT/WEBVTT", "wvtt" -> "WebVTT"
    "S_HDMV/PGS" -> "PGS"
    "S_VOBSUB" -> "VobSub"
    "S_DVBSUB" -> "DVB"
    "tx3g" -> "TX3G"
    "stpp" -> "TTML"
    "c608" -> "CEA-608"
    else -> null
}

private val dolbyVisionEntries = setOf("dvh1", "dvhe", "dva1", "dvav", "dav1")

private fun isoVideo(codec: String): VideoCodec? = when (codec) {
    "avc1", "avc3", "dva1", "dvav" -> VideoCodec.H264
    "hvc1", "hev1", "dvh1", "dvhe" -> VideoCodec.HEVC
    "av01", "dav1" -> VideoCodec.AV1
    "vp09" -> VideoCodec.VP9
    "vp08" -> VideoCodec.VP8
    else -> null
}

private fun isoAudio(codec: String, objectType: Int?): Set<AudioFormat> = when (codec) {
    "mp4a" -> when (objectType) {
        0x40, 0x66, 0x67, 0x68 -> setOf(AudioFormat.AAC)
        0x69, 0x6B -> setOf(AudioFormat.MP3)
        0xA5 -> setOf(AudioFormat.DOLBY_DIGITAL)
        0xA6 -> setOf(AudioFormat.DOLBY_DIGITAL_PLUS)
        0xA9 -> setOf(AudioFormat.DTS)
        else -> emptySet()
    }
    "ac-3" -> setOf(AudioFormat.DOLBY_DIGITAL)
    "ec-3" -> setOf(AudioFormat.DOLBY_DIGITAL_PLUS)
    "mlpa" -> setOf(AudioFormat.DOLBY_TRUEHD)
    "dtsc", "dtsh", "dtse" -> setOf(AudioFormat.DTS)
    "dtsl" -> setOf(AudioFormat.DTS_HD_MA)
    "dtsx" -> setOf(AudioFormat.DTS_X)
    "fLaC" -> setOf(AudioFormat.FLAC)
    "Opus" -> setOf(AudioFormat.OPUS)
    "lpcm", "ipcm", "sowt", "twos", "in24", "in32", "fl32", "fl64" -> setOf(AudioFormat.PCM)
    ".mp3" -> setOf(AudioFormat.MP3)
    else -> emptySet()
}

private fun dolbyVision(bytes: ByteArray, from: Int, until: Int): DolbyVision? {
    if (until - from < 5) return null
    val profile = (bytes[from + 2].toInt() and 0xff) ushr 1
    val compatibility = (bytes[from + 4].toInt() and 0xff) ushr 4
    return DolbyVision(profile, compatibility)
}

private fun ByteArray.unsigned(from: Int, length: Int): Long {
    var value = 0L
    for (index in from until from + length) value = (value shl 8) or (this[index].toLong() and 0xff)
    return value
}

// Matroska / WebM

private data class Ebml(val id: Long, val from: Int, val until: Int, val complete: Boolean)

private fun vint(bytes: ByteArray, position: Int, keepMarker: Boolean): Pair<Long, Int>? {
    if (position >= bytes.size) return null
    val first = bytes[position].toInt() and 0xff
    if (first == 0) return null
    val length = Integer.numberOfLeadingZeros(first) - 23
    if (length > 8 || position + length > bytes.size) return null
    var value = (if (keepMarker) first else first and (0xff ushr length)).toLong()
    for (index in 1 until length) value = (value shl 8) or (bytes[position + index].toLong() and 0xff)
    return value to length
}

private fun ebml(bytes: ByteArray, from: Int, until: Int): Sequence<Ebml> = sequence {
    var position = from
    val limit = minOf(until, bytes.size)
    while (position < limit) {
        val (id, idLength) = vint(bytes, position, keepMarker = true) ?: break
        val (size, sizeLength) = vint(bytes, position + idLength, keepMarker = false) ?: break
        val start = position + idLength + sizeLength
        val unknown = size == (1L shl (7 * sizeLength)) - 1
        val end = if (unknown) until.toLong() else start + size
        val complete = end <= bytes.size && end <= until
        yield(Ebml(id, start, minOf(end, limit.toLong()).toInt(), complete))
        if (!complete) break
        position = end.toInt()
    }
}

private fun matroska(bytes: ByteArray): MediaTechnical? {
    val top = ebml(bytes, 0, bytes.size).toList()
    val segment = top.firstOrNull { it.id == 0x18538067L } ?: return null
    for (child in ebml(bytes, segment.from, Int.MAX_VALUE)) {
        if (child.id == 0x1F43B675L) return null
        if (child.id != 0x1654AE6BL) continue
        if (!child.complete) return null
        val tracks = ebml(bytes, child.from, child.until).filter { it.id == 0xAEL && it.complete }
            .mapNotNull { matroskaTrack(bytes, it) }.toList()
        return technical(tracks, tracksComplete = true, matroska = true)
    }
    return null
}

private fun matroskaTrack(bytes: ByteArray, entry: Ebml): Track? {
    var type: Int? = null
    var codec = ""
    var language: String? = null
    var bcp47: String? = null
    var name: String? = null
    var forced = false
    var width: Int? = null
    var height: Int? = null
    var stereo: Int? = null
    var transfer: Int? = null
    var vision: DolbyVision? = null
    var channels: Int? = null
    fun text(element: Ebml) = String(bytes, element.from, element.until - element.from, Charsets.UTF_8).trimEnd('\u0000')
    fun number(element: Ebml) = if (element.until - element.from in 1..8) bytes.unsigned(element.from, element.until - element.from) else null
    for (element in ebml(bytes, entry.from, entry.until)) {
        if (!element.complete) return null
        when (element.id) {
            0x83L -> type = number(element)?.toInt()
            0x86L -> codec = text(element)
            0x22B59CL -> language = text(element)
            0x22B59DL -> bcp47 = text(element)
            0x536EL -> name = text(element)
            0x55AAL -> forced = number(element) == 1L
            0xE0L -> for (video in ebml(bytes, element.from, element.until)) when (video.id) {
                0xB0L -> width = number(video)?.toInt()
                0xBAL -> height = number(video)?.toInt()
                0x53B8L -> stereo = number(video)?.toInt()
                0x55B0L -> for (colour in ebml(bytes, video.from, video.until)) {
                    if (colour.id == 0x55BAL) transfer = number(colour)?.toInt()
                }
            }
            0xE1L -> for (audio in ebml(bytes, element.from, element.until)) {
                if (audio.id == 0x9FL) channels = number(audio)?.toInt()
            }
            0x41E4L -> {
                var addType: Long? = null
                var extra: Ebml? = null
                for (mapping in ebml(bytes, element.from, element.until)) when (mapping.id) {
                    0x41E7L -> addType = number(mapping)
                    0x41EDL -> extra = mapping
                }
                val data = extra
                if ((addType == 0x64766343L || addType == 0x64767643L) && data != null && data.complete)
                    vision = dolbyVision(bytes, data.from, data.until)
            }
        }
    }
    return Track(type ?: return null, codec, bcp47 ?: language, name, forced, width, height, stereo, transfer,
        vision, channels)
}

// ISO base media (MP4, MOV)

private data class Box(val type: String, val from: Int, val until: Int, val complete: Boolean)

private fun boxes(bytes: ByteArray, from: Int, until: Int): Sequence<Box> = sequence {
    var position = from
    val limit = minOf(until, bytes.size)
    while (position <= limit - 8) {
        val declared = bytes.unsigned(position, 4)
        val header = if (declared == 1L) 16 else 8
        if (position > limit - header) break
        val size = when (declared) {
            0L -> (until - position).toLong()
            1L -> bytes.unsigned(position + 8, 8)
            else -> declared
        }
        if (size < header) break
        val end = position + size
        val complete = end <= limit
        yield(Box(String(bytes, position + 4, 4, Charsets.ISO_8859_1), position + header,
            minOf(end, limit.toLong()).toInt(), complete))
        if (!complete) break
        position = end.toInt()
    }
}

private fun isoMedia(bytes: ByteArray): MediaTechnical? {
    val movie = boxes(bytes, 0, bytes.size).firstOrNull { it.type == "moov" } ?: return null
    val tracks = mutableListOf<Track>()
    var complete = movie.complete
    for (box in boxes(bytes, movie.from, movie.until)) {
        if (!box.complete) {
            complete = false
            break
        }
        if (box.type == "trak") isoTrack(bytes, box)?.let(tracks::add)
    }
    return technical(tracks, complete, matroska = false)
}

private fun isoTrack(bytes: ByteArray, trak: Box): Track? {
    val media = boxes(bytes, trak.from, trak.until).firstOrNull { it.type == "mdia" } ?: return null
    val parts = boxes(bytes, media.from, media.until).toList()
    val handler = parts.firstOrNull { it.type == "hdlr" }?.takeIf { it.until - it.from >= 12 }
        ?.let { String(bytes, it.from + 8, 4, Charsets.ISO_8859_1) } ?: return null
    val type = when (handler) {
        "vide" -> VIDEO
        "soun" -> AUDIO
        "subt", "sbtl", "text", "clcp" -> SUBTITLE
        else -> return null
    }
    val language = parts.firstOrNull { it.type == "mdhd" }?.let { header ->
        val offset = header.from + if (bytes[header.from].toInt() == 1) 32 else 20
        if (offset + 2 > header.until) null else {
            val packed = bytes.unsigned(offset, 2).toInt()
            String(charArrayOf(((packed shr 10) and 31) .plus(0x60).toChar(),
                ((packed shr 5) and 31).plus(0x60).toChar(), (packed and 31).plus(0x60).toChar()))
                .takeIf { it.all { char -> char in 'a'..'z' } }
        }
    }
    val information = parts.firstOrNull { it.type == "minf" } ?: return null
    val table = boxes(bytes, information.from, information.until).firstOrNull { it.type == "stbl" } ?: return null
    val description = boxes(bytes, table.from, table.until).firstOrNull { it.type == "stsd" } ?: return null
    val entry = boxes(bytes, description.from + 8, description.until).firstOrNull() ?: return null
    if (!entry.complete) return null
    var width: Int? = null
    var height: Int? = null
    var transfer: Int? = null
    var vision: DolbyVision? = null
    var channels: Int? = null
    var objectType: Int? = null
    when (type) {
        VIDEO -> if (entry.until - entry.from >= 78) {
            width = bytes.unsigned(entry.from + 24, 2).toInt()
            height = bytes.unsigned(entry.from + 26, 2).toInt()
            for (child in boxes(bytes, entry.from + 78, entry.until)) when (child.type) {
                "colr" -> if (child.until - child.from >= 10 &&
                    String(bytes, child.from, 4, Charsets.ISO_8859_1) == "nclx"
                ) transfer = bytes.unsigned(child.from + 6, 2).toInt()
                "dvcC", "dvvC", "dvwC" -> vision = dolbyVision(bytes, child.from, child.until)
            }
        }
        AUDIO -> if (entry.until - entry.from >= 28) {
            val version = bytes.unsigned(entry.from + 8, 2).toInt()
            if (version <= 1) channels = bytes.unsigned(entry.from + 16, 2).toInt()
            if (version == 0) boxes(bytes, entry.from + 28, entry.until).firstOrNull { it.type == "esds" }
                ?.let { objectType = esdsObjectType(bytes, it) }
        }
    }
    return Track(type, entry.type, language, null, false, width, height, null, transfer, vision, channels, objectType)
}

private fun esdsObjectType(bytes: ByteArray, box: Box): Int? {
    var position = box.from + 4
    fun descriptor(expected: Int): Boolean {
        if (position >= box.until || (bytes[position].toInt() and 0xff) != expected) return false
        position++
        repeat(4) {
            if (position >= box.until) return false
            val more = bytes[position].toInt() and 0x80 != 0
            position++
            if (!more) return true
        }
        return true
    }
    if (!descriptor(0x03) || position + 3 > box.until) return null
    val flags = bytes[position + 2].toInt() and 0xff
    position += 3
    if (flags and 0x80 != 0) position += 2
    if (flags and 0x40 != 0) {
        if (position >= box.until) return null
        position += 1 + (bytes[position].toInt() and 0xff)
    }
    if (flags and 0x20 != 0) position += 2
    if (!descriptor(0x04) || position >= box.until) return null
    return bytes[position].toInt() and 0xff
}
