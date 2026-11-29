package com.evanna.player.torrent

import android.app.Instrumentation
import android.os.SystemClock
import org.libtorrent4j.*
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.swig.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Local generated audio only: never contacts a tracker, DHT or public peer. */
object TorrentEngineProbe {
    private const val UPLOAD_LIMIT = 128 * 1024

    @JvmStatic fun run(instrumentation: Instrumentation): String {
        val root = File(instrumentation.targetContext.cacheDir, "torrent-probe-${UUID.randomUUID()}")
        check(root.mkdir())
        val source = File(root, "source/album").apply { check(mkdirs()) }
        val destination = File(root, "received").apply { check(mkdirs()) }
        val selected = File(source, "01-selected.wav").apply { writeBytes(wave()) }
        File(source, "02-skipped.wav").writeBytes(wave())
        val metadata = TorrentBuilder().path(source).flags(TorrentBuilder.V1_ONLY).pieceSize(65536)
            .generate().entry().bencode()
        val info = TorrentInfo(metadata)
        val index = (0 until info.numFiles()).single { info.files().fileName(it) == selected.name }
        val skipped = (0 until info.numFiles()).single { it != index }
        val seed = SessionManager()
        var receiver = SessionManager()
        try {
            start(seed, false)
            seed.download(info, source.parentFile)
            await("seed file checking") { seed.find(info.infoHash())?.status(true)?.isSeeding == true }
            val port = seed.swig().listen_port()
            check(port > 0)
            start(receiver, true)
            var transfer = add(receiver, metadata, destination, index, null)
            connect(transfer, port)
            await("first verified piece") { transfer.fileProgress()[index] >= 65536 }
            check(transfer.fileProgress()[index] < selected.length())
            transfer.pause()
            await("pause") { transfer.status(true).numPeers() == 0 }
            val before = transfer.fileProgress(TorrentHandle.PIECE_GRANULARITY)[index]
            check(before >= 65536)
            val resume = saveResume(receiver, transfer)
            check(resume.isNotEmpty())
            receiver.stop()
            check(!receiver.isRunning)

            receiver = SessionManager()
            start(receiver, true)
            transfer = add(receiver, metadata, destination, index, resume)
            check(transfer.filePriority(skipped) == Priority.IGNORE)
            await("saved verified pieces") { transfer.fileProgress(TorrentHandle.PIECE_GRANULARITY)[index] >= before }
            var peakPssKiB = android.os.Debug.getPss()
            val resumedAt = SystemClock.elapsedRealtime()
            var nextPssSample = resumedAt + 2_000
            transfer.resume()
            connect(transfer, port)
            await("selected file completion", 45000) {
                val now = SystemClock.elapsedRealtime()
                if (now >= nextPssSample) {
                    peakPssKiB = maxOf(peakPssKiB, android.os.Debug.getPss())
                    nextPssSample = now + 2_000
                }
                transfer.fileProgress()[index] == selected.length()
            }
            val resumeElapsedMs = SystemClock.elapsedRealtime() - resumedAt
            check(transfer.status(true).isFinished && !transfer.status(true).isSeeding)
            check(transfer.fileProgress()[skipped] == 0L)
            // Selected-file completion ends participation, even though the rest of the torrent is absent.
            receiver.remove(transfer)
            check(receiver.swig().get_torrents().isEmpty())
            receiver.stop()
            val received = File(destination, info.files().filePath(index))
            check(digest(selected).contentEquals(digest(received))) { "Selected audio bytes changed" }
            check(!File(destination, info.files().filePath(skipped)).exists()) { "Skipped audio was written" }
            check(seed.lastAlertError() == null && receiver.lastAlertError() == null)
            return "PASS: libtorrent ${libtorrent.version()}, loopback audio torrent; selected-only SHA-256 exact; " +
                "restored $before verified bytes before reconnecting; 128 KiB/s configured global cap with local peers in that class; stopped before seeding. " +
                "Resume completed ${selected.length() - before} bytes in ${resumeElapsedMs} ms with peak sampled PSS ${peakPssKiB} KiB."
        } finally {
            receiver.stop()
            seed.stop()
            check(root.deleteRecursively())
        }
    }

    internal fun start(manager: SessionManager, receiving: Boolean) {
        val settings = SettingsPack().listenInterfaces("127.0.0.1:0").uploadRateLimit(UPLOAD_LIMIT).connectionsLimit(8)
        settings.setEnableDht(false)
        settings.setEnableLsd(false)
        for (flag in arrayOf(settings_pack.bool_types.enable_upnp, settings_pack.bool_types.enable_natpmp,
            settings_pack.bool_types.enable_incoming_utp, settings_pack.bool_types.enable_outgoing_utp)) {
            settings.setBoolean(flag.swigValue(), false)
        }
        settings.setInteger(settings_pack.int_types.hashing_threads.swigValue(), 1)
        settings.setInteger(settings_pack.int_types.aio_threads.swigValue(), 1)
        if (receiving) settings.downloadRateLimit(64 * 1024)
        manager.start(SessionParams(settings))
        val classes = ip_filter()
        classes.add_rule(Address.parseIp("0.0.0.0").swig(), Address.parseIp("255.255.255.255").swig(), 1)
        classes.add_rule(Address.parseIp("::").swig(), Address.parseIp("ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff").swig(), 1)
        manager.swig().set_peer_class_filter(classes)
        check(manager.swig().get_peer_class_filter().access(Address.parseIp("127.0.0.1").swig()) == 1L)
        check(manager.uploadRateLimit() == UPLOAD_LIMIT && !manager.isDhtRunning)
    }

    private fun add(manager: SessionManager, metadata: ByteArray, destination: File, selected: Int, resume: ByteArray?): TorrentHandle {
        val info = TorrentInfo(metadata)
        val error = error_code()
        val params = if (resume == null) add_torrent_params.load_torrent_buffer(byte_vector(metadata), error)
        else libtorrent.read_resume_data_ex(byte_vector(resume), error)
        check(error.value() == 0) { "Invalid resume data" }
        params.save_path = destination.absolutePath
        val unmanaged = params.flags.and_(TorrentFlags.AUTO_MANAGED.inv())
        params.flags = if (resume == null) unmanaged.and_(TorrentFlags.PAUSED.inv()) else unmanaged.or_(TorrentFlags.PAUSED)
        params.peers = tcp_endpoint_vector()
        params.set_file_priorities(byte_vector(ByteArray(info.numFiles()) { if (it == selected) 4 else 0 }))
        val handle = TorrentHandle(manager.swig().add_torrent(params, error))
        check(error.value() == 0 && handle.isValid) { "Cannot add fixture torrent" }
        return handle
    }

    private fun connect(handle: TorrentHandle, port: Int) {
        handle.swig().connect_peer(TcpEndpoint("127.0.0.1", port).swig())
    }

    private fun saveResume(manager: SessionManager, handle: TorrentHandle): ByteArray {
        val latch = CountDownLatch(1)
        val bytes = AtomicReference<ByteArray>()
        val listener = object : AlertListener {
            override fun types() = intArrayOf(AlertType.SAVE_RESUME_DATA.swig(), AlertType.SAVE_RESUME_DATA_FAILED.swig())
            override fun alert(alert: Alert<*>) {
                if (alert is SaveResumeDataAlert) bytes.set(AddTorrentParams.writeResumeData(alert.params()).bencode())
                latch.countDown()
            }
        }
        manager.addListener(listener)
        try {
            handle.saveResumeData(TorrentHandle.FLUSH_DISK_CACHE.or_(TorrentHandle.SAVE_INFO_DICT))
            check(latch.await(10, TimeUnit.SECONDS)) { "Resume data timed out" }
            return checkNotNull(bytes.get()) { "Resume data failed" }
        } finally { manager.removeListener(listener) }
    }

    private fun await(label: String, timeout: Long = 15000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $label" }
            SystemClock.sleep(50)
        }
    }

    private fun digest(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    private fun wave(): ByteArray {
        val bytes = ByteArray(1024 * 1024)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(bytes.size - 8); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(22050); putInt(44100); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(bytes.size - 44)
            while (remaining() >= 2) putShort(((position() % 128 - 64) * 300).toShort())
        }
        return bytes
    }
}
