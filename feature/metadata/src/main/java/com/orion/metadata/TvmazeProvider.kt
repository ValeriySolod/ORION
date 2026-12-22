package com.orion.metadata

import com.orion.scanner.ContentKind
import org.json.JSONArray
import org.json.JSONObject

class TvmazeProvider(private val http: ProviderHttp) : MetadataProvider {
    override val provider = Provider.TVMAZE

    override suspend fun search(query: MetadataQuery): List<MetadataMatch> {
        if (query.kind != ContentKind.SERIES) return emptyList()
        val id = query.ids["tvmaze"]?.takeIf { it.matches(Regex("[0-9]{1,12}")) }
        val imdb = query.ids["imdb"]?.takeIf { it.matches(Regex("tt[0-9]{5,12}")) }
        val tvdb = query.ids["tvdb"]?.takeIf { it.matches(Regex("[0-9]{1,12}")) }
        if (id != null) return listOfNotNull((get("shows/$id") as? JSONObject)?.let(::match))
        if (imdb != null || tvdb != null) {
            val args = if (imdb != null) mapOf("imdb" to imdb) else mapOf("thetvdb" to tvdb!!)
            return listOfNotNull((get("lookup/shows", args) as? JSONObject)?.let(::match))
        }
        return listOfNotNull(query.title, query.originalTitle).distinct().flatMap { title ->
            (get("search/shows", mapOf("q" to title)) as? JSONArray).objects()
        }.mapNotNull { it.optJSONObject("show")?.let(::match) }.distinctBy { it.id }.take(12)
    }

    override suspend fun resolve(query: MetadataQuery, match: MetadataMatch): MetadataMatch {
        val path = "shows/${match.id}"
        val seasons = (get("$path/seasons") as? JSONArray).objects()
        val episodes = (get("$path/episodes") as? JSONArray).objects()
        val cast = (get("$path/cast") as? JSONArray).objects()
        val crew = (get("$path/crew") as? JSONArray).objects()
        val aliases = (get("$path/akas") as? JSONArray).objects()
        val images = (get("$path/images") as? JSONArray).objects()
        val episode = episodes.firstOrNull {
            query.season != null && query.episode != null && it.optInt("season", -1) == query.season &&
                it.optInt("number", -1) == query.episode
        }
        val attribution = match.fields.getValue("id.tvmaze").attribution!!
        val options = images.mapNotNull {
            val role = when (it.value("type")) {
                "poster" -> ImageRole.POSTER
                "background" -> ImageRole.BACKDROP
                else -> return@mapNotNull null
            }
            val resolutions = it.optJSONObject("resolutions")
            image(role, (resolutions?.optJSONObject("medium") ?: resolutions?.optJSONObject("original"))?.value("url"))
        }.take(24)
        return match.copy(fields = match.fields + fields(provider, attribution, null,
            "originalTitle" to aliases.firstOrNull { it.isNull("country") }?.value("name"),
            "seasons" to seasons.mapNotNull { it.value("number") }.joined(),
            "episodes" to episodes.take(300).mapNotNull { item ->
                item.value("name")?.let { "S${item.optInt("season")}E${item.optInt("number")} · $it" }
            }.joined(),
            "cast" to cast.take(30).mapNotNull { it.optJSONObject("person")?.value("name") }.joined(),
            "directors" to crew.filter { it.value("type") == "Director" }
                .mapNotNull { it.optJSONObject("person")?.value("name") }.joined(),
            "episodeTitle" to episode?.value("name"), "episodeDescription" to plain(episode?.value("summary")),
            "id.episode.tvmaze" to episode?.value("id"),
        ), images = (match.images + options).distinct())
    }

    private suspend fun get(path: String, parameters: Map<String, String> = emptyMap()) =
        http.get("https://api.tvmaze.com/$path", parameters)

    private fun match(show: JSONObject): MetadataMatch? {
        val id = show.value("id")?.takeIf { it.matches(Regex("[0-9]{1,12}")) } ?: return null
        return MetadataMatch(provider, id, fields(provider, "https://www.tvmaze.com/shows/$id", null,
            "id.tvmaze" to id,
            "id.imdb" to show.optJSONObject("externals")?.value("imdb"),
            "id.tvdb" to show.optJSONObject("externals")?.value("thetvdb"),
            "title" to show.value("name"), "description" to plain(show.value("summary")),
            "year" to show.value("premiered")?.take(4), "genre" to show.optJSONArray("genres").values().joined(),
            "rating.tvmaze" to show.optJSONObject("rating")?.value("average"),
        ), listOfNotNull(image(ImageRole.POSTER, show.optJSONObject("image")?.value("medium"))))
    }

    private fun plain(value: String?) = value?.let {
        android.text.Html.fromHtml(it, android.text.Html.FROM_HTML_MODE_COMPACT).toString().trim()
    }

    private fun image(role: ImageRole, url: String?) = url?.takeIf { it.startsWith("https://static.tvmaze.com/") }
        ?.let { MetadataImage(role, it) }
}

