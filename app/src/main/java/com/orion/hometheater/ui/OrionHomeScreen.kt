package com.orion.hometheater.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.orion.hometheater.launch.InstalledTvApp
import com.orion.hometheater.launch.LaunchMode
import com.orion.library.WorkKind

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun OrionHomeScreen(
    launchMode: LaunchMode,
    installedApps: List<InstalledTvApp>,
    errorMessage: Int?,
    onOpenApps: () -> Unit,
    onLaunchApp: (InstalledTvApp) -> Unit,
    onOpenSettings: () -> Unit,
    onChooseHome: () -> Unit,
    onOpenSystemHome: () -> Unit,
    onClearError: () -> Unit,
    sources: @Composable (() -> Unit) -> Unit,
    storage: @Composable (() -> Unit) -> Unit,
    metadata: @Composable (() -> Unit) -> Unit,
    library: @Composable (WorkKind, () -> Unit) -> Unit,
    watching: @Composable (() -> Unit) -> Unit,
    playbackSettings: @Composable (() -> Unit) -> Unit,
) {
    var showingLibrary by rememberSaveable { mutableStateOf<String?>(null) }
    WorkKind.entries.firstOrNull { it.name == showingLibrary }?.let { kind ->
        library(kind) { showingLibrary = null }
        return
    }
    var showingApps by rememberSaveable { mutableStateOf(false) }
    var showingSources by rememberSaveable { mutableStateOf(false) }
    var showingStorage by rememberSaveable { mutableStateOf(false) }
    var showingMetadata by rememberSaveable { mutableStateOf(false) }
    var showingWatching by rememberSaveable { mutableStateOf(false) }
    var showingPlayback by rememberSaveable { mutableStateOf(false) }
    if (showingWatching) {
        watching { showingWatching = false }
        return
    }
    if (showingPlayback) {
        playbackSettings { showingPlayback = false }
        return
    }
    if (showingMetadata) {
        metadata { showingMetadata = false }
        return
    }
    if (showingStorage) {
        storage { showingStorage = false }
        return
    }
    if (showingSources) {
        sources { showingSources = false }
        return
    }
    val backToHome = {
        onClearError()
        showingApps = false
    }
    BackHandler(enabled = showingApps, onBack = backToHome)

    Surface(modifier = Modifier.fillMaxSize()) {
        key(showingApps) {
            val initialFocus = remember { FocusRequester() }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 48.dp, vertical = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    val title = if (showingApps) R.string.installed_apps else R.string.app_name
                    Text(stringResource(title), style = MaterialTheme.typography.headlineMedium)
                }
                if (showingApps) {
                    item {
                        Button(onClick = backToHome, modifier = Modifier.focusRequester(initialFocus)) {
                            Text(stringResource(R.string.back))
                        }
                        LaunchedEffect(Unit) { initialFocus.requestFocus() }
                    }
                } else {
                    item {
                        val mode = when (launchMode) {
                            LaunchMode.LAUNCHER -> R.string.launch_mode_launcher
                            LaunchMode.APPLICATION -> R.string.launch_mode_application
                        }
                        Text(stringResource(mode))
                    }
                    item {
                        Button(
                            onClick = {
                                onOpenApps()
                                showingApps = true
                            },
                            modifier = Modifier.focusRequester(initialFocus),
                        ) {
                            Text(stringResource(R.string.installed_apps))
                        }
                        LaunchedEffect(Unit) { initialFocus.requestFocus() }
                    }
                }
                errorMessage?.let { message ->
                    item { Text(stringResource(message), color = MaterialTheme.colorScheme.error) }
                }
                if (showingApps) {
                    if (installedApps.isEmpty()) {
                        item { Text(stringResource(R.string.no_installed_apps)) }
                    }
                    items(installedApps, key = { it.component.flattenToString() }) { app ->
                        Button(onClick = { onLaunchApp(app) }) { Text(app.label) }
                    }
                } else {
                    item {
                        Button(onClick = {
                            onClearError()
                            showingWatching = true
                        }) { Text(stringResource(R.string.watching_title)) }
                    }
                    items(WorkKind.entries, key = { it.name }) { kind ->
                        Button(onClick = {
                            onClearError()
                            showingLibrary = kind.name
                        }) {
                            Text(stringResource(when (kind) {
                                WorkKind.FILM -> R.string.library_films
                                WorkKind.SERIES -> R.string.library_series
                                WorkKind.PERSONAL_VIDEO -> R.string.library_personal
                            }))
                        }
                    }
                    item {
                        Button(onClick = {
                            onClearError()
                            showingSources = true
                        }) { Text(stringResource(R.string.sources)) }
                    }
                    item {
                        Button(onClick = {
                            onClearError()
                            showingStorage = true
                        }) { Text(stringResource(R.string.storage_title)) }
                    }
                    item {
                        Button(onClick = {
                            onClearError()
                            showingPlayback = true
                        }) { Text(stringResource(R.string.settings_playback_title)) }
                    }
                    item {
                        Button(onClick = { showingMetadata = true }) {
                            Text(stringResource(R.string.metadata_title))
                        }
                    }
                    item {
                        Button(onClick = onOpenSettings) {
                            Text(stringResource(R.string.system_settings))
                        }
                    }
                    item {
                        Button(onClick = onChooseHome) {
                            Text(stringResource(R.string.choose_home_app))
                        }
                    }
                    if (launchMode == LaunchMode.LAUNCHER) {
                        item {
                            Button(onClick = onOpenSystemHome) {
                                Text(stringResource(R.string.open_system_home))
                            }
                        }
                    }
                }
            }
        }
    }
}
