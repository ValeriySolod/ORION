package com.orion.hometheater.sources

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.orion.network.MediaKind
import com.orion.network.MediaPath
import com.orion.network.NetworkProtocol
import com.orion.network.SmbCredentials
import com.orion.network.SourceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class SavedSource(val settings: SourceSettings, val credentials: SmbCredentials?, val sharedRevision: Long? = null)

internal class DuplicateSourceException : Exception()

internal class SourceStore(context: Context, private val filename: String = "network-sources") {
    private val file = AtomicFile(File(context.noBackupFilesDir, filename))
    private val lock = storeLock

    suspend fun replace(source: SavedSource) = access { write(listOf(source)) }

    suspend fun load(): List<SavedSource> = access { read() }

    suspend fun save(source: SavedSource): List<SavedSource> = access {
        val existing = read().toMutableList()
        val settings = source.settings
        if (existing.any {
            val other = it.settings
            other.id != settings.id && other.protocol == settings.protocol &&
                other.host.equals(settings.host, ignoreCase = true) && other.folder == settings.folder &&
                other.share.equals(settings.share, ignoreCase = settings.protocol == NetworkProtocol.SMB)
        }) throw DuplicateSourceException()
        val index = existing.indexOfFirst { it.settings.id == settings.id }
        if (index < 0) existing.add(source) else existing[index] = source
        write(existing)
        existing
    }

    suspend fun remove(id: UUID): List<SavedSource> = access {
        read().filterNot { it.settings.id == id }.also(::write)
    }

    private suspend fun <T> access(block: () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { block() } }

    private fun read(): List<SavedSource> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
        val bytes = file.readFully()
        require(bytes.size > IV_SIZE && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, bytes, 1, IV_SIZE))
        val clear = cipher.doFinal(bytes, IV_SIZE + 1, bytes.size - IV_SIZE - 1)
        return try {
            val array = JSONArray(clear.toString(Charsets.UTF_8))
            List(array.length()) { decode(array.getJSONObject(it)) }
        } finally {
            clear.fill(0)
        }
    }

    private fun write(sources: List<SavedSource>) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val clear = JSONArray(sources.map(::encode)).toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            cipher.doFinal(clear)
        } finally {
            clear.fill(0)
        }
        require(cipher.iv.size == IV_SIZE)
        val output = file.startWrite()
        try {
            output.write(1)
            output.write(cipher.iv)
            output.write(encrypted)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(
                keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
    }

    private fun encode(source: SavedSource): JSONObject {
        val s = source.settings
        return JSONObject()
            .put("id", s.id.toString()).put("name", s.name).put("protocol", s.protocol.name)
            .put("host", s.host).put("share", s.share)
            .put("folder", JSONArray(s.folder.segments))
            .put("kinds", JSONArray(s.kinds.map { it.name }))
            .put("uid", s.uid).put("gid", s.gid)
            .apply {
                source.credentials?.let {
                    put("user", it.user)
                    put("domain", it.domain)
                    put("password", it.password)
                }
            }
    }

    private fun decode(json: JSONObject): SavedSource {
        val path = json.getJSONArray("folder")
        val kinds = json.getJSONArray("kinds")
        return SavedSource(
            SourceSettings(
                UUID.fromString(json.getString("id")), json.getString("name"),
                NetworkProtocol.valueOf(json.getString("protocol")), json.getString("host"),
                json.getString("share"), MediaPath(List(path.length()) { path.getString(it) }),
                List(kinds.length()) { MediaKind.valueOf(kinds.getString(it)) }.toSet(),
                json.getInt("uid"), json.getInt("gid"),
            ),
            if (json.has("user")) SmbCredentials(json.getString("user"), json.getString("domain"),
                json.getString("password")) else null,
        )
    }

    private val keyAlias = if (filename == "network-sources") "orion.network.sources" else "orion.$filename"

    private companion object {
        val storeLock = Mutex()
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}
