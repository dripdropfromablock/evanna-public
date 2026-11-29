package com.evanna.player.webmusic

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.evanna.player.library.LocalLibrary
import com.evanna.player.torrent.TorrentDownloads

@Composable
internal fun torrentPeerDownloads(): List<PeerDownload> {
    val context = LocalContext.current
    val transfer by TorrentDownloads.transfer.collectAsState()
    val waiting by TorrentDownloads.waiting.collectAsState()
    val ready by TorrentDownloads.ready.collectAsState()
    LaunchedEffect(context) { TorrentDownloads.load(context) }
    val queued = queuedPeerDownloads(PeerSource.TORRENT, waiting, ready && transfer == null,
        start = { TorrentDownloads.startNext(context) },
        remove = { TorrentDownloads.removeQueued(context.applicationContext, it) })
    val current = transfer ?: return queued
    fun resume(folder: Uri? = null, allowMeteredOnce: Boolean = false) {
        if (!TorrentDownloads.resume(context, folder, allowMeteredOnce)) LocalLibrary.showNotice("Could not resume the torrent. Try again.")
    }
    return listOf(PeerDownload(
        PeerSource.TORRENT,
        current.detail,
        if (current.names.isNotEmpty()) "${current.saved} of ${current.names.size} saved" else null,
        current.names.drop(current.saved),
        stop = if (current.running) TorrentDownloads::pause else null,
        resume = if (current.canResume && current.reason != PeerInterruption.FOLDER) { { resume() } } else null,
        resumeOnMetered = if (current.canResume && current.reason == PeerInterruption.METERED) {
            { resume(allowMeteredOnce = true) }
        } else null,
        resumeInFolder = if (current.canResume && current.reason == PeerInterruption.FOLDER) {
            { folder -> resume(folder = folder) }
        } else null,
        remove = if (current.running || current.removing) null else { { TorrentDownloads.remove(context) } },
    )) + queued
}
