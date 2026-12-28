package md.thomas.openoura.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset

class SyncScorecardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `round-trips entries through JSONL preserving every field including null dataAgeHours`() {
        val file = File(tempFolder.root, SyncScorecard.FILE_NAME)
        val first = ScorecardEntry(
            tsMs = 1_760_000_000_000L,
            trigger = "scheduled",
            screenOn = false,
            connectWaitMs = 42_300L,
            drainMs = 11_250L,
            eventsSynced = 184L,
            inserted = 184L,
            dataAgeHours = null,
            healthExported = SyncScorecard.HEALTH_TRUE,
            outcome = SyncScorecard.OUTCOME_OK,
        )
        val second = ScorecardEntry(
            tsMs = 1_760_010_800_000L,
            trigger = "manual",
            screenOn = true,
            connectWaitMs = 50_000L,
            drainMs = 0L,
            eventsSynced = 0L,
            inserted = 0L,
            dataAgeHours = 3.0,
            healthExported = SyncScorecard.HEALTH_SKIPPED,
            outcome = SyncScorecard.OUTCOME_TIMEOUT,
        )

        SyncScorecard.recordToFile(file, first)
        SyncScorecard.recordToFile(file, second)

        val loaded = SyncScorecard.readFromFile(file)
        assertEquals(listOf(first, second), loaded)
        // One JSON object per line (JSONL format).
        assertEquals(2, file.readLines().count { it.isNotBlank() })
    }

    @Test
    fun `caps the persisted JSONL ring buffer at MAX_ENTRIES keeping the newest entries`() {
        val file = File(tempFolder.root, SyncScorecard.FILE_NAME)
        val total = SyncScorecard.MAX_ENTRIES + 25
        for (i in 0 until total) {
            SyncScorecard.recordToFile(
                file,
                ScorecardEntry(
                    tsMs = 1_760_000_000_000L + i * 1_000L,
                    trigger = "scheduled",
                    screenOn = false,
                    connectWaitMs = i.toLong(),
                    drainMs = 100L,
                    eventsSynced = i.toLong(),
                    inserted = i.toLong(),
                    dataAgeHours = 3.0,
                    healthExported = SyncScorecard.HEALTH_SKIPPED,
                    outcome = SyncScorecard.OUTCOME_OK,
                ),
            )
        }

        val loaded = SyncScorecard.readFromFile(file)
        assertEquals(SyncScorecard.MAX_ENTRIES, loaded.size)
        assertEquals(SyncScorecard.MAX_ENTRIES, file.readLines().count { it.isNotBlank() })
        // Entries 0..24 were evicted; 25..(total - 1) remain in order.
        assertEquals(25L, loaded.first().eventsSynced)
        assertEquals((total - 1).toLong(), loaded.last().eventsSynced)
    }

    @Test
    fun `skips malformed lines without losing valid entries`() {
        val file = File(tempFolder.root, SyncScorecard.FILE_NAME)
        val valid = ScorecardEntry(
            tsMs = 1_760_000_000_000L,
            trigger = "automatic",
            screenOn = true,
            outcome = SyncScorecard.OUTCOME_OK,
        )
        SyncScorecard.recordToFile(file, valid)
        file.appendText("not valid json\n\n{\"partial\":\n")

        val loaded = SyncScorecard.readFromFile(file)
        assertEquals(listOf(valid), loaded)
    }

    @Test
    fun `updateHealthExportedInFile updates only the matching timestamp entry`() {
        val file = File(tempFolder.root, SyncScorecard.FILE_NAME)
        val e1 = ScorecardEntry(
            tsMs = 1_000L,
            trigger = "scheduled",
            screenOn = false,
            healthExported = SyncScorecard.HEALTH_SKIPPED,
            outcome = SyncScorecard.OUTCOME_OK,
        )
        val e2 = ScorecardEntry(
            tsMs = 2_000L,
            trigger = "scheduled",
            screenOn = false,
            healthExported = SyncScorecard.HEALTH_SKIPPED,
            outcome = SyncScorecard.OUTCOME_OK,
        )
        SyncScorecard.recordToFile(file, e1)
        SyncScorecard.recordToFile(file, e2)

        assertTrue(SyncScorecard.updateHealthExportedInFile(file, 2_000L, SyncScorecard.HEALTH_TRUE))
        assertFalse(SyncScorecard.updateHealthExportedInFile(file, 9_999L, SyncScorecard.HEALTH_FALSE))

        val loaded = SyncScorecard.readFromFile(file)
        assertEquals(SyncScorecard.HEALTH_SKIPPED, loaded[0].healthExported)
        assertEquals(SyncScorecard.HEALTH_TRUE, loaded[1].healthExported)
    }

    @Test
    fun `formatEntries handles empty list and renders summary plus recent rows respecting limit`() {
        assertEquals("no sync attempts recorded yet", SyncScorecard.formatEntries(emptyList()))

        val entries = listOf(
            ScorecardEntry(
                tsMs = 1_760_000_000_000L,
                trigger = "manual",
                screenOn = true,
                connectWaitMs = 1_500L,
                drainMs = 4_000L,
                eventsSynced = 50L,
                inserted = 50L,
                dataAgeHours = null,
                healthExported = SyncScorecard.HEALTH_TRUE,
                outcome = SyncScorecard.OUTCOME_OK,
            ),
            ScorecardEntry(
                tsMs = 1_760_010_800_000L,
                trigger = "scheduled",
                screenOn = false,
                connectWaitMs = 360_000L,
                drainMs = 0L,
                eventsSynced = 0L,
                inserted = 0L,
                dataAgeHours = 3.0,
                healthExported = SyncScorecard.HEALTH_SKIPPED,
                outcome = SyncScorecard.OUTCOME_TIMEOUT,
            ),
            ScorecardEntry(
                tsMs = 1_760_021_600_000L,
                trigger = "scheduled",
                screenOn = false,
                connectWaitMs = 45_200L,
                drainMs = 8_500L,
                eventsSynced = 120L,
                inserted = 120L,
                dataAgeHours = 6.0,
                healthExported = SyncScorecard.HEALTH_FALSE,
                outcome = SyncScorecard.OUTCOME_OK,
            ),
        )

        val formattedAll = SyncScorecard.formatEntries(entries, limit = 30, zoneId = ZoneOffset.UTC)
        assertTrue(formattedAll.contains("recent 3/3 runs: 2 ok · 1 timeout · 0 auth · 0 error · 0 skipped · screen-off ok 1/2"))
        assertTrue(formattedAll.contains("[manual] ok screen=on wait=1.5s drain=4.0s ev=50(+50) age=— hc=true"))
        assertTrue(formattedAll.contains("[scheduled] timeout screen=off wait=360.0s drain=0.0s ev=0(+0) age=3.0h hc=skipped"))
        assertTrue(formattedAll.contains("[scheduled] ok screen=off wait=45.2s drain=8.5s ev=120(+120) age=6.0h hc=false"))

        val formattedLimited = SyncScorecard.formatEntries(entries, limit = 2, zoneId = ZoneOffset.UTC)
        assertTrue(formattedLimited.startsWith("recent 2/3 runs:"))
        assertFalse(formattedLimited.contains("[manual]"))
        assertEquals(3, formattedLimited.lines().size) // 1 summary line + 2 entry lines
    }

    @Test
    fun `computeDataAgeHours and errorOutcome handle edge cases`() {
        assertNull(SyncScorecard.computeDataAgeHours(null, 10_000L))
        assertNull(SyncScorecard.computeDataAgeHours(0L, 10_000L))
        assertEquals(0.0, SyncScorecard.computeDataAgeHours(10_000L, 5_000L)!!, 1e-9)
        assertEquals(3.5, SyncScorecard.computeDataAgeHours(0L + 1_000L, 1_000L + 12_600_000L)!!, 1e-9)

        assertEquals("error:unknown", SyncScorecard.errorOutcome("   "))
        assertEquals("error:line1 line2", SyncScorecard.errorOutcome("line1\nline2\r"))
        val longError = SyncScorecard.errorOutcome("x".repeat(200))
        assertTrue(longError.startsWith("error:"))
        assertEquals("error:".length + 60, longError.length)
    }
}
