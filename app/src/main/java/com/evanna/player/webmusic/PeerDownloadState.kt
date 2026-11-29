package com.evanna.player.webmusic

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.evanna.player.library.LocalLibrary
import com.evanna.player.soulseek.SoulseekDownloads

@Composable
internal fun peerDownloadState(): List<PeerDownload> {
    val context = LocalContext.current
    val app = context.applicationContext
    val soulseekIntent = remember(app) { PeerSource.SOULSEEK.launchIntent(app) }
    val soulseekEnabled = soulseekIntent != null
    val soulseek by SoulseekDownloads.view.collectAsState()
    val torrent = torrentPeerDownloads()
    val waiting by SoulseekDownloads.waiting.collectAsState()
    val queued = queuedPeerDownloads(PeerSource.SOULSEEK, waiting, soulseek.loaded && !soulseek.running && !soulseek.unfinished,
        start = { SoulseekDownloads.startNext(context) },
        remove = { SoulseekDownloads.removeQueued(app, it) })
    LaunchedEffect(app, soulseekEnabled) {
        if (soulseekEnabled) SoulseekDownloads.load(app)
    }
    fun resume(folder: Uri? = null, allowMeteredOnce: Boolean = false) {
        if (!SoulseekDownloads.resume(context, folder, allowMeteredOnce)) LocalLibrary.showNotice("Could not resume Soulseek. Try again.")
    }
    return buildList {
        if (soulseekEnabled && (soulseek.running || soulseek.unfinished || soulseek.readFailed)) add(PeerDownload(
            PeerSource.SOULSEEK,
            soulseek.detail,
            if (soulseek.total > 0) "${soulseek.saved} of ${soulseek.total} saved" else null,
            soulseek.names.drop(soulseek.saved),
            stop = if (soulseek.running) SoulseekDownloads::pause else null,
            resume = if (soulseek.unfinished && !soulseek.running &&
                soulseek.reason != PeerInterruption.FOLDER && soulseek.reason != PeerInterruption.ACCOUNT) { { resume() } } else null,
            signIn = if (soulseek.unfinished && !soulseek.running && soulseek.reason == PeerInterruption.ACCOUNT) { { context.startActivity(soulseekIntent) } } else null,
            resumeOnMetered = if (soulseek.unfinished && !soulseek.running && soulseek.reason == PeerInterruption.METERED) {
                { resume(allowMeteredOnce = true) }
            } else null,
            resumeInFolder = if (soulseek.unfinished && !soulseek.running && soulseek.reason == PeerInterruption.FOLDER) {
                { folder -> resume(folder = folder) }
            } else null,
            remove = if (soulseek.unfinished && !soulseek.running) {
                { SoulseekDownloads.removeUnfinished(app) }
            } else null,
        ))
        if (soulseekEnabled) addAll(queued)
        addAll(torrent)
    }
}
