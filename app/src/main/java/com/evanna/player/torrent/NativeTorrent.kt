package com.evanna.player.torrent

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.evanna.player.BuildConfig
import com.evanna.player.network.CancelScope
import com.evanna.player.webmusic.PeerDownloadInterrupted
import com.evanna.player.webmusic.PeerInterruption
import com.evanna.player.webmusic.checkPeerFolder
import com.evanna.player.webmusic.checkPeerNetwork
import com.evanna.player.webmusic.savePeerTrack
import com.evanna.player.webmusic.WEB_AUDIO_MAX_BYTES
import com.evanna.player.webmusic.WebImportError
import com.evanna.player.webmusic.WebMusicImport
import com.evanna.player.webmusic.torrentAudioContainers
import org.libtorrent4j.Address
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus.State
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.byte_vector
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.file_storage
import org.libtorrent4j.swig.int_string_map
import org.libtorrent4j.swig.ip_filter
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.string_vector
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal data class TorrentTrack(val index: Int, val name: String, val size: Long)
internal data class TorrentSelection(
    val info: TorrentInfo,
    val tracks: List<TorrentTrack>,
    val metadata: ByteArray,
    val magnet: String?,
)
internal class TorrentDownloadError(message: String) : IOException(message)

internal object NativeTorrent {
    private const val METADATA_LIMIT = 1024 * 1024
    private const val UPLOAD_LIMIT = 128 * 1024
    private const val MAX_BATCH_BYTES = 512L * 1024 * 1024
    private val downloadLock = ReentrantLock()
    private val previewLock = ReentrantLock()
    // Set in-process by the Android test; intents cannot put the engine in fixture mode.
    @Volatile internal var fixturePeerPort: Int = 0
    @Volatile internal var fixtureRecoveredBytes: Long = 0
    private val fixtureActive: Boolean get() = BuildConfig.DEBUG && fixturePeerPort != 0

    fun inspectDocument(context: Context, uri: Uri, cancel: CancelScope): TorrentSelection {
        if (uri.scheme != "content") throw TorrentDownloadError("Choose a .torrent file from Android’s file picker.")
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                cancel.checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (out.size() + count > METADATA_LIMIT) throw TorrentDownloadError("The .torrent file is larger than 1 MiB.")
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        } ?: throw TorrentDownloadError("Android could not read that .torrent file.")
        return restoreSelection(bytes, null)
    }

    fun inspectMagnet(context: Context, magnet: String, metered: Boolean, cancel: CancelScope): TorrentSelection {
        if (magnet.length !in 1..8192 || !magnet.startsWith("magnet:?", ignoreCase = true) || magnet.any(Char::isISOControl))
            throw TorrentDownloadError("Enter a valid magnet link.")
        return withSession(context, metered, cancel) { manager, root ->
            val params = parseMagnet(magnet)
            params.flags = params.flags.or_(TorrentFlags.UPLOAD_MODE)
            val handle = add(manager, params, root)
            try {
                val deadline = SystemClock.elapsedRealtime() + 45_000
                while (true) {
                    checkActive(context, metered, cancel)
                    val status = handle.status(true)
                    if (status.errorCode().isError) throw TorrentDownloadError("Could not read torrent metadata from peers.")
                    if (status.hasMetadata()) break
                    if (SystemClock.elapsedRealtime() >= deadline) throw TorrentDownloadError("No peer supplied the magnet’s file list. Try again later.")
                    Thread.sleep(250)
                }
                restoreSelection(magnetMetadata(handle, cancel), magnet)
            } finally {
                manager.remove(handle)
            }
        }
    }

    fun restoreSelection(bytes: ByteArray, magnet: String?): TorrentSelection {
        if (bytes.size !in 1..METADATA_LIMIT) throw TorrentDownloadError("The saved torrent metadata is invalid.")
        val info = runCatching { TorrentInfo(bytes) }.getOrElse {
            throw TorrentDownloadError("This file is not valid torrent metadata.")
        }
        return inspect(info, bytes, magnet)
    }

    private fun inspect(info: TorrentInfo, metadata: ByteArray, magnet: String?): TorrentSelection {
        if (!info.isValid || info.numFiles() !in 1..1024 || info.numPieces() !in 1..262_144 ||
            info.pieceLength() !in 1..(8 * 1024 * 1024)) {
            throw TorrentDownloadError("The torrent’s file list or piece size exceeds the supported limits.")
        }
        val files = info.files()
        val tracks = (0 until info.numFiles()).mapNotNull { index ->
            val flags = files.fileFlags(index)
            if (flags.and_(file_storage.flag_symlink).non_zero())
                throw TorrentDownloadError("This torrent contains a symbolic link.")
            val name = files.fileName(index)
            val size = files.fileSize(index)
            if (flags.and_(file_storage.flag_pad_file).non_zero() ||
                size !in 1..WEB_AUDIO_MAX_BYTES || name.length !in 1..240 || name.any(Char::isISOControl) ||
                name.substringAfterLast('.', "").lowercase() !in torrentAudioContainers) null
            else TorrentTrack(index, name, size)
        }
        if (tracks.isEmpty()) throw TorrentDownloadError("This torrent has no supported audio tracks up to 64 MiB.")
        return TorrentSelection(info, tracks, metadata, magnet)
    }

    fun selectedTracks(selection: TorrentSelection, selected: Set<Int>): List<TorrentTrack> {
        val tracks = selection.tracks.filter { it.index in selected }
        if (tracks.size !in 1..100 || tracks.size != selected.size || tracks.sumOf { it.size } > MAX_BATCH_BYTES)
            throw TorrentDownloadError("Choose up to 100 tracks totaling no more than 512 MiB.")
        return tracks
    }

    fun download(
        context: Context, selection: TorrentSelection, selected: Set<Int>, folder: Uri, metered: Boolean,
        staging: File, alreadySaved: Int, resuming: Boolean, cancel: CancelScope,
        progress: (String) -> Unit, onSaved: (Uri, TorrentTrack) -> Unit,
    ) {
        val tracks = selectedTracks(selection, selected)
        require(alreadySaved in tracks.indices)
        val size = tracks.sumOf { it.size }
        checkPeerFolder(context, folder)

        withSession(context, metered, cancel, staging) { manager, root ->
            if (!resuming && root.usableSpace < size * 2 + selection.info.pieceLength() * 2)
                throw TorrentDownloadError("There is not enough free space to stage and save these tracks.")
            val params = selection.magnet?.let(::parseMagnet)?.apply { set_ti(selection.info.swig()) }
                ?: loadTorrentFile(selection.metadata)
            params.flags = params.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val fileCount = selection.info.numFiles()
            // The peer-supplied filenames are display labels. The native writer only sees these local names.
            val names = int_string_map()
            repeat(fileCount) { names[it] = stagedName(it) }
            params.set_renamed_files(names)
            val currentTrack = tracks[alreadySaved].index
            params.set_file_priorities(byte_vector(ByteArray(fileCount) { if (it == currentTrack) 4 else 0 }))
            val handle = add(manager, params, root, connectFixture = false)
            try {
                if (resuming) {
                    progress("Checking saved torrent pieces…")
                    while (handle.status(true).state() in setOf(State.CHECKING_FILES, State.CHECKING_RESUME_DATA)) {
                        checkActive(context, metered, cancel)
                        Thread.sleep(100)
                    }
                    if (fixtureActive) fixtureRecoveredBytes = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)[currentTrack]
                }
                connectFixture(handle)
                var lastFlush = SystemClock.elapsedRealtime()
                for (offset in alreadySaved until tracks.size) {
                    val track = tracks[offset]
                    val label = "Track ${offset + 1} of ${tracks.size}"
                    var latest = 0L
                    var hadPeer = false
                    var lastProgress = SystemClock.elapsedRealtime()
                    while (true) {
                        checkActive(context, metered, cancel)
                        val status = handle.status(true)
                        if (status.errorCode().isError) throw TorrentDownloadError("The torrent could not continue receiving this track.")
                        val received = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)[track.index]
                        if (received == track.size) break
                        val hasPeers = status.numPeers() > 0
                        hadPeer = hadPeer || hasPeers
                        val now = SystemClock.elapsedRealtime()
                        if (received > latest) {
                            latest = received
                            lastProgress = now
                            if (now - lastFlush >= 2_000) {
                                handle.flushCache()
                                lastFlush = now
                            }
                        }
                        val idle = now - lastProgress
                        if (idle >= 120_000) {
                            if (!hadPeer) throw TorrentDownloadError("No peers connected. Resume to try again.")
                            if (!hasPeers) throw PeerDownloadInterrupted(PeerInterruption.PEER)
                            throw TorrentDownloadError("No verified data arrived for two minutes. Resume to try again.")
                        }
                        val bytes = "${received / 1024} of ${(track.size + 1023) / 1024} KiB"
                        progress(when {
                            !hasPeers && received == 0L -> "$label · Waiting for peers…"
                            !hasPeers && idle >= 15_000 -> "$label · Waiting for peers · $bytes"
                            idle >= 15_000 -> "$label · Waiting for data · $bytes"
                            else -> "$label · Downloading $bytes"
                        })
                        Thread.sleep(250)
                    }
                    val last = offset == tracks.lastIndex
                    if (last) handle.pause()
                    flush(manager, handle, cancel)
                    if (last) manager.remove(handle)
                    else {
                        val wanted = tracks.subList(alreadySaved, offset + 2).mapTo(hashSetOf()) { it.index }
                        handle.prioritizeFiles(Array(fileCount) { if (it in wanted) Priority.DEFAULT else Priority.IGNORE })
                    }
                    val file = File(root, stagedName(track.index))
                    if (file.canonicalFile.parentFile != root.canonicalFile || Files.isSymbolicLink(file.toPath()) ||
                        !file.isFile || file.length() != track.size)
                        throw TorrentDownloadError("A verified torrent piece did not produce the complete track.")
                    progress("$label · Verifying and saving…")
                    val audio = try {
                        WebMusicImport.stageTorrentAudio(file, track.name, cancel)
                    } catch (failure: WebImportError) {
                        throw TorrentDownloadError(failure.message.orEmpty())
                    }
                    val uri = savePeerTrack(context, folder, audio, cancel)
                    onSaved(uri, track)
                }
            } finally {
                if (handle.isValid) {
                    handle.pause()
                    runCatching { flush(manager, handle, CancelScope()) }
                    manager.remove(handle)
                }
            }
        }
    }

    private fun stagedName(index: Int) = "track-$index"

    private fun parseMagnet(magnet: String): add_torrent_params {
        val error = error_code()
        val params = libtorrent.parse_magnet_uri(magnet, error)
        if (error.value() != 0) throw TorrentDownloadError("Enter a valid BitTorrent magnet link.")
        return params
    }

    private fun add(manager: SessionManager, params: add_torrent_params, root: File, connectFixture: Boolean = true): TorrentHandle {
        params.save_path = root.absolutePath
        params.flags = params.flags.and_(TorrentFlags.AUTO_MANAGED.or_(TorrentFlags.PAUSED).inv())
        params.url_seeds = string_vector()
        val error = error_code()
        val handle = TorrentHandle(manager.swig().add_torrent(params, error))
        if (error.value() != 0 || !handle.isValid) throw TorrentDownloadError("The native engine could not start this torrent.")
        if (connectFixture) connectFixture(handle)
        return handle
    }

    private fun connectFixture(handle: TorrentHandle) {
        if (fixtureActive) handle.swig().connect_peer(TcpEndpoint("127.0.0.1", fixturePeerPort).swig())
    }

    private fun loadTorrentFile(metadata: ByteArray): add_torrent_params {
        val error = error_code()
        val params = add_torrent_params.load_torrent_buffer(byte_vector(metadata), error)
        if (error.value() != 0) throw TorrentDownloadError("The saved torrent metadata is invalid.")
        return params
    }

    private fun magnetMetadata(handle: TorrentHandle, cancel: CancelScope): ByteArray {
        val info = handle.torrentFile() ?: throw TorrentDownloadError("Could not read the torrent file list.")
        val section = info.swig().get_info_section()
        try {
            // Preserve the exact bencoded info dictionary. V2 magnets can get their piece hashes during the transfer.
            val prefix = "d4:info".encodeToByteArray()
            val length = section.size()
            if (length !in 1L..(METADATA_LIMIT - prefix.size - 1).toLong())
                throw TorrentDownloadError("The torrent metadata is larger than 1 MiB.")
            val metadata = ByteArray(prefix.size + length.toInt() + 1)
            prefix.copyInto(metadata)
            for (index in 0 until length.toInt()) {
                if (index % 8192 == 0) cancel.checkActive()
                metadata[prefix.size + index] = section.at(index.toLong())
            }
            metadata[metadata.lastIndex] = 'e'.code.toByte()
            return metadata
        } finally {
            section.delete()
        }
    }

    private fun flush(manager: SessionManager, handle: TorrentHandle, cancel: CancelScope) {
        val done = CountDownLatch(1)
        val listener = object : AlertListener {
            override fun types() = intArrayOf(AlertType.CACHE_FLUSHED.swig())
            override fun alert(alert: Alert<*>) { done.countDown() }
        }
        manager.addListener(listener)
        try {
            handle.flushCache()
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (!done.await(250, TimeUnit.MILLISECONDS)) {
                cancel.checkActive()
                if (SystemClock.elapsedRealtime() >= deadline) throw TorrentDownloadError("The torrent engine did not finish writing the track.")
            }
        } finally {
            manager.removeListener(listener)
        }
    }

    private fun checkActive(context: Context, metered: Boolean, cancel: CancelScope) {
        cancel.checkActive()
        checkPeerNetwork(context, metered, fixtureActive)
    }

    private inline fun <T> withSession(
        context: Context, metered: Boolean, cancel: CancelScope, staging: File? = null, run: (SessionManager, File) -> T,
    ): T {
        checkActive(context, metered, cancel)
        val lock = if (staging == null) previewLock else downloadLock
        if (!lock.tryLock()) throw TorrentDownloadError("Another torrent operation is already running.")
        try {
            val root = staging ?: Files.createTempDirectory(context.cacheDir.toPath(), "evanna-torrent-").toFile()
            if (!root.isDirectory && !root.mkdirs()) throw TorrentDownloadError("Could not open torrent storage.")
            val manager = SessionManager()
            try {
                val settings = SettingsPack().listenInterfaces(if (fixtureActive) "127.0.0.1:0" else "0.0.0.0:0")
                    .uploadRateLimit(UPLOAD_LIMIT).connectionsLimit(24)
                settings.setEnableDht(!fixtureActive)
                settings.setEnableLsd(false)
                if (fixtureActive) {
                    settings.setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), false)
                    settings.setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), false)
                }
                settings.setMaxMetadataSize(METADATA_LIMIT)
                settings.setInteger(settings_pack.int_types.hashing_threads.swigValue(), 1)
                settings.setInteger(settings_pack.int_types.aio_threads.swigValue(), 1)
                for (flag in arrayOf(settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp)) {
                    settings.setBoolean(flag.swigValue(), false)
                }
                manager.start(SessionParams(settings))
                val classes = ip_filter()
                classes.add_rule(Address.parseIp("0.0.0.0").swig(), Address.parseIp("255.255.255.255").swig(), 1)
                classes.add_rule(Address.parseIp("::").swig(), Address.parseIp("ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff").swig(), 1)
                manager.swig().set_peer_class_filter(classes)
                check(manager.uploadRateLimit() == UPLOAD_LIMIT)
                return run(manager, root)
            } finally {
                manager.stop()
                if (staging == null) root.deleteRecursively()
            }
        } finally {
            lock.unlock()
        }
    }
}