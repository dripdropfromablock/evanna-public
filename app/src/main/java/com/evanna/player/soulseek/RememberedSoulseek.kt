package com.evanna.player.soulseek

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.GeneralSecurityException
import org.json.JSONException

internal class RememberedSoulseek(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "soulseek-login"))

    fun read(): SoulseekLogin? = synchronized(lock) {
        try {
            val sealed = file.openRead().use {
                if (it.channel.size() !in 1..4096L) throw IllegalArgumentException("Invalid login size")
                it.readBytes().decodeToString()
            }
            SoulseekLogin.unseal(record, sealed)
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            null
        } catch (_: GeneralSecurityException) {
            clear()
            null
        } catch (_: IllegalArgumentException) {
            clear()
            null
        } catch (_: JSONException) {
            clear()
            null
        }
    }

    fun write(login: SoulseekLogin) = synchronized(lock) {
        val sealed = login.seal(record).encodeToByteArray()
        val output = file.startWrite()
        try {
            output.write(sealed)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    fun clear() = synchronized(lock) {
        file.delete()
        if (file.baseFile.exists()) throw IOException("Could not forget the saved login.")
    }

    private companion object {
        const val record = "remembered-login-v1"
        val lock = Any()
    }
}
