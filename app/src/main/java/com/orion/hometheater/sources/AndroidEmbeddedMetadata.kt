package com.orion.hometheater.sources

import android.media.ExifInterface
import android.util.Xml
import com.orion.scanner.EmbeddedMetadataReader
import com.orion.scanner.NfoMetadata
import com.orion.scanner.NfoStream
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Locale

internal class AndroidEmbeddedMetadata : EmbeddedMetadataReader {
    override fun photoDate(bytes: ByteArray): String? = try {
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    override fun photoFields(bytes: ByteArray): Map<String, String> = try {
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        val names = listOf(ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
            ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_IMAGE_WIDTH, ExifInterface.TAG_IMAGE_LENGTH,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_DATETIME_DIGITIZED)
        val fields = names.mapNotNull { name -> exif.getAttribute(name)?.let { "exif.$name" to it } }.toMap() +
            listOfNotNull(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                ?.let { "capturedAt" to it })
        val location = FloatArray(2)
        fields + if (exif.getLatLong(location)) mapOf(
            "latitude" to location[0].toString(), "longitude" to location[1].toString(),
        ) else emptyMap()
    } catch (_: IOException) {
        emptyMap()
    } catch (_: IllegalArgumentException) {
        emptyMap()
    }

    override fun readNfo(bytes: ByteArray): NfoMetadata? {
        val parser = Xml.newPullParser()
        return try {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(ByteArrayInputStream(bytes), null)
            if (parser.nextTag() != XmlPullParser.START_TAG) return null
            val root = parser.name.lowercase(Locale.ROOT)
            val fields = linkedMapOf<String, String>()
            val streams = mutableListOf<NfoStream>()
            val path = ArrayList<String>()
            var stream: MutableMap<String, String>? = null
            var depth = 1
            var parent = ""
            while (depth > 0) {
                when (parser.next()) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name.lowercase(Locale.ROOT)
                        val current = stream
                        if (current != null && depth == 4) {
                            if (current.size < 32) parser.nextText().trim().take(256)
                                .takeIf(String::isNotEmpty)?.let { current.putIfAbsent(name, it) }
                            else parser.nextText()
                            continue
                        }
                        val field = when {
                            depth == 2 && name == "name" && parent == "actor" -> "cast"
                            depth == 2 && name == "name" && parent == "set" -> "collection"
                            depth == 1 && name == "uniqueid" -> parser.getAttributeValue(null, "type")
                                ?.lowercase(Locale.ROOT)?.takeIf { it in ids }?.let { "id.$it" }
                            depth == 1 && name in ids -> "id.$name"
                            depth == 1 && name.endsWith("id") && name.removeSuffix("id") in ids ->
                                "id.${name.removeSuffix("id")}"
                            depth == 1 && name == "musicbrainzalbumid" -> "id.release"
                            depth == 1 && name == "musicbrainztrackid" -> "id.musicbrainz"
                            depth == 1 && name == "plot" -> "description"
                            depth == 1 && name == "director" -> "directors"
                            depth == 1 && name == "rating" -> "rating.local"
                            depth == 1 && name in nfoFields -> name
                            else -> null
                        }
                        if (field != null) {
                            parser.nextText().trim().take(2048).takeIf(String::isNotEmpty)?.let {
                                val old = fields[field]
                                if (old == null) fields[field] = it
                                else if (field in repeated && old.length < 8000) fields[field] = "$old, $it"
                            }
                        } else {
                            if (depth == 1) parent = name
                            path.add(name)
                            depth++
                            if (depth == 4 && path[0] == "fileinfo" && path[1] == "streamdetails" &&
                                name in streamTypes && streams.size < 64
                            ) stream = linkedMapOf()
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val finished = stream
                        if (finished != null && depth == 4) {
                            streams.add(NfoStream(path.last(), finished.toMap()))
                            stream = null
                        }
                        if (path.isNotEmpty()) path.removeAt(path.size - 1)
                        depth--
                    }
                    XmlPullParser.END_DOCUMENT -> return null
                }
            }
            NfoMetadata(root, fields, streams)
        } catch (_: XmlPullParserException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private companion object {
        val ids = setOf("tmdb", "tvmaze", "imdb", "tvdb", "musicbrainz", "release")
        val repeated = setOf("cast", "directors", "genre")
        val streamTypes = setOf("video", "audio", "subtitle")
        val nfoFields = setOf("title", "originaltitle", "showtitle", "year", "premiered", "season",
            "episode", "album", "artist", "track", "genre")
    }
}
