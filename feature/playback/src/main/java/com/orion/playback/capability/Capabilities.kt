package com.orion.playback.capability

import com.orion.playback.ContainerKind
import com.orion.scanner.AudioFormat
import com.orion.scanner.HdrFormat
import com.orion.scanner.MediaTechnical
import com.orion.scanner.Stereo3d
import com.orion.scanner.VideoCodec

data class VideoDecoder(
    val codec: VideoCodec,
    val name: String,
    val hardware: Boolean,
    val maxWidth: Int?,
    val maxHeight: Int?,
    /** HDR formats the decoder declares through its profiles. */
    val hdr: Set<HdrFormat>,
    /** Dolby Vision profiles declared by a Dolby Vision decoder (4, 5, 7, 8, 9, 10). */
    val dolbyVisionProfiles: Set<Int> = emptySet(),
)

data class DisplayMode(val id: Int, val width: Int, val height: Int, val refreshRate: Float)

data class DisplayCapabilities(
    val modes: List<DisplayMode>,
    val currentModeId: Int?,
    val hdr: Set<HdrFormat>,
)

enum class OutputDevice { HDMI, HDMI_ARC, HDMI_EARC, BUILTIN_SPEAKER, USB, BLUETOOTH, LINE, OTHER }

/** Bitstream formats the current audio route accepts without decoding. */
enum class Passthrough { AC3, EAC3, EAC3_JOC, DTS, DTS_HD, DTS_UHD, TRUEHD }

data class AudioCapabilities(
    val devices: Set<OutputDevice>,
    val passthrough: Set<Passthrough>,
    val maxPcmChannels: Int,
    /** Formats the device can decode to PCM (MediaCodec audio decoders). */
    val decoders: Set<AudioFormat>,
)

data class DeviceProfile(
    val sdk: Int,
    val video: List<VideoDecoder>,
    val display: DisplayCapabilities,
    val audio: AudioCapabilities,
    val tunneling: Boolean,
)

enum class Severity { INFO, WARNING, BLOCKING }

enum class IssueKind {
    VIDEO_CODEC_UNSUPPORTED,
    VIDEO_SOFTWARE_DECODING,
    RESOLUTION_EXCEEDS_DECODER,
    RESOLUTION_EXCEEDS_DISPLAY,
    HDR_DISPLAY_UNSUPPORTED,
    HDR_DECODER_UNSUPPORTED,
    DOLBY_VISION_FALLBACK,
    DOLBY_VISION_PROFILE_7,
    DOLBY_VISION_BASE_LAYER_ONLY,
    HDR10_PLUS_AS_HDR10,
    MVC_AS_2D,
    STEREO_FRAME_PACKED,
    AUDIO_PASSTHROUGH_UNAVAILABLE,
    AUDIO_CORE_ONLY,
    AUDIO_UNSUPPORTED,
    NO_PLAYABLE_AUDIO,
    CONTAINER_STREAM_UNSUPPORTED,
    DISC_MENUS_UNAVAILABLE,
    BDJ_UNAVAILABLE,
    TECHNICAL_DATA_MISSING,
}

data class Issue(val kind: IssueKind, val severity: Severity, val subject: String? = null)

data class Compatibility(val issues: List<Issue>) {
    val playable: Boolean get() = issues.none { it.severity == Severity.BLOCKING }
}

/**
 * Compares what is known about a file with the device. Container, codec, profile and output path are
 * judged separately; unknown properties are reported as missing, never assumed supported.
 */
object CapabilityResolver {
    fun resolve(
        technical: MediaTechnical,
        container: ContainerKind,
        device: DeviceProfile,
        passthroughEnabled: Boolean,
        discMenus: Boolean = false,
        mvcDependentView: Boolean = false,
        dolbyVisionProfile: Int? = null,
        bdj: Boolean = false,
        separateDolbyVisionEnhancement: Boolean = false,
    ): Compatibility {
        val issues = mutableListOf<Issue>()
        if (technical.isEmpty) issues += Issue(IssueKind.TECHNICAL_DATA_MISSING, Severity.INFO)
        val codec = technical.videoCodec
        val transport = container == ContainerKind.M2TS || container == ContainerKind.TS ||
            container == ContainerKind.BLURAY_FOLDER || container == ContainerKind.BLURAY_ISO
        if (codec != null) {
            val decoders = device.video.filter { it.codec == codec }
            if (decoders.isEmpty()) {
                issues += Issue(IssueKind.VIDEO_CODEC_UNSUPPORTED, Severity.BLOCKING, codec.name)
            } else {
                val width = technical.width
                val height = technical.height
                val fitting = decoders.filter { decoder ->
                    (width == null || decoder.maxWidth == null || width <= decoder.maxWidth) &&
                        (height == null || decoder.maxHeight == null || height <= decoder.maxHeight)
                }
                if (fitting.isEmpty()) issues += Issue(IssueKind.RESOLUTION_EXCEEDS_DECODER, Severity.BLOCKING,
                    listOfNotNull(width, height).joinToString("×"))
                else if (fitting.none { it.hardware }) issues += Issue(IssueKind.VIDEO_SOFTWARE_DECODING, Severity.WARNING, codec.name)
                hdr(technical, decoders, device, dolbyVisionProfile, issues)
            }
        }
        val displayMax = device.display.modes.maxByOrNull { it.width * it.height }
        if (displayMax != null && technical.height != null && technical.height!! > displayMax.height + 16) {
            issues += Issue(IssueKind.RESOLUTION_EXCEEDS_DISPLAY, Severity.INFO, "${displayMax.width}×${displayMax.height}")
        }
        when (technical.stereo3d) {
            Stereo3d.MVC -> issues += Issue(IssueKind.MVC_AS_2D, Severity.WARNING)
            Stereo3d.SIDE_BY_SIDE, Stereo3d.TOP_BOTTOM -> issues += Issue(IssueKind.STEREO_FRAME_PACKED, Severity.INFO)
            else -> if (mvcDependentView) issues += Issue(IssueKind.MVC_AS_2D, Severity.WARNING)
        }
        if (discMenus) issues += Issue(IssueKind.DISC_MENUS_UNAVAILABLE, Severity.INFO)
        if (bdj) issues += Issue(IssueKind.BDJ_UNAVAILABLE, Severity.INFO)
        if (separateDolbyVisionEnhancement) issues += Issue(IssueKind.DOLBY_VISION_BASE_LAYER_ONLY, Severity.WARNING)
        audio(technical, transport, device, passthroughEnabled, issues)
        return Compatibility(issues.distinct())
    }

    private fun hdr(
        technical: MediaTechnical,
        decoders: List<VideoDecoder>,
        device: DeviceProfile,
        dolbyVisionProfile: Int?,
        issues: MutableList<Issue>,
    ) {
        val formats = technical.hdr
        if (formats.isEmpty()) return
        val display = device.display.hdr
        if (HdrFormat.DOLBY_VISION in formats) {
            val dvDecoders = device.video.filter { HdrFormat.DOLBY_VISION in it.hdr }
            when {
                dvDecoders.isEmpty() -> issues += Issue(IssueKind.DOLBY_VISION_FALLBACK, Severity.WARNING)
                dolbyVisionProfile != null && dvDecoders.none { dolbyVisionProfile in it.dolbyVisionProfiles } ->
                    issues += Issue(IssueKind.DOLBY_VISION_FALLBACK, Severity.WARNING, "P$dolbyVisionProfile")
            }
            if (dolbyVisionProfile == 7) issues += Issue(IssueKind.DOLBY_VISION_PROFILE_7, Severity.WARNING)
            if (HdrFormat.DOLBY_VISION !in display) {
                issues += Issue(IssueKind.HDR_DISPLAY_UNSUPPORTED, Severity.WARNING, HdrFormat.DOLBY_VISION.name)
            }
        }
        for (format in formats - HdrFormat.DOLBY_VISION) {
            if (decoders.none { format in it.hdr || (format == HdrFormat.HDR10_PLUS && HdrFormat.HDR10 in it.hdr) }) {
                issues += Issue(IssueKind.HDR_DECODER_UNSUPPORTED, Severity.WARNING, format.name)
            }
            when {
                format == HdrFormat.HDR10_PLUS && HdrFormat.HDR10_PLUS !in display && HdrFormat.HDR10 in display ->
                    issues += Issue(IssueKind.HDR10_PLUS_AS_HDR10, Severity.INFO)
                format !in display && !(format == HdrFormat.HDR10_PLUS && HdrFormat.HDR10 in display) ->
                    issues += Issue(IssueKind.HDR_DISPLAY_UNSUPPORTED, Severity.WARNING, format.name)
            }
        }
    }

    private fun audio(
        technical: MediaTechnical,
        transport: Boolean,
        device: DeviceProfile,
        passthroughEnabled: Boolean,
        issues: MutableList<Issue>,
    ) {
        val tracks = technical.audioTracks.map { it.formats }.ifEmpty {
            if (technical.audioLabels.isEmpty()) emptyList() else listOf(technical.audioLabels)
        }
        if (tracks.isEmpty()) return
        val passthrough = if (passthroughEnabled) device.audio.passthrough else emptySet()
        var playable = 0
        for (formats in tracks) {
            val main = primary(formats) ?: continue
            val bitstream = bitstreamOf(main, formats)
            val coreOnly = transport && main == AudioFormat.DOLBY_TRUEHD && Passthrough.TRUEHD !in passthrough
            val direct = !coreOnly && bitstream != null && bitstream in passthrough
            when {
                direct -> playable++
                !coreOnly && (main in device.audio.decoders || main in alwaysDecodable) -> {
                    playable++
                    if (bitstream != null && passthroughEnabled && main in highDefinition) {
                        issues += Issue(IssueKind.AUDIO_PASSTHROUGH_UNAVAILABLE, Severity.INFO, main.name)
                    }
                    if (AudioFormat.DOLBY_ATMOS in formats || AudioFormat.DTS_X in formats) {
                        issues += Issue(IssueKind.AUDIO_PASSTHROUGH_UNAVAILABLE, Severity.INFO,
                            if (AudioFormat.DOLBY_ATMOS in formats) AudioFormat.DOLBY_ATMOS.name else AudioFormat.DTS_X.name)
                    }
                }
                core(main, transport)?.let { it in device.audio.decoders || bitstreamOf(it, emptySet()) in passthrough } == true -> {
                    playable++
                    issues += Issue(IssueKind.AUDIO_CORE_ONLY, Severity.WARNING, main.name)
                }
                else -> issues += Issue(IssueKind.AUDIO_UNSUPPORTED, Severity.WARNING, main.name)
            }
        }
        if (playable == 0) issues += Issue(IssueKind.NO_PLAYABLE_AUDIO, Severity.WARNING)
    }

    private val alwaysDecodable = setOf(AudioFormat.AAC, AudioFormat.MP3, AudioFormat.OPUS, AudioFormat.VORBIS,
        AudioFormat.FLAC, AudioFormat.PCM)
    private val highDefinition = setOf(AudioFormat.DOLBY_TRUEHD, AudioFormat.DTS_HD_MA, AudioFormat.DTS_HD_HRA,
        AudioFormat.DTS_X, AudioFormat.DOLBY_ATMOS)

    /** The carrier codec of a track: Atmos and DTS:X are extensions of another format. */
    fun primary(formats: Set<AudioFormat>): AudioFormat? {
        val order = listOf(AudioFormat.DOLBY_TRUEHD, AudioFormat.DTS_HD_MA, AudioFormat.DTS_HD_HRA, AudioFormat.DOLBY_DIGITAL_PLUS,
            AudioFormat.DTS, AudioFormat.DOLBY_DIGITAL, AudioFormat.FLAC, AudioFormat.PCM, AudioFormat.AAC, AudioFormat.OPUS,
            AudioFormat.VORBIS, AudioFormat.MP3)
        return order.firstOrNull { it in formats } ?: when {
            AudioFormat.DTS_X in formats -> AudioFormat.DTS_HD_MA
            AudioFormat.DOLBY_ATMOS in formats -> AudioFormat.DOLBY_TRUEHD
            else -> null
        }
    }

    fun bitstreamOf(main: AudioFormat, formats: Set<AudioFormat>): Passthrough? = when (main) {
        AudioFormat.DOLBY_DIGITAL -> Passthrough.AC3
        AudioFormat.DOLBY_DIGITAL_PLUS -> if (AudioFormat.DOLBY_ATMOS in formats) Passthrough.EAC3_JOC else Passthrough.EAC3
        AudioFormat.DOLBY_TRUEHD -> Passthrough.TRUEHD
        AudioFormat.DTS -> Passthrough.DTS
        AudioFormat.DTS_HD_MA, AudioFormat.DTS_HD_HRA -> Passthrough.DTS_HD
        else -> null
    }

    /** Backward-compatible core carried inside a lossless or extended stream. */
    fun core(main: AudioFormat, transport: Boolean): AudioFormat? = when (main) {
        AudioFormat.DTS_HD_MA, AudioFormat.DTS_HD_HRA, AudioFormat.DTS_X -> AudioFormat.DTS
        AudioFormat.DOLBY_TRUEHD -> if (transport) AudioFormat.DOLBY_DIGITAL else null
        else -> null
    }
}
