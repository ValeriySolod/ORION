package com.orion.hometheater.playback

import android.content.Context
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.orion.hometheater.R
import com.orion.playback.PlaybackStatus
import com.orion.playback.PreparedMedia
import com.orion.playback.SkipKind
import com.orion.playback.SkipMarks
import com.orion.playback.SkipSegment
import com.orion.playback.SkipSegments
import com.orion.playback.TrackSupport
import com.orion.playback.android.ExternalPlayer
import com.orion.playback.capability.Compatibility
import com.orion.playback.capability.DeviceProfile
import com.orion.playback.capability.Severity
import com.orion.playback.media3.Media3PlaybackEngine
import kotlinx.coroutines.delay

private enum class Panel { NONE, AUDIO, SUBTITLES, CHAPTERS, SYNC, TITLES, MARKS, INFO, EXTERNAL }

private val Scrim = Color(0xD0000000)

@UnstableApi
@Composable
internal fun PlayerScreen(
    engine: Media3PlaybackEngine,
    title: String,
    phase: PlayerPhase,
    prepared: PreparedMedia?,
    compatibility: Compatibility,
    profile: DeviceProfile,
    marks: SkipMarks?,
    notice: Int?,
    discMenu: Boolean,
    externalPlayers: List<ExternalPlayer>,
    surface: (Context) -> View,
    actions: PlayerActions,
    skipPrompts: Boolean = true,
) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = surface, modifier = Modifier.fillMaxSize())
        when (phase) {
            PlayerPhase.Preparing -> {
                BackHandler { actions.exit() }
                Message(stringResource(R.string.player_preparing, title))
            }
            is PlayerPhase.ResumePrompt -> Choice(
                heading = stringResource(R.string.player_resume_title, formatTime(phase.positionMs)),
                lines = emptyList(),
                options = listOf(
                    stringResource(R.string.player_resume_continue) to { actions.resume(true) },
                    stringResource(R.string.player_resume_start) to { actions.resume(false) },
                    stringResource(R.string.back) to { actions.exit() },
                ),
                onBack = actions::exit,
            )
            PlayerPhase.Incompatible -> Choice(
                heading = stringResource(R.string.player_incompatible),
                lines = compatibility.issues.sortedByDescending { it.severity }.map { issueText(it) },
                options = buildList {
                    add(stringResource(R.string.player_play_anyway) to { actions.playAnyway() })
                    externalPlayers.forEach { player -> add(stringResource(R.string.player_open_in, player.label) to { actions.external(player) }) }
                    add(stringResource(R.string.back) to { actions.exit() })
                },
                onBack = actions::exit,
            )
            is PlayerPhase.Failed -> Choice(
                heading = errorText(phase.kind),
                lines = emptyList(),
                options = buildList {
                    add(stringResource(R.string.player_retry) to { actions.retry() })
                    externalPlayers.forEach { player -> add(stringResource(R.string.player_open_in, player.label) to { actions.external(player) }) }
                    add(stringResource(R.string.back) to { actions.exit() })
                },
                onBack = actions::exit,
            )
            PlayerPhase.Playing -> if (discMenu) {
                BackHandler(onBack = actions::closeDiscMenu)
            } else {
                Playing(engine, title, prepared, compatibility, profile, marks, externalPlayers, actions, skipPrompts)
            }
        }
        notice?.let { text ->
            LaunchedEffect(text) {
                delay(6_000)
                actions.dismissNotice()
            }
            Text(stringResource(text), modifier = Modifier.align(Alignment.TopCenter).padding(24.dp).background(Scrim).padding(16.dp))
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Message(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.background(Scrim).padding(24.dp))
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Choice(heading: String, lines: List<String>, options: List<Pair<String, () -> Unit>>, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val focus = remember { FocusRequester() }
    LazyColumn(
        modifier = Modifier.fillMaxSize().background(Scrim),
        contentPadding = PaddingValues(horizontal = 96.dp, vertical = 48.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text(heading, style = MaterialTheme.typography.headlineSmall) }
        items(lines) { Text(it) }
        itemsIndexed(options) { index, (label, action) ->
            Button(onClick = action, modifier = if (index == 0) Modifier.focusRequester(focus) else Modifier) { Text(label) }
        }
    }
    LaunchedEffect(heading) { runCatching { focus.requestFocus() } }
}

@UnstableApi
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun androidx.compose.foundation.layout.BoxScope.Playing(
    engine: Media3PlaybackEngine,
    title: String,
    prepared: PreparedMedia?,
    compatibility: Compatibility,
    profile: DeviceProfile,
    marks: SkipMarks?,
    externalPlayers: List<ExternalPlayer>,
    actions: PlayerActions,
    skipPrompts: Boolean,
) {
    val state by engine.state.collectAsState()
    var controls by remember { mutableStateOf(true) }
    var panel by remember { mutableStateOf(Panel.NONE) }
    var interaction by remember { mutableStateOf(0L) }
    val chapters = prepared?.chapters.orEmpty()
    val segments = remember(prepared, marks, state.durationMs) { SkipSegments.resolve(chapters, marks, state.durationMs) }
    val active = if (skipPrompts) SkipSegments.active(segments, state.positionMs) else null
    val keyFocus = remember { FocusRequester() }

    LaunchedEffect(controls, panel, interaction, state.playing) {
        if (controls && panel == Panel.NONE && state.playing) {
            delay(6_000)
            controls = false
        }
    }
    LaunchedEffect(controls, panel) {
        if (!controls && panel == Panel.NONE) runCatching { keyFocus.requestFocus() }
    }
    BackHandler {
        when {
            panel != Panel.NONE -> panel = Panel.NONE
            controls -> controls = false
            else -> actions.exit()
        }
    }

    Box(
        Modifier.fillMaxSize().focusRequester(keyFocus).focusable().onKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
            when (event.key) {
                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                    if (active != null) actions.skip(active) else {
                        actions.togglePlay()
                        controls = true
                    }
                    true
                }
                Key.DirectionLeft -> { actions.seekBy(-10_000); true }
                Key.DirectionRight -> { actions.seekBy(30_000); true }
                Key.DirectionUp, Key.DirectionDown, Key.Menu, Key.Info -> { controls = true; true }
                else -> false
            }
        },
    )

    if (state.status == PlaybackStatus.BUFFERING || (state.status == PlaybackStatus.PREPARING && state.error == null)) {
        Text(stringResource(R.string.player_buffering), modifier = Modifier.align(Alignment.TopEnd).padding(32.dp))
    }

    val error = state.error
    if (error != null && state.status == PlaybackStatus.FAILED) {
        Choice(
            heading = errorText(error.kind),
            lines = listOfNotNull(error.detail),
            options = buildList {
                add(stringResource(R.string.player_retry) to { actions.retry() })
                externalPlayers.forEach { player -> add(stringResource(R.string.player_open_in, player.label) to { actions.external(player) }) }
                add(stringResource(R.string.back) to { actions.exit() })
            },
            onBack = actions::exit,
        )
        return
    }

    if (active != null && !controls) {
        Column(Modifier.align(Alignment.BottomEnd).padding(48.dp).background(Scrim).padding(16.dp)) {
            Text(stringResource(if (active.kind == SkipKind.INTRO) R.string.player_skip_intro else R.string.player_skip_credits),
                style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.player_skip_hint), style = MaterialTheme.typography.bodySmall)
        }
    }

    if (controls && panel == Panel.NONE) {
        val playFocus = remember { FocusRequester() }
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Scrim)
                .onPreviewKeyEvent { interaction = System.nanoTime(); false }
                .padding(horizontal = 48.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            chapters.lastOrNull { it.startMs <= state.positionMs }?.let { chapter ->
                val number = chapters.indexOf(chapter) + 1
                Text(listOfNotNull(stringResource(R.string.player_chapter_number, number), chapter.title).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium)
            }
            Progress(state.positionMs, state.bufferedMs, state.durationMs)
            Text(formatTime(state.positionMs) + (state.durationMs?.let { " / " + formatTime(it) } ?: ""))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (active != null) item {
                    Button(onClick = { actions.skip(active) }) {
                        Text(stringResource(if (active.kind == SkipKind.INTRO) R.string.player_skip_intro else R.string.player_skip_credits))
                    }
                }
                item {
                    Button(onClick = actions::togglePlay, modifier = Modifier.focusRequester(playFocus)) {
                        Text(stringResource(if (state.playing) R.string.player_pause else R.string.player_play))
                    }
                }
                item { Button(onClick = { actions.seekBy(-10_000) }) { Text(stringResource(R.string.player_back_10)) } }
                item { Button(onClick = { actions.seekBy(30_000) }) { Text(stringResource(R.string.player_forward_30)) } }
                if (chapters.isNotEmpty()) {
                    item { Button(onClick = { actions.chapter(false) }) { Text(stringResource(R.string.player_previous_chapter)) } }
                    item { Button(onClick = { actions.chapter(true) }) { Text(stringResource(R.string.player_next_chapter)) } }
                    item { Button(onClick = { panel = Panel.CHAPTERS }) { Text(stringResource(R.string.player_chapters)) } }
                }
                item { Button(onClick = { panel = Panel.AUDIO }) { Text(stringResource(R.string.player_audio)) } }
                item { Button(onClick = { panel = Panel.SUBTITLES }) { Text(stringResource(R.string.player_subtitles)) } }
                item { Button(onClick = { panel = Panel.SYNC }) { Text(stringResource(R.string.player_sync)) } }
                if (prepared?.menuLocation != null) item {
                    Button(onClick = actions::openDiscMenu) { Text(stringResource(R.string.player_disc_menu)) }
                }
                if ((prepared?.blurayTitles?.size ?: 0) > 1) item {
                    Button(onClick = { panel = Panel.TITLES }) { Text(stringResource(R.string.player_titles)) }
                }
                item { Button(onClick = { panel = Panel.MARKS }) { Text(stringResource(R.string.player_marks)) } }
                item { Button(onClick = { panel = Panel.INFO }) { Text(stringResource(R.string.player_info)) } }
                if (externalPlayers.isNotEmpty()) item {
                    Button(onClick = { panel = Panel.EXTERNAL }) { Text(stringResource(R.string.player_external)) }
                }
                item { Button(onClick = actions::exit) { Text(stringResource(R.string.player_exit)) } }
            }
            if (state.videoSupport != null && state.videoSupport != TrackSupport.SUPPORTED) {
                Text(stringResource(R.string.player_video_not_supported), color = MaterialTheme.colorScheme.error)
            }
        }
        LaunchedEffect(Unit) { runCatching { playFocus.requestFocus() } }
    }

    if (panel != Panel.NONE) {
        SidePanel(onKey = { interaction = System.nanoTime() }) { focus ->
            when (panel) {
                Panel.AUDIO -> {
                    item { Heading(stringResource(R.string.player_audio)) }
                    if (state.audioTracks.isEmpty()) item { Text(stringResource(R.string.player_no_tracks)) }
                    itemsIndexed(state.audioTracks) { index, track ->
                        PanelButton(trackLabel(track, index), if (index == 0) focus else null) { actions.selectAudio(track.id) }
                    }
                }
                Panel.SUBTITLES -> {
                    item { Heading(stringResource(R.string.player_subtitles)) }
                    item {
                        val off = state.subtitleTracks.none { it.selected }
                        PanelButton((if (off) "✓ " else "") + stringResource(R.string.player_subtitles_off), focus) { actions.selectSubtitle(null) }
                    }
                    itemsIndexed(state.subtitleTracks) { index, track ->
                        PanelButton(trackLabel(track, index), null) { actions.selectSubtitle(track.id) }
                    }
                }
                Panel.CHAPTERS -> {
                    item { Heading(stringResource(R.string.player_chapters)) }
                    itemsIndexed(chapters) { index, chapter ->
                        val label = listOfNotNull(stringResource(R.string.player_chapter_number, index + 1), chapter.title,
                            formatTime(chapter.startMs)).joinToString(" · ")
                        PanelButton(label, if (index == 0) focus else null) { actions.seekTo(chapter.startMs) }
                    }
                }
                Panel.SYNC -> {
                    item { Heading(stringResource(R.string.player_sync)) }
                    item { Text(stringResource(R.string.player_audio_delay, state.audioDelayMs)) }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { actions.audioDelay(state.audioDelayMs - 50) }, modifier = Modifier.focusRequester(focus)) { Text("−50") }
                            Button(onClick = { actions.audioDelay(state.audioDelayMs + 50) }) { Text("+50") }
                            Button(onClick = { actions.audioDelay(0) }) { Text(stringResource(R.string.player_reset)) }
                        }
                    }
                    item { Text(stringResource(R.string.player_subtitle_delay, state.subtitleDelayMs)) }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { actions.subtitleDelay(state.subtitleDelayMs - 100) }) { Text("−100") }
                            Button(onClick = { actions.subtitleDelay(state.subtitleDelayMs + 100) }) { Text("+100") }
                            Button(onClick = { actions.subtitleDelay(0) }) { Text(stringResource(R.string.player_reset)) }
                        }
                    }
                    item { Text(stringResource(R.string.player_sync_hint), style = MaterialTheme.typography.bodySmall) }
                }
                Panel.TITLES -> {
                    item { Heading(stringResource(R.string.player_titles)) }
                    val titles = prepared?.blurayTitles.orEmpty()
                    itemsIndexed(titles) { index, disc ->
                        val label = listOfNotNull(
                            (if (disc.playlist == prepared?.selectedPlaylist) "✓ " else "") + disc.playlist,
                            formatTime(disc.durationMs),
                            stringResource(R.string.player_title_chapters, disc.chapterCount),
                            if (disc.hasMvc) "3D MVC" else null,
                        ).joinToString(" · ")
                        PanelButton(label, if (index == 0) focus else null) { actions.title(disc.playlist) }
                    }
                }
                Panel.MARKS -> {
                    item { Heading(stringResource(R.string.player_marks)) }
                    item { Text(stringResource(R.string.player_marks_hint), style = MaterialTheme.typography.bodySmall) }
                    item {
                        Text(listOf(
                            stringResource(R.string.player_mark_intro_start) + ": " + (marks?.introStartMs?.let(::formatTime) ?: "—"),
                            stringResource(R.string.player_mark_intro_end) + ": " + (marks?.introEndMs?.let(::formatTime) ?: "—"),
                            stringResource(R.string.player_mark_credits) + ": " + (marks?.creditsStartMs?.let(::formatTime) ?: "—"),
                        ).joinToString("\n"))
                    }
                    item { PanelButton(stringResource(R.string.player_mark_intro_start), focus, actions::markIntroStart) }
                    item { PanelButton(stringResource(R.string.player_mark_intro_end), null, actions::markIntroEnd) }
                    item { PanelButton(stringResource(R.string.player_mark_credits), null, actions::markCreditsStart) }
                    item { PanelButton(stringResource(R.string.player_marks_clear), null, actions::clearMarks) }
                    if (segments.isNotEmpty()) item {
                        Text(segments.joinToString("\n") { segment ->
                            (if (segment.kind == SkipKind.INTRO) "⏭ " else "⏹ ") + formatTime(segment.startMs) +
                                (segment.endMs?.let { " – " + formatTime(it) } ?: "")
                        }, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Panel.INFO -> {
                    item { Heading(stringResource(R.string.player_info)) }
                    item { InfoLines(state, compatibility, profile, prepared, focus) }
                }
                Panel.EXTERNAL -> {
                    item { Heading(stringResource(R.string.player_external)) }
                    itemsIndexed(externalPlayers) { index, player ->
                        PanelButton(player.label, if (index == 0) focus else null) { actions.external(player) }
                    }
                    prepared?.clips.orEmpty().forEachIndexed { index, clip ->
                        val stream = clip.ssif ?: return@forEachIndexed
                        items(externalPlayers) { player ->
                            PanelButton(stringResource(R.string.player_stereo_external, stream.name, player.label), null) {
                                actions.externalSsif(player, index)
                            }
                        }
                    }
                    item { Text(stringResource(R.string.player_external_hint), style = MaterialTheme.typography.bodySmall) }
                }
                Panel.NONE -> Unit
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Progress(position: Long, buffered: Long, duration: Long?) {
    val total = duration?.takeIf { it > 0 } ?: return
    Box(Modifier.fillMaxWidth().height(6.dp).background(Color(0x55FFFFFF))) {
        Box(Modifier.fillMaxWidth((buffered.toFloat() / total).coerceIn(0f, 1f)).fillMaxHeight().background(Color(0x88FFFFFF)))
        Box(Modifier.fillMaxWidth((position.toFloat() / total).coerceIn(0f, 1f)).fillMaxHeight()
            .background(MaterialTheme.colorScheme.primary))
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleLarge)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PanelButton(label: String, focus: FocusRequester?, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = (focus?.let { Modifier.focusRequester(it) } ?: Modifier).fillMaxWidth()) {
        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun androidx.compose.foundation.layout.BoxScope.SidePanel(
    onKey: () -> Unit,
    content: androidx.compose.foundation.lazy.LazyListScope.(FocusRequester) -> Unit,
) {
    val focus = remember { FocusRequester() }
    Surface(modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(560.dp)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().onPreviewKeyEvent { onKey(); false },
            contentPadding = PaddingValues(32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) { content(focus) }
    }
    LaunchedEffect(Unit) {
        delay(50)
        runCatching { focus.requestFocus() }
    }
}

@UnstableApi
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun InfoLines(
    state: com.orion.playback.PlaybackState,
    compatibility: Compatibility,
    profile: DeviceProfile,
    prepared: PreparedMedia?,
    focus: FocusRequester,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.focusRequester(focus).focusable()) {
        val video = state.video
        if (video != null) {
            Text(stringResource(R.string.player_info_video), style = MaterialTheme.typography.titleMedium)
            Text(listOfNotNull(
                if (video.width != null && video.height != null) "${video.width}×${video.height}" else null,
                video.frameRate?.let { "%.3f fps".format(it) },
                video.codec,
                video.hdr?.let(::hdrLabel),
            ).joinToString(" · "))
            Text(stringResource(R.string.player_info_decoder, video.decoder ?: "—",
                stringResource(when (video.hardware) {
                    true -> R.string.player_info_hardware
                    false -> R.string.player_info_software
                    null -> R.string.player_info_unknown
                })))
            Text(stringResource(R.string.player_info_dropped, video.droppedFrames))
        }
        state.audioTracks.firstOrNull { it.selected }?.let { track ->
            Text(stringResource(R.string.player_info_audio), style = MaterialTheme.typography.titleMedium)
            Text(trackLabel(track, state.audioTracks.indexOf(track)))
        }
        prepared?.let { media ->
            Text(stringResource(R.string.player_info_container, media.container.name.replace('_', ' ')))
            media.selectedPlaylist?.let { Text(stringResource(R.string.player_info_playlist, it, media.clips.size)) }
        }
        Text(stringResource(R.string.player_info_display), style = MaterialTheme.typography.titleMedium)
        val mode = profile.display.modes.firstOrNull { it.id == profile.display.currentModeId }
        Text(listOfNotNull(
            mode?.let { "${it.width}×${it.height} @ %.3f Hz".format(it.refreshRate) },
            profile.display.hdr.joinToString(", ") { hdrLabel(it) }.ifEmpty { stringResource(R.string.player_info_no_hdr) },
        ).joinToString(" · "))
        Text(stringResource(R.string.player_info_output), style = MaterialTheme.typography.titleMedium)
        Text(profile.audio.devices.map { outputLabel(it) }.joinToString(", ").ifEmpty { "—" })
        Text(stringResource(R.string.player_info_passthrough,
            profile.audio.passthrough.joinToString(", ") { passthroughLabel(it) }.ifEmpty { "—" }))
        if (compatibility.issues.isNotEmpty()) {
            Text(stringResource(R.string.player_info_compatibility), style = MaterialTheme.typography.titleMedium)
            compatibility.issues.sortedByDescending { it.severity }.forEach { issue ->
                Text((if (issue.severity == Severity.INFO) "• " else "⚠ ") + issueText(issue))
            }
        }
    }
}
