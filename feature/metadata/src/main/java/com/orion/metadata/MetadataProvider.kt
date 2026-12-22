package com.orion.metadata

import com.orion.scanner.ContentKind
import com.orion.scanner.ScanItem
import java.text.Normalizer
import java.util.Locale

enum class Provider { LOCAL, TMDB, TVMAZE, MUSICBRAINZ, COVER_ART_ARCHIVE, MANUAL }

data class MetadataField(
    val value: String,
    val provider: Provider,
    val language: String? = null,
    val attribution: String? = null,
    val origin: String? = null,
)

enum class ImageRole { POSTER, BACKDROP, COVER }

data class MetadataImage(val role: ImageRole, val url: String)

data class MetadataMatch(
    val provider: Provider,
    val id: String,
    val fields: Map<String, MetadataField>,
    val images: List<MetadataImage> = emptyList(),
)

data class MetadataQuery(
    val kind: ContentKind,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val artist: String?,
    val album: String?,
    val track: String?,
    val ids: Map<String, String>,
    val language: String,
) {
    companion object {
        fun from(item: ScanItem, language: String, title: String? = null): MetadataQuery? {
            if (item.kind in setOf(ContentKind.PHOTO, ContentKind.PERSONAL_VIDEO)) return null
            val tags = item.metadata
            val candidate = title ?: (if (item.kind == ContentKind.SERIES) tags.series else tags.title)
            return MetadataQuery(item.kind, clean(candidate) ?: return null,
                clean(tags.originalTitle), tags.year, tags.season, tags.episode, clean(tags.artist),
                clean(tags.album), tags.track?.substringBefore('/')?.toIntOrNull()?.toString(),
                if (title == null) tags.externalIds else emptyMap(), language)
        }

        private fun clean(value: String?) = value?.trim()?.takeIf {
            it.length in 1..200 && it.none { char -> char in "/\\:" || char.isISOControl() }
        }
    }
}

interface MetadataProvider {
    val provider: Provider
    suspend fun search(query: MetadataQuery): List<MetadataMatch>
    suspend fun resolve(query: MetadataQuery, match: MetadataMatch): MetadataMatch = match
}

class LocalMetadataProvider(private val item: ScanItem) : MetadataProvider {
    override val provider = Provider.LOCAL

    override suspend fun search(query: MetadataQuery) = listOf(read())

    fun read(): MetadataMatch = with(item.metadata) {
        val values = extra + mapOf(
            "title" to title, "originalTitle" to originalTitle, "series" to series,
            "year" to year?.toString(), "season" to season?.toString(), "episode" to episode?.toString(),
            "artist" to artist, "album" to album, "track" to track, "genre" to genre,
            "capturedAt" to capturedAt,
        ).mapNotNull { (key, value) -> value?.let { key to it } }.toMap() +
            externalIds.mapKeys { "id." + it.key }
        MetadataMatch(provider, "", values.mapValues { (name, value) ->
            MetadataField(value, provider, origin = origins[name])
        })
    }
}

fun uniqueMatch(query: MetadataQuery, matches: List<MetadataMatch>): MetadataMatch? {
    val exactId = matches.filter { query.ids[it.provider.name.lowercase(Locale.ROOT)] == it.id }
    if (exactId.isNotEmpty()) {
        val release = query.ids["release"]
        if (release != null) return exactId.singleOrNull { it.fields["id.release"]?.value == release }
        return exactId.singleOrNull()
    }
    val titles = listOfNotNull(query.title, query.originalTitle).map(::normalized)
    return matches.filter { match ->
        val fields = match.fields.mapValues { it.value.value }
        listOfNotNull(fields["title"], fields["originalTitle"]).any { normalized(it) in titles } &&
            (query.year == null || fields["year"] == query.year.toString()) &&
            (query.kind != ContentKind.MUSIC || (
                query.artist != null && fields["artist"]?.let(::normalized) == normalized(query.artist) &&
                    query.album != null && fields["album"]?.let(::normalized) == normalized(query.album) &&
                    (query.track == null || fields["track"] == null ||
                        fields["track"]?.substringBefore('/')?.toIntOrNull() == query.track.toIntOrNull())
                ))
    }.singleOrNull()
}

private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

