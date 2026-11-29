package com.evanna.player.torrent

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import com.evanna.player.library.LocalLibrary
import com.evanna.player.network.CancelScope
import com.evanna.player.playback.DownloadedAlbumPlayback
import com.evanna.player.webmusic.PeerBatchQueue
import com.evanna.player.webmusic.PeerDownloadInterrupted
import com.evanna.player.webmusic.QueuedPeerBatch
import com.evanna.player.webmusic.PeerInterruption
import com.evanna.player.webmusic.PeerSource
import com.evanna.player.webmusic.checkPeerFolder
import com.evanna.player.webmusic.peerFolderAvailable
import com.evanna.player.webmusic.WebDownloadQueue
import com.evanna.player.webmusic.playSavedDownload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

internal object TorrentDownloads {
    internal data class Transfer(
        val names: List<String>, val detail: String, val saved: Int = 0,
        val running: Boolean = false, val canResume: Boolean = false, val removing: Boolean = false,
        val reason: PeerInterruption? = null,
    )

    internal data class Work(
        val batch: TorrentBatch? = null, val queued: QueuedPeerBatch? = null, val play: Boolean = false,
        val folder: Uri? = null, val allowMeteredOnce: Boolean = false, val cancel: CancelScope = CancelScope(),
    )

    private val worker = Executors.newSingleThreadExecutor()
    private val mutableReady = MutableStateFlow(false)
    private val state = MutableStateFlow<Transfer?>(null)
    val ready = mutableReady.asStateFlow()
    val transfer = state.asStateFlow()
    private val queue = PeerBatchQueue("torrent-download")
    val waiting = queue.waiting

    // Entry points run on the main thread. The worker is the only writer of the journal and staging folder.
    private var loading = false
    private var batch: TorrentBatch? = null
    private var pending: Work? = null

    fun load(context: Context) {
        if (loading || ready.value) return
        loading = true
        val app = context.applicationContext
        worker.execute {
            val stored = runCatching {
                val store = TorrentBatchStore(app)
                val saved = store.read()
                queue.load(app, saved?.id)
                saved?.takeUnless {
                    if (it.saved.size < it.tracks.size) false
                    else {
                        store.clear()
                        true
                    }
                }
            }
            val reason = stored.getOrNull()?.let { PeerInterruption.FOLDER.takeUnless { _ -> peerFolderAvailable(app, it.folder) } }
            app.mainExecutor.execute {
                loading = false
                batch = stored.getOrNull()
                state.value = if (stored.isSuccess) batch?.view(reason?.detail ?: "Torrent paused. Resume when ready.", reason)
                    else Transfer(emptyList(), "Could not read the saved torrent.")
                mutableReady.value = true
            }
        }
    }

    fun enqueue(context: Context, selection: TorrentSelection, selected: Set<Int>, folder: Uri, metered: Boolean): String {
        val job = TorrentBatch(selection, selected, folder, metered)
        queue.add(context, QueuedPeerBatch(job.id, job.tracks.map { it.name }, TorrentBatchStore(context).encode(job)))
        return job.id
    }

    fun removeQueued(context: Context, id: String) = queue.remove(context, id)

    fun startNext(context: Context, playId: String? = null): Boolean {
        val job = claimNext(playId) ?: return false
        return launch(context, job)
    }

    private fun claimNext(playId: String? = null): Work? {
        if (pending != null || transfer.value != null) return null
        val head = queue.claim() ?: return null
        return Work(queued = head, play = head.id == playId)
    }

    fun resume(context: Context, folder: Uri? = null, allowMeteredOnce: Boolean = false): Boolean {
        val saved = batch ?: return false
        if (transfer.value?.canResume != true || transfer.value?.removing == true) return false
        return launch(context, Work(batch = saved, folder = folder, allowMeteredOnce = allowMeteredOnce))
    }

    private fun prepare(work: Work) {
        pending = work
        val previous = work.batch?.view("Starting torrent…")
            ?: Transfer(checkNotNull(work.queued).names, "Starting torrent…")
        state.value = previous.copy(running = true, canResume = false)
    }

    private fun launch(context: Context, work: Work): Boolean {
        if (pending != null) return false
        val previous = transfer.value
        prepare(work)
        return try {
            ContextCompat.startForegroundService(context, Intent(context, TorrentDownloadService::class.java))
            true
        } catch (_: Exception) {
            pending = null
            work.queued?.let { queue.release(it.id) }
            state.value = previous
            false
        }
    }

    fun pause() { pending?.cancel?.cancel() }

    fun remove(context: Context) {
        val current = transfer.value ?: return
        if (pending != null || current.removing) return
        val app = context.applicationContext
        state.value = current.copy(detail = "Removing unfinished torrent…", canResume = false, removing = true)
        worker.execute {
            val cleared = runCatching {
                batch?.let { queue.promoted(app, it.id) }
                TorrentBatchStore(app).clear()
            }
            app.mainExecutor.execute {
                if (cleared.isSuccess) {
                    batch = null
                    state.value = null
                    startNext(app)
                } else {
                    state.value = current.copy(detail = "Could not remove the unfinished torrent. Try again.")
                }
            }
        }
    }

    fun runPending(context: Context, notify: (String) -> Unit, finish: () -> Unit): Work? {
        val work = pending ?: claimNext()?.also(::prepare) ?: return null
        val app = context.applicationContext
        worker.execute {
            val store = TorrentBatchStore(app)
            var committed = work.batch
            var playback: DownloadedAlbumPlayback? = null
            var attach = work.play
            var problem: String? = null
            var reason: PeerInterruption? = null
            try {
                var current = committed ?: store.decode(checkNotNull(work.queued).payload).also {
                    check(it.id == work.queued.id)
                    store.clear()
                    store.write(it)
                    committed = it
                }
                queue.promoted(app, current.id)
                val folder = work.folder ?: current.folder
                if (folder != current.folder) {
                    checkPeerFolder(app, folder)
                    val updated = current.copy(folder = folder)
                    store.write(updated)
                    current = updated
                    committed = updated
                }
                NativeTorrent.download(app, current.selection, current.selected, folder, current.metered || work.allowMeteredOnce,
                    store.staging, current.saved.size, work.batch != null, work.cancel, { detail ->
                        state.update { it?.copy(detail = detail) }
                        notify(detail)
                    }) { uri, track ->
                    app.mainExecutor.execute { LocalLibrary.scanImportedFolder(app, folder) }
                    runCatching {
                        WebDownloadQueue.get(app).recordPeerTracks(folder.toString(), PeerSource.TORRENT,
                            listOf(track.name to uri.toString()))
                    }.onFailure {
                        app.mainExecutor.execute { LocalLibrary.showNotice("Track saved, but Downloads history could not be updated.") }
                    }
                    val next = current.copy(saved = current.saved + uri.toString())
                    store.write(next)
                    current = next
                    committed = next
                    state.update { it?.copy(saved = next.saved.size) }
                    if (attach && !work.cancel.cancelled) {
                        if (current.tracks.size == 1) app.mainExecutor.execute {
                            if (!work.cancel.cancelled) playSavedDownload(app, uri.toString())
                        }
                        else attach = runCatching {
                            val player = playback ?: DownloadedAlbumPlayback(app).also { playback = it }
                            player.queue(uri, track.name.substringBeforeLast('.'), work.cancel)
                        }.getOrDefault(false)
                    }
                }
                store.clear()
            } catch (failure: Exception) {
                reason = (failure as? PeerDownloadInterrupted)?.reason.takeUnless { work.cancel.cancelled }
                problem = when {
                    work.cancel.cancelled -> "Torrent paused. Resume when ready."
                    reason != null -> reason.detail
                    failure is TorrentDownloadError -> failure.message
                    else -> "Could not continue the torrent. Try again."
                }
            } finally {
                playback?.close()
                work.queued?.let { queue.release(it.id) }
                val remaining = committed?.takeIf { it.saved.size < it.tracks.size }
                app.mainExecutor.execute {
                    pending = null
                    batch = remaining
                    state.value = remaining?.view(problem ?: "Torrent paused. Resume when ready.", reason)
                        ?: problem?.let { Transfer(emptyList(), it) }
                    finish()
                }
            }
        }
        return work
    }

    private fun TorrentBatch.view(detail: String, reason: PeerInterruption? = null) =
        Transfer(tracks.map { it.name }, detail, saved.size, canResume = true, reason = reason)
}
