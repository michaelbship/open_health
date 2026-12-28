package md.thomas.openoura.ble

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo
import md.thomas.openoura.MainActivity
import md.thomas.openoura.R

/**
 * Sync notifications:
 *  1. The ongoing low-importance notification shown while [RingSyncWorker] runs on
 *     WorkManager's foreground service (`setOngoing(true)`, clears when the worker finishes).
 *  2. A dismissible default-importance alert posted by [StaleSyncAlert] if the ring hasn't
 *     synced in 36+ hours (Oura Ring 5 holds ~72 hours of onboard data).
 */
object SyncNotifications {
    const val ID = 1
    const val STALE_ALERT_ID = 2
    private const val CHANNEL = "ring-sync"
    private const val ALERT_CHANNEL = "ring-sync-alerts"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Ring sync", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown only while Open Oura is talking to your ring."
                setShowBadge(false)
            }
        )
    }

    fun ensureAlertChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(ALERT_CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL, "Sync Alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Notifies you when your ring hasn't synced in 36+ hours so recent nights aren't overwritten."
            }
        )
    }

    fun canPostNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun build(context: Context, text: String): Notification {
        ensureChannel(context)
        return Notification.Builder(context, CHANNEL)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_sync)
            .setOngoing(true)
            .build()
    }

    fun buildStaleAlert(context: Context, staleHours: Long): Notification {
        ensureAlertChannel(context)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            STALE_ALERT_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = "Open the app or place your ring on its charger so recent nights aren't overwritten."
        return Notification.Builder(context, ALERT_CHANNEL)
            .setContentTitle("Ring hasn't synced in $staleHours hours")
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(R.drawable.ic_sync)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
    }

    fun cancelStaleAlert(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(STALE_ALERT_ID)
        }
    }

    /**
     * A `connectedDevice` foreground service: the sync only makes sense while a BLE device is
     * within reach, and it is the type the app already declares (both the permission and the
     * merged WorkManager SystemForegroundService entry in the manifest).
     */
    fun foregroundInfo(context: Context, text: String): ForegroundInfo {
        val notification = build(context, text)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            ForegroundInfo(ID, notification)
        }
    }
}
