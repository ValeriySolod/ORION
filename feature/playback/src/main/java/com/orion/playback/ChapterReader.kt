package com.orion.playback

import com.orion.network.MediaReader
import java.io.IOException
import java.util.Locale

/**
 * Reads chapter lists that Media3 does not expose: Matroska Chapters and MP4/MOV chapters (Nero chpl
 * and QuickTime chapter text tracks). Only explicit chapter data is used.
 */
object ChapterReader {
    private const val MAX_ELEMENT = 4 * 1024 * 1024
    private const val MAX_MOOV = 48 * 1024 * 1024

    fun read(reader: MediaReader, container: ContainerKind, language: String?): List<Chapter> = try {
        when (container) {
            ContainerKind.MKV, ContainerKind.WEBM -> matroska(reader, language)
            ContainerKind.MP4, ContainerKind.MOV -> mp4(reader)
            else -> emptyList()
        }.filter { it.startMs >= 0 }.distinctBy { it.startMs }.sortedBy { it.startMs }
    } catch (_: IOException) {
        emptyList()
    } catch (_: RuntimeException) {
        emptyList()
    }

    // ---- Matroska ----

    private const val SEGMENT = 0x18538067L
    private const val SEEK_HEAD = 0x114D9B74L
    private const val SEEK = 0x4DBBL
    private const val SEEK_ID = 0x53ABL
    private const val SEEK_POSITION = 0x53ACL
    private const val CHAPTERS = 0x1043A770L
    private const val CLUSTER = 0x1F43B675L
    private const val EDITION = 0x45B9L
    private const val EDITION_DEFAULT = 0x45DBL
    private const val ATOM = 0xB6L
    private const val TIME_START = 0x91L
    private const val HIDDEN = 0x98L
    private const val DISPLAY = 0x80L
    private const val STRING = 0x85L
    private const val LANGUAGE = 0x437CL
    private const val LANGUAGE_BCP47 = 0x437DL

    private class Header(val id: Long, val size: Long?, val dataStart: Long)

    private fun header(reader: MediaReader, position: Long): Header? {
        val bytes = ByteArray(12)
        val count = readSome(reader, position, bytes, 12)
        if (count < 2) return null
        val idLength = vintLength(bytes[0]) ?: return null
        if (idLength > 4 || idLength >= count) return null
        var id = 0L
        for (i in 0 until idLength) id = (id shl 8) or (bytes[i].toLong() and 0xff)
        val sizeLength = vintLength(bytes[idLength]) ?: return null
        if (idLength + sizeLength > count) return null
        var size = bytes[idLength].toLong() and (0xffL ushr sizeLength)
        var allOnes = size == (0xffL ushr sizeLength)
        for (i in 1 until sizeLength) {
            val b = bytes[idLength + i].toLong() and 0xff
            if (b != 0xffL) allOnes = false
            size = (size shl 8) or b
        }
        return Header(id, if (allOnes) null else size, position + idLength + sizeLength)
    }

    private fun vintLength(first: Byte): Int? {
        val value = first.toInt() and 0xff
        for (length in 1..8) if (value and (0x80 ushr (length - 1)) != 0) return length
        return null
    }

    private fun matroska(reader: MediaReader, language: String?): List<Chapter> {
        val ebml = header(reader, 0) ?: return emptyList()
        if (ebml.id != 0x1A45DFA3L) return emptyList()
        val segment = header(reader, ebml.dataStart + (ebml.size ?: return emptyList())) ?: return emptyList()
        if (segment.id != SEGMENT) return emptyList()
        val segmentStart = segment.dataStart
        val segmentEnd = segment.size?.let { segmentStart + it } ?: (reader.length ?: Long.MAX_VALUE)
        var position = segmentStart
        var seekChapters: Long? = null
        var guard = 0
        while (position < segmentEnd && guard++ < 256) {
            val element = header(reader, position) ?: break
            val size = element.size ?: break
            when (element.id) {
                CHAPTERS -> return chapters(bytesOf(reader, element), language)
                SEEK_HEAD -> seekChapters = seekPosition(bytesOf(reader, element))?.let { segmentStart + it }
                CLUSTER -> break
            }
            position = element.dataStart + size
        }
        val target = seekChapters ?: return emptyList()
        val element = header(reader, target) ?: return emptyList()
        if (element.id != CHAPTERS || element.size == null) return emptyList()
        return chapters(bytesOf(reader, element), language)
    }

    private fun bytesOf(reader: MediaReader, header: Header): ByteArray {
        val size = header.size ?: throw IOException("Unknown size")
        if (size > MAX_ELEMENT) throw IOException("Element too large")
        return ByteArray(size.toInt()).also { readFully(reader, header.dataStart, it) }
    }

    private class Child(val id: Long, val start: Int, val end: Int)

    private fun children(data: ByteArray, from: Int, to: Int): List<Child> {
        val result = mutableListOf<Child>()
        var position = from
        while (position < to) {
            val idLength = vintLength(data[position]) ?: break
            if (idLength > 4 || position + idLength >= to) break
            var id = 0L
            for (i in 0 until idLength) id = (id shl 8) or (data[position + i].toLong() and 0xff)
            val sizeLength = vintLength(data[position + idLength]) ?: break
            if (position + idLength + sizeLength > to) break
            var size = data[position + idLength].toLong() and (0xffL ushr sizeLength)
            for (i in 1 until sizeLength) size = (size shl 8) or (data[position + idLength + i].toLong() and 0xff)
            val start = position + idLength + sizeLength
            if (size < 0 || start + size > to) break
            result += Child(id, start, start + size.toInt())
            position = start + size.toInt()
        }
        return result
    }

    private fun uint(data: ByteArray, child: Child): Long {
        var value = 0L
        for (i in child.start until child.end) value = (value shl 8) or (data[i].toLong() and 0xff)
        return value
    }

    private fun text(data: ByteArray, child: Child) = String(data, child.start, child.end - child.start, Charsets.UTF_8).trimEnd('\u0000').trim()

    private fun seekPosition(data: ByteArray): Long? = children(data, 0, data.size).filter { it.id == SEEK }.firstNotNullOfOrNull { seek ->
        val parts = children(data, seek.start, seek.end)
        val id = parts.firstOrNull { it.id == SEEK_ID }?.let { uint(data, it) }
        if (id == CHAPTERS) parts.firstOrNull { it.id == SEEK_POSITION }?.let { uint(data, it) } else null
    }

    private fun chapters(data: ByteArray, language: String?): List<Chapter> {
        val editions = children(data, 0, data.size).filter { it.id == EDITION }
        val edition = editions.firstOrNull { edition ->
            children(data, edition.start, edition.end).any { it.id == EDITION_DEFAULT && uint(data, it) == 1L }
        } ?: editions.firstOrNull() ?: return emptyList()
        return children(data, edition.start, edition.end).filter { it.id == ATOM }.mapNotNull { atom ->
            val parts = children(data, atom.start, atom.end)
            if (parts.any { it.id == HIDDEN && uint(data, it) == 1L }) return@mapNotNull null
            val start = parts.firstOrNull { it.id == TIME_START }?.let { uint(data, it) } ?: return@mapNotNull null
            val displays = parts.filter { it.id == DISPLAY }.map { display ->
                val fields = children(data, display.start, display.end)
                val title = fields.firstOrNull { it.id == STRING }?.let { text(data, it) }
                val lang = fields.firstOrNull { it.id == LANGUAGE_BCP47 || it.id == LANGUAGE }?.let { text(data, it) }
                lang?.lowercase(Locale.ROOT) to title
            }
            val title = displays.firstOrNull { (lang, _) -> language != null && lang != null && lang.startsWith(language.take(2)) }?.second
                ?: displays.firstOrNull()?.second
            Chapter(start / 1_000_000, title?.takeIf(String::isNotBlank))
        }
    }

    // ---- MP4 / MOV ----

    private class Box(val type: String, val start: Long, val size: Long, val header: Int)

    private fun boxAt(reader: MediaReader, position: Long, limit: Long): Box? {
        if (position + 8 > limit) return null
        val bytes = ByteArray(16)
        if (readSome(reader, position, bytes, 16) < 8) return null
        var size = u32(bytes, 0)
        val type = String(bytes, 4, 4, Charsets.ISO_8859_1)
        var header = 8
        if (size == 1L) {
            size = (u32(bytes, 8) shl 32) or u32(bytes, 12)
            header = 16
        } else if (size == 0L) {
            size = limit - position
        }
        if (size < header) return null
        return Box(type, position, size, header)
    }

    private fun mp4(reader: MediaReader): List<Chapter> {
        val end = reader.length ?: return emptyList()
        var position = 0L
        var guard = 0
        while (guard++ < 64) {
            val box = boxAt(reader, position, end) ?: return emptyList()
            if (box.type == "moov") {
                if (box.size > MAX_MOOV) return emptyList()
                val moov = ByteArray((box.size - box.header).toInt())
                readFully(reader, box.start + box.header, moov)
                return nero(moov) ?: quickTime(reader, moov) ?: emptyList()
            }
            position += box.size
        }
        return emptyList()
    }

    private class Atom(val type: String, val start: Int, val end: Int)

    private fun atoms(data: ByteArray, from: Int, to: Int): List<Atom> {
        val result = mutableListOf<Atom>()
        var position = from
        while (position + 8 <= to) {
            val size = u32(data, position)
            if (size < 8 || position + size > to) break
            result += Atom(String(data, position + 4, 4, Charsets.ISO_8859_1), position + 8, position + size.toInt())
            position += size.toInt()
        }
        return result
    }

    private fun path(data: ByteArray, parent: Atom?, vararg names: String): Atom? {
        var current = parent
        for (name in names) {
            current = atoms(data, current?.start ?: 0, current?.end ?: data.size).firstOrNull { it.type == name } ?: return null
        }
        return current
    }

    private fun nero(moov: ByteArray): List<Chapter>? {
        val chpl = path(moov, null, "udta", "chpl") ?: return null
        var position = chpl.start
        val version = moov[position].toInt()
        position += 4
        if (version != 0) position += 4
        val count = moov[position].toInt() and 0xff
        position += 1
        val chapters = mutableListOf<Chapter>()
        repeat(count) {
            if (position + 9 > chpl.end) return@repeat
            val start = (u32(moov, position) shl 32) or u32(moov, position + 4)
            val length = moov[position + 8].toInt() and 0xff
            if (position + 9 + length > chpl.end) return@repeat
            val title = String(moov, position + 9, length, Charsets.UTF_8).trim()
            chapters += Chapter(start / 10_000, title.ifBlank { null })
            position += 9 + length
        }
        return chapters.takeIf { it.isNotEmpty() }
    }

    private fun quickTime(reader: MediaReader, moov: ByteArray): List<Chapter>? {
        val tracks = atoms(moov, 0, moov.size).filter { it.type == "trak" }
        val chapterTrackId = tracks.firstNotNullOfOrNull { track ->
            path(moov, track, "tref", "chap")?.takeIf { it.end - it.start >= 4 }?.let { u32(moov, it.start) }
        } ?: return null
        val track = tracks.firstOrNull { track ->
            val tkhd = path(moov, track, "tkhd") ?: return@firstOrNull false
            val version = moov[tkhd.start].toInt()
            u32(moov, tkhd.start + if (version == 1) 20 else 12) == chapterTrackId
        } ?: return null
        val mdhd = path(moov, track, "mdia", "mdhd") ?: return null
        val timescale = u32(moov, mdhd.start + if (moov[mdhd.start].toInt() == 1) 20 else 12).takeIf { it > 0 } ?: return null
        val stbl = path(moov, track, "mdia", "minf", "stbl") ?: return null
        val stts = path(moov, stbl, "stts") ?: return null
        val stsz = path(moov, stbl, "stsz") ?: return null
        val stsc = path(moov, stbl, "stsc") ?: return null
        val stco = path(moov, stbl, "stco")
        val co64 = path(moov, stbl, "co64")
        val times = mutableListOf<Long>()
        var time = 0L
        val sttsCount = u32(moov, stts.start + 4).toInt()
        for (i in 0 until minOf(sttsCount, 4096)) {
            val count = u32(moov, stts.start + 8 + i * 8)
            val delta = u32(moov, stts.start + 12 + i * 8)
            for (j in 0 until minOf(count, 4096L)) {
                times += time
                time += delta
            }
        }
        val fixedSize = u32(moov, stsz.start + 4)
        val sampleCount = minOf(u32(moov, stsz.start + 8).toInt(), times.size, 1024)
        val sizes = List(sampleCount) { if (fixedSize != 0L) fixedSize else u32(moov, stsz.start + 12 + it * 4) }
        val chunkOffsets = when {
            stco != null -> List(u32(moov, stco.start + 4).toInt().coerceAtMost(4096)) { u32(moov, stco.start + 8 + it * 4) }
            co64 != null -> List(u32(moov, co64.start + 4).toInt().coerceAtMost(4096)) {
                (u32(moov, co64.start + 8 + it * 8) shl 32) or u32(moov, co64.start + 12 + it * 8)
            }
            else -> return null
        }
        val stscCount = u32(moov, stsc.start + 4).toInt()
        val runs = List(minOf(stscCount, 4096)) { (u32(moov, stsc.start + 8 + it * 12) to u32(moov, stsc.start + 12 + it * 12)) }
        val offsets = mutableListOf<Long>()
        for ((chunkIndex, chunkOffset) in chunkOffsets.withIndex()) {
            val chunkNumber = chunkIndex + 1L
            val perChunk = runs.lastOrNull { it.first <= chunkNumber }?.second ?: break
            var offset = chunkOffset
            for (s in 0 until perChunk) {
                if (offsets.size >= sampleCount) break
                offsets += offset
                offset += sizes[offsets.size - 1]
            }
            if (offsets.size >= sampleCount) break
        }
        return offsets.indices.mapNotNull { index ->
            val size = sizes[index].coerceAtMost(4096).toInt()
            if (size < 2) return@mapNotNull Chapter(times[index] * 1000 / timescale, null)
            val sample = ByteArray(size)
            readFully(reader, offsets[index], sample)
            val length = ((sample[0].toInt() and 0xff) shl 8) or (sample[1].toInt() and 0xff)
            val title = if (length in 1..size - 2) decodeQtText(sample, 2, length) else null
            Chapter(times[index] * 1000 / timescale, title?.trim()?.ifBlank { null })
        }.takeIf { it.isNotEmpty() }
    }

    private fun decodeQtText(data: ByteArray, start: Int, length: Int): String =
        if (length >= 2 && data[start] == 0xFE.toByte() && data[start + 1] == 0xFF.toByte()) {
            String(data, start + 2, length - 2, Charsets.UTF_16BE)
        } else String(data, start, length, Charsets.UTF_8)

    // ---- I/O ----

    private fun readSome(reader: MediaReader, position: Long, buffer: ByteArray, length: Int): Int {
        var done = 0
        while (done < length) {
            val count = reader.read(position + done, buffer, done, length - done)
            if (count < 0) break
            done += count
        }
        return done
    }

    private fun readFully(reader: MediaReader, position: Long, buffer: ByteArray) {
        if (readSome(reader, position, buffer, buffer.size) != buffer.size) throw IOException("Unexpected end of file")
    }

    private fun u32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xff) shl 24) or ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or (data[offset + 3].toLong() and 0xff)
}
