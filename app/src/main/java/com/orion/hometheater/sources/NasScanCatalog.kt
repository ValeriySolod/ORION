package com.orion.hometheater.sources

import com.orion.network.MediaPath
import com.orion.scanner.CompletedScan
import com.orion.scanner.ScanBaseline
import com.orion.scanner.ScanCatalog
import com.orion.scanner.ScanPublication
import com.orion.scanner.ScanSourceKey
import com.orion.storage.Mutation
import com.orion.storage.NasRepository
import com.orion.storage.Publication
import com.orion.storage.Record
import com.orion.storage.RecordKey
import com.orion.storage.Section
import org.json.JSONArray
import org.json.JSONObject

internal class NasScanCatalog(
    private val central: CentralStorage,
    private val repository: NasRepository,
    private val localDescriptor: String?,
    private val networkRevision: Long?,
) : ScanCatalog {
    override suspend fun baseline(source: ScanSourceKey): ScanBaseline? =
        baseline(repository.snapshot(), source)

    override suspend fun publish(scan: CompletedScan): ScanPublication = central.writeTo(repository) { repo ->
        val records = repo.snapshot()
        val marker = marker(scan.source)
        val previous = records[marker]
        val operation = scan.operationId.toString()
        if (previous?.revision?.toString() != scan.baselineRevision && repo.hasCommitted(scan.operationId)) {
            return@writeTo ScanPublication.APPLIED
        }
        if (previous?.revision?.toString() != scan.baselineRevision) {
            return@writeTo ScanPublication.STALE_BASELINE
        }

        val changes = mutableListOf<Mutation>()
        if (localDescriptor != null) {
            val key = DeviceSourceRecords.key(scan.source.id)
            val previousSource = records[key]
            if (previousSource?.json != localDescriptor) {
                changes += Mutation(key, previousSource?.revision, localDescriptor)
            }
        }
        val now = System.currentTimeMillis()
        for (item in scan.observedChanges.added + scan.observedChanges.changed) {
            val key = itemKey(scan.source, item.path)
            val old = records[key]
            val addedAt = old?.json?.let(::JSONObject)?.optLong(ADDED_AT)?.takeIf { it > 0 }
                ?: if (old == null) now else null
            changes += Mutation(key, old?.revision, ScanItemJson.encode(item).put(ADDED_AT, addedAt).toString())
        }
        for (path in scan.observedChanges.missing) {
            val key = itemKey(scan.source, path)
            val record = records[key] ?: continue
            val value = record.json ?: continue
            changes += Mutation(key, record.revision, JSONObject(value).put("missing", true).toString())
        }

        val duplicates = JSONArray(scan.duplicateGroups.map { group ->
            JSONObject().put("digest", group.digest).put("files", JSONArray(group.files.map {
                JSONObject().put("source", it.source.id.toString()).put("selection", it.source.selection)
                    .put("path", JSONArray(it.path.segments))
            }))
        })
        changes += Mutation(marker, previous?.revision,
            JSONObject().put("operation", operation).put("duplicates", duplicates).toString())
        val required = networkRevision?.let { mapOf(SharedSourceStore.key(scan.source.id) to it) }.orEmpty()
        when (repo.commit(scan.operationId, changes, required)) {
            Publication.APPLIED -> ScanPublication.APPLIED
            Publication.CONFLICT -> ScanPublication.STALE_BASELINE
        }
    }

    companion object {
        /** Time of the first publication of a catalog item; older items without it stay undated. */
        const val ADDED_AT = "addedAt"

        fun baseline(records: Map<RecordKey, Record>, source: ScanSourceKey): ScanBaseline? {
            val revision = records[marker(source)]?.revision ?: return null
            val prefix = prefix(source) + "/item/"
            val items = records.asSequence().filter { (key, record) ->
                key.section == Section.CATALOG && key.id.startsWith(prefix) && record.json != null
            }.map { JSONObject(it.value.json!!) }.filterNot { it.optBoolean("missing") }
                .map(ScanItemJson::decode).associateBy { it.path }
            return ScanBaseline(revision.toString(), items)
        }

        private fun marker(source: ScanSourceKey) = RecordKey(Section.CATALOG, prefix(source) + "/scan")
        private fun prefix(source: ScanSourceKey) = "${source.id}/${source.selection}"
        private fun itemKey(source: ScanSourceKey, path: MediaPath) = RecordKey(
            Section.CATALOG, prefix(source) + "/item/" + digest(path.toString()),
        )

        private fun digest(value: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
