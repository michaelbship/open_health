package md.thomas.openoura.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleSyncAlertTest {

    private val hourMs = 60L * 60 * 1000
    private val baseMs = 1_760_000_000_000L

    @Test
    fun `threshold and cooldown constants match 36h stale window and 12h rate limit`() {
        assertEquals(36L * hourMs, StaleSyncAlert.STALE_THRESHOLD_MS)
        assertEquals(12L * hourMs, StaleSyncAlert.ALERT_COOLDOWN_MS)
    }

    @Test
    fun `never alerts without a stored ring key or prior successful sync`() {
        val noKey = StaleSyncAlert.evaluate(
            hasStoredKey = false,
            lastSuccessfulSyncAtMs = baseMs,
            lastAlertAtMs = null,
            nowMs = baseMs + 48 * hourMs,
        )
        assertFalse(noKey.shouldAlert)

        val neverSynced = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = null,
            lastAlertAtMs = null,
            nowMs = baseMs + 48 * hourMs,
        )
        assertFalse(neverSynced.shouldAlert)
    }

    @Test
    fun `does not alert before 36 hours have elapsed since the last successful sync`() {
        val fresh = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = baseMs,
            lastAlertAtMs = null,
            nowMs = baseMs + 12 * hourMs,
        )
        assertFalse(fresh.shouldAlert)
        assertNull(fresh.staleHours)

        val justUnder = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = baseMs,
            lastAlertAtMs = null,
            nowMs = baseMs + 36 * hourMs - 1L,
        )
        assertFalse(justUnder.shouldAlert)
    }

    @Test
    fun `alerts at and beyond 36 hours with whole stale hours`() {
        val atThreshold = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = baseMs,
            lastAlertAtMs = null,
            nowMs = baseMs + 36 * hourMs,
        )
        assertTrue(atThreshold.shouldAlert)
        assertEquals(36L, atThreshold.staleHours)

        val wellPast = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = baseMs,
            lastAlertAtMs = null,
            nowMs = baseMs + 50 * hourMs + 30 * 60 * 1000L,
        )
        assertTrue(wellPast.shouldAlert)
        assertEquals(50L, wellPast.staleHours)
    }

    @Test
    fun `rate-limits duplicate alerts within 12 hours and allows another at 12 hours`() {
        val alertedAt = baseMs + 36 * hourMs

        val withinCooldown = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = baseMs,
            lastAlertAtMs = alertedAt,
            nowMs = alertedAt + 12 * hourMs - 1L,
        )
        assertFalse(withinCooldown.shouldAlert)

        val cooldownExpired = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = baseMs,
            lastAlertAtMs = alertedAt,
            nowMs = alertedAt + 12 * hourMs,
        )
        assertTrue(cooldownExpired.shouldAlert)
        assertEquals(48L, cooldownExpired.staleHours)
    }

    @Test
    fun `successful sync clears stale state and resets cooldown for future gaps`() {
        // After a successful sync at T+40h, lastSuccessfulSyncAtMs moves forward and
        // lastAlertAtMs is cleared (null).
        val syncedAt = baseMs + 40 * hourMs
        val rightAfterSync = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = syncedAt,
            lastAlertAtMs = null,
            nowMs = syncedAt + 3 * hourMs,
        )
        assertFalse(rightAfterSync.shouldAlert)

        // If 36 hours pass again after that sync, alerting triggers immediately.
        val staleAgain = StaleSyncAlert.evaluate(
            hasStoredKey = true,
            lastSuccessfulSyncAtMs = syncedAt,
            lastAlertAtMs = null,
            nowMs = syncedAt + 36 * hourMs,
        )
        assertTrue(staleAgain.shouldAlert)
        assertEquals(36L, staleAgain.staleHours)
    }
}
