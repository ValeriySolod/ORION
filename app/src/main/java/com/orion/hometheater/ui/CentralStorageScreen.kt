package com.orion.hometheater.ui

import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.orion.hometheater.R
import com.orion.hometheater.sources.CentralStorage
import com.orion.hometheater.sources.SavedSource
import com.orion.hometheater.sources.StorageStatus
import com.orion.network.NetworkMediaSources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CentralStorageScreen(central: CentralStorage, network: NetworkMediaSources, onBack: () -> Unit) {
    val context = LocalContext.current
    val connection by central.connection.collectAsState()
    val status by central.status.collectAsState()
    val draft = remember(connection) { SourceDraft(connection).apply { name = "ORION" } }
    var browser by remember { mutableStateOf<SavedSource?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    var granted by remember { mutableStateOf(context.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    val permitted = Build.VERSION.SDK_INT < 37 || granted

    fun back() {
        if (saving) return
        if (browser != null) browser = null else onBack()
    }

    fun configure(source: SavedSource, create: Boolean) {
        if (saving) return
        saving = true
        error = null
        scope.launch {
            try {
                central.configure(source, create)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = if (create) R.string.storage_create_failed else R.string.storage_attach_failed
            } finally {
                saving = false
            }
        }
    }

    BackHandler { back() }
    val browsing = browser
    if (browsing != null) {
        val media = remember(browsing) { network.open(browsing.settings, browsing.credentials) }
        BrowseFolders(media, browsing.settings.host, true, ::back) {
            draft.folder = it
            browser = null
        }
    } else key(draft) {
        EditSource(
            draft, permitted, { permission.launch(LOCAL_NETWORK) }, network, ::back, saving, error,
            onBrowse = { browser = it },
            onSave = { configure(it, false) },
            storageStatus = when (if (saving) StorageStatus.CONNECTING else status) {
                StorageStatus.UNCONFIGURED -> R.string.storage_unconfigured
                StorageStatus.CONNECTING -> R.string.storage_connecting
                StorageStatus.READ_WRITE -> R.string.storage_read_write
                StorageStatus.READ_ONLY -> R.string.storage_read_only
                StorageStatus.UNAVAILABLE -> R.string.storage_unavailable
            },
            onCreateStorage = { configure(it, true) },
        )
    }
}
