package com.orion.hometheater.playback

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.orion.hometheater.R
import com.orion.playback.PlaybackErrorKind
import com.orion.playback.TrackInfo
import com.orion.playback.TrackSupport
import com.orion.playback.capability.Issue
import com.orion.playback.capability.IssueKind
import com.orion.playback.capability.OutputDevice
import com.orion.playback.capability.Passthrough
import com.orion.scanner.HdrFormat
import java.util.Locale

internal fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
}

internal fun languageLabel(code: String?): String? {
    if (code.isNullOrBlank()) return null
    val locale = Locale.forLanguageTag(code)
    return locale.getDisplayLanguage(Locale.getDefault()).takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
        ?.replaceFirstChar { it.titlecase(Locale.getDefault()) } ?: code
}

/** Technical format names; they are not translated. */
internal fun codecLabel(mime: String?): String? = when (mime) {
    null -> null
    "audio/ac3" -> "Dolby Digital"
    "audio/eac3" -> "Dolby Digital Plus"
    "audio/eac3-joc" -> "Dolby Digital Plus · Atmos"
    "audio/true-hd" -> "Dolby TrueHD"
    "audio/ac4" -> "Dolby AC-4"
    "audio/vnd.dts" -> "DTS"
    "audio/vnd.dts.hd" -> "DTS-HD"
    "audio/vnd.dts.uhd;profile=p2" -> "DTS:X"
    "audio/mp4a-latm" -> "AAC"
    "audio/flac" -> "FLAC"
    "audio/opus" -> "Opus"
    "audio/vorbis" -> "Vorbis"
    "audio/mpeg", "audio/mpeg-L2" -> "MPEG Audio"
    "audio/raw" -> "PCM"
    "application/x-subrip" -> "SRT"
    "text/x-ssa" -> "SSA/ASS"
    "application/pgs" -> "PGS"
    "application/vobsub" -> "VobSub"
    "text/vtt" -> "WebVTT"
    "application/ttml+xml" -> "TTML"
    "application/dvbsubs" -> "DVB"
    "application/cea-608", "application/cea-708" -> "CEA"
    else -> mime.substringAfter('/').uppercase(Locale.ROOT)
}

@Composable
internal fun trackLabel(track: TrackInfo, index: Int): String {
    val parts = mutableListOf<String>()
    parts += languageLabel(track.language) ?: track.label ?: stringResource(R.string.player_track_number, index + 1)
    if (track.language != null) track.label?.let { parts += it }
    codecLabel(track.codec)?.let { parts += it }
    track.channels?.let { parts += channelLabel(it) }
    if (track.forced) parts += stringResource(R.string.player_track_forced)
    if (track.external) parts += stringResource(R.string.player_track_external)
    if (track.passthrough) parts += stringResource(R.string.player_track_passthrough)
    when (track.support) {
        TrackSupport.SUPPORTED -> Unit
        TrackSupport.EXCEEDS_CAPABILITIES -> parts += stringResource(R.string.player_track_exceeds)
        TrackSupport.UNSUPPORTED -> parts += stringResource(R.string.player_track_unsupported)
    }
    return (if (track.selected) "✓ " else "") + parts.distinct().joinToString(" · ")
}

private fun channelLabel(channels: Int) = when (channels) {
    1 -> "1.0"
    2 -> "2.0"
    6 -> "5.1"
    8 -> "7.1"
    else -> "${channels}ch"
}

internal fun hdrLabel(format: HdrFormat) = when (format) {
    HdrFormat.HDR10 -> "HDR10"
    HdrFormat.HDR10_PLUS -> "HDR10+"
    HdrFormat.DOLBY_VISION -> "Dolby Vision"
    HdrFormat.HLG -> "HLG"
}

internal fun passthroughLabel(format: Passthrough) = when (format) {
    Passthrough.AC3 -> "Dolby Digital"
    Passthrough.EAC3 -> "Dolby Digital Plus"
    Passthrough.EAC3_JOC -> "Dolby Digital Plus · Atmos"
    Passthrough.DTS -> "DTS"
    Passthrough.DTS_HD -> "DTS-HD"
    Passthrough.DTS_UHD -> "DTS:X (UHD)"
    Passthrough.TRUEHD -> "Dolby TrueHD"
}

@Composable
internal fun outputLabel(device: OutputDevice) = stringResource(when (device) {
    OutputDevice.HDMI -> R.string.player_output_hdmi
    OutputDevice.HDMI_ARC -> R.string.player_output_arc
    OutputDevice.HDMI_EARC -> R.string.player_output_earc
    OutputDevice.BUILTIN_SPEAKER -> R.string.player_output_speaker
    OutputDevice.USB -> R.string.player_output_usb
    OutputDevice.BLUETOOTH -> R.string.player_output_bluetooth
    OutputDevice.LINE -> R.string.player_output_line
    OutputDevice.OTHER -> R.string.player_output_other
})

@Composable
internal fun issueText(issue: Issue): String {
    val subject = issue.subject.orEmpty()
    return when (issue.kind) {
        IssueKind.VIDEO_CODEC_UNSUPPORTED -> stringResource(R.string.issue_video_codec, subject)
        IssueKind.VIDEO_SOFTWARE_DECODING -> stringResource(R.string.issue_software_decoding, subject)
        IssueKind.RESOLUTION_EXCEEDS_DECODER -> stringResource(R.string.issue_resolution_decoder, subject)
        IssueKind.RESOLUTION_EXCEEDS_DISPLAY -> stringResource(R.string.issue_resolution_display, subject)
        IssueKind.HDR_DISPLAY_UNSUPPORTED -> stringResource(R.string.issue_hdr_display, hdrName(subject))
        IssueKind.HDR_DECODER_UNSUPPORTED -> stringResource(R.string.issue_hdr_decoder, hdrName(subject))
        IssueKind.DOLBY_VISION_FALLBACK -> stringResource(R.string.issue_dv_fallback)
        IssueKind.DOLBY_VISION_PROFILE_7 -> stringResource(R.string.issue_dv_profile7)
        IssueKind.DOLBY_VISION_BASE_LAYER_ONLY -> stringResource(R.string.issue_dv_base_layer_only)
        IssueKind.HDR10_PLUS_AS_HDR10 -> stringResource(R.string.issue_hdr10plus)
        IssueKind.MVC_AS_2D -> stringResource(R.string.issue_mvc)
        IssueKind.STEREO_FRAME_PACKED -> stringResource(R.string.issue_stereo_packed)
        IssueKind.AUDIO_PASSTHROUGH_UNAVAILABLE -> stringResource(R.string.issue_passthrough, audioName(subject))
        IssueKind.AUDIO_CORE_ONLY -> stringResource(R.string.issue_audio_core, audioName(subject))
        IssueKind.AUDIO_UNSUPPORTED -> stringResource(R.string.issue_audio_unsupported, audioName(subject))
        IssueKind.NO_PLAYABLE_AUDIO -> stringResource(R.string.issue_no_audio)
        IssueKind.CONTAINER_STREAM_UNSUPPORTED -> stringResource(R.string.issue_container_stream, subject)
        IssueKind.DISC_MENUS_UNAVAILABLE -> stringResource(R.string.issue_disc_menus)
        IssueKind.BDJ_UNAVAILABLE -> stringResource(R.string.issue_bdj)
        IssueKind.TECHNICAL_DATA_MISSING -> stringResource(R.string.issue_no_technical)
    }
}

private fun hdrName(subject: String) = HdrFormat.entries.firstOrNull { it.name == subject }?.let(::hdrLabel) ?: subject

private fun audioName(subject: String) = when (subject) {
    "DOLBY_ATMOS" -> "Dolby Atmos"
    "DTS_X" -> "DTS:X"
    "DTS_HD_MA" -> "DTS-HD MA"
    "DTS_HD_HRA" -> "DTS-HD HRA"
    "DOLBY_TRUEHD" -> "Dolby TrueHD"
    "DOLBY_DIGITAL_PLUS" -> "Dolby Digital Plus"
    "DOLBY_DIGITAL" -> "Dolby Digital"
    "DTS" -> "DTS"
    else -> subject
}

@Composable
internal fun errorText(kind: PlaybackErrorKind): String = stringResource(when (kind) {
    PlaybackErrorKind.SOURCE -> R.string.player_error_source
    PlaybackErrorKind.NETWORK -> R.string.player_error_network
    PlaybackErrorKind.CONTAINER -> R.string.player_error_container
    PlaybackErrorKind.VIDEO_UNSUPPORTED -> R.string.player_error_video
    PlaybackErrorKind.AUDIO_UNSUPPORTED -> R.string.player_error_audio
    PlaybackErrorKind.DECODER -> R.string.player_error_decoder
    PlaybackErrorKind.PROTECTED -> R.string.player_error_protected
    PlaybackErrorKind.UNKNOWN -> R.string.player_error_unknown
})
