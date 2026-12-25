package com.orion.playback.android

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import com.orion.network.MediaReader
import com.orion.playback.BufferedMediaReader
import com.orion.playback.MediaAccess
import com.orion.playback.MediaRef
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ExternalPlayer(val packageName: String, val activity: String, val label: String)

/** What an external player reported back. Only values it actually returned are kept. */
data class ExternalResult(val positionMs: Long?, val durationMs: Long?, val completed: Boolean)

object ExternalPlayers {
    /** Installed apps that open video from a content URI, excluding ORION itself. */
    fun installed(context: Context): List<ExternalPlayer> {
        val probe = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://${authority(context)}/probe/video.mkv"), "video/*")
        return context.packageManager.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.packageName != context.packageName && it.activityInfo.exported }
            .map { ExternalPlayer(it.activityInfo.packageName, it.activityInfo.name, it.loadLabel(context.packageManager).toString()) }
            .distinctBy { it.packageName to it.activity }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    fun isInstalled(context: Context, packageName: String) = installed(context).any { it.packageName == packageName }

    /**
     * An explicit intent with a temporary, read-only content URI. The URI names a share token, not a
     * NAS path, and carries no credentials. Position extras follow the commonly documented VLC and MX
     * Player conventions; players that ignore them start from the beginning.
     */
    fun intent(context: Context, player: ExternalPlayer, ref: MediaRef, size: Long?, title: String, positionMs: Long?): Intent {
        val uri = SharedMediaProvider.share(context, ref, size)
        val mime = mimeOf(ref.name)
        return Intent(Intent.ACTION_VIEW)
            .setComponent(ComponentName(player.packageName, player.activity))
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra("title", title)
            .putExtra("return_result", true)
            .apply {
                clipData = ClipData.newRawUri(title, uri)
                if (positionMs != null && positionMs > 0) {
                    putExtra("position", positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    putExtra("extra_position", positionMs)
                    putExtra("from_start", false)
                }
            }
    }

    fun result(resultCode: Int, data: Intent?): ExternalResult? {
        if (data == null || (resultCode != Activity.RESULT_OK && resultCode != Activity.RESULT_FIRST_USER)) return null
        val extras = data.extras ?: return null
        fun number(vararg keys: String): Long? = keys.firstNotNullOfOrNull { key ->
            if (!extras.containsKey(key)) null else when (val value = extras.get(key)) {
                is Int -> value.toLong()
                is Long -> value
                else -> null
            }
        }?.takeIf { it >= 0 }
        val position = number("extra_position", "position")
        val duration = number("extra_duration", "duration")
        val completed = extras.getString("end_by") == "playback_completion"
        if (position == null && !completed) return null
        return ExternalResult(position, duration, completed)
    }

    fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "mkv", "mk3d" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts", "mts", "ssif" -> "video/mp2t"
        "iso" -> "application/x-iso9660-image"
        else -> "video/*"
    }

    internal fun authority(context: Context) = context.packageName + ".media"
}

/**
 * Serves shared files to external players through seekable proxy file descriptors. Each share is a
 * random token bound to one file; the provider is not exported and works only with granted URIs.
 */
class SharedMediaProvider : ContentProvider() {
    private class Share(val ref: MediaRef, val size: Long?, val expiresAt: Long)

    private lateinit var handler: Handler

    override fun onCreate(): Boolean {
        handler = Handler(HandlerThread("orion-shared-media").apply { start() }.looper)
        return true
    }

    private fun shareOf(uri: Uri): Share {
        val id = uri.pathSegments.firstOrNull() ?: throw FileNotFoundException()
        val share = shares[id] ?: throw FileNotFoundException()
        if (share.expiresAt < System.currentTimeMillis()) {
            shares.remove(id)
            throw FileNotFoundException()
        }
        return share
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val share = shareOf(uri)
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) share.ref.name else share.size })
        }
    }

    override fun getType(uri: Uri): String = ExternalPlayers.mimeOf(shareOf(uri).ref.name)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only")
        val share = shareOf(uri)
        val reader: MediaReader = try {
            BufferedMediaReader(runBlocking { MediaAccess.open(share.ref) })
        } catch (failure: IOException) {
            throw FileNotFoundException(failure.message)
        }
        val size = reader.length ?: share.size ?: run {
            reader.close()
            throw FileNotFoundException("Unknown size")
        }
        val storage = requireNotNull(context).getSystemService(StorageManager::class.java)
        return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long = size

            override fun onRead(offset: Long, length: Int, data: ByteArray): Int {
                var done = 0
                try {
                    while (done < length) {
                        val count = reader.read(offset + done, data, done, length - done)
                        if (count < 0) break
                        done += count
                    }
                } catch (_: IOException) {
                    throw ErrnoException("read", OsConstants.EIO)
                }
                return done
            }

            override fun onRelease() = reader.close()
        }, handler)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        private val shares = ConcurrentHashMap<String, Share>()

        fun share(context: Context, ref: MediaRef, size: Long?): Uri {
            val now = System.currentTimeMillis()
            shares.entries.removeIf { it.value.expiresAt < now }
            val id = UUID.randomUUID().toString()
            shares[id] = Share(ref, size, now + MediaAccess.DEFAULT_LIFETIME_MS)
            return Uri.Builder().scheme("content").authority(ExternalPlayers.authority(context))
                .appendPath(id).appendPath(ref.name.ifBlank { "video" }).build()
        }

        fun revokeAll() = shares.clear()
    }
}
