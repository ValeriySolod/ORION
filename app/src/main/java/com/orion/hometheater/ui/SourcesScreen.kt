package com.orion.hometheater.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.orion.hometheater.R
import com.orion.hometheater.sources.DuplicateSourceException
import com.orion.hometheater.sources.LocalMediaSource
import com.orion.hometheater.sources.LocalSource
import com.orion.hometheater.sources.LocalSourceStore
import com.orion.hometheater.sources.SavedSource
import com.orion.hometheater.sources.SharedSourceStore
import com.orion.hometheater.sources.CentralStorage
import com.orion.hometheater.sources.SourceScans
import com.orion.network.AccessState
import com.orion.network.MediaAccessException
import com.orion.network.MediaEntry
import com.orion.network.MediaKind
import com.orion.network.MediaPath
import com.orion.network.MediaSource
import com.orion.network.NetworkMediaSources
import com.orion.network.NetworkProtocol
import com.orion.network.SmbCredentials
import com.orion.network.SourceSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

internal const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SourcesScreen(
    store: SharedSourceStore,
    network: NetworkMediaSources,
    localStore: LocalSourceStore,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scans = remember(context) { SourceScans.get(context) }
    val scanStatus by scans.status.collectAsState()
    fun hasPermission() = Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
    var permitted by remember { mutableStateOf(hasPermission()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permitted = hasPermission()
    }
    var sources by remember { mutableStateOf<List<SavedSource>?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    var draft by remember { mutableStateOf<SourceDraft?>(null) }
    var browser by remember { mutableStateOf<FolderBrowser?>(null) }
    var removing by remember { mutableStateOf<SavedSource?>(null) }
    var detail by remember { mutableStateOf<SavedSource?>(null) }
    var locals by remember { mutableStateOf<List<LocalSource>?>(null) }
    var localError by remember { mutableStateOf<Int?>(null) }
    var localDraft by rememberSaveable(stateSaver = LocalDraft.saver) { mutableStateOf<LocalDraft?>(null) }
    var localDetail by remember { mutableStateOf<LocalSource?>(null) }
    var localRemoving by remember { mutableStateOf(false) }
    var localBrowsing by remember { mutableStateOf(false) }
    var localSaving by remember { mutableStateOf(false) }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pickerOpen = false
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val tree = data?.data
            if (data != null && tree != null && tree.scheme == "content" &&
                tree.authority != null && DocumentsContract.isTreeUri(tree) &&
                data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0
            ) {
                localDraft?.apply {
                    this.tree = tree.toString()
                    persistGrant = data.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0
                }
                localError = null
            } else {
                localError = R.string.source_access_denied
            }
        }
    }

    fun updateLocal(action: suspend () -> List<LocalSource>, after: () -> Unit = {}) {
        if (localSaving) return
        localError = null
        localSaving = true
        scope.launch {
            try {
                locals = action()
                after()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: DuplicateSourceException) {
                localError = R.string.source_local_duplicate
            } catch (_: SecurityException) {
                localError = R.string.source_access_denied
            } catch (_: Exception) {
                localError = R.string.source_storage_error
            } finally {
                localSaving = false
            }
        }
    }

    fun update(action: suspend () -> List<SavedSource>, after: () -> Unit = {}) {
        if (saving) return
        error = null
        saving = true
        scope.launch {
            try {
                sources = action()
                after()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: DuplicateSourceException) {
                error = R.string.source_duplicate
            } catch (_: Exception) {
                error = R.string.source_storage_error
            } finally {
                saving = false
            }
        }
    }

    val sharedIndex by remember(context) { CentralStorage.get(context) }.index.collectAsState()
    LaunchedEffect(sharedIndex) {
        if (!saving) update(store::load)
    }
    LaunchedEffect(localStore) { updateLocal(localStore::load) }
    fun back() {
        if (saving || localSaving || pickerOpen) return
        error = null
        localError = null
        when {
            localBrowsing -> localBrowsing = false
            localRemoving -> localRemoving = false
            localDraft != null -> localDraft = null
            localDetail != null -> localDetail = null
            browser != null -> browser = null
            removing != null -> removing = null
            draft != null -> draft = null
            detail != null -> detail = null
            else -> onBack()
        }
    }
    BackHandler { back() }

    val currentLocal = localDetail
    val editor = localDraft
    when {
        localBrowsing && currentLocal != null -> {
            val media = remember(currentLocal, context) { LocalMediaSource(context.contentResolver, currentLocal.tree) }
            BrowseFolders(media, currentLocal.name, false, ::back, live = true) {}
        }
        localRemoving && currentLocal != null -> SourcePage(R.string.source_remove_title, ::back, localError) {
            item { Text(stringResource(R.string.source_remove_prompt, currentLocal.name)) }
            item {
                Button(enabled = !localSaving, onClick = {
                    updateLocal({ localStore.remove(currentLocal.id) }) {
                        scans.invalidate(currentLocal.id, removed = true)
                        localRemoving = false
                        localDetail = null
                    }
                }) { Text(stringResource(R.string.source_remove)) }
            }
        }
        editor != null -> key(editor) {
            EditLocalSource(editor, !localSaving && !pickerOpen, localError, ::back, onChoose = {
                localError = null
                try {
                    pickerOpen = true
                    picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
                } catch (_: ActivityNotFoundException) {
                    pickerOpen = false
                    localError = R.string.source_local_picker_unavailable
                } catch (_: SecurityException) {
                    pickerOpen = false
                    localError = R.string.source_access_denied
                }
            }, onSave = {
                val source = editor.source()
                if (source == null) {
                    localError = R.string.source_local_invalid
                } else {
                    updateLocal({ localStore.save(source, editor.persistGrant) }) {
                        if (localDetail != null) scans.invalidate(source.id, removed = false)
                        localDetail = source
                        localDraft = null
                    }
                }
            })
        }
        currentLocal != null -> key(currentLocal.id) {
            val media = remember(currentLocal, context) { LocalMediaSource(context.contentResolver, currentLocal.tree) }
            SourcePage(R.string.sources, ::back, localError) {
                item { Text(currentLocal.name, style = MaterialTheme.typography.titleLarge) }
                item { Text(stringResource(R.string.source_local_folder, folderLabel(currentLocal.tree))) }
                item { Text(currentLocal.kinds.sorted().map { stringResource(it.title()) }.joinToString(", ")) }
                item { SourceAvailability(media, permitted = true, live = true) }
                scanControls(scans, currentLocal.id, scanStatus[currentLocal.id], network = false)
                item {
                    Button(onClick = { localDraft = LocalDraft(currentLocal) }) {
                        Text(stringResource(R.string.source_edit))
                    }
                }
                item {
                    Button(onClick = { localBrowsing = true }) { Text(stringResource(R.string.source_browse)) }
                }
                item {
                    Button(onClick = { localRemoving = true }) { Text(stringResource(R.string.source_remove)) }
                }
            }
        }
        browser != null -> {
            val current = checkNotNull(browser)
            key(current) {
                val media = remember(current) { network.open(current.source.settings, current.source.credentials) }
                BrowseFolders(media, sourceLocation(current.source.settings), current.selecting, ::back) { chosen ->
                    draft?.folder = chosen
                    browser = null
                }
            }
        }
        removing != null -> {
            val source = checkNotNull(removing)
            SourcePage(R.string.source_remove_title, ::back, error) {
                item { Text(stringResource(R.string.source_remove_prompt, source.settings.name)) }
                item {
                    Button(enabled = !saving, onClick = {
                        update({ store.remove(source) }) {
                            scans.invalidate(source.settings.id, removed = true)
                            removing = null
                            detail = null
                        }
                    }) { Text(stringResource(R.string.source_remove)) }
                }
            }
        }
        draft != null -> {
            val editor = checkNotNull(draft)
            key(editor) {
                EditSource(editor, permitted, { permission.launch(LOCAL_NETWORK) }, network, ::back,
                    saving, error, onBrowse = { browser = FolderBrowser(it, true) },
                    onSave = { source ->
                        update({ store.save(source) }) {
                            if (detail != null) {
                                scans.invalidate(source.settings.id, removed = false)
                                detail = sources?.firstOrNull { it.settings.id == source.settings.id }
                            }
                            draft = null
                        }
                    },
                )
            }
        }
        detail != null -> {
            val source = checkNotNull(detail)
            SourcePage(R.string.sources, ::back, error) {
                item { Text(source.settings.name, style = MaterialTheme.typography.titleLarge) }
                item { Text(sourceLocation(source.settings)) }
                item {
                    Text(source.settings.kinds.sorted().map { stringResource(it.title()) }.joinToString(", "))
                }
                scanControls(scans, source.settings.id, scanStatus[source.settings.id], network = true) { action ->
                    if (hasPermission()) action() else permission.launch(LOCAL_NETWORK)
                }
                item {
                    Button(onClick = { draft = SourceDraft(source) }) {
                        Text(stringResource(R.string.source_edit))
                    }
                }
                item {
                    Button(onClick = {
                        if (permitted && hasPermission()) browser = FolderBrowser(source, false)
                        else permission.launch(LOCAL_NETWORK)
                    }) { Text(stringResource(R.string.source_browse)) }
                }
                item {
                    Button(onClick = { removing = source }) { Text(stringResource(R.string.source_remove)) }
                }
            }
        }
        else -> SourcePage(R.string.sources, ::back, error) {
            if (!permitted) item {
                Button(onClick = { permission.launch(LOCAL_NETWORK) }) {
                    Text(stringResource(R.string.source_allow_network))
                }
            }
            if (sources != null) item {
                Button(onClick = { draft = SourceDraft() }) { Text(stringResource(R.string.source_add)) }
            }
            if (locals != null) item {
                Button(onClick = { localDraft = LocalDraft() }) { Text(stringResource(R.string.source_add_local)) }
            }
            localError?.let { message -> item { Text(stringResource(message), color = MaterialTheme.colorScheme.error) } }
            if (locals == null && !localSaving && localError != null) item {
                Button(onClick = { updateLocal(localStore::load) }) { Text(stringResource(R.string.source_local_retry)) }
            }
            if (sources.isNullOrEmpty()) item {
                if (saving) Text(stringResource(R.string.source_loading))
                else if (sources != null && locals?.isEmpty() == true) Text(stringResource(R.string.source_empty))
                else if (sources == null) Button(onClick = { update(store::load) }) {
                    Text(stringResource(R.string.source_retry))
                }
            }
            items(sources.orEmpty(), key = { it.settings.id.toString() }) { source ->
                SourceRow(source, network, permitted) { detail = source }
            }
            items(locals.orEmpty(), key = { "local-${it.id}" }) { source ->
                val media = remember(source, context) { LocalMediaSource(context.contentResolver, source.tree) }
                Button(onClick = { localDetail = source }) { Text(source.name) }
                SourceAvailability(media, permitted = true, live = true)
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SourceRow(source: SavedSource, network: NetworkMediaSources, permitted: Boolean, open: () -> Unit) {
    val media = remember(source, network) { network.open(source.settings, source.credentials) }
    Button(onClick = open) { Text(source.settings.name) }
    SourceAvailability(media, permitted)
}

@Composable
private fun SourceAvailability(media: MediaSource, permitted: Boolean, live: Boolean = false) {
    var status by remember(media, permitted) { mutableStateOf<AccessState?>(null) }
    LaunchedEffect(media, permitted, live) {
        if (!permitted) return@LaunchedEffect
        while (true) {
            status = media.availability()
            delay(if (live) 3_000 else if (status == AccessState.AVAILABLE) 60_000 else 20_000)
        }
    }
    val label = if (!permitted) R.string.source_permission_required
        else if (live && status == AccessState.FOLDER_UNAVAILABLE) R.string.source_local_unavailable
        else status?.title() ?: if (live) R.string.source_local_checking else R.string.source_checking
    Text(stringResource(label), style = MaterialTheme.typography.bodySmall)
}

internal class SourceDraft(source: SavedSource? = null) {
    private val sharedRevision = source?.sharedRevision
    private val id = source?.settings?.id ?: UUID.randomUUID()
    var name by mutableStateOf(source?.settings?.name.orEmpty())
    var protocol by mutableStateOf(source?.settings?.protocol ?: NetworkProtocol.SMB)
    var host by mutableStateOf(source?.settings?.host.orEmpty())
    var share by mutableStateOf(source?.settings?.share.orEmpty())
    var folder by mutableStateOf(source?.settings?.folder ?: MediaPath())
    var user by mutableStateOf(source?.credentials?.user.orEmpty())
    var password by mutableStateOf(source?.credentials?.password.orEmpty())
    var domain by mutableStateOf(source?.credentials?.domain.orEmpty())
    var uid by mutableStateOf((source?.settings?.uid ?: 65534).toString())
    var gid by mutableStateOf((source?.settings?.gid ?: 65534).toString())
    var kinds by mutableStateOf(source?.settings?.kinds ?: MediaKind.entries.toSet())

    fun source(browse: Boolean = false): SavedSource {
        val smb = protocol == NetworkProtocol.SMB
        val server = host.trim().removeSurrounding("[", "]")
        val account = user.trim()
        require(!smb || account.isNotEmpty() || (password.isEmpty() && domain.isBlank()))
        return SavedSource(
            SourceSettings(id, if (browse) server else name.trim(), protocol, server, share.trim(),
                if (browse) MediaPath() else folder, if (browse) MediaKind.entries.toSet() else kinds,
                if (smb) 65534 else requireNotNull(uid.toIntOrNull()),
                if (smb) 65534 else requireNotNull(gid.toIntOrNull())),
            if (smb && account.isNotEmpty()) SmbCredentials(account, domain.trim(), password) else null,
            sharedRevision,
        )
    }
}

private class FolderBrowser(val source: SavedSource, val selecting: Boolean)

private class LocalDraft(source: LocalSource? = null, private val id: UUID = source?.id ?: UUID.randomUUID()) {
    var name by mutableStateOf(source?.name.orEmpty())
    var tree by mutableStateOf(source?.tree?.toString().orEmpty())
    var kinds by mutableStateOf(source?.kinds ?: MediaKind.entries.toSet())
    var persistGrant by mutableStateOf(false)

    fun source(): LocalSource? =
        if (name.isBlank() || tree.isBlank() || kinds.isEmpty()) null
        else LocalSource(id, name.trim(), Uri.parse(tree), kinds)

    companion object {
        val saver = listSaver<LocalDraft?, String>(
            save = { draft ->
                if (draft == null) emptyList()
                else listOf(draft.id.toString(), draft.name, draft.tree, draft.persistGrant.toString()) +
                    draft.kinds.map { it.name }
            },
            restore = { values ->
                LocalDraft(id = UUID.fromString(values[0])).apply {
                    name = values[1]
                    tree = values[2]
                    persistGrant = values[3].toBoolean()
                    kinds = values.drop(4).map { MediaKind.valueOf(it) }.toSet()
                }
            },
        )
    }
}

private fun folderLabel(tree: Uri): String = DocumentsContract.getTreeDocumentId(tree)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun EditLocalSource(
    draft: LocalDraft,
    enabled: Boolean,
    error: Int?,
    onBack: () -> Unit,
    onChoose: () -> Unit,
    onSave: () -> Unit,
) {
    SourcePage(R.string.source_local_setup, onBack, error) {
        item { SourceField(R.string.source_name, draft.name, enabled) { draft.name = it } }
        if (draft.tree.isNotEmpty()) item {
            Text(stringResource(R.string.source_local_folder, folderLabel(Uri.parse(draft.tree))))
        }
        item {
            Button(enabled = enabled, onClick = onChoose) { Text(stringResource(R.string.source_choose_folder)) }
        }
        items(MediaKind.entries) { kind ->
            val selected = kind in draft.kinds
            Button(enabled = enabled, onClick = {
                draft.kinds = if (selected) draft.kinds - kind else draft.kinds + kind
            }) {
                Text(stringResource(if (selected) R.string.source_kind_on else R.string.source_kind_off,
                    stringResource(kind.title())))
            }
        }
        item {
            Button(enabled = enabled, onClick = onSave) { Text(stringResource(R.string.source_save)) }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun EditSource(
    draft: SourceDraft,
    permitted: Boolean,
    requestPermission: () -> Unit,
    network: NetworkMediaSources,
    onBack: () -> Unit,
    saving: Boolean,
    storageError: Int?,
    onBrowse: (SavedSource) -> Unit,
    onSave: (SavedSource) -> Unit,
    storageStatus: Int? = null,
    onCreateStorage: ((SavedSource) -> Unit)? = null,
) {
    var error by remember { mutableStateOf<Int?>(null) }
    var status by remember { mutableStateOf<AccessState?>(null) }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun withSource(browse: Boolean = false, action: (SavedSource) -> Unit) {
        error = null
        status = null
        val source = try {
            draft.source(browse)
        } catch (_: IllegalArgumentException) {
            error = R.string.source_invalid
            return
        }
        action(source)
    }
    val enabled = !checking && !saving
    val smb = draft.protocol == NetworkProtocol.SMB
    val central = onCreateStorage != null
    SourcePage(if (central) R.string.storage_title else R.string.source_setup, onBack, storageError ?: error) {
        if (storageStatus != null) item { Text(stringResource(storageStatus)) }
        if (!permitted) item { Text(stringResource(R.string.source_permission_required)) }
        if (!central) item { SourceField(R.string.source_name, draft.name, enabled) { draft.name = it } }
        item {
            Button(enabled = enabled, onClick = {
                draft.protocol = if (smb) NetworkProtocol.NFS else NetworkProtocol.SMB
                draft.share = ""
                draft.folder = MediaPath()
                status = null
            }) {
                Text(stringResource(if (smb) R.string.source_protocol_smb else R.string.source_protocol_nfs))
            }
        }
        item { SourceField(R.string.source_host, draft.host, enabled) {
            draft.host = it
            draft.folder = MediaPath()
            status = null
        } }
        item { SourceField(if (smb) R.string.source_share else R.string.source_export, draft.share, enabled) {
            draft.share = it
            draft.folder = MediaPath()
            status = null
        } }
        if (smb) {
            item { SourceField(R.string.source_user, draft.user, enabled) { draft.user = it; status = null } }
            item { SourceField(R.string.source_domain, draft.domain, enabled) { draft.domain = it; status = null } }
            item { SourceField(R.string.source_password, draft.password, enabled, KeyboardType.Password) {
                draft.password = it
                status = null
            } }
        } else {
            item { SourceField(R.string.source_uid, draft.uid, enabled, KeyboardType.Number) {
                draft.uid = it
                status = null
            } }
            item { SourceField(R.string.source_gid, draft.gid, enabled, KeyboardType.Number) {
                draft.gid = it
                status = null
            } }
        }
        item {
            val path = (draft.folder.segments + if (central) listOf("ORION") else emptyList()).joinToString("/")
            Text(stringResource(R.string.source_folder, "/" + path))
        }
        item {
            Button(enabled = enabled, onClick = {
                if (permitted) withSource(browse = true, action = onBrowse) else requestPermission()
            }) { Text(stringResource(R.string.source_choose_folder)) }
        }
        if (!central) items(MediaKind.entries) { kind ->
            val selected = kind in draft.kinds
            Button(enabled = enabled, onClick = {
                draft.kinds = if (selected) draft.kinds - kind else draft.kinds + kind
            }) {
                Text(stringResource(if (selected) R.string.source_kind_on else R.string.source_kind_off,
                    stringResource(kind.title())))
            }
        }
        item {
            Button(enabled = enabled, onClick = {
                if (!permitted) requestPermission()
                else withSource { source ->
                    checking = true
                    scope.launch {
                        try {
                            status = network.open(source.settings, source.credentials).availability()
                        } finally {
                            checking = false
                        }
                    }
                }
            }) { Text(stringResource(R.string.source_check)) }
        }
        if (checking || status != null) item {
            Text(stringResource(status?.title() ?: R.string.source_checking))
        }
        item {
            Button(enabled = enabled, onClick = {
                if (central && !permitted) requestPermission() else withSource(action = onSave)
            }) {
                Text(stringResource(if (central) R.string.storage_attach else R.string.source_save))
            }
        }
        if (onCreateStorage != null) item {
            Button(enabled = enabled, onClick = {
                if (!permitted) requestPermission() else withSource(action = onCreateStorage)
            }) { Text(stringResource(R.string.storage_create)) }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun BrowseFolders(
    media: MediaSource,
    rootLabel: String,
    selecting: Boolean,
    onBack: () -> Unit,
    live: Boolean = false,
    onChoose: (MediaPath) -> Unit,
) {
    var folder by remember { mutableStateOf(MediaPath()) }
    var folderNames by remember { mutableStateOf(emptyList<String>()) }
    var entries by remember { mutableStateOf<List<MediaEntry>?>(null) }
    var failure by remember { mutableStateOf<AccessState?>(null) }
    var selectedFile by remember { mutableStateOf<MediaEntry?>(null) }
    var refresh by remember { mutableStateOf(0) }
    fun move(path: MediaPath, names: List<String>) {
        entries = null
        failure = null
        selectedFile = null
        folder = path
        folderNames = names
    }
    val back = {
        when {
            selectedFile != null -> selectedFile = null
            folder.segments.isNotEmpty() -> move(folder.parent(), folderNames.dropLast(1))
            else -> onBack()
        }
    }
    BackHandler(onBack = back)
    LaunchedEffect(media, folder, refresh) {
        while (true) {
            try {
                entries = media.list(folder)
                failure = null
            } catch (error: MediaAccessException) {
                entries = null
                failure = error.state
                if (live) selectedFile = null
                else if (error.state !in setOf(AccessState.NETWORK_UNAVAILABLE, AccessState.CONNECTION_FAILED,
                        AccessState.TIMEOUT)) break
            }
            if (!live && failure == null) break
            delay(if (live) 3_000 else 10_000)
        }
    }
    key(folder, selectedFile?.name) {
        val errorLabel = if (live && failure == AccessState.FOLDER_UNAVAILABLE) R.string.source_local_unavailable
            else failure?.title()
        SourcePage(R.string.source_browse, back, errorLabel) {
            val selected = selectedFile
            if (selected != null) {
                item { Text(selected.name) }
                selected.size?.let { size ->
                    item { Text(stringResource(R.string.source_file_size, size)) }
                }
                if (!live || selected.modifiedMillis != 0L) item {
                    Text(stringResource(R.string.source_file_modified,
                        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(selected.modifiedMillis))))
                }
            } else {
                item {
                    Text(if (folderNames.isEmpty()) rootLabel else rootLabel.trimEnd('/') + "/" +
                        folderNames.joinToString("/"))
                }
                if (selecting) item {
                    Button(enabled = entries != null, onClick = { onChoose(folder) }) {
                        Text(stringResource(R.string.source_use_folder))
                    }
                }
                if (entries == null && failure == null) item { Text(stringResource(R.string.source_loading)) }
                val visible = entries.orEmpty().filter { !selecting || it.directory }
                if (entries != null && visible.isEmpty()) item {
                    Text(stringResource(R.string.source_folder_empty))
                }
                item {
                    Button(onClick = { failure = null; entries = null; refresh++ }) {
                        Text(stringResource(R.string.source_refresh))
                    }
                }
                items(visible, key = { it.pathSegment }) { entry ->
                    Button(onClick = {
                        if (entry.directory) move(folder.child(entry.pathSegment), folderNames + entry.name)
                        else selectedFile = entry
                    }) {
                        Text(if (entry.directory) stringResource(R.string.source_subfolder, entry.name) else entry.name)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SourcePage(
    title: Int,
    back: () -> Unit,
    error: Int?,
    content: LazyListScope.() -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize()) {
        val focus = remember { FocusRequester() }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 48.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Text(stringResource(title), style = MaterialTheme.typography.headlineMedium) }
            item {
                Button(onClick = back, modifier = Modifier.focusRequester(focus)) {
                    Text(stringResource(R.string.back))
                }
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
            error?.let { item { Text(stringResource(it), color = MaterialTheme.colorScheme.error) } }
            content()
        }
    }
}

@OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)
@Composable
internal fun SourceField(
    title: Int,
    value: String,
    enabled: Boolean,
    type: KeyboardType = KeyboardType.Text,
    change: (String) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Text(stringResource(title))
    BasicTextField(
        value = value,
        onValueChange = change,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && (it.key == Key.DirectionCenter || it.key == Key.Enter)) {
                    keyboard?.show()
                    true
                } else false
            }
            .border(if (focused) 2.dp else 1.dp,
                if (focused) colors.primary else colors.onSurface.copy(alpha = 0.4f))
            .padding(12.dp),
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        singleLine = true,
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation()
            else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = type, imeAction = ImeAction.Next),
        keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Next) }),
        decorationBox = { field -> Box { field() } },
    )
}

private fun sourceLocation(s: SourceSettings): String {
    val root = if (s.protocol == NetworkProtocol.SMB) s.host + "/" + s.share else s.host + ":" + s.share
    return if (s.folder.segments.isEmpty()) root else root.trimEnd('/') + "/" + s.folder
}

private fun MediaKind.title() = when (this) {
    MediaKind.VIDEO -> R.string.source_video
    MediaKind.MUSIC -> R.string.source_music
    MediaKind.PHOTO -> R.string.source_photo
}

internal fun AccessState.title() = when (this) {
    AccessState.AVAILABLE -> R.string.source_available
    AccessState.NETWORK_UNAVAILABLE -> R.string.source_no_network
    AccessState.TIMEOUT -> R.string.source_timeout
    AccessState.ACCESS_DENIED -> R.string.source_access_denied
    AccessState.FOLDER_UNAVAILABLE -> R.string.source_folder_unavailable
    AccessState.CONNECTION_FAILED -> R.string.source_connection_failed
}
