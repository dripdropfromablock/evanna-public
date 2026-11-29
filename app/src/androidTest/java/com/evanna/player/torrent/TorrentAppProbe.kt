package com.evanna.player.torrent

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.media3.common.util.UnstableApi
import com.evanna.player.counted
import com.evanna.player.decoder.NativeDecoder
import com.evanna.player.library.LocalLibrary
import com.evanna.player.playback.PlaybackRuntime
import com.evanna.player.playback.PlayerUiProbe
import com.evanna.player.playback.UsbPlaybackState
import com.evanna.player.soulseek.SoulseekDownloadProbe
import com.evanna.player.webmusic.PeerInterruption
import com.evanna.player.webmusic.peerFixtureNetwork
import com.evanna.player.network.CancelScope
import com.evanna.player.webmusic.WebDownloadQueue
import com.evanna.player.webmusic.WebImportError
import com.evanna.player.webmusic.WebMusicImport
import com.evanna.player.webmusic.activeDownloadsIntent
import com.evanna.player.webmusic.searchMusicFolder
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.byte_vector
import org.libtorrent4j.swig.error_code
import java.io.File
import java.util.UUID

@UnstableApi
object TorrentAppProbe {
    private fun verifyTorrentAudioFormats(instrumentation: Instrumentation, stage: File) {
        val assets = instrumentation.context.assets
        val samples = mapOf(
            "wav" to "decoder/stereo-16.wav", "aiff" to "decoder/stereo-16.aiff",
            "alac" to "decoder-seek/seek-alac.m4a", "aac" to "decoder-seek/seek.aac",
            "m4a" to "decoder-seek/seek.m4a",
            "ogg" to "decoder-seek/seek.ogg", "opus" to "decoder-seek/seek.opus",
            "wv" to "decoder-seek/seek.wv", "ape" to "decoder-seek/seek.ape", "tta" to "decoder-seek/seek.tta",
            "dsf" to "decoder-dsd/tone.dsf", "dff" to "decoder-dsd/tone.dff",
        )
        val input = File(stage, "format-check")
        for ((extension, asset) in samples) {
            input.writeBytes(assets.open(asset).use { it.readBytes() })
            val name = "Fixture.$extension"
            val audio = WebMusicImport.stageTorrentAudio(input, name, CancelScope())
            check(audio.name == name && audio.format == extension) { "The $extension extension was not preserved." }
        }
        input.writeBytes(assets.open("decoder-seek/seek.ogg").use { it.readBytes() })
        check(runCatching {
            WebMusicImport.stageTorrentAudio(input, "Fixture.m4a", CancelScope())
        }.exceptionOrNull() is WebImportError) { "A mislabeled Ogg was accepted as M4A." }
        check(runCatching {
            WebMusicImport.stageTorrentAudio(input, "Fixture.opus", CancelScope())
        }.exceptionOrNull() is WebImportError) { "Ogg Vorbis was accepted as Opus." }
        input.delete()
    }

    private fun pausedLink(instrumentation: Instrumentation): String {
        val app = instrumentation.targetContext
        val store = TorrentBatchStore(app)
        val batch = checkNotNull(store.read())
        check(DocumentsContract.getTreeDocumentId(batch.folder).substringAfterLast('/').matches(Regex("EvannaProbe-[0-9a-f]{8}")))
        check(batch.saved.size == 1 && batch.tracks.size == 2 && batch.tracks.all { "Torrent fixture" in it.name })
        val ui = PlayerUiProbe.Driver(instrumentation)
        val export = File(app.cacheDir, "report-exports/paused-torrent-probe.torrent")
        export.parentFile?.mkdirs()
        export.writeBytes(batch.selection.metadata)
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.reports", export)
        val activity = instrumentation.startActivitySync(Intent(Intent.ACTION_VIEW)
            .setClass(app, TorrentDownloadActivity::class.java)
            .setDataAndType(uri, "application/x-bittorrent")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        try {
            ui.await("Queueing did not explain the paused torrent") {
                ui.visible("New downloads wait behind the paused torrent.") && ui.visible("View paused download")
            }
            ui.click("Add to queue")
            ui.await("The new torrent did not appear behind the paused one") {
                ui.refreshAccessibility()
                TorrentDownloads.waiting.value.singleOrNull()?.names == batch.tracks.take(1).map { it.name } &&
                    ui.heading("Queued")
            }
            ui.clickDescription("Back")
            ui.await("Peer-to-peer did not reopen from the queue") { ui.heading("Peer-to-peer") }
            ui.click("Torrents")
            ui.click("View paused download")
            ui.await("The paused-download link did not reveal its torrent") {
                ui.refreshAccessibility()
                ui.heading("Downloads") && ui.visible(batch.tracks.last().name) && ui.visible("Resume downloads")
            }
            check(store.read()?.id == batch.id)
            return "PASS: the native torrent preview explained the wait, queued one fixture track, and opened the original paused batch directly."
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            export.delete()
        }
    }

    @JvmStatic fun run(instrumentation: Instrumentation, magnet: Boolean, phase: Int): String {
        val app = instrumentation.targetContext
        check(app.packageName.endsWith(".sourcesqa"))
        if (phase == 7) return pausedLink(instrumentation)
        val suffix = UUID.randomUUID().toString().take(8)
        val stage = File(app.cacheDir, "torrent-app-probe-$suffix").apply { check(mkdir()) }
        val batchStore = TorrentBatchStore(app)
        val recovered = if (phase == 2 || phase == 4) checkNotNull(batchStore.read()) else null
        val folder = recovered?.folder?.let { DocumentsContract.getTreeDocumentId(it).substringAfterLast('/') }
            ?: "EvannaProbe-$suffix"
        check(folder.matches(Regex("EvannaProbe-[0-9a-f]{8}")))
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).use { it.reader().readText() }
        shell("mkdir -p /sdcard/Music/$folder")
        val audio = instrumentation.context.assets.open("decoder-seek/seek.flac").use { it.readBytes() }
        val m4a = !magnet && phase == 0
        val firstAudio = if (m4a) instrumentation.context.assets.open("decoder-extended/surround-eac3.m4a").use { it.readBytes() }
            else audio
        val names = listOf(if (m4a) "01 Torrent fixture.m4a" else "01 Torrent fixture.flac",
            "02 Torrent fixture.flac", "03 Skipped.flac") +
            if (phase in 3..4) listOf("04 Queued torrent.flac", "05 Remove torrent.flac") else emptyList()
        val source = File(stage, "Fixture album").apply { check(mkdir()) }
        names.forEachIndexed { index, name -> File(source, name).writeBytes(if (index == 0) firstAudio else audio) }
        val v2 = phase == 6
        val flags = if (v2) TorrentBuilder.V2_ONLY else TorrentBuilder.V1_ONLY
        val metadata = TorrentBuilder().path(source).flags(flags).pieceSize(65536)
            .generate().entry().bencode()
        val info = TorrentInfo(metadata)
        var seed = SessionManager()
        val ui = PlayerUiProbe.Driver(instrumentation)
        val taps = mutableListOf<String>()
        fun tapTrack(name: String, switch: Boolean = false) {
            val bounds = Rect()
            ui.await("Track selection is unavailable: $name") {
                val label = ui.find { it.isVisibleToUser && it.text?.toString() == name }
                val row = label?.let { node ->
                    generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isCheckable }
                }
                row?.getBoundsInScreen(bounds)
                row != null && !bounds.isEmpty
            }
            val x = if (switch) bounds.right - bounds.width() / 10 else bounds.left + bounds.width() / 4
            taps += "$name at $x,${bounds.centerY()} in $bounds"
            shell("input tap $x ${bounds.centerY()}")
            instrumentation.waitForIdleSync()
        }
        fun awaitSelected(count: Int) {
            val expected = "${counted(count, "tracks")} selected"
            ui.await("Selection did not reach $expected") {
                ui.refreshAccessibility()
                ui.visible(expected)
            }
        }
        fun awaitTransfer(message: String, result: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 85_000
            while (!result()) {
                check(SystemClock.elapsedRealtime() < deadline) { message }
                SystemClock.sleep(100)
            }
        }
        val exported = File(app.cacheDir, "report-exports/torrent-probe-$suffix.torrent")
        fun startSeed() {
            TorrentEngineProbe.start(seed, false)
            val error = error_code()
            val params = add_torrent_params.load_torrent_buffer(byte_vector(metadata), error)
            check(error.value() == 0)
            params.save_path = stage.absolutePath
            val handle = seed.swig().add_torrent(params, error)
            check(error.value() == 0 && handle.is_valid)
            ui.await("The loopback torrent seeder did not start") {
                seed.find(info.infoHash())?.status(true)?.isSeeding == true
            }
            NativeTorrent.fixturePeerPort = seed.swig().listen_port()
            check(NativeTorrent.fixturePeerPort > 0)
        }
        try {
            if (m4a) {
                check(NativeTorrent.restoreSelection(metadata, null).tracks.first().name == names.first()) {
                    "The E-AC-3 M4A was not selectable in the torrent."
                }
                ParcelFileDescriptor.open(File(source, names.first()), ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    NativeDecoder.open(fd.fd).use { decoder ->
                        val info = decoder.info
                        check(info.codec == "eac3" && info.channels == 2 && info.sampleRate == 48_000 &&
                            info.quantized && !info.lossless) { "Expected lossy E-AC-3 decoded as stereo: $info" }
                    }
                }
                verifyTorrentAudioFormats(instrumentation, stage)
            }
            startSeed()
            if (phase == 5) seed.uploadRateLimit(1024)
            TorrentDownloadActivity.fixtureFolder = folder
            if (phase == 4) {
                val destination = checkNotNull(recovered).folder
                val activity = instrumentation.startActivitySync(activeDownloadsIntent(app)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                try {
                    ui.await("Waiting torrents did not survive restart") {
                        ui.heading("Needs attention") && ui.heading("Queued") && TorrentDownloads.waiting.value.size == 3
                    }
                    val waiting = TorrentDownloads.waiting.value
                    check(waiting.map { it.names.single() } == names.drop(2))
                    ui.click("Resume downloads")
                    // Remove the last item without racing the already-selected first and second jobs.
                    TorrentDownloads.removeQueued(app, waiting.last().id)
                    awaitTransfer("Waiting torrents did not finish automatically") {
                        check(PlaybackRuntime.diagnosticSnapshot()?.state != UsbPlaybackState.PLAYING)
                        TorrentDownloads.transfer.value == null && TorrentDownloads.waiting.value.isEmpty()
                    }
                    val history = WebDownloadQueue.get(app).entries.value.filter { it.folder == destination.toString() }
                    check(history.map { it.name } == names.dropLast(1)) { "Torrent queue ran out of order: ${history.map { it.name }}" }
                    check(history.all { entry -> app.contentResolver.openInputStream(Uri.parse(checkNotNull(entry.savedUri)))
                        ?.use { it.readBytes().contentEquals(audio) } == true })
                    check(batchStore.read() == null && !batchStore.staging.exists())
                    return "PASS: three waiting torrents survived force-stop, one was removed, and the other two downloaded in order without autoplay."
                } finally {
                    instrumentation.runOnMainSync { activity.finish() }
                }
            }
            if (phase == 2) {
                val destination = checkNotNull(recovered).folder
                val initialNames = names.take(2)
                check(recovered.saved.size == 1 && recovered.tracks.map { it.name } == initialNames)
                val activity = instrumentation.startActivitySync(activeDownloadsIntent(app)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                fun isPlaying() = PlaybackRuntime.diagnosticSnapshot()?.state == UsbPlaybackState.PLAYING
                try {
                    ui.await("The unfinished batch did not appear after restart") {
                        ui.heading("Needs attention") && ui.visible("Torrents · 1 of 2 saved") && ui.visible("Resume downloads")
                    }
                    check(!isPlaying())
                    peerFixtureNetwork = PeerInterruption.OFFLINE
                    ui.click("Resume downloads")
                    ui.await("An offline transfer did not offer Resume") {
                        ui.visible(PeerInterruption.OFFLINE.detail) && ui.visible("Resume downloads")
                    }
                    val alternate = "EvannaProbe-$suffix"
                    shell("mkdir -p /sdcard/Music/$alternate")
                    val original = Uri.parse(recovered.saved.single())
                    check(app.contentResolver.openInputStream(original)?.use { it.readBytes().contentEquals(audio) } == true)
                    val originalListing = shell("ls -l /sdcard/Music/$folder")
                    app.contentResolver.releasePersistableUriPermission(destination,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    ui.click("Resume downloads")
                    ui.await("A revoked folder grant did not offer Choose folder") {
                        ui.visible(PeerInterruption.FOLDER.detail) && ui.visible("Choose folder")
                    }
                    peerFixtureNetwork = PeerInterruption.METERED
                    ui.click("Choose folder")
                    SoulseekDownloadProbe.selectFolder(ui, alternate, ::shell, returnLabel = "Downloads")
                    ui.await("A metered transfer did not ask for permission") {
                        ui.visible(PeerInterruption.METERED.detail) && ui.visible("Resume on metered network")
                    }
                    val replacement = checkNotNull(batchStore.read()?.folder)
                    check(DocumentsContract.getTreeDocumentId(replacement).endsWith("/$alternate"))
                    check(searchMusicFolder(app) == null) { "Recovery replaced the default music folder" }
                    check(ui.visible("Check connection"))
                    ui.click("Resume on metered network")
                    ui.await("Metered consent did not restart the torrent") {
                        TorrentDownloads.transfer.value?.running == true || TorrentDownloads.transfer.value == null
                    }
                    awaitTransfer("No verified bytes were reused before connecting to the peer") {
                        check(!isPlaying()) { "Resume started playback" }
                        NativeTorrent.fixtureRecoveredBytes > 0L
                    }
                    val recoveredBytes = NativeTorrent.fixtureRecoveredBytes
                    check(recoveredBytes < audio.size)
                    awaitTransfer("The torrent did not finish using metered data") {
                        check(!isPlaying()) { "Resume started playback" }
                        TorrentDownloads.transfer.value == null
                    }
                    val name = initialNames.last()
                    val id = "${DocumentsContract.getTreeDocumentId(replacement)}/$name"
                    val uri = DocumentsContract.buildDocumentUriUsingTree(replacement, id)
                    check(app.contentResolver.openInputStream(uri)?.use { it.readBytes().contentEquals(audio) } == true)
                    ui.await("Recovered track missing from Library: $name") {
                        LocalLibrary.database(app).playlistFiles(documentId = id).count { it.available } == 1
                    }
                    check(shell("ls -l /sdcard/Music/$folder") == originalListing)
                    check(shell("ls -1 /sdcard/Music/$folder").trim() == initialNames.first())
                    check(shell("ls -1 /sdcard/Music/$alternate").trim() == name)
                    val history = WebDownloadQueue.get(app).entries.value
                    check(history.filter { it.folder == destination.toString() }.map { it.name } == initialNames.take(1))
                    check(history.filter { it.folder == replacement.toString() }.map { it.name } == listOf(name))
                    check(batchStore.read() == null && !batchStore.staging.exists())
                    return "PASS: restored the batch after force-stop, rechecked $recoveredBytes bytes of track two before reaching the peer, " +
                        "recovered from offline, metered, and revoked-folder states, saved two exact tracks without duplicates, and kept playback paused."
                } finally {
                    instrumentation.runOnMainSync { activity.finish() }
                }
            }
            val intent = Intent(Intent.ACTION_VIEW).setPackage(app.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            if (magnet) {
                val hash = if (v2) "btmh:1220${info.infoHashes().swig().v2.to_hex()}" else "btih:${info.infoHash().toHex()}"
                intent.data = Uri.parse("magnet:?xt=urn:$hash")
            } else {
                exported.parentFile?.mkdirs()
                exported.writeBytes(metadata)
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.reports", exported)
                intent.setDataAndType(uri, "application/x-bittorrent")
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val activity = instrumentation.startActivitySync(intent)
            try {
                if (magnet) ui.click("Open magnet")
                ui.await("Torrent metadata did not show all fixture tracks") { ui.visible("1 track selected") }
                if (magnet) {
                    val metadataSeed = seed
                    try {
                        seed = SessionManager()
                        startSeed()
                    } finally {
                        metadataSeed.stop()
                    }
                }
                if (magnet) {
                    tapTrack(names[1])
                    awaitSelected(2)
                    tapTrack(names[1], switch = true)
                    awaitSelected(1)
                    tapTrack(names[1], switch = true)
                    awaitSelected(2)
                }
                ui.click("Music folder")
                SoulseekDownloadProbe.selectFolder(ui, folder, ::shell)
                ui.await("The torrent app did not receive the QA music folder grant") {
                    searchMusicFolder(app)?.let { DocumentsContract.getTreeDocumentId(it).endsWith("/$folder") } == true
                }
                ui.click("Download & Play")
                ui.await("Active Downloads did not show the running torrent") {
                    activity.isDestroyed && ui.heading("In progress") && ui.visible("Pause torrent")
                }
                ui.click("Library")
                ui.await("Library did not open while the torrent ran") { ui.heading("Library") }
                check(TorrentDownloads.transfer.value?.running == true)
                val searchBounds = Rect()
                ui.await("The Search dock button was unavailable") {
                    ui.refreshAccessibility()
                    val search = ui.find { it.isVisibleToUser && it.text?.toString() == "Search" }
                    search?.getBoundsInScreen(searchBounds)
                    search != null && !searchBounds.isEmpty
                }
                shell("input tap ${searchBounds.centerX()} ${searchBounds.centerY()}")
                ui.await("Search did not restore Active Downloads") { ui.heading("Downloads") }
                if (phase == 5) {
                    awaitTransfer("The connected slow peer did not show Waiting for data") {
                        ui.visible("Track 1 of 1 · Waiting for data · 0 of ${(audio.size + 1023) / 1024} KiB")
                    }
                    seed.uploadRateLimit(128 * 1024)
                }
                awaitTransfer("Torrent playback did not advance") {
                    PlaybackRuntime.diagnosticSnapshot()?.let {
                        it.state == UsbPlaybackState.PLAYING && it.positionUs >= 300_000
                    } == true
                }
                if (magnet) {
                    check(names[1] !in shell("ls -1 /sdcard/Music/$folder").lineSequence().toList()) {
                        "The first track did not start while the next track was still receiving"
                    }
                }
                if (phase == 1 || phase == 3) {
                    val progress = Regex("Track 2 of 2 · Downloading ([0-9]+) of ")
                    awaitTransfer("Track two did not receive at least 512 KiB before force-stop") {
                        TorrentDownloads.transfer.value?.let {
                            it.running && it.saved == 1 &&
                                (progress.find(it.detail)?.groupValues?.get(1)?.toIntOrNull() ?: 0) >= 512
                        } == true
                    }
                    check(batchStore.read()?.saved?.size == 1)
                    if (phase == 3) {
                        seed.find(info.infoHash())?.pause()
                        val destination = checkNotNull(searchMusicFolder(app))
                        ui.clickDescription("Back")
                        ui.await("Peer-to-peer did not reopen") { ui.heading("Peer-to-peer") }
                        ui.click("Torrents")
                        for (name in names.take(3)) {
                            tapTrack(name)
                        }
                        awaitSelected(1)
                        ui.click("Add to queue")
                        ui.await("The selected torrent did not appear under Queued") {
                            TorrentDownloads.waiting.value.singleOrNull()?.names == listOf(names[2])
                        }
                        val selection = NativeTorrent.restoreSelection(metadata, null)
                        for (track in selection.tracks.filter { it.name in names.drop(3) }) {
                            TorrentDownloads.enqueue(app, selection, setOf(track.index), destination, metered = false)
                        }
                        ui.await("Waiting torrents did not appear under Queued") { ui.heading("Queued") }
                        check(TorrentDownloads.waiting.value.map { it.names.single() } == names.drop(2))
                        return "PASS: three torrent jobs are queued behind the active two-track batch. Force-stop before the queue recovery probe."
                    }
                    return "PASS: track one saved and track two is still receiving. Force-stop before running native-torrent-resume."
                }
                val selected = if (magnet) names.take(2) else names.take(1)
                awaitTransfer("Torrent tracks did not finish saving") { TorrentDownloads.transfer.value == null }
                ui.click("Finished")
                val queue = WebDownloadQueue.get(app)
                val saved = queue.entries.value.filter { it.folder == searchMusicFolder(app).toString() }
                check(saved.map { it.name } == selected)
                ui.revealBackward("Torrents")
                check(ui.heading("Torrents")) { "Saved tracks were not grouped under Torrents" }
                ui.revealForward(selected.last())
                ui.await("The saved track had no Play control") {
                    ui.find { it.isVisibleToUser && it.contentDescription?.toString() == "Play ${selected.last()}" } != null
                }
                ui.clickDescription("Options for ${selected.last()}")
                ui.await("History removal was not reachable from the track menu") { ui.visible("Remove from history") }
                shell("input keyevent KEYCODE_BACK")
                ui.clickDescription("Back")
                ui.await("Downloads did not return to Peer-to-peer") { ui.heading("Peer-to-peer") }
                ui.click("Torrents")
                ui.await("Torrent did not restore the previous file selection") {
                    ui.visible("${counted(selected.size, "tracks")} selected")
                }
                ui.clickDescription("Back")
                ui.await("Torrent did not return to Peer-to-peer") { ui.heading("Peer-to-peer") }
                ui.click("Downloads")
                ui.await("Downloads did not restore the Finished tab and scroll position") {
                    ui.heading("Downloads") && ui.visible(selected.last())
                }
                ui.click("Folder")
                ui.await("Music folder settings were not reachable") { ui.visible("Change folder") }
                ui.click("Done")
                val destination = checkNotNull(searchMusicFolder(app))
                val root = DocumentsContract.getTreeDocumentId(destination)
                for (name in selected) {
                    val id = "$root/$name"
                    val uri = DocumentsContract.buildDocumentUriUsingTree(destination, id)
                    val expected = if (name == names.first()) firstAudio else audio
                    check(app.contentResolver.openInputStream(uri)?.use { it.readBytes().contentEquals(expected) } == true)
                    ui.await("Saved torrent track was not indexed") {
                        LocalLibrary.database(app).playlistFiles(documentId = id).any { it.available }
                    }
                }
                check(shell("ls -1 /sdcard/Music/$folder").lineSequence().filter(String::isNotBlank).sorted().toList() == selected)
                return "PASS: ${if (magnet) "magnet" else ".torrent"} opened in Evanna, downloaded ${selected.size} selected " +
                    "tracks byte-for-byte, indexed them, and started playback. Verified Active and Finished, back navigation, tab memory, and restored torrent selection." +
                    if (phase == 5) " A connected slow peer showed Waiting for data before download resumed." else ""
            } catch (failure: Throwable) {
                val window = mutableListOf<String>()
                ui.find { node -> node.text?.toString()?.let(window::add); false }
                instrumentation.uiAutomation.takeScreenshot()?.let { screenshot ->
                    File(app.cacheDir, "torrent-selection-failure.png").outputStream().use {
                        screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
                throw IllegalStateException("${failure.message}; taps=$taps; screen: ${window.take(18).joinToString()}", failure)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
            }
        } finally {
            TorrentDownloadActivity.fixtureFolder = null
            peerFixtureNetwork = null
            NativeTorrent.fixturePeerPort = 0
            NativeTorrent.fixtureRecoveredBytes = 0
            seed.stop()
            exported.delete()
            stage.deleteRecursively()
        }
    }
}