package com.orion.playback.android

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.orion.playback.capability.AudioCapabilities
import com.orion.playback.capability.DeviceProfile
import com.orion.playback.capability.DisplayCapabilities
import com.orion.playback.capability.DisplayMode
import com.orion.playback.capability.OutputDevice
import com.orion.playback.capability.Passthrough
import com.orion.playback.capability.VideoDecoder
import com.orion.playback.media3.Vc1Native
import com.orion.scanner.AudioFormat
import com.orion.scanner.HdrFormat
import com.orion.scanner.VideoCodec

/**
 * Reads decoders, display modes, HDR support and the audio route from public Android APIs. Nothing is
 * assumed from the manufacturer or model.
 */
@UnstableApi
object DeviceCapabilityProbe {
    fun probe(context: Context, display: Display?, requestedCodec: VideoCodec? = null): DeviceProfile {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        val video = codecs.flatMap(::videoDecoders)
        val vc1 = if (requestedCodec == VideoCodec.VC1 && Vc1Native.available) {
            listOf(VideoDecoder(VideoCodec.VC1, "FFmpeg VC-1", false, 4096, 2304, emptySet()))
        } else emptyList()
        return DeviceProfile(
            sdk = Build.VERSION.SDK_INT,
            video = video + vc1,
            display = display(display),
            audio = audio(context, codecs),
            tunneling = codecs.any { info ->
                info.supportedTypes.any { type ->
                    type.startsWith("video/") && runCatching {
                        info.getCapabilitiesForType(type).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)
                    }.getOrDefault(false)
                }
            },
        )
    }

    private val videoTypes = mapOf(
        "video/avc" to VideoCodec.H264,
        "video/hevc" to VideoCodec.HEVC,
        "video/av01" to VideoCodec.AV1,
        "video/x-vnd.on2.vp9" to VideoCodec.VP9,
        "video/x-vnd.on2.vp8" to VideoCodec.VP8,
        "video/mpeg2" to VideoCodec.MPEG2,
        "video/mp4v-es" to VideoCodec.MPEG4,
        "video/wvc1" to VideoCodec.VC1,
        "video/vc1" to VideoCodec.VC1,
    )

    private fun videoDecoders(info: MediaCodecInfo): List<VideoDecoder> = info.supportedTypes.mapNotNull { type ->
        val capabilities = runCatching { info.getCapabilitiesForType(type) }.getOrNull() ?: return@mapNotNull null
        val video = capabilities.videoCapabilities
        val profiles = capabilities.profileLevels.map { it.profile }.toSet()
        if (type == "video/dolby-vision") {
            val dv = buildSet {
                if (CodecProfileLevel.DolbyVisionProfileDvheDtr in profiles) add(4)
                if (CodecProfileLevel.DolbyVisionProfileDvheStn in profiles) add(5)
                if (CodecProfileLevel.DolbyVisionProfileDvheDtb in profiles) add(7)
                if (CodecProfileLevel.DolbyVisionProfileDvheSt in profiles) add(8)
                if (CodecProfileLevel.DolbyVisionProfileDvavSe in profiles) add(9)
                if (CodecProfileLevel.DolbyVisionProfileDvav110 in profiles) add(10)
            }
            val base = if (dv.any { it in setOf(9) } && dv.none { it in setOf(4, 5, 7, 8) }) VideoCodec.H264
            else if (10 in dv && dv.size == 1) VideoCodec.AV1 else VideoCodec.HEVC
            return@mapNotNull VideoDecoder(base, info.name, info.isHardwareAccelerated, video?.supportedWidths?.upper,
                video?.supportedHeights?.upper, setOf(HdrFormat.DOLBY_VISION), dv)
        }
        val codec = videoTypes[type] ?: return@mapNotNull null
        val hdr = buildSet {
            when (codec) {
                VideoCodec.HEVC -> {
                    if (CodecProfileLevel.HEVCProfileMain10HDR10 in profiles) add(HdrFormat.HDR10)
                    if (CodecProfileLevel.HEVCProfileMain10HDR10Plus in profiles) add(HdrFormat.HDR10_PLUS)
                    if (CodecProfileLevel.HEVCProfileMain10 in profiles) add(HdrFormat.HLG)
                }
                VideoCodec.VP9 -> {
                    if (CodecProfileLevel.VP9Profile2HDR in profiles) add(HdrFormat.HDR10)
                    if (CodecProfileLevel.VP9Profile2HDR10Plus in profiles) add(HdrFormat.HDR10_PLUS)
                }
                VideoCodec.AV1 -> {
                    if (CodecProfileLevel.AV1ProfileMain10HDR10 in profiles) add(HdrFormat.HDR10)
                    if (CodecProfileLevel.AV1ProfileMain10HDR10Plus in profiles) add(HdrFormat.HDR10_PLUS)
                    if (CodecProfileLevel.AV1ProfileMain10 in profiles) add(HdrFormat.HLG)
                }
                else -> Unit
            }
        }
        VideoDecoder(codec, info.name, info.isHardwareAccelerated, video?.supportedWidths?.upper, video?.supportedHeights?.upper, hdr)
    }

    @Suppress("DEPRECATION")
    private fun display(display: Display?): DisplayCapabilities {
        if (display == null) return DisplayCapabilities(emptyList(), null, emptySet())
        val modes = display.supportedModes.map { DisplayMode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
        val hdr = display.hdrCapabilities?.supportedHdrTypes?.toList()?.mapNotNull {
            when (it) {
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> HdrFormat.DOLBY_VISION
                Display.HdrCapabilities.HDR_TYPE_HDR10 -> HdrFormat.HDR10
                Display.HdrCapabilities.HDR_TYPE_HLG -> HdrFormat.HLG
                Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> HdrFormat.HDR10_PLUS
                else -> null
            }
        }?.toSet().orEmpty()
        return DisplayCapabilities(modes, display.mode.modeId, hdr)
    }

    private fun audio(context: Context, codecs: List<MediaCodecInfo>): AudioCapabilities {
        val manager = context.getSystemService(AudioManager::class.java)
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapTo(mutableSetOf()) {
            when (it.type) {
                AudioDeviceInfo.TYPE_HDMI -> OutputDevice.HDMI
                AudioDeviceInfo.TYPE_HDMI_ARC -> OutputDevice.HDMI_ARC
                AudioDeviceInfo.TYPE_HDMI_EARC -> OutputDevice.HDMI_EARC
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> OutputDevice.BUILTIN_SPEAKER
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> OutputDevice.USB
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> OutputDevice.BLUETOOTH
                AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_LINE_ANALOG -> OutputDevice.LINE
                else -> OutputDevice.OTHER
            }
        }
        val route = runCatching {
            androidx.media3.exoplayer.audio.AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null)
        }.getOrNull()
        val passthrough = buildSet {
            if (route != null) {
                if (route.supportsEncoding(C.ENCODING_AC3)) add(Passthrough.AC3)
                if (route.supportsEncoding(C.ENCODING_E_AC3)) add(Passthrough.EAC3)
                if (route.supportsEncoding(C.ENCODING_E_AC3_JOC)) add(Passthrough.EAC3_JOC)
                if (route.supportsEncoding(C.ENCODING_DTS)) add(Passthrough.DTS)
                if (route.supportsEncoding(C.ENCODING_DTS_HD)) add(Passthrough.DTS_HD)
                if (route.supportsEncoding(C.ENCODING_DTS_UHD_P2)) add(Passthrough.DTS_UHD)
                if (route.supportsEncoding(C.ENCODING_DOLBY_TRUEHD)) add(Passthrough.TRUEHD)
            }
        }
        val audioTypes = codecs.flatMap { it.supportedTypes.toList() }.toSet()
        val decoders = buildSet {
            if ("audio/ac3" in audioTypes) add(AudioFormat.DOLBY_DIGITAL)
            if ("audio/eac3" in audioTypes) add(AudioFormat.DOLBY_DIGITAL_PLUS)
            if ("audio/true-hd" in audioTypes) add(AudioFormat.DOLBY_TRUEHD)
            if ("audio/vnd.dts" in audioTypes) add(AudioFormat.DTS)
            if ("audio/vnd.dts.hd" in audioTypes) {
                add(AudioFormat.DTS_HD_MA)
                add(AudioFormat.DTS_HD_HRA)
            }
            if ("audio/mp4a-latm" in audioTypes) add(AudioFormat.AAC)
            if ("audio/flac" in audioTypes) add(AudioFormat.FLAC)
            if ("audio/opus" in audioTypes) add(AudioFormat.OPUS)
            if ("audio/vorbis" in audioTypes) add(AudioFormat.VORBIS)
            if ("audio/mpeg" in audioTypes) add(AudioFormat.MP3)
            if ("audio/raw" in audioTypes) add(AudioFormat.PCM)
        }
        return AudioCapabilities(devices, passthrough, route?.maxChannelCount ?: 2, decoders)
    }
}
