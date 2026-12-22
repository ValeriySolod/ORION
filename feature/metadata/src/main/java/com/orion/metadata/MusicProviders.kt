package com.orion.metadata

import com.orion.scanner.ContentKind
import org.json.JSONObject

private fun String?.mbid() = this?.takeIf {
    it.matches(Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))
}

class MusicBrainzProvider(private val http: ProviderHttp) : MetadataProvider {
    override val provider = Provider.MUSICBRAINZ

    override suspend fun search(query: MetadataQuery): List<MetadataMatch> {
        if (query.kind != ContentKind.MUSIC) return emptyList()
        val id = query.ids["musicbrainz"].mbid()
        val releaseId = query.ids["release"].mbid()
        val recordings = if (id != null) {
            listOfNotNull(get("recording/$id", mapOf("inc" to "artist-credits+releases+tags")))
        } else {
            val terms = listOf("recording" to query.title, "artist" to query.artist, "release" to query.album,
                "reid" to releaseId).mapNotNull { (key, value) ->
                value?.let { "$key:\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }
            }
            get("recording", mapOf("query" to terms.joinToString(" AND "), "limit" to "12"))
                ?.optJSONArray("recordings").objects()
        }
        return recordings.flatMap { recording ->
            val releases = recording.optJSONArray("releases").objects().filter {
                releaseId == null || it.value("id") == releaseId
            }
            if (releases.isEmpty() && releaseId == null) listOfNotNull(match(recording, null, query))
            else releases.take(8).mapNotNull { match(recording, it, query) }
        }.distinctBy { it.id to it.fields["id.release"] }.take(20)
    }

    override suspend fun resolve(query: MetadataQuery, match: MetadataMatch): MetadataMatch {
        val release = match.fields["id.release"]?.value.mbid() ?: return match
        val data = get("release/$release", mapOf("inc" to "recordings+artist-credits")) ?: return match
        val tracks = data.optJSONArray("media").objects().flatMap { it.optJSONArray("tracks").objects() }
            .filter { it.optJSONObject("recording")?.value("id") == match.id }
        val track = tracks.singleOrNull() ?: tracks.singleOrNull { it.value("number") == query.track }
        return match.copy(fields = match.fields + fields(provider, "https://musicbrainz.org/release/$release", null,
            "track" to track?.value("number"), "year" to data.value("date")?.take(4)))
    }

    private suspend fun get(path: String, params: Map<String, String>) =
        http.get("https://musicbrainz.org/ws/2/$path", params + ("fmt" to "json")) as? JSONObject

    private fun match(recording: JSONObject, release: JSONObject?, query: MetadataQuery): MetadataMatch? {
        val id = recording.value("id").mbid() ?: return null
        val artist = recording.optJSONArray("artist-credit").objects().mapNotNull {
            it.value("name") ?: it.optJSONObject("artist")?.value("name")
        }.joined()
        val tracks = release?.optJSONArray("media").objects().flatMap { it.optJSONArray("track").objects() }
        val number = tracks.singleOrNull()?.value("number")
        return MetadataMatch(provider, id, fields(provider, "https://musicbrainz.org/recording/$id", null,
            "id.musicbrainz" to id, "id.release" to release?.value("id").mbid(),
            "id.artist" to recording.optJSONArray("artist-credit").objects().singleOrNull()
                ?.optJSONObject("artist")?.value("id").mbid(),
            "title" to recording.value("title"), "artist" to artist, "album" to release?.value("title"),
            "track" to number, "year" to (release?.value("date") ?: recording.value("first-release-date"))?.take(4),
            "genre" to recording.optJSONArray("tags").objects().sortedByDescending { it.optInt("count") }
                .take(5).mapNotNull { it.value("name") }.joined(),
        ))
    }
}

class CoverArtArchiveProvider(private val http: ProviderHttp) : MetadataProvider {
    override val provider = Provider.COVER_ART_ARCHIVE

    override suspend fun search(query: MetadataQuery): List<MetadataMatch> {
        if (query.kind != ContentKind.MUSIC) return emptyList()
        val id = query.ids["release"].mbid() ?: return emptyList()
        val endpoint = "https://coverartarchive.org/release/$id"
        val data = http.get(endpoint) as? JSONObject ?: return emptyList()
        val images = data.optJSONArray("images").objects().filter { it.optBoolean("approved") }
            .sortedByDescending { it.optBoolean("front") }.take(12).mapNotNull {
                val url = (it.optJSONObject("thumbnails")?.value("500") ?: it.value("image"))
                    ?.replaceFirst("http://", "https://") ?: return@mapNotNull null
                MetadataImage(ImageRole.COVER, url)
            }
        return listOf(MetadataMatch(provider, id,
            fields(provider, endpoint, null, "id.coverArtRelease" to id), images))
    }
}

