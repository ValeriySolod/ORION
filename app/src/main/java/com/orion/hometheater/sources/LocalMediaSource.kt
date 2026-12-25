package com.orion.hometheater.sources

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import com.orion.network.AccessState
import com.orion.network.MediaAccessException
import com.orion.network.MediaEntry
import com.orion.network.MediaPath
import com.orion.network.MediaReader
import com.orion.network.MediaSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

internal class LocalMediaSource(
    private val resolver: ContentResolver,
    private val tree: Uri,
) : MediaSource {
    private val rootId = DocumentsContract.getTreeDocumentId(tree)

    override suspend fun list(folder: MediaPath): List<MediaEntry> = withContext(Dispatchers.IO) {
        access {
            val (id, entry) = resolve(folder)
            if (!entry.directory) unavailable()
            children(id) { it.distinctBy(MediaEntry::pathSegment).sortedWith(compareBy<MediaEntry> { !it.directory }
                .thenBy { it.name.lowercase(Locale.ROOT) }.thenBy { it.name }.thenBy { it.pathSegment }).toList() }
        }
    }

    override suspend fun metadata(path: MediaPath): MediaEntry =
        withContext(Dispatchers.IO) { access { resolve(path).second } }

    override suspend fun availability(): AccessState = withContext(Dispatchers.IO) {
        try {
            access {
                if (!resolve(MediaPath()).second.directory) unavailable()
                children(rootId) { it.firstOrNull() }
                AccessState.AVAILABLE
            }
        } catch (failure: MediaAccessException) {
            failure.state
        }
    }

    override fun stream(path: MediaPath, offset: Long) = readRange(path, offset, Long.MAX_VALUE)

    override fun readRange(path: MediaPath, offset: Long, length: Long) = flow {
        require(offset >= 0 && length >= 0)
        if (length == 0L) return@flow
        val (id, entry) = access { resolve(path) }
        if (entry.directory) unavailable()
        val descriptor = access { resolver.openAssetFileDescriptor(document(id), "r") ?: unavailable() }
        val input = try {
            access { descriptor.createInputStream() }
        } catch (failure: Exception) {
            try {
                descriptor.close()
            } catch (closeFailure: IOException) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
        try {
            val buffer = ByteArray(64 * 1024)
            var toSkip = offset
            if (offset > 0 && descriptor.declaredLength < 0 && descriptor.startOffset == 0L) {
                try {
                    Os.lseek(descriptor.fileDescriptor, offset, OsConstants.SEEK_SET)
                    toSkip = 0
                } catch (_: ErrnoException) {
                }
            }
            while (toSkip > 0) {
                currentCoroutineContext().ensureActive()
                val count = access { input.read(buffer, 0, minOf(toSkip, buffer.size.toLong()).toInt()) }
                if (count < 0) return@flow
                toSkip -= count
            }
            var remaining = length
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val count = access { input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt()) }
                if (count < 0) break
                remaining -= count
                emit(buffer.copyOf(count))
            }
        } finally {
            access { input.close() }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun openReader(path: MediaPath): MediaReader = withContext(Dispatchers.IO) {
        val (id, entry) = access { resolve(path) }
        if (entry.directory) unavailable()
        val descriptor = access { resolver.openFileDescriptor(document(id), "r") ?: unavailable() }
        val size = descriptor.statSize.takeIf { it >= 0 } ?: entry.size
        object : MediaReader {
            override val length: Long? = size
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                val count = try {
                    Os.pread(descriptor.fileDescriptor, buffer, offset, length, position)
                } catch (failure: ErrnoException) {
                    throw IOException(failure)
                }
                return if (count <= 0) -1 else count
            }
            override fun close() = descriptor.close()
        }
    }

    private suspend fun resolve(path: MediaPath): Pair<String, MediaEntry> {
        var id = rootId
        var entry = query(document(id)) { it.firstOrNull() } ?: unavailable()
        for (segment in path.segments) {
            if (!entry.directory) unavailable()
            entry = children(id) { rows -> rows.firstOrNull { it.pathSegment == segment } } ?: unavailable()
            id = String(Base64.decode(segment.drop(1), TOKEN_FLAGS), Charsets.UTF_8)
        }
        return id to entry
    }

    private suspend fun <T> children(id: String, select: (Sequence<MediaEntry>) -> T): T =
        query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), select)

    private fun document(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private suspend fun <T> query(uri: Uri, select: (Sequence<MediaEntry>) -> T): T {
        val coroutine = currentCoroutineContext()
        val result = resolver.query(uri, COLUMNS, null, null, null) ?: unavailable()
        return result.use { cursor ->
            val extras = cursor.extras
            if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                extras.getString(DocumentsContract.EXTRA_ERROR) != null) unavailable()
            select(sequence {
                while (cursor.moveToNext()) {
                    coroutine.ensureActive()
                    val id = cursor.getString(0) ?: unavailable()
                    val directory = cursor.getString(2) == Document.MIME_TYPE_DIR
                    yield(MediaEntry(cursor.getString(1) ?: id, directory,
                        if (directory || cursor.isNull(3)) null else cursor.getLong(3).takeIf { it >= 0 },
                        if (cursor.isNull(4)) 0 else cursor.getLong(4),
                        "~" + Base64.encodeToString(id.toByteArray(Charsets.UTF_8), TOKEN_FLAGS)))
                }
            })
        }
    }

    private inline fun <T> access(action: () -> T): T = try {
        action()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: MediaAccessException) {
        throw failure
    } catch (_: SecurityException) {
        throw MediaAccessException(AccessState.ACCESS_DENIED)
    } catch (_: IOException) {
        unavailable()
    } catch (_: IllegalArgumentException) {
        unavailable()
    } catch (_: IllegalStateException) {
        unavailable()
    }

    private fun unavailable(): Nothing = throw MediaAccessException(AccessState.FOLDER_UNAVAILABLE)

    private companion object {
        val TOKEN_FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    }
}
