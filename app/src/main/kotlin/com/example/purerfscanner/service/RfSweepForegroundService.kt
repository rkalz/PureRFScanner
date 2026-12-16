package com.example.purerfscanner.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.purerfscanner.MainActivity

/**
 * Location-typed Foreground Service keeping one-shot manual RF sweeps alive until completion
 * when the user switches away or locks the screen, then firing a local completion notification.
 *
 * Zero network permissions; never started when Continuous Mode is enabled.
 */
class RfSweepForegroundService : Service() {

    companion object {
        const val ACTION_UPDATE_PROGRESS = "com.example.purerfscanner.action.UPDATE_PROGRESS"
        const val ACTION_STOP_SWEEP = "com.example.purerfscanner.action.STOP_SWEEP"

        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_BODY = "extra_body"

        private const val CHANNEL_PROGRESS = "purerf_sweep_progress"
        private const val CHANNEL_COMPLETE = "purerf_sweep_complete"

        private const val NOTIF_ID_PROGRESS = 4101
        private const val NOTIF_ID_COMPLETE = 4102

        @Volatile
        var onStopRequestedFromNotification: (() -> Unit)? = null

        fun startOrUpdateProgress(context: Context, title: String, body: String) {
            if (!hasLocationPermission(context)) return
            ensureChannels(context)
            val intent = Intent(context, RfSweepForegroundService::class.java).apply {
                action = ACTION_UPDATE_PROGRESS
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_BODY, body)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stopProgress(context: Context) {
            runCatching {
                context.stopService(Intent(context, RfSweepForegroundService::class.java))
            }
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID_PROGRESS)
            }
        }

        fun postCompletionNotification(context: Context, title: String, body: String) {
            if (!canPostNotifications(context)) return
            ensureChannels(context)
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val notification = NotificationCompat.Builder(context, CHANNEL_COMPLETE)
                .setSmallIcon(resolveSmallIconRes(context))
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setAutoCancel(true)
                .setContentIntent(openAppPendingIntent(context))
                .build()
            runCatching {
                nm.notify(NOTIF_ID_COMPLETE, notification)
            }
        }

        fun dismissCompletionNotification(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID_COMPLETE)
            }
        }

        fun canPostNotifications(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= 33) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

        private fun hasLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        private fun ensureChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS,
                "Active RF Scan Progress",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live band progress while a manual RF scan finishes in the background"
                setShowBadge(false)
            }
            val completeChannel = NotificationChannel(
                CHANNEL_COMPLETE,
                "RF Scan Completed",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alert when a manual background RF scan finishes"
            }
            nm.createNotificationChannel(progressChannel)
            nm.createNotificationChannel(completeChannel)
        }

        private fun openAppPendingIntent(context: Context): PendingIntent {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun stopSweepPendingIntent(context: Context): PendingIntent {
            val stopIntent = Intent(context, RfSweepForegroundService::class.java).apply {
                action = ACTION_STOP_SWEEP
            }
            return PendingIntent.getService(
                context,
                1,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun resolveSmallIconRes(context: Context): Int =
            context.resources.getIdentifier("ic_stat_rf", "drawable", context.packageName)
                .takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info

        internal fun buildProgressNotification(context: Context, title: String, body: String): Notification =
            NotificationCompat.Builder(context, CHANNEL_PROGRESS)
                .setSmallIcon(resolveSmallIconRes(context))
                .setContentTitle(title)
                .setContentText(body)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setContentIntent(openAppPendingIntent(context))
                .addAction(0, "Stop", stopSweepPendingIntent(context))
                .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SWEEP) {
            onStopRequestedFromNotification?.invoke()
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannels(this)
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Scanning RF Spectrum..." }
        val body = intent?.getStringExtra(EXTRA_BODY).orEmpty().ifBlank { "Manual sweep in progress" }
        val notification = buildProgressNotification(this, title, body)

        val fgsType = if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIF_ID_PROGRESS, notification, fgsType)
        }.onFailure {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        onStopRequestedFromNotification?.invoke()
        stopForegroundCompat()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }
}
