// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.*
import androidx.media3.exoplayer.scheduler.Scheduler
import app.whisp.MainActivity
import app.whisp.R
import app.whisp.WhispApp
import app.whisp.system.ExternalIntentParser

@androidx.annotation.OptIn(UnstableApi::class)
class OfflineService :
    DownloadService(
        2,
        // Refresh download progress notifications at 0.5 Hz instead of 1 Hz to cut SystemUI
        // Binder wakeups during long screen-off offline downloads.
        2_000L,
        "offline",
        R.string.download_channel,
        0,
    ) {
    private val media
        get() = (application as WhispApp).graph.media

    private val notificationHelper by lazy { DownloadNotificationHelper(this, "offline") }

    override fun getDownloadManager(): DownloadManager = media.downloadManager

    // Avoid PlatformScheduler on API 31–36: its background JobService calls
    // startForegroundService() without try/catch, triggering
    // ForegroundServiceStartNotAllowedException.
    override fun getScheduler(): Scheduler? = null

    private val contentIntent by lazy {
        PendingIntent.getActivity(
            this,
            1702,
            Intent(this, MainActivity::class.java)
                .setAction(ExternalIntentParser.ACTION_OPEN_STORAGE)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    override fun getForegroundNotification(
        downloads: MutableList<Download>,
        notMetRequirements: Int,
    ): Notification =
        notificationHelper.buildProgressNotification(
            this,
            R.drawable.ic_whisp,
            contentIntent,
            "离线保存",
            downloads,
            notMetRequirements,
        )

    override fun onTimeout(startId: Int, fgsType: Int) {
        media.downloadManager.pauseDownloads()
        (application as? WhispApp)?.graph?.messages?.tryEmit("后台下载已达系统时长上限，已暂停，可前往存储页继续")
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null) {
                val notice =
                    NotificationCompat.Builder(this, "offline")
                        .setSmallIcon(R.drawable.ic_whisp)
                        .setContentTitle("离线保存已暂停")
                        .setContentText("后台下载达到系统时长限制，点此打开存储页继续")
                        .setContentIntent(contentIntent)
                        .setAutoCancel(true)
                        .build()
                nm.notify(1703, notice)
            }
        } catch (_: Exception) {}
        stopSelf()
    }
}
