package com.evanna.player.soulseek

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.util.AtomicFile
import android.util.Base64
import androidx.core.content.ContextCompat
import com.evanna.player.BuildConfig
import com.evanna.player.counted
import com.evanna.player.library.LocalLibrary
import com.evanna.player.network.CancelScope
import com.evanna.player.playback.DownloadedAlbumPlayback
import com.evanna.player.sources.SourceSecrets
import com.evanna.player.webmusic.PeerBatchQueue
import com.evanna.player.webmusic.PeerDownloadInterrupted
import com.evanna.player.webmusic.QueuedPeerBatch
import com.evanna.player.webmusic.PeerInterruption
import com.evanna.player.webmusic.checkPeerFolder
import com.evanna.player.webmusic.checkPeerNetwork
import com.evanna.player.webmusic.peerFolderAvailable
import com.evanna.player.webmusic.peerNetworkInterruption
import com.evanna.player.webmusic.PeerSource
import com.evanna.player.webmusic.WebDownloadQueue
import com.evanna.player.webmusic.activeDownloadsIntent
import com.evanna.player.webmusic.playSavedDownload
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal class SoulseekLogin(val user: String, val password: String, val fixturePort: Int = 0) {
    init { require(fixturePort in 0..65535) }

    val owner: String = Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest("$fixturePort:${user.lowercase(Locale.ROOT)}".encodeToByteArray()),
        Base64.NO_WRAP,
    )

    fun matches(other: SoulseekLogin) = user == other.user && password == other.password && fixturePort == other.fixturePort

    fun open(context: Context) = if (fixturePort != 0) {
        NativeSoulseek(context, user, password, "127.0.0.1", fixturePort, SoulseekDownloads.staging(context))
    } else NativeSoulseek(context, user, password, directory = SoulseekDownloads.staging(context))

    fun seal(id: String): String {
        val raw = JSONObject().put("u", user).put("p", password).put("fixture", fixturePort)
        return Base64.encodeToString(SourceSecrets().encrypt("native-soulseek:$id", raw.toString().encodeToByteArray()), Base64.NO_WRAP)
    }

    companion object {
        fun unseal(id: String, sealed: String): SoulseekLogin {
            val bytes = SourceSecrets().decrypt("native-soulseek:$id", Base64.decode(sealed, Base64.NO_WRAP))
            val raw = JSONObject(bytes.decodeToString())
            return SoulseekLogin(raw.getString("u"), raw.getString("p"), if (BuildConfig.DEBUG) raw.optInt("fixture") else 0)
        }
    }
}

internal data class SoulseekSession(val engine: NativeSoulseek, val login: SoulseekLogin)

internal data class SoulseekDownloadView(
    val loaded: Boolean = false,
    val running: Boolean = false,
    val saved: Int = 0,
    val total: Int = 0,
    val names: List<String> = emptyList(),
    val detail: String = "Reading Downloads…",
    val readFailed: Boolean = false,
    val reason: PeerInterruption? = null,
) {
    val unfinished get() = saved < total
}

/** One current batch. Its journal is committed before a track can receive bytes. */
internal object SoulseekDownloads {
    private val worker = Executors.newSingleThreadExecutor()
    private val mutableView = MutableStateFlow(SoulseekDownloadView())
    val view = mutableView.asStateFlow()
    private val queue = PeerBatchQueue("soulseek-downloads")
    val waiting = queue.waiting
    private val mutableSession = MutableStateFlow<SoulseekSession?>(null)
    val session = mutableSession.asStateFlow()
    @Volatile private var active: CancelScope? = null
    private var pending: Start? = null
    private var batch: Batch? = null
    @Volatile private var selectedOwner: String? = null
    @Volatile private var signedIn: SoulseekLogin? = null
    @Volatile private var forgetting: String? = null

    private data class Batch(
        val id: String, val folder: String, val tracks: List<JSONObject>, val secret: String?,
        val saved: List<String> = emptyList(), val owner: String? = null,
    ) {
        val unfinished get() = saved.size < tracks.size
        fun account() = secret?.let { SoulseekLogin.unseal(id, it) }
        fun ownerId() = owner ?: account()?.owner
        fun job(index: Int) = "$id-$index"
        fun withSaved(uri: Uri): Batch {
            val next = saved + uri.toString()
            return copy(secret = secret.takeIf { next.size < tracks.size }, saved = next)
        }
    }

    private class Start(
        val queued: QueuedPeerBatch? = null, val session: SoulseekSession? = null,
        val folder: Uri? = null, val metered: Boolean, val play: Boolean = false, val cancel: CancelScope = CancelScope(),
    )

    private fun root(context: Context) = File(context.noBackupFilesDir, "soulseek-downloads")
    fun staging(context: Context) = File(root(context), "staging")
    private fun journal(context: Context) = AtomicFile(File(root(context), "batch.json"))

    fun allowMetered(context: Context): Boolean =
        context.getSharedPreferences("soulseek-network", Context.MODE_PRIVATE).getBoolean("metered", false)

    fun setAllowMetered(context: Context, allowed: Boolean) {
        context.getSharedPreferences("soulseek-network", Context.MODE_PRIVATE).edit().putBoolean("metered", allowed).apply()
    }

    private fun accountState(context: Context) =
        context.getSharedPreferences("soulseek-account", Context.MODE_PRIVATE)

    @Synchronized
    fun authenticated(context: Context, login: SoulseekLogin, remember: Boolean): Boolean {
        check(forgetting == null)
        check(accountState(context).edit().putString("owner", login.owner).commit())
        selectedOwner = login.owner
        signedIn = login
        worker.execute {
            if (active == null && batch?.unfinished == true) {
                val previous = view.value
                if (previous.reason == PeerInterruption.ACCOUNT &&
                    runCatching { batch?.ownerId() }.getOrNull() == login.owner) {
                    publish("Downloads paused. Resume when ready.")
                } else {
                    publish(previous.detail, reason = previous.reason)
                }
            }
        }
        return !remember || runCatching { RememberedSoulseek(context).write(login) }.isSuccess
    }

    fun signOut(context: Context, login: SoulseekLogin) {
        synchronized(this) {
            check(forgetting == null || forgetting == login.owner)
            check(accountState(context).edit().putString("forgetting", login.owner).commit())
            forgetting = login.owner
            if (signedIn?.owner == login.owner) signedIn = null
            active?.cancel()
        }
        worker.submit {
            finishSignOut(context, login.owner)
            if (active == null && batch?.let { it.unfinished && it.owner == login.owner } == true) {
                publish(PeerInterruption.ACCOUNT.detail, reason = PeerInterruption.ACCOUNT)
            }
        }.get()
    }

    private fun finishSignOut(context: Context, owner: String) {
        fun Batch.forget(): Batch =
            if (secret != null && runCatching { ownerId() }.getOrNull() == owner) copy(secret = null, owner = owner) else this

        batch?.let { current ->
            val next = current.forget()
            if (next !== current) commit(context, next)
        }
        queue.updatePayloads(context) { payload ->
            val current = decode(payload)
            val next = current.forget()
            if (next === current) payload else encode(next)
        }
        val stored = RememberedSoulseek(context)
        if (stored.read()?.owner == owner) stored.clear()
        check(accountState(context).edit().remove("forgetting").commit())
        forgetting = null
    }

    fun load(context: Context) {
        val app = context.applicationContext
        worker.execute {
            if (!view.value.loaded) {
                try {
                    batch = read(app)
                    queue.load(app, batch?.id)
                    selectedOwner = accountState(app).getString("owner", null)
                    forgetting = accountState(app).getString("forgetting", null)
                    forgetting?.let { finishSignOut(app, it) }
                    val prefs = app.getSharedPreferences("soulseek-downloads", Context.MODE_PRIVATE)
                    if (!prefs.getBoolean("imported-history", false)) {
                        val imported = runCatching {
                            batch?.let { current ->
                                WebDownloadQueue.get(app).recordPeerTracks(current.folder, PeerSource.SOULSEEK,
                                    current.tracks.map { it.trackName() }.zip(current.saved))
                            }
                        }
                        if (imported.isSuccess) prefs.edit().putBoolean("imported-history", true).apply()
                    }
                    val unfinished = batch?.takeIf { it.unfinished }
                    val reason = when {
                        unfinished == null -> null
                        needsAccount(unfinished) -> PeerInterruption.ACCOUNT
                        !peerFolderAvailable(app, Uri.parse(unfinished.folder)) -> PeerInterruption.FOLDER
                        else -> null
                    }
                    publish(reason?.detail ?: if (unfinished != null) "Downloads paused. Resume when ready." else "",
                        reason = reason)
                } catch (_: Exception) {
                    mutableView.value = SoulseekDownloadView(detail = "Could not read the saved Soulseek queue.", readFailed = true)
                }
            }
        }
    }

    @Synchronized
    fun enqueue(context: Context, login: SoulseekLogin, tracks: List<JSONObject>, folder: Uri): String {
        check(forgetting == null && signedIn?.matches(login) == true)
        require(tracks.size in 1..100 && tracks.all(::canDownloadSoulseekTrack))
        val id = UUID.randomUUID().toString()
        val job = Batch(id, folder.toString(), tracks, login.seal(id), owner = login.owner)
        queue.add(context, QueuedPeerBatch(id, tracks.map { it.trackName() }, encode(job)))
        return id
    }

    fun removeQueued(context: Context, id: String) = queue.remove(context, id)

    @Synchronized
    private fun claimNext(context: Context, session: SoulseekSession?, playId: String?): Start? {
        if (!view.value.loaded || view.value.unfinished || active != null || forgetting != null) return null
        val head = queue.claim() ?: return null
        val owned = session?.takeIf { it.engine.retain() }
        return Start(head, owned, metered = allowMetered(context), play = head.id == playId)
    }

    @Synchronized
    fun startNext(context: Context, session: SoulseekSession? = null, playId: String? = null): Boolean {
        val request = claimNext(context, session, playId) ?: return false
        return launch(context, request)
    }

    @Synchronized
    fun resume(context: Context, folder: Uri? = null, allowMeteredOnce: Boolean = false): Boolean {
        if (!view.value.unfinished || active != null || forgetting != null) return false
        return launch(context, Start(folder = folder, metered = allowMeteredOnce || allowMetered(context)))
    }

    private fun prepare(request: Start) {
        pending = request
        active = request.cancel
        mutableView.value = request.queued?.let { job ->
            SoulseekDownloadView(loaded = true, running = true, total = job.names.size,
                names = job.names, detail = "Preparing download…")
        } ?: view.value.copy(running = true, detail = "Preparing download…", reason = null)
    }

    private fun launch(context: Context, request: Start): Boolean {
        val previous = view.value
        prepare(request)
        return try {
            ContextCompat.startForegroundService(context, Intent(context, SoulseekDownloadService::class.java))
            true
        } catch (_: Exception) {
            pending = null
            active = null
            request.queued?.let { queue.release(it.id) }
            request.session?.let { worker.execute { it.engine.close() } }
            mutableView.value = previous.copy(detail = "Could not start downloads. Try again.")
            false
        }
    }

    fun pause() { active?.cancel() }

    @Synchronized
    fun runPending(context: Context, reuse: SoulseekSession?, notify: (String) -> Unit,
        finish: (SoulseekSession?, Boolean) -> Unit): CancelScope? {
        val request = pending ?: claimNext(context, reuse, null)?.also(::prepare) ?: return null
        pending = null
        val app = context.applicationContext
        worker.execute {
            var engine = request.session?.engine
            var playback: DownloadedAlbumPlayback? = null
            var importedFolder: Uri? = null
            var shape = "Downloads paused."
            var completed = false
            var reason: PeerInterruption? = null
            var login: SoulseekLogin? = null
            try {
                request.cancel.checkActive()
                request.queued?.let { job ->
                    val next = decode(job.payload)
                    check(next.id == job.id)
                    commit(app, next)
                }
                var current = checkNotNull(batch)
                queue.promoted(app, current.id)
                val savedAccount = runCatching { current.account() }.getOrNull()
                val owner = current.owner ?: savedAccount?.owner
                val account = signedIn?.takeIf { it.owner == owner } ?: savedAccount
                if (account == null || account.owner != owner || selectedOwner?.let { it != owner } == true) {
                    throw PeerDownloadInterrupted(PeerInterruption.ACCOUNT)
                }
                val folder = request.folder ?: Uri.parse(current.folder)
                checkPeerFolder(app, folder)
                if (folder.toString() != current.folder) {
                    current = current.copy(folder = folder.toString())
                    commit(app, current)
                }
                if (current.owner == null || savedAccount?.matches(account) != true) {
                    current = current.copy(owner = account.owner, secret = account.seal(current.id))
                    commit(app, current)
                }
                if (request.session?.login?.matches(account) != true) {
                    engine?.close()
                    engine = null
                }
                login = account
                fun checkNetwork() = checkPeerNetwork(app, request.metered, account.fixturePort != 0)
                request.cancel.checkActive()
                checkNetwork()
                if (engine == null) {
                    val connection = account.open(app)
                    engine = connection
                    val stop = request.cancel.watch(connection::cancel)
                    try { connection.request("login") } finally { stop() }
                }
                val client = checkNotNull(engine)
                mutableSession.value = SoulseekSession(client, account)
                val album = current.tracks.size > 1
                var attachPlayback = request.play
                for (index in current.saved.size until current.tracks.size) {
                    val track = current.tracks[index]
                    val id = current.job(index)
                    val saved = downloadSoulseekTrack(app, client, track, id, folder, request.cancel, ::checkNetwork) { progress ->
                        val detail = if (album) "Track ${index + 1} of ${current.tracks.size} · $progress" else progress
                        publish(detail, running = true)
                        notify(detail)
                    }
                    importedFolder = folder
                    current = current.withSaved(saved)
                    commit(app, current)
                    runCatching {
                        WebDownloadQueue.get(app).recordPeerTracks(current.folder, PeerSource.SOULSEEK,
                            listOf(track.trackName() to saved.toString()))
                    }.onFailure {
                        app.mainExecutor.execute { LocalLibrary.showNotice("Track saved, but Downloads history could not be updated.") }
                    }
                    publish("Saved ${current.saved.size} of ${current.tracks.size}", running = true)
                    File(staging(app), id).deleteRecursively()
                    if (attachPlayback && !request.cancel.cancelled) {
                        if (album) attachPlayback = runCatching {
                            val player = playback ?: DownloadedAlbumPlayback(app).also { playback = it }
                            player.queue(saved, track.trackName().substringBeforeLast('.').ifBlank { "Downloaded audio" }, request.cancel)
                        }.getOrDefault(false)
                        else app.mainExecutor.execute {
                            if (!request.cancel.cancelled) playSavedDownload(app, saved.toString())
                        }
                    }
                }
                shape = "Saved ${counted(current.saved.size, "tracks")} to your music folder."
                completed = true
            } catch (failure: Exception) {
                if (!request.cancel.cancelled) {
                    reason = (failure as? PeerDownloadInterrupted)?.reason
                        ?: PeerInterruption.ACCOUNT.takeIf { failure.message == "Soulseek rejected the login" }
                        ?: login?.let { peerNetworkInterruption(app, request.metered, it.fixturePort != 0) }
                    shape = reason?.detail ?: "Could not continue the Soulseek download. Try again."
                }
            } finally {
                playback?.close()
                mutableSession.value = null
                request.queued?.let { queue.release(it.id) }
                val retained = engine
                val continueQueue = completed && !request.cancel.cancelled
                val reuse = login?.let { account -> retained?.let { SoulseekSession(it, account) } }
                    .takeIf { continueQueue }
                importedFolder?.let { folder -> app.mainExecutor.execute { LocalLibrary.scanImportedFolder(app, folder) } }
                app.mainExecutor.execute {
                    synchronized(this) {
                        active = null
                        publish(shape, reason = reason)
                    }
                    try { finish(reuse, continueQueue) } finally { retained?.let { worker.execute { it.close() } } }
                }
            }
        }
        return request.cancel
    }

    fun removeUnfinished(context: Context) {
        val app = context.applicationContext
        worker.execute {
            synchronized(this) {
                if (active != null) return@synchronized
                val current = batch?.takeIf { it.unfinished } ?: return@synchronized
                try {
                    queue.promoted(app, current.id)
                    journal(app).delete()
                    if (journal(app).baseFile.exists()) error("Could not remove the journal")
                    batch = null
                    current.tracks.indices.forEach { File(staging(app), current.job(it)).deleteRecursively() }
                    publish("Removed unfinished downloads. Saved music was kept.")
                    app.mainExecutor.execute { startNext(app) }
                } catch (_: Exception) {
                    publish("Could not remove the unfinished download. Try again.", reason = view.value.reason)
                }
            }
        }
    }

    private fun needsAccount(current: Batch) =
        current.owner?.let { owner -> selectedOwner?.let { it != owner } == true ||
            (current.secret == null && signedIn?.owner != owner) } == true

    private fun publish(detail: String, running: Boolean = false, reason: PeerInterruption? = null) {
        val current = batch
        val interruption = PeerInterruption.ACCOUNT.takeIf { !running && current?.unfinished == true && needsAccount(current) }
        mutableView.value = SoulseekDownloadView(true, running, current?.saved?.size ?: 0,
            current?.tracks?.size ?: 0, current?.tracks?.map { it.trackName() }.orEmpty(),
            interruption?.detail ?: detail, reason = interruption ?: reason)
    }

    private fun encode(batch: Batch) = JSONObject().put("id", batch.id).put("folder", batch.folder)
        .put("tracks", JSONArray(batch.tracks)).put("saved", JSONArray(batch.saved))
        .put("account", batch.secret ?: JSONObject.NULL).put("owner", batch.owner ?: JSONObject.NULL)

    private fun commit(context: Context, next: Batch) {
        val value = encode(next)
        val journal = journal(context)
        val output = journal.startWrite()
        try {
            output.write(value.toString().encodeToByteArray())
            journal.finishWrite(output)
            batch = next
        } catch (failure: Exception) {
            journal.failWrite(output)
            throw failure
        }
    }

    private fun read(context: Context): Batch? {
        val file = journal(context)
        if (!file.baseFile.exists()) return null
        return decode(JSONObject(file.readFully().decodeToString()))
    }

    private fun decode(entry: JSONObject): Batch {
        val id = entry.getString("id")
        require(UUID.fromString(id).toString() == id)
        val rows = entry.getJSONArray("tracks")
        require(rows.length() in 1..100)
        val tracks = (0 until rows.length()).map(rows::getJSONObject)
        require(tracks.all(::canDownloadSoulseekTrack))
        val uris = entry.getJSONArray("saved")
        require(uris.length() <= tracks.size)
        val saved = (0 until uris.length()).map(uris::getString)
        val secret = if (entry.isNull("account")) null else entry.getString("account")
        val owner = if (entry.isNull("owner")) null else entry.getString("owner")
        require(owner == null || owner.matches(Regex("[A-Za-z0-9+/]{43}=")))
        require(if (saved.size < tracks.size) secret != null || owner != null else secret == null)
        return Batch(id, entry.getString("folder"), tracks, secret, saved, owner)
    }
}

class SoulseekDownloadService : Service() {
    private var runCancel: CancelScope? = null
    private var lastStartId = 0
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == PAUSE) {
            runCancel?.cancel()
            if (!SoulseekDownloads.view.value.running) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (runCancel != null) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Soulseek downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION, notification("Preparing download…"))
        runNext(manager)
        return START_NOT_STICKY
    }

    private fun runNext(manager: NotificationManager, reuse: SoulseekSession? = null) {
        runCancel = SoulseekDownloads.runPending(this, reuse, { detail ->
            manager.notify(NOTIFICATION, notification(detail))
        }) { session, completed ->
            if (!stopping && completed) runNext(manager, session)
            else {
                runCancel = null
                stopSelfResult(lastStartId)
            }
        }
        if (runCancel == null) stopSelfResult(lastStartId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopping = true
        runCancel?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        runCancel?.cancel()
        super.onDestroy()
    }

    private fun notification(detail: String): Notification {
        val show = activeDownloadsIntent(this)
        val pause = Intent(this, SoulseekDownloadService::class.java).setAction(PAUSE)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Soulseek downloads").setContentText(detail).setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 510, show, flags))
            .addAction(Notification.Action.Builder(null, "Pause", PendingIntent.getService(this, 511, pause, flags)).build())
            .build()
    }

    private companion object {
        const val CHANNEL = "soulseek-transfers"
        const val NOTIFICATION = 6081
        const val PAUSE = "soulseek-pause"
    }
}
