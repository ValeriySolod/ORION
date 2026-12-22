package com.orion.hometheater.sources

import com.orion.metadata.ImageRole
import com.orion.metadata.MetadataField
import com.orion.metadata.Provider
import com.orion.scanner.ScanItem
import com.orion.storage.Artwork
import com.orion.storage.Record
import com.orion.storage.RecordKey
import com.orion.storage.Section
import org.json.JSONObject

internal data class MetadataEntry(val key: RecordKey, val revision: Long, val item: ScanItem) {
    val metadataKey get() = RecordKey(Section.METADATA, key.id)
    val sourceKey get() = key.id.substringBefore("/item/")
}

internal object MetadataRecords {
    val settings = RecordKey(Section.SETTINGS, "metadata")

    fun entries(records: Map<RecordKey, Record>): List<MetadataEntry> =
        records.mapNotNull { (key, record) ->
            if (key.section != Section.CATALOG || "/item/" !in key.id) return@mapNotNull null
            val json = record.json?.let(::JSONObject) ?: return@mapNotNull null
            if (json.optBoolean("missing")) return@mapNotNull null
            MetadataEntry(key, record.revision, ScanItemJson.decode(json))
        }

    fun read(record: Record?) = record?.json?.let(::JSONObject) ?: JSONObject()

    fun fields(json: JSONObject?): Map<String, MetadataField> {
        json ?: return emptyMap()
        return json.keys().asSequence().associateWith { key ->
            val field = json.getJSONObject(key)
            MetadataField(field.getString("value"), Provider.valueOf(field.getString("provider")),
                if (field.isNull("language")) null else field.getString("language"),
                if (field.isNull("attribution")) null else field.getString("attribution"),
                if (field.isNull("origin")) null else field.getString("origin"))
        }
    }

    fun encode(fields: Map<String, MetadataField>) = JSONObject(fields.mapValues { (_, field) ->
        JSONObject().put("value", field.value).put("provider", field.provider.name)
            .put("language", field.language).put("attribution", field.attribution).put("origin", field.origin)
    })

    /** The image shown for [role]: the user's choice first, then local artwork, then usable provider artwork. */
    fun displayedArtwork(json: JSONObject, role: ImageRole, prefs: MetadataPreferences, now: Long): String? {
        val cached = json.optJSONObject("providerArtwork")?.optJSONObject(role.name)
        val providerAsset = cached?.optString("asset")?.takeIf { id ->
            id.isNotBlank() && (!id.startsWith("tmdb:") ||
                !prefs.tmdbRevoked && com.orion.storage.NasRepository.tmdbUsable(id.removePrefix("tmdb:"), now))
        }
        val chosen = json.optJSONObject("imageChoices")?.optString(role.name)?.takeIf(String::isNotBlank)
        val providerChoice = cached?.optString("choice").orEmpty().ifBlank { cached?.optString("url").orEmpty() }
        val localId = chosen?.takeIf { it.startsWith("local:") }?.substringAfter(':')
        val local = json.optJSONObject("artwork")?.let { assets ->
            localId?.takeIf { id -> assets.keys().asSequence().any { assets.optString(it) == id } }
                ?: assets.optString(role.name).takeIf(String::isNotBlank)
        }
        return when {
            chosen == providerChoice && providerAsset != null -> providerAsset
            chosen != null -> local
            else -> local ?: providerAsset
        }
    }

    fun artwork(role: ImageRole) = when (role) {
        ImageRole.POSTER -> Artwork.POSTER
        ImageRole.BACKDROP -> Artwork.BACKDROP
        ImageRole.COVER -> Artwork.COVER
    }
}


internal fun assetChoice(url: String): String =
    if (url.startsWith("https://image.tmdb.org/"))
        "tmdb:" + java.util.UUID.nameUUIDFromBytes(url.toByteArray(Charsets.UTF_8))
    else url

internal fun isArchiveArtwork(url: String): Boolean = runCatching { java.net.URI.create(url).host }.getOrNull()?.let { host ->
    host == "coverartarchive.org" || host == "archive.org" || host.endsWith(".archive.org")
} == true
