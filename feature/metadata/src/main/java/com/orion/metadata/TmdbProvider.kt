package com.orion.metadata

import com.orion.scanner.ContentKind
import org.json.JSONObject
import java.io.IOException

class TmdbProvider(private val http: ProviderHttp, private val key: String) : MetadataProvider {
    override val provider = Provider.TMDB

    override suspend fun search(query: MetadataQuery): List<MetadataMatch> {
        val type = type(query) ?: return emptyList()
        val byId = query.ids["tmdb"]?.takeIf { it.matches(Regex("[0-9]{1,12}")) }
        if (byId != null) return listOfNotNull(get(query, "$type/$byId")?.let { toMatch(query, type, it) })
        val imdb = query.ids["imdb"]?.takeIf { it.matches(Regex("tt[0-9]{5,12}")) }
        if (imdb != null) {
            val results = get(query, "find/$imdb", mapOf("external_source" to "imdb_id"))
            return results?.optJSONArray("${type}_results").objects().mapNotNull { toMatch(query, type, it) }
        }
        return listOfNotNull(query.title, query.originalTitle).distinct().flatMap { title ->
            val params = mutableMapOf("query" to title, "include_adult" to "false")
            query.year?.let { params[if (type == "movie") "year" else "first_air_date_year"] = it.toString() }
            get(query, "search/$type", params)?.optJSONArray("results").objects()
        }.mapNotNull { toMatch(query, type, it) }.distinctBy { it.id }.take(12)
    }

    override suspend fun resolve(query: MetadataQuery, match: MetadataMatch): MetadataMatch {
        return download(query, match.id)
    }

    suspend fun download(query: MetadataQuery, id: String): MetadataMatch {
        val type = type(query) ?: throw IOException()
        require(id.matches(Regex("[0-9]{1,12}")))
        val path = "$type/$id"
        val data = get(query, path, mapOf("append_to_response" to "credits,images,external_ids",
            "include_image_language" to "${query.language.substringBefore('-')},en,null")) ?: throw IOException()
        val season = if (type == "tv" && query.season != null) get(query, "$path/season/${query.season}") else null
        val episode = if (type == "tv" && query.season != null && query.episode != null)
            get(query, "$path/season/${query.season}/episode/${query.episode}", mapOf("append_to_response" to "credits"))
            else null
        val result = toMatch(query, type, data) ?: throw IOException()
        if (result.id != id) throw IOException()
        val attribution = "https://www.themoviedb.org/$path"
        val credits = data.optJSONObject("credits")
        val images = data.optJSONObject("images")
        val options = images?.optJSONArray("posters").objects().take(12).mapNotNull {
            image(ImageRole.POSTER, it.value("file_path"))
        } + images?.optJSONArray("backdrops").objects().take(12).mapNotNull {
            image(ImageRole.BACKDROP, it.value("file_path"))
        }
        val castProfiles = credits?.optJSONArray("cast").objects().take(30).mapNotNull { actor ->
            val id = actor.value("id")?.takeIf { it.matches(Regex("[0-9]{1,12}")) } ?: return@mapNotNull null
            val name = actor.value("name") ?: return@mapNotNull null
            "actor.tmdb.$id" to MetadataField(name, provider, attribution = "https://www.themoviedb.org/person/$id")
        }.toMap()
        return result.copy(fields = result.fields + castProfiles + fields(provider, attribution, query.language,
            "genre" to data.optJSONArray("genres").objects().mapNotNull { it.value("name") }.joined(),
            "cast" to credits?.optJSONArray("cast").objects().take(30).mapNotNull { person ->
                person.value("name")?.let { name ->
                    person.value("character")?.let { "$name ($it)" } ?: name
                }
            }.joined(),
            "directors" to (credits?.optJSONArray("crew").objects() +
                episode?.optJSONArray("crew").objects()).filter { it.value("job") == "Director" }
                .mapNotNull { it.value("name") }.distinct().joined(),
            "collection" to data.optJSONObject("belongs_to_collection")?.value("name"),
            "id.collection.tmdb" to data.optJSONObject("belongs_to_collection")?.value("id"),
            "id.imdb" to (data.optJSONObject("external_ids")?.value("imdb_id") ?: data.value("imdb_id")),
            "seasons" to data.optJSONArray("seasons").objects().mapNotNull { it.value("season_number") }.joined(),
            "episodes" to season?.optJSONArray("episodes").objects().take(300).mapNotNull { item ->
                item.value("name")?.let { "S${query.season}E${item.optInt("episode_number")} · $it" }
            }.joined(),
            "episodeTitle" to episode?.value("name"), "episodeDescription" to episode?.value("overview"),
            "id.episode.tmdb" to episode?.value("id"),
        ), images = (result.images + options).distinct())
    }

    private suspend fun get(query: MetadataQuery, path: String, more: Map<String, String> = emptyMap()) =
        http.get("https://api.themoviedb.org/3/$path",
            more + mapOf("api_key" to key, "language" to query.language)) as? JSONObject

    private fun toMatch(query: MetadataQuery, type: String, data: JSONObject): MetadataMatch? {
        val id = data.value("id")?.takeIf { it.matches(Regex("[0-9]{1,12}")) } ?: return null
        val movie = type == "movie"
        val attribution = "https://www.themoviedb.org/$type/$id"
        return MetadataMatch(provider, id, fields(provider, attribution, query.language,
            "id.tmdb" to id,
            "title" to data.value(if (movie) "title" else "name"),
            "originalTitle" to data.value(if (movie) "original_title" else "original_name"),
            "year" to data.value(if (movie) "release_date" else "first_air_date")?.take(4),
            "description" to data.value("overview"),
            "rating.tmdb" to data.value("vote_average")?.takeIf { data.optInt("vote_count") > 0 },
        ), listOfNotNull(image(ImageRole.POSTER, data.value("poster_path")),
            image(ImageRole.BACKDROP, data.value("backdrop_path"))))
    }

    private fun type(query: MetadataQuery) = when (query.kind) {
        ContentKind.FILM -> "movie"
        ContentKind.SERIES -> "tv"
        else -> null
    }

    private fun image(role: ImageRole, path: String?) = path
        ?.takeIf { it.matches(Regex("/[A-Za-z0-9_-]+\\.(jpg|png|webp)")) }
        ?.let { MetadataImage(role, "https://image.tmdb.org/t/p/w500$it") }
}

