package com.orion.scanner

import com.orion.network.MediaKind
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

private val videoExtensions = setOf("mkv", "mp4", "m4v", "avi", "mov", "m2ts", "mts", "ts",
    "iso", "bdmv", "webm", "mpg", "mpeg", "wmv", "vob", "3gp", "flv", "mxf", "ogv")
private val audioExtensions = setOf("flac", "alac", "m4a", "wav", "ape", "aif", "aiff", "wv", "mp3",
    "aac", "ogg", "oga", "opus", "wma", "dsf", "dff", "ac3", "eac3", "mka")
private val photoExtensions = setOf("jpg", "jpeg", "png", "webp", "bmp", "tif", "tiff", "heif",
    "heic", "avif", "gif", "dng", "cr2", "cr3", "nef", "arw", "orf", "raf", "rw2", "pef")

internal fun mediaKind(name: String): MediaKind? = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
    in videoExtensions -> MediaKind.VIDEO
    in audioExtensions -> MediaKind.MUSIC
    in photoExtensions -> MediaKind.PHOTO
    else -> null
}

data class NfoStream(val type: String, val fields: Map<String, String>)
data class NfoMetadata(val root: String, val fields: Map<String, String>, val streams: List<NfoStream> = emptyList())

interface EmbeddedMetadataReader {
    fun photoDate(bytes: ByteArray): String?
    fun photoFields(bytes: ByteArray): Map<String, String> = emptyMap()
    fun readNfo(bytes: ByteArray): NfoMetadata?
}

class LocalMetadataReader(private val embedded: EmbeddedMetadataReader) {
    fun recognize(
        kind: MediaKind,
        stem: String,
        folders: List<String>,
        head: ByteArray,
        nfo: ByteArray?,
        seriesNfo: NfoMetadata? = null,
    ): Pair<ContentKind, LocalMetadata> {
        val sidecar = nfo?.let(embedded::readNfo)
        val fields = sidecar?.fields.orEmpty()
        val title = fields["title"]
        val tags = if (kind == MediaKind.MUSIC) musicTags(head) else mp4Tags(head)
        val embeddedOrigin = when {
            head.matchesAt(0, "ID3") -> "ID3"
            head.matchesAt(0, "fLaC") || head.matchesAt(0, "OggS") -> "Vorbis Comments"
            else -> "MP4"
        }
        val tagged = mapOf(
            "title" to "TITLE", "artist" to "ARTIST", "album" to "ALBUM", "year" to "DATE",
            "track" to "TRACKNUMBER", "genre" to "GENRE", "description" to "DESCRIPTION",
        ).filterValues { it in tags }.mapValues { embeddedOrigin }.toMutableMap()
        if ("YEAR" in tags) tagged["year"] = embeddedOrigin
        if ("ALBUMARTIST" in tags) tagged["artist"] = embeddedOrigin
        val sidecarOrigins = fields.keys.associate { key ->
            val name = when (key) {
                "originaltitle" -> "originalTitle"
                "showtitle" -> "series"
                "premiered" -> "year"
                else -> key
            }
            name to "NFO"
        }
        val idOrigins = tags.keys.filter { it in musicIdKeys }.associate { "id." + musicIdKeys.getValue(it) to embeddedOrigin }
        val origins = tagged + idOrigins + sidecarOrigins
        val extra = listOfNotNull(tags["DESCRIPTION"]?.let { "description" to it }).toMap() +
            fields.filterKeys { it in setOf("description", "cast", "directors", "collection", "rating.local") }
        val ids = fields.filterKeys { it.startsWith("id.") }.mapKeys { it.key.removePrefix("id.") }
        val showFields = seriesNfo?.fields.orEmpty()
        val showIds = showFields.filterKeys { it.startsWith("id.") }.mapKeys { it.key.removePrefix("id.") }
        if (kind == MediaKind.PHOTO) {
            val exif = embedded.photoFields(head)
            return ContentKind.PHOTO to LocalMetadata(
                title = title ?: stem, capturedAt = exif["capturedAt"] ?: embedded.photoDate(head),
                extra = exif - "capturedAt",
                origins = exif.mapValues { "EXIF" } + ("capturedAt" to "EXIF") + sidecarOrigins,
            )
        }
        if (kind == MediaKind.MUSIC) {
            return ContentKind.MUSIC to LocalMetadata(
                title = title ?: tags["TITLE"] ?: clean(stem),
                artist = fields["artist"] ?: tags["ARTIST"] ?: tags["ALBUMARTIST"] ?: folders.getOrNull(folders.size - 2),
                album = fields["album"] ?: tags["ALBUM"] ?: folders.lastOrNull(),
                year = year(fields["year"] ?: tags["DATE"] ?: tags["YEAR"]),
                track = fields["track"] ?: tags["TRACKNUMBER"],
                genre = fields["genre"] ?: tags["GENRE"],
                extra = extra,
                externalIds = tags.filterKeys { it in musicIdKeys }.mapKeys { musicIdKeys.getValue(it.key) } + ids,
                origins = origins,
            )
        }
        val marker = episodePattern.find(stem)
        val seasonFolder = folders.indexOfLast { seasonPattern.matches(it) }
        val inferredSeason = if (seasonFolder < 0) null
            else seasonPattern.matchEntire(folders[seasonFolder])?.groupValues?.get(1)?.toIntOrNull()
        val category = when {
            sidecar?.root in setOf("musicvideo", "homevideo", "personalvideo") ||
                folders.any { clean(it).lowercase(Locale.ROOT) in personalFolders } ||
                cameraPattern.containsMatchIn(stem) -> ContentKind.PERSONAL_VIDEO
            sidecar?.root == "movie" -> ContentKind.FILM
            sidecar?.root in setOf("episodedetails", "tvshow") || seriesNfo != null -> ContentKind.SERIES
            marker != null || inferredSeason != null || folders.any { clean(it).lowercase(Locale.ROOT) in seriesFolders } ->
                ContentKind.SERIES
            folders.any { clean(it).lowercase(Locale.ROOT) in filmFolders } ||
                yearPattern.containsMatchIn(stem) || releasePattern.containsMatchIn(stem) -> ContentKind.FILM
            else -> ContentKind.PERSONAL_VIDEO
        }
        val fileYear = yearPattern.find(stem)
        val release = releasePattern.find(stem)
        val filmTitle = clean(stem.substring(0, minOf(fileYear?.range?.first ?: stem.length,
            release?.range?.first ?: stem.length))).ifBlank { clean(stem) }
        val seriesName = fields["showtitle"] ?: showFields["title"] ?: when {
            sidecar?.root == "tvshow" -> title
            seasonFolder > 0 -> folders[seasonFolder - 1]
            marker != null && marker.range.first > 0 -> clean(stem.substring(0, marker.range.first))
            else -> folders.lastOrNull()?.takeUnless { clean(it).lowercase(Locale.ROOT) in seriesFolders }
        }
        val inferredEpisode = if (inferredSeason == null) null
            else episodeNumber.find(stem)?.groupValues?.get(1)?.toIntOrNull()
        val isEpisode = category == ContentKind.SERIES && sidecar?.root == "episodedetails"
        val showMetadata = category == ContentKind.SERIES && seriesNfo != null
        val identity = when {
            showMetadata -> showIds
            isEpisode -> emptyMap()
            else -> ids
        }
        val seriesTitle = if (showMetadata || isEpisode) showFields["originaltitle"] else fields["originaltitle"]
        val origin = if (showMetadata) origins + showIds.keys.associate { "id.$it" to "NFO" } +
            showFields.filterKeys { it in setOf("genre", "description", "cast", "directors", "rating.local") }
                .mapValues { "NFO" } + mapOf("series" to "NFO", "originalTitle" to "NFO") else origins
        return category to LocalMetadata(
            title = title ?: tags["TITLE"] ?: if (category == ContentKind.FILM) filmTitle else clean(stem),
            series = seriesName.takeIf { category == ContentKind.SERIES },
            season = fields["season"]?.toIntOrNull()
                ?: marker?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull() ?: inferredSeason,
            episode = fields["episode"]?.toIntOrNull()
                ?: marker?.groupValues?.let { (it[2].ifEmpty { it[4] }).toIntOrNull() } ?: inferredEpisode,
            year = if (showMetadata || isEpisode) year(showFields["year"] ?: showFields["premiered"])
                else year(fields["year"] ?: fields["premiered"] ?: tags["DATE"]) ?: fileYear?.value?.toIntOrNull(),
            originalTitle = seriesTitle,
            genre = showFields["genre"]?.takeIf { showMetadata } ?: fields["genre"] ?: tags["GENRE"],
            extra = if (isEpisode) showFields.filterKeys { it in setOf("description", "cast", "directors", "rating.local") } +
                listOfNotNull(title?.let { "episodeTitle" to it }, fields["description"]?.let { "episodeDescription" to it }) else extra,
            externalIds = identity, origins = if (isEpisode) origin + mapOf("episodeTitle" to "NFO",
                "episodeDescription" to "NFO") else origin,
        )
    }

    fun technical(name: String, head: ByteArray, nfo: ByteArray?): MediaTechnical =
        MediaTechnical.read(name, head, nfo?.let(embedded::readNfo))

    internal fun readSeriesNfo(bytes: ByteArray): NfoMetadata? =
        embedded.readNfo(bytes)?.takeIf { it.root == "tvshow" }

    private companion object {
        val episodePattern = Regex("(?i)(?<![a-z0-9])(?:s(\\d{1,3})[ ._-]*e(\\d{1,4})|(\\d{1,3})x(\\d{1,4}))(?!\\d)")
        val episodeNumber = Regex("(?i)^(?:e(?:pisode)?[ ._-]*)?(\\d{1,4})(?!\\d)")
        val seasonPattern = Regex("(?iu)^(?:s|season|сезон)[ ._-]*(\\d{1,3})$")
        val yearPattern = Regex("(?<!\\d)(?:19\\d{2}|20\\d{2})(?!\\d)")
        val releasePattern = Regex("(?i)(?<![a-z0-9])(?:2160p|1080p|720p|bluray|web[ ._-]?dl|dvdrip|remux|extended|director.?s cut)(?![a-z0-9])")
        val cameraPattern = Regex("(?i)^(?:vid|mvi|dsc|img|gopr|g[hp]\\d{2})[ _-]?\\d")
        val seriesFolders = setOf("tv", "tv shows", "series", "серіали", "телесеріали")
        val personalFolders = setOf("home video", "home videos", "personal", "personal videos", "особисте",
            "особисті відео", "особисте відео", "домашні відео")
        val filmFolders = setOf("movies", "films", "cinema", "фільми", "кіно")
        fun year(value: String?) = value?.let { yearPattern.find(it)?.value?.toIntOrNull() }
        fun clean(value: String) = value.replace(Regex("[._]+"), " ").trim(' ', '-', '(', ')', '[', ']')
    }
}

private fun musicTags(bytes: ByteArray): Map<String, String> = when {
    bytes.matchesAt(0, "ID3") -> id3(bytes)
    bytes.matchesAt(0, "fLaC") -> flac(bytes)
    bytes.matchesAt(0, "OggS") -> ogg(bytes)
    else -> mp4Tags(bytes)
}

private val musicIdKeys = mapOf(
    "MUSICBRAINZ_TRACKID" to "musicbrainz", "MUSICBRAINZ_ALBUMID" to "release",
    "MUSICBRAINZ_ARTISTID" to "artist",
)

private val id3Fields = mapOf(
    "TT2" to "TITLE", "TIT2" to "TITLE", "TP1" to "ARTIST", "TPE1" to "ARTIST", "TPE2" to "ALBUMARTIST",
    "TAL" to "ALBUM", "TALB" to "ALBUM", "TYE" to "YEAR", "TYER" to "YEAR", "TDRC" to "DATE",
    "TRK" to "TRACKNUMBER", "TRCK" to "TRACKNUMBER", "TCO" to "GENRE", "TCON" to "GENRE",
)

private fun id3(bytes: ByteArray, picture: ((ByteArray) -> Unit)? = null): Map<String, String> {
    if (bytes.size < 10) return emptyMap()
    val version = bytes[3].toInt()
    val flags = bytes[5].toInt() and 255
    if (version !in 2..4 || flags and 0xC0 != 0) return emptyMap()
    val end = minOf(bytes.size, 10 + bytes.number(6, 4, 7))
    val tags = linkedMapOf<String, String>()
    val header = if (version == 2) 6 else 10
    val nameLength = if (version == 2) 3 else 4
    var position = 10
    while (position <= end - header) {
        val name = String(bytes, position, nameLength, Charsets.US_ASCII)
        if (!name.all { it in 'A'..'Z' || it in '0'..'9' }) break
        val length = bytes.number(position + nameLength, if (version == 2) 3 else 4, if (version == 4) 7 else 8)
        val start = position + header
        if (length <= 0 || length > end - start) break
        if (picture != null && (name == "APIC" || name == "PIC") &&
            (version == 2 || bytes[position + 9] == 0.toByte())
        ) id3Picture(bytes, start, start + length, version)?.let(picture)
        val key = id3Fields[name] ?: "USER".takeIf { name == "TXXX" || name == "TXX" }
        if (key != null && length > 1 && (version == 2 || bytes[position + 9] == 0.toByte())) {
            val charset = when (bytes[start].toInt()) {
                0 -> Charsets.ISO_8859_1
                1 -> Charsets.UTF_16
                2 -> Charsets.UTF_16BE
                3 -> Charsets.UTF_8
                else -> null
            }
            if (charset != null && length <= 4096) {
                val text = String(bytes, start + 1, length - 1, charset)
                val name = if (key == "USER") text.substringBefore('\u0000')
                    .uppercase(Locale.ROOT).replace(' ', '_').takeIf { it in musicIdKeys } else key
                val value = (if (key == "USER") text.substringAfter('\u0000', "") else text)
                    .substringBefore('\u0000').trim()
                if (name != null && value.isNotEmpty()) tags.putIfAbsent(name, value)
            }
        }
        position = start + length
    }
    return tags
}

private fun flac(bytes: ByteArray, picture: ((ByteArray) -> Unit)? = null): Map<String, String> {
    var tags = emptyMap<String, String>()
    var position = 4
    while (position <= bytes.size - 4) {
        val header = bytes[position].toInt() and 255
        val length = bytes.number(position + 1, 3, 8)
        position += 4
        if (length > bytes.size - position) break
        if (header and 127 == 4) {
            tags = vorbis(bytes, position, length)
            if (picture == null) return tags
        }
        if (header and 127 == 6 && picture != null) flacPicture(bytes, position, length)?.let(picture)
        if (header and 128 != 0) break
        position += length
    }
    return tags
}

fun embeddedFrontCover(bytes: ByteArray): ByteArray? {
    var cover: ByteArray? = null
    val accept: (ByteArray) -> Unit = { if (cover == null) cover = it }
    when {
        bytes.matchesAt(0, "ID3") -> id3(bytes, accept)
        bytes.matchesAt(0, "fLaC") -> flac(bytes, accept)
        else -> mp4Tags(bytes, accept)
    }
    return cover
}

private fun id3Picture(bytes: ByteArray, start: Int, end: Int, version: Int): ByteArray? {
    if (start + 5 >= end) return null
    val encoding = bytes[start].toInt()
    val mimeEnd = if (version == 2) start + 4 else
        (start + 1 until end).firstOrNull { bytes[it] == 0.toByte() }?.plus(1) ?: return null
    if (mimeEnd >= end || bytes[mimeEnd].toInt() != 3) return null
    val description = mimeEnd + 1
    val width = when (encoding) {
        0, 3 -> 1
        1, 2 -> 2
        else -> return null
    }
    for (offset in description..end - width step width) {
        if ((0 until width).all { bytes[offset + it] == 0.toByte() }) {
            val image = offset + width
            return if (image < end) bytes.copyOfRange(image, end) else null
        }
    }
    return null
}

private fun flacPicture(bytes: ByteArray, start: Int, size: Int): ByteArray? {
    if (size < 32) return null
    val data = ByteBuffer.wrap(bytes, start, size)
    if (data.int != 3) return null
    repeat(2) {
        if (data.remaining() < 4) return null
        val count = data.int
        if (count !in 0..data.remaining()) return null
        data.position(data.position() + count)
    }
    if (data.remaining() < 20) return null
    data.position(data.position() + 16)
    val count = data.int
    if (count !in 1..data.remaining()) return null
    return ByteArray(count).also { data.get(it) }
}

private fun ogg(bytes: ByteArray): Map<String, String> {
    var position = 0
    val packet = java.io.ByteArrayOutputStream()
    var packets = 0
    while (position <= bytes.size - 27 && bytes.matchesAt(position, "OggS") && packets < 4) {
        val segments = bytes[position + 26].toInt() and 255
        val table = position + 27
        position = table + segments
        if (position > bytes.size) break
        for (segment in table until table + segments) {
            val length = bytes[segment].toInt() and 255
            if (length > bytes.size - position) return emptyMap()
            packet.write(bytes, position, length)
            position += length
            if (length < 255) {
                val data = packet.toByteArray()
                if (data.matchesAt(0, "OpusTags")) return vorbis(data, 8, data.size - 8)
                if (data.firstOrNull() == 3.toByte() && data.matchesAt(1, "vorbis"))
                    return vorbis(data, 7, data.size - 7)
                packet.reset()
                packets++
            }
        }
    }
    return emptyMap()
}

private fun vorbis(bytes: ByteArray, offset: Int, length: Int): Map<String, String> {
    val buffer = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN)
    if (buffer.remaining() < 8) return emptyMap()
    val vendorSize = buffer.int
    if (vendorSize !in 0..buffer.remaining() - 4) return emptyMap()
    buffer.position(buffer.position() + vendorSize)
    val count = buffer.int
    if (count < 0 || count > buffer.remaining() / 4) return emptyMap()
    val tags = linkedMapOf<String, String>()
    repeat(count) {
        if (buffer.remaining() < 4) return tags
        val size = buffer.int
        if (size !in 0..buffer.remaining()) return tags
        if (size in 1..4096) {
            val text = String(bytes, buffer.position(), size, Charsets.UTF_8)
            val delimiter = text.indexOf('=')
            if (delimiter > 0) tags.putIfAbsent(text.substring(0, delimiter).uppercase(Locale.ROOT),
                text.substring(delimiter + 1).trim())
        }
        buffer.position(buffer.position() + size)
    }
    return tags
}

private fun ByteArray.matchesAt(offset: Int, text: String) =
    offset <= size - text.length && text.indices.all { this[offset + it].toInt() == text[it].code }

private fun ByteArray.number(offset: Int, length: Int, bits: Int): Int {
    var number = 0
    for (index in offset until offset + length) {
        number = (number shl bits) or (this[index].toInt() and ((1 shl bits) - 1))
    }
    return number
}
