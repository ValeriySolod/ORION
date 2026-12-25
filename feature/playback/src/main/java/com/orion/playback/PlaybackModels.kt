package com.orion.playback

import com.orion.network.MediaPath
import com.orion.scanner.HdrFormat
import kotlinx.coroutines.flow.StateFlow

/**
 * A file the engine may read. [token] names a source registered in [MediaAccess]; it never carries
 * credentials. [inner] is a path inside a Blu-ray ISO image located at [path].
 */
data class MediaRef(
    val token: String,
    val path: MediaPath,
    val inner: MediaPath? = null,
    /** The file name shown to people; local sources use opaque path segments. */
    val displayName: String? = null,
) {
    val name: String get() = displayName ?: (inner ?: path).segments.lastOrNull().orEmpty()
}

/** How the bytes of a clip are framed. M2TS uses 192-byte packets and is presented to the engine as TS. */
enum class Transport { PLAIN, M2TS }

enum class ContainerKind { MKV, WEBM, MP4, MOV, AVI, TS, M2TS, BLURAY_FOLDER, BLURAY_ISO, OTHER }

data class PreparedClip(
    val ref: MediaRef,
    val transport: Transport,
    val durationMs: Long?,
    /** True for clips of a Blu-ray structure, whose transport streams use HDMV stream types. */
    val bluray: Boolean,
    val ssif: MediaRef? = null,
    val dolbyVisionEnhancementPid: Int? = null,
)

data class Chapter(val startMs: Long, val title: String?)

data class ExternalSubtitle(val ref: MediaRef, val mimeType: String, val language: String?, val forced: Boolean, val label: String)

/** One playlist of a Blu-ray structure: what menus would normally offer as a title. */
data class BlurayTitle(
    val playlist: String,
    val durationMs: Long,
    val clipCount: Int,
    val chapterCount: Int,
    val hasMvc: Boolean,
)

data class BlurayLocation(val token: String, val path: MediaPath, val bdmvAtRoot: Boolean = false)

/** Everything resolved before playback; built by [PlaybackPreparer] on an I/O thread. */
data class PreparedMedia(
    val title: String,
    val container: ContainerKind,
    val clips: List<PreparedClip>,
    val chapters: List<Chapter>,
    val subtitles: List<ExternalSubtitle>,
    /** Blu-ray stream languages from the playlist's stream table, keyed by PID. */
    val streamLanguages: Map<Int, String> = emptyMap(),
    val blurayTitles: List<BlurayTitle> = emptyList(),
    val selectedPlaylist: String? = null,
    /** The selected Blu-ray title carries an MVC (3D) dependent view. */
    val mvcDependentView: Boolean = false,
    /** The disc structure declares BD-J or HDMV interactive menus. */
    val discMenus: Boolean = false,
    /** Set when ORION can open the disc menus: HDMV in-process, BD-J through the BD-J process. */
    val menuLocation: BlurayLocation? = null,
    val bdj: Boolean = false,
    val mvcBaseViewRight: Boolean? = null,
) {
    val durationMs: Long? get() = clips.map { it.durationMs ?: return null }.sum().takeIf { clips.size > 1 }
}

/**
 * Output of MVC 3D titles. The ordinal is shared with the native composer. Android offers no standard
 * HDMI 3D signalling, so stereo frames are composed for a TV switched to the matching 3D mode.
 */
enum class StereoOutput { MONO, SIDE_BY_SIDE, TOP_BOTTOM }

enum class PlaybackStatus { IDLE, PREPARING, BUFFERING, READY, ENDED, FAILED }

enum class TrackSupport { SUPPORTED, EXCEEDS_CAPABILITIES, UNSUPPORTED }

enum class TrackKind { AUDIO, SUBTITLE }

data class TrackInfo(
    val id: String,
    val kind: TrackKind,
    val language: String?,
    val label: String?,
    val codec: String?,
    val channels: Int?,
    val forced: Boolean,
    val default: Boolean,
    val selected: Boolean,
    val support: TrackSupport,
    /** For audio: the bitstream can go to the connected receiver or TV without decoding. */
    val passthrough: Boolean = false,
    val external: Boolean = false,
)

data class VideoInfo(
    val width: Int?,
    val height: Int?,
    val frameRate: Float?,
    val codec: String?,
    val hdr: HdrFormat?,
    val decoder: String?,
    val hardware: Boolean?,
    val droppedFrames: Int,
)

enum class PlaybackErrorKind { SOURCE, NETWORK, CONTAINER, VIDEO_UNSUPPORTED, AUDIO_UNSUPPORTED, DECODER, PROTECTED, UNKNOWN }

data class PlaybackError(val kind: PlaybackErrorKind, val detail: String?)

data class PlaybackState(
    val status: PlaybackStatus = PlaybackStatus.IDLE,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
    val bufferedMs: Long = 0,
    val audioTracks: List<TrackInfo> = emptyList(),
    val subtitleTracks: List<TrackInfo> = emptyList(),
    val video: VideoInfo? = null,
    val videoSupport: TrackSupport? = null,
    val audioDelayMs: Long = 0,
    val subtitleDelayMs: Long = 0,
    val error: PlaybackError? = null,
)

data class TrackPreferences(
    val audioLanguage: String? = null,
    val subtitleLanguage: String? = null,
    val subtitlesEnabled: Boolean = false,
)

/**
 * The common contract of playback engines (architecture §8). The Media3 implementation is the primary
 * engine; other engines can implement this without changes to the UI or the history logic.
 */
interface PlaybackEngine {
    val state: StateFlow<PlaybackState>

    fun load(media: PreparedMedia, startPositionMs: Long, preferences: TrackPreferences)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun selectAudio(trackId: String)
    /** Null turns subtitles off. */
    fun selectSubtitle(trackId: String?)
    fun setAudioDelay(delayMs: Long)
    fun setSubtitleDelay(delayMs: Long)
    fun release()

    companion object {
        const val MAX_DELAY_MS = 10_000L
    }
}

enum class SkipKind { INTRO, CREDITS }
enum class SkipOrigin { CHAPTER, MANUAL }

/** A part that may be skipped. [endMs] null means "until the end". */
data class SkipSegment(val kind: SkipKind, val startMs: Long, val endMs: Long?, val origin: SkipOrigin)

/** User-entered marks of one unit, stored on the NAS. */
data class SkipMarks(val introStartMs: Long? = null, val introEndMs: Long? = null, val creditsStartMs: Long? = null) {
    val isEmpty: Boolean get() = introStartMs == null && introEndMs == null && creditsStartMs == null
}

object SkipSegments {
    private val intro = Regex(
        "(?<![\\p{L}])(intro|opening|recap|previously|вступ|заставк\\p{L}*|опенінг|інтро|попередні серії)(?![\\p{L}])",
        RegexOption.IGNORE_CASE,
    )
    private val credits = Regex(
        "(?<![\\p{L}])(credits|end credits|ending|outro|титри|фінальні титри|ендінг)(?![\\p{L}])",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Only named chapters and the user's own marks count as reliable data. Chapter titles that are
     * generic ("Chapter 3") never produce a segment.
     */
    fun resolve(chapters: List<Chapter>, marks: SkipMarks?, durationMs: Long?): List<SkipSegment> {
        val manual = buildList {
            val introEnd = marks?.introEndMs
            if (introEnd != null) add(SkipSegment(SkipKind.INTRO, marks.introStartMs ?: 0, introEnd, SkipOrigin.MANUAL))
            marks?.creditsStartMs?.let { add(SkipSegment(SkipKind.CREDITS, it, null, SkipOrigin.MANUAL)) }
        }
        val sorted = chapters.sortedBy { it.startMs }
        val fromChapters = sorted.mapIndexedNotNull { index, chapter ->
            val title = chapter.title?.trim().orEmpty()
            val kind = when {
                title.isEmpty() -> null
                intro.containsMatchIn(title) -> SkipKind.INTRO
                credits.containsMatchIn(title) -> SkipKind.CREDITS
                else -> null
            } ?: return@mapIndexedNotNull null
            val end = sorted.getOrNull(index + 1)?.startMs ?: durationMs
            if (end != null && end <= chapter.startMs) null
            else SkipSegment(kind, chapter.startMs, end.takeUnless { kind == SkipKind.CREDITS && index == sorted.lastIndex },
                SkipOrigin.CHAPTER)
        }
        return (manual + fromChapters.filter { auto -> manual.none { it.kind == auto.kind } }).sortedBy { it.startMs }
    }

    fun active(segments: List<SkipSegment>, positionMs: Long): SkipSegment? = segments.firstOrNull {
        positionMs >= it.startMs && (it.endMs == null || positionMs < it.endMs - 1_000)
    }
}
