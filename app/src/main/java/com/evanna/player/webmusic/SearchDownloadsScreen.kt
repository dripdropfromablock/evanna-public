package com.evanna.player.webmusic

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.evanna.player.EvannaDesign
import com.evanna.player.ScreenBackHandler
import com.evanna.player.ScreenHeader
import com.evanna.player.PlayerIcons
import com.evanna.player.library.LocalLibrary
import com.evanna.player.library.isLocalTree
import com.evanna.player.playback.PlaybackService
import com.evanna.player.ui.AlertDialog
import com.evanna.player.ui.DropdownMenu
import com.evanna.player.ui.DropdownMenuItem
import com.evanna.player.ui.HorizontalDivider
import com.evanna.player.ui.Icon
import com.evanna.player.ui.IconButton
import com.evanna.player.ui.SingleChoiceSegmentedButtonRow
import com.evanna.player.ui.Surface
import com.evanna.player.ui.Text
import com.evanna.player.ui.TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val folderAccess = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
private fun destinationPrefs(context: Context) = context.getSharedPreferences("search-downloads", Context.MODE_PRIVATE)

internal fun hasSearchFolderAccess(context: Context, folder: Uri): Boolean =
    context.contentResolver.persistedUriPermissions.any {
        it.uri == folder && it.isReadPermission && it.isWritePermission
    }

internal fun searchMusicFolder(context: Context): Uri? =
    destinationPrefs(context).getString("music-folder", null)?.let(Uri::parse)?.takeIf { hasSearchFolderAccess(context, it) }

@Composable
internal fun rememberSearchFolderPicker(
    initialFolder: Uri? = null,
    setDefault: Boolean = true,
    onPicked: (Uri?) -> Unit,
): () -> Unit {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) {
            onPicked(null)
        } else scope.launch {
            val accepted = withContext(Dispatchers.IO) {
                runCatching {
                    if (!isLocalTree(app, uri)) throw WebImportError("Choose a local music folder on this device or SD card.")
                    app.contentResolver.takePersistableUriPermission(uri, folderAccess)
                    if (setDefault && !destinationPrefs(app).edit().putString("music-folder", uri.toString()).commit())
                        throw WebImportError("Could not remember your music folder.")
                }
            }
            accepted.onFailure { LocalLibrary.showNotice((it as? WebImportError)?.message ?: "Allow read and write access to the music folder.") }
            onPicked(uri.takeIf { accepted.isSuccess })
        }
    }
    return {
        picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(folderAccess or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION).apply {
            (initialFolder ?: searchMusicFolder(app))?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
        })
    }
}

internal class PendingSearchDownload : ViewModel() {
    var selection: Pair<List<SearchDownload>, Boolean>? = null
}

@Composable
internal fun rememberSearchDownloader(): (List<SearchDownload>, Boolean) -> Unit {
    val app = LocalContext.current.applicationContext
    val activity = LocalActivity.current as ComponentActivity
    val pending = remember(activity) { ViewModelProvider(activity)[PendingSearchDownload::class.java] }
    val scope = rememberCoroutineScope()
    fun submit(folder: Uri, tracks: List<SearchDownload>, play: Boolean) {
        scope.launch {
            val added = withContext(Dispatchers.IO) {
                runCatching { WebDownloadQueue.get(app).enqueueSearch(folder.toString(), tracks, play) }
            }
            LocalLibrary.showNotice(added.fold({ count -> when (count) {
                0 -> "Already saved or in Downloads."
                1 -> "Added to Downloads."
                else -> "Added $count tracks to Downloads."
            } }, { (it as? WebImportError)?.message ?: "Could not queue this download. Check your music folder." }))
        }
    }
    val choose = rememberSearchFolderPicker { folder ->
        val selection = pending.selection
        pending.selection = null
        if (folder != null && selection != null) submit(folder, selection.first, selection.second)
        else if (folder != null) LocalLibrary.showNotice("Music folder selected. Choose Download again.")
    }
    return { tracks, play ->
        if (tracks.isNotEmpty()) {
            val folder = searchMusicFolder(app)
            if (folder == null) {
                pending.selection = tracks to play
                choose()
            } else submit(folder, tracks, play)
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun playSavedDownload(context: Context, uri: String, onResult: ((Boolean) -> Unit)? = null) {
    val app = context.applicationContext
    val connection = MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync()
    fun finish(success: Boolean) {
        MediaController.releaseFuture(connection)
        if (onResult != null) onResult(success)
        else if (!success) LocalLibrary.showNotice("Could not start playback. Your saved track is in Downloads.")
    }
    connection.addListener({
        val controller = runCatching { connection.get() }.getOrNull()
        if (controller == null) finish(false) else {
            val args = Bundle().apply {
                putString(PlaybackService.FILE_URI, uri)
                putBoolean(PlaybackService.PLAY_AFTER_SELECT, true)
            }
            val request = runCatching {
                controller.sendCustomCommand(SessionCommand(PlaybackService.SELECT_FILE, Bundle.EMPTY), args)
            }.getOrNull()
            if (request == null) finish(false) else request.addListener({
                // Keep the binding until the service has started playback.
                finish(runCatching { request.get().resultCode == SessionResult.RESULT_SUCCESS }.getOrDefault(false))
            }, app.mainExecutor)
        }
    }, app.mainExecutor)
}

@Composable
internal fun SearchDownloadsScreen(
    onBack: () -> Unit,
    bottomInset: Dp,
    finished: Boolean,
    onSelectFinished: (Boolean) -> Unit,
    scroll: LazyListState,
    focusedPeer: PeerSource?,
    onPeerRevealed: () -> Unit,
) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var queue by remember { mutableStateOf<WebDownloadQueue?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var folder by remember { mutableStateOf(searchMusicFolder(app)) }
    val choose = rememberSearchFolderPicker { if (it != null) folder = it }
    LaunchedEffect(app) {
        val result = withContext(Dispatchers.IO) { runCatching { WebDownloadQueue.get(app) } }
        queue = result.getOrNull()
        if (result.isFailure) error = "Could not read Downloads."
    }
    val entries = queue?.entries?.collectAsState()?.value.orEmpty()
    val transfers = peerDownloadState()
    var folderRecoverySource by rememberSaveable { mutableStateOf<PeerSource?>(null) }
    var folderRecoveryDownload by rememberSaveable { mutableStateOf<String?>(null) }
    var recoveryFolder by rememberSaveable { mutableStateOf<String?>(null) }
    val resumeInFolder = transfers.firstOrNull { it.source == folderRecoverySource }?.resumeInFolder
    val chooseRecoveryFolder = rememberSearchFolderPicker(setDefault = false) { picked ->
        recoveryFolder = picked?.toString()
        if (picked == null) {
            folderRecoverySource = null
            folderRecoveryDownload = null
        }
    }
    val companion = rememberSoulseekDownloads()
    val serverTracks = companion.tracks.filter { it.status.contains("Completed", ignoreCase = true) == finished }
    val serverError = companion.error.takeUnless { finished }
    val saved = entries.filter { it.status == WebDownloadStatus.SAVED }
    val running = entries.filter { it.status == WebDownloadStatus.RUNNING || it.status == WebDownloadStatus.SAVING }
    val queued = entries.filter { it.status == WebDownloadStatus.WAITING }
    val interrupted = entries.filter { it.status.needsAttention }
    val inProgressPeers = transfers.filter { it.stop != null }
    val pausedPeers = transfers.filter { it.stop == null && it.queuedId == null }
    val focusedIndex = pausedPeers.indexOfFirst { it.source == focusedPeer }
    LaunchedEffect(focusedPeer, focusedIndex, finished, queue, inProgressPeers.size, running.size, error) {
        if (!finished && queue != null && focusedIndex >= 0) {
            val inProgress = inProgressPeers.size + running.size
            val heading = if (inProgress > 0) 1 else 0
            val errorRows = if (error != null) 1 else 0
            scroll.requestScrollToItem(errorRows + heading + inProgress + 1 + focusedIndex)
            onPeerRevealed()
        }
    }
    var folderSettings by rememberSaveable { mutableStateOf(false) }

    fun change(action: (WebDownloadQueue) -> Unit) {
        val store = queue ?: return
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { action(store) } }
            error = result.exceptionOrNull()?.let { (it as? WebImportError)?.message ?: "Could not update Downloads." }
        }
    }

    LaunchedEffect(recoveryFolder, resumeInFolder != null, queue) {
        val picked = recoveryFolder ?: return@LaunchedEffect
        val id = folderRecoveryDownload
        if (id != null) {
            if (queue == null) return@LaunchedEffect
            folderRecoveryDownload = null
            recoveryFolder = null
            change { store ->
                if (!store.retry(id, newFolder = picked)) throw WebImportError("Could not retry in that folder. Choose a folder again.")
            }
        } else {
            val resume = resumeInFolder ?: return@LaunchedEffect
            recoveryFolder = null
            folderRecoverySource = null
            resume(Uri.parse(picked))
        }
    }

    ScreenBackHandler(true, onBack)
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth()) {
            ScreenHeader("Downloads", onBack)
            TextButton(onClick = { folderSettings = true }, modifier = Modifier.align(Alignment.CenterEnd)) {
                Text("Folder")
            }
        }
        SingleChoiceSegmentedButtonRow(listOf("Active", "Finished"), if (finished) 1 else 0,
            { onSelectFinished(it == 1) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        LazyColumn(Modifier.weight(1f), state = scroll,
            contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp + bottomInset)) {
            error?.let { item(key = "queue-error") {
                Text(it, color = EvannaDesign.colorScheme.error, modifier = Modifier.padding(12.dp))
            } }
            if (finished) {
                for ((source, tracks) in saved.asReversed().groupBy { it.provider ?: "Other sources" }) {
                    item(key = "saved:$source") { DownloadHeading(source) }
                    itemsIndexed(tracks, key = { _, entry -> entry.id }) { index, entry ->
                        SavedTrackRow(
                            entry,
                            first = index == 0,
                            last = index == tracks.lastIndex,
                            onPlay = entry.savedUri?.let { uri -> { playSavedDownload(app, uri) } },
                            onRemove = { change { it.remove(entry.id) } },
                        )
                    }
                }
            } else {
                for ((label, tracks, peers) in listOf(
                    Triple("In progress", running, inProgressPeers),
                    Triple("Needs attention", interrupted, pausedPeers),
                    Triple("Queued", queued, transfers.filter { it.queuedId != null }),
                )) {
                    if (tracks.isEmpty() && peers.isEmpty()) continue
                    item(key = "active:$label") { DownloadHeading(label) }
                    items(peers, key = { it.queuedId ?: it.source.name }) { transfer ->
                        PeerTransferRow(transfer) {
                            recoveryFolder = null
                            folderRecoveryDownload = null
                            folderRecoverySource = transfer.source
                            chooseRecoveryFolder()
                        }
                    }
                    for ((album, group) in tracks.groupBy { it.album }) {
                        val retry = group.filter { it.canRetry && it.status.needsAttention && it.status != WebDownloadStatus.NEEDS_FOLDER }
                        if (album != null && retry.size > 1) item(key = "retry:$album") {
                            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(album, Modifier.weight(1f), style = EvannaDesign.typography.bodyMedium)
                                TextButton(onClick = { change { store -> retry.forEach { store.retry(it.id) } } }) {
                                    Text("Retry album (${retry.size})")
                                }
                            }
                        }
                        items(group, key = { it.id }) { entry ->
                            TransferCard(entry.name, downloadMetadata(entry, includeSource = true), entry.detail) {
                                if (entry.status.needsAttention) {
                                    if (entry.canRetry && entry.status == WebDownloadStatus.NEEDS_FOLDER) {
                                        TextButton(onClick = {
                                            recoveryFolder = null
                                            folderRecoverySource = null
                                            folderRecoveryDownload = entry.id
                                            chooseRecoveryFolder()
                                        }) { Text("Choose folder") }
                                    } else if (entry.canRetry) {
                                        TextButton(onClick = { change { it.retry(entry.id) } }) { Text("Retry") }
                                    }
                                    TextButton(onClick = { change { it.remove(entry.id) } }) { Text("Remove entry") }
                                } else TextButton(onClick = { change { it.cancel(entry.id) } }) { Text("Cancel") }
                            }
                        }
                    }
                }
            }
            if (serverTracks.isNotEmpty() || serverError != null) {
                item(key = "companion") { DownloadHeading("Soulseek via slskd") }
                items(serverTracks, key = { "slskd:${it.peer}:${it.id}" }) { track ->
                    val percent = if (track.size > 0) " · ${(100.0 * track.bytes / track.size).toInt().coerceIn(0, 100)}%" else ""
                    TransferCard(track.filename, "On your slskd server", track.status + percent,
                        actions = if (!finished && track.bytes < track.size) {
                            { TextButton(onClick = { companion.cancel(track) }) { Text("Cancel on slskd") } }
                        } else null)
                }
                serverError?.let { item(key = "companion-error") { Text(it, Modifier.padding(12.dp)) } }
            }
            val noDeviceTracks = if (finished) saved.isEmpty() else
                running.isEmpty() && queued.isEmpty() && interrupted.isEmpty() && transfers.isEmpty()
            if (noDeviceTracks && serverTracks.isEmpty() && serverError == null && error == null) item(key = "empty") {
                if (queue == null) Text("Loading downloads…", Modifier.padding(16.dp))
                else DownloadEmptyState(finished)
            }
        }
    }
    if (folderSettings) {
        val destination = folder?.let { DocumentsContract.getTreeDocumentId(it).substringAfter(':').ifBlank { "Storage root" } }
        AlertDialog(
            onDismissRequest = { folderSettings = false },
            title = { Text("Music folder") },
            text = { Text(destination ?: "Choose where new downloads will be saved.") },
            confirmButton = {
                TextButton(onClick = {
                    folderSettings = false
                    choose()
                }) { Text(if (destination == null) "Choose folder" else "Change folder") }
            },
            dismissButton = { TextButton(onClick = { folderSettings = false }) { Text("Done") } },
        )
    }
}

private fun downloadMetadata(entry: WebDownloadEntry, includeSource: Boolean = false): String {
    val format = entry.audioFormat?.takeIf { it.isNotBlank() && !entry.name.endsWith(".$it", ignoreCase = true) }?.uppercase()
    return listOfNotNull(entry.provider.takeIf { includeSource }, entry.album, format).joinToString(" · ")
}

@Composable
private fun DownloadHeading(title: String) {
    Text(title, Modifier.padding(start = 12.dp, top = 18.dp, bottom = 8.dp).semantics { heading() },
        style = EvannaDesign.typography.titleMedium)
}

@Composable
private fun DownloadEmptyState(finished: Boolean) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 44.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(if (finished) PlayerIcons.SongFile else PlayerIcons.QueueList, contentDescription = null,
            tint = EvannaDesign.colorScheme.onSurfaceVariant)
        Text(if (finished) "No finished downloads" else "No active downloads", style = EvannaDesign.typography.titleMedium)
        Text(if (finished) "Play saved tracks here when a download finishes." else "Start a download from Search or Peer-to-peer.",
            style = EvannaDesign.typography.bodyMedium, color = EvannaDesign.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun SavedTrackRow(entry: WebDownloadEntry, first: Boolean, last: Boolean, onPlay: (() -> Unit)?, onRemove: () -> Unit) {
    var options by remember { mutableStateOf(false) }
    val top = if (first) 16.dp else 0.dp
    val bottom = if (last) 16.dp else 0.dp
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(top, top, bottom, bottom),
        color = EvannaDesign.colorScheme.surfaceContainer) {
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { onPlay?.invoke() }, enabled = onPlay != null) {
                    Icon(PlayerIcons.Play, contentDescription = "Play ${entry.name}", tint = EvannaDesign.colorScheme.primary)
                }
                Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                    Text(entry.name, style = EvannaDesign.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val metadata = downloadMetadata(entry)
                    if (metadata.isNotEmpty()) Text(metadata, style = EvannaDesign.typography.bodyMedium,
                        color = EvannaDesign.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Box {
                    IconButton(onClick = { options = true }) {
                        Icon(PlayerIcons.More, contentDescription = "Options for ${entry.name}")
                    }
                    DropdownMenu(options, onDismissRequest = { options = false }) {
                        DropdownMenuItem(text = { Text("Remove from history") }, onClick = {
                            options = false
                            onRemove()
                        })
                    }
                }
            }
            if (!last) HorizontalDivider(Modifier.padding(start = 52.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferCard(title: String, subtitle: String, detail: String, actions: (@Composable () -> Unit)? = null) {
    Surface(Modifier.fillMaxWidth().padding(bottom = 8.dp), shape = RoundedCornerShape(16.dp),
        color = EvannaDesign.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = if (actions == null) 12.dp else 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = EvannaDesign.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) Text(subtitle, style = EvannaDesign.typography.bodyMedium,
                color = EvannaDesign.colorScheme.onSurfaceVariant)
            Text(detail, style = EvannaDesign.typography.bodyMedium)
            if (actions != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
        }
    }
}

@Composable
private fun PeerTransferRow(transfer: PeerDownload, chooseFolder: () -> Unit) {
    val track = transfer.pendingTracks.firstOrNull()
    TransferCard(
        title = track ?: transfer.source.label,
        subtitle = listOfNotNull(transfer.source.label.takeIf { track != null }, transfer.progress).joinToString(" · "),
        detail = transfer.detail,
        actions = if (transfer.stop != null || transfer.resume != null || transfer.remove != null ||
            transfer.resumeInFolder != null || transfer.signIn != null) {
            {
                transfer.stop?.let { stop ->
                    TextButton(onClick = stop) { Text(if (transfer.source == PeerSource.SOULSEEK) "Pause downloads" else "Pause torrent") }
                }
                if (transfer.resumeInFolder != null) TextButton(onClick = chooseFolder) { Text("Choose folder") }
                transfer.resumeOnMetered?.let { resume ->
                    TextButton(onClick = resume) { Text("Resume on metered network") }
                }
                transfer.signIn?.let { signIn -> TextButton(onClick = signIn) { Text("Sign in to Soulseek") } }
                transfer.resume?.let { resume -> TextButton(onClick = resume) {
                    Text(when {
                        transfer.queuedId != null -> "Start queue"
                        transfer.resumeOnMetered != null -> "Check connection"
                        else -> "Resume downloads"
                    })
                } }
                transfer.remove?.let { remove ->
                    TextButton(onClick = remove) { Text(if (transfer.queuedId == null) "Remove unfinished" else "Remove from queue") }
                }
            }
        } else null,
    )
}
