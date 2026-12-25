package com.orion.playback.media3

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.media.MediaCodecList
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.orion.playback.PlaybackEngine
import com.orion.playback.PlaybackError
import com.orion.playback.PlaybackErrorKind
import com.orion.playback.PlaybackState
import com.orion.playback.PlaybackStatus
import com.orion.playback.PreparedClip
import com.orion.playback.PreparedMedia
import com.orion.playback.TrackInfo
import com.orion.playback.TrackKind
import com.orion.playback.TrackPreferences
import com.orion.playback.TrackSupport
import com.orion.playback.Transport
import com.orion.playback.VideoInfo
import com.orion.playback.StereoOutput
import com.orion.playback.bluray.DiscNavigation
import com.orion.playback.bluray.DiscSession
import com.orion.playback.bluray.RemoteDiscNavigation
import com.orion.scanner.HdrFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayList

/** Audio and subtitle offsets, read on the playback thread. */
internal class DelayControl {
    @Volatile var audioUs = 0L
    @Volatile var subtitleUs = 0L
}

/** Shifts the audio clock: a positive delay plays sound later than the picture. */
@UnstableApi
private class DelayedAudioSink(sink: AudioSink, private val delays: DelayControl) : ForwardingAudioSink(sink) {
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val position = super.getCurrentPositionUs(sourceEnded)
        return if (position == AudioSink.CURRENT_POSITION_NOT_SET) position else maxOf(0L, position + delays.audioUs)
    }
}

/** Renders subtitles against a shifted clock: a positive delay shows them later. */
@UnstableApi
private class DelayedTextRenderer(renderer: Renderer, private val delays: DelayControl) : ForwardingRenderer(renderer) {
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        super.render(positionUs - delays.subtitleUs, elapsedRealtimeUs)
    }
}

@UnstableApi
private class FfmpegAudioFallback(
    renderer: Renderer,
    private val platform: RendererCapabilities,
) : ForwardingRenderer(renderer) {
    private val delegate = renderer.capabilities
    private val supportedFormats = object : RendererCapabilities by delegate {
        override fun supportsFormat(format: Format): Int {
            if (!MimeTypes.isAudio(format.sampleMimeType)) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
            if (format.sampleMimeType !in ffmpegAudioTypes) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
            if (RendererCapabilities.getFormatSupport(platform.supportsFormat(format)) == C.FORMAT_HANDLED) {
                return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
            }
            return delegate.supportsFormat(format)
        }
    }

    override fun getCapabilities(): RendererCapabilities = supportedFormats

    private companion object {
        val ffmpegAudioTypes = setOf(
            MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_TRUEHD,
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS,
        )
    }
}

@UnstableApi
private class OrionRenderersFactory(
    context: Context,
    private val delays: DelayControl,
    private val passthrough: Boolean,
    private val stereo: StereoControl,
    private val preferVc1Software: () -> Boolean,
) : DefaultRenderersFactory(context) {
    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
        setEnableDecoderFallback(true)
        setEnableAudioFloatOutput(true)
        setMediaCodecSelector { mimeType, secure, tunneling ->
            if (mimeType == MimeTypes.VIDEO_VC1 && preferVc1Software()) emptyList()
            else {
                val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
                val candidates = if (mimeType != MimeTypes.VIDEO_VC1 || codecs.any { it.hardwareAccelerated }) codecs
                else codecs + MediaCodecSelector.DEFAULT.getDecoderInfos("video/vc1", secure, tunneling).map {
                    MediaCodecInfo.newInstance(it.name, mimeType, it.codecMimeType, it.capabilities,
                        it.hardwareAccelerated, it.softwareOnly, it.vendor, !it.adaptive, it.secure)
                }
                candidates.distinctBy { it.name }.sortedByDescending { it.hardwareAccelerated }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink {
        // With a context the sink follows the HDMI/eARC capabilities of the current route; without
        // one it is limited to PCM, which turns passthrough off.
        val builder = if (passthrough) DefaultAudioSink.Builder(context)
        else DefaultAudioSink.Builder().setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
        val sink = builder.setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
            .build()
        return DelayedAudioSink(sink, delays)
    }

    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>,
    ) {
        out.add(DelayedTextRenderer(TextRenderer(output, outputLooper), delays))
    }

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
        out.add(Vc1SoftwareRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener))
        out.add(MvcVideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener, stereo))
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        val platformIndex = out.size
        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink,
            eventHandler, eventListener, out)
        val ffmpegIndex = out.indexOfFirst { it.name == "FfmpegAudioRenderer" }
        if (ffmpegIndex > platformIndex) {
            out[ffmpegIndex] = FfmpegAudioFallback(out[ffmpegIndex], out[platformIndex].capabilities)
        }
    }
}

/**
 * Media3/ExoPlayer implementation of [PlaybackEngine]. Decoding uses the platform MediaCodec decoders
 * before considering an optional decoder extension.
 */
@UnstableApi
class Media3PlaybackEngine(
    private val context: Context,
    private val passthrough: Boolean,
    /** When ORION switches display modes itself (AFR), Media3 must not change the frame rate. */
    managedFrameRate: Boolean,
    /** Output of MVC 3D titles; anything but MONO decodes both views in software. */
    private val stereoOutput: StereoOutput = StereoOutput.MONO,
) : PlaybackEngine {
    private val delays = DelayControl()
    private val stereo = StereoControl().apply { output = stereoOutput }
    private val dolbyVision = DolbyVisionProfile7(context)
    private val handler = Handler(Looper.getMainLooper())
    private val mutable = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = mutable.asStateFlow()
    private var media: PreparedMedia? = null
    private var decoderName: String? = null
    private var hardwareDecoder: Boolean? = null
    private var droppedFrames = 0
    private var error: PlaybackError? = null
    private var released = false
    private val movieAttributes = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build()
    private var outputCapabilities: AudioCapabilities? = null
    @Volatile private var preferVc1Software = false

    val player: ExoPlayer = ExoPlayer.Builder(context, OrionRenderersFactory(context, delays, passthrough, stereo) { preferVc1Software })
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(
                OrionDataSource.Factory(),
                HdmvPayloadReaderFactory.standardExtractors(dolbyVision),
            ),
        )
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(30_000, 120_000, 2_500, 5_000)
                .setTargetBufferBytes(TARGET_BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build(),
        )
        .setAudioAttributes(movieAttributes, true)
        .setHandleAudioBecomingNoisy(true)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(30_000)
        .build()

    private val ticker = object : Runnable {
        override fun run() {
            val current = mutable.value
            mutable.value = current.copy(
                positionMs = player.currentPosition.coerceAtLeast(0),
                bufferedMs = player.bufferedPosition.coerceAtLeast(0),
                video = current.video?.let {
                    if (it.droppedFrames == droppedFrames && it.decoder == decoderName) it
                    else it.copy(decoder = decoderName, hardware = hardwareDecoder, droppedFrames = droppedFrames)
                },
            )
            if (needsProgressUpdates()) handler.postDelayed(this, 500)
        }
    }

    init {
        player.setVideoChangeFrameRateStrategy(
            if (managedFrameRate) C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS,
        )
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                publish()
                handler.removeCallbacks(ticker)
                if (needsProgressUpdates()) handler.postDelayed(ticker, 500)
            }
            override fun onPlayerError(error: PlaybackException) {
                val failedMedia = media
                if (navigationKeys == null && !preferVc1Software && failedMedia != null &&
                    (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED) &&
                    (error as? ExoPlaybackException)?.rendererFormat?.sampleMimeType == MimeTypes.VIDEO_VC1 &&
                    decoderName != "FFmpeg VC-1" && Vc1Native.available
                ) {
                    val position = player.currentPosition
                    val playWhenReady = player.playWhenReady
                    handler.post {
                        if (!released && media === failedMedia && player.playerError === error) {
                            preferVc1Software = true
                            attach(failedMedia, position)
                            player.playWhenReady = playWhenReady
                            publish()
                        }
                    }
                    return
                }
                this@Media3PlaybackEngine.error = classify(error)
                publish()
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                this@Media3PlaybackEngine.decoderName = decoderName
                hardwareDecoder = isHardware(decoderName)
            }

            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                this@Media3PlaybackEngine.droppedFrames += droppedFrames
            }
        })
    }

    private fun needsProgressUpdates() =
        !released && (player.isPlaying || player.playbackState == Player.STATE_BUFFERING)

    private val navigationScope = CoroutineScope(Dispatchers.Main.immediate)
    private var navigationJob: Job? = null
    private var navigationKeys: Channel<Int>? = null
    private val menuBitmap = MutableStateFlow<Bitmap?>(null)
    val discGraphics: StateFlow<Bitmap?> = menuBitmap.asStateFlow()

    fun openDiscMenu(media: PreparedMedia, onUnavailable: () -> Unit) {
        closeDiscMenu()
        val keys = Channel<Int>(16)
        navigationKeys = keys
        navigationJob = navigationScope.launch {
            var navigation: DiscSession? = null
            try {
                // Discs with BD-J run in the separate BD-J process; HDMV-only discs stay in this process.
                navigation = (if (media.bdj) RemoteDiscNavigation.open(context, media) else null)
                    ?: DiscNavigation().takeIf { local -> withContext(Dispatchers.IO) { local.start(media) } }
                val session = navigation ?: run {
                    onUnavailable()
                    return@launch
                }
                error = null
                attachNavigation(session)
                player.play()
                while (true) {
                    if (player.playerError != null) {
                        onUnavailable()
                        return@launch
                    }
                    val position = player.currentPosition
                    val ended = player.playbackState == Player.STATE_ENDED
                    val key = keys.tryReceive().getOrNull()
                    val soundEnabled = player.playWhenReady
                    val update = withContext(Dispatchers.IO) {
                        val bitmap = session.update(position, ended, SystemClock.elapsedRealtime(), key, soundEnabled)
                        bitmap to (ended && session.advance())
                    }
                    menuBitmap.value = update.first
                    if (update.second) attachNavigation(session)
                    delay(33)
                }
            } catch (_: IOException) {
                onUnavailable()
            } finally {
                if (navigationKeys === keys) {
                    navigationKeys = null
                    menuBitmap.value = null
                }
                keys.close()
                navigation?.let { session -> withContext(NonCancellable + Dispatchers.IO) { session.close() } }
            }
        }
    }

    fun discKey(key: Int) {
        navigationKeys?.trySend(key)
    }

    private fun closeDiscMenu() {
        navigationKeys?.close()
        navigationKeys = null
        navigationJob?.cancel()
        navigationJob = null
        menuBitmap.value = null
    }

    private fun attachNavigation(navigation: DiscSession) {
        val trueHd = outputCapabilities?.supportsEncoding(C.ENCODING_DOLBY_TRUEHD) == true
        val source = ProgressiveMediaSource.Factory(
            { DiscNavigationDataSource(navigation) },
            HdmvPayloadReaderFactory.extractors(trueHd, navigation.timestampAdjuster),
        ).setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long = C.TIME_UNSET
        }).createMediaSource(MediaItem.fromUri(Uri.parse("orion-disc:/navigation.ts")))
        player.setMediaSource(source)
        player.prepare()
    }
    override fun load(media: PreparedMedia, startPositionMs: Long, preferences: TrackPreferences) {
        closeDiscMenu()
        this.media = media
        stereo.baseViewRight = media.mvcBaseViewRight == true
        preferVc1Software = false
        error = null
        decoderName = null
        hardwareDecoder = null
        droppedFrames = 0
        outputCapabilities = if (passthrough) runCatching {
            AudioCapabilities.getCapabilities(context, movieAttributes, null)
        }.getOrNull() else null
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(preferences.audioLanguage)
            .setPreferredTextLanguage(if (preferences.subtitlesEnabled) preferences.subtitleLanguage else null)
            .setSelectUndeterminedTextLanguage(preferences.subtitlesEnabled && preferences.subtitleLanguage == null)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .clearOverrides()
            .build()
        attach(media, startPositionMs)
        player.playWhenReady = true
        publish()
    }

    private fun attach(media: PreparedMedia, startPositionMs: Long) {
        val metadata = MediaMetadata.Builder().setTitle(media.title).build()
        val first = media.clips.first()
        if (media.clips.size == 1 && !first.bluray && first.transport == Transport.PLAIN) {
            val item = MediaItem.Builder()
                .setUri(MediaRefUri.build(first.ref))
                .setMediaMetadata(metadata)
                .setSubtitleConfigurations(media.subtitles.mapIndexed { index, subtitle ->
                    MediaItem.SubtitleConfiguration.Builder(MediaRefUri.build(subtitle.ref))
                        .setMimeType(subtitle.mimeType)
                        .setLanguage(subtitle.language)
                        .setLabel(subtitle.label)
                        .setId("external:$index")
                        .setSelectionFlags(if (subtitle.forced) C.SELECTION_FLAG_FORCED else 0)
                        .build()
                })
                .build()
            player.setMediaItem(item, startPositionMs.coerceAtLeast(0))
        } else {
            val trueHd = outputCapabilities?.supportsEncoding(C.ENCODING_DOLBY_TRUEHD) == true
            fun source(clip: PreparedClip): MediaSource {
                // The SSIF file interleaves both MVC views; it replaces the 2D clip when 3D output is chosen.
                val stereoClip = clip.ssif?.takeIf { stereoOutput != StereoOutput.MONO && MvcNative.available }
                return ProgressiveMediaSource.Factory(
                    OrionDataSource.Factory(),
                    HdmvPayloadReaderFactory.extractors(trueHd, enhancementPid = clip.dolbyVisionEnhancementPid,
                        dolbyVision = dolbyVision, mvc = stereoClip != null),
                ).createMediaSource(
                    MediaItem.Builder().setUri(MediaRefUri.build(stereoClip ?: clip.ref, clip.transport))
                        .setMediaMetadata(metadata).build(),
                )
            }
            val source = if (media.clips.size == 1) source(first) else ConcatenatingMediaSource2.Builder()
                .setMediaItem(MediaItem.Builder().setMediaId(media.selectedPlaylist ?: media.title).setMediaMetadata(metadata).build())
                .apply { media.clips.forEach { add(source(it), it.durationMs ?: 1_000L) } }
                .build()
            player.setMediaSource(source, startPositionMs.coerceAtLeast(0))
        }
        player.prepare()
    }

    override fun play() {
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if (player.playbackState == Player.STATE_IDLE && player.playerError != null) {
            error = null
            player.prepare()
        }
        player.play()
    }

    override fun pause() = player.pause()

    override fun seekTo(positionMs: Long) {
        val duration = player.duration.takeIf { it != C.TIME_UNSET }
        player.seekTo(if (duration != null) positionMs.coerceIn(0, duration) else positionMs.coerceAtLeast(0))
        publish()
    }

    override fun selectAudio(trackId: String) = select(C.TRACK_TYPE_AUDIO, trackId)

    override fun selectSubtitle(trackId: String?) {
        if (trackId == null) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        } else select(C.TRACK_TYPE_TEXT, trackId)
    }

    private fun select(type: Int, trackId: String) {
        val (groupIndex, trackIndex) = trackId.split(':').let { it[1].toInt() to it[2].toInt() }
        val group = player.currentTracks.groups.getOrNull(groupIndex) ?: return
        if (group.type != type) return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
            .build()
    }

    override fun setAudioDelay(delayMs: Long) {
        delays.audioUs = delayMs.coerceIn(-PlaybackEngine.MAX_DELAY_MS, PlaybackEngine.MAX_DELAY_MS) * 1000
        resync()
    }

    override fun setSubtitleDelay(delayMs: Long) {
        delays.subtitleUs = delayMs.coerceIn(-PlaybackEngine.MAX_DELAY_MS, PlaybackEngine.MAX_DELAY_MS) * 1000
        resync()
    }

    /** A seek to the current position lets renderers pick up a changed clock offset cleanly. */
    private fun resync() {
        if (player.playbackState != Player.STATE_IDLE) player.seekTo(player.currentPosition)
        publish()
    }

    override fun release() {
        if (released) return
        released = true
        closeDiscMenu()
        handler.removeCallbacksAndMessages(null)
        player.release()
    }

    private fun publish() {
        if (released) return
        val tracks = player.currentTracks
        val audio = tracksOf(tracks, C.TRACK_TYPE_AUDIO, TrackKind.AUDIO)
        val text = tracksOf(tracks, C.TRACK_TYPE_TEXT, TrackKind.SUBTITLE)
        val videoGroup = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
        val videoSupport = videoGroup?.let { group ->
            val index = (0 until group.length).firstOrNull { group.isTrackSelected(it) } ?: 0
            support(group.getTrackSupport(index))
        }
        val format = player.videoFormat
        val status = when {
            error != null || player.playerError != null -> PlaybackStatus.FAILED
            player.playbackState == Player.STATE_IDLE -> if (media == null) PlaybackStatus.IDLE else PlaybackStatus.PREPARING
            player.playbackState == Player.STATE_BUFFERING -> PlaybackStatus.BUFFERING
            player.playbackState == Player.STATE_ENDED -> PlaybackStatus.ENDED
            else -> PlaybackStatus.READY
        }
        mutable.value = PlaybackState(
            status = status,
            playing = player.isPlaying,
            positionMs = player.currentPosition.coerceAtLeast(0),
            durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0 },
            bufferedMs = player.bufferedPosition.coerceAtLeast(0),
            audioTracks = audio,
            subtitleTracks = text,
            video = format?.let {
                VideoInfo(
                    width = it.width.takeIf { w -> w != Format.NO_VALUE },
                    height = it.height.takeIf { h -> h != Format.NO_VALUE },
                    frameRate = it.frameRate.takeIf { r -> r != Format.NO_VALUE.toFloat() && r > 0 },
                    codec = it.codecs ?: it.sampleMimeType,
                    hdr = hdrOf(it),
                    decoder = decoderName,
                    hardware = hardwareDecoder,
                    droppedFrames = droppedFrames,
                )
            },
            videoSupport = videoSupport,
            audioDelayMs = delays.audioUs / 1000,
            subtitleDelayMs = delays.subtitleUs / 1000,
            error = error ?: player.playerError?.let(::classify),
        )
    }

    private fun tracksOf(tracks: Tracks, type: Int, kind: TrackKind): List<TrackInfo> =
        tracks.groups.withIndex().filter { it.value.type == type }.flatMap { (groupIndex, group) ->
            (0 until group.length).map { index ->
                val format = group.getTrackFormat(index)
                TrackInfo(
                    id = "t:$groupIndex:$index",
                    kind = kind,
                    language = format.language?.takeIf { it != C.LANGUAGE_UNDETERMINED && it.isNotBlank() } ?: languageFromPid(format.id),
                    label = format.label,
                    codec = if (format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) format.codecs else format.sampleMimeType,
                    channels = format.channelCount.takeIf { it != Format.NO_VALUE },
                    forced = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                    default = format.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
                    selected = group.isTrackSelected(index),
                    support = support(group.getTrackSupport(index)),
                    passthrough = kind == TrackKind.AUDIO && outputCapabilities?.let { caps ->
                        runCatching { caps.isPassthroughPlaybackSupported(format, movieAttributes) }.getOrDefault(false)
                    } == true,
                    external = format.id?.contains("external:") == true,
                )
            }
        }

    /** Blu-ray TS formats are identified as "program/PID"; the playlist's stream table names the language. */
    private fun languageFromPid(id: String?): String? {
        val pid = id?.substringAfterLast('/')?.toIntOrNull() ?: return null
        return media?.streamLanguages?.get(pid)
    }

    private fun support(value: Int) = when (value) {
        C.FORMAT_HANDLED -> TrackSupport.SUPPORTED
        C.FORMAT_EXCEEDS_CAPABILITIES -> TrackSupport.EXCEEDS_CAPABILITIES
        else -> TrackSupport.UNSUPPORTED
    }

    private fun hdrOf(format: Format): HdrFormat? {
        if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || format.codecs?.startsWith("dvh") == true ||
            format.codecs?.startsWith("dav1") == true
        ) return HdrFormat.DOLBY_VISION
        return when (format.colorInfo?.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> HdrFormat.HDR10
            C.COLOR_TRANSFER_HLG -> HdrFormat.HLG
            else -> null
        }
    }

    private fun isHardware(name: String): Boolean? = runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.name == name }?.isHardwareAccelerated
    }.getOrNull()

    private fun classify(error: PlaybackException): PlaybackError {
        val code = error.errorCode
        val rendererMime = (error as? ExoPlaybackException)?.takeIf { it.type == ExoPlaybackException.TYPE_RENDERER }
            ?.rendererFormat?.sampleMimeType
        val kind = when {
            code in 2000..2999 && code in setOf(
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            ) -> PlaybackErrorKind.SOURCE
            code in 2000..2999 -> PlaybackErrorKind.NETWORK
            code in 3000..3999 -> PlaybackErrorKind.CONTAINER
            code in 4000..4999 && rendererMime != null && MimeTypes.isAudio(rendererMime) -> PlaybackErrorKind.AUDIO_UNSUPPORTED
            code in 4000..4999 && rendererMime != null && MimeTypes.isVideo(rendererMime) -> PlaybackErrorKind.VIDEO_UNSUPPORTED
            code in 4000..4999 -> PlaybackErrorKind.DECODER
            code in 5000..5999 -> PlaybackErrorKind.AUDIO_UNSUPPORTED
            code in 6000..6999 -> PlaybackErrorKind.PROTECTED
            else -> PlaybackErrorKind.UNKNOWN
        }
        return PlaybackError(kind, rendererMime ?: error.errorCodeName)
    }

    companion object {
        private const val TARGET_BUFFER_BYTES = 160 * 1024 * 1024

        /** The MVC decoder is part of this build for the device ABI. */
        val mvcAvailable: Boolean get() = MvcNative.available
    }
}
