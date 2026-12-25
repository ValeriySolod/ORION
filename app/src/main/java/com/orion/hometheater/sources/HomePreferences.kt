package com.orion.hometheater.sources

import com.orion.storage.Mutation
import com.orion.storage.Publication
import com.orion.storage.Record
import com.orion.storage.RecordKey
import com.orion.storage.Section
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal enum class HomeTile(val columns: Int = 1, val rows: Int = 1) {
    Continue(2, 2), New(2), Music, Photos, Random, Next, Favorite(2),
}

internal data class HomePreferences(
    val order: List<HomeTile> = HomeTile.entries,
    val hidden: Set<HomeTile> = emptySet(),
    val background: String = "",
) {
    companion object {
        val key = RecordKey(Section.SETTINGS, "home")

        fun read(record: Record?): HomePreferences {
            val json = record?.json?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return HomePreferences()
            fun tiles(field: String): List<HomeTile> {
                val values = json.optJSONArray(field) ?: return emptyList()
                return (0 until values.length()).mapNotNull { index ->
                    HomeTile.entries.firstOrNull { it.name == values.optString(index) }
                }.distinct()
            }
            return HomePreferences(
                (tiles("order") + HomeTile.entries).distinct(),
                tiles("hidden").toSet(),
                json.optString("background"),
            )
        }
    }

    fun json(): String = JSONObject()
        .put("order", JSONArray(order.map { it.name }))
        .put("hidden", JSONArray(HomeTile.entries.filter { it in hidden }.map { it.name }))
        .put("background", background)
        .toString()
}

internal suspend fun CentralStorage.updateHome(change: (HomePreferences) -> HomePreferences): Boolean =
    withContext(Dispatchers.IO) {
        val expected = withRepository { it }
        writeTo(expected) { repository ->
            val record = repository.snapshot()[HomePreferences.key]
            val current = HomePreferences.read(record)
            val next = change(current)
            next == current || repository.commit(
                UUID.randomUUID(),
                listOf(Mutation(HomePreferences.key, record?.revision, next.json())),
            ) == Publication.APPLIED
        }
    }
