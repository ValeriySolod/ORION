package com.orion.hometheater.ui

import com.orion.hometheater.R
import com.orion.hometheater.sources.HomeTile
import com.orion.library.Artwork
import com.orion.library.LibraryView
import com.orion.library.PlaybackPosition
import com.orion.library.WatchStatus
import com.orion.library.Work
import com.orion.library.WorkKind

internal val HomeTile.label: Int
    get() = when (this) {
        HomeTile.Continue -> R.string.watching_continue
        HomeTile.New -> R.string.home_new
        HomeTile.Music -> R.string.orion_menu_music
        HomeTile.Photos -> R.string.orion_menu_photos
        HomeTile.Random -> R.string.home_random
        HomeTile.Next -> R.string.home_next
        HomeTile.Favorite -> R.string.home_favorite
    }

internal data class HomeMedia(
    val work: Work,
    val art: Artwork = work.art,
    val subtitle: String? = work.details.year?.toString(),
    val watch: WatchItem? = null,
    val position: PlaybackPosition? = null,
    val season: Int? = null,
    val episode: Int? = null,
)

internal fun homeMedia(view: LibraryView): Map<HomeTile, HomeMedia> = buildMap {
    val library = view.library
    val latest = library.works.asSequence()
        .flatMap { library.units(it).asSequence() }
        .mapNotNull { unit -> view.resume(unit)?.let { unit to it } }
        .filter { (unit, position) ->
            val versions = library.versionsOfUnit(unit)
            val version = versions.firstOrNull { it.id == position.versionId } ?: versions.firstOrNull()
            version?.primary?.availableHere == true
        }
        .maxByOrNull { it.second.at }
    if (latest != null) {
        val (unit, position) = latest
        val episode = library.episodes[unit]
        val work = library.byId[episode?.seriesId ?: unit]
        val watch = watchingItem(view, unit, position.versionId, position.positionMs, position.durationMs)
        if (work != null && watch?.request?.location?.availableHere == true) {
            put(HomeTile.Continue, HomeMedia(work, episode?.art?.withFallback(work.art) ?: work.art, watch = watch, position = position))
        }
    }

    view.newArrivals(WorkKind.FILM, 1).firstOrNull()?.let { put(HomeTile.New, HomeMedia(it)) }
    val films = library.works.filter { it.kind == WorkKind.FILM }
    films.randomOrNull()?.let { put(HomeTile.Random, HomeMedia(it)) }
    films.firstOrNull { it.id in view.favorites }?.let { put(HomeTile.Favorite, HomeMedia(it)) }

    val next = library.works.asSequence().filter { it.kind == WorkKind.SERIES }
        .sortedByDescending { it.recency }
        .firstNotNullOfOrNull { work ->
            val episodes = work.episodes
            val index = episodes.indexOfFirst { view.status(it.id) != WatchStatus.WATCHED }
            episodes.getOrNull(index)?.takeIf { index > 0 && view.status(it.id) == WatchStatus.UNWATCHED }
                ?.let { HomeMedia(work, it.art.withFallback(work.art), it.title, season = it.season, episode = it.number) }
        }
    if (next != null) put(HomeTile.Next, next)
}

internal data class HomeCell(val tile: HomeTile, val column: Int, val row: Int) {
    val right get() = column + tile.columns
    val bottom get() = row + tile.rows
}

internal fun homeMosaic(tiles: List<HomeTile>): List<HomeCell> {
    fun place(index: Int, occupied: Int): List<HomeCell>? {
        val tile = tiles.getOrNull(index) ?: return emptyList()
        for (row in 0..3 - tile.rows) {
            for (column in 0..4 - tile.columns) {
                val cell = HomeCell(tile, column, row)
                var mask = 0
                for (y in row until cell.bottom) {
                    for (x in column until cell.right) mask = mask or (1 shl (y * 4 + x))
                }
                if (occupied and mask != 0) continue
                val rest = place(index + 1, occupied or mask) ?: continue
                return listOf(cell) + rest
            }
        }
        return null
    }
    return place(0, 0).orEmpty()
}

private fun Artwork.withFallback(other: Artwork) = Artwork(poster ?: other.poster, backdrop ?: other.backdrop)
