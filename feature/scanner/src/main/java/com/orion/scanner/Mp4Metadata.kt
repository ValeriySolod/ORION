package com.orion.scanner

import java.nio.ByteBuffer

internal fun mp4Tags(bytes: ByteArray, picture: ((ByteArray) -> Unit)? = null): Map<String, String> {
    if (bytes.size < 12 || String(bytes, 4, 4, Charsets.ISO_8859_1) != "ftyp") return emptyMap()

    fun boxes(from: Int, until: Int): Sequence<Mp4Box> = sequence {
        if (from > until) return@sequence
        val data = ByteBuffer.wrap(bytes)
        var offset = from
        while (offset <= until - 8) {
            val length = data.getInt(offset).toLong() and 0xffffffffL
            val header = if (length == 1L) 16 else 8
            if (offset > until - header) break
            val size = when (length) {
                0L -> (until - offset).toLong()
                1L -> data.getLong(offset + 8)
                else -> length
            }
            if (size !in header.toLong()..(until - offset).toLong()) break
            val end = offset + size.toInt()
            yield(Mp4Box(String(bytes, offset + 4, 4, Charsets.ISO_8859_1), offset + header, end))
            offset = end
        }
    }

    val movie = boxes(0, bytes.size).firstOrNull { it.name == "moov" } ?: return emptyMap()
    val user = boxes(movie.from, movie.until).firstOrNull { it.name == "udta" } ?: movie
    val metadata = boxes(user.from, user.until).firstOrNull { it.name == "meta" } ?: return emptyMap()
    val tags = boxes(metadata.from + 4, metadata.until).firstOrNull { it.name == "ilst" } ?: return emptyMap()
    return buildMap {
        for (tag in boxes(tags.from, tags.until)) {
            if (tag.name == "covr" && picture != null) {
                val art = boxes(tag.from, tag.until).firstOrNull { it.name == "data" && it.until > it.from + 8 }
                if (art != null) picture(bytes.copyOfRange(art.from + 8, art.until))
            }
            val name = mp4Keys[tag.name] ?: continue
            val data = boxes(tag.from, tag.until).firstOrNull { it.name == "data" } ?: continue
            val start = data.from + 8
            val count = data.until - start
            if (count !in 1..4096) continue
            val type = ByteBuffer.wrap(bytes).getInt(data.from) and 0xffffff
            val value = when {
                tag.name == "trkn" && count >= 4 -> {
                    val number = ByteBuffer.wrap(bytes).getShort(start + 2).toInt() and 65535
                    number.takeIf { it > 0 }?.toString()
                }
                type == 1 -> String(bytes, start, count, Charsets.UTF_8)
                type == 2 -> String(bytes, start, count, Charsets.UTF_16BE)
                else -> null
            }
            value?.trim(' ', '\u0000')?.takeIf(String::isNotEmpty)?.let { putIfAbsent(name, it) }
        }
    }
}

private data class Mp4Box(val name: String, val from: Int, val until: Int)

private val mp4Keys = mapOf(
    "©nam" to "TITLE", "©ART" to "ARTIST", "aART" to "ALBUMARTIST", "©alb" to "ALBUM",
    "©day" to "DATE", "©gen" to "GENRE", "trkn" to "TRACKNUMBER", "desc" to "DESCRIPTION",
    "ldes" to "DESCRIPTION",
)

