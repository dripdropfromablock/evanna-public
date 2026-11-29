package com.evanna.player.torrent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.evanna.player.webmusic.activeDownloadsIntent

class TorrentDownloadService : Service() {
    private var running: TorrentDownloads.Work? = null
    private var lastStartId = 0
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == PAUSE) {
            if (running == null) stopSelfResult(startId) else TorrentDownloads.pause()
            return START_NOT_STICKY
        }
        if (running != null) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Torrent downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION, notification("Starting torrent…"))
        runNext(manager)
        return START_NOT_STICKY
    }

    private fun runNext(manager: NotificationManager) {
        running = TorrentDownloads.runPending(this, { detail ->
            manager.notify(NOTIFICATION, notification(detail))
        }) { if (!stopping) runNext(manager) }
        if (running == null) stopSelfResult(lastStartId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopping = true
        running?.cancel?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        running?.cancel?.cancel()
        super.onDestroy()
    }

    private fun notification(detail: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 520, activeDownloadsIntent(this), flags)
        val pause = Intent(this, TorrentDownloadService::class.java).setAction(PAUSE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Torrent downloads").setContentText(detail).setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Pause", PendingIntent.getService(this, 521, pause, flags)).build())
            .build()
    }

    private companion object {
        const val CHANNEL = "torrent-downloads"
        const val NOTIFICATION = 6082
        const val PAUSE = "pause-torrent-download"
    }
}
