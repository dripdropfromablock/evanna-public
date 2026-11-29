package com.evanna.player.torrent

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

internal data class TorrentBatch(
    val selection: TorrentSelection,
    val selected: Set<Int>,
    val folder: Uri,
    val metered: Boolean,
    val saved: List<String> = emptyList(),
    val id: String = UUID.randomUUID().toString(),
) {
    val tracks = NativeTorrent.selectedTracks(selection, selected)
}

internal class TorrentBatchStore(context: Context) {
    private val root = File(context.noBackupFilesDir, "torrent-download")
    private val journal = AtomicFile(File(root, "batch.json"))
    val staging = File(root, "pieces")

    fun read(): TorrentBatch? {
        val input = try { journal.openRead() } catch (_: FileNotFoundException) {
            if (journal.baseFile.exists()) throw TorrentDownloadError("The saved torrent could not be read.")
            return null
        }
        return input.use {
            if (it.channel.size() !in 1..(2L * 1024 * 1024)) throw TorrentDownloadError("The saved torrent is invalid.")
            decode(JSONObject(it.readBytes().decodeToString()))
        }
    }

    fun decode(json: JSONObject): TorrentBatch {
        val metadata = Base64.decode(json.getString("metadata"), Base64.NO_WRAP)
        val magnet = json.optString("magnet").ifEmpty { null }
        val selected = json.getJSONArray("selected")
        val saved = json.getJSONArray("saved")
        require(selected.length() in 1..100 && saved.length() <= selected.length())
        val folder = Uri.parse(json.getString("folder"))
        require(folder.scheme == "content")
        return TorrentBatch(NativeTorrent.restoreSelection(metadata, magnet),
            (0 until selected.length()).map(selected::getInt).toSet(), folder, json.getBoolean("metered"),
            (0 until saved.length()).map(saved::getString), json.optString("id").ifEmpty { UUID.randomUUID().toString() },
        ).also { batch ->
            require(batch.tracks.size == selected.length() && batch.saved.all { Uri.parse(it).scheme == "content" })
            require(UUID.fromString(batch.id).toString() == batch.id)
        }
    }

    fun encode(batch: TorrentBatch): JSONObject = JSONObject()
        .put("id", batch.id)
        .put("metadata", Base64.encodeToString(batch.selection.metadata, Base64.NO_WRAP))
        .put("magnet", batch.selection.magnet ?: "")
        .put("selected", JSONArray(batch.selected.toList()))
        .put("folder", batch.folder.toString())
        .put("metered", batch.metered)
        .put("saved", JSONArray(batch.saved))

    fun write(batch: TorrentBatch) {
        val json = encode(batch)
        val output = journal.startWrite()
        try {
            output.write(json.toString().encodeToByteArray())
            journal.finishWrite(output)
        } catch (failure: Exception) {
            journal.failWrite(output)
            throw failure
        }
    }

    fun clear() {
        if (!staging.deleteRecursively()) throw TorrentDownloadError("Could not clear the unfinished torrent files.")
        journal.delete()
        if (journal.baseFile.exists()) throw TorrentDownloadError("Could not clear the saved torrent.")
    }
}
