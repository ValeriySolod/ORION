package com.orion.hometheater

import android.os.Bundle
import android.net.ConnectivityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.orion.hometheater.launch.AndroidTvLauncher
import com.orion.hometheater.launch.InstalledTvApp
import com.orion.hometheater.launch.LaunchMode
import com.orion.hometheater.launch.currentLaunchMode
import com.orion.hometheater.sources.CentralStorage
import com.orion.hometheater.sources.MetadataLibrary
import com.orion.hometheater.sources.LibraryStore
import com.orion.hometheater.ui.LibraryScreen
import com.orion.hometheater.sources.scheduleMetadataMaintenance
import com.orion.hometheater.ui.MetadataScreen
import com.orion.hometheater.ui.CentralStorageScreen
import com.orion.hometheater.sources.SharedSourceStore
import com.orion.hometheater.sources.LocalSourceStore
import com.orion.network.NetworkMediaSources
import com.orion.hometheater.ui.SourcesScreen
import com.orion.hometheater.ui.OrionHomeScreen
import com.orion.hometheater.ui.theme.ORIONHomeTheaterTheme

class MainActivity : ComponentActivity() {
    private val sourceStore by lazy { SharedSourceStore(applicationContext) }
    private val localSourceStore by lazy { LocalSourceStore(applicationContext) }
    private val networkSources by lazy {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        NetworkMediaSources { connectivity.activeNetwork != null }
    }
    private val launcher by lazy { AndroidTvLauncher(this) }
    private var launchMode by mutableStateOf(LaunchMode.APPLICATION)
    private var installedApps by mutableStateOf(emptyList<InstalledTvApp>())
    private var errorMessage by mutableStateOf<Int?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val metadataLibrary = MetadataLibrary.get(applicationContext)
        val libraryStore = LibraryStore.get(applicationContext)
        scheduleMetadataMaintenance(applicationContext)
        setContent {
            ORIONHomeTheaterTheme {
                val central = androidx.compose.runtime.remember { CentralStorage.get(applicationContext) }
                OrionHomeScreen(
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
                    library = { kind, back -> LibraryScreen(libraryStore, kind, back) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        launchMode = currentLaunchMode()
        installedApps = launcher.installedApps()
    }

    private fun refreshApps() {
        errorMessage = null
        installedApps = launcher.installedApps()
    }

    private fun showResult(opened: Boolean, unavailableMessage: Int) {
        errorMessage = if (opened) null else unavailableMessage
    }
}
