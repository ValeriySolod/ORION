package com.orion.hometheater.sources

import android.content.Context
import com.orion.network.MediaKind
import com.orion.network.MediaPath
import com.orion.network.NetworkProtocol
import com.orion.network.SourceSettings
import com.orion.storage.Mutation
import com.orion.storage.Publication
import com.orion.storage.RecordKey
import com.orion.storage.Section
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal class SharedSourceStore(context: Context) {
    private val local = SourceStore(context)
    private val central = CentralStorage.get(context)

    suspend fun load(): List<SavedSource> {
        val connections = local.load()
        val index = central.index.value
        val shared = index.filterKeys { it.section == Section.SOURCES && it.id.startsWith(PREFIX) }
        val sources = shared.mapNotNull { (_, record) ->
            val json = record.json ?: return@mapNotNull null
            val settings = decode(JSONObject(json))
            val connection = connections.firstOrNull {
                it.settings.id == settings.id && it.settings.sameEndpoint(settings)
            }
            val resolved = connection?.settings?.let { settings.copy(uid = it.uid, gid = it.gid) } ?: settings
            SavedSource(resolved, connection?.credentials, record.revision)
        }
        return sources + connections.filter { source ->
            val settings = source.settings
            key(settings.id) !in shared && sources.none { it.settings.sameEndpoint(settings) }
        }
    }

    suspend fun save(source: SavedSource): List<SavedSource> {
        if (central.status.value == StorageStatus.UNCONFIGURED) return local.save(source)
        publish(source, remove = false)
        return load()
    }

    suspend fun remove(source: SavedSource): List<SavedSource> {
        if (central.status.value != StorageStatus.UNCONFIGURED) publish(source, remove = true)
        local.remove(source.settings.id)
        return load()
    }

    suspend fun register(source: SavedSource) {
        if (source.sharedRevision == null) publish(source, remove = false)
    }

    private suspend fun publish(source: SavedSource, remove: Boolean) {
        val repository = central.withRepository { it }
        val settings = source.settings
        central.writeTo(repository) { repo ->
            val records = repo.snapshot()
            val key = key(settings.id)
            val current = records[key]
            val value = if (remove) null else encode(settings).toString()
            if (current?.revision != source.sharedRevision && (current == null || current.json != value)) {
                throw IOException("Source was modified on the NAS")
            }
            if (!remove) {
                val duplicate = records.any { (other, record) ->
                    other != key && other.section == Section.SOURCES && other.id.startsWith(PREFIX) &&
                        record.json?.let { decode(JSONObject(it)).sameEndpoint(settings) } == true
                }
                if (duplicate) throw DuplicateSourceException()
            }
            if (current == null || current.json != value) {
                val guard = records[registry]
                val mutations = listOf(
                    Mutation(key, current?.revision, value),
                    Mutation(registry, guard?.revision, "{}"),
                )
                if (repo.commit(UUID.randomUUID(), mutations) != Publication.APPLIED) {
                    throw IOException("Source registry was modified on the NAS")
                }
            }
        }
        if (!remove) local.save(source)
    }

    companion object {
        private const val PREFIX = "network/"
        private val registry = RecordKey(Section.SOURCES, "network-registry")

        fun key(id: UUID) = RecordKey(Section.SOURCES, PREFIX + id)

        private fun SourceSettings.sameEndpoint(other: SourceSettings): Boolean {
            if (protocol != other.protocol || !host.equals(other.host, ignoreCase = true)) return false
            val smb = protocol == NetworkProtocol.SMB
            return share.equals(other.share, ignoreCase = smb) && folder.segments.size == other.folder.segments.size &&
                folder.segments.zip(other.folder.segments).all { (left, right) -> left.equals(right, ignoreCase = smb) }
        }

        private fun encode(settings: SourceSettings) = with(settings) {
            JSONObject().put("id", id.toString()).put("name", name).put("protocol", protocol.name)
                .put("host", host).put("share", share).put("folder", JSONArray(folder.segments))
                .put("kinds", JSONArray(kinds.sorted().map { it.name }))
        }

        private fun decode(json: JSONObject) = SourceSettings(
            UUID.fromString(json.getString("id")), json.getString("name"),
            NetworkProtocol.valueOf(json.getString("protocol")), json.getString("host"), json.getString("share"),
            MediaPath(json.getJSONArray("folder").strings()),
            json.getJSONArray("kinds").strings().map { MediaKind.valueOf(it) }.toSet(),
        )

        private fun JSONArray.strings() = List(length()) { getString(it) }
    }
}
