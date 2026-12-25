package com.orion.hometheater

import android.os.Bundle
import android.net.ConnectivityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import com.orion.hometheater.launch.AndroidTvLauncher
import com.orion.hometheater.launch.InstalledTvApp
import com.orion.hometheater.launch.LaunchMode
import com.orion.hometheater.launch.currentLaunchMode
import com.orion.hometheater.playback.PlaybackCoordinator
import com.orion.hometheater.playback.PlaybackSession
import com.orion.hometheater.playback.PlaybackSessions
import com.orion.hometheater.playback.PlayerActivity
import com.orion.hometheater.sources.CentralStorage
import com.orion.hometheater.sources.MetadataLibrary
import com.orion.hometheater.sources.LibraryStore
import com.orion.hometheater.sources.PlaybackSettings
import com.orion.hometheater.ui.LibraryScreen
import com.orion.hometheater.sources.scheduleMetadataMaintenance
import com.orion.hometheater.ui.MetadataScreen
import com.orion.hometheater.ui.CentralStorageScreen
import com.orion.hometheater.ui.PlaybackSettingsScreen
import com.orion.hometheater.ui.PlayerChoiceScreen
import com.orion.hometheater.ui.WatchingScreen
import com.orion.hometheater.sources.SharedSourceStore
import com.orion.hometheater.sources.LocalSourceStore
import com.orion.library.PlaybackHandoff
import com.orion.library.PlaybackHandoffResult
import com.orion.library.PlaybackRequest
import com.orion.network.NetworkMediaSources
import com.orion.playback.android.DeviceCapabilityProbe
import com.orion.playback.android.ExternalPlayer
import com.orion.playback.android.ExternalPlayers
import com.orion.playback.capability.DeviceProfile
import com.orion.hometheater.ui.SourcesScreen
import com.orion.hometheater.ui.OrionHomeScreen
import com.orion.hometheater.ui.theme.ORIONHomeTheaterTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {
    private val sourceStore by lazy { SharedSourceStore(applicationContext) }
    private val localSourceStore by lazy { LocalSourceStore(applicationContext) }
    private val networkSources by lazy {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        NetworkMediaSources { connectivity.activeNetwork != null }
    }
    private val launcher by lazy { AndroidTvLauncher(this) }
    private val coordinator by lazy { PlaybackCoordinator.get(applicationContext) }
    private val libraryStore by lazy { LibraryStore.get(applicationContext) }
    private var launchMode by mutableStateOf(LaunchMode.APPLICATION)
    private var installedApps by mutableStateOf(emptyList<InstalledTvApp>())
    private var errorMessage by mutableStateOf<Int?>(null)
    private var choice by mutableStateOf<PlaybackSession?>(null)
    private var players by mutableStateOf(emptyList<ExternalPlayer>())
    private var deviceProfile by mutableStateOf<DeviceProfile?>(null)
    private var pendingExternal: Pair<PlaybackSession, ExternalPlayer>? = null

    private val externalLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val (session, player) = pendingExternal ?: return@registerForActivityResult
        pendingExternal = null
        lifecycleScope.launch {
            coordinator.recordExternal(session, player, ExternalPlayers.result(result.resultCode, result.data))
            PlaybackSessions.finish(session.id)
        }
    }

    /** Starts the default player, or asks when requested, configured, or when the pre-check found a blocking issue. */
    private val playback = object : PlaybackHandoff {
        override suspend fun hand(request: PlaybackRequest): PlaybackHandoffResult {
            val session = coordinator.createSession(request, display) ?: return PlaybackHandoffResult.SOURCE_NOT_AVAILABLE
            val available = withContext(Dispatchers.IO) { ExternalPlayers.installed(this@MainActivity) }
            players = available
            val default = session.settings.defaultPlayer
            val external = available.firstOrNull { it.packageName == default }
            when {
                request.choosePlayer || default == PlaybackSettings.ASK || !session.precheck.playable -> choice = session
                external != null -> startExternal(session, external)
                else -> startInternal(session)
            }
            return PlaybackHandoffResult.STARTED
        }
    }

    private fun startInternal(session: PlaybackSession) {
        startActivity(PlayerActivity.intent(this, session))
    }

    private fun startExternal(session: PlaybackSession, player: ExternalPlayer) {
        lifecycleScope.launch {
            val target = coordinator.externalTarget(session)
            if (target == null) {
                errorMessage = R.string.player_external_unavailable
                PlaybackSessions.finish(session.id)
                return@launch
            }
            pendingExternal = session to player
            try {
                externalLauncher.launch(ExternalPlayers.intent(this@MainActivity, player, target.first, target.second,
                    session.request.title, session.request.resumeFromMs))
            } catch (_: Exception) {
                pendingExternal = null
                PlaybackSessions.finish(session.id)
                errorMessage = R.string.player_external_failed
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val metadataLibrary = MetadataLibrary.get(applicationContext)
        scheduleMetadataMaintenance(applicationContext)
        setContent {
            ORIONHomeTheaterTheme {
                val central = androidx.compose.runtime.remember { CentralStorage.get(applicationContext) }
                val pending = choice
                if (pending != null) androidx.compose.ui.window.Dialog(
                    onDismissRequest = { cancelChoice(pending) },
                    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
                ) {
                    PlayerChoiceScreen(
                        title = pending.request.title,
                        compatibility = pending.precheck,
                        players = players,
                        onInternal = {
                            choice = null
                            startInternal(pending)
                        },
                        onExternal = { player ->
                            choice = null
                            startExternal(pending, player)
                        },
                        onCancel = { cancelChoice(pending) },
                    )
                }
                OrionHomeScreen(
                    store = libraryStore,
                    launchMode = launchMode,
                    installedApps = installedApps,
                    errorMessage = errorMessage,
                    onOpenApps = ::refreshApps,
                    onLaunchApp = { app ->
                        showResult(launcher.openApp(app), R.string.app_launch_unavailable)
                    },
                    onOpenSettings = {
                        showResult(launcher.openSettings(), R.string.settings_unavailable)
                    },
                    onChooseHome = {
                        showResult(launcher.openHomeSettings(), R.string.home_settings_unavailable)
                    },
                    onOpenSystemHome = {
                        showResult(launcher.openSystemHome(), R.string.system_home_unavailable)
                    },
                    onClearError = { errorMessage = null },
                    sources = { back -> SourcesScreen(sourceStore, networkSources, localSourceStore, back) },
                    storage = { back -> CentralStorageScreen(central, networkSources, back) },
                    metadata = { back -> MetadataScreen(metadataLibrary, back) },
                    library = { kind, workId, showNew, back -> LibraryScreen(libraryStore, kind, back, workId, showNew) },
                    watching = { back -> WatchingScreen(libraryStore, coordinator.records, back) },
                    playbackSettings = { back ->
                        androidx.compose.runtime.LaunchedEffect(Unit) { refreshPlaybackInfo() }
                        PlaybackSettingsScreen(coordinator.records, players, deviceProfile, back)
                    },
                )
            }
        }
    }

    private fun cancelChoice(session: PlaybackSession) {
        if (choice !== session) return
        choice = null
        PlaybackSessions.finish(session.id)
    }

    private fun refreshPlaybackInfo() {
        val display = display
        lifecycleScope.launch {
            val (profile, installed) = withContext(Dispatchers.IO) {
                DeviceCapabilityProbe.probe(applicationContext, display) to ExternalPlayers.installed(this@MainActivity)
            }
            deviceProfile = profile
            players = installed
        }
    }

    override fun onResume() {
        super.onResume()
        libraryStore.launcher = playback
        launchMode = currentLaunchMode()
        installedApps = launcher.installedApps()
    }

    override fun onPause() {
        if (libraryStore.launcher === playback) libraryStore.launcher = null
        super.onPause()
    }

    private fun refreshApps() {
        errorMessage = null
        installedApps = launcher.installedApps()
    }

    private fun showResult(opened: Boolean, unavailableMessage: Int) {
        errorMessage = if (opened) null else unavailableMessage
    }
}
