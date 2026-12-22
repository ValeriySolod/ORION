package com.orion.storage

import com.orion.network.MediaPath
import com.orion.network.NasDirectory
import com.orion.network.NasFiles
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

enum class Section {
    CATALOG, SOURCES, METADATA, HISTORY, POSITIONS, FAVORITES, COLLECTIONS, PLAYLISTS, SETTINGS
}

enum class Artwork(val folder: String) {
    POSTER("posters"), COVER("covers"), BACKDROP("backdrops"), THUMBNAIL("thumbnails")
}

data class RecordKey(val section: Section, val id: String) {
    init { require(id.isNotBlank() && id.length <= 4096) }
}

data class Record(val revision: Long, val json: String?)
data class Mutation(val key: RecordKey, val expectedRevision: Long?, val json: String?)
enum class Publication { APPLIED, CONFLICT }
class InvalidRepository : IOException()

class NasRepository(private val files: NasFiles) {
    private val lock = Mutex()
    private var identity: UUID? = null
    private var revision = 0L
    private var head = ""
    private var records = emptyMap<RecordKey, Record>()
    private val operations = mutableMapOf<UUID, String>()

    suspend fun connect(create: Boolean, expectedId: UUID? = null): UUID = lock.withLock {
        files.access { directory ->
            if (create) initialize(directory)
            val id = readIdentity(directory)
            if (expectedId != null && id != expectedId) throw InvalidRepository()
            refresh(directory)
            id
        }
    }

    suspend fun snapshot(): Map<RecordKey, Record> = lock.withLock {
        files.access { refresh(it) }
        records.toMap()
    }

    suspend fun hasCommitted(operation: UUID): Boolean = lock.withLock {
        files.access { refresh(it) }
        operation in operations
    }

    suspend fun writable(): Boolean = lock.withLock {
        files.access { directory ->
            val id = readIdentity(directory)
            if (id != identity) throw InvalidRepository()
            val target = commits.child("probe-${UUID.randomUUID()}")
            val first = byteArrayOf(1)
            try {
                place(directory, target, first) &&
                    !place(directory, target, byteArrayOf(2)) &&
                    directory.read(target, 2)?.contentEquals(first) == true
            } finally {
                runCatching { directory.removeStaged(target) }
            }
        }
    }

    suspend fun commit(
        operation: UUID,
        changes: List<Mutation>,
        requiredRevisions: Map<RecordKey, Long?> = emptyMap(),
    ): Publication = lock.withLock {
        require(changes.isNotEmpty() && changes.map { it.key }.distinct().size == changes.size)
        val patch = JSONArray(changes.map { change ->
            change.json?.let(::JSONObject)
            JSONObject().put("section", change.key.section.name).put("id", change.key.id)
                .put("expected", change.expectedRevision ?: JSONObject.NULL)
                .put("value", change.json ?: JSONObject.NULL)
        }).toString()
        val fingerprint = digest(patch.toByteArray(Charsets.UTF_8))
        files.access { directory ->
            repeat(8) {
                refresh(directory)
                operations[operation]?.let { previous ->
                    require(previous == fingerprint)
                    return@access Publication.APPLIED
                }
                if (changes.any { records[it.key]?.revision != it.expectedRevision } ||
                    requiredRevisions.any { (key, expected) -> records[key]?.revision != expected }
                ) {
                    return@access Publication.CONFLICT
                }

                val sequence = Math.incrementExact(revision)
                val body = JSONObject().put("repository", identity.toString()).put("format", VERSION)
                    .put("schema", VERSION).put("revision", sequence).put("parent", head)
                    .put("operation", operation.toString()).put("patch", patch).toString()
                val hash = digest(body.toByteArray(Charsets.UTF_8))
                val encoded = JSONObject().put("body", body).put("sha256", hash)
                    .toString().toByteArray(Charsets.UTF_8)
                require(encoded.size <= MAX_COMMIT)
                val outcome = runCatching { place(directory, commitPath(sequence), encoded) }
                refresh(directory)
                if (operations[operation] == fingerprint) return@access Publication.APPLIED
                outcome.getOrThrow()
                if (revision < sequence) throw IOException("Commit outcome is not visible")
            }
            Publication.CONFLICT
        }
    }

    suspend fun storeArtwork(kind: Artwork, bytes: ByteArray): String = lock.withLock {
        require(bytes.isNotEmpty() && bytes.size <= MAX_ARTWORK)
        val id = digest(bytes)
        files.access { directory ->
            refresh(directory)
            val target = assets.child(kind.folder).child(id)
            if (directory.read(target, MAX_ARTWORK) == null) place(directory, target, bytes)
            if (directory.read(target, MAX_ARTWORK)?.contentEquals(bytes) != true) throw InvalidRepository()
        }
        id
    }

    suspend fun readArtwork(kind: Artwork, id: String): ByteArray? = lock.withLock {
        require(id.matches(Regex("[a-f0-9]{64}")))
        files.access { directory ->
            if (readIdentity(directory) != identity) throw InvalidRepository()
            directory.read(assets.child(kind.folder).child(id), MAX_ARTWORK)?.also {
                if (digest(it) != id) throw InvalidRepository()
            }
        }
    }

    suspend fun storeTmdbMaterial(bytes: ByteArray, receivedAt: Long): String = lock.withLock {
        require(bytes.isNotEmpty() && bytes.size <= MAX_ARTWORK)
        val id = "$receivedAt-" + UUID.randomUUID()
        require(tmdbUsable(id, System.currentTimeMillis()))
        files.access { directory ->
            if (readIdentity(directory) != identity) throw InvalidRepository()
            refresh(directory)
            if (tmdbRevoked()) throw InvalidRepository()
            directory.mkdir(tmdb)
            val temp = tmdb.child("$id.part")
            try {
                directory.stage(temp, bytes)
                if (!directory.publish(temp, tmdb.child(id))) throw InvalidRepository()
            } finally {
                runCatching { directory.removeStaged(temp) }
            }
        }
        id
    }

    suspend fun readTmdbMaterial(id: String): ByteArray? = lock.withLock {
        if (!tmdbUsable(id, System.currentTimeMillis())) return@withLock null
        files.access { directory ->
            if (readIdentity(directory) != identity) throw InvalidRepository()
            refresh(directory)
            if (tmdbRevoked() || "tmdb-materials" !in directory.names(root)) return@access null
            directory.read(tmdb.child(id), MAX_ARTWORK)
                ?.takeIf { tmdbUsable(id, System.currentTimeMillis()) }
        }
    }

    suspend fun purgeTmdbMaterials(revoked: Boolean) = lock.withLock {
        files.access { directory ->
            if (readIdentity(directory) != identity) throw InvalidRepository()
            if ("tmdb-materials" !in directory.names(root)) return@access
            val now = System.currentTimeMillis()
            var failure: Exception? = null
            for (name in directory.names(tmdb)) {
                val id = name.removeSuffix(".part")
                if (tmdbReceivedAt(id) == null || (!revoked && tmdbUsable(id, now))) continue
                try {
                    directory.removeStaged(tmdb.child(name))
                } catch (error: Exception) {
                    failure = error
                }
            }
            failure?.let { throw it }
        }
    }

    private fun tmdbRevoked() = records[RecordKey(Section.SETTINGS, "metadata")]?.json
        ?.let { JSONObject(it).optBoolean("tmdbRevoked") } == true

    private fun initialize(directory: NasDirectory) {
        directory.mkdir(root)
        val names = directory.names(root)
        if ("repository.json" in names) throw InvalidRepository()
        if (names.any { it !in setOf("commits", "staging", "assets") }) throw InvalidRepository()
        directory.mkdir(staging)
        directory.mkdir(commits)
        if (directory.names(commits).isNotEmpty()) throw InvalidRepository()
        directory.mkdir(assets)
        Artwork.entries.forEach { directory.mkdir(assets.child(it.folder)) }
        val id = UUID.randomUUID()
        val manifest = JSONObject().put("id", id.toString()).put("format", VERSION).put("schema", VERSION)
        if (!place(directory, manifestPath, manifest.toString().toByteArray(Charsets.UTF_8)) ||
            readIdentity(directory) != id
        ) throw InvalidRepository()
    }

    private fun readIdentity(directory: NasDirectory): UUID {
        val bytes = directory.read(manifestPath, 4096) ?: throw InvalidRepository()
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        if (json.getInt("format") != VERSION || json.getInt("schema") != VERSION) throw InvalidRepository()
        return UUID.fromString(json.getString("id"))
    }

    private fun refresh(directory: NasDirectory) {
        val id = readIdentity(directory)
        if (identity != null && identity != id) throw InvalidRepository()
        val sequences = directory.names(commits).mapNotNull { filename ->
            if (filename.startsWith("probe-")) return@mapNotNull null
            val n = filename.removeSuffix(".json").toLongOrNull() ?: throw InvalidRepository()
            if (n <= 0 || filename != revisionName(n)) throw InvalidRepository()
            n
        }.sorted()
        if (sequences.size.toLong() < revision || sequences.withIndex().any { it.value != it.index + 1L }) {
            throw InvalidRepository()
        }
        if (revision > 0 && readEnvelope(directory, revision).first != head) throw InvalidRepository()
        val updated = records.toMutableMap()
        val accepted = mutableMapOf<UUID, String>()
        var previous = head
        for (sequence in sequences.drop(revision.toInt())) {
            val (hash, body) = readEnvelope(directory, sequence)
            if (body.getInt("format") != VERSION || body.getInt("schema") != VERSION ||
                body.getLong("revision") != sequence || body.getString("parent") != previous ||
                body.getString("repository") != id.toString()
            ) throw InvalidRepository()
            val operation = UUID.fromString(body.getString("operation"))
            val patch = body.getString("patch")
            if (operation in operations || accepted.put(operation, digest(patch.toByteArray(Charsets.UTF_8))) != null) {
                throw InvalidRepository()
            }
            val changes = JSONArray(patch)
            val seen = mutableSetOf<RecordKey>()
            if (changes.length() == 0) throw InvalidRepository()
            for (index in 0 until changes.length()) {
                val entry = changes.getJSONObject(index)
                val key = RecordKey(Section.valueOf(entry.getString("section")), entry.getString("id"))
                val expected = if (entry.isNull("expected")) null else entry.getLong("expected")
                if (!seen.add(key) || updated[key]?.revision != expected) throw InvalidRepository()
                val value = if (entry.isNull("value")) null else entry.getString("value")
                value?.let(::JSONObject)
                updated[key] = Record(sequence, value)
            }
            previous = hash
        }
        identity = id
        revision = sequences.size.toLong()
        head = previous
        records = updated
        operations.putAll(accepted)
    }

    private fun readEnvelope(directory: NasDirectory, sequence: Long): Pair<String, JSONObject> {
        val bytes = directory.read(commitPath(sequence), MAX_COMMIT) ?: throw InvalidRepository()
        val envelope = JSONObject(bytes.toString(Charsets.UTF_8))
        val body = envelope.getString("body")
        val hash = digest(body.toByteArray(Charsets.UTF_8))
        if (hash != envelope.getString("sha256")) throw InvalidRepository()
        return hash to JSONObject(body)
    }

    private fun place(directory: NasDirectory, target: MediaPath, bytes: ByteArray): Boolean {
        val temp = staging.child(UUID.randomUUID().toString())
        directory.stage(temp, bytes)
        try {
            return directory.publish(temp, target)
        } finally {
            runCatching { directory.removeStaged(temp) }
        }
    }

    private fun commitPath(sequence: Long) = commits.child(revisionName(sequence))
    private fun revisionName(sequence: Long) = sequence.toString().padStart(20, '0') + ".json"

    companion object {
        const val FOLDER = "ORION"
        private const val VERSION = 1
        private const val MAX_COMMIT = 32 * 1024 * 1024
        private const val MAX_ARTWORK = 32 * 1024 * 1024
        private val root = MediaPath(listOf(FOLDER))
        private val manifestPath = root.child("repository.json")
        private val staging = root.child("staging")
        private val commits = root.child("commits")
        private val assets = root.child("assets")
        private val tmdb = root.child("tmdb-materials")
        private val tmdbId = Regex("[0-9]{1,13}-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        fun tmdbReceivedAt(id: String): Long? =
            id.takeIf(tmdbId::matches)?.substringBefore('-')?.toLongOrNull()

        fun tmdbUsable(id: String, now: Long, months: Long = 6): Boolean {
            val received = tmdbReceivedAt(id) ?: return false
            return received <= now && now < Instant.ofEpochMilli(received).atZone(ZoneOffset.UTC)
                .plusMonths(months).toInstant().toEpochMilli()
        }

        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}
