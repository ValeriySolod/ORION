package com.orion.playback.bluray

import com.orion.playback.Chapter
import java.io.IOException
import java.util.Locale

/** File access inside a BDMV folder, independent of whether it is a folder on a source or an ISO image. */
interface DiscFiles {
    /** Names in [folder], relative to the BDMV directory; empty when absent. */
    suspend fun list(folder: String): List<String>
    suspend fun read(path: String, limit: Int): ByteArray?
}

data class PlayItem(val clip: String, val inTime: Long, val outTime: Long, val multiAngle: Boolean) {
    val durationMs: Long get() = (outTime - inTime).coerceAtLeast(0) / 45
}

data class StreamEntry(val pid: Int, val codingType: Int, val language: String?)

data class Playlist(
    val name: String,
    val items: List<PlayItem>,
    val marks: List<Long>,
    val audio: List<StreamEntry>,
    val subtitles: List<StreamEntry>,
    val interactiveGraphics: Int,
    val hasMvc: Boolean,
) {
    val durationMs: Long get() = items.sumOf { it.durationMs }

    /** Entry marks as chapter start times relative to the start of the playlist. */
    fun chapters(): List<Chapter> {
        val starts = LongArray(items.size)
        for (index in 1 until items.size) starts[index] = starts[index - 1] + items[index - 1].durationMs
        return marks.mapNotNull { encoded ->
            val item = (encoded ushr 32).toInt()
            val time = encoded and 0xffffffffL
            val play = items.getOrNull(item) ?: return@mapNotNull null
            val offset = ((time - play.inTime) / 45).coerceAtLeast(0)
            Chapter(starts[item] + offset, null)
        }.distinctBy { it.startMs / 1000 }.sortedBy { it.startMs }
    }
}

data class Disc(val playlists: List<Playlist>, val bdj: Boolean, val hdmvMenus: Boolean) {
    /** Titles shown to the user: distinct, at least two minutes long, longest first. */
    val titles: List<Playlist>
        get() = playlists.filter { it.durationMs >= 120_000 && it.items.isNotEmpty() }
            .distinctBy { it.items.map { item -> item.clip to item.inTime } }
            .sortedWith(compareByDescending<Playlist> { it.durationMs }.thenBy { it.name })

    val main: Playlist? get() = titles.firstOrNull() ?: playlists.maxByOrNull { it.durationMs }
}

object Bdmv {
    private const val MAX_PLAYLIST = 1 shl 20

    suspend fun read(files: DiscFiles): Disc {
        val names = files.list("PLAYLIST").filter { it.lowercase(Locale.ROOT).endsWith(".mpls") }.sorted()
        if (names.isEmpty()) throw IOException("No Blu-ray playlists")
        val playlists = names.take(2000).mapNotNull { name ->
            val bytes = files.read("PLAYLIST/$name", MAX_PLAYLIST) ?: return@mapNotNull null
            runCatching { parsePlaylist(name.substringBeforeLast('.'), bytes) }.getOrNull()
        }
        val bdj = files.list("BDJO").any { it.lowercase(Locale.ROOT).endsWith(".bdjo") }
        return Disc(playlists, bdj, playlists.any { it.interactiveGraphics > 0 })
    }

    fun parsePlaylist(name: String, data: ByteArray): Playlist {
        val magic = String(data, 0, 4, Charsets.US_ASCII)
        if (magic != "MPLS") throw IOException("Not a playlist")
        val listStart = u32(data, 8).toInt()
        val markStart = u32(data, 12).toInt()
        val itemCount = u16(data, listStart + 6)
        val subPathCount = u16(data, listStart + 8)
        var position = listStart + 10
        val items = ArrayList<PlayItem>(itemCount)
        var audio = emptyList<StreamEntry>()
        var subtitles = emptyList<StreamEntry>()
        var graphics = 0
        repeat(itemCount) { index ->
            val length = u16(data, position)
            val start = position + 2
            val clip = String(data, start, 5, Charsets.US_ASCII)
            val flags = u16(data, start + 9)
            val multiAngle = flags and 0x10 != 0
            val inTime = u32(data, start + 12)
            val outTime = u32(data, start + 16)
            items += PlayItem(clip, inTime, outTime, multiAngle)
            if (index == 0) {
                var stn = start + 32
                if (multiAngle) stn += 2 + ((data[start + 32].toInt() and 0xff) - 1).coerceAtLeast(0) * 10
                val table = streamTable(data, stn)
                audio = table.first
                subtitles = table.second
                graphics = table.third
            }
            position = start + length
        }
        var mvc = false
        repeat(subPathCount) {
            val length = u32(data, position).toInt()
            val type = data[position + 5].toInt() and 0xff
            if (type == 8) mvc = true
            position += 4 + length
        }
        val marks = mutableListOf<Long>()
        if (markStart in 1 until data.size - 6) {
            val count = u16(data, markStart + 4)
            for (index in 0 until count) {
                val mark = markStart + 6 + index * 14
                if (mark + 14 > data.size) break
                if (data[mark + 1].toInt() != 1) continue
                val item = u16(data, mark + 2)
                val time = u32(data, mark + 4)
                marks += (item.toLong() shl 32) or time
            }
        }
        return Playlist(name, items, marks, audio, subtitles, graphics, mvc)
    }

    /** Primary audio and presentation graphics streams of the stream number table, plus the IG count. */
    private fun streamTable(data: ByteArray, start: Int): Triple<List<StreamEntry>, List<StreamEntry>, Int> {
        val video = data[start + 4].toInt() and 0xff
        val audioCount = data[start + 5].toInt() and 0xff
        val pgCount = data[start + 6].toInt() and 0xff
        val igCount = data[start + 7].toInt() and 0xff
        var position = start + 16
        fun entry(): StreamEntry {
            val entryLength = data[position].toInt() and 0xff
            val type = data[position + 1].toInt() and 0xff
            val pid = when (type) {
                1 -> u16(data, position + 2)
                2, 4 -> u16(data, position + 4)
                3 -> u16(data, position + 3)
                else -> -1
            }
            position += 1 + entryLength
            val attributesLength = data[position].toInt() and 0xff
            val coding = data[position + 1].toInt() and 0xff
            val language = when (coding) {
                0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0xA1, 0xA2 -> String(data, position + 3, 3, Charsets.US_ASCII)
                0x90, 0x91 -> String(data, position + 2, 3, Charsets.US_ASCII)
                0x92 -> String(data, position + 3, 3, Charsets.US_ASCII)
                else -> null
            }?.lowercase(Locale.ROOT)?.takeIf { it.matches(Regex("[a-z]{3}")) && it != "und" }
            position += 1 + attributesLength
            return StreamEntry(pid, coding, language)
        }
        repeat(video) { entry() }
        val audio = List(audioCount) { entry() }
        val pg = List(pgCount) { entry() }
        return Triple(audio, pg, igCount)
    }

    /**
     * True when the first aligned unit carries AACS copy permission bits: the clip is encrypted and
     * ORION does not decrypt it.
     */
    fun encrypted(firstPacket: ByteArray): Boolean =
        firstPacket.size >= 5 && firstPacket[4] == 0x47.toByte() && (firstPacket[0].toInt() and 0xC0) != 0

    private fun u16(data: ByteArray, offset: Int) = ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)
    private fun u32(data: ByteArray, offset: Int) = (u16(data, offset).toLong() shl 16) or u16(data, offset + 2).toLong()
}
