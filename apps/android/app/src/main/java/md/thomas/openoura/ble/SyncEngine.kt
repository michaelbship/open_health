package md.thomas.openoura.ble

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import md.thomas.openoura.diag.Diagnostics.log
import md.thomas.openoura.store.DB
import md.thomas.openoura.store.Prefs
import md.thomas.openoura.store.RingKeyStore
import md.thomas.openoura.store.SummaryCache
import md.thomas.openoura.store.isValidRingKey
import md.thomas.openoura.store.secretFingerprint
import uniffi.oura_core.BleWriter
import uniffi.oura_core.PairReport
import uniffi.oura_core.RingSession
import uniffi.oura_core.SyncProgressListener
import uniffi.oura_core.SyncReport
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Headless BLE sync engine. Connect to the ring over BluetoothGatt ([BleTransport]), then
 * drive the SAME Rust client over FFI ([RingSession]) to authenticate + drain history
 * events into the writable SQLite DB. Mirrors `oura sync` on desktop and RingSync.swift on
 * iOS. The BLE round-trip only works against a physical ring.
 *
 * Extracted off the ViewModel so it can run from [RingSyncWorker] with only an application
 * Context — no Compose state, no `viewModelScope`. All progress is reported through the
 * `onStatus` callback the caller passes in (the worker forwards it to `setProgress` and the
 * ongoing notification; a foreground caller can drop it into Compose state).
 */
class SyncEngine(private val context: Context) {

    private var transport: BleTransport? = null
    private var lastProgressBytes: ULong? = null
    private var lastProgressAtMs: Long? = null
    private var smoothedBytesPerSecond: Double? = null
    private var markedIncompleteThisRun = false

    /** Timestamp of the [ScorecardEntry] written by the most recent [run], for post-sync updates. */
    var lastScorecardTsMs: Long? = null
        internal set

    companion object {
        /**
         * A launch/foreground refresh is useful, but reconnecting twice while someone
         * briefly switches apps is not. Manual sync remains available at any time.
         */
        const val AUTOMATIC_SYNC_COOLDOWN_MS = 3L * 60 * 1000

        private const val FAILED_ATTEMPT_COOLDOWN_MS = 60L * 1000

        /** Manual/automatic/resume keep the original fixed 3 s pause between attempts. */
        val FIXED_3S: (Int) -> Long = { 3_000L }

        /** Manual sync retries a handful of times, like iOS. */
        const val MANUAL_MAX_ATTEMPTS = 6

        /**
         * Fallback retry policy for scheduled runs when no bonded ring exists yet:
         * exponential backoff before attempts 2..5 — 5 s, 10 s, 20 s, 40 s — each capped at
         * one minute. Attempt 1 has no preceding wait, so [SCHEDULED_BACKOFF] is only ever
         * asked for attempt >= 2.
         */
        val SCHEDULED_BACKOFF: (Int) -> Long = { attempt ->
            min(60_000L, 5_000L shl (attempt - 2))
        }
        const val SCHEDULED_MAX_ATTEMPTS = 5

        /**
         * When a bonded ring is present, scheduled background syncs use a single patient
         * controller-level `autoConnect = true` wait capped at 6 minutes (leaving ample
         * headroom inside WorkManager's 10-minute budget for the drain + Health Connect export).
         */
        const val SCHEDULED_AUTOCONNECT_TIMEOUT_MS = 6L * 60 * 1000
        const val SCHEDULED_AUTOCONNECT_MAX_ATTEMPTS = 1

        /**
         * Presence-triggered runs (from Android's CompanionDeviceService when the ring enters
         * BLE range) also use a single passive `autoConnect = true` wait, capped at 3 minutes
         * since the ring was just observed nearby.
         */
        const val PRESENCE_AUTOCONNECT_TIMEOUT_MS = 3L * 60 * 1000

        internal data class ConnectPolicy(
            val maxAttempts: Int,
            val autoConnect: Boolean,
            val connectTimeoutMs: Long,
        )

        internal fun resolveConnectPolicy(
            source: String,
            defaultMaxAttempts: Int,
            hasBondedRing: Boolean,
        ): ConnectPolicy = when {
            source == RingSyncWorker.SOURCE_SCHEDULED && hasBondedRing -> ConnectPolicy(
                maxAttempts = SCHEDULED_AUTOCONNECT_MAX_ATTEMPTS,
                autoConnect = true,
                connectTimeoutMs = SCHEDULED_AUTOCONNECT_TIMEOUT_MS,
            )
            source == RingSyncWorker.SOURCE_PRESENCE && hasBondedRing -> ConnectPolicy(
                maxAttempts = SCHEDULED_AUTOCONNECT_MAX_ATTEMPTS,
                autoConnect = true,
                connectTimeoutMs = PRESENCE_AUTOCONNECT_TIMEOUT_MS,
            )
            else -> ConnectPolicy(
                maxAttempts = defaultMaxAttempts,
                autoConnect = false,
                connectTimeoutMs = BleTransport.DEFAULT_TIMEOUT_MS,
            )
        }

        internal fun classifyOutcome(error: Throwable?): String = when (error) {
            null -> SyncScorecard.errorOutcome("unknown")
            is BleError.TimedOut -> SyncScorecard.OUTCOME_TIMEOUT
            is BleError.PoweredOff -> SyncScorecard.errorOutcome("bt_off")
            is BleError.ConnectGattNull -> SyncScorecard.errorOutcome("gatt_null")
            is BleError.MissingPermission -> SyncScorecard.errorOutcome("no_perm")
            is BleError.Disconnected -> SyncScorecard.errorOutcome("disconnected")
            is BleError.Busy -> SyncScorecard.errorOutcome("busy")
            is BleError.NotFound -> SyncScorecard.errorOutcome("not_found")
            is BleError.NoWriteCharacteristic -> SyncScorecard.errorOutcome("no_write_char")
            is BleError.Gatt -> SyncScorecard.errorOutcome(error.message ?: "gatt")
            else -> {
                val msg = error.message ?: error.javaClass.simpleName
                if (isAuthenticationFailure(msg)) SyncScorecard.OUTCOME_AUTH_FAILED
                else SyncScorecard.errorOutcome(msg)
            }
        }

        // Process-wide single-flight across the periodic worker, the app-start/manual
        // one-shots, database export/import, and any overlap between them. tryLock() == false
        // means a sync or database transfer is already in progress.
        private val runLock = Mutex()

        fun isRunning(): Boolean = runLock.isLocked

        /**
         * Run [block] with exclusive access to the writable database. Returns `false` without
         * invoking [block] if a BLE sync or another database transfer is already in flight.
         */
        internal suspend fun runWithDbLock(block: suspend () -> Unit): Boolean {
            if (!runLock.tryLock()) return false
            try {
                block()
                return true
            } finally {
                runLock.unlock()
            }
        }

        internal fun isAuthenticationFailure(message: String): Boolean {
            val s = message.lowercase()
            return s.contains("authentication failed") || s.contains("ring rejected auth")
        }

        internal fun fmtBytes(b: ULong): String =
            if (b >= 1_048_576uL) "%.1f MB".format(b.toDouble() / 1_048_576)
            else "%.0f KB".format(b.toDouble() / 1024)

        internal fun fmtDuration(seconds: Double): String {
            val s = max(1, seconds.roundToInt())
            if (s < 60) return "${s}s"
            val minutes = (s / 60.0).roundToInt()
            if (minutes < 60) return "$minutes min"
            return "%.1f h".format(minutes / 60.0)
        }
    }

    private val hasIncompleteSync: Boolean
        get() = Prefs.of(context).getBoolean(Prefs.SYNC_INCOMPLETE, false)

    private fun lastSuccessfulSyncAtMs(): Long? =
        Prefs.of(context).getLong(Prefs.LAST_SUCCESSFUL_SYNC_AT, 0L).takeIf { it > 0 }

    /**
     * Has THIS key completed a sync on this device before? The key is only persisted after
     * a successful sync, so a stored key that matches is one the ring has already accepted.
     */
    private fun keyHasWorkedBefore(key: String): Boolean =
        lastSuccessfulSyncAtMs() != null && RingKeyStore.load(context) == key

    private fun clearIncompleteSync() {
        Prefs.of(context).edit().remove(Prefs.SYNC_INCOMPLETE).apply()
    }

    /**
     * Only send `check_sleep_analysis(force = true)` on foreground interactive syncs from
     * 05:00 local onward when today's wake night is not in [SummaryCache] yet — never during
     * scheduled background syncs or middle-of-the-night phone checks.
     */
    private fun shouldForceSleepCheck(source: String): Boolean {
        if (source == RingSyncWorker.SOURCE_SCHEDULED || source == RingSyncWorker.SOURCE_PRESENCE) return false
        if (LocalTime.now().hour < 5) return false
        val today = LocalDate.now().toString()
        val nights = SummaryCache.load(context)?.nights ?: return true
        val hasToday = nights.any { night ->
            val wake = night.wakeYmd ?: run {
                val onset = night.ymd ?: return@any false
                val s = night.start
                val e = night.end
                if (s != null && e != null && e < s) {
                    runCatching { LocalDate.parse(onset).plusDays(1).toString() }.getOrDefault(onset)
                } else {
                    onset
                }
            }
            wake == today
        }
        return !hasToday
    }

    /**
     * Opportunistic refresh used at launch and when returning to the app. It never prompts
     * for a key. Normally a timid single attempt behind a cooldown — but when the last sync
     * was interrupted mid-drain, the checkpointed cursor means data is sitting
     * half-transferred on the ring, so resume eagerly with the retry loop instead of
     * silently giving up.
     */
    suspend fun syncAutomaticallyIfNeeded(
        onStatus: (String) -> Unit,
        nowMs: Long = System.currentTimeMillis(),
    ): SyncReport? {
        val key = RingKeyStore.load(context) ?: return null
        if (!isValidRingKey(key)) return null
        val resuming = hasIncompleteSync
        if (!resuming) {
            val successful = lastSuccessfulSyncAtMs()
            if (successful != null && nowMs - successful < AUTOMATIC_SYNC_COOLDOWN_MS) return null
        }
        // A failed scan should not immediately restart because the app was resumed.
        val prefs = Prefs.of(context)
        val lastAttempt = prefs.getLong(Prefs.LAST_AUTOMATIC_ATTEMPT_AT, 0L)
        if (lastAttempt > 0 && nowMs - lastAttempt < FAILED_ATTEMPT_COOLDOWN_MS) return null
        prefs.edit().putLong(Prefs.LAST_AUTOMATIC_ATTEMPT_AT, nowMs).apply()
        if (resuming) onStatus("resuming interrupted sync from checkpoint…")
        return run(
            maxAttempts = if (resuming) 3 else 1,
            source = if (resuming) "resume" else "automatic",
            backoff = FIXED_3S,
            onStatus = onStatus,
        )
    }

    /**
     * Adopt a **factory-reset** ring from the phone alone: connect over BLE, install a
     * freshly minted 16-byte auth key (or re-install `existingKeyHex`), and save it to
     * [RingKeyStore]. Mirrors `RingSync.pair()` on iOS.
     */
    suspend fun pair(
        existingKeyHex: String? = null,
        onStatus: (String) -> Unit,
    ): PairReport? {
        if (!runLock.tryLock()) {
            log("pair", "skipped — another BLE operation is already in progress")
            return null
        }
        try {
            return pairLocked(existingKeyHex, onStatus)
        } finally {
            runLock.unlock()
        }
    }

    private suspend fun pairLocked(
        existingKeyHex: String?,
        onStatus: (String) -> Unit,
    ): PairReport? = coroutineScope {
        if (BlePermissions.missing(context).isNotEmpty()) {
            onStatus("Bluetooth permission is required — grant it and try again")
            return@coroutineScope null
        }

        WakeLockOwner.acquire(context, "pair-screen")
        var pump: Job? = null
        var session: RingSession? = null
        val t = BleTransport(context, nameContains = "Oura")
        transport = t
        try {
            log("pair", "start — scanning for a factory-reset ring")
            onStatus("looking for a ring on its charger…")
            try {
                t.connect(skipBonded = true)
            } catch (e: Throwable) {
                log("pair", "BLE connect FAILED: $e")
                onStatus(
                    if (e is BleError.PoweredOff || e is BleError.MissingPermission) {
                        "Bluetooth unavailable — check power and permission in Settings"
                    } else {
                        "couldn't connect (${e.message ?: e}) — put the reset ring on its charger next to this phone"
                    }
                )
                return@coroutineScope null
            }

            val s = RingSession(RingWriter(t, this))
            session = s
            pump = launch(Dispatchers.IO) {
                try {
                    t.notifications().consumeEach { s.pushFrame(it) }
                } finally {
                    s.cancel("transport closed")
                }
            }

            onStatus("installing a new key…")
            val report = withContext(Dispatchers.IO) {
                s.pair(existingKeyHex)
            }
            // Persist BEFORE anything else can fail: the ring now holds this key and
            // will not hand it back.
            RingKeyStore.save(context, report.keyHex)
            log("pair", "paired ${report.serial} minted=${report.minted}")
            onStatus(
                "paired with ${report.serial} — key saved to this phone. " +
                    "Back it up now: it can't be read back off the ring."
            )
            return@coroutineScope report
        } catch (e: Throwable) {
            val message = e.message ?: e.toString()
            log("pair", "FAILED: $message")
            onStatus("pairing failed: $message")
            return@coroutineScope null
        } finally {
            pump?.cancelAndJoin()
            session?.close()
            WakeLockOwner.release("pair-screen")
            t.shutdown()
            transport = null
        }
    }

    /**
     * Connect, wire the inbound-frame pump, and run a full sync into the writable DB. The
     * ring auth key is read from the Keystore here (never passed in) so it never lands in
     * WorkManager's Data. Returns null — without touching the process lock — if a sync is
     * already running.
     */
    suspend fun run(
        maxAttempts: Int,
        source: String,
        backoff: (attempt: Int) -> Long,
        onStatus: (String) -> Unit,
    ): SyncReport? {
        lastScorecardTsMs = null
        if (!runLock.tryLock()) {
            log("sync", "run source=$source skipped — a sync is already in progress")
            recordScorecard(
                trigger = source,
                screenOn = SyncScorecard.isScreenOn(context),
                connectWaitMs = 0L,
                drainMs = 0L,
                outcome = SyncScorecard.OUTCOME_SKIPPED,
            )
            return null
        }
        try {
            return runLocked(maxAttempts, source, backoff, onStatus)
        } finally {
            runLock.unlock()
        }
    }

    private fun recordScorecard(
        trigger: String,
        screenOn: Boolean,
        connectWaitMs: Long,
        drainMs: Long,
        eventsSynced: Long = 0L,
        inserted: Long = 0L,
        previousSuccessAtMs: Long? = lastSuccessfulSyncAtMs(),
        outcome: String,
    ) {
        val nowMs = System.currentTimeMillis()
        val entry = ScorecardEntry(
            tsMs = nowMs,
            trigger = trigger,
            screenOn = screenOn,
            connectWaitMs = connectWaitMs.coerceAtLeast(0L),
            drainMs = drainMs.coerceAtLeast(0L),
            eventsSynced = eventsSynced,
            inserted = inserted,
            dataAgeHours = SyncScorecard.computeDataAgeHours(previousSuccessAtMs, nowMs),
            healthExported = SyncScorecard.HEALTH_SKIPPED,
            outcome = outcome,
        )
        SyncScorecard.record(context, entry)
        lastScorecardTsMs = nowMs
    }

    private suspend fun runLocked(
        maxAttempts: Int,
        source: String,
        backoff: (attempt: Int) -> Long,
        onStatus: (String) -> Unit,
    ): SyncReport? = coroutineScope {
        lastProgressBytes = null
        lastProgressAtMs = null
        smoothedBytesPerSecond = null
        markedIncompleteThisRun = false

        val screenOn = SyncScorecard.isScreenOn(context)
        val previousSuccessAtMs = lastSuccessfulSyncAtMs()

        val key = RingKeyStore.load(context)?.trim()
        if (key == null) {
            onStatus("no ring key stored yet — open Sync and paste your 32-hex key")
            recordScorecard(
                trigger = source,
                screenOn = screenOn,
                connectWaitMs = 0L,
                drainMs = 0L,
                previousSuccessAtMs = previousSuccessAtMs,
                outcome = SyncScorecard.OUTCOME_SKIPPED,
            )
            return@coroutineScope null
        }
        // A SHA-256-derived fingerprint confirms the *right* key arrived intact without
        // exposing any key bytes (a raw slice would leak key material).
        log("sync", "run source=$source — key len=${key.length}, fp(sha256)=${secretFingerprint(key)}")
        if (!isValidRingKey(key)) {
            log("sync", "rejected key: len=${key.length} (need 32 hex chars)")
            onStatus("key must be 32 hex characters")
            recordScorecard(
                trigger = source,
                screenOn = screenOn,
                connectWaitMs = 0L,
                drainMs = 0L,
                previousSuccessAtMs = previousSuccessAtMs,
                outcome = SyncScorecard.errorOutcome("invalid_key"),
            )
            return@coroutineScope null
        }
        if (BlePermissions.missing(context).isNotEmpty()) {
            onStatus("Bluetooth permission is required — grant it and try again")
            recordScorecard(
                trigger = source,
                screenOn = screenOn,
                connectWaitMs = 0L,
                drainMs = 0L,
                previousSuccessAtMs = previousSuccessAtMs,
                outcome = SyncScorecard.errorOutcome("no_perm"),
            )
            return@coroutineScope null
        }

        val hasBonded = BleTransport.hasBondedRing(context)
        val policy = resolveConnectPolicy(source, maxAttempts, hasBonded)
        if (policy.autoConnect) {
            log(
                "sync",
                "$source run with bonded ring — passive autoConnect " +
                    "(timeout ${policy.connectTimeoutMs / 1000}s, wake lock deferred until GATT connect)"
            )
        }

        // Thread-safe wake lock gate: for fast direct connects (autoConnect=false) we hold the
        // PARTIAL_WAKE_LOCK up front so a long drain survives screen-off. For passive scheduled
        // autoConnect waits (up to 6 min) we MUST NOT keep the CPU awake while waiting — we
        // acquire only inside BleTransport's `onConnected` callback, and `closeAndReleaseWakeLock`
        // guarantees we never leak or underflow if `onConnected` races with `finally`.
        val wakeLockGate = Any()
        var wakeLockClosed = false
        var wakeLockAcquired = false

        fun acquireWakeLockIfOpen() {
            synchronized(wakeLockGate) {
                if (wakeLockClosed || wakeLockAcquired) return
                WakeLockOwner.acquire(context, "ring-sync")
                wakeLockAcquired = true
            }
        }

        fun closeAndReleaseWakeLock() {
            synchronized(wakeLockGate) {
                wakeLockClosed = true
                if (wakeLockAcquired) {
                    wakeLockAcquired = false
                    WakeLockOwner.release("ring-sync")
                }
            }
        }

        if (!policy.autoConnect) {
            acquireWakeLockIfOpen()
        }

        var pump: Job? = null
        var totalConnectWaitMs = 0L
        var totalDrainMs = 0L
        var lastError: Throwable? = null
        var recorded = false
        try {
            // The drain checkpoints its cursor after every batch, so each retry RESUMES
            // where the link dropped rather than starting over — reconnect-and-retry is
            // safe and cheap. Retries cover both connect failures and mid-sync drops.
            for (attempt in 1..policy.maxAttempts) {
                if (attempt > 1) {
                    val wait = backoff(attempt)
                    log("sync", "attempt $attempt/${policy.maxAttempts} — resuming from the checkpointed cursor in ${wait / 1000} s")
                    onStatus("connection lost — resuming (attempt $attempt/${policy.maxAttempts})…")
                    delay(wait)
                }

                onStatus(
                    when {
                        policy.autoConnect -> "waiting for ring…"
                        attempt == 1 -> "connecting to ring…"
                        else -> "reconnecting to ring…"
                    }
                )
                log(
                    "sync",
                    if (policy.autoConnect) {
                        "waiting passively for bonded ring (autoConnect, up to ${policy.connectTimeoutMs / 1000}s)…"
                    } else {
                        "connecting — scanning for the Oura service (name filter 'Oura')…"
                    }
                )

                // Fresh transport per attempt: the previous link is dead and the
                // notification stream is per-connection.
                val t = BleTransport(context, nameContains = "Oura")
                transport = t
                val connectStartMs = System.currentTimeMillis()
                val gattConnectedAtMs = AtomicLong(0L)
                try {
                    t.connect(
                        timeoutMs = policy.connectTimeoutMs,
                        autoConnect = policy.autoConnect,
                        onConnected = {
                            gattConnectedAtMs.compareAndSet(0L, System.currentTimeMillis())
                            acquireWakeLockIfOpen()
                        },
                    )
                    val connectedAt = gattConnectedAtMs.get()
                    totalConnectWaitMs += if (connectedAt > 0L) {
                        connectedAt - connectStartMs
                    } else {
                        System.currentTimeMillis() - connectStartMs
                    }
                } catch (e: Throwable) {
                    val connectedAt = gattConnectedAtMs.get()
                    totalConnectWaitMs += if (connectedAt > 0L) {
                        connectedAt - connectStartMs
                    } else {
                        System.currentTimeMillis() - connectStartMs
                    }
                    if (e is CancellationException) throw e
                    lastError = e
                    log("sync", "BLE connect FAILED: $e")
                    // The ring advertises reliably only ON its charger (low-power adv when
                    // worn), and it has a single BLE link — a phone running the official app
                    // holds it, leaving nothing to discover.
                    onStatus(
                        "couldn't connect (${e.message ?: e}) — put the ring on its charger " +
                            "and turn off Bluetooth on the phone with the official Oura app"
                    )
                    t.shutdown()
                    transport = null
                    continue
                }
                log("sync", "BLE link ready — creating RingSession + inbound-frame pump")

                val session = RingSession(RingWriter(t, this))
                pump?.cancelAndJoin()
                pump = launch(Dispatchers.IO) {
                    t.notifications().consumeEach { session.pushFrame(it) }
                }

                val forceSleepCheck = shouldForceSleepCheck(source)
                onStatus("syncing…")
                log(
                    "sync",
                    "starting FFI syncWithSleepCheck(force=$forceSleepCheck) — authenticate, app stream, then event drain"
                )
                val drainStartMs = System.currentTimeMillis()
                try {
                    val report = withContext(Dispatchers.IO) {
                        session.syncWithSleepCheck(
                            dbPath = DB.writePath(context),
                            keyHex = key,
                            forceSleepCheck = forceSleepCheck,
                            progress = ProgressBridge(onStatus),
                        )
                    }
                    totalDrainMs += System.currentTimeMillis() - drainStartMs
                    RingKeyStore.save(context, key)
                    val completedAt = System.currentTimeMillis()
                    Prefs.of(context).edit()
                        .putLong(Prefs.LAST_SUCCESSFUL_SYNC_AT, completedAt)
                        .remove(Prefs.SYNC_INCOMPLETE)
                        .apply()
                    StaleSyncAlert.onSyncSucceeded(context)
                    recordScorecard(
                        trigger = source,
                        screenOn = screenOn,
                        connectWaitMs = totalConnectWaitMs,
                        drainMs = totalDrainMs,
                        eventsSynced = report.eventsSynced.toLong(),
                        inserted = report.inserted.toLong(),
                        previousSuccessAtMs = previousSuccessAtMs,
                        outcome = SyncScorecard.OUTCOME_OK,
                    )
                    recorded = true
                    log(
                        "sync",
                        "OK — serial=${report.serial} inserted=${report.inserted} " +
                            "events=${report.eventsSynced} cursor=${report.nextCursor}"
                    )
                    onStatus("synced — ${report.inserted} new events from ${report.serial}")
                    return@coroutineScope report
                } catch (e: Throwable) {
                    totalDrainMs += System.currentTimeMillis() - drainStartMs
                    if (e is CancellationException) throw e
                    lastError = e
                    // The Rust layer packs the diagnostic detail (auth state, missing
                    // summary, cursor) into this message — log it verbatim.
                    val message = e.message ?: e.toString()
                    log("sync", "attempt $attempt FAILED: $message")
                    pump?.cancelAndJoin()
                    pump = null
                    t.disconnect() // release the (possibly half-dead) link before retrying
                    if (isAuthenticationFailure(message)) {
                        // A key that has authenticated before cannot suddenly be the wrong
                        // key. The ring serves one client session at a time, so a rejection
                        // here means something else holds it — in practice the official Oura
                        // app. Saying "bad key" in that case sends people off to re-extract a
                        // key that was already correct.
                        onStatus(
                            if (keyHasWorkedBefore(key)) {
                                "the ring rejected authentication, but this key has worked before " +
                                    "— another app is holding the ring's session. Force-stop the " +
                                    "official Oura app and try again"
                            } else {
                                "auth failed — this key was rejected by the ring; paste the key " +
                                    "exported from the phone that onboarded this exact ring"
                            }
                        )
                        log("sync", "not retrying: auth rejection is deterministic")
                        // Deterministic rejection — an eager resume would just re-fail.
                        clearIncompleteSync()
                        recordScorecard(
                            trigger = source,
                            screenOn = screenOn,
                            connectWaitMs = totalConnectWaitMs,
                            drainMs = totalDrainMs,
                            previousSuccessAtMs = previousSuccessAtMs,
                            outcome = SyncScorecard.OUTCOME_AUTH_FAILED,
                        )
                        recorded = true
                        return@coroutineScope null
                    }
                    onStatus("sync interrupted: $message")
                } finally {
                    session.close()
                }
            }

            onStatus(
                when (source) {
                    "automatic" -> "automatic sync couldn't reach the ring — tap the sync icon for details"
                    "resume" -> "couldn't resume the interrupted sync — it will retry when you return to the app"
                    RingSyncWorker.SOURCE_SCHEDULED -> "scheduled sync couldn't reach the ring — it will try again in a few hours"
                    RingSyncWorker.SOURCE_PRESENCE -> "presence sync couldn't reach the ring — it will try again next time the ring appears"
                    else -> "sync failed after ${policy.maxAttempts} attempts — progress is saved, run sync again to resume"
                }
            )
            log("sync", "giving up after ${policy.maxAttempts} attempts — cursor is checkpointed, next sync resumes")
            recordScorecard(
                trigger = source,
                screenOn = screenOn,
                connectWaitMs = totalConnectWaitMs,
                drainMs = totalDrainMs,
                previousSuccessAtMs = previousSuccessAtMs,
                outcome = classifyOutcome(lastError),
            )
            recorded = true
            return@coroutineScope null
        } finally {
            if (!recorded) {
                recordScorecard(
                    trigger = source,
                    screenOn = screenOn,
                    connectWaitMs = totalConnectWaitMs,
                    drainMs = totalDrainMs,
                    previousSuccessAtMs = previousSuccessAtMs,
                    outcome = SyncScorecard.errorOutcome("cancelled"),
                )
            }
            // Cancel the pump and drop the ring's single BLE link before releasing the lock:
            // holding it would stop the ring advertising for the official app, the Mac, AND
            // our own next scan (it would look like "no ring advertisement seen").
            try {
                pump?.cancelAndJoin()
            } finally {
                closeAndReleaseWakeLock()
                transport?.shutdown()
                transport = null
            }
        }
    }

    /** Bridges Rust sync-progress callbacks (arriving on a tokio thread) to [onStatus]. */
    private inner class ProgressBridge(private val onStatus: (String) -> Unit) : SyncProgressListener {
        override fun onProgress(stage: String, bytesLeft: ULong, eventsSynced: UInt) {
            showProgress(stage, bytesLeft, eventsSynced, onStatus)
        }
    }

    /** Render Rust-side progress into a status line. */
    private fun showProgress(stage: String, bytesLeft: ULong, events: UInt, onStatus: (String) -> Unit) {
        log("progress", "stage=$stage bytesLeft=$bytesLeft events=$events")
        // Real drain progress means data is mid-transfer: from here until the sync completes,
        // an interruption should resume eagerly on return to the app.
        if (events > 0u && !markedIncompleteThisRun) {
            markedIncompleteThisRun = true
            Prefs.of(context).edit().putBoolean(Prefs.SYNC_INCOMPLETE, true).apply()
        }
        when (stage) {
            "auth" -> onStatus("authenticating…")
            "setup" -> onStatus("configuring ring…")
            "rebase" -> {
                onStatus("ring clock reset detected — recovering history…")
                log("sync", "saved cursor is absent on ring — rebasing to the new boot epoch")
            }
            else -> onStatus(drainStatus(bytesLeft, events))
        }
    }

    private fun drainStatus(bytesLeft: ULong, events: UInt): String {
        if (bytesLeft == 0uL) {
            return if (events > 0u) "syncing… $events events · finishing up" else "syncing…"
        }
        val now = System.currentTimeMillis()
        val previousBytes = lastProgressBytes
        val previousAt = lastProgressAtMs
        if (previousBytes != null && previousAt != null && previousBytes > bytesLeft) {
            val elapsed = (now - previousAt) / 1000.0
            if (elapsed > 0.05) {
                val instant = (previousBytes - bytesLeft).toDouble() / elapsed
                smoothedBytesPerSecond =
                    smoothedBytesPerSecond?.let { it * 0.65 + instant * 0.35 } ?: instant
            }
        } else if (previousBytes != null && bytesLeft > previousBytes) {
            smoothedBytesPerSecond = null // a rebase/new drain starts a new estimate
        }
        lastProgressBytes = bytesLeft
        lastProgressAtMs = now
        val eta = smoothedBytesPerSecond
            ?.takeIf { it > 0 }
            ?.let { fmtDuration(bytesLeft.toDouble() / it) }
        return "syncing… ~${fmtBytes(bytesLeft)} left · $events events" +
            (eta?.let { " · about $it" } ?: "")
    }
}

/**
 * Bridges the Rust BleWriter callback onto BleTransport's suspending write. The callback is
 * synchronous (Rust's transact then waits for the response via push_frame), but a GATT
 * write-with-response must complete before the next one or the stack rejects it as busy. So
 * writes are chained into a FIFO: each awaits the previous one's completion, guaranteeing
 * strictly sequential, non-overlapping writes. Port of `RingWriter`.
 */
internal class RingWriter(
    private val transport: BleTransport,
    private val scope: CoroutineScope,
) : BleWriter {
    private val lock = Any()
    private var tail: Job = Job().apply { complete() }

    override fun write(data: ByteArray) {
        synchronized(lock) {
            val prev = tail
            tail = scope.launch(Dispatchers.IO) {
                prev.join() // wait for the prior write to finish…
                try {
                    transport.write(data) // …then perform (and await) this one
                } catch (e: Throwable) {
                    // A failed write means the ring never got the frame — close the inbound
                    // stream so the Rust drain stops waiting and the sync fails loudly
                    // instead of proceeding as if the request was sent.
                    log("write", "FAILED ($e) — aborting inbound stream so the sync errors out")
                    transport.abort()
                }
            }
        }
    }
}
