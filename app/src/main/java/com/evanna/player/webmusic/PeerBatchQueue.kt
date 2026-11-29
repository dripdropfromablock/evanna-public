package com.evanna.player.webmusic

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

internal data class QueuedPeerBatch(val id: String, val names: List<String>, val payload: JSONObject)

internal class PeerBatchQueue(private val directory: String) {
    private val mutableWaiting = MutableStateFlow(emptyList<QueuedPeerBatch>())
    val waiting = mutableWaiting.asStateFlow()
    private var entries: List<QueuedPeerBatch>? = null
    private var claimed: String? = null

    private fun journal(context: Context) = AtomicFile(File(context.noBackupFilesDir, "$directory/waiting.json"))

    @Synchronized
    fun load(context: Context, activeId: String?) {
        if (entries != null) return
        val journal = journal(context)
        val saved = try {
            journal.openRead().use { stream ->
                require(stream.channel.size() in 2..(16L * 1024 * 1024))
                val rows = JSONArray(stream.readBytes().decodeToString())
                require(rows.length() <= LIMIT)
                List(rows.length()) { index ->
                    val row = rows.getJSONObject(index)
                    val id = row.getString("id")
                    require(UUID.fromString(id).toString() == id)
                    val names = row.getJSONArray("names")
                    require(names.length() in 1..100)
                    QueuedPeerBatch(id, List(names.length(), names::getString), row.getJSONObject("batch"))
                }
            }
        } catch (_: FileNotFoundException) {
            if (journal.baseFile.exists()) throw IOException("Could not read the download queue.")
            emptyList()
        }
        require(saved.map { it.id }.distinct().size == saved.size)
        // The current batch may have been committed just before process death.
        val waiting = saved.filterNot { it.id == activeId }
        if (waiting == saved) publish(waiting) else commit(context, waiting)
    }

    @Synchronized
    fun add(context: Context, entry: QueuedPeerBatch) {
        val next = entries ?: throw IOException("Downloads is still loading.")
        if (next.size >= LIMIT) throw IOException("This source already has $LIMIT waiting downloads.")
        commit(context, next + entry)
    }

    @Synchronized
    fun claim(): QueuedPeerBatch? {
        if (claimed != null) return null
        val next = entries?.firstOrNull() ?: return null
        claimed = next.id
        publish(checkNotNull(entries))
        return next
    }

    @Synchronized
    fun release(id: String) {
        if (claimed != id) return
        claimed = null
        publish(checkNotNull(entries))
    }

    @Synchronized
    fun promoted(context: Context, id: String) {
        val current = checkNotNull(entries)
        val next = current.filterNot { it.id == id }
        if (next != current) commit(context, next)
        if (claimed == id) claimed = null
    }

    @Synchronized
    fun remove(context: Context, id: String) {
        if (claimed != id) promoted(context, id)
    }

    @Synchronized
    fun updatePayloads(context: Context, update: (JSONObject) -> JSONObject) {
        val current = checkNotNull(entries)
        val next = current.map { entry -> entry.copy(payload = update(entry.payload)) }
        if (next != current) commit(context, next)
    }

    private fun publish(next: List<QueuedPeerBatch>) {
        entries = next
        mutableWaiting.value = next.filterNot { it.id == claimed }
    }

    private fun commit(context: Context, next: List<QueuedPeerBatch>) {
        val rows = JSONArray(next.map {
            JSONObject().put("id", it.id).put("names", JSONArray(it.names)).put("batch", it.payload)
        })
        val journal = journal(context)
        val output = journal.startWrite()
        try {
            output.write(rows.toString().encodeToByteArray())
            journal.finishWrite(output)
            publish(next)
        } catch (failure: Exception) {
            journal.failWrite(output)
            throw failure
        }
    }

    private companion object { const val LIMIT = 8 }
}
