package com.orion.network

import com.emc.ecs.nfsclient.nfs.NfsException
import com.emc.ecs.nfsclient.nfs.NfsSetAttributes
import com.emc.ecs.nfsclient.nfs.NfsStatus
import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.emc.ecs.nfsclient.nfs.io.NfsFileInputStream
import com.emc.ecs.nfsclient.nfs.NfsWriteRequest.FILE_SYNC
import com.emc.ecs.nfsclient.nfs.nfs3.Nfs3
import com.emc.ecs.nfsclient.rpc.CredentialUnix
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

class NasFiles(private val settings: SourceSettings, private val credentials: SmbCredentials?) {
    init {
        if (settings.protocol == NetworkProtocol.SMB) {
            require((listOf(settings.share) + settings.folder.segments).all { segment ->
                !segment.endsWith('.') && !segment.endsWith(' ') &&
                    segment.none { it in "<>|?*" || it.code == 34 }
            })
        }
    }

    suspend fun <T> access(block: (NasDirectory) -> T): T = withContext(Dispatchers.IO) {
        when (settings.protocol) {
            NetworkProtocol.SMB -> SmbBackend(settings, credentials).withShare {
                block(SmbDirectory(it, settings.folder))
            }
            NetworkProtocol.NFS -> {
                val client = Nfs3(settings.host, settings.share, CredentialUnix(settings.uid, settings.gid, null), 1)
                block(NfsDirectory(Nfs3File(client, settings.share), settings.folder))
            }
        }
    }
}

interface NasDirectory {
    fun names(path: MediaPath): List<String>
    fun mkdir(path: MediaPath)
    fun read(path: MediaPath, limit: Int): ByteArray?
    fun stage(path: MediaPath, bytes: ByteArray)
    fun publish(staged: MediaPath, target: MediaPath): Boolean
    fun removeStaged(path: MediaPath)
}

private class SmbDirectory(private val share: DiskShare, private val base: MediaPath) : NasDirectory {
    private fun wire(path: MediaPath) = (base.segments + path.segments).joinToString("\\")

    override fun names(path: MediaPath) = share.list(wire(path)).map { it.fileName }
        .filter { MediaPath.validSegment(it) }

    override fun mkdir(path: MediaPath) {
        try {
            share.mkdir(wire(path))
        } catch (error: SMBApiException) {
            if (!error.collision || !share.folderExists(wire(path))) throw error
        }
    }

    override fun read(path: MediaPath, limit: Int): ByteArray? = try {
        share.openFile(wire(path), setOf(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)).use {
            it.inputStream.use { stream -> stream.readBounded(limit) }
        }
    } catch (error: SMBApiException) {
        if (error.status.name in setOf("STATUS_OBJECT_NAME_NOT_FOUND", "STATUS_NO_SUCH_FILE")) null
        else throw error
    }

    override fun stage(path: MediaPath, bytes: ByteArray) {
        share.openFile(wire(path), setOf(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_CREATE, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)).use {
            var offset = 0
            while (offset < bytes.size) {
                val written = it.write(bytes, offset.toLong(), offset, minOf(bytes.size - offset, 65536))
                if (written <= 0) throw IOException("Incomplete SMB write")
                offset += written.toInt()
            }
            it.flush()
        }
    }

    override fun publish(staged: MediaPath, target: MediaPath): Boolean = try {
        share.openFile(wire(staged), setOf(AccessMask.DELETE), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)).use {
            it.rename(wire(target), false)
        }
        true
    } catch (error: SMBApiException) {
        if (!error.collision) throw error
        false
    }

    override fun removeStaged(path: MediaPath) = share.rm(wire(path))

    private val SMBApiException.collision get() = status.name == "STATUS_OBJECT_NAME_COLLISION"
}

private class NfsDirectory(private val root: Nfs3File, private val base: MediaPath) : NasDirectory {
    private fun file(path: MediaPath) = (base.segments + path.segments).fold(root) { dir, name ->
        dir.newChildFile(name)
    }

    override fun names(path: MediaPath): List<String> = file(path).list().filter { MediaPath.validSegment(it) }

    override fun mkdir(path: MediaPath) {
        try {
            file(path).mkdir(NfsSetAttributes(509L, null, null, null, null))
        } catch (error: NfsException) {
            if (error.status != NfsStatus.NFS3ERR_EXIST || !file(path).isDirectory) throw error
        }
    }

    override fun read(path: MediaPath, limit: Int): ByteArray? = try {
        val target = file(path)
        target.lookup()
        if (!target.isFile) throw IOException("Expected a regular NFS file")
        NfsFileInputStream(target).use { it.readBounded(limit) }
    } catch (error: NfsException) {
        if (error.status == NfsStatus.NFS3ERR_NOENT) null else throw error
    }

    override fun stage(path: MediaPath, bytes: ByteArray) {
        val target = file(path)
        if (!target.createNewFile()) throw IOException("NFS staging name in use")
        target.setMode(436L)
        var offset = 0
        var verifier: Long? = null
        val maxWrite = target.getNfs().getNfsFsInfo().wtmax.coerceAtMost(32768).toInt()
        while (offset < bytes.size) {
            val size = minOf(bytes.size - offset, maxWrite)
            if (size <= 0) throw IOException("Invalid NFS write size")
            val payload = ByteBuffer.wrap(bytes, offset, size).slice()
            val response = target.write(offset.toLong(), listOf(payload), FILE_SYNC, verifier)
            if (response.committed != FILE_SYNC || response.count !in 1..size ||
                (verifier != null && verifier != response.verf)
            ) throw IOException("NFS did not confirm a stable write")
            offset += response.count
            verifier = response.verf
        }
    }

    override fun publish(staged: MediaPath, target: MediaPath): Boolean = try {
        file(target).link(file(staged))
        true
    } catch (error: NfsException) {
        if (error.status != NfsStatus.NFS3ERR_EXIST) throw error
        false
    }

    override fun removeStaged(path: MediaPath) {
        file(path).remove()
    }
}

private fun InputStream.readBounded(limit: Int): ByteArray {
    val result = ByteArrayOutputStream()
    val chunk = ByteArray(32768)
    while (true) {
        val count = read(chunk)
        if (count < 0) return result.toByteArray()
        if (count == 0 || count > limit - result.size()) throw IOException("Invalid NAS file length")
        result.write(chunk, 0, count)
    }
}
