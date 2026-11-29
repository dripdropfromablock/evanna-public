package com.evanna.player.soulseek

import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.evanna.player.library.LocalLibrary
import com.evanna.player.MainActivity
import com.evanna.player.playback.PlaybackRuntime
import com.evanna.player.playback.PlaybackService
import com.evanna.player.playback.UsbPlaybackState
import com.evanna.player.playback.PlayerUiProbe
import com.evanna.player.webmusic.PeerInterruption
import com.evanna.player.webmusic.activeDownloadsIntent
import com.evanna.player.webmusic.peerFixtureNetwork
import com.evanna.player.webmusic.searchMusicFolder
import com.google.common.util.concurrent.ListenableFuture
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.DeflaterOutputStream
import kotlin.concurrent.thread

@UnstableApi
internal object SoulseekDownloadProbe {
    private val testPackages = setOf("com.evanna.player.sourcesqa", "com.evanna.player.dev")

    fun loginStorage(instrumentation: Instrumentation): String {
        val app = instrumentation.targetContext
        check(app.packageName.endsWith(".sourcesqa"))
        val store = RememberedSoulseek(app)
        check(store.read() == null)
        val fixture = SoulseekLogin("fixture-remembered", "fixture-secret", 2416)
        try {
            store.write(fixture)
            val reopened = RememberedSoulseek(app)
            check(reopened.read()?.matches(fixture) == true)
            val sealed = java.io.File(app.noBackupFilesDir, "soulseek-login").readText()
            check(fixture.user !in sealed && fixture.password !in sealed)
            check(runCatching { SoulseekLogin.unseal("different-job", sealed) }.isFailure)
            reopened.clear()
            check(RememberedSoulseek(app).read() == null)
            java.io.File(app.noBackupFilesDir, "soulseek-login").writeText(fixture.seal("stale-key-record"))
            check(reopened.read() == null)
            check(!java.io.File(app.noBackupFilesDir, "soulseek-login").exists())
        } finally { store.clear() }
        return "The disposable remembered login survived reopening with its own encrypted record context. Forget removed it."
    }

    private fun fillField(ui: PlayerUiProbe.Driver, label: String, text: String, shell: (String) -> String) {
        require(text.matches(Regex("[a-z -]+")))
        var field: AccessibilityNodeInfo? = null
        ui.await("Could not find $label") {
            field = ui.find { it.isVisibleToUser && (it.contentDescription?.toString() == label || it.text?.toString() == label) }
            field != null
        }
        val node = checkNotNull(field)
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val editable = generateSequence(node) { it.parent }.firstOrNull {
            it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        }
        if (editable?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments) != true) {
            val bounds = Rect().also(node::getBoundsInScreen)
            shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
            shell("input text ${text.replace(" ", "%s")}")
        }
    }

    fun searchOptions(instrumentation: Instrumentation): String {
        val context = instrumentation.targetContext
        check(context.packageName in testPackages)
        val ui = PlayerUiProbe.Driver(instrumentation)
        val audio = instrumentation.context.assets.open("decoder-seek/seek.flac").use { it.readBytes() }
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.reader().readText() }
        fun fill(label: String, text: String) = fillField(ui, label, text, ::shell)
        LoopbackPeer(audio, false, 0, 0, searchOptions = true).use { fixture ->
            val activity = instrumentation.startActivitySync(
                Intent(context, SoulseekEngineActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(SoulseekEngineActivity.FIXTURE_PORT, fixture.port)
            )
            try {
                fill("Soulseek username", "fixture-user")
                fill("Soulseek password", "fixture-password")
                ui.click("Connect")
                ui.await("Login did not finish") { ui.visible("Connected. Your account shares zero files.") }
                fill("Artist, album or song", "trilogy")
                ui.click("Search peers")
                ui.await("Bare query did not show the empty state") {
                    fixture.checkHealthy()
                    ui.visible("No peers replied to this search. Try a track title.")
                }
                ui.click("Search options")
                fill("Artist name", "the weeknd")
                fill("Album title", "trilogy")
                ui.click("Search peers")
                ui.revealForward("3 files returned.")
                ui.revealBackward("Hide search options")
                ui.click("Hide search options")
                ui.click("Filters")
                ui.revealForward("Filter files or folders")
                fill("Filter files or folders", "wicked")
                ui.revealForward("2 files returned.")
                ui.revealBackward("Albums")
                ui.click("Albums")
                ui.revealForward("2 album folders")
                ui.revealForward("Trilogy [FLAC]")
                ui.revealForward("Trilogy [MP3]")
                ui.revealBackward("Hide filters")
                ui.click("Hide filters")
                ui.revealBackward("View downloads")
                ui.await("Filters did not collapse") { ui.refreshAccessibility(); ui.visible("Filters") }
                instrumentation.uiAutomation.takeScreenshot()?.let { screenshot ->
                    val image = java.io.File(context.cacheDir, "soulseek-search-layout.png")
                    image.outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    screenshot.recycle()
                }
                ui.click("Filters")
                ui.revealBackward("Open upload slots only")
                ui.click("Open upload slots only")
                ui.revealForward("1 album folder")
                ui.revealForward("Trilogy [FLAC]")
                ui.revealBackward("MP3")
                ui.click("MP3")
                ui.revealForward("No files match these filters.")
                ui.revealBackward("FLAC")
                ui.click("FLAC")
                ui.revealForward("1 album folder")
                ui.revealForward("Trilogy [FLAC]")
                ui.click("Trilogy [FLAC]")
                ui.revealForward("2 tracks selected")
                ui.revealForward("02 Wicked Games.flac")
                ui.revealBackward("Search options")
                ui.click("Search options")
                ui.revealBackward("View downloads")
                ui.revealForward("Track title")
                fill("Track title", "wicked games")
                ui.await("The entered track title did not appear") {
                    ui.refreshAccessibility()
                    ui.find { it.isEditable && it.text?.toString() == "wicked games" } != null
                }
                ui.click("Search peers")
                ui.revealBackward("Search peers")
                ui.await("The track query did not finish") {
                    fixture.checkHealthy()
                    ui.refreshAccessibility()
                    fixture.queries.size == 3 && ui.find {
                        it.isEnabled && it.isVisibleToUser && it.text?.toString() == "Search peers"
                    } != null
                }
                ui.click("Tracks")
                ui.revealForward("1 file returned.")
                ui.revealForward("02 Wicked Games.flac")
                fixture.checkHealthy()
                check(fixture.queries.toList() == listOf("trilogy", "the weeknd trilogy", "the weeknd trilogy wicked games"))
            } catch (failure: Throwable) {
                val window = mutableListOf<String>()
                ui.find { node -> node.text?.toString()?.let(window::add); false }
                throw IllegalStateException("${failure.message}; screen: ${window.take(20).joinToString()}", failure)
            } finally { instrumentation.runOnMainSync { activity.finish() } }
        }
        return "PASS: no-reply search showed the empty state, artist and album found late replies, keyword, format and slot filters narrowed existing files, album folders grouped tracks, and a track query narrowed the search."
    }

    fun rememberedFlow(instrumentation: Instrumentation, port: Int): String {
        val app = instrumentation.targetContext
        check(app.packageName == "com.evanna.player.sourcesqa")
        require(port in 1024..65535)
        val ui = PlayerUiProbe.Driver(instrumentation)
        val store = RememberedSoulseek(app)
        val audio = instrumentation.context.assets.open("decoder-seek/seek.flac").use { it.readBytes() }
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).use { it.reader().readText() }
        fun open(query: String? = null) = instrumentation.startActivitySync(
            Intent(app, SoulseekEngineActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(SoulseekEngineActivity.FIXTURE_PORT, port)
                .putExtra(SoulseekEngineActivity.SEARCH_QUERY, query),
        )
        fun close(activity: android.app.Activity) {
            instrumentation.runOnMainSync { activity.finish() }
            ui.await("The Soulseek screen did not close") { activity.isDestroyed }
        }
        val label = "Remember login on this device"
        @Suppress("DEPRECATION")
        fun checked() = ui.find { node ->
            node.isVisibleToUser && node.text?.toString() == label
        }?.let { node -> generateSequence(node) { it.parent }.firstOrNull { it.isCheckable } }?.isChecked
        check(store.read() == null)
        try {
            LoopbackPeer(audio, false, 6, port).use { fixture ->
                val main = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                instrumentation.waitForIdleSync()
                check(fixture.logins.get() == 0)
                val activity = open()
                ui.await("Remember-login default was unavailable") { checked() == false }
                fillField(ui, "Soulseek username", "fixture-user", ::shell)
                fillField(ui, "Soulseek password", "fixture-password", ::shell)
                ui.click(label)
                ui.await("Remember-login did not toggle") { checked() == true }
                ui.click("Connect")
                ui.await("Remembered sign-in failed") { fixture.checkHealthy(); ui.visible("Connected. Your account shares zero files.") }
                check(store.read()?.matches(SoulseekLogin("fixture-user", "fixture-password", port)) == true)
                check(fixture.logins.get() == 1)
                close(activity)
                close(main)
            }
            val query = "remembered fixture"
            val offline = open(query)
            ui.await("Offline sign-in did not offer Retry") {
                ui.visible("Could not connect to Soulseek. Check your connection and try again.") && ui.visible("Retry")
            }
            check(store.read() != null)
            LoopbackPeer(audio, false, 0, port).use { fixture ->
                ui.click("Retry")
                ui.await("The submitted query did not reach native search") {
                    fixture.checkHealthy()
                    ui.visible(fixture.names.single())
                }
                check(fixture.logins.get() == 1 && fixture.queries.toList() == listOf(query))
                check(!offline.intent.hasExtra(SoulseekEngineActivity.SEARCH_QUERY))
                close(offline)
            }
            LoopbackPeer(audio, false, 6, port, rejectLogin = true).use { fixture ->
                val rejected = open()
                try {
                    ui.await("Rejected saved login did not fall back to sign-in") {
                        fixture.checkHealthy()
                        ui.visible("Soulseek rejected the saved login. Sign in again.") && checked() == false
                    }
                } catch (failure: IllegalStateException) {
                    throw IllegalStateException(
                        "Rejected login: connections=${fixture.logins.get()}, retry=${ui.visible("Retry")}, " +
                            "remember checked=${checked()}, stored=${store.read() != null}",
                        failure,
                    )
                }
                check(fixture.logins.get() == 1 && store.read() == null)
                close(rejected)
            }
        } finally { store.clear() }
        return "PASS: ordinary launch made no peer connection. Opt-in survived screen exit. Offline Retry kept it and sent the submitted search once. Rejected credentials cleared the login and restored manual sign-in."
    }

    fun run(instrumentation: Instrumentation, album: Boolean, phase: Int = 0, serverPort: Int = 0): String {
        val context = instrumentation.targetContext
        check(context.packageName in testPackages) { "Use an isolated debug build." }
        val audio = instrumentation.context.assets.open("decoder-seek/seek.flac").use { it.readBytes() }
        if (phase != 0) require(serverPort in 1024..65535)
        if (phase == 2 || phase == 4) return recover(instrumentation, audio, serverPort, phase)
        if (phase == 7 || phase == 8) return recoverAfterSignOut(instrumentation, audio, serverPort, phase == 7)
        if (phase == 5) {
            val store = RememberedSoulseek(context)
            if (store.read()?.matches(SoulseekLogin("fixture-user", "fixture-password", serverPort)) == true) store.clear()
        }
        val folderName = "EvannaProbe-${UUID.randomUUID().toString().take(8)}"
        val folderPath = "/sdcard/Music/$folderName"
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).use { it.reader().readText() }
        shell("mkdir -p $folderPath")
        val ui = PlayerUiProbe.Driver(instrumentation)
        LoopbackPeer(audio, album, phase, serverPort).use { fixture ->
            val activity = instrumentation.startActivitySync(
                Intent(context, SoulseekEngineActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(SoulseekEngineActivity.FIXTURE_PORT, fixture.port)
                    .putExtra(SoulseekEngineActivity.FIXTURE_FOLDER, folderName)
            )
            var connection: ListenableFuture<MediaController>? = null
            fun connectPlayer(): MediaController {
                instrumentation.runOnMainSync {
                    connection = MediaController.Builder(context,
                        SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
                }
                return checkNotNull(connection).get(10, TimeUnit.SECONDS)
            }
            fun playingWithoutTestController(minimumPositionUs: Long = 0): Boolean =
                PlaybackRuntime.diagnosticSnapshot()?.let { snapshot ->
                    snapshot.state == UsbPlaybackState.PLAYING && snapshot.positionUs >= minimumPositionUs
                } == true

            lateinit var controller: MediaController
            try {
                if (album) {
                    controller = connectPlayer()
                    lateinit var output: ListenableFuture<SessionResult>
                    instrumentation.runOnMainSync {
                        controller.stop()
                        output = controller.sendCustomCommand(SessionCommand(PlaybackService.OPEN_ANDROID, Bundle.EMPTY), Bundle.EMPTY)
                    }
                    check(output.get(10, TimeUnit.SECONDS).resultCode == SessionResult.RESULT_SUCCESS)
                }
                fun awaitPlayer(message: String, condition: MediaController.() -> Boolean) = ui.await(message) {
                    fixture.checkHealthy()
                    var ready = false
                    instrumentation.runOnMainSync { ready = controller.condition() }
                    ready
                }
                fun finishPlayingTrack() {
                    instrumentation.runOnMainSync {
                        check(controller.duration > 1000)
                        controller.seekTo(controller.duration - 400)
                    }
                }
                fun awaitByteProgress(trackIndex: Int) = ui.await("Byte progress missing for track $trackIndex") {
                    fixture.checkHealthy()
                    val label = if (album) "Track $trackIndex of ${fixture.names.size} · Downloading " else "Downloading "
                    ui.find { node -> node.isVisibleToUser &&
                        (node.text?.toString()?.takeIf { it.startsWith(label) }
                            ?.removePrefix(label)?.substringBefore(' ')?.toLongOrNull() ?: 0) > 0
                    } != null
                }
                fun fill(label: String, text: String) = fillField(ui, label, text, ::shell)
                fill("Soulseek username", "fixture-user")
                fill("Soulseek password", "fixture-password")
                if (phase == 5) ui.click("Remember login on this device")
                ui.click("Connect")
                ui.await("Login did not finish") { ui.visible("Connected. Your account shares zero files.") }
                fill("Artist, album or song", "fixture")
                ui.click("Search peers")
                ui.await("Fixture track missing") { fixture.checkHealthy(); ui.visible(fixture.names.last()) }
                ui.revealBackward("Settings")
                ui.click("Settings")
                ui.revealBackward("Music folder")
                ui.click("Music folder")
                selectFolder(ui, folderName, ::shell)
                ui.await("The selected music folder was not granted to Evanna") {
                    searchMusicFolder(context)?.let { DocumentsContract.getTreeDocumentId(it).endsWith("/$folderName") } == true
                }
                ui.revealBackward("Hide settings")
                ui.click("Hide settings")
                if (album) {
                    ui.clickDescription("More options for ${fixture.names.last()}")
                    ui.click("Browse album")
                    ui.await("Album selection did not open") { fixture.checkHealthy(); ui.visible("3 tracks selected") }
                    if (phase != 5) {
                        ui.clickDescription("Include ${fixture.names.first()}")
                        ui.revealBackward("2 tracks selected")
                        ui.clickDescription("Include ${fixture.names.first()}")
                        ui.revealBackward("3 tracks selected")
                    }
                    ui.click("Download & Play album")
                } else ui.clickDescription("Download & Play ${fixture.names.single()}")
                ui.await("Queue status missing") {
                    fixture.checkHealthy()
                    ui.visible(if (album) "Track 1 of 3 · Waiting for peer…" else "Waiting for peer…")
                }
                fixture.startTransfer.countDown()
                awaitByteProgress(1)
                if (album) instrumentation.runOnMainSync { check(!controller.isPlaying) { "Playback started on an incomplete track" } }
                else check(!playingWithoutTestController()) { "Playback started on an incomplete track" }
                check(shell("ls -A $folderPath").isBlank()) { "An incomplete file was published" }
                fixture.finishTransfers[0].countDown()
                if (!album) {
                    ui.await("The complete track was not saved") {
                        fixture.checkHealthy()
                        SoulseekDownloads.view.value.saved == 1
                    }
                    ui.await("The saved track never started playback in Downloads") {
                        playingWithoutTestController(minimumPositionUs = 300_000)
                    }
                    controller = connectPlayer()
                }
                awaitPlayer("The saved track did not play through Evanna") {
                    isPlaying && currentMediaItemIndex == 0 && mediaItemCount == 1 && currentPosition >= 300
                }
                if (album) {
                    awaitByteProgress(2)
                    var firstPosition = 0L
                    instrumentation.runOnMainSync { firstPosition = controller.currentPosition }
                    awaitPlayer("The first track stopped advancing during the stalled download") {
                        isPlaying && currentMediaItemIndex == 0 && currentPosition > firstPosition + 250
                    }
                    if (phase == 1 || phase == 3 || phase == 5) {
                        if (phase == 3 || phase == 5) {
                            ui.clickDescription("Back")
                            ui.await("Peer-to-peer did not reopen") { ui.heading("Peer-to-peer") }
                            ui.click("Soulseek")
                            ui.click("Use active Soulseek session")
                            fill("Artist, album or song", "fixture-queue")
                            ui.click("Search peers")
                            ui.await("The active session did not return another track") {
                                fixture.checkHealthy()
                                ui.visible(LoopbackPeer.QUEUED)
                            }
                            ui.clickDescription("Add to queue ${LoopbackPeer.QUEUED}")
                            ui.await("The second Soulseek batch did not appear in Queued") {
                                ui.heading("Queued") && ui.visible(LoopbackPeer.QUEUED)
                            }
                        }
                        if (phase == 5) {
                            val staging = SoulseekDownloads.staging(context)
                            val partial = staging.walkTopDown().single { it.name.endsWith(".part") }
                            val received = partial.length()
                            check(received > 0)
                            val journal = staging.parentFile!!.resolve("batch.json")
                            val waiting = staging.parentFile!!.resolve("waiting.json")
                            val before = org.json.JSONObject(journal.readText())
                            val queued = SoulseekDownloads.waiting.value.single().id
                            check(RememberedSoulseek(context).read() != null)
                            ui.clickDescription("Back")
                            ui.await("Peer-to-peer did not reopen for sign-out") { ui.heading("Peer-to-peer") }
                            ui.click("Soulseek")
                            ui.click("Use active Soulseek session")
                            ui.click("Settings")
                            ui.click("Sign out and forget")
                            ui.await("Sign-out did not pause the live download") {
                                !SoulseekDownloads.view.value.running && SoulseekDownloads.view.value.saved == 1 &&
                                    ui.visible("Signed out. Saved music and download progress were kept.")
                            }
                            val signedOutJournal = journal.readText()
                            val after = org.json.JSONObject(signedOutJournal)
                            val queue = org.json.JSONArray(waiting.readText()).getJSONObject(0)
                            check(after.isNull("account") && queue.getJSONObject("batch").isNull("account"))
                            check(after.getString("id") == before.getString("id") && queue.getString("id") == queued)
                            check(after.getJSONArray("saved").toString() == before.getJSONArray("saved").toString())
                            check(partial.length() == received && RememberedSoulseek(context).read() == null)
                            val completed = Uri.parse(after.getJSONArray("saved").getString(0))
                            check(context.contentResolver.openInputStream(completed)?.use { it.readBytes().contentEquals(audio) } == true)
                            fixture.close()
                            LoopbackPeer(audio, false, 6, fixture.port, user = "another-user").use { other ->
                                val otherActivity = instrumentation.startActivitySync(Intent(context, SoulseekEngineActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                                    .putExtra(SoulseekEngineActivity.FIXTURE_PORT, other.port))
                                fill("Soulseek username", "another-user")
                                fill("Soulseek password", "fixture-password")
                                ui.click("Connect")
                                ui.await("The alternate account did not authenticate") {
                                    other.checkHealthy(); ui.visible("Connected. Your account shares zero files.")
                                }
                                ui.click("View downloads")
                                ui.await("The alternate account was offered resume") {
                                    otherActivity.isDestroyed && ui.visible("Sign in to Soulseek") &&
                                        ui.visible(PeerInterruption.ACCOUNT.detail) && !ui.visible("Resume downloads")
                                }
                                check(other.logins.get() == 1) { "The alternate account opened an extra connection" }
                                check(partial.length() == received) { "Sign-out allowed more bytes into the partial file" }
                                check(journal.readText() == signedOutJournal) { "The alternate account modified the signed-out job" }
                            }
                            return "PASS: signed out during an active album with one complete track and a second waiting batch. " +
                                "Both job credentials and saved login were cleared. Saved audio and $received received bytes survived. " +
                                "The alternate account was directed to matching-account sign-in."
                        }
                        ui.click("Library")
                        ui.await("Downloads screen did not close while the service was running") {
                            activity.isDestroyed && !ui.heading("Downloads") && SoulseekDownloads.view.value.running
                        }
                        fixture.finishTransfers[1].countDown()
                        ui.await("The background download did not become interrupted") {
                            fixture.checkHealthy()
                            SoulseekDownloads.view.value.let { !it.running && it.saved == 1 && it.total == 3 }
                        }
                        // Downloads can reuse MainActivity, so wait for the screen instead of activity creation.
                        context.startActivity(activeDownloadsIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ui.await("The disconnected peer did not show a retry action") {
                            ui.visible(PeerInterruption.PEER.detail) && ui.visible("Resume downloads")
                        }
                        check(SoulseekDownloads.staging(context).walkTopDown().single { it.name.endsWith(".part") }
                            .length() == fixture.interruptedBytes.toLong()) { "The interrupted transfer lost received bytes" }
                        val saved = checkNotNull(searchMusicFolder(context))
                        val document = DocumentsContract.buildDocumentUriUsingTree(saved,
                            DocumentsContract.getTreeDocumentId(saved) + "/" + fixture.names.first())
                        check(context.contentResolver.openInputStream(document)?.use { it.readBytes().contentEquals(audio) } == true)
                        return "PASS: closed Downloads, kept receiving in the foreground service, " +
                            "then interrupted track two at ${fixture.interruptedBytes} bytes with track one already saved." +
                            if (phase == 3) " A second batch was queued through the same live account." else ""
                    }
                    finishPlayingTrack()
                    awaitPlayer("Evanna did not wait at the end of the first track") {
                        playbackState == Player.STATE_ENDED && currentMediaItemIndex == 0 && mediaItemCount == 1
                    }
                    fixture.finishTransfers[1].countDown()
                    awaitPlayer("Evanna did not continue automatically with track two") {
                        isPlaying && currentMediaItemIndex == 1 && mediaItemCount == 2 && currentPosition >= 300
                    }
                    awaitByteProgress(3)
                    val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
                    val watchPlaying = object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            if (!isPlaying) interrupted.set(true)
                        }
                    }
                    instrumentation.runOnMainSync { controller.addListener(watchPlaying) }
                    fixture.finishTransfers[2].countDown()
                    awaitPlayer("The third completed track was not appended during playback") {
                        isPlaying && currentMediaItemIndex == 1 && mediaItemCount == 3
                    }
                    instrumentation.runOnMainSync { controller.removeListener(watchPlaying) }
                    check(!interrupted.get()) { "Appending the completed third track interrupted playback" }
                    finishPlayingTrack()
                    awaitPlayer("Playback did not advance to track three") {
                        isPlaying && currentMediaItemIndex == 2 && currentPosition >= 300
                    }
                }
                val folder = checkNotNull(searchMusicFolder(context))
                fixture.names.forEachIndexed { index, name ->
                    val documentId = DocumentsContract.getTreeDocumentId(folder) + "/" + name
                    val uri = DocumentsContract.buildDocumentUriUsingTree(folder, documentId)
                    check(context.contentResolver.openInputStream(uri)?.use { it.readBytes().contentEquals(audio) } == true)
                    ui.await("The saved track did not appear in Library: $name") {
                        LocalLibrary.database(context).playlistFiles(documentId = documentId)
                            .any { it.available && Uri.parse(it.uri) == uri }
                    }
                    lateinit var details: ListenableFuture<SessionResult>
                    instrumentation.runOnMainSync {
                        val id = controller.getMediaItemAt(index).mediaId
                        details = controller.sendCustomCommand(SessionCommand(PlaybackService.ARTWORK_SOURCE, Bundle.EMPTY),
                            Bundle().apply { putString(PlaybackService.QUEUE_ID, id) })
                    }
                    check(details.get(10, TimeUnit.SECONDS).extras.getString(PlaybackService.FILE_URI) == uri.toString()) {
                        "Wrong track in the queue at index $index"
                    }
                }
                if (album) return "PASS: selected three album tracks, played track one while track two was incomplete, " +
                    "waited at the end, resumed on track two, and appended track three without interrupting playback. " +
                    "Saved exact copies in Library and verified queue order."
                return "PASS: UI found the FLAC, saved and indexed an exact copy, and started Android playback " +
                    "from the shared Downloads page."
            } catch (failure: Throwable) {
                val window = mutableListOf<String>()
                ui.find { node -> node.text?.toString()?.let(window::add); false }
                throw IllegalStateException("${failure.message}; screen: ${window.take(25).joinToString()}", failure)
            } finally {
                instrumentation.runOnMainSync {
                    connection?.let { future ->
                        if (future.isDone) runCatching { future.get().pause() }
                        MediaController.releaseFuture(future)
                    }
                    activity.finish()
                }
            }
        }
    }

    private fun recoverAfterSignOut(instrumentation: Instrumentation, audio: ByteArray, port: Int,
        signedOut: Boolean): String {
        val app = instrumentation.targetContext
        val ui = PlayerUiProbe.Driver(instrumentation)
        val folder = checkNotNull(searchMusicFolder(app))
        val part = SoulseekDownloads.staging(app).walkTopDown().single { it.name.endsWith(".part") }
        val received = part.length()
        check(received in 1 until audio.size.toLong())
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).use { it.reader().readText() }
        LoopbackPeer(audio, true, 7, port, recoveryOffset = received).use { fixture ->
            val downloads = instrumentation.startActivitySync(activeDownloadsIntent(app)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            try {
                ui.await("Signed-out progress did not survive restart") {
                    ui.visible(if (signedOut) "Sign in to Soulseek" else "Resume downloads") &&
                        ui.visible("Soulseek · 1 of 3 saved") &&
                        SoulseekDownloads.waiting.value.singleOrNull()?.names == listOf(LoopbackPeer.QUEUED)
                }
                check(fixture.logins.get() == 0)
                val account = instrumentation.startActivitySync(Intent(app, SoulseekEngineActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(SoulseekEngineActivity.FIXTURE_PORT, port))
                fillField(ui, "Soulseek username", "fixture-user", ::shell)
                fillField(ui, "Soulseek password", "fixture-password", ::shell)
                ui.click("Connect")
                ui.await("The original account did not sign in") {
                    fixture.checkHealthy(); ui.visible("Connected. Your account shares zero files.")
                }
                ui.click("View downloads")
                ui.await("Matching-account resume was unavailable") { account.isDestroyed && ui.visible("Resume downloads") }
                peerFixtureNetwork = PeerInterruption.METERED
                ui.click("Resume downloads")
                try {
                    ui.await("Metered policy did not stop the initial attempt") {
                        fixture.checkHealthy()
                        val state = SoulseekDownloads.view.value
                        !state.running && state.reason == PeerInterruption.METERED
                    }
                    check(fixture.logins.get() == 1 && part.length() == received)
                    instrumentation.waitForIdleSync()
                    ui.refreshAccessibility()
                    if (!ui.visible("Resume on metered network")) {
                        ui.click("Finished")
                        ui.click("Active")
                    }
                    ui.click("Resume on metered network")
                } catch (failure: IllegalStateException) {
                    val state = SoulseekDownloads.view.value
                    val labels = mutableListOf<String>()
                    ui.find { node -> node.text?.toString()?.let(labels::add); false }
                    throw IllegalStateException(
                        "Metered attempt: running=${state.running}, reason=${state.reason}, " +
                            "login count=${fixture.logins.get()}, metered preference=${SoulseekDownloads.allowMetered(app)}. " +
                            "Screen: ${labels.take(25).joinToString()}",
                        failure,
                    )
                }
                ui.await("Album did not finish or metered override escaped its attempt") {
                    fixture.checkHealthy()
                    SoulseekDownloads.view.value.let { !it.running && it.saved == 0 && it.total == 1 &&
                        it.reason == PeerInterruption.METERED && it.names == listOf(LoopbackPeer.QUEUED) }
                }
                check(fixture.logins.get() == 2 && fixture.resumedOffset.get() == received)
                check(!SoulseekDownloads.allowMetered(app))
                val root = DocumentsContract.getTreeDocumentId(folder)
                fixture.names.forEach { name ->
                    val uri = DocumentsContract.buildDocumentUriUsingTree(folder, "$root/$name")
                    check(app.contentResolver.openInputStream(uri)?.use { it.readBytes().contentEquals(audio) } == true)
                }
            } finally {
                peerFixtureNetwork = null
                instrumentation.runOnMainSync { downloads.finish() }
            }
        }
        val resumed = "The original account resumed at $received bytes and saved the exact album. " +
            "The next queued item paused again on metered data."
        return if (signedOut) "PASS: after force-stop the signed-out job still required its original account. $resumed"
            else "PASS: $resumed"
    }

    private fun recover(instrumentation: Instrumentation, audio: ByteArray, port: Int, phase: Int): String {
        val context = instrumentation.targetContext
        val ui = PlayerUiProbe.Driver(instrumentation)
        val savedFolder = checkNotNull(searchMusicFolder(context))
        val folderName = DocumentsContract.getTreeDocumentId(savedFolder).substringAfterLast('/')
        check(folderName.matches(Regex("EvannaProbe-[0-9a-f]{8}")))
        context.contentResolver.releasePersistableUriPermission(savedFolder,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).use { it.reader().readText() }
        LoopbackPeer(audio, true, phase, port).use { fixture ->
            val activity = instrumentation.startActivitySync(
                activeDownloadsIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            lateinit var connection: ListenableFuture<MediaController>
            instrumentation.runOnMainSync {
                val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
                connection = MediaController.Builder(context, token).buildAsync()
            }
            val controller = connection.get(10, TimeUnit.SECONDS)
            val played = java.util.concurrent.atomic.AtomicBoolean(false)
            val watch = object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) played.set(true) }
            }
            try {
                instrumentation.runOnMainSync {
                    check(!controller.isPlaying) { "Playback resumed on app startup" }
                    controller.addListener(watch)
                }
                ui.await("The restarted app did not restore the incomplete album") {
                    ui.heading("Needs attention") && ui.visible("Soulseek · 1 of 3 saved") &&
                        ui.visible(PeerInterruption.FOLDER.detail) && ui.visible("Choose folder")
                }
                if (phase == 4) ui.await("The queued Soulseek batch did not survive force-stop") {
                    ui.heading("Queued") && SoulseekDownloads.waiting.value.singleOrNull()?.names == listOf(LoopbackPeer.QUEUED)
                }
                ui.click("Choose folder")
                selectFolder(ui, folderName, ::shell, returnLabel = "Downloads")
                ui.await("The restarted download did not resume from the recorded byte offset") {
                    fixture.checkHealthy()
                    fixture.resumedOffset.get() == fixture.interruptedBytes.toLong()
                }
                ui.await("The resumed album did not finish") {
                    fixture.checkHealthy()
                    SoulseekDownloads.view.value.let {
                        val total = if (phase == 4) 1 else 3
                        !it.running && it.saved == total && it.total == total
                    }
                }
                val folder = checkNotNull(searchMusicFolder(context))
                val root = DocumentsContract.getTreeDocumentId(folder)
                val expected = fixture.names + listOf(LoopbackPeer.QUEUED).takeIf { phase == 4 }.orEmpty()
                expected.forEach { name ->
                    val id = "$root/$name"
                    val uri = DocumentsContract.buildDocumentUriUsingTree(folder, id)
                    check(context.contentResolver.openInputStream(uri)?.use { it.readBytes().contentEquals(audio) } == true)
                    ui.await("Recovered file missing from Library: $name") {
                        LocalLibrary.database(context).playlistFiles(documentId = id).any { it.available }
                    }
                }
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, root)
                val names = context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null, null, null)?.use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
                check(names?.sorted() == expected.sorted()) { "Recovery published a duplicate or a staging file" }
                instrumentation.runOnMainSync { check(!controller.isPlaying) }
                check(!played.get()) { "Recovery started playback unexpectedly" }
                return "PASS: a fresh app process restored one saved track, resumed track two at ${fixture.resumedOffset.get()} bytes " +
                    "from the same peer, saved ${expected.size} exact files without duplicates, and never started playback." +
                    if (phase == 4) " The queued batch finished automatically on the same connection." else ""
            } finally {
                instrumentation.runOnMainSync {
                    controller.removeListener(watch)
                    MediaController.releaseFuture(connection)
                    activity.finish()
                }
            }
        }
    }

    internal fun selectFolder(ui: PlayerUiProbe.Driver, folderName: String, shell: (String) -> String, returnLabel: String = "Music folder") {
        fun pickerLabel(label: String) = ui.find { node ->
            node.isVisibleToUser && node.packageName?.toString()?.endsWith("documentsui") == true &&
                node.text?.toString()?.equals(label, ignoreCase = true) == true
        }
        fun folderOpen() = pickerLabel("Files in $folderName") != null
        ui.await("Android folder picker did not open") { folderOpen() || pickerLabel("Use this folder") != null }
        if (!folderOpen() && pickerLabel(folderName) == null && pickerLabel("Music") == null) {
            ui.clickDescription("Show roots")
            ui.await("Internal storage root is unavailable") {
                ui.find { it.isVisibleToUser && it.viewIdResourceName?.endsWith(":id/title") == true &&
                    it.text?.toString()?.let { name -> name.contains("sdk", true) || name.contains("pixel", true) ||
                        name == android.os.Build.MODEL || name == "Internal storage" } == true }
                    ?.let { node -> generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
                        ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) } == true
            }
        }
        if (!folderOpen() && pickerLabel(folderName) == null) {
            var music: AccessibilityNodeInfo? = null
            ui.await("Music folder is unavailable") {
                music = ui.find { it.isVisibleToUser && it.text?.toString() == "Music" }
                music != null
            }
            val bounds = Rect().also(checkNotNull(music)::getBoundsInScreen)
            shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
        }
        if (!folderOpen()) ui.click(folderName)
        for (label in listOf("Use this folder", "Allow")) ui.await("Folder picker action unavailable: $label") {
            ui.find { it.isVisibleToUser && it.isEnabled && it.text?.toString()?.equals(label, ignoreCase = true) == true }
                ?.let { node -> generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
                    ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) } == true
        }
        ui.await("Evanna did not regain focus after folder grant") { ui.visible(returnLabel) }
    }

    private class LoopbackPeer(private val audio: ByteArray, private val album: Boolean, private val phase: Int,
        portNumber: Int, private val user: String = "fixture-user", private val rejectLogin: Boolean = false,
        private val recoveryOffset: Long? = null, private val searchOptions: Boolean = false) : Closeable {
        companion object {
            private const val FOLDER = "C:\\Fixture"
            private const val PEER = "fixture-peer"
            const val QUEUED = "Queued Soulseek.flac"
            private const val QUEUED_PATH = "C:\\Waiting\\Queued Soulseek.flac"
        }
        private val loopback = InetAddress.getByName("127.0.0.1")
        private val listener = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(loopback, portNumber), 8)
            soTimeout = 30_000
        }
        val port = listener.localPort
        val logins = java.util.concurrent.atomic.AtomicInteger()
        val queries = java.util.concurrent.CopyOnWriteArrayList<String>()
        val startTransfer = CountDownLatch(1)
        val names = if (album) listOf("01 Fixture.flac", "02 Fixture.flac", "10 Fixture.flac") else listOf("Evanna fixture.flac")
        val finishTransfers = names.map { CountDownLatch(1) }
        val interruptedBytes = audio.size / 2 + 65536
        val resumedOffset = java.util.concurrent.atomic.AtomicLong(-1)
        private val failure = AtomicReference<Throwable?>()
        private val worker = thread(name = "SoulseekDownloadFixture", isDaemon = true) {
            runCatching {
                if (phase == 7) listener.accept().use { serve(it, loginOnly = true) }
                listener.accept().use { serve(it) }
            }.onFailure(failure::set)
        }

        fun checkHealthy() { failure.get()?.let { throw IllegalStateException("Local peer failed: ${it.message}", it) } }

        private fun serve(server: Socket, loginOnly: Boolean = false) {
            server.soTimeout = 45_000
            val input = DataInputStream(server.getInputStream())
            val login = input.await(1)
            check(login.string() == user && login.string() == "fixture-password")
            logins.incrementAndGet()
            server.send(packet { u32(1); write(if (rejectLogin) 0 else 1); string("Local test") })
            if (rejectLogin || phase == 6 || loginOnly) {
                while (input.read() != -1) { }
                return
            }
            val peerPort = input.await(2).int
            Socket(loopback, peerPort).use { peer ->
                peer.soTimeout = 45_000
                val replies = DataInputStream(peer.getInputStream())
                peer.send(packet { write(1); string(PEER); string("P"); u32(0) })
                if (phase == 2 || phase == 4 || phase == 7) {
                    for (index in 1 until names.size) sendTrack(peer, replies, peerPort, index, "$FOLDER\\${names[index]}")
                    if (phase == 4) sendTrack(peer, replies, peerPort, names.size, QUEUED_PATH)
                    return
                }
                peer.send(packet { u32(15) })
                replies.await(16)
                if (searchOptions) {
                    serveSearchOptions(input, peer, replies)
                    return
                }
                val search = input.await(26)
                val searchToken = search.int
                queries += search.string()
                peer.compressed(9, packet {
                    string(PEER); u32(searchToken); u32(names.size)
                    names.asReversed().forEach { entry("$FOLDER\\$it") }
                    write(1); u32(100_000); u32(0)
                })
                if (album) {
                    replies.await(4)
                    peer.compressed(5, packet {
                        u32(1); string(FOLDER); u32(names.size)
                        names.asReversed().forEach { entry(it) }
                    })
                }
                val secondSearch = if (phase == 3 || phase == 5) thread(name = "SoulseekQueuedSearchFixture", isDaemon = true) {
                    runCatching {
                        val token = input.await(26).int
                        peer.compressed(9, packet {
                            string(PEER); u32(token); u32(1); entry(QUEUED_PATH)
                            write(1); u32(100_000); u32(0)
                        })
                    }.onFailure(failure::set)
                } else null
                val order = if (phase == 1 || phase == 3 || phase == 5) names.take(2) else names
                order.forEachIndexed { index, name -> sendTrack(peer, replies, peerPort, index, "$FOLDER\\$name") }
                secondSearch?.join(1000)
            }
        }

        private fun serveSearchOptions(input: DataInputStream, peer: Socket, replies: DataInputStream) {
            val flacFolder = "C:\\Music\\The Weeknd\\Trilogy [FLAC]"
            val tracks = listOf("01 High for This.flac", "02 Wicked Games.flac")
            fun search(expected: String): Int {
                val request = input.await(26)
                val token = request.int
                val query = request.string()
                queries += query
                check(query == expected) { "Unexpected search: $query" }
                return token
            }
            fun respond(token: Int, username: String, paths: List<String>, slots: Int) = peer.compressed(9, packet {
                string(username); u32(token); u32(paths.size)
                paths.forEach { entry(it) }
                write(slots); u32(100_000); u32(0)
            })
            search("trilogy")
            val albumToken = search("the weeknd trilogy")
            respond(albumToken, "fixture-queued", listOf("C:\\Music\\The Weeknd\\Trilogy [MP3]\\02 Wicked Games.mp3"), 0)
            Thread.sleep(7_000)
            respond(albumToken, PEER, tracks.map { "$flacFolder\\$it" }, 1)
            replies.await(4)
            peer.compressed(5, packet {
                u32(1); string(flacFolder); u32(tracks.size)
                tracks.forEach { entry(it) }
            })
            respond(search("the weeknd trilogy wicked games"), PEER, listOf("$flacFolder\\${tracks.last()}"), 1)
            while (input.read() != -1) { }
        }

        private fun sendTrack(peer: Socket, replies: DataInputStream, port: Int, index: Int, path: String) {
            check(replies.await(43).string() == path) { "Track requested out of album order" }
            if (index == 0) check(startTransfer.await(15, TimeUnit.SECONDS))
            val token = 700_011 + index
            peer.send(packet { u32(40); u32(1); u32(token); string(path); u64(audio.size.toLong()) })
            val acceptance = replies.await(41)
            check(acceptance.int == token && acceptance.get().toInt() == 1)
            Socket(loopback, port).use { transfer ->
                transfer.soTimeout = 10_000
                transfer.send(packet { write(1); string(PEER); string("F"); u32(token) })
                val data = transfer.getOutputStream()
                data.write(packet { u32(token) })
                val offset = java.lang.Long.reverseBytes(DataInputStream(transfer.getInputStream()).readLong())
                if (phase == 2 || phase == 4 || phase == 7) {
                    val expected = when {
                        index != 1 -> 0L
                        phase == 7 -> checkNotNull(recoveryOffset)
                        else -> interruptedBytes.toLong()
                    }
                    check(offset == expected) { "Expected resume offset $expected, got $offset" }
                    if (index == 1) resumedOffset.set(offset)
                    data.write(audio, offset.toInt(), audio.size - offset.toInt())
                    transfer.shutdownOutput()
                    return
                }
                check(offset == 0L)
                val half = audio.size / 2
                data.write(audio, 0, half)
                check(finishTransfers[index].await(if (phase == 3 || phase == 5) 60 else 30, TimeUnit.SECONDS))
                val end = if ((phase == 1 || phase == 3) && index == 1) interruptedBytes else audio.size
                data.write(audio, half, end - half)
                transfer.shutdownOutput()
            }
        }

        private fun ByteArrayOutputStream.entry(name: String) {
            write(1); string(name); u64(audio.size.toLong()); string(""); u32(0)
        }

        private fun Socket.compressed(code: Int, payload: ByteArray) {
            val compressed = ByteArrayOutputStream()
            DeflaterOutputStream(compressed).use { it.write(payload) }
            send(packet { u32(code); write(compressed.toByteArray()) })
        }

        private fun DataInputStream.await(code: Int): ByteBuffer {
            repeat(60) {
                val size = Integer.reverseBytes(readInt())
                check(size in 4..65536)
                val frame = ByteBuffer.wrap(ByteArray(size).also { readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
                if (frame.int == code) return frame
            }
            error("Expected fixture frame $code")
        }

        private fun ByteBuffer.string(): String = ByteArray(int.also { check(it in 0..remaining()) })
            .also { get(it) }.decodeToString()

        private fun Socket.send(body: ByteArray) = getOutputStream().apply {
            write(packet { u32(body.size) }); write(body); flush()
        }

        private fun packet(body: ByteArrayOutputStream.() -> Unit): ByteArray =
            ByteArrayOutputStream().apply(body).toByteArray()
        private fun ByteArrayOutputStream.u32(value: Int) = write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
        private fun ByteArrayOutputStream.u64(value: Long) = write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
        private fun ByteArrayOutputStream.string(value: String) {
            val bytes = value.encodeToByteArray()
            u32(bytes.size)
            write(bytes)
        }

        override fun close() {
            listener.close()
            startTransfer.countDown()
            finishTransfers.forEach(CountDownLatch::countDown)
            worker.join(1000)
        }
    }
}
