package com.evanna.player.soulseek

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.evanna.player.network.CancelScope
import com.evanna.player.webmusic.PeerDownloadInterrupted
import com.evanna.player.webmusic.PeerInterruption
import com.evanna.player.webmusic.savePeerTrack
import com.evanna.player.webmusic.WEB_AUDIO_MAX_BYTES
import com.evanna.player.webmusic.WebMusicImport
import org.json.JSONObject
import java.io.File

internal fun canDownloadSoulseekTrack(result: JSONObject): Boolean =
    result.optLong("size") in 1..WEB_AUDIO_MAX_BYTES &&
        result.optString("path").substringAfterLast('.', "").let { it.equals("mp3", true) || it.equals("flac", true) }

internal fun downloadSoulseekTrack(
    context: Context,
    engine: NativeSoulseek,
    result: JSONObject,
    job: String,
    folder: Uri,
    cancel: CancelScope,
    checkNetwork: () -> Unit,
    progress: (String) -> Unit,
): Uri {
    check(canDownloadSoulseekTrack(result)) { "Choose an MP3 or FLAC up to 64 MiB." }
    val peer = result.getString("peer")
    val path = result.getString("path")
    val size = result.getLong("size")
    val directory = File(engine.directory, job)
    val identity = JSONObject().put("peer", peer).put("path", path)
    var queued = false
    try {
        cancel.checkActive()
        checkNetwork()
        val request = engine.request("receive", JSONObject(identity.toString()).put("id", job).put("size", size))
        val file = File(request.getString("file"))
        queued = request.getBoolean("queued")
        if (queued) progress("Waiting for peer…")
        // shortcut: ten minutes per attempt, tune from real peer queue data.
        val deadline = SystemClock.elapsedRealtime() + 10 * 60_000
        while (queued) {
            cancel.checkActive()
            checkNetwork()
            val rows = engine.request("status").getJSONArray("transfers")
            val status = (0 until rows.length()).asSequence().map(rows::getJSONObject)
                .firstOrNull { it.getString("peer") == peer && it.getString("path") == path }
                ?: throw PeerDownloadInterrupted(PeerInterruption.PEER)
            if (status.getBoolean("completed")) break
            if (status.getBoolean("terminal")) throw PeerDownloadInterrupted(PeerInterruption.PEER)
            val queuePosition = status.optInt("queuePosition")
            progress(when (status.getString("state")) {
                "Receiving" -> "Downloading ${status.getLong("bytes") / 1024} of ${(size + 1023) / 1024} KiB"
                else -> if (queuePosition > 0) "Waiting for peer · position $queuePosition" else "Waiting for peer…"
            })
            if (SystemClock.elapsedRealtime() >= deadline) throw PeerDownloadInterrupted(PeerInterruption.PEER)
            Thread.sleep(300)
        }
        check(file.canonicalFile.parentFile == directory.canonicalFile && file.isFile && file.length() == size) {
            "The downloaded file is incomplete."
        }
        progress("Verifying and saving…")
        val audio = WebMusicImport.stageAudio(file, path, null, cancel)
        return savePeerTrack(context, folder, audio, cancel)
    } finally {
        if (queued) runCatching { engine.request("release", identity) }
    }
}
