package md.thomas.openoura.ble

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.TimeUnit

/**
 * Enqueues [RingSyncWorker] and exposes its state for the UI. Every sync path funnels
 * through here so there is a single WorkManager work item per kind.
 *
 * "Only if a background sync isn't already running" is enforced twice over: [ExistingWorkPolicy.KEEP]
 * stops a second one-shot stacking while one is enqueued/running, and the process-wide lock
 * in [SyncEngine.run] stops a one-shot overlapping the periodic run (it returns immediately
 * instead of contending for the ring's single BLE link).
 */
object SyncScheduler {
    private const val PERIODIC_NAME = "ring-sync-periodic"
    private const val ONESHOT_NAME = "ring-sync-now"
    private const val PRESENCE_NAME = "ring-sync-presence"
    private const val PRESENCE_FOLLOWUP_NAME = "ring-sync-presence-followup"
    private const val TAG = "ring-sync"
    internal const val TAG_PRESENCE_FOLLOWUP = "ring-sync-presence-followup"

    const val PERIOD_HOURS = 3L

    /**
     * Register the recurring 3-hour background sync. Uses [ExistingPeriodicWorkPolicy.UPDATE]
     * so existing installs automatically migrate from older schedules (e.g. 6 h) without
     * cancelling an in-flight run.
     */
    fun schedulePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<RingSyncWorker>(PERIOD_HOURS, TimeUnit.HOURS)
            .setInputData(workDataOf(RingSyncWorker.KEY_SOURCE to RingSyncWorker.SOURCE_SCHEDULED))
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /**
     * Run a sync now. `source` is [RingSyncWorker.SOURCE_AUTOMATIC] (app start — honours the
     * cooldown/resume decision) or [RingSyncWorker.SOURCE_MANUAL] (the Sync button).
     * Expedited so it starts promptly, falling back to a normal job if the app is out of
     * expedited quota.
     */
    fun syncNow(context: Context, source: String) {
        val request = OneTimeWorkRequestBuilder<RingSyncWorker>()
            .setInputData(workDataOf(RingSyncWorker.KEY_SOURCE to source))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(ONESHOT_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * Triggered by [RingCompanionDeviceService] when the associated ring enters BLE range
     * outside the presence cooldown window.
     */
    fun syncFromPresence(context: Context) {
        val request = OneTimeWorkRequestBuilder<RingSyncWorker>()
            .setInputData(workDataOf(RingSyncWorker.KEY_SOURCE to RingSyncWorker.SOURCE_PRESENCE))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(PRESENCE_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * Schedules a single deferred presence sync once the 45-minute cooldown expires, so an
     * appearance that arrived too soon after a previous sync isn't lost if the ring stays
     * nearby (e.g. overnight or on its charger).
     */
    fun schedulePresenceFollowUp(context: Context, delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<RingSyncWorker>()
            .setInputData(workDataOf(RingSyncWorker.KEY_SOURCE to RingSyncWorker.SOURCE_PRESENCE))
            .setInitialDelay(delayMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .addTag(TAG)
            .addTag(TAG_PRESENCE_FOLLOWUP)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(PRESENCE_FOLLOWUP_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /** Drop any pending deferred presence follow-up once a sync has already succeeded. */
    fun cancelPresenceFollowUp(context: Context) {
        runCatching {
            WorkManager.getInstance(context).cancelUniqueWork(PRESENCE_FOLLOWUP_NAME)
        }
    }

    /** All sync work items (periodic + one-shot), for the UI to derive busy/status from. */
    fun observe(context: Context): Flow<List<WorkInfo>> =
        WorkManager.getInstance(context).getWorkInfosByTagFlow(TAG)
}
