package com.evanna.player.webmusic

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.evanna.player.MainActivity

internal enum class PeerSource(val label: String, private val activity: String) {
    SOULSEEK("Soulseek", "soulseek.SoulseekEngineActivity"),
    TORRENT("Torrents", "torrent.TorrentDownloadActivity");

    fun launchIntent(context: Context): Intent? =
        Intent().setClassName(context, "com.evanna.player.$activity")
            .takeIf { it.resolveActivity(context.packageManager) != null }
}

internal const val OPEN_ACTIVE_DOWNLOADS = "com.evanna.player.OPEN_ACTIVE_DOWNLOADS"
internal const val FOCUSED_PEER_DOWNLOAD = "com.evanna.player.FOCUSED_PEER_DOWNLOAD"

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun activeDownloadsIntent(context: Context, focus: PeerSource? = null) = Intent(context, MainActivity::class.java)
    .putExtra(OPEN_ACTIVE_DOWNLOADS, true)
    .putExtra(FOCUSED_PEER_DOWNLOAD, focus?.name)
    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

internal data class PeerDownload(
    val source: PeerSource,
    val detail: String,
    val progress: String? = null,
    val pendingTracks: List<String> = emptyList(),
    val stop: (() -> Unit)? = null,
    val resume: (() -> Unit)? = null,
    val remove: (() -> Unit)? = null,
    val resumeOnMetered: (() -> Unit)? = null,
    val resumeInFolder: ((Uri) -> Unit)? = null,
    val queuedId: String? = null,
    val signIn: (() -> Unit)? = null,
)
