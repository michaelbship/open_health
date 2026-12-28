package md.thomas.openoura.ble

import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPolicyTest {

    @Test
    fun `periodic schedule is 3 hours and scheduled autoConnect timeout is 6 minutes`() {
        assertEquals(3L, SyncScheduler.PERIOD_HOURS)
        assertEquals(360_000L, SyncEngine.SCHEDULED_AUTOCONNECT_TIMEOUT_MS)
        assertEquals(1, SyncEngine.SCHEDULED_AUTOCONNECT_MAX_ATTEMPTS)
        assertEquals(50_000L, BleTransport.DEFAULT_TIMEOUT_MS)
    }

    @Test
    fun `scheduled run with bonded ring uses 1 passive 6-minute autoConnect attempt`() {
        val policy = SyncEngine.resolveConnectPolicy(
            source = RingSyncWorker.SOURCE_SCHEDULED,
            defaultMaxAttempts = SyncEngine.SCHEDULED_MAX_ATTEMPTS,
            hasBondedRing = true,
        )
        assertEquals(1, policy.maxAttempts)
        assertTrue(policy.autoConnect)
        assertEquals(360_000L, policy.connectTimeoutMs)
    }

    @Test
    fun `scheduled run without bonded ring falls back to existing 5-attempt direct policy`() {
        val policy = SyncEngine.resolveConnectPolicy(
            source = RingSyncWorker.SOURCE_SCHEDULED,
            defaultMaxAttempts = SyncEngine.SCHEDULED_MAX_ATTEMPTS,
            hasBondedRing = false,
        )
        assertEquals(SyncEngine.SCHEDULED_MAX_ATTEMPTS, policy.maxAttempts)
        assertFalse(policy.autoConnect)
        assertEquals(BleTransport.DEFAULT_TIMEOUT_MS, policy.connectTimeoutMs)
    }

    @Test
    fun `manual, automatic, and resume stay on fast direct connect even when bonded`() {
        val manual = SyncEngine.resolveConnectPolicy(
            source = RingSyncWorker.SOURCE_MANUAL,
            defaultMaxAttempts = SyncEngine.MANUAL_MAX_ATTEMPTS,
            hasBondedRing = true,
        )
        assertEquals(SyncEngine.MANUAL_MAX_ATTEMPTS, manual.maxAttempts)
        assertFalse(manual.autoConnect)
        assertEquals(BleTransport.DEFAULT_TIMEOUT_MS, manual.connectTimeoutMs)

        val automatic = SyncEngine.resolveConnectPolicy(
            source = RingSyncWorker.SOURCE_AUTOMATIC,
            defaultMaxAttempts = 1,
            hasBondedRing = true,
        )
        assertEquals(1, automatic.maxAttempts)
        assertFalse(automatic.autoConnect)
        assertEquals(BleTransport.DEFAULT_TIMEOUT_MS, automatic.connectTimeoutMs)

        val resume = SyncEngine.resolveConnectPolicy(
            source = "resume",
            defaultMaxAttempts = 3,
            hasBondedRing = true,
        )
        assertEquals(3, resume.maxAttempts)
        assertFalse(resume.autoConnect)
        assertEquals(BleTransport.DEFAULT_TIMEOUT_MS, resume.connectTimeoutMs)
    }

    @Test
    fun `classifyOutcome maps BLE and auth failures to concise scorecard labels`() {
        assertEquals(SyncScorecard.OUTCOME_TIMEOUT, SyncEngine.classifyOutcome(BleError.TimedOut("waiting")))
        assertEquals("error:bt_off", SyncEngine.classifyOutcome(BleError.PoweredOff))
        assertEquals("error:no_perm", SyncEngine.classifyOutcome(BleError.MissingPermission))
        assertEquals("error:disconnected", SyncEngine.classifyOutcome(BleError.Disconnected))
        assertEquals(
            SyncScorecard.OUTCOME_AUTH_FAILED,
            SyncEngine.classifyOutcome(RuntimeException("Ring rejected auth key")),
        )
        assertEquals(
            "error:connect failed (GATT status 133)",
            SyncEngine.classifyOutcome(BleError.Gatt("connect", 133)),
        )
    }

    @Test
    fun `bond monitor filters Oura ring events while excluding charging case and unrelated devices`() {
        assertEquals("android.bluetooth.device.action.KEY_MISSING", BondMonitor.ACTION_KEY_MISSING)

        assertTrue(BondMonitor.shouldLogBondEvent("Oura 4 AB12", isKeyMissing = false))
        assertTrue(BondMonitor.shouldLogBondEvent("Oura Ring 5", isKeyMissing = true))
        assertFalse(BondMonitor.shouldLogBondEvent("Oura Charging Case", isKeyMissing = false))
        assertFalse(BondMonitor.shouldLogBondEvent("Oura Charging Case", isKeyMissing = true))
        assertFalse(BondMonitor.shouldLogBondEvent("Pixel Buds Pro", isKeyMissing = false))
        assertFalse(BondMonitor.shouldLogBondEvent("Pixel Buds Pro", isKeyMissing = true))

        // Unnamed devices are still logged when a bond drops from BOND_BONDED -> BOND_NONE
        // or fires KEY_MISSING, in case Android cleared the cached name before broadcasting.
        assertTrue(BondMonitor.shouldLogBondEvent("", isKeyMissing = true))
        assertTrue(
            BondMonitor.shouldLogBondEvent(
                "",
                isKeyMissing = false,
                previousState = BluetoothDevice.BOND_BONDED,
                newState = BluetoothDevice.BOND_NONE,
            )
        )
        assertFalse(
            BondMonitor.shouldLogBondEvent(
                "",
                isKeyMissing = false,
                previousState = BluetoothDevice.BOND_NONE,
                newState = BluetoothDevice.BOND_BONDING,
            )
        )
    }
}
