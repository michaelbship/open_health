package md.thomas.openoura.ble

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import md.thomas.openoura.diag.Diagnostics.log
import md.thomas.openoura.store.DB
import md.thomas.openoura.store.Prefs
import md.thomas.openoura.store.RingKeyStore
import md.thomas.openoura.store.SummaryCache
import uniffi.oura_core.SyncException
import java.io.File
import java.io.IOException

/**
 * UI-facing controller over the WorkManager-driven sync. The BLE work itself runs in
 * [RingSyncWorker] / [SyncEngine]; this ViewModel only enqueues it and mirrors the observed
 * [WorkInfo] into Compose state for the sync screen and the home header. Mirrors the surface
 * RingSync.swift exposes on iOS, minus the sync loop (which moved to the worker so it can run
 * in the background).
 */
class RingSync(app: android.app.Application) : AndroidViewModel(app) {

    var status by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    private var workerRunning = false
    private var pairingRunning = false
    var exporting by mutableStateOf(false)
        private set
    var importing by mutableStateOf(false)
        private set
    var lastSummary by mutableStateOf<SyncSummary?>(null)
        private set
    var lastSuccessfulSyncAtMs by mutableStateOf<Long?>(null)
        private set

    private var lastObservedWorkStatus: String? = null
    private val context: Context get() = getApplication()

    init {
        lastSuccessfulSyncAtMs = Prefs.of(app).getLong(Prefs.LAST_SUCCESSFUL_SYNC_AT, 0L).takeIf { it > 0 }
        // Reflect every sync — scheduled, app-start, or manual — into Compose state.
        viewModelScope.launch {
            SyncScheduler.observe(context).collect(::onWorkInfos)
        }
    }

    private fun onWorkInfos(infos: List<WorkInfo>) {
        val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
        workerRunning = running != null
        busy = workerRunning || pairingRunning

        if (pairingRunning) return

        val succeeded = infos.filter { it.state == WorkInfo.State.SUCCEEDED }
        if (running != null) {
            running.progress.getString(RingSyncWorker.KEY_STATUS)
                ?.takeIf { it.isNotEmpty() }
                ?.let {
                    lastObservedWorkStatus = null
                    status = it
                }
        } else {
            // A finished run leaves its terminal message in output Data — prefer a success,
            // otherwise any finished run's message (the failure explanation). Ignore repeated
            // emissions of the same terminal status so local messages (export/import/reset)
            // are not overwritten when returning from a system file picker.
            val terminal = succeeded.ifEmpty { infos.filter { it.state.isFinished } }
            val terminalStatus = terminal.firstNotNullOfOrNull {
                it.outputData.getString(RingSyncWorker.KEY_STATUS)?.takeIf { s -> s.isNotEmpty() }
            }
            if (terminalStatus != null && terminalStatus != lastObservedWorkStatus) {
                lastObservedWorkStatus = terminalStatus
                status = terminalStatus
            }
        }

        // A newly succeeded run publishes its summary; refresh the last-sync timestamp from
        // the same prefs the worker wrote.
        val summary = succeeded.firstNotNullOfOrNull { SyncSummary.fromData(it.outputData) }
        if (summary != null && summary != lastSummary) {
            lastSummary = summary
            lastSuccessfulSyncAtMs =
                Prefs.of(context).getLong(Prefs.LAST_SUCCESSFUL_SYNC_AT, 0L).takeIf { it > 0 }
        }
    }

    fun wasRecentlySynced(nowMs: Long = System.currentTimeMillis()): Boolean =
        lastSuccessfulSyncAtMs?.let { nowMs - it < SyncEngine.AUTOMATIC_SYNC_COOLDOWN_MS } ?: false

    fun hasStoredKey(): Boolean = RingKeyStore.load(context) != null

    /** Manual "Connect & Sync". The key is read from the Keystore inside the worker. */
    fun sync() = SyncScheduler.syncNow(context, RingSyncWorker.SOURCE_MANUAL)

    /** Adopt a factory-reset ring directly from the phone and mint/install its 16-byte key. */
    fun pair(existingKeyHex: String? = null, onPaired: (String) -> Unit = {}) {
        if (busy || exporting || importing || SyncEngine.isRunning()) return
        pairingRunning = true
        busy = true
        viewModelScope.launch {
            try {
                val report = SyncEngine(context).pair(existingKeyHex) { msg ->
                    status = msg
                }
                if (report != null) onPaired(report.keyHex)
            } finally {
                pairingRunning = false
                busy = workerRunning
            }
        }
    }

    /** Pre-flight check before launching the SAF document creator, avoiding empty files. */
    fun canExportDatabase(): Boolean {
        if (SyncEngine.isRunning()) {
            status = "can't export while a sync is running — wait for it to finish"
            return false
        }
        if (!DB.file(context).exists()) {
            status = "no local database to export yet — sync or import first"
            return false
        }
        return true
    }

    /**
     * Write an atomic single-file SQLite snapshot (`VACUUM INTO` via Rust `backup_database`)
     * into a temporary file, then stream it to [destUri].
     */
    fun exportDatabase(destUri: Uri) {
        if (SyncEngine.isRunning()) {
            status = "can't export while a sync is running — wait for it to finish"
            return
        }
        viewModelScope.launch {
            val acquired = SyncEngine.runWithDbLock {
                exporting = true
                status = "exporting database…"
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        if (!DB.file(context).exists()) {
                            throw IOException("no local database to export yet — sync or import first")
                        }
                        val tempFile = File.createTempFile("oura-export-", ".db", context.cacheDir)
                        try {
                            val written = uniffi.oura_core.backupDatabase(
                                DB.writePath(context),
                                tempFile.absolutePath,
                            )
                            val out = context.contentResolver.openOutputStream(destUri)
                                ?: throw IOException("could not open destination file for writing")
                            out.use { dst ->
                                tempFile.inputStream().use { src -> src.copyTo(dst) }
                            }
                            written
                        } finally {
                            tempFile.delete()
                        }
                    }
                    withContext(Dispatchers.Main) {
                        status = "exported database — ${SyncEngine.fmtBytes(bytes)} ($bytes bytes)"
                    }
                    log("db", "exported database ($bytes bytes)")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val msg = unwrapFfiMessage(e)
                    withContext(Dispatchers.Main) {
                        status = "export failed: $msg"
                    }
                    log("db", "export failed: $msg")
                } finally {
                    exporting = false
                }
            }
            if (!acquired) {
                status = "can't export while a sync is running — wait for it to finish"
            }
        }
    }

    /**
     * Copy [srcUri] into a temporary file and atomically merge its events, clock anchors,
     * readings, and missing device metadata into the local writable DB via Rust
     * `merge_database`. Existing sync cursors and paired device metadata are preserved.
     */
    fun importDatabase(srcUri: Uri, onImported: () -> Unit) {
        if (SyncEngine.isRunning()) {
            status = "can't import while a sync is running — wait for it to finish"
            return
        }
        viewModelScope.launch {
            val acquired = SyncEngine.runWithDbLock {
                importing = true
                status = "importing database…"
                try {
                    val report = withContext(Dispatchers.IO) {
                        val tempFile = File.createTempFile("oura-import-", ".db", context.cacheDir)
                        try {
                            val input = context.contentResolver.openInputStream(srcUri)
                                ?: throw IOException("could not open selected file")
                            input.use { src ->
                                tempFile.outputStream().use { dst -> src.copyTo(dst) }
                            }
                            val merged = uniffi.oura_core.mergeDatabase(
                                DB.writePath(context),
                                tempFile.absolutePath,
                            )
                            SummaryCache.clear(context)
                            merged
                        } finally {
                            tempFile.delete()
                        }
                    }
                    val summaryLine = formatMergeStatus(
                        eventsInserted = report.eventsInserted,
                        anchorsInserted = report.anchorsInserted,
                        readingsInserted = report.readingsInserted,
                    )
                    withContext(Dispatchers.Main) {
                        status = summaryLine
                        onImported()
                    }
                    log(
                        "db",
                        "merged database: events=${report.eventsInserted} " +
                            "anchors=${report.anchorsInserted} readings=${report.readingsInserted}",
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val msg = unwrapFfiMessage(e)
                    withContext(Dispatchers.Main) {
                        status = "import failed: $msg"
                    }
                    log("db", "import failed: $msg")
                } finally {
                    importing = false
                }
            }
            if (!acquired) {
                status = "can't import while a sync is running — wait for it to finish"
            }
        }
    }

    fun resetLocalDatabase() {
        if (SyncEngine.isRunning()) {
            status = "can't reset while a sync is running — wait for it to finish"
            return
        }
        DB.resetWritableStore(context)
        lastSummary = null
        lastSuccessfulSyncAtMs = null
        Prefs.of(context).edit()
            .remove(Prefs.LAST_SUCCESSFUL_SYNC_AT)
            .remove(Prefs.SYNC_INCOMPLETE)
            .remove(Prefs.LAST_AUTOMATIC_ATTEMPT_AT)
            .remove(Prefs.LAST_STALE_ALERT_AT)
            .apply()
        SyncNotifications.cancelStaleAlert(context)
        status = "local sync database reset — run Connect & Sync again"
        log("db", "writable sync database reset")
    }

    companion object {
        internal fun unwrapFfiMessage(e: Throwable): String =
            (e as? SyncException.Failed)?.v1 ?: e.message ?: e.toString()

        internal fun formatMergeStatus(
            eventsInserted: ULong,
            anchorsInserted: ULong,
            readingsInserted: ULong,
        ): String {
            val parts = buildList {
                add("$eventsInserted events")
                add("$anchorsInserted anchors")
                if (readingsInserted > 0uL) add("$readingsInserted readings")
            }
            val suffix = if (eventsInserted == 0uL && anchorsInserted == 0uL && readingsInserted == 0uL) {
                " (already up to date)"
            } else {
                ""
            }
            return "imported ${parts.joinToString(", ")}$suffix"
        }
    }
}
