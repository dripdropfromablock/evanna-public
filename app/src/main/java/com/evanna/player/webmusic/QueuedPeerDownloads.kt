package com.evanna.player.webmusic

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import com.evanna.player.library.LocalLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun queuedPeerDownloads(
    source: PeerSource,
    waiting: List<QueuedPeerBatch>,
    canStart: Boolean,
    start: () -> Boolean,
    remove: (String) -> Unit,
): List<PeerDownload> {
    val scope = rememberCoroutineScope()
    return waiting.mapIndexed { index, batch ->
        PeerDownload(
            source, if (canStart && index == 0) "Ready to download" else "Waiting for earlier downloads",
            progress = if (batch.names.size > 1) "${batch.names.size} tracks" else null,
            pendingTracks = batch.names,
            resume = if (canStart && index == 0) {
                { if (!start()) LocalLibrary.showNotice("Could not start the download queue. Try again.") }
            } else null,
            remove = {
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { remove(batch.id) } }
                    if (result.isFailure) LocalLibrary.showNotice("Could not remove the queued download. Try again.")
                }
            },
            queuedId = batch.id,
        )
    }
}
