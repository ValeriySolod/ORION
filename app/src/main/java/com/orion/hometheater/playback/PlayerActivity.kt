package com.orion.hometheater.playback

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.ui.PlayerView
import com.orion.hometheater.R
import com.orion.hometheater.sources.PlaybackSettings
import com.orion.hometheater.sources.SaveOutcome
import com.orion.hometheater.ui.theme.ORIONHomeTheaterTheme
import com.orion.playback.Chapter
import com.orion.playback.MediaRef
import com.orion.playback.PlaybackErrorKind
import com.orion.playback.PlaybackPreparer
import com.orion.playback.PlaybackState
import com.orion.playback.PlaybackStatus
import com.orion.playback.PrepareException
import com.orion.playback.PreparedMedia
import com.orion.playback.SkipKind
import com.orion.playback.StereoOutput
import com.orion.playback.bluray.BdjRuntime
import com.orion.playback.SkipMarks
import com.orion.playback.SkipSegment
import com.orion.playback.SkipSegments
import com.orion.playback.TrackPreferences
import com.orion.playback.android.ExternalPlayer
import com.orion.playback.android.ExternalPlayers
import com.orion.playback.capability.CapabilityResolver
import com.orion.playback.capability.Compatibility
import com.orion.playback.capability.DisplayMode
import com.orion.playback.capability.FrameRateMatching
import com.orion.playback.media3.Media3PlaybackEngine
import com.orion.network.MediaAccessException
import com.orion.scanner.HdrFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

internal sealed interface PlayerPhase {
    data object Preparing : PlayerPhase
    data class ResumePrompt(val positionMs: Long) : PlayerPhase
    data object Incompatible : PlayerPhase
    data class Failed(val kind: PlaybackErrorKind) : PlayerPhase
    data object Playing : PlayerPhase
}

/**
 * The built-in video player. Shows ORION controls over a Media3 surface, publishes a MediaSession for
 * system controls and stores positions on the NAS through [com.orion.hometheater.sources.PlaybackRecords].
 */
@UnstableApi
class PlayerActivity : ComponentActivity() {
    private lateinit var session: PlaybackSession
    private lateinit var engine: Media3PlaybackEngine
    private var mediaSession: MediaSession? = null
    private val coordinator by lazy { PlaybackCoordinator.get(this) }
    private val settings: PlaybackSettings get() = session.settings

    private var phase by mutableStateOf<PlayerPhase>(PlayerPhase.Preparing)
    private var prepared by mutableStateOf<PreparedMedia?>(null)
    private var compatibility by mutableStateOf(Compatibility(emptyList()))
    private var marks by mutableStateOf<SkipMarks?>(null)
    private var notice by mutableStateOf<Int?>(null)
    private var discMenu by mutableStateOf(false)
    private var titlePositionMs = 0L
    private var externalPlayers by mutableStateOf(emptyList<ExternalPlayer>())

    private var resumeAnswered = false
    private var ignoreIncompatibility = false
    private var lastSaveAt = 0L
    private var wasPlaying = false
    private var endedHandled = false
    private var dvChecked = false
    private var modeSwitched = false
    private data class ExternalLaunch(val player: ExternalPlayer, val clipOnly: Boolean, val resumeLocal: Boolean)

    private var pendingExternal: ExternalLaunch? = null

    private val externalLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val launch = pendingExternal ?: return@registerForActivityResult
        pendingExternal = null
        lifecycleScope.launch {
            if (launch.clipOnly) {
                if (launch.resumeLocal) engine.play()
                return@launch
            }
            coordinator.recordExternal(session, launch.player, ExternalPlayers.result(result.resultCode, result.data))
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = PlaybackSessions.get(intent.getStringExtra(EXTRA_SESSION)) ?: run {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        engine = Media3PlaybackEngine(this, settings.passthrough, settings.frameRateMatching || settings.resolutionMatching,
            settings.stereoOutput)
        mediaSession = MediaSession.Builder(this, engine.player).setId("orion-${session.id}").build()
        externalPlayers = ExternalPlayers.installed(this)
        if (!coordinator.records.writable) notice = R.string.player_positions_unavailable
        setContent {
            ORIONHomeTheaterTheme {
                PlayerScreen(
                    engine = engine,
                    title = session.request.title,
                    phase = phase,
                    prepared = prepared,
                    compatibility = compatibility,
                    profile = session.profile,
                    marks = marks,
                    notice = notice,
                    discMenu = discMenu,
                    externalPlayers = externalPlayers,
                    surface = ::createSurface,
                    actions = actions,
                    skipPrompts = settings.skipPrompts,
                )
            }
        }
        lifecycleScope.launch { engine.state.collect { observe(it) } }
        prepare(null)
    }

    private fun createSurface(context: Context) = PlayerView(context).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        useController = false
        isFocusable = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        subtitleView?.setApplyEmbeddedStyles(true)
        player = engine.player
        setKeepContentOnPlayerReset(true)
        findViewById<FrameLayout>(androidx.media3.ui.R.id.exo_content_frame)?.let { content ->
            val graphics = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            content.addView(graphics, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            lifecycleScope.launch { engine.discGraphics.collect { graphics.setImageBitmap(it) } }
        }
    }

    private fun segments(): List<SkipSegment> {
        val media = prepared ?: return emptyList()
        return SkipSegments.resolve(media.chapters, marks, engine.state.value.durationMs)
    }

    private fun prepare(playlist: String?) {
        phase = PlayerPhase.Preparing
        lifecycleScope.launch {
            try {
                val language = settings.audioLanguage ?: Locale.getDefault().isO3Language
                val media = withContext(Dispatchers.IO) {
                    PlaybackPreparer(BdjRuntime.packaged(this@PlayerActivity)).prepare(session.token, session.request.location.path, session.request.title, playlist, language,
                        session.request.location.name)
                }
                prepared = media
                marks = coordinator.records.skipMarks(session.request.unitId)
                compatibility = resolveCompatibility(media)
                if (!compatibility.playable && !ignoreIncompatibility) {
                    phase = PlayerPhase.Incompatible
                    return@launch
                }
                val resume = session.request.resumeFromMs?.takeIf { it > 10_000 && playlist == null && !resumeAnswered }
                if (resume != null) phase = PlayerPhase.ResumePrompt(resume) else begin(0L)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: PrepareException) {
                phase = PlayerPhase.Failed(failure.kind)
            } catch (failure: MediaAccessException) {
                phase = PlayerPhase.Failed(PlaybackErrorKind.NETWORK)
            } catch (failure: IOException) {
                phase = PlayerPhase.Failed(PlaybackErrorKind.SOURCE)
            }
        }
    }

    private fun resolveCompatibility(media: PreparedMedia, profile: Int? = null) = CapabilityResolver.resolve(
        session.request.technical, media.container, session.profile, settings.passthrough,
        discMenus = media.discMenus && media.menuLocation == null && !media.bdj,
        mvcDependentView = media.mvcDependentView && !(settings.stereoOutput != StereoOutput.MONO && Media3PlaybackEngine.mvcAvailable &&
            media.clips.any { it.ssif != null }),
        dolbyVisionProfile = profile,
        bdj = media.bdj && media.menuLocation == null,
        separateDolbyVisionEnhancement = media.clips.any { it.dolbyVisionEnhancementPid != null } &&
            !(HdrFormat.DOLBY_VISION in session.profile.display.hdr && session.profile.video.any { decoder ->
                decoder.hardware && (7 in decoder.dolbyVisionProfiles || 8 in decoder.dolbyVisionProfiles)
            }),
    )

    private fun begin(startMs: Long?) {
        val media = prepared ?: return
        endedHandled = false
        modeSwitched = false
        dvChecked = false
        engine.load(media, startMs ?: 0L, TrackPreferences(settings.audioLanguage, settings.subtitleLanguage, settings.subtitlesEnabled))
        phase = PlayerPhase.Playing
    }

    private fun observe(state: PlaybackState) {
        if (phase != PlayerPhase.Playing || discMenu) return
        val video = state.video
        if (!modeSwitched && video != null && (video.frameRate != null || !settings.frameRateMatching)) {
            modeSwitched = true
            switchDisplayMode(video.width, video.height, video.frameRate)
        }
        if (!dvChecked && video?.codec != null) {
            dvChecked = true
            val profile = Regex("^dv(?:he|av|a1)\\.(\\d{2})").find(video.codec!!)?.groupValues?.get(1)?.toIntOrNull()
            if (profile != null) {
                compatibility = resolveCompatibility(prepared ?: return, profile)
            }
        }
        val now = System.currentTimeMillis()
        if (wasPlaying && !state.playing && state.status == PlaybackStatus.READY) save(state)
        else if (state.playing && now - lastSaveAt > PERIODIC_SAVE_MS) save(state)
        wasPlaying = state.playing
        if (state.status == PlaybackStatus.ENDED && !endedHandled) {
            endedHandled = true
            save(state, ended = true)
            finish()
        }
    }

    private fun save(state: PlaybackState = engine.state.value, ended: Boolean = false) {
        if (phase != PlayerPhase.Playing || discMenu || (state.positionMs < 1_000 && !ended)) return
        lastSaveAt = System.currentTimeMillis()
        val duration = state.durationMs
        val credits = segments().firstOrNull { it.kind == SkipKind.CREDITS }
        val completed = ended || (duration != null && state.positionMs >= duration * PlaybackCoordinator.COMPLETION_RATIO) ||
            (credits != null && state.positionMs >= credits.startMs)
        val position = if (ended) duration ?: state.positionMs else state.positionMs
        coordinator.records.savePositionLater(coordinator.update(session, position, duration, completed, PlaybackSettings.INTERNAL)) { outcome ->
            runOnUiThread {
                notice = when (outcome) {
                    SaveOutcome.SAVED -> null
                    SaveOutcome.NEWER_ELSEWHERE -> R.string.player_position_newer
                    SaveOutcome.NOT_WRITABLE, SaveOutcome.FAILED -> R.string.player_positions_unavailable
                }
            }
        }
    }

    /** AFR: switches to a display mode matching the frame rate and, if enabled, the resolution. */
    private fun switchDisplayMode(width: Int?, height: Int?, frameRate: Float?) {
        if (!settings.frameRateMatching && !settings.resolutionMatching) return
        val display = display ?: return
        val modes = display.supportedModes.map { DisplayMode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
        val current = modes.firstOrNull { it.id == display.mode.modeId }
        val target = FrameRateMatching.choose(modes, current, width, height, frameRate, settings.frameRateMatching,
            settings.resolutionMatching) ?: return
        val manager = getSystemService(DisplayManager::class.java)
        val handler = Handler(Looper.getMainLooper())
        val resume = engine.player.playWhenReady
        engine.pause()
        var listener: DisplayManager.DisplayListener? = null
        val done = Runnable {
            listener?.let(manager::unregisterDisplayListener)
            listener = null
            if (resume && !isFinishing) engine.play()
        }
        listener = object : DisplayManager.DisplayListener {
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == display.displayId && display.mode.modeId == target.id) {
                    handler.removeCallbacks(done)
                    // Many TVs need a moment after the HDMI mode change before the picture is stable.
                    handler.postDelayed(done, MODE_SETTLE_MS)
                }
            }
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
        }
        manager.registerDisplayListener(listener, handler)
        handler.postDelayed(done, MODE_TIMEOUT_MS)
        window.attributes = window.attributes.also { it.preferredDisplayModeId = target.id }
    }

    private fun openExternal(player: ExternalPlayer, ssif: MediaRef? = null) {
        lifecycleScope.launch {
            val position = engine.state.value.positionMs.takeIf { phase == PlayerPhase.Playing && it > 0 }
                ?: session.request.resumeFromMs
            if (phase == PlayerPhase.Playing) save()
            val resumeLocal = engine.player.playWhenReady
            engine.pause()
            val target = if (ssif != null) ssif to null else coordinator.externalTarget(session)
            if (target == null) {
                notice = R.string.player_external_unavailable
                if (resumeLocal) engine.play()
                return@launch
            }
            pendingExternal = ExternalLaunch(player, ssif != null, resumeLocal)
            try {
                externalLauncher.launch(ExternalPlayers.intent(this@PlayerActivity, player, target.first, target.second,
                    session.request.title, position.takeIf { ssif == null }))
            } catch (_: Exception) {
                pendingExternal = null
                notice = R.string.player_external_failed
                if (resumeLocal) engine.play()
            }
        }
    }

    private fun seekChapter(chapters: List<Chapter>, forward: Boolean) {
        val position = engine.state.value.positionMs
        val target = if (forward) chapters.firstOrNull { it.startMs > position + 1_000 }
        else chapters.lastOrNull { it.startMs < position - 3_000 } ?: chapters.firstOrNull()
        target?.let { engine.seekTo(it.startMs) }
    }

    private fun saveMarks(change: (SkipMarks) -> SkipMarks) {
        val updated = change(marks ?: SkipMarks())
        marks = updated.takeUnless { it.isEmpty }
        lifecycleScope.launch {
            val reference = coordinator.update(session, 0, null, false, PlaybackSettings.INTERNAL).reference
            val outcome = coordinator.records.saveSkipMarks(session.request.unitId, reference, updated)
            notice = if (outcome == SaveOutcome.SAVED) R.string.player_marks_saved else R.string.player_marks_not_saved
        }
    }

    private val actions = object : PlayerActions {
        override fun togglePlay() = if (engine.state.value.playing) engine.pause() else engine.play()
        override fun seekBy(deltaMs: Long) = engine.seekTo(engine.state.value.positionMs + deltaMs)
        override fun seekTo(positionMs: Long) = engine.seekTo(positionMs)
        override fun chapter(forward: Boolean) = seekChapter(prepared?.chapters.orEmpty(), forward)
        override fun selectAudio(id: String) = engine.selectAudio(id)
        override fun selectSubtitle(id: String?) = engine.selectSubtitle(id)
        override fun audioDelay(ms: Long) = engine.setAudioDelay(ms)
        override fun subtitleDelay(ms: Long) = engine.setSubtitleDelay(ms)
        override fun resume(fromPosition: Boolean) {
            resumeAnswered = true
            val position = (phase as? PlayerPhase.ResumePrompt)?.positionMs
            begin(if (fromPosition) position else 0L)
        }
        override fun playAnyway() {
            ignoreIncompatibility = true
            prepare(prepared?.selectedPlaylist)
        }
        override fun retry() = prepare(prepared?.selectedPlaylist)
        override fun openDiscMenu() {
            val media = prepared ?: return
            if (discMenu) return
            titlePositionMs = engine.state.value.positionMs
            save()
            engine.pause()
            discMenu = true
            engine.openDiscMenu(media) {
                notice = R.string.player_disc_menu_unavailable
                leaveDiscMenu()
            }
        }
        override fun closeDiscMenu() = leaveDiscMenu()
        override fun title(playlist: String) {
            if (phase == PlayerPhase.Playing) save()
            prepare(playlist)
        }
        override fun external(player: ExternalPlayer) = openExternal(player)
        override fun externalSsif(player: ExternalPlayer, clipIndex: Int) {
            val ssif = prepared?.clips?.getOrNull(clipIndex)?.ssif ?: return
            openExternal(player, ssif)
        }
        override fun markIntroStart() = saveMarks { it.copy(introStartMs = engine.state.value.positionMs) }
        override fun markIntroEnd() = saveMarks { it.copy(introEndMs = engine.state.value.positionMs) }
        override fun markCreditsStart() = saveMarks { it.copy(creditsStartMs = engine.state.value.positionMs) }
        override fun clearMarks() = saveMarks { SkipMarks() }
        override fun skip(segment: SkipSegment) {
            val end = segment.endMs
            if (end == null) {
                save(engine.state.value, ended = true)
                endedHandled = true
                finish()
            } else engine.seekTo(end)
        }
        override fun dismissNotice() {
            notice = null
        }
        override fun exit() {
            save()
            finish()
        }
    }

    private fun leaveDiscMenu() {
        if (!discMenu) return
        discMenu = false
        begin(titlePositionMs)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!discMenu && phase == PlayerPhase.Playing && prepared?.menuLocation != null &&
            event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        ) {
            actions.openDiscMenu()
            return true
        }
        if (discMenu) {
            val key = when (event.keyCode) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> event.keyCode - KeyEvent.KEYCODE_0
                KeyEvent.KEYCODE_MENU -> 10
                KeyEvent.KEYCODE_INFO -> 11
                KeyEvent.KEYCODE_DPAD_UP -> 12
                KeyEvent.KEYCODE_DPAD_DOWN -> 13
                KeyEvent.KEYCODE_DPAD_LEFT -> 14
                KeyEvent.KEYCODE_DPAD_RIGHT -> 15
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 16
                KeyEvent.KEYCODE_PROG_RED -> 403
                KeyEvent.KEYCODE_PROG_GREEN -> 404
                KeyEvent.KEYCODE_PROG_YELLOW -> 405
                KeyEvent.KEYCODE_PROG_BLUE -> 406
                else -> null
            }
            if (key != null) {
                if (event.action == KeyEvent.ACTION_DOWN) engine.discKey(key)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (discMenu) return super.onKeyDown(keyCode, event)
        if (phase != PlayerPhase.Playing) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> actions.togglePlay()
            KeyEvent.KEYCODE_MEDIA_PLAY -> engine.play()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> engine.pause()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> actions.seekBy(30_000)
            KeyEvent.KEYCODE_MEDIA_REWIND -> actions.seekBy(-10_000)
            KeyEvent.KEYCODE_MEDIA_NEXT -> actions.chapter(true)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> actions.chapter(false)
            KeyEvent.KEYCODE_MEDIA_STOP -> actions.exit()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    override fun onStop() {
        super.onStop()
        if (::engine.isInitialized && phase == PlayerPhase.Playing && pendingExternal == null) {
            save()
            engine.pause()
        }
    }

    override fun onDestroy() {
        if (::engine.isInitialized) {
            mediaSession?.release()
            mediaSession = null
            engine.release()
        }
        if (::session.isInitialized && isFinishing) PlaybackSessions.finish(session.id)
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_SESSION = "session"
        private const val PERIODIC_SAVE_MS = 5 * 60_000L
        private const val MODE_SETTLE_MS = 1_500L
        private const val MODE_TIMEOUT_MS = 6_000L

        internal fun intent(context: Context, session: PlaybackSession) =
            Intent(context, PlayerActivity::class.java).putExtra(EXTRA_SESSION, session.id)
    }
}

internal interface PlayerActions {
    fun togglePlay()
    fun seekBy(deltaMs: Long)
    fun seekTo(positionMs: Long)
    fun chapter(forward: Boolean)
    fun selectAudio(id: String)
    fun selectSubtitle(id: String?)
    fun audioDelay(ms: Long)
    fun subtitleDelay(ms: Long)
    fun resume(fromPosition: Boolean)
    fun playAnyway()
    fun retry()
    fun openDiscMenu()
    fun closeDiscMenu()
    fun title(playlist: String)
    fun external(player: ExternalPlayer)
    fun externalSsif(player: ExternalPlayer, clipIndex: Int)
    fun markIntroStart()
    fun markIntroEnd()
    fun markCreditsStart()
    fun clearMarks()
    fun skip(segment: SkipSegment)
    fun dismissNotice()
    fun exit()
}
