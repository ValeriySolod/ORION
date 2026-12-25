package com.orion.network

import kotlinx.coroutines.flow.Flow
import java.io.IOException
import java.util.UUID

enum class NetworkProtocol { SMB, NFS }
enum class MediaKind { VIDEO, MUSIC, PHOTO }

data class MediaPath(val segments: List<String> = emptyList()) {
    init { require(segments.all(::validSegment)) }

    fun child(name: String) = MediaPath(segments + name)
    fun parent() = MediaPath(segments.dropLast(1))
    override fun toString() = segments.joinToString("/")

    companion object {
        fun validSegment(name: String) = name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }
    }
}

data class SourceSettings(
    val id: UUID,
    val name: String,
    val protocol: NetworkProtocol,
    val host: String,
    val share: String,
    val folder: MediaPath,
    val kinds: Set<MediaKind>,
    val uid: Int = 65534,
    val gid: Int = 65534,
) {
    init {
        require(name.isNotBlank() && kinds.isNotEmpty())
        require(host.matches(Regex("[A-Za-z0-9][A-Za-z0-9.-]*|[0-9A-Fa-f]*:[0-9A-Fa-f:.]+(%[A-Za-z0-9_.-]+)?")))
        require(uid >= 0 && gid >= 0)
        when (protocol) {
            NetworkProtocol.SMB -> require(MediaPath.validSegment(share))
            NetworkProtocol.NFS -> require(share == "/" || (share.startsWith("/") &&
                share.drop(1).split('/').all { MediaPath.validSegment(it) }))
        }
    }
}

class SmbCredentials(val user: String, val domain: String, val password: String) {
    init { require(user.isNotBlank()) }
}

data class MediaEntry(
    val name: String,
    val directory: Boolean,
    val size: Long?,
    val modifiedMillis: Long,
    val pathSegment: String = name,
)

enum class AccessState {
    AVAILABLE, NETWORK_UNAVAILABLE, TIMEOUT, ACCESS_DENIED, FOLDER_UNAVAILABLE, CONNECTION_FAILED,
}

class MediaAccessException(val state: AccessState) : IOException(state.name)

/**
 * An open file with positional reads. Calls block the current thread, so they belong on loader or I/O
 * threads. One reader keeps one connection open, which makes repeated seeks inexpensive.
 */
interface MediaReader : java.io.Closeable {
    /** File size in bytes, or null when the source does not report it. */
    val length: Long?

    /** Reads up to [length] bytes at [position]; returns -1 at the end of the file. */
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

interface MediaSource {
    suspend fun list(folder: MediaPath = MediaPath()): List<MediaEntry>
    suspend fun metadata(path: MediaPath): MediaEntry
    suspend fun availability(): AccessState
    fun stream(path: MediaPath, offset: Long = 0): Flow<ByteArray>
    fun readRange(path: MediaPath, offset: Long, length: Long): Flow<ByteArray>

    /** Opens [path] for positional reads. Credentials stay inside the source implementation. */
    suspend fun openReader(path: MediaPath): MediaReader
}
