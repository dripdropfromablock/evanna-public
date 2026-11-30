package com.evanna.player.torrent

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.evanna.player.BuildConfig
import com.evanna.player.EvannaDesign
import com.evanna.player.EvannaTheme
import com.evanna.player.ScreenHeader
import com.evanna.player.SwitchRow
import com.evanna.player.applyEvannaSystemBars
import com.evanna.player.counted
import com.evanna.player.savedLook
import com.evanna.player.network.CancelScope
import com.evanna.player.ui.Button
import com.evanna.player.ui.OutlinedTextField
import com.evanna.player.ui.Text
import com.evanna.player.ui.TextButton
import com.evanna.player.webmusic.PeerDownloadInterrupted
import com.evanna.player.webmusic.PeerSource
import com.evanna.player.webmusic.activeDownloadsIntent
import com.evanna.player.webmusic.rememberSearchFolderPicker
import com.evanna.player.webmusic.searchMusicFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TorrentDownloadActivity : ComponentActivity() {
    companion object {
        // The test can open Android’s picker at its generated Music directory.
        @Volatile internal var fixtureFolder: String? = null
        private var magnet by mutableStateOf("")
        private var preview by mutableStateOf<TorrentSelection?>(null)
        private var selected by mutableStateOf(emptySet<Int>())
        private var metered by mutableStateOf(false)
        private var scrollIndex = 0
        private var scrollOffset = 0
    }

    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        TorrentDownloads.load(app)
        val incoming = intent.data.takeIf { intent.action == Intent.ACTION_VIEW }
        if (incoming != null && savedInstanceState == null) {
            magnet = incoming.takeIf { it.scheme == "magnet" }?.toString()?.take(8192).orEmpty()
            preview = null
            selected = emptySet()
            scrollIndex = 0
            scrollOffset = 0
        }
        val look = savedLook()
        applyEvannaSystemBars(look.dark)
        setContent { EvannaTheme(look) {
            val scope = rememberCoroutineScope()
            val transfer by TorrentDownloads.transfer.collectAsState()
            val ready by TorrentDownloads.ready.collectAsState()
            val waiting by TorrentDownloads.waiting.collectAsState()
            val hasQueue = transfer != null || waiting.isNotEmpty()
            val scroll = rememberLazyListState(scrollIndex, scrollOffset)
            var request by remember { mutableStateOf<CancelScope?>(null) }
            var pendingPlay by rememberSaveable { mutableStateOf<Boolean?>(null) }
            var detail by rememberSaveable { mutableStateOf("") }
            var adding by remember { mutableStateOf(false) }
            LaunchedEffect(scroll) {
                snapshotFlow { scroll.firstVisibleItemIndex to scroll.firstVisibleItemScrollOffset }.collect { (index, offset) ->
                    scrollIndex = index
                    scrollOffset = offset
                }
            }
            DisposableEffect(Unit) { onDispose { request?.cancel() } }
            BackHandler(request != null) { request?.cancel() }

            fun run(label: String, action: suspend (CancelScope, (String) -> Unit) -> String) {
                if (request != null) return
                val active = CancelScope()
                request = active
                detail = label
                val progress: (String) -> Unit = { message ->
                    app.mainExecutor.execute { if (request === active) detail = message }
                }
                scope.launch {
                    try {
                        detail = action(active, progress)
                    } catch (failure: Exception) {
                        detail = when {
                            active.cancelled -> "Torrent cancelled."
                            failure is TorrentDownloadError || failure is PeerDownloadInterrupted -> failure.message.orEmpty()
                            else -> "Could not complete the torrent operation."
                        }
                    } finally { request = null }
                }
            }
            fun previewTorrent(label: String, load: (CancelScope) -> TorrentSelection) {
                run(label) { cancel, _ ->
                    preview = null
                    selected = emptySet()
                    val result = withContext(Dispatchers.IO) { load(cancel) }
                    preview = result
                    selected = result.tracks.take(1).map { it.index }.toSet()
                    ""
                }
            }
            fun openDocument(uri: Uri) {
                previewTorrent("Reading torrent file…") { cancel -> NativeTorrent.inspectDocument(app, uri, cancel) }
            }
            val chooseTorrent = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) openDocument(uri)
            }
            LaunchedEffect(incoming) {
                if (incoming?.scheme == "content" && (savedInstanceState == null || preview == null)) openDocument(incoming)
            }

            fun openDownloads(focus: PeerSource? = null) {
                startActivity(activeDownloadsIntent(this@TorrentDownloadActivity, focus))
                finish()
            }

            fun download(folder: Uri, play: Boolean) {
                val torrent = preview ?: return
                if (adding) return
                val tracks = selected
                val allowMetered = metered
                adding = true
                scope.launch {
                    try {
                        val id = withContext(Dispatchers.IO) { TorrentDownloads.enqueue(app, torrent, tracks, folder, allowMetered) }
                        TorrentDownloads.startNext(this@TorrentDownloadActivity, playId = id.takeIf { play })
                        openDownloads()
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        detail = failure.message ?: "Could not add the torrent to Downloads."
                    } finally { adding = false }
                }
            }
            val initialFolder = fixtureFolder?.takeIf { BuildConfig.DEBUG && NativeTorrent.fixturePeerPort != 0 }
                ?.let { DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Music/$it") }
            val chooseFolder = rememberSearchFolderPicker(initialFolder) { folder ->
                val play = pendingPlay
                pendingPlay = null
                if (folder != null && play != null) download(folder, play)
            }
            fun queue(play: Boolean) {
                val folder = searchMusicFolder(app)
                if (folder == null) {
                    pendingPlay = play
                    chooseFolder()
                } else download(folder, play)
            }

            val busy = request != null || adding
            val torrent = preview
            LazyColumn(Modifier.fillMaxSize().background(EvannaDesign.colorScheme.background)
                .systemBarsPadding().imePadding(), state = scroll,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { ScreenHeader("Torrents", ::finish) }
                item {
                    TextButton(onClick = { openDownloads() }) { Text("View downloads") }
                    OutlinedTextField(magnet, { magnet = it.take(8192) }, "Magnet link", Modifier.fillMaxWidth(), enabled = !busy)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val link = magnet.trim()
                            val allowMetered = metered
                            previewTorrent("Waiting for the magnet’s file list…") { cancel ->
                                NativeTorrent.inspectMagnet(app, link, allowMetered, cancel)
                            }
                        }, enabled = !busy && magnet.isNotBlank()) { Text("Open magnet") }
                        TextButton(onClick = { chooseTorrent.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Open .torrent") }
                    }
                }
                if (detail.isNotEmpty() || busy) item {
                    if (detail.isNotEmpty()) Text(detail)
                    if (adding) Text("Adding to Downloads…")
                    if (request != null) TextButton(onClick = { request?.cancel() }) { Text("Cancel") }
                }
                item {
                    SwitchRow("Allow metered downloads", checked = metered, enabled = !busy) { metered = it }
                }
                if (torrent != null) {
                    item {
                        Text(torrent.info.name().filterNot(Char::isISOControl).take(150), style = EvannaDesign.typography.titleMedium)
                        Text("${counted(selected.size, "tracks")} selected")
                        if (transfer?.canResume == true && transfer?.running == false) {
                            Text("New downloads wait behind the paused torrent.")
                            TextButton(onClick = { openDownloads(PeerSource.TORRENT) }) { Text("View paused download") }
                        } else if (hasQueue) Text("New downloads join the end of the queue.")
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (!hasQueue) Button(onClick = { queue(true) }, enabled = !busy && ready && selected.isNotEmpty()) { Text("Download & Play") }
                            TextButton(onClick = { queue(false) }, enabled = !busy && ready && selected.isNotEmpty()) {
                                Text(if (hasQueue) "Add to queue" else "Download")
                            }
                        }
                        TextButton(onClick = chooseFolder, enabled = !busy) { Text("Music folder") }
                    }
                    items(torrent.tracks, key = { it.index }) { track ->
                        val included = track.index in selected
                        SwitchRow(track.name, "${(track.size + 1023) / 1024} KiB", checked = included,
                            enabled = !busy && (included || selected.size < 100)) { include ->
                            selected = if (include) selected + track.index else selected - track.index
                        }
                    }
                }
            }
        } }
    }
}
