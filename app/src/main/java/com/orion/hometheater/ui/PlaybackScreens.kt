package com.orion.hometheater.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.orion.hometheater.R
import com.orion.hometheater.playback.formatTime
import com.orion.hometheater.playback.hdrLabel
import com.orion.hometheater.playback.issueText
import com.orion.hometheater.playback.languageLabel
import com.orion.hometheater.playback.outputLabel
import com.orion.hometheater.playback.passthroughLabel
import com.orion.hometheater.sources.LibraryStore
import com.orion.hometheater.sources.PlaybackRecords
import com.orion.hometheater.sources.PlaybackSettings
import com.orion.hometheater.sources.SaveOutcome
import com.orion.library.LibraryView
import com.orion.library.PlaybackHandoffResult
import com.orion.library.PlaybackRequest
import com.orion.library.WatchStatus
import com.orion.playback.StereoOutput
import com.orion.playback.android.ExternalPlayer
import com.orion.playback.capability.Compatibility
import com.orion.playback.capability.DeviceProfile
import com.orion.playback.capability.Severity
import kotlinx.coroutines.launch

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Screen(onBack: () -> Unit, content: LazyListScope.(FocusRequester) -> Unit) {
    BackHandler(onBack = onBack)
    val focus = remember { FocusRequester() }
    Surface(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 48.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { content(focus) }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}

/** Shown when the user asks to choose, the default is "ask", or the pre-check found a blocking problem. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PlayerChoiceScreen(
    title: String,
    compatibility: Compatibility,
    players: List<ExternalPlayer>,
    onInternal: () -> Unit,
    onExternal: (ExternalPlayer) -> Unit,
    onCancel: () -> Unit,
) = Screen(onCancel) { focus ->
    item { Text(stringResource(R.string.choice_title), style = MaterialTheme.typography.headlineMedium) }
    item { Text(title, style = MaterialTheme.typography.titleMedium) }
    item {
        Button(onClick = onInternal, modifier = Modifier.focusRequester(focus)) {
            Text(stringResource(if (compatibility.playable) R.string.choice_internal else R.string.choice_internal_anyway))
        }
    }
    val warnings = compatibility.issues.filter { it.severity != Severity.INFO }
    if (warnings.isNotEmpty()) {
        item { Text(stringResource(R.string.choice_internal_notes), style = MaterialTheme.typography.titleSmall) }
        items(warnings) { Text("⚠ " + issueText(it)) }
    }
    if (players.isEmpty()) item { Text(stringResource(R.string.choice_no_external)) }
    items(players, key = { it.packageName + "/" + it.activity }) { player ->
        Button(onClick = { onExternal(player) }) { Text(stringResource(R.string.player_open_in, player.label)) }
    }
    item { Text(stringResource(R.string.choice_external_note), style = MaterialTheme.typography.bodySmall) }
    item { Button(onClick = onCancel) { Text(stringResource(R.string.back)) } }
}

private val languages = listOf("ukr", "eng", "deu", "fra", "spa", "ita", "pol", "jpn", "kor", "zho")

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PlaybackSettingsScreen(
    records: PlaybackRecords,
    players: List<ExternalPlayer>,
    profile: DeviceProfile?,
    onBack: () -> Unit,
) {
    var settings by remember { mutableStateOf(records.settings()) }
    var message by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun mark(label: String, active: Boolean) = if (active) "✓ $label" else label
    fun save(next: PlaybackSettings) {
        if (busy) return
        val previous = settings
        settings = next
        busy = true
        scope.launch {
            val outcome = records.saveSettings(next)
            if (outcome != SaveOutcome.SAVED) settings = previous
            message = when (outcome) {
                SaveOutcome.SAVED -> R.string.settings_saved
                SaveOutcome.NOT_WRITABLE -> R.string.settings_not_writable
                else -> R.string.settings_failed
            }
            busy = false
        }
    }
    Screen(onBack) { focus ->
        item {
            Button(onClick = onBack, modifier = Modifier.focusRequester(focus)) { Text(stringResource(R.string.back)) }
        }
        item { Text(stringResource(R.string.settings_playback_title), style = MaterialTheme.typography.headlineMedium) }
        if (!records.writable) item { Text(stringResource(R.string.settings_not_writable)) }
        message?.let { item { Text(stringResource(it)) } }

        item { Text(stringResource(R.string.settings_default_player), style = MaterialTheme.typography.titleLarge) }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(defaultPlayer = PlaybackSettings.INTERNAL)) }) {
                Text(mark(stringResource(R.string.settings_player_internal), settings.defaultPlayer == PlaybackSettings.INTERNAL))
            }
        }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(defaultPlayer = PlaybackSettings.ASK)) }) {
                Text(mark(stringResource(R.string.settings_player_ask), settings.defaultPlayer == PlaybackSettings.ASK))
            }
        }
        items(players, key = { it.packageName + "/" + it.activity }) { player ->
            Button(enabled = !busy, onClick = { save(settings.copy(defaultPlayer = player.packageName)) }) {
                Text(mark(player.label, settings.defaultPlayer == player.packageName))
            }
        }
        if (settings.defaultPlayer !in setOf(PlaybackSettings.INTERNAL, PlaybackSettings.ASK) &&
            players.none { it.packageName == settings.defaultPlayer }
        ) item { Text(stringResource(R.string.settings_player_missing)) }

        item { Text(stringResource(R.string.settings_video), style = MaterialTheme.typography.titleLarge) }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(frameRateMatching = !settings.frameRateMatching)) }) {
                Text(mark(stringResource(R.string.settings_afr), settings.frameRateMatching))
            }
        }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(resolutionMatching = !settings.resolutionMatching)) }) {
                Text(mark(stringResource(R.string.settings_resolution), settings.resolutionMatching))
            }
        }
        item { Text(stringResource(R.string.settings_afr_hint), style = MaterialTheme.typography.bodySmall) }
        item { Text(stringResource(R.string.settings_stereo), style = MaterialTheme.typography.titleMedium) }
        items(StereoOutput.entries, key = { "stereo-${it.name}" }) { output ->
            Button(enabled = !busy, onClick = { save(settings.copy(stereoOutput = output)) }) {
                Text(mark(stringResource(when (output) {
                    StereoOutput.MONO -> R.string.settings_stereo_mono
                    StereoOutput.SIDE_BY_SIDE -> R.string.settings_stereo_sbs
                    StereoOutput.TOP_BOTTOM -> R.string.settings_stereo_tab
                }), settings.stereoOutput == output))
            }
        }
        item { Text(stringResource(R.string.settings_stereo_hint), style = MaterialTheme.typography.bodySmall) }

        item { Text(stringResource(R.string.settings_audio), style = MaterialTheme.typography.titleLarge) }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(passthrough = !settings.passthrough)) }) {
                Text(mark(stringResource(R.string.settings_passthrough), settings.passthrough))
            }
        }
        item { Text(stringResource(R.string.settings_passthrough_hint), style = MaterialTheme.typography.bodySmall) }
        item { Text(stringResource(R.string.settings_audio_language), style = MaterialTheme.typography.titleMedium) }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(audioLanguage = null)) }) {
                Text(mark(stringResource(R.string.settings_language_system), settings.audioLanguage == null))
            }
        }
        items(languages, key = { "audio-$it" }) { code ->
            Button(enabled = !busy, onClick = { save(settings.copy(audioLanguage = code)) }) {
                Text(mark(languageLabel(code) ?: code, settings.audioLanguage == code))
            }
        }

        item { Text(stringResource(R.string.settings_subtitles), style = MaterialTheme.typography.titleLarge) }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(subtitlesEnabled = !settings.subtitlesEnabled)) }) {
                Text(mark(stringResource(R.string.settings_subtitles_enabled), settings.subtitlesEnabled))
            }
        }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(subtitleLanguage = null)) }) {
                Text(mark(stringResource(R.string.settings_language_any), settings.subtitleLanguage == null))
            }
        }
        items(languages, key = { "subtitle-$it" }) { code ->
            Button(enabled = !busy, onClick = { save(settings.copy(subtitleLanguage = code)) }) {
                Text(mark(languageLabel(code) ?: code, settings.subtitleLanguage == code))
            }
        }
        item {
            Button(enabled = !busy, onClick = { save(settings.copy(skipPrompts = !settings.skipPrompts)) }) {
                Text(mark(stringResource(R.string.settings_skip_prompts), settings.skipPrompts))
            }
        }

        item { Text(stringResource(R.string.settings_device), style = MaterialTheme.typography.titleLarge) }
        if (profile == null) item { Text(stringResource(R.string.settings_device_unknown)) }
        else deviceLines(profile)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
private fun LazyListScope.deviceLines(profile: DeviceProfile) {
    item { Text(stringResource(R.string.settings_device_decoders), style = MaterialTheme.typography.titleMedium) }
    items(profile.video.groupBy { it.codec }.toList(), key = { "codec-" + it.first.name }) { (codec, decoders) ->
        val hardware = decoders.filter { it.hardware }
        val best = (hardware.ifEmpty { decoders }).maxByOrNull { (it.maxWidth ?: 0) * (it.maxHeight ?: 0) }
        val hdr = decoders.flatMap { it.hdr }.toSet().joinToString(", ") { hdrLabel(it) }
        val dv = decoders.flatMap { it.dolbyVisionProfiles }.toSortedSet().joinToString(", ") { "P$it" }
        Text(listOfNotNull(
            codec.name,
            stringResource(if (hardware.isNotEmpty()) R.string.player_info_hardware else R.string.player_info_software),
            best?.let { if (it.maxWidth != null && it.maxHeight != null) "≤ ${it.maxWidth}×${it.maxHeight}" else null },
            hdr.ifEmpty { null },
            dv.ifEmpty { null }?.let { "Dolby Vision $it" },
        ).joinToString(" · "))
    }
    item { Text(stringResource(R.string.player_info_display), style = MaterialTheme.typography.titleMedium) }
    item {
        val sizes = profile.display.modes.groupBy { it.width to it.height }.toList().sortedByDescending { it.first.first * it.first.second }
        Text(sizes.joinToString("\n") { (size, modes) ->
            "${size.first}×${size.second}: " + modes.map { "%.3f".format(it.refreshRate) }.distinct().joinToString(", ") + " Hz"
        }.ifEmpty { "—" })
    }
    item {
        Text(stringResource(R.string.settings_device_hdr,
            profile.display.hdr.joinToString(", ") { hdrLabel(it) }.ifEmpty { stringResource(R.string.player_info_no_hdr) }))
    }
    item { Text(stringResource(R.string.player_info_output), style = MaterialTheme.typography.titleMedium) }
    item { Text(profile.audio.devices.map { outputLabel(it) }.joinToString(", ").ifEmpty { "—" }) }
    item {
        Text(stringResource(R.string.player_info_passthrough,
            profile.audio.passthrough.joinToString(", ") { passthroughLabel(it) }.ifEmpty { "—" }))
    }
    item { Text(stringResource(R.string.settings_device_channels, profile.audio.maxPcmChannels)) }
    item { Text(stringResource(R.string.settings_device_audio_decoders, profile.audio.decoders.joinToString(", ") { it.name })) }
    item { Text(stringResource(if (profile.tunneling) R.string.settings_device_tunneling else R.string.settings_device_no_tunneling)) }
}

internal data class WatchItem(val unitId: String, val title: String, val subtitle: String?, val request: PlaybackRequest?)

/** Started units (continue watching) and recently played units from the shared NAS history. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun WatchingScreen(store: LibraryStore, records: PlaybackRecords, onBack: () -> Unit) {
    val view by store.view.collectAsState()
    val index by store.central.index.collectAsState()
    var message by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val started = remember(view) {
        view.library.works.flatMap { work -> view.library.units(work) }
            .mapNotNull { unit -> view.resume(unit)?.let { unit to it } }
            .sortedByDescending { it.second.at }
            .mapNotNull { (unit, position) -> watchingItem(view, unit, position.versionId, position.positionMs, position.durationMs) }
    }
    val history = remember(view, index) {
        records.history(index).mapNotNull { entry -> view.resolveUnit(entry.reference)?.let { it to entry } }
            .distinctBy { it.first }.take(50)
            .mapNotNull { (unit, entry) ->
                watchingItem(view, unit, null, view.resume(unit)?.positionMs, null)?.copy(
                    subtitle = listOfNotNull(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.at)),
                        if (view.status(unit) == WatchStatus.WATCHED) "✓" else null).joinToString(" · "),
                )
            }
    }
    fun play(item: WatchItem) {
        val request = item.request ?: return
        scope.launch {
            message = when (store.handoff.hand(request)) {
                PlaybackHandoffResult.STARTED -> null
                PlaybackHandoffResult.PLAYER_NOT_AVAILABLE -> R.string.watching_player_unavailable
                PlaybackHandoffResult.SOURCE_NOT_AVAILABLE -> R.string.library_source_elsewhere_short
            }
        }
    }
    Screen(onBack) { focus ->
        item { Button(onClick = onBack, modifier = Modifier.focusRequester(focus)) { Text(stringResource(R.string.back)) } }
        item { Text(stringResource(R.string.watching_title), style = MaterialTheme.typography.headlineMedium) }
        message?.let { item { Text(stringResource(it)) } }
        item { Text(stringResource(R.string.watching_continue), style = MaterialTheme.typography.titleLarge) }
        if (started.isEmpty()) item { Text(stringResource(R.string.watching_none)) }
        items(started, key = { "c-" + it.unitId }) { entry ->
            Button(enabled = entry.request != null, onClick = { play(entry) }) {
                Text(listOfNotNull(entry.title, entry.subtitle).joinToString(" · "))
            }
        }
        item { Text(stringResource(R.string.watching_history), style = MaterialTheme.typography.titleLarge) }
        if (history.isEmpty()) item { Text(stringResource(R.string.watching_no_history)) }
        items(history, key = { "h-" + it.unitId }) { entry ->
            Button(enabled = entry.request != null, onClick = { play(entry) }) {
                Text(listOfNotNull(entry.title, entry.subtitle).joinToString(" · "))
            }
        }
    }
}

internal fun watchingItem(view: LibraryView, unitId: String, versionId: String?, positionMs: Long?, durationMs: Long?): WatchItem? {
    val library = view.library
    val episode = library.episodes[unitId]
    val work = episode?.let { library.byId[it.seriesId] } ?: library.byId[unitId] ?: return null
    val title = if (episode == null) work.details.title else listOfNotNull(
        work.details.title,
        if (episode.season != null && episode.number != null) "S%02dE%02d".format(episode.season, episode.number) else null,
        episode.title,
    ).joinToString(" · ")
    val versions = library.versionsOfUnit(unitId)
    val version = versions.firstOrNull { it.id == versionId } ?: versions.firstOrNull()
    val resume = view.resume(unitId)?.takeIf { it.versionId == null || it.versionId == version?.id }?.positionMs
    val request = version?.let {
        PlaybackRequest(work.id, unitId, it.id, it.primary, title, it.edition, it.technical, resume)
    }
    val progress = positionMs?.let { position ->
        formatTime(position) + (durationMs?.let { " / " + formatTime(it) } ?: "")
    }
    return WatchItem(unitId, title, progress, request)
}
