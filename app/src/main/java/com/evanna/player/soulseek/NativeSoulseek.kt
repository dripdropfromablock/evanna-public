package com.evanna.player.soulseek

import android.content.Context
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Debug-only direct peer engine. Credentials stay in memory; files stay in private staging. */
internal class NativeSoulseek(context: Context, username: String, password: String,
    host: String = "server.slsknet.org", port: Int = 2416,
    val directory: File = File(context.cacheDir, "native-soulseek-probe/${UUID.randomUUID()}"),
) : Closeable {
    private val handle = AtomicLong(nativeCreate(directory.absolutePath, JSONObject()
        .put("username", username).put("password", password).put("host", host).put("port", port).toString()))

    private var references = 1

    @Synchronized
    fun retain(): Boolean {
        if (references == 0) return false
        references++
        return true
    }

    @Synchronized
    fun cancelIfUnshared() { if (references == 1) cancel() }

    fun request(operation: String, args: JSONObject = JSONObject()): JSONObject {
        val id = handle.get()
        if (id == 0L) throw IOException("Session is closed")
        val request = args.put("op", operation).toString()
        require(request.length <= 8192)
        val response = JSONObject(nativeCall(id, request))
        if (response.has("error")) throw IOException(response.getString("error"))
        return response
    }

    fun cancel() { handle.get().takeIf { it != 0L }?.let { nativeCall(it, "{\"op\":\"cancel\"}") } }
    @Synchronized
    override fun close() {
        if (references > 0 && --references == 0) handle.getAndSet(0L).takeIf { it != 0L }?.let(::nativeClose)
    }

    companion object {
        init { System.loadLibrary("evanna_soulseek") }
        @JvmStatic private external fun nativeCreate(root: String, config: String): Long
        @JvmStatic private external fun nativeCall(handle: Long, request: String): String
        @JvmStatic private external fun nativeClose(handle: Long)
    }
}
