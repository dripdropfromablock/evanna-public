package com.evanna.player.soulseek

import android.app.Instrumentation
import android.content.Intent
import android.os.Debug
import org.json.JSONObject
import java.io.IOException

internal object SoulseekEngineProbe {
    fun run(instrumentation: Instrumentation, manual: Boolean): String {
        val context = instrumentation.targetContext
        if (manual) {
            instrumentation.startActivitySync(Intent(context, SoulseekEngineActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Opened native Soulseek engine test; sign in manually with an existing account. No account was created."
        }
        val beforePss = Debug.getPss()
        val client = NativeSoulseek(context, "evanna-controlled-fixture", "not-a-public-account", "127.0.0.1", 2416)
        try {
            val status = client.request("status")
            check(status.getInt("sharedFiles") == 0 && status.getInt("uploads") == 0)
            val badPath = runCatching { client.request("receive", JSONObject().put("peer", "fixture")
                .put("path", "../private.flac").put("size", 5).put("id", "fixture")) }.exceptionOrNull()
            check(badPath is IOException && badPath.message == "Unsupported peer filename")
            client.cancel()
            check(runCatching { client.request("status") }.exceptionOrNull() is IOException)
            client.close()
            check(runCatching { client.request("status") }.exceptionOrNull() is IOException)
            return "Android JNI engine loaded; empty shares/uploads, path traversal rejection, cancellation and closed-session checks passed. " +
                "Idle process PSS ${Debug.getPss()} KiB (before load $beforePss KiB; diagnostic, not a load benchmark). No public account or music folder accessed."
        } finally {
            client.close()
            check(client.directory.deleteRecursively())
        }
    }
}
