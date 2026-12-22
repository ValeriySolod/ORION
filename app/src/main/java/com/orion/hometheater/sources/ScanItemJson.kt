package com.orion.hometheater.sources

import com.orion.network.MediaPath
import com.orion.scanner.ContentKind
import com.orion.scanner.LocalMetadata
import com.orion.scanner.MediaTechnical
import com.orion.scanner.MediaStamp
import com.orion.scanner.ScanItem
import org.json.JSONArray
import org.json.JSONObject

internal object ScanItemJson {
    fun encode(item: ScanItem) = JSONObject()
        .put("path", JSONArray(item.path.segments))
        .put("name", item.name)
        .put("folders", JSONArray(item.folders))
        .put("stamp", encode(item.stamp))
        .put("kind", item.kind.name)
        .put("sidecar", item.sidecar?.let { JSONArray(it.segments) })
        .put("sidecarStamp", item.sidecarStamp?.let(::encode))
        .put("sample", item.sample)
        .put("digest", item.contentDigest)
        .put("metadataVersion", item.metadataVersion)
        .put("hasEmbeddedCover", item.hasEmbeddedCover)
        .put("seriesSidecar", item.seriesSidecar?.let { sidecar ->
            JSONObject().put("path", JSONArray(sidecar.first.segments)).put("stamp", encode(sidecar.second))
        })
        .put("artwork", JSONObject(item.artwork.mapValues { (_, asset) ->
            JSONObject().put("path", JSONArray(asset.first.segments)).put("stamp", encode(asset.second))
        }))
        .put("technical", item.technical.takeUnless { it.isEmpty }?.let(TechnicalJson::encode))
        .put("tags", with(item.metadata) {
            JSONObject().put("title", title).put("series", series).put("season", season)
                .put("episode", episode).put("year", year).put("artist", artist).put("album", album)
                .put("capturedAt", capturedAt).put("originalTitle", originalTitle).put("track", track)
                .put("genre", genre).put("extra", JSONObject(extra)).put("externalIds", JSONObject(externalIds))
                .put("origins", JSONObject(origins))
        })

    private fun encode(stamp: MediaStamp) = JSONObject().put("size", stamp.size).put("time", stamp.modifiedMillis)

    fun decode(json: JSONObject) = ScanItem(
        path = MediaPath(json.getJSONArray("path").strings()),
        name = json.getString("name"),
        stamp = decodeStamp(json.getJSONObject("stamp")),
        kind = ContentKind.valueOf(json.getString("kind")),
        metadata = with(json.getJSONObject("tags")) {
            LocalMetadata(text("title"), text("series"), number("season"), number("episode"), number("year"),
                text("artist"), text("album"), text("capturedAt"), text("originalTitle"), text("track"),
                text("genre"), optJSONObject("extra").stringMap(), optJSONObject("externalIds").stringMap(),
                optJSONObject("origins").stringMap())
        },
        sidecar = json.optJSONArray("sidecar")?.let { MediaPath(it.strings()) },
        sidecarStamp = json.optJSONObject("sidecarStamp")?.let(::decodeStamp),
        sample = json.text("sample"),
        contentDigest = json.text("digest"),
        folders = json.getJSONArray("folders").strings(),
        metadataVersion = json.optInt("metadataVersion"),
        hasEmbeddedCover = json.optBoolean("hasEmbeddedCover"),
        seriesSidecar = json.optJSONObject("seriesSidecar")?.let {
            MediaPath(it.getJSONArray("path").strings()) to decodeStamp(it.getJSONObject("stamp"))
        },
        artwork = json.optJSONObject("artwork")?.let { assets ->
            assets.keys().asSequence().associateWith { role ->
                val asset = assets.getJSONObject(role)
                MediaPath(asset.getJSONArray("path").strings()) to decodeStamp(asset.getJSONObject("stamp"))
            }
        }.orEmpty(),
        technical = json.optJSONObject("technical")?.let(TechnicalJson::decode) ?: MediaTechnical(),
    )

    private fun decodeStamp(json: JSONObject) =
        MediaStamp(if (json.isNull("size")) null else json.getLong("size"), json.getLong("time"))

    private fun JSONObject?.stringMap(): Map<String, String> =
        this?.let { value -> value.keys().asSequence().associateWith(value::getString) }.orEmpty()

    private fun JSONArray.strings() = List(length()) { getString(it) }
    private fun JSONObject.text(key: String) = if (isNull(key)) null else getString(key)
    private fun JSONObject.number(key: String) = if (isNull(key)) null else getInt(key)
}
