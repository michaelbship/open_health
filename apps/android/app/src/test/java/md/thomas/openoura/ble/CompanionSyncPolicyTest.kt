package md.thomas.openoura.ble

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CompanionSyncPolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `evaluatePresenceDecision ignores appearances when no ring key is stored`() {
        val now = 1_760_000_000_000L
        assertEquals(
            CompanionSyncManager.PresenceDecision.Ignore,
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = false,
                nowMs = now,
                lastSuccessfulSyncAtMs = null,
                hasIncompleteSync = false,
            ),
        )
        assertEquals(
            CompanionSyncManager.PresenceDecision.Ignore,
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = false,
                nowMs = now,
                lastSuccessfulSyncAtMs = now - 60_000L,
                hasIncompleteSync = true,
            ),
        )
    }

    @Test
    fun `evaluatePresenceDecision syncs immediately for first sync, incomplete sync, or expired cooldown`() {
        val now = 1_760_000_000_000L
        val cooldown = CompanionSyncManager.PRESENCE_COOLDOWN_MS
        assertEquals(45L * 60 * 1000, cooldown)

        // First sync ever (no previous success)
        assertEquals(
            CompanionSyncManager.PresenceDecision.SyncNow,
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = true,
                nowMs = now,
                lastSuccessfulSyncAtMs = null,
                hasIncompleteSync = false,
            ),
        )

        // Interrupted mid-drain sync bypasses the 45-minute cooldown
        assertEquals(
            CompanionSyncManager.PresenceDecision.SyncNow,
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = true,
                nowMs = now,
                lastSuccessfulSyncAtMs = now - 5L * 60 * 1000,
                hasIncompleteSync = true,
            ),
        )

        // Exactly at 45-minute boundary -> SyncNow
        assertEquals(
            CompanionSyncManager.PresenceDecision.SyncNow,
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = true,
                nowMs = now,
                lastSuccessfulSyncAtMs = now - cooldown,
                hasIncompleteSync = false,
            ),
        )

        // Past 45 minutes -> SyncNow
        assertEquals(
            CompanionSyncManager.PresenceDecision.SyncNow,
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = true,
                nowMs = now,
                lastSuccessfulSyncAtMs = now - cooldown - 60_000L,
                hasIncompleteSync = false,
            ),
        )
    }

    @Test
    fun `evaluatePresenceDecision defers with exact remaining cooldown inside 45-minute window`() {
        val now = 1_760_000_000_000L
        val cooldown = CompanionSyncManager.PRESENCE_COOLDOWN_MS

        val tenMinAgo = 10L * 60 * 1000
        assertEquals(
            CompanionSyncManager.PresenceDecision.Defer(cooldown - tenMinAgo),
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = true,
                nowMs = now,
                lastSuccessfulSyncAtMs = now - tenMinAgo,
                hasIncompleteSync = false,
            ),
        )

        // 1 ms before expiry
        assertEquals(
            CompanionSyncManager.PresenceDecision.Defer(1L),
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = true,
                nowMs = now,
                lastSuccessfulSyncAtMs = now - (cooldown - 1L),
                hasIncompleteSync = false,
            ),
        )

        // Clock jumped backwards (lastSuccessfulSyncAtMs > nowMs) -> full cooldown
        assertEquals(
            CompanionSyncManager.PresenceDecision.Defer(cooldown),
            CompanionSyncManager.evaluatePresenceDecision(
                hasRingKey = true,
                nowMs = now,
                lastSuccessfulSyncAtMs = now + 5L * 60 * 1000,
                hasIncompleteSync = false,
            ),
        )
    }

    @Test
    fun `shouldPromoteToForeground respects API 31+ background FGS restrictions and CDM exemption`() {
        // Pre-API 31 had no background FGS start restriction.
        assertTrue(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_SCHEDULED,
                isForegroundApp = false,
                hasCompanionAssociation = false,
                sdkInt = Build.VERSION_CODES.R,
            )
        )
        assertTrue(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_AUTOMATIC,
                isForegroundApp = false,
                hasCompanionAssociation = false,
                sdkInt = Build.VERSION_CODES.P,
            )
        )

        // API 31+ / API 36: background scheduled/automatic/presence without CDM must NOT promote.
        assertFalse(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_SCHEDULED,
                isForegroundApp = false,
                hasCompanionAssociation = false,
                sdkInt = Build.VERSION_CODES.S,
            )
        )
        assertFalse(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_SCHEDULED,
                isForegroundApp = false,
                hasCompanionAssociation = false,
                sdkInt = 36,
            )
        )
        assertFalse(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_AUTOMATIC,
                isForegroundApp = false,
                hasCompanionAssociation = false,
                sdkInt = 36,
            )
        )
        assertFalse(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_PRESENCE,
                isForegroundApp = false,
                hasCompanionAssociation = false,
                sdkInt = 36,
            )
        )

        // Foreground app, manual source, or active CDM association all permit FGS promotion.
        assertTrue(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_SCHEDULED,
                isForegroundApp = true,
                hasCompanionAssociation = false,
                sdkInt = 36,
            )
        )
        assertTrue(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_MANUAL,
                isForegroundApp = false,
                hasCompanionAssociation = false,
                sdkInt = 36,
            )
        )
        assertTrue(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_SCHEDULED,
                isForegroundApp = false,
                hasCompanionAssociation = true,
                sdkInt = 36,
            )
        )
        assertTrue(
            RingSyncWorker.shouldPromoteToForeground(
                source = RingSyncWorker.SOURCE_PRESENCE,
                isForegroundApp = false,
                hasCompanionAssociation = true,
                sdkInt = 36,
            )
        )
    }

    @Test
    fun `resolveConnectPolicy gives presence runs a 3-minute passive autoConnect when bonded`() {
        val bonded = SyncEngine.resolveConnectPolicy(
            source = RingSyncWorker.SOURCE_PRESENCE,
            defaultMaxAttempts = SyncEngine.SCHEDULED_MAX_ATTEMPTS,
            hasBondedRing = true,
        )
        assertEquals(1, bonded.maxAttempts)
        assertTrue(bonded.autoConnect)
        assertEquals(180_000L, bonded.connectTimeoutMs)
        assertEquals(SyncEngine.PRESENCE_AUTOCONNECT_TIMEOUT_MS, bonded.connectTimeoutMs)

        val unbonded = SyncEngine.resolveConnectPolicy(
            source = RingSyncWorker.SOURCE_PRESENCE,
            defaultMaxAttempts = SyncEngine.SCHEDULED_MAX_ATTEMPTS,
            hasBondedRing = false,
        )
        assertEquals(SyncEngine.SCHEDULED_MAX_ATTEMPTS, unbonded.maxAttempts)
        assertFalse(unbonded.autoConnect)
        assertEquals(BleTransport.DEFAULT_TIMEOUT_MS, unbonded.connectTimeoutMs)
    }

    @Test
    fun `classifyOutcome distinguishes ConnectGattNull from PoweredOff`() {
        assertEquals("error:gatt_null", SyncEngine.classifyOutcome(BleError.ConnectGattNull))
        assertEquals("error:bt_off", SyncEngine.classifyOutcome(BleError.PoweredOff))
    }

    @Test
    fun `cancelledOutcome formats positive stop reasons and updateOutcomeInFile updates matching entry`() {
        assertEquals("error:cancelled(stop=1)", SyncScorecard.cancelledOutcome(1))
        assertEquals("error:cancelled(stop=11)", SyncScorecard.cancelledOutcome(11))
        assertEquals("error:cancelled", SyncScorecard.cancelledOutcome(0))
        assertEquals("error:cancelled", SyncScorecard.cancelledOutcome(-1))
        assertEquals("error:cancelled", SyncScorecard.cancelledOutcome(-256))
        assertEquals("error:cancelled", SyncScorecard.cancelledOutcome(-512))

        val file = File(tempFolder.root, SyncScorecard.FILE_NAME)
        assertFalse(SyncScorecard.updateOutcomeInFile(file, 1_000L, "error:cancelled(stop=3)"))

        val e1 = ScorecardEntry(
            tsMs = 1_000L,
            trigger = "scheduled",
            screenOn = false,
            connectWaitMs = 0L,
            healthExported = SyncScorecard.HEALTH_SKIPPED,
            outcome = SyncScorecard.errorOutcome("cancelled"),
        )
        val e2 = ScorecardEntry(
            tsMs = 2_000L,
            trigger = "presence",
            screenOn = false,
            connectWaitMs = 1_200L,
            healthExported = SyncScorecard.HEALTH_SKIPPED,
            outcome = SyncScorecard.errorOutcome("cancelled"),
        )
        SyncScorecard.recordToFile(file, e1)
        SyncScorecard.recordToFile(file, e2)

        assertTrue(
            SyncScorecard.updateOutcomeInFile(
                file,
                2_000L,
                SyncScorecard.cancelledOutcome(1),
            )
        )
        assertFalse(SyncScorecard.updateOutcomeInFile(file, 9_999L, "error:cancelled(stop=2)"))

        val loaded = SyncScorecard.readFromFile(file)
        assertEquals("error:cancelled", loaded[0].outcome)
        assertEquals("error:cancelled(stop=1)", loaded[1].outcome)
        assertEquals(1_200L, loaded[1].connectWaitMs)
    }
}
