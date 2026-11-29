package com.evanna.player.playback

import android.app.Instrumentation
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import com.evanna.player.library.LrcLib
import com.evanna.player.metadata.sidecarBackupFixture
import org.json.JSONObject
import java.io.File

internal object PublicationAndLyricsProbe {
    fun arm(instrumentation: Instrumentation, probe: String, fixture: String) {
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".sourcesqa"))
        fun status(message: String) {
            instrumentation.sendStatus(1, Bundle().apply { putString("progress", message) })
        }
        if (probe == "tag-publication-process-death") {
            check(fixture == "Glass Harbor.flac")
            sidecarBackupFixture = { source ->
                check(source.filename == fixture && source.root.contains("Evanna-baseline")) {
                    "Unexpected document at the publication boundary"
                }
                Process.killProcess(Process.myPid())
            }
        } else {
            check(fixture == "Delayed Lyric A")
            val release = File(context.cacheDir, "lyrics-delay-release")
            check(!release.exists())
            LrcLib.fixtureResponse = { path, parameters ->
                val title = parameters["track_name"] ?: parameters["q"]
                if (path == "/api/search") "[]" else when (title) {
                    fixture -> {
                        status("Delayed successful reply waiting for release")
                        val deadline = SystemClock.elapsedRealtime() + 15_000
                        while (!release.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25)
                        check(release.exists()) { "The delayed reply was never released" }
                        status("Delayed successful reply delivered")
                        JSONObject().put("trackName", fixture).put("duration", 90)
                            .put("syncedLyrics", "[00:00.00]Delayed reply fixture A").toString()
                    }
                    "Delayed Lyric B" -> JSONObject().put("trackName", title).put("duration", 90)
                        .put("instrumental", true).toString()
                    else -> null
                }
            }
        }
        status("Fixture armed in Sources QA")
        try {
            SystemClock.sleep(150_000)
        } finally {
            sidecarBackupFixture = null
            LrcLib.fixtureResponse = null
        }
    }
}
