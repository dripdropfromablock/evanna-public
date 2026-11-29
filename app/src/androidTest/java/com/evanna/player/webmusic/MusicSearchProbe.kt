package com.evanna.player.webmusic

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.evanna.player.MainActivity
import com.evanna.player.network.CancelScope
import com.evanna.player.playback.PlaybackRuntime
import com.evanna.player.playback.PlayerUiProbe
import com.evanna.player.playback.UsbPlaybackState
import com.evanna.player.soulseek.SoulseekDownloadProbe
import kotlinx.coroutines.runBlocking
import java.security.MessageDigest
import java.util.UUID

internal object MusicSearchProbe {
    private const val ARTIST = "ahtictap"
    private const val RELEASE = "[GT118] ahtictap - my first jazz album"
    private const val FIRST = "mbI"
    private const val SECOND = "razbivaemsya"

    fun online(instrumentation: Instrumentation): String {
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences("search-downloads", Context.MODE_PRIVATE)
        val previous = preferences.getString("music-folder", null)
        check(preferences.edit().remove("music-folder").commit())
        val directory = "EvannaArchiveQA-${UUID.randomUUID().toString().take(8)}"
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.reader().readText() }
        shell("mkdir -p /sdcard/Music/$directory")

        try {
            val ui = SearchDriver(instrumentation)
            val owner = PlaybackRuntime.owner(context)
            val queue = WebDownloadQueue.get(context)

            fun rows() = queue.entries.value.filter { directory in it.folder }
            fun saved(musicTitle: String) = rows().firstOrNull {
                it.name == "$musicTitle.mp3" && it.status == WebDownloadStatus.SAVED
            }?.savedUri
            fun verify(uri: String, size: Int, sha1: String) {
                val content = checkNotNull(context.contentResolver.openInputStream(Uri.parse(uri))).use { it.readBytes() }
                check(content.size == size && MessageDigest.getInstance("SHA-1").digest(content)
                    .joinToString("") { "%02x".format(it) } == sha1)
            }

            if (ui.contains("Minimize player")) ui.tap("Minimize player")
            if (!ui.contains("Artist, album or track")) ui.tap("Search")
            ui.input("my first jazz album")
            ui.tap("Albums")
            ui.tap(RELEASE, scroll = true)
            ui.see("2 tracks available to download")
            ui.tap("Actions for $FIRST")
            ui.see("Internet Archive", partial = true)
            ui.tap("Download")
            ui.see("Download source")
            ui.tap("Add to Downloads")
            SoulseekDownloadProbe.selectFolder(PlayerUiProbe.Driver(instrumentation), directory, ::shell,
                returnLabel = "Download then play")
            await("selected music folder", 10_000) { searchMusicFolder(context)?.toString()?.contains(directory) == true }

            ui.tap("Back")
            ui.tap("Download Album")
            ui.tap("Add to Downloads")
            ui.tap("Back")
            ui.tap("Downloads")
            ui.see("Active")
            await("both downloaded tracks in $directory", 55_000) {
                val failure = rows().firstOrNull { it.status == WebDownloadStatus.FAILED }
                check(failure == null) { "Archive download failed: ${failure?.detail}" }
                saved(FIRST) != null && saved(SECOND) != null
            }
            check(rows().size == 2 && rows().all { it.provider == "Internet Archive" })
            val first = checkNotNull(saved(FIRST))
            verify(first, 5_357_299, "d414ba312c97cc61c2c107b75af17a153cdea150")
            verify(checkNotNull(saved(SECOND)), 4_283_144, "c5c37109ac8ef99c1cd1cb1e1d6b7a3734e49e39")

            ui.tap("Finished")
            ui.see("Internet Archive", scroll = true)
            ui.see("$SECOND.mp3")
            ui.tap("Play $FIRST.mp3", scroll = true)
            await("playback from the saved file", 35_000) {
                val audio = owner.snapshot.value
                owner.queue.value.current?.title.equals(FIRST, ignoreCase = true) &&
                    audio.state == UsbPlaybackState.PLAYING && audio.positionUs >= 1_000_000
            }
            check(runBlocking { owner.queueSource(checkNotNull(owner.queue.value.current).id) }?.fileUri == first)
            return "PASS: searched Internet Archive, granted Music/$directory, saved and verified both MP3s, and played from Finished"
        } finally {
            preferences.edit().putString("music-folder", previous).commit()
        }
    }

    fun directRecovery(instrumentation: Instrumentation, phase: String, trial: String): String {
        require(trial.matches(Regex("[a-z0-9]{8}")))
        val context = instrumentation.targetContext
        val queue = WebDownloadQueue.get(context)
        val preferences = context.getSharedPreferences("search-downloads", Context.MODE_PRIVATE)
        val previous = preferences.getString("music-folder", null)
        val initialFolder = "00-EvannaRecovery-$trial"
        val replacement = "01-EvannaRecovered-$trial"
        val ui = SearchDriver(instrumentation)
        val player = PlaybackRuntime.owner(context)
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.reader().readText().trim() }
        fun offline() {
            check(shell("cmd connectivity airplane-mode") == "disabled")
            shell("cmd connectivity airplane-mode enable")
            await("emulator offline", 10_000) { connectivity.activeNetwork == null }
        }
        fun entry(title: String) = queue.entries.value.firstOrNull {
            it.name == "$title.mp3" && (it.folder.contains(initialFolder) || it.folder.contains(replacement))
        }
        fun hash(row: WebDownloadEntry): String {
            val uri = Uri.parse(checkNotNull(row.savedUri))
            val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
            return MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
        }
        fun openSearch() {
            if (ui.contains("Minimize player")) ui.tap("Minimize player")
            if (!ui.contains("Artist, album or track")) ui.tap("Search")
        }
        fun openDownloads() {
            ui.tap("Downloads")
            ui.see("Active")
        }

        runBlocking { player.pause() }
        try {
            if (phase == "resume") {
                val first = checkNotNull(entry(FIRST)).also { check(it.status == WebDownloadStatus.SAVED) }
                check(entry(SECOND)?.status?.needsAttention == true)
                openSearch()
                openDownloads()
                ui.see("Needs attention", scroll = true)
                ui.see("$SECOND.mp3")
                ui.tap("Retry")
                await("only the interrupted track to save", 90_000) {
                    entry(SECOND)?.status == WebDownloadStatus.SAVED
                }
                check(entry(FIRST) == first)
                check(hash(first) == "d414ba312c97cc61c2c107b75af17a153cdea150")
                check(hash(checkNotNull(entry(SECOND))) == "c5c37109ac8ef99c1cd1cb1e1d6b7a3734e49e39")
                check(player.snapshot.value.state != UsbPlaybackState.PLAYING)
                ui.tap("Finished")
                return "PASS: resumed the interrupted album after restart, kept track one and saved track two without autoplay"
            }

            check(preferences.edit().remove("music-folder").commit())
            shell("mkdir -p /sdcard/Music/$initialFolder")
            openSearch()
            ui.input("my first jazz album")
            ui.tap("Albums")
            ui.tap(RELEASE, scroll = true)
            if (phase == "interrupt") {
                ui.tap("Download Album")
            } else {
                check(phase == "folder")
                ui.tap("Internet Archive · Download only", scroll = true)
                ui.see(FIRST)
                ui.tap("Download then play")
            }
            ui.tap("Add to Downloads")
            SoulseekDownloadProbe.selectFolder(PlayerUiProbe.Driver(instrumentation), initialFolder, ::shell,
                returnLabel = if (phase == "interrupt") "Download Album" else "Download then play")

            if (phase == "interrupt") {
                await("track two in progress after track one was saved", 100_000) {
                    entry(FIRST)?.status == WebDownloadStatus.SAVED && entry(SECOND)?.status == WebDownloadStatus.RUNNING
                }
                offline()
                await("track two to report the connection failure", 30_000) {
                    entry(SECOND)?.status == WebDownloadStatus.FAILED
                }
                check(entry(FIRST)?.status == WebDownloadStatus.SAVED)
                return "PASS: cut the emulator connection during track two and preserved the first saved track"
            }

            await("first track downloading to the original folder", 30_000) { entry(FIRST)?.status == WebDownloadStatus.RUNNING }
            val grant = checkNotNull(searchMusicFolder(context))
            context.contentResolver.releasePersistableUriPermission(grant,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            await("folder permission failure with verified audio", 100_000) {
                entry(FIRST)?.let { it.status == WebDownloadStatus.NEEDS_FOLDER && it.download != null } == true
            }

            shell("mkdir -p /sdcard/Music/$replacement")
            offline()
            ui.tap("Back")
            ui.tap("Back")
            openDownloads()
            ui.see("Needs attention", scroll = true)
            ui.see("Choose a folder to save the checked audio", partial = true, scroll = true)
            ui.tap("Choose folder")
            SoulseekDownloadProbe.selectFolder(PlayerUiProbe.Driver(instrumentation), replacement, ::shell, returnLabel = "Downloads")
            await("offline publication to the replacement folder", 30_000) {
                entry(FIRST)?.let { it.status == WebDownloadStatus.SAVED && it.folder.contains(replacement) } == true
            }
            check(hash(checkNotNull(entry(FIRST))) == "d414ba312c97cc61c2c107b75af17a153cdea150")
            check(connectivity.activeNetwork == null && player.snapshot.value.state != UsbPlaybackState.PLAYING)
            return "PASS: revoked folder access during transfer, saved the verified MP3 offline in a replacement folder without autoplay"
        } finally {
            if (shell("cmd connectivity airplane-mode") == "enabled") shell("cmd connectivity airplane-mode disable")
            preferences.edit().putString("music-folder", previous).commit()
        }
    }

    fun soundImage(instrumentation: Instrumentation, paginate: Boolean = false): String {
        val context = instrumentation.targetContext
        val ui = SearchDriver(instrumentation)
        val title = if (paginate) "The Hairy Monsters Dance-a-Thon" else "Dreamy Game Menu"
        if (ui.contains("Minimize player")) ui.tap("Minimize player")
        if (!ui.contains("Artist, album or track")) ui.tap("Search")
        ui.input(if (paginate) "dance" else title)
        ui.tap("Tracks")
        if (paginate) {
            ui.see("Load more from SoundImage", scroll = true)
            check(!ui.contains("Actions for $title")) { "The later-batch track appeared in the first batch." }
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            check(connectivity.activeNetwork != null)
            fun airplaneMode(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("cmd connectivity airplane-mode $command")
            ).use { it.reader().readText().trim() }
            check(airplaneMode("") == "disabled")
            try {
                airplaneMode("enable")
                await("emulator offline", 10_000) { connectivity.activeNetwork == null }
                ui.tap("Load more from SoundImage", scroll = true)
                ui.see("Retry SoundImage", scroll = true)
                check(!ui.contains("No matches for “dance”.")) { "Incomplete search reported no matches." }
            } finally {
                airplaneMode("disable")
            }
            await("emulator online again", 15_000) { connectivity.activeNetwork != null }
            ui.tap("Retry SoundImage", scroll = true)
        }
        val expected = if (paginate) "3b91244afd3de7d9b933c84b4f223649b936d02ee21ee05deb93ee9d0168f5dc"
            else "d101c4941917b478ee55633395b62398502c422a962772d2d4ffd27906fca567"
        verifyScrapedDownload(context, ui, title, "SoundImage", expected, result = "SoundImage · Download only")
        val search = if (paginate) "retried a later SoundImage batch after reconnecting" else "scraped SoundImage search and track HTML"
        return "PASS: $search, verified the saved MP3 for $title and played it from Finished"
    }

    fun joshWoodward(instrumentation: Instrumentation): String {
        val ui = SearchDriver(instrumentation)
        if (ui.contains("Minimize player")) ui.tap("Minimize player")
        if (!ui.contains("Artist, album or track")) ui.tap("Search")
        ui.input("Wade")
        ui.tap("Tracks")
        ui.see("Josh Woodward", scroll = true, partial = true)
        verifyScrapedDownload(instrumentation.targetContext, ui, "Wade", "Josh Woodward",
            "929dbaa76abe68e7f3a6bca340249290387cec3ba709e717fc081f03399d4f4f")
        return "PASS: found Josh Woodward’s Wade via Search, verified the saved MP3 and played it from Finished"
    }

    private fun verifyScrapedDownload(
        context: Context, ui: SearchDriver, title: String, provider: String, expected: String, result: String = "Actions for $title",
    ) {
        val folder = checkNotNull(searchMusicFolder(context)) { "Choose a test music folder first." }
        ui.tap(result, scroll = true)
        ui.see(title)
        ui.see(provider, partial = true)
        ui.tap("Download")
        ui.tap("Add to Downloads")

        val queue = WebDownloadQueue.get(context)
        var receipt: WebDownloadEntry? = null
        await("$provider download", 55_000) {
            val row = queue.entries.value.firstOrNull {
                it.name == "$title.mp3" && it.provider == provider && it.folder == folder.toString()
            }
            check(row?.status != WebDownloadStatus.FAILED) { "$provider download failed: ${row?.detail}" }
            receipt = row?.takeIf { it.status == WebDownloadStatus.SAVED }
            receipt != null
        }
        val saved = checkNotNull(receipt?.savedUri)
        val content = checkNotNull(context.contentResolver.openInputStream(Uri.parse(saved))).use { it.readBytes() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
        check(sha256 == expected) { "Saved $provider file differed from its published MP3." }

        ui.tap("Back")
        ui.tap("Downloads")
        ui.tap("Finished")
        ui.see(provider, scroll = true)
        ui.tap("Play $title.mp3", scroll = true)
        val owner = PlaybackRuntime.owner(context)
        await("playback from the scraped track's saved file", 35_000) {
            val audio = owner.snapshot.value
            val item = owner.queue.value.current
            audio.state == UsbPlaybackState.PLAYING && audio.positionUs >= 1_000_000 &&
                item != null && runBlocking { owner.queueSource(item.id) }?.fileUri == saved
        }
    }

    fun offline(instrumentation: Instrumentation): String {
        val context = instrumentation.targetContext
        val net = context.getSystemService(ConnectivityManager::class.java)
        check(net.activeNetwork == null) { "Disconnect the test emulator from the network for offline playback." }
        val ui = SearchDriver(instrumentation)
        if (!ui.contains("Library view: Covers")) ui.tap("Library")
        ui.tap("my first jazz album", scroll = true)
        ui.tap(SECOND, scroll = true)
        val owner = PlaybackRuntime.owner(context)
        ui.see("Minimize player")
        if (owner.snapshot.value.state in setOf(UsbPlaybackState.OPEN, UsbPlaybackState.PAUSED)) ui.tap("Play playback")
        try {
            await("local offline playback", 20_000) {
                val audio = owner.snapshot.value
                owner.queue.value.current?.title == SECOND && audio.state == UsbPlaybackState.PLAYING && audio.framesAccepted > 0
            }
        } catch (failure: IllegalStateException) {
            val audio = owner.snapshot.value
            error("${failure.message}. Current: ${owner.queue.value.current?.title}. State: ${audio.state}. Frames: ${audio.framesAccepted}. Failure: ${audio.failure}. Source failed: ${owner.sourceSelectionFailed}. Focus denied: ${owner.focusDenied}.")
        }
        val current = runBlocking { owner.queueSource(checkNotNull(owner.queue.value.current).id) }
        check(current?.libraryId != null && net.activeNetwork == null)
        ui.tap("Minimize player")
        ui.tap("Search")
        ui.input(SECOND)
        ui.tap("Actions for $SECOND", scroll = true)
        ui.see("Library ·", partial = true)
        ui.see("Play")
        check(net.activeNetwork == null)
        return "PASS: played $SECOND from the imported Library album and found the local track in Search with no active network"
    }

    fun ccMixter(instrumentation: Instrumentation): String {
        val title = "Breathe (Travel Light)"
        val ui = SearchDriver(instrumentation)
        ui.tap("Search")
        ui.input(title)
        ui.tap("Actions for $title", scroll = true)
        ui.see("Open source")
        check(!ui.contains("Play") && !ui.contains("Download"))
        ui.tap("Open source")
        ui.see("https://ccmixter.org/files/snowflake/60146")
        return "PASS: found the ccMixter recording in Search and opened its exact upload page"
    }

    fun soulseek(instrumentation: Instrumentation, address: String): String {
        val context = instrumentation.targetContext
        val settings = SoulseekSettings(address, "evanna-local-test-key-only", localHttp = true)
        val companion = settings.client()
        val cancel = CancelScope()
        val releases = companion.search("JazzAlbum", cancel)
        val release = releases.firstOrNull { row ->
            row.files.any { it.path.endsWith("$FIRST.mp3") } && row.files.any { it.path.endsWith("$SECOND.mp3") }
        } ?: error("The local Soulseek peer did not return both fixture tracks.")
        val selected = release.files.single { it.path.endsWith("$FIRST.mp3") }
        companion.enqueue(release, listOf(selected), cancel)
        await("the selected Soulseek file to finish", 45_000) {
            val transfers = companion.downloads(cancel).filter { it.peer == release.peer }
            check(transfers.none { it.filename == "$SECOND.mp3" }) { "Unselected Soulseek track was queued." }
            transfers.any { it.filename == "$FIRST.mp3" && it.bytes == selected.size &&
                it.status.contains("Completed", ignoreCase = true) }
        }
        SoulseekConnection.save(context, settings)
        val ui = SearchDriver(instrumentation)
        ui.tap("Search")
        ui.tap("Downloads")
        ui.tap("Finished")
        ui.see("Soulseek via slskd", scroll = true)
        ui.see("$FIRST.mp3")
        return "PASS: found two openly shared Soulseek tracks, transferred only $FIRST via slskd, and showed it in Evanna Downloads"
    }

    private fun await(label: String, millis: Long, check: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + millis
        while (SystemClock.elapsedRealtime() < until) {
            if (check()) return
            SystemClock.sleep(200)
        }
        error("Timed out waiting for $label")
    }

    private class SearchDriver(instrumentation: Instrumentation) {
        private val automation = checkNotNull(instrumentation.uiAutomation)
        init {
            instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }

        fun contains(label: String) = nodes().any { it.matches(label) }

        fun see(label: String, scroll: Boolean = false, partial: Boolean = false) {
            var nextScroll = SystemClock.elapsedRealtime() + 1_000
            try {
                await(label, 24_000) {
                    val visible = nodes()
                    val found = visible.any {
                        it.matches(label) || partial && it.text?.contains(label, ignoreCase = true) == true
                    }
                    if (!found && scroll && SystemClock.elapsedRealtime() >= nextScroll) {
                        scrollPage(visible)
                        nextScroll = SystemClock.elapsedRealtime() + 800
                    }
                    found
                }
            } catch (failure: IllegalStateException) {
                val visible = nodes().mapNotNull { it.text?.toString() ?: it.contentDescription?.toString() }
                val description = visible.distinct().joinToString(" | ")
                android.util.Log.w("EvannaSearchProbe", "${failure.message}. Visible: $description")
                error("${failure.message}. Visible: $description")
            }
        }

        fun tap(label: String, scroll: Boolean = false, resultRow: Boolean = false) {
            var nextScroll = SystemClock.elapsedRealtime() + 2_000
            await(label, 26_000) {
                val nodes = nodes()
                val hit = nodes.any { node ->
                    val ancestors = generateSequence(node) { it.parent }.toList()
                    val topResult = !resultRow || android.graphics.Rect().also(node::getBoundsInScreen).centerY() <
                        android.graphics.Rect().also { automation.rootInActiveWindow?.getBoundsInScreen(it) }.bottom * 0.7
                    topResult && node.matches(label) && ancestors.none {
                        it.isEditable || it.matches("Artist, album or track") ||
                            label != "Open Now Playing" && it.matches("Open Now Playing")
                    } &&
                        ancestors.firstOrNull { it.isClickable && it.isEnabled }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }
                if (!hit && scroll && SystemClock.elapsedRealtime() >= nextScroll) {
                    scrollPage(nodes)
                    nextScroll = SystemClock.elapsedRealtime() + 800
                }
                hit
            }
        }


        private fun scrollPage(nodes: List<AccessibilityNodeInfo>) {
            val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            nodes.firstOrNull { action in it.actionList }?.performAction(action.id)
        }

        fun input(value: String) {
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            await("Search input", 12_000) {
                nodes().any { node ->
                    (node.isEditable || node.matches("Artist, album or track")) &&
                        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
                }
            }
            see(value)
        }

        private fun AccessibilityNodeInfo.matches(label: String) =
            text?.toString().equals(label, ignoreCase = true) || contentDescription?.toString().equals(label, ignoreCase = true)

        private fun nodes(): List<AccessibilityNodeInfo> = buildList {
            fun visit(node: AccessibilityNodeInfo) {
                if (node.isVisibleToUser) add(node)
                repeat(node.childCount) { index -> node.getChild(index)?.let(::visit) }
            }
            automation.rootInActiveWindow?.let(::visit)
        }
    }
}
