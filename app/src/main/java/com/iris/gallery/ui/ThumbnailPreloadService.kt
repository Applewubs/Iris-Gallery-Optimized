package com.iris.gallery.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.iris.gallery.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Runs [ThumbnailPreloader] as a foreground service, so the preload keeps going when the app is left
 * or the screen turns off. The notification shows the progress and has a cancel button.
 */
class ThumbnailPreloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val notifyLock = Any()
    private var finished = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            val running = job
            if (running != null && running.isActive) running.cancel() else stopSelf()
            return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY

        createChannel()
        val first = buildNotification(ThumbnailPreloader.Progress())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, first)
        }

        val manager = getSystemService(NotificationManager::class.java)
        synchronized(notifyLock) { finished = false }
        job = scope.launch {
            val watcher = launch {
                ThumbnailPreloader.progress.collect { progress ->
                    if (progress.state == ThumbnailPreloader.State.RUNNING) {
                        synchronized(notifyLock) {
                            if (!finished) manager.notify(NOTIFICATION_ID, buildNotification(progress))
                        }
                    }
                }
            }
            try {
                ThumbnailPreloader.run(applicationContext, ThumbnailPlan.entries)
            } finally {
                watcher.cancel()
                synchronized(notifyLock) { finished = true }
                stopForeground(STOP_FOREGROUND_REMOVE)
                manager.cancel(NOTIFICATION_ID)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    // Android 15 limits how long a data sync service may run; stop cleanly when it says so.
    override fun onTimeout(startId: Int, fgsType: Int) {
        job?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.thumb_preload_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(progress: ThumbnailPreloader.Progress): Notification {
        val cancel = PendingIntent.getService(
            this,
            0,
            Intent(this, ThumbnailPreloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.thumb_preload_notification_title))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.thumb_cache_cancel), cancel)
        if (progress.total > 0) {
            builder
                .setContentText(getString(R.string.thumb_cache_progress, progress.processed, progress.total))
                .setProgress(progress.total, progress.processed, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "thumbnail_preload"
        private const val NOTIFICATION_ID = 4711
        private const val ACTION_CANCEL = "com.iris.gallery.action.CANCEL_THUMBNAIL_PRELOAD"

        fun start(context: Context) {
            val intent = Intent(context, ThumbnailPreloadService::class.java)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            // A plain startService is enough here: the service is already running in the foreground.
            context.startService(
                Intent(context, ThumbnailPreloadService::class.java).setAction(ACTION_CANCEL)
            )
        }
    }
}
