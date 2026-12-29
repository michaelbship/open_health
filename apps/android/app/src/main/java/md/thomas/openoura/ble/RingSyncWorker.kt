package md.thomas.openoura.ble

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import md.thomas.openoura.core.Core
import md.thomas.openoura.diag.Diagnostics.log
import md.thomas.openoura.health.HealthExport
import md.thomas.openoura.store.SummaryCache
import uniffi.oura_core.SyncReport

/**
 * The one place a BLE sync actually runs: every path — the 3-hour schedule, the app-start
 * refresh, and the manual "Connect & Sync" button — enqueues this worker (see
 * [SyncScheduler]). It runs the headless [SyncEngine] on a foreground service so a
 * multi-minute history drain survives the app being backgrounded, and forwards live status
 * to both WorkManager progress (for the UI) and the ongoing notification.
 *
 * The `source` input selects the connect / retry policy:
 *  - `scheduled` → 1 patient 6-min passive `autoConnect = true` wait when bonded (or 5-attempt
 *                  exponential backoff fallback if not yet bonded)
 *  - `presence`  → 1 patient 3-min passive `autoConnect = true` wait when bonded (triggered
 *                  by [RingCompanionDeviceService] when the ring appears in BLE range)
 *  - `automatic` → the cooldown/resume decision in [SyncEngine.syncAutomaticallyIfNeeded]
 *  - `manual`    → 6 attempts, fixed 3 s (unchanged from the old foreground behaviour)
 *
 * After a successful sync, refreshes [SummaryCache] and performs a suspending background
 * [HealthExport.pushNow] when enabled, then checks [StaleSyncAlert] on every completion
 * (whether the sync succeeded or failed).
 *
 * The ring key is never passed through Data — the engine reads it from the Keystore — so no
 * key material is persisted in WorkManager's job database.
 */
class RingSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        SyncNotifications.foregroundInfo(applicationContext, "syncing with your ring…")

    private var lastStatus: String = ""

    override suspend fun doWork(): Result = coroutineScope {
        val source = inputData.getString(KEY_SOURCE) ?: SOURCE_SCHEDULED
        val foregroundApp = isAppInForeground()
        val hasCompanion = CompanionSyncManager.hasActiveAssociation(applicationContext)
        val promote = shouldPromoteToForeground(
            source = source,
            isForegroundApp = foregroundApp,
            hasCompanionAssociation = hasCompanion,
            sdkInt = Build.VERSION.SDK_INT,
        )
        // Only promote to a `connectedDevice` foreground service when Android allows it
        // (API < 31, app currently foreground, manual run, or an active CompanionDeviceManager
        // association). Calling setForeground from a background scheduled run without CDM on
        // Android 12+ triggers ForegroundServiceStartNotAllowedException and kills the worker.
        var inForeground = false
        if (promote) {
            log(
                "sync",
                "promoting worker to foreground service (source=$source, fgApp=$foregroundApp, cdm=$hasCompanion)",
            )
            runCatching { setForeground(getForegroundInfo()) }
                .onSuccess { inForeground = true }
                .onFailure {
                    if (it is CancellationException) {
                        log("sync", "worker cancelled during setForeground (stopReason=${currentStopReason()})")
                        throw it
                    }
                    log("sync", "setForeground failed ($it) — continuing without it")
                }
        } else {
            log(
                "sync",
                "running as standard background worker (no companion association; source=$source, fgApp=$foregroundApp)",
            )
        }

        // The engine's onStatus fires synchronously — sometimes from a tokio callback thread
        // — so it can't call the suspending setProgress directly. Funnel status lines through
        // a conflated channel and drain them on this worker coroutine, updating WorkManager
        // progress (which the UI observes) and — when running in the foreground — the ongoing
        // notification in step.
        val statuses = Channel<String>(Channel.CONFLATED)
        val publisher = launch {
            for (status in statuses) {
                lastStatus = status
                runCatching { setProgress(workDataOf(KEY_STATUS to status)) }
                if (inForeground) {
                    runCatching {
                        val nm = applicationContext.getSystemService(NotificationManager::class.java)
                        nm?.notify(SyncNotifications.ID, SyncNotifications.build(applicationContext, status))
                    }
                }
            }
        }
        val onStatus: (String) -> Unit = { statuses.trySend(it) }

        val engine = SyncEngine(applicationContext)
        val report = try {
            when (source) {
                SOURCE_MANUAL -> engine.run(
                    maxAttempts = SyncEngine.MANUAL_MAX_ATTEMPTS,
                    source = source,
                    backoff = SyncEngine.FIXED_3S,
                    onStatus = onStatus,
                )
                SOURCE_AUTOMATIC -> engine.syncAutomaticallyIfNeeded(onStatus = onStatus)
                SOURCE_PRESENCE -> engine.run(
                    maxAttempts = SyncEngine.SCHEDULED_MAX_ATTEMPTS,
                    source = SOURCE_PRESENCE,
                    backoff = SyncEngine.SCHEDULED_BACKOFF,
                    onStatus = onStatus,
                )
                else -> engine.run(
                    maxAttempts = SyncEngine.SCHEDULED_MAX_ATTEMPTS,
                    source = SOURCE_SCHEDULED,
                    backoff = SyncEngine.SCHEDULED_BACKOFF,
                    onStatus = onStatus,
                )
            }
        } catch (e: CancellationException) {
            val reason = currentStopReason()
            log("sync", "worker cancelled (stopReason=$reason)")
            engine.lastScorecardTsMs?.let { ts ->
                SyncScorecard.updateOutcome(
                    applicationContext,
                    ts,
                    SyncScorecard.cancelledOutcome(reason),
                )
            }
            StaleSyncAlert.checkAndNotify(applicationContext)
            throw e
        } finally {
            statuses.close()
            publisher.join()
        }

        if (report != null) {
            StaleSyncAlert.onSyncSucceeded(applicationContext)
            exportSummaryInBackground(engine.lastScorecardTsMs)
            if (!tags.contains(SyncScheduler.TAG_PRESENCE_FOLLOWUP)) {
                SyncScheduler.cancelPresenceFollowUp(applicationContext)
            }
        } else {
            StaleSyncAlert.checkAndNotify(applicationContext)
        }

        // Return success either way: the engine already ran its own in-run retries, and a
        // periodic worker reschedules itself in three hours regardless. Reporting `retry`
        // here would only add a second, redundant backoff on top of the engine's.
        Result.success(report?.let(::successData) ?: workDataOf(KEY_STATUS to lastStatus))
    }

    private suspend fun exportSummaryInBackground(scorecardTsMs: Long?) {
        val base = withContext(Dispatchers.IO) { Core.base(applicationContext) }
        var healthExported = SyncScorecard.HEALTH_SKIPPED
        if (base.error != null) {
            log("core", "background summary error: ${base.error}")
        } else {
            withContext(Dispatchers.IO) { SummaryCache.save(applicationContext, base) }
            if (HealthExport.isEnabled(applicationContext) && HealthExport.isAvailable(applicationContext)) {
                healthExported = try {
                    if (HealthExport.pushNow(applicationContext, base)) {
                        SyncScorecard.HEALTH_TRUE
                    } else {
                        SyncScorecard.HEALTH_SKIPPED
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Already logged with exception type & message inside HealthExport.pushNow.
                    SyncScorecard.HEALTH_FALSE
                }
            }
        }
        scorecardTsMs?.let { ts ->
            SyncScorecard.updateHealthExported(applicationContext, ts, healthExported)
        }
    }

    private fun currentStopReason(): Int = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stopReason else -1
    }.getOrDefault(-1)

    private fun isAppInForeground(): Boolean = try {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance in 1..ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    } catch (_: Exception) {
        false
    }

    private fun successData(report: SyncReport): Data = workDataOf(
        KEY_OK to true,
        KEY_STATUS to lastStatus,
        KEY_SERIAL to report.serial,
        KEY_EVENTS to report.eventsSynced.toLong(),
        KEY_INSERTED to report.inserted.toLong(),
        KEY_CURSOR to report.nextCursor.toLong(),
    )

    companion object {
        const val SOURCE_SCHEDULED = "scheduled"
        const val SOURCE_AUTOMATIC = "automatic"
        const val SOURCE_MANUAL = "manual"
        const val SOURCE_PRESENCE = "presence"

        const val KEY_SOURCE = "source"
        const val KEY_STATUS = "status"
        const val KEY_OK = "ok"
        const val KEY_SERIAL = "serial"
        const val KEY_EVENTS = "events"
        const val KEY_INSERTED = "inserted"
        const val KEY_CURSOR = "cursor"

        /**
         * Pure policy gating WorkManager `setForeground(connectedDevice)`. On Android 12+
         * (API 31+), starting a foreground service from the background without an active
         * CompanionDeviceManager association fails with ForegroundServiceStartNotAllowedException
         * and causes WorkManager to cancel the run at 0.0 s.
         */
        internal fun shouldPromoteToForeground(
            source: String,
            isForegroundApp: Boolean,
            hasCompanionAssociation: Boolean,
            sdkInt: Int,
        ): Boolean =
            sdkInt < Build.VERSION_CODES.S ||
                isForegroundApp ||
                source == SOURCE_MANUAL ||
                hasCompanionAssociation
    }
}

/**
 * The display-only scalars the sync screen shows, marshalled out of a succeeded worker's
 * output Data. Replaces the UniFFI `SyncReport` on the UI side, which cannot be reconstructed
 * from `Data` (WorkManager stores plain scalars, not the FFI record).
 */
data class SyncSummary(
    val serial: String,
    val eventsSynced: Long,
    val inserted: Long,
    val nextCursor: Long,
) {
    companion object {
        fun fromData(data: Data): SyncSummary? {
            if (!data.getBoolean(RingSyncWorker.KEY_OK, false)) return null
            val serial = data.getString(RingSyncWorker.KEY_SERIAL) ?: return null
            return SyncSummary(
                serial = serial,
                eventsSynced = data.getLong(RingSyncWorker.KEY_EVENTS, 0),
                inserted = data.getLong(RingSyncWorker.KEY_INSERTED, 0),
                nextCursor = data.getLong(RingSyncWorker.KEY_CURSOR, 0),
            )
        }
    }
}
