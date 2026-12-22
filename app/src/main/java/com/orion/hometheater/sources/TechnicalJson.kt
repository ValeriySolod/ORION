package com.orion.hometheater.sources

import com.orion.scanner.AudioFormat
import com.orion.scanner.AudioTrackInfo
import com.orion.scanner.HdrFormat
import com.orion.scanner.MediaTechnical
import com.orion.scanner.Stereo3d
import com.orion.scanner.SubtitleTrackInfo
import com.orion.scanner.TechnicalOrigin
import com.orion.scanner.VideoCodec
import org.json.JSONArray
import org.json.JSONObject

internal object TechnicalJson {
    fun encode(value: MediaTechnical): JSONObject = JSONObject()
        .put("width", value.width)
        .put("height", value.height)
        .put("videoCodec", value.videoCodec?.name)
        .put("stereo3d", value.stereo3d?.name)
        .put("hdr", JSONArray(value.hdr.map { it.name }.sorted()))
        .put("audio", JSONArray(value.audioTracks.map { track ->
            JSONObject().put("formats", JSONArray(track.formats.map { it.name }.sorted()))
                .put("channels", track.channels).put("language", track.language)
        }))
        .put("subtitles", JSONArray(value.subtitleTracks.map { track ->
            JSONObject().put("language", track.language).put("format", track.format).put("forced", track.forced)
        }))
        .put("audioLabels", JSONArray(value.audioLabels.map { it.name }.sorted()))
        .put("origins", JSONArray(value.origins.map { it.name }.sorted()))

    fun decode(json: JSONObject) = MediaTechnical(
        width = json.number("width"),
        height = json.number("height"),
        videoCodec = json.enumOrNull<VideoCodec>("videoCodec"),
        stereo3d = json.enumOrNull<Stereo3d>("stereo3d"),
        hdr = json.optJSONArray("hdr").enums<HdrFormat>(),
        audioTracks = json.optJSONArray("audio").objects().map { track ->
            AudioTrackInfo(track.optJSONArray("formats").enums<AudioFormat>(), track.number("channels"), track.text("language"))
        },
        subtitleTracks = json.optJSONArray("subtitles").objects().map { track ->
            SubtitleTrackInfo(track.text("language"), track.text("format"), track.optBoolean("forced"))
        },
        audioLabels = json.optJSONArray("audioLabels").enums<AudioFormat>(),
        origins = json.optJSONArray("origins").enums<TechnicalOrigin>(),
    )

    private fun JSONObject.number(key: String) = if (isNull(key)) null else optInt(key)
    private fun JSONObject.text(key: String) = if (isNull(key)) null else optString(key).takeIf(String::isNotBlank)

    private inline fun <reified T : Enum<T>> JSONObject.enumOrNull(key: String): T? =
        text(key)?.let { name -> enumValues<T>().firstOrNull { it.name == name } }

    private inline fun <reified T : Enum<T>> JSONArray?.enums(): Set<T> {
        this ?: return emptySet()
        val values = enumValues<T>()
        return (0 until length()).mapNotNullTo(mutableSetOf()) { index ->
            values.firstOrNull { it.name == optString(index) }
        }
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        this?.let { array -> (0 until array.length()).mapNotNull(array::optJSONObject) }.orEmpty()
}
