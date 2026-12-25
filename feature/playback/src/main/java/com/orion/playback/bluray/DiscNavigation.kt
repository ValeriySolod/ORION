package com.orion.playback.bluray

import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.annotation.Keep
import androidx.media3.common.C
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import com.orion.playback.ContainerKind
import com.orion.playback.MediaAccess
import com.orion.playback.PreparedMedia
import java.io.IOException
import java.nio.ByteBuffer

/**
 * A disc menu session that feeds the player: in-process for HDMV ([DiscNavigation]) or in the BD-J
 * process ([RemoteDiscNavigation]).
 */
@UnstableApi
internal interface DiscSession {
    val timestampAdjuster: TimestampAdjuster
    fun read(target: ByteArray, offset: Int, length: Int): Int
    fun update(positionMs: Long, playbackEnded: Boolean, nowMs: Long, key: Int?, soundEnabled: Boolean): Bitmap?
    fun advance(): Boolean
    fun close()
}

/** Paths of the bundled runtime inside the BD-J process. */
internal data class BdjPaths(val javaHome: String, val cacheRoot: String, val persistentRoot: String)

@Keep
@UnstableApi
internal class DiscNavigation : DiscSession {
    private data class Frame(val pts: Long, val bitmap: Bitmap?)
    private data class Sound(val channels: Int, val samples: ShortArray)

    private val frames = ArrayDeque<Frame>()
    private var handle = 0L
    private val packets = ByteArray(6144)
    private var position = 0
    private var limit = 0
    private var delivered = false
    private var waiting = false
    private var ended = false
    private var stillDuration = 0L
    private var stillDeadline = Long.MAX_VALUE
    private var visible: Bitmap? = null
    private var queuedSound: Sound? = null
    private var effectTrack: AudioTrack? = null
    private var effectEndsAtMs = 0L

    @Volatile override var timestampAdjuster = TimestampAdjuster(0)
        private set

    /** HDMV menus in the app process. */
    suspend fun start(media: PreparedMedia): Boolean {
        val location = media.menuLocation ?: return false
        val image = if (media.container == ContainerKind.BLURAY_ISO) {
            MediaAccess.image(location.token, location.path)
        } else null
        handle = openNative(DiscAccess(location.token, location.path, image, location.bdmvAtRoot), null, null, null)
        return handle != 0L
    }

    /** BD-J and HDMV menus in the BD-J process; [access] reads the disc through the app process. */
    fun startBdj(access: Any, paths: BdjPaths): Boolean {
        handle = openNative(access, paths.javaHome, paths.cacheRoot, paths.persistentRoot)
        return handle != 0L
    }

    @Synchronized
    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (handle == 0L || ended) return -1
        if (position == limit && !fill()) return if (ended) -1 else 0
        val count = minOf(length, limit - position)
        packets.copyInto(target, offset, position, position + count)
        position += count
        delivered = true
        return count
    }

    private fun fill(): Boolean {
        val count = readNative(handle, packets)
        if (count > 0) {
            var out = 0
            for (packet in 0 until count step 192) {
                if (count - packet < 192 || packets[packet + 4] != 0x47.toByte()) {
                    throw IOException("Invalid Blu-ray transport packet")
                }
                packets.copyInto(packets, out, packet + 4, packet + 192)
                out += 188
            }
            position = 0
            limit = out
            return true
        }
        when {
            count == -1 -> throw IOException("Blu-ray navigation read failed")
            count == -2 -> {
                ended = delivered
                waiting = false
            }
            count == -3 -> {
                ended = delivered
                waiting = true
            }
            count <= -10 -> {
                val duration = (-10L - count) * 1_000
                if (duration != stillDuration) {
                    stillDuration = duration
                    stillDeadline = Long.MAX_VALUE
                }
                ended = delivered
                waiting = true
            }
        }
        return false
    }

    override fun update(positionMs: Long, playbackEnded: Boolean, nowMs: Long, key: Int?, soundEnabled: Boolean): Bitmap? =
        updateAt(pts(timestampAdjuster, positionMs), playbackEnded, nowMs, key, soundEnabled)

    @Synchronized
    fun updateAt(pts: Long, playbackEnded: Boolean, nowMs: Long, key: Int?, soundEnabled: Boolean): Bitmap? {
        if (handle == 0L) return null
        controlNative(handle, pts, key ?: -1)
        if (waiting && (playbackEnded || !delivered)) {
            if (stillDuration > 0 && stillDeadline == Long.MAX_VALUE) stillDeadline = nowMs + stillDuration
            if (nowMs >= stillDeadline) {
                controlNative(handle, pts, -2)
                stillDeadline = Long.MAX_VALUE
                stillDuration = 0
            }
        }
        while (frames.isNotEmpty()) {
            val frame = frames.first()
            val delta = ((frame.pts - pts + (1L shl 32)) and ((1L shl 33) - 1)) - (1L shl 32)
            if (frame.pts >= 0 && (pts < 0 || delta > 0) && !playbackEnded) break
            visible = frames.removeFirst().bitmap
        }
        updateMenuSound(nowMs, soundEnabled)
        return visible
    }

    /** Copies the BD-J graphics plane into [target]; see the native contract. */
    fun argb(target: ByteBuffer, size: IntArray): Int = if (handle == 0L) -1 else argbNative(handle, target, size)

    @Synchronized
    override fun advance(): Boolean {
        if (handle == 0L || !ended) return false
        if (waiting && !fill()) return false
        delivered = false
        ended = false
        waiting = false
        stillDuration = 0
        stillDeadline = Long.MAX_VALUE
        timestampAdjuster = TimestampAdjuster(0)
        return true
    }

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        closeNative(handle)
        handle = 0
        frames.clear()
        visible = null
        queuedSound = null
        effectTrack?.release()
        effectTrack = null
    }

    @Keep
    private fun overlay(pts: Long, width: Int, height: Int, colors: IntArray?) {
        val bitmap = colors?.let { Bitmap.createBitmap(it, width, height, Bitmap.Config.ARGB_8888) }
        if (pts < 0) frames.clear()
        if (frames.size == 3) frames.removeLast()
        frames.addLast(Frame(pts, bitmap))
    }

    @Keep
    private fun sound(channels: Int, samples: ShortArray) {
        queuedSound = Sound(channels, samples)
    }

    private fun updateMenuSound(nowMs: Long, enabled: Boolean) {
        val sound = queuedSound
        if (enabled && sound == null && nowMs < effectEndsAtMs) return
        effectTrack?.release()
        effectTrack = null
        queuedSound = null
        if (!enabled || sound == null) return
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48_000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(if (sound.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(sound.samples.size * Short.SIZE_BYTES)
                .build()
        }.getOrNull() ?: return
        val playing = runCatching {
            track.write(sound.samples, 0, sound.samples.size) == sound.samples.size &&
                run { track.play(); true }
        }.getOrDefault(false)
        if (playing) {
            effectTrack = track
            effectEndsAtMs = nowMs + sound.samples.size * 1000L / (48_000 * sound.channels) + 100
        } else {
            track.release()
        }
    }

    companion object {
        /** The disc clock (90 kHz, 33 bits) at a player position, or -1 before the first timestamp. */
        fun pts(adjuster: TimestampAdjuster, positionMs: Long): Long {
            val offset = adjuster.timestampOffsetUs
            return if (offset == C.TIME_UNSET) -1L else TimestampAdjuster.usToNonWrappedPts(positionMs * 1_000 - offset)
        }
    }

    private external fun openNative(access: Any, javaHome: String?, cacheRoot: String?, persistentRoot: String?): Long
    private external fun argbNative(handle: Long, target: ByteBuffer, size: IntArray): Int
    private external fun readNative(handle: Long, bytes: ByteArray): Int
    private external fun controlNative(handle: Long, pts: Long, key: Int)
    private external fun closeNative(handle: Long)
}
