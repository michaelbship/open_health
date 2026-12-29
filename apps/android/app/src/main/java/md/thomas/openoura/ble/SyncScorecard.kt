package md.thomas.openoura.ble

import android.content.Context
import android.os.PowerManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.round

/**
 * One persisted telemetry row for a sync run, stored as JSON-lines in
 * `filesDir/sync-scorecard.jsonl`. Included in "copy all" diagnostics so background
 * sync reliability (especially screen-off scheduled runs) can be evaluated directly
 * from field logs without adb.
 */
@Serializable
data class ScorecardEntry(
    val tsMs: Long,
    val trigger: String,
    val screenOn: Boolean,
    val connectWaitMs: Long = 0L,
    val drainMs: Long = 0L,
    val eventsSynced: Long = 0L,
    val inserted: Long = 0L,
    val dataAgeHours: Double? = null,
    val healthExported: String = SyncScorecard.HEALTH_SKIPPED,
    val outcome: String,
)

/**
 * Thread-safe persistent ring-buffer of recent sync attempts (`sync-scorecard.jsonl`,
 * capped at [MAX_ENTRIES] lines). File-backed helpers are `internal` so they can be
 * exercised directly by JVM unit tests without an Android runtime.
 */
object SyncScorecard {
    const val FILE_NAME = "sync-scorecard.jsonl"
    const val MAX_ENTRIES = 200

    const val HEALTH_TRUE = "true"
    const val HEALTH_FALSE = "false"
    const val HEALTH_SKIPPED = "skipped"

    const val OUTCOME_OK = "ok"
    const val OUTCOME_TIMEOUT = "timeout"
    const val OUTCOME_AUTH_FAILED = "auth_failed"
    const val OUTCOME_SKIPPED = "skipped"

    private const val MAX_ERROR_DETAIL_LEN = 60

    private val lock = Any()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val timestampFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun errorOutcome(detail: String): String {
        val clean = detail
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .ifEmpty { "unknown" }
            .take(MAX_ERROR_DETAIL_LEN)
        return "error:$clean"
    }

    fun cancelledOutcome(stopReason: Int): String =
        if (stopReason > 0) errorOutcome("cancelled(stop=$stopReason)")
        else errorOutcome("cancelled")

    fun isScreenOn(context: Context): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager?
        pm?.isInteractive ?: false
    } catch (_: Exception) {
        false
    }

    internal fun computeDataAgeHours(previousSuccessAtMs: Long?, nowMs: Long): Double? {
        if (previousSuccessAtMs == null || previousSuccessAtMs <= 0L) return null
        val diffMs = (nowMs - previousSuccessAtMs).coerceAtLeast(0L)
        return round((diffMs / 3_600_000.0) * 100.0) / 100.0
    }

    fun record(context: Context, entry: ScorecardEntry) {
        recordToFile(file(context), entry)
    }

    fun readAll(context: Context): List<ScorecardEntry> = readFromFile(file(context))

    fun updateHealthExported(context: Context, tsMs: Long, healthExported: String): Boolean =
        updateHealthExportedInFile(file(context), tsMs, healthExported)

    fun updateOutcome(context: Context, tsMs: Long, outcome: String): Boolean =
        updateOutcomeInFile(file(context), tsMs, outcome)

    fun formatRecent(context: Context, limit: Int = 30): String =
        formatEntries(readFromFile(file(context)), limit = limit)

    internal fun recordToFile(
        file: File,
        entry: ScorecardEntry,
        maxEntries: Int = MAX_ENTRIES,
    ) {
        val encoded = json.encodeToString(ScorecardEntry.serializer(), entry)
        synchronized(lock) {
            try {
                val existing = if (file.exists()) {
                    file.readLines().filter { it.isNotBlank() }
                } else {
                    emptyList()
                }
                val updated = (existing + encoded).takeLast(maxEntries.coerceAtLeast(1))
                writeLinesAtomicLocked(file, updated)
            } catch (_: Exception) {
                // Telemetry must never break a sync.
            }
        }
    }

    internal fun readFromFile(file: File): List<ScorecardEntry> = synchronized(lock) {
        if (!file.exists()) return emptyList()
        try {
            file.readLines().mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) null
                else runCatching {
                    json.decodeFromString(ScorecardEntry.serializer(), trimmed)
                }.getOrNull()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun updateHealthExportedInFile(
        file: File,
        tsMs: Long,
        healthExported: String,
    ): Boolean = updateEntryInFile(file, tsMs) { it.copy(healthExported = healthExported) }

    internal fun updateOutcomeInFile(
        file: File,
        tsMs: Long,
        outcome: String,
    ): Boolean = updateEntryInFile(file, tsMs) { it.copy(outcome = outcome) }

    private fun updateEntryInFile(
        file: File,
        tsMs: Long,
        transform: (ScorecardEntry) -> ScorecardEntry,
    ): Boolean = synchronized(lock) {
        if (!file.exists()) return false
        try {
            val entries = file.readLines().mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) null
                else runCatching {
                    json.decodeFromString(ScorecardEntry.serializer(), trimmed)
                }.getOrNull()
            }.toMutableList()
            val idx = entries.indexOfLast { it.tsMs == tsMs }
            if (idx < 0) return false
            entries[idx] = transform(entries[idx])
            val lines = entries.map { json.encodeToString(ScorecardEntry.serializer(), it) }
            writeLinesAtomicLocked(file, lines)
            true
        } catch (_: Exception) {
            false
        }
    }

    internal fun formatEntries(
        entries: List<ScorecardEntry>,
        limit: Int = 30,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        if (entries.isEmpty()) return "no sync attempts recorded yet"
        val recent = entries.takeLast(limit.coerceAtLeast(1))
        val okCount = recent.count { it.outcome == OUTCOME_OK }
        val timeoutCount = recent.count { it.outcome == OUTCOME_TIMEOUT }
        val authCount = recent.count { it.outcome == OUTCOME_AUTH_FAILED }
        val skippedCount = recent.count { it.outcome == OUTCOME_SKIPPED }
        val errorCount = recent.count { it.outcome.startsWith("error:") }
        val screenOffAttempts = recent.filter { !it.screenOn && it.outcome != OUTCOME_SKIPPED }
        val screenOffOk = screenOffAttempts.count { it.outcome == OUTCOME_OK }

        return buildString {
            append(
                "recent ${recent.size}/${entries.size} runs: " +
                    "$okCount ok · $timeoutCount timeout · $authCount auth · " +
                    "$errorCount error · $skippedCount skipped · " +
                    "screen-off ok $screenOffOk/${screenOffAttempts.size}"
            )
            for (e in recent) {
                append('\n')
                val ts = timestampFormatter.format(Instant.ofEpochMilli(e.tsMs).atZone(zoneId))
                val screen = if (e.screenOn) "on" else "off"
                val wait = fmtSeconds(e.connectWaitMs)
                val drain = fmtSeconds(e.drainMs)
                val age = e.dataAgeHours?.let { String.format(Locale.US, "%.1fh", it) } ?: "—"
                append(
                    "$ts [${e.trigger}] ${e.outcome} screen=$screen " +
                        "wait=$wait drain=$drain ev=${e.eventsSynced}(+${e.inserted}) " +
                        "age=$age hc=${e.healthExported}"
                )
            }
        }
    }

    private fun fmtSeconds(ms: Long): String =
        String.format(Locale.US, "%.1fs", ms.coerceAtLeast(0L) / 1000.0)

    private fun writeLinesAtomicLocked(file: File, lines: List<String>) {
        file.parentFile?.mkdirs()
        val payload = lines.joinToString(separator = "\n", postfix = "\n")
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
