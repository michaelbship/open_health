package md.thomas.openoura.ble

import android.app.NotificationManager
import android.content.Context
import md.thomas.openoura.diag.Diagnostics.log
import md.thomas.openoura.store.Prefs
import md.thomas.openoura.store.RingKeyStore

/**
 * Alerts the wearer when the ring has not completed a sync in 36+ hours.
 *
 * Oura Ring 5 stores roughly 3 days (72 hours) of data onboard before overwriting the
 * oldest nights. Alerting at 36 hours (rate-limited to once per 12 hours, cleared on the
 * next successful sync) gives plenty of margin to open the app or drop the ring on its
 * charger before any night is lost.
 */
object StaleSyncAlert {
    const val STALE_THRESHOLD_MS = 36L * 60 * 60 * 1000
    const val ALERT_COOLDOWN_MS = 12L * 60 * 60 * 1000
    private const val HOUR_MS = 60L * 60 * 1000

    internal data class Decision(
        val shouldAlert: Boolean,
        val staleHours: Long? = null,
    )

    /**
     * Pure threshold + cooldown decision, kept free of Android APIs so it can be verified
     * exhaustively in JVM unit tests.
     */
    internal fun evaluate(
        hasStoredKey: Boolean,
        lastSuccessfulSyncAtMs: Long?,
        lastAlertAtMs: Long?,
        nowMs: Long,
    ): Decision {
        if (!hasStoredKey) return Decision(shouldAlert = false)
        if (lastSuccessfulSyncAtMs == null || lastSuccessfulSyncAtMs <= 0L) {
            return Decision(shouldAlert = false)
        }
        val elapsedMs = nowMs - lastSuccessfulSyncAtMs
        if (elapsedMs < STALE_THRESHOLD_MS) return Decision(shouldAlert = false)
        if (lastAlertAtMs != null && lastAlertAtMs > 0L && nowMs - lastAlertAtMs < ALERT_COOLDOWN_MS) {
            return Decision(shouldAlert = false)
        }
        return Decision(shouldAlert = true, staleHours = elapsedMs / HOUR_MS)
    }

    /** Dismiss any active stale-sync notification and reset the rate-limit clock. */
    fun onSyncSucceeded(context: Context) {
        Prefs.of(context).edit().remove(Prefs.LAST_STALE_ALERT_AT).apply()
        SyncNotifications.cancelStaleAlert(context)
    }

    /**
     * Evaluate whether the ring is overdue for a sync and post a dismissible notification
     * when the threshold and cooldown allow it. Returns `true` if a notification was posted.
     */
    fun checkAndNotify(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = Prefs.of(context)
        val lastSuccess = prefs.getLong(Prefs.LAST_SUCCESSFUL_SYNC_AT, 0L).takeIf { it > 0L }
        val lastAlert = prefs.getLong(Prefs.LAST_STALE_ALERT_AT, 0L).takeIf { it > 0L }
        val hasKey = runCatching { RingKeyStore.load(context) != null }.getOrDefault(false)

        val decision = evaluate(
            hasStoredKey = hasKey,
            lastSuccessfulSyncAtMs = lastSuccess,
            lastAlertAtMs = lastAlert,
            nowMs = nowMs,
        )
        if (!decision.shouldAlert) return false
        val hours = decision.staleHours ?: return false

        if (!SyncNotifications.canPostNotifications(context)) {
            log("alert", "ring hasn't synced in ${hours}h — notification skipped (POST_NOTIFICATIONS not granted)")
            return false
        }
        return try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            nm.notify(
                SyncNotifications.STALE_ALERT_ID,
                SyncNotifications.buildStaleAlert(context, hours),
            )
            prefs.edit().putLong(Prefs.LAST_STALE_ALERT_AT, nowMs).apply()
            log("alert", "posted stale-sync notification (${hours}h since last sync)")
            true
        } catch (e: Exception) {
            log("alert", "failed to post stale-sync notification: ${e.message}")
            false
        }
    }
}
