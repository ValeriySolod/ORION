package com.orion.hometheater.sources

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import com.orion.network.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

internal data class LocalSource(
    val id: UUID,
    val name: String,
    val tree: Uri,
    val kinds: Set<MediaKind>,
) {
    init {
        require(name.isNotBlank() && kinds.isNotEmpty())
        require(tree.scheme == "content" && tree.authority != null && DocumentsContract.isTreeUri(tree))
    }
}

internal class LocalSourceStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "local-source-connections"))
    private val resolver = context.contentResolver
    private val records = DeviceSourceRecords(CentralStorage.get(context))

    suspend fun load() = access { read() }

    suspend fun save(source: LocalSource, selectedNewGrant: Boolean): List<LocalSource> = access {
        val existing = read()
        if (existing.any { it.id != source.id && it.tree == source.tree }) throw DuplicateSourceException()
        val previous = existing.firstOrNull { it.id == source.id }
        val updated = if (previous == null) existing + source
            else existing.map { if (it.id == source.id) source else it }
        val hadGrant = resolver.persistedUriPermissions.any { it.uri == source.tree && it.isReadPermission }
        if (selectedNewGrant && !hadGrant) {
            resolver.takePersistableUriPermission(source.tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            write(updated)
            try {
                withContext(NonCancellable) { records.update(source) }
            } catch (failure: Exception) {
                write(existing)
                throw failure
            }
        } catch (failure: Exception) {
            if (selectedNewGrant && !hadGrant) release(source.tree)
            throw failure
        }
        if (previous != null && previous.tree != source.tree) release(previous.tree)
        updated
    }

    suspend fun remove(id: UUID): List<LocalSource> = access {
        val existing = read()
        val removed = existing.firstOrNull { it.id == id } ?: return@access existing
        val updated = existing.filterNot { it.id == id }
        records.update(removed, remove = true)
        write(updated)
        release(removed.tree)
        updated
    }

    private fun release(tree: Uri) {
        try {
            resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
    }

    private suspend fun <T> access(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { block() } }

    private fun read(): List<LocalSource> {
        val bytes = try {
            file.readFully()
        } catch (failure: FileNotFoundException) {
            if (file.baseFile.exists()) throw failure
            return emptyList()
        }
        val array = JSONArray(bytes.toString(Charsets.UTF_8))
        return List(array.length()) { index ->
            val item = array.getJSONObject(index)
            val kinds = item.getJSONArray("kinds")
            LocalSource(UUID.fromString(item.getString("id")), item.getString("name"),
                Uri.parse(item.getString("tree")),
                List(kinds.length()) { MediaKind.valueOf(kinds.getString(it)) }.toSet())
        }
    }

    private fun write(sources: List<LocalSource>) {
        val bytes = JSONArray(sources.map { source ->
            JSONObject().put("id", source.id.toString()).put("name", source.name)
                .put("tree", source.tree.toString()).put("kinds", JSONArray(source.kinds.map { it.name }))
        }).toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private companion object {
        val lock = Mutex()
    }
}
