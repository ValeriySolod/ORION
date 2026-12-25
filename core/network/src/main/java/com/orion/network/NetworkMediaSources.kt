package com.orion.network

import com.emc.ecs.nfsclient.mount.MountException
import com.emc.ecs.nfsclient.mount.MountStatus
import com.emc.ecs.nfsclient.nfs.NfsException
import com.emc.ecs.nfsclient.nfs.NfsStatus
import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.emc.ecs.nfsclient.nfs.nfs3.Nfs3
import com.emc.ecs.nfsclient.rpc.CredentialUnix
import com.hierynomus.msdtyp.AccessMask.GENERIC_READ
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OPEN
import com.hierynomus.mssmb2.SMB2CreateOptions.FILE_NON_DIRECTORY_FILE
import com.hierynomus.mssmb2.SMB2Dialect.*
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.commons.socket.ProxySocketFactory
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException

class NetworkMediaSources(private val hasNetwork: () -> Boolean) {
    fun open(settings: SourceSettings, credentials: SmbCredentials? = null): MediaSource {
        val backend = when (settings.protocol) {
            NetworkProtocol.SMB -> SmbBackend(settings, credentials)
            NetworkProtocol.NFS -> NfsBackend(settings)
        }
        return object : MediaSource {
            private fun full(path: MediaPath) = MediaPath(settings.folder.segments + path.segments)

            override suspend fun list(folder: MediaPath) = withContext(Dispatchers.IO) {
                networkCall {
                    backend.list(full(folder)).sortedWith(
                        compareBy<MediaEntry> { !it.directory }
                            .thenBy { it.name.lowercase(Locale.ROOT) }
                            .thenBy { it.name },
                    )
                }
            }

            override suspend fun metadata(path: MediaPath) = withContext(Dispatchers.IO) {
                networkCall { backend.metadata(full(path)) }
            }

            override suspend fun availability(): AccessState = try {
                list()
                AccessState.AVAILABLE
            } catch (failure: MediaAccessException) {
                failure.state
            }

            override fun stream(path: MediaPath, offset: Long) = readRange(path, offset, Long.MAX_VALUE)

            override fun readRange(path: MediaPath, offset: Long, length: Long) = flow {
                require(offset >= 0 && length >= 0)
                if (length == 0L) return@flow
                networkCall {
                    val buffer = ByteArray(64 * 1024)
                    var position = offset
                    var remaining = minOf(length, Long.MAX_VALUE - offset)
                    backend.read(full(path)) { read ->
                        while (remaining > 0) {
                            currentCoroutineContext().ensureActive()
                            val count = read(buffer, position, minOf(remaining, buffer.size.toLong()).toInt())
                            if (count <= 0) break
                            position += count
                            remaining -= count
                            emit(buffer.copyOf(count))
                        }
                    }
                }
            }.flowOn(Dispatchers.IO)

            override suspend fun openReader(path: MediaPath): MediaReader = withContext(Dispatchers.IO) {
                val reader = networkCall { backend.openReader(full(path)) }
                object : MediaReader {
                    override val length get() = reader.length
                    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                        require(position >= 0 && offset >= 0 && length >= 0 && offset + length <= buffer.size)
                        if (length == 0) return 0
                        return networkCall { reader.read(position, buffer, offset, length) }
                    }
                    override fun close() = reader.close()
                }
            }
        }
    }

    private inline fun <T> networkCall(action: () -> T): T {
        if (!hasNetwork()) throw MediaAccessException(AccessState.NETWORK_UNAVAILABLE)
        try {
            return action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val causes = generateSequence<Throwable>(error) { it.cause }.take(12).toList()
            val smbStatus = causes.filterIsInstance<SMBApiException>().firstOrNull()?.status?.name
            val nfsStatus = causes.filterIsInstance<NfsException>().firstOrNull()?.status
            val mountStatus = causes.filterIsInstance<MountException>().firstOrNull()?.status
            val message = causes.joinToString(" ") { it.message.orEmpty().lowercase(Locale.ROOT) }
            val state = when {
                !hasNetwork() || causes.any { it is NoRouteToHostException } ->
                    AccessState.NETWORK_UNAVAILABLE
                causes.any { it is SocketTimeoutException || it is TimeoutException } ||
                    "timed out" in message || "timeout" in message -> AccessState.TIMEOUT
                smbStatus in smbAccessErrors || nfsStatus == NfsStatus.NFS3ERR_ACCES ||
                    nfsStatus == NfsStatus.NFS3ERR_PERM || mountStatus == MountStatus.MNT3ERR_ACCES ||
                    mountStatus == MountStatus.MNT3ERR_PERM ||
                    causes.any { it is SecurityException } ||
                    listOf("access denied", "permission denied", "auth_error").any { it in message } ->
                    AccessState.ACCESS_DENIED
                smbStatus in smbPathErrors || nfsStatus in nfsPathErrors ||
                    mountStatus == MountStatus.MNT3ERR_NOENT || mountStatus == MountStatus.MNT3ERR_NOTDIR ||
                    causes.any { it is FileNotFoundException } ->
                    AccessState.FOLDER_UNAVAILABLE
                causes.any { it is ConnectException || it is UnknownHostException } ->
                    AccessState.CONNECTION_FAILED
                else -> AccessState.CONNECTION_FAILED
            }
            throw MediaAccessException(state)
        }
    }

    private companion object {
        val smbAccessErrors = setOf(
            "STATUS_ACCESS_DENIED", "STATUS_LOGON_FAILURE", "STATUS_WRONG_PASSWORD",
            "STATUS_ACCOUNT_RESTRICTION", "STATUS_ACCOUNT_DISABLED", "STATUS_ACCOUNT_LOCKED_OUT",
            "STATUS_PASSWORD_EXPIRED", "STATUS_PASSWORD_MUST_CHANGE",
        )
        val smbPathErrors = setOf(
            "STATUS_BAD_NETWORK_NAME", "STATUS_OBJECT_PATH_NOT_FOUND", "STATUS_OBJECT_NAME_NOT_FOUND",
            "STATUS_NOT_A_DIRECTORY", "STATUS_NO_SUCH_FILE", "STATUS_FILE_IS_A_DIRECTORY",
        )
        val nfsPathErrors = setOf(NfsStatus.NFS3ERR_NOENT, NfsStatus.NFS3ERR_NOTDIR, NfsStatus.NFS3ERR_STALE)
    }
}

internal typealias ReadAt = (ByteArray, Long, Int) -> Int

internal interface Backend {
    fun list(path: MediaPath): List<MediaEntry>
    fun metadata(path: MediaPath): MediaEntry
    suspend fun read(path: MediaPath, consume: suspend (ReadAt) -> Unit)
    fun openReader(path: MediaPath): MediaReader
}

internal class SmbBackend(
    private val settings: SourceSettings,
    private val credentials: SmbCredentials?,
) : Backend {
    internal inline fun <T> withShare(action: (DiskShare) -> T): T {
        SMBClient(config).use { client ->
            client.connect(settings.host).use { connection ->
                val password = credentials?.password?.toCharArray()
                try {
                    val auth = if (credentials == null) AuthenticationContext.anonymous()
                    else AuthenticationContext(credentials.user, password, credentials.domain)
                    connection.authenticate(auth).use { session ->
                        session.connectShare(settings.share).use { share ->
                            if (share !is DiskShare) throw FileNotFoundException()
                            return action(share)
                        }
                    }
                } finally {
                    password?.fill('\u0000')
                }
            }
        }
    }

    override fun list(path: MediaPath) = withShare { share ->
        share.list(wirePath(path)).filter { MediaPath.validSegment(it.fileName) }.map {
            val directory = it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
            MediaEntry(it.fileName, directory, it.endOfFile.takeUnless { directory },
                it.lastWriteTime.toEpochMillis())
        }
    }

    override fun metadata(path: MediaPath) = withShare { share ->
        val info = share.getFileInformation(wirePath(path))
        val directory = info.standardInformation.isDirectory
        MediaEntry(path.segments.lastOrNull() ?: settings.share, directory,
            info.standardInformation.endOfFile.takeUnless { directory },
            info.basicInformation.lastWriteTime.toEpochMillis())
    }

    override suspend fun read(path: MediaPath, consume: suspend (ReadAt) -> Unit) =
        withShare { share ->
            share.openFile(wirePath(path), setOf(GENERIC_READ), null, SMB2ShareAccess.ALL,
                FILE_OPEN, setOf(FILE_NON_DIRECTORY_FILE)).use { file ->
                consume { bytes, position, length -> file.read(bytes, position, 0, length) }
            }
        }

    /** Keeps the connection, session, share and file handle open until the reader is closed. */
    override fun openReader(path: MediaPath): MediaReader {
        val opened = ArrayList<AutoCloseable>(5)
        fun closeAll() {
            opened.asReversed().forEach { runCatching { it.close() } }
            opened.clear()
        }
        try {
            val client = SMBClient(config).also { opened += it }
            val connection = client.connect(settings.host).also { opened += it }
            val password = credentials?.password?.toCharArray()
            val session = try {
                val auth = if (credentials == null) AuthenticationContext.anonymous()
                else AuthenticationContext(credentials.user, password, credentials.domain)
                connection.authenticate(auth)
            } finally {
                password?.fill('\u0000')
            }
            opened += session
            val share = session.connectShare(settings.share).also { opened += it }
            if (share !is DiskShare) throw FileNotFoundException()
            val file = share.openFile(wirePath(path), setOf(GENERIC_READ), null, SMB2ShareAccess.ALL,
                FILE_OPEN, setOf(FILE_NON_DIRECTORY_FILE)).also { opened += it }
            val size = file.fileInformation.standardInformation.endOfFile
            return object : MediaReader {
                override val length: Long = size
                override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    if (position >= size) return -1
                    val count = file.read(buffer, position, offset, length)
                    return if (count <= 0) -1 else count
                }
                override fun close() = closeAll()
            }
        } catch (error: Exception) {
            closeAll()
            throw error
        }
    }

    private fun wirePath(path: MediaPath) = path.segments.joinToString("\\")

    internal companion object {
        val config = SmbConfig.builder()
            .withDialects(SMB_2_0_2, SMB_2_1, SMB_3_0, SMB_3_0_2, SMB_3_1_1)
            .withMultiProtocolNegotiate(false)
            .withSocketFactory(ProxySocketFactory(5_000))
            .withTimeout(10, SECONDS)
            .withSoTimeout(20, SECONDS)
            .build()
    }
}

private class NfsBackend(private val settings: SourceSettings) : Backend {
    private fun file(path: MediaPath): Nfs3File {
        val client = Nfs3(settings.host, settings.share, CredentialUnix(settings.uid, settings.gid, null), 1)
        val root = Nfs3File(client, settings.share)
        return path.segments.fold(root) { parent, name -> parent.newChildFile(name) }
    }

    private fun entry(file: Nfs3File): MediaEntry {
        val directory = file.isDirectory
        return MediaEntry(file.name.ifEmpty { settings.share }, directory,
            if (directory) null else file.lengthEx(), file.lastModified())
    }

    override fun list(path: MediaPath): List<MediaEntry> {
        val folder = file(path)
        if (!folder.isDirectory) throw FileNotFoundException()
        return folder.listFiles().filter { MediaPath.validSegment(it.name) && (it.isDirectory || it.isFile) }
            .map(::entry)
    }

    override fun metadata(path: MediaPath) = entry(file(path))

    override suspend fun read(path: MediaPath, consume: suspend (ReadAt) -> Unit) {
        val file = file(path)
        if (!file.isFile) throw FileNotFoundException()
        consume { bytes, position, length -> file.read(position, length, bytes, 0).bytesRead }
    }

    override fun openReader(path: MediaPath): MediaReader {
        val file = file(path)
        if (!file.isFile) throw FileNotFoundException()
        val size = file.lengthEx()
        return object : MediaReader {
            override val length: Long = size
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= size) return -1
                val count = file.read(position, length, buffer, offset).bytesRead
                return if (count <= 0) -1 else count
            }
            override fun close() = Unit
        }
    }
}
