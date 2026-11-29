package com.evanna.player.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.evanna.player.network.CancelScope

import com.google.common.util.concurrent.Futures
import java.io.Closeable
import java.util.concurrent.TimeUnit

/** Used on the download worker. The session only accepts each track after the previous queue entry. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class DownloadedAlbumPlayback(context: Context) : Closeable {
    private val app = context.applicationContext
    private val connection = MediaController.Builder(app,
        SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync()
    private var tail: String? = null

    fun queue(uri: Uri, title: String, cancel: CancelScope): Boolean {
        val controller = connection.get(10, TimeUnit.SECONDS)
        val previous = tail
        val request = Futures.submitAsync({
            cancel.checkActive()
            controller.sendCustomCommand(SessionCommand(PlaybackService.QUEUE_DOWNLOADED_TRACK, Bundle.EMPTY), Bundle().apply {
                putString(PlaybackService.FILE_URI, uri.toString())
                putString(PlaybackService.DOWNLOAD_TITLE, title)
                previous?.let { putString(PlaybackService.QUEUE_ID, it) }
            })
        }, app.mainExecutor)
        val stop = cancel.watch { request.cancel(false) }
        return try {
            val result = request.get(15, TimeUnit.SECONDS)
            if (result.resultCode != SessionResult.RESULT_SUCCESS) false
            else {
                tail = result.extras.getString(PlaybackService.QUEUE_ID)
                tail != null
            }
        } finally {
            stop()
            if (!request.isDone) request.cancel(false)
        }
    }

    override fun close() {
        app.mainExecutor.execute { MediaController.releaseFuture(connection) }
    }
}
