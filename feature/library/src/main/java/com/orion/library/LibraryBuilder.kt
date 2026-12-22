package com.orion.library

import com.orion.scanner.ContentKind
import java.util.UUID

/**
 * Groups scanned files into works. Files with different external identities are never merged;
 * a film title is only used together with its year. Different editions and formats become versions
 * of one work, while only files with the same verified content digest are treated as copies.
 */
object LibraryBuilder {
    fun build(files: List<CatalogFile>): Library {
        val films = groups(files.filter { it.item.kind == ContentKind.FILM }) { file ->
            val year = file.fields["year"]?.toIntOrNull() ?: return@groups emptySet()
            listOfNotNull(file.fields["title"], file.fields["originalTitle"])
                .map(::normalizedTitle).filter(String::isNotEmpty).mapTo(mutableSetOf()) { "$it|$year" }
        }.map { (key, members) -> film(key, members) }
        val series = groups(files.filter { it.item.kind == ContentKind.SERIES }) { file ->
            setOfNotNull((file.fields["series"] ?: file.fields["title"])?.let(::normalizedTitle)?.takeIf(String::isNotEmpty))
        }.map { (key, members) -> series(key, members) }
        val personal = files.filter { it.item.kind == ContentKind.PERSONAL_VIDEO }
            .groupBy { it.item.contentDigest?.let { digest -> "d:$digest" } ?: "e:${it.entryId}" }
            .map { (key, members) -> personal(key, members) }
        val works = (films + series + personal).sortedWith(compareBy({ sortKey(it.details.title) }, { it.details.year }, { it.id }))
        val franchises = works.filter { it.kind == WorkKind.FILM && it.collectionKey != null }
            .groupBy { it.collectionKey!! }
            .map { (key, members) ->
                FranchiseCollection(id("franchise", key),
                    members.firstNotNullOfOrNull { it.details.collection } ?: members.first().details.title,
                    members.sortedWith(compareBy({ it.details.year ?: Int.MAX_VALUE }, { sortKey(it.details.title) })).map { it.id })
            }.sortedBy { sortKey(it.name) }
        return Library(works, franchises)
    }

    private fun groups(files: List<CatalogFile>, keys: (CatalogFile) -> Set<String>): Map<String, List<CatalogFile>> {
        if (files.isEmpty()) return emptyMap()
        val parent = IntArray(files.size) { it }
        val hint = arrayOfNulls<String>(files.size)
        files.forEachIndexed { index, file -> hint[index] = file.workHint }
        fun find(index: Int): Int {
            var root = index
            while (parent[root] != root) root = parent[root]
            var current = index
            while (parent[current] != root) {
                val next = parent[current]
                parent[current] = root
                current = next
            }
            return root
        }
        fun union(left: Int, right: Int) {
            val a = find(left)
            val b = find(right)
            if (a == b) return
            val ha = hint[a]
            val hb = hint[b]
            if (ha != null && hb != null && ha != hb) return
            parent[b] = a
            hint[a] = ha ?: hb
        }
        files.indices.groupBy { files[it].workHint }.forEach { (workHint, members) ->
            if (workHint != null) members.drop(1).forEach { union(members.first(), it) }
        }
        val fileKeys = files.map(keys)
        val byKey = mutableMapOf<String, MutableList<Int>>()
        fileKeys.forEachIndexed { index, set -> set.forEach { byKey.getOrPut(it) { mutableListOf() }.add(index) } }
        for (members in byKey.values) {
            val hints = members.mapNotNull { files[it].workHint }.toSet()
            val candidates = if (hints.size <= 1) members else members.filter { files[it].workHint == null }
            candidates.drop(1).forEach { union(candidates.first(), it) }
        }
        return files.indices.groupBy(::find).values.associate { members ->
            val group = members.map { files[it] }
            val key = group.firstNotNullOfOrNull { it.workHint }?.let { "w:$it" }
                ?: members.flatMap { fileKeys[it] }.minOrNull()?.let { "t:$it" }
                ?: "e:" + group.minOf { it.entryId }
            key to group
        }
    }

    private fun film(key: String, files: List<CatalogFile>): Work {
        val ordered = ordered(files)
        val details = details(ordered, ordered.first().item.metadata.title ?: ordered.first().item.name)
        val collectionId = field(ordered, "id.collection.tmdb")
        val collectionKey = collectionId?.let { "tmdb:$it" }
            ?: details.collection?.let(::normalizedTitle)?.takeIf(String::isNotEmpty)?.let { "name:$it" }
        return Work(id("film", key), WorkKind.FILM, details, art(ordered), versions(files), emptyList(),
            files.mapTo(sortedSetOf()) { it.entryId }, files.addedAt(), files.maxOf { it.revision }, collectionKey)
    }

    private fun personal(key: String, files: List<CatalogFile>): Work {
        val ordered = ordered(files)
        val details = details(ordered, ordered.first().item.name.substringBeforeLast('.'))
        return Work(id("personal", key), WorkKind.PERSONAL_VIDEO, details, art(ordered), versions(files), emptyList(),
            files.mapTo(sortedSetOf()) { it.entryId }, files.addedAt(), files.maxOf { it.revision }, null)
    }

    private fun series(key: String, files: List<CatalogFile>): Work {
        val ordered = ordered(files)
        val title = field(ordered, "series") ?: field(ordered, "title") ?: ordered.first().item.name
        val details = details(ordered, title).copy(title = title)
        val seriesId = id("series", key)
        val episodes = files.groupBy { file ->
            val season = file.fields["season"]?.toIntOrNull()
            val episode = file.fields["episode"]?.toIntOrNull()
            if (episode != null) "s${season ?: ""}e$episode" else "f:${file.entryId}"
        }.map { (episodeKey, members) ->
            val sorted = ordered(members)
            Episode(
                id = id("episode", "$seriesId/$episodeKey"),
                seriesId = seriesId,
                season = field(sorted, "season")?.toIntOrNull(),
                number = field(sorted, "episode")?.toIntOrNull(),
                title = field(sorted, "episodeTitle") ?: sorted.first().item.name.substringBeforeLast('.'),
                description = field(sorted, "episodeDescription"),
                versions = versions(members),
                entryIds = members.mapTo(sortedSetOf()) { it.entryId },
                art = art(sorted),
                addedAt = members.addedAt(),
            )
        }
        val seasons = episodes.groupBy { it.season }.map { (number, list) ->
            Season(number, list.sortedWith(compareBy({ it.number ?: Int.MAX_VALUE }, { it.title.orEmpty() })))
        }.sortedWith(compareBy { it.number ?: Int.MAX_VALUE })
        return Work(seriesId, WorkKind.SERIES, details, art(ordered), emptyList(), seasons,
            files.mapTo(sortedSetOf()) { it.entryId }, files.addedAt(), files.maxOf { it.revision }, null)
    }

    private fun versions(files: List<CatalogFile>): List<MediaVersion> =
        files.groupBy { it.item.contentDigest?.let { digest -> "d:$digest" } ?: "e:${it.entryId}" }.values
            .map { copies ->
                val sorted = copies.sortedBy { it.entryId }
                val first = sorted.first()
                MediaVersion(
                    id = first.entryId,
                    edition = Editions.detect(first.item.name, sorted.firstNotNullOfOrNull { it.fields["edition"] }),
                    technical = sorted.map { it.item.technical }.reduce { best, next -> best.orElse(next) },
                    locations = sorted.map { file ->
                        MediaLocation(file.entryId, file.source, file.item.path, file.item.name, file.item.stamp.size,
                            file.availableHere)
                    },
                    addedAt = copies.addedAt(),
                )
            }.sortedWith(compareBy<MediaVersion>({ it.edition?.kind?.ordinal ?: -1 },
                { -(it.technical.resolution?.ordinal ?: -1) }, { it.primary.name }))

    private fun details(files: List<CatalogFile>, fallbackTitle: String) = WorkDetails(
        title = field(files, "title") ?: fallbackTitle,
        originalTitle = field(files, "originalTitle"),
        year = field(files, "year")?.toIntOrNull(),
        description = field(files, "description"),
        genres = files.flatMap { file ->
            file.fields["genre"].orEmpty().split(',', '/', '|', ';').map(String::trim).filter(String::isNotEmpty)
        }.distinctBy { it.lowercase() },
        cast = field(files, "cast"),
        directors = field(files, "directors"),
        rating = field(files, "rating.local") ?: field(files, "rating.tmdb") ?: field(files, "rating.tvmaze"),
        collection = field(files, "collection"),
        capturedAt = field(files, "capturedAt"),
    )

    private fun art(files: List<CatalogFile>) =
        Artwork(files.firstNotNullOfOrNull { it.poster }, files.firstNotNullOfOrNull { it.backdrop })

    private fun ordered(files: List<CatalogFile>) =
        files.sortedWith(compareByDescending<CatalogFile> { it.detailScore }.thenBy { it.entryId })

    private fun field(files: List<CatalogFile>, name: String) =
        files.firstNotNullOfOrNull { file -> file.fields[name]?.trim()?.takeIf(String::isNotEmpty) }

    private fun List<CatalogFile>.addedAt() = mapNotNull { it.addedAt }.maxOrNull()

    private fun sortKey(title: String) = normalizedTitle(title)

    private fun id(kind: String, key: String) =
        UUID.nameUUIDFromBytes("$kind:$key".toByteArray(Charsets.UTF_8)).toString()
}
