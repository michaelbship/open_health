package md.thomas.openoura.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import md.thomas.openoura.diag.Diagnostics.log
import md.thomas.openoura.store.RingKeyStore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight process-wide receiver for Bluetooth bond loss, key loss, and adapter power-on.
 *
 * When a bonded Oura ring loses its link encryption key (or gets unbonded on the phone),
 * background `autoConnect` attempts silently time out until someone checks Bluetooth settings.
 * Logging bond/key-loss broadcasts immediately surfaces the root cause in Diagnostics, and
 * kicking an automatic sync when Bluetooth turns back on recovers promptly after airplane mode
 * or radio toggles.
 */
object BondMonitor {
    /**
     * Broadcast action introduced in Android 16 (API 36) when a bonded peripheral reports
     * missing encryption keys. Kept as a string literal so it works identically across
     * SDK levels without `InlinedApi` lint issues.
     */
    const val ACTION_KEY_MISSING = "android.bluetooth.device.action.KEY_MISSING"

    private val registered = AtomicBoolean(false)

    /** Register the dynamic receiver once per app process. Safe to call from `Application.onCreate`. */
    fun register(context: Context) {
        if (!registered.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(ACTION_KEY_MISSING)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                handleIntent(appContext, intent)
            }
        }
        try {
            ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            registered.set(false)
            log("bond", "failed to register bond monitor: ${e.message}")
        }
    }

    /**
     * Decide whether a bond or key-loss broadcast should be logged as ring-relevant.
     * Excludes the Oura charging case and unrelated named peripherals, while still logging
     * unnamed devices on key-loss or `BOND_BONDED -> BOND_NONE` in case Android cleared the
     * remote name before broadcasting.
     */
    internal fun shouldLogBondEvent(
        deviceName: String,
        isKeyMissing: Boolean,
        previousState: Int = -1,
        newState: Int = -1,
    ): Boolean {
        val lower = deviceName.trim().lowercase()
        if (lower.contains("charging case")) return false
        if (lower.contains("oura")) return true
        if (lower.isEmpty()) {
            return isKeyMissing ||
                (previousState == BluetoothDevice.BOND_BONDED && newState == BluetoothDevice.BOND_NONE)
        }
        return false
    }

    private fun handleIntent(context: Context, intent: Intent) {
        when (intent.action) {
            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> onBondStateChanged(intent)
            ACTION_KEY_MISSING -> onKeyMissing(intent)
            BluetoothAdapter.ACTION_STATE_CHANGED -> onAdapterStateChanged(context, intent)
        }
    }

    private fun onBondStateChanged(intent: Intent) {
        val device = IntentCompat.getParcelableExtra(
            intent,
            BluetoothDevice.EXTRA_DEVICE,
            BluetoothDevice::class.java,
        )
        val name = safeDeviceName(device)
        val addr = safeDeviceAddress(device)
        val prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
        val newState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)

        if (!shouldLogBondEvent(name, isKeyMissing = false, previousState = prevState, newState = newState)) {
            return
        }
        val label = name.ifEmpty { "<unnamed>" }
        if (newState == BluetoothDevice.BOND_NONE) {
            log(
                "bond",
                "ring '$label' ($addr) bond changed ${bondStateName(prevState)} -> BOND_NONE — " +
                    "bond lost; re-bond if background syncs stop connecting"
            )
        } else if (newState == BluetoothDevice.BOND_BONDED) {
            log("bond", "ring '$label' ($addr) bond changed ${bondStateName(prevState)} -> BOND_BONDED")
        }
    }

    private fun onKeyMissing(intent: Intent) {
        val device = IntentCompat.getParcelableExtra(
            intent,
            BluetoothDevice.EXTRA_DEVICE,
            BluetoothDevice::class.java,
        )
        val name = safeDeviceName(device)
        val addr = safeDeviceAddress(device)
        if (!shouldLogBondEvent(name, isKeyMissing = true)) return
        val label = name.ifEmpty { "<unnamed>" }
        log(
            "bond",
            "KEY_MISSING for '$label' ($addr) — link encryption key lost; " +
                "forget device in Android Bluetooth settings and re-bond"
        )
    }

    private fun onAdapterStateChanged(context: Context, intent: Intent) {
        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
        val prevState = intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, BluetoothAdapter.ERROR)
        if (state == BluetoothAdapter.STATE_ON && prevState != BluetoothAdapter.STATE_ON) {
            val hasKey = runCatching { RingKeyStore.load(context) != null }.getOrDefault(false)
            if (hasKey) {
                log("ble", "Bluetooth turned on — triggering automatic sync")
                SyncScheduler.syncNow(context, RingSyncWorker.SOURCE_AUTOMATIC)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice?): String =
        try { device?.name ?: "" } catch (_: SecurityException) { "" }

    private fun safeDeviceAddress(device: BluetoothDevice?): String =
        runCatching { device?.address }.getOrNull() ?: "?"

    private fun bondStateName(state: Int): String = when (state) {
        BluetoothDevice.BOND_NONE -> "BOND_NONE"
        BluetoothDevice.BOND_BONDING -> "BOND_BONDING"
        BluetoothDevice.BOND_BONDED -> "BOND_BONDED"
        else -> "STATE($state)"
    }
}
