package com.orion.playback

import com.orion.network.MediaEntry
import com.orion.network.MediaPath
import com.orion.network.MediaReader
import com.orion.playback.bluray.Bdmv
import com.orion.playback.bluray.Disc
import com.orion.playback.bluray.DiscFiles
import com.orion.playback.bluray.DiscMetadata
import com.orion.playback.bluray.Libbluray
import com.orion.playback.bluray.Playlist
import com.orion.scanner.normalizeLanguage
import java.io.IOException
import java.util.Locale

class PrepareException(val kind: PlaybackErrorKind, message: String) : IOException(message)

/**
 * Resolves what the engine has to play: the container, Blu-ray titles and clips, chapters and
 * subtitle files next to the video. Runs on an I/O dispatcher.
 */
/** [bdjRuntime]: the APK carries the BD-J runtime for this device, so BD-J menus can be offered. */
class PlaybackPreparer(private val bdjRuntime: Boolean = false) {
    suspend fun prepare(
        token: String,
        path: MediaPath,
        title: String,
        playlist: String? = null,
        preferredLanguage: String? = null,
        displayName: String? = null,
    ): PreparedMedia {
        val name = displayName ?: path.segments.lastOrNull() ?: throw PrepareException(PlaybackErrorKind.SOURCE, "Empty path")
        return when (extension(name)) {
            "iso" -> isoImage(token, path, title, playlist)
            "bdmv" -> blurayFolder(token, path.parent(), title, playlist)
            else -> file(token, path, name, title, preferredLanguage)
        }
    }

    private suspend fun file(token: String, path: MediaPath, name: String, title: String, language: String?): PreparedMedia {
        val ref = MediaRef(token, path, displayName = name)
        val head = ByteArray(400)
        val count = MediaAccess.open(ref).use { reader -> readSome(reader, head) }
        val ext = extension(name)
        val m2ts = ext in setOf("m2ts", "mts") || (count >= 197 && head[4] == SYNC && head[196] == SYNC && head[0] != SYNC)
        if (m2ts && Bdmv.encrypted(head)) throw PrepareException(PlaybackErrorKind.PROTECTED, "Encrypted transport stream")
        val container = when {
            m2ts -> ContainerKind.M2TS
            ext == "mkv" || ext == "mk3d" -> ContainerKind.MKV
            ext == "webm" -> ContainerKind.WEBM
            ext == "mp4" || ext == "m4v" -> ContainerKind.MP4
            ext == "mov" -> ContainerKind.MOV
            ext == "avi" -> ContainerKind.AVI
            ext == "ts" -> ContainerKind.TS
            else -> ContainerKind.OTHER
        }
        val chapters = if (container in setOf(ContainerKind.MKV, ContainerKind.WEBM, ContainerKind.MP4, ContainerKind.MOV)) {
            MediaAccess.open(ref).use { ChapterReader.read(BufferedMediaReader(it, 256 * 1024), container, language) }
        } else emptyList()
        val siblings = runCatching { MediaAccess.source(token)?.list(path.parent()).orEmpty() }.getOrDefault(emptyList())
        val stem = name.substringBeforeLast('.')
        val subtitles = siblings.filter { !it.directory }.mapNotNull { entry ->
            val mime = subtitleMime(extension(entry.name)) ?: return@mapNotNull null
            val entryStem = entry.name.substringBeforeLast('.')
            if (!entryStem.equals(stem, ignoreCase = true) && !entryStem.startsWith("$stem.", ignoreCase = true)) return@mapNotNull null
            val tags = entryStem.drop(stem.length).split('.', '_', ' ').filter(String::isNotBlank).map { it.lowercase(Locale.ROOT) }
            val lang = tags.firstNotNullOfOrNull { normalizeLanguage(it) }
            ExternalSubtitle(MediaRef(token, path.parent().child(entry.pathSegment), displayName = entry.name), mime, lang, "forced" in tags, entry.name)
        }.sortedBy { it.label }
        return PreparedMedia(title, container, listOf(PreparedClip(ref, if (m2ts) Transport.M2TS else Transport.PLAIN, null, false)),
            chapters, subtitles)
    }

    private suspend fun blurayFolder(token: String, root: MediaPath, title: String, playlist: String?): PreparedMedia {
        val source = MediaAccess.source(token) ?: throw PrepareException(PlaybackErrorKind.SOURCE, "Access expired")
        val listings = mutableMapOf<String, List<MediaEntry>>()
        suspend fun folderPath(folder: String): MediaPath? {
            if (folder.isEmpty()) return root
            val top = listings[""] ?: runCatching { source.list(root) }.getOrDefault(emptyList()).also { listings[""] = it }
            return top.firstOrNull { it.directory && it.name.equals(folder, ignoreCase = true) }?.let { root.child(it.pathSegment) }
        }
        suspend fun listing(folder: String): List<MediaEntry> {
            listings[folder]?.let { return it }
            val target = folderPath(folder) ?: return emptyList()
            return runCatching { source.list(target) }.getOrDefault(emptyList()).also { listings[folder] = it }
        }
        val files = object : DiscFiles {
            override suspend fun list(folder: String) = listing(folder).filter { !it.directory }.map { it.name }
            override suspend fun read(path: String, limit: Int): ByteArray? {
                val folder = path.substringBeforeLast('/', "")
                val entry = listing(folder).firstOrNull { it.name.equals(path.substringAfterLast('/'), ignoreCase = true) } ?: return null
                val target = (folderPath(folder) ?: return null).child(entry.pathSegment)
                return MediaAccess.open(MediaRef(token, target)).use { readLimited(it, limit) }
            }
        }
        val disc = Bdmv.read(files)
        val location = BlurayLocation(token, root.parent(), root.segments.isEmpty())
        val metadata = Libbluray.inspect(location, null, playlist)
        val chosen = choose(disc, playlist ?: metadata?.playlist)
        val streams = listing("STREAM")
        val streamPath = folderPath("STREAM") ?: throw PrepareException(PlaybackErrorKind.SOURCE, "Missing STREAM folder")
        val ssifFolder = streams.firstOrNull { it.directory && it.name.equals("SSIF", ignoreCase = true) }
            ?.let { streamPath.child(it.pathSegment) }
        val stereoFiles = ssifFolder?.let { folder -> runCatching { source.list(folder) }.getOrDefault(emptyList()) }.orEmpty()
        val clips = chosen.items.mapIndexed { index, item ->
            val entry = streams.firstOrNull { !it.directory && it.name.equals("${item.clip}.m2ts", ignoreCase = true) }
                ?: throw PrepareException(PlaybackErrorKind.SOURCE, "Missing clip ${item.clip}")
            val ssif = stereoFiles.firstOrNull { !it.directory && it.name.equals("${item.clip}.ssif", ignoreCase = true) }
                ?.let { MediaRef(token, requireNotNull(ssifFolder).child(it.pathSegment), displayName = it.name) }
            PreparedClip(MediaRef(token, streamPath.child(entry.pathSegment), displayName = entry.name),
                Transport.M2TS, item.durationMs, true, ssif, enhancementPid(metadata, chosen, index))
        }
        return bluray(title, ContainerKind.BLURAY_FOLDER, disc, chosen, clips, location, metadata)
    }


    private suspend fun isoImage(token: String, path: MediaPath, title: String, playlist: String?): PreparedMedia {
        val image = try {
            MediaAccess.image(token, path)
        } catch (failure: PrepareException) {
            throw failure
        } catch (failure: IOException) {
            throw PrepareException(PlaybackErrorKind.CONTAINER, "Not a readable UDF image")
        }
        val bdmv = image.list(MediaPath()).firstOrNull { it.equals("BDMV", ignoreCase = true) }
            ?: throw PrepareException(PlaybackErrorKind.CONTAINER, "The image has no BDMV structure")
        val isoPath = path
        val files = object : DiscFiles {
            override suspend fun list(folder: String) = image.list(MediaPath(listOf(bdmv) + folder.split('/').filter(String::isNotEmpty)))
            override suspend fun read(path: String, limit: Int): ByteArray? {
                val inner = MediaPath(listOf(bdmv) + path.split('/'))
                if (image.file(inner) == null) return null
                return MediaAccess.open(MediaRef(token, isoPath, inner)).use { readLimited(it, limit) }
            }
        }
        val disc = Bdmv.read(files)
        val location = BlurayLocation(token, path)
        val metadata = Libbluray.inspect(location, image, playlist)
        val chosen = choose(disc, playlist ?: metadata?.playlist)
        val clips = chosen.items.mapIndexed { index, item ->
            val inner = MediaPath(listOf(bdmv, "STREAM", "${item.clip}.m2ts"))
            if (image.file(inner) == null) throw PrepareException(PlaybackErrorKind.SOURCE, "Missing clip ${item.clip}")
            val stereo = MediaPath(listOf(bdmv, "STREAM", "SSIF", "${item.clip}.ssif"))
            val ssif = MediaRef(token, path, stereo).takeIf { image.file(stereo) != null }
            PreparedClip(MediaRef(token, path, inner), Transport.M2TS, item.durationMs, true, ssif,
                enhancementPid(metadata, chosen, index))
        }
        return bluray(title, ContainerKind.BLURAY_ISO, disc, chosen, clips, location, metadata)
    }

    private fun enhancementPid(metadata: DiscMetadata?, playlist: Playlist, clipIndex: Int): Int? =
        metadata?.takeIf { it.playlist == playlist.name }
            ?.dolbyVisionEnhancementPids?.getOrNull(clipIndex)?.takeIf { it in 1..0x1ffe }


    private suspend fun bluray(
        title: String,
        container: ContainerKind,
        disc: Disc,
        chosen: Playlist,
        clips: List<PreparedClip>,
        location: BlurayLocation,
        metadata: DiscMetadata?,
    ): PreparedMedia {
        if (clips.isEmpty()) throw PrepareException(PlaybackErrorKind.CONTAINER, "Empty playlist")
        val head = ByteArray(200)
        MediaAccess.open(clips.first().ref).use { readSome(it, head) }
        if (Bdmv.encrypted(head)) throw PrepareException(PlaybackErrorKind.PROTECTED, "Encrypted Blu-ray")
        val languages = (chosen.audio + chosen.subtitles).filter { it.pid > 0 && it.language != null }
            .associate { it.pid to it.language!! }
        return PreparedMedia(
            title = title,
            container = container,
            clips = clips,
            chapters = chosen.chapters(),
            subtitles = emptyList(),
            streamLanguages = languages,
            blurayTitles = disc.titles.map {
                BlurayTitle(it.name, it.durationMs, it.items.size, it.chapters().size, it.hasMvc)
            },
            selectedPlaylist = chosen.name,
            mvcDependentView = chosen.hasMvc || clips.any { it.ssif != null },
            discMenus = disc.bdj || disc.hdmvMenus || metadata?.hdmv == true || metadata?.bdj == true,
            menuLocation = location.takeIf { metadata?.hdmv == true || (bdjRuntime && metadata?.bdj == true) },
            bdj = metadata?.bdj ?: disc.bdj,
            mvcBaseViewRight = metadata?.takeIf { (chosen.hasMvc || clips.any { clip -> clip.ssif != null }) && it.playlist == chosen.name }?.mvcBaseViewRight,
        )
    }

    private fun choose(disc: Disc, playlist: String?): Playlist =
        playlist?.let { name -> disc.playlists.firstOrNull { it.name == name } }
            ?: disc.main ?: throw PrepareException(PlaybackErrorKind.CONTAINER, "No playable title")

    private fun readSome(reader: MediaReader, buffer: ByteArray): Int {
        var done = 0
        while (done < buffer.size) {
            val count = reader.read(done.toLong(), buffer, done, buffer.size - done)
            if (count < 0) break
            done += count
        }
        return done
    }

    private fun readLimited(reader: MediaReader, limit: Int): ByteArray {
        val size = reader.length ?: throw IOException("Unknown size")
        if (size > limit) throw IOException("File too large")
        val bytes = ByteArray(size.toInt())
        if (readSome(reader, bytes) != bytes.size) throw IOException("Short read")
        return bytes
    }

    companion object {
        private const val SYNC = 0x47.toByte()

        fun extension(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

        fun subtitleMime(extension: String): String? = when (extension) {
            "srt" -> "application/x-subrip"
            "ass", "ssa" -> "text/x-ssa"
            "vtt" -> "text/vtt"
            "ttml", "dfxp" -> "application/ttml+xml"
            else -> null
        }
    }
}
