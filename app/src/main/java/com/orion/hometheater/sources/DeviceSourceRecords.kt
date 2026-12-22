package com.orion.hometheater.sources

import com.orion.storage.Mutation
import com.orion.storage.Publication
import com.orion.storage.RecordKey
import com.orion.storage.Section
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal class DeviceSourceRecords(private val central: CentralStorage) {
    fun id(source: LocalSource) = UUID.nameUUIDFromBytes(
        "${central.deviceId}:${source.id}".toByteArray(Charsets.UTF_8),
    )

    fun describe(source: LocalSource): String = JSONObject()
        .put("owner", central.deviceId.toString()).put("type", "device")
        .put("name", source.name).put("kinds", JSONArray(source.kinds.sorted().map { it.name }))
        .toString()

    suspend fun update(source: LocalSource, remove: Boolean = false) {
        if (central.status.value == StorageStatus.UNCONFIGURED) return
        val repository = central.withRepository { it }
        central.writeTo(repository) { repo ->
            val recordKey = key(id(source))
            val previous = repo.snapshot()[recordKey]
            val next = if (remove) null else describe(source)
            if (previous?.json != next && repo.commit(
                    UUID.randomUUID(), listOf(Mutation(recordKey, previous?.revision, next)),
                ) != Publication.APPLIED
            ) throw IOException("Device source changed on the NAS")
        }
    }

    companion object {
        fun key(id: UUID) = RecordKey(Section.SOURCES, "device/$id")
    }
}
