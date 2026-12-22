package com.orion.scanner

import java.util.Locale

enum class VideoCodec { H264, HEVC, AV1, VP9, VP8, MPEG2, MPEG4, VC1 }
enum class HdrFormat { HDR10, HDR10_PLUS, DOLBY_VISION, HLG }
enum class Stereo3d { SIDE_BY_SIDE, TOP_BOTTOM, MVC, UNSPECIFIED }
enum class AudioFormat {
    DOLBY_ATMOS, DTS_X, DTS_HD_MA, DOLBY_TRUEHD, DTS_HD_HRA, DTS, DOLBY_DIGITAL_PLUS, DOLBY_DIGITAL,
    AAC, FLAC, PCM, OPUS, VORBIS, MP3,
}
enum class TechnicalOrigin { CONTAINER, NFO, FILE_NAME }
enum class Resolution { SD, HD, FULL_HD, UHD_4K, UHD_8K }

data class AudioTrackInfo(
    val formats: Set<AudioFormat> = emptySet(),
    val channels: Int? = null,
    val language: String? = null,
)

data class SubtitleTrackInfo(
    val language: String? = null,
    val format: String? = null,
    val forced: Boolean = false,
)

/** Only characteristics read from the file, its NFO or explicit file name labels; unknown values stay empty. */
data class MediaTechnical(
    val width: Int? = null,
    val height: Int? = null,
    val videoCodec: VideoCodec? = null,
    val stereo3d: Stereo3d? = null,
    val hdr: Set<HdrFormat> = emptySet(),
    val audioTracks: List<AudioTrackInfo> = emptyList(),
    val subtitleTracks: List<SubtitleTrackInfo> = emptyList(),
    val audioLabels: Set<AudioFormat> = emptySet(),
    val origins: Set<TechnicalOrigin> = emptySet(),
) {
    val resolution: Resolution?
        get() {
            val byWidth = width?.let {
                when {
                    it >= 7000 -> Resolution.UHD_8K
                    it >= 3200 -> Resolution.UHD_4K
                    it >= 1800 -> Resolution.FULL_HD
                    it >= 1200 -> Resolution.HD
                    else -> Resolution.SD
                }
            }
            val byHeight = height?.let {
                when {
                    it >= 4000 -> Resolution.UHD_8K
                    it >= 2000 -> Resolution.UHD_4K
                    it >= 1000 -> Resolution.FULL_HD
                    it >= 700 -> Resolution.HD
                    else -> Resolution.SD
                }
            }
            return listOfNotNull(byWidth, byHeight).maxOrNull()
        }

    val audioFormats: Set<AudioFormat>
        get() = audioTracks.flatMapTo(sortedSetOf()) { it.formats } + audioLabels

    val audioLanguages: Set<String>
        get() = audioTracks.mapNotNullTo(sortedSetOf()) { it.language }

    val subtitleLanguages: Set<String>
        get() = subtitleTracks.mapNotNullTo(sortedSetOf()) { it.language }

    val isEmpty: Boolean get() = origins.isEmpty()

    /** Keeps this value as the more reliable one and fills gaps from [other]. */
    fun orElse(other: MediaTechnical): MediaTechnical {
        if (other.isEmpty) return this
        if (isEmpty) return other
        val extraAudio = if (audioTracks.isNotEmpty() && other.audioTracks.isNotEmpty())
            other.audioTracks.flatMapTo(mutableSetOf()) { it.formats } else emptySet()
        return MediaTechnical(
            width = width ?: other.width.takeIf { height == null },
            height = height ?: other.height.takeIf { width == null },
            videoCodec = videoCodec ?: other.videoCodec,
            stereo3d = stereo3d ?: other.stereo3d,
            hdr = hdr + other.hdr,
            audioTracks = audioTracks.ifEmpty { other.audioTracks },
            subtitleTracks = subtitleTracks.ifEmpty { other.subtitleTracks },
            audioLabels = audioLabels + other.audioLabels + (extraAudio - audioFormats),
            origins = origins + other.origins,
        )
    }

    companion object {
        fun read(name: String, head: ByteArray, nfo: NfoMetadata?): MediaTechnical =
            (containerTechnical(head) ?: MediaTechnical())
                .orElse(nfo?.let { nfoTechnical(it.streams) } ?: MediaTechnical())
                .orElse(fileNameTechnical(name.substringBeforeLast('.')))
    }
}

fun normalizeLanguage(value: String?): String? {
    val code = value?.trim()?.lowercase(Locale.ROOT)?.substringBefore('-')?.substringBefore('_') ?: return null
    if (code in setOf("", "und", "zxx", "mis", "unk", "mul")) return null
    val result = when (code.length) {
        2 -> runCatching { Locale(code).isO3Language }.getOrNull()
        3 -> bibliographic[code] ?: code
        else -> null
    }
    return result?.takeIf { it.matches(Regex("[a-z]{3}")) }
}

private val bibliographic = mapOf(
    "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "chi" to "zho", "cze" to "ces",
    "dut" to "nld", "fre" to "fra", "geo" to "kat", "ger" to "deu", "gre" to "ell", "ice" to "isl",
    "mac" to "mkd", "mao" to "mri", "may" to "msa", "per" to "fas", "rum" to "ron", "slo" to "slk",
    "tib" to "bod", "wel" to "cym",
)

internal fun nfoTechnical(streams: List<NfoStream>): MediaTechnical? {
    if (streams.isEmpty()) return null
    val video = streams.firstOrNull { it.type == "video" }?.fields.orEmpty()
    val hdrType = video["hdrtype"]?.lowercase(Locale.ROOT).orEmpty()
    val stereo = video["stereomode"]?.lowercase(Locale.ROOT)
    val audio = streams.filter { it.type == "audio" }.map { stream ->
        AudioTrackInfo(audioCodec(stream.fields["codec"]), stream.fields["channels"]?.toIntOrNull()?.takeIf { it in 1..32 },
            normalizeLanguage(stream.fields["language"]))
    }
    val subtitles = streams.filter { it.type == "subtitle" }.map {
        SubtitleTrackInfo(normalizeLanguage(it.fields["language"]))
    }
    return MediaTechnical(
        width = video["width"]?.toIntOrNull()?.takeIf { it in 16..16384 },
        height = video["height"]?.toIntOrNull()?.takeIf { it in 16..16384 },
        videoCodec = videoCodec(video["codec"]),
        stereo3d = when {
            stereo.isNullOrBlank() || stereo == "mono" -> null
            stereo.contains("left_right") || stereo.contains("right_left") -> Stereo3d.SIDE_BY_SIDE
            stereo.contains("top_bottom") || stereo.contains("bottom_top") -> Stereo3d.TOP_BOTTOM
            stereo.startsWith("block_") -> Stereo3d.MVC
            else -> Stereo3d.UNSPECIFIED
        },
        hdr = buildSet {
            if ("dolbyvision" in hdrType || "dolby vision" in hdrType) add(HdrFormat.DOLBY_VISION)
            if ("hdr10plus" in hdrType || "hdr10+" in hdrType) add(HdrFormat.HDR10_PLUS)
            else if ("hdr10" in hdrType) add(HdrFormat.HDR10)
            if ("hlg" in hdrType) add(HdrFormat.HLG)
        },
        audioTracks = audio,
        subtitleTracks = subtitles,
        origins = setOf(TechnicalOrigin.NFO),
    )
}

private fun videoCodec(value: String?): VideoCodec? = when (value?.lowercase(Locale.ROOT)?.trim()) {
    null, "" -> null
    "h264", "avc", "avc1", "x264" -> VideoCodec.H264
    "hevc", "h265", "hvc1", "hev1", "x265" -> VideoCodec.HEVC
    "av1", "av01" -> VideoCodec.AV1
    "vp9" -> VideoCodec.VP9
    "vp8" -> VideoCodec.VP8
    "mpeg2video", "mpeg2" -> VideoCodec.MPEG2
    "mpeg4", "xvid", "divx", "dx50" -> VideoCodec.MPEG4
    "vc1", "wvc1" -> VideoCodec.VC1
    else -> null
}

private fun audioCodec(value: String?): Set<AudioFormat> {
    val codec = value?.lowercase(Locale.ROOT)?.trim().orEmpty()
    if (codec.isEmpty()) return emptySet()
    return buildSet {
        if ("atmos" in codec) add(AudioFormat.DOLBY_ATMOS)
        if ("dtsx" in codec || "dts_x" in codec || "dts:x" in codec || "dts-x" in codec) add(AudioFormat.DTS_X)
        when {
            codec.startsWith("truehd") -> add(AudioFormat.DOLBY_TRUEHD)
            codec.startsWith("dtshd_ma") || codec.startsWith("dts-hd ma") -> add(AudioFormat.DTS_HD_MA)
            codec.startsWith("dtshd_hra") -> add(AudioFormat.DTS_HD_HRA)
            codec.startsWith("dca") || codec.startsWith("dts") -> add(AudioFormat.DTS)
            codec.startsWith("eac3") || codec.startsWith("ec-3") -> add(AudioFormat.DOLBY_DIGITAL_PLUS)
            codec.startsWith("ac3") || codec.startsWith("ac-3") -> add(AudioFormat.DOLBY_DIGITAL)
            codec.startsWith("aac") -> add(AudioFormat.AAC)
            codec.startsWith("flac") -> add(AudioFormat.FLAC)
            codec.startsWith("pcm") || codec == "lpcm" -> add(AudioFormat.PCM)
            codec.startsWith("opus") -> add(AudioFormat.OPUS)
            codec.startsWith("vorbis") -> add(AudioFormat.VORBIS)
            codec == "mp3" -> add(AudioFormat.MP3)
        }
    }
}

internal fun fileNameTechnical(stem: String): MediaTechnical {
    val text = stem.lowercase(Locale.ROOT)
    fun has(pattern: String) = Regex("(?<![a-z0-9])(?:$pattern)(?![a-z0-9])").containsMatchIn(text)
    val channels = "(?:[ ._-]?[0-9][ .][0-9])?"
    val height = when {
        has("4320p|8k") -> 4320
        has("2160p|4k|uhd") -> 2160
        has("1080p|1080i") -> 1080
        has("720p") -> 720
        has("576p|576i|480p|480i") -> 480
        else -> null
    }
    val codec = when {
        has("x265|h[ .]?265|hevc") -> VideoCodec.HEVC
        has("x264|h[ .]?264|avc") -> VideoCodec.H264
        has("av1") -> VideoCodec.AV1
        has("vp9") -> VideoCodec.VP9
        has("mpeg[ .-]?2") -> VideoCodec.MPEG2
        has("vc[ .-]?1") -> VideoCodec.VC1
        has("xvid|divx") -> VideoCodec.MPEG4
        else -> null
    }
    val hdr = buildSet {
        if (has("hdr10(?:\\+|plus)")) add(HdrFormat.HDR10_PLUS)
        if (Regex("(?<![a-z0-9])hdr10(?![a-z0-9+])").containsMatchIn(text)) add(HdrFormat.HDR10)
        if (has("dovi|dolby[ .-]?vision") ||
            has("dv") && has("hdr|hdr10|2160p|4k|uhd|hevc|x265|h[ .]?265")) add(HdrFormat.DOLBY_VISION)
        if (has("hlg")) add(HdrFormat.HLG)
    }
    val stereo = when {
        has("h?sbs|half[ .-]?sbs") -> Stereo3d.SIDE_BY_SIDE
        has("h?tab|h[ .-]?ou|half[ .-]?ou") -> Stereo3d.TOP_BOTTOM
        has("mvc") -> Stereo3d.MVC
        has("3d") -> Stereo3d.UNSPECIFIED
        else -> null
    }
    val audio = buildSet {
        if (has("atmos")) add(AudioFormat.DOLBY_ATMOS)
        if (has("dts[ .-]?x$channels")) add(AudioFormat.DTS_X)
        if (has("dts[ .-]?hd[ .-]?ma$channels|dts[ .-]?ma$channels")) add(AudioFormat.DTS_HD_MA)
        if (has("dts[ .-]?hd[ .-]?hra$channels|dts[ .-]?hra$channels")) add(AudioFormat.DTS_HD_HRA)
        if (has("true[ .-]?hd$channels")) add(AudioFormat.DOLBY_TRUEHD)
        if (none { it == AudioFormat.DTS_X || it == AudioFormat.DTS_HD_MA || it == AudioFormat.DTS_HD_HRA } &&
            has("dts$channels")) add(AudioFormat.DTS)
        if (has("ddp$channels|dd\\+$channels|e[ .-]?ac[ .-]?3$channels")) add(AudioFormat.DOLBY_DIGITAL_PLUS)
        if (has("dd[ ._-]?[0-9][ .][0-9]|ac[ .-]?3$channels")) add(AudioFormat.DOLBY_DIGITAL)
        if (has("aac$channels")) add(AudioFormat.AAC)
        if (has("flac$channels")) add(AudioFormat.FLAC)
        if (has("l?pcm$channels")) add(AudioFormat.PCM)
        if (has("opus$channels")) add(AudioFormat.OPUS)
    }
    val found = height != null || codec != null || hdr.isNotEmpty() || stereo != null || audio.isNotEmpty()
    return if (!found) MediaTechnical() else MediaTechnical(
        height = height, videoCodec = codec, stereo3d = stereo, hdr = hdr, audioLabels = audio,
        origins = setOf(TechnicalOrigin.FILE_NAME),
    )
}
